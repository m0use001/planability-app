"""确定性 OpenAI 兼容 SSE 压测源（供流式掉帧门使用，纯标准库）。

只监听 127.0.0.1，通过 `adb reverse tcp:8099 tcp:8099` 映射到设备/模拟器，
不消耗用户 token、不依赖外网。响应含 reasoning + 长 Markdown（表格/公式/代码块），
按固定帧节拍分片，保证基线与修复版负载逐字节一致。
"""
import http.server
import json
import threading
import time

PORT = 8099
FRAME_S = 1.0 / 30.0

REASONING = (
    "用户要求对长回复做流式渲染压测。需要先分析渲染链路的每个环节：\n"
    "1. token 累积是否每片全量拷贝字符串；\n"
    "2. state 提交是否节流且是否触发全屏重组；\n"
    "3. Markdown 解析与公式渲染是否缓存；\n"
    "4. 思考预览是否限窗；\n"
    "5. 贴底跟随是否每帧额外触发布局。\n"
    "下面按五个维度逐段输出稳定的测试文本，用于对齐帧率统计。\n"
) * 3

BODY = (
    "# 流式渲染压测样本\n\n"
    "这一段是有意构造的长回复，用来在相同负载下对比基线与修复版的真实帧率。"
    "包含中文、English、数字 12345、公式 $E=mc^2$ 与 **粗体**、*斜体*、`行内代码`。\n\n"
    "## 表格\n\n| 环节 | 基线 | 修复 | 备注 |\n|---|---|---|---|\n"
    "| token 拼接 | O(L)/token | O(1) | StringBuilder |\n"
    "| state 提交 | 18Hz | 18Hz | 55ms 节流 |\n"
    "| 可见气泡 | 全量重组 | skip | 回调稳定化 |\n"
    "| 思考预览 | 全文重排 | 尾窗 | 1200 字 |\n\n"
    "## 公式\n\n$$\\int_0^1 x^2 dx = \\frac{1}{3}$$\n\n"
    "## 代码\n\n```kotlin\nfun render(tokens: List<String>) {\n"
    "    val sb = StringBuilder()\n"
    "    tokens.forEach { sb.append(it) }\n"
    "}\n```\n\n"
    "## 列表\n\n"
    + "\n".join(f"- 第 {i} 项：流式渲染压测条目与缓存命中说明" for i in range(1, 41))
    + "\n\n"
    "## 结论\n\n"
    "以上文本重复若干轮，形成足够长的流式输出以采集 gfxinfo 帧统计。\n"
) * 4


def chunks(text: str, size: int = 8):
    for i in range(0, len(text), size):
        yield text[i:i + size]


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        self.rfile.read(length)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "keep-alive")
        self.end_headers()
        try:
            rid = "chatcmpl-streamperf"
            for text, is_reasoning in ((REASONING, True), (BODY, False)):
                for piece in chunks(text, 8):
                    delta = {"reasoning_content": piece} if is_reasoning else {"content": piece}
                    payload = {
                        "id": rid, "object": "chat.completion.chunk", "created": int(time.time()),
                        "model": "streamperf", "choices": [{"index": 0, "delta": delta, "finish_reason": None}],
                    }
                    self.wfile.write(("data: " + json.dumps(payload, ensure_ascii=False) + "\n\n").encode("utf-8"))
                    self.wfile.flush()
                    time.sleep(FRAME_S)
            done = {
                "id": rid, "object": "chat.completion.chunk", "created": int(time.time()),
                "model": "streamperf", "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 1000, "total_tokens": 1100},
            }
            self.wfile.write(("data: " + json.dumps(done) + "\n\n").encode("utf-8"))
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):
        if self.path.endswith("/models"):
            body = json.dumps({"object": "list", "data": [{"id": "streamperf", "object": "model"}]}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_error(404)


if __name__ == "__main__":
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print(f"streamperf mock SSE on 127.0.0.1:{PORT}", flush=True)
    srv.serve_forever()
