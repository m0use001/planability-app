package io.github.m0use001.planability.ai

import io.github.m0use001.planability.shared.ToolRegistry
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **前缀缓存稳定性**（2026-12-16）。
 *
 * 用户实报「AI 输出极其卡顿，几个 tok/s」。取证链：
 * ① 真机会话 288：prompt 38,338 token，而 `prompt_cache_hit_tokens` 只有 4,480；
 * ② PC 侧 DeepSeek 官方缓存探针（tmp/cache-probe.py）对照实验：
 *    - prompt 模板顺序是 **system → tools → messages**；
 *    - system 里任何易变字符 → **它之后全部**（tools + 历史）失去缓存（命中卡在静态前缀）；
 *    - tools 块本身**也吃缓存**，但 tools 一变 → 它之后的历史全部失去缓存。
 *
 * 于是两条修复，各钉一条行为：
 * - 易变尾巴（当前时间 + 用户上下文 chips）**不许待在静态 system 里**（装配顺序断言）；
 * - 工具子集**按会话粘住**（上一轮 ∪ 本轮路由），字节序列逐轮稳定。
 */
class PrefixCacheStabilityTest {

    // ---------- 守卫 1：消息装配顺序 ----------

    private fun history() = listOf(
        ChatApiMessage("user", "第一问"),
        ChatApiMessage("assistant", "第一答"),
        ChatApiMessage("user", "本轮问题"),
    )

    @Test
    fun `易变尾巴不进静态 system 且排在历史之后`() {
        val msgs = assembleApiMessages(
            system = "静态规则（逐轮不变）",
            history = history(),
            volatileBlocks = listOf(ChatApiMessage("system", "当前时间：2026年12月16日 18:00。")),
        )
        assertEquals("首条必须是静态 system", "system", msgs.first().role)
        assertTrue(
            "静态 system 里不许出现易变内容",
            !msgs.first().content.contains("当前时间")
        )
        val timeIdx = msgs.indexOfFirst { it.content.contains("当前时间") }
        val lastUserIdx = msgs.indexOfLast { it.role == "user" }
        val firstUserIdx = msgs.indexOfFirst { it.role == "user" }
        assertTrue("时间块应存在", timeIdx >= 0)
        assertTrue(
            "时间块必须排在**历史之后**（system 末尾的易变字符会踢掉 tools+历史的缓存）",
            timeIdx > firstUserIdx
        )
        assertTrue(
            "时间块应排在最后一条 user 之前（保住上一轮历史的缓存前缀）",
            timeIdx < lastUserIdx
        )
    }

    @Test
    fun `post_history 仍在最后且易变块不吞掉它`() {
        val msgs = assembleApiMessages(
            system = "静态规则",
            history = history(),
            volatileBlocks = listOf(ChatApiMessage("system", "当前时间：x")),
            postHistory = "收尾禁令",
        )
        assertEquals("post_history 必须是最后一条", "收尾禁令", msgs.last().content)
        assertTrue("post_history 必须在时间块之后", msgs.indexOfLast { it.content == "收尾禁令" } >
            msgs.indexOfFirst { it.content.contains("当前时间") })
    }

    @Test
    fun `没有 user 的历史也不丢消息`() {
        val msgs = assembleApiMessages(
            system = "静态规则",
            history = listOf(ChatApiMessage("assistant", "孤零零的回答")),
            volatileBlocks = listOf(ChatApiMessage("system", "当前时间：x")),
        )
        assertEquals(3, msgs.size)
        assertTrue(msgs.any { it.content == "孤零零的回答" })
    }

    // ---------- 守卫 2：工具子集按会话粘住 ----------

    private fun namesOf(arr: JSONArray): List<String> =
        (0 until arr.length()).map { arr.optJSONObject(it)!!.optJSONObject("function")!!.optString("name") }

    @Test
    fun `工具子集跨轮冻结且顺序稳定`() {
        val full = ToolRegistry.toToolsJson(null, null)
        assertTrue("全量工具集为空", full.length() > 10)
        val session = 987654321L
        StickyToolSet.reset(session)

        // 第 1 轮：点名单个非地板工具 + 一个词（>=2 个词元才有打分信号）→ 路由窄化
        val q1 = "todo_edit deadline"
        val t1 = StickyToolSet.json(session, full, q1, local = false, shellReady = true)
        assertTrue("第一轮应被路由窄化（${t1.length()}/${full.length()}）", t1.length() < full.length())

        // 第 2 轮：换一个话题的提问 → **集合冻结不变**（2026-12-18 改，见 StickyToolSet 注释）
        val q2 = "note_append notebook"
        val t2 = StickyToolSet.json(session, full, q2, local = false, shellReady = true)
        val n1 = namesOf(t1).toSet()
        val n2 = namesOf(t2).toSet()
        assertEquals(
            "第二轮工具集合必须与第一轮**完全一致**——tools 块一变，" +
                "它之后的整段历史（真机 24K~38K tokens）就失去前缀缓存（DeepSeek: system→tools→messages）",
            n1, n2
        )
        // 粘住的证据：上一轮点名的工具下一轮仍然可见（模型不会突然「看不见工具」）
        val pure = io.github.m0use001.planability.shared.ToolRouter.route(full, q2)
        assertTrue("粘住：上一轮点名的 todo_edit 下一轮应仍在", "todo_edit" in namesOf(t2))
        assertTrue(
            "对照：纯路由本轮不含 todo_edit（否则这组用例不构成对照）",
            "todo_edit" !in namesOf(pure)
        )

        // 顺序 = 注册序 → 同一集合的字节序列逐轮一致（缓存才吃得到）
        val order = namesOf(full)
        assertEquals("工具顺序必须与注册序一致", order.filter { it in n2 }, namesOf(t2))
    }

    /**
     * **2026-12-18 用户「AI 输出时还是掉帧」的门**：云端工具集**逐轮字节完全一致**。
     *
     * 病根：原来粘住是「累加式」（本轮 = 上一轮 ∪ 本轮路由）——每轮路由出新工具就追加，
     * tools 块字节变了 → 按 DeepSeek 规则（system→tools→messages）**它之后的整段历史
     * 全部失去缓存** → 那一轮就是「几个 tok/s」。
     * 真机用量账本实测：session 284 第三轮 cachedTokens=32384（96.5%），
     * session 288 后两轮 cachedTokens=4480（18.5%，tools 块变了）。
     *
     * 这条门钉的是**字节级**一致（不只是集合相等——顺序变也会断缓存），
     * 同时保证「召回地板里的核心工具**永远**可见」（模型看不见工具就说没有这个能力，
     * 那是 ToolRouter 注释里记的、已复发四次的事故）。
     */
    @Test
    fun `云端工具集逐轮字节一致（tools 块稳定才有前缀缓存）`() {
        val full = ToolRegistry.toToolsJson(null, null)
        val session = 987654324L
        StickyToolSet.reset(session)
        val queries = listOf(
            "todo_edit deadline",
            "note_append notebook",
            "web_search 天气",
            "schedule_create 会议",
            "memory_add 记住",
            "file_read_document 讲义",
        )
        val rendered = queries.map { q -> StickyToolSet.json(session, full, q, local = false, shellReady = true).toString() }
        val first = rendered.first()
        rendered.forEachIndexed { i, r ->
            assertEquals(
                "第 ${i + 1} 轮的 tools 块字节与第 1 轮不同 → 前缀缓存断（整段历史重算）",
                first, r
            )
        }
        // 冻结后也要保证「模型看得见工具」：召回地板里的核心工具必须在集合里
        val names = namesOf(StickyToolSet.json(session, full, "随便什么话", local = false, shellReady = true))
        val mustSee = listOf(
            "file_library_read", "file_read_document", "memory_search", "memory_add",
            "web_search", "todo_query", "schedule_query", "pending_update", "plan_query",
        )
        mustSee.forEach {
            assertTrue("召回地板工具「$it」不在云端工具集里（模型会宣称没有这个能力）", it in names)
        }
    }

    @Test
    fun `端侧模型不粘住（2B 档扛不住上百个工具）`() {
        val full = ToolRegistry.toToolsJson(null, null)
        val session = 987654322L
        StickyToolSet.reset(session)
        val q1 = "file_library_read file_read_document"
        val q2 = "note_append notebook"
        StickyToolSet.json(session, full, q1, local = true, shellReady = true)
        val t2 = StickyToolSet.json(session, full, q2, local = true, shellReady = true)
        // 端侧必须等于**本轮纯路由**的结果（不含上一轮的粘住集合）
        val pure = io.github.m0use001.planability.shared.ToolRouter.route(full, q2)
        assertEquals("端侧不粘：第二轮应等于本轮纯路由", namesOf(pure), namesOf(t2))
    }

    @Test
    fun `云端会粘住上一轮集合（与端侧对照）`() {
        val full = ToolRegistry.toToolsJson(null, null)
        val session = 987654323L
        StickyToolSet.reset(session)
        val q1 = "todo_edit deadline"
        val q2 = "note_append notebook"
        StickyToolSet.json(session, full, q1, local = false, shellReady = true)
        val t2 = StickyToolSet.json(session, full, q2, local = false, shellReady = true)
        val pure = io.github.m0use001.planability.shared.ToolRouter.route(full, q2)
        assertTrue("云端粘住：上一轮点名的 todo_edit 下一轮应仍在", "todo_edit" in namesOf(t2))
        assertTrue(
            "对照：纯路由本轮不含 todo_edit",
            "todo_edit" !in namesOf(pure)
        )
    }
}
