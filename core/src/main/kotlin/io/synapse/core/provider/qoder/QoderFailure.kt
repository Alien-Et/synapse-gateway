package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.UpstreamError
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * Qoder 的拒绝语义。
 *
 * ## 分类顺序不能乱
 *
 * Qoder 的报错把「排队」「额度」「请求本身不合法」「登录过期」「上游厂商挂了」混在同一个
 * HTTP 状态码里（常见 400 / 403），所以只能按**业务码 + 报错原文**分类，且顺序固定：
 *
 * 1. **排队 10605** —— 最先判。它可能带着 400/403 一起来，但那是「套餐忙，等会儿再来」，
 *    把它当登录过期会白白烧掉一个续期令牌；
 * 2. **额度码**（110/112~119/122，以及付费确认 145/146）→ 额度耗尽；
 * 3. **请求码**（406/416/430/80411/80412/100400/100401/100403）→ 客户端问题；
 * 4. **max_tokens 越界**（报错里写明 `range of max_tokens should be [x, y]`）→ 客户端问题，
 *    并把上限记下来，下一轮直接按上限发，不用再撞一次；
 * 5. **上游厂商失败**（`error in upstream response`）→ 服务端错误；
 * 6. 401 / 403 才是**登录过期**；
 * 7. 429 或原文含 quota → 额度。
 *
 * ## 「额度用完」还有一种隐蔽形态
 *
 * 有的账号额度耗尽后，上游不是回错误，而是**把付费模型在目录里标成关闭**。
 * 这种情况由 [QoderRefusal] 判定（目录明确关闭 + 用量信封显示三个池都用完），
 * 不能只凭其中一个下结论。
 */
internal object QoderFailure {

    /** 套餐排队：忙，不是登录失效。 */
    const val QUEUED = "10605"

    /** 付费确认类业务码（要用户去网页确认套餐）。 */
    private val PAID_CONFIRM = setOf("145", "146")

    /** 额度类业务码。 */
    private val QUOTA = setOf("110", "112", "113", "114", "115", "116", "117", "118", "119", "122")

    /** 请求本身不合法（模型名、参数、内容策略）。 */
    private val REQUEST = setOf("406", "416", "430", "80411", "80412", "100400", "100401", "100403")

    /** 默认输出预算（客户端没给 max_tokens 时用）。 */
    const val DEFAULT_MAX_TOKENS = 32_000

    /** `lmodel` 这个模型上游一律按 131072 拒更大的值。 */
    const val LMODEL_CAP = 131_072

    /** 报错正文的读取上限（超出的部分不参与判定，避免被超大报错拖住）。 */
    const val MAX_ERROR_BYTES = 16_384

    /** 一次拒绝的分类结果。 */
    data class Refusal(
        val kind: ErrorKind,
        val status: Int,
        val message: String,
        /** Qoder 的业务码（原文里的 `code`，没有就是空串）。 */
        val code: String,
        /** 排队时为上游建议的重试秒数（0 表示没给）。 */
        val retryAfterSeconds: Int = 0,
        /** true = 排队（换号有意义，但不该判账号死）。 */
        val queued: Boolean = false,
        /** true = 登录真的过期了（只有这个分支会置 true）。 */
        val lapsed: Boolean = false,
        /** 报错里写明的 max_tokens 上限（0 = 没写）。 */
        val maxTokensCap: Int = 0,
        /** 排队时上游队列给出的队列类型（如 `p4`），没有就是空串。 */
        val queueType: String = "",
        /** 排队时上游队列给出的模型 key（可能和请求的模型名不同），没有就是空串。 */
        val queueModelKey: String = "",
    )

    private val RANGE = Regex("(?i)\\brange of max_tokens should be \\[\\s*(\\d+)\\s*,\\s*(\\d+)\\s*]")
    private val VENDOR_FAILED = Regex("(?i)\\berror in upstream response\\b")
    private val ALLOWANCE_USED = Regex(
        "(?i)\\b(?:daily allowance exhausted|billing daily count exceeded|user quota exhausted)\\b",
    )

    /** 报错里写明的 max_tokens 上限；没写或写了不可能的值返回 0。 */
    fun rangeCap(body: String?): Int {
        if (body.isNullOrEmpty() || body.length > MAX_ERROR_BYTES) return 0
        val match = RANGE.find(body) ?: return 0
        val low = match.groupValues[1].toLongOrNull() ?: return 0
        val high = match.groupValues[2].toLongOrNull() ?: return 0
        if (low < 0 || high < 1 || high > Int.MAX_VALUE || high < low) return 0
        return high.toInt()
    }

    /** 上游拒了请求的 max_tokens 时，按它给的上限把请求体里的值降下来（true = 改过）。 */
    fun reclampMaxTokens(body: JsonObject, cap: Int): Boolean {
        if (cap <= 0) return false
        val params = body.objOrNull("parameters") ?: return false
        val asked = params.get("max_tokens")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 0
        if (asked <= cap) return false
        params.addProperty("max_tokens", cap)
        return true
    }

    /**
     * 实际发给上游的 max_tokens。
     *
     * 只做「不超模型上限」这一件事：客户端要得比上限多就压到上限，要得少就按它要的发。
     * **不抬**（客户端要 100 就给 100），也**不拒**短预算 —— 上游真要拒会让它自己报 range，
     * 那时再按 [reclampMaxTokens] 收一次。
     */
    fun modelLimit(requested: Int, modelKey: String, entry: JsonObject?): Int {
        var cap = learnedCap(modelKey)
        if (cap <= 0) {
            val declared = entry?.get("max_output_tokens")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asInt }.getOrNull()
            } ?: entry?.get("maxOutputTokens")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asInt }.getOrNull()
            } ?: 0
            if (declared > 0) cap = declared
        }
        if (modelKey.trim() == "lmodel" && (cap == 0 || cap > LMODEL_CAP)) cap = LMODEL_CAP
        val asked = if (requested > 0) requested else DEFAULT_MAX_TOKENS
        return if (cap > 0) minOf(asked, cap) else asked
    }

    /** 记下上游报过的上限（只往小改；换进程会丢，但下一轮报错还会再学到）。 */
    fun rememberCap(modelKey: String, cap: Int) {
        if (cap <= 0) return
        val key = modelKey.trim()
        if (key.isEmpty()) return
        synchronized(LEARNED) {
            val known = LEARNED[key]
            if (known == null || cap < known) LEARNED[key] = cap
            while (LEARNED.size > 64) {
                val iterator = LEARNED.keys.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun learnedCap(modelKey: String): Int {
        val key = modelKey.trim()
        if (key.isEmpty()) return 0
        synchronized(LEARNED) { return LEARNED[key] ?: 0 }
    }

    private val LEARNED = LinkedHashMap<String, Int>()

    /**
     * 分类一次拒绝。
     *
     * [body] 是上游原文（可能是 JSON，也可能是纯文本）；[status] 是 HTTP 状态码。
     */
    fun classify(status: Int, body: String): Refusal {
        // 我们自己的拒绝体（[QoderProvider] 拼的 OpenAI 风格 error 包）：
        // 调度层拿到 FailedChatCall 后会**再分类一次**，这里必须能读回原来的判定，
        // 否则排队（503）会被二次分类成「上游服务异常」，丢掉了「等一会儿再来」的语义。
        ownRefusal(body)?.let { return it }
        val answered = if (status in 400..599) status else 502
        val raw = trimBom(body)
        val root = runCatching { com.google.gson.JsonParser.parseString(raw).asJsonObject }.getOrNull()
        // 一种特殊的解包：外层 code 缺失/401/403，而 message 本身就是一段带 10605 的 JSON。
        // 只解这一种，别的层一律不往下找 —— 否则等于替上游「发现」了它没写在那个位置的码。
        var answer = root
        if (root != null) {
            val outer = businessCode(root)
            if (outer.isEmpty() || outer == "401" || outer == "403") {
                val message = root.stringOrNull("message").orEmpty()
                if (message.trimStart().startsWith("{")) {
                    val inner = runCatching {
                        com.google.gson.JsonParser.parseString(trimBom(message)).asJsonObject
                    }.getOrNull()
                    if (inner != null && businessCode(inner) == QUEUED) answer = inner
                }
            }
        }
        val code = businessCode(answer)
        // 报错原文：message 优先，其次是整个 body（很多报错把话写在 details.error.message 里）
        var said = raw
        if (answer != null) {
            val message = answer.get("message")
            if (message != null && message.isJsonPrimitive && !message.asString.isEmpty()) {
                said = message.asString
            }
            val details = answer.objOrNull("details")
            val detailError = details?.objOrNull("error")
            val detailMessage = detailError?.stringOrNull("message").orEmpty()
            if (detailMessage.isNotEmpty()) said = "$said: $detailMessage"
        }
        val queue = queueState(answer)
        val queued = code == QUEUED || queue?.let {
            it.get("isQueued")?.let { v -> v.isJsonPrimitive && runCatching { v.asBoolean }.getOrDefault(false) } == true ||
                it.get("serviceAvailable")?.let { v -> v.isJsonPrimitive && !runCatching { v.asBoolean }.getOrDefault(true) } == true
        } == true
        val rangeMatch = RANGE.find(said)
        val vendorFailed = rangeMatch == null && VENDOR_FAILED.containsMatchIn(said)

        return when {
            queued -> {
                val seconds = queue?.get("retryAfterSeconds")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asDouble }.getOrNull()
                }?.takeIf { it > 0 && !it.isNaN() && !it.isInfinite() }?.let {
                    it.coerceAtMost(3600.0).let { v -> Math.ceil(v).toInt() }
                } ?: 30
                val qType = queue?.stringOrNull("queueType").orEmpty().trim()
                val qModel = queue?.stringOrNull("modelKey").orEmpty().trim()
                val subCode = queue?.stringOrNull("subCode").orEmpty().trim()
                val diag = listOf(qType, subCode).filter { it.isNotEmpty() }.distinct().joinToString("，")
                Refusal(
                    kind = ErrorKind.SOFT_RATE,
                    status = 503,
                    message = "Qoder 排队中（该模型当前忙${if (diag.isEmpty()) "" else "，队列 $diag"}），约 $seconds 秒后自动恢复",
                    code = code,
                    retryAfterSeconds = seconds,
                    queued = true,
                    queueType = qType,
                    queueModelKey = qModel,
                )
            }
            QUOTA.contains(code) || PAID_CONFIRM.contains(code) -> Refusal(
                kind = ErrorKind.QUOTA,
                status = 429,
                message = if (PAID_CONFIRM.contains(code)) {
                    "Qoder 需要先在网页端确认套餐后才能继续使用这个模型"
                } else {
                    "Qoder 额度已用完"
                },
                code = code,
            )
            code == "406" || (answered == 406 && code.isEmpty()) -> Refusal(
                kind = ErrorKind.CLIENT,
                status = 400,
                message = "Qoder 内容策略拦截了这次请求，请新开一个对话再试",
                code = code,
            )
            REQUEST.contains(code) -> Refusal(
                kind = ErrorKind.CLIENT,
                status = 400,
                message = "Qoder 拒绝了这次请求：${said.take(200).ifEmpty { "参数不合法" }}",
                code = code,
            )
            rangeMatch != null -> Refusal(
                kind = ErrorKind.CLIENT,
                status = 400,
                message = "Qoder 拒绝了这个模型的 max_tokens（允许范围 ${rangeMatch.groupValues[1]}~${rangeMatch.groupValues[2]}）",
                code = code,
                maxTokensCap = rangeCap(said),
            )
            vendorFailed -> Refusal(
                kind = ErrorKind.SERVER,
                status = 502,
                message = "Qoder 背后的模型厂商出错：${said.take(200)}",
                code = code,
            )
            (answered == 401 || answered == 403) && code != "105" && ALLOWANCE_USED.containsMatchIn(said) ->
                Refusal(
                    kind = ErrorKind.QUOTA,
                    status = 429,
                    message = "Qoder 额度已用完（$said）".take(240),
                    code = code,
                )
            // 只有这一支判登录过期，别的分支哪怕带 401 语义也不碰令牌
            answered == 401 || answered == 403 -> Refusal(
                kind = ErrorKind.SESSION_DEAD,
                status = 401,
                message = "Qoder 登录已失效，请重新登录",
                code = code,
                lapsed = true,
            )
            answered == 429 || said.lowercase().contains("quota") -> Refusal(
                kind = ErrorKind.QUOTA,
                status = 429,
                message = "Qoder 额度或频率受限：${said.take(200)}",
                code = code,
            )
            answered in 500..599 -> Refusal(
                kind = ErrorKind.SERVER,
                status = answered,
                message = "Qoder 上游服务异常（HTTP $answered）",
                code = code,
            )
            else -> Refusal(
                kind = ErrorKind.CLIENT,
                status = answered,
                message = "Qoder 请求失败：${said.take(200).ifEmpty { "HTTP $answered" }}",
                code = code,
            )
        }
    }

    fun toUpstreamError(refusal: Refusal): UpstreamError =
        UpstreamError(refusal.kind, refusal.message, refusal.code.toLongOrNull() ?: 0L)

    /**
     * 读回我们自己拼的拒绝体。
     *
     * 判据是 `error.upstream_status` 与 `error.type` 同时存在 —— 上游的报错里不会有这两个字段的
     * 这种组合，所以不会把上游原文误认成自己的包。
     */
    private fun ownRefusal(body: String): Refusal? {
        val root = runCatching {
            com.google.gson.JsonParser.parseString(trimBom(body)).asJsonObject
        }.getOrNull() ?: return null
        val error = root.objOrNull("error") ?: return null
        val upstream = error.get("upstream_status")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: return null
        val type = error.stringOrNull("type").orEmpty()
        val message = error.stringOrNull("message").orEmpty()
        if (message.isEmpty()) return null
        val retry = error.get("retry_after")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 0
        val code = error.stringOrNull("code").orEmpty()
        val kind = when (type) {
            "insufficient_quota" -> ErrorKind.QUOTA
            "authentication_error" -> ErrorKind.SESSION_DEAD
            "rate_limit_error" -> if (retry > 0) ErrorKind.SOFT_RATE else ErrorKind.SOFT_RATE
            "server_error" -> ErrorKind.SERVER
            else -> ErrorKind.CLIENT
        }
        return Refusal(
            kind = kind,
            status = upstream,
            message = message,
            code = code,
            retryAfterSeconds = retry,
            queued = retry > 0,
            lapsed = kind == ErrorKind.SESSION_DEAD,
        )
    }

    /** 业务码：只认 1~9 位纯数字（上游有时给数字、有时给字符串）。 */
    private fun businessCode(obj: JsonObject?): String {
        if (obj == null) return ""
        val value = obj.get("code") ?: return ""
        if (!value.isJsonPrimitive) return ""
        val text = runCatching { value.asString }.getOrDefault("")
        return if (text.matches(Regex("[0-9]{1,9}"))) text else ""
    }

    /** 从报错体里挖出排队状态对象（可能在 `queue` 字段，也可能是 `message` 里的一段 JSON）。 */
    private fun queueState(answer: JsonObject?): JsonObject? {
        if (answer == null) return null
        val field = answer.get("queue")
        var queue = field?.takeIf { it.isJsonObject }?.asJsonObject
        if (queue == null) {
            val message = answer.stringOrNull("message").orEmpty().trim()
            if (message.startsWith("{")) {
                val embedded = runCatching {
                    com.google.gson.JsonParser.parseString(trimBom(message)).asJsonObject
                }.getOrNull()
                if (embedded != null &&
                    (embedded.has("isQueued") || embedded.has("serviceAvailable") || embedded.has("retryAfterSeconds"))
                ) {
                    queue = embedded
                }
            }
        }
        return queue
    }

    /** 剥离首尾空白与 BOM（上游有时给 `\uFEFF` 开头的 JSON，不去掉就解析失败）。 */
    fun trimBom(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        var start = 0
        var end = text.length
        while (start < end && (text[start] <= ' ' || text[start] == '\uFEFF')) start++
        while (end > start && (text[end - 1] <= ' ' || text[end - 1] == '\uFEFF')) end--
        return text.substring(start, end)
    }
}
