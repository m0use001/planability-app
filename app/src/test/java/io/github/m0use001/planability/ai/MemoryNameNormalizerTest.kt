package io.github.m0use001.planability.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 记忆名规范化（2026-12-16 加）。
 *
 * 用例全部取自**真机库里的真实脏名**（项目 13 微积分，2026-12-16 取证）：
 * 模型把发言编号、scene 句、整段叙事当 name，写入侧零校验 → 脏名直接变成文件名。
 */
class MemoryNameNormalizerTest {

    @Test
    fun `发言编号标记被剥掉`() {
        assertEquals("学习微积分", MemoryNameNormalizer.normalize("用户 #1146 学习微积分"))
        assertEquals("学习微积分", MemoryNameNormalizer.normalize("[用户 #1146] 学习微积分"))
    }

    @Test
    fun `scene 句当 name 时只留宾语`() {
        assertEquals("方程学习", MemoryNameNormalizer.normalize("我在和用户做方程学习"))
        assertEquals("心理学习作英文Essay", MemoryNameNormalizer.normalize("在用户做心理学习作英文Essay"))
    }

    @Test
    fun `副标题破折号被截断`() {
        assertEquals(
            "个人小说写作",
            MemoryNameNormalizer.normalize("在用户做个人小说写作 - ◆宇宙平行世界设定")
        )
    }

    @Test
    fun `整句叙述降级为短语（优先用描述）`() {
        val raw = "在 11-13 日用户发言后，助手确认用户 #6920 指出正常人用三角法算 det大方矩阵"
        val out = MemoryNameNormalizer.normalize(raw, "用户指出正常人默认用三角法算 det")
        assertFalse("不能是整句", out.length > MemoryNameNormalizer.MAX_LEN)
        assertFalse("不能带编号", out.contains("#"))
        assertTrue("要保留信息：$out", out.contains("三角"))
    }

    @Test
    fun `名字不能带编号、不能是长句、不能含非法文件名字符`() {
        val samples = listOf(
            "用户 #1146 学习微积分",
            "我在和用户做方程学习",
            "在用户做个人小说写作 - ◆宇宙平行世界设定",
            "在 11-13 日用户发言后，助手确认用户 #6920 指出正常人用三角法算 det大方矩阵",
            "a/b:c*d?e\"f<g>h|i"
        )
        for (s in samples) {
            val out = MemoryNameNormalizer.normalize(s, "兜底描述")
            // 长度：含中文的「句子型名字」收成短语（≤12）；合规 ASCII slug 原样保留（≤40）
            val limit = if (out.any { it.code > 127 }) MemoryNameNormalizer.MAX_LEN else 40
            assertFalse("名字过长：$s -> $out", out.length > limit)
            assertFalse("名字带编号：$s -> $out", out.contains("#"))
            assertFalse("名字含非法字符：$s -> $out", out.any { it in "\\/:*?\"<>|" })
            assertTrue("名字不能空：$s", out.isNotBlank())
        }
    }

    @Test
    fun `空名退化不崩`() {
        assertEquals("memory", MemoryNameNormalizer.normalize(""))
        assertEquals("memory", MemoryNameNormalizer.normalize("   "))
        assertEquals("学习微积分的方法", MemoryNameNormalizer.normalize("", "学习微积分的方法"))
    }

    @Test
    fun `合规名原样保留`() {
        assertEquals("calculus-progress-gap-1105", MemoryNameNormalizer.normalize("calculus-progress-gap-1105"))
        assertEquals("体测规划", MemoryNameNormalizer.normalize("体测规划"))
        assertEquals("sqrt-x2-sign-gap", MemoryNameNormalizer.normalize("sqrt-x2-sign-gap"))
    }

    @Test
    fun `scene 里的编号标记被剥掉但句子保留`() {
        assertEquals(
            "决定以体测为目标，包含六项应试重点。",
            MemoryNameNormalizer.cleanScene("用户 #7075 决定以体测为目标，包含六项应试重点。")
        )
    }

    @Test
    fun `写入路径必须走规范化器（源码级回归网）`() {
        var d = java.io.File("").absoluteFile
        while (d != null && !java.io.File(d, "settings.gradle.kts").exists()) d = d.parentFile
        val src = java.io.File(
            d, "app/src/main/java/io/github/m0use001/planability/ai/MemoryOpPlan.kt"
        ).readText()
        assertTrue(
            "parseMemoryOps 又绕过规范化器直接用模型的名字（脏名会再变成脏文件名）",
            src.contains("MemoryNameNormalizer.normalize")
        )
        assertTrue(
            "scene 也要过 cleanScene（模型爱写「用户 #7075 …」这种带编号的句子）",
            src.contains("MemoryNameNormalizer.cleanScene")
        )
    }
}
