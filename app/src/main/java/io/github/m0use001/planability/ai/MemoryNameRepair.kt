package io.github.m0use001.planability.ai

import io.github.m0use001.planability.core.AppTime
import io.github.m0use001.planability.data.Graph

/**
 * **存量脏名的一次性修复**（2026-12-16）。
 *
 * ## 为什么要有
 * 写入侧已经有 [MemoryNameNormalizer]（新记忆入库即规范化），但**存量**脏名还在：
 * 真机库实证——`用户 #1146 学习微积分`（发言编号当名）、`我在和用户做英语作文`/
 * `在用户做个人小说写作 - ◆…`（scene 句当名）、`在 11-13 日用户发言后，助手确认…`
 * （整段叙事当名）等几十条。脏名不只是难看：它经 `safeSlug(name)+".md"` 变成
 * **项目记忆目录里的文件名**，用户点进去看到的是 `用户 #1146-学习微积分.md` 这种。
 *
 * ## 怎么做
 * 三段式，**先算计划 → 人/脚本看过 → 再落库**：
 * 1. [plan] 是**纯函数**：输入 (id, projectId, name, description)，输出改名计划，
 *    便于单测与预览；
 * 2. [apply] 原地 `UPDATE memories SET name=…`（**不动 id 与其余字段**，
 *    FTS 外部内容表由 Room 触发器同步）；
 * 3. 改名后由 [io.github.m0use001.planability.data.MemoryFiles.export] 重导镜像：
 *    导出末尾的 keep 循环会**删掉旧文件**、写新文件（所以镜像不用手工搬）。
 *
 * ## 冲突怎么办
 * 唯一索引是 (name, projectId)：新名撞上同项目已有条目会**物理替换**掉那一条（数据丢失）。
 * 所以 [plan] 内置占名表：撞名就追加 `-2`/`-3` 后缀，且**只增不减**——
 * 旧名从占名表里释放（它确实被腾出来了）。
 */
internal object MemoryNameRepair {

    /** 执行标记（KV）：跑过一次就不再跑（幂等） */
    // v2：2026-12-16 首次跑完后发现「改名 → 导出收养旧文件 → 又长出同名脏行」，
    // 修法是改名时同步删旧镜像文件（见 apply），所以标记升版让修复再跑一遍。
    const val FLAG = "mem.nameRepair.v3"

    /** 参与改名计划的一行（与 Room 实体解耦，纯函数好测） */
    data class Row(
        val id: Long,
        val projectId: Long,
        val name: String,
        val description: String,
    )

    /** 一条改名；[duplicate] = 与同项目另一条是同一条记忆（软删，不改名） */
    data class Rename(val id: Long, val projectId: Long, val from: String, val to: String, val duplicate: Boolean = false)

    /**
     * 算改名计划（纯函数）。
     *
     * 规则与写入侧一致：用 [MemoryNameNormalizer.normalize] 把名字拉回
     * 「短、稳定、可当文件名」；合规英文 slug 原样保留。
     *
     * 撞名分两种：
     * - 撞上的那条**描述相同** → 说明是同一条记忆被收养/重复写了两遍 → **软删本条**
     *   （真机实测：改名后导出把旧镜像文件当孤儿收养回来，于是多出同名重复行）；
     * - 描述不同 → 是两条不同记忆 → 加后缀 `-2`/`-3`（唯一索引 REPLACE 会覆盖别人）。
     */
    fun plan(rows: List<Row>): List<Rename> {
        // 同项目已占用的名字（小写比较）→ 行
        val taken = HashMap<Long, MutableMap<String, Row>>()
        rows.forEach { r ->
            taken.getOrPut(r.projectId) { mutableMapOf() }[r.name.lowercase()] = r
        }
        val out = ArrayList<Rename>()
        for (r in rows) {
            var normalized = MemoryNameNormalizer.normalize(r.name, r.description)
            // 名字彻底空了（只剩「用户 #7312」这类）→ 给一个**唯一**的兜底名，
            // 不然多条都会叫 "memory"（唯一索引 (name, projectId) 会互相顶掉）。
            if (normalized == "memory") normalized = "memory-${r.id}"
            if (normalized.isBlank() || normalized == r.name) continue
            val map = taken.getOrPut(r.projectId) { mutableMapOf() }
            // 旧名被腾出来（它确实要改掉）
            map.remove(r.name.lowercase())
            var name = normalized
            var i = 2
            var duplicate = false
            while (true) {
                val holder = map[name.lowercase()]
                if (holder == null) {
                    map[name.lowercase()] = r
                    break
                }
                if (holder.id != r.id && holder.description.isNotBlank() &&
                    holder.description.trim() == r.description.trim()
                ) {
                    // 同一条记忆的重复行 → 软删，不改名
                    duplicate = true
                    break
                }
                name = "$normalized-$i"
                i++
            }
            out += Rename(r.id, r.projectId, r.name, name, duplicate)
        }
        return out
    }

    /**
     * 执行改名。返回实际改掉的条数。
     *
     * 只改 name 与 updatedAt：id / createdAt / 正文 / 来源 / 重要度 / 失效标记全不动。
     * 走 DAO 的 upsert（带原 id）→ 行 id 不变，memory_links 的引用不失效；
     * FTS 是外部内容表，Room 的同步触发器会在写后重建对应行。
     */
    suspend fun apply(entities: List<io.github.m0use001.planability.data.MemoryEntity>, plan: List<Rename>): Int =
        withContextIo {
            val byId = entities.associateBy { it.id }
            val now = AppTime.nowMillis()
            var n = 0
            // 按项目分组：改名后要把**旧镜像文件**删掉，否则下一次导出会把它们当孤儿收养回来
            val oldByProject = HashMap<Long, MutableList<String>>()
            for (r in plan) {
                val e = byId[r.id] ?: continue
                if (r.duplicate) {
                    // 重复行：软删（墓碑保留，正文仍可回溯）
                    Graph.db.memoryDao().softDelete(r.id, now)
                    n++
                    continue
                }
                Graph.db.memoryDao().upsert(e.copy(name = r.to, updatedAt = now))
                oldByProject.getOrPut(r.projectId) { mutableListOf() }.add(r.from)
                n++
            }
            oldByProject.forEach { (pid, olds) ->
                runCatching { io.github.m0use001.planability.data.MemoryFiles.deleteMirrorFiles(pid, olds) }
            }
            n
        }

    /** 一次性入口：已跑过就返回 0；否则算计划 → 落库 → 打标记。 */
    suspend fun runOnce(): Int {
        val done = runCatching { Graph.settings.kvGet(FLAG) }.getOrNull()
        if (done == "done") return 0
        var n = 0
        runCatching {
            val entities = Graph.db.memoryDao().all()
            val rows = entities.map { Row(it.id, it.projectId, it.name, it.description) }
            val p = plan(rows)
            n = apply(entities, p)
            android.util.Log.i(
                "MemoryNameRepair",
                "改名 $n 条：${p.take(5).joinToString { "${it.from}→${it.to}" }}"
            )
        }
        runCatching { Graph.settings.kvPut(FLAG, "done") }
        return n
    }

    private suspend fun <T> withContextIo(block: suspend () -> T): T =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { block() }
}
