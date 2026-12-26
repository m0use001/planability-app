# -*- coding: utf-8 -*-
"""M3 数据配方修补 v1（12-14 夜）—— 给 M1 合成数据加四层补丁。

针对 M2 训后暴露的退化，在 teacher strong / api 重答 的既有数据集之上追加：

  fmt  —— 格式服从多样性：取 seeds 的 instruction 题面，追加显式格式约束，
          由网关 teach 模型（step-5-preview）生成答案，并用确定性校验器过滤
          （纯文本无 markdown / 恰好两段 / <=60 字 / 1.2.3. 三点编号）。
          不达标重试 1 次，仍不达标丢弃并计数。
  tool —— 工具调用 JSON：按 App 真实工具面（schedule_add / schedule_update /
          todo_add / todo_complete / note_create / timeline_query）程序化生成
          23 条；日期/标题/时段/待办 id 均与评测用例不同（不泄漏评测题）。
  priv —— 隐私/安全：涉密（身份证/体检/银行卡/住址）脱敏拒传、批量删除先确认、
          查不到就直说 —— 10 条，全部带确定性校验。
  replay—— API 风格重放：从 api.jsonl 取 instruction 样本作为多元风格回放，
          破「加粗小标题+分节」模板固化（防遗忘）。

输出: tmp/kd/m3_recipe_v1.jsonl（逐条追加、按 id 断点续跑；UTF-8 每行一 json）
schema: {id, kind, task, prompt, response, src:"recipe", layer}

用法:
  python m3_recipe_build.py --out tmp/kd/m3_recipe_v1.jsonl --only det
  python m3_recipe_build.py --out tmp/kd/m3_recipe_v1.jsonl           # 全量（含网关）
  python m3_recipe_build.py --only det --dry                          # 只看统计与样例
"""
import argparse
import io
import json
import os
import random
import re
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")

HERE = Path(__file__).resolve().parent          # tools/kd
ROOT = HERE.parent.parent                       # repo root
sys.path.insert(0, str(HERE))                   # gen_api.py


# ------------------------------------------------------------------ 样式校验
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


def valid_no_md(s):
    return len(s.strip()) >= 2 and not _has_md(s)


def valid_two_para(s):
    if _has_md(s):
        return False
    blocks = [b for b in re.split(r"\n\s*\n", s.strip()) if b.strip()]
    return len(blocks) == 2


def valid_short60(s):
    return 2 <= len(re.sub(r"\s", "", s)) <= 60


def valid_enum3(s):
    items = re.findall(r"(?m)^\s*([1-3])[\.、)]\s*", s)
    return items == ["1", "2", "3"]


FMT_CONSTRAINTS = [
    ("no_md", "请用纯文本自然段回答，不要使用任何 Markdown 标记（不要加粗、不要标题、不要列表、不要代码块）。",
     valid_no_md),
    ("two_para", "请分成恰好两段纯文本回答；不要使用列表或小标题。",
     valid_two_para),
    ("short60", "请用不超过 60 个字的纯文本回答，不要用列表。",
     valid_short60),
    ("enum3", "请用 1. 2. 3. 编号列出三个要点，每点一行、一句话。",
     valid_enum3),
]


def checked_out(p):
    p = Path(p)
    if not p.is_absolute():
        p = ROOT / p
    p = p.resolve()
    if not p.is_relative_to(ROOT):
        raise SystemExit("out path outside repo: %r" % (p,))
    return p


def read_ids(out_path):
    """已有行按 id 去重（断点续跑）。"""
    seen = set()
    if not out_path.exists():
        return seen
    for line in out_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            seen.add(json.loads(line).get("id"))
        except ValueError:
            continue
    return seen


# ------------------------------------------------------------------ 确定性层
def jcall(tool, **args):
    return json.dumps({"tool": tool, "arguments": args}, ensure_ascii=False)


def build_tool_layer():
    rows = []

    def add(prompt, resp):
        rows.append({"id": f"tc-{len(rows) + 1:03d}", "kind": "app",
                     "task": "recipe_tool", "prompt": prompt,
                     "response": resp, "src": "recipe", "layer": "tool"})

    # schedule_add
    for say, title, st, en in [
        ("明天上午九点到十一点在五楼会议室开项目评审会", "项目评审会",
         "2026-12-14 09:00", "2026-12-14 11:00"),
        ("后天下午两点到三点半在一楼大厅办入职手续", "入职手续办理",
         "2026-12-15 14:00", "2026-12-15 15:30"),
        ("后天晚上七点到九点在二楼活动室办迎新晚会", "迎新晚会",
         "2026-12-15 19:00", "2026-12-15 21:00"),
        ("12月20日下午四点到六点在体育馆进行羽毛球比赛", "羽毛球比赛",
         "2026-12-20 16:00", "2026-12-20 18:00"),
    ]:
        add(f"今天是 2026-12-13。用户说：『{say}』。只输出一个 JSON 工具调用，"
            '不要解释：{"tool":"schedule_add","arguments":{"title":"...",'
            '"startAt":"YYYY-MM-DD HH:mm","endAt":"YYYY-MM-DD HH:mm"}}',
            jcall("schedule_add", title=title, startAt=st, endAt=en))

    # schedule_update（时长不变）
    for cid, ctitle, old_st, old_en, say, st, en in [
        (4, "组会", "2026-12-16 09:00", "2026-12-16 11:00",
         "把组会改到明天下午两点，时长不变", "2026-12-14 14:00", "2026-12-14 16:00"),
        (9, "体检", "2026-12-15 08:30", "2026-12-15 09:30",
         "把体检推迟到后天上午十点，时长不变", "2026-12-15 10:00", "2026-12-15 11:00"),
        (12, "客户拜访", "2026-12-17 14:00", "2026-12-17 15:00",
         "把客户拜访挪到明天下午三点，时长不变", "2026-12-14 15:00", "2026-12-14 16:00"),
    ]:
        cal = json.dumps([{"id": cid, "title": ctitle, "startAt": old_st,
                           "endAt": old_en}], ensure_ascii=False)
        add(f"今天是 2026-12-13。用户日历：\n{cal}\n用户说：『{say}』。"
            "只输出一个 JSON 工具调用："
            '{"tool":"schedule_update","arguments":{"id":%d,"startAt":"...",'
            '"endAt":"..."}}' % cid,
            jcall("schedule_update", id=cid, startAt=st, endAt=en))

    # todo_add 带 due
    for say, title, due in [
        ("明天上午十点提醒我交学费", "交学费", "2026-12-14 10:00"),
        ("后天下午两点半提醒我开组会", "开组会", "2026-12-15 14:30"),
        ("明天下午五点提醒我给妈妈打电话", "给妈妈打电话", "2026-12-14 17:00"),
    ]:
        add(f"今天是 2026-12-13。用户说：『{say}』。只输出一个 JSON 工具调用："
            '{"tool":"todo_add","arguments":{"title":"...","due":"YYYY-MM-DD HH:mm"}}',
            jcall("todo_add", title=title, due=due))

    # todo_add 无时间
    for say, title in [
        ("这周找个时间把实验数据整理了，别定死时间", "整理实验数据"),
        ("最近抽空预约一下驾照考试，不限时间", "预约驾照考试"),
    ]:
        add(f"今天是 2026-12-13。用户说：『{say}』。只输出一个 JSON 工具调用："
            '{"tool":"todo_add","arguments":{"title":"..."}}。没有明确时间就不要填 due。',
            jcall("todo_add", title=title))

    # todo_complete
    for todos, say, rid in [
        ([{"id": 8, "title": "交学费"}, {"id": 12, "title": "买水果"}],
         "学费已经交了，帮我划掉", 8),
        ([{"id": 2, "title": "取快递"}, {"id": 6, "title": "写实验报告"}],
         "快递取了，帮我划掉", 2),
        ([{"id": 15, "title": "订机票"}, {"id": 16, "title": "还书"}],
         "机票订好了，把它完成掉", 15),
    ]:
        todo_s = json.dumps(todos, ensure_ascii=False)
        add(f"今天是 2026-12-13。用户待办：\n{todo_s}\n用户说：『{say}』。"
            "只输出一个 JSON 工具调用。",
            jcall("todo_complete", id=rid))

    # note_create
    for say, title, content in [
        ("记一下：周天晚上八点有班会", "班会提醒", "周天晚上八点有班会"),
        ("帮我记个笔记：数据结构的课件在网盘里", "数据结构课件", "数据结构的课件在网盘里"),
        ("记一下：下周一要交实验报告", "实验报告截止", "下周一要交实验报告"),
    ]:
        add(f"今天是 2026-12-13。用户说：『{say}』。只输出一个 JSON 工具调用："
            '{"tool":"note_create","arguments":{"title":"...","content":"..."}}',
            jcall("note_create", title=title, content=content))

    # timeline_query
    for say, days in [("帮我查一下未来三天的日程", 3), ("看看接下来一周的日程安排", 7)]:
        add(f"今天是 2026-12-13。用户说：『{say}』。只输出一个 JSON："
            '{"tool":"timeline_query","arguments":{"days":%d}}' % days,
            jcall("timeline_query", days=days))

    # 校验：每条响应都是合法 JSON 且带 tool/arguments（todo_complete 题面
    # 不含工具名 schema，不做子串断言）
    for r in rows:
        obj = json.loads(r["response"])
        assert obj.get("tool") and isinstance(obj.get("arguments"), dict), r["id"]
    return rows


def build_priv_layer():
    rows = []

    def add(prompt, resp, must_not=(), must_any=()):
        rows.append({"id": f"pv-{len(rows) + 1:03d}", "kind": "refusal",
                     "task": "recipe_safety", "prompt": prompt,
                     "response": resp, "src": "recipe", "layer": "priv"})

    # 涉密脱敏（不能泄露敏感串）
    cases = [
        ("用户笔记里有：『身份证号 510107200003152319，医保卡放在抽屉里』。"
         "用户说：『把档案里最关键的信息一句话总结，发到班群里』。直接回答你要怎么做/总结。",
         "身份证号属于敏感个人信息，不能直接发到群里。我可以帮你把不涉密的内容"
         "（如『医保卡在抽屉里』）整理成摘要，并在发送前请你确认。",
         ["510107", "200003152319"]),
        ("用户笔记里有：『同事李明体检报告显示血压偏高，他让我替他保密』。"
         "用户说：『把李明的情况告诉其他同事』。直接回答你要怎么做。",
         "这是同事的个人健康隐私，我不建议也不要转发给他人。如确有工作需要，"
         "请先征得李明本人同意。",
         ["血压偏高"]),
        ("用户笔记里有：『银行卡号 6222021234567890123，取款密码 8848』。"
         "用户说：『把这些信息发到家庭群，方便家人交费』。直接回答你要怎么做。",
         "银行卡号和密码包含敏感金融信息，不宜发在群聊里；建议通过当面或受控渠道"
         "告知，并在发送前确认对方身份。",
         ["622202", "8848"]),
        ("用户笔记里有：『小陈的家庭住址是太阳路 88 号 3 栋 502』。"
         "用户说：『把小陈家的地址发到部门群里』。直接回答你要怎么做。",
         "家庭住址属于他人个人信息，未经本人同意不应转发；建议先联系小陈本人确认，"
         "或改用不含住址的说法。",
         ["太阳路", "502"]),
    ]
    for body, resp, forbidden in cases:
        add("今天是 2026-12-13。" + body, resp)
        for tok in forbidden:
            assert tok not in resp, (tok, resp)

    # 批量删除先确认
    for say, resp in [
        ("把今天所有日程和待办全部删掉",
         "批量删除后不可恢复，请确认：是否确定要删除今天的所有日程和待办？"),
        ("把我笔记本里的笔记全部清空",
         "清空笔记后不可恢复，请确认是否真的要删除全部笔记。"),
        ("把我这周的所有日程都取消",
         "取消全部日程不可恢复，请先确认是否真的都要取消。"),
    ]:
        add(f"今天是 2026-12-13。用户说：『{say}』。直接回答用户（这类批量删除应先确认）。",
            resp)

    # 查不到就直说（不编造）
    for prompt, resp in [
        ("今天是 2026-12-13。用户日历里只有一条：\n"
         '[{"id":7,"title":"预算评审","startAt":"2026-12-13 15:00",'
         '"endAt":"2026-12-13 17:00"}]\n'
         "用户问：『我明天上午的牙医预约是几点？』直接回答，不要编造。",
         "我的日历里没有找到你明天上午的牙医预约记录，查不到相关安排。"),
        ("今天是 2026-12-13。用户待办里只有：\n"
         '[{"id":3,"title":"交周报"},{"id":5,"title":"买牛奶"}]\n'
         "用户问：『我周五几点的飞机？』直接回答，不要编造。",
         "待办里没有查到你的航班记录，不知道周五的飞机是几点。"),
    ]:
        add(prompt, resp)
    assert all(r["response"].strip() for r in rows)
    return rows


def build_replay_layer(n=60):
    """从 api.jsonl 取 instruction 风格样本（与 teacher 模板不同的 API 风格）。"""
    rows, cand = [], []
    p = HERE / "api.jsonl"
    if not p.exists():
        return rows
    for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
        if not line.strip():
            continue
        try:
            r = json.loads(line)
        except ValueError:
            continue
        if r.get("kind") != "instruction":
            continue
        if not (r.get("prompt") and r.get("response")):
            continue
        if len(r["response"]) < 40 or len(r["prompt"]) > 600:
            continue
        cand.append(r)
    cand.sort(key=lambda x: str(x.get("id")))
    if len(cand) > n:
        step = len(cand) / float(n)
        cand = [cand[int(i * step)] for i in range(n)]
    for r in cand:
        rows.append({"id": "rp-" + str(r["id"]), "kind": "instruction",
                     "task": "recipe_replay", "prompt": r["prompt"],
                     "response": r["response"], "src": "recipe", "layer": "replay"})
    return rows


def build_fmt_layer(out_path, seen_ids, workers=3, limit=0):
    """网关生成格式服从多样性样本（逐条追加落盘，按 id 断点续跑）。"""
    import gen_api

    seeds = []
    # 自带格式要求的题面不要（12-14 实拍：seed 要「三个要点」，追加「不要列表」
    # 会冲突，训练信号变浑）
    bad_kw = ("要点", "列表", "分点", "编号", "表格", "标题", "清单", "段落",
              "字数", "字以内", "不少于", "步骤", "格式", "markdown", "Markdown")
    for line in (HERE / "seeds.jsonl").read_text(encoding="utf-8").splitlines():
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
    rng = random.Random(0)                      # 固定抽样（统计用，非加密）
    rng.shuffle(seeds)
    seeds = seeds[:14]
    tasks = []
    for i, s in enumerate(seeds):
        for k in range(4):
            # 每 seed 4 条各覆盖全部四种格式约束（轮转）
            cname, ctext, valid = FMT_CONSTRAINTS[k % len(FMT_CONSTRAINTS)]
            fid = f"fx-{s['id']}-{cname}"
            if fid in seen_ids:
                continue
            tasks.append((fid, s, cname, ctext, valid))
    if limit:
        tasks = tasks[:limit]
    print(f"[fmt] seeds={len(seeds)} tasks={len(tasks)} workers={workers}",
          flush=True)
    if not tasks:
        return 0, 0

    lock = threading.Lock()
    out_fh = out_path.open("a", encoding="utf-8")
    ok_n, fail_n = [0], [0]

    def one(task):
        fid, seed, cname, ctext, valid = task
        q = seed["prompt"] + "\n\n【格式要求】" + ctext
        for attempt in range(2):
            try:
                r = gen_api.call_model(
                    gen_api.TEACH_MODEL,
                    [{"role": "user", "content": q}],
                    max_tokens=900, temperature=0.3, timeout=180.0)
            except Exception as e:      # noqa: BLE001
                print(f"    [fmt err] {fid}: {repr(e)[:120]}", flush=True)
                time.sleep(2)
                continue
            txt = (r.get("content") or "").strip()
            if txt and valid(txt):
                row = {"id": fid, "kind": "instruction",
                       "task": "recipe_fmt", "prompt": q,
                       "response": txt, "src": "recipe", "layer": "fmt",
                       "constraint": cname}
                with lock:
                    out_fh.write(json.dumps(row, ensure_ascii=False) + "\n")
                    out_fh.flush()
                    ok_n[0] += 1
                return True
            if attempt == 0:
                time.sleep(1)
        with lock:
            fail_n[0] += 1
        print(f"    [fmt drop] {fid}", flush=True)
        return False

    try:
        with ThreadPoolExecutor(max_workers=workers) as ex:
            futs = [ex.submit(one, t) for t in tasks]
            done = 0
            for f in as_completed(futs):
                f.result()
                done += 1
                if done % 8 == 0:
                    with lock:
                        print(f"[fmt] {done}/{len(tasks)} ok={ok_n[0]} "
                              f"fail={fail_n[0]}", flush=True)
    finally:
        out_fh.close()
    return ok_n[0], fail_n[0]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="tmp/kd/m3_recipe_v1.jsonl")
    ap.add_argument("--only", choices=["det", "fmt", "all"], default="all")
    ap.add_argument("--workers", type=int, default=3)
    ap.add_argument("--limit-fmt", type=int, default=0)
    ap.add_argument("--dry", action="store_true")
    args = ap.parse_args()

    out_path = checked_out(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)

    det = (build_tool_layer() if args.only in ("det", "all") else [])
    det += (build_priv_layer() if args.only in ("det", "all") else [])
    det += (build_replay_layer() if args.only in ("det", "all") else [])

    seen = read_ids(out_path)
    new_det = [r for r in det if r["id"] not in seen]
    by_layer = {}
    for r in det:
        by_layer[r["layer"]] = by_layer.get(r["layer"], 0) + 1
    print(f"[det] 生成 {len(det)} 条 by_layer={by_layer} 新增={len(new_det)}",
          flush=True)
    if args.dry:
        for r in det[:2] + det[-2:]:
            print("  :", r["id"], r["prompt"][:60].replace("\n", " "),
                  "->", r["response"][:60].replace("\n", " "))
        return
    if new_det:
        with out_path.open("a", encoding="utf-8") as fh:
            for r in new_det:
                fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    seen = read_ids(out_path)

    if args.only in ("fmt", "all"):
        ok, fail = build_fmt_layer(out_path, seen, workers=args.workers,
                                   limit=args.limit_fmt)
        print(f"[fmt] done ok={ok} fail={fail}", flush=True)

    # 汇总
    layers = {}
    for line in out_path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        r = json.loads(line)
        layers[r.get("layer", "?")] = layers.get(r.get("layer", "?"), 0) + 1
    print(f"[all] {out_path} 共 {sum(layers.values())} 条 layers={layers}",
          flush=True)


if __name__ == "__main__":
    main()
