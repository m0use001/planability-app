package io.github.m0use001.planability.ui.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 围栏分段（2026-12-26「未被识别的 CPP 代码块」根修的门）。
 *
 * 真机 chat_messages id=9709：模型把代码块写进有序列表项（`1. …` 后空行 + 缩进 3 空格），
 * CommonMark 合法，但旧 `splitFenceSegmentsUncached` 用 `line.startsWith("```")` 只认顶格围栏，
 * 缩进的 ```cpp 被当成正文 → 整段 C++ 连同 ``` 标记裸显。契约：缩进围栏必须识别成代码段，
 * 且 dedent 掉开栏缩进；顶格围栏行为不变（回归保护）。
 */
class FenceSegmentsTest {

    private fun codes(md: String) = splitFenceSegmentsUncached(md).filter { it.code }
    private fun texts(md: String) = splitFenceSegmentsUncached(md).filter { !it.code }

    @Test
    fun `顶格围栏照常识别`() {
        val md = "文字\n```cpp\nint x;\n```\n尾"
        val cs = codes(md)
        assertEquals(1, cs.size)
        assertTrue(cs[0].text.startsWith("```cpp"))
        assertTrue(cs[0].text.contains("int x;"))
    }

    @Test
    fun `列表内缩进围栏也识别为代码_且dedent开栏缩进`() {
        // 复刻真机 9709：开栏缩进 3 空格，闭合 ``` 同缩进
        val md = "1. 要点：\n\n" +
            "   ```cpp\n" +
            "   class Demo {\n" +
            "       int a;\n" +
            "   };\n" +
            "   ```\n" +
            "   说明文字"
        val cs = codes(md)
        assertEquals("缩进围栏必须被识别成一个代码段", 1, cs.size)
        val block = cs[0].text
        // 顶格化后 MdCodeBlock 才能解析 lang / 在闭栏处停住
        assertTrue("开栏 dedent 到顶格", block.startsWith("```cpp"))
        assertTrue("闭栏 dedent 到顶格（否则会被当正文吞进代码）",
            block.split("\n").any { it == "```" })
        assertTrue("代码内容保留相对缩进（int a 比 class 多一级）",
            block.contains("    int a;") && block.contains("class Demo {"))
        // 正文里不该再残留裸 ```
        val joined = texts(md).joinToString("\n") { it.text }
        assertFalse("回落正文里不得再出现裸 ```cpp", joined.contains("```cpp"))
    }

    @Test
    fun `未闭合缩进围栏按代码止损`() {
        val md = "1. 项：\n\n   ```cpp\n   int x;"
        val cs = codes(md)
        assertEquals(1, cs.size)
        assertTrue(cs[0].text.startsWith("```cpp"))
    }

    @Test
    fun `单行内联围栏自成一段`() {
        val md = "前\n```cpp int x;```\n后"
        val cs = codes(md)
        assertEquals(1, cs.size)
        assertEquals("```cpp int x;```", cs[0].text)
    }
}
