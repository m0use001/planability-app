package io.github.m0use001.planability.ai

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 区间摘要**结构性根治**守卫（2026-12-23）。
 *
 * 用户拍板：「质量门不可能覆盖所有的情况，就是个治标不治本的方法」「换模型又不行」。
 * 旧做法是正则猜转录格式（`[#N] 用户：`），模型换成 `#N\n用户：` 就漏——注定打地鼠。
 *
 * 新做法两道，都与格式无关：
 * ① **正向契约**：压缩模型必须输出四字段 JSON（facts/decisions/pending/preferences）。
 *    逐条转录在结构上不是合法 JSON，无论什么写法都过不了解析；
 * ② **直接度量**：`verbatimCopyRatio` 算输出里逐字复制输入的占比，>= 0.5 判转录。
 *    这是量「抄了多少」，不是猜「像哪种坏格式」。
 *
 * 两道都不判长度（12-22 用户两次拍板：不许 200 字硬限、不许按条数预算）。
 */
class RangeSummaryQualityGuardTest {

    private val transcript = listOf(
        "[#1146] 用户：你现在辅助我学习微积分，项目所在文件夹下有一个资料文件夹里有资料，你看一下",
        "[#1147] 助手：我先看一下文件库的结构，找到你说的「资料」文件夹。",
        "[#1148] 工具结果：[OK] 项目记忆/（3 项）",
        "[#1149] 助手：微积分项目下没有「资料」的，我到手机存储里找找这个「资料」文件夹。",
    ).joinToString("\n")

    // ---------- ① 正向 JSON 契约 ----------

    @Test
    fun `原始转录不是合法JSON 结构上就过不了`() {
        // 真机 2026-12-23 截图的原样输出：#1146 换行 用户：（旧正则漏掉的那种格式）
        val rawTranscript = "[12/23 #1146-1325] #1146\n用户：你现在辅助我学习微积分\n\n#1147\n助手：我先看一下文件库的结构"
        assertNull("逐条转录必须被契约拒绝（不是合法 JSON）", parseRangeSummary(rawTranscript))
        // 旧格式同样过不了
        val oldFormat = "[12/22 #753-756] [#753] 用户：现在我需要你当Python编程助手\n[#754] 助手：我先看看文件库"
        assertNull("旧格式逐条转录也必须被拒", parseRangeSummary(oldFormat))
    }

    @Test
    fun `合法JSON四字段齐全 则解析为可读摘要`() {
        val json = """{"facts":["微积分项目目录下没有「资料」文件夹"],"decisions":["改去手机存储根目录查找"],
            "pending":["确认资料文件夹真实位置"],"preferences":[]}"""
        val out = parseRangeSummary(json)
        assertNotNull("合法契约必须放行", out)
        assertTrue("必须带关键事实节", out!!.contains("【关键事实】"))
        assertTrue("必须带未完成节", out.contains("【未完成事项】"))
        assertFalse("空数组的节不该出现", out.contains("【用户偏好】"))
    }

    @Test
    fun `契约缺字段或类型不符则拒绝`() {
        assertNull("缺 decisions 字段必须拒", parseRangeSummary("""{"facts":["x"],"pending":[],"preferences":[]}"""))
        assertNull("数组里混入非字符串必须拒", parseRangeSummary("""{"facts":["x",123],"decisions":[],"pending":[],"preferences":[]}"""))
        assertNull("空串占位必须拒", parseRangeSummary("""{"facts":[""],"decisions":[],"pending":[],"preferences":[]}"""))
        assertNull("四个数组全空必须拒", parseRangeSummary("""{"facts":[],"decisions":[],"pending":[],"preferences":[]}"""))
        assertNull("完全不是 JSON 必须拒", parseRangeSummary("用户要建 Python 编程助手，已建。"))
    }

    @Test
    fun `围栏包裹的JSON也要能解析`() {
        val fenced = "```json\n{\"facts\":[\"闭包捕获变量\"],\"decisions\":[],\"pending\":[],\"preferences\":[]}\n```"
        val out = parseRangeSummary(fenced)
        assertNotNull("```json 围栏必须剥掉", out)
        assertTrue(out!!.contains("闭包捕获变量"))
    }

    // ---------- ② 直接度量逐字复制 ----------

    @Test
    fun `逐字复制占比高 判为转录`() {
        // 把转录原文塞进合法 JSON —— 契约过了，但内容是抄的，靠度量拦
        val stuffed = """{"facts":["你现在辅助我学习微积分，项目所在文件夹下有一个资料文件夹里有资料，你看一下"],
            "decisions":["我先看一下文件库的结构，找到你说的「资料」文件夹。"],
            "pending":["微积分项目下没有「资料」的，我到手机存储里找找这个「资料」文件夹。"],"preferences":[]}"""
        val summary = parseRangeSummary(stuffed)
        assertNotNull("结构上是合法 JSON", summary)
        assertTrue("逐字复制占比必须 >= 0.5 判为转录", isVerbatimTranscript(summary!!, transcript))
    }

    @Test
    fun `转述的真摘要复制占比低 必须放行`() {
        val rephrased = """{"facts":["项目根目录下找不到名为「资料」的子目录，需扩大到手机存储搜索"],
            "decisions":["文件库结构已扫描，确认无该目录"],
            "pending":["在手机存储根目录定位资料文件夹并迁移项目数据"],
            "preferences":["用户要求先看文件库结构再动手"]}"""
        val summary = parseRangeSummary(rephrased)
        assertNotNull(summary)
        assertFalse("转述内容不得被判为转录", isVerbatimTranscript(summary!!, transcript))
        assertTrue("复制占比应远低于阈值", verbatimCopyRatio(summary, transcript) < 0.5f)
    }

    @Test
    fun `复制度量与格式无关`() {
        // 同样是逐字复制，但换成无方括号、换行分隔的写法——度量照样抓到
        val plain = "你现在辅助我学习微积分，项目所在文件夹下有一个资料文件夹里有资料，你看一下我先看一下文件库的结构"
        assertTrue("无方括号的逐字复制也必须被度量抓到", verbatimCopyRatio(plain, transcript) >= 0.5f)
        // 短片段（数字/公式，提示词要求原样照抄）不算抄袭
        val withNumbers = "积分上限是 4.4，日期 2026-12-23，公式 \\int_0^1 x^2 dx = 1/3。"
        assertFalse("要求原样照抄的数字公式不得误伤", isVerbatimTranscript(withNumbers, transcript))
    }

    @Test
    fun `不判长度 长摘要必须放行`() {
        val long = buildString {
            append("""{"facts":[""")
            repeat(40) { append("\"要点 $it：闭包捕获变量 x=42、装饰器 @cache 的 LRU 语义、推导式作用域规则\",")
            }
            append("],\"decisions\":[],\"pending\":[],\"preferences\":[]}")
        }
        val out = parseRangeSummary(long)
        assertNotNull("长摘要（保真大段讲解）必须放行——不许设字数上限", out)
        assertFalse(isVerbatimTranscript(out!!, transcript))
    }

    // ---------- 源码钉：fallback 链必须用新契约 ----------

    @Test
    fun `fallback链使用结构化解析而非旧正则`() {
        val engine = runCatching {
            Files.readString(java.nio.file.Path.of("app/src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt"))
        }.getOrNull() ?: runCatching {
            Files.readString(java.nio.file.Path.of("src/main/java/io/github/m0use001/planability/ai/ChatEngine.kt"))
        }.getOrNull() ?: error("找不到 ChatEngine.kt")
        assertTrue("askSummaryModel 必须用 parseRangeSummary 做契约校验",
            "parseRangeSummary(" in engine)
        assertTrue("askSummaryModel 必须用逐字复制度量做第二道",
            "isVerbatimTranscript(" in engine)
        assertFalse("旧的正则质量门必须已删除", "isUsableRangeSummary" in engine)
        assertTrue("质量门拒绝后必须 continue 到下一个模型",
            "rejectedCount++" in engine && Regex("reply = null\\s+continue").containsMatchIn(engine))
        // 提示词必须要求 JSON 输出
        val sys = engine.substringAfter("RANGE_SUMMARY_SYS_PROMPT =")
            .substringBefore("\n\n    /**")
            .lines().filter { it.trimStart().startsWith("\"") }.joinToString("\n")
        assertTrue("提示词必须要求只输出 JSON", "只输出一个 JSON 对象" in sys)
        assertTrue("提示词必须列出四个键", "facts" in sys && "decisions" in sys && "pending" in sys && "preferences" in sys)
        assertFalse("提示词不许有 200 字硬限", "200 字" in sys)
        assertTrue("提示词必须要求信息不丢", "信息不丢" in sys)
    }

    @Test
    fun `复制度量边界 k=12 下短片段不误伤`() {
        // 输入里出现过的短词（<12 字）不应把整段标成抄袭
        val short = "用户说好的"
        assertEquals(0f, verbatimCopyRatio(short, transcript), 0.01f)
        assertFalse(isVerbatimTranscript(short, transcript))
    }
}
