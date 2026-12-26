# -*- coding: utf-8 -*-
"""M1 口径统一：显式剔除 adapter 里的 g_proj LoRA（12-16 实证净负面，§0-8）。
把 repair adapter 复制一份、过滤 adapter_model.safetensors 中含 g_proj 的键，
并在 adapter_config.json 记录 modified 标记。无论 transformers 认不认 gate_proj
新名，剔除都是确定的（不像 PeftModel 靠告警丢键）。
"""
import json
import shutil
import sys
from pathlib import Path

from safetensors.torch import load_file, save_file

ROOT = Path(r"D:\◆\Planability")
SRC = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "tmp/kd/adapters/lfm3-1.7b-repair"
DST = Path(sys.argv[2]) if len(sys.argv) > 2 else ROOT / "tmp/kd/adapters/lfm3-1.7b-repair-ng"


def main():
    DST.mkdir(parents=True, exist_ok=True)
    for name in ("adapter_config.json", "chat_template.jinja", "tokenizer.json",
                 "tokenizer_config.json", "README.md", "train_log.json"):
        s = SRC / name
        if s.exists():
            shutil.copy2(s, DST / name)
    cfg = json.loads((SRC / "adapter_config.json").read_text(encoding="utf-8"))
    cfg["_m1_note"] = "g_proj LoRA excluded (net-negative, eval-caliber unification 2026-12-16)"
    cfg["target_modules"] = [t for t in cfg.get("target_modules", []) if "g_proj" not in t]
    (DST / "adapter_config.json").write_text(json.dumps(cfg, ensure_ascii=False, indent=2),
                                             encoding="utf-8")
    sd = SRC / "adapter_model.safetensors"
    if sd.exists():
        w = load_file(str(sd))
        keep = {k: v for k, v in w.items() if "g_proj" not in k}
        dropped = sorted({k.split(".lora")[0] for k in w if "g_proj" in k})
        save_file(keep, str(DST / "adapter_model.safetensors"))
        print(f"[m1] 保留 {len(keep)} / {len(w)} 张量；剔除 g_proj 模块 {len(dropped)} 个"
              f"（例：{dropped[0] if dropped else '—'}）")
    # ckpt 目录复制（保 resume 能力）
    if (SRC / "ckpt").exists():
        shutil.copytree(SRC / "ckpt", DST / "ckpt", dirs_exist_ok=True)
    print(f"[m1] → {DST}")


if __name__ == "__main__":
    main()