package io.github.m0use001.planability.ai.ptl

/**
 * **文件库清单的过滤与「最接近的文件」推断**（2026-12-16）。
 *
 * ## 为什么要有
 * 真机◆（微积分）实录：用户让 AI 读课件，AI 连打 **38 次** `file_library_list`，
 * 每次返回 22–36KB 的全量目录树 → 它自己都说「文件库太长，读不了文件」，
 * 然后转头去**猜文件名**（`Chp7` / `项目文件/Chp7.pptx`）→ 两次都「不在文件库」。
 * 工具错误里其实已经写了可用写法，但模型没有列目录，也没有如实转述失败原因
 * （把「文件不存在」说成「太长读不了」= 失败契约被曲解）。
 *
 * 三处配套：
 * 1. **清单可过滤**（[matchesFilter]）：模型要「课件」就别拉整个树；
 * 2. **找不到时给候选**（[nearest]）：把最像的几个真实文件名直接给它，
 *    它就能用真名重读，而不是继续猜；
 * 3. 错误文案里明说「不存在 ≠ 太长」（见 ToolExecImpls 的 file_library_read）。
 */
internal object FileLibraryQuery {

    /**
     * 名称过滤（大小写不敏感、子串）。
     *
     * - [query] 空 → 全部（保持旧行为）
     * - [query] 非空 → 路径里含这个词的条目才留（目录名也算命中，
     *   这样「课件」能命中 `资料/chapter 1 Limits  A课件/…` 这一整支）
     */
    fun matchesFilter(relPath: String, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return relPath.lowercase().contains(q.lowercase())
    }

    /** 去掉扩展名的主干（`Chp7.pptx` → `chp7`） */
    private fun stem(name: String): String {
        // 注意：substringAfterLast('/') 找不到分隔符时返回**原串**；
        // 写成 substringAfterLast('/', "") 会得到空串 → 所有候选都被判成「主干相同」。
        val n = name.substringAfterLast('/')
        val dot = n.lastIndexOf('.')
        val s = if (dot > 0) n.substring(0, dot) else n
        return s.trim().lowercase()
    }

    /**
     * 找出与查询最接近的文件名（最多 [limit] 个）。
     *
     * 打分（**匹配范围含目录**——真机实录：文件叫 `2026 chapter 7 - 2`，
     * 但它住在 `资料/Chp7/` 里，模型查的是「Chp7」；只看文件名就一个都匹配不上）：
     * - 主干完全相同（忽略大小写/扩展名）→ 最高
     * - 一方包含另一方 → 次之（长度差越小越高）
     * - 共享 ≥2 个字符的词块（数字/字母连段）→ 再次
     *
     * 返回的是**相对路径**（sub/name），模型可以直接拿去 file_library_read。
     */
    fun nearest(query: String, files: List<Pair<String, String>>, limit: Int = 5): List<String> {
        val q = query.trim()
        if (q.isEmpty() || files.isEmpty()) return emptyList()
        val qStem = stem(q)
        val qTokens = tokens(q)
        val scored = files.mapNotNull { (sub, name) ->
            val rel = if (sub.isBlank()) name else sub + "/" + name
            val fStem = stem(name)
            val fPath = rel.lowercase()
            var score = 0
            if (fStem == qStem) score = 100
            else if (fStem.isNotEmpty() && qStem.isNotEmpty() &&
                (fStem.contains(qStem) || qStem.contains(fStem))
            ) {
                score = 70 - kotlin.math.abs(fStem.length - qStem.length)
            } else {
                // 目录名命中也算（Chp7 → 资料/Chp7/…）
                val shared = qTokens.count { t -> t.length >= 2 && fPath.contains(t) }
                if (shared > 0) score = 30 + shared * 5
            }
            if (score <= 0) null else score to rel
        }
        return scored.sortedWith(compareByDescending<Pair<Int, String>> { it.first }.thenBy { it.second })
            .take(limit)
            .map { it.second }
    }

    /** 词块：连续的数字/字母（中文整段也算一块） */
    private fun tokens(s: String): List<String> =
        Regex("""[0-9A-Za-z]+|[\u4e00-\u9fff]+""").findAll(s).map { it.value.lowercase() }.toList()

    /**
     * 清单里的一行（纯数据，便于单测）。
     *
     * @param relPath 完整相对路径（目录用 `子目录/目录名`，文件用 `子目录/文件名`）
     */
    internal data class LibEntry(
        val depth: Int,
        val isDir: Boolean,
        val name: String,
        val relPath: String,
        val childCount: Int = 0,
        val sizeLabel: String = "",
    )

    /**
     * **按 query 过滤清单，保留命中文件的目录链**（2026-12-17 用户实报根修）。
     *
     * ## 病根（真机实录）
     * 用户把微积分项目绑在 `/sdcard/大学文件/高等数学/微积分/`，课件在
     * `项目数据/项目文件/资料/Chp7/2026 chapter 7 - 2/` 下的 ppt 文件——
     * **路径解析完全正确**。但模型 `file_library_list(query="Chp7")` 时：
     * - 顶层目录 `项目文件` **自己的名字**不含 "Chp7" → 被剪掉 → **整棵子树不再展开**；
     * - 于是 Chp7 下的文件**永远走不到**「按完整相对路径过滤」那一步；
     * - 模型看不到文件，就去猜别的绝对路径 → 读不到 → 对用户说「文件工具没挂上 / 读不到」。
     *
     * 根因是**两套口径**：目录剪枝只看**目录名**，文件过滤看**完整相对路径**。
     * 只把目录也改成看完整路径**还不够**——中间目录 `项目文件/资料` 同样不含
     * "Chp7"，照样会被剪。所以正解是：**目录不参与剪枝，只保留「子树里有命中文件」的目录**。
     *
     * 纯函数，JVM 可测（门见 [FileLibraryQueryFilterTest]）。
     */
    internal fun filterLibEntries(entries: List<LibEntry>, query: String): List<LibEntry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        // ① 命中的文件（看完整相对路径）
        val hitFiles = entries.filter { !it.isDir && matchesFilter(it.relPath, q) }
        if (hitFiles.isEmpty()) return emptyList()
        // ② 保留「子树里有命中文件」的目录（目录本身也可命中，如 query="课件"）
        val keptDirs = entries.filter { dir ->
            if (!dir.isDir) return@filter false
            if (matchesFilter(dir.relPath, q)) return@filter true
            val prefix = dir.relPath + "/"
            hitFiles.any { it.relPath.startsWith(prefix) }
        }
        // ③ 按原顺序输出（目录深度优先序，父目录天然在子项之前）
        val keepDirs = keptDirs.toSet()
        return entries.filter { it in keepDirs || it in hitFiles }
    }
}
