package io.synapse.core.provider.huawei

import com.google.gson.JsonParser
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
import io.synapse.core.provider.LoopbackOAuthSupport
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.provider.ProviderModel
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.StreamFailureChatCall
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.bodySnippet
import java.util.concurrent.ConcurrentHashMap

/**
 * OfficeAce（华为云 AgentArts / MaaS，果办）供应商——与码道同一华为云账号的第二个供应商。
 *
 * 两条铁律来自实测，改了就坏：
 * - **凭证链分存**：`refresh_token` 一次一用，码道与 OfficeAce 各自登录一次、各自续期
 *   （共用一张 token 会互踢，STS5.1806）；本实现全新登录一律走 `codearts-agent` 客户端
 *   （PKCE + DPoP 同码道），`pdp5_for_agentarts` 只用于兼容旧链的续期分派。
 * - **对话走 MaaS 的 Basic 鉴权**（`base64(appKey:appSecret)`），appKey 由 CLAW 权限检查
 *   读出并随凭证保存；MaaS 的 Basic 对会随会话轮换，401 时先续期再重发一次。
 */
class OfficeAceProvider internal constructor(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) : Provider, LoopbackOAuthSupport {

    override val id: String = ID
    override val displayName: String = DISPLAY_NAME
    override val authKind: io.synapse.core.provider.AuthKind = io.synapse.core.provider.AuthKind.OAUTH_LOOPBACK
    override val capabilities: Set<ProviderCapability> = setOf(
        ProviderCapability.CREDIT_REFRESH,
        ProviderCapability.CHECKIN,
    )

    // ------------------------------------------------------------------ 登录

    override val callbackPort: Int get() = CALLBACK_PORT
    override val callbackPath: String get() = HuaweiOAuth.CALLBACK_PATH

    private data class PendingLogin(
        val pkce: HuaweiCrypto.Pkce,
        val dpop: HuaweiCrypto.DpopKey,
        val ticketId: String,
        /** 发起顺序：回调不带 ticket_id 时取最新一条（而不是随机的 hashCode）。 */
        val order: Long,
    )

    private val pending = ConcurrentHashMap<String, PendingLogin>()
    private val pendingOrder = java.util.concurrent.atomic.AtomicLong()

    override fun buildAuthUrl(): String {
        // 一次只保留一条进行中的登录：重试时旧 PKCE 作废。授权码与其 challenge
        // 绑定，多条并存且回调不带 ticket_id 时会挑错组 —— STS 回 5.1805 无效授权码。
        pending.clear()
        val login = PendingLogin(
            HuaweiCrypto.newPkce(),
            HuaweiCrypto.newDpopKey(),
            HuaweiCrypto.randomHex(16),
            pendingOrder.incrementAndGet(),
        )
        pending[login.ticketId] = login
        return HuaweiOAuth.buildLoginUrl(callbackPort, login.pkce, login.ticketId, international = false)
    }

    override fun exchangeCode(code: String): ProviderAccount =
        completeCallback("http://127.0.0.1:$callbackPort$callbackPath?code=" + code)

    override fun completeCallback(callbackUrl: String): ProviderAccount {
        val code = io.synapse.core.provider.queryParam(callbackUrl, "code")
            ?: throw IllegalStateException("回调里没有 code 参数")
        val ticketId = io.synapse.core.provider.queryParam(callbackUrl, "ticket_id")
        val login = ticketId?.let { pending[it] }
            ?: pending.entries.maxByOrNull { it.value.order }?.value
            ?: throw IllegalStateException("没有进行中的登录，请重新发起")
        // 授权码一次一用：消费即清空，同一回调再进来（结果页刷新/重试）直接报
        // 「没有进行中的登录」，不会拿同一个 code 去撞 STS 的 STS5.1805。
        pending.clear()
        val token = HuaweiOAuth.exchangeCode(code, login.pkce.verifier, callbackPort, login.dpop, nowMillis())
        val credential = HuaweiCredential(
            accessKeyId = token.accessKeyId,
            secretAccessKey = token.secretAccessKey,
            securityToken = token.securityToken,
            expiresAt = HuaweiCredential.parseVendorDate(token.expiration) ?: (nowMillis() + 3600_000),
            refreshToken = token.refreshToken,
            codeVerifier = login.pkce.verifier,
            dpop = login.dpop,
            sessionId = HuaweiCrypto.randomHex(16),
            station = "cn",
            oauthClient = OAuthClient.CODEARTS,
        )
        return toAccount(healMaas(credential))
    }

    private fun toAccount(credential: HuaweiCredential): ProviderAccount {
        val identity = HuaweiIdentity.of(credential)
        val uid = identity.id.ifEmpty { "officeace-" + HuaweiCrypto.sha256Hex(credential.refreshToken).take(12) }
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = identity.name.ifEmpty { "华为云账号" },
            secret = credential.toJson().toString(),
        )
    }

    /** 读一次 MaaS 凭证（best effort：CLAW 不可用或账号没开 MaaS 时保留空值）。 */
    private fun healMaas(credential: HuaweiCredential): HuaweiCredential {
        if (credential.modelAppKey.isNotEmpty()) return credential
        val (key, secret, base) = try {
            OfficeAceApi.fetchMaasInfo(credential, nowMillis())
        } catch (e: Exception) {
            Triple("", "", "")
        }
        if (key.isEmpty()) return credential
        return credential.copy(modelAppKey = key, modelAppSecret = secret, maasBaseUrl = base)
    }

    // ------------------------------------------------------------------ 模型目录

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parse(it) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return try {
            val healed = healMaas(credential)
            if (healed.modelAppKey.isEmpty()) {
                return ProviderModelCatalogView(
                    emptyList(), fromFallback = false,
                    error = "账号还没有接入华为云 MaaS：请在 OfficeAce 客户端完成「接入华为云 MaaS 模型」后刷新",
                )
            }
            val models = OfficeAceApi.fetchCatalog(healed, nowMillis()).map { (id, rate) ->
                ProviderModel(
                    id = id,
                    name = id,
                    contextWindow = 1_000_000,
                    extra = buildMap {
                        rate?.let { put("rate", "${it}×") }
                        put("maxOutput", "128000")
                    },
                )
            }
            if (models.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = NetworkErrorText.describe(e))
        }
    }

    override fun resolveModel(requested: String): String = requested.trim()

    override fun hosts(): List<String> = listOf(
        "myhuaweicloud.com",
        "huaweicloud-agentarts.com",
        "modelarts-maas.com",
    )

    // ------------------------------------------------------------------ 对话（MaaS Basic）

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")
        if (credential.modelAppKey.isEmpty()) {
            val healed = healMaas(credential)
            if (healed.modelAppKey.isNotEmpty()) {
                credential = healed
                hooks.onAccountUpdated(account.copy(secret = healed.toJson().toString()))
            } else {
                return FailedChatCall(
                    400,
                    "账号还没有接入华为云 MaaS（凭据里没有 appKey）。请在 OfficeAce 客户端完成「接入华为云 MaaS 模型」后重试；额度与签到不受影响。",
                )
            }
        }
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        // 网关按「供应商/模型」命名请求；MaaS 只认裸模型名，剥掉前缀。
        val bareModel = model.removePrefix("$ID/")
        val body = runCatching {
            JsonParser.parseString(openAiBody).asJsonObject.also {
                it.addProperty("model", bareModel)
            }.toString()
        }.getOrDefault(openAiBody)

        val url = OfficeAceApi.maasBaseOf(credential) + OfficeAceApi.CHAT_PATH
        val conn = try {
            HttpSupport.open(
                url, "POST",
                mapOf("Content-Type" to "application/json", "Authorization" to OfficeAceApi.basicAuthorization(credential)),
                body, CONNECT_TIMEOUT_MS, STREAM_READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return FailedChatCall(0, NetworkErrorText.describe(e, NetworkErrorText.hostOf(url)))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, NetworkErrorText.describe(e, NetworkErrorText.hostOf(url)))
        }
        val errorBody = if (status in 200..299) "" else runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")

        // ---- 401/403：Basic 对被拒。先续期一次（Basic 对随会话轮换），新对重发；
        //      续期后仍被拒且订阅证明积分用尽 → 429（额度问题不该杀会话）。 ----
        if (status == 401 || status == 403) {
            conn.disconnect()
            val renewed = renewUnderLock(account.uid, credential)
            if (renewed != null && renewed.modelAppKey != credential.modelAppKey) {
                hooks.onAccountUpdated(account.copy(secret = renewed.toJson().toString()))
                val retryConn = try {
                    HttpSupport.open(
                        OfficeAceApi.maasBaseOf(renewed) + OfficeAceApi.CHAT_PATH, "POST",
                        mapOf("Content-Type" to "application/json", "Authorization" to OfficeAceApi.basicAuthorization(renewed)),
                        body, CONNECT_TIMEOUT_MS, STREAM_READ_TIMEOUT_MS,
                    )
                } catch (e: Exception) {
                    return FailedChatCall(0, NetworkErrorText.describe(e))
                }
                val retryStatus = try {
                    retryConn.responseCode
                } catch (e: Exception) {
                    retryConn.disconnect()
                    return FailedChatCall(0, NetworkErrorText.describe(e))
                }
                if (retryStatus in 200..299) return finishCall(retryConn, retryStatus, streaming, bareModel)
                val retryBody = runCatching { HttpSupport.readLimited(retryConn.errorStream) }.getOrDefault("")
                retryConn.disconnect()
                return spentOrDead(renewed, retryStatus, retryBody)
            }
            return spentOrDead(credential, status, errorBody)
        }

        if (status !in 200..299) {
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        return finishCall(conn, status, streaming, bareModel)
    }

    /** 2xx 收尾：流式透传，非流式聚合。 */
    private fun finishCall(conn: java.net.HttpURLConnection, status: Int, streaming: Boolean, model: String): ChatCall {
        if (streaming) {
            return StreamingChatCall(status, conn.inputStream) { conn.disconnect() }
        }
        val aggregated = try {
            OpenAiSseAggregator.aggregate(conn.inputStream, model)
        } finally {
            conn.disconnect()
        }
        return AggregatedChatCall(status, aggregated)
    }

    /** MaaS 401/403 的二分：订阅证明积分用尽 → 429 额度错误；否则登录失效。 */
    private fun spentOrDead(credential: HuaweiCredential, status: Int, body: String): ChatCall {
        val spent = OfficeAceApi.spentCreditsDescription(credential, nowMillis())
        if (spent != null) {
            return StreamFailureChatCall(
                429,
                UpstreamError(ErrorKind.QUOTA, "OfficeAce 积分已用尽（$spent），每日签到或充值后恢复", 429),
            )
        }
        return FailedChatCall(status, body.ifEmpty { "MaaS 凭据被拒（HTTP $status），请重新登录" })
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = bodySnippet(body).ifEmpty { "上游 HTTP $status" }
        val kind = when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 429 -> ErrorKind.SOFT_RATE
            status == 404 -> ErrorKind.NOT_FOUND
            status in 500..599 -> ErrorKind.SERVER
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message)
    }

    // ------------------------------------------------------------------ 额度 / 签到 / 刷新

    override fun creditInfo(account: ProviderAccount): io.synapse.core.provider.CreditInfo? {
        val credential = parse(account) ?: return null
        return try {
            val sub = OfficeAceApi.fetchSubscription(credential, nowMillis())
            io.synapse.core.provider.CreditInfo(
                balance = sub.totalRemain,
                known = sub.known,
                detail = listOf(sub.plan, "${sub.totalRemain}/${sub.totalLimit} 积分")
                    .filter { it.isNotEmpty() }.joinToString(" · "),
                actionHint = if (sub.known && sub.totalLimit > 0 && sub.totalRemain <= 0) "积分已用尽：每日签到或充值后恢复" else "",
            )
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            val dead = message.contains("HTTP 401") || message.contains("HTTP 403")
            io.synapse.core.provider.CreditInfo(
                balance = 0,
                known = false,
                detail = if (dead) "登录已失效，需要重新登录" else "订阅读取失败：$message",
                actionHint = if (dead) "重新登录该账号后刷新" else "",
            )
        }
    }

    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val credential = parse(account) ?: return emptyList()
        val sub = try {
            OfficeAceApi.fetchSubscription(credential, nowMillis())
        } catch (e: Exception) {
            return emptyList()
        }
        return sub.packs.map {
            QuotaPack(
                name = it.name,
                group = "套餐",
                limit = it.limit,
                used = it.used,
                remain = it.remain,
                expireAt = it.expireAt,
            )
        }
    }

    override fun performAction(account: ProviderAccount, action: String, payload: com.google.gson.JsonObject): ProviderActionResult {
        if (action != ACTION_CHECKIN) return ProviderActionResult.unsupported(action)
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val result = OfficeAceApi.dailyCheckin(credential, nowMillis())
        return if (result.ok) ProviderActionResult.success(result.message) else ProviderActionResult.failure(result.message)
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        if (credential.expiresAt - nowMillis() > (REFRESH_LEAD_MS + skewSeconds * 1000)) return null
        val renewed = renewUnderLock(account.uid, credential) ?: return null
        return account.copy(secret = healMaas(renewed).toJson().toString())
    }

    /**
     * 同账号续期串行化 + 60 秒复用窗（与码道同款纪律）：
     * `refresh_token` 一次一用，定期续期与请求内续期并发两发必有一发判死账号。
     */
    private val renewLocks = ConcurrentHashMap<String, Any>()
    private val lastRenewed = ConcurrentHashMap<String, Pair<Long, HuaweiCredential>>()

    private fun renewUnderLock(uid: String, credential: HuaweiCredential): HuaweiCredential? {
        val recent = lastRenewed[uid]
        if (recent != null && nowMillis() - recent.first < RENEW_REUSE_MS) return recent.second
        val lock = renewLocks.getOrPut(uid) { Any() }
        synchronized(lock) {
            val inside = lastRenewed[uid]
            if (inside != null && nowMillis() - inside.first < RENEW_REUSE_MS) return inside.second
            val renewed = refreshCredential(credential) ?: return null
            lastRenewed[uid] = nowMillis() to renewed
            return renewed
        }
    }

    /** 续期一次：同一 client（codearts-agent）带 code_verifier；失败返回 null。 */
    private fun refreshCredential(credential: HuaweiCredential): HuaweiCredential? {
        val dpop = credential.dpop ?: return null
        return try {
            val client = if (credential.oauthClient == OAuthClient.AGENTARTS) OAuthClient.AGENTARTS else OAuthClient.CODEARTS
            val token = HuaweiOAuth.refresh(
                refreshToken = credential.refreshToken,
                verifier = credential.codeVerifier,
                dpop = dpop,
                client = client,
                nowMillis = nowMillis(),
            )
            credential.copy(
                accessKeyId = token.accessKeyId,
                secretAccessKey = token.secretAccessKey,
                securityToken = token.securityToken,
                expiresAt = HuaweiCredential.parseVendorDate(token.expiration) ?: (nowMillis() + 3600_000),
                refreshToken = token.refreshToken,
            )
        } catch (e: HuaweiOAuth.TokenException) {
            hooks.onLog("OfficeAce 续期失败：${e.message}")
            null
        } catch (e: Exception) {
            hooks.onLog("OfficeAce 续期异常：${NetworkErrorText.logText(e)}")
            null
        }
    }

    override fun importCredentials(raw: String): ProviderAccount? {
        val credential = HuaweiCredential.parse(raw) ?: return null
        if (!credential.signable) return null
        return toAccount(healMaas(credential))
    }

    private fun parse(account: ProviderAccount): HuaweiCredential? = HuaweiCredential.parse(account.secret)

    companion object {
        const val ID = "officeace"
        const val DISPLAY_NAME = "OfficeAce"

        /** 本地回调端口；码道用 51130，两个登录可能同时进行，端口必须分开。 */
        const val CALLBACK_PORT = 51131

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val STREAM_READ_TIMEOUT_MS = 300_000

        /** 临期续期提前量（上游客户端为 10 分钟）。 */
        private const val REFRESH_LEAD_MS = 600_000L

        /** 同一账号两次续期间的最小间隔（一把 refresh_token 只消费一次）。 */
        private const val RENEW_REUSE_MS = 60_000L
    }
}
