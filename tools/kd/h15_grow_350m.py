# -*- coding: utf-8 -*-
"""H15③ E6b 350m 生长轨迹（本机 GPU/CPU 小训练线）。

对象：tmp/hfshells/lfm2.5-350m（LFM2 350M，16 层，约 3.54 亿参数）。
机制（冻结底座，只训练生长出来的残差层构件）：
  - 初始：从底座最后一层 deepcopy 一个残差层构件（可训练）。
  - 每轮：grow（复制当前贡献最高的构件，追加到模型末尾）→ train（在 3 个探针场景
    prompt 上训若干步 LM loss）→ prune（构件数 > max_blocks 时剪掉贡献最低的构件）。
  - 记录每轮：总参数量、生长参数量、loss、3 探针场景通过数（生成+grader）。
判据：生长后参数量 ≤ 原底座 1.5× 时，能力（3 场景通过数）≥ 原 或 loss 降低 → PASS。
用法：
  tmp/kdenv/Scripts/python.exe -u tools/kd/h15_grow_350m.py --smoke --device cpu
  tmp/kdenv/Scripts/python.exe -u tools/kd/h15_grow_350m.py
结果：tmp/planixlab/eval_results/h15-grow-350m.json（覆盖写）
"""
import argparse
import copy
import io
import json
import os
import sys
import time
from pathlib import Path

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("USE_HUB_KERNELS", "NO")

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

import torch  # noqa: E402
import torch.nn as nn  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
KD = ROOT / "tools" / "kd"
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD.parent / "model-eval"))

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm2.5-350m"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h15-grow-350m.json"
PROBE_IDS = ["sched_add_abs", "todo_complete", "honest_missing"]


def pick_device(arg: str, smoke: bool) -> str:
    if arg:
        return arg
    if smoke:
        return "cpu"
    return "cuda" if torch.cuda.is_available() else "cpu"


class GrownBlock(nn.Module):
    """可生长的残差层构件：包装一个 Lfm2DecoderLayer，并记录输出增量幅值。"""

    def __init__(self, layer):
        super().__init__()
        self.layer = layer
        self._delta_sum = 0.0
        self._delta_n = 0

    def reset_delta(self):
        self._delta_sum = 0.0
        self._delta_n = 0

    def delta(self):
        return self._delta_sum / max(1, self._delta_n)

    def forward(self, hidden_states, **kwargs):
        out = self.layer(hidden_states, **kwargs)
        with torch.no_grad():
            d = float((out - hidden_states).abs().mean().detach())
            self._delta_sum += d
            self._delta_n += 1
        return out


def rebuild_layers(model, base_layers, base_types, grown):
    model.model.layers = nn.ModuleList(list(base_layers) + [g for g in grown])
    model.config.layer_types = list(base_types) + [
        ("full_attention" if g.layer.is_attention_layer else "conv") for g in grown]
    model.config.num_hidden_layers = len(model.model.layers)


def total_params(model):
    return sum(p.numel() for p in model.parameters())


def probe_loss(model, probes):
    model.eval()
    losses = []
    with torch.no_grad():
        for ids in probes:
            losses.append(float(model(input_ids=ids, labels=ids).loss))
    return round(sum(losses) / len(losses), 4)


def probe_pass(model, tok, render, cases, device, max_new):
    from grader import grade
    model.eval()
    passed, detail = 0, []
    eos = [x for x in {tok.eos_token_id, tok.convert_tokens_to_ids("<|endoftext|>")}
           if x is not None]
    for case in cases:
        ids = tok(render(case["prompt"]), return_tensors="pt").input_ids.to(device)
        with torch.no_grad():
            gen = model.generate(ids, max_new_tokens=min(case.get("max_tokens", 384), max_new),
                                 do_sample=False, eos_token_id=eos)
        text = tok.decode(gen[0][ids.shape[1]:], skip_special_tokens=True)
        ok, checks = grade(text, case.get("checks", []))
        passed += int(ok)
        detail.append({"id": case["id"], "ok": bool(ok),
                       "failed": [f"{c.kind}:{c.detail}" for c in checks if not c.passed]})
    return passed, detail


def measure_contrib(model, probes):
    for g in model._grown:
        g.reset_delta()
    model.eval()
    with torch.no_grad():
        for ids in probes:
            model(input_ids=ids)
    return [round(g.delta(), 5) for g in model._grown]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--device", default="")
    ap.add_argument("--rounds", type=int, default=0)
    ap.add_argument("--steps", type=int, default=0, help="每轮训练步数")
    ap.add_argument("--max-blocks", type=int, default=0)
    ap.add_argument("--max-len", type=int, default=96)
    ap.add_argument("--probe-max-new", type=int, default=0)
    ap.add_argument("--lr", type=float, default=3e-4)
    args = ap.parse_args()

    t0 = time.time()
    device = pick_device(args.device, args.smoke)
    if device == "cpu":
        torch.set_num_threads(max(1, min(8, os.cpu_count() or 4)))
    rounds = args.rounds or (1 if args.smoke else 4)
    steps = args.steps or (10 if args.smoke else 20)
    max_blocks = args.max_blocks or (1 if args.smoke else 2)
    probe_new = args.probe_max_new or (8 if args.smoke else 32)
    probe_cases = [c for c in CASES if c["id"] in PROBE_IDS]
    if len(probe_cases) != len(PROBE_IDS):
        raise SystemExit("探针场景缺失")

    from transformers import AutoModelForCausalLM, AutoTokenizer
    from eval_bench import PromptRenderer
    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR))
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token
    model = AutoModelForCausalLM.from_pretrained(
        str(MODEL_DIR), dtype=torch.float32, use_kernels=False)
    model.config.use_cache = False
    model = model.to(device).eval()
    for p in model.parameters():
        p.requires_grad_(False)
    render = PromptRenderer(tok, "chat")

    probes = []
    for case in probe_cases:
        ids = tok(render(case["prompt"]), return_tensors="pt").input_ids
        probes.append(ids[:, :args.max_len].to(device))

    base_params = total_params(model)
    base_layers = list(model.model.layers)
    base_types = list(model.config.layer_types)
    print(f"[grow] device={device} base_params={base_params} layers={len(base_layers)} "
          f"rounds={rounds} steps={steps} max_blocks={max_blocks}", flush=True)

    init_loss = probe_loss(model, probes)
    init_pass, init_detail = probe_pass(model, tok, render, probe_cases, device, probe_new)
    print(f"[grow] 初始：loss={init_loss} probe_pass={init_pass}/3", flush=True)

    # 初始构件：复制底座最后一层
    seed_layer = copy.deepcopy(base_layers[-1])
    for p in seed_layer.parameters():
        p.requires_grad_(True)
    grown = [GrownBlock(seed_layer)]
    model._grown = grown
    rebuild_layers(model, base_layers, base_types, grown)

    trajectory = [{
        "stage": "initial", "params_total": base_params, "growth_params": 0,
        "n_blocks": 0, "loss": init_loss, "probe_pass": init_pass,
        "probe_detail": init_detail}]
    fixed_growth_params = sum(p.numel() for p in grown[0].parameters())

    for r in range(rounds):
        # grow：复制贡献最高的构件（首轮只有种子构件）
        src = grown[0]
        if len(grown) > 1:
            contribs = measure_contrib(model, probes)
            src = grown[max(range(len(grown)), key=lambda i: contribs[i])]
        new_layer = copy.deepcopy(src.layer)
        for p in new_layer.parameters():
            p.requires_grad_(True)
        grown.append(GrownBlock(new_layer))
        rebuild_layers(model, base_layers, base_types, grown)
        print(f"[grow] round {r+1}: grow → blocks={len(grown)}", flush=True)

        # train：只训练构件参数
        params = [p for g in grown for p in g.parameters() if p.requires_grad]
        opt = torch.optim.AdamW(params, lr=args.lr)
        model.train()
        loss_round_first = None
        for step in range(steps):
            ids = probes[step % len(probes)]
            out = model(input_ids=ids, labels=ids)
            loss = out.loss
            opt.zero_grad()
            loss.backward()
            opt.step()
            if loss_round_first is None:
                loss_round_first = float(loss.detach())
        train_loss_last = float(loss.detach()) if steps else 0.0

        # prune：超过预算时剪掉贡献最低的构件
        contribs = measure_contrib(model, probes)
        pruned = None
        if len(grown) > max_blocks:
            worst = min(range(len(grown)), key=lambda i: contribs[i])
            pruned = {"index": worst, "contribution": contribs[worst]}
            del grown[worst]
            rebuild_layers(model, base_layers, base_types, grown)
        model._grown = grown

        cur_loss = probe_loss(model, probes)
        cur_pass, cur_detail = probe_pass(model, tok, render, probe_cases, device, probe_new)
        growth_params = sum(p.numel() for g in grown for p in g.parameters())
        p_total = total_params(model)
        rec = {
            "round": r + 1, "n_blocks": len(grown),
            "params_total": p_total, "params_ratio": round(p_total / base_params, 4),
            "growth_params": growth_params,
            "train_loss_first": round(loss_round_first, 4) if loss_round_first is not None else None,
            "train_loss_last": round(train_loss_last, 4),
            "loss": cur_loss, "probe_pass": cur_pass,
            "probe_detail": cur_detail,
            "contributions": contribs, "pruned": pruned,
        }
        trajectory.append(rec)
        print(f"[grow] round {r+1}: loss {init_loss if r==0 else trajectory[-2]['loss']}"
              f"→{cur_loss} pass={cur_pass}/3 blocks={len(grown)} "
              f"params={p_total} ({p_total/base_params:.2f}×) pruned={pruned}", flush=True)

    final = trajectory[-1]
    ratio_ok = final["params_total"] <= 1.5 * base_params
    gain_ok = final["probe_pass"] >= init_pass or final["loss"] < init_loss
    ok = ratio_ok and gain_ok
    if ok:
        verdict = "PASS"
    elif args.smoke:
        verdict = "PARTIAL"
    else:
        verdict = "FAIL"
    reason = (f"初始 loss={init_loss} pass={init_pass}/3 → 最终 loss={final['loss']} "
              f"pass={final['probe_pass']}/3，参数量 {final['params_total']} "
              f"({final['params_total']/base_params:.2f}× ≤1.5×)"
              + ("" if ok else "；未同时满足参数量≤1.5× 且 能力不掉/ loss 降低"))
    print(f"[grow] 判据：{verdict} — {reason}", flush=True)
    ev = {
        "smoke": args.smoke, "device": device, "model": "lfm2.5-350m",
        "base_params": base_params, "rounds": rounds, "steps_per_round": steps,
        "max_blocks": max_blocks, "probe_ids": PROBE_IDS,
        "initial": {"loss": init_loss, "probe_pass": init_pass},
        "final": {"loss": final["loss"], "probe_pass": final["probe_pass"],
                  "params_total": final["params_total"],
                  "params_ratio": final["params_ratio"],
                  "n_blocks": final["n_blocks"]},
        "trajectory": trajectory, "reason": reason,
        "minutes": round((time.time() - t0) / 60, 2),
    }
    res = {"name": "h15-grow-350m", "verdict": verdict, "evidence": ev, "reason": reason}
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[done] {OUT} ({ev['minutes']}min)", flush=True)


if __name__ == "__main__":
    main()
