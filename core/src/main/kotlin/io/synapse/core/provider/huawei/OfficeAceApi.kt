package io.synapse.core.provider.huawei

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.URLEncoder
import java.util.Base64

/**
 * OfficeAce（华为云 AgentArts / MaaS，果办）的读接口：订阅额度、每日签到、模型目录、MaaS 凭证。
 *
 * 与码道共用同一套华为云 STS 凭证，但三个域**绝不混用**：
 * - CLAW（agentarts.cn-southwest-2.myhuaweicloud.com）：登录后的权限检查，MaaS 的
 *   Basic 凭证（appKey/appSecret）藏在它的 `subscription.model_info` 里；
 * - 订阅（officeace.cn-southwest-2.huaweicloud-agentarts.com）：V11 签名（密钥要派生）；
 * - MaaS（api.modelarts-maas.com）：模型目录与对话，Basic 鉴权（`base64(appKey:appSecret)`）。
 */
object OfficeAceApi {

    const val CLAW_BASE = "https://agentarts.cn-southwest-2.myhuaweicloud.com"
    const val PERMISSION_PATH = "/v1/claw/client-permission-validate"
    const val SUBSCRIPTION_BASE = "https://officeace.cn-southwest-2.huaweicloud-agentarts.com"
    const val SUBSCRIPTION_PATH = "/v1/subscription"
    const val BONUS_CLAIM_PATH = "/v1/subscription/bonus/claim"
    const val MAAS_MARKET_BASE = "https://api.modelarts-maas.com"
    const val MODELS_PATH = "/v2/models"
    const val CHAT_PATH = "/v2/chat/completions"
    const val REGION = "cn-southwest-2"
    const val SERVICE = "apic"

    /**
     * 计费倍率表的路径（由上游以占位形式分发）。
     *
     * 这是目录的白名单：目录列出 26 个 registry 条目，其中 19 个实际打不通
     * （一律 404），只有出现在倍率表里的模型是账号真的能调的。表读不到时
     * 不启用白名单（把打不通的 id 露给用户更糟），只按目录原样列出。
     */
    const val RATES_PATH = "/v1/model-token-rates"

    /** registry 里有 id、但怎么调都回 `404 ModelArts.81009 Invalid model` 的死名单。 */
    val UNAVAILABLE_IDS = setOf("deepseek-v4.1-flash-bnt", "deepseek-v4-pro")

    /** MaaS 的 base：凭证带自己的就用它，否则走市场默认。 */
    fun maasBaseOf(credential: HuaweiCredential): String {
        val raw = credential.maasBaseUrl.trim()
        if (raw.isEmpty()) return MAAS_MARKET_BASE
        val trimmed = raw.trimEnd('/')
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    /** `base64(appKey:appSecret)` —— MaaS 只认 Basic，AI SDK 只发 Bearer。 */
    fun basicAuthorization(credential: HuaweiCredential): String {
        val pair = "${credential.modelAppKey}:${credential.modelAppSecret}"
        return "Basic " + Base64.getEncoder().encodeToString(pair.toByteArray(Charsets.UTF_8))
    }

    // ------------------------------------------------------------------ MaaS 凭证（CLAW 权限检查）

    /**
     * 登录（或续期）后读一次 MaaS 的 Basic 凭证与 base。
     *
     * 账号没开过 MaaS 时回答里没有 `model_auth_info`——这不是失败，只是目录与
     * 对话暂时没得用（额度与签到不受影响）。
     */
    fun fetchMaasInfo(credential: HuaweiCredential, nowMillis: Long): Triple<String, String, String> {
        val url = CLAW_BASE + PERMISSION_PATH
        val signed = HuaweiCrypto.signSdkHmacSha256(
            accessKey = credential.accessKeyId,
            secretKey = credential.secretAccessKey,
            securityToken = credential.securityToken,
            method = "GET",
            url = url,
            body = null,
            extraHeaders = mapOf("content-type" to "application/json"),
            nowMillis = nowMillis,
        )
        val headers = signed.filterKeys { !it.equals("host", ignoreCase = true) }
        val conn = HttpSupport.open(url, "GET", headers, null, 15_000, 30_000)
        val status = conn.responseCode
        val body = if (status in 200..299) HttpSupport.readBody(conn) else ""
        conn.disconnect()
        if (status !in 200..299) return Triple("", "", "")
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return Triple("", "", "")
        val auth = root.objOrNull("subscription")?.objOrNull("model_info")?.objOrNull("model_auth_info")
        val info = root.objOrNull("subscription")?.objOrNull("model_info")
        return Triple(
            auth?.stringOrNull("model_app_key").orEmpty(),
            auth?.stringOrNull("model_app_secret").orEmpty(),
            info?.stringOrNull("model_api_url_base").orEmpty(),
        )
    }

    // ------------------------------------------------------------------ V11 签名请求

    /** 一次 V11 签名请求；`status == 0` 表示没连上。 */
    fun v11Request(
        method: String,
        url: String,
        credential: HuaweiCredential,
        body: String? = null,
        nowMillis: Long,
        readTimeoutMs: Int = 30_000,
    ): CodeArtsApi.Answer {
        val signed = HuaweiCrypto.signV11HmacSha256(
            accessKey = credential.accessKeyId,
            secretKey = credential.secretAccessKey,
            securityToken = credential.securityToken,
            method = method,
            url = url,
            body = body,
            nowMillis = nowMillis,
            region = REGION,
            service = SERVICE,
        )
        return try {
            val conn = HttpSupport.open(url, method, signed, body, 15_000, readTimeoutMs)
            val status = conn.responseCode
            val text = HttpSupport.readBody(conn)
            conn.disconnect()
            CodeArtsApi.Answer(status, text)
        } catch (e: Exception) {
            CodeArtsApi.Answer(0, NetworkErrorText.logText(e, NetworkErrorText.hostOf(url)))
        }
    }

    // ------------------------------------------------------------------ 订阅额度

    /** 订阅解析结果：套餐名 + 未过期桶的总额度/剩余 + 明细（供额度包列表）。 */
    data class Subscription(
        val plan: String,
        /** 未过期桶的总额度；全部过期时为已过期额度之和（让「已用尽」可见）。 */
        val totalLimit: Long,
        val totalRemain: Long,
        val packs: List<QuotaItem>,
    ) {
        val known: Boolean get() = totalLimit > 0 || packs.isNotEmpty()
    }

    /** 一条积分明细。 */
    data class QuotaItem(val name: String, val limit: Long, val used: Long, val remain: Long, val expireAt: Long)

    /**
     * 读订阅：`skus[].quotas[]`（`sku_attr_code=officeace_points`）+ `bonus_skus[]`。
     *
     * `.trial` 结尾的 sku 是体验版、永不过期——到期字段缺失时不猜日期。
     */
    fun fetchSubscription(credential: HuaweiCredential, nowMillis: Long): Subscription {
        val answer = v11Request("GET", SUBSCRIPTION_BASE + SUBSCRIPTION_PATH, credential, nowMillis = nowMillis)
        if (!answer.ok) {
            throw IllegalStateException("订阅查询失败：HTTP ${answer.status}${if (answer.body.isBlank()) "" else "：${answer.body.take(160)}"}")
        }
        val root = runCatching { JsonParser.parseString(answer.body).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("订阅查询失败：响应不是 JSON")
        val packs = ArrayList<QuotaItem>()
        var totalLimit = 0L
        var totalRemain = 0L
        var expiredLimit = 0L
        var plan = ""

        val round = { v: Double -> (v * 100).toLong() / 100.0 }
        fun addQuota(name: String, total: Double, used: Double, expireAt: Long) {
            if (total <= 0) return
            val amount = used.coerceIn(0.0, total)
            val remaining = round(total - amount)
            val expired = expireAt in 1..nowMillis
            val limitL = round(total).toLong()
            val remainL = remaining.toLong()
            if (expired) {
                expiredLimit += limitL
            } else {
                totalLimit += limitL
                totalRemain += remainL
            }
            packs.add(QuotaItem(name, limitL, limitL - remainL, remainL, expireAt))
        }

        for (sku in root.arrayOrNull("skus") ?: JsonArray()) {
            val s = sku.asObjectOrNull() ?: continue
            if (plan.isEmpty()) plan = s.stringOrNull("sku_name").orEmpty()
            val isTrial = s.stringOrNull("sku_code").orEmpty().endsWith(".trial")
            for (q in s.arrayOrNull("quotas") ?: JsonArray()) {
                val rec = q.asObjectOrNull() ?: continue
                if (rec.stringOrNull("sku_attr_code") != "officeace_points") continue
                val total = rec.get("sku_value")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
                val used = rec.get("current_value")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
                val expireAt = if (isTrial) 0L else HuaweiCredential.parseVendorDate(rec.stringOrNull("expired_time").orEmpty()) ?: 0L
                addQuota(s.stringOrNull("sku_name").orEmpty().ifEmpty { "套餐" }, total, used, expireAt)
            }
        }
        for (bonus in root.arrayOrNull("bonus_skus") ?: JsonArray()) {
            val b = bonus.asObjectOrNull() ?: continue
            val points = b.get("points")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
            if (points <= 0) continue
            val used = b.get("current_value")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
            val expireAt = HuaweiCredential.parseVendorDate(b.stringOrNull("expired_time").orEmpty()) ?: 0L
            addQuota(b.stringOrNull("activity_name").orEmpty().ifEmpty { "活动奖励" }, points, used, expireAt)
        }
        val limit = if (totalLimit > 0) totalLimit else expiredLimit
        val remain = if (totalLimit > 0) totalRemain else 0L
        return Subscription(plan, limit, remain, packs)
    }

    /** 订阅读数证明积分已用尽时返回描述，否则 null（读失败也返回 null——没证据不下结论）。 */
    fun spentCreditsDescription(credential: HuaweiCredential, nowMillis: Long): String? {
        val sub = try {
            fetchSubscription(credential, nowMillis)
        } catch (e: Exception) {
            return null
        }
        if (!sub.known || sub.totalLimit <= 0) return null
        return if (sub.totalRemain <= 0) "${sub.totalRemain}/${sub.totalLimit}" else null
    }

    // ------------------------------------------------------------------ 每日签到

    /** 未开套餐的账号签不了到：给用户指路（去客户端免费开「个人体验版」），不当失败重试。 */
    private const val NO_PACKAGE_MESSAGE =
        "这个账号没有已开通的套餐（OfficeAce.11020604 未订购套餐），所以不能签到。" +
            "请先在 OfficeAce 客户端的套餐页免费开通「个人体验版」（¥0），再回来点「立即签到」。"

    fun dailyCheckin(credential: HuaweiCredential, nowMillis: Long): ProviderActionResultLike {
        val answer = v11Request("POST", SUBSCRIPTION_BASE + BONUS_CLAIM_PATH, credential, nowMillis = nowMillis)
        if (answer.status == 0) {
            return ProviderActionResultLike(ok = false, message = "签到请求未发出：${answer.body.take(120)}")
        }
        if (answer.status !in 200..299) {
            val root = runCatching { JsonParser.parseString(answer.body).asJsonObject }.getOrNull()
            val code = root?.stringOrNull("error_code").orEmpty()
            val message = root?.stringOrNull("error_msg").orEmpty()
            if (code == "OfficeAce.11020604" || message == "未订购套餐") {
                return ProviderActionResultLike(ok = false, message = NO_PACKAGE_MESSAGE)
            }
            return ProviderActionResultLike(
                ok = false,
                message = "签到失败：HTTP ${answer.status}${if (answer.body.isBlank()) "" else "：${answer.body.take(160)}"}",
            )
        }
        if (answer.body.isBlank()) return ProviderActionResultLike(ok = true, message = "已领取")
        val root = runCatching { JsonParser.parseString(answer.body).asJsonObject }.getOrNull()
            ?: return ProviderActionResultLike(ok = true, message = "已领取（响应无法解析）")
        val skus = root.arrayOrNull("bonus_skus")?.mapNotNull { it.asObjectOrNull() } ?: emptyList()
        if (skus.isEmpty()) return ProviderActionResultLike(ok = true, message = "今日已领取")
        val parts = skus.map {
            "${it.stringOrNull("activity_name").orEmpty().ifEmpty { "活动奖励" }} +${it.get("points")?.takeIf { p -> p.isJsonPrimitive }?.asLong ?: 0}"
        }
        return ProviderActionResultLike(ok = true, message = parts.joinToString("；"))
    }

    // ------------------------------------------------------------------ 模型目录

    /** 计费倍率表：模型名 → 系数。读不到返回空表（目录不启用白名单）。 */
    fun fetchRates(credential: HuaweiCredential, nowMillis: Long): Map<String, Double> {
        val answer = v11Request("GET", SUBSCRIPTION_BASE + RATES_PATH, credential, nowMillis = nowMillis)
        if (!answer.ok) return emptyMap()
        val root = runCatching { JsonParser.parseString(answer.body) }.getOrNull() ?: return emptyMap()
        val rows: JsonArray = when {
            root.isJsonArray -> root.asJsonArray
            root.asJsonObject.arrayOrNull("models") != null -> root.asJsonObject.arrayOrNull("models")!!
            root.asJsonObject.arrayOrNull("data") != null -> root.asJsonObject.arrayOrNull("data")!!
            root.asJsonObject.arrayOrNull("rates") != null -> root.asJsonObject.arrayOrNull("rates")!!
            else -> return emptyMap()
        }
        val map = LinkedHashMap<String, Double>()
        for (row in rows) {
            val rec = row.asObjectOrNull() ?: continue
            val name = (rec.firstString("model_name", "modelName", "model", "name")).trim()
            val rate = rec.get("cost_coefficient")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?: rec.get("costCoefficient")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?: rec.get("rate")?.takeIf { it.isJsonPrimitive }?.asDouble
                ?: continue
            if (name.isNotEmpty()) map[name] = rate
        }
        return map
    }

    /** MaaS 目录：`GET {maas}/v2/models`（Basic），乘上倍率做展示名。 */
    fun fetchCatalog(credential: HuaweiCredential, nowMillis: Long): List<Pair<String, Double?>> {
        val url = maasBaseOf(credential) + MODELS_PATH
        val conn = HttpSupport.open(
            url, "GET",
            mapOf("Accept" to "application/json", "Authorization" to basicAuthorization(credential)),
            null, 15_000, 30_000,
        )
        val status = conn.responseCode
        val body = if (status in 200..299) HttpSupport.readBody(conn) else ""
        conn.disconnect()
        if (status !in 200..299) {
            throw IllegalStateException("目录读取失败：HTTP $status")
        }
        val root = runCatching { JsonParser.parseString(body) }.getOrNull()
            ?: throw IllegalStateException("目录响应不是 JSON")
        val rows: JsonArray = when {
            root.isJsonArray -> root.asJsonArray
            root.asJsonObject.arrayOrNull("data") != null -> root.asJsonObject.arrayOrNull("data")!!
            else -> return emptyList()
        }
        val rates = fetchRates(credential, nowMillis)
        val out = ArrayList<Pair<String, Double?>>()
        for (row in rows) {
            val id = when {
                row.isJsonPrimitive -> row.asString.trim()
                row.isJsonObject -> row.asJsonObject.stringOrNull("id").orEmpty().trim()
                else -> ""
            }
            if (id.isEmpty() || UNAVAILABLE_IDS.contains(id)) continue
            // 倍率表非空时它是白名单：目录里不在表上的 id 实际调不通，不列。
            val rate = if (rates.isNotEmpty()) rates[id] ?: continue else null
            out.add(id to rate)
        }
        return out
    }
}
