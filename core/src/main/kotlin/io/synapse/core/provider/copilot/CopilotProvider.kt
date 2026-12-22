package io.synapse.core.provider.copilot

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
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * GitHub Copilot（`api.githubcopilot.com`）。
 *
 * ## 登录
 *
 * GitHub 官方 OAuth 设备流（见 [CopilotLogin]）：拿到 GitHub user token（长期）后
 * 换 Copilot token（约 30 分钟）。账号池里 `refresh` 存 GitHub token、`access` 存 Copilot token。
 *
 * ## 对话
 *
 * `POST https://api.githubcopilot.com/chat/completions`，OpenAI 兼容。
 * 除 `Authorization: Bearer <copilot token>` 外**必须**带一整套 Copilot 客户端指纹头，
 * 缺一个上游就 401（[clientHeaders]）：
 *
 * - `Copilot-Integration-Id: vscode-chat`
 * - `Editor-Version: vscode/1.140.0`
 * - `Editor-Plugin-Version: copilot-chat/0.68.0`
 * - `User-Agent: GitHubCopilotChat/0.68.0`
 * - `Openai-Intent: conversation-edits`
 * - `X-Initiator: user` / `agent`（最后一条消息是 tool / assistant 时为 agent）
 * - 带图请求额外加 `Copilot-Vision-Request: true`
 *
 * ## 额度
 *
 * `GET https://api.github.com/copilot_internal/user`（**用 GitHub token，不是 Copilot token**），
 * 返回 `quota_snapshots`（`premium_interactions` / `chat` / `completions`）与重置日期。
 *
 * ## 续期冷却
 *
 * Copilot token 临期（默认提前 5 分钟）就用 GitHub token 重换。403/429 时按
 * `Retry-After` / `X-Ratelimit-Reset` 与错误体算出冷却时长（见 [parseExchangeCooldownMs]），
 * 冷却期内不再打 GitHub —— token 被吊销或账号被风控后，按请求频率重试只会把情况弄得更糟。
 */
/**
 * 把上游的 ISO-8601 重置时刻格式化成用户能看的本地时间。
 *
 * 输入示例：`2027-01-01T00:00:00.000Z`。
 * 同年显示「1月1日 08:00」，跨年显示「2027年1月1日 08:00」；
 * 本地时区由 [java.time.ZoneId.systemDefault] 决定。
 * 解析失败保留上游原字符串，不做猜测。
 */
internal fun formatQuotaResetTime(raw: String): String = runCatching {
    val instant = java.time.Instant.parse(raw.trim())
    val local = instant.atZone(java.time.ZoneId.systemDefault())
    val hh = local.hour.toString().padStart(2, '0')
    val mm = local.minute.toString().padStart(2, '0')
    val now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault())
    if (local.year == now.year) {
        "${local.monthValue}月${local.dayOfMonth}日 $hh:$mm"
    } else {
        "${local.year}年${local.monthValue}月${local.dayOfMonth}日 $hh:$mm"
    }
}.getOrDefault(raw.trim())
class CopilotProvider internal constructor(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /** 上游 API 基址。默认 [BASE_URL]；测试注入本地假上游时改这里。 */
    private val chatBaseUrl: String = BASE_URL,
    /**
     * `reasoning_opaque` 跨轮回填缓存（进程内存，有界）。
     * 响应里出现 seal 时按 tool_call id 记下，下一轮 assistant(tool_calls) 消息
     * 缺 `reasoning_opaque` 时自动回填，保住多轮工具调用的隐式推理上下文。
     */
    private val opaqueStore: CopilotOpaqueStore = CopilotOpaqueStore(nowMillis),
) : Provider, DeviceCodeSupport {

    private val login = CopilotLogin(
        hooks = hooks,
        nowMillis = nowMillis,
    )

    override val id: String = ID
    override val displayName: String = "GitHub Copilot"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parseCopilotCredential(it.secret) }
        if (credential == null) {
            // 没有账号不算失败 —— 登录前本就不该有模型，不能报红吓人。
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        }
        val token = ensureCopilotToken(account, credential)
            ?: return ProviderModelCatalogView(
                emptyList(),
                fromFallback = false,
                error = "Copilot token 已过期且续期失败，请重新登录 GitHub 账号",
            )
        val headers = mapOf(
            "Accept" to "application/json",
            "Authorization" to "Bearer $token",
            "User-Agent" to USER_AGENT,
            "Editor-Version" to EDITOR_VERSION,
            "Editor-Plugin-Version" to PLUGIN_VERSION,
            "Copilot-Integration-Id" to "vscode-chat",
            "Openai-Intent" to "conversation-edits",
        )
        val (status, text) = try {
            get("$chatBaseUrl/models", headers, allowCompression = true)
        } catch (e: Exception) {
            hooks.onLog("GitHub Copilot 拉取模型目录失败：${NetworkErrorText.logText(e, HOST)}")
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = NetworkErrorText.describe(e, HOST))
        }
        if (status !in 200..299) {
            val reason = extractMessage(text).ifEmpty { "HTTP $status" }
            hooks.onLog("GitHub Copilot 拉取模型目录失败：$reason")
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "拉取模型列表失败：$reason")
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "模型列表响应不是合法 JSON")
        val models = parseModels(payload)
        if (models.isEmpty()) {
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
        }
        return ProviderModelCatalogView(models, fromFallback = false, error = "")
    }

    /**
     * 解析 `/models` 响应。
     *
     * 上游形态是 `{"data":[{id, name, capabilities:{supports:{vision}, limits:{max_context_window_tokens, max_output_tokens}}}]}`
     * （部分实现给 `models` 数组）。字段全部容错读取：上游缺字段时只丢那一项能力，
     * 不能因为一个可选字段类型不对就让整个目录拉取失败。
     */
    private fun parseModels(payload: JsonObject): List<ProviderModel> {
        val data = payload.arrayOrNull("data") ?: payload.arrayOrNull("models") ?: return emptyList()
        val models = LinkedHashSet<ProviderModel>()
        for (element in data) {
            val item = element.asObjectOrNull() ?: continue
            val modelId = item.firstString("id", "model", "name")
            if (modelId.isEmpty()) continue
            val name = item.firstString("name", "display_name", "displayName").ifEmpty { modelId }
            val capabilities = item.objOrNull("capabilities")
            val limits = capabilities?.objOrNull("limits")
            val contextWindow = limits?.firstPositive("max_context_window_tokens", "max_input_tokens", "context_window")
                ?: item.firstPositive("context_window", "contextWindow", "max_context_window_tokens")
            val vision = capabilities?.objOrNull("supports")?.boolOrNull("vision")
                ?: item.boolOrNull("vision") ?: false
            val extra = buildMap {
                if (vision) put("vision", "true")
            }
            models.add(ProviderModel(id = modelId, name = name, contextWindow = contextWindow, extra = extra))
        }
        return models.toList()
    }

    private fun JsonObject.firstPositive(vararg keys: String): Long {
        for (key in keys) {
            val value = longOrNull(key) ?: continue
            if (value > 0) return value
        }
        return 0L
    }

    /** 模型名原样返回：Copilot 的模型 id 就是 `gpt-5.1` / `claude-sonnet-4.5` 这类裸名。 */
    override fun resolveModel(requested: String): String = requested.trim()

    override fun hosts(): List<String> = listOf(HOST, "github.com")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parseCopilotCredential(account.secret)
            ?: return FailedChatCall(401, "凭证无法解析，请重新登录")
        val token = ensureCopilotToken(account, credential)
            ?: return FailedChatCall(401, "Copilot token 已失效且续期失败，请重新登录 GitHub 账号")
        val streaming = isStreamingBody(openAiBody)
        val requestedModel = requestedModelOf(openAiBody)
        val accountScope = "${account.providerId}|${account.uid}"
        val payload = opaqueStore.withOpaque(accountScope, requestedModel, openAiBody)
        val headers = chatHeaders(token, payload)
        val conn = try {
            HttpSupport.open(
                url = "$chatBaseUrl/chat/completions",
                method = "POST",
                headers = headers,
                body = payload,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            hooks.onLog("GitHub Copilot 请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("GitHub Copilot 请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        return finishChat(conn, status, streaming, requestedModel, accountScope)
    }

    private fun finishChat(
        conn: HttpURLConnection,
        status: Int,
        streaming: Boolean,
        requestedModel: String,
        accountScope: String,
    ): ChatCall {
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        val contentType = conn.contentType.orEmpty()
        val stream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            if (streaming) {
                return StreamingChatCall(
                    status,
                    opaqueStore.tapSseStream(stream, accountScope, requestedModel),
                ) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(
                    opaqueStore.tapSseStream(stream, accountScope, requestedModel),
                    requestedModel,
                )
            } finally {
                conn.disconnect()
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                return emptyUpstreamFailure(status, contentType)
            }
            return AggregatedChatCall(status, aggregated)
        }

        // 上游没按 SSE 回：整段读完，按需包成 SSE。
        val text = runCatching { stream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        if (text.isBlank()) return emptyUpstreamFailure(status, contentType)
        val completion = rewriteCompletionModel(text, requestedModel)
        runCatching { JsonParser.parseString(completion).asJsonObject }.getOrNull()
            ?.let { opaqueStore.observeCompletion(accountScope, requestedModel, it) }
        if (streaming) {
            return StreamingChatCall(
                status,
                OpenAiSseAggregator.completionAsSse(completion).byteInputStream(StandardCharsets.UTF_8),
            )
        }
        return AggregatedChatCall(status, completion)
    }

    private fun rewriteCompletionModel(text: String, requestedModel: String): String {
        if (requestedModel.isEmpty()) return text
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return text
        if (!obj.has("choices")) return text
        obj.addProperty("model", requestedModel)
        return obj.toString()
    }

    private fun emptyUpstreamFailure(status: Int, contentType: String): ChatCall = StreamFailureChatCall(
        status,
        UpstreamError(
            ErrorKind.CLIENT,
            "上游返回了空响应（HTTP $status，Content-Type: ${contentType.ifEmpty { "—" }}）",
        ),
    )

    /** Copilot 客户端指纹头 + 每请求动态头。 */
    private fun chatHeaders(token: String, openAiBody: String): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Accept", "text/event-stream")
        put("Authorization", "Bearer $token")
        put("User-Agent", USER_AGENT)
        put("Editor-Version", EDITOR_VERSION)
        put("Editor-Plugin-Version", PLUGIN_VERSION)
        put("Copilot-Integration-Id", "vscode-chat")
        put("Openai-Intent", "conversation-edits")
        put("X-Initiator", if (isAgentCall(openAiBody)) "agent" else "user")
        if (isVisionRequest(openAiBody)) put("Copilot-Vision-Request", "true")
    }

    /** 这次请求算不算 agent 续写：最后一条消息是 tool / assistant 时为 agent。 */
    private fun isAgentCall(body: String): Boolean {
        val payload = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return false
        val messages = payload.arrayOrNull("messages")
        if (messages != null && messages.size() > 0) {
            val last = messages[messages.size() - 1].asObjectOrNull() ?: return false
            val role = last.stringOrNull("role").orEmpty()
            if (role == "tool" || role == "assistant") return true
        }
        val input = payload.arrayOrNull("input")
        if (input != null && input.size() > 0) {
            val last = input[input.size() - 1].asObjectOrNull() ?: return false
            if (last.stringOrNull("role").orEmpty() == "assistant") return true
            val type = last.stringOrNull("type").orEmpty()
            if (type.isNotEmpty() && type != "message") return true
        }
        return false
    }

    /** 是否带图（带图要加 `Copilot-Vision-Request: true`）。 */
    private fun isVisionRequest(body: String): Boolean {
        val payload = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return false
        for (key in listOf("messages", "input")) {
            val messages = payload.arrayOrNull(key) ?: continue
            for (element in messages) {
                val message = element.asObjectOrNull() ?: continue
                val content = message.arrayOrNull("content") ?: continue
                for (partElement in content) {
                    val part = partElement.asObjectOrNull() ?: continue
                    val type = part.stringOrNull("type").orEmpty()
                    if (type == "image_url" || type == "input_image") return true
                }
            }
        }
        return false
    }

    // ------------------------------------------------------------------ 登录

    override fun startDeviceAuth(region: String): DeviceAuthTicket = login.start()

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll = login.poll(state)

    // ------------------------------------------------------------------ 续期

    /**
     * Copilot token 临期（[skewSeconds] 秒内过期）就用 GitHub token 重换。
     *
     * ## 单飞 + 冷却
     *
     * 并发请求同时发现 token 临期时，只让一个线程去换（[refreshLock] + 锁内复查
     * [lastRefreshed]），其余线程直接拿换好的新 token —— 否则 N 个请求会同时打 GitHub，
     * 撞上 429 风控。换失败后按 [parseExchangeCooldownMs] 冷却，冷却期内不再重试。
     */
    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parseCopilotCredential(account.secret) ?: return null
        if (credential.githubToken.isEmpty()) return null
        if (credential.copilotTokenFresh(nowMillis(), skewSeconds * 1000L)) return null
        synchronized(refreshLock) {
            val cached = lastRefreshed[account.uid]
            if (cached != null && cached.copilotTokenFresh(nowMillis(), skewSeconds * 1000L)) {
                return account.copy(secret = cached.toSecret())
            }
            val cooldownUntil = cooldownUntilByUid[account.uid] ?: 0L
            if (cooldownUntil > nowMillis()) return null
            val result = exchangeCopilotToken(credential.githubToken, nowMillis = nowMillis)
            if (result.token.isEmpty()) {
                if (result.retryAfterMs > 0L) {
                    cooldownUntilByUid = cooldownUntilByUid + (account.uid to (nowMillis() + result.retryAfterMs))
                }
                hooks.onLog(
                    if (result.needsSignIn) "GitHub Copilot 续期失败（HTTP 401）：GitHub 登录已失效，需要重新登录"
                    else "GitHub Copilot 续期失败（HTTP ${result.status}）",
                )
                return null
            }
            val refreshed = credential.copy(
                copilotToken = result.token,
                expiresAt = result.expiresAt,
            )
            lastRefreshed = lastRefreshed + (account.uid to refreshed)
            cooldownUntilByUid = cooldownUntilByUid - account.uid
            return account.copy(secret = refreshed.toSecret())
        }
    }

    /**
     * 确保手里有一个可用的 Copilot token：临期就同步换一次（顺手持久化）。
     * 换不到时回退旧 token（若已过期则由调用方按 401/过期报错）。
     */
    private fun ensureCopilotToken(account: ProviderAccount, credential: CopilotCredential): String? {
        if (credential.copilotTokenFresh(nowMillis())) return credential.copilotToken
        val result = exchangeCopilotToken(credential.githubToken, nowMillis = nowMillis)
        if (result.token.isEmpty()) {
            return credential.copilotToken.takeIf { it.isNotEmpty() && credential.expiresAt > nowMillis() }
        }
        val refreshed = credential.copy(copilotToken = result.token, expiresAt = result.expiresAt)
        hooks.onAccountUpdated(account.copy(secret = refreshed.toSecret()))
        return refreshed.copilotToken
    }

    // ------------------------------------------------------------------ 额度

    /**
     * 额度快照：`GET api.github.com/copilot_internal/user`（用 **GitHub token**）。
     *
     * 返回 `quota_snapshots`：`premium_interactions`（高级请求）/ `chat` / `completions`。
     * 优先展示高级请求的「剩余 / 总量」，并附带 chat / completions 百分比与重置日期。
     */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parseCopilotCredential(account.secret) ?: return null
        val headers = mapOf(
            "Accept" to "application/json",
            "Authorization" to "token ${credential.githubToken}",
            "User-Agent" to USER_AGENT,
            "Editor-Version" to EDITOR_VERSION,
            "Editor-Plugin-Version" to PLUGIN_VERSION,
            "Copilot-Integration-Id" to "vscode-chat",
        )
        val (status, text) = try {
            get(ALLOWANCE_URL, headers)
        } catch (e: Exception) {
            return CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, HOST))
        }
        if (status == 401 || status == 403) {
            return CreditInfo(
                balance = 0,
                known = false,
                detail = "查询额度失败：GitHub 拒绝了登录凭证（HTTP $status）",
            )
        }
        if (status !in 200..299) {
            return CreditInfo(balance = 0, known = false, detail = "查询额度失败：HTTP $status")
        }
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return CreditInfo(0, known = false, detail = "额度响应不是合法 JSON")
        return parseAllowance(payload)
    }

    private data class Snapshot(
        val remaining: Long? = null,
        val entitlement: Long? = null,
        val percent: Long? = null,
        val unlimited: Boolean = false,
        val hasQuota: Boolean? = null,
    )

    private fun snapshotOf(obj: JsonObject?): Snapshot? {
        if (obj == null) return null
        val entitlement = obj.longOrNull("entitlement")?.takeIf { it >= 0 }
        val remaining = obj.longOrNull("quota_remaining")?.takeIf { it >= 0 }
            ?: obj.longOrNull("remaining")?.takeIf { it >= 0 }
        val percentRaw = obj.get("percent_remaining")?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asDouble }.getOrNull() }
        var percent = percentRaw?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)?.toLong()
        if (entitlement != null && entitlement > 0 && remaining != null) {
            percent = (100.0 * remaining / entitlement).coerceIn(0.0, 100.0).toLong()
        }
        return Snapshot(
            remaining = remaining,
            entitlement = entitlement,
            percent = percent,
            unlimited = obj.boolOrNull("unlimited") == true,
            hasQuota = obj.boolOrNull("has_quota"),
        )
    }

    private fun parseAllowance(root: JsonObject): CreditInfo {
        val snapshots = root.objOrNull("quota_snapshots")
        val premium = snapshotOf(snapshots?.objOrNull("premium_interactions"))
        val chat = snapshotOf(snapshots?.objOrNull("chat"))
        val completions = snapshotOf(snapshots?.objOrNull("completions"))
        val tokenBilling = snapshots?.objOrNull("premium_interactions")?.boolOrNull("token_based_billing")
            ?: root.boolOrNull("token_based_billing") ?: false
        val unit = if (tokenBilling) "credits" else "requests"
        val parts = ArrayList<String>()

        if (premium != null) {
            if (premium.unlimited) {
                // 托管池即使标 unlimited，has_quota=false 也表示已用完
                if (premium.hasQuota == false) parts.add("高级请求已用完")
            } else if (premium.remaining != null && premium.entitlement != null && premium.entitlement > 0) {
                val pct = premium.percent?.let { "，$it%" }.orEmpty()
                parts.add("高级请求剩余 ${premium.remaining}/${premium.entitlement}$pct")
            } else if (premium.percent != null) {
                parts.add("高级请求剩余 ${premium.percent}%")
            }
        }
        chat?.percent?.let { parts.add("chat 剩余 $it%") }
        completions?.percent?.let { parts.add("completions 剩余 $it%") }
        val reset = root.firstString("quota_reset_date_utc", "quota_reset_date", "limited_user_reset_date")
        if (reset.isNotEmpty()) {
            val formattedReset = formatQuotaResetTime(reset)
            parts.add("重置于 $formattedReset")
        }

        val balance: Long? = when {
            premium == null -> null
            premium.unlimited -> if (premium.hasQuota == false) 0L else null
            premium.remaining != null -> premium.remaining
            premium.percent != null -> null
            else -> null
        }
        val detail = parts.joinToString("；")
        return if (balance != null) {
            CreditInfo(
                balance = balance,
                known = true,
                detail = if (unit == "credits") "$detail（单位 credits）" else detail,
            )
        } else {
            CreditInfo(balance = 0, known = false, detail = detail.ifEmpty { "上游未返回可解析的额度字段" })
        }
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val raw = extractMessage(body).ifEmpty { "上游 HTTP $status${bodySnippet(body)}" }
        val kind = when {
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 403 && looksLikePolicyBlock(body) -> ErrorKind.SESSION_DEAD
            status == 403 -> ErrorKind.MODEL_LIMIT
            status == 402 -> ErrorKind.QUOTA
            status == 404 && body.lowercase(Locale.ROOT).contains("model") -> ErrorKind.NOT_FOUND
            status == 404 -> ErrorKind.CLIENT
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        val hint = when (kind) {
            ErrorKind.SESSION_DEAD -> if (status == 401) {
                "GitHub Copilot 登录凭证已失效，需要重新登录"
            } else {
                "GitHub Copilot 账号被策略限制（可能是订阅/条款/风控问题）"
            }
            ErrorKind.MODEL_LIMIT -> "这个账号没有该模型的权限（或当前套餐不包含该模型）"
            ErrorKind.QUOTA -> "GitHub Copilot 额度已用完"
            ErrorKind.NOT_FOUND -> "上游没有这个模型"
            ErrorKind.SOFT_RATE -> "上游限流，稍后自动恢复"
            ErrorKind.SERVER -> "GitHub Copilot 上游服务异常"
            else -> return UpstreamError(kind, raw)
        }
        return UpstreamError(kind, "$hint｜上游原文：$raw")
    }

    private fun looksLikePolicyBlock(body: String): Boolean {
        val lower = body.lowercase(Locale.ROOT)
        return listOf("terms", "policy", "suspended", "abusive", "disabled", "no_copilot")
            .any { lower.contains(it) }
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
        return ""
    }

    // ------------------------------------------------------------------ 导入

    override fun importCredentials(raw: String): ProviderAccount? {
        val credential = parseCopilotCredential(raw.trim()) ?: return null
        val uid = credential.login.ifEmpty { "github-" + credential.githubToken.takeLast(12) }
        return ProviderAccount(
            providerId = ID,
            uid = uid,
            nickname = credential.login.ifEmpty { "GitHub Copilot" },
            secret = credential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ HTTP

    private fun get(url: String, headers: Map<String, String>, allowCompression: Boolean = false): Pair<Int, String> {
        val conn = HttpSupport.open(
            url = url,
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            allowCompression = allowCompression,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ 状态

    private val refreshLock = Any()

    /** 各账号最近一次成功刷新的凭证（按 uid），用于并发单飞。 */
    @Volatile
    private var lastRefreshed: Map<String, CopilotCredential> = emptyMap()

    /** 各账号续期失败后的冷却截止时刻（按 uid）。 */
    @Volatile
    private var cooldownUntilByUid: Map<String, Long> = emptyMap()

    companion object {
        const val ID = "copilot"

        const val HOST = "githubcopilot.com"

        const val GITHUB_BASE_URL = "https://github.com"

        const val GITHUB_API_URL = "https://api.github.com"

        const val COPILOT_TOKEN_URL = "$GITHUB_API_URL/copilot_internal/v2/token"

        const val ALLOWANCE_URL = "$GITHUB_API_URL/copilot_internal/user"

        const val USER_URL = "$GITHUB_API_URL/user"

        const val BASE_URL = "https://api.githubcopilot.com"

        const val CLIENT_ID = "Iv1.b507a08c87ecfe98"

        const val GRANT_DEVICE = "urn:ietf:params:oauth:grant-type:device_code"

        const val DEVICE_VERIFY_FALLBACK = "https://github.com/login/device"

        const val USER_AGENT = "GitHubCopilotChat/0.68.0"

        const val EDITOR_VERSION = "vscode/1.140.0"

        const val PLUGIN_VERSION = "copilot-chat/0.68.0"

        /** 网络未同步时给面板的兜底模型名（真实清单以 /models 为准）。 */
        val DEFAULT_MODELS: List<String> = listOf(
            "gpt-5.1",
            "gpt-5.1-codex",
            "gpt-5.1-codex-mini",
            "gpt-5",
            "gpt-5-mini",
            "claude-sonnet-4.5",
            "claude-opus-4.1",
            "gemini-3-pro-preview",
            "o3",
            "o4-mini",
        )

        internal const val CONNECT_TIMEOUT_MS = 30_000
        internal const val READ_TIMEOUT_MS = 300_000
    }
}
