"""流式掉帧门（会红的门）：确定性负载 + 模拟器 gfxinfo 帧统计对账。

前置：
  1. python tools/streamperf/mock_sse.py 已在本机 127.0.0.1:8099 运行；
  2. adb reverse tcp:8099 tcp:8099 已指向被测设备；
  3. 只允许对 emulator-* 运行（日用机严禁 install -r / 无守护改库）。

用法：
  python tools/streamperf/run_gate.py --apk app/build/outputs/apk/debug/app-debug.apk \
      --serial emulator-5554 --tag fixed --baseline-json tools/streamperf/result-baseline.json

判据：janky% <= --max-jank，p90 不劣于基线 +4ms，MdPerf>25ms 行数不劣于基线。
"""
import argparse
import json
import pathlib
import re
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parents[2]
PKG = "io.github.m0use001.planability"
ADB = "adb"
PROMPT = "run stream perf gate"
LATIN_IME = "com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME"

SQL_BASE = (
    "DELETE FROM projects;\n"
    "INSERT INTO projects(id,name,emoji,iconKey,pinned,dirPath,archived,createdAt,updatedAt) "
    "VALUES(1,'StreamPerf','📊','default',1,'',0,strftime('%s','now')*1000,strftime('%s','now')*1000);\n"
    "DELETE FROM ai_providers WHERE name='StreamPerf';\n"
    "INSERT INTO ai_providers(name,iconKey,baseUrl,apiFormat,apiKey,authStyle,enabled,builtin,sort) "
    "VALUES('StreamPerf','cloud','http://127.0.0.1:8099/v1','openai','','bearer',1,0,99);\n"
    "INSERT INTO ai_models(providerId,name,tags,enabled) "
    "VALUES((SELECT max(id) FROM ai_providers),'streamperf','',1);\n"
    "INSERT OR REPLACE INTO settings(key,value) VALUES('ai.activeModelId',(SELECT max(id) FROM ai_models));\n"
    "INSERT OR REPLACE INTO settings(key,value) VALUES('shell.freeze.homeinput.project','1');\n"
)
SQL_CLEAN = "DELETE FROM chat_messages;\nDELETE FROM chat_sessions;\n"


def safe_path(raw: str) -> pathlib.Path:
    p = (ROOT / raw).resolve() if not pathlib.Path(raw).is_absolute() else pathlib.Path(raw).resolve()
    if not p.is_relative_to(ROOT):
        raise SystemExit(f"路径必须在仓库内：{raw}")
    return p


def adb(serial, *args, stdin=None, check=True):
    cmd = [ADB, "-s", serial, *args]
    p = subprocess.run(cmd, input=stdin, capture_output=True, text=True,
                       encoding="utf-8", errors="replace", shell=False)
    if check and p.returncode:
        raise RuntimeError(f"adb {' '.join(args)} failed: {p.stderr or p.stdout}")
    return p.stdout.strip()


def run_sql(serial, sql: str):
    # SQL 走 stdin，不拼任何 shell 命令字符串
    return subprocess.run(
        [ADB, "-s", serial, "shell", "run-as", PKG, "sqlite3", "databases/planability.db"],
        input=sql, capture_output=True, text=True, encoding="utf-8", errors="replace",
        shell=False, check=True,
    ).stdout.strip()


def parse_gfx(text):
    def grab(pat, cast=float):
        m = re.search(pat, text)
        return cast(m.group(1)) if m else None
    return {
        "frames": grab(r"Total frames rendered:\s*(\d+)", int),
        "janky": grab(r"Janky frames:\s*(\d+)", int),
        "janky_pct": grab(r"Janky frames:\s*\d+\s*\(([\d.]+)%\)"),
        "p50": grab(r"50th percentile:\s*(\d+)ms", int),
        "p90": grab(r"90th percentile:\s*(\d+)ms", int),
        "p95": grab(r"95th percentile:\s*(\d+)ms", int),
    }


def wait_stream(serial, timeout=180):
    t0 = time.time()
    while time.time() - t0 < timeout:
        s = run_sql(serial, "SELECT status FROM chat_messages ORDER BY id DESC LIMIT 1;\n")
        if s and s != "streaming":
            return s
        time.sleep(2)
    raise TimeoutError("流式未在 180s 内结束")


def ui_dump(serial):
    out = adb(serial, "shell", "uiautomator", "dump", "/sdcard/window.xml", check=False)
    # uiautomator dump 输出 XML 到设备，回读走 cat；避免任何 shell 拼接
    return adb(serial, "shell", "cat", "/sdcard/window.xml", check=False)


def wait_ui(serial, needle, timeout=25):
    t0 = time.time()
    while time.time() - t0 < timeout:
        ui_dump(serial)
        if needle in adb(serial, "shell", "cat", "/sdcard/window.xml", check=False):
            return True
        time.sleep(1)
    return False


def tap(serial, x, y):
    adb(serial, "shell", "input", "tap", str(x), str(y))


def run_once(serial, apk, tag, fresh_db=True):
    if not serial.startswith("emulator-"):
        raise SystemExit(f"安全闸：只允许 emulator-* 运行帧率门，拒绝 {serial}")
    print(f"[{tag}] install {apk.name}", flush=True)
    adb(serial, "install", "-r", str(apk))
    adb(serial, "reverse", "tcp:8099", "tcp:8099")
    adb(serial, "shell", "am", "force-stop", PKG)
    if fresh_db:
        run_sql(serial, SQL_CLEAN)
    run_sql(serial, SQL_BASE)
    adb(serial, "shell", "am", "start", "-n", f"{PKG}/.LauncherPal0Day")
    # 首页底栏「信息」出现即就绪（不要钉首页问候语，它会被导入提示条替换）
    if not wait_ui(serial, "首页", timeout=30):
        raise RuntimeError("首页未就绪")
    tap(serial, 791, 2227)
    if not wait_ui(serial, "向工作台提问", timeout=15):
        tap(serial, 791, 2227)
        if not wait_ui(serial, "向工作台提问", timeout=10):
            raise RuntimeError("未进入 AI 会话页")
    # 项目由 UiFreeze 内存镜像托管，直接写 KV 会被启动后覆盖 → 走 UI 选择一次
    if "选择项目" in adb(serial, "shell", "cat", "/sdcard/window.xml", check=False):
        tap(serial, 223, 557)
        if not wait_ui(serial, "StreamPerf", timeout=15):
            raise RuntimeError("项目选择面板未出现 StreamPerf")
        tap(serial, 517, 2049)
        if not wait_ui(serial, "向工作台提问", timeout=10):
            raise RuntimeError("选完项目未回到会话页")
    adb(serial, "shell", "dumpsys", "gfxinfo", PKG, "reset")
    adb(serial, "shell", "logcat", "-c", "-s", "MdPerf")
    orig_ime = adb(serial, "shell", "settings", "get", "secure", "default_input_method")
    try:
        # 中文 IME（Trime）会把 input text 转拼音 → 临时切 LatinIME，结束恢复
        adb(serial, "shell", "ime", "set", LATIN_IME)
        time.sleep(0.5)
        tap(serial, 540, 754)
        time.sleep(0.5)
        # 清掉可能残留的草稿
        for _ in range(30):
            adb(serial, "shell", "input", "keyevent", "67")
        adb(serial, "shell", "input", "text", PROMPT.replace(" ", "%s"))
        if not wait_ui(serial, "stream", timeout=5):
            tap(serial, 540, 754)
            time.sleep(0.5)
            adb(serial, "shell", "input", "text", PROMPT.replace(" ", "%s"))
            if not wait_ui(serial, "stream", timeout=5):
                raise RuntimeError("输入未落入输入框")
        tap(serial, 816, 1091)
        # 确认消息已发出（10s 内出现 user 行），免得空等 180s
        t0 = time.time()
        while time.time() - t0 < 10 and not run_sql(serial, "SELECT id FROM chat_messages LIMIT 1;\n"):
            time.sleep(1)
        if not run_sql(serial, "SELECT id FROM chat_messages LIMIT 1;\n"):
            raise RuntimeError("发送未产生消息（项目未选中或发送键未启用）")
        status = wait_stream(serial)
        gfx = parse_gfx(adb(serial, "shell", "dumpsys", "gfxinfo", PKG))
        mdperf = adb(serial, "shell", "logcat", "-d", "-s", "MdPerf", check=False)
    finally:
        if orig_ime:
            adb(serial, "shell", "ime", "set", orig_ime)
    result = {
        "tag": tag, "final_status": status, "gfx": gfx,
        "mdperf_slow_lines": len([l for l in mdperf.splitlines() if "compose=" in l]),
    }
    print(f"[{tag}] {json.dumps(result, ensure_ascii=False)}", flush=True)
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", required=True)
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--tag", default="fixed")
    ap.add_argument("--baseline-json", default="")
    # 模拟器软渲染基线 janky=78.41% / p90=200ms；修复版 58.74% / p90=36ms。
    # 门阈值取 65%（基线必红、修复版必绿），真机硬件渲染会远低于此值。
    ap.add_argument("--max-jank", type=float, default=65.0)
    args = ap.parse_args()
    apk = safe_path(args.apk)
    r = run_once(args.serial, apk, args.tag)
    if args.baseline_json:
        bp = safe_path(args.baseline_json)
        with bp.open(encoding="utf-8") as f:
            b = json.load(f)
        bg, rg = b["gfx"], r["gfx"]
        ok = (rg["janky_pct"] is not None and rg["janky_pct"] <= args.max_jank and
              rg["p90"] <= bg["p90"] + 4 and
              r["mdperf_slow_lines"] <= b["mdperf_slow_lines"])
        print(f"GATE {'PASS' if ok else 'FAIL'} jank {bg['janky_pct']}% -> {rg['janky_pct']}% "
              f"(max {args.max_jank}%), p90 {bg['p90']} -> {rg['p90']}, "
              f"MdPerf>25ms {b['mdperf_slow_lines']} -> {r['mdperf_slow_lines']}", flush=True)
        if not ok:
            sys.exit(1)
    out = ROOT / "tools" / "streamperf" / ("result-" + args.tag + ".json")
    with out.open("w", encoding="utf-8") as f:
        json.dump(r, f, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
