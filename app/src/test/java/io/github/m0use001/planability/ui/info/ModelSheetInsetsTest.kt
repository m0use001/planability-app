package io.github.m0use001.planability.ui.info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 两处切模型面板实录修复（2026-11-12 用户同轮报的两条）：
 *
 * ①「deepseek 4.1 flash 切到 auto，上下文 33%→100%」——contextWindowOf 是字符串 contains
 *    猜测表，对 Routability 的精确模型名（auto / deepseek-ai/deepseek-v4.1-flash 等）不认识：
 *    deepseek 分支给 128k、auto 全不命中掉 32k 兜底。切到 auto 的瞬间同一份历史按 32k 折算
 *    直接爆表。真源是 RoutabilityCatalog.MODEL_CONTEXT（全表 1M，auto 也在），现在优先查它。
 *
 * ②「模型与思考面板弹出时思考强度行被手势区遮住」——两轮修复：navigationBarsPadding
 *    前置/后置在 ModalBottomSheet 里都实测无效（inset 被消费 → padding 返回 0，v19.14
 *    同款教训）。终版=滚动内容尾部放 windowInsetsBottomHeight(WindowInsets.navigationBars)
 *    的显式 Spacer，直读根窗口 inset 不受消费影响。
 */
class ModelSheetInsetsTest {

    private fun source(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "app/src/main/java/io/github/m0use001/planability").isDirectory) {
            dir = dir.parentFile
        }
        val f = File(requireNotNull(dir) { "找不到仓库根" }, rel)
        assertTrue("源码不在了：$rel", f.isFile)
        // Windows checkout 是 CRLF，结构化断言先归一化
        return f.readText(Charsets.UTF_8).replace("\r\n", "\n")
    }

    // ---------- ① auto 的上下文窗口 ----------

    @Test
    fun `contextWindowOf 优先查 RoutabilityCatalog，auto 不再掉 32k 兜底`() {
        val catalog = io.github.m0use001.planability.ai.pool.RoutabilityCatalog
        // 真源表里每个模型（含 auto）都得给 1M（目录快照只收 1M 模型）
        val oneM = catalog.MODEL_CONTEXT.getValue("auto")
        assertTrue("目录快照的 1M 常量异常：$oneM", oneM >= 1_000_000L)
        catalog.MODEL_CONTEXT.forEach { (name, win) ->
            assertEquals("MODEL_CONTEXT[$name] 应为 1M", oneM, win)
        }
        // 实际函数：auto 与显式模型都命中真源表
        assertEquals(oneM.toInt(), io.github.m0use001.planability.data.contextWindowOf("auto"))
        assertEquals(
            oneM.toInt(),
            io.github.m0use001.planability.data.contextWindowOf("deepseek-ai/deepseek-v4.1-flash")
        )
        // 目录外的名字仍走老猜测表（deepseek 官方 1M / 老托管 128k）
        assertEquals(1_000_000, io.github.m0use001.planability.data.contextWindowOf("deepseek-v4-flash-official"))
        assertEquals(128_000, io.github.m0use001.planability.data.contextWindowOf("deepseek-r1"))
        // 2026-12-24：未知模型兜底 32K → 1M（不再静默把历史砍到 12K 下限并锚死）
        assertEquals(1_000_000, io.github.m0use001.planability.data.contextWindowOf("some-nim-model"))
    }

    @Test
    fun `网关新API模型全量命中真实窗口_不再掉32K兜底`() {
        val windows = io.github.m0use001.planability.ai.pool.RoutabilityCatalog.MODEL_WINDOWS
        assertTrue("窗口真源应与网关 config.json 同步（≥40 条）", windows.size >= 40)
        windows.forEach { (name, win) ->
            assertEquals("窗口真源未命中：$name", win.toInt(), io.github.m0use001.planability.data.contextWindowOf(name))
        }
        // ◆ 「辅助学习微积分」用的正是这个模型，曾经的元凶（32K → 预算 12K → 砍 1058 条）
        assertEquals(1_000_000, io.github.m0use001.planability.data.contextWindowOf("nvidia/nemotron-3-ultra-550b-a55b"))
    }

    @Test
    fun `contextWindowOf 的猜测表在真源表之后（优先级结构）`() {
        val src = source("app/src/main/java/io/github/m0use001/planability/data/SettingsRepo.kt")
        val fn = src.substringAfter("fun contextWindowOf(")
        val catalogIdx = fn.indexOf("RoutabilityCatalog.MODEL_CONTEXT")
        val guessIdx = fn.indexOf("m.contains(\"mimo\")")
        assertTrue("contextWindowOf 没查真源表", catalogIdx >= 0)
        assertTrue("真源表查询必须先于字符串猜测（否则精确名被 contains 抢走）", catalogIdx < guessIdx)
    }

    // ---------- ② sheet 尾部被手势区遮住 ----------

    private fun sheetColumn(src: String, marker: String): String {
        val sheet = src.indexOf(marker)
        assertTrue("找不到 sheet（$marker）", sheet >= 0)
        val col = src.indexOf("Column(", sheet)
        assertTrue("sheet 里找不到内容 Column", col >= 0)
        return src.substring(col, src.indexOf(") {", col).coerceAtLeast(col))
    }

    /** 2026-11-12 二修（用户「思考强度仍被手势区挡住，要手动上滑」）：navigationBarsPadding
     *  前置/后置在 ModalBottomSheet 里都实测无效——inset 被上游消费后 padding 返回 0
     *  （v19.14 同款教训，ChatScreen InputBar 注释「那个 padding 返回 0」）。终版方案=
     *  滚动内容**尾部**放显式量导航栏高度的 Spacer（windowInsetsBottomHeight 直读根窗口
     *  inset，不受消费影响），内容滚到底时最后一行整段抬到手势条上方。
     *
     *  2026-11-12 三修（用户「最底下思考强度汉字还是被遮住」第三报）：①②两刀都能让
     *  内容滚到，但模型多时**档位行在折叠线以下**、打开即不可见（20:59 真机截图实证）。
     *  终版=结构重排：模型列表 LazyColumn(weight(1f,fill=false)) 自己滚，思考强度整段
     *  落在滚动区之外**钉底**，打开即完整可见（模拟器 22:51 实测：1080×2400、导航栏顶
     *  2337、"max" bottom=2289）；尾部显式 Spacer 保留（底缘留白）。 */
    /**
     * 2026-12-08 用户三报（思考滑条滑不动 / 两种思考选择方式并存 / 面板无法下拉收回）：
     * 终版设计 = **思考选择唯一入口是发送设置面板的 chips**；本 sheet 只列模型。
     * 同时恢复 sheet 手势（把手可下拉收回）——11-15 的 sheetGesturesEnabled=false
     * 会连内部 Slider 一起禁拖，且列表已缩成纯模型行，抢手势老风险消失。
     */
    @Test
    fun `选择模型 sheet：纯模型列表、无思考滑条、手势可拖拽关闭`() {
        val src = source("app/src/main/java/io/github/m0use001/planability/ui/info/ChatScreen.kt")
        val sheet = src.indexOf("fun ModelPickerSheet")
        assertTrue("找不到 ModelPickerSheet", sheet >= 0)
        val nextFun = Regex("\nfun |\\nprivate fun |\\ninternal fun ").find(src, sheet)?.range?.first
            ?: src.length
        val body = src.substring(sheet, nextFun)
        assertTrue("模型列表必须 LazyColumn(weight(1f, fill = false)) 自己滚",
            body.contains("androidx.compose.foundation.lazy.LazyColumn") &&
                body.contains("weight(1f, fill = false)"))
        // 思考滑条已被移除：真回潮风险是 **Slider( 调用**。2026-12-14 用户点名
        // 「这里看不到思考强度（12-08 砍过头）」→ 面板改以 **chips 形态**展示档位，
        // 「思考强度」四字合法出现在标签/注释里，不能再当违禁串（假红）。
        assertTrue("本 sheet 不许回潮思考滑条（档位只许 chips 形态）",
            !body.contains("Slider("))
        // 手势条款已随 12-14 设计演进（`976b1511` 真机验收过）：面板只剩 chips+点选，
        // **有意** sheetGesturesEnabled=false 取消滑动收起（当年禁它是为了救 Slider 拖动，
        // Slider 没了这条约束就失效）。保留的硬约束只有：不许回潮 Slider(。
        assertTrue("sheet 尾部必须保留显式导航栏高度 Spacer",
            body.contains("Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))"))
        // 整列 verticalScroll 不许回潮（它把档位行送进折叠线以下，①②两刀的教训）
        assertTrue("整列 verticalScroll 必须移除",
            !body.substringBefore("LazyColumn").contains("verticalScroll"))
    }

    @Test
    fun `工作流 sheet 同款尾 Spacer（同一坑）`() {
        val src = source("app/src/main/java/io/github/m0use001/planability/ui/info/ChatWorkflowSheet.kt")
        // 2026-11-15：所有 ModalBottomSheet 统一加了 dragHandle = null（去掉默认小横条），
        // 锚点不能再假设 onDismissRequest 紧跟左括号——改成定位 ModalBottomSheet( 本身。
        val sheet = src.indexOf("ModalBottomSheet(")
        assertTrue("找不到工作流 sheet", sheet >= 0)
        val tail = src.substring(sheet)
        assertTrue("工作流 sheet 滚动内容尾部必须放显式导航栏高度 Spacer",
            tail.contains("Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))"))
        val col = sheetColumn(src, "ModalBottomSheet(")
        assertTrue("工作流 sheet 的 Column 外层同样不应再挂 navigationBarsPadding",
            !col.contains(".navigationBarsPadding()"))
    }
}
