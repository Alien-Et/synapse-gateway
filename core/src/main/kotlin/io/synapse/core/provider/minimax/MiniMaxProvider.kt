package io.synapse.core.provider.minimax

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.DeviceCodeSupport
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
import io.synapse.core.provider.LineTransformStream
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.provider.ProviderModel
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.StreamFailureChatCall
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.protocol.OpenAiAnthropic
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.TimeZone

/**
 * MiniMax Code（`agent.minimax.cn` 的 Coding Plan 订阅额度）。
 *
 * ## 登录
 *
 * MiniMax 自己的 OAuth 设备流（PKCE S256，client `mcode-public`），见 [MiniMaxLogin]。
 *
 * ## 对话：Anthropic Messages，不是 OpenAI
 *
 * 端点 `POST {llm}/mavis/api/v1/llm/v1/messages`，请求体是 Anthropic 形态，
 * 由 [OpenAiAnthropic] 双向转换。必须带的头（少一个就被拒或行为异常）：
 *
 * - `Authorization: Bearer <access>`
 * - `x-api-key: sk-xxx` —— **占位值**，上游只校验非空，真鉴权在 Bearer 上
 * - `User-Agent: MiniMaxAgent`、`X-Mavis-Agent-Id: main`
 * - `X-Mavis-Timezone-Offset`、`X-Mavis-Session-Id`
 * - `anthropic-version: 2023-06-01`
 * - `Accept-Encoding: identity` —— 上游可能把整轮 gzip 到一个 member 末尾才 flush，
 *   流式解析会一直等到结束；显式不压缩才能逐帧拿到
 *
 * ## refresh_token 一次性
 *
 * 同一个 refresh_token 用第二次会 `invalid_grant` 登出账号。所以续期必须串行
 * （[refreshLock]）且成功即落盘（[ProviderHooks.onAccountUpdated]）。
 * 续期结果**不确定**（已发字节但没读到响应）时按「已消费」处理，不再重试 ——
 * 宁可让用户重登，也不能把一个可能已作废的 token 留在池里反复撞上游。
 */
class MiniMaxProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** 聊天端点基址（默认 `https://agent.minimax.cn/mavis/api/v1/llm/v1`）。 */
    private val apiBaseUrl: String = API,
) : Provider, DeviceCodeSupport {

    private val login = MiniMaxLogin(
        hooks = hooks,
        nowMillis = nowMillis,
    )

    override val id: String = ID
    override val displayName: String = "MiniMax"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parseMiniMaxCredential(it.secret) }
        if (credential == null) {
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        }
        val token = freshAccessToken(account, credential)
            ?: return ProviderModelCatalogView(
                emptyList(),
                fromFallback = false,
                error = "MiniMax 登录态已过期且续期失败，请重新登录",
            )
        return try {
            val models = MiniMaxApi.models(token).map { (modelId, context) ->
                ProviderModel(
                    id = modelId,
                    name = modelId,
                    contextWindow = context,
                    extra = if (modelId.startsWith("MiniMax-", ignoreCase = true)) {
                        mapOf("reasoning" to "true")
                    } else {
                        emptyMap()
                    },
                )
            }
            if (models.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            hooks.onLog("MiniMax 拉取模型目录失败：${NetworkErrorText.logText(e, HOST)}")
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = NetworkErrorText.describe(e, HOST))
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        return model.ifEmpty { DEFAULT_MODELS.first() }
    }

    override fun hosts(): List<String> = listOf("minimax.cn", "minimaxi.com")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parseMiniMaxCredential(account.secret)
            ?: return FailedChatCall(401, "凭证无法解析，请重新登录")
        val token = freshAccessToken(account, credential)
            ?: return FailedChatCall(401, "MiniMax 登录态已过期且续期失败，请重新登录")
        val streaming = isStreamingBody(openAiBody)
        val requestedModel = requestedModelOf(openAiBody)
        val model = resolveModel(requestedModel)
        val anthropicBody = OpenAiAnthropic.toAnthropicRequest(openAiBody, model)
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        // 上游恒以流式请求：非流式响应本地聚合（与 CodeBuddy / Cline 同一套做法）。
        anthropicBody.addProperty("stream", true)
        val sessionId = newSessionId()
        val conn = try {
            HttpSupport.open(
                url = "$apiBaseUrl/messages",
                method = "POST",
                headers = chatHeaders(token, sessionId),
                body = anthropicBody.toString(),
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            hooks.onLog("MiniMax 请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("MiniMax 请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        return finishChat(conn, status, streaming, requestedModel)
    }

    private fun finishChat(
        conn: HttpURLConnection,
        status: Int,
        streaming: Boolean,
        requestedModel: String,
    ): ChatCall {
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        val contentType = conn.contentType.orEmpty()
        val stream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            val translator = OpenAiAnthropic.SseTranslator(requestedModel)
            val translated = LineTransformStream(
                source = stream,
                transform = { line -> translator.translate(line) },
                onFinish = { translator.finish() },
            )
            if (streaming) {
                return StreamingChatCall(status, translated) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(translated, requestedModel)
            } finally {
                conn.disconnect()
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return emptyUpstreamFailure(status, contentType)
            }
            return AggregatedChatCall(status, aggregated)
        }

        // 上游没按 SSE 回：整段读完按 Anthropic message 转成 OpenAI completion
        val text = runCatching { stream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        val message = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return StreamFailureChatCall(
                status,
                UpstreamError(ErrorKind.CLIENT, "上游响应无法解析：${bodySnippet(text, 160)}"),
            )
        if (message.stringOrNull("type").orEmpty() == "error") {
            val error = message.objOrNull("error")
            return StreamFailureChatCall(
                status,
                UpstreamError(
                    ErrorKind.CLIENT,
                    error?.stringOrNull("message").orEmpty().ifEmpty { "上游返回错误" },
                ),
            )
        }
        val completion = OpenAiAnthropic.toOpenAiCompletion(message, requestedModel).toString()
        if (OpenAiSseAggregator.isEmptyCompletion(completion)) return emptyUpstreamFailure(status, contentType)
        if (streaming) {
            return StreamingChatCall(
                status,
                OpenAiSseAggregator.completionAsSse(completion).byteInputStream(StandardCharsets.UTF_8),
            )
        }
        return AggregatedChatCall(status, completion)
    }

    private fun emptyUpstreamFailure(status: Int, contentType: String): ChatCall = StreamFailureChatCall(
        status,
        UpstreamError(
            ErrorKind.CLIENT,
            "上游返回了空响应（HTTP $status，Content-Type: ${contentType.ifEmpty { "—" }}）",
        ),
    )

    /** Messages 端点必需头（见类注释）。 */
    private fun chatHeaders(token: String, sessionId: String): Map<String, String> {
        val offsetSeconds = TimeZone.getDefault().getOffset(nowMillis()) / 1000
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
            // 上游可能把整轮 gzip 到末尾才 flush，流式必须要求不压缩
            "Accept-Encoding" to "identity",
            "Authorization" to "Bearer $token",
            "x-api-key" to PLACEHOLDER_KEY,
            "User-Agent" to "MiniMaxAgent",
            "X-Mavis-Agent-Id" to "main",
            "X-Mavis-Timezone-Offset" to offsetSeconds.toString(),
            "X-Mavis-Session-Id" to sessionId,
            "anthropic-version" to "2023-06-01",
        )
    }

    private fun newSessionId(): String = "synapse-" + nowMillis().toString(16)

    // ------------------------------------------------------------------ 登录

    override fun startDeviceAuth(region: String): DeviceAuthTicket = login.start()

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll = login.poll(state)

    // ------------------------------------------------------------------ 续期

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parseMiniMaxCredential(account.secret) ?: return null
        if (!credential.expiresWithin(skewSeconds, nowMillis())) return null
        if (credential.refreshToken.isEmpty()) return null
        synchronized(refreshLock) {
            val cached = lastRefreshed[account.uid]
            if (cached != null && !cached.expiresWithin(skewSeconds, nowMillis())) {
                return account.copy(secret = cached.toSecret())
            }
            // 续期结果不确定后不再重试：refresh_token 可能已被消费，再试会把账号彻底登出
            if ((poisonedUntil[account.uid] ?: 0L) > nowMillis()) return null
            val result = refreshChecked(credential.refreshToken)
            if (result == null) {
                poisonedUntil = poisonedUntil + (account.uid to Long.MAX_VALUE)
                hooks.onLog("MiniMax 续期失败：refresh_token 已失效或结果不确定，需要重新登录")
                return null
            }
            val refreshed = credential.copy(
                accessToken = result.first,
                refreshToken = result.second,
                expiresAt = result.third,
            )
            lastRefreshed = lastRefreshed + (account.uid to refreshed)
            val updated = account.copy(secret = refreshed.toSecret())
            // 一次性 refresh_token：新值必须立刻落盘，否则进程被杀 = 账号永久失效
            hooks.onAccountUpdated(updated)
            return updated
        }
    }

    /** 拿一个可用的 access token：临期就同步续期一次（结果落盘）。 */
    private fun freshAccessToken(account: ProviderAccount, credential: MiniMaxCredential): String? {
        if (!credential.expiresWithin(0, nowMillis())) return credential.accessToken
        val refreshed = refreshAccount(account, 0)
        if (refreshed != null) return parseMiniMaxCredential(refreshed.secret)?.accessToken
        return credential.accessToken.takeIf { !credential.expiresWithin(0, nowMillis()) }
    }

    /**
     * 续期一次，返回 `(access, refresh, expiresAt)`；失败返回 null。
     *
     * 严格的「已发出字节」边界：只有建连前失败才允许上层认为「一定没消费 token」；
     * 其它失败（含读到 5xx、响应解析失败）一律视为**已消费**，不再重试。
     */
    private fun refreshChecked(refreshToken: String): Triple<String, String, Long>? {
        val form = listOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to CLIENT_ID,
            "scope" to SCOPE,
            "audience" to AUDIENCE,
        ).joinToString("&") { (key, value) -> "$key=" + java.net.URLEncoder.encode(value, "UTF-8") }
        val headers = mapOf(
            "Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "application/json",
        )
        val (status, text) = try {
            val conn = HttpSupport.open(
                url = "$ACCOUNT/oauth2/token",
                method = "POST",
                headers = headers,
                body = form,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
            try {
                conn.responseCode to HttpSupport.readBody(conn)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            hooks.onLog("MiniMax 续期异常：${NetworkErrorText.logText(e, HOST)}")
            return null
        }
        if (status !in 200..299) {
            hooks.onLog("MiniMax 续期失败（HTTP $status）：${bodySnippet(text, 160)}")
            return null
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val access = payload.stringOrNull("access_token").orEmpty().trim()
        if (access.isEmpty()) return null
        val expiresIn = payload.longOrNull("expires_in") ?: 0L
        if (expiresIn <= 0L) return null
        // 上游省略或未轮换 refresh_token 时沿用旧值
        val nextRefresh = payload.stringOrNull("refresh_token").orEmpty().trim().ifEmpty { refreshToken }
        return Triple(access, nextRefresh, nowMillis() + expiresIn * 1000L)
    }

    // ------------------------------------------------------------------ 额度 / 签到

    /**
     * 额度：Coding Plan 剩余百分比。
     *
     * 上游返回 `model_remains` 数组（每个模型一条剩余百分比），这里取最保守的那条作为余额，
     * detail 里列出各模型剩余。读不到时返回 `known=false`，界面显示「—」而不是 0。
     */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parseMiniMaxCredential(account.secret) ?: return null
        val token = freshAccessToken(account, credential) ?: return CreditInfo(
            balance = 0,
            known = false,
            detail = "MiniMax 登录态已过期且续期失败，请重新登录",
        )
        val payload = try {
            MiniMaxApi.allowance(token) { hooks.onLog("MiniMax 额度：$it") }
        } catch (e: Exception) {
            return CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, HOST))
        }
        if (payload == null) {
            // 没有 Token Plan / Coding Plan 订阅的账号：两条 remains 接口都查不到额度，
            // 可用额度来自账号积分（签名接口 /minimax-cloud/api/v1/credit/details）。
            val credits = try {
                MiniMaxApi.credits(token, credential.userId)
            } catch (e: Exception) {
                hooks.onLog("MiniMax 积分查询异常：${NetworkErrorText.logText(e, HOST)}")
                null
            }
            if (credits != null) {
                val (left, total) = credits
                return CreditInfo(
                    balance = left,
                    known = true,
                    detail = if (total > 0) "积分 $left / $total" else "积分 $left",
                )
            }
            return CreditInfo(0, known = false, detail = "上游未返回可解析的额度字段")
        }
        val remains = payload.arrayOrNull("model_remains") ?: return CreditInfo(0, known = false, detail = "额度响应缺少 model_remains")
        val parts = ArrayList<String>()
        var minPercent: Long? = null
        for (element in remains) {
            val item = element.asObjectOrNull() ?: continue
            val model = item.stringOrNull("model_name").orEmpty().ifEmpty { "模型" }
            val percent = item.get("current_interval_remaining_percent")
                ?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }
                ?: item.get("remaining_percent")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() }
                ?: continue
            if (!percent.isFinite()) continue
            val value = percent.coerceIn(0.0, 100.0).toLong()
            parts.add("$model 剩余 $value%")
            minPercent = minPercent?.let { minOf(it, value) } ?: value
        }
        if (minPercent == null) {
            return CreditInfo(0, known = false, detail = "额度响应里没有剩余百分比字段")
        }
        return CreditInfo(
            balance = minPercent,
            known = true,
            detail = parts.joinToString("；"),
        )
    }

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        if (action != io.synapse.core.provider.ACTION_CHECKIN) {
            return ProviderActionResult.unsupported(action)
        }
        val credential = parseMiniMaxCredential(account.secret) ?: return ProviderActionResult.failure("凭证无法解析")
        val token = freshAccessToken(account, credential)
            ?: return ProviderActionResult.failure("MiniMax 登录态已过期且续期失败，请重新登录")
        return try {
            ProviderActionResult.success(MiniMaxApi.checkin(token, credential.userId))
        } catch (e: Exception) {
            ProviderActionResult.failure(NetworkErrorText.describe(e, HOST))
        }
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val raw = extractMessage(body).ifEmpty { "上游 HTTP $status${bodySnippet(body)}" }
        val lower = body.lowercase(Locale.ROOT)
        val kind = when {
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 403 && (lower.contains("insufficient") || lower.contains("quota")) -> ErrorKind.QUOTA
            status == 403 -> ErrorKind.SESSION_DEAD
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        val hint = when (kind) {
            ErrorKind.SESSION_DEAD -> "MiniMax 登录态已失效，需要重新登录"
            ErrorKind.QUOTA -> "MiniMax Coding Plan 额度已用完"
            ErrorKind.NOT_FOUND -> "上游没有这个模型"
            ErrorKind.SOFT_RATE -> "上游限流，稍后自动恢复"
            ErrorKind.SERVER -> "MiniMax 上游服务异常"
            else -> return UpstreamError(kind, raw)
        }
        return UpstreamError(kind, "$hint｜上游原文：$raw")
    }

    private fun extractMessage(body: String): String {
        if (body.isBlank()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.objOrNull("error")?.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        obj.get("error")?.takeIf { it.isJsonPrimitive }?.let { element ->
            val text = runCatching { element.asString }.getOrNull().orEmpty()
            if (text.isNotBlank()) return text
        }
        obj.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        obj.stringOrNull("msg").orEmpty().takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    // ------------------------------------------------------------------ 导入

    override fun importCredentials(raw: String): ProviderAccount? {
        val credential = parseMiniMaxCredential(raw.trim()) ?: return null
        val uid = credential.userId.ifEmpty { "minimax-" + credential.accessToken.takeLast(12) }
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = credential.displayName.ifEmpty { "MiniMax" },
            secret = credential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ 状态

    private val refreshLock = Any()

    /** 各账号最近一次成功续期的凭证（按 uid）。 */
    @Volatile
    private var lastRefreshed: Map<String, MiniMaxCredential> = emptyMap()

    /** 续期彻底失败后的封禁截止时刻（按 uid；Long.MAX_VALUE = 永久，需要重新登录）。 */
    @Volatile
    private var poisonedUntil: Map<String, Long> = emptyMap()

    companion object {
        const val ID = "minimax"

        const val HOST = "minimax.cn"

        /** 账号站点（OAuth 设备流）。 */
        const val ACCOUNT = "https://account.minimax.cn"

        /** 聊天站（Anthropic Messages）。 */
        const val LLM = "https://agent.minimax.cn"

        /** Messages 端点基址。 */
        const val API = "$LLM/mavis/api/v1/llm/v1"

        /** 额度查询站。 */
        const val ALLOWANCE_BASE = "https://www.minimaxi.com"

        const val SITE = "cn"

        const val CLIENT_ID = "mcode-public"

        const val SCOPE = "agent.default"

        const val AUDIENCE = "agent-backend"

        const val GRANT_DEVICE = "urn:ietf:params:oauth:grant-type:device_code"

        /** 上游只校验非空；真鉴权在 Bearer 上。 */
        const val PLACEHOLDER_KEY = "sk-xxx"

        val DEFAULT_MODELS: List<String> = listOf(
            "MiniMax-M3.1-Flash-Preview",
            "MiniMax-M3.1-Flash",
            "MiniMax-M3",
            "MiniMax-M2.7",
            "MiniMax-M2.7-highspeed",
        )

        internal const val CONNECT_TIMEOUT_MS = 30_000
        internal const val READ_TIMEOUT_MS = 300_000
    }
}
