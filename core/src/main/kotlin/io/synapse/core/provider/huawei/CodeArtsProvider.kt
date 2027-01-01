package io.synapse.core.provider.huawei

import com.google.gson.JsonParser
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
import io.synapse.core.provider.LoopbackOAuthSupport
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.RegionAwareSupport
import io.synapse.core.provider.StreamFailureChatCall
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.bodySnippet
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 华为云码道（CodeArts）供应商。
 *
 * 协议骨架：OAuth（PKCE + DPoP）→ STS 临时 AK/SK → 每请求 SDK-HMAC-SHA256 签名 →
 * OpenAI 形状的流式对话。三处与常规供应商不同、且都改不得：
 * - `User-Agent` 被 WAF 按白名单拒，只认官方链路的那个串；
 * - `refresh_token` 一次一用，PKCE verifier 与 DPoP 私钥必须随凭证长期保存、续期原样复用；
 * - 身份头族（`x-ot-*` / `user-msg-id` / `x-snap-traceid`…）**参与签名**——先签名后加头
 *   会把签名算错，请求被网关拒绝。
 */
class CodeArtsProvider internal constructor(
    /** 站点偏好：cn（国内，默认）/ global（国际）。存 provider options，换站不触发重登。 */
    private val region: () -> String = { REGION_CN },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
    /** 重试之间的停顿；测试替换成空实现。 */
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) : Provider, LoopbackOAuthSupport, RegionAwareSupport {

    override val id: String = ID
    override val displayName: String = DISPLAY_NAME
    override val authKind: io.synapse.core.provider.AuthKind = io.synapse.core.provider.AuthKind.OAUTH_LOOPBACK
    override val capabilities: Set<ProviderCapability> = setOf(
        ProviderCapability.CREDIT_REFRESH,
        ProviderCapability.CHECKIN,
    )

    // ------------------------------------------------------------------ 登录（OAuth loopback）

    /**
     * 一次未完成的登录：PKCE / DPoP / ticket 在**生成授权页时**就定了，
     * 回调到达时按 ticketId 找回来。同屏只放一个登录进行中（单槽）。
     */
    private data class PendingLogin(
        val pkce: HuaweiCrypto.Pkce,
        val dpop: HuaweiCrypto.DpopKey,
        val ticketId: String,
        /** 发起顺序：回调不带 ticket_id 时取最新一条（而不是随机的 hashCode）。 */
        val order: Long,
    )

    private val pending = ConcurrentHashMap<String, PendingLogin>()
    private val pendingOrder = java.util.concurrent.atomic.AtomicLong()

    override val callbackPort: Int get() = CALLBACK_PORT
    override val callbackPath: String get() = HuaweiOAuth.CALLBACK_PATH

    override fun buildAuthUrl(): String {
        val international = region().lowercase() == REGION_GLOBAL
        // 一次只保留一条进行中的登录：重试时旧 PKCE 作废。授权码与其 challenge
        // 绑定，多条并存且回调不带 ticket_id 时会挑错组 —— STS 回 5.1805 无效授权码。
        pending.clear()
        val login = PendingLogin(
            pkce = HuaweiCrypto.newPkce(),
            dpop = HuaweiCrypto.newDpopKey(),
            ticketId = HuaweiCrypto.randomHex(16),
            order = pendingOrder.incrementAndGet(),
        )
        pending[login.ticketId] = login
        return HuaweiOAuth.buildLoginUrl(callbackPort, login.pkce, login.ticketId, international)
    }

    /** LoopbackOAuthSupport 的最小实现：只认 code，回调校验走 [completeCallback]。 */
    override fun exchangeCode(code: String): ProviderAccount =
        completeCallback("http://127.0.0.1:$callbackPort$callbackPath?code=" + URLEncoder.encode(code, "UTF-8"))

    override fun completeCallback(callbackUrl: String): ProviderAccount {
        val code = io.synapse.core.provider.queryParam(callbackUrl, "code")
            ?: throw IllegalStateException("回调里没有 code 参数")
        // 回调可能带 ticket_id；没有就取最近一次发起的登录（常见：单标签页登录）。
        val ticketId = io.synapse.core.provider.queryParam(callbackUrl, "ticket_id")
        val login = ticketId?.let { pending[it] }
            ?: pending.entries.maxByOrNull { it.value.order }?.value
            ?: throw IllegalStateException("没有进行中的登录，请重新发起")
        // 授权码一次一用：消费即清空，同一回调再进来（结果页刷新/重试）直接报
        // 「没有进行中的登录」，不会拿同一个 code 去撞 STS 的 STS5.1805。
        pending.clear()
        val international = region().lowercase() == REGION_GLOBAL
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
            station = if (international) REGION_GLOBAL else REGION_CN,
            oauthClient = OAuthClient.CODEARTS,
        )
        return toAccount(credential, phoneFallback = true)
    }

    private fun toAccount(credential: HuaweiCredential, phoneFallback: Boolean): ProviderAccount {
        val identity = HuaweiIdentity.of(credential)
        val phone = if (phoneFallback && credential.signable) HuaweiOAuth.fetchPhone(credential, nowMillis()) else ""
        val uid = identity.id.ifEmpty { "huawei-" + HuaweiCrypto.sha256Hex(credential.refreshToken).take(12) }
        val nickname = phone.ifEmpty { identity.name.ifEmpty { "华为云账号" } }
        // 手机号存进凭证 JSON（续期后读不到也会保留），账号卡片直接显示。
        val withPhone = if (phone.isNotEmpty()) credential.copy(sessionId = credential.sessionId) else credential
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = nickname,
            secret = withPhone.toJson().toString(),
        )
    }

    // ------------------------------------------------------------------ 模型目录

    /** 各账号已确认的免费模型集合（gateway/config 读出的），benefit 签名头按它判定。 */
    private val benefitIds = ConcurrentHashMap<String, MutableSet<String>>()

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parse(it) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return try {
            // 免费模型只在今天领过 benefit 后才列（没领的请求会回 benefit not found）。
            val station = CodeArtsApi.stationOf(credential)
            var claimed = false
            if (station.hasOpengw) {
                val (ok, _) = CodeArtsApi.claimBenefit(credential, nowMillis())
                claimed = ok
            }
            val models = CodeArtsApi.fetchRemoteModels(credential, nowMillis(), benefitClaimed = claimed)
            account.uid.let { uid ->
                val ids = models.filter { it.extra["benefit"] == "true" }.map { it.id }.toMutableSet()
                if (ids.isNotEmpty()) benefitIds[uid] = ids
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
        "huaweicloud.com",
        "huaweicloud-agentarts.com",
        "modelarts-maas.com",
    )

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        if (model.isEmpty()) return FailedChatCall(400, "请求里没有模型名")
        val international = credential.station == REGION_GLOBAL
        val station = CodeArtsApi.stationOf(credential)
        val url = station.chat + CodeArtsChat.CHAT_PATH
        val (prepared, restore) = CodeArtsChat.prepare(openAiBody, model, international)

        val deadline = nowMillis() + SESSION_RETRY_BUDGET_MS
        var backoffIndex = 0
        var refreshedOnce = false

        while (true) {
            // 临期（2 分钟内）先续期：带过期 token 打上游会 401，被判成 SESSION_DEAD。
            // 续期成功必须**立刻写回账号池**：refresh_token 一次一用，池里留着旧的那把，
            // 下次续期必然 invalid_grant——表现就是「一直提示凭证失效需要重新登录」。
            if (!refreshedOnce && credential.expiresAt - nowMillis() <= REFRESH_LEAD_MS) {
                val renewed = renewUnderLock(account.uid, credential)
                if (renewed != null) {
                    credential = renewed
                    hooks.onAccountUpdated(account.copy(secret = renewed.toJson().toString()))
                }
            }

            val session = CodeArtsChat.conversationSessionId(credential, prepared)
            val turn = CodeArtsChat.messageTurnId(credential, prepared, backoffIndex)
            val now = nowMillis()
            val identity = identityHeaders(credential, model, session, turn, now)
            val extraSigned = if (isBenefitModel(account, model)) mapOf("maas_type" to "benefit") else emptyMap()
            val signed = HuaweiCrypto.signSdkHmacSha256(
                accessKey = credential.accessKeyId,
                secretKey = credential.secretAccessKey,
                securityToken = credential.securityToken,
                method = "POST",
                url = url,
                body = prepared,
                extraHeaders = extraSigned + identity,
                nowMillis = now,
            )
            val headers = buildMap {
                // host 参与签名但**不发送**：与 GET 路径（CodeArtsApi.signedRequest）同款纪律。
                // 显式设置 Host 时 Android HttpURLConnection 会把它与自动推导的 Host 并存/
                // 覆盖，服务端按 SignedHeaders 查 Host 值时对不上 → APIG.0301。
                signed.forEach { (k, v) -> if (!k.equals("host", ignoreCase = true)) put(k, v) }
                put("User-Agent", USER_AGENT)
                put("Chat-Id", session)
                put("Accept", "text/event-stream")
            }

            val conn = try {
                HttpSupport.open(url, "POST", headers, prepared, CONNECT_TIMEOUT_MS, STREAM_READ_TIMEOUT_MS)
            } catch (e: Exception) {
                return FailedChatCall(0, NetworkErrorText.describe(e, NetworkErrorText.hostOf(url)))
            }
            val status = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                return FailedChatCall(0, NetworkErrorText.describe(e, NetworkErrorText.hostOf(url)))
            }
            val body = if (status in 200..299) "" else runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")

            // ---- 会话并发上限（400 带码，或 200 首帧带码）：退避重试，预算耗尽报 429 ----
            if (CodeArtsChat.isSessionLimit(status, body)) {
                conn.disconnect()
                val delay = SESSION_RETRY_DELAYS.getOrNull(backoffIndex) ?: SESSION_RETRY_DELAYS.last()
                backoffIndex++
                if (nowMillis() + delay > deadline) {
                    return FailedChatCall(429, "该账号的会话并发闸门被占满，稍后再试")
                }
                pause(delay)
                continue
            }

            // ---- 凭证失效：刷新后重发一次 ----
            if (CodeArtsChat.isStaleCredential(status, body)) {
                conn.disconnect()
                if (refreshedOnce) return FailedChatCall(status, body.ifEmpty { "凭证失效且刷新后仍被拒" })
                refreshedOnce = true
                val renewed = renewUnderLock(account.uid, credential)
                if (renewed == null) {
                    hooks.onAccountError(
                        ID, account.uid,
                        UpstreamError(ErrorKind.SESSION_DEAD, "登录已失效，需要重新登录", 401),
                    )
                    return FailedChatCall(401, "登录已失效，需要重新登录")
                }
                credential = renewed
                hooks.onAccountUpdated(account.copy(secret = renewed.toJson().toString()))
                continue
            }

            // ---- 429 排队：上游给了 trace-id 就按它轮询，等闸门放行 ----
            if (status == 429 && conn.getHeaderField("queue-status")?.equals("queued", ignoreCase = true) == true) {
                val traceId = conn.getHeaderField("trace-id").orEmpty()
                conn.disconnect()
                if (traceId.isNotEmpty() && nowMillis() < deadline) {
                    val promoted = pollQueue(credential, station, traceId, deadline)
                    if (promoted) continue
                }
                return FailedChatCall(429, bodySnippet(body).ifEmpty { "上游限流，稍后再试" })
            }

            if (status !in 200..299) {
                conn.disconnect()
                // APIG.0301 诊断：签名清单 vs 发送清单 + 关键头值，logcat 可见。
                hooks.onLog(
                    "codearts-401 status=$status body=${body.take(220)} | signed=" +
                        (headers["Authorization"]?.substringAfter("SignedHeaders=")?.substringBefore(",") ?: "") +
                        " | sent=" + headers.keys.joinToString(",") +
                        " | sdkDate=" + headers["x-sdk-date"] +
                        " | tokenLen=" + (headers["x-security-token"]?.length ?: 0) +
                        " | bodyLen=" + prepared.toByteArray().size,
                )
                return FailedChatCall(status, body)
            }

            // ---- 2xx：流首帧探测。错误帧在这里拦截（此时还能重试/报错），正常帧透传 ----
            val probe = probeHead(conn.inputStream)
            if (probe.errorStatus != 0) {
                conn.disconnect()
                if (probe.sessionLimit) {
                    val delay = SESSION_RETRY_DELAYS.getOrNull(backoffIndex) ?: SESSION_RETRY_DELAYS.last()
                    backoffIndex++
                    if (nowMillis() + delay > deadline) {
                        return FailedChatCall(429, "该账号的会话并发闸门被占满，稍后再试")
                    }
                    pause(delay)
                    continue
                }
                return StreamFailureChatCall(probe.errorStatus, failureOf(probe.errorStatus, probe.errorMessage))
            }
            if (streaming) {
                val upstream: InputStream = probe.head
                    ?.let { SequenceInputStream(it.byteInputStream(), conn.inputStream) }
                    ?: conn.inputStream
                return StreamingChatCall(status, upstream) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(probe.combinedStream(conn.inputStream), model)
            } finally {
                conn.disconnect()
            }
            return AggregatedChatCall(status, aggregated)
        }
    }

    /** 请求身份头族：全部**参与签名**（先签名后加头会算错签名）。 */
    private fun identityHeaders(
        credential: HuaweiCredential,
        model: String,
        session: String,
        turn: String,
        now: Long,
    ): Map<String, String> {
        val displayName = model
        // ⚠️ 不带 `x-ot-parent-session-id`（官方客户端发空值）：Android 的
        // HttpURLConnection 对**空值头**的发送行为不可靠，一旦平台把它丢掉，
        // 服务端按 Authorization 里的 SignedHeaders 重建 canonical 就对不上
        // （APIG.0301 verify signature fail）。它不参与签名也不发送，两边一致。
        return mapOf(
            "x-ot-client-type" to "CLI",
            "x-ot-client-version" to CLIENT_VERSION,
            "x-ot-function" to "agent-tui",
            "x-ot-session-id" to session,
            "user-session-id" to session,
            "user-msg-id" to turn,
            "x-ot-trace-id" to HuaweiCrypto.randomHex(32),
            "x-snap-traceid" to HuaweiCrypto.randomHex(32),
            "x-ot-span-id" to HuaweiCrypto.randomHex(16),
            "created-time" to java.time.Instant.ofEpochMilli(now).toString(),
            "model-id" to model,
            "model-name" to URLEncoder.encode(displayName, "UTF-8"),
            "X-Language" to "zh-cn",
            "client-ip" to "127.0.0.1",
        )
    }

    /**
     * 流首帧探测：码道把业务错误（配额耗尽、模型不存在、会话上限）作为 200 流的
     * 第一帧塞进来——HTTP 层完全正常，不拦住它客户端只会看到「输出完成却什么都没有」。
     *
     * 返回 [HeadProbe]：`errorStatus != 0` 是错误帧（映射好的 HTTP 状态）；正常时
     * `head` 是已读出的首帧文本（透传时拼回流的最前面）。
     */
    private class HeadProbe(
        val errorStatus: Int,
        val errorMessage: String,
        /** 是否会话上限（走退避重试而不是直接报错）。 */
        val sessionLimit: Boolean,
        /** 已读出的首部字节（透传/聚合时拼回流的最前面；为 null 表示流为空）。 */
        val head: String?,
    ) {
        /** 非流式路径用：把首帧与剩余流合成一个可读流。 */
        fun combinedStream(rest: InputStream): InputStream =
            if (head != null) SequenceInputStream(head.byteInputStream(), rest) else rest
    }

    /**
     * 流首帧探测。
     *
     * **按字节读**、行缓冲收行：BufferedReader.readLine 会把后面几 KB 预读进自己的
     * 缓冲，而这里读过的每个字节都要原样还给透传流（head 拼回剩余流）——预读即丢字节。
     * 只探测到第一个数据帧（或第一个错误帧）为止，之后的字节一个不碰。
     */
    private fun probeHead(raw: InputStream): HeadProbe {
        val head = java.io.ByteArrayOutputStream()
        var line = java.io.ByteArrayOutputStream()
        var errorStatus = 0
        var errorMessage = ""
        var sessionLimit = false
        try {
            while (true) {
                val b = raw.read()
                if (b < 0) break
                head.write(b)
                if (b != '\n'.code) {
                    line.write(b)
                    continue
                }
                val text = line.toString("UTF-8").trimEnd('\r')
                line.reset()
                if (text.isEmpty()) break // 帧结束：探测到此为止
                if (!text.startsWith("data:")) continue
                val payload = text.removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
                val embedded = CodeArtsChat.embeddedErrorStatus(obj)
                val code = CodeArtsChat.errorCodeOf(payload)
                if (embedded != 0) {
                    errorStatus = embedded
                    errorMessage = CodeArtsChat.errorMessageOf(payload).ifEmpty { code }
                    sessionLimit = code == CodeArtsChat.SESSION_LIMIT_ERROR || embedded == 429 && code.isEmpty()
                    break
                }
                if (code == CodeArtsChat.SESSION_LIMIT_ERROR) {
                    errorStatus = 429
                    errorMessage = "会话并发已满"
                    sessionLimit = true
                    break
                }
                if (obj.has("choices")) break // 正常数据帧，停止探测
            }
        } catch (e: Exception) {
            // 读不动就把已读的还回去：流式路径照样能透传（客户端可能已收到部分）。
        }
        val headText = head.toString("UTF-8")
        return HeadProbe(errorStatus, errorMessage, sessionLimit, headText.takeIf { it.isNotEmpty() })
    }

    /** 按 trace-id 轮询并发闸门，放行（promoted）返回 true。预算耗尽返回 false。 */
    private fun pollQueue(credential: HuaweiCredential, station: CodeArtsApi.Station, traceId: String, deadline: Long): Boolean {
        val path = "/api/v2/concurrency/trace-queues/" + URLEncoder.encode(traceId, "UTF-8")
        while (nowMillis() < deadline) {
            pause(QUEUE_POLL_INTERVAL_MS)
            val answer = CodeArtsApi.signedRequest("GET", station.chat + path, credential, nowMillis = nowMillis())
            if (answer.ok && !answer.body.contains("\"queue-status\"")) return true
            if (answer.status == 404) return true // 队列没了：直接重发，上游会再排
        }
        return false
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val code = CodeArtsChat.errorCodeOf(body)
        val message = CodeArtsChat.errorMessageOf(body).ifEmpty {
            "上游 HTTP $status" + bodySnippet(body)
        }
        val kind = when {
            // 只认明确的登录失效码为 SESSION_DEAD；其余 403 保登录（可能是模型权限/WAF）。
            CodeArtsChat.isSignInGone(status, body) -> ErrorKind.SESSION_DEAD
            status == 401 -> ErrorKind.SESSION_DEAD
            CodeArtsChat.isContentRefused(body) -> ErrorKind.CLIENT
            CodeArtsChat.isNotMultimodal(body) -> ErrorKind.CLIENT
            status == 429 || CodeArtsChat.isRateLimitCode(code) -> ErrorKind.SOFT_RATE
            CodeArtsChat.isGatewayRefused(status, body) -> ErrorKind.SERVER
            status == 404 -> ErrorKind.NOT_FOUND
            status in 500..599 -> ErrorKind.SERVER
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message, code = 0)
    }

    // ------------------------------------------------------------------ 额度 / 签到 / 刷新

    override fun creditInfo(account: ProviderAccount): io.synapse.core.provider.CreditInfo? {
        val credential = parse(account) ?: return null
        val station = CodeArtsApi.stationOf(credential)
        val statistics = CodeArtsApi.signedRequest(
            "GET", station.snap + CodeArtsApi.PATH_STATISTICS, credential,
            extraUnsigned = CodeArtsApi.SNAP_EXTRA_HEADERS, nowMillis = nowMillis(),
        )
        if (!statistics.ok) {
            val body = statistics.body
            val dead = CodeArtsChat.isSignInGone(statistics.status, body)
            return io.synapse.core.provider.CreditInfo(
                balance = 0,
                known = false,
                detail = if (dead) "登录已失效，需要重新登录" else "统计读取失败（HTTP ${statistics.status}）",
                actionHint = if (dead) "重新登录该账号后刷新" else "",
            )
        }
        val benefit = if (station.hasOpengw) CodeArtsApi.fetchBenefitBalance(credential, nowMillis()) else null
        val summary = CodeArtsApi.usageFromStatistics(statistics.body, benefit?.toString(), credential.station == REGION_GLOBAL)
        return io.synapse.core.provider.CreditInfo(
            balance = summary.totalRemain,
            known = summary.known,
            detail = listOf(summary.plan, summary.detail).filter { it.isNotEmpty() }.joinToString(" · "),
        )
    }

    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val credential = parse(account) ?: return emptyList()
        val station = CodeArtsApi.stationOf(credential)
        val statistics = CodeArtsApi.signedRequest(
            "GET", station.snap + CodeArtsApi.PATH_STATISTICS, credential,
            extraUnsigned = CodeArtsApi.SNAP_EXTRA_HEADERS, nowMillis = nowMillis(),
        )
        if (!statistics.ok) return emptyList()
        return CodeArtsApi.packsFromStatistics(statistics.body).map {
            QuotaPack(name = it.name, limit = it.limit, used = it.used, remain = it.remain)
        }
    }

    override fun performAction(account: ProviderAccount, action: String, payload: com.google.gson.JsonObject): ProviderActionResult {
        if (action != ACTION_CHECKIN) return ProviderActionResult.unsupported(action)
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val result = CodeArtsApi.dailyCheckin(credential, nowMillis())
        return if (result.ok) ProviderActionResult.success(result.message) else ProviderActionResult.failure(result.message)
    }

    override fun supportsAction(account: ProviderAccount, action: String): Boolean =
        action != ACTION_CHECKIN || regionOf(account) == REGION_CN

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        // 只在临期时续期（提前量含调用方给的 skew）。
        if (credential.expiresAt - nowMillis() > (REFRESH_LEAD_MS + skewSeconds * 1000)) return null
        return renewUnderLock(account.uid, credential)?.let { renewed ->
            account.copy(secret = renewed.toJson().toString())
        }
    }

    /**
     * 续期一次；失败返回 null（调用方决定报错或沿用旧凭证）。
     * `refresh_token` 一次一用：成功必须立刻持久化（由调用方写回），失败时旧 token
     * 可能已被消费——这是协议约束，不是实现缺陷。
     */
    /**
     * 同账号续期串行化 + 刚续过 60 秒内直接复用新凭证。
     *
     * 引擎的定期续期与请求内续期可能几乎同时触发；`refresh_token` 一次一用，
     * 并发两发必有一发撞 `STS5.1806`（token 已用），账号就此判死。锁 + 时间窗
     * 保证一把 token 只被消费一次。
     */
    private val renewLocks = ConcurrentHashMap<String, Any>()
    private val lastRenewed = ConcurrentHashMap<String, Pair<Long, HuaweiCredential>>()

    private fun renewUnderLock(uid: String, credential: HuaweiCredential): HuaweiCredential? {
        val recent = lastRenewed[uid]
        if (recent != null && nowMillis() - recent.first < RENEW_REUSE_MS &&
            recent.second.refreshToken != credential.refreshToken
        ) {
            // 刚有人续过：直接用续好的那份，不再消费手上这把（多半已是废 token）。
            return recent.second
        }
        if (recent != null && recent.second.refreshToken == credential.refreshToken &&
            nowMillis() - recent.first < RENEW_REUSE_MS
        ) {
            return recent.second
        }
        val lock = renewLocks.getOrPut(uid) { Any() }
        synchronized(lock) {
            val inside = lastRenewed[uid]
            if (inside != null && nowMillis() - inside.first < RENEW_REUSE_MS) return inside.second
            val renewed = refreshCredential(credential) ?: return null
            lastRenewed[uid] = nowMillis() to renewed
            return renewed
        }
    }

    private fun refreshCredential(credential: HuaweiCredential): HuaweiCredential? {
        val dpop = credential.dpop ?: return null
        return try {
            val token = HuaweiOAuth.refresh(
                refreshToken = credential.refreshToken,
                verifier = credential.codeVerifier,
                dpop = dpop,
                client = credential.oauthClient,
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
            hooks.onLog("码道续期失败：${e.message}")
            null
        } catch (e: Exception) {
            hooks.onLog("码道续期异常：${NetworkErrorText.logText(e)}")
            null
        }
    }

    // ------------------------------------------------------------------ 区域 / 导入

    override fun regionOf(account: ProviderAccount): String? = parse(account)?.station

    override fun regions(): List<String> = listOf(REGION_CN, REGION_GLOBAL)

    override fun importCredentials(raw: String): ProviderAccount? {
        val credential = HuaweiCredential.parse(raw) ?: return null
        if (!credential.signable) return null
        return toAccount(credential, phoneFallback = false)
    }

    // ------------------------------------------------------------------ 内部

    /** benefit 判定：优先用目录里确认的免费集合，缺目录时退到模型名启发式。 */
    private fun isBenefitModel(account: ProviderAccount, model: String): Boolean {
        benefitIds[account.uid]?.let { ids -> if (ids.isNotEmpty()) return model in ids }
        return CodeArtsChat.isBenefitModel(model)
    }

    /** 首帧错误映射成 UpstreamError（给 [StreamFailureChatCall]）。 */
    private fun failureOf(status: Int, message: String): UpstreamError {
        val kind = when {
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message.ifEmpty { "上游返回了错误帧" })
    }

    private fun parse(account: ProviderAccount): HuaweiCredential? = HuaweiCredential.parse(account.secret)

    companion object {
        const val ID = "codearts"
        const val DISPLAY_NAME = "华为码道"
        const val REGION_CN = "cn"
        const val REGION_GLOBAL = "global"

        /** 本地回调端口（码道）；OfficeAce 用 51131。 */
        const val CALLBACK_PORT = 51130

        /** WAF 白名单的 UA：换了就被拒（非 200），这是实测结论。 */
        const val USER_AGENT = "ai-sdk/provider-utils/4.0.21 runtime/bun/1.4.4"

        const val CLIENT_VERSION = "26.11.21"

        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val STREAM_READ_TIMEOUT_MS = 300_000

        /** 会话上限重试：2/4/6/8/10 秒退避，总预算 150 秒。 */
        private val SESSION_RETRY_DELAYS = longArrayOf(2_000, 4_000, 6_000, 8_000, 10_000)
        private const val SESSION_RETRY_BUDGET_MS = 150_000L

        /** 临期续期的提前量。 */
        private const val REFRESH_LEAD_MS = 120_000L

        /** 同一账号两次续期间的最小间隔（一把 refresh_token 只消费一次）。 */
        private const val RENEW_REUSE_MS = 60_000L

        private const val QUEUE_POLL_INTERVAL_MS = 2_000L
    }
}
