package app.ai

import io.github.m0use001.planability.desktop.core.store.StoreChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #6 热装映射门（pc-a b26a7922 KV 事件 + ShellWiring 订阅）：
 * 只有远端模式的 model.current 双键形 KV 事件触发热装主槽；
 * 其余 kv 键（models.enabled 天然热 / workspace.dir 无运行时写侧）、其余事件 kind、
 * 本地模式、null 键一律 no-op——防未来有人把全体 kv 键塞进热装面。
 */
class KvHotApplyTest {

    @Test
    fun `remote mode hot applies model current keys`() {
        assertEquals("model.current", kvHotApplyTarget(StoreChange.Kind.KV, "model.current", false))
        assertEquals("modelCurrent", kvHotApplyTarget(StoreChange.Kind.KV, "modelCurrent", false))
    }

    @Test
    fun `local mode never hot applies`() {
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, "model.current", true))
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, "modelCurrent", true))
    }

    @Test
    fun `other keys kinds and null are no-op`() {
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, "models.enabled", false))
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, "workspace.dir", false))
        // kb.model（pc-a P5 语义路选择键）走 SemanticKb 现读，不进主槽热装面
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, "kb.model", false))
        assertNull(kvHotApplyTarget(StoreChange.Kind.UPSERT, "model.current", false))
        assertNull(kvHotApplyTarget(StoreChange.Kind.DELETE, "model.current", false))
        assertNull(kvHotApplyTarget(StoreChange.Kind.KV, null, false))
    }
}