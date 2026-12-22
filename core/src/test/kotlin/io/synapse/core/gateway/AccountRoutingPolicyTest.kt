package io.synapse.core.gateway

import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.QuotaPack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountRoutingPolicyTest {

    private fun status(
        uid: String,
        credits: Long = 0,
        priority: Int = 0,
    ) = AccountStatus(
        providerId = "p",
        uid = uid,
        nickname = uid,
        credits = credits,
        creditsKnown = true,
        detail = "",
        reason = "",
        disabled = false,
        enabled = true,
        priority = priority,
    )

    private fun snapshot(percent: Double, expireAtSeconds: Long = 0, observedAt: Long = 1_000L) =
        AccountRoutingPolicy.Snapshot(
            remainingPercent = percent,
            expiring = if (expireAtSeconds > 0) {
                listOf(AccountRoutingPolicy.ExpiringShare(percent, expireAtSeconds))
            } else {
                emptyList()
            },
            observedAt = observedAt,
        )

    @Test
    fun `mode 默认 rotate，非法值也回退 rotate`() {
        assertEquals("rotate", AccountRoutingPolicy.mode(ProviderSettings()))
        assertEquals("rotate", AccountRoutingPolicy.mode(ProviderSettings(options = mapOf("accountRouting" to "bogus"))))
        assertEquals("rotate", AccountRoutingPolicy.mode(ProviderSettings(options = mapOf("accountRouting" to ""))))
        assertEquals("usage", AccountRoutingPolicy.mode(ProviderSettings(options = mapOf("accountRouting" to "usage"))))
        assertEquals("pace", AccountRoutingPolicy.mode(ProviderSettings(options = mapOf("accountRouting" to "pace"))))
    }

    @Test
    fun `snapshotOf 取最小剩余百分比并跳过专属与已过期额度包`() {
        val nowMs = 1_000_000_000L
        val nowSec = nowMs / 1000
        val packs = listOf(
            QuotaPack(name = "5h", limit = 100, remain = 80, expireAt = nowSec + 3600),
            QuotaPack(name = "week", limit = 100, remain = 60, expireAt = nowSec + 7200),
            // 模型专属额度包不参与账号级比较
            QuotaPack(name = "model", limit = 100, remain = 0, scope = "仅 Gemini 4 Argon"),
            // 已过期的包不算
            QuotaPack(name = "expired", limit = 100, remain = 0, expireAt = nowSec - 10),
            // 容量未知的包算不出百分比
            QuotaPack(name = "nolimit", limit = 0, remain = 500),
        )
        val snap = AccountRoutingPolicy.snapshotOf(packs, nowMs)
        assertNotNull(snap)
        assertEquals(60.0, snap.remainingPercent)
        assertEquals(2, snap.expiring.size)
        assertEquals(nowMs, snap.observedAt)
    }

    @Test
    fun `snapshotOf 没有可比较额度包时返回 null`() {
        assertNull(AccountRoutingPolicy.snapshotOf(emptyList(), 1_000_000L))
        assertNull(
            AccountRoutingPolicy.snapshotOf(
                listOf(QuotaPack(name = "personal", remain = 500)),
                1_000_000L,
            ),
        )
        assertNull(
            AccountRoutingPolicy.snapshotOf(
                listOf(QuotaPack(name = "expired", limit = 100, remain = 50, expireAt = 900L)),
                1_000_000L,
            ),
        )
    }

    @Test
    fun `usage 全部有快照时按剩余百分比从高到低`() {
        val statuses = listOf(status("a", credits = 1000), status("b", credits = 10))
        val hints = mapOf("a" to snapshot(30.0), "b" to snapshot(90.0))
        val order = AccountRoutingPolicy.rank("usage", statuses, { hints[it] }, 1_000L)
        assertEquals(listOf("b", "a"), order)
    }

    @Test
    fun `usage 比例相差 05 个百分点内按优先级与余额打散`() {
        // 80.2 与 80.0 落在同一个 0.5 个百分点桶里 → 按优先级 / 余额
        val close = listOf(status("a", credits = 100), status("b", credits = 10, priority = 1))
        val closeHints = mapOf("a" to snapshot(80.2), "b" to snapshot(80.0))
        assertEquals(listOf("b", "a"), AccountRoutingPolicy.rank("usage", close, { closeHints[it] }, 1_000L))

        // 拉开到不同桶（80.6 vs 80.0）→ 高比例先选
        val apart = listOf(status("a", credits = 100), status("b", credits = 10, priority = 1))
        val apartHints = mapOf("a" to snapshot(80.6), "b" to snapshot(80.0))
        assertEquals(listOf("a", "b"), AccountRoutingPolicy.rank("usage", apart, { apartHints[it] }, 1_000L))
    }

    @Test
    fun `usage 快照不全时统一退回余额比较`() {
        val statuses = listOf(status("a", credits = 10), status("b", credits = 900))
        // a 有快照但比例很低，b 没有快照：不能把未知当 0 → 统一按余额
        val hints = mapOf("a" to snapshot(10.0))
        assertEquals(listOf("b", "a"), AccountRoutingPolicy.rank("usage", statuses, { hints[it] }, 1_000L))
    }

    @Test
    fun `pace 按每小时损失比例选最紧急的账号`() {
        val nowMs = 1_000_000_000L
        val nowSec = nowMs / 1000
        val statuses = listOf(status("a", credits = 1000), status("b", credits = 10), status("c", credits = 500))
        val hints = mapOf(
            // 80% / 3h ≈ 26.7%/h
            "a" to snapshot(80.0, expireAtSeconds = nowSec + 3 * 3600),
            // 50% / 20min ≈ 150%/h
            "b" to snapshot(50.0, expireAtSeconds = nowSec + 20 * 60),
            // 95% / 7d ≈ 0.56%/h
            "c" to snapshot(95.0, expireAtSeconds = nowSec + 7 * 24 * 3600),
        )
        assertEquals(listOf("b", "a", "c"), AccountRoutingPolicy.rank("pace", statuses, { hints[it] }, nowMs))
    }

    @Test
    fun `pace 没有到期数据时退回用量均衡`() {
        val statuses = listOf(status("a", credits = 1000), status("b", credits = 10))
        val hints = mapOf("a" to snapshot(30.0), "b" to snapshot(90.0))
        assertEquals(listOf("b", "a"), AccountRoutingPolicy.rank("pace", statuses, { hints[it] }, 1_000L))
    }

    @Test
    fun `pace 快照覆盖不全时统一退回余额而不是把无快照账号排最后`() {
        val nowMs = 1_000_000_000L
        val nowSec = nowMs / 1000
        val statuses = listOf(status("a", credits = 10), status("b", credits = 1000))
        // a 有到期快照（压力很大），b 没有快照：不能把「读不到」当成 0 压力排在最后
        val hints = mapOf("a" to snapshot(80.0, expireAtSeconds = nowSec + 20 * 60))
        assertEquals(listOf("b", "a"), AccountRoutingPolicy.rank("pace", statuses, { hints[it] }, nowMs))
    }

    @Test
    fun `已过期额度包不产生到期压力`() {
        val nowMs = 1_000_000_000L
        val snap = snapshot(50.0, expireAtSeconds = nowMs / 1000 - 5)
        assertEquals(0.0, AccountRoutingPolicy.pressure(snap, nowMs))
    }

    @Test
    fun `快照 120 秒内新鲜，过期后视为失效`() {
        var now = 1_000_000L
        val policy = AccountRoutingPolicy { now }
        val packs = listOf(QuotaPack(name = "w", limit = 100, remain = 80, expireAt = now / 1000 + 3600))
        policy.observe("p", "a", packs, now)
        assertNotNull(policy.fresh("p", "a", now + AccountRoutingPolicy.FRESH_MS))
        assertNull(policy.fresh("p", "a", now + AccountRoutingPolicy.FRESH_MS + 1))
    }

    @Test
    fun `同账号 60 秒内只尝试刷新一次，刷新期间不重复排`() {
        var now = 1_000_000L
        val policy = AccountRoutingPolicy { now }
        assertTrue(policy.beginAttempt("p", "a", now))
        assertFalse(policy.beginAttempt("p", "a", now + 1_000), "刷新进行中不应重复排")
        policy.finishAttempt("p", "a")
        assertFalse(policy.beginAttempt("p", "a", now + 30_000), "距上次尝试不足 60 秒")
        assertTrue(policy.beginAttempt("p", "a", now + AccountRoutingPolicy.MIN_ATTEMPT_MS))
        policy.finishAttempt("p", "a")

        // 刷新成功写入新鲜快照后，新鲜期内不再排
        val packs = listOf(QuotaPack(name = "w", limit = 100, remain = 80))
        policy.observe("p", "a", packs, now + 60_000)
        assertFalse(policy.beginAttempt("p", "a", now + 60_000 + AccountRoutingPolicy.FRESH_MS))
        assertTrue(policy.beginAttempt("p", "a", now + 60_000 + AccountRoutingPolicy.FRESH_MS + 1))
    }
}
