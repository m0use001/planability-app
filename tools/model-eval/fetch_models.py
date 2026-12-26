#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""下载端侧评测用的 GGUF（ModelScope 固定仓库，不接受任意 URL）。

默认只下三款必下模型；Spark-4B 与 MiniCPM5-15B 需显式 --only。
下载到 tmp/local-models/（已 gitignore），校验官方 size + sha256，生成 manifest.json。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from run_eval import _opener, validate_url

BASE = "https://modelscope.cn/models"

MODELS = {
    "lfm3": {
        "repo": "LiquidAI/LFM3-1.7B-GGUF",
        "file": "LFM3-1.7B-Q4_K_M.gguf",
        "size": 1099627808,
        "sha256": "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4",
        "default": True,
        "note": "端侧首选：256K 上下文、1GB 级",
    },
    "spark17": {
        "repo": "XHToken/Spark-X2.6-1.7B-GGUF",
        "file": "Spark-X2.6-1.7B-Q4_K_M.gguf",
        "size": 1768720512,
        "sha256": "7abd9859c10924be3c583945456fa9b25d0569484876105a7b7376f7938fffb7",
        "default": True,
        "note": "中文/工具调用；1M 架构",
    },
    "minicpm5_2b": {
        "repo": "OpenBMB/MiniCPM5-2B-GGUF",
        "file": "MiniCPM5-2B-Q4_K_M.gguf",
        "size": 1561318368,
        "sha256": "ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd",
        "default": True,
        "note": "综合质量；128K 上下文",
    },
    "spark4b": {
        "repo": "XHToken/Spark-X2.6-4B-GGUF",
        "file": "Spark-X2.6-4B-Q4_K_M.gguf",
        "size": 3543441312,
        "sha256": "91cb2811aebb47ac916aa619d27d4cdd7f4143106b7917accb8ead4cd7f5cbd9",
        "default": False,
        "note": "4B 质量档；手机建议 32K 内（默认不下载）",
    },
    "minicpm5_15b": {
        "repo": "OpenBMB/MiniCPM5-15B-A2.5B-GGUF",
        "file": "MiniCPM5-15B-A2.5B-Q4_K_M.gguf",
        "size": 9115883936,
        "sha256": "",  # 9GB 实验档；下载后自动计算，不预置
        "default": False,
        "note": "实验：15B/2.5B MoE，需 llama.cpp b12847+；8.5GB > PLK110 可用内存",
    },
    "minicpm5_15b_q3": {
        "repo": "OpenBMB/MiniCPM5-15B-A2.5B-Q3_gud-LCO-GGUF",
        "file": "MiniCPM5-15B-A2_5B-Q3_gud-LCO.gguf",
        "size": 6819610624,
        "sha256": "eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17",
        "default": False,
        "note": "实验：LCO repack，官方明确需要 llama.cpp-omni，stock/GenieX 不能加载",
    },
}


def sha256_of(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(8 * 1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def download(url: str, dest: Path, expected: int) -> None:
    """续传到目标文件；URL 固定来自 MODELS 白名单，且每次请求前校验公网地址。"""
    for attempt in range(4):
        existing = dest.stat().st_size if dest.exists() else 0
        if existing >= expected:
            return
        headers = {}
        if existing > 0:
            headers["Range"] = f"bytes={existing}-"
        req = urllib.request.Request(url, headers=headers)
        validate_url(req.full_url, allow_local=False)
        try:
            with _opener.open(req, timeout=180) as resp:
                append = resp.status == 206 and existing > 0
                mode = "ab" if append else "wb"
                done = existing if append else 0
                with dest.open(mode) as f:
                    last = time.time()
                    while True:
                        chunk = resp.read(4 * 1024 * 1024)
                        if not chunk:
                            break
                        f.write(chunk)
                        done += len(chunk)
                        if time.time() - last > 10:
                            print(f"   {done / 1e9:.2f}/{expected / 1e9:.2f}GB", flush=True)
                            last = time.time()
        except urllib.error.HTTPError as e:
            if e.code in (416, 200):
                # 服务器不支持 Range 或区间不合法：从头来
                dest.unlink(missing_ok=True)
            else:
                print(f"   HTTP {e.code}（第 {attempt + 1} 次）", file=sys.stderr)
        except Exception as e:
            print(f"   {type(e).__name__}: {e}（第 {attempt + 1} 次）", file=sys.stderr)
        time.sleep(2)
    if not dest.exists() or dest.stat().st_size != expected:
        raise RuntimeError(f"下载未完成: {dest} {dest.stat().st_size if dest.exists() else 0}/{expected}")


def main() -> int:
    ap = argparse.ArgumentParser(description="下载端侧评测 GGUF（ModelScope 白名单）")
    ap.add_argument("--out", default="tmp/local-models")
    ap.add_argument("--only", nargs="*", choices=sorted(MODELS),
                    help="指定模型 key；缺省=三款必下")
    ap.add_argument("--all", action="store_true", help="下载全部（含 4B/15B）")
    ap.add_argument("--verify-only", action="store_true")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    if args.only:
        keys = args.only
    elif args.all:
        keys = list(MODELS)
    else:
        keys = [k for k, v in MODELS.items() if v["default"]]

    manifest = []
    for key in keys:
        info = MODELS[key]  # 只允许白名单 key，URL 不接受外部输入
        dest = out / info["file"]
        url = f"{BASE}/{info['repo']}/resolve/master/{info['file']}?download=true"
        expected = info["size"]
        print(f"== {key}: {info['repo']} / {info['file']} ({expected / 1e9:.2f}GB)")
        if not args.verify_only:
            if dest.exists() and dest.stat().st_size == expected:
                print("   已存在，跳过下载")
            else:
                download(url, dest, expected)
        actual = dest.stat().st_size if dest.exists() else 0
        ok = actual == expected
        sha = ""
        if ok:
            print("   校验 sha256…")
            sha = sha256_of(dest)
            if info["sha256"]:
                ok = sha == info["sha256"]
        print(f"   {'✓' if ok else '✗'} size={actual} sha256={sha or '-'}")
        manifest.append({
            "key": key,
            "repo": info["repo"],
            "file": info["file"],
            "path": str(dest.resolve()),
            "size": actual,
            "size_ok": actual == expected,
            "sha256": sha,
            "sha256_ok": (sha == info["sha256"]) if info["sha256"] else None,
            "note": info["note"],
        })

    (out / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"\nmanifest: {out / 'manifest.json'}")
    return 0 if all(m["size_ok"] for m in manifest) else 1


if __name__ == "__main__":
    sys.exit(main())
