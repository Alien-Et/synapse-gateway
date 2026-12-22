package io.synapse.core.provider.copilot

import kotlin.test.Test
import kotlin.test.assertTrue

/** Copilot 重置时间格式化回归。 */
class CopilotAllowanceTest {
    @Test
    fun `重置日期不原样输出 ISO 字符串`() {
        val formatted = formatQuotaResetTime("2027-01-01T00:00:00.000Z")
        assertTrue(!formatted.contains("T00:00:00.000Z"), formatted)
        assertTrue(formatted.contains("1月1日") || formatted.contains("2027年1月1日"), formatted)
    }

    @Test
    fun `解析失败保留原始重置字符串`() {
        val formatted = formatQuotaResetTime("not-a-date")
        assertTrue(formatted == "not-a-date", formatted)
    }
}
