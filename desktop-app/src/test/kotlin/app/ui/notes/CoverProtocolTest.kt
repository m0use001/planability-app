package app.ui.notes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals

/**
 * P1 门：封面协议（手机端 CoverPaletteCodingTest/CoverStyleCoverageTest 的桌面等价）。
 * 每条都做过植入故障验证（改错编码/漏注册配色后对应断言 FAIL）。
 */
class CoverProtocolTest {

    /** 全部可选择款（15 矢量 + 素色 + 文字 + 图标；MC 款素材包未注册不出现）。 */
    private val styles = COVER_PICKER_STYLES

    @Test
    fun `picker styles list has the full roster`() {
        // 15 款矢量 + 素色(-1) + 文字(90) + 图标(16) = 18；少了哪款哪条红
        assertEquals(18, styles.size, "选择器款式数漂移：$styles")
        assertTrue(styles.containsAll((0..14).toList()), "15 款矢量必须在列")
        assertTrue(COVER_MC !in styles, "素材包未注册时 MC 款不许进选择器")
        assertTrue(CoverArtPack.available == false || COVER_MC in styles, "素材包注册后 MC 必须可选")
    }

    @Test
    fun `encode decode roundtrip for every style and palette`() {
        for (base in styles + COVER_MC) {
            val count = CoverPalettes.countOf(base)
            for (p in 0 until count) {
                val code = encodeCoverStyle(base, p)
                assertEquals(base, coverBaseStyle(code), "款式位丢失：base=$base palette=$p")
                assertEquals(p, coverPaletteIndex(code), "配色位丢失：base=$base palette=$p")
            }
        }
    }

    @Test
    fun `solid minus one stays untouched`() {
        // 兼容契约：-1 是 Room 迁移 29→30 与 AI 建默认笔记本的写入值，必须原样
        assertEquals(COVER_SOLID, encodeCoverStyle(COVER_SOLID, 0))
        assertEquals(COVER_SOLID, coverBaseStyle(-1))
        assertEquals(0, coverPaletteIndex(-1))
        // 负数区间编码：-2 = 第 1 套
        assertEquals(-2, encodeCoverStyle(COVER_SOLID, 1))
        assertEquals(1, coverPaletteIndex(-2))
        // 款式 0 的第 1 套配色 = 100 = STRIDE（历史上被误判成特殊款的坑）
        assertEquals(100, encodeCoverStyle(0, 1))
        assertEquals(0, coverBaseStyle(100))
        assertEquals(200, encodeCoverStyle(0, 2))
        assertEquals(0, coverBaseStyle(200))
    }

    @Test
    fun `every selectable style has a palette and full color roles`() {
        // 图标款漏注册 iconTones 的历史坑：byStyle 查不到 → 配色芯片空、没法换底色
        for (base in styles) {
            assertNotEquals(0, CoverPalettes.of(base).size, "款式 $base 没有配色表")
            val pal = CoverPalettes.of(base).first()
            assertTrue(pal.label.isNotBlank(), "款式 $base 的第 0 套配色没有名字")
        }
        // 素色/文字/图标款只要 base 一个角色；矢量款要 bg/ink 系——抽查画得到
        assertEquals(4, CoverPalettes.countOf(COVER_SOLID))
        assertEquals(4, CoverPalettes.countOf(COVER_ICON))
        assertEquals(2, CoverPalettes.countOf(9)) // Art Deco（原色 + 黑金，黑金只给它）
        assertEquals(3, CoverPalettes.countOf(0)) // 包豪斯
    }

    @Test
    fun `clamp palette converges out of range index to zero`() {
        assertEquals(0, CoverPalettes.clampPalette(COVER_SOLID, 4))
        assertEquals(0, CoverPalettes.clampPalette(0, 3))
        assertEquals(2, CoverPalettes.clampPalette(0, 2))
        assertEquals(0, CoverPalettes.clampPalette(COVER_MC, 0)) // 空表也收敛
    }

    @Test
    fun `normalize converges legacy and stray codes`() {
        // 白名单外陌生编号 → 素色（真机存在 coverStyle=13/18 历史值……13 现在合法，18 仍陌生）
        assertEquals(COVER_SOLID, normalizeCoverStyle(18))
        assertEquals(COVER_SOLID, normalizeCoverStyle(99))
        assertEquals(COVER_SOLID, normalizeCoverStyle(6_018))
        // 文字款不在选择器白名单的常规段，但合法——单独放行
        assertEquals(encodeCoverStyle(COVER_TEXT, 1), normalizeCoverStyle(190))
        // 配色越界收敛：款式 8 只有 3 套配色，第 9 套 → 0
        assertEquals(encodeCoverStyle(8, 0), normalizeCoverStyle(908))
        // 正常往返（108 = 款式 8 + 第 1 套配色，clamp 后原样编回）
        assertEquals(108, normalizeCoverStyle(108))
    }

    @Test
    fun `material icon jar scan enumerates and resolves vectors`() {
        // 会红的门：material-icons-extended 依赖缺失 / jar 扫描坏了 → COUNT=0 全红
        assertTrue(MaterialIconSet.COUNT > 100, "filled 图标池枚举失败：COUNT=${MaterialIconSet.COUNT}")
        assertTrue(MaterialIconSet.NAMES.first() < MaterialIconSet.NAMES.last(), "名字表必须有序（展示顺序稳定）")
        assertNotNull(MaterialIconSet.vectorOf(0), "第一个图标解析不出 ImageVector")
        assertNotNull(MaterialIconSet.vectorOf(MaterialIconSet.COUNT - 1), "最后一个图标解析不出 ImageVector")
        assertEquals(null, MaterialIconSet.vectorOf(-1))
    }

    @Test
    fun `icon csv slot protocol roundtrip`() {
        assertEquals("-1,5", writeSlot("", 1, 5))          // 补齐用 -1，不补 0
        assertEquals(-1, readSlot("-1,5", 0))              // 未指定
        assertEquals(5, readSlot("-1,5", 1))
        assertEquals(-1, readSlot("", 3))                  // 空串=全未指定
        // coerce：换款式时下标迁池（选了半天没反应的根修）
        val mat = MaterialIconSet.offset
        assertEquals(mat, coerceIconToStyle(0, COVER_ICON))
        assertEquals(0, coerceIconToStyle(mat + 7, 3))
        assertEquals(mat + 7, coerceIconToStyle(mat + 7, COVER_ICON))
        // 陪衬图留在同一池
        val nb = nearby(mat + 7, 3)
        assertTrue(MaterialIconSet.isMaterial(nb))
    }
}
