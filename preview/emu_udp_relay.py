#!/usr/bin/env python3
"""
Mac LAN -> Android Emulator UDP 实时转发器。

Android 模拟器运行在 NAT (10.0.2.15) 后，无法直接收到局域网里 C3 的 UDP 广播 (7705 / 4210)。
本脚本监听 Mac 局域网上的 UDP 7705（carrot_man 遥测与发现）和 4210（amap_navi OpState 发现），
并通过 `adb emu redir` 转发端口把真实 C3 广播包原封不动送进模拟器，零伪造数据。
"""
import socket
import sys
import threading
import time

PORTS = [7705, 4210]
C3_FILTER_PREFIX = "192.168."


def relay_port(port: int) -> None:
    rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if hasattr(socket, "SO_REUSEPORT"):
        rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
    rx.bind(("0.0.0.0", port))
    tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    forwarded = 0
    last_log = 0.0
    print(f"[emu-udp-relay] listening 0.0.0.0:{port} -> 127.0.0.1:{port}", flush=True)
    while True:
        data, addr = rx.recvfrom(65535)
        src_ip = addr[0]
        # 避免回环转发自己发向 127.0.0.1 的包
        if src_ip == "127.0.0.1":
            continue
        if C3_FILTER_PREFIX and not src_ip.startswith(C3_FILTER_PREFIX):
            continue
        try:
            tx.sendto(data, ("127.0.0.1", port))
            forwarded += 1
            now = time.time()
            if forwarded == 1 or now - last_log > 30.0:
                print(
                    f"[emu-udp-relay] port {port}: {src_ip}:{addr[1]} -> emulator ({len(data)}B, total={forwarded})",
                    flush=True,
                )
                last_log = now
        except OSError as exc:
            print(f"[emu-udp-relay] port {port} send err: {exc}", flush=True)


def main() -> None:
    threads = []
    for p in PORTS:
        t = threading.Thread(target=relay_port, args=(p,), daemon=True)
        t.start()
        threads.append(t)
    try:
        while True:
            time.sleep(5)
    except KeyboardInterrupt:
        sys.exit(0)


if __name__ == "__main__":
    main()
