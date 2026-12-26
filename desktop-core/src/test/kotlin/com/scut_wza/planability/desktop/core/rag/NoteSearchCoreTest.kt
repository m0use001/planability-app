package io.github.m0use001.planability.desktop.core.rag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 笔记全库搜索 + 问笔记检索核心（2026-12-20 phone-c 第十七批，桌面壳 Top4）。
 * 手机真源 = NoteSearch（RRF/分词/snippet）+ KbAsk（覆盖度拒答/噪声判定）。
 * 植入故障已验证：删 tokenize 的 CJK 二元组分支 → 中文用例红；撤 SEMANTIC_GATE 常量 → 判定用例红。
 */
class NoteSearchCoreTest {

    private fun rec(id: String, title: String, body: String) = NoteRec(id, title, body, 0L)

    // ---------- tokenize ----------

    @Test
    fun `分词_ASCII词加CJK二元组`() {
        val ts = NoteSearchCore.tokenize("误差曲线 error")
        assertTrue("误差" in ts && "差曲" in ts && "曲线" in ts)
        assertTrue("error" in ts)
        // 单 CJK 字保留、去重、封顶
        assertEquals(listOf("好"), NoteSearchCore.tokenize("好"))
        assertTrue(NoteSearchCore.tokenize("好的好的好的", 3).size <= 3)
    }

    // ---------- lexicalIds ----------

    @Test
    fun `词法评分_标题命中加权且排序稳定`() {
        val recs = listOf(
            rec("a", "微积分笔记", "讲极限与导数"),
            rec("b", "英语", "提到微积分的概念"),
            rec("c", "无关", "完全没关系的内容"),
        )
        val ids = NoteSearchCore.lexicalIds("微积分", recs)
        // a 标题命中（加权 1.7）> b 正文命中（1.0）> c 不出现
        assertEquals(listOf("a", "b"), ids)
    }

    @Test
    fun `空查询或空库返回空`() {
        assertTrue(NoteSearchCore.lexicalIds("  ", listOf(rec("a", "t", "b"))).isEmpty())
        assertTrue(NoteSearchCore.lexicalIds("词", emptyList()).isEmpty())
    }

    // ---------- snippet ----------

    @Test
    fun `片段_命中词附近窗口_无命中退首行`() {
        // 前导足够长（> window/2=20 字），窗口应从命中附近起、带前导省略号
        val r = rec("a", "题目", "这一段是很长的前导文字完全没有命中词汇的概念，" + "误差曲线在这一段的中间部分出现。" + "尾巴部分继续凑长度。")
        val s = NoteSearchCore.snippet(r, "误差曲线", 40)
        assertTrue("误差曲线" in s)
        assertTrue("窗口从命中附近取（前导带省略号）", s.startsWith("…"))
        // 无命中 → 首行兜底
        val s2 = NoteSearchCore.snippet(r, "不存在词", 40)
        assertTrue(s2.startsWith("这一段是很长的前导"))
    }

    // ---------- 覆盖度与判定 ----------

    @Test
    fun `覆盖率_命中词元比例`() {
        val c = NoteSearchCore.coverageRatio("误差 曲线", "误差曲线都在这段里")
        assertTrue(c > 0.0)
        assertEquals(0.0, NoteSearchCore.coverageRatio("误差 曲线", "完全无关"), 1e-9)
    }

    @Test
    fun `inDomain_覆盖门或语义门_必须有证据`() {
        assertTrue(NoteSearchCore.inDomain(false, 0.5, -1f))
        assertTrue(NoteSearchCore.inDomain(false, 0.0, 0.5f))
        assertFalse(NoteSearchCore.inDomain(false, 0.1, -1f))
        assertFalse(NoteSearchCore.inDomain(true, 0.9, 0.9f)) // 无证据一律否
    }

    @Test
    fun `isNoise_门未过且覆盖干净为零`() {
        assertTrue(NoteSearchCore.isNoise(false, 0.0))
        assertFalse(NoteSearchCore.isNoise(false, 0.1))
        assertFalse(NoteSearchCore.isNoise(true, 0.0))
    }
}
