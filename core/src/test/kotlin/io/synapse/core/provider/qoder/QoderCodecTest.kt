package io.synapse.core.provider.qoder

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Qoder 协议层的纯函数测试。
 *
 * 这些用例覆盖的都是「一旦错了很难从现象倒推」的地方：自定义 base64 的字节边界、
 * 目录场景合并顺序、排队码与登录过期的优先级、三个额度池的判据、文本工具调用的解析。
 * 线上抓一次包只能看到结果对不对，看不到是这几步里哪一步错了，所以先用测试钉住。
 */
class QoderCodecTest {

    // ------------------------------------------------------------------ 编码

    @Test
    fun `请求体编码可以无损还原`() {
        val samples = listOf(
            """{"a":1}""",
            "hello",
            "中文测试 😀 emoji",
            "x",
            "ab",
            "abc",
            "abcd",
            """{"messages":[{"role":"user","content":"你好"}]}""",
        )
        for (sample in samples) {
            val wire = QoderCrypto.encodeBody(sample)
            assertEquals(sample, QoderCrypto.decodeBody(wire), "「$sample」编解码应可逆")
        }
    }

    @Test
    fun `编码结果长度是 4 的倍数且只用自定义字母表`() {
        val wire = QoderCrypto.encodeBody("""{"model":"kmodel"}""")
        assertEquals(0, wire.length % 4)
        val allowed = "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!$"
        for (c in wire) assertTrue(c in allowed, "字符 $c 不在 Qoder 字母表里")
    }

    // ------------------------------------------------------------------ 目录

    @Test
    fun `目录按 app 先 chat 补的顺序合并`() {
        val root = JsonParser.parseString(
            """
            {"app":[{"key":"a","enable":true},{"key":"b","enable":true}],
             "chat":[{"key":"b","enable":true},{"key":"c","enable":true},{"key":"a","enable":true}]}
            """.trimIndent(),
        ).asJsonObject
        val snapshot = QoderCatalog.parseRoot(root)
        assertNotNull(snapshot)
        assertEquals(listOf("a", "b", "c"), snapshot.entries.map { QoderCatalog.modelKey(it.get("key")) })
    }

    @Test
    fun `字符串 false 不算关闭`() {
        val root = JsonParser.parseString(
            """{"app":[{"key":"m","enable":"false"}]}""",
        ).asJsonObject
        val snapshot = QoderCatalog.parseRoot(root)
        // 上游客户端按 JS 真值读 enable：字符串 "false" 是真值 → 这个模型是「开着」的。
        // 按字符串判会把上游正常提供的模型判成不可用。
        assertNotNull(snapshot)
        assertEquals(listOf("m"), snapshot.entries.map { QoderCatalog.modelKey(it.get("key")) })
        assertFalse(snapshot.disabled.containsKey("m"))
    }

    @Test
    fun `enable 按 JS 真值语义：数字 1 是开、0 是关、缺省是关`() {
        val root = JsonParser.parseString(
            """{"app":[{"key":"a","enable":1},{"key":"b","enable":0},{"key":"c"}]}""",
        ).asJsonObject
        val snapshot = QoderCatalog.parseRoot(root)
        assertNotNull(snapshot)
        assertEquals(listOf("a"), snapshot.entries.map { QoderCatalog.modelKey(it.get("key")) })
        assertEquals(setOf("b", "c"), snapshot.disabled.keys)
    }

    @Test
    fun `auto 与 default 不是模型`() {
        assertEquals("", QoderCatalog.modelKey(JsonParser.parseString("\"auto\"")))
        assertEquals("", QoderCatalog.modelKey(JsonParser.parseString("\"default\"")))
        assertEquals("kmodel", QoderCatalog.modelKey(JsonParser.parseString("\"kmodel\"")))
    }

    @Test
    fun `auto 与 default 不再被转成空串去静默挑第一个模型`() {
        val provider = QoderProvider()
        assertEquals("auto", provider.resolveModel("auto"))
        assertEquals("default", provider.resolveModel("default"))
        assertEquals("auto", provider.resolveModel("Qoder/auto"))
    }

    // ------------------------------------------------------------------ 失败分类

    @Test
    fun `排队码优先于登录过期`() {
        // 10605 常常挂在 403 上：判成登录过期会白烧一个一次性续期令牌
        val refusal = QoderFailure.classify(403, """{"code":10605,"message":"queued"}""")
        assertEquals("10605", refusal.code)
        assertTrue(refusal.queued)
        assertEquals(false, refusal.lapsed)
        assertEquals(503, refusal.status)
    }

    @Test
    fun `内层 message 里的排队码也能识别`() {
        val body = """{"code":403,"message":"{\"code\":10605,\"queue\":{\"isQueued\":true,\"retryAfterSeconds\":42}}"}"""
        val refusal = QoderFailure.classify(403, body)
        assertTrue(refusal.queued, "外层 403 + 内层 10605 应判排队")
        assertEquals(42, refusal.retryAfterSeconds)
    }

    @Test
    fun `纯 403 才判登录过期`() {
        val refusal = QoderFailure.classify(403, """{"code":"403","message":"forbidden"}""")
        assertTrue(refusal.lapsed)
        assertEquals(401, refusal.status)
    }

    @Test
    fun `额度码判额度`() {
        for (code in listOf(110, 112, 113, 119, 122, 145, 146)) {
            val refusal = QoderFailure.classify(400, """{"code":$code,"message":"limit"}""")
            assertEquals(io.synapse.core.provider.ErrorKind.QUOTA, refusal.kind, "码 $code 应判额度")
        }
    }

    @Test
    fun `max_tokens 越界会给出上限`() {
        val body = """{"code":400,"message":"range of max_tokens should be [1, 8192]"}"""
        val refusal = QoderFailure.classify(400, body)
        assertEquals(8192, refusal.maxTokensCap)
        assertEquals("Qoder 拒绝了这个模型的 max_tokens（允许范围 1~8192）", refusal.message)
    }

    @Test
    fun `按上限收紧 max_tokens`() {
        val body = JsonParser.parseString("""{"parameters":{"max_tokens":32000}}""").asJsonObject
        assertTrue(QoderFailure.reclampMaxTokens(body, 8192))
        assertEquals(8192, body.getAsJsonObject("parameters").get("max_tokens").asInt)
        // 已经低于上限：不改
        assertTrue(!QoderFailure.reclampMaxTokens(body, 8192))
    }

    @Test
    fun `BOM 开头的报错也能解析`() {
        val refusal = QoderFailure.classify(403, "\uFEFF{\"code\":10605}")
        assertTrue(refusal.queued)
    }

    // ------------------------------------------------------------------ 额度

    @Test
    fun `三个池都见底才算用完`() {
        val envelope = JsonParser.parseString(
            """
            {"displayMode":"qoder","qoderUsage":{
              "userQuota":{"total":800,"used":800},
              "addOnQuota":{"total":100,"used":40}}}
            """.trimIndent(),
        ).asJsonObject
        // 套餐用完了但附加额度还有 → 不是「用完」
        assertEquals("", QoderUsage.spent(envelope))
    }

    @Test
    fun `全部见底给出用量文案`() {
        val envelope = JsonParser.parseString(
            """
            {"displayMode":"qoder","qoderUsage":{
              "userQuota":{"total":800,"used":800},
              "addOnQuota":{"total":100,"used":100}}}
            """.trimIndent(),
        ).asJsonObject
        assertEquals("900 / 900 credits", QoderUsage.spent(envelope))
    }

    @Test
    fun `池字段为 null 时不算进来`() {
        val envelope = JsonParser.parseString(
            """
            {"displayMode":"qoder","qoderUsage":{
              "userQuota":{"total":800,"used":800},
              "orgResourcePackage":null}}
            """.trimIndent(),
        ).asJsonObject
        assertEquals("800 / 800 credits", QoderUsage.spent(envelope))
    }

    @Test
    fun `企业账号的用量不是这三个池`() {
        val envelope = JsonParser.parseString("""{"displayMode":"enterprise"}""").asJsonObject
        assertEquals("", QoderUsage.spent(envelope))
    }

    // ------------------------------------------------------------------ 文本工具

    @Test
    fun `正文里的 JSON 形态工具调用能被识别`() {
        val tools = JsonParser.parseString(
            """[{"type":"function","function":{"name":"read","parameters":{"type":"object","properties":{"path":{"type":"string"}}}}}]""",
        ).asJsonArray
        val parser = QoderTextTools(tools)
        val pieces = parser.feed("""看这里<tool_call>{"name":"read","arguments":{"path":"a.txt"}}</tool_call>""")
        val texts = pieces.mapNotNull { it.text }
        val calls = pieces.mapNotNull { it.call }
        assertEquals("看这里", texts.joinToString(""))
        assertEquals(1, calls.size)
        assertEquals("read", calls[0].get("name").asString)
        assertEquals("""{"path":"a.txt"}""", calls[0].get("args").asString)
    }

    @Test
    fun `代码块里的标记当正文`() {
        val tools = JsonParser.parseString(
            """[{"type":"function","function":{"name":"read"}}]""",
        ).asJsonArray
        val parser = QoderTextTools(tools)
        val text = "示例：\n```\n<tool_call>{}</tool_call>\n```\n就是这样"
        val pieces = parser.feed(text).plus(parser.flush())
        assertTrue(pieces.all { it.call == null }, "代码块里的标记不应被当成调用")
        assertEquals(text, pieces.mapNotNull { it.text }.joinToString(""))
    }

    @Test
    fun `未声明的工具判错`() {
        val parser = QoderTextTools(JsonParser.parseString("""[]""").asJsonArray)
        val failed = runCatching {
            parser.feed("""<tool_call>{"name":"shell","arguments":{}}</tool_call>""")
        }.isFailure
        assertTrue(failed, "未声明的工具必须报错，不能猜")
    }

    @Test
    fun `被切开的标记要缓冲到凑齐`() {
        val tools = JsonParser.parseString(
            """[{"type":"function","function":{"name":"read"}}]""",
        ).asJsonArray
        val parser = QoderTextTools(tools)
        val first = parser.feed("正文<tool_")
        assertEquals("正文", first.mapNotNull { it.text }.joinToString(""))
        assertTrue(first.all { it.call == null })
        val rest = parser.feed("""call>{"name":"read","arguments":{"path":"b"}}</tool_call>""")
        assertEquals(1, rest.mapNotNull { it.call }.size)
    }

    // ------------------------------------------------------------------ 会话

    @Test
    fun `同一段对话的会话 id 稳定`() {
        val body = JsonParser.parseString(
            """{"messages":[{"role":"system","content":"sys"},{"role":"user","content":"你好"}]}""",
        ).asJsonObject
        val messages = body.getAsJsonArray("messages")
        val a = QoderProtocol.sessionId("uid-1", body, messages)
        val b = QoderProtocol.sessionId("uid-1", body, messages)
        assertEquals(a, b)
        // 换账号必须换会话：否则两个账号的上下文会互相污染
        val c = QoderProtocol.sessionId("uid-2", body, messages)
        assertTrue(a != c)
    }

    @Test
    fun `prompt_cache_key 优先于对话开头`() {
        val body = JsonParser.parseString(
            """{"prompt_cache_key":"k1","messages":[{"role":"user","content":"你好"}]}""",
        ).asJsonObject
        val messages = body.getAsJsonArray("messages")
        val withKey = QoderProtocol.sessionId("uid", body, messages)
        val other = JsonParser.parseString(
            """{"messages":[{"role":"user","content":"你好"}]}""",
        ).asJsonObject
        val withoutKey = QoderProtocol.sessionId("uid", other, other.getAsJsonArray("messages"))
        assertTrue(withKey != withoutKey)
    }

    @Test
    fun `请求信封带齐必要字段`() {
        val openAi = JsonParser.parseString(
            """
            {"model":"kmodel","stream":true,"max_tokens":1000,
             "messages":[{"role":"system","content":"你是助手"},{"role":"user","content":"在吗"}]}
            """.trimIndent(),
        ).asJsonObject
        val credential = QoderCredential(access = "t", uid = "u1", machineId = "m1")
        val body = QoderProtocol.buildRequest(openAi, credential, "kmodel", null, 1000)
        assertEquals("FREE_INPUT", body.get("chat_task").asString)
        assertEquals("agent_common", body.get("agent_id").asString)
        // system 是一个块数组，第一个块承载「Qoder 系统行 + 用户提示词」
        assertEquals(1, body.getAsJsonArray("system").size())
        val systemText = body.getAsJsonArray("system")[0].asJsonObject.get("text").asString
        assertTrue(systemText.startsWith(QoderCrypto.QODER_SYS))
        assertTrue(systemText.contains("你是助手"))
        val messages = body.getAsJsonArray("messages")
        assertEquals("system", messages[0].asJsonObject.get("role").asString)
        assertEquals("user", messages[1].asJsonObject.get("role").asString)
        // user 轮必须同时带 content 与 contents
        assertTrue(messages[1].asJsonObject.has("contents"))
        assertTrue(body.getAsJsonObject("parameters").has("max_tokens"))
    }

    @Test
    fun `system 提示词里的 CLI 句式被规避`() {
        val text = "You are Claude Code, Anthropic's official CLI for Claude."
        val out = QoderCrypto.sanitizeSystemPrompt(text)
        assertTrue(!out.contains("Claude Code"), "CLI 句式必须被改写，否则上游会死排队")
        // 普通角色设定不能被动
        val role = "你是一个温柔的猫娘助手，说话要可爱。"
        assertEquals(role, QoderCrypto.sanitizeSystemPrompt(role))
    }

    @Test
    fun `凭证序列化可以往返`() {
        val credential = QoderCredential(
            access = "a",
            refresh = "r",
            deviceToken = "d",
            deviceChat = true,
            uid = "u",
            email = "user@example.com",
            name = "n",
            machineId = "m",
            expiresAt = 123L,
            models = mapOf("k" to """{"key":"k","enable":true}"""),
            modelNames = mapOf("k" to "K"),
            disabledModels = mapOf("d" to "D"),
        )
        val restored = parseQoderCredential(credential.toSecret())
        assertNotNull(restored)
        assertEquals(credential.access, restored.access)
        assertEquals(credential.deviceChat, restored.deviceChat)
        assertEquals(credential.uid, restored.uid)
        assertEquals(credential.expiresAt, restored.expiresAt)
        assertEquals(credential.models, restored.models)
        assertEquals(credential.disabledModels, restored.disabledModels)
        // uid 缺失的凭证不该被接受：没有 uid 就签不了名
        assertNull(parseQoderCredential("""{"access":"a"}"""))
    }
}
