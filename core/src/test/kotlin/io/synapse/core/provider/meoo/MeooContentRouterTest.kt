package io.synapse.core.provider.meoo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 分流器：模型只管输出内容，认调用、拆正文都归网关。
 *
 * 这些用例盯着「文字归文字、工具归工具」这条线：
 * 调用必须一个不漏地被挖出来，正文必须一个不少地留下来（包括 JSON **后面**的说明）。
 */
class MeooContentRouterTest {

    private val tools = listOf("workspace_read_file", "workspace_edit_file", "workspace_shell")

    @Test
    fun `JSON 前后的文字都保留并按顺序拼回正文`() {
        val raw = """
            我先读一下文件。
            {"tool_calls":[{"name":"workspace_read_file","arguments":{"path":"/a.html"}}]}
            读完再改，别急。
        """.trimIndent()
        val routed = routeMeooContent(raw, tools)
        assertEquals(1, routed.calls.size)
        assertEquals("workspace_read_file", routed.calls[0].name)
        assertEquals("我先读一下文件。\n\n读完再改，别急。", routed.text)
    }

    @Test
    fun `纯调用不会留下空正文`() {
        val raw = "```json\n{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/a\"}}]}\n```"
        val routed = routeMeooContent(raw, tools)
        assertEquals(1, routed.calls.size)
        assertEquals("", routed.text)
    }

    @Test
    fun `没有调用时原文一个字都不能动`() {
        val raw = "## 说明\n\n- 第一条\n\n```kotlin\nval a = 1\n```\n"
        val routed = routeMeooContent(raw, tools)
        assertFalse(routed.hasCalls)
        assertEquals(raw, routed.text)
    }

    @Test
    fun `同一段文字里混着 JSON 调用和文本式调用时两个都要提出来`() {
        val raw = """
            第一步：{"name":"workspace_read_file","arguments":{"path":"/a"}}
            第二步：workspace_edit_file({"path":"/a","old_text":"x","new_text":"y"})
            完事。
        """.trimIndent()
        val routed = routeMeooContent(raw, tools)
        assertEquals(listOf("workspace_read_file", "workspace_edit_file"), routed.calls.map { it.name })
        assertEquals("第一步：\n第二步：\n完事。", routed.text)
    }

    @Test
    fun `重复吐两遍的同一个调用只执行一次`() {
        val once = """{"tool_calls":[{"name":"workspace_read_file","arguments":{"path":"/a"}}]}"""
        val routed = routeMeooContent("$once\n$once", tools)
        assertEquals(1, routed.calls.size)
    }

    @Test
    fun `名字不在白名单里的调用不认，但原文保留在正文里`() {
        val raw = "示例：{\"name\":\"ghost_tool\",\"arguments\":{}} 结束"
        val routed = routeMeooContent(raw, tools)
        assertFalse(routed.hasCalls)
        assertTrue(routed.text.contains("ghost_tool"))
    }

    @Test
    fun `截断的 JSON 也能分流出来`() {
        val raw = "读文件：{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/c\"}}"
        val routed = routeMeooContent(raw, tools)
        assertEquals(1, routed.calls.size)
        assertEquals("读文件：", routed.text)
    }

    @Test
    fun `畸形 function 字段不会崩，正常 openai 形状能归一`() {
        assertFalse(routeMeooContent("{\"tool_calls\":[{\"type\":\"function\",\"function\":\"x\"}]}", tools).hasCalls)

        val good =
            """{"tool_calls":[{"type":"function","function":{"name":"workspace_shell","arguments":"{\"command\":\"ls\"}"}}]}"""
        val routed = routeMeooContent(good, tools)
        assertEquals(1, routed.calls.size)
        assertEquals("workspace_shell", routed.calls[0].name)
        assertTrue(routed.calls[0].arguments.contains("ls"))
    }

    @Test
    fun `JSON 后面跟围栏时修复不被围栏挡住`() {
        // 模型输出 ...```json\n{...}\n```，漏了最后一个 `}`，修复时不能把 ``` 一起拼进去
        val text = "我来改文件。\n\n```json\n{\"tool_calls\":[{\"name\":\"workspace_edit_file\"," +
            "\"arguments\":{\"path\":\"/a\",\"old_text\":\"x\",\"new_text\":\"y\"}}]\n```"
        val routed = routeMeooContent(text, listOf("workspace_edit_file"))
        assertTrue(routed.hasCalls, "应该能提取调用")
        assertEquals("workspace_edit_file", routed.calls[0].name)
        assertFalse(routed.text.contains("tool_calls"), routed.text)
    }

    @Test
    fun `工具清单为空时退化成宽松识别`() {
        // 非流式聚合拿不到 tools 清单，这时不能一刀切拒绝
        val raw = """{"tool_calls":[{"name":"anything","arguments":{}}]}"""
        val routed = routeMeooContent(raw)
        assertEquals(1, routed.calls.size)
    }
}
