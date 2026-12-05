package io.synapse.core.provider.meoo

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 截断自救的纯文本层：补括号 / 定位断点 / 拼参数 / 去重叠。 */
class MeooPartialCallTest {

    @Test
    fun `只差收尾括号的调用能直接补齐`() {
        val truncated = """{"tool_calls":[{"name":"workspace_edit_file","arguments":{"path":"/a.html","old_text":"x","new_text":"y"}}"""
        val obj = assertNotNull(repairTruncatedCall(truncated))
        assertTrue(obj.has("tool_calls"))
        // 断在字符串里的不能补（会把半句话当完整内容）
        assertNull(repairTruncatedCall("""{"tool_calls":[{"name":"workspace_edit_file","arguments":{"new_text":"abc"""))
    }

    @Test
    fun `断在 new_text 里能定位断点并带回 old_text`() {
        val truncated = """我来改一下。
```json
{"tool_calls":[{"name":"workspace_edit_file","arguments":{"path":"/workspace/a.html","old_text":"<div class=\"a\">\n</div>","new_text":".a{color:red}\n.b{width:100vw"""
        val part = assertNotNull(splitPartialToolCall(truncated))
        assertEquals("workspace_edit_file", part.name)
        assertEquals("/workspace/a.html", part.path)
        assertEquals("new_text", part.field)
        assertEquals(".a{color:red}\n.b{width:100vw", part.value)
        assertEquals("<div class=\"a\">\n</div>", part.oldText)
        assertFalse(part.value.contains("\\n"), "值要已反转义")
    }

    @Test
    fun `断在 old_text 里不做续写`() {
        val truncated = """{"tool_calls":[{"name":"workspace_edit_file","arguments":{"path":"/a","old_text":"<div class=\"a\">"""
        assertNull(splitPartialToolCall(truncated))
    }

    @Test
    fun `拼出来的参数是合法 JSON`() {
        val part = PartialCall(
            name = "workspace_edit_file",
            path = "/a.html",
            field = "new_text",
            value = "",
            oldText = "<div>old</div>",
        )
        val args = buildArguments(part, ".a{color:red}\n\"quoted\"")
        val obj = JsonParser.parseString(args).asJsonObject
        assertEquals("/a.html", obj.get("path").asString)
        assertEquals("<div>old</div>", obj.get("old_text").asString)
        assertTrue(obj.get("new_text").asString.contains("\"quoted\""))
    }

    @Test
    fun `整份写文件拼成 text 参数`() {
        val part = PartialCall("workspace_write_file", "/a.html", "text", "", null)
        val obj = JsonParser.parseString(buildArguments(part, "<!DOCTYPE html>…</html>")).asJsonObject
        assertEquals("/a.html", obj.get("path").asString)
        assertEquals("<!DOCTYPE html>…</html>", obj.get("text").asString)
    }

    @Test
    fun `续写片段与已有内容的重复部分会被去掉`() {
        val existing = "…height:100vh;z-index:1}\n.panel .hd{padding:0}"
        val piece = ".panel .hd{padding:0}\n.panel .hd h1{font-size:14px}"
        assertEquals(".panel .hd{padding:0}".length, overlapSuffix(existing, piece))
        assertEquals(0, overlapSuffix(existing, ".btn{padding:4px}"))
    }

    @Test
    fun `普通文本不会被误判成截断调用`() {
        assertNull(splitPartialToolCall("我来看看这个文件，然后改一下。"))
        assertNull(repairTruncatedCall("普通回答，没有 JSON"))
    }
}
