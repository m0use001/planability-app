package io.github.m0use001.planability.ai.local

import io.github.m0use001.planability.data.Graph

/**
 * 引擎已下载模型 → ai_models「本地 NPU」provider 的同步。
 *
 * 背景（2026-12-08 用户两轮实拍「选择器里只有两个旧 Qwen」）：模型选择器的
 * 「本地 NPU」组读 ai_models 表；写表的唯一入口「扫描模型」按钮在**隐藏的**
 * 本地端点 provider 详情页（供应商列表不显示该 provider，用户永远点不到），
 * 于是表里只有历史上扫过的那两个。改为引擎侧自动同步：
 *  · App 启动时（等 :localai 起来后）跑一次；
 *  · 「本地模型（端侧 NPU）」详情卡打开时随 status 变化再跑。
 *
 * 幂等：present 与表一致时零写入；只在缺失/多余时 addModel/deleteModel。
 */
suspend fun syncLocalModelsIntoProviderTable(present: List<String>) {
    if (present.isEmpty()) return
    val state = Graph.aiProviders.state.value
    val provider = state.providers.firstOrNull {
        it.baseUrl.trimEnd('/').startsWith("http://127.0.0.1:18181")
    } ?: return
    val existing = state.models.filter { it.providerId == provider.id }

    // 并发收敛：启动同步与详情卡同步可能同时跑（读-判-写非原子），2026-12-08 真机
    // 抓到 16 条（6 个模型各双份）。同名只留一条，多余删除——任一触发点跑过即收敛。
    existing.groupBy { it.name }.values.forEach { dup ->
        dup.drop(1).forEach { Graph.aiProviders.deleteModel(it.id) }
    }
    val deduped = existing.groupBy { it.name }.map { it.value.first() }

    val missing = present.filter { n -> deduped.none { it.name == n } }
    val stale = deduped.filter { it.name !in present }
    if (missing.isEmpty() && stale.isEmpty()) return
    missing.forEach { Graph.aiProviders.addModel(provider.id, it, "本地,NPU") }
    stale.forEach { Graph.aiProviders.deleteModel(it.id) }
}
