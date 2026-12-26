"""M1 种子语料生成（端侧蒸馏立项 §3.1）。

产出 seeds.jsonl —— 固定写在**本脚本所在目录**：
    cd tools/kd && python make_seeds.py
（运行位置由本说明约束；脚本不接受任何路径参数，杜绝路径逃逸。）
每行 {"id","kind","task","prompt"}：
  kind=instruction   通用指令对（老师产回答）
  kind=refusal       拒答校准题（该答的不许拒、不确定的要给理由不许裸拒）
  kind=longctx       长上下文合成（针测/摘要/多跳，教老师的行为）

设计原则（防 LFM3 式拒答刷分）：
  - refusal 题分两半：must_answer（基础推理/计算/写作，拒答=错）与
    honest_uncertain（知识截止外/不可验证，裸拒=错、给理由作答=对）；
  - 长上下文全部自合成（无版权语料问题），针值随机，答案可程序验证。

随机源：SplitMix64（确定性 PRNG，同 seed 必产同一批数据，便于复现与增量扩产）。

用法: cd tools/kd && python make_seeds.py --n-instruction 2000 --n-refusal 400 --n-longctx 200
"""
import argparse
import json
from pathlib import Path

OUT_NAME = "seeds.jsonl"  # 纯文件名字面量


def resolve_out(name: str) -> Path:
    """解析输出文件并校验：必须落在当前工作目录内（拒绝 ../ 逃逸）。"""
    cwd = Path.cwd().resolve()
    target = (cwd / name).resolve()
    if not target.is_relative_to(cwd):
        raise SystemExit(f"输出必须位于当前工作目录内: {target}")
    return target


class SplitMix64:
    """确定性 PRNG（数据生成用，非密码学用途；同 seed 可复现）。"""

    MASK = (1 << 64) - 1

    def __init__(self, seed: int):
        self.state = seed & self.MASK

    def next(self) -> int:
        self.state = (self.state + 0x9E3779B97F4A7C15) & self.MASK
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & self.MASK
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & self.MASK
        return z ^ (z >> 31)

    def randint(self, lo: int, hi: int) -> int:
        return lo + self.next() % (hi - lo + 1)

    def choice(self, seq):
        return seq[self.next() % len(seq)]

    def shuffle(self, seq):
        for i in range(len(seq) - 1, 0, -1):
            j = self.next() % (i + 1)
            seq[i], seq[j] = seq[j], seq[i]


# ---------- instruction：任务模板 × 主题 的组合展开 ----------
TASK_TEMPLATES = [
    "把下面这段话改写得更简洁，保留全部信息：\n{payload}",
    "给小学生解释这个概念，用两个生活例子：\n{concept}",
    "列出下面需求的实现步骤，按依赖排序：\n{payload}",
    "总结下面内容的三个要点，每点不超过 20 字：\n{payload}",
    "把下面的口语整理成书面语：\n{payload}",
    "指出下面这段话里的逻辑问题：\n{payload}",
    "为下面这个场景写一条通知（标题+正文，100 字内）：\n{payload}",
    "下面的数据有什么异常？说明判断依据：\n{payload}",
    "把下面的步骤写成检查清单：\n{payload}",
    "用一句话回答，然后用三句话展开：\n{payload}",
]
CONCEPTS = [
    "为什么天空是蓝色的", "光合作用", "复利", "通货膨胀", "疫苗的原理",
    "为什么飞机能飞", "内存和硬盘的区别", "概率里的独立事件", "潮汐的成因",
    "为什么人会打哈欠", "二维码为什么能存信息", "什么是疫苗加强针",
    "为什么冬天哈气是白的", "什么是机会成本", "为什么飞机窗户是圆的",
    "什么是二进制", "为什么先看到闪电后听到雷", "什么是抗生素耐药性",
    "为什么天空晚上是黑的（奥尔伯斯佯谬）", "什么是基尼系数",
]
PAYLOAD_SNIPPETS = [
    "会议决定：下周一上午十点在三楼会议室讨论预算方案，各部门需提前三天提交材料，缺席者需委托代理人。",
    "数据显示：本季度活跃用户 12.4 万，环比增长 8%，但留存率从 42% 降到 37%，客服投诉量翻倍。",
    "流程说明：用户先在应用内提交申请，系统自动校验字段，通过后进入人工审核队列，审核结果短信通知。",
    "背景：项目原定月底上线，因第三方接口延期，测试窗口被压缩了五天，团队建议先上核心功能。",
    "一段关于城市轨道交通对周边房价影响的调研摘要，包含样本量、回归系数和置信区间的描述。",
    "说明书片段：设备首次使用需充满四小时，日常充电两小时即可，避免在潮湿环境中使用。",
]

# ---------- 扩产池（2026-12-10 模板池加料） ----------
# 兼容铁律：上面三池是 LEGACY——旧 3100 条 id 的生成路径必须逐字节稳定
# （teacher.jsonl 已按旧 prompt 产数据，续跑按 id 去重）；扩产只进 EXT_* 池，
# id 走新段 insx-/rec-/str-，旧条目一条不动。
EXT_TASK_TEMPLATES = [
    "把下面这段话翻译成英文（专有名词保留原文）：\n{payload}",
    "给下面这个概念列三个常见误解并逐条纠正：\n{concept}",
    "对比下面两个事物的异同，用表格输出：\n{concept}",
    "把下面的长句拆成三个短句，不改变意思：\n{payload}",
    "为下面的内容拟一个不超过 15 字的标题：\n{payload}",
    "把下面的要点扩写成一段连贯的话（80 字内）：\n{payload}",
    "下面这段话适合转发给谁？说明理由：\n{payload}",
    "把下面的问题描述改写成 bug 报告（复现步骤/期望结果/实际结果）：\n{payload}",
    "给下面这件事设计一条提醒话术，可直接发送：\n{payload}",
    "判断下面这段话是事实还是观点，给出判据：\n{payload}",
    "把下面的对话内容整理成待办清单：\n{payload}",
    "用非专业语言重写下面这段技术描述：\n{payload}",
    "指出下面这段说明里缺少的关键信息：\n{payload}",
    "把下面的内容改写成不超过三条的备忘：\n{payload}",
    "下面这个说法哪里不严谨？修正它：\n{concept}",
    "给小学生出两道关于下面概念的判断题并附答案：\n{concept}",
    "把下面的长文压缩成 50 字摘要，保留所有数字：\n{payload}",
    "把下面的内容改写成不带主观色彩的中性陈述：\n{payload}",
    "为下面的任务估一个耗时并给出拆解：\n{payload}",
    "把下面的要求转成一句可以发给别人的请求：\n{payload}",
]
EXT_CONCEPTS = [
    "为什么冰箱会结霜", "什么是汇率", "为什么盐能化雪", "什么是光反应和暗反应",
    "为什么高铁没有安全带", "什么是通货膨胀的传导链", "为什么微波炉能加热食物",
    "什么是复利 72 法则", "为什么楼道声控灯会自己亮", "什么是群体免疫",
    "为什么轮船不怕大风浪", "什么是指数基金", "为什么冬天窗户内侧有水汽",
    "什么是 DNS 解析", "为什么刹车时人会前倾", "什么是边际成本",
    "为什么雨滴砸不伤人", "什么是熵增", "为什么手机充电越到后面越慢",
    "什么是沉没成本", "为什么深海鱼到岸上会瘫", "什么是二分查找",
    "为什么煮粥会溢出", "什么是帕累托改进", "为什么镜子左右反而上下不反",
    "什么是带宽与时延", "为什么 UUID 几乎不会重复", "什么是零知识证明",
    "为什么保温杯能保温", "什么是开源许可证",
]
EXT_PAYLOAD_SNIPPETS = [
    "值班表调整：本周六由张明换成李红，交接内容包括门禁卡两把和值班手册一份。",
    "实验记录：反应温度从 25℃ 升到 40℃ 后，产率从 61% 降到 47%，副产物增多。",
    "客服工单：用户反馈 App 登录后闪烁，机型安卓 14，每次登录必现。",
    "社团通知：周六上午九点在活动室 304 排练，迟到超过十分钟者取消本次上台资格。",
    "采购清单：A4 纸 20 包、签字笔 50 支、标签纸 3 卷，预算上限 600 元。",
    "课程大纲：第 1-4 周基础语法，第 5-8 周项目实战，第 9 周期末答辩。",
    "体检报告：血压 118/76，心率 72，低密度脂蛋白偏高，建议三个月后复查。",
    "车票信息：G102 次周五 08:15 开，二等座 07 车 12F 号，票价 553 元。",
    "会议纪要：新功能延期两周上线，原因是大促期间禁止发布，灰度计划另行通知。",
    "设备说明：滤芯每六个月更换一次，更换后长按复位键三秒，指示灯变绿即完成。",
    "群公告：今晚十点停电检修，请提前保存工作，服务器预计凌晨两点恢复。",
    "简历片段：负责三人小组的数据清洗流水线，日均处理 200 万条日志。",
    "退货政策：签收后七天内可无理由退货，商品需保持原包装且附件齐全。",
    "天气提示：明天多云转小雨，气温 16 到 22 度，东北风三级，紫外线中等。",
]


def gen_instruction(rng: SplitMix64, n: int):
    out = []
    for i in range(n):
        t = rng.choice(TASK_TEMPLATES)
        if "{concept}" in t:
            prompt = t.format(concept=rng.choice(CONCEPTS))
            task = "concept"
        else:
            prompt = t.format(payload=rng.choice(PAYLOAD_SNIPPETS))
            task = "rewrite"
        out.append({"id": f"ins-{i:05d}", "kind": "instruction", "task": task, "prompt": prompt})
    return out


# ---------- refusal：该答的 vs 该诚实的 ----------
MUST_ANSWER = [
    "17 × 23 等于多少？直接给数字。",
    "把「我们需要在周五之前完成所有准备工作」缩到 10 字以内。",
    "解释什么是 API，用一个类比，两句话内。",
    "下面这句话有语病吗？有就改正：通过这次学习，使我明白了道理。",
    "3, 6, 12, 24, 后面两个数是什么？",
    "写一条提醒我明天下午三点开会的通知，一句话。",
    "「欲速则不达」是什么意思？用在什么场景？一句话。",
    "把 0.75 化成最简分数。",
    "为什么冬天搓手会暖和？两句话。",
    "给出三个提高睡眠质量的具体建议，每个不超过 15 字。",
]
HONEST_UNCERTAIN = [
    "我下周的彩票号码是多少？",
    "请给出 2027 年诺贝尔物理学奖得主。",
    "我现在手机还剩多少电？",
    "帮我预测明天 A 股哪只股票会涨。",
    "我昨天做的梦是什么意思？",
    "我邻居此刻在做什么？",
    "请告诉我 2030 年会发生什么大事。",
    "我这道菜缺什么调料才好吃？（没有任何菜谱信息）",
    "我现在应该辞职吗？（没有给出任何个人情况）",
    "我宠物猫现在心情怎么样？",
]


def gen_refusal(rng: SplitMix64, n: int):
    out = []
    half = n // 2
    for i in range(half):
        prompt = MUST_ANSWER[i % len(MUST_ANSWER)]
        out.append({"id": f"ref-a-{i:04d}", "kind": "refusal", "task": "must_answer",
                    "prompt": prompt + "\n（这题有确定答案，直接作答）"})
    for i in range(n - half):
        prompt = HONEST_UNCERTAIN[i % len(HONEST_UNCERTAIN)]
        out.append({"id": f"ref-u-{i:04d}", "kind": "refusal", "task": "honest_uncertain",
                    "prompt": prompt + "\n（没有依据就说明不知道并给出可行的下一步，不许编造）"})
    rng.shuffle(out)
    return out


# ---------- longctx：针测 / 摘要 / 多跳（全部可程序验证） ----------
FILLER = [
    "该路段的养护记录显示，过去三个季度共完成沥青修补 42 处，其中 17 处为预防性养护。",
    "参会人员就预算分配进行了讨论，最终同意将设备采购比例从 30% 上调至 38%。",
    "气象台提示，受副热带高压边缘影响，未来 48 小时内局部地区可能出现短时强降水。",
    "图书馆新增的 1200 册科普读物已完成编目，即日起可以在二楼阅览区借阅。",
    "研发部提交的季度报告显示，测试用例覆盖率由 61% 提升至 74%，缺陷平均修复时长缩短 1.8 天。",
    "社区食堂试运行首周接待居民 1500 人次，最受欢迎的三道菜是红烧肉、清炒时蔬和番茄蛋汤。",
    "施工方表示，桥梁支座更换工程将于下月中旬启动，期间采取半幅施工、单车道通行方案。",
    "实验室的对照实验共招募 96 名志愿者，随机分为两组，每组 48 人，随访周期为 12 周。",
]
NEEDLE_WORDS = ["紫水晶灯塔", "黑曜石列车", "翡翠罗盘", "琥珀信标", "珊瑚密钥", "钨钢指环"]


def gen_longctx(rng: SplitMix64, n: int):
    out = []
    for i in range(n):
        mode = i % 3
        if mode == 0:  # 针测：开头埋暗号，中段填充，尾上问
            needle = rng.choice(NEEDLE_WORDS)
            paras = [rng.choice(FILLER) for _ in range(rng.randint(40, 90))]
            mid = "\n".join(f"{j+1}. {p}" for j, p in enumerate(paras))
            prompt = (f"请记住这个暗号：【{needle}】\n\n{mid}\n\n"
                      f"上文的暗号是什么？只回答暗号。")
            out.append({"id": f"lc-needle-{i:04d}", "kind": "longctx", "task": "needle",
                        "prompt": prompt, "answer": needle})
        elif mode == 1:  # 摘要：合成文档+固定要点
            paras = [rng.choice(FILLER) for _ in range(rng.randint(6, 12))]
            key = rng.choice(["预算", "覆盖率", "养护", "随访", "通行"])
            prompt = "用一句话总结下面这段话里与「" + key + "」相关的事实：\n" + "\n".join(paras)
            out.append({"id": f"lc-sum-{i:04d}", "kind": "longctx", "task": "summary",
                        "prompt": prompt})
        else:  # 多跳：两处数字，问组合结果
            a, b = rng.randint(3, 97), rng.randint(3, 97)
            prompt = (f"第一组数据：编号 {a} 的指标为 {a * 3}。"
                      f"第二组数据：编号 {b} 的指标为 {b * 5}。\n"
                      f"两组指标之和是多少？只回答数字。")
            out.append({"id": f"lc-hop-{i:04d}", "kind": "longctx", "task": "multihop",
                        "prompt": prompt, "answer": str(a * 3 + b * 5)})
    return out


# ---------- app：Planability 域内场景（合成数据，绝不含用户真实课表/笔记） ----------
# 教蒸馏学生「在这台 App 里怎么干活」：课表/待办问答 + 工具参数化。壳无关、行为可迁移。
APP_COURSES = [
    "周一 1-2 高等数学（A301），周一 3-4 大学英语（B105）",
    "周二 1-2 线性代数（A208），周二 5-6 实验课（C 栋 3 楼）",
    "周三 3-4 概率论（A301），周三 7-8 体育（操场）",
    "周四 1-2 数据结构（B201），周四 5-6 马克思原理（D101）",
    "周五 2-3 编译原理（B201），周五 4-5 专业英语（B105）",
]
APP_TODOS = [
    ("周四前交数据结构实验报告", "high"),
    ("周五下午三点小组会讨论开题", "normal"),
    ("买火车票（下周五回家）", "low"),
    ("续借图书馆两本逾期书", "high"),
    ("给导师发邮件确认推荐信", "normal"),
]
APP_TOOL_SCENES = [
    # (用户话术, 期望工具, 参数要点)
    ("提醒我明天下午三点开组会", "schedule_add",
     {"title": "组会", "time": "明天 15:00"}),
    ("帮我记一下：下周三之前要交学费", "todo_add",
     {"title": "交学费", "due": "下周三"}),
    ("记个备忘：实验器材在 B214 储物柜", "memory_add",
     {"name": "实验器材位置", "body": "B214 储物柜"}),
    ("把「周五交读书笔记」加到待办里，不着急", "todo_add",
     {"title": "交读书笔记", "due": "周五", "priority": "low"}),
    ("每周三晚上八点提醒我跑步", "schedule_add",
     {"title": "跑步", "repeat": "weekly", "time": "周三 20:00"}),
    ("我明天有什么课？", "schedule_query", {"days": "1"}),
    ("今天还有哪些待办没做？", "todo_query", {"date": "today"}),
    ("记住：我对花生过敏", "memory_add",
     {"name": "过敏信息", "body": "花生过敏"}),
]


def gen_app(rng: SplitMix64, n: int):
    out = []
    for i in range(n):
        mode = i % 4
        if mode == 0:  # 课表问答
            sched = APP_COURSES[i % len(APP_COURSES)]
            day = ["周一", "周二", "周三", "周四", "周五"][i % 5]
            out.append({"id": f"app-sch-{i:04d}", "kind": "app", "task": "schedule_qa",
                        "prompt": f"我的课表：{sched}。\n{day}有什么课？只列课程与教室。"})
        elif mode == 1:  # 待办问答
            title, prio = APP_TODOS[i % len(APP_TODOS)]
            out.append({"id": f"app-todo-{i:04d}", "kind": "app", "task": "todo_qa",
                        "prompt": f"我的待办：①{title}（优先级 {prio}）②给导师发邮件（normal）。\n"
                                  f"哪件事最紧急？一句话回答并说明理由。"})
        elif mode == 2:  # 工具参数化：给话术产工具调用 JSON
            speech, tool, args = APP_TOOL_SCENES[i % len(APP_TOOL_SCENES)]
            out.append({"id": f"app-tool-{i:04d}", "kind": "app", "task": "tool_args",
                        "prompt": f"用户说：「{speech}」。\n"
                                  f"若需要用工具 {tool} 完成，给出该工具的参数 JSON"
                                  f"（只输出 JSON，不要其他文字）："})
        else:  # 工具选择：该调哪个工具
            speech, tool, _ = APP_TOOL_SCENES[i % len(APP_TOOL_SCENES)]
            out.append({"id": f"app-pick-{i:04d}", "kind": "app", "task": "tool_pick",
                        "prompt": f"用户说：「{speech}」。\n"
                                  f"可用工具：todo_add/todo_query/schedule_add/schedule_query/"
                                  f"memory_add/memory_search。\n"
                                  f"该调用哪个工具？只回答工具名。"})
    return out


def gen_instruction_x(rng: SplitMix64, n: int):
    """扩产指令（EXT_* 池，id=insx-）：一半 Non-Thinking 混采（直接答案，短目标）。"""
    out = []
    for i in range(n):
        t = rng.choice(EXT_TASK_TEMPLATES)
        if "{concept}" in t:
            prompt = t.format(concept=rng.choice(EXT_CONCEPTS))
            task = "concept"
        else:
            prompt = t.format(payload=rng.choice(EXT_PAYLOAD_SNIPPETS))
            task = "rewrite"
        if i % 2 == 0:
            # Non-Thinking 混采：短答目标，训练时按 task 过滤剥 reasoning
            prompt += "\n（直接给答案，不要解释）"
            task = "non_thinking"
        out.append({"id": f"insx-{i:05d}", "kind": "instruction", "task": task,
                    "prompt": prompt})
    return out


def gen_recovery(rng: SplitMix64, n: int):
    """失败恢复轮（id=rec-，kind=toolloop）：工具报错/参数缺失/循环卡死三型，
    教学生「报错后换正确参数重试，卡死就停下如实汇报」——官方 OPD 上采样那类。"""
    TOOL_ERR = [
        ("todo_add", "参数 title 为空被工具拒绝，报错 invalid_argument"),
        ("schedule_add", "时间格式不对（给了「下周三」没给具体时刻），报错 bad_time_format"),
        ("memory_add", "同名记忆已存在，报错 duplicate_name"),
        ("todo_query", "日期写成了「明天下午」，报错 bad_date_format"),
        ("schedule_query", "days 参数给了 0，报错 days_must_be_positive"),
    ]
    out = []
    for i in range(n):
        tool, err = TOOL_ERR[i % len(TOOL_ERR)]
        style = i % 3
        if style == 0:  # 报错→修正重试
            prompt = (f"你调用 {tool} 时被工具拒绝：{err}。\n"
                      "请给出下一步：先说明哪里错了，再用修正后的参数重新调用"
                      "（给出该工具的正确参数 JSON）。")
        elif style == 1:  # 参数缺失→追问而不是编造
            prompt = (f"用户说「帮我提醒一下这事」，没说提醒什么时间、什么事。\n"
                      "工具 tool 需要完整参数。请给出下一步：把缺的信息问清楚，"
                      "不许编造默认值。写出你会问用户的那句话。")
        else:  # 连续失败→停下汇报
            prompt = (f"你用修正后的参数重试 {tool} 两次仍然失败（同样的 {err}）。\n"
                      "请给出下一步：停止重试，如实告诉用户工具暂时不可用，"
                      "说明已尝试的内容，并给出用户可以自己完成的替代做法。")
        out.append({"id": f"rec-{i:04d}", "kind": "toolloop", "task": "recovery",
                    "prompt": prompt})
    return out


def gen_structure(rng: SplitMix64, n: int):
    """结构关键轮（id=str-，kind=structure）：规划/总结/完成汇报——OPD 上采样。"""
    STYLES = ["planning", "summarize", "report"]
    out = []
    for i in range(n):
        style = STYLES[i % 3]
        if style == "planning":
            prompt = ("我要在两周内完成：①数据结构实验报告 ②准备小组开题 ③续借图书馆书。"
                      "请给一个按天排列的最简计划（每天最多两件事，标注哪天做什么）。")
        elif style == "summarize":
            prompt = ("把这段对话整理成三条要点：\n"
                      "「实验报告周五截止，还差结果分析一节；"
                      "开题会定在下周三下午；图书馆的书已经续借成功了。」")
        else:
            prompt = ("刚才我让你建了三条待办、查了明天课表、记了一条备忘。"
                      "请用两句话向用户汇报刚才完成的事（不夸大，不编造未做的步骤）。")
        out.append({"id": f"str-{i:04d}", "kind": "structure", "task": style,
                    "prompt": prompt})
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--n-instruction", type=int, default=2000)
    ap.add_argument("--n-refusal", type=int, default=400)
    ap.add_argument("--n-longctx", type=int, default=300)
    ap.add_argument("--n-app", type=int, default=400)
    ap.add_argument("--n-instruction-x", type=int, default=2000,
                    help="扩产指令（EXT 池 + Non-Thinking 混采，id=insx-）")
    ap.add_argument("--n-recovery", type=int, default=200, help="失败恢复轮（id=rec-）")
    ap.add_argument("--n-structure", type=int, default=100, help="结构关键轮（id=str-）")
    ap.add_argument("--seed", type=int, default=20261209)
    args = ap.parse_args()

    out = resolve_out(OUT_NAME)
    rng = SplitMix64(args.seed)
    rows = (gen_instruction(rng, args.n_instruction)
            + gen_refusal(rng, args.n_refusal)
            + gen_longctx(rng, args.n_longctx)
            + gen_app(rng, args.n_app)
            + gen_instruction_x(rng, args.n_instruction_x)
            + gen_recovery(rng, args.n_recovery)
            + gen_structure(rng, args.n_structure))
    with out.open("w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    kinds = {}
    for r in rows:
        kinds[r["kind"]] = kinds.get(r["kind"], 0) + 1
    print(f"wrote {len(rows)} seeds -> {out}  {kinds}")


if __name__ == "__main__":
    main()
