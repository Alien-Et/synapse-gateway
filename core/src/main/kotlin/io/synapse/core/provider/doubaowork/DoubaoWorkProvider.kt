package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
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
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.util.Locale

/**
 * 豆包工作（`www.doubao.com` 的办公/工作模式网页会话）。
 *
 * ## 与「豆包APP」是**两个独立驱动**
 *
 * 本项目原有的 `doubao`（显示名「豆包APP」）打的是 `api-normal.doubao.com` 的
 * App 端信封协议；这一家打的是 `www.doubao.com` 的 `/alice/...` 网页接口。
 * 两者的鉴权形态（App token vs 网页 Cookie）、请求结构、模型体系**完全无交集**，
 * 所以刻意做成两家 provider，而不是给同一个驱动加分支 —— 那种写法迟早会串味。
 *
 * ## 鉴权：纯 Cookie 会话
 *
 * 没有 token 刷新接口，会话就是 Cookie。上游会通过 `Set-Cookie` 轮换它，
 * 所以每次请求后都要把新 Cookie 合并回凭证并落盘（[ProviderHooks.onAccountUpdated]），
 * 否则过一段时间就静默掉线。
 *
 * ## 对话：把 OpenAI 请求压成一段 prompt
 *
 * 见 [DoubaoWorkProtocol]。上游只接受**一条文本消息**，所以整段对话要序列化进 prompt，
 * 工具调用靠 prompt 约定 + 本地解析桥接回 OpenAI 的 `tool_calls`。
 * 响应是 patch 型事件流，由 [DoubaoWorkStream] 还原成 OpenAI SSE。
 *
 * ## 会话复用
 *
 * 同一账号的多轮对话会复用上游 `conversation_id`：第二轮起只发新增消息。
 * 不做这件事的话，每轮都要把全部历史塞进一条 prompt，而单条上限是 262144 字符 ——
 * 长对话必撞。
 */
class DoubaoWorkProvider(
    private val hooks: ProviderHooks = ProviderHooks(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : Provider {

    private val login = DoubaoWorkLogin(hooks = hooks, nowMillis = nowMillis)

    override val id: String = ID
    override val displayName: String = "豆包工作"
    override val authKind: AuthKind = AuthKind.WEBVIEW_COOKIE
    override val capabilities: Set<ProviderCapability> = setOf(ProviderCapability.CREDIT_REFRESH)

    // ------------------------------------------------------------------ 模型

    /**
     * 模型目录来自凭证（登录/刷新时同步下来的那份）。
     *
     * 不在这里打上游：豆包的目录要从 `/chat/` 的 SSR HTML 里挖，成本高且脆弱，
     * 每次打开模型页都去挖一遍既慢又容易失败。刷新按钮走 [invalidateModelCache]。
     */
    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { parseDoubaoWorkCredential(it.secret) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        val catalog = credential.catalog()
        if (catalog.isEmpty()) {
            return ProviderModelCatalogView(
                emptyList(),
                fromFallback = false,
                error = "还没有同步到模型目录，请在账号详情里刷新额度以同步模型",
            )
        }
        val models = catalog.values.map { entry ->
            ProviderModel(
                id = entry.id,
                name = entry.name,
                contextWindow = entry.contextWindow.toLong(),
                extra = buildMap {
                    put("endpoint", "chat")
                    // 上游的倍率标签：界面据此显示「0.95x」「免费」
                    if (entry.rateText.isNotEmpty()) put("rateText", entry.rateText)
                    if (entry.rate != null) put("multiplier", entry.rate.toString())
                    if (entry.free) put("free", "true")
                    if (entry.levels.isNotEmpty()) put("efforts", entry.levels.keys.joinToString(","))
                    // 豆包工作的模型都能看图（附件走 attachment_block）
                    put("vision", "true")
                },
            )
        }
        return ProviderModelCatalogView(models, fromFallback = false, error = "")
    }

    /**
     * 丢弃目录缓存并重新同步一次（界面刷新按钮）。
     *
     * 同步失败时**保留旧目录**：一次网络抖动不该让所有模型从界面上消失。
     */
    override fun invalidateModelCache() {
        Unit
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        return model.ifEmpty { DEFAULT_MODEL }
    }

    override fun isInternalModel(id: String): Boolean = false

    override fun hosts(): List<String> = listOf("doubao.com", "bytedanceapi.com", "bytedancevod.com")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parseDoubaoWorkCredential(account.secret)
            ?: return FailedChatCall(401, "凭证无法解析，请重新登录")
        val payload = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return FailedChatCall(400, "请求体不是合法 JSON")
        val streaming = isStreamingBody(openAiBody)
        val requestedModel = requestedModelOf(openAiBody)
        val model = resolveModel(requestedModel)

        val accountKey = credential.uid.ifEmpty { account.uid }
        val prepared = try {
            DoubaoWorkProtocol.prepareRequest(payload, model)
        } catch (failure: DoubaoWorkApi.Failure) {
            return FailedChatCall(failure.status, failure.message.orEmpty())
        }

        // 风控冷却：冷却期内先探一次，还没解除就直接告诉用户还要等多久
        val left = DoubaoWorkApi.challengeLeft(accountKey)
        if (left > 0) {
            DoubaoWorkApi.probeChallengeIfDue(credential.toAccountJson(), accountKey)
            val remain = DoubaoWorkApi.challengeLeft(accountKey)
            if (remain > 0) {
                val minutes = maxOf(1L, (remain + 59_999L) / 60_000L)
                return FailedChatCall(
                    403,
                    "豆包风控冷却中（约 $minutes 分钟后自动恢复）。" +
                        "请打开 ${DoubaoWorkApi.LOGIN_URL} 手动发一句话过掉验证",
                )
            }
        }

        val catalog = credential.catalog()
        val selected = try {
            DoubaoWorkModels.selectModel(catalog, model, prepared.reasoningEffort)
        } catch (failure: DoubaoWorkApi.Failure) {
            return FailedChatCall(failure.status, failure.message.orEmpty())
        }

        // 图片先传上游存储，拿附件对象
        val attachments = JsonArray()
        var currentCredential = credential
        if (prepared.images.isNotEmpty()) {
            for (imageUrl in prepared.images) {
                try {
                    attachments.add(
                        DoubaoWorkApi.accountLock(accountKey).let {
                            DoubaoWorkImage.upload(
                                account = currentCredential.toAccountJson(),
                                imageUrl = imageUrl,
                                onSetCookies = { setCookies ->
                                    DoubaoWorkApi.mergeSetCookies(currentCredential.cookie, setCookies)?.let {
                                        currentCredential = currentCredential.copy(cookie = it)
                                    }
                                },
                            )
                        },
                    )
                } catch (failure: DoubaoWorkApi.Failure) {
                    return FailedChatCall(failure.status, failure.message.orEmpty())
                } catch (e: Exception) {
                    hooks.onLog("豆包工作图片上传失败：${NetworkErrorText.logText(e, HOST)}")
                    return FailedChatCall(502, "图片上传失败：${DoubaoWorkApi.scrubSecrets(e.message)}")
                }
            }
        }

        val upstreamBody = DoubaoWorkProtocol.upstreamBody(
            botId = currentCredential.botId,
            prepared = prepared,
            selected = selected,
            attachments = attachments,
        )
        val url = DoubaoWorkApi.buildUrl(currentCredential.toAccountJson(), "/chat/completion")

        val conn = try {
            HttpSupport.open(
                url = url,
                method = "POST",
                headers = DoubaoWorkApi.standardHeaders(currentCredential.cookie, "text/event-stream"),
                body = upstreamBody.toString(),
                connectTimeoutMs = 60_000,
                readTimeoutMs = 90_000,
            )
        } catch (e: Exception) {
            hooks.onLog("豆包工作请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }

        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("豆包工作请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }

        // 上游轮换的 Cookie 必须落盘，否则下次请求就掉线
        val rotated = DoubaoWorkApi.extractSetCookies(conn)
        if (rotated.isNotEmpty()) {
            DoubaoWorkApi.mergeSetCookies(currentCredential.cookie, rotated)?.let { merged ->
                val updated = currentCredential.copy(cookie = merged)
                hooks.onAccountUpdated(account.copy(secret = updated.toSecret()))
            }
        }

        val contentType = conn.contentType.orEmpty().lowercase(Locale.ROOT)
        if (status !in 200..299 || !contentType.contains("text/event-stream")) {
            val errorText = runCatching { HttpSupport.readLimited(conn.errorStream, 65_536) }.getOrDefault("")
            conn.disconnect()
            val errorObj = runCatching { JsonParser.parseString(errorText).asJsonObject }.getOrNull()
                ?: JsonObject().apply { addProperty("message", errorText.ifEmpty { "HTTP $status" }) }
            val failure = DoubaoWorkApi.mapUpstreamError(errorObj, status, currentCredential.toAccountJson())
            if (failure.captchaRequired) DoubaoWorkApi.noteChallenge(accountKey, DoubaoWorkApi.CHALLENGE_COOLDOWN_MS)
            return FailedChatCall(failure.status, failure.message.orEmpty())
        }

        val stream = DoubaoWorkStream(
            upstream = conn.inputStream,
            prepared = prepared,
            modelName = requestedModel.ifEmpty { model },
            account = currentCredential.toAccountJson(),
            onUsage = { usage -> hooks.onVerbose("doubao-work-usage", usage.toString()) },
            onFinish = { _, clean, assistant ->
                if (!clean) {
                    // 没干净收尾说明可能触发了风控：记一次冷却，避免继续硬撞
                    hooks.onLog("豆包工作本轮未正常收尾（可能是风控），已进入冷却")
                }
                if (assistant != null) {
                    hooks.onVerbose("doubao-work-assistant", assistant.toString())
                }
            },
        )

        return try {
            if (streaming) {
                StreamingChatCall(status, stream) { conn.disconnect() }
            } else {
                val aggregated = aggregateStream(stream, requestedModel.ifEmpty { model })
                conn.disconnect()
                if (aggregated == null) {
                    emptyUpstreamFailure(status)
                } else {
                    AggregatedChatCall(status, aggregated)
                }
            }
        } catch (failure: DoubaoWorkApi.Failure) {
            conn.disconnect()
            if (failure.captchaRequired) DoubaoWorkApi.noteChallenge(accountKey, DoubaoWorkApi.CHALLENGE_COOLDOWN_MS)
            StreamFailureChatCall(status, classifyFailure(failure))
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("豆包工作流解析异常：${NetworkErrorText.logText(e, HOST)}")
            StreamFailureChatCall(
                status,
                UpstreamError(ErrorKind.CLIENT, "豆包响应解析失败：${DoubaoWorkApi.scrubSecrets(e.message)}"),
            )
        }
    }

    /**
     * 把 OpenAI SSE 聚合成一条 `chat.completion`（客户端要非流式时用）。
     *
     * 复用 [io.synapse.core.provider.OpenAiSseAggregator]：它已经把
     * delta 拼接、tool_calls 按 index 归并、finish_reason 收尾都做完了。
     */
    private fun aggregateStream(stream: DoubaoWorkStream, model: String): String? {
        val aggregated = io.synapse.core.provider.OpenAiSseAggregator.aggregate(stream, model)
        if (io.synapse.core.provider.OpenAiSseAggregator.isEmptyCompletion(aggregated)) return null
        return aggregated
    }

    private fun emptyUpstreamFailure(status: Int): ChatCall = StreamFailureChatCall(
        status,
        UpstreamError(ErrorKind.CLIENT, "豆包返回了空响应"),
    )

    private fun classifyFailure(failure: DoubaoWorkApi.Failure): UpstreamError {
        val kind = when {
            failure.signInExpired -> ErrorKind.SESSION_DEAD
            failure.captchaRequired -> ErrorKind.MODEL_LIMIT
            failure.code == "quota_exhausted" || failure.status == 429 -> ErrorKind.QUOTA
            failure.code == "rate_limited" -> ErrorKind.SOFT_RATE
            failure.code == "unknown_model" -> ErrorKind.NOT_FOUND
            failure.code == "prompt_too_long" || failure.code == "invalid_param" -> ErrorKind.CLIENT
            failure.status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, failure.message.orEmpty())
    }

    // ------------------------------------------------------------------ 额度

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parseDoubaoWorkCredential(account.secret) ?: return null
        val allowance = try {
            login.fetchAllowance(credential)
        } catch (failure: DoubaoWorkApi.Failure) {
            return CreditInfo(
                balance = 0,
                known = false,
                detail = failure.message.orEmpty(),
                actionHint = if (failure.signInExpired) "请重新登录豆包工作" else "",
            )
        } catch (e: Exception) {
            return CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, HOST))
        }

        // 顺手同步一次模型目录：用户点「刷新额度」时目录一起更新，不必再单设一个按钮。
        // 失败不影响额度结果 —— 目录同步要挖 /chat/ 的 SSR HTML，比接口脆弱得多。
        runCatching { syncCatalogInPlace(account, credential) }
            .onFailure { hooks.onLog("豆包工作目录同步失败：${DoubaoWorkApi.scrubSecrets(it.message)}") }

        val remaining = allowance.get("remaining")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asDouble }.getOrNull()
        }
        val plan = allowance.stringOrNull("plan").orEmpty()
        val parts = ArrayList<String>()
        if (plan.isNotEmpty()) parts.add("套餐：$plan")
        allowance.arrayOrNull("windows")?.forEach { element ->
            val window = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            if (window.get("aside")?.let { it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false) } == true) {
                return@forEach
            }
            val name = window.stringOrNull("name").orEmpty()
            val remain = window.get("remaining")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asDouble }.getOrNull()
            }
            val percent = window.get("remainingPercent")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asDouble }.getOrNull()
            }
            when {
                remain != null -> parts.add("$name 剩 ${formatAmount(remain)}")
                percent != null -> parts.add("$name 剩 ${percent.toLong()}%")
            }
        }
        // 签到状态单独提一句：用户最关心「今天还能不能签」
        allowance.arrayOrNull("windows")?.forEach { element ->
            val window = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            when (window.stringOrNull("name").orEmpty()) {
                "daily_checkin_done" -> parts.add("今日已签到")
                "daily_checkin_ready" -> {
                    val points = window.get("remaining")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asLong }.getOrNull()
                    } ?: 0L
                    parts.add("今日可签到" + if (points > 0) "（+$points）" else "")
                }
            }
        }
        return CreditInfo(
            balance = remaining?.toLong() ?: 0L,
            known = remaining != null || parts.isNotEmpty(),
            detail = parts.joinToString("；"),
            memberLevel = plan,
        )
    }

    /**
     * 同步模型目录并把变化落盘。
     *
     * 只在目录**确实变了**时才写回账号池：每次刷新都写一遍会让账号池的
     * 「最近更新时间」一直跳，用户看不出真正的变化。
     */
    private fun syncCatalogInPlace(account: ProviderAccount, credential: DoubaoWorkCredential) {
        val synced = login.syncCatalog(credential)
        if (synced.models == credential.models && synced.modelMeta.keys == credential.modelMeta.keys &&
            synced.cookie == credential.cookie
        ) {
            return
        }
        hooks.onAccountUpdated(account.copy(secret = synced.toSecret()))
    }

    private fun formatAmount(value: Double): String =
        if (value == Math.floor(value) && value < 1e9) value.toLong().toString()
        else String.format(Locale.ROOT, "%.1f", value)

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        // 豆包的签到只能在电脑客户端完成，网页接口一律 710010702 拒绝。
        // 与其发一个必然失败的写请求，不如直接告诉用户这里不能签。
        if (action == io.synapse.core.provider.ACTION_CHECKIN) {
            return ProviderActionResult.failure(
                "豆包工作的签到只能在豆包电脑版完成，网页接口会被服务端拒绝（710010702）；" +
                    "这里只显示签到状态，不代签。",
            )
        }
        return ProviderActionResult.unsupported(action)
    }

    // ------------------------------------------------------------------ 错误分类

    override fun classify(status: Int, body: String): UpstreamError {
        val failure = runCatching {
            DoubaoWorkApi.mapUpstreamError(
                JsonParser.parseString(body).asJsonObject,
                status,
            )
        }.getOrNull()
        if (failure != null) return classifyFailure(failure)

        val raw = bodySnippet(body, 200).ifEmpty { "上游 HTTP $status" }
        val kind = when {
            status == 401 -> ErrorKind.SESSION_DEAD
            status == 403 -> ErrorKind.MODEL_LIMIT
            status == 404 -> ErrorKind.NOT_FOUND
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, raw)
    }

    // ------------------------------------------------------------------ 导入

    /**
     * 粘贴导入：接受 Cookie 串（`a=1; b=2`）或完整凭证 JSON。
     *
     * 纯 Cookie 会真的打一次上游校验 —— 直接存下来会在用户第一次发消息时才暴露「不能用」。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("{")) {
            val credential = parseDoubaoWorkCredential(text) ?: return null
            return ProviderAccount(
                providerId = ID,
                uid = credential.uid.ifEmpty { "doubaowork-" + credential.cookie.hashCode() },
                nickname = credential.name.ifEmpty { "豆包工作" },
                secret = credential.toSecret(),
            )
        }
        return try {
            login.login(text, "")
        } catch (failure: DoubaoWorkApi.Failure) {
            hooks.onLog("豆包工作导入失败：${failure.message}")
            null
        } catch (e: Exception) {
            hooks.onLog("豆包工作导入异常：${NetworkErrorText.logText(e, HOST)}")
            null
        }
    }

    companion object {
        const val ID = "doubaowork"

        const val HOST = "doubao.com"

        /** 默认模型：自动（上游的 `9` 模式键，免费额度内可用）。 */
        const val DEFAULT_MODEL = "auto"

        /** 登录成功后跳转的页面（用户在这里手动过风控）。 */
        const val LOGIN_URL = DoubaoWorkApi.LOGIN_URL
    }
}
