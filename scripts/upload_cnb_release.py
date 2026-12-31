#!/usr/bin/env python3
"""
Upload AmapNavi SR APK / IPA release assets to CNB.cool for fast China CDN OTA downloads.

Usage:
  python3 scripts/upload_cnb_release.py \
    --tag v1.5.31 --name "V1.5.31" \
    --asset "AmapNavi-SR-V1.5.31.apk=app/release/AmapNavi-SR-V1.5.31-空Key.apk" \
    --asset "AmapNavi-SR-iOS-V1.5.31-unsigned.ipa=ios/build/AmapNaviSR-V1.5.31-unsigned.ipa"

Token resolution order:
  1. --token argument
  2. CNB_TOKEN environment variable
  3. ~/.cnb_token file
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

DEFAULT_REPO = "yuzucheng/amapnavi-sr"
API_BASE = "https://api.cnb.cool"


def resolve_token(cli_token: str) -> str:
  if cli_token.strip():
    return cli_token.strip()
  env_tok = os.environ.get("CNB_TOKEN", "").strip()
  if env_tok:
    return env_tok
  tok_file = Path.home() / ".cnb_token"
  if tok_file.is_file():
    tok = tok_file.read_text(encoding="utf-8").strip()
    if tok:
      return tok
  raise SystemExit("未找到 CNB 访问令牌：请设置环境变量 CNB_TOKEN 或写入 ~/.cnb_token")


def api_json(method: str, url: str, token: str, payload: dict | None = None) -> tuple[int, dict]:
  headers = {
    "Authorization": f"Bearer {token}",
    "Accept": "application/json",
  }
  data = None
  if payload is not None:
    data = json.dumps(payload).encode("utf-8")
    headers["Content-Type"] = "application/json"
  req = urllib.request.Request(url, data=data, headers=headers, method=method)
  try:
    with urllib.request.urlopen(req, timeout=30) as resp:
      body = resp.read().decode("utf-8", "ignore")
      return resp.status, (json.loads(body) if body.strip() else {})
  except urllib.error.HTTPError as e:
    body = e.read().decode("utf-8", "ignore")
    try:
      parsed = json.loads(body) if body.strip() else {"raw": body}
    except Exception:
      parsed = {"raw": body}
    return e.code, parsed


def ensure_release(repo: str, tag: str, name: str, body: str, target_commitish: str, token: str) -> str:
  tag_url = f"{API_BASE}/{repo}/-/releases/tags/{urllib.parse.quote(tag, safe='')}"
  code, data = api_json("GET", tag_url, token)
  if code == 200 and data.get("id"):
    print(f"复用已有 Release: {tag} (id={data['id']})")
    return str(data["id"])

  create_url = f"{API_BASE}/{repo}/-/releases"
  code, data = api_json("POST", create_url, token, {
    "tag_name": tag,
    "target_commitish": target_commitish,
    "name": name or tag,
    "body": body or f"AmapNavi SR {tag}",
    "draft": False,
    "prerelease": False,
  })
  if code not in (200, 201) or not data.get("id"):
    raise RuntimeError(f"创建 CNB Release 失败 (HTTP {code}): {data}")
  print(f"已创建 Release: {tag} (id={data['id']})")
  return str(data["id"])


def upload_asset(repo: str, release_id: str, tag: str, asset_name: str, local_path: Path, token: str) -> str:
  if not local_path.is_file():
    raise RuntimeError(f"找不到本地文件: {local_path}")
  size = local_path.stat().st_size
  req_url = f"{API_BASE}/{repo}/-/releases/{release_id}/asset-upload-url"
  code, data = api_json("POST", req_url, token, {
    "asset_name": asset_name,
    "name": asset_name,
    "size": size,
    "overwrite": True,
  })
  if code not in (200, 201) or not data.get("upload_url"):
    raise RuntimeError(f"获取上传地址失败 (HTTP {code}): {data}")

  upload_url = data["upload_url"]
  verify_url = data.get("verify_url", "")
  print(f"正在上传 {asset_name} ({size / (1024 * 1024):.1f} MB) -> CNB COS...")
  subprocess.run(
    ["curl", "-fSL", "--progress-bar", "-X", "PUT", "-T", str(local_path), upload_url],
    check=True,
  )

  if verify_url:
    sep = "&" if "?" in verify_url else "?"
    v_url = verify_url if "ttl=" in verify_url else f"{verify_url}{sep}ttl=0"
    v_code, v_data = api_json("POST", v_url, token)
    if v_code not in (200, 201, 204):
      raise RuntimeError(f"确认附件上传失败 (HTTP {v_code}): {v_data}")

  download_url = f"https://cnb.cool/{repo}/-/releases/download/{tag}/{urllib.parse.quote(asset_name)}"
  print(f"上传完成: {download_url}")
  return download_url


def main():
  parser = argparse.ArgumentParser(description="Upload APK/IPA assets to CNB.cool Releases")
  parser.add_argument("--repo", default=DEFAULT_REPO)
  parser.add_argument("--tag", required=True)
  parser.add_argument("--name", default="")
  parser.add_argument("--body", default="")
  parser.add_argument("--target", default="main")
  parser.add_argument("--token", default="")
  parser.add_argument("--asset", action="append", required=True, help="格式: remote_name=local_path")
  args = parser.parse_args()

  token = resolve_token(args.token)
  release_id = ensure_release(args.repo, args.tag, args.name, args.body, args.target, token)

  urls = {}
  for spec in args.asset:
    if "=" not in spec:
      p = Path(spec)
      rname, lpath = p.name, p
    else:
      rname, lpath_s = spec.split("=", 1)
      lpath = Path(lpath_s)
    urls[rname] = upload_asset(args.repo, release_id, args.tag, rname, lpath, token)

  print("\n=== CNB_RELEASE_URLS ===")
  print(json.dumps(urls, ensure_ascii=False, indent=2))


if __name__ == "__main__":
  main()
