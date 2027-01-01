package io.synapse.core.provider.huawei

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 华为云两家供应商（码道 / OfficeAce）的协议测试。
 *
 * 签名类测试用的是**可复算的固定输入**：同一输入必然得到同一签名，
 * 但不与上游对拍固定值（上游没给测试向量）；结构正确性靠断言签名头清单与
 * 派生逻辑的形状，跑得通 DPoP 往返验签说明 EC 侧实现自洽。
 */
class HuaweiProviderTest {

    // ------------------------------------------------------------------ SDK-HMAC-SHA256

    @Test
    fun `sdk signature carries required headers and authorization`() {
        val headers = HuaweiCrypto.signSdkHmacSha256(
            accessKey = "AKTEST",
            secretKey = "SKTEST",
            securityToken = "TOKEN",
            method = "POST",
            url = "https://snap-access.cn-north-4.myhuaweicloud.com/api/v2/chat/completions",
            body = """{"model":"glm-5.2"}""",
            extraHeaders = mapOf("x-ot-client-type" to "CLI"),
            nowMillis = 1_800_000_000_000L,
        )
        // 参与签名的头必须原样随请求发出（host 除外，HttpURLConnection 自己带）
        assertEquals("CLI", headers["x-ot-client-type"])
        assertTrue(headers.containsKey("x-sdk-date"))
        assertTrue(headers.containsKey("x-sdk-content-sha256"))
        assertEquals("TOKEN", headers["x-security-token"])
        val auth = headers["Authorization"] ?: error("缺少 Authorization")
        assertTrue(auth.startsWith("SDK-HMAC-SHA256 Access=AKTEST,"))
        // 身份头进签名清单
        assertTrue(auth.contains("x-ot-client-type"))
        // content-type 也会被签进清单（POST）
        assertTrue(headers.containsKey("content-type"))
    }

    @Test
    fun `sdk signature is deterministic for same input`() {
        fun sign() = HuaweiCrypto.signSdkHmacSha256(
            accessKey = "AK", secretKey = "SK", securityToken = "T",
            method = "GET", url = "https://example.com/v1/ops/delivery?channel=IDE",
            body = null, nowMillis = 1_800_000_000_000L,
        )["Authorization"]
        assertEquals(sign(), sign())
    }

    // ------------------------------------------------------------------ V11-HMAC-SHA256

    @Test
    fun `v11 signature uses derived key and mandatory headers`() {
        val headers = HuaweiCrypto.signV11HmacSha256(
            accessKey = "AK",
            secretKey = "SK",
            securityToken = "TOKEN",
            method = "GET",
            url = "https://officeace.cn-southwest-2.huaweicloud-agentarts.com/v1/subscription",
            body = null,
            nowMillis = 1_800_000_000_000L,
        )
        assertEquals("v2", headers["x-subscription-type"])
        assertEquals("TOKEN", headers["X-Security-Token"])
        val auth = headers["Authorization"] ?: error("缺少 Authorization")
        assertTrue(auth.startsWith("V11-HMAC-SHA256 Credential=AK/"))
        assertTrue(auth.contains("cn-southwest-2/apic"))
    }

    @Test
    fun `v11 signature differs when security token differs`() {
        fun sign(token: String) = HuaweiCrypto.signV11HmacSha256(
            accessKey = "AK", secretKey = "SK", securityToken = token,
            method = "GET", url = "https://example.com/v1/subscription",
            body = null, nowMillis = 1_800_000_000_000L,
        )["Authorization"]
        assertNotEquals(sign("A"), sign("B"))
    }

    // ------------------------------------------------------------------ DPoP

    @Test
    fun `dpop proof verifies against its own public key`() {
        val key = HuaweiCrypto.newDpopKey()
        val proof = HuaweiCrypto.dpopProof(key, "POST", HuaweiOAuth.STS_TOKEN_URL, 1_800_000_000_000L)
        assertTrue(HuaweiCrypto.verifyDpop(proof))
    }

    @Test
    fun `tampered dpop proof does not verify`() {
        val proof = HuaweiCrypto.dpopProof(HuaweiCrypto.newDpopKey(), "POST", HuaweiOAuth.STS_TOKEN_URL, 1_800_000_000_000L)
        val parts = proof.split('.')
        // 换掉 payload：签名对不上，验签必须失败
        val tampered = "${parts[0]}.${HuaweiCrypto.b64url("{}")}.${parts[2]}"
        assertFalse(HuaweiCrypto.verifyDpop(tampered))
    }

    // ------------------------------------------------------------------ 请求体整备

    @Test
    fun `prepare forces stream and injects thinking when absent`() {
        val (prepared, restore) = CodeArtsChat.prepare(
            """{"model":"glm-5.2","messages":[]}""", "glm-5.2", international = false,
        )
        val obj = JsonParser.parseString(prepared).asJsonObject
        assertTrue(obj.get("stream").asBoolean)
        // thinking 是 JSON 对象（不是字符串）
        assertTrue(obj.getAsJsonObject("thinking").get("type").asString == "enabled")
        assertEquals(0, restore.size)
    }

    @Test
    fun `prepare maps reasoning effort none to disabled thinking`() {
        val (prepared, _) = CodeArtsChat.prepare(
            """{"model":"glm-5.2","messages":[],"reasoning_effort":"none"}""", "glm-5.2", international = false,
        )
        val obj = JsonParser.parseString(prepared).asJsonObject
        assertTrue(obj.getAsJsonObject("thinking").get("type").asString == "disabled")
        // 关闭后 effort 字段不再下发给上游
        assertFalse(obj.has("reasoning_effort"))
    }

    @Test
    fun `prepare clamps max_tokens and adds tool_stream for glm`() {
        val (prepared, _) = CodeArtsChat.prepare(
            """{"model":"glm-5.2","messages":[],"max_tokens":999999}""", "glm-5.2", international = false,
        )
        val obj = JsonParser.parseString(prepared).asJsonObject
        assertEquals(65536L, obj.get("max_tokens").asLong)
        assertTrue(obj.get("tool_stream").asBoolean)
    }

    @Test
    fun `prepare shortens long tool names and returns restore table`() {
        val longName = "a".repeat(70)
        val (prepared, restore) = CodeArtsChat.prepare(
            """{"model":"glm-5.2","messages":[],"tools":[{"type":"function","function":{"name":"$longName","parameters":{}}}]}""",
            "glm-5.2", international = false,
        )
        assertEquals(1, restore.size)
        val short = restore.keys.first()
        assertTrue(short.length <= 64)
        // 短名 = 原名前 55 位 + "_" + 8 位 sha256
        assertTrue(short.startsWith(longName.take(55)))
        assertNotEquals(longName, short)
        val obj = JsonParser.parseString(prepared).asJsonObject
        assertEquals(short, obj.getAsJsonArray("tools")[0].asJsonObject.getAsJsonObject("function").get("name").asString)
    }

    @Test
    fun `restore tool names rewrites aggregated completion`() {
        val longName = "b".repeat(70)
        val (_, restore) = CodeArtsChat.prepare(
            """{"model":"glm-5.2","messages":[],"tools":[{"type":"function","function":{"name":"$longName","parameters":{}}}]}""",
            "glm-5.2", international = false,
        )
        val short = restore.keys.first()
        val completion = """{"choices":[{"message":{"role":"assistant","tool_calls":[{"index":0,"type":"function","function":{"name":"$short","arguments":"{}"}}]}}]}"""
        val restored = CodeArtsChat.restoreToolNames(completion, restore)
        assertTrue(restored.contains(longName))
    }

    @Test
    fun `normalize stop keeps domestic values and empties array`() {
        val body = JsonParser.parseString("""{"stop":["\n\nHuman:", ""]}""").asJsonObject
        CodeArtsChat.normalizeStop(body, international = false)
        val kept = body.getAsJsonArray("stop")
        assertEquals(1, kept.size())
        assertEquals("\n\nHuman:", kept[0].asString)
    }

    // ------------------------------------------------------------------ 错误分类

    @Test
    fun `session limit detected from error code`() {
        val body = """{"error_code":"TM.00001041","error_msg":"会话并发已达上限"}"""
        assertTrue(CodeArtsChat.isSessionLimit(400, body))
        assertEquals("TM.00001041", CodeArtsChat.errorCodeOf(body))
        assertEquals("会话并发已达上限", CodeArtsChat.errorMessageOf(body))
    }

    @Test
    fun `stale credential matches apig codes`() {
        assertTrue(CodeArtsChat.isStaleCredential(401, ""))
        assertTrue(CodeArtsChat.isStaleCredential(403, """{"error_code":"APIG.0602"}"""))
        assertFalse(CodeArtsChat.isStaleCredential(403, """{"error_code":"APIG.0613"}"""))
    }

    @Test
    fun `sign-in gone only for explicit codes`() {
        assertTrue(CodeArtsChat.isSignInGone(403, """{"error_code":"APIG.0613"}"""))
        assertTrue(CodeArtsChat.isSignInGone(403, """{"error_code":"DEV.00000001"}"""))
        // 其余 403 保登录（可能是模型权限或 WAF）
        assertFalse(CodeArtsChat.isSignInGone(403, """{"error_code":"APIG.0100"}"""))
    }

    @Test
    fun `embedded error status maps rate limit to 429`() {
        val chunk = JsonParser.parseString("""{"embeddedErrorStatus":"4291"}""").asJsonObject
        assertEquals(429, CodeArtsChat.embeddedErrorStatus(chunk))
        val chunk2 = JsonParser.parseString("""{"embeddedErrorStatus":".429."}""").asJsonObject
        assertEquals(429, CodeArtsChat.embeddedErrorStatus(chunk2))
        val chunk3 = JsonParser.parseString("""{"embeddedErrorStatus":".400x"}""").asJsonObject
        assertEquals(400, CodeArtsChat.embeddedErrorStatus(chunk3))
        val clean = JsonParser.parseString("""{"choices":[]}""").asJsonObject
        assertEquals(0, CodeArtsChat.embeddedErrorStatus(clean))
    }

    @Test
    fun `gateway refused recognizes waf code`() {
        assertTrue(CodeArtsChat.isGatewayRefused(403, """{"error_code":"TM.00000001","error_msg":"网络繁忙"}"""))
        assertFalse(CodeArtsChat.isGatewayRefused(403, """{"error_code":"APIG.0613"}"""))
    }

    @Test
    fun `classify maps statuses to kinds`() {
        val provider = CodeArtsProvider(region = { "cn" }, nowMillis = { 0L })
        assertEquals(io.synapse.core.provider.ErrorKind.SESSION_DEAD, provider.classify(401, "").kind)
        assertEquals(io.synapse.core.provider.ErrorKind.SOFT_RATE, provider.classify(429, "too many requests").kind)
        assertEquals(io.synapse.core.provider.ErrorKind.NOT_FOUND, provider.classify(404, "no model").kind)
        assertEquals(io.synapse.core.provider.ErrorKind.SERVER, provider.classify(503, "boom").kind)
        assertEquals(io.synapse.core.provider.ErrorKind.CLIENT, provider.classify(400, "bad request").kind)
        // 内容审核拒绝是客户端问题，不连累账号
        assertEquals(
            io.synapse.core.provider.ErrorKind.CLIENT,
            provider.classify(200, """{"error_code":"InferHub.ModelArts.81011"}""").kind,
        )
    }

    // ------------------------------------------------------------------ 折叠

    @Test
    fun `fold completion merges tool calls by index`() {
        val events = listOf(
            CodeArtsChat.SseEvent("", """{"choices":[{"delta":{"content":"hello"}}]}""", head = false),
            CodeArtsChat.SseEvent("", """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"f","arguments":"{"}}]}}]}""", head = false),
            CodeArtsChat.SseEvent("", """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}""", head = false),
            CodeArtsChat.SseEvent("", """{"usage":{"total_tokens":10}}""", head = false),
        )
        val completion = JsonParser.parseString(CodeArtsChat.foldCompletion(events, "glm-5.2")).asJsonObject
        val calls = completion.getAsJsonArray("choices")[0].asJsonObject
            .getAsJsonObject("message").getAsJsonArray("tool_calls")
        assertEquals(1, calls.size())
        assertEquals("{}", calls[0].asJsonObject.getAsJsonObject("function").get("arguments").asString)
        assertTrue(completion.getAsJsonObject("usage").get("total_tokens").asLong == 10L)
    }

    // ------------------------------------------------------------------ 时间

    @Test
    fun `beijing day is stable across the day`() {
        // 2026-01-01 22:00 UTC = 2026-01-02 06:00 北京 —— 自然日按北京算
        val lateUtc = 1767309600000L
        val nextMorningUtc = lateUtc + 3 * 3600_000L
        assertEquals(CodeArtsChat.beijingDay(lateUtc), CodeArtsChat.beijingDay(nextMorningUtc))
    }

    // ------------------------------------------------------------------ 凭证

    @Test
    fun `credential round trip keeps dpop and verifier`() {
        val dpop = HuaweiCrypto.newDpopKey()
        val credential = HuaweiCredential(
            accessKeyId = "AK", secretAccessKey = "SK", securityToken = "T",
            expiresAt = 1_800_000_000_000L, refreshToken = "r", codeVerifier = "v",
            dpop = dpop, sessionId = "s", station = "cn", oauthClient = OAuthClient.CODEARTS,
        )
        val parsed = HuaweiCredential.parse(credential.toJson().toString())
        assertNotNull(parsed)
        assertEquals("AK", parsed!!.accessKeyId)
        assertEquals("v", parsed.codeVerifier)
        assertEquals("cn", parsed.station)
        assertNotNull(parsed.dpop)
        assertEquals(dpop.x, parsed.dpop!!.x)
        assertEquals(dpop.d, parsed.dpop!!.d)
    }

    @Test
    fun `vendor date parses iso and beijing naive formats`() {
        assertEquals(
            1_800_348_000_000L,
            HuaweiCredential.parseVendorDate("2027-01-19T08:40:00Z"),
        )
        // 无时区的按北京时间（+08:00）解析：北京 16:40 = UTC 08:40
        val naive = HuaweiCredential.parseVendorDate("2027-01-19 16:40:00")!!
        assertEquals(1_800_348_000_000L, naive)
    }

    // ------------------------------------------------------------------ OfficeAce 订阅解析

    @Test
    fun `officeace basic auth encodes appkey pair`() {
        val credential = HuaweiCredential(
            accessKeyId = "AK", secretAccessKey = "SK", securityToken = "T",
            expiresAt = 0L, refreshToken = "r", codeVerifier = "v", dpop = null,
            sessionId = "s", station = "cn", oauthClient = OAuthClient.CODEARTS,
            modelAppKey = "key123", modelAppSecret = "secret456",
        )
        val auth = OfficeAceApi.basicAuthorization(credential)
        assertTrue(auth.startsWith("Basic "))
        val decoded = String(java.util.Base64.getDecoder().decode(auth.removePrefix("Basic ")), Charsets.UTF_8)
        assertEquals("key123:secret456", decoded)
    }

    @Test
    fun `officeace maas base falls back to market`() {
        val credential = HuaweiCredential(
            accessKeyId = "AK", secretAccessKey = "SK", securityToken = "T",
            expiresAt = 0L, refreshToken = "r", codeVerifier = "v", dpop = null,
            sessionId = "s", station = "cn", oauthClient = OAuthClient.CODEARTS,
        )
        assertEquals("https://api.modelarts-maas.com", OfficeAceApi.maasBaseOf(credential))
        val custom = credential.copy(maasBaseUrl = "https://maas.example.com/")
        assertEquals("https://maas.example.com", OfficeAceApi.maasBaseOf(custom))
    }
}
