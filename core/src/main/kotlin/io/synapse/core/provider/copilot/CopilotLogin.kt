package io.synapse.core.provider.copilot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.stringOrNull

/**
 * GitHub Copilot 的官方 OAuth 设备流登录。
 *
 * ## 链路
 *
 * ```text
 * 1. POST https://github.com/login/device/code       → device_code + user_code + verification_uri
 * 2. 用户在浏览器打开 verification_uri 并输入 user_code
 * 3. POST https://github.com/login/oauth/access_token → GitHub user token（长期）
 * 4. GET  https://api.github.com/copilot_internal/v2/token → Copilot token（约 30 分钟）
 * ```
 *
 * ## GitHub 不返回 `verification_uri_complete`
 *
 * 实测设备码接口只给 `verification_uri`（`https://github.com/login/device`），既没有
 * `verification_uri_complete`，`?user_code=` 也不会预填输入框。所以 [DeviceAuthTicket.userCode]
 * 必须带出去 —— 由界面复制到剪贴板并挂到通知栏，用户才知道该输什么码。
 *
 * ## `state` 里存的是 `device_code`
 *
 * 我方 [DeviceAuthTicket.state] 是「后续轮询的凭据」，正好对应 `device_code`。
 * 网关不需要保存任何额外状态，进程重启后拿着 state 仍能继续轮询。
 */
internal class CopilotLogin(
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
    /** GitHub 网页端点基址（测试注入本地假服务时改这里）。 */
    private val githubBaseUrl: String = CopilotProvider.GITHUB_BASE_URL,
    /** GitHub API 基址（读登录名用）。 */
    private val apiBaseUrl: String = CopilotProvider.GITHUB_API_URL,
    /** Copilot token 兑换端点。 */
    private val copilotTokenUrl: String = CopilotProvider.COPILOT_TOKEN_URL,
) {

    /** 第一步：申请设备码，返回授权页 + 轮询凭据 + 需要用户输入的授权码。 */
    fun start(): DeviceAuthTicket {
        val body = JsonObject().apply {
            addProperty("client_id", CopilotProvider.CLIENT_ID)
            addProperty("scope", "read:user")
        }.toString()
        val (status, text) = try {
            postJson("$githubBaseUrl/login/device/code", body)
        } catch (e: Exception) {
            throw IllegalStateException("GitHub 设备授权请求失败：${NetworkErrorText.describe(e, "github.com")}")
        }
        if (status !in 200..299) {
            throw IllegalStateException("GitHub 设备授权失败（HTTP $status）：${text.take(160)}")
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("GitHub 设备授权响应不是合法 JSON")
        val deviceCode = payload.stringOrNull("device_code").orEmpty().trim()
        val userCode = payload.stringOrNull("user_code").orEmpty().trim()
        val uri = payload.stringOrNull("verification_uri").orEmpty().trim()
            .ifEmpty { CopilotProvider.DEVICE_VERIFY_FALLBACK }
        if (deviceCode.isEmpty() || userCode.isEmpty()) {
            throw IllegalStateException("GitHub 设备授权响应缺少 device_code 或 user_code")
        }
        hooks.onLog("GitHub Copilot 设备授权已发起：请在浏览器打开授权页并输入授权码 $userCode")
        return DeviceAuthTicket(loginUrl = uri, state = deviceCode, userCode = userCode)
    }

    /** 第三步 + 第四步：轮询一次；成功时顺手换 Copilot token 并读 GitHub 登录名。 */
    fun poll(deviceCode: String): DeviceAuthPoll {
        if (deviceCode.isBlank()) return DeviceAuthPoll.Failed("GitHub Copilot 登录流程已失效，请重新发起登录")
        val body = JsonObject().apply {
            addProperty("client_id", CopilotProvider.CLIENT_ID)
            addProperty("device_code", deviceCode)
            addProperty("grant_type", CopilotProvider.GRANT_DEVICE)
        }.toString()
        val (status, text) = try {
            postJson("$githubBaseUrl/login/oauth/access_token", body)
        } catch (e: Exception) {
            // 单次网络抖动不算失败：继续轮询（与上游参照实现一致）
            hooks.onLog("GitHub Copilot 轮询异常：${NetworkErrorText.logText(e, "github.com")}")
            return DeviceAuthPoll.Pending
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return DeviceAuthPoll.Failed("GitHub 轮询返回非 JSON（HTTP $status）")
        val accessToken = payload.stringOrNull("access_token").orEmpty().trim()
        if (accessToken.isEmpty()) {
            val error = payload.stringOrNull("error").orEmpty().trim()
            return when (error) {
                // 还没确认 / 请求太快：都只是「继续等」
                "", "authorization_pending", "slow_down" -> DeviceAuthPoll.Pending
                "expired_token" -> DeviceAuthPoll.Failed("GitHub 登录超时（授权码已过期），请重新发起登录")
                "access_denied" -> DeviceAuthPoll.Failed("GitHub 登录被拒绝（在授权页取消了）")
                else -> DeviceAuthPoll.Failed("GitHub 拒绝了设备授权：$error")
            }
        }
        val user = fetchUser(accessToken)
        val exchanged = exchangeCopilotToken(accessToken, copilotTokenUrl, nowMillis)
        if (exchanged.token.isEmpty()) {
            return DeviceAuthPoll.Failed(
                "GitHub 授权成功，但换不到 Copilot token：这个账号没有 Copilot 订阅（或未在组织里启用）。",
            )
        }
        val login = user.first
        val uid = login.ifEmpty { user.second }.ifEmpty { "github-" + accessToken.takeLast(12) }
        val credential = CopilotCredential(
            githubToken = accessToken,
            copilotToken = exchanged.token,
            expiresAt = exchanged.expiresAt,
            login = login,
        )
        return DeviceAuthPoll.Success(
            ProviderAccount(
                providerId = CopilotProvider.ID,
                uid = uid,
                nickname = login.ifEmpty { "GitHub Copilot" },
                secret = credential.toSecret(),
            ),
        )
    }

    /** 读 GitHub 登录名与数字 id（失败返回空串，不阻塞登录）。 */
    private fun fetchUser(githubToken: String): Pair<String, String> {
        val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to CopilotProvider.USER_AGENT,
            "Authorization" to "Bearer $githubToken",
        )
        val (status, text) = try {
            get("$apiBaseUrl/user", headers)
        } catch (_: Exception) {
            return "" to ""
        }
        if (status !in 200..299) return "" to ""
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return "" to ""
        val login = payload.stringOrNull("login").orEmpty().trim()
        val id = payload.get("id")?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asString }.getOrNull() }.orEmpty().trim()
        return login to id
    }

    private fun postJson(url: String, body: String): Pair<Int, String> {
        val headers = mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "User-Agent" to CopilotProvider.USER_AGENT,
        )
        val conn = HttpSupport.open(
            url = url,
            method = "POST",
            headers = headers,
            body = body,
            connectTimeoutMs = CopilotProvider.CONNECT_TIMEOUT_MS,
            readTimeoutMs = CopilotProvider.READ_TIMEOUT_MS,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun get(url: String, headers: Map<String, String>): Pair<Int, String> {
        val conn = HttpSupport.open(
            url = url,
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = CopilotProvider.CONNECT_TIMEOUT_MS,
            readTimeoutMs = CopilotProvider.READ_TIMEOUT_MS,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }
}
