package io.synapse.core.provider.zcode

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.firstString
import io.synapse.core.util.stringOrNull

/**
 * ZCode 凭证的唯一形态。
 *
 * ## 两种 Key 形态，必须分开存
 *
 * 上游给的不是「一把 Key」，而是**两条完全不同的取 Key 路线**：
 *
 * 1. **静态 Key**（`<id>.<secret>`）—— 项目里 `zcode-api-key` 那条记录，`/copy/{id}` 能读出
 *    `secretKey`。Z.ai 国际站与 BigModel 的多数账号走这条。它长期有效，`refreshAccount` 不必管它。
 * 2. **短期 PAT**（Project Access Token）—— BigModel 自 2025-12-03 关闭了 `/copy/{id}`
 *    （一律 403），只能改走 `POST /api_keys/{id}/access_tokens` 换一张**短期**令牌
 *    （默认 1 小时）。它有寿命，必须在 [io.synapse.core.provider.zcode.ZCodeProvider.refreshAccount]
 *    里提前续换。
 *
 * 所以凭证里既要存「当前能用的 Key」（[key]），也要存**续换 PAT 所需的定位信息**
 * （[patOrigin] / [patOrg] / [patProject] / [patApiKeyId] / [bizToken]）。
 * [patApiKeyId] 非空即代表这是 PAT 账号 —— 判据只用一个字段，不做「猜」。
 *
 * ## [bizToken] 为什么要单独存
 *
 * 换 PAT 的接口要的是**业务登录令牌**（Z.ai 走一次 `/api/auth/z/login` 换来的
 * `access_token`，BigModel 直接用会话 token），不是那张会过期的 PAT。
 * 业务令牌本身长期有效，所以它跟着凭证落盘，PAT 到期时不必让用户重新登录。
 *
 * ## [jwt] 为什么也留着
 *
 * ZCode 送的额度（夜晚赠送 / Start Plan / Trust Build）挂在**会话 JWT** 上，
 * 走 `zcode.z.ai` 的 gift 通道，和 API Key 那条账本互不相通。
 * 本期不接 gift，但 JWT 先存下来 —— 重新登录才能拿到它，丢了就得再扫一次码。
 */
internal data class ZCodeCredential(
    /** 当前可用的上游 Key：静态 `<id>.<secret>`，或一张短期 PAT。 */
    val key: String,
    /** Anthropic Messages 基址（登录时探测过可达性，见 [ZCodeApi.pickReachableBase]）。 */
    val base: String,
    /** 业务站点：`zai`（国际站 api.z.ai）或 `bigmodel`（国内 open.bigmodel.cn）。 */
    val site: String,
    /** 会话 JWT（gift 通道用；本期不消费，但要保住）。 */
    val jwt: String = "",
    /** 设备号（UUID）：打 `zcode.z.ai` 必须带 `X-Device-Mid`，且 PAT 续换要用同一台设备身份。 */
    val device: String = "",
    /** 上游用户 id。 */
    val uid: String = "",
    /** 账号显示名（已清洗 `@phone.local` 后缀）。 */
    val account: String = "",
    /** 套餐名（`GLM Coding Plan` 之类；空串表示没查到或没订阅）。 */
    val plan: String = "",
    /** PAT 定位：业务站点根（`https://api.z.ai` / `https://bigmodel.cn`）。 */
    val patOrigin: String = "",
    val patOrg: String = "",
    val patProject: String = "",
    /** 非空即代表这是 PAT 账号（见类注释）。 */
    val patApiKeyId: String = "",
    /** 换 PAT 用的业务登录令牌（不带 `Bearer ` 前缀）。 */
    val bizToken: String = "",
    /** 当前 PAT 的到期毫秒；0 表示不是 PAT 账号或上游没给。 */
    val patExpiresAt: Long = 0L,
) {
    /** 是否走短期 PAT（需要续换）。 */
    val isPat: Boolean get() = patApiKeyId.isNotEmpty() && bizToken.isNotEmpty()

    /** PAT 是否已在 [skewSeconds] 秒内到期（静态 Key 永远返回 false）。 */
    fun expiresWithin(skewSeconds: Long, nowMillis: Long): Boolean {
        if (!isPat || patExpiresAt <= 0L) return false
        return patExpiresAt - nowMillis <= skewSeconds * 1000L
    }

    fun withKey(newKey: String, expiresAt: Long): ZCodeCredential =
        copy(key = newKey, patExpiresAt = if (isPat) expiresAt else 0L)
}

internal fun parseZCodeCredential(secret: String): ZCodeCredential? {
    val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull() ?: return null
    val key = obj.firstString("key", "access", "token")
    if (key.isEmpty()) return null
    val site = obj.firstString("site").ifEmpty { ZCodeApi.SITE_ZAI }
    return ZCodeCredential(
        key = key,
        base = obj.firstString("base").ifEmpty { ZCodeApi.baseOf(site) },
        site = site,
        jwt = obj.firstString("jwt"),
        device = obj.firstString("device"),
        uid = obj.firstString("uid"),
        account = obj.firstString("account"),
        plan = obj.firstString("plan"),
        patOrigin = obj.firstString("patOrigin"),
        patOrg = obj.firstString("patOrg"),
        patProject = obj.firstString("patProject"),
        patApiKeyId = obj.firstString("patApiKeyId"),
        bizToken = obj.firstString("bizToken"),
        patExpiresAt = obj.get("patExpiresAt")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asLong }.getOrNull()
        } ?: 0L,
    )
}

internal fun ZCodeCredential.toSecret(): String = JsonObject().apply {
    addProperty("key", key)
    addProperty("base", base)
    addProperty("site", site)
    if (jwt.isNotEmpty()) addProperty("jwt", jwt)
    if (device.isNotEmpty()) addProperty("device", device)
    if (uid.isNotEmpty()) addProperty("uid", uid)
    if (account.isNotEmpty()) addProperty("account", account)
    if (plan.isNotEmpty()) addProperty("plan", plan)
    if (patOrigin.isNotEmpty()) addProperty("patOrigin", patOrigin)
    if (patOrg.isNotEmpty()) addProperty("patOrg", patOrg)
    if (patProject.isNotEmpty()) addProperty("patProject", patProject)
    if (patApiKeyId.isNotEmpty()) addProperty("patApiKeyId", patApiKeyId)
    if (bizToken.isNotEmpty()) addProperty("bizToken", bizToken)
    if (patExpiresAt > 0L) addProperty("patExpiresAt", patExpiresAt)
}.toString()

/** 从 JWT 的 payload 里读一个 claim（只用于取显示名/过期时间，不参与鉴权）。 */
internal fun zcodeJwtClaim(token: String, key: String): String {
    val payload = token.split('.').getOrNull(1) ?: return ""
    val json = runCatching {
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        String(java.util.Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
    }.getOrNull() ?: return ""
    val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return ""
    return obj.stringOrNull(key).orEmpty()
}
