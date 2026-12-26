package io.github.m0use001.planability.core

import android.os.Debug

/**
 * **内存压力闸**（2026-12-17 立，用户实报「又闪退了」+ 上下文面板打不开）。
 *
 * ## 为什么要有这个
 * 真机崩溃栈实锤（12-17 10:33）：
 * ```
 * java.lang.OutOfMemoryError: Failed to allocate a 16 byte allocation ...
 *   target footprint 268435456, growth limit 268435456;
 *   giving up on allocation because <1% of heap free after GC.
 *   at java.lang.Integer.toHexString
 *   at LatexRender.diskName$app(MarkdownMath.kt:1659)
 *   at LatexRender.touchDisk(MarkdownMath.kt:1678)
 *   at MarkdownMathKt.warmUpFormulas$warmOne(MarkdownMath.kt:1903)
 * ```
 * 注意崩在 `Integer.toHexString`——**分配 16 字节都失败**。这不是那个函数自己漏内存，
 * 是**堆早就满了**，它只是恰好是下一个要分配的对象。真正把堆吃满的是：
 *
 * - `LatexRender.cache` = 32MB 位图 LRU（位图在 native 堆，但 LRU 的 sizeOf 仍按字节算）；
 * - `warmUpFormulas` 的**全库预热**：`Graph.chat.allMathContents()` 一次拉全库含公式的正文
 *   （实测 397 条 / 1080KB 正文 + 654KB reasoning），再逐条 `splitMathSegments` 解析
 *   （`mathSegCache` 256 条 LRU，key 是**整条消息原文**——大消息的 key 本身就是大头），
 *   再逐条渲染位图；
 * - 上下文面板 `ContextEngine.assemble` 又把全历史 + system + chips 拼一遍。
 *
 * 三者叠加，256MB 的 art 堆（growth limit 268435456 = 256MB）见底。
 *
 * ## 规则
 * 凡是「会批量产生大对象」的后台任务（公式预热、上下文组装、文档解析），
 * **开工前与每步之间都问一次 [underPressure]**：堆余量不足就**主动收手**，
 * 而不是硬撑着跑到 OOM——OOM 是**进程级死亡**，用户侧就是闪退 + 现场丢失。
 *
 * 判据用**堆余量比例**（不是绝对值）：不同机型的堆大小差一个量级，
 * 比例才可移植。阈值 [PRESSURE_RATIO] = 0.18：余量不足 18% 就收手。
 */
object MemoryGuard {

    /** 堆余量低于这个比例就算「有压力」。低于 0.18 时启动批量任务大概率会被 OOM 打断。 */
    const val PRESSURE_RATIO = 0.18

    /**
     * 当前 Java 堆的余量比例（0f..1f）。
     *
     * 读 `Runtime` 的 total/free/max 三个值：total 是已向系统要的、free 是还没用的，
     * max 是上限。`max - (total - free)` = 还能再要多少。
     *
     * 注意：**位图在 native 堆**（Android 8+），不算进这个比例——所以这里只管 Java 对象。
     * native 侧另看 [nativeHeapUsedMb]。
     */
    fun heapFreeRatio(): Float {
        return runCatching {
            val rt = Runtime.getRuntime()
            val max = rt.maxMemory()
            if (max <= 0L) return 1f
            val used = rt.totalMemory() - rt.freeMemory()
            ((max - used).toDouble() / max.toDouble()).toFloat().coerceIn(0f, 1f)
        }.getOrDefault(1f)
    }

    /** 堆余量是否已经低于阈值。批量任务开工前 / 每步之间问它。 */
    fun underPressure(): Boolean = heapFreeRatio() < PRESSURE_RATIO

    /** native 堆已用（MB）。位图渲染大户看这个；读不到返回 -1。 */
    fun nativeHeapUsedMb(): Long = runCatching {
        Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
    }.getOrDefault(-1L)

    /**
     * 一次性把大对象让出（跑完一轮后给 GC 一个机会）。
     * 批量任务每处理 N 条调一次，避免「攒到最后一起爆」。
     */
    fun yieldMemory() {
        runCatching { System.gc() }
        runCatching { Thread.sleep(0L) }
    }

    /** 供日志/UI 展示的一行诊断。 */
    fun describe(): String =
        "堆余量 ${(heapFreeRatio() * 100).toInt()}%（native ${nativeHeapUsedMb()}MB）"
}
