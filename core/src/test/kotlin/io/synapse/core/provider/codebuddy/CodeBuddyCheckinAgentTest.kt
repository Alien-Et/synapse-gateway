package io.synapse.core.provider.codebuddy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 签到端点的 Electron UA：用错 UA 会被边缘层裸 401。 */
class CodeBuddyCheckinAgentTest {

    @Test
    fun `china agent carries the electron token once`() {
        val ua = CodeBuddyProvider.checkinAgent(CodeBuddyProvider.CN_ENDPOINT)
        assertTrue(ua.startsWith("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "))
        // Electron 名与 applicationName 相同：token 只出现一次
        assertEquals(1, Regex("WorkBuddy/5\\.13\\.2").findAll(ua).count())
        assertTrue(ua.contains("Chrome/138.0.7204.251 Electron/37.10.3 Safari/537.36"))
    }

    @Test
    fun `global agent names both electron and application`() {
        val ua = CodeBuddyProvider.checkinAgent(CodeBuddyProvider.GLOBAL_ENDPOINT)
        // Electron 名去掉空格（WorkBuddyAI），applicationName 保留（workbuddy-ai）
        assertTrue(ua.contains("WorkBuddyAI/5.13.4 workbuddy-ai/5.13.4"))
        assertTrue(ua.contains("Electron/37.10.3"))
    }
}
