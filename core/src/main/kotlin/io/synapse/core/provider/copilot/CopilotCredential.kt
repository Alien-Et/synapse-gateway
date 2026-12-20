package io.synapse.core.provider.copilot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.firstString
import io.synapse.core.util.stringOrNull
import java.util.Locale

/**
 * GitHub Copilot 凭证的唯一形态与解析规则。
 *
 * ## 为什么是**两层令牌**
 *
 * - `githubToken`（长期）：GitHub 官方 OAuth 设备流拿到的 user token，用来换 Copilot token；
 * - `copilotToken`（短期，约 30 分钟）：真正打在 `api.githubcopilot.com` 上的 Bearer。
 *
 * 账号池里 `refresh` 存 GitHub token、`access` 存 Copilot token，对应本数据类的
 * [githubToken] 与 [copilotToken]。两个都要存：只存短期 token 半小时后就没法续期。
 *
 * ## 兼容粘贴导入
 *
 * 解析同时认本模块写出的扁平字段（`githubToken` / `copilotToken` / `expiresAt` / `login`）
 * 与上游适配器口径的短名（`refresh` / `access` / `token` / `expires` / `githubLogin`），
 * 用户从别处导出的凭证 JSON 可以直接粘进来。
 */
internal data class CopilotCredential(
    /** GitHub user token（长期，用来换 Copilot token）。 */
    val githubToken: String,
    /** Copilot 短期 token（转发时用）。 */
    val copilotToken: String,
    /** Copilot token 到期时刻（毫秒时间戳）；0 表示未知。 */
    val expiresAt: Long,
    /** GitHub 登录名（账号展示名与 uid 来源）。 */
    val login: String,
) {
    /** Copilot token 是否仍在 [skewMillis] 之后才过期。 */
    fun copilotTokenFresh(nowMillis: Long, skewMillis: Long = 0L): Boolean =
        copilotToken.isNotEmpty() && expiresAt > nowMillis + skewMillis
}

internal fun parseCopilotCredential(secret: String): CopilotCredential? {
    val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull() ?: return null
    val github = obj.firstString("githubToken", "github_token", "refresh")
    if (github.isEmpty()) return null
    return CopilotCredential(
        githubToken = github,
        copilotToken = obj.firstString("copilotToken", "copilot_token", "access", "token"),
        expiresAt = parseExpiresMillis(obj),
        login = obj.firstString("login", "githubLogin", "github_login", "name"),
    )
}

internal fun CopilotCredential.toSecret(): String = JsonObject().apply {
    addProperty("githubToken", githubToken)
    addProperty("copilotToken", copilotToken)
    addProperty("expiresAt", expiresAt)
    if (login.isNotEmpty()) addProperty("login", login)
}.toString()

/** 读 `expiresAt` / `expires`：秒级与毫秒级数字、纯数字字符串都要认。 */
private fun parseExpiresMillis(obj: JsonObject): Long {
    val element = obj.get("expiresAt") ?: obj.get("expires") ?: obj.get("expires_at") ?: return 0L
    if (!element.isJsonPrimitive) return 0L
    val primitive = element.asJsonPrimitive
    val raw: Long = when {
        primitive.isNumber -> primitive.asLong
        primitive.isString -> primitive.asString.trim().toLongOrNull() ?: return 0L
        else -> return 0L
    }
    if (raw <= 0L) return 0L
    // 10 位是秒级（GitHub 的 expires_at），13 位是毫秒级（本模块落盘形态）
    return if (raw < 10_000_000_000L) raw * 1000L else raw
}

/** 一次 Copilot token 兑换的结果。 */
internal data class CopilotExchangeResult(
    val token: String = "",
    /** 到期时刻（毫秒）；0 表示没换到。 */
    val expiresAt: Long = 0L,
    /** 上游 HTTP 状态（0 表示网络层失败）。 */
    val status: Int = 0,
    /** 403/429 风控冷却时长（毫秒）；0 表示不需要冷却。 */
    val retryAfterMs: Long = 0L,
    /** 401：GitHub token 本身已失效，只能重新登录。 */
    val needsSignIn: Boolean = false,
)

/**
 * 用 GitHub user token 换 Copilot 短期 token：`GET api.github.com/copilot_internal/v2/token`。
 *
 * 非 2xx 时解析 `Retry-After` / `X-Ratelimit-Reset` 与错误体，算出该冷却多久
 * （对齐 magpie `copilot_tos.go`）：避免 token 被吊销或账号被风控后按请求频率轰炸 GitHub。
 */
internal fun exchangeCopilotToken(
    githubToken: String,
    copilotTokenUrl: String = CopilotProvider.COPILOT_TOKEN_URL,
    nowMillis: () -> Long = System::currentTimeMillis,
): CopilotExchangeResult {
    val headers = mapOf(
        "Accept" to "application/json",
        "User-Agent" to CopilotProvider.USER_AGENT,
        "Editor-Version" to CopilotProvider.EDITOR_VERSION,
        "Editor-Plugin-Version" to CopilotProvider.PLUGIN_VERSION,
        "Authorization" to "Bearer $githubToken",
    )
    val conn = try {
        HttpSupport.open(
            url = copilotTokenUrl,
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = CopilotProvider.CONNECT_TIMEOUT_MS,
            readTimeoutMs = CopilotProvider.READ_TIMEOUT_MS,
        )
    } catch (_: Exception) {
        return CopilotExchangeResult(status = 0)
    }
    return try {
        val status = conn.responseCode
        val body = HttpSupport.readBody(conn)
        if (status !in 200..299) {
            val cooldown = parseExchangeCooldownMs(
                status = status,
                retryAfterHeader = conn.getHeaderField("Retry-After"),
                rateResetHeader = conn.getHeaderField("X-Ratelimit-Reset"),
                errorBody = body,
                nowMs = nowMillis(),
            )
            return CopilotExchangeResult(
                status = status,
                retryAfterMs = cooldown,
                needsSignIn = status == 401,
            )
        }
        val payload = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return CopilotExchangeResult(status = status)
        val token = payload.stringOrNull("token").orEmpty().trim()
        if (token.isEmpty()) return CopilotExchangeResult(status = status)
        val expSec = payload.get("expires_at")?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
        // 上游不给 expires_at 时按 25 分钟保守估计（实测 token 约 30 分钟）
        val expiresAt = if (expSec > 0L) expSec * 1000L else nowMillis() + 25L * 60L * 1000L
        CopilotExchangeResult(token = token, expiresAt = expiresAt, status = status)
    } catch (_: Exception) {
        CopilotExchangeResult(status = 0)
    } finally {
        runCatching { conn.disconnect() }
    }
}

/**
 * 兑换失败时的冷却时长：403 / 429 按响应头与错误体判，其它状态不冷却（返回 0）。
 *
 * - 403 含 terms/policy/suspended/abusive/disabled/no_copilot → 1 小时（账号被风控，重试无用）；
 * - 其它 403 → 5 分钟；429 → 2 分钟；
 * - 有 `Retry-After` / `X-Ratelimit-Reset` 时优先按它们算（上限 24 小时）。
 */
internal fun parseExchangeCooldownMs(
    status: Int,
    retryAfterHeader: String?,
    rateResetHeader: String?,
    errorBody: String,
    nowMs: Long,
): Long {
    if (status != 403 && status != 429) return 0L
    retryAfterHeader?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.let { secs ->
        if (secs > 0L) return minOf(24L * 3_600_000L, secs * 1000L)
    }
    rateResetHeader?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.let { resetEpochSec ->
        val delta = resetEpochSec * 1000L - nowMs
        if (delta > 0L) return minOf(24L * 3_600_000L, delta)
    }
    val lower = errorBody.lowercase(Locale.ROOT)
    if (status == 403 && listOf("terms", "policy", "suspended", "abusive", "disabled", "no_copilot")
            .any { lower.contains(it) }
    ) {
        return 3_600_000L
    }
    return if (status == 403) 5L * 60_000L else 2L * 60_000L
}
