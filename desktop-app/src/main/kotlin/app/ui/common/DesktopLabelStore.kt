package app.ui.common

import io.github.m0use001.planability.desktop.core.store.JsonStore

/**
 * 桌面全局标签聚合（2026-12-21 phone-c 第二十批，Top5 补齐）。
 *
 * 手机真源 = `ui/common/LabelStore.kt` loadGlobalLabels：笔记本 / 待办 / 日程三处来源全并上，
 * 按**使用频次降序**、同频次按名称排；**不塞预置词**（无数据时列表为空——手机 v19.50 修过
 * "顶端还留有写死标签"的反馈）。桌面此前挂账「无 LabelStore 全局标签库」——其实桌面 JsonStore
 * 三处集合都有 `labels` CSV 字段，不需要新增数据集合，只需按同算法现算即可。
 *
 * 纯函数 [collect] 可单测；[names] 给 NotesPane 网格板下拉胶囊用。
 */
object DesktopLabelStore {

    /** CSV 拆分（与手机 parseLabels 同语义：逗号分段、trim、去空）。 */
    fun parse(csv: String): List<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 三处来源 CSV 聚合 → 按频次降序、同频次按名称排的标签名清单。 */
    fun collect(vararg sources: List<org.json.JSONObject>): List<String> {
        val freq = LinkedHashMap<String, Int>()
        fun add(csv: String) {
            parse(csv).forEach { freq[it] = (freq[it] ?: 0) + 1 }
        }
        sources.forEach { list -> list.forEach { add(it.optString("labels")) } }
        return freq.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
    }

    /** 从桌面 JsonStore 现取三处集合的标签（store.live 已滤墓碑）。 */
    fun names(store: JsonStore): List<String> = collect(
        store.live("notebooks"),
        store.live("todos"),
        store.live("schedules"),
    )

    /** 某条记录是否带指定标签（CSV 精确整段匹配，不是子串）。 */
    fun has(obj: org.json.JSONObject, label: String): Boolean =
        parse(obj.optString("labels")).any { it == label }

    /**
     * CSV 内替换标签（手机 `replaceLabelIn` 同语义，第二十四批分类管理改名用）：
     * old 命中的段换成 new（trim/去空/保序），old 不在则原样返回。
     */
    fun replace(csv: String, old: String, new: String): String {
        if (old == new || new.isBlank()) return csv
        return parse(csv)
            .map { if (it == old) new.trim() else it }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")
    }

    /** CSV 内移除标签（手机 deleteLabelEverywhere 从条目上摘掉的那半；返回新 CSV）。 */
    fun remove(csv: String, label: String): String =
        parse(csv).filter { it != label }.joinToString(",")
}
