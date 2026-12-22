package io.synapse.core.gateway

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 上下文窗口 / 输出上限超限时的自动收紧（纯函数）。
 *
 * 上游 400/422 的常见文案：
 * - `maximum context length is 128000 tokens. However, you requested 130000 tokens
 *   (100000 in the messages, 30000 in the completion)` → 窗口还剩 28000，可重试；
 * - `Invalid max_tokens: 100000 > 32768, which is the maximum allowed` → 上限 32768；
 * - 剩余不足 8192 不重试（直接回原错误让客户端压缩）。
 */
class ContextLimitRetryTest {

    @Test
    fun `解析 OpenAI 上下文窗口溢出剩余量`() {
        val body = """{"error":{"message":"This model's maximum context length is 128000 tokens. """ +
            """However, you requested 130000 tokens (100000 in the messages, 30000 in the completion). """ +
            """Please reduce the length of the messages or completion.","type":"invalid_request_error"}}"""
        assertEquals(28000, ContextLimitRetry.replyLeft(body))
    }

    @Test
    fun `解析 prompt contains at least 写法`() {
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """20000 output tokens and your prompt contains at least 120000 input tokens"}}"""
        assertEquals(8000, ContextLimitRetry.replyLeft(body))
    }

    @Test
    fun `解析 OpenRouter 的分项输入写法`() {
        val body = """{"error":{"message":"maximum context length is 200000 tokens. However, you requested """ +
            """about 250000 tokens (60000 of text input, 190000 in the output)"}}"""
        assertEquals(140000, ContextLimitRetry.replyLeft(body))
    }

    @Test
    fun `解析 Anthropic 的 input plus max_tokens 写法`() {
        val body = """{"error":{"message":"input length and `max_tokens` exceed context limit: 100000 + 20000 > 128000"}}"""
        assertEquals(28000, ContextLimitRetry.replyLeft(body))
        // 输入本身已经超了 → 0
        val over = """{"error":{"message":"input length and max_tokens exceed context limit: 150000 + 8192 > 128000"}}"""
        assertEquals(0, ContextLimitRetry.replyLeft(over))
    }

    @Test
    fun `解析输出上限报错`() {
        val body = """{"error":{"message":"Invalid max_tokens: 100000 > 32768, which is the maximum allowed for this model"}}"""
        assertEquals(32768, ContextLimitRetry.statedOutputCap(body, 100000))
        // 没写当前值也认
        assertEquals(32768, ContextLimitRetry.statedOutputCap(body, 0))
    }

    @Test
    fun `相邻句的 max_tokens 上限也能认`() {
        val body = """{"error":{"message":"Invalid max_tokens. The maximum allowed is 8192."}}"""
        assertEquals(8192, ContextLimitRetry.statedOutputCap(body, 20000))
        val cn = """{"msg":"max_tokens 不能超过 8192"}"""
        assertEquals(8192, ContextLimitRetry.statedOutputCap(cn, 20000))
    }

    @Test
    fun `下界提示不当成上限`() {
        val body = """{"error":{"message":"max_tokens must be at least 1024"}}"""
        assertEquals(0, ContextLimitRetry.statedOutputCap(body, 0))
        val thinking = """{"error":{"message":"thinking.budget_tokens: max_tokens maximum allowed is 16384"}}"""
        assertEquals(0, ContextLimitRetry.statedOutputCap(thinking, 20000))
    }

    @Test
    fun `上下文溢出不会被当成输出上限`() {
        val body = """{"error":{"message":"maximum context length is 128000 tokens. you requested 130000 tokens (100000 in the messages)"}}"""
        assertEquals(0, ContextLimitRetry.statedOutputCap(body, 100000))
    }

    @Test
    fun `planChatCap 收紧 max_tokens 并保留其它字段`() {
        val payload = """{"model":"m","max_tokens":30000,"temperature":0.5,"messages":[{"role":"user","content":"hi"}]}"""
        val body = """{"error":{"message":"This model's maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        val adjusted = ContextLimitRetry.planChatCap(payload, 400, body)
        assertNotNull(adjusted)
        val obj = JsonParser.parseString(adjusted).asJsonObject
        assertEquals(28000, obj.get("max_tokens").asInt)
        assertEquals("m", obj.get("model").asString)
        assertEquals(0.5, obj.get("temperature").asDouble)
        assertEquals("hi", obj.getAsJsonArray("messages").get(0).asJsonObject.get("content").asString)
    }

    @Test
    fun `planChatCap 同时收紧 max_completion_tokens`() {
        val payload = """{"model":"m","max_tokens":30000,"max_completion_tokens":40000,"messages":[]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        val obj = JsonParser.parseString(ContextLimitRetry.planChatCap(payload, 422, body)!!).asJsonObject
        assertEquals(28000, obj.get("max_tokens").asInt)
        assertEquals(28000, obj.get("max_completion_tokens").asInt)
    }

    @Test
    fun `planChatCap 没写输出上限时补一个`() {
        val payload = """{"model":"m","messages":[{"role":"user","content":"hi"}]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        val obj = JsonParser.parseString(ContextLimitRetry.planChatCap(payload, 400, body)!!).asJsonObject
        assertEquals(28000, obj.get("max_tokens").asInt)
    }

    @Test
    fun `planChatCap 剩余不足 8192 不重试`() {
        val payload = """{"model":"m","max_tokens":30000,"messages":[]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (120000 in the messages, 10000 in the completion)."}}"""
        // 剩余 8000 < 8192
        assertNull(ContextLimitRetry.planChatCap(payload, 400, body))
    }

    @Test
    fun `planChatCap 目标不比当前小就不重试`() {
        val payload = """{"model":"m","max_tokens":1000,"messages":[]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        assertNull(ContextLimitRetry.planChatCap(payload, 400, body))
    }

    @Test
    fun `planChatCap 只处理 400 与 422`() {
        val payload = """{"model":"m","max_tokens":30000,"messages":[]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        assertNull(ContextLimitRetry.planChatCap(payload, 429, body))
        assertNull(ContextLimitRetry.planChatCap(payload, 500, body))
    }

    @Test
    fun `planChatCap 按报错声明的上限收紧`() {
        val payload = """{"model":"m","max_tokens":100000,"messages":[]}"""
        val body = """{"error":{"message":"Invalid max_tokens: 100000 > 32768, which is the maximum allowed for this model"}}"""
        val obj = JsonParser.parseString(ContextLimitRetry.planChatCap(payload, 400, body)!!).asJsonObject
        assertEquals(32768, obj.get("max_tokens").asInt)
    }

    @Test
    fun `planChatCap 同步收紧 thinking budget 且目标太小时放弃`() {
        val payload = """{"model":"m","max_tokens":30000,"thinking":{"type":"enabled","budget_tokens":30000},"messages":[]}"""
        val body = """{"error":{"message":"maximum context length is 128000 tokens. However, you requested """ +
            """130000 tokens (100000 in the messages, 30000 in the completion)."}}"""
        val obj = JsonParser.parseString(ContextLimitRetry.planChatCap(payload, 400, body)!!).asJsonObject
        assertEquals(28000, obj.get("max_tokens").asInt)
        assertEquals(27999, obj.getAsJsonObject("thinking").get("budget_tokens").asInt)

        // 报错上限 512 ≤ 1024 且开着思考 → 不重试（不静默关掉思考）
        val stated = """{"error":{"message":"Invalid max_tokens: 512 > 512, which is the maximum allowed"}}"""
        assertNull(ContextLimitRetry.planChatCap(payload, 400, stated))
        // 没开思考时按 512 收紧
        val plain = """{"model":"m","max_tokens":30000,"messages":[]}"""
        val plainObj = JsonParser.parseString(ContextLimitRetry.planChatCap(plain, 400, stated)!!).asJsonObject
        assertEquals(512, plainObj.get("max_tokens").asInt)
    }

    @Test
    fun `错误文本提取兼容几种包装`() {
        assertEquals("hello", ContextLimitRetry.extractErrorText("""{"error":{"message":"hello"}}"""))
        assertEquals("hello", ContextLimitRetry.extractErrorText("""{"error":"hello"}"""))
        assertEquals("hello", ContextLimitRetry.extractErrorText("""{"message":"hello"}"""))
        assertEquals("hello", ContextLimitRetry.extractErrorText("""{"msg":"hello"}"""))
        assertEquals("plain text", ContextLimitRetry.extractErrorText("plain text"))
        assertTrue(ContextLimitRetry.extractErrorText("<html>bad</html>").isEmpty())
    }
}
