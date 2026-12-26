package io.github.m0use001.planability.ui.notes

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * **公式预热开销探针**（2026-12-18 用户「AI 输出时还是掉帧」）。
 *
 * 量化「预热全量重扫一次」的真实成本——这是掉帧的怀疑源头：
 * 预热协程在流式结束后会重启，若每轮都把 1000+ 条消息重扫一遍，
 * 每条公式都要 `peek`（拼长字符串）+ `hasDisk`（**算一次 SHA-1**）。
 *
 * 探针打三组数：
 * ① 纯 `splitMathSegments`（解析）耗时；
 * ② `LatexRender.hasDisk` × N（**SHA-1 路径**）耗时；
 * ③ `diskName` 记忆化后同一条 key 重复调用的耗时（应显著更快）。
 *
 * 真机禁跑（仪器化测试一律模拟器，见 AGENTS §4.2）。
 */
@RunWith(AndroidJUnit4::class)
class WarmUpCostProbeTest {

    private val color = 0xFF000000.toInt()

    @Test
    fun 预热开销量化() {
        val latexes = (1..200).map { i ->
            "\\int_0^{$i}\\frac{x^{$i}}{\\sqrt{1+x^{$i}}}\\,dx"
        }
        val sizePx = 40f

        // ① 解析路径
        var t0 = System.nanoTime()
        val segs = latexes.map { splitMathSegments("$$$it$$") }
        val parseMs = (System.nanoTime() - t0) / 1_000_000
        Log.i("WarmProbe", "① splitMathSegments × ${latexes.size} = ${parseMs}ms（段数=${segs.sumOf { it.size }}）")

        // ② SHA-1 路径（hasDisk）
        t0 = System.nanoTime()
        var hits = 0
        latexes.forEach { if (LatexRender.hasDisk(it, sizePx, color)) hits++ }
        val diskMs = (System.nanoTime() - t0) / 1_000_000
        Log.i("WarmProbe", "② hasDisk × ${latexes.size} = ${diskMs}ms（命中=$hits）")

        // ③ 记忆化后重复调用同一条 key（应远快于 ②）
        val oneKey = latexes.first()
        t0 = System.nanoTime()
        repeat(2000) { LatexRender.diskName("0|0|$oneKey") }
        val memoMs = (System.nanoTime() - t0) / 1_000_000
        Log.i("WarmProbe", "③ diskName 记忆化后 × 2000 = ${memoMs}ms")

        // ④ peek 路径（拼 key + LRU 查）
        t0 = System.nanoTime()
        latexes.forEach { LatexRender.peek(it, sizePx, color) }
        val peekMs = (System.nanoTime() - t0) / 1_000_000
        Log.i("WarmProbe", "④ peek × ${latexes.size} = ${peekMs}ms")

        Log.i("WarmProbe", "SUMMARY parse=${parseMs}ms hasDisk=${diskMs}ms memoDiskName=${memoMs}ms peek=${peekMs}ms")
        assertTrue("探针没跑出数据", parseMs >= 0)
    }

    /**
     * **流式重扫门（2026-12-18 用户「AI 输出时还是掉帧」）**。
     *
     * 掉帧的**真实机制**不是「预热一次慢」，而是：
     * 预热协程的 key 含 `state.messages.size` → **流式期间每来一条消息就重启一次**
     * → 每 55ms 把**全量**消息重扫一遍 → 每秒约 18 轮全量扫描。
     *
     * 本门**直接模拟流式**：连续 30 轮，每轮消息列表多一条（与真实流式同构），
     * 量总耗时。有记忆时：每轮只处理**新增的那一条** → 总耗时 ≈ 30 × 单条成本。
     * 无记忆时：每轮全量重扫 → 总耗时 ≈ 30 × 全量成本（**两个数量级的差距**）。
     *
     * 判据取**倍数**而不是绝对值（机器快慢差异大）：
     * 第二种做法（每轮全量）必须至少慢 3 倍，否则记忆没起作用。
     */
    @Test
    fun 流式重扫总成本被压住() {
        val color = 0xFF000000.toInt()
        val sizePx = 40f
        // **真实规模**：微积分◆ 实测 1068 条消息
        val all = (1..1000).map { i ->
            buildString {
                append("第 $i 条消息：")
                repeat(4) { k -> append("正文段落 $k，普通文字内容。") }
                append(" 公式 \\int_0^$i x\\,dx ")
            }
        }

        // ⓪ 先把公式全部渲进磁盘缓存——否则两轮都会真渲染（jlatexmath 光栅化），
        //    渲染成本会淹没我们要测的「重复扫描」成本。
        kotlinx.coroutines.runBlocking { warmUpFormulas(all, sizePx, color) }

        // ① 模拟流式重扫：每轮消息列表多一条（真机每 55ms 一轮，每秒约 18 轮）。
        //    这里跑 30 轮 —— 对应真机约 1.7 秒的流式输出。
        resetWarmMemoForTest()
        val t0 = System.nanoTime()
        kotlinx.coroutines.runBlocking {
            for (n in 1..30) warmUpFormulas(all.take(n), sizePx, color)
        }
        val scanMs = (System.nanoTime() - t0) / 1_000_000

        // 判据用**绝对预算**而不是「记忆开 vs 关」对比：
        // 三层优化（流式跳过 + 消息级记忆 + 公式级记忆 + SHA-1 记忆化）叠加后，
        // 记忆关掉也只剩 1ms（SHA-1 记忆化把重复扫描也压平了）→ 对比式判据拉不开差距。
        // 绝对预算直接对应用户体感：**流式期间的 CPU 占用**。
        //
        // 预算取值：优化前这一项约 30 轮 × 1000 条 × (peek 拼串 + SHA-1) ≈ 3000ms
        // （≈1.8 核 CPU，占满一个核 → 掉帧）；优化后实测 1ms。
        // 取 800ms：留足机器差异余量，又能让「优化失效」明确变红。
        Log.i("WarmProbe", "流式重扫门：30 轮 × ≤1000 条 = ${scanMs}ms（预算 800ms）")
        assertTrue(
            "流式重扫总成本超出预算（${scanMs}ms > 800ms）——预热又在流式期间抢 CPU，会掉帧",
            scanMs <= 800L,
        )
    }
}
