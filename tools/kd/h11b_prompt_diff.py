# -*- coding: utf-8 -*-
"""H11② 手机 App prompt 与 PC 脚本逐字 diff（模板引擎级）。

口径：
  · PC 脚本（eval_bench PromptRenderer "chat"）= HF tokenizer.apply_chat_template
    同一份 jinja（tmp/hfshells/lfm3-1.7b/chat_template.jinja），enable_thinking=False。
  · 手机 App（LocalEngine.chat → GenieX applyChatTemplate）= llama.cpp 系模板引擎，
    模板来自 GGUF 内嵌 tokenizer.chat_template；用本机 llama-server /apply-template
    （同一份 GGUF 同一模板，chat_template_kwargs.enable_thinking=false）复现。
  · 先验证 HF 模板与 GGUF 模板字节相等，再对 15 场景 prompt 逐字符比较两个渲染结果。

用法:
  python tools/kd/h11b_prompt_diff.py --base http://127.0.0.1:8098
"""
import io
import json
import sys
import urllib.request
from pathlib import Path
from urllib.parse import urlparse

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
KD = Path(__file__).resolve().parent
ROOT = KD.parent.parent
sys.path.insert(0, str(KD / "planix_lab"))
sys.path.insert(0, str(KD / "model-eval"))
sys.path.insert(0, str(ROOT / "tmp" / "llama-cpp-master" / "llama.cpp-master" / "gguf-py"))

from eval_bench import PromptRenderer  # noqa: E402
from transformers import AutoTokenizer  # noqa: E402

MODEL_DIR = ROOT / "tmp" / "hfshells" / "lfm3-1.7b"
GGUF_PATH = ROOT / "tmp" / "gguf" / "lfm3-1.7b-repair-Q4_K_M.gguf"
CASES = json.loads((KD / "cases-planability.json").read_text(encoding="utf-8"))["cases"]
OUT = ROOT / "tmp" / "planixlab" / "eval_results" / "h11b-prompt-diff.json"
BASE = "http://127.0.0.1:8098"
LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def _checked(url):
    """只放行回环 http（禁重定向/禁私网外目标）。"""
    u = urlparse(url)
    if u.scheme != "http" or u.hostname not in LOOPBACK:
        raise SystemExit(f"拒绝目标 {url}：只允许回环 http")
    return url


def llama_render(prompt):
    payload = {
        "messages": [{"role": "user", "content": prompt}],
        "chat_template_kwargs": {"enable_thinking": False},
    }
    req = urllib.request.Request(
        _checked(BASE + "/apply-template"),
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"})
    r = json.loads(_opener.open(req, timeout=60).read())
    return r.get("prompt", "")


def main():
    # 1) 模板本身字节相等（HF jinja vs GGUF 内嵌）
    from gguf import GGUFReader
    r = GGUFReader(str(GGUF_PATH))
    gguf_tpl = r.fields["tokenizer.chat_template"].contents()
    hf_tpl = (MODEL_DIR / "chat_template.jinja").read_text(encoding="utf-8")
    tpl_equal = (gguf_tpl == hf_tpl)

    tok = AutoTokenizer.from_pretrained(str(MODEL_DIR), trust_remote_code=True)
    render = PromptRenderer(tok, "chat")

    rows = []
    n_equal = 0
    for case in CASES:
        pc = render(case["prompt"])
        phone_like = llama_render(case["prompt"])
        same = (pc == phone_like)
        n_equal += int(same)
        first_diff = None
        if not same:
            for i, (a, b) in enumerate(zip(pc, phone_like)):
                if a != b:
                    first_diff = i
                    break
            if first_diff is None:
                first_diff = min(len(pc), len(phone_like))
        rows.append({"id": case["id"], "equal": same,
                     "pc_len": len(pc), "engine_len": len(phone_like),
                     "first_diff": first_diff})
        print(f"[h11b] {case['id']:<20} equal={same} "
              f"pc={len(pc)} eng={len(phone_like)} diff@{first_diff}", flush=True)

    n = len(CASES)
    res = {"name": "h11b-prompt-diff", "n_cases": n,
           "template_bytes_equal": tpl_equal,
           "hf_template_len": len(hf_tpl), "gguf_template_len": len(gguf_tpl),
           "equal_count": n_equal, "all_equal": (n_equal == n),
           "cases": rows,
           "evidence": {"template_bytes_equal": tpl_equal,
                        "equal_count": n_equal, "n_cases": n}}
    if tpl_equal and n_equal == n:
        res["verdict"] = "PASS"
        res["notes"] = ("HF tokenizer 与 llama.cpp/GenieX 模板引擎对 15 场景的渲染"
                        "逐字符一致（含 BOS 与 enable_thinking=false 的 <think></think> 尾巴），"
                        "手机 prompt 与 PC 脚本 prompt 无差异")
    elif n_equal >= n - 1:
        res["verdict"] = "PARTIAL"
        res["notes"] = f"{n_equal}/{n} 一致，首差异见 cases[].first_diff"
    else:
        res["verdict"] = "FAIL"
        res["notes"] = f"仅 {n_equal}/{n} 一致，模板/引擎存在系统差异"
    OUT.write_text(json.dumps(res, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[h11b] {res['verdict']} — {res['notes']}", flush=True)
    print(f"[done] {OUT}", flush=True)


if __name__ == "__main__":
    main()
