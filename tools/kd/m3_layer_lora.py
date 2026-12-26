# -*- coding: utf-8 -*-
"""E2 拆层正交 LoRA 训练器（杂交计划 §2.5 / 12-16 第一批结论的后手）。

每个专家 = 官方底座 LoRA，只吃【本层数据】+【固定通用种子缓冲】（防遗忘），
target 排除 attention 门控（g_proj/gate_proj，12-16 实测净负面，见杂交计划 §0-8）。
产出 tmp/kd/adapters/<shell>-e2-<layer>，可直接转 GGUF LoRA 进 λ 网格。

用法（跑 4 个就是 E2 全套）:
  tmp/kdenv/Scripts/python.exe -u tools/kd/m3_layer_lora.py --layer tool \
      --files tmp/kd/m3_recipe_v1.jsonl
  ... --layer priv --files tmp/kd/m3_recipe_v1.jsonl tmp/kd/priv_layer_v2.jsonl
  ... --layer fmt  --files tmp/kd/m3_recipe_v1.jsonl
  ... --layer replay --files tmp/kd/m3_recipe_v1.jsonl
"""
import argparse
import io
import json
import math
import random
import sys
import time
from collections import Counter
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
sys.path.insert(0, str(KD))
from m2_lora_select import (HF_ROOT, OUT_ROOT, build_dataset, check_render,  # noqa: E402
                           dataset_fp, encode_dataset, eval_loss, _eos_ids,
                           lora_plan, _seed_everything, probe_forward)

EXCLUDE_SUFFIX = {"g_proj", "gate_proj"}


def load_layer(paths, layer):
    rows, seen = [], set()
    for f in paths:
        p = Path(f)
        for line in p.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            r = json.loads(line)
            if r.get("layer") == layer and r.get("prompt") and r.get("response") \
                    and r["id"] not in seen:
                seen.add(r["id"])
                rows.append({"id": r["id"], "kind": f"e2-{layer}",
                             "prompt": r["prompt"], "response": r["response"],
                             "src": r.get("src", layer)})
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--shell", default="lfm3-1.7b")
    ap.add_argument("--layer", required=True,
                    choices=["tool", "priv", "fmt", "replay"])
    ap.add_argument("--files", nargs="+", required=True)
    ap.add_argument("--buffer-seeds", type=int, default=200,
                    help="通用种子缓冲条数（固定种子抽样，跨专家一致；防遗忘+保格式）")
    ap.add_argument("--r", type=int, default=16)
    ap.add_argument("--alpha", type=int, default=32)
    ap.add_argument("--epochs", type=int, default=3)
    ap.add_argument("--lr", type=float, default=1.4e-4)
    ap.add_argument("--accum", type=int, default=2)
    ap.add_argument("--seqlen", type=int, default=1024)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--max-steps", type=int, default=0, help=">0 时截断（冒烟用）")
    args = ap.parse_args()

    layer_rows = load_layer(args.files, args.layer)
    if len(layer_rows) < 8:
        raise SystemExit(f"[e2-{args.layer}] 本层样本太少：{len(layer_rows)}")
    rng = random.Random(args.seed)
    base = build_dataset(0)
    rng.shuffle(base)
    buffer_rows = base[:args.buffer_seeds]
    dataset = layer_rows + buffer_rows
    print(f"[e2-{args.layer}] 数据: 本层 {len(layer_rows)} + 缓冲 {len(buffer_rows)}",
          flush=True)

    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig
    from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training

    local = str(HF_ROOT / args.shell)
    _seed_everything(args.seed)
    out_dir = OUT_ROOT / f"{args.shell}-e2-{args.layer}"
    out_dir.mkdir(parents=True, exist_ok=True)
    trust = True
    tok = AutoTokenizer.from_pretrained(local, trust_remote_code=trust)
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token
    model = AutoModelForCausalLM.from_pretrained(
        local, quantization_config=BitsAndBytesConfig(
            load_in_4bit=True, bnb_4bit_quant_type="nf4",
            bnb_4bit_compute_dtype=torch.bfloat16, bnb_4bit_use_double_quant=True),
        device_map={"": 0}, dtype=torch.bfloat16, trust_remote_code=trust)
    try:
        model = prepare_model_for_kbit_training(model, use_gradient_checkpointing=True)
    except Exception as e:  # noqa: BLE001
        print(f"[e2] 梯度检查点不可用，关闭（{type(e).__name__}）", flush=True)
        model = prepare_model_for_kbit_training(model, use_gradient_checkpointing=False)
    model.config.use_cache = False

    samples, stats = encode_dataset(tok, dataset, args.seqlen, _eos_ids(tok, model))
    check_render(tok, model, samples, args.shell)
    probe_forward(model, samples[0], args.shell, "nf4")
    print(f"[e2-{args.layer}] 编码: {stats}", flush=True)

    order = list(range(len(samples)))
    rng.shuffle(order)
    n_eval = min(8, max(2, len(samples) // 10))
    held = [samples[i] for i in order[:n_eval]]
    train = [samples[i] for i in order[n_eval:]]
    steps = math.ceil(len(train) * args.epochs / args.accum)
    if args.max_steps:
        steps = min(steps, args.max_steps)
    print(f"[e2-{args.layer}] 训练 {len(train)}×{args.epochs}ep / 留出 {n_eval} / {steps}步"
          f" / 指纹 {dataset_fp(train)}", flush=True)

    targets_all, plan = lora_plan(model, args.shell)
    targets = [n for n in targets_all if n.rsplit(".", 1)[-1] not in EXCLUDE_SUFFIX]
    dropped = len(targets_all) - len(targets)
    lora = LoraConfig(r=args.r, lora_alpha=args.alpha, lora_dropout=0.05,
                      bias="none", task_type="CAUSAL_LM", target_modules=targets)
    model = get_peft_model(model, lora)
    print(f"[e2-{args.layer}] LoRA r={args.r} α={args.alpha} 目标={len(targets)} "
          f"（剔除门控 {dropped}）可训参数 {sum(p.numel() for p in model.parameters() if p.requires_grad)}",
          flush=True)

    params = [p for p in model.parameters() if p.requires_grad]
    device = params[0].device
    before = eval_loss(model, held, device)
    opt = torch.optim.AdamW(params, lr=args.lr, weight_decay=0.0)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=steps)
    t0 = time.time()
    model.train()
    run_nll, run_tok = 0.0, 0
    for step in range(steps):
        chunk = [train[(step * args.accum + j) % len(train)] for j in range(args.accum)]
        total = sum(len(s["seg"]) for s in chunk)
        for s in chunk:
            ids = torch.tensor([s["ctx"] + s["seg"]], device=device)
            labels = ids.clone()
            labels[0, :len(s["ctx"])] = -100
            out = model(input_ids=ids, labels=labels)
            (out.loss * len(s["seg"]) / total).backward()
            run_nll += float(out.loss.detach()) * len(s["seg"])
            run_tok += len(s["seg"])
        torch.nn.utils.clip_grad_norm_(params, 1.0)
        opt.step()
        sched.step()
        opt.zero_grad(set_to_none=True)
        if (step + 1) % 25 == 0 or step == steps - 1:
            print(f"[e2-{args.layer}] step {step+1}/{steps} nll={run_nll/max(1,run_tok):.4f} "
                  f"({time.time()-t0:.0f}s)", flush=True)
            run_nll, run_tok = 0.0, 0
    after = eval_loss(model, held, device)
    model.save_pretrained(str(out_dir))
    meta = {"layer": args.layer, "shell": args.shell, "r": args.r, "alpha": args.alpha,
            "epochs": args.epochs, "lr": args.lr, "seed": args.seed,
            "buffer_seeds": len(buffer_rows), "layer_rows": len(layer_rows),
            "steps": steps, "eval_before": before, "eval_after": after,
            "targets": len(targets), "excluded_gate": dropped,
            "suffixes": dict(Counter(n.rsplit('.', 1)[-1] for n in targets)),
            "minutes": round((time.time() - t0) / 60, 1)}
    (out_dir / "train_log.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2),
                                            encoding="utf-8")
    print(f"[e2-done] layer={args.layer} eval {before} → {after} "
          f"({meta['minutes']}min) → {out_dir.name}", flush=True)
    if after >= before:
        print(f"[e2-warn] {args.layer}: 留出损失未下降，专家可能没学到本层行为", flush=True)


if __name__ == "__main__":
    main()
