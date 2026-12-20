package io.synapse.core.provider.zcode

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
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * ZCode（GLM Coding Plan 的官方编码客户端通道）。
 *
 * ## 为什么值得单独一家
 *
 * ZCode 的额度**不在**普通 API Key 的账本里：它挂在 Coding Plan 订阅上，
 * 只能从 `api.z.ai` / `open.bigmodel.cn` 的 `/api/coding/paas/v4` 走。
 * 拿一把普通 GLM Key 去打这个端点会被拒，反过来也一样。
 *
 * ## 登录产出的是**一把 Key**，不是 token
 *
 * 见 [ZCodeLogin]：OAuth 换站点 token → 业务登录 → 项目里建/读 `zcode-api-key`
 * → 读出 `<id>.<secret>`。所以本 provider 的凭证里存的是 Key（或短期 PAT），
 * 与 [io.synapse.core.provider.minimax.MiniMaxProvider] 那种「access + refresh」不同。
 *
 * ## 对话走 Anthropic Messages
 *
 * 端点 `POST {base}/messages`（`base` 形如 `https://api.z.ai/api/coding/paas/v4`），
 * 请求/响应体是 Anthropic 形态，由 [OpenAiAnthropic] 双向转换。
 * **不接受 OpenAI Chat**：`/api/coding/paas/v4/chat/completions` 虽然存在，
 * 但它的计费与模型档位跟 Messages 那条不是一套，官方 CLI 只走 Messages。
 *
 * ## `metadata.user_id` 为什么要塞
 *
 * 官方客户端在每条 Messages 请求里带
 * `metadata.user_id = {"device_id":…,"account_uuid":"","session_id":…}`（字符串化的 JSON）。
 * 网关侧带上同一形状，请求看起来就是官方 CLI 发的，能少撞「异常活动」拦截。
 * **已有 `metadata.user_id` 时一律不动** —— 客户端自己可能正在做会话关联。
 *
 * ## 短期 PAT 自动续换
 *
 * BigModel 已关闭 `/copy/{id}`，只能拿短期 PAT（默认 1 小时）。
 * [refreshAccount] 在到期前 [ZCodeApi.PAT_RENEW_LEAD_MS] 就换新的，
 * 且把新 Key 落盘（[ProviderHooks.onAccountUpdated]）—— 否则进程被杀就得重新登录。
 */
class ZCodeProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider, DeviceCodeSupport {

    private val login = ZCodeLogin(hooks = hooks, nowMillis = nowMillis)

    override val id: String = ID
    override val displayName: String = "ZCode"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parseZCodeCredential(it.secret) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        val key = freshKey(account, credential)
            ?: return ProviderModelCatalogView(
                emptyList(),
                fromFallback = false,
                error = "ZCode 项目访问令牌续换失败，请重新登录",
            )
        return try {
            val ids = ZCodeApi.models(credential.base, key)
            if (ids.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(
                    ids.map { modelId -> ProviderModel(id = modelId, name = modelId) },
                    fromFallback = false,
                    error = "",
                )
            }
        } catch (e: Exception) {
            hooks.onLog("ZCode 拉取模型目录失败：${NetworkErrorText.logText(e, HOST)}")
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = NetworkErrorText.describe(e, HOST))
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        return model.ifEmpty { DEFAULT_MODEL }
    }

    override fun hosts(): List<String> = listOf("z.ai", "bigmodel.cn")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parseZCodeCredential(account.secret)
            ?: return FailedChatCall(401, "凭证无法解析，请重新登录")
        val key = freshKey(account, credential)
            ?: return FailedChatCall(401, "ZCode 项目访问令牌续换失败，请重新登录")
        val streaming = isStreamingBody(openAiBody)
        val requestedModel = requestedModelOf(openAiBody)
        val model = resolveModel(requestedModel)
        val anthropic = OpenAiAnthropic.toAnthropicRequest(openAiBody, model)
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        // 上游恒以流式回：非流式响应本地聚合（与 MiniMax / Cline 同一套做法）
        anthropic.addProperty("stream", true)
        markSession(anthropic, credential)
        val conn = try {
            HttpSupport.open(
                url = ZCodeApi.anthropicBaseOf(credential.base) + "/v1/messages",
                method = "POST",
                headers = chatHeaders(key),
                body = anthropic.toString(),
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            hooks.onLog("ZCode 请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("ZCode 请求异常：${NetworkErrorText.logText(e, HOST)}")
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

    /**
     * Messages 端点必需头。
     *
     * `x-api-key` 与 `Authorization` **同时带**：Coding Plan 的两个站点对这两条头的
     * 偏好不一致（`api.z.ai` 认 Bearer、`open.bigmodel.cn` 认 x-api-key），
     * 两条都给同一把 Key 是最稳的做法，官方 CLI 也是这么发的。
     */
    private fun chatHeaders(key: String): Map<String, String> {
        val bare = ZCodeApi.bareToken(key)
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
            // 上游可能把整轮 gzip 到末尾才 flush，流式必须要求不压缩
            "Accept-Encoding" to "identity",
            "Authorization" to "Bearer $bare",
            "x-api-key" to bare,
            "anthropic-version" to "2023-06-01",
            "User-Agent" to ZCodeApi.UA,
        )
    }

    /**
     * 按官方客户端的形状补 `metadata.user_id`（见类注释）。
     *
     * `session_id` 由设备号**确定性派生**：同一台设备每次得到同一个值，
     * 换账号才变 —— 这正是官方插件 `sessionOf(agentSessionId, device)` 的语义。
     */
    private fun markSession(body: JsonObject, credential: ZCodeCredential) {
        if (credential.device.isEmpty()) return
        if (body.has("metadata") && body.get("metadata")?.isJsonObject != true) return
        val metadata = body.objOrNull("metadata") ?: JsonObject().also { body.add("metadata", it) }
        if (metadata.has("user_id")) return
        val userId = JsonObject().apply {
            addProperty("device_id", credential.device)
            addProperty("account_uuid", "")
            addProperty("session_id", sessionIdOf(credential.device))
        }
        metadata.addProperty("user_id", userId.toString())
    }

    // ------------------------------------------------------------------ 登录

    override fun startDeviceAuth(region: String): DeviceAuthTicket = login.start(region)

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll = login.poll(state)

    // ------------------------------------------------------------------ PAT 续换

    /**
     * 到期前续换短期 PAT。
     *
     * 只对 PAT 账号动作：静态 `<id>.<secret>` 长期有效，碰它没有意义。
     * 续换成功后**立刻落盘**（[ProviderHooks.onAccountUpdated]），
     * 因为新 PAT 只在内存里，进程被杀就丢；旧 PAT 到期后必须靠新的。
     */
    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parseZCodeCredential(account.secret) ?: return null
        if (!credential.isPat) return null
        if (!credential.expiresWithin(maxOf(skewSeconds, 0L), nowMillis())) return null
        synchronized(refreshLock) {
            val cached = lastRefreshed[account.uid]
            if (cached != null && !cached.expiresWithin(maxOf(skewSeconds, 0L), nowMillis())) {
                return account.copy(secret = cached.toSecret())
            }
            // 已经确定续换不了就别反复撞上游（重新登录是唯一出路）
            if ((poisonedUntil[account.uid] ?: 0L) > nowMillis()) return null
            val token = try {
                ZCodeApi.fetchProjectToken(
                    origin = credential.patOrigin,
                    org = credential.patOrg,
                    project = credential.patProject,
                    apiKeyId = credential.patApiKeyId,
                    bizToken = credential.bizToken,
                    nowMillis = nowMillis(),
                )
            } catch (e: Exception) {
                hooks.onLog("ZCode 项目访问令牌续换失败：${NetworkErrorText.logText(e, HOST)}")
                poisonedUntil = poisonedUntil + (account.uid to Long.MAX_VALUE)
                return null
            }
            val renewed = credential.withKey(token.key, token.expiresAt)
            lastRefreshed = lastRefreshed + (account.uid to renewed)
            val updated = account.copy(secret = renewed.toSecret())
            hooks.onAccountUpdated(updated)
            return updated
        }
    }

    /** 拿一把可用的 Key：PAT 临期就同步续换一次（结果落盘）。 */
    private fun freshKey(account: ProviderAccount, credential: ZCodeCredential): String? {
        if (!credential.isPat) return credential.key
        if (!credential.expiresWithin(0, nowMillis())) return credential.key
        val renewed = refreshAccount(account, 0)
        if (renewed != null) return parseZCodeCredential(renewed.secret)?.key
        return credential.key.takeIf { !credential.expiresWithin(0, nowMillis()) }
    }

    // ------------------------------------------------------------------ 额度

    /**
     * 额度：Coding Plan 套餐名 + PAT 剩余时间。
     *
     * 上游没有「剩余百分比」这类可读数字（Coding Plan 按 5 小时窗口限流，
     * 不暴露剩余量），所以这里给的是**身份信息**：当前有效套餐名，
     * 以及 PAT 账号的令牌剩余有效期。`known = true` 表示鉴权通过。
     */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parseZCodeCredential(account.secret) ?: return null
        val key = freshKey(account, credential)
            ?: return CreditInfo(0, known = false, detail = "ZCode 项目访问令牌续换失败，请重新登录")
        val plan = runCatching { ZCodeApi.planOf(credential.site, key) }.getOrDefault("")
        val parts = ArrayList<String>()
        val effectivePlan = plan.ifEmpty { credential.plan }
        if (effectivePlan.isNotEmpty()) parts.add("套餐：$effectivePlan")
        if (credential.isPat && credential.patExpiresAt > 0L) {
            val remainMinutes = ((credential.patExpiresAt - nowMillis()) / 60_000L).coerceAtLeast(0L)
            parts.add("访问令牌剩余 $remainMinutes 分钟（自动续换）")
        }
        return CreditInfo(
            balance = 0,
            known = true,
            detail = parts.joinToString("；").ifEmpty { "已连接" },
            memberLevel = effectivePlan,
        )
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val raw = extractMessage(body).ifEmpty { "上游 HTTP $status${bodySnippet(body)}" }
        val lower = body.lowercase(Locale.ROOT)
        val kind = when {
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            status == 403 && (lower.contains("1113") || lower.contains("quota") || lower.contains("insufficient")) ->
                ErrorKind.QUOTA
            status == 403 -> ErrorKind.SESSION_DEAD
            status == 404 -> ErrorKind.NOT_FOUND
            // 429 与上游业务码 1302/1305（GLM 的并发/频率限制）都算软限流
            status == 429 -> ErrorKind.SOFT_RATE
            lower.contains("\"code\":1302") || lower.contains("\"code\":1305") -> ErrorKind.SOFT_RATE
            // 1310 = 该模型不在当前套餐内，属于「这个号没这个模型的权限」
            lower.contains("\"code\":1310") || lower.contains("\"code\":1313") -> ErrorKind.MODEL_LIMIT
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        val hint = when (kind) {
            ErrorKind.SESSION_DEAD -> "ZCode 凭证已失效，需要重新登录"
            ErrorKind.QUOTA -> "ZCode Coding Plan 额度已用完"
            ErrorKind.NOT_FOUND -> "上游没有这个模型"
            ErrorKind.SOFT_RATE -> "上游限流，稍后自动恢复"
            ErrorKind.MODEL_LIMIT -> "当前套餐不包含这个模型"
            ErrorKind.SERVER -> "ZCode 上游服务异常"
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

    /**
     * 粘贴导入：接受纯 Key（`<id>.<secret>`）、或完整凭证 JSON。
     *
     * 纯 Key 时**探测一次可达基址**，把能用的那条记进凭证 ——
     * 否则国内网络下会默认打 `api.z.ai`，一路 TLS 失败。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("{")) {
            val credential = parseZCodeCredential(text) ?: return null
            val uid = credential.uid.ifEmpty { "zcode-" + credential.key.takeLast(12) }
            return ProviderAccount(
                providerId = ID,
                uid = uid,
                nickname = credential.account.ifEmpty { "ZCode" },
                secret = credential.toSecret(),
            )
        }
        // 纯 Key：先按国际站探一次，不通再探国内站
        val base = ZCodeApi.pickReachableBase(ZCodeApi.SITE_ZAI, text)
            ?: ZCodeApi.pickReachableBase(ZCodeApi.SITE_BIGMODEL, text)
            ?: ZCodeApi.ZAI_BASE
        val site = if (base == ZCodeApi.BIGMODEL_BASE) ZCodeApi.SITE_BIGMODEL else ZCodeApi.SITE_ZAI
        val plan = ZCodeApi.planOf(site, text)
        val credential = ZCodeCredential(
            key = text,
            base = base,
            site = site,
            plan = plan,
        )
        return ProviderAccount(
            providerId = ID,
            uid = "zcode-" + text.takeLast(12),
            nickname = "ZCode",
            secret = credential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ 状态

    private val refreshLock = Any()

    /** 各账号最近一次续换成功的凭证（按 uid）。 */
    @Volatile
    private var lastRefreshed: Map<String, ZCodeCredential> = emptyMap()

    /** 续换彻底失败后的封禁截止时刻（按 uid；Long.MAX_VALUE = 永久，需要重新登录）。 */
    @Volatile
    private var poisonedUntil: Map<String, Long> = emptyMap()

    companion object {
        const val ID = "zcode"

        const val HOST = "z.ai"

        const val DEFAULT_MODEL = "glm-4.6"

        private const val CONNECT_TIMEOUT_MS = ZCodeApi.CONNECT_TIMEOUT_MS
        private const val READ_TIMEOUT_MS = 300_000

        /**
         * 由设备号确定性派生一个 v4 形状的 UUID（官方插件 `uuidOf` 同款）。
         *
         * 用派生而不是随机：同一台设备每次登录、每次对话都要给出同一个
         * `session_id`，否则上游看到的是「一台设备每秒换一个会话」，反而更像异常。
         */
        internal fun sessionIdOf(device: String): String {
            val seed = "zcode-session-device\u0000$device"
            val hash = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
            val hex = hash.joinToString("") { "%02x".format(it) }
            val variant = (hex.substring(16, 17).toInt(16) and 3) or 8
            return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-4" + hex.substring(13, 16) +
                "-" + variant.toString(16) + hex.substring(17, 20) + "-" + hex.substring(20, 32)
        }
    }
}
