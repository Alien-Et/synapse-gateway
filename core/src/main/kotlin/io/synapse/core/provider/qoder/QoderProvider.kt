package io.synapse.core.provider.qoder

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.DeviceCodeSupport
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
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
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.util.Locale

/**
 * Qoder（国内站 `qoder.cn`）。
 *
 * ## 为什么只做国内站
 *
 * 国际站 `qoder.com` 在部分国内网络被解析到 `28.0.0.0/8`，TLS 根本建不起来。
 * 做一个「登录页打不开」的入口，不如把能用的那个做扎实。
 *
 * ## 三层协议，缺一层都跑不通
 *
 * 1. **登录**：设备流（PKCE + nonce + machineId），产出 deviceToken → 尽量换 jobToken；
 * 2. **签名**：gateway 上的每个请求都要 COSY 签名（AES 加密用户信息 + RSA 包裹 key + md5 签名），
 *    请求体还要过一次 Qoder 自己的 base64 变体（见 [QoderCrypto]）；
 * 3. **对话**：OpenAI 请求 → agent 信封（[QoderProtocol]）→ SSE 信封套信封（[QoderStream]）。
 *
 * ## 排队 10605 要单独对待
 *
 * 上游给「这个模型的套餐排队满了」用的码是 10605，它可能挂在 400 / 403 上。
 * 把它当登录过期会**白烧一个续期令牌**（refresh token 一次性），所以分类顺序里它排第一
 * （见 [QoderFailure.classify]）。
 *
 * ## 模型目录要缓存
 *
 * 目录本身要打一次签名请求，且上游对频率敏感。所以登录/刷新额度时同步一次写进凭证，
 * `listModels` 只读凭证里的那份；刷新按钮才真的重新打上游。
 */
class QoderProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider, DeviceCodeSupport {

    private val login = QoderLogin(hooks = hooks, nowMillis = nowMillis)

    override val id: String = ID
    override val displayName: String = "Qoder"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    // ------------------------------------------------------------------ 模型

    /**
     * 模型目录来自凭证里缓存的那份。
     *
     * 不在这里打上游：目录是签名请求，每次打开模型页都打一遍既慢又容易撞限流。
     * 想立刻更新就点「刷新额度」——那里会顺带同步目录。
     */
    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parseQoderCredential(it.secret) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        val identity = QoderModelIdentity.from(credential)
        val models = credential.models.mapNotNull { (key, json) ->
            val entry = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()
            ProviderModel(
                // 对外用官方展示名（如 `GLM-5.3`），上游 key 只留内部下发用；同名冲突加 ` (key)`
                id = identity.publicId(key),
                name = identity.displayName(key),
                contextWindow = QoderCatalog.contextWindow(entry),
                extra = buildMap {
                    put("endpoint", "chat")
                    if (QoderCatalog.vision(entry)) put("vision", "true")
                    if (QoderCatalog.reasoning(entry)) put("reasoning", "true")
                    val source = QoderCatalog.modelSource(entry)
                    if (source.isNotEmpty()) put("source", source)
                    if (entry != null && QoderCatalog.freeOf(entry)) put("free", "true")
                },
            )
        }
        if (models.isEmpty()) {
            return ProviderModelCatalogView(
                emptyList(),
                fromFallback = false,
                error = "还没有同步到模型目录，请在账号详情里刷新额度以同步模型",
            )
        }
        return ProviderModelCatalogView(models, fromFallback = false, error = "")
    }

    override fun resolveModel(requested: String): String {
        // 客户端可能写 `qoder/xxx` 或 `Qoder/xxx`：剥掉前缀再查
        val bare = requested.trim().substringAfterLast('/').trim()
        // 原样返回：`auto` / `default` 不转换成空串（那会让 pickModel 静默挑目录第一个模型，
        // 用户以为用的是 auto、实际是别的模型）。上游若认这两个路由键就照用，不认会如实报错。
        return bare
    }

    override fun isInternalModel(id: String): Boolean = false

    override fun hosts(): List<String> = listOf("qoder.cn", "qoder.com.cn")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var credential = parseQoderCredential(account.secret)
            ?: return FailedChatCall(401, "凭证无法解析，请重新登录")

        // 临期先续一次（结果落盘，否则进程被杀就丢）
        credential = ensureFresh(account, credential)
            ?: return FailedChatCall(401, "Qoder 凭证续期失败，请重新登录")

        val openAi = QoderProtocol.parse(openAiBody)
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val streaming = isStreamingBody(openAiBody)
        val requestedModel = requestedModelOf(openAiBody)
        // 客户端写的是对外展示名（`Qoder/GLM-5.3`）时还原回上游 key（`gmodel`）；
        // 直接写原始 key 的旧用法原样命中。
        val bareModel = resolveModel(requestedModel)
        val identity = QoderModelIdentity.from(credential)
        val modelKey = pickModel(credential, identity.upstreamKey(bareModel) ?: bareModel)
        if (modelKey.isEmpty()) {
            return FailedChatCall(
                400,
                "Qoder 还没有同步到模型目录，请到账号详情点「刷新额度」同步一次，或直接指定模型名",
            )
        }
        val entry = credential.models[modelKey]?.let {
            runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
        }

        // 额度耗尽时上游有时不报错，而是把付费模型在目录里标成关闭。只有「当场读到的目录
        // 明确关闭这个模型 + 用量信封三个池全部用完」同时成立才回 429，让调度层换号；
        // 任一读不到 / 不成立都保持原流程（不凭空造拒绝）。
        if (entry == null) {
            disabledModelQuotaRefusal(credential, modelKey)?.let { refusal ->
                hooks.onLog("Qoder 额度耗尽且模型已关闭：$modelKey")
                return FailedChatCall(refusal.status, errorJson(refusal, "application/json"))
            }
        }

        // 图片：模型不声明 is_vl 就直接拒（上游对不支持的模型发图会 500，不是 400）
        if (QoderProtocol.hasImages(openAi) && entry != null && !QoderCatalog.vision(entry)) {
            return FailedChatCall(
                400,
                "Qoder 的 $modelKey 不支持图片输入，请换一个多模态模型或去掉图片",
            )
        }

        val maxTokens = QoderProtocol.payloadLimit(openAi)
        val modelSource = QoderCatalog.modelSource(entry)
        // 测速探针只给 20 秒排队预算，正常对话 180 秒（对齐上游 queueWait 的 ownsContext 分支）
        val queueBudgetMs = if (isProbeRequest(openAi)) PROBE_QUEUE_BUDGET_MS else QUEUE_BUDGET_MS
        val queueDeadline = nowMillis() + queueBudgetMs
        var queueWaited = 0
        // 第一次被排队的时间：释放队列租约时要上报「排了多久」，不是「刚等完」的 0 毫秒
        var queueBeganAt = 0L

        while (true) {
            val body = QoderProtocol.buildRequest(openAi, credential, modelKey, entry, maxTokens)
            val wire = QoderCrypto.encodeBody(body.toString())
            val headers = QoderCrypto.chatHeaders(credential, wire, modelKey, modelSource, nowMillis())

            val conn = try {
                HttpSupport.openWithHeaders(
                    url = QoderCrypto.CHAT_URL,
                    method = "POST",
                    connectTimeoutMs = CONNECT_TIMEOUT_MS,
                    readTimeoutMs = READ_TIMEOUT_MS,
                    body = wire,
                ) { connection ->
                    for ((key, value) in headers) connection.setRequestProperty(key, value)
                    connection.setRequestProperty("User-Agent", "Qoder")
                }
            } catch (e: Exception) {
                hooks.onLog("Qoder 请求异常：${NetworkErrorText.logText(e, HOST)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
            }

            val status = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                hooks.onLog("Qoder 请求异常：${NetworkErrorText.logText(e, HOST)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
            }

            if (status !in 200..299) {
                val errorText = runCatching { HttpSupport.readLimited(conn.errorStream, QoderFailure.MAX_ERROR_BYTES) }
                    .getOrDefault("")
                val contentType = conn.contentType.orEmpty()
                conn.disconnect()
                val refusal = QoderFailure.classify(status, errorText)
                if (refusal.maxTokensCap > 0) QoderFailure.rememberCap(modelKey, refusal.maxTokensCap)
                val requestSetId = body.stringOrNull("request_set_id").orEmpty()
                if (refusal.queued) {
                    if (queueBeganAt == 0L) queueBeganAt = nowMillis()
                    // 10605 排队：轮询 queue/status 直到就绪，然后重发（重发会自动换新的 request_id）
                    if (queueWaited < MAX_QUEUE_WAITS && nowMillis() < queueDeadline) {
                        val ready = waitForQueue(
                            credential = credential,
                            requestSetId = requestSetId,
                            modelKey = refusal.queueModelKey.ifEmpty { modelKey },
                            queueType = refusal.queueType,
                            requestId = body.stringOrNull("request_id").orEmpty(),
                            sessionId = body.stringOrNull("session_id").orEmpty(),
                            firstRetryAfterSeconds = refusal.retryAfterSeconds,
                            deadlineMs = queueDeadline,
                        )
                        if (ready) {
                            queueWaited++
                            hooks.onLog("Qoder 排队就绪，重发请求（第 $queueWaited 次）")
                            continue
                        }
                    }
                    // 等不到就释放这次占的排队位，别让账号一直卡在队里
                    QoderApi.releaseQueueLease(
                        credential,
                        requestSetId,
                        refusal.queueModelKey.ifEmpty { modelKey },
                        queueBeganAt.takeIf { it > 0L } ?: nowMillis(),
                    )
                }
                hooks.onLog("Qoder 拒绝（HTTP $status，code=${refusal.code}）：${refusal.message}")
                return FailedChatCall(
                    refusal.status,
                    errorJson(refusal, contentType.ifEmpty { "text/plain" }),
                )
            }

            val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
            // 上游偶尔回 JSON 而不是 SSE（例如直接给一段报错）
            if (contentType.contains("application/json") && !contentType.contains("event-stream")) {
                val text = runCatching { HttpSupport.readLimited(conn.inputStream) }.getOrDefault("")
                conn.disconnect()
                val refusal = QoderFailure.classify(502, text)
                return FailedChatCall(refusal.status, errorJson(refusal, contentType))
            }

            // 我们显式要了 identity，但上游偶尔仍会 gzip：包一层解压，别让解析器读到二进制
            val rawStream = conn.inputStream
            val encoding = conn.contentEncoding.orEmpty().trim().lowercase(Locale.ROOT)
            val upstreamStream = if (encoding == "gzip" || encoding == "x-gzip") {
                java.util.zip.GZIPInputStream(rawStream)
            } else {
                rawStream
            }

            val stream = QoderStream(
                upstream = upstreamStream,
                requestedModel = requestedModel.ifEmpty { modelKey },
                originalBody = openAi,
                onUsage = { usage -> hooks.onVerbose("qoder-usage", usage.toString()) },
                onFinish = { clean -> if (!clean) hooks.onLog("Qoder 本轮未正常收尾") },
            )

            try {
                if (streaming) {
                    return StreamingChatCall(status, stream) { conn.disconnect() }
                }
                val aggregated = try {
                    OpenAiSseAggregator.aggregate(stream, requestedModel.ifEmpty { modelKey })
                } finally {
                    conn.disconnect()
                }
                if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                    return StreamFailureChatCall(status, UpstreamError(ErrorKind.CLIENT, "Qoder 返回了空回答"))
                }
                return AggregatedChatCall(status, aggregated)
            } catch (failure: QoderStreamFailure) {
                conn.disconnect()
                // 10605 排队也可能包在 SSE 信封里（HTTP 200 但 statusCodeValue=10605），同样等队列就绪后重发
                if (failure.refusal.queued) {
                    if (queueBeganAt == 0L) queueBeganAt = nowMillis()
                    hooks.onLog("Qoder 流内排队（code=${failure.refusal.code}）：${failure.refusal.message}")
                    val requestSetId = body.stringOrNull("request_set_id").orEmpty()
                    if (queueWaited < MAX_QUEUE_WAITS && nowMillis() < queueDeadline) {
                        val ready = waitForQueue(
                            credential = credential,
                            requestSetId = requestSetId,
                            modelKey = failure.refusal.queueModelKey.ifEmpty { modelKey },
                            queueType = failure.refusal.queueType,
                            requestId = body.stringOrNull("request_id").orEmpty(),
                            sessionId = body.stringOrNull("session_id").orEmpty(),
                            firstRetryAfterSeconds = failure.refusal.retryAfterSeconds,
                            deadlineMs = queueDeadline,
                        )
                        if (ready) {
                            queueWaited++
                            hooks.onLog("Qoder 排队就绪，重发请求（第 $queueWaited 次）")
                            continue
                        }
                    }
                    QoderApi.releaseQueueLease(
                        credential,
                        requestSetId,
                        failure.refusal.queueModelKey.ifEmpty { modelKey },
                        queueBeganAt.takeIf { it > 0L } ?: nowMillis(),
                    )
                }
                return StreamFailureChatCall(failure.refusal.status, QoderFailure.toUpstreamError(failure.refusal))
            } catch (e: Exception) {
                conn.disconnect()
                hooks.onLog("Qoder 流解析异常：${NetworkErrorText.logText(e, HOST)}")
                return StreamFailureChatCall(
                    status,
                    UpstreamError(ErrorKind.CLIENT, "Qoder 响应解析失败：${e.message.orEmpty().take(160)}"),
                )
            }
        }
    }

    /**
     * 10605 排队等待（对齐上游 queueWait）。
     *
     * 轮询 `queue/status`：`isQueued == false && serviceAvailable != false` 即就绪，
     * 返回 true 让调用方重发请求；超时 / 状态不可读 / 队列卡死返回 false。
     */
    private fun waitForQueue(
        credential: QoderCredential,
        requestSetId: String,
        modelKey: String,
        queueType: String,
        requestId: String,
        sessionId: String,
        firstRetryAfterSeconds: Int,
        deadlineMs: Long,
    ): Boolean {
        var activeModel = modelKey
        var activeType = queueType
        var waitSeconds = if (firstRetryAfterSeconds > 0) firstRetryAfterSeconds.toDouble() else 30.0
        var asked = false
        var failures = 0
        var lastStuckKey = ""
        var stuckSince = nowMillis()
        while (true) {
            val now = nowMillis()
            if (now >= deadlineMs) return false
            if (asked) {
                val pauseMs = minOf(30_000L, maxOf(500L, (waitSeconds * 1000).toLong()))
                if (now + pauseMs >= deadlineMs) return false
                try {
                    Thread.sleep(pauseMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            asked = true
            if (nowMillis() >= deadlineMs) return false
            val state = try {
                QoderApi.queueStatus(credential, requestSetId, activeModel, activeType, requestId, sessionId)
            } catch (e: Exception) {
                hooks.onLog("Qoder 队列状态查询异常：${e.message.orEmpty().take(160)}")
                if (++failures >= 3) return false
                waitSeconds = 30.0
                continue
            }
            if (state == null) {
                hooks.onLog("Qoder 队列状态不可读（model=$activeModel，requestSetId=${requestSetId.take(8)}…）")
                return false
            }
            hooks.onLog(
                "Qoder 队列状态：isQueued=${state.isQueued} serviceAvailable=${state.serviceAvailable} " +
                    "retryAfter=${state.retryAfterSeconds} count=${state.queueCount} " +
                    "type=${state.queueType} sub=${state.subCode} raw=${state.raw.take(300)}",
            )
            failures = 0
            if (state.modelKey.isNotEmpty()) activeModel = state.modelKey
            if (state.queueType.isNotEmpty()) activeType = state.queueType
            waitSeconds = if (state.retryAfterSeconds > 0) state.retryAfterSeconds else 30.0
            val fingerprint = state.stuckFingerprint()
            val checkedAt = nowMillis()
            if (fingerprint.isEmpty() || fingerprint != lastStuckKey) {
                lastStuckKey = fingerprint
                stuckSince = checkedAt
            } else if (!state.ready && checkedAt - stuckSince >= STUCK_LIMIT_MS) {
                return false
            }
            if (state.ready) {
                if (state.retryAfterSeconds > 0) {
                    val postPause = minOf(30_000L, maxOf(500L, (state.retryAfterSeconds * 1000).toLong()))
                    if (nowMillis() + postPause >= deadlineMs) return false
                    try {
                        Thread.sleep(postPause)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                return nowMillis() < deadlineMs
            }
            if (!state.waiting) return false
            // p4 队列的这个组合会被上游冻在队里（等再久也不会动），直接返回
            if (activeType.equals("p4", ignoreCase = true) &&
                state.subCode.equals("RESOURCE_LIMIT", ignoreCase = true) &&
                state.queueCount in 0..1 &&
                state.retryAfterSeconds >= 60.0
            ) {
                return false
            }
        }
    }

    /**
     * 是否是 [io.synapse.core.gateway.probeModelLatency] 发的对话探针：
     * 单条 user `ping`，不带 max_tokens / tools。
     */
    private fun isProbeRequest(openAi: JsonObject): Boolean {
        if (openAi.has("max_tokens") || openAi.has("max_completion_tokens") || openAi.has("tools")) return false
        val messages = openAi.arrayOrNull("messages") ?: return false
        if (messages.size() != 1) return false
        val message = messages.get(0)?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
        if (message.stringOrNull("role").orEmpty() != "user") return false
        return message.stringOrNull("content").orEmpty() == "ping"
    }

    /**
     * 拒绝响应体：包成 OpenAI 风格的 `{"error":{...}}`，客户端才能显示成人话。
     *
     * 带上 `code` 与 `status`，方便排查「到底是排队还是真没额度」。
     */
    private fun errorJson(refusal: QoderFailure.Refusal, contentType: String): String = JsonObject().apply {
        add(
            "error",
            JsonObject().apply {
                addProperty("message", refusal.message)
                addProperty("type", errorTypeOf(refusal))
                if (refusal.code.isNotEmpty()) addProperty("code", refusal.code)
                addProperty("upstream_status", refusal.status)
                if (refusal.retryAfterSeconds > 0) addProperty("retry_after", refusal.retryAfterSeconds)
                addProperty("content_type", contentType)
            },
        )
    }.toString()

    /**
     * 挑一个真正下发的模型 key。
     *
     * 客户端没写模型名（或写了 `auto`）时，取目录里的第一个可用模型 ——
     * 上游的 `auto` 是它自己的路由键，塞进 `model_config.key` 会被拒，
     * 所以这里必须落到一个目录里真实存在的 key。
     */
    private fun pickModel(credential: QoderCredential, requested: String): String {
        if (requested.isNotEmpty()) return requested
        return credential.models.keys.firstOrNull().orEmpty()
    }

    /**
     * 请求时确认「额度用完 + 目录明确关闭这个模型」。
     *
     * 只信本次当场读到的目录（不用凭证里缓存的那份：额度刷新后上游会把模型重新打开），
     * 且用量信封必须三个池全部用完；任一读不到 / 不成立返回 null。
     * 两个读取函数可注入，供单测替换网络。
     */
    internal fun disabledModelQuotaRefusal(
        credential: QoderCredential,
        modelKey: String,
        readCatalog: (QoderCredential) -> QoderCatalogSnapshot = QoderApi::catalog,
        readUsage: (QoderCredential) -> JsonObject = QoderApi::usage,
    ): QoderFailure.Refusal? {
        val live = runCatching { readCatalog(credential) }.getOrNull() ?: return null
        if (modelKey !in live.statedOffKeys) return null
        val envelope = runCatching { readUsage(credential) }.getOrNull() ?: return null
        return QoderRefusal.refusal(live.statedOffKeys, modelKey, QoderUsage.spent(envelope))
    }

    private fun errorTypeOf(refusal: QoderFailure.Refusal): String = when {
        refusal.queued -> "rate_limit_error"
        refusal.kind == ErrorKind.QUOTA -> "insufficient_quota"
        refusal.kind == ErrorKind.SESSION_DEAD -> "authentication_error"
        refusal.kind == ErrorKind.SOFT_RATE -> "rate_limit_error"
        refusal.kind == ErrorKind.SERVER -> "server_error"
        else -> "invalid_request_error"
    }

    // ------------------------------------------------------------------ 登录

    override fun startDeviceAuth(region: String): DeviceAuthTicket = login.start()

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll = login.poll(state)

    // ------------------------------------------------------------------ 续期

    /**
     * 临期就续一次。
     *
     * 续期令牌**一次性**，所以：
     * - 只有真的临期（[REFRESH_LEAD_MS] 内）才动；
     * - 成功立刻落盘（[ProviderHooks.onAccountUpdated]），否则进程被杀就丢；
     * - 失败就返回 null（让调用方提示重新登录），不重试 —— 重试等于再花一个令牌。
     */
    private fun ensureFresh(account: ProviderAccount, credential: QoderCredential): QoderCredential? {
        if (!credential.expiresWithin(REFRESH_LEAD_MS / 1000, nowMillis())) return credential
        if (credential.refresh.isEmpty() && !(credential.deviceChat && credential.deviceRefresh.isNotEmpty())) {
            // 没有续期令牌：只能靠当前 access 继续用（它可能还能活一会儿）
            return credential
        }
        val refreshed = try {
            QoderApi.refresh(credential)
        } catch (e: Exception) {
            hooks.onLog("Qoder 续期失败：${NetworkErrorText.logText(e, HOST)}")
            return null
        }
        val updated = account.copy(secret = refreshed.toSecret())
        hooks.onAccountUpdated(updated)
        return refreshed
    }

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parseQoderCredential(account.secret) ?: return null
        val skew = maxOf(skewSeconds, 0L)
        if (!credential.expiresWithin(skew, nowMillis())) return null
        if (credential.refresh.isEmpty() && !(credential.deviceChat && credential.deviceRefresh.isNotEmpty())) return null
        synchronized(refreshLock) {
            val cached = lastRefreshed[account.uid]
            if (cached != null && !cached.expiresWithin(skew, nowMillis())) {
                return account.copy(secret = cached.toSecret())
            }
            if ((poisonedUntil[account.uid] ?: 0L) > nowMillis()) return null
            val refreshed = try {
                QoderApi.refresh(credential)
            } catch (e: Exception) {
                hooks.onLog("Qoder 续期失败：${NetworkErrorText.logText(e, HOST)}")
                // 续期令牌是一次性的：失败之后不能反复撞，直接判「需要重新登录」
                poisonedUntil = poisonedUntil + (account.uid to Long.MAX_VALUE)
                return null
            }
            lastRefreshed = lastRefreshed + (account.uid to refreshed)
            val updated = account.copy(secret = refreshed.toSecret())
            hooks.onAccountUpdated(updated)
            return updated
        }
    }

    // ------------------------------------------------------------------ 额度

    /**
     * 额度：用量信封里的三个池 + 专用资源包，外加签到状态。
     *
     * 顺手同步一次模型目录（用户点「刷新额度」时目录一起更新），失败不影响额度结果。
     */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        var credential = parseQoderCredential(account.secret) ?: return null
        credential = ensureFresh(account, credential)
            ?: return CreditInfo(0, known = false, detail = "Qoder 凭证续期失败，请重新登录", actionHint = "请重新登录 Qoder")

        val envelope = try {
            QoderApi.usage(credential)
        } catch (e: QoderApi.QoderHttpException) {
            val refusal = QoderFailure.classify(e.status, e.body)
            return CreditInfo(
                balance = 0,
                known = false,
                detail = refusal.message,
                actionHint = if (refusal.lapsed) "请重新登录 Qoder" else "",
            )
        } catch (e: Exception) {
            return CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, HOST))
        }

        // 目录同步失败只记日志：目录要一次签名请求，比用量接口脆弱
        val synced = runCatching { login.syncCatalog(credential) }
            .onFailure { hooks.onLog("Qoder 目录同步失败：${it.message.orEmpty().take(160)}") }
            .getOrNull()
        if (synced != null && (synced.models != credential.models || synced.disabledModels != credential.disabledModels)) {
            credential = synced
            hooks.onAccountUpdated(account.copy(secret = synced.toSecret()))
        }

        val detail = QoderUsage.describe(envelope)
        val spent = QoderUsage.spent(envelope)
        val packs = QoderUsage.packs(envelope).map { (name, pack) ->
            val cap = pack.get("total")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
            val used = pack.get("used")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
            QuotaPack(name = name, limit = cap, used = used, remain = (cap - used).coerceAtLeast(0L))
        }
        lastPacks = lastPacks + (account.uid to packs)

        val parts = ArrayList<String>()
        if (detail.isNotEmpty()) parts.add(detail)
        if (spent.isNotEmpty()) parts.add("额度已用完（$spent）")
        if (credential.disabledModels.isNotEmpty()) {
            parts.add("上游已下架 ${credential.disabledModels.size} 个模型")
        }
        val checkin = runCatching { QoderCheckin.status(credential) }.getOrNull()
        if (checkin != null) {
            when (checkin.outcome) {
                "claimable" -> parts.add("有奖励可领取")
                "done" -> parts.add("本轮奖励已领取")
            }
        }
        return CreditInfo(
            balance = 0,
            known = detail.isNotEmpty() || spent.isNotEmpty(),
            detail = parts.joinToString("；").ifEmpty { "已连接" },
        )
    }

    override fun creditPacks(account: ProviderAccount): List<QuotaPack> = lastPacks[account.uid].orEmpty()

    // ------------------------------------------------------------------ 签到

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> checkin(account)
        else -> ProviderActionResult.unsupported(action)
    }

    /**
     * 签到（领取奖励活动）。
     *
     * 分两步：先查（有可领的才领），再领。查询本身不发任何写操作，
     * 所以「今天没得领」不会在用户点一下之后产生任何副作用。
     */
    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val credential = parseQoderCredential(account.secret)
            ?: return ProviderActionResult.failure("凭证无法解析，请重新登录")
        val status = try {
            QoderCheckin.status(credential)
        } catch (e: Exception) {
            return ProviderActionResult.failure(NetworkErrorText.describe(e, HOST))
        }
        return when (status.outcome) {
            "done" -> ProviderActionResult.success(
                if (status.credit > 0) "本轮奖励已领取（+${status.credit} 积分）" else "本轮奖励已领取",
            )
            "claimable" -> {
                val claimed = try {
                    QoderCheckin.claim(credential, status.campaignId)
                } catch (e: Exception) {
                    return ProviderActionResult.failure(NetworkErrorText.describe(e, HOST))
                }
                when (claimed.outcome) {
                    "claimed" -> ProviderActionResult.success(claimed.message)
                    else -> ProviderActionResult.failure(claimed.message)
                }
            }
            "auth_required" -> ProviderActionResult.failure(status.message)
            "daily_disabled" -> ProviderActionResult.success(status.message)
            "not_offered", "unknown" -> ProviderActionResult.success(status.message)
            else -> ProviderActionResult.failure(status.message)
        }
    }

    override fun supportsAction(account: ProviderAccount, action: String): Boolean =
        action == ACTION_CHECKIN

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError =
        QoderFailure.toUpstreamError(QoderFailure.classify(status, body))

    // ------------------------------------------------------------------ 导入

    /**
     * 粘贴导入：接受完整凭证 JSON，或一段 `uid|access|machineId` 形式的简写。
     *
     * 简写形式是为了让用户能手工搬一个账号：三个值都是明文可见的（access 是 token，
     * machineId 是 UUID），不需要重新走一遍设备流。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("{")) {
            val credential = parseQoderCredential(text) ?: return null
            // 导入时校验一次：能读到用量才算真的能用，否则用户会在第一次发消息时才发现
            val verified = runCatching { QoderApi.usage(credential) }.isSuccess
            if (!verified) {
                hooks.onLog("Qoder 导入：凭证未能通过用量接口校验，仍然保存但可能已失效")
            }
            return ProviderAccount(
                providerId = ID,
                uid = credential.uid,
                nickname = credential.name.ifEmpty { credential.email.ifEmpty { "Qoder" } },
                secret = credential.toSecret(),
            )
        }
        val parts = text.split('|')
        if (parts.size < 2) return null
        val uid = parts[0].trim()
        val access = parts[1].trim()
        if (uid.isEmpty() || access.isEmpty()) return null
        val machineId = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { QoderCrypto.hexId() }
        val credential = QoderCredential(
            access = access,
            deviceToken = access,
            deviceChat = true,
            uid = uid,
            machineId = machineId,
            expiresAt = nowMillis() + DEFAULT_IMPORT_TTL_MS,
        )
        val synced = runCatching { login.syncCatalog(credential) }.getOrNull()
        val finalCredential = synced ?: credential
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = "Qoder",
            secret = finalCredential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ 状态

    private val refreshLock = Any()

    @Volatile
    private var lastRefreshed: Map<String, QoderCredential> = emptyMap()

    @Volatile
    private var poisonedUntil: Map<String, Long> = emptyMap()

    @Volatile
    private var lastPacks: Map<String, List<QuotaPack>> = emptyMap()

    companion object {
        const val ID = "qoder"

        const val HOST = "qoder.cn"

        /**
         * 没有默认模型：Qoder 的模型必须从目录里挑（上游的 `auto` 只是它自己的路由键，
         * 塞进 `model_config.key` 会被拒）。客户端不写模型名时取目录里的第一个。
         */
        const val DEFAULT_MODEL = ""

        private const val CONNECT_TIMEOUT_MS = 15_000

        /** 读超时要够长：思考型模型的第一个字节可能要等一分多钟。 */
        private const val READ_TIMEOUT_MS = 300_000

        /** 续期余量：到期前 2 分钟就换新的，避免请求正好撞在过期瞬间。 */
        private const val REFRESH_LEAD_MS = 120_000L

        /** 手工导入的凭证按 24 小时有效期算（上游没给，只能保守估）。 */
        private const val DEFAULT_IMPORT_TTL_MS = 24L * 60 * 60 * 1000

        /** 单次对话请求的排队等待预算（对齐上游 180 秒）。 */
        private const val QUEUE_BUDGET_MS = 180_000L

        /** 测速探针的排队等待预算（对齐上游 ownsContext 的 20 秒）。 */
        private const val PROBE_QUEUE_BUDGET_MS = 20_000L

        /** 一轮请求最多等几次队列就绪（对齐上游 queueWaited < 10）。 */
        private const val MAX_QUEUE_WAITS = 10

        /** 队列状态长时间不变（卡死）的判定阈值（对齐上游 5 分钟）。 */
        private const val STUCK_LIMIT_MS = 5 * 60 * 1000L
    }
}
