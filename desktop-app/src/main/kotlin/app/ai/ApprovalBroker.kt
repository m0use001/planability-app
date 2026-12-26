package app.ai

import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 审批桥：内核 ApprovalHandler（suspend 回调）⇄ Compose 弹卡。
 *
 * 语义：工具执行协程在 [ask] 挂起等待；UI 收 [pending] 弹卡，用户点按钮调 [respond]
 * 完成挂起。一次只有一个审批在途（executor 对工具调用是串行的）。
 */
class ApprovalBroker {

    private val _pending = MutableStateFlow<ToolExecutor.ApprovalRequest?>(null)
    val pending: StateFlow<ToolExecutor.ApprovalRequest?> = _pending.asStateFlow()

    private var deferred: CompletableDeferred<ToolExecutor.Decision>? = null

    val handler = ToolExecutor.ApprovalHandler { req -> ask(req) }

    private suspend fun ask(req: ToolExecutor.ApprovalRequest): ToolExecutor.Decision {
        val d = CompletableDeferred<ToolExecutor.Decision>()
        deferred = d
        _pending.value = req
        try {
            return d.await()
        } finally {
            _pending.value = null
            deferred = null
        }
    }

    /** 用户点卡；run 已结束才点到时静默丢弃（runCatching）。 */
    fun respond(decision: ToolExecutor.Decision) {
        deferred?.let { runCatching { it.complete(decision) } }
    }
}
