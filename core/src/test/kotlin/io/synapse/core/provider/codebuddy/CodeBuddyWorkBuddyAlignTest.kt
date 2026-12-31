package io.synapse.core.provider.codebuddy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * WorkBuddy 协议对齐 magpie 社区插件 0.2.103 的回归锁。
 *
 * 上游按 User-Agent 判客户端：不以 `WorkBuddy/<版本>` 开头直接回 10085；
 * 旧版国内的模型目录 `/console/enterprises/personal/models` 也已经 404。
 */
class CodeBuddyWorkBuddyAlignTest {
    private val provider = CodeBuddyProvider()

    @Test
    fun `两个区的模型目录都走 v3 config`() {
        assertEquals("/v3/config", CodeBuddyProvider.modelsPath(CodeBuddyProvider.REGION_CN))
        assertEquals("/v3/config", CodeBuddyProvider.modelsPath(CodeBuddyProvider.REGION_GLOBAL))
    }

    @Test
    fun `客户端版本对齐官方桌面端`() {
        assertEquals("5.13.2", CodeBuddyProvider.CN_ENDPOINT.appVersion)
        assertEquals("5.13.4", CodeBuddyProvider.GLOBAL_ENDPOINT.appVersion)
        assertEquals("2.185.0", CodeBuddyProvider.CLI_VERSION)
        assertEquals("workbuddy", CodeBuddyProvider.CN_ENDPOINT.platform)
        assertEquals("workbuddy-ai", CodeBuddyProvider.GLOBAL_ENDPOINT.platform)
    }

    @Test
    fun `授权请求的 User-Agent 以 WorkBuddy 版本开头`() {
        val cn = provider.authHeaders("https://copilot.tencent.com", withBody = false)
        assertTrue(cn["User-Agent"].orEmpty().startsWith("WorkBuddy/5.13.2"), cn.toString())
        val global = provider.authHeaders("https://www.workbuddy.ai", withBody = false)
        assertTrue(global["User-Agent"].orEmpty().startsWith("WorkBuddy/5.13.4"), global.toString())
    }

    @Test
    fun `授权链接补上 version 与 loginSessionId`() {
        val url = provider.signinUrlWith("https://copilot.tencent.com/login?state=abc", "5.13.2")
        assertTrue(url.contains("state=abc"), url)
        assertTrue(url.contains("version=5.13.2"), url)
        assertTrue(url.contains("loginSessionId="), url)
    }
}
