package io.github.m0use001.planability.ai

import io.github.m0use001.planability.shared.ToolRouter
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * **按会话粘住的工具子集**（2026-12-16，前缀缓存修复的第二半）。
 *
 * 机制（PC 侧缓存探针 tmp/cache-probe.py 实测，DeepSeek 官方）：
 * prompt 模板顺序是 **system → tools → messages**，所以 tools 块在历史**前面**——
 * tools 一变，**它之后的整段历史全部失去缓存**（实测：只换 tools，命中从 3,712 掉到 2,304）。
 * 而工具路由每轮按提问重选 top-K 子集 → 每轮 tools 字节都不同 →
 * 云端每轮都要重新 prefill 全部历史（真机会话 288：prompt 38,338，缓存只命中 4,480）。
 *
 * 做法（**2026-12-18 改**）：本会话记住工具子集，**首轮定下后冻结**——
 * 首轮 = 本轮路由 ∪ 召回地板[FLOOR]，之后**不再随路由结果变化**。
 *
 * 为什么改成冻结（原来叫「累加式」：本轮 = 上一轮 ∪ 本轮路由）：
 * 累加式**每轮路由出新工具就追加** → tools 块字节变了 → 按 DeepSeek 规则
 * （system → tools → messages）**它之后的整段历史（真机 24K~38K tokens）全部失去缓存**
 * → 那一轮就是「几个 tok/s」。真机用量账本实测：
 * `session 284` 第三轮 cachedTokens=**32384**（96.5%，那轮路由没出新工具），
 * `session 288` 后两轮 cachedTokens=**4480**（18.5%，tools 块变了）。
 * 冻结后 tools 块逐轮字节一致 → 缓存持续命中。
 *
 * **2026-12-22 第三修**（用户第三次点名缓存命中率；真机会话 283 实证：22 连发全部
 * 只命中 ~4,992 ≈ 静态 system，tools 之后 24.6 万 token 历史每轮全价重 prefill）：
 * 12-18 的冻结只覆盖到本对象自身，**冻结之后还有两处每轮改 tools 字节**——
 * ① ChatEngine 每轮按 `shellBridgeReady()`（◆ binder **活体探测**）摘除
 *    ◆，binder 一抖 tools 就变；② 冻结集只存内存，**进程重启即失效**，
 *    冷启动首轮按「当轮提问」重新路由 → tools 与重启前不同 → 整段历史 miss。
 * 现在：◆ 门控并入**首轮判定**（之后不再看活体状态）；冻结集经
 * [persistHook]/[restoreHook] **落盘**（settings KV `sticky.tools.<id>`，App 启动时
 * 接线，见 Graph 初始化），重启沿用。代价与取舍：会话生命周期内 ◆ 后起
 * 看不见——与 FLOOR 取舍同理，缓存稳定优先；真要换工具面用 [reset]。
 *
 * 代价与取舍：某个**不在 FLOOR 里**的新工具，若首轮路由没选中，之后就看不见它。
 * 取「输出快」优先（用户抱怨的是慢/卡）；FLOOR 已覆盖文件读取/记忆/知识库/网页/
 * 待办日程查询/草稿更新/计划查询/模型切换等核心组（ToolRouter 注释里记的
 * 「模型看不见工具就宣称我没有这个能力」那类事故，已复发四次）——**这些永远可见**。
 *
 * 本地端侧模型（18181）**不粘**：2B 档扛不住上百个工具，路由窄化是刚需。
 *
 * 输出顺序固定为注册序 → 同一集合的字节序列逐轮一致，前缀缓存才吃得到。
 */
internal object StickyToolSet {

    /** 粘住集合的上限：超过就退回本轮路由（一次缓存未命中，换回一个可控的 prompt） */
    const val MAX = 64

    /** settings KV 键前缀：冻结集落盘用（App 侧接线读写） */
    fun kvKey(sessionId: Long) = "sticky.tools.$sessionId"

    private val state = ConcurrentHashMap<Long, Set<String>>()

    // ---- 持久化钩子（App 启动接线；JVM 单测保持默认 = 纯内存） ----

    /** 冻结集建立/变化时回调（异步写库，绝不抛） */
    internal var persistHook: (Long, Set<String>) -> Unit = { _, _ -> }

    /** reset 时清盘上记录 */
    internal var deleteHook: (Long) -> Unit = { }

    /** 冷启动读盘：返回 null = 没有落盘记录（走首轮） */
    internal var restoreHook: (Long) -> Set<String>? = { null }

    /** 清掉某会话的粘住状态（会话换模型/换能力包时用） */
    fun reset(sessionId: Long) {
        state.remove(sessionId)
        runCatching { deleteHook(sessionId) }
    }

    /**
     * 纯决策函数（守卫测试落点，不碰 IO）。
     * - [persisted] ≠ null：冷启动从盘上恢复的冻结集——**沿用**，不再看路由/shell 状态；
     * - [persisted] = null：这是首轮——路由 ∪ FLOOR，shell 不通则摘掉 ◆。
     * 冻结集与 allowed 取交：域/插件设置**真实变更**（allowed 变小）仍生效，
     * 那是一次合法的缓存失效，不是病灶。
     *
     * **2026-12-22 真机◆ 实证 MAX 才是 283 的真病根**：首轮弱信号（"hi"）
     * 冻结全量 72 工具 > MAX=64，旧代码的溢出分支「退回本轮路由」是**提问相关**的——
     * 于是每个强信号轮都重算一次 tools → 逐轮变字节 → 整段历史 miss（283 的 22 连发
     * 全 miss 就是这个）。现在溢出钳到 FLOOR∩allowed：**与提问无关的确定集**，
     * 至多失效一次，之后盘上集合 ≤ MAX 恒冻结。
     */
    internal fun freezeDecision(
        persisted: Set<String>?,
        routed: Set<String>?,
        allowed: Set<String>,
        floor: Set<String>,
        shellReady: Boolean,
        max: Int = MAX,
    ): Set<String> {
        if (persisted != null) {
            val p = persisted.intersect(allowed)
            return if (p.size > max) floor.intersect(allowed) else p
        }
        val first = (routed ?: allowed).plus(floor).intersect(allowed)
        val capped = if (first.size > max) floor.intersect(allowed) else first
        // ◆ 只在首轮判一次：binder 活体探测绝不能进每轮链路（2026-12-22 根修）
        return if (shellReady) capped else capped - "◆"
    }

    /**
     * 本轮要发给模型的工具 schema。
     * - [local] = true（端侧 NPU）：原样走路由，不粘。
     * - [query] = null/弱信号：端侧语义是「不窄化」；云端首轮全量∪地板、之后冻结。
     * - [shellReady]：◆ 活体状态，**只参与首轮判定**。
     */
    fun json(
        sessionId: Long,
        full: JSONArray,
        query: String?,
        local: Boolean,
        shellReady: Boolean,
    ): JSONArray {
        val names = ArrayList<String>(full.length())
        val objs = ArrayList<JSONObject>(full.length())
        for (i in 0 until full.length()) {
            val o = full.optJSONObject(i) ?: continue
            val n = o.optJSONObject("function")?.optString("name").orEmpty()
            if (n.isNotEmpty()) {
                names.add(n)
                objs.add(o)
            }
        }
        if (names.isEmpty()) return full
        if (local) return ToolRouter.route(full, query)

        val allowed = names.toSet()
        // 内存没有 → 读盘（进程重启沿用冻结集）。读失败按「没有」处理，最差退回首轮重路由。
        val persisted = state[sessionId] ?: runCatching { restoreHook(sessionId) }.getOrNull()
            ?.also { state[sessionId] = it }
        // 只有首轮才跑路由（select 返回 null = 弱信号不窄化）；溢出钳 FLOOR 在 freezeDecision 里
        val routed = if (persisted == null) ToolRouter.select(names, query, emptySet()) else null
        val keep = freezeDecision(persisted, routed, allowed, ToolRouter.FLOOR, shellReady)
        val isNew = persisted == null || persisted != keep
        state[sessionId] = keep
        if (isNew) runCatching { persistHook(sessionId, keep) } // 冻结期零写库
        val out = JSONArray()
        for (i in names.indices) if (names[i] in keep) out.put(objs[i])
        return out
    }
}
