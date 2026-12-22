package io.synapse.core.provider.copilot

import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Copilot `reasoning_opaque` 跨轮绑定缓存。
 *
 * 规则：响应里出现 seal 时绑定到该 choice 的所有 tool_call id；下一轮请求的
 * assistant(tool_calls) 消息缺 `reasoning_opaque` 时按 tool_call id 回填，
 * 同一条消息的所有 tool_call 必须指向同一个 seal 才填。
 */
class CopilotOpaqueTest {

    private val scope = "copilot|u1"

    private fun completion(seal: String, vararg callIds: String): String {
        val calls = callIds.joinToString(",") { id ->
            """{"id":"$id","type":"function","function":{"name":"f","arguments":"{}"}}"""
        }
        return """{"choices":[{"message":{"role":"assistant","reasoning_opaque":"$seal","tool_calls":[$calls]}}]}"""
    }

    private fun request(model: String, vararg calls: String, existing: String = ""): String {
        val toolCalls = calls.joinToString(",") { id ->
            """{"id":"$id","type":"function","function":{"name":"f","arguments":"{}"}}"""
        }
        val opaque = if (existing.isEmpty()) "" else ""","reasoning_opaque":"$existing""""
        return """{"model":"$model","messages":[{"role":"user","content":"hi"},""" +
            """{"role":"assistant","content":null,"tool_calls":[$toolCalls]$opaque},""" +
            """{"role":"tool","tool_call_id":"${calls.firstOrNull().orEmpty()}","content":"ok"}]}"""
    }

    @Test
    fun `非流式响应提取 seal 并在下一轮回填`() {
        val store = CopilotOpaqueStore()
        store.observeCompletion(
            scope,
            "gemini-4-pro",
            JsonParser.parseString(completion("SEAL-1", "call_a", "call_b")).asJsonObject,
        )
        val payload = request("gemini-4-pro", "call_a", "call_b")
        val out = store.withOpaque(scope, "gemini-4-pro", payload)
        assertTrue(out.contains(""""reasoning_opaque":"SEAL-1""""), "应回填 seal：$out")
        val messages = JsonParser.parseString(out).asJsonObject.getAsJsonArray("messages")
        val assistant = messages.get(1).asJsonObject
        assertEquals("SEAL-1", assistant.get("reasoning_opaque").asString)
        assertEquals("call_a", assistant.getAsJsonArray("tool_calls").get(0).asJsonObject.get("id").asString)
    }

    @Test
    fun `Gemini 4 各档位共享同一 seal 作用域`() {
        val store = CopilotOpaqueStore()
        store.observeCompletion(
            scope,
            "gemini-4-pro",
            JsonParser.parseString(completion("SEAL-2", "call_a")).asJsonObject,
        )
        val out = store.withOpaque(scope, "gemini-4", request("gemini-4", "call_a"))
        assertTrue(out.contains(""""reasoning_opaque":"SEAL-2""""))
        // 别的模型不能串用
        val other = store.withOpaque(scope, "gpt-5.1", request("gpt-5.1", "call_a"))
        assertFalse(other.contains("SEAL-2"))
    }

    @Test
    fun `已有 reasoning_opaque 不覆盖`() {
        val store = CopilotOpaqueStore()
        store.observeCompletion(
            scope,
            "gemini-4",
            JsonParser.parseString(completion("SEAL-3", "call_a")).asJsonObject,
        )
        val payload = request("gemini-4", "call_a", existing = "KEEP")
        assertEquals(payload, store.withOpaque(scope, "gemini-4", payload))
    }

    @Test
    fun `同一消息里所有 tool_call 必须指向同一个 seal 才回填`() {
        val store = CopilotOpaqueStore()
        store.observeCompletion(
            scope,
            "gemini-4",
            JsonParser.parseString(completion("SEAL-4", "call_a")).asJsonObject,
        )
        // call_b 没有 seal → 不填
        val partial = request("gemini-4", "call_a", "call_b")
        assertFalse(store.withOpaque(scope, "gemini-4", partial).contains("SEAL-4"))
        // 两个 seal 冲突 → 不填
        store.put(scope, "gemini-4", "call_b", "OTHER")
        assertFalse(store.withOpaque(scope, "gemini-4", partial).contains("reasoning_opaque"))
    }

    @Test
    fun `账号范围隔离`() {
        val store = CopilotOpaqueStore()
        store.observeCompletion(
            "copilot|u1",
            "gemini-4",
            JsonParser.parseString(completion("SEAL-5", "call_a")).asJsonObject,
        )
        val payload = request("gemini-4", "call_a")
        assertFalse(store.withOpaque("copilot|u2", "gemini-4", payload).contains("SEAL-5"))
        assertNull(store.get("copilot|u2", "gemini-4", "call_a"))
    }

    @Test
    fun `无改动时原样返回输入字符串`() {
        val store = CopilotOpaqueStore()
        val payload = """{"model":"gpt-5","messages":[{"role":"user","content":"hi"}]}"""
        assertEquals(payload, store.withOpaque(scope, "gpt-5", payload))
        assertEquals("not json", store.withOpaque(scope, "gpt-5", "not json"))
    }

    @Test
    fun `SSE 流里提取 seal 且字节原样返回`() {
        val store = CopilotOpaqueStore()
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_9\"}]}}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_opaque\":\"SEAL-9\"}}]}\n\n" +
            "data: [DONE]\n\n"
        val bytes = sse.toByteArray(StandardCharsets.UTF_8)
        val out = store.tapSseStream(ByteArrayInputStream(bytes), scope, "gemini-4").readBytes()
        assertTrue(out.contentEquals(bytes), "包装流必须原样透传字节")
        assertEquals("SEAL-9", store.get(scope, "gemini-4", "call_9"))
    }

    @Test
    fun `SSE 里 seal 先到 id 后到也能绑定`() {
        val store = CopilotOpaqueStore()
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_opaque\":\"SEAL-10\"}}]}\n\n" +
            "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_10\"}]}}]}\n\n"
        val bytes = sse.toByteArray(StandardCharsets.UTF_8)
        store.tapSseStream(ByteArrayInputStream(bytes), scope, "gemini-4").readBytes()
        assertEquals("SEAL-10", store.get(scope, "gemini-4", "call_10"))
    }

    @Test
    fun `SSE 不同 choice 的 seal 不会串`() {
        val store = CopilotOpaqueStore()
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_opaque\":\"SEAL-11\"}}]}\n\n" +
            "data: {\"choices\":[{\"index\":1,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_11\"}]}}]}\n\n"
        val bytes = sse.toByteArray(StandardCharsets.UTF_8)
        store.tapSseStream(ByteArrayInputStream(bytes), scope, "gemini-4").readBytes()
        assertNull(store.get(scope, "gemini-4", "call_11"))
    }

    @Test
    fun `过期条目不再返回`() {
        var now = 1_000_000L
        val store = CopilotOpaqueStore(nowMillis = { now })
        store.put(scope, "gemini-4", "call_a", "SEAL-12")
        assertEquals("SEAL-12", store.get(scope, "gemini-4", "call_a"))
        now += CopilotOpaqueStore.TTL_MS + 1
        assertNull(store.get(scope, "gemini-4", "call_a"))
    }

    @Test
    fun `模型范围归一化`() {
        assertEquals("gemini-4", CopilotOpaqueStore.normalizeModelScope("Copilot/gemini-4-pro"))
        assertEquals("gemini-4", CopilotOpaqueStore.normalizeModelScope("gemini-4-pro"))
        assertEquals("gemini-4", CopilotOpaqueStore.normalizeModelScope("gemini-4"))
        assertEquals("gemini-4.5", CopilotOpaqueStore.normalizeModelScope("gemini-4.5"))
        assertEquals("gpt-4.1", CopilotOpaqueStore.normalizeModelScope("GPT-4.1"))
        assertEquals("gemini-3-pro-preview", CopilotOpaqueStore.normalizeModelScope("gemini-3-pro-preview"))
    }
}
