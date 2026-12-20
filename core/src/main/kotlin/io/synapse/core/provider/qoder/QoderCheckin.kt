package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * Qoder 的「奖励活动」签到。
 *
 * ## 为什么走 campaigns 而不是每日签到接口
 *
 * 老接口 `gateway…/sash/api/v1/me/daily-check-in/status` 实测只返回 `DISABLED` ——
 * 官方已经把它停了。现在能领的奖励挂在**活动列表**
 * （`openapi…/sash/api/v1/me/campaigns`）里，`actionType == CLAIM_BENEFIT` 且
 * `claimStatus == CLAIMABLE` 的条目就是「今天能领的东西」。
 *
 * ## 三个边界
 *
 * 1. **只领「明确可领」的**：`CLAIMED` 说明已领过，`CLAIMABLE` 才能领；其它状态一律不动。
 * 2. **多个可领就报错**：两个同时可领说明规则变了（或账号状态异常），
 *    这时逐个试一遍等于乱点，宁可报错让用户自己去网页确认。
 * 3. **领取结果只认上游明确回 `CLAIMED`**：`200` 但状态不是 `CLAIMED` 一律按「结果不确定」处理，
 *    绝不告诉用户「签到成功」—— 那是骗人。
 *
 * ## 不需要 COSY 签名
 *
 * 这一组接口只要普通 `Bearer <deviceToken>` + `Cosy-ClientType: 10`。
 */
internal object QoderCheckin {

    /** 一次签到查询的结果。 */
    data class Status(
        val outcome: String,
        val message: String,
        /** 可领取的活动 id（空串表示没有可领的）。 */
        val campaignId: String = "",
        /** 领取后到账的积分（0 表示上游没说）。 */
        val credit: Long = 0L,
        /** 下次活动开始时间（毫秒，0 表示没有）。 */
        val nextAt: Long = 0L,
    ) {
        val claimable: Boolean get() = campaignId.isNotEmpty()
    }

    /**
     * 查签到状态。
     *
     * 活动列表查不出来时才回落到旧接口 —— 只是为了把「官方旧接口也停了」这句话说清楚，
     * 不靠它做任何判定。
     */
    fun status(credential: QoderCredential): Status {
        val token = credential.campaignToken
        if (token.isEmpty()) return Status("auth_required", "Qoder 凭证里没有可用于活动的令牌，请重新登录")

        val campaign = try {
            campaignStatus(token)
        } catch (e: QoderApi.QoderHttpException) {
            if (e.status == 401 || e.status == 403) {
                return Status("auth_required", "Qoder 活动查询被拒（HTTP ${e.status}），请重新登录")
            }
            Status("failed", "Qoder 奖励活动查询失败（HTTP ${e.status}），请稍后再查")
        } catch (e: Exception) {
            Status("failed", "Qoder 奖励活动查询失败，请稍后再查")
        }

        // 有明确可领/已领的活动时，它就是结论，不再拿旧接口说话
        if (campaign.outcome == "claimable" || campaign.outcome == "done") return campaign
        if (campaign.outcome == "failed" || campaign.outcome == "auth_required") return campaign

        val daily = try {
            dailyStatus(token)
        } catch (_: Exception) {
            ""
        }
        return when {
            daily == "DISABLED" -> Status(
                "daily_disabled",
                "官方旧的每日签到接口当前是 DISABLED（已停用），奖励活动列表里也没有可领的每日奖励；" +
                    "这不代表账号没有签到功能，可在官方客户端核对",
                nextAt = campaign.nextAt,
            )
            daily.isNotEmpty() -> Status(
                "unknown",
                "奖励活动列表里没有可领的奖励，官方旧每日签到返回 $daily（需人工核对领取规则）",
                nextAt = campaign.nextAt,
            )
            else -> Status(
                "not_offered",
                "官方奖励活动列表当前没有可领取的奖励（不能据此判断签到功能不存在）",
                nextAt = campaign.nextAt,
            )
        }
    }

    /**
     * 领取一次奖励。
     *
     * 只有上游明确回 `CLAIMED` 才算成功；其余一律「结果不确定」。
     */
    fun claim(credential: QoderCredential, campaignId: String): Status {
        val token = credential.campaignToken
        if (token.isEmpty()) return Status("auth_required", "Qoder 凭证里没有可用于活动的令牌，请重新登录")
        if (!QoderApi.validCampaignId(campaignId)) return Status("failed", "活动标识不合法，已放弃领取")
        val body = try {
            QoderApi.claimCampaign(token, campaignId)
        } catch (e: QoderApi.QoderHttpException) {
            return Status("failed", "领取失败（HTTP ${e.status}），请稍后在官方客户端确认")
        } catch (_: Exception) {
            return Status("failed", "领取请求失败，请稍后在官方客户端确认")
        }
        val data = body.objOrNull("data")
        val result = body.stringOrNull("status").orEmpty()
            .ifEmpty { data?.stringOrNull("status").orEmpty() }
        if (result != "CLAIMED") {
            return Status("uncertain", "上游没有确认领取结果（返回 $result），请到官方客户端核对")
        }
        val credit = creditOf(body) ?: creditOf(data ?: JsonObject()) ?: 0L
        return Status(
            outcome = "claimed",
            message = if (credit > 0) "领取成功，+$credit 积分" else "领取成功",
            credit = credit,
        )
    }

    private fun creditOf(source: JsonObject?): Long? {
        if (source == null) return null
        val benefit = source.objOrNull("benefit") ?: return null
        val amount = benefit.get("amount") ?: return null
        if (!amount.isJsonPrimitive || !amount.asJsonPrimitive.isNumber) return null
        val value = amount.asDouble
        if (value.isNaN() || value.isInfinite() || value <= 0) return null
        return value.toLong()
    }

    private fun campaignStatus(token: String): Status {
        val body = QoderApi.campaigns(token)
        val code = body.stringOrNull("code").orEmpty()
        if (code.isNotEmpty() && code != "0") {
            return Status("failed", "Qoder 活动接口返回业务错误（code $code）")
        }
        val list = body.arrayOrNull("campaigns")
            ?: body.objOrNull("data")?.arrayOrNull("campaigns")
            ?: return Status("failed", "Qoder 活动列表格式不对")
        val now = System.currentTimeMillis()
        var next = 0L
        val claimable = ArrayList<Pair<String, JsonObject>>()
        val claimed = ArrayList<Pair<String, JsonObject>>()
        for (element in list) {
            val item = element.asObjectOrNull() ?: continue
            if (item.stringOrNull("actionType").orEmpty() != "CLAIM_BENEFIT") continue
            val id = item.stringOrNull("campaignId").orEmpty()
            val start = epochOf(item.get("startAt"))
            val end = epochOf(item.get("endAt"))
            if (!QoderApi.validCampaignId(id) || start <= 0 || end <= start) continue
            if (now < start) {
                if (next == 0L || start < next) next = start
                continue
            }
            if (now >= end) continue
            when (item.stringOrNull("claimStatus").orEmpty()) {
                "CLAIMABLE" -> claimable.add(id to item)
                "CLAIMED" -> claimed.add(id to item)
            }
        }
        return when {
            claimable.size == 1 -> Status(
                outcome = "claimable",
                message = "有 1 个奖励可以领取",
                campaignId = claimable[0].first,
                nextAt = next,
            )
            claimable.size > 1 -> Status(
                outcome = "unknown",
                message = "有 ${claimable.size} 个奖励同时可领，规则异常，请到官方客户端确认后再领",
                nextAt = next,
            )
            claimed.isNotEmpty() -> Status(
                outcome = "done",
                message = "本轮奖励已领取",
                credit = creditOf(claimed[0].second) ?: 0L,
                nextAt = next,
            )
            else -> Status(
                outcome = "not_offered",
                message = "活动列表里当前没有可领的奖励",
                nextAt = next,
            )
        }
    }

    private fun dailyStatus(token: String): String {
        val body = QoderApi.dailyCheckinStatus(token)
        val data = body.objOrNull("data") ?: body
        val status = data.stringOrNull("status").orEmpty()
        return if (status.matches(Regex("[A-Z_]{1,48}"))) status else ""
    }

    /** epoch 解析：小于 1e12 按秒、否则按毫秒；也接受 ISO-8601 字符串。 */
    private fun epochOf(value: com.google.gson.JsonElement?): Long {
        if (value == null || value.isJsonNull) return 0L
        if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            val raw = value.asDouble
            if (raw.isNaN() || raw.isInfinite() || raw <= 0) return 0L
            return if (raw < 1_000_000_000_000.0) (raw * 1000).toLong() else raw.toLong()
        }
        if (!value.isJsonPrimitive) return 0L
        val text = runCatching { value.asString }.getOrDefault("").trim()
        if (text.isEmpty()) return 0L
        text.toLongOrNull()?.let { n ->
            if (n <= 0) return 0L
            return if (n < 1_000_000_000_000L) n * 1000 else n
        }
        return runCatching {
            java.time.OffsetDateTime.parse(normalizeFraction(text)).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    /** RFC3339 的小数秒可能是 1~9 位，`OffsetDateTime` 只认 0/3/6/9，先规整成 3 位。 */
    private fun normalizeFraction(text: String): String {
        val dot = text.indexOf('.')
        if (dot < 0) return text
        var end = dot + 1
        while (end < text.length && text[end].isDigit()) end++
        val digits = end - (dot + 1)
        if (digits <= 0) return text
        var fraction = text.substring(dot + 1, end)
        fraction = if (digits > 3) fraction.substring(0, 3) else fraction.padEnd(3, '0')
        return text.substring(0, dot + 1) + fraction + text.substring(end)
    }
}
