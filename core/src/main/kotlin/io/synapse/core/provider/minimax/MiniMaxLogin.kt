package io.synapse.core.provider.minimax

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * MiniMax Code 的 OAuth 设备流登录（PKCE S256，client `mcode-public`）。
 *
 * ## 链路
 *
 * ```text
 * 1. POST {account}/oauth2/device/code  （form）
 *    client_id / scope=agent.default / audience=agent-backend / code_challenge / S256
 *    → user_code / device_code / verification_uri / expires_in / interval
 * 2. 用户在浏览器确认 user_code
 * 3. POST {account}/oauth2/token       （form）
 *    grant_type=urn:ietf:params:oauth:grant-type:device_code / device_code / client_id / code_verifier
 *    → access_token / refresh_token / expires_in
 * ```
 *
 * ## 两个上游变体
 *
 * - **标准变体**：返回 `device_code`，轮询带 `device_code`；
 * - **byUser 变体**：只返回 `user_code` 与 `expired_in`（没有 device_code），轮询改带 `user_code`。
 *   实测国内站两种都出现过，所以 [Flow.pollByUser] 显式记下走哪条。
 *
 * ## `state` 里存什么
 *
 * 轮询需要 `device_code`（或 user_code）**加** PKCE `code_verifier`，所以 state 存
 * `device_code|code_verifier|pollByUser` 三段 —— 网关重启后拿着 state 仍能继续轮询，
 * 不需要任何服务端状态。
 */
internal class MiniMaxLogin(
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
    /** 账号站点基址（`https://account.minimax.cn`）；测试注入本地假服务时改这里。 */
    private val accountBaseUrl: String = MiniMaxProvider.ACCOUNT,
) {

    /** 一个进行中的设备流。 */
    private data class Flow(
        val deviceCode: String,
        val userCode: String,
        val verifier: String,
        val pollByUser: Boolean,
        val deadline: Long,
        val intervalMs: Long,
    ) {
        fun toState(): String = listOf(
            deviceCode,
            verifier,
            if (pollByUser) "1" else "0",
        ).joinToString("|")

        companion object {
            fun parse(raw: String): Flow? {
                val parts = raw.split('|')
                if (parts.size != 3) return null
                return Flow(
                    deviceCode = parts[0],
                    userCode = parts[0],
                    verifier = parts[1],
                    pollByUser = parts[2] == "1",
                    // deadline 由轮询时的服务端判据负责（expired_token）；这里只做兜底
                    deadline = Long.MAX_VALUE,
                    intervalMs = 0L,
                )
            }
        }
    }

    fun start(): DeviceAuthTicket {
        val verifier = newVerifier()
        val challenge = sha256Base64Url(verifier)
        val form = form(
            "client_id" to MiniMaxProvider.CLIENT_ID,
            "scope" to MiniMaxProvider.SCOPE,
            "audience" to MiniMaxProvider.AUDIENCE,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
        )
        val (status, text) = try {
            postForm("$accountBaseUrl/oauth2/device/code", form)
        } catch (e: Exception) {
            throw IllegalStateException("MiniMax 设备授权请求失败：${NetworkErrorText.describe(e, "minimax.cn")}")
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("MiniMax 设备码返回非 JSON（HTTP $status）：${text.take(160)}")
        val error = payload.stringOrNull("error").orEmpty()
        if (status !in 200..399 || error.isNotEmpty()) {
            throw IllegalStateException(
                "MiniMax 设备码申请失败（HTTP $status）：${error.ifEmpty { text.take(160) }}",
            )
        }
        val userCode = payload.stringOrNull("user_code").orEmpty().trim()
        val deviceCode = payload.stringOrNull("device_code").orEmpty().trim()
        // 实测上游会给 verification_uri_complete（码已预填），优先用它：用户少一步输入。
        val uri = payload.stringOrNull("verification_uri_complete").orEmpty().trim()
            .ifEmpty { payload.stringOrNull("verification_uri").orEmpty().trim() }
            .ifEmpty { payload.stringOrNull("verification_url").orEmpty().trim() }
        val expiresIn = payload.longOrNull("expires_in") ?: 0L
        val expiredIn = payload.longOrNull("expired_in") ?: 0L
        // byUser 变体：没有 device_code，只有 user_code，且用 expired_in 表示有效期
        val pollByUser = deviceCode.isEmpty() && userCode.isNotEmpty() && expiredIn > 0L
        if (userCode.isEmpty() || uri.isEmpty() || (deviceCode.isEmpty() && !pollByUser)) {
            throw IllegalStateException("MiniMax 设备码返回不完整：${text.take(200)}")
        }
        val flow = Flow(
            deviceCode = if (pollByUser) userCode else deviceCode,
            userCode = userCode,
            verifier = verifier,
            pollByUser = pollByUser,
            deadline = nowMillis() + deadlineSeconds(expiresIn, expiredIn) * 1000L,
            intervalMs = pollIntervalMs(pollByUser, payload.longOrNull("interval") ?: 0L),
        )
        hooks.onLog("MiniMax 设备授权已发起：请在浏览器打开授权页并输入授权码 $userCode")
        return DeviceAuthTicket(loginUrl = uri, state = flow.toState(), userCode = userCode)
    }

    fun poll(state: String): DeviceAuthPoll {
        val flow = Flow.parse(state)
            ?: return DeviceAuthPoll.Failed("MiniMax 登录流程已失效，请重新发起登录")
        val form = if (flow.pollByUser) {
            form(
                "grant_type" to MiniMaxProvider.GRANT_DEVICE,
                "user_code" to flow.userCode,
                "client_id" to MiniMaxProvider.CLIENT_ID,
                "code_verifier" to flow.verifier,
            )
        } else {
            form(
                "grant_type" to MiniMaxProvider.GRANT_DEVICE,
                "device_code" to flow.deviceCode,
                "client_id" to MiniMaxProvider.CLIENT_ID,
                "code_verifier" to flow.verifier,
            )
        }
        val (status, text) = try {
            postForm("$accountBaseUrl/oauth2/token", form)
        } catch (e: Exception) {
            // 单次网络抖动不算失败
            hooks.onLog("MiniMax 轮询异常：${NetworkErrorText.logText(e, "minimax.cn")}")
            return DeviceAuthPoll.Pending
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
        if (payload == null) {
            return if (status >= 400 && status != 408 && status != 429 && status < 500) {
                DeviceAuthPoll.Failed("MiniMax 授权失败（HTTP $status）")
            } else {
                DeviceAuthPoll.Pending
            }
        }
        val access = payload.stringOrNull("access_token").orEmpty().trim()
        val error = payload.stringOrNull("error").orEmpty().trim()
        if (access.isEmpty() || error.isNotEmpty()) {
            return when (error) {
                "authorization_pending", "pending" -> DeviceAuthPoll.Pending
                "slow_down" -> DeviceAuthPoll.Pending
                "access_denied" -> DeviceAuthPoll.Failed("MiniMax 授权被拒绝（在授权页取消了）")
                "expired_token" -> DeviceAuthPoll.Failed("MiniMax 登录码已过期，请重新发起")
                "" -> when (payload.stringOrNull("status").orEmpty()) {
                    "pending", "authorization_pending" -> DeviceAuthPoll.Pending
                    "slow_down" -> DeviceAuthPoll.Pending
                    "denied", "access_denied" -> DeviceAuthPoll.Failed("MiniMax 授权被拒绝（在授权页取消了）")
                    "expired", "expired_token" -> DeviceAuthPoll.Failed("MiniMax 登录码已过期，请重新发起")
                    else -> if (status == 408 || status == 429 || status >= 500) {
                        DeviceAuthPoll.Pending
                    } else {
                        DeviceAuthPoll.Failed("MiniMax 授权失败（HTTP $status）")
                    }
                }
                else -> DeviceAuthPoll.Failed("MiniMax 授权失败：$error")
            }
        }
        val expiresAt = parseAccessExpiresAt(payload)
        if (expiresAt <= 0L) {
            return DeviceAuthPoll.Failed("MiniMax 返回的令牌有效期无效，请重新登录")
        }
        val credential = MiniMaxCredential(
            accessToken = access,
            refreshToken = payload.stringOrNull("refresh_token").orEmpty().trim(),
            expiresAt = expiresAt,
            userId = "",
            displayName = "",
        )
        // 登录阶段尽力查真实 realUserID（短超时、失败不阻塞登录）
        val identity = runCatching { MiniMaxApi.fetchIdentity(credential.accessToken) }.getOrNull()
        val userId = identity?.userId.orEmpty()
        val displayName = identity?.displayName.orEmpty().ifEmpty {
            jwtClaimOf(access, "email").ifEmpty {
                jwtClaimOf(access, "name").ifEmpty {
                    jwtClaimOf(access, "sub")
                }
            }
        }
        val finalCredential = credential.copy(userId = userId, displayName = displayName)
        return DeviceAuthPoll.Success(
            ProviderAccount(
                providerId = MiniMaxProvider.ID,
                uid = userId.ifEmpty { "minimax-" + access.takeLast(12) },
                nickname = displayName.ifEmpty { "MiniMax" },
                secret = finalCredential.toSecret(),
            ),
        )
    }

    // ------------------------------------------------------------------ 工具

    private fun newVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Base64Url(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * `expires_in` → 毫秒到期时刻。
     *
     * 只认有限正整数秒：缺失 / 非正 / 小数 / 超界一律返回 -1（调用方按失败处理）——
     * 把毫秒当秒、或把 0 当成「不过期」，都会让账号一直拿着过期 token 打上游。
     */
    private fun parseAccessExpiresAt(payload: JsonObject): Long {
        val element = payload.get("expires_in") ?: return -1L
        if (!element.isJsonPrimitive) return -1L
        val primitive = element.asJsonPrimitive
        if (!primitive.isNumber) return -1L
        val raw = runCatching { primitive.asDouble }.getOrNull() ?: return -1L
        if (!raw.isFinite() || raw != Math.floor(raw)) return -1L
        val secs = raw.toLong()
        if (secs < MIN_ACCESS_TTL_SECONDS || secs > MAX_ACCESS_TTL_SECONDS) return -1L
        return nowMillis() + secs * 1000L
    }

    private fun deadlineSeconds(expiresIn: Long, expiredIn: Long): Long {
        if (expiresIn > 0L) return minOf(expiresIn, MAX_DEVICE_DEADLINE_SECONDS)
        if (expiredIn > 0L) {
            val secs = if (expiredIn < 1_000_000_000_000L) {
                expiredIn
            } else if (expiredIn > nowMillis()) {
                (expiredIn - nowMillis()) / 1000L
            } else {
                0L
            }
            if (secs > 0L) return minOf(secs, MAX_DEVICE_DEADLINE_SECONDS)
        }
        return 600L
    }

    private fun pollIntervalMs(byUser: Boolean, rawInterval: Long): Long {
        if (rawInterval <= 0L) return 5000L
        // byUser 变体给的是毫秒，标准变体给的是秒
        if (byUser) return minOf(60_000L, maxOf(1000L, rawInterval))
        if (rawInterval >= 60L) return 60_000L
        return maxOf(1000L, rawInterval * 1000L)
    }

    private fun form(vararg pairs: Pair<String, String>): String = pairs.joinToString("&") { (key, value) ->
        URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
    }

    private fun postForm(url: String, form: String): Pair<Int, String> {
        val headers = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "application/json",
        )
        val conn = HttpSupport.open(
            url = url,
            method = "POST",
            headers = headers,
            body = form,
            connectTimeoutMs = MiniMaxProvider.CONNECT_TIMEOUT_MS,
            readTimeoutMs = MiniMaxProvider.READ_TIMEOUT_MS,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        const val MIN_ACCESS_TTL_SECONDS = 60L
        const val MAX_ACCESS_TTL_SECONDS = 365L * 24L * 3600L
        const val MAX_DEVICE_DEADLINE_SECONDS = 3600L
    }
}
