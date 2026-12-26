package io.github.m0use001.planability.ai.local

import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 端侧引擎存活巡检（2026-12-13）。
 *
 * 背景：本地 OpenAI 兼容服务跑在独立进程 `:localai`（设计意图是 GenieX 原生崩溃
 * 不拖垮主进程）。但 GenieX 的 native abort 会把整个 `:localai` 进程带走——
 * `START_STICKY` 对 native crash **不生效**，系统不会替我们重启服务。结果是：
 * 主进程活着、18181 无人监听。
 *
 * 现状的兜底只有一条：AiClient 探测端点不通 → 本次回退云端主模型。于是端侧能力
 * **静默消失**（用户以为在用端侧，实际在用云端，隐私与成本都被悄悄改变）；
 * 外部直连该端口则全部断连。
 *
 * 实测（12-13 手机端全量评测）：233 条请求里 172 条 `RemoteDisconnected`，
 * 错误呈连续大段（服务进程被带走 → 后续请求全断），最终分数完全失真。
 *
 * 这里补上自愈：主进程定期探活，引擎开着但端口不通就重新拉起服务。
 */
object LocalEngineHealth {
    private const val TAG = "LocalEngineHealth"

    /**
     * 纯判据：引擎开关开着但端口不通 → 需要拉起服务。
     * 引擎开关关着时不动（端侧引擎吃电，须显式开启）。
     */
    fun shouldRestart(engineEnabled: Boolean, portAlive: Boolean): Boolean =
        engineEnabled && !portAlive

    /** 环回 TCP 探活（默认 250ms）；只探 127.0.0.1，不触网。 */
    fun portAlive(port: Int = LocalOpenAiServer.PORT, timeoutMs: Int = 250): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            true
        }
    } catch (e: Exception) {
        false
    }

    /** 巡检一步：返回是否需要重启服务（同时打一条 W 日志，便于归因）。 */
    fun checkAndMaybeLog(engineEnabled: Boolean): Boolean {
        val alive = portAlive()
        val need = shouldRestart(engineEnabled, alive)
        if (need) {
            Log.w(TAG, "端侧引擎端口 ${LocalOpenAiServer.PORT} 不通 → 请求重启 LocalLlmService")
        }
        return need
    }
}
