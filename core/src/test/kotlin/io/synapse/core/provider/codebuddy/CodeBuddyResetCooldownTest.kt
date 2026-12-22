package io.synapse.core.provider.codebuddy

import io.synapse.core.provider.ErrorKind
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 腾讯频率限制文案里的「重置时刻」解析。
 *
 * 上游在「该模型频率超限」文案里会直接给出恢复时刻（`... will reset at
 * 2026-10-31 19:26:07 UTC+8`），网关应冷却到那一刻而不是统一 10 分钟。
 * 这里锁住：中英文两种文案、UTC 正负偏移、`UTC+08:00` 写法、以及各种不合法
 * 时间（过去 / 超过 24h+5min / 畸形日期）都退回 0（调用方用默认冷却）。
 */
class CodeBuddyResetCooldownTest {

    // 2026-10-31 19:26:07 UTC+8 == 2026-10-31 11:26:07 UTC
    private val resetEpoch = Instant.parse("2026-10-31T11:26:07Z").toEpochMilli()
    private val now = resetEpoch - 60_000L

    private fun provider() = CodeBuddyProvider(nowMillis = { now })

    @Test
    fun `英文文案解析出重置时刻冷却`() {
        val body = """{"error":{"message":"usage exceeds frequency limit, but don't worry, """ +
            """your usage will reset at 2026-10-31 19:26:07 UTC+8, alternatively, """ +
            """you can switch to the other models to continue using it."}}"""
        val error = provider().classify(429, body)
        assertEquals(ErrorKind.MODEL_LIMIT, error.kind)
        assertEquals(60_000L, error.cooldownMs)
    }

    @Test
    fun `中文文案解析出重置时刻冷却`() {
        val body = """{"msg":"您的使用量已超出频率限制，将在 2026-10-31 19:26:07 UTC+8 重置"}"""
        val error = provider().classify(429, body)
        assertEquals(ErrorKind.MODEL_LIMIT, error.kind)
        assertEquals(60_000L, error.cooldownMs)
    }

    @Test
    fun `负时区偏移与带冒号的写法都能解析`() {
        // UTC-5：本地 06:26:07 == 11:26:07 UTC
        val neg = """{"msg":"usage exceeds frequency limit, but don't worry, """ +
            """your usage will reset at 2026-10-31 06:26:07 UTC-5"}"""
        assertEquals(60_000L, provider().classify(429, neg).cooldownMs)
        // UTC+08:00
        val colon = """{"msg":"您的使用量已超出频率限制，将在 2026-10-31 19:26:07 UTC+08:00 重置"}"""
        assertEquals(60_000L, provider().classify(429, colon).cooldownMs)
    }

    @Test
    fun `过去的时间不采用`() {
        val body = """{"msg":"您的使用量已超出频率限制，将在 2026-10-31 19:25:00 UTC+8 重置"}"""
        assertEquals(0L, provider().classify(429, body).cooldownMs)
    }

    @Test
    fun `超过 24 小时 5 分钟窗口的时间不采用`() {
        val body = """{"msg":"您的使用量已超出频率限制，将在 2026-10-31 19:26:07 UTC+8 重置"}"""
        // 现在距重置 24h+6min → 超过窗口
        val tooFar = CodeBuddyProvider(nowMillis = { resetEpoch - (24L * 60 * 60 * 1000 + 6 * 60 * 1000) })
        assertEquals(0L, tooFar.classify(429, body).cooldownMs)
        // 24h+5min 整（含 5 分钟余量）仍可接受
        val edge = CodeBuddyProvider(nowMillis = { resetEpoch - (24L * 60 * 60 * 1000 + 5 * 60 * 1000) })
        assertEquals(24L * 60 * 60 * 1000 + 5 * 60 * 1000, edge.classify(429, body).cooldownMs)
    }

    @Test
    fun `畸形日期或没有时间时退回默认`() {
        val bad = """{"msg":"您的使用量已超出频率限制，将在 2026-13-31 19:26:07 UTC+8 重置"}"""
        assertEquals(0L, provider().classify(429, bad).cooldownMs)
        val noTime = """{"code":6004,"msg":"该模型已超限"}"""
        assertEquals(0L, provider().classify(429, noTime).cooldownMs)
    }

    @Test
    fun `非模型级错误不解析冷却`() {
        val body = """{"msg":"too many requests, please slow down"}"""
        val error = provider().classify(429, body)
        assertEquals(ErrorKind.SOFT_RATE, error.kind)
        assertEquals(0L, error.cooldownMs)
    }
}
