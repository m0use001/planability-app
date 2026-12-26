"""M2 海选后处理：LoRA adapter 合并回**未量化**的底座，产出 bf16 HF 目录。

GGUF 转换与量化不在此脚本内——按壳修 flags 是常态，训练后手动跑:
  python convert_hf_to_gguf.py tmp/hfmerged/<shell>/ --outfile tmp/gguf/planix-<shell>-bf16.gguf --outtype bf16
  llama-quantize tmp/gguf/planix-<shell>-bf16.gguf tmp/gguf/planix-<shell>-q4_k_m.gguf Q4_K_M

用法: python m2_merge.py --shell lfm3-1.7b              [--trust-remote-code] [--no-verify]
产出: tmp/hfmerged/<shell>/（agentA 三门评测按壳走上面两条命令出 GGUF）

12-13 修正（12-11 的草稿从未运行过）:
- 旧实现在 4bit 量化底座上 merge_and_unload，存出来的是量化参数，不是这里声称的
  fp16 HF 目录，convert_hf_to_gguf 转不了。现在：底座按 bf16 不量化加载再合并。
- 权重 / adapter / 输出三处路径都指向不存在的目录（tools/ 下），实际在 tmp/ 下。
- trust_remote_code 只写了 Spark，漏了 RWKV-7；现在与训练脚本同一集合、同一显式开关。
- 新增 --verify（默认开）：合并后的模型与「底座 + adapter 不合并」在同一输入上的
  logits 必须一致，否则合并就是错的。
"""
import argparse
import os
import sys
from pathlib import Path

# transformers 5.x 加载时默认联网拉优化 kernel（hf.co 本机不可达，12-11 实踩 502）；
# 本地权重齐全，全离线加载（同 m2_lora_select.py）
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

KD = Path(__file__).resolve().parent
HF_ROOT = KD.parent.parent / "tmp" / "hfshells"
ADAPTERS = KD.parent.parent / "tmp" / "kd" / "adapters"
MERGED = KD.parent.parent / "tmp" / "hfmerged"
# 架构未内置、需执行壳自带代码的壳（同 m2_lora_select.REMOTE_CODE；默认拒绝）
REMOTE_CODE = {"spark-x2.6-1.7b", "rwkv7-g1k-2.9b"}
# 模型代码声明的 transformers 版本（同 m2_lora_select.SHELL_TRANSFORMERS）
SHELL_TRANSFORMERS = {"spark-x2.6-1.7b": "4.57.1"}
VERIFY_PROMPT = "用一句话说明什么是机会成本。"
VERIFY_TOL = 0.75      # bf16 合并前后 logits 的最大绝对差上限（logit 量级 ~±20）

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    pass


def _load_base(name, trust, dtype, device):
    from transformers import AutoModelForCausalLM
    return AutoModelForCausalLM.from_pretrained(
        str(HF_ROOT / name), dtype=dtype, trust_remote_code=trust).to(device).eval()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--shell", required=True, help="tmp/hfshells 下的目录名")
    ap.add_argument("--dtype", choices=["bf16", "fp16"], default="bf16")
    ap.add_argument("--device", default="cuda", help="cuda 或 cpu（合并与校验用）")
    ap.add_argument("--trust-remote-code", action="store_true",
                    help="允许执行 Spark / RWKV-7 权重目录自带的模型代码（默认拒绝）")
    ap.add_argument("--no-verify", action="store_true", help="跳过合并一致性校验")
    ap.add_argument("--adapter-dir", default="",
                    help="adapter 目录（默认 tmp/kd/adapters/<shell>）；用于 -repair 等变体")
    ap.add_argument("--out-dir", default="",
                    help="输出 bf16 HF 目录（默认 tmp/hfmerged/<shell>）")
    args = ap.parse_args()

    import torch
    import transformers
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel

    trust = bool(args.trust_remote_code and args.shell in REMOTE_CODE)
    if trust is False and args.shell in REMOTE_CODE:
        raise SystemExit(f"{args.shell} 的架构本机 transformers 未内置，必须加 --trust-remote-code")
    if args.shell in SHELL_TRANSFORMERS and \
            transformers.__version__.split(".")[0] != SHELL_TRANSFORMERS[args.shell].split(".")[0]:
        raise SystemExit(
            f"{args.shell} 的模型代码声明 transformers {SHELL_TRANSFORMERS[args.shell]}，"
            f"当前环境是 {transformers.__version__}——请用 tmp/kdenv4/Scripts/python.exe 运行本脚本")
    dtype = torch.bfloat16 if args.dtype == "bf16" else torch.float16
    if args.device.startswith("cuda") and not torch.cuda.is_available():
        args.device = "cpu"
    base_dir = HF_ROOT / args.shell
    adapter_dir = Path(args.adapter_dir) if args.adapter_dir else ADAPTERS / args.shell
    out_dir = Path(args.out_dir) if args.out_dir else MERGED / args.shell
    if not (adapter_dir / "adapter_model.safetensors").exists():
        raise SystemExit(f"找不到 adapter: {adapter_dir}（先跑 m2_lora_select.py）")

    model = _load_base(args.shell, trust, dtype, args.device)
    model = PeftModel.from_pretrained(model, str(adapter_dir))
    model = model.merge_and_unload()
    model.save_pretrained(str(out_dir), safe_serialization=True)
    tok = AutoTokenizer.from_pretrained(str(base_dir), trust_remote_code=trust)
    tok.save_pretrained(str(out_dir))
    print(f"[merge] {args.shell} -> {out_dir}（{args.dtype}）", flush=True)
    del model

    if args.no_verify:
        print("[verify] 已跳过", flush=True)
        return
    # 校验：合并后的模型  vs  底座 + adapter（不合并）。同一输入、同一贪心前缀，
    # logits 应逐元素一致（容差只留给 bf16 的加法舍入）。
    msgs = [{"role": "user", "content": VERIFY_PROMPT}]
    text = tok.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True,
                                   **({"enable_thinking": False}
                                      if isinstance(tok.chat_template, str)
                                      and "enable_thinking" in tok.chat_template else {}))
    ids = tok(text, return_tensors="pt", add_special_tokens=False).input_ids.to(args.device)
    with torch.no_grad():
        merged = AutoModelForCausalLM.from_pretrained(
            str(out_dir), dtype=dtype, trust_remote_code=trust).to(args.device).eval()
        lm = merged(input_ids=ids).logits[0, -1].float().cpu()
        del merged
        pair = PeftModel.from_pretrained(_load_base(args.shell, trust, dtype, args.device),
                                         str(adapter_dir)).eval()
        lp = pair(input_ids=ids).logits[0, -1].cpu().float().cpu()
        del pair
    diff = float((lm - lp).abs().max())
    top_m, top_p = int(lm.argmax()), int(lp.argmax())
    ok = diff <= VERIFY_TOL and top_m == top_p
    print(f"[verify] logits 最大绝对差={diff:.4f}（上限 {VERIFY_TOL}）"
          f" top1 合并后={top_m} 未合并={top_p} → {'通过' if ok else '不一致'}", flush=True)
    if not ok:
        raise SystemExit("[verify] 合并结果与「底座 + adapter」不一致，不要拿去转 GGUF")


if __name__ == "__main__":
    main()
