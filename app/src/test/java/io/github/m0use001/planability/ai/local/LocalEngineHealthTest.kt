package io.github.m0use001.planability.ai.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端侧引擎存活巡检（12-13）真值表守卫。
 *
 * 判据本身是纯函数，钉住四种组合：只有「引擎开着 + 端口不通」才允许重启服务——
 * 引擎关着不动（端侧吃电须显式开启），端口通着也不动（重启会打断正在跑的推理）。
 */
class LocalEngineHealthTest {

    @Test
    fun shouldRestart_onlyWhenEngineEnabledAndPortDown() {
        assertFalse("引擎关着 + 端口不通：不该拉起",
            LocalEngineHealth.shouldRestart(false, false))
        assertFalse("引擎关着 + 端口通：不该拉起",
            LocalEngineHealth.shouldRestart(false, true))
        assertFalse("引擎开着 + 端口通：不该拉起（重启会打断正在跑的推理）",
            LocalEngineHealth.shouldRestart(true, true))
        assertTrue("引擎开着 + 端口不通：必须拉起",
            LocalEngineHealth.shouldRestart(true, false))
    }

    @Test
    fun portAlive_unusedPort_isFalse() {
        // 45999 无监听 → 探活必须为 false（否则巡检会误判服务活着而不自愈）
        assertFalse(LocalEngineHealth.portAlive(port = 45999, timeoutMs = 50))
    }

    @Test
    fun checkAndMaybeLog_followsShouldRestart() {
        // 引擎关着 → 不触发（内部仍会探一次端口，但结论必须是「不重启」）
        assertFalse(LocalEngineHealth.checkAndMaybeLog(engineEnabled = false))
    }
}
