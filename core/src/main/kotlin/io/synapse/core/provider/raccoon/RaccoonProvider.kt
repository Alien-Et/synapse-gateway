package io.synapse.core.provider.raccoon

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
import io.synapse.core.provider.LineTransformStream
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.PasswordLoginSupport
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.provider.ProviderModel
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.PointsBill
import io.synapse.core.provider.PointsBillListView
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.provider.StreamFailureChatCall
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.WebLoginSupport
import io.synapse.core.provider.WebLoginTicket
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.queryParam
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.firstLong
import io.synapse.core.util.firstString
import io.synapse.core.util.jwtClaim
import io.synapse.core.util.jwtClaimLong
import io.synapse.core.util.longOrNull
import io.synapse.core.util.newCompletionId
import io.synapse.core.util.objOrNull
import io.synapse.core.util.randomHex
import io.synapse.core.util.stringOrNull
import io.synapse.core.util.NetworkErrorText
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime

/**
 * 商汤「小浣熊」（`xiaohuanxiong.com`）的插件账号通道。
 *
 * 登录是网页回调：浏览器打开 `/login?appname=Raccoon&redirect=<回调>`，用户登录后重定向回
 * 回调地址并带上 `authorization_code`，再换 access/refresh token。
 *
 * 对话端点 `POST /api/plugin/llm/v1/chat-completions` 虽然字段名接近 OpenAI，但**真正的
 * OpenAI 结构被包在 `data` 里**（外层是 `{"status":{...},"data":{...}}`），且请求体
 * `max_tokens` 保持标准名；响应流带外层包裹，需逐行翻译回标准 OpenAI SSE。
 * 这些差异全部封在本类内部，网关侧零感知。
 */
class RaccoonProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val host: String = HOST,
) : Provider, WebLoginSupport, PasswordLoginSupport {

    override val id: String = ID
    override val displayName: String = "商汤"
    override val authKind: AuthKind = AuthKind.WEBVIEW_CALLBACK
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN, ProviderCapability.POINTS_BILLS)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parse(it) } ?: run {
            // 没有账号不算「失败」——登录前本就不该有模型，不能报红吓人。
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        }
        val models = toProviderModels(catalogFor(credential, account?.uid.orEmpty()))
        if (models.isNotEmpty()) {
            return ProviderModelCatalogView(models, fromFallback = false, error = "")
        }
        // 目录读不到（上游拒绝/网络失败）：退到内置兜底清单并明说，比空列表 + 报错有用得多
        hooks.onLog("小浣熊：模型目录读不到，使用内置兜底清单")
        return ProviderModelCatalogView(toProviderModels(RACCOON_FALLBACK_MODELS), fromFallback = true, error = "")
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        if (model.isEmpty() || model == "auto") return DEFAULT_MODEL
        return model
    }

    override fun hosts(): List<String> = listOf("xiaohuanxiong.com")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")
        // 已确定过期、且刷新刚刚连续失败：如实报一个**可重试**的错误。
        // 不能带着过期 token 打上游——那会拿到 401，被分类成 SESSION_DEAD 而把账号硬禁用，
        // 一次瞬时刷新失败就变成了用户看到的「登录失效」。连续失败超过上限就不再护着，
        // 让真正的死会话（refresh_token 已被吊销）照常暴露出来。
        if (shouldShieldExpiredCredential(
                expiresAt = credential.expiresAt,
                streak = synchronized(refreshLock) { refreshFailureStreak[account.uid] ?: 0 },
                nowSeconds = nowMillis() / 1000,
            )
        ) {
            return FailedChatCall(503, "凭证已过期且刷新未成功，稍后会自动重试")
        }
        val streaming = isStreamingBody(openAiBody)
        val requested = resolveModel(requestedModelOf(openAiBody))
        var body = prepareRaccoonBody(openAiBody)
        // SenseNova 6.8 Flash 对「回放的 reasoning 别名」必回 400：只在 assistant 消息
        // 同时带 reasoning 与 reasoning_content 时删掉 reasoning（单独的 reasoning 是
        // 真实思考文本，保留），user/tool 消息从不碰。
        raccoonStripFlashReasoningAlias(body)?.let { body = it }
        // 一个 arguments 为空的工具会把整轮 400 掉：补上 type: object 与空 properties
        raccoonObjectParams(body)?.let { body = it }
        // 会话身份：桌面客户端的每个请求都带会话 id（整段对话不变）与轮次 id（每条提问
        // 一个）。没有它同样是 200109 风控眼里的「非官方客户端」。
        val parsedBody = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        val session = raccoonSessionFor(account.uid, parsedBody)
        val turn = raccoonTurnOf(session, parsedBody)
        // 思考档位与模型写法都取自账号自己的目录；目录读不到就按原样发，不硬挡对话
        var catalog = catalogFor(credential, account.uid)
        if (catalog.isNotEmpty()) {
            raccoonApplyThinkingLevel(body, raccoonThinkingOf(requested, catalog))?.let { body = it }
        }
        if (catalog.isNotEmpty()) {
            var sent = raccoonModelFor(requested, catalog.map { it.id })
            if (sent == null) {
                // 目录可能是旧的：强制重读一次。仍不认识就拒绝——付费账号对不认识的 id
                // 会静默换成默认模型计费（实测），宁可拒绝也不能盲发。
                catalog = catalogFor(credential, account.uid, force = true)
                if (catalog.isEmpty()) {
                    sent = requested
                } else {
                    sent = raccoonModelFor(requested, catalog.map { it.id })
                        ?: return FailedChatCall(
                            404,
                            "商汤小浣熊：这个账号不提供模型 $requested（model_not_found）",
                        )
                }
            }
            if (sent != requested) raccoonWithModel(body, sent)?.let { body = it }
            val vendorId = sent.substringAfterLast('/')
            catalog.firstOrNull { it.id == vendorId }
                ?.takeIf { it.outputNamed && it.output > 0 }
                ?.let { entry ->
                    // 只有目录明示的输出上限才截：猜测值从不缩短请求
                    raccoonCapOutput(body, entry.output)?.let { body = it }
                }
        }

        val headers = clientChatHeaders(credential, session, turn)
        val conn = try {
            open("$host$PATH_CHAT", body, headers)
        } catch (e: Exception) {
            hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, host))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, host))
        }
        // 优先用 v2（桌面客户端通道，与能用的反代实现一致）；v1 只在 v2 不存在时回退。
        if (status == 404) {
            conn.disconnect()
            val fallback = try {
                open("$host$PATH_CHAT_V1", body, headers)
            } catch (e: Exception) {
                hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, host))
            }
            val v1Status = try {
                fallback.responseCode
            } catch (e: Exception) {
                fallback.disconnect()
                hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, host))
            }
            return finishChat(fallback, v1Status, streaming, requested)
        }
        // 一个带循环 $ref 的工具会在生成前被整轮 400（400 tools[N].… contains cyclic $ref）：
        // 把递归就地裁掉重发一次，模型/档位/上限等已就绪的改写全部保留。
        if (status == 400) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            val cut = if (Regex("\\bcyclic \\${'$'}ref", RegexOption.IGNORE_CASE).containsMatchIn(errorBody)) {
                raccoonUncycledTools(body)
            } else {
                null
            }
            if (cut == null) {
                val message = extractMessage(errorBody)
                    .ifEmpty { errorBody.trim().take(300) }
                    .ifEmpty { "上游拒绝请求（HTTP 400）" }
                return FailedChatCall(400, message)
            }
            val retry = try {
                open("$host$PATH_CHAT", cut, headers)
            } catch (e: Exception) {
                hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, host))
            }
            val retryStatus = try {
                retry.responseCode
            } catch (e: Exception) {
                retry.disconnect()
                hooks.onLog("小浣熊请求异常：${NetworkErrorText.logText(e, host)}")
                return FailedChatCall(0, NetworkErrorText.describe(e, host))
            }
            return finishChat(retry, retryStatus, streaming, requested)
        }
        return finishChat(conn, status, streaming, requested)
    }

    private fun finishChat(
        conn: HttpURLConnection,
        status: Int,
        streaming: Boolean,
        model: String,
    ): ChatCall {
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }

        val contentType = conn.contentType.orEmpty()
        val stream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            val translator = RaccoonSseTranslator(newCompletionId(), model, nowMillis() / 1000)
            val transformed = LineTransformStream(
                source = stream,
                transform = { line -> translator.translate(line) },
                onFinish = { translator.close() },
            )
            if (streaming) {
                return StreamingChatCall(status, transformed) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(transformed, model)
            } finally {
                conn.disconnect()
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return emptyUpstreamFailure(status, contentType, aggregated)
            }
            return AggregatedChatCall(status, aggregated)
        }

        val text = runCatching { stream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        if (text.isBlank()) return emptyUpstreamFailure(status, contentType, text)
        val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return StreamFailureChatCall(
                status,
                UpstreamError(ErrorKind.CLIENT, "上游响应不是合法 JSON（HTTP $status）：${text.trim().take(200)}"),
            )
        val bizCode = parsed.objOrNull("status")?.longOrNull("code") ?: 0L
        if (bizCode != 0L) {
            val message = extractMessage(text).ifEmpty { "上游业务错误（code=$bizCode）" }
            return StreamFailureChatCall(status, UpstreamError(ErrorKind.CLIENT, message))
        }
        val completion = jsonToCompletion(parsed, model) ?: return StreamFailureChatCall(
            status,
            UpstreamError(ErrorKind.CLIENT, "上游响应缺少 choices（HTTP $status）：${text.trim().take(200)}"),
        )
        if (OpenAiSseAggregator.isEmptyCompletion(completion)) {
            return emptyUpstreamFailure(status, contentType, completion)
        }
        if (streaming) {
            return StreamingChatCall(
                status,
                OpenAiSseAggregator.completionAsSse(completion).byteInputStream(StandardCharsets.UTF_8),
            )
        }
        return AggregatedChatCall(status, completion)
    }

    /** 上游 200 但没给出任何内容：保持可检测的失败，不能报成「成功的空回复」。 */
    private fun emptyUpstreamFailure(status: Int, contentType: String, raw: String): ChatCall = StreamFailureChatCall(
        status,
        UpstreamError(
            ErrorKind.CLIENT,
            "上游返回了空响应（HTTP $status，Content-Type: ${contentType.ifEmpty { "—" }}" +
                if (raw.isBlank()) "）" else "，片段：${raw.trim().take(120)}）",
        ),
    )

    /** 把上游响应里的 choices 包成标准 `chat.completion`。 */
    private fun jsonToCompletion(envelope: JsonObject, model: String): String? {
        val data = envelope.objOrNull("data")
        val rawChoices = data?.arrayOrNull("choices") ?: envelope.arrayOrNull("choices") ?: return null
        // web 通道非流式的 choices[].delta 是字符串，需转成标准 message；OpenAI 风格的 message 直接透传。
        val choices = JsonArray().apply {
            for (element in rawChoices) {
                val choice = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val out = JsonObject()
                out.addProperty("index", choice.longOrNull("index")?.toInt() ?: 0)
                val message = choice.objOrNull("message")
                when {
                    message != null -> out.add("message", message)
                    choice.get("delta")?.isJsonPrimitive == true -> out.add(
                        "message",
                        JsonObject().apply {
                            addProperty("role", "assistant")
                            addProperty("content", choice.get("delta").asString)
                        },
                    )
                    else -> out.add("message", JsonObject().apply { addProperty("role", "assistant"); addProperty("content", "") })
                }
                out.addProperty("finish_reason", choice.stringOrNull("finish_reason").orEmpty().ifEmpty { "stop" })
                add(out)
            }
        }
        return JsonObject().apply {
            addProperty("id", data?.stringOrNull("id")?.takeIf { it.isNotEmpty() } ?: newCompletionId())
            addProperty("object", "chat.completion")
            addProperty("created", nowMillis() / 1000)
            addProperty("model", model)
            add("choices", choices)
            (data?.objOrNull("usage") ?: envelope.objOrNull("usage"))?.let { add("usage", it) }
        }.toString()
    }

    /** 查询可用积分余额（web 通道）。 */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parse(account) ?: return null
        return try {
            val (status, text) = getJson("$host$PATH_BALANCE", jsonHeaders(credential))
            if (status !in 200..299) {
                return CreditInfo(0, known = false, detail = "上游 HTTP $status" + bodySnippet(text))
            }
            val data = envelopeData(text) ?: return CreditInfo(0, known = false, detail = "响应缺少 data")
            // 不能走 firstLong：它把 0 当「未提供」，而积分真的是 0 与字段缺失必须区分——
            // 字段缺失要报 known=false（界面显示「—」），不能显示成「积分 0」。
            val points = BALANCE_POINT_KEYS.firstNotNullOfOrNull { data.longOrNull(it) }
                ?: return CreditInfo(0, known = false, detail = "响应里没有积分字段（键：${data.keySet().joinToString(",")}）")
            CreditInfo(points, known = true, detail = "可用积分 $points")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, host))
        }
    }

    override fun classify(status: Int, body: String): UpstreamError {
        // 200109：账号被临时限制（异常调用/非官方客户端访问），限「几小时」且不支持提前恢复。
        // 按普通限流短冷却会立刻重试，每次被拒都在加深风控——给满 3 小时冷却。
        if (status == 429 && raccoonSaidCode(body, RESTRICTED_CODE)) {
            val said = extractMessage(body).ifEmpty { "检测到异常调用或非官方客户端访问" }
            val suffix = if (said.contains(RESTRICTED_CODE.toString())) "" else " [$RESTRICTED_CODE]"
            return UpstreamError(
                ErrorKind.SOFT_RATE,
                "$said$suffix（这个账号暂停使用 3 小时）",
                RESTRICTED_CODE,
                RESTRICTED_REST_MS,
            )
        }
        // 1000007：积分余额不足。与登录态无关，绝不能判 SESSION_DEAD；目录里标限免的
        // 模型也可能要求账户里有余额才放行，这句必须讲给用户听。
        if (status == 400 && raccoonSaidCode(body, CREDITS_CODE)) {
            return UpstreamError(
                ErrorKind.QUOTA,
                "积分余额不足，请充值后重试（目录里标为限免的模型，也可能要求账户里有余额才会放行）",
                CREDITS_CODE,
            )
        }
        val message = extractMessage(body).ifEmpty { "上游 HTTP $status" + bodySnippet(body) }
        val kind = when {
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, message)
    }

    /** 200109/1000007 的识别：code 出现在顶层、error 下，或写在文案里（「… [200109]」）。 */
    private fun raccoonSaidCode(body: String, code: Long): Boolean {
        if (body.contains("[$code]")) return true
        val parsed = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return false
        val candidates = listOf(parsed.stringOrNull("code"), parsed.objOrNull("error")?.stringOrNull("code"))
        return candidates.any { it?.trim() == code.toString() }
    }

    // ------------------------------------------------------------------ 凭证刷新

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        val nowSeconds = nowMillis() / 1000
        if (credential.expiresAt > 0 && credential.expiresAt - nowSeconds > skewSeconds) return null
        if (credential.refreshToken.isEmpty()) return null
        synchronized(refreshLock) {
            // 锁内复查：并发请求跨入同一临期窗口时，复用别的线程刚刷出的凭证，绝不重复刷新。
            // 必须返回新凭证——返回 null 会让调用方拿旧 token 去请求（直接 401）。
            val cached = lastRefreshed[account.uid]
            if (cached != null && cached.expiresAt - nowSeconds > skewSeconds) {
                return toProviderAccount(cached, existingUid = account.uid)
            }
            // 失败冷却：刷新失败后短时间内不再重打，否则 token 被吊销后会按请求频率轰炸端点。
            val failedAt = lastRefreshFailedAt[account.uid]
            if (failedAt != null && nowSeconds - failedAt < REFRESH_COOLDOWN_SECONDS) return null
            // 上游该端点若不可用（404/405/400），安全降级为 null：宁可过期后由 401 触发重新登录，
            // 也不要在这里抛异常或清空凭证误伤账号。
            // 失败原因用局部变量带出来：refreshFailed() 返回 ProviderAccount?，
            // 放进 runCatching 会让整个表达式的类型退化成 Any。
            var failure: String? = null
            val refreshed: Credential? = runCatching {
                val (status, text) = postJson(
                    "$host$PATH_REFRESH",
                    JsonObject().apply { addProperty("refresh_token", credential.refreshToken) }.toString(),
                    jsonHeaders(credential),
                )
                if (status !in 200..299) {
                    failure = "HTTP $status"
                    return@runCatching null
                }
                val data = envelopeData(text)
                if (data == null) {
                    failure = "响应不是预期信封"
                    return@runCatching null
                }
                val access = data.firstString("access_token", "accessToken")
                if (access.isEmpty()) {
                    failure = "响应里没有 access_token"
                    return@runCatching null
                }
                credential.copy(
                    accessToken = access,
                    refreshToken = data.firstString("refresh_token", "refreshToken").ifEmpty { credential.refreshToken },
                    // 绝不能沿用旧 expiresAt：能走到刷新就说明旧值已临期，沿用会让之后每个请求
                    // 都再刷一次（刷新频率 = 请求频率），正是上游风控吊销 token 的触发条件。
                    expiresAt = resolveRefreshedExpiry(data.firstLong("expires_in", "expiresIn"), access, nowSeconds),
                )
            }.getOrNull()
            if (refreshed == null) {
                return refreshFailed(account.uid, nowSeconds, failure ?: "未知原因")
            }
            lastRefreshed = lastRefreshed + (account.uid to refreshed)
            if (lastRefreshFailedAt.containsKey(account.uid)) lastRefreshFailedAt = lastRefreshFailedAt - account.uid
            if (refreshFailureStreak.containsKey(account.uid)) refreshFailureStreak = refreshFailureStreak - account.uid
            return toProviderAccount(refreshed, existingUid = account.uid)
        }
    }

    /** 记录一次刷新失败并返回 null（调用方据此沿用旧凭证/除障）。 */
    private fun refreshFailed(uid: String, nowSeconds: Long, detail: String): ProviderAccount? {
        hooks.onLog("小浣熊刷新凭证失败（$uid）：$detail")
        lastRefreshFailedAt = lastRefreshFailedAt + (uid to nowSeconds)
        refreshFailureStreak = refreshFailureStreak + (uid to ((refreshFailureStreak[uid] ?: 0) + 1))
        return null
    }

    /**
     * 刷新的结果是否可信：已确定过期、且刷新刚刚连续失败时，别再带过期 token 打上游。
     *
     * 带过期 token 会拿到 401 → 被分类成 SESSION_DEAD → 账号被硬禁用，
     * 一次瞬时刷新失败就成了用户看到的「登录失效」。连续失败超过上限就不再护着，
     * 让真正被吊销的会话照常暴露出来。
     */
    internal fun shouldShieldExpiredCredential(expiresAt: Long, streak: Int, nowSeconds: Long): Boolean {
        if (expiresAt <= 0) return false
        if (expiresAt > nowSeconds) return false
        return streak in 1..MAX_SHIELD_STREAK
    }

    /**
     * 刷新后的绝对过期时间：响应里的绝对/相对时间 → 新 access_token 的 JWT `exp` → 保守兜底 TTL。
     *
     * 绝不能沿用旧值（理由见 refreshAccount 里的注释）。
     * [expiresInOrAt] 同时兼容「相对秒数」与「绝对秒级时间戳」两种上游口径。
     */
    internal fun resolveRefreshedExpiry(expiresInOrAt: Long, accessToken: String, nowSeconds: Long): Long {
        val absolute = when {
            expiresInOrAt <= 0 -> 0L
            // 小于 100 年的秒数按「相对时长」解释，否则按绝对时间戳
            expiresInOrAt > 3_155_760_000L -> 0L
            expiresInOrAt > nowSeconds -> expiresInOrAt
            else -> nowSeconds + expiresInOrAt
        }
        if (absolute > nowSeconds) return absolute
        return jwtClaimLong(accessToken, "exp") ?: (nowSeconds + REFRESH_FALLBACK_TTL_SECONDS)
    }

    // ------------------------------------------------------------------ 网页登录

    /**
     * 修历史遗留的 uid：早期版本把 JWT 的 `iss`（签发方，同站点所有用户同一个值）当成了用户 id，
     * 于是所有小浣熊账号在池里共用一个 key，后登录的覆盖前一个。
     *
     * 只在**能确定**旧 uid 就是那个 iss、且能从 JWT 算出真实用户标识时才返回新账号；
     * 拿不准一律返回 null，交给用户手动处理，不猜。
     */
    override fun migrateAccount(account: ProviderAccount): ProviderAccount? {
        val credential = parse(account) ?: return null
        val issuer = jwtClaim(credential.accessToken, "iss")
        if (issuer.isEmpty() || account.uid != issuer) return null
        val userId = jwtClaim(credential.accessToken, "user_id", "userId", "uid", "sub")
        if (userId.isEmpty() || userId == issuer) return null
        return toProviderAccount(credential.copy(userId = userId), existingUid = userId)
    }

    override fun beginWebLogin(callbackUrl: String, region: String): WebLoginTicket {
        // 不要带 login_source=desktop：授权页会走 `office-raccoon://auth/callback` 自定义 scheme 分支
        // （手机上没有 App 能接），反而不回 redirect。不传时授权页才把 `?authorization_code=…` 回推到 callbackUrl。
        val loginUrl = "$host$PATH_LOGIN" +
            "?appname=" + enc(APP_NAME) +
            "&redirect=" + enc(callbackUrl)
        return WebLoginTicket(randomHex(16), loginUrl, callbackUrl)
    }

    override fun completeWebLogin(callbackUrl: String): ProviderAccount {
        val code = queryParam(callbackUrl, "authorization_code").orEmpty()
        if (code.isEmpty()) throw IllegalStateException("回调链接缺少 authorization_code")
        val (status, text) = postJson(
            "$host$PATH_LOGIN_WITH_CODE",
            JsonObject().apply { addProperty("authorization_code", code) }.toString(),
            emptyMap(),
        )
        if (status !in 200..299) {
            throw IllegalStateException(extractMessage(text).ifEmpty { "换取凭证失败（HTTP $status）" })
        }
        val data = envelopeData(text) ?: throw IllegalStateException("换取凭证响应异常：${text.take(200)}")
        val accessToken = data.firstString("access_token", "accessToken")
        val refreshToken = data.firstString("refresh_token", "refreshToken")
        if (accessToken.isEmpty()) throw IllegalStateException("换取凭证响应缺少 access_token")
        return credentialFromTokens(accessToken, refreshToken)
    }

    /** 手机号 + 密码登录（支持 +86/+852/+853/+81）。 */
    override fun loginByPassword(phone: String, password: String): ProviderAccount {
        if (password.isEmpty()) throw IllegalArgumentException("密码不能为空")
        val (nation, number) = raccoonSplitPhone(phone)
        val (status, text) = postJson(
            "$host$PATH_IAM_PASSWORD_LOGIN",
            JsonObject().apply {
                addProperty("nation_code", nation)
                addProperty("phone", raccoonEncryptCredential(number))
                addProperty("password", raccoonEncryptCredential(password))
            }.toString(),
            mapOf("Origin" to host, "Referer" to "$host/login"),
        )
        if (status !in 200..299) {
            throw IllegalStateException(extractMessage(text).ifEmpty { "密码登录失败（HTTP $status）" })
        }
        val data = envelopeData(text) ?: throw IllegalStateException("密码登录响应异常：${text.take(200)}")
        val access = data.firstString("access_token", "accessToken")
        val refresh = data.firstString("refresh_token", "refreshToken")
        if (access.isEmpty()) {
            throw IllegalStateException(extractMessage(text).ifEmpty { "密码登录响应缺少 access_token" })
        }
        return credentialFromTokens(access, refresh)
    }

    /** access/refresh token → 账号（昵称/组织/uid 从 token 与 user_info 解）。 */
    private fun credentialFromTokens(accessToken: String, refreshToken: String): ProviderAccount {
        var nickname = jwtClaim(accessToken, "name")
        var pro = false
        var orgCode = ""
        val userInfo = runCatching { fetchUserInfo(accessToken) }.getOrNull()
        if (userInfo != null) {
            nickname = userInfo.firstString("name", "nickname", "nick_name", "username").ifEmpty { nickname }
            pro = userInfo.boolOrNull("pro") == true
            orgCode = firstOrgCode(userInfo)
        }
        // 账号标识取值顺序（对照 Buddy2api 的 providers/xiaohuanxiong/store.py）：
        // 1. JWT 的用户声明——实测可用且每个账号都不同；
        // 2. user_info 里的 id 字段（仅当 JWT 没给时）——不首选是因为上游该接口的 id 语义不稳定；
        // 3. 由 refresh_token 派生（不是 access_token，后者每次登录都轮换）。
        var userId = jwtClaim(accessToken, "user_id", "userId", "uid", "sub")
        if (userId.isEmpty() && userInfo != null) {
            userId = userInfo.firstString("userId", "user_id", "uid", "id", "sub")
        }

        val credential = Credential(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAt = jwtClaimLong(accessToken, "exp") ?: 0L,
            userId = userId,
            nickname = nickname,
            orgCode = orgCode,
        )
        if (pro) hooks.onLog("小浣熊：账号为 Pro，可用 Pro 模型")
        return toProviderAccount(credential)
    }

    /** 粘贴回调链接导入：与网页登录同一条换取链路。 */
    override fun importCredentials(raw: String): ProviderAccount? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return completeWebLogin(trimmed)
    }

    /** 供应商专属动作（web 通道）。 */
    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> checkin(account)
        else -> ProviderActionResult.unsupported(action)
    }

    /**
     * 领取今日积分（「签到」）。
     *
     * 对照 Buddy2api 的 `providers/xiaohuanxiong/quota.py`（实测可用）：
     * 1. 先拉今天的积分流水，算出今日已到账多少；
     * 2. GET `/api/web/office/v3/setting_info`——它会触发上游的每日发放，
     *    响应里 `data.point_grant_popups` / `data.point_grant_toast` 表示确实触发了；
     * 3. 再拉一次流水对比：变多就是本次领到，没变但已有记录就是今日已领。
     *
     * 从前用的是 `desktop/v1/login/points/grant`（桌面端登录奖励，不是每日领取），
     * 所以点了没反应——这就是「签到不起作用」的根因。
     */
    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        return try {
            val before = todayGrantedPoints(credential)
            val (status, text) = getJson("$host$PATH_SETTING_INFO", jsonHeaders(credential) + desktopHeaders())
            val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            val code = payload?.get("code")?.takeIf { it.isJsonPrimitive }?.asLong
            if (status !in 200..299 || (code != null && code != 0L)) {
                val message = payload?.let { extractMessage(text) }.orEmpty()
                return ProviderActionResult.failure(
                    message.ifEmpty { "每日发放失败（HTTP $status）" },
                )
            }
            val after = todayGrantedPoints(credential)
            val data = payload?.objOrNull("data")
            val triggered = data?.boolOrNull("point_grant_popups") == true ||
                data?.boolOrNull("point_grant_toast") == true
            when {
                after > before -> ProviderActionResult.success("签到成功，+${after - before} 积分")
                after > 0 -> ProviderActionResult.success("今日已领取（今日共 +$after 积分）")
                triggered -> ProviderActionResult.success("已触发每日发放")
                else -> ProviderActionResult.failure("今日未发放新积分（小浣熊每日积分由服务端自动发放，无需点击签到）")
            }
        } catch (e: Exception) {
            ProviderActionResult.failure(NetworkErrorText.describe(e, host))
        }
    }

    /** 今日已到账的正积分合计（按积分流水的 created_at 判日）。 */
    private fun todayGrantedPoints(credential: Credential): Long {
        val (status, text) = runCatching {
            getJson("$host$PATH_BILLS?paging.limit=20&paging.offset=0", jsonHeaders(credential))
        }.getOrNull() ?: return 0L
        if (status !in 200..299) return 0L
        val data = envelopeData(text) ?: return 0L
        val rows = data.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: data.get("bills")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: data.get("list")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return 0L
        val today = java.time.LocalDate.now()
        var total = 0L
        for (element in rows) {
            val row = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val points = row.get("points")?.takeIf { it.isJsonPrimitive }?.asLong ?: continue
            if (points <= 0) continue
            val created = row.get("created_at")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (created.isEmpty()) continue
            // 兼容 ISO-8601（带 Z/偏移）与「yyyy-MM-dd HH:mm:ss」两种形态
            val day = runCatching {
                java.time.OffsetDateTime.parse(created).toLocalDate()
            }.recoverCatching {
                java.time.LocalDateTime.parse(created.replace(' ', 'T')).toLocalDate()
            }.getOrNull() ?: continue
            if (day == today) total += points
        }
        return total
    }

    /** 积分流水（`/api/web/points/v1/bills`），最近 [POINTS_BILLS_LIMIT] 条。 */
    override fun pointsBills(account: ProviderAccount): PointsBillListView? {
        val credential = parse(account) ?: return null
        val url = "$host$PATH_BILLS?paging.limit=$POINTS_BILLS_LIMIT&paging.offset=0&type=all"
        val (status, text) = getJson(url, jsonHeaders(credential))
        if (status !in 200..299) throw IllegalStateException("积分明细 HTTP $status")
        val data = envelopeData(text) ?: throw IllegalStateException("积分明细响应缺少 data")
        val items = data.arrayOrNull("items") ?: return PointsBillListView(emptyList())
        return PointsBillListView(
            items.mapNotNull { element ->
                val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                PointsBill(
                    id = item.firstString("bill_id", "id"),
                    title = item.firstString("event_name", "title", "biz_type").ifEmpty { "积分变动" },
                    // 不能用 firstLong：它把 ≤ 0 当作「未提供」，会把支出（负数）吞成 0。
                    points = item.longOrNull("points") ?: item.longOrNull("amount") ?: 0L,
                    bizType = item.firstString("biz_type"),
                    createdAtMillis = isoMillisOf(item.firstString("created_at", "createdAt")),
                )
            },
        )
    }

    // ------------------------------------------------------------------ 上游

    // ------------------------------------------------------------------ 模型目录

    private data class CatalogCache(val at: Long, val models: List<RaccoonCatalogModel>)

    private val catalogLock = Any()

    @Volatile
    private var catalogCache: Map<String, CatalogCache> = emptyMap()

    /**
     * 账号自己的模型目录（10 分钟缓存）。
     *
     * 拉取失败时沿用缓存里的旧目录；完全没有就返回空——对话按原样发请求，列表展示退到
     * 内置兜底清单。目录被上游拒绝（200114）时报错要写清是哪边拒的，它不是登录态问题。
     */
    private fun catalogFor(credential: Credential, uid: String, force: Boolean = false): List<RaccoonCatalogModel> {
        val key = uid.ifEmpty { credential.accessToken.hashCode().toString() }
        if (!force) {
            synchronized(catalogLock) {
                catalogCache[key]?.takeIf { nowMillis() - it.at < CATALOG_TTL_MS }?.let { return it.models }
            }
        }
        return try {
            val (status, text) = getJson("$host$PATH_MODELS", jsonHeaders(credential))
            if (status !in 200..299) throw IllegalStateException(catalogRefusal(status, text))
            val models = raccoonParseCatalog(text)
            if (models.isEmpty()) throw IllegalStateException("上游返回空模型目录")
            synchronized(catalogLock) { catalogCache = catalogCache + (key to CatalogCache(nowMillis(), models)) }
            models
        } catch (e: Exception) {
            hooks.onLog("小浣熊拉取模型目录失败：${e.message ?: "未知错误"}")
            synchronized(catalogLock) { catalogCache[key] }?.models ?: emptyList()
        }
    }

    /** 目录被拒时的报错文案：200114 是上游拒绝模型服务，不是凭证问题。 */
    private fun catalogRefusal(status: Int, body: String): String {
        val message = extractMessage(body).ifEmpty { bodySnippet(body) }
        if (body.contains(NO_SERVICE_CODE.toString())) {
            return "HTTP $status [$NO_SERVICE_CODE] 上游拒绝模型服务：" +
                message.ifEmpty { "当前请求无权访问模型服务" }
        }
        return "模型接口 HTTP $status${message.take(160)}"
    }

    /**
     * 目录条目 → UI 模型。付费账号目录给每个 id 加 -p 后缀、免费账号不加，同一模型两种
     * 写法并存时只留一条（裸 id 优先），否则每个模型在选择器里出现两次。
     */
    private fun toProviderModels(entries: List<RaccoonCatalogModel>): List<ProviderModel> {
        val merged = LinkedHashMap<String, RaccoonCatalogModel>()
        for (entry in entries) {
            val bare = entry.id.removeSuffix("-p")
            val existing = merged[bare]
            if (existing == null || (existing.id.endsWith("-p") && !entry.id.endsWith("-p"))) {
                merged[bare] = entry
            }
        }
        return merged.values.map { entry ->
            ProviderModel(
                id = entry.id.removeSuffix("-p"),
                name = entry.name,
                contextWindow = entry.context,
                extra = buildMap {
                    val base = entry.rateBase
                    if (base != null && base > 0) put("rate", formatRate(base) + "×")
                    if (entry.rateEffective != null && base != null && entry.rateEffective != base) {
                        put("rateDiscount", formatRate(entry.rateEffective) + "×")
                        if (entry.discountName.isNotEmpty()) put("rateDiscountTag", entry.discountName)
                        entry.discountEnd.takeIf { it.isNotEmpty() }
                            ?.let { raccoonFormatDiscountEnd(it) }
                            ?.let { put("rateDiscountUntil", it) }
                    }
                    if (entry.free) put("free", "true")
                    if (entry.images) put("vision", "true")
                    if (entry.output > 0) put("maxOutput", entry.output.toString())
                    if (entry.reasoning) put("reasoning", "true")
                    entry.thinking?.let { thinking ->
                        put("thinkingLevels", thinking.levels.joinToString("/") { it.value })
                    }
                },
            )
        }
    }

    /** 倍率显示：整数不带小数点（1 → `1`），小数最多两位（0.75 → `0.75`）。 */
    private fun formatRate(value: Double): String =
        if (value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        }

    private fun fetchUserInfo(accessToken: String): JsonObject? {
        val (status, text) = getJson("$host$PATH_USER_INFO", bearerHeaders(accessToken))
        if (status !in 200..299) return null
        return envelopeData(text)
    }

    private fun firstOrgCode(userInfo: JsonObject): String {
        val orgs = userInfo.arrayOrNull("orgs") ?: userInfo.arrayOrNull("organizations") ?: return ""
        for (element in orgs) {
            val org = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val code = org.firstString("code", "org_code", "orgCode", "id")
            if (code.isNotEmpty()) return code
        }
        return ""
    }

    // ------------------------------------------------------------------ HTTP

    private fun open(url: String, body: String?, headers: Map<String, String>): HttpURLConnection {
        val merged = buildMap {
            put("Accept", "text/event-stream, application/json")
            putAll(headers)
            if (body != null) put("Content-Type", "application/json")
        }
        return HttpSupport.open(
            url = url,
            method = if (body == null) "GET" else "POST",
            headers = merged,
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
    }

    private fun postJson(url: String, body: String?, headers: Map<String, String>): Pair<Int, String> {
        val conn = open(url, body, headers)
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun getJson(url: String, headers: Map<String, String>): Pair<Int, String> {
        val conn = open(url, null, headers)
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun jsonHeaders(credential: Credential): Map<String, String> = buildMap {
        putAll(bearerHeaders(credential.accessToken))
        put("User-Agent", CLIENT_UA)
        put("Accept-Language", "zh-Hans")
        // 官方桌面客户端会带它（Buddy2api 同款），缺了部分接口按非桌面端处理
        put("X-Raccoon-Language", "zh")
        if (credential.orgCode.isNotEmpty()) put("X-Org-Code", credential.orgCode)
    }

    /**
     * 桌面客户端标识头。上游靠它判定「调用方是官方桌面端」，缺了就不发登录奖励。
     */
    private fun desktopHeaders(): Map<String, String> = mapOf(
        "X-Client-Platform" to CLIENT_PLATFORM,
        "X-Client-Version" to CLIENT_VERSION,
    )

    /** 上游 `created_at` 是 ISO-8601 字符串，转毫秒；解析不了就当未知（0）。 */
    private fun isoMillisOf(value: String): Long = runCatching {
        OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun bearerHeaders(accessToken: String): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Authorization" to "Bearer $accessToken",
    )

    /** 对话请求头。web 通道需要伪装成官方桌面客户端。 */
    /**
     * 对话请求的身份头：完整复刻桌面客户端 1.3.0（box-agent 1.0.7，openai-python 的
     * AsyncOpenAI）发出去的那一套——SDK 自己的 X-Stainless 头族 + 宿主客户端身份
     * （x-client-*）。上游的 200109 风控「非官方客户端访问」就是按这组判的：对话通道
     * 只带这一套，多带的 UA/X-Org-Code 反而暴露「不是官方客户端」。
     */
    private fun clientChatHeaders(credential: Credential, session: String, turn: String): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("User-Agent", "AsyncOpenAI/Python $OPENAI_PYTHON_SDK")
        put("X-Stainless-Lang", "python")
        put("X-Stainless-Package-Version", OPENAI_PYTHON_SDK)
        put("X-Stainless-OS", "Windows")
        put("X-Stainless-Arch", "x64")
        put("X-Stainless-Runtime", "CPython")
        put("X-Stainless-Runtime-Version", CPYTHON)
        put("X-Stainless-Async", "async:asyncio")
        put("x-stainless-retry-count", "0")
        put("x-stainless-read-timeout", CLIENT_READ_TIMEOUT_S)
        put("x-client-name", CLIENT_PACKAGE_ID)
        put("x-client-platform", "desktop-windows-x64")
        put("x-client-version", "v$CLIENT_APP_VERSION")
        put("x-client-channel", "official")
        put("x-client-os-version", CLIENT_OS_VERSION)
        put("Authorization", "Bearer ${credential.accessToken}")
        put("X-RACCOON-Call-Kind", "session_turn")
        if (session.isNotEmpty()) {
            put("X-RACCOON-Session-ID", session)
            if (turn.isNotEmpty()) put("X-RACCOON-Turn-ID", turn)
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun parse(account: ProviderAccount): Credential? {
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        val access = obj.firstString("accessToken", "access_token")
        if (access.isEmpty()) return null
        return Credential(
            accessToken = access,
            refreshToken = obj.firstString("refreshToken", "refresh_token"),
            expiresAt = obj.firstLong("expiresAt", "expires_at"),
            userId = obj.firstString("userId", "user_id", "uid"),
            nickname = obj.firstString("nickname", "nickName", "name"),
            orgCode = obj.firstString("orgCode", "org_code"),
        )
    }

    private fun toProviderAccount(credential: Credential, existingUid: String = ""): ProviderAccount {
        val secret = JsonObject().apply {
            addProperty("accessToken", credential.accessToken)
            addProperty("refreshToken", credential.refreshToken)
            addProperty("expiresAt", credential.expiresAt)
            addProperty("userId", credential.userId)
            addProperty("nickname", credential.nickname)
            if (credential.orgCode.isNotEmpty()) addProperty("orgCode", credential.orgCode)
        }.toString()
        // uid 兜底必须用 **refresh_token** 的哈希：它只在重新授权时轮换，同一账号多次登录保持稳定；
        // access_token 每次登录都换，拿它做哈希会让同一账号反复变成新条目（看起来像「只能登一个号」）。
        val uid = existingUid.ifEmpty { credential.userId }.ifEmpty {
            val material = credential.refreshToken.ifEmpty { credential.accessToken }
            "raccoon-" + material.hashCode().toUInt().toString(16)
        }
        return ProviderAccount(id, uid, credential.nickname, secret)
    }

    private fun envelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        return obj.objOrNull("data")
    }

    private fun extractMessage(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.objOrNull("error")?.stringOrNull("message")?.takeIf { it.isNotEmpty() }?.let { return it }
        for (key in listOf("message", "msg", "details", "detail")) {
            obj.stringOrNull(key)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return ""
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class Credential(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val userId: String,
        val nickname: String,
        val orgCode: String,
    )

    // ------------------------------------------------------------------ 刷新状态

    private val refreshLock = Any()

    /** 各账号最近一次成功刷新的凭证（按 uid）。 */
    @Volatile
    private var lastRefreshed: Map<String, Credential> = emptyMap()

    /** 各账号最近一次刷新失败的秒级时间戳（按 uid），用于失败冷却。 */
    @Volatile
    private var lastRefreshFailedAt: Map<String, Long> = emptyMap()

    /** 连续刷新失败次数（按账号）：决定还要不要护着过期凭证。 */
    @Volatile
    private var refreshFailureStreak: Map<String, Int> = emptyMap()

    companion object {
        const val ID = "raccoon"

        const val HOST = "https://www.xiaohuanxiong.com"

        const val APP_NAME = "Raccoon"

        /** 刷新失败后的冷却时长：避免 token 被吊销后按请求频率轰炸刷新端点。 */
        internal const val REFRESH_COOLDOWN_SECONDS = 60L

        /** 连续失败超过这个次数就不再护着过期凭证，让真死会话照常暴露成 401。 */
        internal const val MAX_SHIELD_STREAK = 2

        /** 上游没给过期时间、JWT 也解不出 exp 时的兜底 TTL（30 分钟）。 */
        internal const val REFRESH_FALLBACK_TTL_SECONDS = 1800L

        // ---- web 通道（官网/桌面客户端在用）----
        const val PATH_LOGIN = "/code/authorize"
        const val PATH_LOGIN_WITH_CODE = "/api/web/auth/v1/login_with_authorization_code"
        const val PATH_USER_INFO = "/api/web/auth/v1/user_info"
        const val PATH_REFRESH = "/api/web/auth/v1/refresh"
        const val PATH_CHAT = "/api/web/llm/v2/chat/completions"
        const val PATH_CHAT_V1 = "/api/web/llm/v1/chat/completions"
        const val PATH_MODELS = "/api/web/llm/v2/model_catalog"
        const val PATH_BALANCE = "/api/web/points/v1/balance"

        /** 余额响应里可能放可用积分的键（按优先级）。字段缺失与「真是 0」必须区分。 */
        private val BALANCE_POINT_KEYS =
            listOf("available_points", "availablePoints", "points", "balance", "credits")

        /** 桌面端登录奖励（不是每日签到）。 */
        const val PATH_GRANT = "/api/web/desktop/v1/login/points/grant"

        /**
         * 上游 `granted=false` 且没给任何说明时的提示。
         *
         * 小浣熊**没有「点一下加积分」的每日签到**：每日赠送积分由服务端每天 00:00 自动发放，
         * 这个端点只发「官方桌面客户端登录奖励」，且一天只发一次。所以这不是错误，
         * 而是今天已经领过了——文案要直接说清楚，否则用户只会觉得「点了没反应」。
         */
        const val NO_GRANT_MESSAGE =
            "本次未发放：小浣熊没有每日签到，这里是桌面端登录奖励，一天只能领一次（今日已领过）"


        /** 积分流水明细。 */
        const val PATH_BILLS = "/api/web/points/v1/bills"

        /**
         * 每日发放触发端点。
         *
         * 对照 Buddy2api（`providers/xiaohuanxiong/quota.py`）：它读本机登录后 GET 这个端点，
         * 响应里 `data.point_grant_popups` / `data.point_grant_toast` 表示触发了每日发放。
         * 从前我们打的是 `desktop/v1/login/points/grant`——那是**桌面端登录奖励**，不是每日领取，
         * 这就是用户「签到不起作用」的根因。
         */
        const val PATH_SETTING_INFO = "/api/web/office/v3/setting_info"

        /** 桌面客户端标识（与 Buddy2api 一致：office-raccoon/1.0.0 + v1.0.0）。 */
        const val CLIENT_PLATFORM = "desktop-windows"

        const val CLIENT_VERSION = "v1.0.0"

        /** 积分明细一次拉取的条数（官方客户端用 20）。 */
        const val POINTS_BILLS_LIMIT = 20

        /** 伪装成官方桌面客户端的 UA（与 Buddy2api 的 office-raccoon/1.0.0 一致）。 */
        const val CLIENT_UA = "office-raccoon/1.0.0"

        /** 对话默认停止符，与官方 Web 前端一致。 */
        const val DEFAULT_STOP = "<|endofmessage|>"

        /** 默认模型（官网标注为「默认」的 Raccoon Chat）。 */
        const val DEFAULT_MODEL = "raccoon-chat-ml-5-5"

        // ---- 桌面客户端 1.3.0 的对话身份（box-agent 1.0.7 / openai-python 2.8.0）----
        // 上游的 200109 风控「非官方客户端访问」就是按这组身份判的，必须整套装齐。

        /** 桌面客户端版本。 */
        const val CLIENT_APP_VERSION = "1.3.0"

        /** 桌面客户端的 agent 包名。 */
        const val CLIENT_PACKAGE_ID = "@raccoon/office-desktop"

        /** 客户端内置 agent 用的 openai-python 版本。 */
        const val OPENAI_PYTHON_SDK = "2.8.0"

        /** 客户端内置 agent 用的 CPython 版本。 */
        const val CPYTHON = "3.12.13"

        /** box_agent.config LLMConfig.timeout，SDK 每个请求都带。 */
        const val CLIENT_READ_TIMEOUT_S = "1200.0"

        /** 客户端自报的系统版本（Windows 内核 release 形状）。 */
        const val CLIENT_OS_VERSION = "10.0.26100"

        /** 200109：账号被临时限制（异常调用/非官方客户端），限「几小时」且不支持提前恢复，按 3 小时冷却。 */
        const val RESTRICTED_CODE = 200109L

        internal const val RESTRICTED_REST_MS = 3L * 60 * 60 * 1000

        /** 1000007：积分余额不足（与登录态无关；目录标限免的模型也可能要求有余额）。 */
        const val CREDITS_CODE = 1000007L

        /** 200114：上游拒绝模型服务（拉目录时；不是登录态问题）。 */
        const val NO_SERVICE_CODE = 200114L

        /** 手机号密码登录端点。 */
        const val PATH_IAM_PASSWORD_LOGIN = "/api/iam/v1/auth/login/password/phone"

        /** 模型目录缓存时长。 */
        internal const val CATALOG_TTL_MS = 10L * 60 * 1000

        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 300_000
    }
}

/**
 * 把标准 OpenAI 请求体改写为小浣熊上游格式。
 *
 * - 字段名保持 OpenAI 标准（上游 v2 是 LiteLLM 兼容层，`max_tokens` 等标准名直接认；
 *   改名成 `max_new_tokens` 会被上游以 500 unexpected keyword argument 拒绝）；
 * - 保留 `max_tokens`/`temperature`/`top_p`/`frequency_penalty`/`presence_penalty`/`stop`；
 *   新版 OpenAI 客户端的 `max_completion_tokens` 按同义映射到 `max_tokens`，否则会被静默丢弃；
 * - **强制 `stream:true`**（上游拒绝非流式），非流式由本类聚合；
 * - `tools` 原样映射，并带上 `tool_choice:"auto"`。
 *
 * 上游只接受上述字段，其它字段（`n`/`user`/`response_format` 等）一律丢弃。
 */
internal fun prepareRaccoonBody(src: String): String {
    val obj = runCatching { JsonParser.parseString(src).asJsonObject }.getOrNull() ?: return src
    return JsonObject().apply {
        obj.stringOrNull("model")?.let { addProperty("model", it) }
        obj.arrayOrNull("messages")?.let { add("messages", it) }
        // 新版 OpenAI 客户端发 max_completion_tokens：按同义映射，否则会被上游静默丢弃
        (obj.longOrNull("max_tokens") ?: obj.longOrNull("max_completion_tokens"))
            ?.let { addProperty("max_tokens", it) }
        obj.doubleOrNull("temperature")?.let { addProperty("temperature", it) }
        obj.doubleOrNull("top_p")?.let { addProperty("top_p", it) }
        obj.doubleOrNull("frequency_penalty")?.let { addProperty("frequency_penalty", it) }
        obj.doubleOrNull("presence_penalty")?.let { addProperty("presence_penalty", it) }
        addProperty("n", 1)
        addProperty("stream", true)
        // 官方 Web 前端固定用这个停止符；客户端没传时补上，传了则尊重客户端
        val stop = obj.get("stop")?.takeIf { !it.isJsonNull }
        if (stop != null) add("stop", stop) else addProperty("stop", RaccoonProvider.DEFAULT_STOP)
        obj.arrayOrNull("tools")?.let { tools ->
            add("tools", tools)
            addProperty("tool_choice", "auto")
        }
    }.toString()
}

/**
 * 小浣熊上游 SSE → 标准 OpenAI SSE 的逐行翻译器。
 *
 * 上游每行形如 `data: {"status":{"code":0},"data":{"choices":[...]}}`，真正的 OpenAI
 * 结构在 `data` 里；以 `data: [DONE]` 结束，另有 `: ping` 心跳行需忽略。逐行转换，
 * 返回值即待写出的 SSE 文本，便于单测断言。
 */
internal class RaccoonSseTranslator(
    private val id: String,
    private val model: String,
    private val created: Long,
) {
    private var done = false
    private var frameId = id

    fun translate(rawLine: String): List<String> {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":")) return emptyList()
        if (!line.startsWith("data:")) return emptyList()
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return emptyList()
        if (payload == "[DONE]") {
            done = true
            return listOf(SSE_DONE)
        }
        val envelope = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
            ?: return emptyList()
        val status = envelope.objOrNull("status")
        val code = status?.longOrNull("code") ?: 0L
        if (code != 0L) {
            done = true
            val message = status?.stringOrNull("message").orEmpty().ifEmpty { "上游流内错误（code=$code）" }
            return listOf(errorFrame(code, message), SSE_DONE)
        }
        // 上游流式帧带外层包裹（`{"status":..,"data":{...}}`）；也兼容直接是 OpenAI chunk 的情形。
        val data = envelope.objOrNull("data") ?: envelope
        envelope.objOrNull("data")?.stringOrNull("id")?.let { frameId = it }
        val choices = data.arrayOrNull("choices") ?: return emptyList()
        val out = ArrayList<String>(1)
        for (element in choices) {
            val choice = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            // web 通道的 delta 是**字符串**（正文片段）；OpenAI 风格的 delta 是对象，两者都兼容。
            val deltaElement = choice.get("delta")
            val delta: JsonObject = when {
                deltaElement == null || deltaElement.isJsonNull -> JsonObject()
                deltaElement.isJsonObject -> deltaElement.asJsonObject
                deltaElement.isJsonPrimitive -> JsonObject().apply {
                    addProperty("role", "assistant")
                    addProperty("content", deltaElement.asString)
                }
                else -> JsonObject()
            }
            val finishReason = choice.stringOrNull("finish_reason")
            if (delta.size() == 0 && finishReason == null) continue
            out.add(chunk(choice.longOrNull("index")?.toInt() ?: 0, delta, finishReason))
        }
        return out
    }

    fun close(): List<String> = if (done) emptyList() else listOf(SSE_DONE)

    private fun chunk(index: Int, delta: JsonObject, finishReason: String?): String {
        val choice = JsonObject().apply {
            addProperty("index", index)
            add("delta", delta)
            if (finishReason != null) addProperty("finish_reason", finishReason)
        }
        val obj = JsonObject().apply {
            addProperty("id", frameId)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
        }
        return "data: $obj\n\n"
    }

    /** 用 OpenAI 标准错误帧（顶层 error 对象）：网关的 parseChunk 能识别它并把调用记为失败。 */
    private fun errorFrame(code: Long, message: String): String {
        val obj = JsonObject().apply {
            add("error", JsonObject().apply {
                addProperty("code", code)
                addProperty("message", message)
                addProperty("type", ErrorKind.CLIENT.name)
            })
        }
        return "data: $obj\n\n"
    }
}

private fun JsonObject.doubleOrNull(name: String): Double? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asDouble
