package io.synapse.core.provider.meoo

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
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
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.intOrNull
import io.synapse.core.util.newCompletionId
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.InputStream
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 秒悟（meoo.com）供应商。
 *
 * ## 它不是一个「OpenAI 兼容网关」
 *
 * 秒悟是 Agent 平台：模型不能直接用 `chat/completions` 打，只能借它自己的两条会话链路。
 * 因此本 provider 的职责就是把 OpenAI 请求体翻译成秒悟的会话请求，再把会话事件翻译回
 * OpenAI SSE。两条链路都实测可用（2026-11-25）：
 *
 * | 线路 | 接口 | 特点 |
 * |------|------|------|
 * | `btw`（侧问，默认） | `POST /api/agent/btw` | 同步返回 SSE，**不扣积分**，秒回；不带工具调用 |
 * | `start`（完整 Agent） | `GET /api/agent/query` + `POST /api/agent/start` | 走真实 Agent 任务，能改项目文件、调工具；**扣积分**、几十秒 |
 *
 * 线路是**用户偏好**，存 provider options，不进凭证（换线路不该触发重新登录）。
 *
 * ## 会话容器
 *
 * 秒悟的对话都挂在项目下，`projectId` 必须传项目的 `url_id`。第一次对话时自动建一个
 * 名为「智能中枢会话」的项目并写回凭证，之后一直复用它。
 *
 * ## 多轮
 *
 * 两条链路都只接受「一段文本」，没有 messages 数组。这里把 OpenAI 的
 * system / user / assistant 历史拼成带角色标注的一段 prompt 发过去。
 */
class MeooProvider(
    /** 当前线路：见 [LINE_BTW] / [LINE_START]。 */
    private val line: () -> String,
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
) : Provider {

    override val id: String = ID
    override val displayName: String = "秒悟"
    override val authKind: AuthKind = AuthKind.WEBVIEW_COOKIE
    override val capabilities: Set<ProviderCapability> =
        setOf(ProviderCapability.CREDIT_REFRESH, ProviderCapability.CHECKIN)

    override fun hosts(): List<String> = listOf("meoo.com", "meoo.zone", "meoo.host")

    // ---------------------------------------------------------------- 模型目录

    @Volatile
    private var modelsCache: List<ProviderModel> = emptyList()

    @Volatile
    private var modelsFetchedAt: Long = 0

    @Volatile
    private var modelsError: String = ""

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        val credential = account?.let { MeooCredential.parse(it) }
        val fresh = nowMillis() - modelsFetchedAt < MODEL_TTL_MS
        if (fresh && modelsCache.isNotEmpty()) {
            return ProviderModelCatalogView(modelsCache, fromFallback = false, error = "")
        }
        if (credential == null) {
            // 没有账号时仍返回上次缓存（界面不至于一片空白）
            return ProviderModelCatalogView(modelsCache, fromFallback = modelsCache.isNotEmpty(), error = "")
        }
        val fetched = runCatching { fetchModels(credential) }
        val models = fetched.getOrNull()
        if (models != null && models.isNotEmpty()) {
            modelsCache = models
            modelsFetchedAt = nowMillis()
            modelsError = ""
            return ProviderModelCatalogView(models, fromFallback = false, error = "")
        }
        if (models != null && models.isEmpty()) {
            // 上游明确给了空列表：如实返回，不要拿旧缓存冒充
            modelsCache = emptyList()
            modelsFetchedAt = nowMillis()
            modelsError = ""
            return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        }
        val error = fetched.exceptionOrNull()?.let { NetworkErrorText.describe(it, HOST) }
            ?: modelsError.ifEmpty { "模型目录拉取失败" }
        modelsError = error
        return ProviderModelCatalogView(modelsCache, fromFallback = modelsCache.isNotEmpty(), error = error)
    }

    override fun invalidateModelCache() {
        modelsFetchedAt = 0
    }

    private fun fetchModels(credential: MeooCredential): List<ProviderModel> {
        val (status, body) = getJson(credential, PATH_MODELS)
        if (status !in 200..299) throw IllegalStateException("HTTP $status")
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("模型目录不是 JSON")
        val arr = root.objOrNull("data")?.arrayOrNull("models") ?: return emptyList()
        return arr.mapNotNull { element ->
            val obj = element.asObjectOrNull() ?: return@mapNotNull null
            val value = obj.stringOrNull("value").orEmpty()
            if (value.isBlank()) return@mapNotNull null
            val features = obj.arrayOrNull("features")
                ?.mapNotNull { runCatching { it.asString }.getOrNull() }
                .orEmpty()
            val featureText = features.joinToString("、")
            val hasVision = obj.boolOrNull("multimodal") == true ||
                obj.boolOrNull("multimodal_video") == true ||
                features.any { it.contains("图片") || it.contains("视觉") || it.contains("识图") || it.contains("多模态") }
            val hasReasoning = obj.stringOrNull("thinkingMode").orEmpty().isNotBlank() ||
                features.any { it.contains("深度思考") || it.contains("推理") }
            val hasTools = features.any { it.contains("工具") }
            val hasSearch = features.any { it.contains("联网") || it.contains("搜索") }
            val price = obj.stringOrNull("price").orEmpty()
            ProviderModel(
                id = value,
                name = obj.stringOrNull("label").orEmpty().ifBlank { value },
                contextWindow = obj.stringOrNull("context_window")?.toLongOrNull() ?: 0L,
                extra = buildMap {
                    obj.stringOrNull("provider")?.let { put("provider", it) }
                    if (price.isNotBlank()) {
                        put("price", price)
                        put(
                            "rate",
                            when (price.lowercase()) {
                                "cheap" -> "低"
                                "moderate" -> "中"
                                "expensive" -> "高"
                                "veryexpensive" -> "很高"
                                else -> price
                            },
                        )
                    }
                    obj.stringOrNull("description")?.let { put("description", it) }
                    if (featureText.isNotBlank()) put("features", featureText)
                    obj.stringOrNull("max_token")?.let { put("maxOutput", it) }
                    obj.stringOrNull("discountLabel")?.let { put("rateDiscount", it); put("rateDiscountTag", it) }
                    obj.stringOrNull("discountExpiresAt")?.let { put("rateDiscountUntil", it) }
                    if (hasVision) put("vision", "true")
                    if (hasReasoning) put("reasoning", "true")
                    if (hasTools) put("tools", "true")
                    if (hasSearch) put("search", "true")
                },
            )
        }
    }

    override fun resolveModel(requested: String): String = resolveMeooModel(requested, modelsCache)

    override fun isInternalModel(id: String): Boolean = id == MODEL_DEFAULT

    // ---------------------------------------------------------------- 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        var credential = MeooCredential.parse(account)
            ?: return FailedChatCall(401, "秒悟凭证无法解析，请重新登录")
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        val prompt = meooPromptOf(openAiBody)
        // 秒悟没有 function calling 协议：工具清单是以文本形式塞进 prompt 的，
        // 模型的「调用意图」也只能以 JSON 文本回来。这里判断要不要把它转成
        // 标准 tool_calls——要转就必须先拿到完整正文，所以带工具的请求不走流式转发。
        val toolsJson = runCatching {
            JsonParser.parseString(openAiBody).asJsonObject.arrayOrNull("tools")
        }.getOrNull()
        val toolNames = meooToolNames(toolsJson)
        val hasTools = toolsJson != null && toolsJson.size() > 0
        hooks.onLog("MEOO 请求：tools=${toolsJson?.size() ?: 0} hasTools=$hasTools prompt=${prompt.length}")
        if (prompt.isBlank()) return FailedChatCall(400, "请求里没有可发送的用户消息")

        // 秒悟的对话必须挂在「项目（应用）」下。这里的目标是**固定一个对话框**：
        // 凭证里记了 urlId 就一直用它，只有第一次（或它被上游删掉）才建一个新的，
        // 建的时候不传名字，标题交给网页端按对话内容自己生成。
        // 不再按名字查项目列表 —— 秒悟本来就会把项目名改成会话标题，名字匹配不上，
        // 旧逻辑因此在侧栏里刷出一排「智能中枢会话」。
        val urlId = try {
            resolveConversationProject(credential)
        } catch (e: Exception) {
            return FailedChatCall(0, "秒悟会话项目不可用：${NetworkErrorText.describe(e, HOST)}")
        }
        if (urlId != credential.urlId) {
            credential = credential.copy(urlId = urlId)
            // 把当前在用的项目写回账号池，界面上能看到绑定的容器
            hooks.onAccountUpdated(
                account.copy(
                    nickname = account.nickname.ifEmpty { "秒悟账号" },
                    secret = credential.toSecret(),
                ),
            )
        }

        // 会话容器可能已经被上游删掉：那时 btw 不是 4xx，而是 **HTTP 200 +
        // `{"success":false,"error":{"message":"应用不存在"}}` 的 application/json**
        // （实测 74 字节，根本不是 SSE）。当 SSE 读就只有零帧 → 客户端看到
        // 「上游没有返回任何内容」，而且每轮都复现。所以这里认清这种响应，
        // 直接重建项目再重试一次，而不是把空流当成功。
        var currentUrlId = urlId
        var attempt = 0
        while (true) {
            val call = try {
                when (line()) {
                    LINE_START -> openAgentChat(credential, currentUrlId, prompt, model, streaming)
                    else -> openBtwChat(credential, currentUrlId, prompt, model, streaming, hasTools, toolNames)
                }
            } catch (e: StaleProjectException) {
                if (attempt >= 1) {
                    return FailedChatCall(502, "秒悟会话项目已失效（${e.detail}），重建后仍不可用")
                }
                attempt++
                // 清掉凭证里的死 id，resolveConversationProject 才会去新建
                credential = credential.copy(urlId = "")
                currentUrlId = try {
                    resolveConversationProject(credential)
                } catch (create: Exception) {
                    return FailedChatCall(0, "秒悟会话项目重建失败：${NetworkErrorText.describe(create, HOST)}")
                }
                credential = credential.copy(urlId = currentUrlId)
                hooks.onAccountUpdated(
                    account.copy(
                        nickname = account.nickname.ifEmpty { "秒悟账号" },
                        secret = credential.toSecret(),
                    ),
                )
                continue
            }
            return call
        }
    }

    /** 侧问线路：单次 POST，同步 SSE，不扣积分。 */
    private fun openBtwChat(
        credential: MeooCredential,
        urlId: String,
        prompt: String,
        model: String,
        streaming: Boolean,
        hasTools: Boolean,
        toolNames: List<String> = emptyList(),
        retried: Boolean = false,
    ): ChatCall {
        val body = JsonObject().apply {
            addProperty("question", prompt)
            addProperty("projectId", urlId)
        }.toString()
        val conn = try {
            HttpSupport.open(
                url = "$BASE$PATH_BTW",
                method = "POST",
                headers = jsonHeaders(credential),
                body = body,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            hooks.onLog("秒悟侧问请求异常：${NetworkErrorText.logText(e, HOST)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            return FailedChatCall(0, NetworkErrorText.describe(e, HOST))
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            conn.disconnect()
            return FailedChatCall(status, errorBody)
        }
        // 200 也可能是 JSON 错误体（项目被删时就是 200 + {"success":false,...}）
        val contentType = runCatching { conn.getHeaderField("Content-Type").orEmpty() }.getOrDefault("")
        if (contentType.isNotBlank() && !contentType.contains("event-stream", ignoreCase = true)) {
            val raw = runCatching { HttpSupport.readLimited(conn.inputStream) }.getOrDefault("")
            conn.disconnect()
            val message = meooJsonError(raw)
            if (message != null) {
                if (looksLikeStaleProject(message)) throw StaleProjectException(message)
                return FailedChatCall(502, "秒悟：$message")
            }
            return FailedChatCall(502, "秒悟返回了非流式响应（$contentType）：${raw.take(200)}")
        }

        val completionId = newCompletionId()
        val created = nowMillis() / 1000
        val translator = BtwTranslator(completionId, model, created, hasTools, toolNames) { text ->
            hooks.onLog("BTW diag: $text")
        }
        // 上游到底给了什么，写一行到运行日志（logcat: SynapseGateway），排查 0 字节问题用
        val probed = ProbeStream(conn.inputStream) { bytes, head, hex ->
            hooks.onLog("BTW urlId=$urlId prompt=${prompt.length} status=$status bytes=$bytes head=$head")
            if (bytes > 0) hooks.onLog("BTW head-hex=$hex")
            if (bytes == 0L) {
                val (meStatus, meBody) = runCatching { getJson(credential, PATH_ME) }
                    .getOrDefault(0 to "")
                hooks.onLog(
                    "BTW 空流自检：/api/v1/user/me -> $meStatus ${meBody.take(120)}",
                )
            }
        }
        // 带工具的请求必须**整段看完再决定**：模型写到一半被输出上限截断时，
        // 客户端还一个字都没收到 —— 这时在网关内部重试一次（带纠正指令），
        // 比把半截 JSON 或一条「又失败了」丢给用户有用得多。实测同一 49 条历史：
        // 一次直出成功、一次截断，重试后才稳定落到 edit_file。
        if (hasTools) {
            val frames = ArrayList<String>(256)
            var total = 0L
            val reader = probed.bufferedReader(StandardCharsets.UTF_8)
            runCatching {
                while (true) {
                    val line = reader.readLine() ?: break
                    total += line.length + 1
                    if (total > MEOO_MAX_UPSTREAM_CHARS) break
                    frames += translator.translate(line)
                }
                frames += translator.finish()
            }.onFailure { hooks.onLog("BTW 读流异常：${NetworkErrorText.logText(it, HOST)}") }
            runCatching { reader.close() }
            if (translator.truncated && !retried) {
                val source = translator.sourceText
                val salvaged = salvageTruncatedCall(credential, urlId, source, toolNames)
                if (salvaged != null) {
                    conn.disconnect()
                    hooks.onLog("BTW 截断自救：${salvaged.name} args=${salvaged.arguments.length}")
                    val prose = source.substringBefore('{').trim()
                    val out = StringBuilder()
                    if (prose.isNotEmpty()) {
                        out.append(chunkFrame(completionId, model, created, prose))
                    }
                    out.append(translator.toolCallFrames(listOf(salvaged)).joinToString("")).append(SSE_DONE)
                    val bytes = out.toString().toByteArray(StandardCharsets.UTF_8)
                    if (streaming) {
                        return StreamingChatCall(status, ByteArrayInputStream(bytes)) {}
                    }
                    return AggregatedChatCall(
                        status,
                        OpenAiSseAggregator.aggregate(ByteArrayInputStream(bytes), model),
                    )
                }
                conn.disconnect()
                hooks.onLog("BTW 输出被截断 → 自动重试一次（prompt=${prompt.length}）")
                return openBtwChat(
                    credential = credential,
                    urlId = urlId,
                    prompt = prompt + MEOO_TRUNCATION_RETRY_HINT,
                    model = model,
                    streaming = streaming,
                    hasTools = hasTools,
                    toolNames = toolNames,
                    retried = true,
                )
            }
            val bytes = frames.joinToString("").toByteArray(StandardCharsets.UTF_8)
            if (streaming) {
                return StreamingChatCall(status, ByteArrayInputStream(bytes)) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(ByteArrayInputStream(bytes), model)
            } finally {
                conn.disconnect()
            }
            if (OpenAiSseAggregator.isEmptyCompletion(aggregated) || isEmptyCompletion(aggregated)) {
                return FailedChatCall(
                    502,
                    "秒悟返回了空响应（会话项目可能已失效，下一轮会自动重建；若持续为空请重新登录）",
                )
            }
            promoteMeooToolCalls(aggregated)?.let { return AggregatedChatCall(status, it) }
            return AggregatedChatCall(status, aggregated)
        }
        val stream = io.synapse.core.provider.LineTransformStream(
            source = probed,
            transform = { textLine -> translator.translate(textLine) },
            onFinish = { translator.finish() },
        )
        val wrapped = object : InputStream() {
            override fun read(): Int = stream.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
            override fun close() {
                runCatching { stream.close() }
                conn.disconnect()
            }
        }
        if (streaming) {
            return StreamingChatCall(status, wrapped) { conn.disconnect() }
        }
        val aggregated = try {
            OpenAiSseAggregator.aggregate(wrapped, model)
        } finally {
            conn.disconnect()
        }
        if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
            return FailedChatCall(status, "秒悟返回了空回复（侧问线路可能被限流）")
        }
        // 空响应要如实报错：秒悟在「应用不存在 / 会话被回收」时就是 200 + 空 SSE，
        // 直接透传会让客户端只看到一条没有内容的成功回复。
        if (isEmptyCompletion(aggregated)) {
            return FailedChatCall(
                502,
                "秒悟返回了空响应（会话项目可能已失效，下一轮会自动重建；若持续为空请重新登录）",
            )
        }
        // 模型把调用意图写成了正文里的 JSON：提成标准 tool_calls，
        // 否则客户端只会在气泡里显示一段 {"tool_calls":...} 的文本，工具永远不会执行。
        if (hasTools) {
            promoteMeooToolCalls(aggregated)?.let { return AggregatedChatCall(status, it) }
        }
        return AggregatedChatCall(status, aggregated)
    }

    /**
     * 截断自救。
     *
     * 两种形态：
     *  1. 内容写完了、只差收尾括号 → 补齐即可，不再请求上游；
     *  2. 断在 `new_text`/`text` 字符串里 → 只发「接着这段继续」，把内容续起来，
     *     再由网关自己拼成标准调用（不指望模型重新吐一遍 23KB 的 JSON）。
     *
     * 都失败才回到「整段重试一次」。
     */
    private fun salvageTruncatedCall(
        credential: MeooCredential,
        urlId: String,
        source: String,
        toolNames: List<String>,
    ): RoutedCall? {
        repairTruncatedCall(source)?.let { obj ->
            val arr = obj.arrayOrNull("tool_calls") ?: obj.arrayOrNull("toolCalls")
            val first = arr?.firstOrNull()?.asObjectOrNull()
            if (first != null) {
                val name = first.stringOrNull("name")
                    ?: first.objOrNull("function")?.stringOrNull("name")
                if (!name.isNullOrBlank() && (toolNames.isEmpty() || name in toolNames)) {
                    val raw = first.get("arguments") ?: first.objOrNull("function")?.get("arguments")
                    val args = when {
                        raw == null || raw.isJsonNull -> "{}"
                        raw.isJsonObject -> raw.toString()
                        else -> raw.asString
                    }
                    return RoutedCall(name, args)
                }
            }
        }
        val part = splitPartialToolCall(source) ?: return null
        if (toolNames.isNotEmpty() && part.name !in toolNames) return null
        var content = part.value
        var rounds = 0
        while (rounds < MEOO_CONTINUE_ROUNDS && content.length < MEOO_CONTINUE_MAX_CHARS) {
            if (looksCompleteContent(part.field, content)) break
            val question = "【只续写正文】下面这段内容已经写到这里（末尾部分）：\n<<<已写\n" +
                content.takeLast(1800) +
                "\n已写>>>\n\n请**只输出接下来的内容本身**，从断点直接继续：\n" +
                "1. 不要重复上面任何内容，不要重新开头；\n" +
                "2. 不要输出 JSON、引号、括号、代码围栏或解释；\n" +
                "3. 保持原格式（HTML/CSS/JS 原样），换行照常换行。"
            val raw = btwPlainText(credential, urlId, question)
            rounds++
            val piece = cleanContinuation(raw)
            if (piece.isBlank()) break
            val before = content.length
            content += piece.substring(overlapSuffix(content, piece))
            hooks.onLog("BTW 续写第 $rounds 段：+${content.length - before} 总=${content.length}")
            if (content.length == before) break
        }
        // 宁可不写，也不把半份文件写进磁盘
        if (!looksCompleteContent(part.field, content)) {
            hooks.onLog("BTW 续写不完整，放弃：field=${part.field} len=${content.length}")
            return null
        }
        if (content.length <= part.value.length) return null
        return RoutedCall(part.name, buildArguments(part, content))
    }

    /** 去掉续写回来可能带的围栏 / 前言。 */
    private fun cleanContinuation(text: String): String {
        var t = text.trim()
        if (t.startsWith("```")) t = t.substringAfter('\n', "").trimStart()
        if (t.endsWith("```")) t = t.dropLast(3).trimEnd()
        return t
    }

    /** 只发一句话到 btw，把正文拼回来（续写用，不带工具清单、不解析调用）。 */
    private fun btwPlainText(credential: MeooCredential, urlId: String, question: String): String {
        val body = JsonObject().apply {
            addProperty("question", question)
            addProperty("projectId", urlId)
        }.toString()
        val conn = runCatching {
            HttpSupport.open(
                url = "$BASE$PATH_BTW",
                method = "POST",
                headers = jsonHeaders(credential),
                body = body,
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
        }.getOrNull() ?: return ""
        return try {
            if (conn.responseCode !in 200..299) return ""
            val sb = StringBuilder()
            val reader = conn.inputStream.bufferedReader(StandardCharsets.UTF_8)
            while (sb.length < 200_000) {
                val line = reader.readLine() ?: break
                val payload = line.trim().removePrefix("data:").trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                    ?: continue
                if (obj.stringOrNull("type") == "text") {
                    sb.append(obj.stringOrNull("text").orEmpty())
                } else if (obj.has("choices")) {
                    obj.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()
                        ?.objOrNull("delta")?.stringOrNull("content")?.let { sb.append(it) }
                }
            }
            sb.toString()
        } catch (e: Exception) {
            hooks.onLog("BTW 续写请求异常：${NetworkErrorText.logText(e, HOST)}")
            ""
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 完整 Agent 线路：先订阅 `query` 事件流，再提交 `start`，按 taskId 过滤增量。
     *
     * 两条连接必须并发：事件流要先建立，否则 `start` 触发的前几帧会丢。
     * 读流放在后台线程，主线程立刻把 [QueueSseStream] 交给网关，保证真流式。
     */
    private fun openAgentChat(
        credential: MeooCredential,
        urlId: String,
        prompt: String,
        model: String,
        streaming: Boolean,
    ): ChatCall {
        val completionId = newCompletionId()
        val created = nowMillis() / 1000
        val queue = LinkedBlockingQueue<String>()
        val closed = AtomicBoolean(false)

        val worker = Thread {
            runCatching {
                runAgent(credential, urlId, prompt, model, completionId, created, queue, closed)
            }.onFailure { e ->
                hooks.onLog("秒悟 Agent 流异常：${NetworkErrorText.logText(e, HOST)}")
                queue.offer(errorFrame(completionId, model, created, NetworkErrorText.describe(e, HOST)))
                queue.offer(SSE_DONE)
                queue.offer(POISON)
            }
        }
        worker.name = "meoo-agent-stream"
        worker.isDaemon = true
        worker.start()

        val source = QueueSseStream(queue, closed)
        if (streaming) {
            return StreamingChatCall(200, source) {}
        }
        val aggregated = OpenAiSseAggregator.aggregate(source, model)
        if (OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
            return FailedChatCall(200, "秒悟 Agent 没有返回任何内容")
        }
        return AggregatedChatCall(200, aggregated)
    }

    /** 后台线程主体：订阅事件流 → 提交任务 → 把增量塞进队列。 */
    private fun runAgent(
        credential: MeooCredential,
        urlId: String,
        prompt: String,
        model: String,
        completionId: String,
        created: Long,
        queue: LinkedBlockingQueue<String>,
        closed: AtomicBoolean,
    ) {
        val queryConn = HttpSupport.open(
            url = "$BASE$PATH_QUERY?projectId=$urlId",
            method = "GET",
            headers = sseHeaders(credential),
            body = null,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = AGENT_TIMEOUT_MS,
        )
        val queryStatus = try {
            queryConn.responseCode
        } catch (e: Exception) {
            queryConn.disconnect()
            throw IllegalStateException("秒悟事件流订阅失败", e)
        }
        if (queryStatus !in 200..299) {
            val text = runCatching { HttpSupport.readLimited(queryConn.errorStream) }.getOrDefault("")
            queryConn.disconnect()
            queue.offer(errorFrame(completionId, model, created, "秒悟事件流订阅失败：HTTP $queryStatus $text"))
            queue.offer(SSE_DONE)
            queue.offer(POISON)
            return
        }

        // 流已建立，再提交任务：这样任务触发的第一帧也不会丢
        val taskId = submitAgentTask(credential, urlId, prompt, model)
        if (taskId.isNullOrBlank()) {
            queryConn.disconnect()
            queue.offer(errorFrame(completionId, model, created, "秒悟任务提交失败"))
            queue.offer(SSE_DONE)
            queue.offer(POISON)
            return
        }

        var finished = false
        val reader = queryConn.inputStream.bufferedReader(StandardCharsets.UTF_8)
        try {
            while (!closed.get()) {
                val raw = reader.readLine() ?: break
                val textLine = raw.trim()
                if (textLine.isEmpty() || textLine.startsWith(":") || textLine.startsWith("event:")) continue

                val payload = textLine.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue

                val eventTaskId = obj.stringOrNull("taskId").orEmpty()
                when (obj.stringOrNull("type")) {
                    "ui_event" -> {
                        val data = obj.objOrNull("data") ?: continue
                        // 过滤掉别的任务（同一项目可能有历史任务的回放）
                        if (eventTaskId.isNotEmpty() && eventTaskId != taskId) continue
                        val eventType = data.stringOrNull("type").orEmpty()
                        val inner = data.objOrNull("data") ?: JsonObject()
                        when (eventType) {
                            "ui:agent_message_update" -> {
                                val delta = inner.stringOrNull("delta").orEmpty()
                                if (delta.isNotEmpty()) queue.offer(chunkFrame(completionId, model, created, delta))
                            }
                            "ui:agent_finish_reason" -> {
                                val reason = inner.stringOrNull("finish_reason").orEmpty().ifBlank { "stop" }
                                queue.offer(finishFrame(completionId, model, created, reason))
                            }
                            "ui:agent_error" -> {
                                val msg = inner.stringOrNull("message").orEmpty().ifBlank { "秒悟 Agent 执行失败" }
                                queue.offer(errorFrame(completionId, model, created, msg))
                                finished = true
                            }
                        }
                    }
                    "task_complete" -> {
                        if (eventTaskId.isNotEmpty() && eventTaskId != taskId) continue
                        val answer = obj.stringOrNull("text").orEmpty()
                        if (answer.isNotEmpty()) queue.offer(chunkFrame(completionId, model, created, answer))
                        finished = true
                    }
                }
                if (finished) break
            }
        } finally {
            runCatching { reader.close() }
            runCatching { queryConn.disconnect() }
        }

        queue.offer(SSE_DONE)
        queue.offer(POISON)
    }

    /** 提交一次 Agent 任务，返回 taskId；失败返回 null。 */
    private fun submitAgentTask(
        credential: MeooCredential,
        urlId: String,
        prompt: String,
        model: String,
    ): String? {
        val body = JsonObject().apply {
            addProperty("message", prompt)
            addProperty("projectId", urlId)
            addProperty("model", model)
        }.toString()
        val conn = HttpSupport.open(
            url = "$BASE$PATH_START",
            method = "POST",
            headers = jsonHeaders(credential),
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = 60_000,
        )
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            hooks.onLog("秒悟 start 异常：${NetworkErrorText.logText(e, HOST)}")
            return null
        }
        val text = runCatching {
            if (status in 200..299) HttpSupport.readLimited(conn.inputStream)
            else HttpSupport.readLimited(conn.errorStream)
        }.getOrDefault("")
        conn.disconnect()
        if (status !in 200..299) {
            hooks.onLog("秒悟 start 失败：HTTP $status $text")
            return null
        }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        return obj.objOrNull("data")?.stringOrNull("taskId")
    }

    // ---------------------------------------------------------------- 额度 / 签到

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = MeooCredential.parse(account) ?: return null
        val (status, body) = getJson(credential, PATH_ENTITLEMENT)
        if (status !in 200..299) {
            return CreditInfo(
                balance = 0,
                known = false,
                detail = "秒悟额度查询失败：HTTP $status",
            )
        }
        val data = runCatching { JsonParser.parseString(body).asJsonObject }
            .getOrNull()?.objOrNull("data")
            ?: return CreditInfo(0, known = false, detail = "秒悟额度响应无法解析")
        val account_ = data.objOrNull("userPointInfo")?.objOrNull("account")
        val balance = account_?.stringOrNull("availableBalance")?.toLongOrNull() ?: 0
        val plan = data.stringOrNull("planCode").orEmpty()
        val member = data.stringOrNull("planName").orEmpty()
        val quota = data.arrayOrNull("benefits")
            ?.mapNotNull { it.asObjectOrNull() }
            ?.firstOrNull { it.stringOrNull("typeCode") == "model_credits" }
        val quotaTotal = quota?.stringOrNull("quota")?.toLongOrNull() ?: 0
        val used = quota?.stringOrNull("used")?.toLongOrNull() ?: 0
        return CreditInfo(
            balance = balance,
            known = true,
            detail = buildString {
                append("套餐：").append(member.ifBlank { plan })
                if (quotaTotal > 0) {
                    append("｜本月模型积分：").append(used).append("/").append(quotaTotal)
                }
            },
            memberLevel = member,
        )
    }

    override fun performAction(account: ProviderAccount, action: String, payload: JsonObject): ProviderActionResult {
        if (action != ACTION_CHECKIN) return ProviderActionResult.unsupported(action)
        val credential = MeooCredential.parse(account)
            ?: return ProviderActionResult.failure("凭证无法解析")
        val (status, body) = getJson(credential, PATH_CHECKIN)
        if (status !in 200..299) return ProviderActionResult.failure("秒悟签到失败：HTTP $status")
        val data = runCatching { JsonParser.parseString(body).asJsonObject }
            .getOrNull()?.objOrNull("data") ?: return ProviderActionResult.failure("秒悟签到响应无法解析")
        val granted = data.stringOrNull("dailyLoginGranted") == "true" ||
            data.get("dailyLoginGranted")?.asBoolean == true
        return if (granted) {
            val amount = data.stringOrNull("dailyLoginGrantAmount") ?: data.get("dailyLoginGrantAmount")?.asLong?.toString().orEmpty()
            val after = data.stringOrNull("dailyLoginBalanceAfter") ?: data.get("dailyLoginBalanceAfter")?.asLong?.toString().orEmpty()
            ProviderActionResult.success("签到成功：+$amount 积分，当前余额 $after")
        } else {
            val reason = data.stringOrNull("dailyLoginSkipReason").orEmpty()
            val text = when (reason) {
                "ALREADY_GRANTED_TODAY" -> "今天已经签到过了"
                "" -> "签到未发放（上游未说明原因）"
                else -> "签到未发放：$reason"
            }
            ProviderActionResult.success(text)
        }
    }

    // ---------------------------------------------------------------- 凭证

    override fun importCredentials(raw: String): ProviderAccount? {
        val credential = MeooCredential.parseSecret(raw) ?: return null
        // 拉一次 /api/v1/user/me 补上真实 user_id 与昵称；失败也不影响导入
        val profile = runCatching { fetchProfile(credential) }.getOrNull()
        val withId = credential.copy(userId = profile?.first.orEmpty().ifBlank { credential.userId })
        return ProviderAccount(
            providerId = ID,
            uid = withId.uid(),
            nickname = profile?.second.orEmpty().ifBlank { "秒悟账号" },
            secret = withId.toSecret(),
        )
    }

    private fun fetchProfile(credential: MeooCredential): Pair<String, String>? {
        val (status, body) = getJson(credential, PATH_ME)
        if (status !in 200..299) return null
        val data = runCatching { JsonParser.parseString(body).asJsonObject }
            .getOrNull()?.objOrNull("data") ?: return null
        val userId = data.stringOrNull("user_id").orEmpty()
        val name = data.stringOrNull("username").orEmpty()
        if (userId.isEmpty() && name.isEmpty()) return null
        return userId to name
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val raw = extractMessage(body).ifEmpty { "上游 HTTP $status" }
        val needLogin = body.contains("need_login") || body.contains("登录态已失效")
        val kind = when {
            needLogin || status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            body.contains("额度") && body.contains("不足") -> ErrorKind.QUOTA
            status == 429 -> ErrorKind.SOFT_RATE
            status in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return UpstreamError(kind, explain(status, kind, raw))
    }

    private fun explain(status: Int, kind: ErrorKind, raw: String): String {
        if (raw.any { it.code in 0x4E00..0x9FFF }) return raw
        val hint = when {
            kind == ErrorKind.SESSION_DEAD -> "秒悟登录态已失效（oneday 会话 Cookie 过期），需要重新登录"
            kind == ErrorKind.QUOTA -> "秒悟模型积分不足"
            status == 429 -> "秒悟限流，稍后自动恢复"
            status in 500..599 -> "秒悟上游服务异常"
            else -> return raw
        }
        return "$hint｜上游原文：$raw"
    }

    private fun extractMessage(body: String): String {
        if (body.isBlank()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
        obj.objOrNull("error")?.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        obj.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        obj.stringOrNull("msg")?.takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    // ---------------------------------------------------------------- 内部工具

    private fun ensureProject(credential: MeooCredential): String {
        // 不传 name：秒悟先给一个 `untitled`，之后由网页端按对话内容自己改标题。
        // 早先固定传「智能中枢会话」，结果侧栏里刷出一排同名对话，用户不想要。
        val body = "{}"
        val conn = HttpSupport.open(
            url = "$BASE$PATH_PROJECT",
            method = "POST",
            headers = jsonHeaders(credential),
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
        val status = conn.responseCode
        val text = runCatching { HttpSupport.readLimited(conn.inputStream) }.getOrDefault("")
        conn.disconnect()
        if (status !in 200..299) throw IllegalStateException("创建会话项目失败：HTTP $status $text")
        val data = runCatching { JsonParser.parseString(text).asJsonObject }
            .getOrNull()?.objOrNull("data")
            ?: throw IllegalStateException("创建会话项目响应无法解析")
        return data.stringOrNull("url_id").orEmpty().ifBlank {
            throw IllegalStateException("创建会话项目未返回 url_id")
        }
    }

    /**
     * 这次对话该用哪个项目：**凭证里记的那个，一个用到死**。
     *
     * 这是「固定一个对话框」的落点：
     *  - 网页侧栏里只会出现**一个**秒悟项目，标题由上游按对话内容自己生成；
     *  - 不再按名字查列表 —— 秒悟本来就会把项目名改成会话标题（实测
     *    「智能中枢会话」聊完变成「你好」「拓扑图修复」），按名字匹配永远对不上，
     *    旧逻辑于是每轮都新建一个，把侧栏刷成一片同名。
     *
     * 项目被删（上游回 200 + `应用不存在`）时由 [openChat] 捕获重建并覆盖凭证，
     * 所以自愈仍然在，只是不再需要每轮列表。
     */
    private fun resolveConversationProject(credential: MeooCredential): String {
        credential.urlId.takeIf { it.isNotEmpty() }?.let { return it }
        return ensureProject(credential)
    }

    private fun getJson(credential: MeooCredential, path: String): Pair<Int, String> {
        val conn = HttpSupport.open(
            url = "$BASE$path",
            method = "GET",
            headers = jsonHeaders(credential),
            body = null,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )
        val status = conn.responseCode
        val text = runCatching {
            if (status in 200..299) HttpSupport.readLimited(conn.inputStream)
            else HttpSupport.readLimited(conn.errorStream)
        }.getOrDefault("")
        conn.disconnect()
        return status to text
    }

    private fun jsonHeaders(credential: MeooCredential): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json, text/plain, */*",
        "Content-Type" to "application/json",
        "Cookie" to credential.cookie,
        "Origin" to BASE,
        "Referer" to "$BASE/",
    )

    private fun sseHeaders(credential: MeooCredential): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/event-stream",
        "Cookie" to credential.cookie,
        "Origin" to BASE,
        "Referer" to "$BASE/",
        "Cache-Control" to "no-cache",
    )

    /**
     * 旁路探针：统计上游到底吐了多少字节、开头长什么样，流结束（或断开）时回调一次。
     *
     * 为什么需要：上游「200 + 0 字节」时，后面的 raw/diag 全是空的，光看客户端报错
     * 根本分不清是「上游没给」「给了但解析丢」「Cookie 死了」。这一行日志直接给答案。
     */
    private class ProbeStream(
        private val source: InputStream,
        private val limit: Int = 400,
        private val onClose: (bytes: Long, head: String, hex: String) -> Unit,
    ) : InputStream() {
        private var total = 0L
        private val head = StringBuilder()
        private val hex = StringBuilder()
        private var reported = false

        private fun record(b: Int) {
            if (b < 0) return
            total++
            if (head.length < limit) {
                val c = b.toChar()
                head.append(
                    when {
                        c == '\n' -> '⏎'
                        c.code in 32..126 -> c
                        else -> '.'
                    },
                )
            }
            // 前 240 字节的十六进制：编码问题（GBK / BOM / 控制字符）只能靠原始字节判断
            if (hex.length < 480) hex.append(String.format("%02x", b and 0xFF))
        }

        private fun report() {
            if (reported) return
            reported = true
            runCatching { onClose(total, head.toString(), hex.toString()) }
        }

        override fun read(): Int {
            val v = source.read()
            if (v < 0) report() else record(v)
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = source.read(b, off, len)
            if (n <= 0) {
                if (n < 0) report()
                return n
            }
            for (i in 0 until n) record(b[off + i].toInt() and 0xFF)
            return n
        }

        override fun close() {
            report()
            runCatching { source.close() }
        }
    }

    /** 从队列读 OpenAI 帧的输入流；读到 [POISON] 结束。 */
    private class QueueSseStream(
        private val queue: LinkedBlockingQueue<String>,
        private val closed: AtomicBoolean,
    ) : InputStream() {
        private var pending: ByteArray = EMPTY
        private var offset = 0
        private var finished = false

        private fun fill(): Boolean {
            while (offset >= pending.size) {
                if (finished) return false
                val next = queue.poll(1, TimeUnit.SECONDS)
                if (next == null) {
                    if (closed.get()) {
                        finished = true
                        return false
                    }
                    continue
                }
                if (next == POISON) {
                    finished = true
                    return false
                }
                pending = next.toByteArray(StandardCharsets.UTF_8)
                offset = 0
                if (pending.isNotEmpty()) return true
            }
            return true
        }

        override fun read(): Int {
            if (!fill()) return -1
            return pending[offset++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val count = minOf(len, pending.size - offset)
            System.arraycopy(pending, offset, b, off, count)
            offset += count
            return count
        }

        override fun close() {
            closed.set(true)
        }

        private companion object {
            val EMPTY = ByteArray(0)
        }
    }

/** 会话项目已被上游删掉（200 + JSON 错误体）：调用方可以重建项目后重试。 */
private class StaleProjectException(val detail: String) : RuntimeException(detail)

/** 侧问线路的行翻译器：`data: {"type":"text"|"done"|"error"}`。 */
    internal class BtwTranslator(
        private val completionId: String,
        private val model: String,
        private val created: Long,
        /**
         * 本次请求带工具。为 true 时**整段攒完再决定**：
         * 模型经常「先说一句人话、再吐 `{"tool_calls":…}`」，一旦先把前面那句流式发出去，
         * 后面的工具调用就永远追不回来了（客户端只会看到一段 JSON 文本，工具不执行）。
         */
        private val hasTools: Boolean = false,
        /**
         * 本次请求声明的工具名。模型有时不写 JSON，而是写成像函数调用的一行文字
         * （`workspace_read_file({"path":"/a"})`），只有知道名单才敢认，否则正文里
         * 随便一个 `foo(...)` 都会被误判成调用。
         */
        private val toolNames: List<String> = emptyList(),
        /** 解析诊断出口（只在排查时用）。 */
        private val onDiag: ((String) -> Unit)? = null,
    ) {
        private var diagLines = 0

        private fun diag(text: String) {
            if (onDiag == null || diagLines >= 8) return
            diagLines++
            runCatching { onDiag(text) }
        }
        private var sentRole = false
        private val buffer = StringBuilder()

        /** 已经确定这一轮不是工具调用（开口不是 `{`）。 */
        private var decided = false

        /** 正文开头就是 JSON/围栏 → 按工具调用处理，先攒着不吐。 */
        private var toolMode = false

        /** 是否已经向客户端吐过正文字符。 */
        private var emitted = false

        /** 是否产出过任何一帧（正文 / 工具调用 / 错误）。 */
        private var sentAnything = false

        /** 这一轮是否已经收过尾（[DONE] / finish_reason / 秒悟的 done）。 */
        private var finalized = false

        /** 是否因为单次输出上限被判成「半截工具调用」——外层据此决定要不要内部续写/重试。 */
        var truncated = false
            private set

        /** 被判成截断的那段原文（外层拿它做「续写拼接」）。 */
        var truncatedSource: String? = null
            private set

        /** 被截断时已经攒到的原文（续写要用它当断点）。 */
        val sourceText: String
            get() = if (buffer.isNotEmpty()) buffer.toString() else ""

        /** OpenAI 兼容流里带的 finish_reason。 */
        private var finishReason: String? = null

        /**
         * 原生 `delta.tool_calls` 的分片累积。
         *
         * 实测（66 条真实上游流、25331 个 chunk）：秒悟的 btw **本来就是 OpenAI 流**，
         * 而且 56/66 条是以 `finish_reason: "tool_calls"` 结束的 —— 模型会直接把调用
         * 走原生 tool_calls 通道分片吐出来（第一片给 index/id/name，后面逐片追加
         * arguments 字符串）。这时正文是空的，只认 `{"type":"text"}` 或只读 content
         * 都会得到「没有返回任何内容」。所以必须按 index 攒起来再拼成完整调用。
         */
        private val pendingCalls = LinkedHashMap<Int, PendingCall>()

        fun translate(line: String): List<String> {
            val text = line.trim()
            if (text.isEmpty() || text.startsWith(":")) return emptyList()
            // 秒悟自己的流是 `data: {json}`（冒号后带空格），OpenAI 兼容流是
            // `data:{json}`（不带空格）；removePrefix + trim 两种都吃得住。
            val payload = text.removePrefix("data:").trim()
            if (payload.isEmpty()) return emptyList()
            if (payload == "[DONE]") {
                val frames = finalizeOnce()
                if (frames.isNotEmpty()) sentAnything = true
                return frames
            }
            val obj = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
            if (obj == null) {
                diag("BAD len=${payload.length} head=${payload.take(120)}")
                return emptyList()
            }
            // 实测：同一个 btw 接口会返回**两种**格式。上游落到火山/DeepSeek 这类模型时
            // 回的是标准 OpenAI chunk（`object: chat.completion.chunk` + `choices[].delta` +
            // `reasoning_content`），只认 `{"type":"text"}` 就会整条丢掉 → 客户端看到空回复。
            val frames = try {
                if (obj.has("choices")) {
                    onOpenAiChunk(obj)
                } else {
                when (obj.stringOrNull("type")) {
                    "text" -> onText(obj.stringOrNull("text").orEmpty())
                    "done" -> onDone(obj)
                    "error" -> {
                        val msg = obj.stringOrNull("message").orEmpty().ifBlank { "秒悟侧问失败" }
                        listOf(errorFrame(completionId, model, created, msg))
                    }
                        else -> {
                            diag("UNKNOWN head=${payload.take(120)}")
                            emptyList()
                        }
                    }
                }
            } catch (t: Throwable) {
                // LineTransformStream 会静默吞掉 transform 里的异常，排查时必须自己记一笔
                diag("EX ${t::class.java.simpleName}: ${t.message}")
                emptyList()
            }
            if (frames.isNotEmpty()) sentAnything = true
            return frames
        }

        /** OpenAI 兼容 chunk：正文在 `choices[0].delta.content`，思考在 `reasoning_content`。 */
        private fun onOpenAiChunk(obj: JsonObject): List<String> {
            val choice = obj.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull() ?: return emptyList()
            val out = ArrayList<String>(4)
            val delta = choice.objOrNull("delta")
            delta?.stringOrNull("reasoning_content")?.takeIf { it.isNotEmpty() }?.let { think ->
                out.add(
                    roleFrameIfNeeded() +
                        reasoningFrame(completionId, model, created, think),
                )
            }
            delta?.stringOrNull("content")?.takeIf { it.isNotEmpty() }?.let { out.addAll(onText(it)) }
            delta?.arrayOrNull("tool_calls")?.let { arr ->
                for (element in arr) {
                    val tc = element.asObjectOrNull() ?: continue
                    val index = tc.get("index")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    val slot = pendingCalls.getOrPut(index) { PendingCall() }
                    tc.stringOrNull("id")?.takeIf { it.isNotBlank() }?.let { slot.id = it }
                    val fn = tc.objOrNull("function") ?: continue
                    fn.stringOrNull("name")?.takeIf { it.isNotBlank() }?.let { slot.name = it }
                    fn.stringOrNull("arguments")?.let { slot.args.append(it) }
                }
            }
            choice.stringOrNull("finish_reason")?.takeIf { it.isNotBlank() }?.let { finishReason = it }
            return out
        }

        /** 流结束时统一收尾：带工具就分流，普通回答就补 finish。 */
        private fun finalizeOnce(): List<String> {
            if (finalized) return emptyList()
            finalized = true
            val source = buffer.toString()
            val reason = finishReason ?: "stop"
            // 原生 tool_calls（模型自己走的 OpenAI 通道）：直接转发，不用再解析文本
            val nativeCalls = pendingCalls.entries
                .sortedBy { it.key }
                .mapNotNull { (_, call) ->
                    if (call.name.isBlank()) null
                    else RoutedCall(call.name, call.args.toString().ifBlank { "{}" })
                }
            if (nativeCalls.isNotEmpty()) {
                val out = ArrayList<String>(4)
                if (!emitted && source.isNotBlank()) {
                    // 有说明文字就先发文字；带工具时正文里可能混着 JSON，先分流一次
                    val prose = if (hasTools || toolMode) {
                        routeMeooContent(source, toolNames).text
                    } else {
                        source
                    }
                    if (prose.isNotBlank()) {
                        out.add(roleFrameIfNeeded() + chunkFrame(completionId, model, created, prose))
                    }
                }
                out.addAll(toolCallFrames(nativeCalls))
                return out
            }
            if (hasTools || toolMode) {
                val routed = routeMeooContent(source, toolNames)
                if (routed.hasCalls) {
                    val out = ArrayList<String>(4)
                    if (routed.text.isNotBlank()) {
                        out.add(
                            roleFrameIfNeeded() +
                                chunkFrame(completionId, model, created, routed.text),
                        )
                    }
                    out.addAll(toolCallFrames(routed.calls))
                    return out
                }
                if (looksLikeTruncatedToolCall(source)) {
                    truncated = true
                    truncatedSource = source
                    diag("TRUNC len=${source.length} tail=${source.takeLast(160)}")
                    // 模型把整段 CSS/HTML 塞进 old_text，写到单次输出上限就断了：
                    // JSON 不完整 → 提取不出调用。这时把 9KB 半截 JSON 当正文显示
                    // 只会让人以为“工具又没调到”，所以直接给一条能照着做的错误。
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "工具调用被截断：模型想一次改太多内容（超过单次输出上限）。" +
                                "请让它只改一小段 —— old_text 取 5~20 行做锚点，改动大就分多次调用。",
                        ),
                    )
                }
                if (!emitted && source.isBlank()) {
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "秒悟返回了空回复（会话项目可能已失效或被限流）",
                        ),
                    )
                }
                if (!emitted) {
                    return listOf(
                        roleFrameIfNeeded() +
                            finishFrame(completionId, model, created, reason, source),
                    )
                }
                return listOf(finishFrame(completionId, model, created, reason, ""))
            }
            if (!emitted) {
                if (source.isBlank()) {
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "秒悟返回了空回复（会话项目可能已失效或被限流）",
                        ),
                    )
                }
                return listOf(
                    roleFrameIfNeeded() +
                        finishFrame(completionId, model, created, reason, source),
                )
            }
            return listOf(finishFrame(completionId, model, created, reason, ""))
        }

        fun finish(): List<String> {
            val out = ArrayList<String>(2)
            // 流断了但没收到 [DONE] / done：按已攒到的内容收尾，别把内容丢掉
            out.addAll(finalizeOnce())
            if (out.isEmpty() && !sentAnything) {
                // 一条事件都没产出：上游 200 但什么都没给（项目被删 / 被限流时就是这样）。
                // 早先这里只补 [DONE]，客户端只看到「上游没有返回任何内容」，连原因都没有。
                out.add(
                    errorFrame(
                        completionId,
                        model,
                        created,
                        "秒悟没有返回任何内容（会话项目可能已失效或被限流）",
                    ),
                )
            }
            out.add(SSE_DONE)
            diag("FINISH frames=$sentAnything buffer=${buffer.length} emitted=$emitted finish=$finishReason")
            return out
        }

        /**
         * 增量文本。
         *
         * 秒悟没有 function calling 协议，模型只能把调用意图写成正文里的 JSON，
         * 而正文是**逐块**来的。所以在开口的几十个字符里就要判断：是普通回答，
         * 还是 `{"tool_calls":…}`。判定成工具就停止外发、静默累积到 done 再整体转换，
         * 否则客户端会先看到半截 JSON 再看到工具调用，界面一片狼藉。
         */
        private fun onText(delta: String): List<String> {
            if (delta.isEmpty()) return emptyList()
            // 带工具：先整段攒着，等 done 时统一判定是「工具调用」还是「普通回答」。
            // 不能边流边发 —— 模型先说话后吐 JSON 时，发出去的那句就收不回来了。
            if (hasTools) {
                buffer.append(delta)
                return emptyList()
            }
            if (toolMode) {
                buffer.append(delta)
                return emptyList()
            }
            if (!decided) {
                buffer.append(delta)
                val head = buffer.trimStart()
                if (head.isEmpty()) return emptyList() // 还在前导空白，等下一块
                if (head.startsWith("{") || head.startsWith("```")) {
                    toolMode = true
                    decided = true
                    return emptyList()
                }
                decided = true
                val out = buffer.toString()
                buffer.clear()
                emitted = true
                return listOf(roleFrameIfNeeded() + chunkFrame(completionId, model, created, out))
            }
            // 已经流式发正文了，但这块里冒出了工具调用 JSON（模型喜欢「先说一句 + ```json」）。
            // 从这里开始转入缓冲：后面那段绝不能当正文吐出去。已经发出去的解释文字收不回来，
            // 但至少 20KB 的 JSON 不会灌进气泡。
            if (!toolMode && (delta.contains("{\"tool_calls\"") || delta.contains("{\"toolCalls\""))) {
                toolMode = true
                buffer.append(delta)
                return emptyList()
            }
            if (!toolMode && (delta.trimStart().startsWith("```json") || delta.contains("```json\n{\"tool_calls\""))) {
                toolMode = true
                buffer.append(delta)
                return emptyList()
            }
            emitted = true
            return listOf(chunkFrame(completionId, model, created, delta))
        }

        private fun onDone(obj: JsonObject): List<String> {
            finalized = true
            val answer = obj.stringOrNull("answer").orEmpty()
            // 带工具：整段攒完再判定。找到 tool_calls 就转成标准帧；
            // JSON 之前那段人话当正文一起发，别让用户觉得模型只说了半句。
            if (hasTools) {
                val source = answer.ifBlank { buffer.toString() }
                // 分流：正文归正文、调用归调用。模型只管输出，格式由这里认。
                val routed = routeMeooContent(source, toolNames)
                if (routed.hasCalls) {
                    val out = ArrayList<String>(4)
                    if (routed.text.isNotBlank()) {
                        out.add(
                            roleFrameIfNeeded() +
                                chunkFrame(completionId, model, created, routed.text),
                        )
                    }
                    out.addAll(toolCallFrames(routed.calls))
                    return out
                }
                // 半截工具调用（单次输出上限截断）不能当正文糊给用户。
                if (looksLikeTruncatedToolCall(source)) {
                    truncated = true
                    truncatedSource = source
                    diag("TRUNC len=${source.length} tail=${source.takeLast(160)}")
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "工具调用被截断：模型想一次改太多内容（超过单次输出上限）。" +
                                "请让它只改一小段 —— old_text 取 5~20 行做锚点，改动大就分多次调用。",
                        ),
                    )
                }
                if (source.isBlank()) {
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "秒悟返回了空回复（会话项目可能已失效或被限流）",
                        ),
                    )
                }
                return listOf(
                    roleFrameIfNeeded() +
                        finishFrame(completionId, model, created, "stop", source),
                )
            }
            if (toolMode) {
                val source = answer.ifBlank { buffer.toString() }
                val routed = routeMeooContent(source, toolNames)
                if (routed.hasCalls) {
                    val out = ArrayList<String>(2)
                    if (routed.text.isNotBlank()) {
                        out.add(
                            roleFrameIfNeeded() +
                                chunkFrame(completionId, model, created, routed.text),
                        )
                    }
                    out.addAll(toolCallFrames(routed.calls))
                    return out
                }
                if (looksLikeTruncatedToolCall(source)) {
                    truncated = true
                    truncatedSource = source
                    diag("TRUNC len=${source.length} tail=${source.takeLast(160)}")
                    return listOf(
                        errorFrame(
                            completionId,
                            model,
                            created,
                            "工具调用被截断：模型想一次改太多内容（超过单次输出上限）。" +
                                "请让它只改一小段 —— old_text 取 5~20 行做锚点，改动大就分多次调用。",
                        ),
                    )
                }
                // 提取失败：别把内容吞掉，按普通文本发出去
                return listOf(
                    roleFrameIfNeeded() +
                        finishFrame(completionId, model, created, "stop", source),
                )
            }
            // 从没吐过正文（短回答可能整段都在 done 里）：这时候才用 answer
            if (!emitted) {
                return listOf(roleFrameIfNeeded() + finishFrame(completionId, model, created, "stop", answer))
            }
            // 已经流式发过正文：done 只负责收尾。
            // 早先这里无条件再发一次 answer，客户端会把同一段话显示两遍。
            return listOf(finishFrame(completionId, model, created, "stop", ""))
        }

        /** 一片 streamed tool_call 的累积状态。 */
        private class PendingCall {
            var id: String = ""
            var name: String = ""
            val args = StringBuilder()
        }

        fun toolCallFrames(calls: List<RoutedCall>): List<String> {
            val out = ArrayList<String>(3)
            roleFrameIfNeeded().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            val arr = JsonArray()
            calls.forEachIndexed { i, call ->
                arr.add(
                    JsonObject().apply {
                        addProperty("index", i)
                        addProperty("id", "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24))
                        addProperty("type", "function")
                        add("function", JsonObject().apply {
                            addProperty("name", call.name)
                            addProperty("arguments", call.arguments)
                        })
                    },
                )
            }
            out.add(
                frame(
                    completionId,
                    model,
                    created,
                    JsonObject().apply { add("tool_calls", arr) },
                    null,
                ),
            )
            out.add(frame(completionId, model, created, JsonObject(), "tool_calls"))
            return out
        }

        private fun roleFrameIfNeeded(): String {
            if (sentRole) return ""
            sentRole = true
            val delta = JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", "")
            }
            return frame(completionId, model, created, delta, null)
        }
    }

    companion object {
        const val ID = "meoo"
        const val BASE = "https://meoo.com"
        private const val HOST = "meoo.com"

        /** 侧问（默认）：不扣积分、秒回。 */
        const val LINE_BTW = "btw"

        /** 完整 Agent 任务：能改项目、调工具，扣积分。 */
        const val LINE_START = "start"

        /** 默认模型：Auto（上游按项目自动路由）。 */
        const val MODEL_DEFAULT = "auto"

        private const val PATH_ME = "/api/v1/user/me"
        private const val PATH_MODELS = "/api/v1/agent/models"

        private const val PATH_BTW = "/api/agent/btw"
        private const val PATH_QUERY = "/api/agent/query"
        private const val PATH_START = "/api/agent/start"
        private const val PATH_PROJECT = "/api/v1/project"
        private const val PATH_ENTITLEMENT = "/api/mc/entitlement/get"
        private const val PATH_CHECKIN = "/api/mc/entitlement/init"

        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 180_000
        private const val AGENT_TIMEOUT_MS = 600_000
        private const val MODEL_TTL_MS = 10 * 60 * 1000L

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; PJE110) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"

        /** 队列结束哨兵。 */
        val POISON = "\u0000__MEOO_POISON__"

        fun chunkFrame(id: String, model: String, created: Long, content: String): String {
            val delta = JsonObject().apply { addProperty("content", content) }
            return frame(id, model, created, delta, null)
        }

        fun finishFrame(id: String, model: String, created: Long, reason: String, tail: String = ""): String {
            val delta = if (tail.isEmpty()) JsonObject() else JsonObject().apply { addProperty("content", tail) }
            return frame(id, model, created, delta, reason)
        }

        /** 思考内容：OpenAI 网关普遍认 `reasoning_content`，客户端会单独渲染。 */
        fun reasoningFrame(id: String, model: String, created: Long, text: String): String {
            val delta = JsonObject().apply { addProperty("reasoning_content", text) }
            return frame(id, model, created, delta, null)
        }

        fun errorFrame(id: String, model: String, created: Long, message: String): String {
            val obj = JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("error", JsonObject().apply {
                    addProperty("message", message)
                    addProperty("type", "upstream_error")
                })
                add("choices", JsonArray())
            }
            return "data: $obj\n\n"
        }

        private fun frame(id: String, model: String, created: Long, delta: JsonObject, finishReason: String?): String {
            val choice = JsonObject().apply {
                addProperty("index", 0)
                add("delta", delta)
                if (finishReason == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                else addProperty("finish_reason", finishReason)
            }
            val obj = JsonObject().apply {
                addProperty("id", id)
                addProperty("object", "chat.completion.chunk")
                addProperty("created", created)
                addProperty("model", model)
                add("choices", JsonArray().apply { add(choice) })
            }
            return "data: $obj\n\n"
        }
    }
}

/**
 * 把客户端传来的模型名落到秒悟上游的真实模型 value。
 *
 * ## 为什么不能只取最后一段
 *
 * 上游有一批模型自带子厂商前缀：`moonshot/kimi-k3`、`bigmodel/glm-5.3`、
 * `MiniMax/MiniMax-M3.1-Flash`。早先这里用 `substringAfterLast('/')` 只留
 * `kimi-k3` 去比，永远匹配不到缓存里的 `moonshot/kimi-k3`，于是静默回落到
 * `auto` —— 用户选了 Kimi，答话的却是秒悟自己挑的模型，且没有任何报错。
 *
 * 现在的顺序：剥掉网关标签 → 全等 → 短名对带前缀 → 前缀对短名 → 兜底 auto。
 *
 * 抽成顶层 internal 是为了可单测（provider 本体打网络）。
 */
internal fun resolveMeooModel(requested: String, models: List<ProviderModel>): String {
    val fallback = MeooProvider.MODEL_DEFAULT
    val full = requested.trim().substringAfter('/').trim()
    if (full.isEmpty()) return fallback
    if (full == fallback) return fallback
    models.firstOrNull { it.id == full }?.let { return it.id }
    models.firstOrNull { it.id.substringAfterLast('/') == full }?.let { return it.id }
    val tail = full.substringAfterLast('/')
    return models.firstOrNull { it.id.substringAfterLast('/') == tail }?.id ?: fallback
}

/**
 * 把「正文里的 tool_calls JSON」提成标准 OpenAI `tool_calls` 字段。
 *
 * 秒悟没有 function calling 协议，模型只能按约定把调用意图写成文本：
 * `{"tool_calls":[{"name":"x","arguments":{...}}]}`（常带 ```json 围栏、前后废话、
 * 甚至重复输出两遍）。不转换的话，客户端只会把这段 JSON 当正文显示出来，工具永远不执行。
 *
 * 返回 null 表示「正文里没有可用的调用」，调用方按普通文本处理。
 */
internal fun promoteMeooToolCalls(aggregated: String): String? {
    val root = runCatching { JsonParser.parseString(aggregated).asJsonObject }.getOrNull() ?: return null
    val choices = root.arrayOrNull("choices") ?: return null
    val choice = choices.firstOrNull()?.asObjectOrNull() ?: return null
    val message = choice.objOrNull("message") ?: return null
    val content = message.stringOrNull("content") ?: return null
    val extraction = extractMeooToolRequest(content) ?: return null
    val newMessage = JsonObject().apply {
        addProperty("role", "assistant")
        // JSON 前面那句人话留着当正文，别让用户只看到工具卡片、没有解释
        if (extraction.preamble.isNotBlank()) addProperty("content", extraction.preamble)
        else add("content", com.google.gson.JsonNull.INSTANCE)
        add("tool_calls", extraction.calls)
    }
    root.add(
        "choices",
        JsonArray().apply {
            add(
                JsonObject().apply {
                    addProperty("index", 0)
                    add("message", newMessage)
                    addProperty("finish_reason", "tool_calls")
                },
            )
        },
    )
    return root.toString()
}

/** 聚合结果里既没有正文、也没有工具调用 → 视为空响应。 */
private fun isEmptyCompletion(aggregated: String): Boolean {
    if (aggregated.isBlank()) return true
    val root = runCatching { JsonParser.parseString(aggregated).asJsonObject }.getOrNull() ?: return false
    val choice = root.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull() ?: return false
    val message = choice.objOrNull("message") ?: return false
    val content = message.stringOrNull("content").orEmpty()
    if (content.isNotBlank()) return false
    val toolCalls = message.arrayOrNull("tool_calls")
    return toolCalls == null || toolCalls.size() == 0
}

/**
 * 把 OpenAI 的 messages 拼成秒悟能接受的一段文本。
 *
 * 秒悟两条链路（btw / start）都只吃一个字符串，没有角色结构。这里保留 role 标注，
 * 让上游至少知道哪句是系统要求、哪句是上一轮回答。
 *
 * 抽成顶层 internal 是为了可单测（provider 本体打网络，测试不该依赖它）。
 */
/**
 * 单份工具结果在【参考资料】里的字数上限。
 *
 * 为什么要有：工具返回是**整份文件**时（几十 KB），既撑爆上下文，又会诱导模型直接抄。
 * 但压得太狠同样出问题：23KB 的 HTML 只给前 12KB，模型看不到后半段，
 * 于是反复「再读一次文件」——每次都拿到同样的半份，永远动不了手。
 * 30k 能装下常见页面/脚本（实测 23KB 全量喂进去后，模型第一轮就改成了小步编辑）。
 */
internal const val MEOO_REF_CHARS = 30_000

/** 参考资料区总预算，避免十几轮工具结果叠起来把 prompt 顶到 200k+ token。 */
internal const val MEOO_REF_TOTAL_CHARS = 64_000

/**
 * 历史 assistant 回答超过这个长度、又像「把整份文件塞进参数的调用」时，
 * 判定为被输出上限截断的废稿，不再原样带进 prompt。
 */
internal const val MEOO_STALE_ASSISTANT_CHARS = 2_500

internal fun meooPromptOf(openAiBody: String): String {
    val root = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return ""
    val rawMessages = root.arrayOrNull("messages") ?: return ""

    // 死循环（同一文件读 >=3 次）时，**整段历史重写**：只留任务描述 + 最后一份完整工具结果。
    // 折叠重复消息还不够——模型仍会从残留的「我来读取…」里学到「下一步该读」，
    // 而且被封禁白名单的 read 调用会变成正文泄漏。直接砍掉历史才是根治。
    val messages = if (looksLikeReadLoop(root.toString())) {
        val lastTool = rawMessages.lastOrNull { element ->
            element.asObjectOrNull()?.stringOrNull("role") == "tool"
        }
        val users = rawMessages.filter { element ->
            val msg = element.asObjectOrNull() ?: false.let { return@filter false }
            msg.stringOrNull("role") == "user"
        }
        com.google.gson.JsonArray().apply {
            // 最后一条有实质内容的 user 消息（跳过「继续」「重试」这类催促）
            val task = users.asReversed().firstOrNull { element ->
                val c = element.asObjectOrNull()?.stringOrNull("content").orEmpty()
                c.length > 12 && c !in listOf("继续", "重试", "？重来", "不行，重试", "重试，你都没写入")
            } ?: users.lastOrNull()
            task?.let { add(it) }
            lastTool?.let { add(it) }
        }
    } else rawMessages

    // ---- 第一遍：收集工具结果，同一路径只保留最后一次读取 ----
    // 死循环的根因在这里：用户连续「重试」时，历史里会堆十几条「读同一个文件」的 23KB 结果。
    // 顺序吃预算的话，前两条就把 64k 挤满，**最新那条反而被标成「已省略」** ——
    // 模型永远看不到最新内容，只能再读一次，然后再被挤掉，永远出不来。
    // 所以先按 path 去重（只留最后一次），再**从新往旧**分配预算。
    class ToolRef(val index: Int, val path: String, var body: String, var truncated: Boolean)

    val refsFound = ArrayList<ToolRef>()
    val lastIndexByPath = HashMap<String, Int>()
    messages.forEachIndexed { idx, element ->
        val msg = element.asObjectOrNull() ?: return@forEachIndexed
        if (msg.stringOrNull("role") != "tool") return@forEachIndexed
        val content = meooContentText(msg)
        if (content.isBlank()) return@forEachIndexed
        val path = runCatching {
            JsonParser.parseString(content).asJsonObject.stringOrNull("path").orEmpty()
        }.getOrDefault("")
        refsFound += ToolRef(idx, path, content, false)
        if (path.isNotEmpty()) lastIndexByPath[path] = idx
    }
    val keptRefs = refsFound.filter { it.path.isEmpty() || lastIndexByPath[it.path] == it.index }
    var refBudget = MEOO_REF_TOTAL_CHARS
    for (ref in keptRefs.asReversed()) {
        var body = ref.body
        if (body.length > MEOO_REF_CHARS) {
            body = body.take(MEOO_REF_CHARS) +
                "\n…（已截断，原文 ${ref.body.length} 字；要看完请用 workspace_shell 分段取，" +
                "如 sed -n '1,200p' <文件>）"
            ref.truncated = true
        }
        if (body.length > refBudget) {
            body = body.take(refBudget.coerceAtLeast(0)) + "\n…（超出本次上下文预算，已省略）"
            ref.truncated = true
        }
        refBudget = (refBudget - body.length).coerceAtLeast(0)
        ref.body = body
    }
    val refNoOf = HashMap<Int, Int>()
    keptRefs.forEachIndexed { i, ref -> refNoOf[ref.index] = i + 1 }

    val parts = mutableListOf<String>()
    val seenAssistantTexts = HashSet<String>()
    var lastRole = ""
    messages.forEachIndexed { idx, element ->
        val msg = element.asObjectOrNull() ?: return@forEachIndexed
        val role = msg.stringOrNull("role").orEmpty()
        val content = meooContentText(msg)
        if (content.isBlank()) return@forEachIndexed
        lastRole = role
        when (role) {
            "system" -> parts += "【系统指令】\n$content"
            "assistant" ->
                // 历史里那些「想整份重写、写到一半就被输出上限截断」的回答会教坏模型：
                // 它看到 8~9KB 的半截 JSON，下一轮就照着再写一遍，永远写不完。
                // 实测一条 39 消息的真实失败请求里有 4 条这种；丢掉后 prompt 从
                // 124k 降到 62k，模型立刻改成「先读文件」的小步调用（见 docs/04）。
                if (looksLikeStaleToolDump(content)) {
                    parts += "【你上一轮的回答：想一次改太多，被输出上限截断，已作废】" +
                        "不要沿用那个写法，改动大就分多次、每次只改一小段。"
                } else if (content.trim() in seenAssistantTexts) {
                    // 死循环根因：历史里重复的「我来读取文件的最新内容…」被原样带进 prompt，
                    // 模型看到自己"上一轮"说了 12 次要读文件，就继续读。折叠成一句。
                    parts += "（你之前多次说过同样的话并读了同一个文件，已省略重复过程。）"
                } else {
                    seenAssistantTexts += content.trim()
                    // 正常的长回答也要压：49 条历史里随便几条 9KB 的旧回答，
                    // 就能把 prompt 顶到 290KB+（模型进不稳定区）。保头去尾即可。
                    val trimmed = if (content.length > MEOO_STALE_ASSISTANT_CHARS) {
                        content.take(1_200) + "\n…（中段省略）\n" + content.takeLast(400)
                    } else {
                        content
                    }
                    parts += "【你上一轮的回答】\n$trimmed"
                }
            // 工具返回**不能**留在对话流里：模型看到对话中间夹着一大段内容，会顺手续写它
            // （实测：它把工具返回连同我们的标签一起贴进正文）。所以挪到上面的【参考资料】区，
            // 对话流里只留一句“结果在 #N”，模型就没有可复述的模板了。
            "tool" -> {
                val no = refNoOf[idx]
                parts += if (no == null) {
                    "（这个文件之前读过，旧结果已省略，只看上方最新的那一份。）"
                } else {
                    "（工具已返回，结果收在上方【资料 #$no】。那是系统注入的数据，不是你写的内容，不要复述。）"
                }
            }
            else -> parts += content
        }
    }
    if (parts.isEmpty()) return ""
    // 工具清单按上下文收窄：模型对提示词里的「不要读/不要整份重写」经常不买账，
    // 但对**清单里没有的工具**很老实。实测（真实 39 条历史 + 5 次重复读）：
    // 保留 read/write 时它继续读、或整份重写被 4KB 截断；摘掉这两个，稳定输出
    //「workspace_edit_file + 5~10 行 old_text」。
    val latestPath = keptRefs.lastOrNull()?.path.orEmpty()
    val samePathReads = if (latestPath.isEmpty()) 0 else refsFound.count { it.path == latestPath }
    val dropReadTools = samePathReads >= 2
    val dropWriteTools = (keptRefs.lastOrNull()?.body?.length ?: 0) >= MEOO_FILE_HEAVY_CHARS

    val head = buildString {
        append(MEOO_API_PREAMBLE)
        root.arrayOrNull("tools")?.takeIf { it.size() > 0 }
            ?.let { append(renderMeooTools(it, dropReadTools, dropWriteTools)) }
        if (keptRefs.isNotEmpty()) {
            append("\n【参考资料｜系统注入的工具返回，不是你写的内容：禁止复述、禁止原样粘贴】\n")
            keptRefs.forEachIndexed { i, ref -> append("【资料 #${i + 1}】\n${ref.body}\n") }
        }
    }
    val body = if (parts.size == 1) {
        parts.first()
    } else {
        // 最后一条是工具结果时，不能让模型「针对最后一条用户消息作答」——那等于催它交答卷。
        // 内容完整时还要明说「别再读同一个文件」：否则它会觉得"我还没看到最新版"，反复读。
        val lastRef = refNoOf[messages.size() - 1]?.let { keptRefs.getOrNull(it - 1) }
        val tail = if (lastRole == "tool") {
            if (lastRef != null && !lastRef.truncated) {
                "上一条是系统注入的工具返回（见上方【资料 #${refNoOf[messages.size() - 1]}】），" +
                    "内容完整、就是你刚读的文件。不要再读取同一个文件；" +
                    "现在就调用 workspace_edit_file（只改 5~20 行）或 workspace_write_file 开始改动。"
            } else {
                "上一条是系统注入的工具返回（见上方【参考资料】），不是你写的内容。" +
                    "请据此继续完成任务：不要再重复读取同一个文件，直接调用工具开始改动。"
            }
        } else {
            "请针对最后一条用户消息直接作答。"
        }
        val narrowed = buildString {
            if (dropReadTools || dropWriteTools) {
                if (dropReadTools) append("文件内容已完整附在上方【资料】，不要重复读取。")
                if (dropWriteTools) append("不要再整份重写（一次输出装不下整份文件，必被截断）。")
                append("本轮只能用 workspace_edit_file 改一小段，或 workspace_shell 做局部操作。")
            }
        }
        parts.joinToString("\n\n") + "\n\n" + tail + narrowed
    }
    return head + "\n" + body
}

/**
 * 秒悟的模型默认以为自己在**网页聊天**里（它就是秒悟网页端的同一个模型）。
 *
 * 经网关反代调用时，它会答「我已为你打开页面」「在右侧预览里」这类根本做不到的动作，
 * 或者一直在跟用户确认界面上看得见的东西。所以每次请求都先明确告知运行环境。
 */
internal const val MEOO_API_PREAMBLE =
    "【运行环境】你是通过 API 网关被程序调用的模型，不在秒悟网页/客户端里，也没有浏览器：" +
        "看不到用户的屏幕、无法点击或操作任何页面，也不能操作「项目 / 画布 / 预览」。\n" +
        "禁止回答「我已为你打开…」「在右侧预览…」这类网页端动作，直接给出文字结果。\n" +
        "【必须真的调用工具】文件内容的任何改动都只能靠工具产生：" +
        "在没有真正调用写入类工具（write / edit / patch 等）之前，" +
        "严禁声称「已修改」「已保存」「已写入」「已完成」「已替换」；" +
        "只读取了文件、或只在文字里描述方案，都必须继续调用工具。\n" +
        "【工具返回】工具返回由系统注入，不是你写的内容：禁止复述它的内容，" +
        "禁止输出「工具结果」「工具返回」「tool_result」这类标签，" +
        "也不要把文件内容贴进正文。要继续动手就直接调用工具。\n"

/** 工具结果大到这个程度，就认定「整份文件已在手里」，本轮别再给它 write 整份的机会。 */
internal const val MEOO_FILE_HEAVY_CHARS = 6_000

/** 上游单次响应最多读这么多字符，防异常流把内存撑爆（正常几十 KB）。 */
internal const val MEOO_MAX_UPSTREAM_CHARS = 4_000_000L


/** 截断自救最多续写几次（每次只发尾部几百字，10 秒左右）。 */
internal const val MEOO_CONTINUE_ROUNDS = 5

/** 续写拼起来的内容上限，防整份文件被无限续写。 */
internal const val MEOO_CONTINUE_MAX_CHARS = 80_000

/**
 * 截断后自动重试时追加的纠正指令。
 *
 * 只在网关内部用一次：客户端还没收到任何字节，重试对它是透明的。
 * 实测同一份历史里模型有 ~50% 概率直接整份重写（必截断），
 * 带上这句之后稳定落到「edit_file + 5~20 行」。
 */
internal const val MEOO_TRUNCATION_RETRY_HINT =
    "\n\n【上一次尝试失败】你上一次的输出被单次上限截断了（写到 4KB 左右就断，整段作废）。" +
        "这一次**不要重写整份文件**：只调用一次 workspace_edit_file，" +
        "old_text 取 5~20 行做锚点，new_text 只写改动到的那几行；" +
        "要改的地方多，这一轮只改一处，剩下的下一轮再改。"

/** 名字像「读取」的工具；上下文里已有完整内容时从清单里摘掉。 */
internal fun isMeooReadTool(name: String): Boolean {
    val n = name.lowercase()
    return n.contains("read") || n.contains("cat") || n.contains("view")
}

/** 名字像「整份写」的工具；手里有整份文件时从清单里摘掉，逼它用 edit。 */
internal fun isMeooWriteTool(name: String): Boolean {
    val n = name.lowercase()
    if (n.contains("edit") || n.contains("patch") || n.contains("replace")) return false
    return n.contains("write") || n.contains("create") || n.contains("put_file")
}

/**
 * 工具清单最多完整渲染多少个。RikkaHub 这类客户端会把**全部**工具（实测 455 个、
 * 350KB+ 的 JSON 定义）一股脑发过来，全部渲染成文本会把 prompt 顶到 290KB+，
 * 模型直接进不稳定区（要么截断要么复读）。只完整给文件/编辑类核心工具，
 * 其余折叠成一行名字列举即可 —— 模型要的是「知道有这工具」，不是读 schema。
 */
internal const val MEOO_TOOL_LIST_MAX = 40

/** 名字里带这些词的算「动手改文件」的核心工具，完整渲染优先。 */
internal fun isMeooCoreTool(name: String): Boolean {
    val n = name.lowercase()
    return listOf("file", "edit", "write", "read", "patch", "shell", "exec", "command", "search")
        .any { it in n }
}

/** 把 OpenAI 的 tools 渲染成文本清单（秒悟没有 function calling 协议，只能靠约定输出）。 */
private fun renderMeooTools(
    tools: JsonArray,
    dropReadTools: Boolean = false,
    dropWriteTools: Boolean = false,
): String = buildString {
    append("\n【可用工具】要动手就直接调用（function calling）；只能输出文本时写成 ")
    append("下面这种 JSON 也一样，网关两个都认。正文照常写，前后都可以有说明——")
    append("网关会自动把调用和文字分开，不需要你操心格式。文本写法：")
    append("""{"tool_calls":[{"name":"<工具名>","arguments":{...}}]}""").append("\n")
    append("改动文件必须真的调用写入类工具，不能只在正文里描述、也不能声称已完成。\n")
    append("一次调用只改一个文件的一小段：old_text 取 5~20 行做锚点，不要整段贴；")
    append("改动很大就拆成多次调用。参数太长会被输出上限截断，截断后这次调用作废。\n")
    if (dropReadTools || dropWriteTools) {
        append("（本轮清单已精简：")
        if (dropReadTools) append("文件内容已完整附在【资料】里，不需要再读；")
        if (dropWriteTools) append("整份重写装不进一次输出，只剩 edit/局部操作；")
        append("直接改。）\n")
    }
    var skipped = 0
    val lines = ArrayList<Pair<String, String>>(tools.size())
    for (element in tools) {
        val fn = element.asObjectOrNull()?.objOrNull("function") ?: continue
        val name = fn.stringOrNull("name").orEmpty()
        if (name.isBlank()) continue
        if (dropReadTools && isMeooReadTool(name)) { skipped++; continue }
        if (dropWriteTools && isMeooWriteTool(name)) { skipped++; continue }
        val sb = StringBuilder("- ").append(name)
        fn.stringOrNull("description")?.takeIf { it.isNotBlank() }?.let { sb.append("：").append(it) }
        fn.objOrNull("parameters")?.objOrNull("properties")?.takeIf { it.size() > 0 }?.let { props ->
            sb.append("（参数：").append(props.keySet().joinToString(", ")).append("）")
        }
        lines += name to sb.toString()
    }
    val core = lines.filter { isMeooCoreTool(it.first) }
    val others = lines.filter { !isMeooCoreTool(it.first) }
    core.take(MEOO_TOOL_LIST_MAX).forEach { append(it.second).append("\n") }
    var shownOthers = 0
    if (core.size < MEOO_TOOL_LIST_MAX) {
        shownOthers = minOf(others.size, MEOO_TOOL_LIST_MAX - core.size)
        others.take(shownOthers).forEach { append(it.second).append("\n") }
    }
    val foldedNames = (core.drop(MEOO_TOOL_LIST_MAX) + others.drop(shownOthers)).map { it.first }
    if (foldedNames.isNotEmpty()) {
        append("（另有 ${foldedNames.size} 个工具本轮不展开：")
        append(foldedNames.joinToString("、").take(300))
        append("；需要时直接调用。）\n")
    }
    if (skipped > 0) append("（另有 $skipped 个工具本轮不适用，已隐藏。）\n")
}

/** content 可能是字符串，也可能是 `[{type:text,text:...}]` 数组。 */
private fun meooContentText(msg: JsonObject): String {
    msg.stringOrNull("content")?.takeIf { it.isNotBlank() }?.let { return it }
    val arr = msg.arrayOrNull("content")
    if (arr != null) {
        val text = arr.mapNotNull { element ->
            val part = element.asObjectOrNull() ?: return@mapNotNull null
            part.stringOrNull("text") ?: part.stringOrNull("content")
        }.joinToString("")
        if (text.isNotBlank()) return text
    }
    // assistant 只带 tool_calls、content 为 null 时，把这次调用叙述出来。
    //
    // 不这么做的话这一轮会被整条丢掉，模型下一轮只看得到「工具结果：<文件内容>」，
    // 完全没有「我刚刚调过 workspace_read_file」这个记忆 —— 于是把还没做的事当成已经做完。
    // （实测症状：只读了文件，却回「已对 xxx 完成脱敏处理…文件已保存」。）
    val calls = msg.arrayOrNull("tool_calls") ?: return ""
    return calls.mapNotNull { element ->
        val fn = element.asObjectOrNull()?.objOrNull("function") ?: return@mapNotNull null
        val name = fn.stringOrNull("name").orEmpty()
        if (name.isBlank()) return@mapNotNull null
        "（调用工具 $name ${fn.stringOrNull("arguments").orEmpty()}）"
    }.joinToString("")
}

/** `{"success":false,"error":{"code":..,"message":..}}` → message；不是错误体返回 null。 */
internal fun meooJsonError(body: String): String? {
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
    val ok = obj.get("success")?.takeIf { it.isJsonPrimitive }?.asBoolean
    val message = obj.objOrNull("error")?.stringOrNull("message")
        ?: obj.stringOrNull("message")
        ?: obj.stringOrNull("msg")
    if (ok != false && message == null) return null
    return message?.takeIf { it.isNotBlank() } ?: "未知错误"
}

/** 这些文案都表示「这个 projectId 不存在了」，重建即可恢复。 */
internal fun looksLikeStaleProject(message: String): Boolean =
    listOf("应用不存在", "项目不存在", "会话不存在", "not found", "应用已删除").any {
        message.contains(it, ignoreCase = true)
    }

/**
 * 历史里的一条 assistant 回答，是不是「整份文件塞进参数、写到一半断了」的废稿。
 *
 * 这类回答会主动教坏模型：它看到上一轮自己写了个 9KB 的半截调用，下一轮照抄，
 * 于是永远断在同一处，用户只看到「又不行」。判定从宽：够长 + 带 `"tool_calls"`
 * 或代码围栏。丢掉后换一句「已作废，小步改」的占位。
 */
internal fun looksLikeStaleToolDump(text: String): Boolean {
    if (text.length < MEOO_STALE_ASSISTANT_CHARS) return false
    return text.contains("\"tool_calls\"") || text.contains("```")
}

/**
 * 正文里出现了 `{"tool_calls"`，但括号没配平 —— 说明调用被输出上限截断了。
 *
 * 实测样本：模型想把整段 `<style>` 塞进 `edit_file.old_text`，写到 9KB 断在
 * `…height:100vh;z-index` 中间，JSON 无法解析，最后变成气泡里一大坨代码块。
 * 这种情况重试同样会断，必须让模型把改动拆小。
 */
internal fun looksLikeTruncatedToolCall(text: String): Boolean {    if (!text.contains("\"tool_calls\"") && !text.contains("\"toolCalls\"")) return false
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> depth++
            '}', ']' -> depth--
        }
    }
    return inString || depth != 0
}

/**
 * 历史里出现「连续多次读同一文件」→ 判定为死循环，本轮封禁 read 工具。
 *
 * 光在提示词清单里隐藏 read 不够：模型会从历史 assistant 消息里抄出工具名，
 * 网关的白名单 `toolNames` 仍认它，于是继续读。必须从白名单层也封掉。
 */
internal fun looksLikeReadLoop(openAiBody: String): Boolean {
    val root = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return false
    val messages = root.arrayOrNull("messages") ?: return false
    val readCounts = HashMap<String, Int>()
    messages.forEach { element ->
        val msg = element.asObjectOrNull() ?: return@forEach
        if (msg.stringOrNull("role") != "tool") return@forEach
        val content = msg.stringOrNull("content").orEmpty()
        val path = runCatching {
            JsonParser.parseString(content).asJsonObject.stringOrNull("path").orEmpty()
        }.getOrDefault("")
        if (path.isNotBlank()) readCounts[path] = (readCounts[path] ?: 0) + 1
    }
    return readCounts.values.any { it >= 3 }
}
