package io.github.m0use001.planability.shared

/**
 * **phone-dump.json 跨端契约的机器可读真源**（M4）。
 *
 * 此前 dump 的字段集合散在两处：手机端 `data/PhoneDump.kt`（生产者，逐字段 o.put）与
 * PC 端 `desktop/shared/types.ts`（消费者，CollectionName + mergeDump）——这就是
 * AGENTS.md 说的「契约靠手工双份保持一致」。本对象把**字段级契约**收进 shared 单源，
 * 并由 app 侧的 drift 守卫（PhoneDumpContractGuardTest）逐字段比对生产者源码：
 * 多字段（PC 端不认识）/ 少字段（PC 端拿到残记录）都会 FAIL。
 *
 * 权威文档：◆/planability-cross-end-contract.md（PC 端为字段权威）。
 * 字段清单 = PhoneDump.kt v2 实际产出（2026-11-25 核对）。
 * 通用字段 id/createdAt/updatedAt/deletedAt? 每条记录都有，单独列出。
 */
object DumpContract {

    /** dump schema 版本（PhoneDump.buildJson 写的 schemaVersion；PC 端同时接受 1/2/3） */
    const val SCHEMA_VERSION = 3

    /** 顶层键（PhoneDump.buildJson 产出） */
    val TOP_LEVEL_KEYS = setOf("schemaVersion", "exportedAt", "entity")

    /** 每条记录的通用字段（deletedAt 可选） */
    val COMMON_FIELDS = setOf("id", "createdAt", "updatedAt", "deletedAt")

    /**
     * 集合 → 该集合的**专属字段**（不含通用字段）。
     * 与 desktop/shared/types.ts 的 CollectionName 及 mergeDump 的字段消费一一对应。
     */
    val COLLECTION_FIELDS: Map<String, Set<String>> = mapOf(
        // v3（计划整合 P1/P2）：schedules/todos 加 planId；todos 加 habitKey；新增 plans 集合
        // 第二十三批（Top9 分类地点数据链）：schedules/todos 补 place/lat/lng/placePoi/labels/tagId
        "schedules" to setOf(
            "title", "date", "startIso", "endIso", "note", "project", "planId", "priority",
            "place", "lat", "lng", "placePoi", "labels", "tagId",
            // 第二十六批（重复/提醒数据链）
            "repeatRule", "excludedDates", "remindMin",
        ),
        "todos" to setOf(
            "title", "date", "time", "priority", "status", "project", "planId", "habitKey",
            "place", "lat", "lng", "placePoi", "labels", "tagId",
            // 第二十五批（Top10 打卡面板）：监督/数据记录配置（候选判定与详情徽章）
            "supervisionEnabled", "dataRecordEnabled", "dataRecordKind", "dataRecordLabel",
            "dataRecordUnit", "dataRecordOptions",
            // 第二十六批（重复/提醒/百分比数据链）
            "repeatType", "repeatDays", "repeatInterval", "repeatEnd", "permanent",
            "excludedDates", "remindMin", "percentDone",
        ),
        "notes" to setOf("title", "body", "pinned", "project", "notebookId"),
        "notebooks" to setOf("name", "coverStyle", "coverHue", "coverText", "coverLayout"),
        "memories" to setOf("name", "description", "body", "type", "importance", "accessCount", "lastAccessAt", "inIndex"),
        "projects" to setOf("name", "dirPath", "emoji"),
        "assistants" to setOf("key", "name", "color", "slogan", "systemPrompt", "temperature", "builtin"),
        // dump v2：记忆分层（身份靠自然键：evidence=记忆名#messageId，scene=scene_<name>，persona 固定）
        "memory_evidence" to setOf("memory", "messageId", "kind"),
        "memory_scenes" to setOf("name", "summary", "heat", "project"),
        "memory_persona" to setOf("body", "version"),
        // dump v3（计划整合 P1）：轻量专项计划。id 直接写 uid（跨端稳定身份，与记忆证据
        // 用名同理）；PC 端 naturalKey=uid。goal/status/uid 可选（putIf），revision>1 才写。
        "plans" to setOf("title", "goal", "project", "status", "uid", "revision"),
        // 第二十三批（挂账域数据链，schemaVersion 不抬=增集合对旧消费方无害）：
        // 倒数日/分类地点/打卡流水/成就——桌面月历角标、Top9、打卡面板、成就墙的真数据源。
        // 没有时间戳列的 countdowns/categories 用导出时刻、checkin 用 at、成就用 unlockedAt 当版本戳。
        "countdowns" to setOf("title", "target", "repeatYearly", "note", "weekday", "dayOfMonth"),
        "categories" to setOf("name", "kind", "hue", "lat", "lng", "displayNames"),
        "checkin_records" to setOf("todoId", "date", "at", "kind", "numValue", "unit", "textValue", "tags"),
        "achievements" to setOf("key", "unlockedAt"),
    )
}
