package io.synapse.core.gateway

import io.synapse.core.pool.AccountStatus
import io.synapse.core.provider.QuotaPack
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/**
 * 账号路由策略：轮流 / 用量均衡 / 到期优先。
 *
 * 借鉴自 All-in（作者 Gaeul，MIT）的 `AccountRoutingPolicy.java`，按本项目的数据结构做了简化：
 * 只影响「新对话第一次选哪个账号」；会话粘性、模型冷却、账号停用、空额度跳过、
 * 失败换号重试都不变。
 *
 * 三种模式（存在供应商设置的 `options["accountRouting"]`，默认 [ROTATE]）：
 * - [ROTATE]：按账号优先级 → 余额（与原先选号完全一致，不额外读取任何数据）；
 * - [USAGE]：按额度快照的「最小剩余百分比」从高到低；**全部候选都有快照**时才按百分比比较
 *   （0.5 个百分点以内视为并列，再按优先级 / 余额打散），否则统一退回按余额比较——
 *   不把「读不到」当成 0；
 * - [PACE]：按「剩余百分比 ÷ 距到期小时数」从高到低（每小时最多损失的额度比例越大越先烧），
 *   没有到期数据时退回 [USAGE]。
 *
 * 额度快照来自各供应商的 [QuotaPack]（`Provider.creditPacks`），在后台线程刷新：
 * 新鲜期 [FRESH_MS]（120 秒）、同账号两次尝试至少间隔 [MIN_ATTEMPT_MS]（60 秒）；
 * 读取期间不阻塞请求，本轮先按回退顺序选号。只存内存，重启清空。
 */
class AccountRoutingPolicy internal constructor(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** 一个有明确到期时间的额度包：剩余百分比 + 到期时间（秒）。 */
    internal data class ExpiringShare(
        val sharePercent: Double,
        val expireAtSeconds: Long,
    )

    /** 单个账号的额度快照（只存内存）。 */
    internal data class Snapshot(
        val remainingPercent: Double,
        val expiring: List<ExpiringShare>,
        val observedAt: Long,
    )

    private val snapshots = ConcurrentHashMap<String, Snapshot>()
    private val lastAttempt = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** 取新鲜快照；缺失或超过 [FRESH_MS] 返回 null。 */
    internal fun fresh(providerId: String, uid: String, now: Long = nowMillis()): Snapshot? {
        val snapshot = snapshots[key(providerId, uid)] ?: return null
        if (now < snapshot.observedAt || now - snapshot.observedAt > FRESH_MS) return null
        return snapshot
    }

    /** 写入一次额度包读取结果；没有任何可比较的额度包时保持原状。 */
    internal fun observe(providerId: String, uid: String, packs: List<QuotaPack>, now: Long = nowMillis()) {
        val snapshot = snapshotOf(packs, now) ?: return
        snapshots[key(providerId, uid)] = snapshot
    }

    /**
     * 占坑尝试刷新：快照新鲜 / 正在刷新 / 距上次尝试不足 [MIN_ATTEMPT_MS] 时返回 false。
     * 成功后必须调用 [finishAttempt]。
     */
    internal fun beginAttempt(providerId: String, uid: String, now: Long = nowMillis()): Boolean {
        val k = key(providerId, uid)
        if (!inFlight.add(k)) return false
        val snapshot = snapshots[k]
        val fresh = snapshot != null && now >= snapshot.observedAt && now - snapshot.observedAt <= FRESH_MS
        val last = lastAttempt[k]
        val throttled = last != null && now >= last && now - last < MIN_ATTEMPT_MS
        if (fresh || throttled) {
            inFlight.remove(k)
            return false
        }
        lastAttempt[k] = now
        return true
    }

    internal fun finishAttempt(providerId: String, uid: String) {
        inFlight.remove(key(providerId, uid))
    }

    /** 清空全部快照（测试 / 重置用）。 */
    internal fun clear() {
        snapshots.clear()
        lastAttempt.clear()
        inFlight.clear()
    }

    private fun key(providerId: String, uid: String) = "$providerId/$uid"

    companion object {
        const val OPTION_KEY = "accountRouting"
        const val ROTATE = "rotate"
        const val USAGE = "usage"
        const val PACE = "pace"

        /** 额度快照新鲜期（毫秒）。 */
        const val FRESH_MS = 120_000L

        /** 同一账号两次刷新尝试的最小间隔（毫秒）。 */
        const val MIN_ATTEMPT_MS = 60_000L

        /** 刷新任务排队上限（条）。 */
        const val MAX_QUEUED = 16

        /** 读供应商设置里的路由模式；缺失或非法一律回退 [ROTATE]。 */
        fun mode(settings: ProviderSettings): String = normalize(settings.option(OPTION_KEY, ROTATE))

        fun normalize(raw: String?): String = when (raw) {
            USAGE -> USAGE
            PACE -> PACE
            else -> ROTATE
        }

        /**
         * 从额度包列表生成快照。
         *
         * - 跳过模型专属额度包（[QuotaPack.scope] 非空）：它只代表某个模型的配额，
         *   不能代表整个账号的余量；
         * - 跳过容量未知（`limit <= 0`）、数值非法或已过期（`expireAt > 0 && expireAt <= now`）的包；
         * - 剩余百分比取所有参与包里最小的一个（最紧窗口）；
         * - 到期压力只记「有到期时间且还有剩余」的包。
         */
        internal fun snapshotOf(packs: List<QuotaPack>, nowMillis: Long): Snapshot? {
            val nowSeconds = nowMillis / 1000
            var least: Double? = null
            val expiring = ArrayList<ExpiringShare>()
            for (pack in packs) {
                if (pack.scope.isNotEmpty()) continue
                if (pack.limit <= 0L || pack.remain < 0L || pack.remain > pack.limit) continue
                if (pack.expireAt > 0L && pack.expireAt <= nowSeconds) continue
                val share = 100.0 * pack.remain / pack.limit
                if (least == null || share < least) least = share
                if (pack.expireAt > nowSeconds && pack.remain > 0L) {
                    expiring += ExpiringShare(share, pack.expireAt)
                }
            }
            val percent = least ?: return null
            return Snapshot(percent, expiring, nowMillis)
        }

        /** 到期压力：剩余百分比 ÷ 距到期小时数（不足 1 小时按 1 小时算）；没有可用到期数据返回 0。 */
        internal fun pressure(snapshot: Snapshot?, nowMillis: Long): Double {
            if (snapshot == null) return 0.0
            val nowSeconds = nowMillis / 1000
            var best = 0.0
            for (item in snapshot.expiring) {
                if (item.expireAtSeconds <= nowSeconds) continue
                val hours = maxOf(1.0, (item.expireAtSeconds - nowSeconds) / 3600.0)
                val rate = item.sharePercent / hours
                if (rate > best) best = rate
            }
            return best
        }

        /**
         * 按 [mode] 给候选账号排序，返回 uid 顺序。
         *
         * @param hintOf 取账号的新鲜快照（没有返回 null）。
         */
        internal fun rank(
            mode: String,
            statuses: List<AccountStatus>,
            hintOf: (String) -> Snapshot?,
            nowMillis: Long,
        ): List<String> {
            if (statuses.size <= 1) return statuses.map { it.uid }
            if (mode == ROTATE) {
                return statuses.sortedWith(
                    compareByDescending<AccountStatus> { it.priority }.thenByDescending { it.credits },
                ).map { it.uid }
            }
            val percents = HashMap<String, Double>(statuses.size)
            var complete = true
            for (status in statuses) {
                val percent = hintOf(status.uid)?.remainingPercent
                if (percent == null) complete = false else percents[status.uid] = percent
            }
            val usageOrder = if (complete) {
                // 0.5 个百分点以内视为并列（floor(pct * 2) 同桶），再按优先级 / 余额打散
                statuses.sortedWith(
                    compareByDescending<AccountStatus> { floor(percents.getValue(it.uid) * 2.0).toLong() }
                        .thenByDescending { it.priority }
                        .thenByDescending { it.credits },
                )
            } else {
                // 覆盖不全：统一按余额比较，避免把「未知」当成 0
                statuses.sortedWith(
                    compareByDescending<AccountStatus> { it.credits }.thenByDescending { it.priority },
                )
            }
            if (mode != PACE) return usageOrder.map { it.uid }
            // 覆盖不全时与 usage 一样统一退回按余额：没有快照的账号不是「0 压力」，
            // 继续按 pressure 排序会把它永远排在最后（把「读不到」当成了已知最不急）。
            if (!complete) return usageOrder.map { it.uid }

            val pressures = HashMap<String, Double>(statuses.size)
            var anyPressure = false
            for (status in statuses) {
                val value = pressure(hintOf(status.uid), nowMillis)
                if (value > 0.0) {
                    pressures[status.uid] = value
                    anyPressure = true
                }
            }
            if (!anyPressure) return usageOrder.map { it.uid }
            val usageRank = HashMap<String, Int>(usageOrder.size)
            usageOrder.forEachIndexed { index, status -> usageRank[status.uid] = index }
            return statuses.sortedWith(
                compareByDescending<AccountStatus> { pressures[it.uid] ?: -1.0 }
                    .thenBy { usageRank[it.uid] ?: Int.MAX_VALUE },
            ).map { it.uid }
        }
    }
}
