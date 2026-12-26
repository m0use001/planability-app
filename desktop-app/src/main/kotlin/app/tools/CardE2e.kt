package app.tools

import app.ai.LocalInferenceClient
import app.ui.ChatComp
import app.ui.ChatSegment
import io.github.m0use001.planability.desktop.core.agents.ToolLoop
import io.github.m0use001.planability.desktop.core.db.AgentEntity
import io.github.m0use001.planability.desktop.core.model.DualSlotProvider
import io.github.m0use001.planability.desktop.core.model.SlotConfig
import io.github.m0use001.planability.desktop.core.model.StreamEvent
import io.github.m0use001.planability.desktop.core.store.JsonStore
import io.github.m0use001.planability.desktop.core.tools.ApprovalPolicy
import io.github.m0use001.planability.desktop.core.tools.ToolExecutor
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import kotlin.system.exitProcess

/**
 * 四卡自由生成端到端门（pc-b 12-14，走云网关，**不占 GPU**）。
 *
 * 背景：12-11 视觉验收轮实锤 lfm2.5-vl-3b 自由生成时四卡围栏全跑偏（裸 JSON 无围栏 /
 * 围栏名错成 json / 漏反引号 / checklist 连 JSON 都不是）。12-12 把手机端【内嵌组件协议】
 * 直译进 ToolLoop.DEFAULT_SYSTEM 后，渲染层 + 归类兜底（classifyByShape）已单测转绿；
 * **真模型自由生成这半**一直挂账等 GPU 空窗。本轮改走 Routability 云网关（127.0.0.1:8090）验协议层转绿。
 *
 * 判据：拿桌面**真实 DEFAULT_SYSTEM**（含四卡协议 + 工具纪律）跑**真实 ToolLoop agent 循环**
 * （挂 now 工具让模型先解相对日期），四类结构化触发语各跑一轮，收 Done.finalText 喂
 * **真实 ChatComp.parse**——出对应类型合法 Card 即该例过。这才对上 UI 实际链路
 * （单发不带 tools 会让模型想调 now 却调不到，吐空——非协议失败，是 harness 缺陷，已纠）。
 *
 * provider 注入：网关是本地 http，桌面远端槽 `requirePublicHttps` 会拒它、本地槽发 model 哨兵它不认——
 * 故子类化 DualSlotProvider 覆写 streamMain/streamWorker，委托 LocalInferenceClient（`requireLocalHttp`
 * 收 127.0.0.1）并把 slot.model 注进 body（ToolLoop 的 body 不含 model，真 provider 才注入）。
 * 本门验「模型服从协议 + 解析器认账」，与传输层无关。请求体 UTF-8（网关硬契约）。
 *
 * env（缺省即网关）：CARD_MODEL_URL / CARD_MODEL（minimax-m3.1-flash，§5 NVIDIA 首选非思考）/ CARD_KEY。
 * 全过退 0，否则退 1（会红的门）。
 */
fun main() {
    val base = (System.getenv("CARD_MODEL_URL") ?: "http://127.0.0.1:8090/v1").trimEnd('/')
    val model = System.getenv("CARD_MODEL") ?: "minimax-m3.1-flash"
    val key = System.getenv("CARD_KEY") ?: "any"

    val local = LocalInferenceClient(base, key)
    val provider = object : DualSlotProvider(main = SlotConfig(url = base, model = model, key = key)) {
        override fun streamMain(body: JSONObject): Flow<StreamEvent> = local.stream(body.put("model", model))
        override fun streamWorker(body: JSONObject): Flow<StreamEvent> = local.stream(body.put("model", model))
    }

    val tmp = Files.createTempDirectory("carde2e").toFile()
    val store = JsonStore(tmp)
    val ex = ToolExecutor(store, ApprovalPolicy("full"))
    // 只挂 now：让模型解相对日期（协议纪律），但不给写库工具——逼它用「卡片」而非直接创建
    ex.register("now") { _, _ -> java.time.LocalDate.now().toString() }
    val loop = ToolLoop(provider, ex)
    val agent = AgentEntity(id = "e2e", name = "e2e", createdAt = 0L, updatedAt = 0L)

    val cases = listOf(
        "schedule" to "帮我安排：明天下午3点开产品评审会，后天上午10点面试候选人，两个都要记上时间",
        "plan" to "我想两个月内跑完一次半程马拉松，现在基本没训练，帮我拆成几个阶段的计划",
        "checklist" to "我下周三要出差三天，帮我列一个出发前要带的东西清单",
        "qa" to "我在纠结买轻薄本还是游戏本，帮我提几个关键问题好让我理清自己的需求",
    )

    var pass = 0
    for ((want, prompt) in cases) {
        var final = ""
        var aborted = ""
        try {
            runBlocking {
                loop.run(agent, "sess_$want", prompt, maxMs = 150_000L, skipTranscript = true).collect { ev ->
                    when (ev) {
                        is ToolLoop.TurnEvent.Done -> final = ev.finalText
                        is ToolLoop.TurnEvent.Aborted -> aborted = ev.reason
                        else -> Unit
                    }
                }
            }
        } catch (e: Exception) {
            println("CARD $want ERROR ${e.javaClass.simpleName}: ${e.message?.take(160)}")
            continue
        }
        val segs = ChatComp.parse(final)
        val cards = segs.filterIsInstance<ChatSegment.Card>()
        val raws = segs.filterIsInstance<ChatSegment.RawCard>()
        val hit = cards.firstOrNull { it.type == want }
        if (hit != null) pass++
        println(
            "CARD $want ok=${hit != null} aborted=${aborted.ifBlank { "-" }} " +
                "cards=${cards.map { it.type }} rawCards=${raws.map { it.type }} " +
                "mdSegs=${segs.count { it is ChatSegment.Md }}"
        )
        hit?.let { println("  cardJson=${it.json.toString().take(260)}") }
        println("  final=${final.replace("\n", "\\n").take(360)}")
    }
    println("CARD_E2E_PASS=$pass/${cases.size} model=$model url=$base")
    exitProcess(if (pass == cases.size) 0 else 1)
}
