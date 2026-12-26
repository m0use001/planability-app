package app.ui

import io.github.m0use001.planability.desktop.core.model.JsonRepair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** P2.5 门：聊天卡解析层（JsonRepair + ChatSegments）直译守卫。 */
class ChatSegmentsTest {

    @Test
    fun `inline closed fence becomes card`() {
        val segs = ChatComp.parse("前面说明\n```qa {\"questions\":[{\"q\":\"1+1?\",\"options\":[\"2\",\"3\"]}]}```\n后面")
        assertEquals(3, segs.size)
        assertTrue(segs[0] is ChatSegment.Md)
        val card = segs[1] as ChatSegment.Card
        assertEquals("qa", card.type)
        assertEquals(1, card.json.optJSONArray("questions")!!.length())
        assertTrue(segs[2] is ChatSegment.Md)
    }

    @Test
    fun `multiline fenced card`() {
        val segs = ChatComp.parse("```plan\n{\"steps\":[\"a\",\"b\"]}\n```")
        assertEquals(1, segs.size)
        assertEquals("plan", (segs[0] as ChatSegment.Card).type)
        assertEquals(2, segs[0].asCard().json.optJSONArray("steps")!!.length())
    }

    @Test
    fun `unclosed fence does not swallow following prose`() {
        // 手机 2026-10-12 真机事故：模型漏收尾 ``` 后，正文全被吞进等宽代码框
        val segs = ChatComp.parse("```qa {\"questions\":[{\"q\":\"x\",\"options\":[\"a\",\"b\"]}]}\n**重要说明**：后面的正文")
        val last = segs.last()
        assertTrue(last is ChatSegment.Md, "JSON 之后的正文必须是文本段")
        assertTrue((last as ChatSegment.Md).text.contains("重要说明"))
    }

    @Test
    fun `dsml markup is normalized to fence`() {
        val raw = "<｜DSML｜ qa>\n{\"questions\":[{\"q\":\"x\",\"options\":[\"a\",\"b\"]}]}\n</｜DSML｜>"
        val segs = ChatComp.parse(raw)
        assertEquals(1, segs.size)
        assertEquals("qa", segs[0].asCard().type)
    }

    @Test
    fun `trace marker lines are stripped from rendering`() {
        val segs = ChatComp.parse("正文\n[qa-result] 0=1")
        assertEquals(1, segs.size)
        assertEquals("正文", (segs[0] as ChatSegment.Md).text)
    }

    @Test
    fun `raw svg fence keeps document body`() {
        val segs = ChatComp.parse("```svg\n<svg viewBox=\"0 0 10 10\"></svg>\n```")
        assertEquals(1, segs.size)
        val raw = segs[0] as ChatSegment.RawCard
        assertEquals("svg", raw.type)
        assertTrue(raw.body.contains("<svg"))
    }

    @Test
    fun `json repair covers model output pathologies`() {
        // 未转义引号：真结束符判定后随结构位
        assertEquals("好", JsonRepair.parseObject("{\"note\":\"好\"}")!!.optString("note"))
        // 尾逗号
        assertNotNull(JsonRepair.parseObject("{\"a\":1,}"))
        // 全角结构位标点 + 截断缺闭合
        val fixed = JsonRepair.parseObject("{\"a\"：1，\"b\":\"x")
        assertNotNull(fixed)
        assertEquals(1, fixed!!.optInt("a"))
        // 字符串内未转义引号（内容引号补转义，不截断）
        val quoted = JsonRepair.parseObject("{\"note\":\"给朋友看、要\"好看\"\"}")
        assertNotNull(quoted)
    }

    @Test
    fun `json fence with card shape is reclassified`() {
        // 视觉验收轮实锤：lfm2.5-vl-3b 带协议提示仍把围栏名写成 ```json，结构全对——
        // 解析层按形状归类，否则四张卡永远回落为代码块（回归门）
        val qa = ChatComp.parse("```json\n{\"questions\":[{\"q\":\"周末干什么\",\"options\":[\"A\",\"B\"]}]}\n```")
        assertEquals(1, qa.size); assertEquals("qa", (qa[0] as ChatSegment.Card).type)

        val plan = ChatComp.parse("```json\n{\"title\":\"整理房间\",\"goal\":\"干净\",\"steps\":[{\"name\":\"清理\",\"detail\":\"扔垃圾\"}]}\n```")
        assertEquals("plan", (plan[0] as ChatSegment.Card).type)

        val sched = ChatComp.parse("```json\n{\"items\":[{\"title\":\"会议\",\"start\":\"明天 09:00\",\"end\":\"10:00\",\"location\":\"办公室\"}]}\n```")
        assertEquals("schedule", (sched[0] as ChatSegment.Card).type)

        val ck = ChatComp.parse("```json\n{\"title\":\"出门检查\",\"items\":[\"带钥匙\",\"带钱包\"]}\n```")
        assertEquals("checklist", (ck[0] as ChatSegment.Card).type)

        // 无名的单行闭合围栏（``` 后无词）按既有语义回落普通代码块——形状归类只救 ```json
        val inline = ChatComp.parse("```\n{\"questions\":[{\"q\":\"q\",\"options\":[\"A\"]}]}\n```")
        assertTrue(inline[0] is ChatSegment.Md, "无名围栏保持代码块语义：${inline[0]}")

        // 真正的 json 围栏但形状不匹配（如普通代码示例）→ 保持原文回落为 Md，不误判
        val code = ChatComp.parse("```json\n{\"foo\":\"bar\"}\n```")
        assertTrue(code[0] is ChatSegment.Md, "形状不匹配必须回落文本：${code[0]}")
    }

    private fun ChatSegment.asCard(): ChatSegment.Card = this as ChatSegment.Card
}
