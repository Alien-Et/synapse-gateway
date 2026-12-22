package io.synapse.core.gateway

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 会话粘性：同一对话优先沿用上次成功的账号。
 *
 * 历史衔接的索引键是「完整历史 + 上一轮 assistant 回复」，只在 assistant 消息处查 ——
 * 所以独立会话哪怕第一句相同，只要回复不同就不会串。
 */
class SessionAffinityTest {

    private var now = 1_000_000_000L

    private fun affinity() = SessionAffinity(nowMillis = { now })

    private fun body(vararg messages: String, model: String = "m"): JsonObject =
        JsonParser.parseString("""{"model":"$model","messages":[${messages.joinToString(",")}]}""").asJsonObject

    private fun user(text: String) = """{"role":"user","content":"$text"}"""

    private fun assistant(text: String) = """{"role":"assistant","content":"$text"}"""

    private fun assistantJson(text: String): JsonObject = JsonParser.parseString(assistant(text)).asJsonObject

    @Test
    fun `第二轮起按上一轮回复接上同一个对话`() {
        val a = affinity()
        val p1 = a.probe(body(user("你好")), emptyMap(), "m")
        assertNull(p1.conversationId)
        assertTrue(p1.historyUsable)
        a.bindDelivered(p1, "p", null, "u1", assistantJson("你好呀"))

        val p2 = a.probe(body(user("你好"), assistant("你好呀"), user("继续")), emptyMap(), "m")
        assertEquals("u1", a.preferredUid(p2, "p", null))

        // 第二轮成功后换了账号（比如 u1 被限流）：绑定更新到 u2
        a.bindDelivered(p2, "p", null, "u2", assistantJson("好的"))
        val p3 = a.probe(
            body(user("你好"), assistant("你好呀"), user("继续"), assistant("好的"), user("再来")),
            emptyMap(), "m",
        )
        assertEquals("u2", a.preferredUid(p3, "p", null))
    }

    @Test
    fun `独立对话第一句相同但回复不同不会串`() {
        val a = affinity()
        val p1 = a.probe(body(user("你好")), emptyMap(), "m")
        a.bindDelivered(p1, "p", null, "u1", assistantJson("回复A"))

        val other = a.probe(body(user("你好"), assistant("回复B"), user("继续")), emptyMap(), "m")
        assertNull(other.conversationId)
        assertNull(a.preferredUid(other, "p", null))
    }

    @Test
    fun `显式会话头跨消息变化保持绑定`() {
        val a = affinity()
        val headers = mapOf("X-Session-Id" to "sess-123")
        val p1 = a.probe(body(user("第一句")), headers, "m")
        assertNotNull(p1.conversationId)
        a.bindDelivered(p1, "p", null, "u1", null)
        // 完全不同的消息，但同一个会话头 → 还是这个对话
        val p2 = a.probe(body(user("完全不同的内容")), headers, "m")
        assertEquals("u1", a.preferredUid(p2, "p", null))
        // 没有头的请求不认这个会话
        val p3 = a.probe(body(user("完全不同的内容")), emptyMap(), "m")
        assertNull(a.preferredUid(p3, "p", null))
    }

    @Test
    fun `请求体里的会话字段也能识别`() {
        val a = affinity()
        val b = JsonParser.parseString(
            """{"model":"m","prompt_cache_key":"conv-1","messages":[{"role":"user","content":"hi"}]}""",
        ).asJsonObject
        val p = a.probe(b, emptyMap(), "m")
        assertNotNull(p.conversationId)
        a.bindDelivered(p, "p", null, "u1", null)
        val b2 = JsonParser.parseString(
            """{"model":"m","prompt_cache_key":"conv-1","messages":[{"role":"user","content":"别的"}]}""",
        ).asJsonObject
        assertEquals("u1", a.preferredUid(a.probe(b2, emptyMap(), "m"), "p", null))
        // metadata 里的会话 id
        val b3 = JsonParser.parseString(
            """{"model":"m","metadata":{"conversation_id":"meta-1"},"messages":[{"role":"user","content":"hi"}]}""",
        ).asJsonObject
        val p3 = a.probe(b3, emptyMap(), "m")
        assertNotNull(p3.conversationId)
        a.bindDelivered(p3, "p", null, "u9", null)
        assertEquals("u9", a.preferredUid(a.probe(b3, emptyMap(), "m"), "p", null))
    }

    @Test
    fun `模型与供应商区域隔离`() {
        val a = affinity()
        val p = a.probe(body(user("hi")), emptyMap(), "m1")
        a.bindDelivered(p, "p", null, "u1", assistantJson("yo"))
        val p2 = a.probe(body(user("hi"), assistant("yo"), user("next"), model = "m1"), emptyMap(), "m1")
        assertEquals("u1", a.preferredUid(p2, "p", null))
        assertNull(a.preferredUid(p2, "q", null))
        assertNull(a.preferredUid(p2, "p", "cn"))
        // 换模型 → 另一条对话线
        val p3 = a.probe(body(user("hi"), assistant("yo"), user("next"), model = "m2"), emptyMap(), "m2")
        assertNull(a.preferredUid(p3, "p", null))
    }

    @Test
    fun `system 提示词变化不影响历史衔接`() {
        val a = affinity()
        val sys1 = """{"role":"system","content":"你是A"}"""
        val sys2 = """{"role":"system","content":"你是B（每天变的日期）"}"""
        val p1 = a.probe(body(sys1, user("hi")), emptyMap(), "m")
        a.bindDelivered(p1, "p", null, "u1", assistantJson("yo"))
        val p2 = a.probe(body(sys2, user("hi"), assistant("yo"), user("next")), emptyMap(), "m")
        assertEquals("u1", a.preferredUid(p2, "p", null))
    }

    @Test
    fun `工具调用参数键序不同也能对上`() {
        val a = affinity()
        val p1 = a.probe(body(user("查天气")), emptyMap(), "m")
        val assistantCall1 = JsonParser.parseString(
            """{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function",""" +
                """"function":{"name":"weather","arguments":"{\"city\":\"北京\",\"days\":3}"}}]}""",
        ).asJsonObject
        a.bindDelivered(p1, "p", null, "u1", assistantCall1)

        val assistantCall2 = """{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function",""" +
            """"function":{"name":"weather","arguments":"{ \"days\": 3, \"city\": \"北京\" }"}}]}"""
        val p2 = a.probe(
            body(
                user("查天气"),
                assistantCall2,
                """{"role":"tool","tool_call_id":"call_1","content":"晴"}""",
                user("谢谢"),
            ),
            emptyMap(), "m",
        )
        assertEquals("u1", a.preferredUid(p2, "p", null))
    }

    @Test
    fun `超过 TTL 后绑定失效`() {
        val a = affinity()
        val headers = mapOf("x-session-id" to "s")
        val p = a.probe(body(user("hi")), headers, "m")
        a.bindDelivered(p, "p", null, "u1", null)
        assertEquals("u1", a.preferredUid(p, "p", null))
        now += SessionAffinity.TTL_MS + 1
        assertNull(a.preferredUid(p, "p", null))
    }

    @Test
    fun `含图片内容时不做粘性`() {
        val a = affinity()
        val b = JsonParser.parseString(
            """{"model":"m","messages":[{"role":"user","content":[{"type":"text","text":"看图"},""" +
                """{"type":"image_url","image_url":{"url":"https://x/a.png"}}]}]}""",
        ).asJsonObject
        val p = a.probe(b, emptyMap(), "m")
        assertNull(p.conversationId)
        assertFalse(p.historyUsable)
    }

    @Test
    fun `两条独立对话完整历史一致时标记歧义不再绑定`() {
        val a = affinity()
        val p1 = a.probe(body(user("hi")), emptyMap(), "m")
        a.bindDelivered(p1, "p", null, "u1", assistantJson("yo"))
        // 另一条独立对话，首轮请求一样、回复也一样 → 同一段历史哈希，已有对话 id → 标歧义
        val p2 = a.probe(body(user("hi")), emptyMap(), "m")
        a.bindDelivered(p2, "p", null, "u2", assistantJson("yo"))
        val p3 = a.probe(body(user("hi"), assistant("yo"), user("next")), emptyMap(), "m")
        assertNull(p3.conversationId)
        assertNull(a.preferredUid(p3, "p", null))
    }
}
