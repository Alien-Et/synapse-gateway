package io.synapse.core.provider.antigravity

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import io.synapse.core.InMemoryKeyValueStore
import io.synapse.core.provider.ProviderAccount
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AntigravityModelFetchTest {

    private fun withMockServer(
        modelsJson: String,
        block: (baseUrl: String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1internal:fetchAvailableModels") { exchange ->
            val bytes = modelsJson.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private val sampleModels = """
        {
          "models": {
            "gemini-3.8-flash-high": {
              "displayName": "Gemini 3.8 Flash",
              "maxTokens": 1048576,
              "maxOutputTokens": 65536
            },
            "gemini-3.1-flash-lite": {
              "displayName": "Gemini 3.1 Flash Lite",
              "maxTokens": 1048576
            },
            "gemini-4-argon": {
              "displayName": "Gemini 4 Argon",
              "maxTokens": 1048576
            },
            "chat_20706": {
              "displayName": "Internal Chat"
            }
          }
        }
    """.trimIndent()

    private val accountJson = """
        {
          "accessToken": "valid-token",
          "refreshToken": "refresh-token",
          "expiresAt": ${System.currentTimeMillis() / 1000 + 3600},
          "email": "test@gmail.com",
          "projectId": "test-project"
        }
    """.trimIndent()

    @Test
    fun `从云端拉取模型并过滤内部模型`() {
        withMockServer(sampleModels) { baseUrl ->
            val provider = AntigravityProvider(
                apiBase = baseUrl,
                quotaBase = baseUrl,
            )
            val account = ProviderAccount("antigravity", "test@gmail.com", "test", accountJson)
            val catalog = provider.listModels(account)

            assertFalse(catalog.fromFallback, "应从云端获取而非 fallback")
            val ids = catalog.models.map { it.id }
            assertTrue("gemini-3.8-flash-high" in ids)
            assertTrue("gemini-3.1-flash-lite" in ids)
            assertFalse("chat_20706" in ids, "内部模型必须被过滤")

            val m38 = catalog.models.first { it.id == "gemini-3.8-flash-high" }
            assertEquals("Gemini 3.8 Flash", m38.name)
            assertEquals(1_048_576L, m38.contextWindow)
        }
    }

    @Test
    fun `别名能正确映射到完整上游模型名`() {
        val provider = AntigravityProvider()
        assertEquals("gemini-3.8-flash-high", provider.resolveModel("gemini-3.8-flash"))
        assertEquals("gemini-3.7-flash-high", provider.resolveModel("gemini-3.7-flash"))
        assertEquals("gemini-pro-agent", provider.resolveModel("gemini-3.1-pro"))
        assertEquals("claude-opus-4-6-thinking", provider.resolveModel("claude-opus"))
    }

    @Test
    fun `列表里存在的模型不被别名规则改写`() {
        withMockServer(sampleModels) { baseUrl ->
            val provider = AntigravityProvider(apiBase = baseUrl, quotaBase = baseUrl)
            val account = ProviderAccount("antigravity", "test@gmail.com", "test", accountJson)
            provider.listModels(account)
            // gemini-4-argon 含 "pro" 子串，若按 contains 判断会被悄悄改成 gemini-pro-agent
            assertEquals("gemini-4-argon", provider.resolveModel("gemini-4-argon"))
            assertEquals("gemini-3.8-flash-high", provider.resolveModel("gemini-3.8-flash-high"))
        }
    }

    @Test
    fun `lite 模型不会被 flash 兜底规则升级成 high`() {
        val provider = AntigravityProvider()
        // 没拉到模型清单时也不能猜错：flash-lite 含 flash，顺序反了就会被改成 flash-high
        assertEquals("gemini-3.5-flash-lite", provider.resolveModel("gemini-3.5-flash-lite"))
        assertEquals("gemini-3.1-flash-lite", provider.resolveModel("gemini-3.1-flash-lite"))
        // 真正的 flash 简写仍然要能升级到 high 版本（别名表负责）
        assertEquals("gemini-3.8-flash-high", provider.resolveModel("gemini-3.8-flash"))
    }

    @Test
    fun `认不出的模型名原样透传而不是被悄悄替换`() {
        val provider = AntigravityProvider()
        assertEquals("some-future-model-v9", provider.resolveModel("some-future-model-v9"))
        // 含 flash / pro / claude 子串的未知模型名也不能按子串改写（只认显式别名表）
        assertEquals("gemini-2.5-pro-preview-99", provider.resolveModel("gemini-2.5-pro-preview-99"))
        assertEquals("my-flash-model", provider.resolveModel("my-flash-model"))
        assertEquals("claude-unknown-9", provider.resolveModel("claude-unknown-9"))
    }

    @Test
    fun `无账号时不返回模型`() {
        val provider = AntigravityProvider()
        val catalog = provider.listModels(null)
        assertFalse(catalog.fromFallback)
        assertTrue(catalog.models.isEmpty(), "无账号时不应返回硬编码模型")
    }
}
