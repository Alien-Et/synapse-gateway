package io.synapse.core.provider.minimax

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.firstString
import io.synapse.core.util.stringOrNull

/**
 * MiniMax Code 凭证的唯一形态。
 *
 * ## 为什么 `refresh_token` 必须小心对待
 *
 * 上游的 refresh_token 是**一次性**的：同一个 refresh_token 用第二次会回
 * `invalid_grant` 并把账号登出。所以：
 *
 * 1. 刷新必须串行（[MiniMaxProvider.refreshAccount] 的锁）；
 * 2. 刷新成功后必须**立刻落盘**（[io.synapse.core.provider.ProviderHooks.onAccountUpdated]），
 *    否则进程被杀 = 新 token 丢了、旧 token 已作废 = 账号永久失效。
 *
 * ## 字段
 *
 * - [accessToken]：Bearer，打在 `agent.minimax.cn` 的 Messages 端点上；
 * - [refreshToken]：一次性；
 * - [expiresAt]：access_token 到期毫秒；
 * - [userId]：上游真实 `realUserID`（签到必须以它作 user_id，不能用 JWT sub 猜）。
 */
internal data class MiniMaxCredential(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val userId: String,
    val displayName: String,
) {
    fun expiresWithin(skewSeconds: Long, nowMillis: Long): Boolean {
        if (expiresAt <= 0) return false
        return expiresAt - nowMillis <= skewSeconds * 1000
    }
}

internal fun parseMiniMaxCredential(secret: String): MiniMaxCredential? {
    val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull() ?: return null
    val access = obj.firstString("accessToken", "access_token", "access", "token")
    if (access.isEmpty()) return null
    return MiniMaxCredential(
        accessToken = access,
        refreshToken = obj.firstString("refreshToken", "refresh_token", "refresh"),
        expiresAt = obj.get("expiresAt")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asLong }.getOrNull()
        }?.let { if (it in 1..9_999_999_999L) it * 1000L else it } ?: 0L,
        userId = obj.firstString("userId", "user_id", "realUserID", "uid"),
        displayName = obj.firstString("displayName", "display_name", "name", "email"),
    )
}

internal fun MiniMaxCredential.toSecret(): String = JsonObject().apply {
    addProperty("accessToken", accessToken)
    addProperty("refreshToken", refreshToken)
    addProperty("expiresAt", expiresAt)
    if (userId.isNotEmpty()) addProperty("userId", userId)
    if (displayName.isNotEmpty()) addProperty("displayName", displayName)
}.toString()

/** 从 JWT 里取某个 claim（只用来给账号起显示名，不参与鉴权）。 */
internal fun jwtClaimOf(token: String, key: String): String {
    val payload = token.split('.').getOrNull(1) ?: return ""
    val json = runCatching {
        // JWT 的 payload 是 base64url 且**去掉了尾部 padding**：先补齐再用 URL 解码器
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        String(java.util.Base64.getUrlDecoder().decode(padded), Charsets.UTF_8)
    }.getOrNull() ?: return ""
    val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return ""
    return obj.stringOrNull(key).orEmpty()
}
