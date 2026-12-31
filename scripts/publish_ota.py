#!/usr/bin/env python3
"""
AmapNavi SR OTA 发布脚本

功能：
  1. 读取 app/build.gradle 中的 versionName / versionCode（支持 --bump 按十进一自动递增，如 1.5.09 -> 1.5.10）
  2. 计算 release APK 的 SHA-256 与精确字节数，生成 version.json
  3. 使用 scp/ssh 原子上传 APK 与 version.json 到服务器静态目录，并验证 HTTPS 可访问

示例：
  python3 scripts/publish_ota.py --changelog "1. 新增云端 OTA 自动更新" --upload
  python3 scripts/publish_ota.py --bump   # 仅将 build.gradle 递增至下一十进制版本（不上传）
"""

import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GRADLE_FILE = ROOT / "app" / "build.gradle"
DEFAULT_BASE_URL = "https://carkeyai.cn/srv/amapnavi"
DEFAULT_REMOTE_DIR = "/opt/carkey/deploy/public/srv/amapnavi"
DEFAULT_CNB_REPO = "yuzucheng/amapnavi-sr"


def next_base10_version(ver: str) -> str:
    cleaned = re.sub(r"[^0-9.].*$", "", ver.strip().lstrip("vV"))
    parts = [int(x) for x in cleaned.split(".") if x.isdigit()]
    if len(parts) == 4 and parts[2] == 0 and 0 <= parts[3] <= 9:
        parts = [parts[0], parts[1], parts[3]]
    major = parts[0] if len(parts) > 0 else 1
    minor = parts[1] if len(parts) > 1 else 0
    patch = (parts[2] if len(parts) > 2 else 0) + 1
    if patch >= 100:
        patch = 0
        minor += 1
    return f"{major}.{minor}.{patch:02d}"


def read_gradle_version():
    text = GRADLE_FILE.read_text(encoding="utf-8")
    m_code = re.search(r"versionCode\s+(\d+)", text)
    m_name = re.search(r'versionName\s+"([^"]+)"', text)
    if not m_code or not m_name:
        raise RuntimeError(f"无法在 {GRADLE_FILE} 中解析 versionCode / versionName")
    return m_name.group(1), int(m_code.group(1))


def bump_gradle_version():
    cur_name, cur_code = read_gradle_version()
    new_name = next_base10_version(cur_name)
    new_code = cur_code + 1
    text = GRADLE_FILE.read_text(encoding="utf-8")
    text = re.sub(r"(versionCode\s+)\d+", rf"\g<1>{new_code}", text, count=1)
    text = re.sub(r'(versionName\s+)"[^"]+"', rf'\g<1>"{new_name}"', text, count=1)
    GRADLE_FILE.write_text(text, encoding="utf-8")
    print(f"已按十进一规则递增版本: {cur_name} ({cur_code}) -> {new_name} ({new_code})")
    return new_name, new_code


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def run_checked(cmd):
    print("+", " ".join(cmd))
    subprocess.run(cmd, check=True)


def main():
    parser = argparse.ArgumentParser(description="Publish AmapNavi SR OTA manifest & APK")
    parser.add_argument("--bump", action="store_true", help="按十进一规则递增 build.gradle 版本号后退出")
    parser.add_argument("--apk", type=str, default="", help="指定 APK 路径，默认使用当前版本的 release APK")
    parser.add_argument("--changelog", type=str, default="", help="本次更新说明")
    parser.add_argument("--force", action="store_true", help="是否标记为强制更新")
    parser.add_argument("--base-url", type=str, default=os.environ.get("AMAPNAVI_OTA_BASE_URL", DEFAULT_BASE_URL))
    parser.add_argument("--ssh-target", type=str, default=os.environ.get("AMAPNAVI_OTA_SSH", ""))
    parser.add_argument("--remote-dir", type=str, default=os.environ.get("AMAPNAVI_OTA_REMOTE_DIR", DEFAULT_REMOTE_DIR))
    parser.add_argument("--upload", action="store_true", help="上传 APK 与 version.json 到服务器/CNB")
    parser.add_argument("--cnb-repo", type=str, default=os.environ.get("AMAPNAVI_CNB_REPO", DEFAULT_CNB_REPO), help="CNB.cool 仓库路径（用于高速 Release 分发）")
    parser.add_argument("--no-cnb", action="store_true", help="跳过 CNB.cool Release 上传，回退到服务器直传 APK")
    parser.add_argument("--manifest-only", action="store_true", help="仅上传 version.json（跳过 APK 上传）")
    parser.add_argument("--out-json", type=str, default="", help="将生成的 version.json 写入本地路径")
    args = parser.parse_args()

    if args.bump:
        bump_gradle_version()
        return

    ver_name, ver_code = read_gradle_version()
    apk_path = Path(args.apk) if args.apk else (ROOT / "app" / "release" / f"AmapNavi-SR-V{ver_name}-空Key.apk")
    if not apk_path.is_file():
        apk_path = ROOT / "app" / "build" / "outputs" / "apk" / "release" / f"AmapNavi-SR-V{ver_name}-空Key.apk"
    if not apk_path.is_file():
        raise SystemExit(f"找不到发布包: {apk_path}\n请先运行 ./gradlew assembleRelease")

    remote_apk_name = f"AmapNavi-SR-V{ver_name}.apk"
    base_url = args.base_url.rstrip("/")
    digest = sha256_file(apk_path)
    size_bytes = apk_path.stat().st_size

    use_cnb = (not args.no_cnb) and bool(args.cnb_repo.strip())
    apk_download_url = (
        f"https://cnb.cool/{args.cnb_repo.strip()}/-/releases/download/v{ver_name}/{remote_apk_name}"
        if use_cnb else f"{base_url}/{remote_apk_name}"
    )

    changelog_text = args.changelog.replace("\\n", "\n") if args.changelog else f"AmapNavi SR V{ver_name} 版本更新"
    manifest = {
        "versionName": ver_name,
        "versionCode": ver_code,
        "apkUrl": apk_download_url,
        "sha256": digest,
        "sizeBytes": size_bytes,
        "changelog": changelog_text,
        "force": bool(args.force),
        "publishedAt": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    manifest_text = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    print(manifest_text)

    if args.out_json:
        Path(args.out_json).write_text(manifest_text, encoding="utf-8")

    if not args.upload:
        return

    if not args.ssh_target:
        raise SystemExit("使用 --upload 时必须指定 --ssh-target（或设置环境变量 AMAPNAVI_OTA_SSH）")

    remote_dir = args.remote_dir.rstrip("/")
    run_checked(["ssh", "-o", "BatchMode=yes", args.ssh_target, f"mkdir -p {remote_dir}"])
    if not args.manifest_only:
        if use_cnb:
            run_checked([
                sys.executable,
                str(ROOT / "scripts" / "upload_cnb_release.py"),
                "--repo", args.cnb_repo.strip(),
                "--tag", f"v{ver_name}",
                "--name", f"AmapNavi SR V{ver_name} (build {ver_code})",
                "--asset", f"{remote_apk_name}={apk_path}",
            ])
        else:
            run_checked(["scp", "-q", str(apk_path), f"{args.ssh_target}:{remote_dir}/{remote_apk_name}.tmp"])
            run_checked(["ssh", "-o", "BatchMode=yes", args.ssh_target, f"chmod 644 {remote_dir}/{remote_apk_name}.tmp && mv -f {remote_dir}/{remote_apk_name}.tmp {remote_dir}/{remote_apk_name}"])

    with tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".json", delete=False) as tf:
        tf.write(manifest_text)
        tmp_manifest = tf.name
    try:
        run_checked(["scp", "-q", tmp_manifest, f"{args.ssh_target}:{remote_dir}/version.json.tmp"])
        run_checked(["ssh", "-o", "BatchMode=yes", args.ssh_target, f"chmod 644 {remote_dir}/version.json.tmp && mv -f {remote_dir}/version.json.tmp {remote_dir}/version.json"])
    finally:
        os.unlink(tmp_manifest)

    check_url = f"{base_url}/version.json"
    with urllib.request.urlopen(check_url, timeout=10) as resp:
        online = json.loads(resp.read().decode("utf-8"))
    if online.get("versionName") != ver_name or online.get("sha256") != digest:
        raise SystemExit(f"线上校验不一致: {online}")
    print(f"OTA 发布成功并验证通过: {check_url} -> V{ver_name} ({size_bytes} bytes)")


if __name__ == "__main__":
    main()
