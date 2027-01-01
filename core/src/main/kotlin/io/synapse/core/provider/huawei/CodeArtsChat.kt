package io.synapse.core.provider.huawei

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.intOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull

/**
 * 码道（CodeArts）对话的**协议整备与流解析**。
 *
 * 与上游官方客户端的偏差全部实测自协议文档与流量，分两类：
 * 1. **请求体整备**（[prepare]）：上游对字段形状挑剔（thinking / tool_stream / max_tokens /
 *    stop 等），不按它的口径写会被 400 拒掉或行为异常；
 * 2. **响应解析**（[parseSseEvents] / [foldCompletion] / [classifyHead]）：上游的 SSE 是
 *   自研帧格式（不是 OpenAI 的 `data:` 帧），且 200 流里可能嵌业务错误，
 *   必须逐帧拆出来才能正确透传或报错。
 *
 * 流式与折叠（非流式聚合）共用同一套解析，差异只在输出形态。
 */
object CodeArtsChat {

    /** 码道对话端点（国内站；国际站只换 host，路径相同）。 */
    const val CHAT_PATH = "/api/v2/chat/completions"

    /** 上游要求 `max_tokens` 上限；超出必须钳回这个值，否则 400。 */
    const val MAX_OUTPUT_TOKENS = 65536

    /** 会话并发上限错误码：命中说明该会话的并发闸门被占，需退避重试。 */
    const val SESSION_LIMIT_ERROR = "TM.00001041"

    /** thinking 启用的注入体（caller 没指定时默认开思维链）。 */
    private val THINKING_ENABLED = """{"type":"enabled"}"""

    /** thinking 关闭的注入体。 */
    private val THINKING_DISABLED = """{"type":"disabled"}"""

    /**
     * 请求体整备：把客户端传来的标准 OpenAI 请求体改写成码道能接受的形状。
     *
     * 原则：**不破坏客户端语义**，只补齐/修正上游必须的字段；改不动的（如工具名超长）
     * 用等价改写（短名 + 还原表）兜住。
     *
     * @return 整备后的请求体，以及工具名「短名 → 原名」还原表（空表 = 没改写过工具名）。
     */
    fun prepare(openAiBody: String, model: String, international: Boolean): Pair<String, Map<String, String>> {
        val src = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
            ?: return openAiBody to emptyMap()
        val body = src.deepCopy() as JsonObject

        // ① 强制流式：码道对话端点只支持流式返回。
        body.addProperty("stream", true)

        // ② max_tokens 钳上限。
        val maxTokens = body.longOrNull("max_tokens") ?: body.longOrNull("max_completion_tokens")
        if (maxTokens != null && maxTokens > MAX_OUTPUT_TOKENS) body.addProperty("max_tokens", MAX_OUTPUT_TOKENS)
        else if (maxTokens == null) body.addProperty("max_tokens", MAX_OUTPUT_TOKENS)

        // ③ thinking：caller 未显式指定时默认开；显式关闭（none/off/disabled）时写 disabled。
        //    reasoning_effort 按模型等级过滤（Kimi 系没有 none 档，传 none 会被拒）。
        val effort = body.stringOrNull("reasoning_effort").orEmpty().trim().lowercase()
        val thinkingSpecified = body.has("thinking") || body.has("reasoning_effort") && effort.isNotEmpty()
        if (!thinkingSpecified) {
            body.addProperty("thinking", "THINKING_PLACEHOLDER")
        } else if (effort in setOf("none", "off", "disabled")) {
            // 同样走占位替换：直接 addProperty 会把 JSON 对象存成转义字符串，上游 400。
            body.addProperty("thinking", "THINKING_DISABLED_PLACEHOLDER")
            body.remove("reasoning_effort")
        }

        // ④ GLM 系模型要求 tool_stream。
        if (isGlm(model)) body.addProperty("tool_stream", true)

        // ⑤ 工具名超长改写：模型侧工具名上限 64 字符，超长会 400。
        //    改写为「前 55 字符 + `_` + 8 位 sha256」，响应里按表还原。
        val restore = shortenToolNames(body)

        // ⑥ stop 序列：国内站要求删空（传空数组即不限制），国际站要转成数组形式。
        normalizeStop(body, international)

        val prepared = body.toString()
            .replace("\"THINKING_PLACEHOLDER\"", THINKING_ENABLED)
            .replace("\"THINKING_DISABLED_PLACEHOLDER\"", THINKING_DISABLED)
        return prepared to restore
    }

    /** 请求体是否已是「thinking 占位」形态（内部使用，测试用）。 */
    internal fun isGlm(model: String): Boolean {
        val m = model.lowercase()
        return m.contains("glm") || m.contains("pangu") || m.contains("盘古")
    }

    /** stop 序列规范化：国内站把空项全删，国际站统一成数组。 */
    fun normalizeStop(body: JsonObject, international: Boolean) {
        val stop = body.arrayOrNull("stop") ?: return
        if (!international) {
            // 国内站：空串/空白项一律删，空数组表示「不限制」。
            val kept = JsonArray()
            for (e in stop) {
                if (!e.isJsonPrimitive) continue
                val s = runCatching { e.asString }.getOrDefault("")
                if (s.isNotEmpty()) kept.add(s)
            }
            body.remove("stop")
            if (kept.isEmpty()) body.addProperty("stop", "") else body.add("stop", kept)
        } else {
            // 国际站：必须是数组；缺失就补空数组（等价不限制）。
            body.remove("stop")
            body.add("stop", stop)
        }
    }

    /**
     * 超长工具名改写：`原名(>64) → 前 55 字符 + "_" + 前 8 位 sha256`。
     *
     * @return 短名 → 原名的还原表；没有改写时为空表。
     */
    fun shortenToolNames(body: JsonObject): Map<String, String> {
        val restore = LinkedHashMap<String, String>()
        val tools = body.arrayOrNull("tools") ?: return restore
        var rewritten = false
        val newTools = JsonArray()
        for (element in tools) {
            val tool = element.asObjectOrNull() ?: continue
            val fn = tool.objOrNull("function") ?: continue
            val name = fn.stringOrNull("name").orEmpty()
            if (name.length <= 64) {
                newTools.add(tool)
                continue
            }
            rewritten = true
            val digest = HuaweiCrypto.sha256Hex(name).take(8)
            val short = name.take(55) + "_" + digest
            restore[short] = name
            fn.addProperty("name", short)
            newTools.add(tool)
        }
        if (rewritten) body.add("tools", newTools)
        return restore
    }

    /** 把响应体里被改写过的短工具名还原回原名。 */
    fun restoreToolNames(json: String, restore: Map<String, String>): String {
        if (restore.isEmpty()) return json
        return runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            if (rewriteToolCallNames(obj, restore)) obj.toString() else json
        }.getOrDefault(json)
    }

    private fun rewriteToolCallNames(obj: JsonObject, restore: Map<String, String>): Boolean {
        var changed = false
        val choices = obj.arrayOrNull("choices")
        if (choices != null) {
            for (choice in choices) {
                val c = choice.asObjectOrNull() ?: continue
                val message = c.objOrNull("message")
                if (message != null && rewriteMessageNames(message, restore)) changed = true
            }
        }
        // 流式帧里的 delta 与聚合里的 message 形状一致，统一走同一路径。
        val toolCalls = obj.arrayOrNull("tool_calls")
        if (toolCalls != null) {
            for (tc in toolCalls) {
                val t = tc.asObjectOrNull() ?: continue
                val fn = t.objOrNull("function") ?: continue
                val name = fn.stringOrNull("name").orEmpty()
                restore[name]?.let {
                    fn.addProperty("name", it)
                    changed = true
                }
            }
        }
        return changed
    }

    private fun rewriteMessageNames(message: JsonObject, restore: Map<String, String>): Boolean {
        var changed = false
        val calls = message.arrayOrNull("tool_calls")
        if (calls != null) {
            for (tc in calls) {
                val t = tc.asObjectOrNull() ?: continue
                val fn = t.objOrNull("function") ?: continue
                val name = fn.stringOrNull("name").orEmpty()
                restore[name]?.let {
                    fn.addProperty("name", it)
                    changed = true
                }
            }
        }
        return changed
    }

    // ------------------------------------------------------------------ 会话身份

    /**
     * 账号级会话种子：由凭证的 `session_id` 派生，同一账号在一次登录周期内保持稳定。
     * 上游用它做并发闸门（同一账号同时最多 3 个会话）。
     */
    fun accountSessionIds(credential: HuaweiCredential): List<String> {
        val base = credential.sessionId
        return listOf(
            base,
            base + "-1",
            base + "-2",
        )
    }

    /**
     * 一次对话的会话 id：用请求体的指纹派生，保证同一次请求重试时会话一致。
     * 上游把 `x-ot-session-id` 当作并发闸门的键，重试必须复用同一个值。
     */
    fun conversationSessionId(credential: HuaweiCredential, body: String): String {
        val fp = io.synapse.core.protocol.stableConversationId(body)
        return "${credential.sessionId}:$fp"
    }

    /** 每条消息的 turn id：同一条用户消息重试时不变，用于上游去重。 */
    fun messageTurnId(credential: HuaweiCredential, body: String, index: Int): String {
        return "msg_${credential.sessionId}_${index}_${io.synapse.core.protocol.stableConversationId(body).take(16)}"
    }

    // ------------------------------------------------------------------ 错误码

    /** 从错误响应里取业务错误码（形如 `TM.00001041` / `InferHub.ModelArts.81011`）。 */
    fun errorCodeOf(body: String): String {
        return runCatching {
            JsonParser.parseString(body).asJsonObject.firstString("code", "error_code", "errCode", "err_code")
        }.getOrDefault("")
    }

    /** 从错误响应里取给人看的错误消息。 */
    fun errorMessageOf(body: String): String {
        return runCatching {
            JsonParser.parseString(body).asJsonObject.firstString(
                "message", "error_msg", "error_message", "errorMessage", "err_message", "detail", "msg",
            )
        }.getOrDefault("")
    }

    /** 凭证过期/失效类错误（401 / APIG.0(301|307|602) / token expired）。 */
    fun isStaleCredential(status: Int, body: String): Boolean {
        if (status == 401) return true
        val text = body.lowercase()
        return text.contains("apig.0301") || text.contains("apig.0307") || text.contains("apig.0602") ||
            text.contains("token expired") || text.contains("token已过期") || text.contains("凭证已过期")
    }

    /** 登录真的没了（必须重新登录）：只认明确的登录失效码，其余 403 保持登录。 */
    fun isSignInGone(status: Int, body: String): Boolean {
        if (status == 401) return true
        val code = errorCodeOf(body)
        return code.equals("APIG.0613", ignoreCase = true) ||
            code.equals("DEV.00000001", ignoreCase = true) ||
            code.equals("DEV.00000002", ignoreCase = true) ||
            code.equals("DEV.00000003", ignoreCase = true)
    }

    /** 网关层拒绝（WAF 或网关过载）：保登录，按 503 处理。 */
    fun isGatewayRefused(status: Int, body: String): Boolean {
        val code = errorCodeOf(body)
        if (code.equals("TM.00000001", ignoreCase = true)) return true
        val lower = body.lowercase()
        return lower.contains("网络繁忙") || lower.contains("网关繁忙")
    }

    /** 内容审核拒绝：不换号、不重发，按 400 处理。 */
    fun isContentRefused(body: String): Boolean {
        val code = errorCodeOf(body)
        return code.equals("InferHub.ModelArts.81011", ignoreCase = true) ||
            code.equals("InferHub.ModelArts.81012", ignoreCase = true)
    }

    /** 不是多模态模型（传了图片但模型不支持）：按客户端错误处理，不连累账号。 */
    fun isNotMultimodal(body: String): Boolean {
        val lower = body.lowercase()
        return lower.contains("not support multimodal") || lower.contains("不支持多模态") ||
            lower.contains("image input") || lower.contains("图片输入")
    }

    /**
     * 会话并发上限（`TM.00001041`）：同一个 `x-ot-session-id` 的并发闸门被占。
     * 可能出现在 400 响应体里，也可能作为 200 流的第一帧——两种都算，调用方退避重试。
     */
    fun isSessionLimit(status: Int, body: String): Boolean = errorCodeOf(body) == SESSION_LIMIT_ERROR

    /** 限流类错误码（429 业务码或明确的限流文案）。 */
    fun isRateLimitCode(code: String): Boolean {
        return code.startsWith("429") || code == "4291" ||
            code.startsWith("8111") || code.contains(".429.")
    }

    /**
     * 200 流内嵌的**业务错误状态**：上游把错误塞进正常流里返回，HTTP 层是 200。
     * 返回应被映射成 HTTP 状态码的数值（429 / 400 / 502），0 表示没有业务错误。
     */
    fun embeddedErrorStatus(chunk: JsonObject): Int {
        val raw = chunk.stringOrNull("embeddedErrorStatus").orEmpty().trim()
        if (raw.isEmpty()) return 0
        // 常见形态：`4291` / `8111x` / `.429.` / `.40x.` / `InferHub.400x`
        // 原始值里带点号，判断时要保留点号再匹配，避免 `.40x` 去掉点后无法命中。
        if (isRateLimitCode(raw)) return 429
        val lower = raw.lowercase()
        if (lower.contains(".40") || lower.startsWith("inferhub.400")) return 400
        return 502
    }

    // ------------------------------------------------------------------ SSE 解析

    /**
     * 码道的自研 SSE 帧：以 `event:` 行开帧，`data:` 行是载荷。
     *
     * 拆成三元组（event 名、data 载荷、是否开帧）。流式透传时按 OpenAI 语义重新拼帧；
     * 非流式聚合时逐帧折叠成 `chat.completion`。
     */
    data class SseEvent(val event: String, val data: String, val head: Boolean)

    /** 逐行解析码道 SSE，产出帧序列。单行解析失败跳过，不掐断整条流。 */
    fun parseSseEvents(lines: List<String>): List<SseEvent> {
        val events = ArrayList<SseEvent>()
        var currentEvent = ""
        var currentData = StringBuilder()
        var inFrame = false
        for (line in lines) {
            if (line.isEmpty()) {
                if (inFrame && currentData.isNotEmpty()) {
                    events.add(SseEvent(currentEvent, currentData.toString(), head = false))
                    currentData = StringBuilder()
                    currentEvent = ""
                    inFrame = false
                }
                continue
            }
            if (line.startsWith("event:")) {
                currentEvent = line.removePrefix("event:").trim()
                inFrame = true
            } else if (line.startsWith("data:")) {
                if (!inFrame) inFrame = true
                currentData.append(line.removePrefix("data:").trim())
            } else if (line.startsWith(":")) {
                // 注释行，忽略
            }
        }
        if (inFrame && currentData.isNotEmpty()) {
            events.add(SseEvent(currentEvent, currentData.toString(), head = false))
        }
        return events
    }

    /** 判断一帧是不是「开帧头」（含模型元信息/会话信息，不含正文）。 */
    fun classifyHead(event: SseEvent): Boolean {
        val data = event.data
        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: return false
        return obj.has("model") || obj.has("session_id") || obj.has("created") && !obj.has("choices")
    }

    /**
     * 把码道的帧序列折叠成一个 OpenAI `chat.completion` JSON。
     *
     * 工具调用按 `index` 聚合；同一 index 但 `id` 变化时开新槽（上游可能分多段下发）。
     */
    fun foldCompletion(events: List<SseEvent>, fallbackModel: String): String {
        var id = ""
        var model = fallbackModel
        var created = 0L
        val content = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = LinkedHashMap<Int, JsonObject>()
        var finishReason = "stop"
        var usage: JsonObject? = null

        for (event in events) {
            val obj = runCatching { JsonParser.parseString(event.data).asJsonObject }.getOrNull() ?: continue
            obj.stringOrNull("id")?.takeIf { it.isNotEmpty() }?.let { id = it }
            obj.stringOrNull("model")?.takeIf { it.isNotEmpty() }?.let { model = it }
            obj.longOrNull("created")?.takeIf { it > 0 }?.let { created = it }
            obj.objOrNull("usage")?.let { usage = it }

            val status = embeddedErrorStatus(obj)
            if (status != 0) {
                // 业务错误帧：不是正文，跳过（调用方会拿它判定失败）。
                continue
            }

            val choices = obj.arrayOrNull("choices") ?: continue
            for (choice in choices) {
                val c = choice.asObjectOrNull() ?: continue
                c.stringOrNull("finish_reason")?.takeIf { it.isNotEmpty() }?.let { finishReason = it }
                val delta = c.objOrNull("delta") ?: continue
                delta.stringOrNull("content")?.let { content.append(it) }
                delta.stringOrNull("reasoning_content")?.let { reasoning.append(it) }
                delta.arrayOrNull("tool_calls")?.let { mergeToolCalls(toolCalls, it) }
            }
        }

        val message = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", content.toString())
        }
        if (reasoning.isNotEmpty()) message.addProperty("reasoning_content", reasoning.toString())
        if (toolCalls.isNotEmpty()) {
            message.add("tool_calls", JsonArray().apply {
                toolCalls.entries.sortedBy { it.key }.forEach { add(it.value) }
            })
        }
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("message", message)
            addProperty("finish_reason", finishReason)
        }
        return JsonObject().apply {
            addProperty("id", id.ifEmpty { "chatcmpl-folded" })
            addProperty("object", "chat.completion")
            addProperty("created", if (created > 0) created else System.currentTimeMillis() / 1000)
            addProperty("model", model)
            add("choices", JsonArray().apply { add(choice) })
            usage?.let { add("usage", it) }
        }.toString()
    }

    private fun mergeToolCalls(merged: MutableMap<Int, JsonObject>, deltas: JsonArray) {
        for (element in deltas) {
            val delta = element.asObjectOrNull() ?: continue
            val index = delta.intOrNull("index") ?: 0
            val existing = merged[index]
            // 上游把一次调用拆成多个分片下发，后续分片**不带 id**；只有 id 明确
            // 变化时才开新槽，分片一律并入已有槽（否则参数被截成只剩最后一片）。
            val deltaId = delta.stringOrNull("id").orEmpty()
            val target = if (existing == null || (deltaId.isNotEmpty() && existing.stringOrNull("id").orEmpty() != deltaId)) {
                JsonObject().apply {
                    addProperty("index", index)
                    addProperty("type", "function")
                }
            } else {
                existing
            }
            merged[index] = target
            delta.stringOrNull("id")?.takeIf { it.isNotEmpty() }?.let { target.addProperty("id", it) }
            val fn = delta.objOrNull("function") ?: continue
            val targetFn = target.objOrNull("function")
                ?: JsonObject().also { target.add("function", it) }
            fn.stringOrNull("name")?.takeIf { it.isNotEmpty() }?.let { targetFn.addProperty("name", it) }
            fn.stringOrNull("arguments")?.takeIf { it.isNotEmpty() }?.let { chunk ->
                val previous = targetFn.stringOrNull("arguments").orEmpty()
                targetFn.addProperty("arguments", previous + chunk)
            }
        }
    }

    // ------------------------------------------------------------------ 免费额度 / 模型状态

    /** 免费模型回退表：拿不到模型清单时的兜底（只用于标识「免费模型」这一属性，不用于列目录）。 */
    const val BENEFIT_MODEL_FALLBACK = "codearts-benefit"

    /** 模型状态：免费 / 常规。 */
    data class ModelState(val isBenefit: Boolean, val isRegular: Boolean)

    /** 模型名是否命中免费额度池（模型目录里带 `benefit` 标记的）。 */
    fun isBenefitModel(model: String): Boolean {
        val m = model.lowercase()
        return m.contains("benefit") || m.contains("free") || m.contains("免费")
    }

    /** 模型名是否命中常规（付费/订阅）模型。 */
    fun isRegularModel(model: String): Boolean = !isBenefitModel(model)

    fun stateOf(model: String): ModelState =
        ModelState(isBenefit = isBenefitModel(model), isRegular = isRegularModel(model))

    // ------------------------------------------------------------------ 时间

    /** 按「北京自然日」算一天：用于每日签到的「今天是否已签」。 */
    fun beijingDay(nowMillis: Long): Long {
        val calendar = java.util.Calendar.getInstance()
        calendar.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        calendar.timeInMillis = nowMillis
        calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
        calendar.set(java.util.Calendar.MINUTE, 0)
        calendar.set(java.util.Calendar.SECOND, 0)
        calendar.set(java.util.Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }
}
