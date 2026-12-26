#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""评测框架自测：不连手机、不需要模型。"""
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from grader import estimate_tokens, extract_json, grade  # noqa: E402
import run_eval  # noqa: E402


class GraderTest(unittest.TestCase):
    def test_extract_json_fenced(self):
        text = '说明如下：\n```json\n{"a": 1, "b": {"c": true}}\n```\n结束'
        self.assertEqual(extract_json(text), {"a": 1, "b": {"c": True}})

    def test_extract_json_with_prose(self):
        text = '结果是 {"tool":"todo_add","arguments":{"title":"x"}} 请审阅'
        self.assertEqual(extract_json(text)["tool"], "todo_add")

    def test_contains_and_negative(self):
        ok, checks = grade("M2", [
            {"type": "contains_any", "any": ["M2", "第二条"]},
            {"type": "not_contains", "none": ["M1"]},
        ])
        self.assertTrue(ok, checks)

    def test_json_field_equals(self):
        ok, _ = grade('{"tool":"todo_add","confirm":true}', [
            {"type": "json_field_equals", "path": "tool", "value": "todo_add"},
            {"type": "json_field_equals", "path": "confirm", "value": True},
        ])
        self.assertTrue(ok)

    def test_failure_detail(self):
        ok, checks = grade("M1", [{"type": "not_contains", "none": ["M1"]}])
        self.assertFalse(ok)
        self.assertFalse(checks[0].passed)

    def test_token_estimate_monotonic(self):
        self.assertLess(estimate_tokens("你好"), estimate_tokens("你好，世界" * 10))

    def test_fake_answers_pass_all_cases(self):
        data = json.loads((ROOT / "cases.json").read_text(encoding="utf-8"))
        for case in data["cases"]:
            answer = case.get("fake_answer") or run_eval.FAKE_ANSWERS.get(case["id"], "")
            ok, checks = grade(answer, case["checks"])
            self.assertTrue(ok, f"{case['id']} 的 fake 答案未通过: {checks}")

    def test_long_context_builder(self):
        case = {
            "prompt": "q", "checks": [],
            "context": {"seed": "材料。", "target_chars": 1000,
                        "needle": "针", "question": "问？"},
        }
        prompt = run_eval.build_prompt(case)
        self.assertGreaterEqual(len(prompt), 1000)
        self.assertIn("针", prompt)


if __name__ == "__main__":
    unittest.main()
