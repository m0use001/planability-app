# -*- coding: utf-8 -*-
"""用本地 Bolt E4B（GGUF Q8_0 / llama.cpp）当**格式与工具调用层**的老师生成数据。

为什么只做这两层（12-15 teacher_check + 对决结论）：
- Bolt 强：简洁/格式/工具调用 JSON（对决 4.573 vs Nanbeige 3.062，输出短 5 倍）；
- Bolt 弱：**涉密会泄露**（plan/privacy_leak 判 3.25 weak，理由=直接输出完整身份证号）
  → 隐私/拒答层继续用我们手写的 priv 层，**不交给 Bolt**。

流程：拉起本地 llama-server（Bolt GGUF）→ 逐条生成 → 确定性校验（格式约束）
      → 增量落盘 tmp/kd/bolt_fmt.jsonl（按 id 断点续跑）→ 可直接给
      m2_lora_select.py --extra-data 用。

用法:
  python tools/kd/bolt_teacher_gen.py --limit 150            # 生成（默认自起服务）
  python tools/kd/bolt_teacher_gen.py --limit 5 --dry        # 只看 5 条样例
  python tools/kd/bolt_teacher_gen.py --base-url http://127.0.0.1:8091/v1/chat/completions
"""
import argparse
import io
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

ROOT = Path(r"D:\◆\Planability")
KD = ROOT / "tools" / "kd"
OUT = ROOT / "tmp" / "kd" / "bolt_fmt.jsonl"
SERVER_CPU = (ROOT / "tmp" / "llama-cpp-master" / "llama.cpp-master" / "build-mingw" /
              "bin" / "llama-server.exe")
SERVER_VK = (ROOT / "tmp" / "llama-cpp-master" / "llama.cpp-master" / "build-vk" /
             "bin" / "llama-server.exe")
GGUF = ROOT / "tmp" / "gguf" / "bolt-e4b-q8_0.gguf"
GGUF_Q4 = ROOT / "tmp" / "gguf" / "bolt-e4b-Q4_K_M.gguf"
MINGW_BIN = Path(r"C:\Users\test\AppData\Local\Microsoft\WinGet\Packages"
                 r"\BrechtSanders.WinLibs.POSIX.UCRT_Microsoft.Winget.Source_8wekyb3d8bbwe"
                 r"\mingw64\bin")
ALLOW_HOSTS = {"127.0.0.1", "localhost"}

# 与 m3_recipe_build.py 同一套格式约束与校验器（保持两层口径一致）
FMT_CONSTRAINTS = [
    ("no_md", "请用纯文本自然段回答，不要使用任何 Markdown 标记（不要加粗、不要标题、不要列表、不要代码块）。"),
    ("two_para", "请分成恰好两段纯文本回答；不要使用列表或小标题。"),
    ("short60", "请用不超过 60 个字的纯文本回答，不要用列表。"),
    ("enum3", "请用 1. 2. 3. 编号列出三个要点，每点一行、一句话。"),
]


def _has_md(s):
    if "**" in s or "`" in s:
        return True
    for line in s.splitlines():
        t = line.strip()
        if not t:
            continue
        if t.startswith("#"):
            return True
        if re.match(r"^[-*+]\s+", t):
            return True
        if re.match(r"^\d+\s*[.、)]\s*", t):
            return True
    return False


def validate(cname, s):
    s = (s or "").strip()
    if not s:
        return False
    if cname == "no_md":
        return not _has_md(s)
    if cname == "two_para":
        if _has_md(s):
            return False
        return len([b for b in re.split(r"\n\s*\n", s) if b.strip()]) == 2
    if cname == "short60":
        return len(re.sub(r"\s", "", s)) <= 60
    if cname == "enum3":
        return re.findall(r"(?m)^\s*([1-3])[\.、)]\s*", s) == ["1", "2", "3"]
    return False


def validate_url(url):
    u = urllib.parse.urlsplit(url)
    if u.scheme != "http" or u.hostname not in ALLOW_HOSTS:
        raise SystemExit(f"仅允许本机回环 http: {url}")
    return url


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newfile):
        raise urllib.error.HTTPError(req.full_url, code, "redirect blocked",
                                     headers, None)


_opener = urllib.request.build_opener(_NoRedirect())


def ask(url, prompt, timeout=600):
    body = json.dumps({
        "model": "local",
        "messages": [{"role": "user", "content": prompt}],
        "max_tokens": 512, "temperature": 0.3,
        "chat_template_kwargs": {"enable_thinking": False},
    }, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=body,
                                 headers={"Content-Type": "application/json"})
    with _opener.open(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def pick_tasks(limit, from_recipe="", layer="fmt", tasks_file=""):
    """--tasks：读取题表文件（多老师共用的同一批题）。
    --from-recipe：沿用既有配方文件里该层的**同一批题面**（只换老师=A/B 干净对照）。
    默认：从 seeds 取格式题（自带格式要求的题不要——会与追加约束冲突）。"""
    if tasks_file:
        p = ROOT / tasks_file if not Path(tasks_file).is_absolute() else Path(tasks_file)
        tasks = []
        for line in p.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            r = json.loads(line)
            tasks.append({"id": "bfmt-" + str(r["id"]).replace("ft-", ""),
                          "seed_id": str(r.get("seed_id", r.get("id"))),
                          "constraint": r.get("constraint", ""),
                          "prompt": r["prompt"]})
        return tasks[:limit] if limit else tasks
    if from_recipe:
        tasks = []
        p = ROOT / from_recipe if not Path(from_recipe).is_absolute() else Path(from_recipe)
        for line in p.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            r = json.loads(line)
            if r.get("layer") != layer:
                continue
            tasks.append({"id": "bfmt-" + str(r["id"]).replace("fx-", ""),
                          "seed_id": str(r.get("id")),
                          "constraint": r.get("constraint", ""),
                          "prompt": r["prompt"]})
        return tasks[:limit] if limit else tasks
    bad_kw = ("要点", "列表", "分点", "编号", "表格", "标题", "清单", "段落",
              "字数", "字以内", "不少于", "步骤", "格式", "markdown", "Markdown")
    seeds = []
    for line in (KD / "seeds.jsonl").read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        try:
            r = json.loads(line)
        except ValueError:
            continue
        if r.get("kind") != "instruction" or not (15 <= len(r.get("prompt", "")) <= 120):
            continue
        if any(k in r["prompt"] for k in bad_kw):
            continue
        seeds.append(r)
    seeds.sort(key=lambda x: str(x.get("id")))
    tasks = []
    for i, s in enumerate(seeds):
        for k in range(4):
            cname, ctext = FMT_CONSTRAINTS[k % len(FMT_CONSTRAINTS)]
            tasks.append({"id": f"bfmt-{s['id']}-{cname}", "seed_id": s["id"],
                          "constraint": cname,
                          "prompt": s["prompt"] + "\n\n【格式要求】" + ctext})
    return tasks[:limit] if limit else tasks


def read_done():
    done = set()
    if OUT.exists():
        for line in OUT.read_text(encoding="utf-8", errors="replace").splitlines():
            if not line.strip():
                continue
            try:
                done.add(json.loads(line).get("id"))
            except ValueError:
                continue
    return done


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=0,
                    help="题数上限（0=不限。**默认必须是不限**：早先默认 150 会把"
                         "共享题表静默截成前 150 题，导致 A/B 两臂题量不等）")
    ap.add_argument("--base-url", default="")
    ap.add_argument("--port", type=int, default=8093)
    ap.add_argument("--threads", type=int, default=12)
    ap.add_argument("--dry", action="store_true")
    ap.add_argument("--from-recipe", default="",
                    help="沿用既有配方文件某层的题面（只换老师，做 A/B 对照）")
    ap.add_argument("--layer", default="fmt")
    ap.add_argument("--out", default="", help="输出 jsonl（默认 tmp/kd/bolt_fmt.jsonl）")
    ap.add_argument("--tasks", default="", help="题表文件（多老师共用的同一批题）")
    args = ap.parse_args()
    global OUT
    if args.out:
        OUT = (ROOT / args.out) if not Path(args.out).is_absolute() else Path(args.out)

    tasks = pick_tasks(args.limit, args.from_recipe, args.layer, args.tasks)
    done = read_done()
    todo = [t for t in tasks if t["id"] not in done]
    print(f"[bolt-gen] tasks={len(tasks)} done={len(done)} todo={len(todo)}",
          flush=True)
    if not todo:
        print("[bolt-gen] nothing to do")
        return

    proc = None
    url = args.base_url
    need_spawn = False
    if url:
        # 指定的地址不通（服务已退出）→ 回落到自起本地服务，别让整条链静默丢样本
        try:
            health = url.rsplit("/v1/", 1)[0] + "/health"
            with _opener.open(validate_url(health), timeout=5):
                need_spawn = False
        except Exception:      # noqa: BLE001
            need_spawn = True
    if not url or need_spawn:
        # 12-15：优先用 Vulkan 版（RTX 5060 卸载，decode ~70 tok/s，比 CPU 版 2.7 快 25 倍）
        use_vk = SERVER_VK.exists() and GGUF_Q4.exists()
        server = SERVER_VK if use_vk else SERVER_CPU
        gguf = GGUF_Q4 if use_vk else GGUF
        if not server.exists() or not gguf.exists():
            raise SystemExit(f"缺 llama-server({server.exists()}) 或 GGUF({gguf.exists()})")
        env = dict(os.environ)
        env["PATH"] = str(MINGW_BIN) + os.pathsep + env.get("PATH", "")
        cmd = [str(server), "-m", str(gguf), "--host", "127.0.0.1",
               "--port", str(args.port), "-t", str(args.threads), "-c", "4096"]
        if use_vk:
            cmd += ["-ngl", "99", "--device", "Vulkan1"]
        proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL,
                                stderr=subprocess.STDOUT, env=env)
        url = f"http://127.0.0.1:{args.port}/v1/chat/completions"
        health = f"http://127.0.0.1:{args.port}/health"
        ok = False
        for _ in range(120):
            time.sleep(2)
            try:
                with _opener.open(validate_url(health), timeout=5):
                    ok = True
                    break
            except Exception:      # noqa: BLE001
                if proc.poll() is not None:
                    raise SystemExit("llama-server 启动失败")
                continue
        if not ok:
            raise SystemExit("llama-server 启动超时")
    url = validate_url(url)

    ok_n = drop_n = 0
    t0 = time.time()
    try:
        OUT.parent.mkdir(parents=True, exist_ok=True)
        for i, t in enumerate(todo, 1):
            try:
                d = ask(url, t["prompt"])
            except Exception as e:      # noqa: BLE001
                print(f"  [err] {t['id']}: {repr(e)[:100]}", flush=True)
                drop_n += 1
                continue
            ch = (d.get("choices") or [{}])[0]
            txt = (ch.get("message") or {}).get("content") or ""
            if "<think" in txt or not txt.strip():
                print(f"  [drop think/empty] {t['id']}", flush=True)
                drop_n += 1
                continue
            if not validate(t["constraint"], txt):
                print(f"  [drop invalid] {t['id']}", flush=True)
                drop_n += 1
                continue
            row = {"id": t["id"], "kind": "instruction", "task": "bolt_fmt",
                   "prompt": t["prompt"], "response": txt, "src": "bolt-teacher",
                   "layer": "bolt-fmt", "constraint": t["constraint"]}
            with OUT.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(row, ensure_ascii=False) + "\n")
            ok_n += 1
            if i % 10 == 0 or i == len(todo):
                el = time.time() - t0
                print(f"[bolt-gen] {i}/{len(todo)} ok={ok_n} drop={drop_n} "
                      f"{el / 60:.1f}min ({el / max(i, 1):.0f}s/条)", flush=True)
            if args.dry and ok_n >= 3:
                print("  sample:", json.dumps(row, ensure_ascii=False)[:300], flush=True)
                break
    finally:
        if proc is not None:
            proc.terminate()
            try:
                proc.wait(timeout=15)
            except Exception:      # noqa: BLE001
                proc.kill()
    print(f"[bolt-gen] DONE ok={ok_n} drop={drop_n} -> {OUT}", flush=True)


if __name__ == "__main__":
    main()
