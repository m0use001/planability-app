"""M2 海选：拉五壳 HF safetensors 权重（hf-mirror 端点，HF 官网本机超时实踩）。

壳表（计划 §4 + hf-mirror 实测定位 2026-12-11）：
  spark-x2.6-1.7b  XHToken/Spark-X2.6-1.7B        Spark2_5ForCausalLM（auto_map 远程代码）
  lfm2.5-2.6b      LiquidAI/LFM2.5-2.6B           LFM Open License，海选跑、商用前过审
  granite-4.0-micro ibm-granite/granite-4.0-micro hybrid Mamba2
  rwkv7-g1k-2.9b   RWKV/RWKV7-G1k-2.9B-20260930  RWKV7（Goose 系）
  lfm3-1.7b        LiquidAI/LFM3-1.7B             保底壳（M0 尽调全面最优）

用法:
  python fetch_shells.py --shell spark-x2.6-1.7b        # 单壳
  python fetch_shells.py --shell spark-x2.6-1.7b lfm3-1.7b   # 多壳
  python fetch_shells.py --all                          # 全五壳

产出: tmp/hfshells/<壳名>/（HF 目录结构，可直接 AutoModelForCausalLM.from_pretrained）
安全: 下载物=untrusted；remote code 执行前需 shell config auto_map 人工过目。
"""
import argparse
from pathlib import Path

SHELLS = {
    "spark-x2.6-1.7b": "XHToken/Spark-X2.6-1.7B",
    "lfm2.5-2.6b": "LiquidAI/LFM2.5-2.6B",
    "granite-4.0-micro": "ibm-granite/granite-4.0-micro",
    # 真 hybrid（36 mamba + 4 attn）——micro 是 40 层纯 attention，勿混
    # （12-11 agentA 外部摸查 §0 抓出：两者 model_type 同名 granitemoehybrid）
    "granite-4.0-h-micro": "ibm-granite/granite-4.0-h-micro",
    "rwkv7-g1k-2.9b": "RWKV/RWKV7-G1k-2.9B-20260930",
    "lfm3-1.7b": "LiquidAI/LFM3-1.7B",
}
# 只拿训练必需件：社区量化件（*.gguf/*.pth/onnx）与杂项全跳过
IGNORE = ["*.gguf", "*.pth", "*.onnx", "*.msgpack", "*.h5", "*.ot",
          "*.bin", "original/*", "*.md", "LICENSE*", "README*",
          "*.pdf", "*.png", "*.jpg"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--shell", nargs="+", required=True)
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--dest", default=r"D:\◆\Planability\tmp\hfshells")
    args = ap.parse_args()

    from huggingface_hub import snapshot_download

    names = list(SHELLS) if args.all else args.shell
    for name in names:
        if name not in SHELLS:
            raise SystemExit(f"未知壳: {name}（可选: {list(SHELLS)}")
        repo = SHELLS[name]
        dest = str(Path(args.dest) / name)
        print(f"[fetch] {name} <- {repo}", flush=True)
        snapshot_download(
            repo_id=repo, local_dir=dest, endpoint="https://hf-mirror.com",
            ignore_patterns=IGNORE, max_workers=4,
        )
        print(f"[fetch] {name} done -> {dest}", flush=True)


if __name__ == "__main__":
    main()