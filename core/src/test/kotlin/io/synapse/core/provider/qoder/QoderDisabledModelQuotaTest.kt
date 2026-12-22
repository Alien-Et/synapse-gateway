package io.synapse.core.provider.qoder

import com.google.gson.JsonParser
import io.synapse.core.provider.ErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QoderDisabledModelQuotaTest {

    private fun snapshot(json: String): QoderCatalogSnapshot =
        QoderCatalog.parseRoot(JsonParser.parseString(json).asJsonObject)!!

    private val exhaustedUsage = JsonParser.parseString(
        """
        {"displayMode":"qoder","qoderUsage":{
          "userQuota":{"total":800,"used":800},
          "addOnQuota":{"total":0,"used":0},
          "orgResourcePackage":null
        }}
        """.trimIndent(),
    ).asJsonObject

    @Test
    fun `statedOffKeys 只认 boolean false 与数字 0`() {
        val snap = snapshot(
            """
            {"app":[
              {"key":"a","enable":false},
              {"key":"b","enable":0},
              {"key":"c","enable":"false"},
              {"key":"d","enable":true},
              {"key":"e"},
              {"key":"f","enable":1}
            ]}
            """.trimIndent(),
        )
        assertEquals(setOf("a", "b"), snap.statedOffKeys)
        // enable 按 JS 真值语义：字符串 "false" 与数字 1 都是「开着」；缺省是关
        assertFalse(snap.disabled.containsKey("c"))
        assertFalse(snap.disabled.containsKey("f"))
        assertTrue(snap.disabled.containsKey("e"))
    }

    @Test
    fun `额度耗尽且模型明确关闭时返回 429 QUOTA`() {
        val refusal = QoderRefusal.refusal(setOf("dfmodel"), "dfmodel", "800 / 800 credits")
        assertNotNull(refusal)
        assertEquals(429, refusal.status)
        assertEquals(ErrorKind.QUOTA, refusal.kind)
        assertTrue(refusal.message.contains("800 / 800 credits"))
    }

    @Test
    fun `任一条件不成立都不判 429`() {
        assertNull(QoderRefusal.refusal(setOf("other"), "dfmodel", "800 / 800 credits"))
        assertNull(QoderRefusal.refusal(setOf("dfmodel"), "dfmodel", ""))
        assertNull(QoderRefusal.refusal(null, "dfmodel", "800 / 800 credits"))
    }

    @Test
    fun `provider 只在实时目录与用量同时确认时给出拒绝`() {
        val provider = QoderProvider()
        val credential = QoderCredential(access = "t", uid = "u")
        val live = snapshot("""{"app":[{"key":"free","enable":true},{"key":"dfmodel","enable":false}]}""")

        val confirmed = provider.disabledModelQuotaRefusal(
            credential, "dfmodel",
            readCatalog = { live },
            readUsage = { exhaustedUsage },
        )
        assertNotNull(confirmed)
        assertEquals(429, confirmed.status)
        assertEquals(ErrorKind.QUOTA, confirmed.kind)

        // 目录说开着 / 没列出来：不判
        assertNull(
            provider.disabledModelQuotaRefusal(
                credential, "free",
                readCatalog = { live },
                readUsage = { exhaustedUsage },
            ),
        )
        // 用量还没用完：不判
        val notExhausted = JsonParser.parseString(
            """{"displayMode":"qoder","qoderUsage":{"userQuota":{"total":800,"used":100}}}""",
        ).asJsonObject
        assertNull(
            provider.disabledModelQuotaRefusal(
                credential, "dfmodel",
                readCatalog = { live },
                readUsage = { notExhausted },
            ),
        )
        // 目录读不到：不判，且不再去读用量
        var usageReads = 0
        assertNull(
            provider.disabledModelQuotaRefusal(
                credential, "dfmodel",
                readCatalog = { error("boom") },
                readUsage = { usageReads++; exhaustedUsage },
            ),
        )
        assertEquals(0, usageReads)
        // 用量读不到：不判
        assertNull(
            provider.disabledModelQuotaRefusal(
                credential, "dfmodel",
                readCatalog = { live },
                readUsage = { error("boom") },
            ),
        )
    }
}
