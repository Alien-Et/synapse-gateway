package io.synapse.core.provider.meoo

import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.ProviderModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 秒悟凭证解析与请求体转换。
 *
 * 回归重点：
 * 1. 用户可能**手动粘 Cookie**（备用通道），也可能由 WebView 直接给整串，
 *    两种输入都必须认，且带不带 `Cookie:` 前缀、换行、空格都要容错；
 * 2. 秒悟只吃一段文本，多轮 messages 必须被正确折叠（系统指令/上一轮回答不能丢）；
 * 3. 错误分类要能区分「登录态失效」与「积分不足」——前者换号没用，后者换号有用。
 */
class MeooProviderTest {

    private val validCookie =
        "oneday_sid==eaf36040; oneday_sid.sig=sig; login_oneday_ticket=ticket; login_oneday_ticket.sig=ts"

    @Test
    fun `原始 Cookie 串能解析`() {
        val c = assertNotNull(MeooCredential.parseSecret(validCookie))
        assertTrue(c.cookie.contains("oneday_sid=="))
        assertEquals("", c.urlId)
        assertTrue(c.uid().startsWith("meoo-"))
    }

    @Test
    fun `带 Cookie 前缀与换行也能解析`() {
        val raw = "Cookie: oneday_sid=abc\nlogin_oneday_ticket=t\n"
        val c = assertNotNull(MeooCredential.parseSecret(raw))
        assertFalse(c.cookie.contains("\n"))
        assertFalse(c.cookie.startsWith("Cookie:"))
    }

    @Test
    fun `JSON 凭证能解析并带回 urlId`() {
        val secret = MeooCredential(cookie = validCookie, urlId = "zb7qrvzb1epq", userId = "3715")
            .toSecret()
        val c = assertNotNull(MeooCredential.parseSecret(secret))
        assertEquals("zb7qrvzb1epq", c.urlId)
        assertEquals("3715", c.uid())
    }

    @Test
    fun `缺少 oneday_sid 的 Cookie 被拒绝`() {
        assertNull(MeooCredential.parseSecret("cna=abc; tfstk=zzz"))
    }

    @Test
    fun `同一 Cookie 的兜底 uid 稳定`() {
        val a = assertNotNull(MeooCredential.parseSecret(validCookie)).uid()
        val b = assertNotNull(MeooCredential.parseSecret(validCookie)).uid()
        assertEquals(a, b)
    }

    @Test
    fun `单条用户消息带上运行环境说明`() {
        val body = """{"messages":[{"role":"user","content":"你好"}]}"""
        val prompt = meooPromptOf(body)
        // 秒悟的模型以为自己在网页里，每次请求都要先声明「你是被 API 调用的」
        assertTrue(prompt.startsWith("【运行环境】"), prompt)
        assertTrue(prompt.contains("没有浏览器"), prompt)
        assertTrue(prompt.endsWith("你好"), prompt)
    }

    @Test
    fun `带 tools 时渲染成文本清单`() {
        val body = """
            {"tools":[{"type":"function","function":{
              "name":"get_weather","description":"查天气",
              "parameters":{"type":"object","properties":{"city":{"type":"string"}}}}}],
             "messages":[{"role":"user","content":"北京天气"}]}
        """.trimIndent()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("【可用工具】"), prompt)
        assertTrue(prompt.contains("get_weather"), prompt)
        assertTrue(prompt.contains("查天气"), prompt)
        assertTrue(prompt.contains("参数：city"), prompt)
    }

    @Test
    fun `多轮会保留角色标注`() {
        val body = """
            {"messages":[
              {"role":"system","content":"你是助手"},
              {"role":"user","content":"1+1"},
              {"role":"assistant","content":"2"},
              {"role":"user","content":"再加一"}
            ]}
        """.trimIndent()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("【系统指令】\n你是助手"))
        assertTrue(prompt.contains("【你上一轮的回答】\n2"))
        assertTrue(prompt.contains("请针对最后一条用户消息直接作答"))
    }

    @Test
    fun `数组形态的 content 会被拼接`() {
        val body = """
            {"messages":[{"role":"user","content":[{"type":"text","text":"前半"},{"type":"text","text":"后半"}]}]}
        """.trimIndent()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.endsWith("前半后半"), prompt)
    }

    @Test
    fun `空 messages 返回空串`() {
        assertEquals("", meooPromptOf("""{"messages":[]}"""))
        assertEquals("", meooPromptOf("not-json"))
    }

    @Test
    fun `登录态失效被归为 SESSION_DEAD`() {
        val provider = MeooProvider(
            line = { MeooProvider.LINE_BTW },
            hooks = io.synapse.core.provider.ProviderHooks(),
            nowMillis = { 0L },
        )
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(401, "{}").kind)
        assertEquals(ErrorKind.SESSION_DEAD, provider.classify(200, """{"data":{"need_login":true}}""").kind)
        assertEquals(ErrorKind.QUOTA, provider.classify(402, "{}").kind)
        assertEquals(ErrorKind.SOFT_RATE, provider.classify(429, "{}").kind)
        assertEquals(ErrorKind.SERVER, provider.classify(502, "{}").kind)
    }

    @Test
    fun `SSE 帧是合法 OpenAI chunk`() {
        val frame = MeooProvider.chunkFrame("chatcmpl-1", "auto", 1L, "你好")
        assertTrue(frame.startsWith("data: "))
        assertTrue(frame.endsWith("\n\n"))
        assertTrue(frame.contains("\"object\":\"chat.completion.chunk\""))
        assertTrue(frame.contains("\"content\":\"你好\""))
        assertTrue(frame.contains("\"index\":0"))
    }

    // ---------------------------------------------------------------- 模型名解析

    private val catalog = listOf(
        ProviderModel("auto", "Auto"),
        ProviderModel("qwen3.8-flash", "Qwen3.8-Flash"),
        ProviderModel("moonshot/kimi-k3", "Kimi K3"),
        ProviderModel("bigmodel/glm-5.3", "GLM-5.3"),
        ProviderModel("MiniMax/MiniMax-M3.1-Flash", "MiniMax M3.1 Flash"),
    )

    @Test
    fun `带标签的普通模型名能对上目录`() {
        assertEquals("qwen3.8-flash", resolveMeooModel("秒悟/qwen3.8-flash", catalog))
    }

    /**
     * 回归：上游带子厂商前缀的模型（`moonshot/kimi-k3`）。
     *
     * 早先只取最后一段 `kimi-k3` 去比，永远匹配不到，静默回落到 auto ——
     * 用户选了 Kimi，回话的却是秒悟自己挑的模型，且没有任何报错。
     */
    @Test
    fun `子厂商前缀的模型不会被静默降级成 auto`() {
        assertEquals("moonshot/kimi-k3", resolveMeooModel("秒悟/moonshot/kimi-k3", catalog))
        assertEquals("bigmodel/glm-5.3", resolveMeooModel("秒悟/bigmodel/glm-5.3", catalog))
        assertEquals(
            "MiniMax/MiniMax-M3.1-Flash",
            resolveMeooModel("秒悟/MiniMax/MiniMax-M3.1-Flash", catalog),
        )
    }

    @Test
    fun `客户端只写短名时补全成上游 value`() {
        assertEquals("bigmodel/glm-5.3", resolveMeooModel("秒悟/glm-5.3", catalog))
        assertEquals("moonshot/kimi-k3", resolveMeooModel("秒悟/kimi-k3", catalog))
    }

    // ---------------------------------------------------------------- 工具调用提取

    private fun completion(content: String) =
        """{"id":"c1","object":"chat.completion","choices":[{"index":0,""" +
            """"message":{"role":"assistant","content":${com.google.gson.JsonPrimitive(content)}},""" +
            """"finish_reason":"stop"}]}"""

    @Test
    fun `正文里的 tool_calls JSON 被提成协议字段`() {
        val body = completion("""{"tool_calls":[{"name":"get_weather","arguments":{"city":"北京"}}]}""")
        val promoted = assertNotNull(promoteMeooToolCalls(body))
        val json = com.google.gson.JsonParser.parseString(promoted).asJsonObject
        val choice = json.getAsJsonArray("choices")[0].asJsonObject
        assertEquals("tool_calls", choice.get("finish_reason").asString)
        val call = choice.getAsJsonObject("message").getAsJsonArray("tool_calls")[0].asJsonObject
        assertEquals("function", call.get("type").asString)
        assertEquals("get_weather", call.getAsJsonObject("function").get("name").asString)
        assertTrue(
            call.getAsJsonObject("function").get("arguments").asString.contains("北京"),
            call.toString(),
        )
        assertTrue(choice.getAsJsonObject("message").get("content").isJsonNull)
    }

    @Test
    fun `带 markdown 围栏和重复输出的调用也能提取`() {
        val noisy = """
            好的，我来调用：
            ```json
            {"tool_calls":[{"name":"getprop","arguments":{}}]}
            ```
            {"tool_calls":[{"name":"getprop","arguments":{}}]}
        """.trimIndent()
        val promoted = assertNotNull(promoteMeooToolCalls(completion(noisy)))
        val json = com.google.gson.JsonParser.parseString(promoted).asJsonObject
        val call = json.getAsJsonArray("choices")[0].asJsonObject
            .getAsJsonObject("message").getAsJsonArray("tool_calls")[0].asJsonObject
        assertEquals("getprop", call.getAsJsonObject("function").get("name").asString)
    }

    @Test
    fun `普通回答不会被误判成工具调用`() {
        assertNull(promoteMeooToolCalls(completion("你好，我是秒悟。")))
        assertNull(promoteMeooToolCalls(completion("""{"foo":1}""")))
    }

    // ---------------------------------------------------------------- 工具调用的各种畸形输出
    // 秒悟没有 function calling，模型是「照着印象拼 JSON」，形状极不稳定。
    // 下面每条都是实测会遇到、早先会被整段漏掉（JSON 直接当正文显示）的形态。

    private fun callsOf(text: String): com.google.gson.JsonArray? =
        extractMeooToolRequest(text)?.calls

    private fun nameAndArgs(text: String): Pair<String, String> {
        val call = assertNotNull(callsOf(text))[0].asJsonObject
        val fn = call.getAsJsonObject("function")
        return fn.get("name").asString to fn.get("arguments").asString
    }

    @Test
    fun `OpenAI 形状的 function 嵌套加字符串参数也能提取`() {
        val raw = """{"tool_calls":[{"id":"x","type":"function",
            "function":{"name":"workspace_edit_file","arguments":"{\"path\":\"/a.html\",\"old_text\":\"x\"}"}}]}"""
        val (name, args) = nameAndArgs(raw)
        assertEquals("workspace_edit_file", name)
        assertTrue(args.contains("/a.html"), args)
        assertTrue(args.contains("old_text"), args)
    }

    @Test
    fun `单个调用对象和 tool 加 parameters 两种写法都能提`() {
        assertEquals("workspace_read_file", nameAndArgs("""{"name":"workspace_read_file","arguments":{"path":"/a"}}""").first)
        val (name, args) = nameAndArgs("""{"tool":"workspace_shell","parameters":{"command":"ls"}}""")
        assertEquals("workspace_shell", name)
        assertTrue(args.contains("ls"), args)
    }

    @Test
    fun `尖括号 tool_calls 标签包住的数组也能提`() {
        val raw = "<tool_calls>[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/b\"}}]</tool_calls>"
        val (name, args) = nameAndArgs(raw)
        assertEquals("workspace_read_file", name)
        assertTrue(args.contains("/b"), args)
    }

    @Test
    fun `流被截断少一个右括号也能提`() {
        val raw = """我来读一下：{"tool_calls":[{"name":"workspace_read_file","arguments":{"path":"/c.html"}}"""
        val (name, args) = nameAndArgs(raw)
        assertEquals("workspace_read_file", name)
        assertTrue(args.contains("/c.html"), args)
    }

    @Test
    fun `正文里的业务数据不会被当成工具调用`() {
        // 只有 name 没有参数键：是数据不是调用
        assertNull(callsOf("""{"name":"张三","age":3}"""))
        assertNull(callsOf("""{"path":"/a.html","size":12}"""))
    }

    @Test
    fun `多个不同的调用对象会被收进同一轮`() {
        val raw = """先改两处：
            {"name":"workspace_edit_file","arguments":{"path":"/a","old_text":"1","new_text":"2"}}
            {"name":"workspace_edit_file","arguments":{"path":"/a","old_text":"3","new_text":"4"}}
        """.trimIndent()
        val calls = assertNotNull(callsOf(raw))
        assertEquals(2, calls.size())
    }

    @Test
    fun `函数调用式文本在声明了工具名时也能提`() {
        val raw = "我来读文件：workspace_read_file({\"path\":\"/a.html\"})"
        val ex = assertNotNull(extractMeooToolRequest(raw, listOf("workspace_read_file")))
        val fn = ex.calls[0].asJsonObject.getAsJsonObject("function")
        assertEquals("workspace_read_file", fn.get("name").asString)
        assertTrue(fn.get("arguments").asString.contains("/a.html"))
        assertEquals("我来读文件：", ex.preamble)
    }

    @Test
    fun `没声明工具名时不会把普通文字当成调用`() {
        // 没有名单兜底就宁可不认：认错了会让网关乱执行工具
        assertNull(extractMeooToolRequest("我来读文件：workspace_read_file({\"path\":\"/a.html\"})"))
    }

    @Test
    fun `名字不在工具名单里的调用会被丢掉`() {
        val raw = """{"tool_calls":[{"name":"hallucinated_tool","arguments":{}}]}"""
        assertNull(extractMeooToolRequest(raw, listOf("workspace_read_file")))
    }

    @Test
    fun `kwargs 形式的调用也能提`() {
        val raw = "workspace_shell(command=\"ls -l /workspace\", timeoutMs=30)"
        val ex = assertNotNull(extractMeooToolRequest(raw, listOf("workspace_shell")))
        val args = ex.calls[0].asJsonObject.getAsJsonObject("function").get("arguments").asString
        assertTrue(args.contains("ls -l /workspace"), args)
        assertTrue(args.contains("timeoutMs"), args)
    }

    @Test
    fun `JSON 之前的人话被单独取出来当正文`() {
        val ex = assertNotNull(extractMeooToolRequest("好的，我先读文件。\n```json\n{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/a\"}}\n```"))
        assertEquals("好的，我先读文件。", ex.preamble)
        assertTrue(ex.calls.size() == 1)
    }

    // ---------------------------------------------------------------- 流式翻译

    private fun evt(json: String) = "data: $json"

    @Test
    fun `流式普通回答不会把 done 里的全文重复发一遍`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L)
        val frames = ArrayList<String>()
        frames += t.translate(evt("""{"type":"text","text":"能"}"""))
        frames += t.translate(evt("""{"type":"text","text":"用了"}"""))
        frames += t.translate(evt("""{"type":"done","answer":"能用了"}"""))
        val joined = frames.joinToString("")
        // 把所有 delta.content 拼起来，必须恰好是「能用了」——done 里的全文不能再补一遍
        val text = Regex("\"content\":\"(.*?)\"").findAll(joined)
            .map { it.groupValues[1] }.joinToString("")
        assertEquals("能用了", text)
        assertTrue(joined.contains("\"finish_reason\":\"stop\""), joined)
    }

    @Test
    fun `流式工具调用会转成 tool_calls 帧并且不泄露 JSON 正文`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L)
        val frames = ArrayList<String>()
        frames += t.translate(evt("""{"type":"text","text":"{\"tool_calls\":[{\"na"}"""))
        frames += t.translate(evt("""{"type":"text","text":"me\":\"getprop\",\"arguments\":{}}]}"}"""))
        frames += t.translate(evt("""{"type":"done","answer":"{\"tool_calls\":[{\"name\":\"getprop\",\"arguments\":{}}]}"}"""))
        val content = frames.joinToString("")
        assertTrue(content.contains("\"tool_calls\""), content)
        assertTrue(content.contains("getprop"), content)
        assertTrue(content.contains("\"finish_reason\":\"tool_calls\""), content)
        // 正文里不能再出现裸的 tool_calls 文本
        assertFalse(content.contains("\"content\":\"{\"tool_calls\""), content)
    }

    // ---------------------------------------------------------------- 上游的第二种流格式
    // 实测：同一个 btw 接口，落到火山/DeepSeek 这类模型时回的是标准 OpenAI chunk
    // （`data:{…}` 冒号后不带空格、带 reasoning_content、结尾 data:[DONE]）。
    // 旧解析器只认 `{"type":"text"}`，这种流会被整条丢掉 → 客户端报「没有返回任何内容」。

    private fun openAiChunk(content: String, reasoning: String = "", finish: String? = null): String {
        // 用 Gson 拼，别手写转义（工具调用 JSON 里全是引号，手拼极容易拼出非法 JSON）
        val delta = com.google.gson.JsonObject()
        if (content.isNotEmpty()) delta.addProperty("content", content)
        if (reasoning.isNotEmpty()) delta.addProperty("reasoning_content", reasoning)
        val choice = com.google.gson.JsonObject().apply {
            addProperty("index", 0)
            add("delta", delta)
            if (finish == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
            else addProperty("finish_reason", finish)
        }
        val obj = com.google.gson.JsonObject().apply {
            addProperty("id", "x")
            addProperty("object", "chat.completion.chunk")
            add("choices", com.google.gson.JsonArray().apply { add(choice) })
        }
        return "data:" + obj
    }

    /** 拼一片带 tool_calls 的 OpenAI chunk（实测就是这种分片：首片给 id/name，后面追加 arguments）。 */
    private fun openAiToolChunk(
        index: Int,
        name: String? = null,
        id: String? = null,
        args: String? = null,
        finish: String? = null,
    ): String {
        val fn = com.google.gson.JsonObject()
        if (name != null) fn.addProperty("name", name)
        if (args != null) fn.addProperty("arguments", args)
        val tc = com.google.gson.JsonObject().apply {
            addProperty("index", index)
            if (id != null) addProperty("id", id)
            if (name != null || args != null) add("function", fn)
        }
        val choice = com.google.gson.JsonObject().apply {
            addProperty("index", 0)
            add("delta", com.google.gson.JsonObject().apply {
                addProperty("role", "assistant")
                add("tool_calls", com.google.gson.JsonArray().apply { add(tc) })
            })
            if (finish == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
            else addProperty("finish_reason", finish)
        }
        val obj = com.google.gson.JsonObject().apply {
            addProperty("id", "x")
            addProperty("object", "chat.completion.chunk")
            add("choices", com.google.gson.JsonArray().apply { add(choice) })
        }
        return "data:" + obj
    }

    @Test
    fun `原生 tool_calls 分片会被拼成完整调用`() {
        // 真实上游流：56/66 条就是这么结束的，正文为空、只有 tool_calls 分片。
        // 不累积这些分片，客户端只会看到「没有返回任何内容」。
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_read_file"))
        val frames = ArrayList<String>()
        frames += t.translate(openAiToolChunk(0, name = "workspace_read_file", id = "call_a", args = ""))
        frames += t.translate(openAiToolChunk(0, args = "{\"path\":"))
        frames += t.translate(openAiToolChunk(0, args = "\"/workspace/a.html\"}"))
        frames += t.translate(openAiToolChunk(0, finish = "tool_calls"))
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("workspace_read_file"), joined)
        assertTrue(joined.contains("\"finish_reason\":\"tool_calls\""), joined)
        assertTrue(joined.contains("/workspace/a.html"), joined)
        assertFalse(joined.contains("没有返回任何内容"), joined)
    }

    @Test
    fun `两个 index 交错的分片不会串到一起`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("a_tool", "b_tool"))
        val frames = ArrayList<String>()
        frames += t.translate(openAiToolChunk(0, name = "a_tool", id = "c0", args = "{\"x\":"))
        frames += t.translate(openAiToolChunk(1, name = "b_tool", id = "c1", args = "{\"y\":"))
        frames += t.translate(openAiToolChunk(0, args = "1}"))
        frames += t.translate(openAiToolChunk(1, args = "2}"))
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("a_tool"), joined)
        assertTrue(joined.contains("b_tool"), joined)
        assertTrue(joined.contains("""{\"x\":1}"""), joined)
        assertTrue(joined.contains("""{\"y\":2}"""), joined)
    }

    @Test
    fun `原生调用前面的说明文字照样保留`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_read_file"))
        val frames = ArrayList<String>()
        frames += t.translate(openAiChunk("我先读一下文件。"))
        frames += t.translate(openAiToolChunk(0, name = "workspace_read_file", id = "c0", args = "{}"))
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("我先读一下文件。"), joined)
        assertTrue(joined.contains("workspace_read_file"), joined)
    }

    @Test
    fun `没有 DONE 只有 finish_reason 也能收尾出调用`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_read_file"))
        t.translate(openAiToolChunk(0, name = "workspace_read_file", id = "c0", args = "{\"path\":\"/x\"}"))
        t.translate(openAiToolChunk(0, finish = "tool_calls"))
        val joined = t.finish().joinToString("")
        assertTrue(joined.contains("workspace_read_file"), joined)
    }

    @Test
    fun `没声明工具时正文里冒出完整调用也能转成 tool_calls`() {
        // 实测：某些轮次请求里没有 tools，模型仍然按历史习惯写 ```json {"tool_calls":…}
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L)
        val frames = ArrayList<String>()
        frames += t.translate("data:" + com.google.gson.JsonObject().apply {
            addProperty("type", "text"); addProperty("text", "我来读文件。\n")
        })
        frames += t.translate("data:" + com.google.gson.JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", "```json\n{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/a\"}}]}\n```")
        })
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("workspace_read_file"), joined)
        assertTrue(joined.contains("\"finish_reason\":\"tool_calls\""), joined)
        assertFalse(joined.contains("```json"), "围栏不该当正文发出去：$joined")
    }

    @Test
    fun `被截断的工具调用不会当正文发出去`() {
        // 实测：模型把整段 <style> 塞进 old_text，写到 9KB 断在字符串中间
        val truncated = """我先改全屏布局：
{"tool_calls":[{"name":"workspace_edit_file","arguments":{"path":"/workspace/a.html","old_text":"<style>\n*{box-sizing:border-box}\nhtml,body{margin:0}\n.tree{position:fixed;width:100vw;height:100vh;z-index"""
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_edit_file"))
        t.translate("data:" + com.google.gson.JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", truncated)
        })
        val joined = t.finish().joinToString("")
        assertTrue(joined.contains("工具调用被截断"), joined)
        assertFalse(joined.contains("box-sizing"), "半截 JSON 不该进正文：$joined")
    }

    @Test
    fun `done 里才到达的截断调用也不会当正文发出去`() {
        // 实测链路：type=text 的增量被缓冲，最后 done.answer 带着完整内容回来；
        // 这一支曾漏了截断判定，把 9KB 半截 JSON 直接当正文 finish 掉。
        val truncated = "{\"tool_calls\":[{\"name\":\"workspace_edit_file\",\"arguments\":{\"path\":\"/a.html\",\"old_text\":\"<style>\\n.a{color:red}\\n.b{width:100vw;height:100vh;z-index"
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_edit_file"))
        val frames = ArrayList<String>()
        frames += t.translate("data:" + com.google.gson.JsonObject().apply {
            addProperty("type", "done")
            addProperty("answer", truncated)
        })
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("工具调用被截断"), joined)
        assertFalse(joined.contains("z-index"), "半截 JSON 不该进正文：$joined")
    }

    @Test
    fun `续写完成度判定宁可保守`() {
        assertFalse(looksCompleteContent("text", "<!DOCTYPE html><html><body>"))
        assertTrue(looksCompleteContent("text", "<!DOCTYPE html><html><body></body></html>"))
        assertFalse(looksCompleteContent("new_text", ".a{color:red"))
        assertTrue(looksCompleteContent("new_text", ".a{color:red}"))
        assertFalse(looksCompleteContent("text", ""))
    }

    @Test
    fun `工具清单超过上限时折叠成长名单`() {
        // 实测 RikkaHub 会一次发 455 个工具（350KB+ JSON），全渲染会把 prompt 顶到 290KB+
        val tools = com.google.gson.JsonArray()
        for (i in 0 until 60) {
            tools.add(com.google.gson.JsonObject().apply {
                addProperty("type", "function")
                add("function", com.google.gson.JsonObject().apply {
                    addProperty("name", if (i < 10) "workspace_edit_file_$i" else "unrelated_tool_$i")
                    addProperty("description", "描述 $i，" + "很长的描述".repeat(20))
                })
            })
        }
        val body = com.google.gson.JsonObject().apply {
            add("tools", tools)
            add("messages", com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply {
                    addProperty("role", "user"); addProperty("content", "改文件")
                })
            })
        }.toString()
        val prompt = meooPromptOf(body)
        val toolLines = prompt.lines().count { it.startsWith("- ") }
        assertTrue(toolLines <= 42, "完整渲染的工具行数 $toolLines 应封顶")
        assertTrue(prompt.contains("另有"), prompt.take(400))
        assertTrue(prompt.contains("workspace_edit_file_0"), "核心工具必须完整渲染")
        assertTrue(prompt.length < 20_000, "prompt 长度 ${prompt.length}")
    }


    @Test
    fun `重复读同一文件时封禁 read 工具`() {
        val msgs = com.google.gson.JsonArray()
        msgs.add(com.google.gson.JsonObject().apply { addProperty("role", "user"); addProperty("content", "开始") })
        repeat(3) {
            msgs.add(com.google.gson.JsonObject().apply { addProperty("role", "assistant"); addProperty("content", "我来读文件。") })
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "tool")
                addProperty("content", """{"path":"/workspace/a.html","text":"x"}""")
            })
        }
        val body = com.google.gson.JsonObject().apply { add("messages", msgs) }.toString()
        assertTrue(looksLikeReadLoop(body))
        val clean = """{"messages":[{"role":"user","content":"hi"},{"role":"tool","content":"ok"}]}"""
        assertFalse(looksLikeReadLoop(clean))
        assertFalse(isMeooReadTool("workspace_edit_file"))
        assertTrue(isMeooReadTool("workspace_read_file"))
    }
    @Test
    fun `重复的短助手消息被折叠掉`() {
        // 真实死循环历史：12 次一模一样的「我来读取文件的最新内容…」+ 23KB tool 结果
        val tools = com.google.gson.JsonArray()
        val msgs = com.google.gson.JsonArray()
        msgs.add(com.google.gson.JsonObject().apply { addProperty("role", "user"); addProperty("content", "开始") })
        repeat(12) {
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", "我来读取文件的最新内容，确认当前的 DOM 结构和脚本逻辑，以便添加拖动功能并完善全屏布局。")
            })
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "tool")
                addProperty("content", """{"path":"/workspace/a.html","text":"""" + "X".repeat(2000) + "\"}")
            })
        }
        val prompt = meooPromptOf(com.google.gson.JsonObject().apply {
            add("messages", msgs); add("tools", tools)
        }.toString())
        // 死循环历史直接砍掉：原文一次都不留
        val repeats = Regex("我来读取文件的最新内容").findAll(prompt).count()
        assertEquals(0, repeats, "死循环历史应被整体砍掉，实际留了 $repeats 次")
    }

    @Test
    fun `历史里的长回答保头去尾`() {
        val long = "头" + "正".repeat(9_000) + "尾"
        val body = com.google.gson.JsonObject().apply {
            add("messages", com.google.gson.JsonArray().apply {
                add(com.google.gson.JsonObject().apply { addProperty("role", "user"); addProperty("content", "继续") })
                add(com.google.gson.JsonObject().apply { addProperty("role", "assistant"); addProperty("content", long) })
                add(com.google.gson.JsonObject().apply { addProperty("role", "user"); addProperty("content", "再继续") })
            })
        }.toString()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("中段省略"), prompt.takeLast(300))
        assertFalse(prompt.contains("正".repeat(2_000)), "中段不该整段带进去")
        assertTrue(prompt.length < 4_000, "prompt 长度 ${prompt.length}")
    }

    @Test
    fun `截断会置位 truncated 供内部重试判断`() {
        val truncated = """{"tool_calls":[{"name":"workspace_edit_file","arguments":{"path":"/a.html","old_text":"<style>"""
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_edit_file"))
        assertFalse(t.truncated)
        t.translate("data:" + com.google.gson.JsonObject().apply {
            addProperty("type", "done")
            addProperty("answer", truncated)
        })
        assertTrue(t.truncated, "截断必须让外层知道，才能自动重试")
    }

    @Test
    fun `完整的工具调用不会被误判成截断`() {
        val ok = """{"tool_calls":[{"name":"workspace_read_file","arguments":{"path":"/a"}}]}"""
        assertFalse(looksLikeTruncatedToolCall(ok))
        assertTrue(looksLikeTruncatedToolCall(ok.dropLast(3)))
        assertFalse(looksLikeTruncatedToolCall("普通回答，没有调用"))
    }

    @Test
    fun `半截历史调用判定`() {
        assertFalse(looksLikeStaleToolDump("普通的长回答" + "字".repeat(3000)))
        assertTrue(looksLikeStaleToolDump("```json\n{\"tool_calls\":[{\"name\":\"workspace_write_file\",\"arguments\":{\"text\":\"" + "x".repeat(3000)))
        // 短消息不动，避免误删正常的短回答
        assertFalse(looksLikeStaleToolDump("{\"tool_calls\":[]}"))
    }

    @Test
    fun `历史里被截断的重写回答会被降级成占位`() {
        val bad = "我来重写整个文件。\n\n```json\n{\"tool_calls\":[{\"name\":\"workspace_write_file\"," +
            "\"arguments\":{\"path\":\"/a.html\",\"text\":\"" + "A".repeat(3000)
        val root = com.google.gson.JsonObject()
        val arr = com.google.gson.JsonArray()
        arr.add(com.google.gson.JsonObject().apply {
            addProperty("role", "user"); addProperty("content", "整份重写")
        })
        arr.add(com.google.gson.JsonObject().apply {
            addProperty("role", "assistant"); addProperty("content", bad)
        })
        arr.add(com.google.gson.JsonObject().apply {
            addProperty("role", "user"); addProperty("content", "重试")
        })
        root.add("messages", arr)
        val prompt = meooPromptOf(root.toString())
        assertTrue(prompt.contains("已作废"), prompt.take(400))
        assertFalse(prompt.contains("A".repeat(200)), "半截内容不该原样带进 prompt")
    }

    @Test
    fun `提示词要求小步改避免参数超长被截断`() {
        val body = """{"tools":[{"type":"function","function":{"name":"workspace_edit_file","parameters":{"type":"object","properties":{"path":{"type":"string"}}}}}],"messages":[{"role":"user","content":"改"}]}"""
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("5~20 行"), prompt)
        assertTrue(prompt.contains("拆成多次调用"), prompt)
    }

    @Test
    fun `openai 兼容流也能正常出正文`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L)
        val frames = ArrayList<String>()
        frames += t.translate(openAiChunk("", reasoning = "想一想"))
        frames += t.translate(openAiChunk("链路"))
        frames += t.translate(openAiChunk("通"))
        frames += t.translate(openAiChunk("", finish = "stop"))
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("链路"), joined)
        assertTrue(joined.contains("通"), joined)
        assertTrue(joined.contains("\"reasoning_content\":\"想一想\""), joined)
        assertTrue(joined.contains("\"finish_reason\":\"stop\""), joined)
        assertFalse(joined.contains("没有返回任何内容"), joined)
    }

    @Test
    fun `openai 兼容流里的工具调用文本也会被分流`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true, toolNames = listOf("workspace_read_file"))
        val frames = ArrayList<String>()
        frames += t.translate(openAiChunk("我先读文件。"))
        frames += t.translate(
            openAiChunk("{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/a.html\"}}]}"),
        )
        frames += t.translate("data:[DONE]")
        frames += t.finish()
        val joined = frames.joinToString("")
        assertTrue(joined.contains("workspace_read_file"), joined)
        assertTrue(joined.contains("\"finish_reason\":\"tool_calls\""), joined)
        assertTrue(joined.contains("我先读文件。"), joined)
    }

    @Test
    fun `带工具时先说一句再吐 tool_calls 也能转成标准工具调用`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true)
        val frames = ArrayList<String>()
        frames += t.translate(evt("""{"type":"text","text":"我来帮你脱敏文件。首先读取文件内容。"}"""))
        frames += t.translate(
            evt(
                """{"type":"text","text":"\n{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/workspace/a.html\"}}]}"}""",
            ),
        )
        frames += t.translate(
            evt(
                """{"type":"done","answer":"我来帮你脱敏文件。首先读取文件内容。\n{\"tool_calls\":[{\"name\":\"workspace_read_file\",\"arguments\":{\"path\":\"/workspace/a.html\"}}]}"}""",
            ),
        )
        val joined = frames.joinToString("")
        assertTrue(joined.contains("workspace_read_file"), joined)
        assertTrue(joined.contains("\"finish_reason\":\"tool_calls\""), joined)
        // 工具调用 JSON 之前那句人话要保留成正文，且只能有这一句
        // （role 帧里的空 content 不算正文）
        val deltas = Regex("\"content\":\"(.*?)\"").findAll(joined)
            .map { it.groupValues[1] }.filter { it.isNotEmpty() }.toList()
        assertEquals(listOf("我来帮你脱敏文件。首先读取文件内容。"), deltas)
    }

    @Test
    fun `带工具但模型只是普通回答时整段正文照常发出`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true)
        val frames = ArrayList<String>()
        frames += t.translate(evt("""{"type":"text","text":"你好"}"""))
        frames += t.translate(evt("""{"type":"done","answer":"你好，我是秒悟。"}"""))
        val joined = frames.joinToString("")
        assertFalse(joined.contains("tool_calls"), joined)
        assertTrue(joined.contains("\"finish_reason\":\"stop\""), joined)
        assertTrue(joined.contains("你好，我是秒悟。"), joined)
    }

    @Test
    fun `assistant 只带 tool_calls 的那一轮不会被丢掉`() {
        // 实测症状：只调了 workspace_read_file，模型下一轮却说「已保存」——
        // 因为这条 content 为 null 的 assistant 消息被整条跳过，模型不知道自己刚调过工具。
        val body = """
            {"messages":[
              {"role":"user","content":"帮我脱敏 a.html"},
              {"role":"assistant","content":null,"tool_calls":[
                {"id":"call_1","type":"function","function":{"name":"workspace_read_file","arguments":"{\"path\":\"/workspace/a.html\"}"}}
              ]},
              {"role":"tool","content":"<html>...</html>"},
              {"role":"user","content":"继续"}
            ]}
        """.trimIndent()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("调用工具 workspace_read_file"), prompt)
        assertTrue(prompt.contains("/workspace/a.html"), prompt)
        assertTrue(prompt.contains("【资料 #1】\n<html>...</html>"), prompt)
        assertTrue(prompt.contains("结果收在上方【资料 #1】"), prompt)
    }

    @Test
    fun `工具返回在提示词里标明是系统注入并要求禁止复述`() {
        val body = """{"messages":[{"role":"user","content":"改文件"},{"role":"tool","content":"{\"path\":\"/a\"}"}]}"""
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("系统注入"), prompt)
        assertTrue(prompt.contains("禁止复述"), prompt)
        assertTrue(prompt.contains("禁止输出「工具结果」"), prompt)
        assertTrue(prompt.contains("【资料 #1】"), prompt)
    }

    @Test
    fun `手里有整份文件时工具清单只留 edit`() {
        val html = "A".repeat(12_000)
        val tools = com.google.gson.JsonArray()
        listOf("workspace_read_file", "workspace_write_file", "workspace_edit_file").forEach { n ->
            tools.add(com.google.gson.JsonObject().apply {
                addProperty("type", "function")
                add("function", com.google.gson.JsonObject().apply {
                    addProperty("name", n)
                    add("parameters", com.google.gson.JsonObject().apply {
                        add("properties", com.google.gson.JsonObject().apply {
                            add("path", com.google.gson.JsonObject().apply { addProperty("type", "string") })
                        })
                    })
                })
            })
        }
        val msgs = com.google.gson.JsonArray()
        msgs.add(com.google.gson.JsonObject().apply { addProperty("role", "user"); addProperty("content", "改页面") })
        repeat(2) {
            msgs.add(com.google.gson.JsonObject().apply { addProperty("role", "assistant"); addProperty("content", "我来读取文件。") })
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "tool")
                addProperty("content", """{"path":"/workspace/a.html","text":"$html"}""")
            })
        }
        val body = com.google.gson.JsonObject().apply {
            add("tools", tools)
            add("messages", msgs)
        }.toString()
        val prompt = meooPromptOf(body)
        assertFalse(prompt.contains("- workspace_read_file"), "读过两次就不该再给 read：${prompt.take(600)}")
        assertFalse(prompt.contains("- workspace_write_file"), "整份文件在手就别给 write")
        assertTrue(prompt.contains("- workspace_edit_file"), prompt.take(600))
        assertTrue(prompt.contains("本轮只能用 workspace_edit_file"), prompt.takeLast(300))
    }

    @Test
    fun `同一个文件重复读取两次只保留最新一份且不会再被预算挤掉`() {
        // 用户连续重试时历史里会堆十几条 23KB 的同文件结果；旧逻辑顺序吃预算，
        // 最新那条被标成「已省略」，模型永远看不到最新内容 → 反复读，死循环。
        val html = """{"path":"/workspace/a.html","text":"""" + "A".repeat(22_000) + """</html>"}"""
        val msgs = com.google.gson.JsonArray()
        msgs.add(com.google.gson.JsonObject().apply {
            addProperty("role", "user"); addProperty("content", "改页面")
        })
        repeat(2) {
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "assistant"); addProperty("content", "我来读取文件的最新内容。")
            })
            msgs.add(com.google.gson.JsonObject().apply {
                addProperty("role", "tool"); addProperty("content", html)
            })
        }
        val prompt = meooPromptOf(com.google.gson.JsonObject().apply { add("messages", msgs) }.toString())
        assertEquals(1, Regex("</html>").findAll(prompt).count(), "只该保留最新一份完整内容")
        assertTrue(prompt.contains("旧结果已省略"), prompt.take(300))
        assertTrue(prompt.contains("不要再读取同一个文件"), prompt.takeLast(400))
        assertTrue(prompt.length < 40_000, "prompt 长度 ${prompt.length}")
    }

    @Test
    fun `超大的工具结果会被截断并标注`() {
        val big = "A".repeat(40_000)
        val body = """{"messages":[{"role":"user","content":"读文件"},{"role":"tool","content":"$big"}]}"""
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("【资料 #1】"), prompt)
        assertTrue(prompt.contains("已截断"), prompt)
        // 截断到预算内：不该把 4 万字整段带进去（单份上限 30k）
        assertTrue(prompt.length < 40_000, "prompt 长度 ${prompt.length}")
    }

    @Test
    fun `23KB 的文件能整份进参考资料不被腰斩`() {
        // 23KB 的页面只给前 12KB 时，模型看不到后半段，会反复「再读一次文件」
        val body = "A".repeat(23_112)
        val prompt = meooPromptOf("""{"messages":[{"role":"user","content":"改页面"},{"role":"tool","content":"$body"}]}""")
        assertFalse(prompt.contains("已截断"), "23KB 不该再被截断")
        assertTrue(prompt.contains(body))
    }

    @Test
    fun `工具结果不再夹在对话流里`() {
        val body = """{"messages":[{"role":"user","content":"读文件"},{"role":"tool","content":"<html>body</html>"},{"role":"user","content":"继续"}]}"""
        val prompt = meooPromptOf(body)
        val refIndex = prompt.indexOf("【资料 #1】")
        val chatIndex = prompt.lastIndexOf("继续") // 前面的 preamble 里也有“继续动手”，取最后一次
        assertTrue(refIndex in 0 until chatIndex, "参考资料应该在对话之前：$prompt")
        assertFalse(prompt.contains("【系统注入｜工具返回"), "旧的夹心标签不该再出现")
    }

    @Test
    fun `模型复述工具返回时那一段会被丢掉`() {
        // 实测症状：第二轮不调工具，而是把工具返回原样贴进正文（几屏 HTML）
        val raw = """
            我来检查一下修复后的文件。
            工具结果：{"path":"/workspace/a.html","text":"<!DOCTYPE html>……"}
            还需要继续补全底部区域。
        """.trimIndent()
        val routed = routeMeooContent(raw, listOf("workspace_read_file"))
        assertFalse(routed.text.contains("工具结果"), routed.text)
        assertFalse(routed.text.contains("DOCTYPE"), routed.text)
        assertTrue(routed.text.contains("我来检查一下修复后的文件。"), routed.text)
        assertTrue(routed.text.contains("还需要继续补全底部区域。"), routed.text)
    }

    @Test
    fun `短的工具结果说明不会被误删`() {
        val raw = "工具结果：写入成功（32 行）"
        assertEquals(raw, routeMeooContent(raw, emptyList()).text)
    }

    @Test
    fun `提示词禁止没调工具就声称已完成`() {
        val body = """{"tools":[{"type":"function","function":{"name":"workspace_write_file","parameters":{"type":"object","properties":{"path":{"type":"string"}}}}}],"messages":[{"role":"user","content":"改文件"}]}"""
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("严禁声称"), prompt)
        assertTrue(prompt.contains("必须真的调用写入类工具"), prompt)
    }

    @Test
    fun `最后一条是工具结果时提示继续调用工具而不是直接作答`() {
        val body = """
            {"messages":[
              {"role":"user","content":"改文件"},
              {"role":"assistant","content":null,"tool_calls":[
                {"id":"c1","type":"function","function":{"name":"workspace_read_file","arguments":"{}"}}]},
              {"role":"tool","content":"<html/>"}
            ]}
        """.trimIndent()
        val prompt = meooPromptOf(body)
        assertTrue(prompt.contains("直接调用工具"), prompt)
        assertFalse(prompt.contains("请针对最后一条用户消息直接作答"), prompt)
    }

    @Test
    fun `200 的 JSON 错误体能读出原因并被认成项目失效`() {
        // 实测原文：HTTP 200 + application/json，74 字节，根本不是 SSE
        val body = """{"success":false,"error":{"code":"FORBIDDEN","message":"应用不存在"}}"""
        assertEquals("应用不存在", meooJsonError(body))
        assertTrue(looksLikeStaleProject(meooJsonError(body).orEmpty()))
        // 正常 JSON 不能被当成错误
        assertNull(meooJsonError("""{"success":true,"data":{}}"""))
    }

    @Test
    fun `空流收尾会给出错误帧而不是静默 DONE`() {
        val t = MeooProvider.BtwTranslator("c1", "auto", 1L, hasTools = true)
        val frames = t.translate(evt("""{"type":"done","answer":""}"""))
        val tail = t.finish()
        val joined = (frames + tail).joinToString("")
        assertTrue(joined.contains("空回复"), joined)
        assertTrue(joined.contains("\"error\""), joined)
    }

    @Test
    fun `auto 与不认识的模型名走默认`() {
        assertEquals("auto", resolveMeooModel("秒悟/auto", catalog))
        assertEquals("auto", resolveMeooModel("秒悟/完全不存在的模型", catalog))
        assertEquals("auto", resolveMeooModel("", catalog))
    }
}
