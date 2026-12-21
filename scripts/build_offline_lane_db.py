#!/usr/bin/env python3
"""
全国离线精简地图引擎 V2 提取脚本（从 1.45 GB OSM China PBF 提取全量离线道路数据）：

提取内容（0 服务器依赖、纯本地毫秒查询）：
  1. 精细道路线形（4m Douglas-Peucker 精度）：高速/匝道/快速路/国道/主干道/带车道次干道
  2. 双向车道数（含对向车道数 oppLanes，支持非高速道路渲染对向车道）
  3. 隧道（tunnel=yes）与高架桥（bridge=yes / layer>=1）精确分段标志
  4. 离线道路名 & 高速编号（瓦片内去重字典，如 "G0421 许广高速"、"深南大道"）
  5. 离线限速（maxspeed）
  6. 转向车道箭头（turn:lanes / turn:lanes:forward / turn:lanes:backward）
  7. 沿途道路设施 POI：
     - type=1: 高速服务区 / 停车区 (highway=services / rest_area，含节点与多边形质心)
     - type=2: 收费站 (barrier=toll_booth)
     - type=3: 高速出口 / 互通立交 (highway=motorway_junction + ref/name)
     - type=4: 红绿灯路口 (highway=traffic_signals)

二进制格式 CNLN v2（little-endian）：
  Header (12 bytes):
    - magic:     4s = b"CNLN"
    - version:   uint16 = 2
    - gridScale: uint16 = 4   (0.25° x 0.25° 空间瓦片)
    - tileCount: uint32
  Tile Index (tileCount * 12 bytes, 按 tileKey 升序):
    - tileKey:   uint32 = (latIdx << 16) | lonIdx
    - offset:    uint32
    - compLen:   uint32
  Tile Payload (zlib level 9 解压后):
    1. String Table:
       - strCount: uint16
       - strCount x (len: uint8, utf8_bytes[len])
    2. Ways:
       - wayCount: uint16
       - wayCount x:
         - flags:     uint8
             bits 0..2: roadClass (1=motorway,2=motorway_link,3=trunk,4=trunk_link,5=primary,6=secondary)
             bit 3:     oneway
             bit 4:     hasEmergency
             bit 5:     isTunnel
             bit 6:     isBridge
             bit 7:     hasTurnLanes
         - lanesByte: uint8  (hi4=fwdLanes, lo4=bwdLanes)
         - maxSpeed5: uint8  (kph / 5, 0=未知)
         - nameIdx:   uint16 (0xFFFF=无)
         - [if hasTurnLanes]:
             fwdTurnCnt: uint8, fwdTurnMasks[fwdTurnCnt] (uint8)
             bwdTurnCnt: uint8, bwdTurnMasks[bwdTurnCnt] (uint8)
         - ptCount:   uint16 (>= 2)
         - lat0:      int32  (deg * 1e5)
         - lon0:      int32  (deg * 1e5)
         - (ptCount - 1) x (dLat: int16, dLon: int16)
    3. POIs:
       - poiCount: uint16
       - poiCount x:
         - poiType:   uint8 (1=service_area, 2=toll_booth, 3=highway_exit, 4=traffic_signal)
         - lat:       int32 (deg * 1e5)
         - lon:       int32 (deg * 1e5)
         - nameIdx:   uint16 (0xFFFF=无)
"""

import argparse
import math
import re
import struct
import time
import zlib
from collections import defaultdict
from pathlib import Path

import osmium

ROAD_CLASS_MAP = {
    "motorway": 1,
    "motorway_link": 2,
    "trunk": 3,
    "trunk_link": 4,
    "primary": 5,
    "secondary": 6,
}

GRID_SCALE = 4
SIMPLIFY_TOL_M = 4.0
MAX_DELTA_1E5 = 30000
NO_NAME = 0xFFFF

POI_SERVICE_AREA = 1
POI_TOLL_BOOTH = 2
POI_HIGHWAY_EXIT = 3
POI_TRAFFIC_SIGNAL = 4

# Turn lane bitmask
TM_LEFT = 0x01
TM_STRAIGHT = 0x02
TM_RIGHT = 0x04
TM_UTURN = 0x08
TM_SLIGHT_LEFT = 0x10
TM_SLIGHT_RIGHT = 0x20


def parse_lanes_int(val: str) -> int:
    if not val:
        return 0
    m = re.search(r"(\d+)", val)
    if not m:
        return 0
    n = int(m.group(1))
    return n if 1 <= n <= 12 else 0


def parse_maxspeed5(val: str) -> int:
    if not val:
        return 0
    m = re.search(r"(\d+)", val)
    if not m:
        return 0
    spd = int(m.group(1))
    if spd < 20 or spd > 150:
        return 0
    return min(255, max(1, round(spd / 5.0)))


def parse_turn_lanes(val: str) -> bytes:
    if not val:
        return b""
    slots = val.split("|")
    if not slots or len(slots) > 8:
        return b""
    out = bytearray()
    any_dir = False
    for slot in slots:
        mask = 0
        for tok in slot.strip().lower().split(";"):
            t = tok.strip()
            if not t or t == "none" or t == "through":
                mask |= TM_STRAIGHT
            elif t == "left" or t == "sharp_left":
                mask |= TM_LEFT
            elif t == "right" or t == "sharp_right":
                mask |= TM_RIGHT
            elif t == "reverse":
                mask |= TM_UTURN
            elif t in ("slight_left", "merge_to_left"):
                mask |= TM_SLIGHT_LEFT
            elif t in ("slight_right", "merge_to_right"):
                mask |= TM_SLIGHT_RIGHT
        if mask == 0:
            mask = TM_STRAIGHT
        if mask != TM_STRAIGHT:
            any_dir = True
        out.append(mask)
    return bytes(out) if any_dir else b""


def truncate_utf8(s: str, max_bytes: int = 36) -> str:
    s = s.strip()
    if not s:
        return ""
    b = s.encode("utf-8")
    if len(b) <= max_bytes:
        return s
    while s and len(s.encode("utf-8")) > max_bytes:
        s = s[:-1]
    return s.strip()


def build_road_display_name(tags) -> str:
    name = (tags.get("name:zh") or tags.get("name") or "").strip()
    ref_raw = (tags.get("ref") or "").strip()
    ref = ref_raw.split(";")[0].split("/")[0].strip() if ref_raw else ""
    if ref and len(ref) > 10:
        ref = ""
    if ref and name:
        if ref in name:
            return truncate_utf8(name, 36)
        return truncate_utf8(f"{ref} {name}", 36)
    return truncate_utf8(name or ref, 36)


def build_exit_display_name(tags) -> str:
    ref = (tags.get("ref") or "").strip().split(";")[0].strip()
    name = (tags.get("name:zh") or tags.get("name") or tags.get("exit_to") or "").strip()
    if ref and name and ref not in name:
        return truncate_utf8(f"{ref} {name}", 36)
    return truncate_utf8(name or ref, 36)


def point_seg_dist_m(px, py, ax, ay, bx, by, cos_lat):
    dx = (bx - ax) * cos_lat * 111320.0
    dy = (by - ay) * 111320.0
    pxm = (px - ax) * cos_lat * 111320.0
    pym = (py - ay) * 111320.0
    len2 = dx * dx + dy * dy
    if len2 <= 1e-6:
        return math.hypot(pxm, pym)
    t = max(0.0, min(1.0, (pxm * dx + pym * dy) / len2))
    return math.hypot(pxm - t * dx, pym - t * dy)


def simplify_rdp(pts, tol_m):
    if len(pts) <= 2:
        return pts
    cos_lat = math.cos(math.radians(pts[0][0]))
    stack = [(0, len(pts) - 1)]
    keep = [False] * len(pts)
    keep[0] = True
    keep[-1] = True
    while stack:
        i0, i1 = stack.pop()
        if i1 - i0 <= 1:
            continue
        ay, ax = pts[i0]
        by, bx = pts[i1]
        best_d = -1.0
        best_i = -1
        for i in range(i0 + 1, i1):
            py, px = pts[i]
            d = point_seg_dist_m(px, py, ax, ay, bx, by, cos_lat)
            if d > best_d:
                best_d = d
                best_i = i
        if best_d > tol_m and best_i > 0:
            keep[best_i] = True
            stack.append((i0, best_i))
            stack.append((best_i, i1))
    return [p for p, k in zip(pts, keep) if k]


def split_large_deltas(pts_int):
    chunks = []
    cur = [pts_int[0]]
    for pt in pts_int[1:]:
        dlat = pt[0] - cur[-1][0]
        dlon = pt[1] - cur[-1][1]
        if abs(dlat) > MAX_DELTA_1E5 or abs(dlon) > MAX_DELTA_1E5:
            if len(cur) >= 2:
                chunks.append(cur)
            cur = [pt]
        else:
            cur.append(pt)
    if len(cur) >= 2:
        chunks.append(cur)
    return chunks


def tile_key(lat: float, lon: float) -> int:
    li = math.floor((lat + 90.0) * GRID_SCALE)
    lj = math.floor((lon + 180.0) * GRID_SCALE)
    return ((li & 0xFFFF) << 16) | (lj & 0xFFFF)


class OfflineMapV2Extractor(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        # tileKey -> list of way tuples (flags, lanes_byte, maxspeed5, name, fwd_turns, bwd_turns, pts_int)
        self.tile_ways = defaultdict(list)
        # tileKey -> list of poi tuples (poi_type, qlat, qlon, name)
        self.tile_pois = defaultdict(list)
        self.seen_sapa_cells = set()
        self.seen_toll_cells = set()
        self.seen_sig_cells = set()
        self.way_count = 0
        self.class_counts = defaultdict(int)
        self.poi_counts = defaultdict(int)
        self.total_pts = 0
        self.tunnel_ways = 0
        self.bridge_ways = 0
        self.turn_lane_ways = 0

    def _add_poi(self, poi_type: int, lat: float, lon: float, name: str):
        if not (-60.0 <= lat <= 70.0 and 60.0 <= lon <= 150.0):
            return
        qlat = int(round(lat * 1e5))
        qlon = int(round(lon * 1e5))
        # Spatial deduplication so multi-booth toll plazas / dual-node signals don't bloat tiles
        if poi_type == POI_SERVICE_AREA:
            cell = (qlat // 350, qlon // 350, name[:8])
            if cell in self.seen_sapa_cells:
                return
            self.seen_sapa_cells.add(cell)
        elif poi_type == POI_TOLL_BOOTH:
            cell = (qlat // 150, qlon // 150)
            if cell in self.seen_toll_cells:
                return
            self.seen_toll_cells.add(cell)
        elif poi_type == POI_TRAFFIC_SIGNAL:
            cell = (qlat // 55, qlon // 55)
            if cell in self.seen_sig_cells:
                return
            self.seen_sig_cells.add(cell)

        tk = tile_key(lat, lon)
        self.tile_pois[tk].append((poi_type, qlat, qlon, name))
        self.poi_counts[poi_type] += 1

    def node(self, n):
        if not n.tags or not n.location.valid():
            return
        hw = n.tags.get("highway")
        barrier = n.tags.get("barrier")
        if hw == "traffic_signals":
            self._add_poi(POI_TRAFFIC_SIGNAL, n.location.lat, n.location.lon, "")
        elif hw == "motorway_junction":
            self._add_poi(POI_HIGHWAY_EXIT, n.location.lat, n.location.lon, build_exit_display_name(n.tags))
        elif hw in ("services", "rest_area"):
            nm = truncate_utf8(n.tags.get("name:zh") or n.tags.get("name") or ("服务区" if hw == "services" else "停车区"), 36)
            self._add_poi(POI_SERVICE_AREA, n.location.lat, n.location.lon, nm)
        elif barrier == "toll_booth":
            nm = truncate_utf8(n.tags.get("name:zh") or n.tags.get("name") or "收费站", 36)
            self._add_poi(POI_TOLL_BOOTH, n.location.lat, n.location.lon, nm)

    def way(self, w):
        if not w.tags:
            return
        hw = w.tags.get("highway")
        barrier = w.tags.get("barrier")

        # Handle polygon service areas & toll plazas (very common in China OSM!)
        if hw in ("services", "rest_area") or barrier == "toll_booth":
            pts = [(n.location.lat, n.location.lon) for n in w.nodes if n.location.valid()]
            if pts:
                clat = sum(p[0] for p in pts) / len(pts)
                clon = sum(p[1] for p in pts) / len(pts)
                if hw in ("services", "rest_area"):
                    nm = truncate_utf8(w.tags.get("name:zh") or w.tags.get("name") or ("服务区" if hw == "services" else "停车区"), 36)
                    self._add_poi(POI_SERVICE_AREA, clat, clon, nm)
                else:
                    nm = truncate_utf8(w.tags.get("name:zh") or w.tags.get("name") or "收费站", 36)
                    self._add_poi(POI_TOLL_BOOTH, clat, clon, nm)
            return

        if not hw:
            return
        rc = ROAD_CLASS_MAP.get(hw)
        if rc is None:
            return

        lanes_raw = parse_lanes_int(w.tags.get("lanes", ""))
        fwd_raw = parse_lanes_int(w.tags.get("lanes:forward", ""))
        bwd_raw = parse_lanes_int(w.tags.get("lanes:backward", ""))
        has_lanes = (lanes_raw > 0 or fwd_raw > 0 or bwd_raw > 0)

        tunnel_tag = w.tags.get("tunnel", "no").lower()
        is_tunnel = tunnel_tag not in ("no", "false", "")
        bridge_tag = w.tags.get("bridge", "no").lower()
        layer_str = w.tags.get("layer", "0")
        try:
            layer_val = int(layer_str)
        except ValueError:
            layer_val = 0
        is_bridge = (not is_tunnel) and (bridge_tag not in ("no", "false", "") or layer_val >= 1)

        # Turn lanes
        fwd_turns = parse_turn_lanes(w.tags.get("turn:lanes:forward", ""))
        bwd_turns = parse_turn_lanes(w.tags.get("turn:lanes:backward", ""))
        all_turns = parse_turn_lanes(w.tags.get("turn:lanes", ""))

        # Filter secondary strictly to keep DB lean; keep all motorway/trunk geometry for unbroken tracing!
        if rc == 6 and not (has_lanes or is_tunnel or fwd_turns or bwd_turns or all_turns):
            return
        if rc == 5 and not (has_lanes or is_tunnel or is_bridge or fwd_turns or bwd_turns or all_turns or w.tags.get("maxspeed") or w.tags.get("name")):
            return

        oneway_tag = w.tags.get("oneway", "").lower()
        is_oneway = (oneway_tag in ("yes", "1", "true")) or (rc in (1, 2) and oneway_tag != "no")
        is_reverse = (oneway_tag == "-1")

        if has_lanes:
            if is_reverse:
                fwd = 0
                bwd = bwd_raw if bwd_raw > 0 else lanes_raw
            elif is_oneway:
                fwd = fwd_raw if fwd_raw > 0 else lanes_raw
                bwd = 0
            else:
                if fwd_raw > 0 or bwd_raw > 0:
                    fwd = fwd_raw if fwd_raw > 0 else max(1, lanes_raw - bwd_raw)
                    bwd = bwd_raw if bwd_raw > 0 else max(1, lanes_raw - fwd_raw)
                else:
                    fwd = (lanes_raw + 1) // 2
                    bwd = max(1, lanes_raw // 2)
        else:
            fwd = 0
            bwd = 0

        fwd = min(8, max(0, fwd))
        bwd = min(8, max(0, bwd))

        if all_turns and not fwd_turns and not bwd_turns:
            if is_reverse:
                bwd_turns = all_turns
            else:
                fwd_turns = all_turns

        pts = []
        for n in w.nodes:
            if n.location.valid():
                pts.append((n.location.lat, n.location.lon))
        if len(pts) < 2:
            return

        # Finer 4m tolerance for highways/ramps/trunks; 6m for primary/secondary
        tol = SIMPLIFY_TOL_M if rc <= 4 else 6.0
        pts = simplify_rdp(pts, tol)
        if len(pts) < 2:
            return

        pts_int = []
        for lat, lon in pts:
            qlat = int(round(lat * 1e5))
            qlon = int(round(lon * 1e5))
            if not pts_int or pts_int[-1][0] != qlat or pts_int[-1][1] != qlon:
                pts_int.append((qlat, qlon))
        if len(pts_int) < 2:
            return

        has_emergency = (rc == 1) and (not is_tunnel) and (not is_bridge)
        has_turns = bool(fwd_turns or bwd_turns)
        flags = (
            (rc & 0x07)
            | ((1 if (is_oneway or is_reverse) else 0) << 3)
            | ((1 if has_emergency else 0) << 4)
            | ((1 if is_tunnel else 0) << 5)
            | ((1 if is_bridge else 0) << 6)
            | ((1 if has_turns else 0) << 7)
        )
        lanes_byte = ((fwd & 0x0F) << 4) | (bwd & 0x0F)
        maxspeed5 = parse_maxspeed5(w.tags.get("maxspeed", ""))
        name = build_road_display_name(w.tags)

        if is_tunnel:
            self.tunnel_ways += 1
        if is_bridge:
            self.bridge_ways += 1
        if has_turns:
            self.turn_lane_ways += 1

        for chunk in split_large_deltas(pts_int):
            min_lat = min(p[0] for p in chunk) / 1e5
            max_lat = max(p[0] for p in chunk) / 1e5
            min_lon = min(p[1] for p in chunk) / 1e5
            max_lon = max(p[1] for p in chunk) / 1e5
            lat_i0 = math.floor((min_lat + 90.0) * GRID_SCALE)
            lat_i1 = math.floor((max_lat + 90.0) * GRID_SCALE)
            lon_i0 = math.floor((min_lon + 180.0) * GRID_SCALE)
            lon_i1 = math.floor((max_lon + 180.0) * GRID_SCALE)

            rec = (flags, lanes_byte, maxspeed5, name, fwd_turns, bwd_turns, chunk)
            for li in range(lat_i0, lat_i1 + 1):
                for lj in range(lon_i0, lon_i1 + 1):
                    tk = ((li & 0xFFFF) << 16) | (lj & 0xFFFF)
                    self.tile_ways[tk].append(rec)

            self.way_count += 1
            self.class_counts[hw] += 1
            self.total_pts += len(chunk)


def write_binary_db_v2(tile_ways: dict, tile_pois: dict, out_path: Path):
    all_keys = sorted(set(tile_ways.keys()) | set(tile_pois.keys()))
    compressed_tiles = []

    for k in all_keys:
        ways = tile_ways.get(k, [])
        pois = tile_pois.get(k, [])
        if len(ways) > 65535:
            ways = ways[:65535]
        if len(pois) > 65535:
            pois = pois[:65535]

        # Build deduplicated per-tile UTF-8 string dictionary
        str_map = {}
        str_list = []

        def intern_str(s: str) -> int:
            if not s:
                return NO_NAME
            idx = str_map.get(s)
            if idx is not None:
                return idx
            if len(str_list) >= 65534:
                return NO_NAME
            idx = len(str_list)
            str_map[s] = idx
            str_list.append(s.encode("utf-8")[:255])
            return idx

        way_name_idxs = [intern_str(w[3]) for w in ways]
        poi_name_idxs = [intern_str(p[3]) for p in pois]

        raw = bytearray()
        # 1. String Table
        raw.extend(struct.pack("<H", len(str_list)))
        for sb in str_list:
            raw.append(len(sb))
            raw.extend(sb)

        # 2. Ways
        raw.extend(struct.pack("<H", len(ways)))
        for (flags, lanes_byte, maxspeed5, _name, fwd_turns, bwd_turns, chunk), nidx in zip(ways, way_name_idxs):
            raw.extend(struct.pack("<BBBH", flags, lanes_byte, maxspeed5, nidx))
            if flags & 0x80:
                raw.append(len(fwd_turns))
                raw.extend(fwd_turns)
                raw.append(len(bwd_turns))
                raw.extend(bwd_turns)
            raw.extend(struct.pack("<Hii", len(chunk), chunk[0][0], chunk[0][1]))
            prev_lat, prev_lon = chunk[0]
            for qlat, qlon in chunk[1:]:
                raw.extend(struct.pack("<hh", qlat - prev_lat, qlon - prev_lon))
                prev_lat, prev_lon = qlat, qlon

        # 3. POIs
        raw.extend(struct.pack("<H", len(pois)))
        for (poi_type, qlat, qlon, _name), nidx in zip(pois, poi_name_idxs):
            raw.extend(struct.pack("<BiiH", poi_type, qlat, qlon, nidx))

        comp = zlib.compress(bytes(raw), level=9)
        compressed_tiles.append((k, comp))

    header_size = 12
    index_size = len(compressed_tiles) * 12
    cur_offset = header_size + index_size

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with out_path.open("wb") as f:
        f.write(struct.pack("<4sHHI", b"CNLN", 2, GRID_SCALE, len(compressed_tiles)))
        for k, comp in compressed_tiles:
            f.write(struct.pack("<III", k, cur_offset, len(comp)))
            cur_offset += len(comp)
        for _, comp in compressed_tiles:
            f.write(comp)

    return out_path.stat().st_size, len(compressed_tiles)


def main():
    parser = argparse.ArgumentParser(description="Build compact offline China map engine V2 (CNLN v2)")
    parser.add_argument("--pbf", required=True, help="Path to china-latest.osm.pbf")
    parser.add_argument("--out", required=True, help="Output path for china_lanes.bin")
    args = parser.parse_args()

    t0 = time.time()
    print(f"[1/2] Parsing {args.pbf} (V2 C++ KeyFilter: 4m geometry + names + tunnel/bridge + turn:lanes + POIs) ...", flush=True)
    extractor = OfflineMapV2Extractor()
    fp = (
        osmium.FileProcessor(args.pbf)
        .with_locations("flex_mem")
        .with_filter(osmium.filter.EmptyTagFilter())
        .with_filter(osmium.filter.KeyFilter("highway", "barrier"))
    )
    seen_objs = 0
    for obj in fp:
        if obj.is_node():
            extractor.node(obj)
        elif obj.is_way():
            extractor.way(obj)
        seen_objs += 1
        if seen_objs % 500_000 == 0:
            print(f"      ... processed {seen_objs:,} filtered objs ({extractor.way_count:,} ways, {sum(extractor.poi_counts.values()):,} POIs) in {time.time() - t0:.1f}s", flush=True)
    t1 = time.time()
    print(f"      Parsed in {t1 - t0:.1f}s: {extractor.way_count:,} ways, {extractor.total_pts:,} vertices", flush=True)
    for hw, cnt in sorted(extractor.class_counts.items()):
        print(f"        - {hw}: {cnt:,}", flush=True)
    print(f"        - tunnels: {extractor.tunnel_ways:,}, bridges: {extractor.bridge_ways:,}, turn:lanes: {extractor.turn_lane_ways:,}", flush=True)
    poi_labels = {1: "service_areas", 2: "toll_booths", 3: "highway_exits", 4: "traffic_signals"}
    for pt, cnt in sorted(extractor.poi_counts.items()):
        print(f"        - POI {poi_labels.get(pt, pt)}: {cnt:,}", flush=True)

    print(f"[2/2] Writing CNLN v2 tile DB to {args.out} ...", flush=True)
    size_bytes, tile_count = write_binary_db_v2(extractor.tile_ways, extractor.tile_pois, Path(args.out))
    t2 = time.time()
    print(f"DONE in {t2 - t0:.1f}s: {tile_count:,} tiles, {size_bytes / (1024 * 1024):.2f} MB ({size_bytes:,} bytes)", flush=True)


if __name__ == "__main__":
    main()
