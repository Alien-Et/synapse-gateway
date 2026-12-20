package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 豆包工作的事件流 → OpenAI `chat.completion.chunk` SSE。
 *
 * ## 上游不是「文本增量」，而是「内容块的 patch」
 *
 * 豆包推的是 `STREAM_CHUNK` / `STREAM_MSG_NOTIFY`，每个事件带若干
 * `patch_op`（`patch_object=1` 时是内容块，`patch_type` 1=追加 2=覆盖 3=删除）。
 * 所以不能像普通 SSE 那样直接透传文本：必须先按 `message_id:block_id` 维护块状态，
 * 算出**本次真正新增的文本**，再翻译成 OpenAI 的 delta。
 *
 * 两个必须守住的判据：
 *
 * - **只允许追加**：上游如果改写已发出的文本（`next` 不是以 `old` 开头），
 *   说明它在撤回/重写，客户端已经收到的东西收不回来，只能判错。
 * - **思考块靠 `block_type` 判**：`10040` 是 reasoning，其它当正文。
 *   父块也要往上找 —— 子块常常不带类型，靠继承父块的。
 *
 * ## 为什么先缓冲再决定「流式还是攒工具调用」
 *
 * 正文要立刻流出去（用户等不起），但**工具调用是一整段 JSON**，必须攒齐才能解析。
 * 而开头几个字符就能看出这是正文还是 JSON（`{` 或 ``` 开头）。
 * 所以有个 [MODE_UNDECIDED] 阶段：先攒到能判断为止，再切到
 * [MODE_STREAM_TEXT]（逐帧吐）或 [MODE_BUFFER_TOOL]（攒完一次性解）。
 *
 * ## 配额提示要吞掉
 *
 * 免费额度用尽时，上游会把「近 7 天免费额度已用完，预计 X 月 X 日 HH:MM 恢复」
 * 当成**正常回复正文**推下来。那不是模型的回答，直接给用户看会莫名其妙。
 * 所以开头 200 字符先压在 [quotaPrefix] 里做匹配，命中就转成 429 错误。
 */
internal class DoubaoWorkStream(
    upstream: InputStream,
    private val prepared: DoubaoWorkProtocol.Prepared,
    private val modelName: String,
    private val account: JsonObject?,
    private val onUsage: (JsonObject) -> Unit = {},
    private val onFinish: (conversationId: String, clean: Boolean, assistant: JsonObject?) -> Unit = { _, _, _ -> },
) : InputStream() {

    private companion object {
        const val FRAME_LIMIT = 4 * 1024 * 1024
        const val TOTAL_LIMIT = 16 * 1024 * 1024
        const val QUOTA_EXHAUSTED = "quota_exhausted"
        const val QUOTA_PREFIX_LIMIT = 200

        const val MODE_UNDECIDED = 0
        const val MODE_STREAM_TEXT = 1
        const val MODE_BUFFER_TOOL = 2

        val NOTICE_SPACES = Regex("[\\s\\u00a0\\u3000]+|\\\\[nrt]")

        /**
         * 免费额度用尽的提示（带恢复时间）。
         *
         * 只认这一种句式：宽松匹配会把模型正常回答里「免费额度」四个字也吞掉。
         */
        val QUOTA_NOTICE = Regex(
            "\\s*((?:近\\s*7\\s*天\\s*)?免费额度已(?:经)?(?:使用完|用完|耗尽)" +
                "[，,。\\s]*(?:预计|将于)\\s*" +
                "(?:([0-9]{1,2})\\s*月\\s*([0-9]{1,2})\\s*日\\s*|([0-9]{1,2})-([0-9]{1,2})\\s+)" +
                "([0-9]{1,2}):([0-9]{2})\\s*(?:恢复|重置))[。！!\\s]*",
        )

        val DAYS_PER_MONTH = intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
    }

    private class BlockState {
        var blockId: String = ""
        var parentId: String = ""
        var blockType: Int = 10000
        var text: String = ""
    }

    private class DeltaPiece(val content: String?, val reasoning: String?)

    private val reader = InputStreamReader(upstream, StandardCharsets.UTF_8)
    private val blocks = HashMap<String, BlockState>()
    private val pieceQueue = ArrayDeque<DeltaPiece>()
    private val pendingContent = StringBuilder()
    private val totalOutput = StringBuilder()
    private val assistantContent = StringBuilder()

    private var quotaPrefix: StringBuilder? = StringBuilder()
    private var lastChunkMessageId = ""
    private var lastChunkBlock: JsonObject? = null

    private var mode = MODE_UNDECIDED
    private var finalToolCalls: JsonArray? = null
    private var finalAssistant: JsonObject? = null
    private var reportedUsage: JsonObject? = null
    private var finalUsage: JsonObject? = null
    private var conversationId = ""
    private var captchaTriggered = false
    private var sentRole = false
    private var upstreamFinished = false
    private var producedAny = false
    private var done = false
    private var drained = false
    private var emitQuotaError = false
    private var closed = false
    private var frameSize = 0
    private var skipped = 0

    private var pending: ByteArray = ByteArray(0)
    private var offset = 0

    /** 当前会话 id（上游 `SSE_ACK` 下发）。 */
    fun conversationId(): String = conversationId

    /** 本轮是否触发了风控（调用方据此记冷却）。 */
    fun captchaTriggered(): Boolean = captchaTriggered

    fun finalUsage(): JsonObject? = finalUsage

    /** 让配额用尽变成流内 `error` 帧而不是抛异常（非流式聚合路径需要）。 */
    fun streamQuotaErrors() {
        emitQuotaError = true
    }

    // ------------------------------------------------------------------ 读流

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        require(off >= 0 && len >= 0 && off <= b.size - len) { "越界读取" }
        if (len == 0) return 0
        if (closed) throw java.io.IOException("流已关闭")
        try {
            fill()
        } catch (failure: DoubaoWorkApi.Failure) {
            if (!emitQuotaError || failure.code != QUOTA_EXHAUSTED) throw failure
            val error = JsonObject().apply {
                addProperty("type", "rate_limit_error")
                addProperty("code", QUOTA_EXHAUSTED)
                addProperty("message", failure.message)
            }
            pending = ("data: " + JsonObject().apply { add("error", error) } + "\n\n")
                .toByteArray(StandardCharsets.UTF_8)
            offset = 0
            done = true
        }
        if (offset == pending.size) return -1
        val n = minOf(len, pending.size - offset)
        System.arraycopy(pending, offset, b, off, n)
        offset += n
        if (done && finalAssistant != null && offset == pending.size) drained = true
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            reader.close()
        } finally {
            val clean = drained && !captchaTriggered
            onFinish(conversationId, clean, if (clean) finalAssistant else null)
        }
    }

    // ------------------------------------------------------------------ 主循环

    private fun fill() {
        while (!done && offset == pending.size) {
            val out = java.io.ByteArrayOutputStream()
            when (mode) {
                MODE_UNDECIDED -> {
                    while (pieceQueue.isEmpty() && readNextUpstreamEvent()) {
                        // 攒到队列里有东西为止
                    }
                    while (pieceQueue.isNotEmpty()) {
                        val piece = pieceQueue.removeFirst()
                        if (piece.reasoning != null) {
                            totalOutput.append(piece.reasoning)
                            val delta = JsonObject().apply {
                                if (!sentRole) {
                                    addProperty("role", "assistant")
                                    sentRole = true
                                }
                                addProperty("reasoning_content", piece.reasoning)
                            }
                            emitChunk(out, delta, null, null)
                        } else if (piece.content != null) {
                            pendingContent.append(piece.content)
                            if (DoubaoWorkProtocol.decided(pendingContent.toString())) break
                        }
                    }
                    val head = pendingContent.toString()
                    if (DoubaoWorkProtocol.decided(head)) {
                        mode = if (prepared.structured || DoubaoWorkProtocol.looksLikeToolJson(head)) {
                            MODE_BUFFER_TOOL
                        } else {
                            MODE_STREAM_TEXT
                        }
                        if (mode == MODE_STREAM_TEXT) {
                            totalOutput.append(head)
                            assistantContent.append(head)
                            val delta = JsonObject().apply {
                                if (!sentRole) {
                                    addProperty("role", "assistant")
                                    sentRole = true
                                }
                                addProperty("content", head)
                            }
                            emitChunk(out, delta, null, null)
                            pendingContent.setLength(0)
                        }
                    } else if (upstreamFinished) {
                        // 上游结束了还判断不出类型：按工具缓冲走，让 decodeReply 决定
                        mode = MODE_BUFFER_TOOL
                    }
                }

                MODE_STREAM_TEXT -> {
                    if (pieceQueue.isEmpty()) readNextUpstreamEvent()
                    if (pieceQueue.isNotEmpty()) {
                        while (pieceQueue.isNotEmpty()) {
                            val piece = pieceQueue.removeFirst()
                            val delta = JsonObject().apply {
                                if (!sentRole) {
                                    addProperty("role", "assistant")
                                    sentRole = true
                                }
                                if (piece.reasoning != null) {
                                    totalOutput.append(piece.reasoning)
                                    addProperty("reasoning_content", piece.reasoning)
                                } else if (piece.content != null) {
                                    totalOutput.append(piece.content)
                                    assistantContent.append(piece.content)
                                    addProperty("content", piece.content)
                                }
                            }
                            emitChunk(out, delta, null, null)
                        }
                    } else if (upstreamFinished) {
                        emitDone(out, "stop")
                    }
                }

                else -> {
                    // MODE_BUFFER_TOOL：正文攒着，思考照常吐（用户能看到进度）
                    while (true) {
                        while (pieceQueue.isNotEmpty()) {
                            val piece = pieceQueue.removeFirst()
                            if (piece.reasoning != null) {
                                totalOutput.append(piece.reasoning)
                                val delta = JsonObject().apply {
                                    if (!sentRole) {
                                        addProperty("role", "assistant")
                                        sentRole = true
                                    }
                                    addProperty("reasoning_content", piece.reasoning)
                                }
                                emitChunk(out, delta, null, null)
                            } else if (piece.content != null) {
                                pendingContent.append(piece.content)
                            }
                        }
                        if (out.size() > 0) break
                        if (upstreamFinished) {
                            val raw = pendingContent.toString()
                            totalOutput.append(raw)
                            val message = DoubaoWorkProtocol.decodeReply(raw, prepared)
                            val delta = JsonObject().apply {
                                if (!sentRole) {
                                    addProperty("role", "assistant")
                                    sentRole = true
                                }
                            }
                            val content = message.stringOrNull("content").orEmpty()
                            if (content.isNotEmpty()) {
                                delta.addProperty("content", content)
                                assistantContent.append(content)
                            }
                            val calls = message.arrayOrNull("tool_calls")
                            val hasTools = calls != null && calls.size() > 0
                            if (hasTools) {
                                finalToolCalls = calls
                                delta.add("tool_calls", JsonArray().apply {
                                    calls!!.forEachIndexed { index, element ->
                                        add(JsonObject().apply {
                                            add("index", com.google.gson.JsonPrimitive(index))
                                            element.asJsonObject.entrySet().forEach { (key, value) ->
                                                if (key != "index") add(key, value)
                                            }
                                        })
                                    }
                                })
                            }
                            if (delta.has("content") || delta.has("tool_calls")) {
                                emitChunk(out, delta, null, null)
                            }
                            emitDone(out, if (hasTools) "tool_calls" else "stop")
                            break
                        }
                        readNextUpstreamEvent()
                    }
                }
            }
            pending = out.toByteArray()
            offset = 0
        }
    }

    /**
     * 读一个完整的上游事件。
     *
     * 返回 true 表示「队列里有东西可以吐了」。事件之间的空行、注释行（`:` 开头）跳过；
     * 只有 `data:` 行算内容。缺 `data` 的帧直接丢（心跳），
     * 但**流提前结束**要判错 —— 静默截断会让客户端以为回答就是这么短。
     */
    private fun readNextUpstreamEvent(): Boolean {
        if (upstreamFinished) return false
        while (true) {
            frameSize = 0
            var eventName = "message"
            val data = StringBuilder()
            var hasData = false
            var eof = false
            while (true) {
                val line = readLine() ?: run { eof = true; null } ?: break
                if (line.isEmpty()) break
                if (line[0] == ':') continue
                when {
                    line.startsWith("event:") -> eventName = line.substring(6).trim()
                    line.startsWith("data:") -> {
                        if (hasData) data.append('\n')
                        data.append(line.substring(5).trim())
                        hasData = true
                    }
                }
            }
            if (!hasData) {
                if (eof) {
                    if (!upstreamFinished) {
                        throw DoubaoWorkApi.Failure(502, "incomplete_stream", "豆包事件流提前结束")
                    }
                    return false
                }
                skipped += frameSize
                if (skipped > TOTAL_LIMIT) {
                    throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包流缺少有效数据")
                }
                continue
            }
            skipped = 0
            val rawData = data.toString()
            if (eventName == "gateway-error") {
                val failure = DoubaoWorkApi.mapUpstreamError(safeJson(rawData), 502, account)
                if (failure.captchaRequired) captchaTriggered = true
                throw failure
            }
            val obj = safeJson(rawData)

            val errorDetails = obj.objOrNull("error_details")
            val errorCode = obj.get("error_code")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asLong }.getOrDefault(0L)
            } ?: 0L
            if (eventName == "STREAM_ERROR" || errorCode != 0L ||
                errorDetails?.get("has_error")?.let {
                    it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
                } == true
            ) {
                val failure = DoubaoWorkApi.mapUpstreamError(obj, 502, account)
                if (failure.captchaRequired) captchaTriggered = true
                throw failure
            }
            when (eventName) {
                "SSE_ACK" -> {
                    val meta = obj.objOrNull("ack_client_meta")
                    val id = meta?.stringOrNull("conversation_id").orEmpty().trim()
                    if (id.matches(Regex("[1-9][0-9]{0,39}"))) {
                        if (conversationId.isNotEmpty() && conversationId != id) {
                            throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包会话确认发生变化")
                        }
                        conversationId = id
                    }
                    continue
                }
                "SSE_REPLY_END" -> {
                    val endType = obj.get("end_type")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asInt }.getOrDefault(0)
                    } ?: 0
                    if (endType == 3) {
                        upstreamFinished = true
                        if (!producedAny) {
                            throw DoubaoWorkApi.Failure(502, "empty_stream", "豆包事件流没有回复正文")
                        }
                        if (quotaNotice()) {
                            throw DoubaoWorkApi.Failure(
                                429,
                                QUOTA_EXHAUSTED,
                                "豆包工作免费额度已用完，请等待官方额度恢复",
                            )
                        }
                        flushQuotaPrefix()
                        return pieceQueue.isNotEmpty()
                    }
                }
                "FULL_MSG_NOTIFY" -> {
                    val message = obj.objOrNull("message")
                    val userType = message?.get("user_type")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asInt }.getOrDefault(0)
                    } ?: 0
                    if (message != null && userType == 2) {
                        applyBlocks(message.stringOrNull("message_id").orEmpty(), blocksOf(message), 2)
                    }
                }
                "STREAM_MSG_NOTIFY" -> {
                    val meta = obj.objOrNull("meta")
                    val mid = meta?.stringOrNull("message_id").orEmpty()
                    applyBlocks(mid, blocksOf(obj.get("content")), 2)
                }
                "STREAM_CHUNK" -> {
                    val mid = obj.stringOrNull("message_id").orEmpty()
                    val patches = obj.arrayOrNull("patch_op")
                    if (patches != null) {
                        for (element in patches) {
                            val patch = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val patchObject = patch.get("patch_object")?.takeIf { it.isJsonPrimitive }?.let {
                                runCatching { it.asInt }.getOrDefault(0)
                            } ?: 0
                            val value = patch.objOrNull("patch_value")
                            if (patchObject == 50) {
                                // 上游的上下文用量上报（不是正文）
                                val rawUsage = value?.objOrNull("ext")?.stringOrNull("context_window_usage").orEmpty()
                                if (rawUsage.isNotEmpty()) {
                                    reportedUsage = runCatching {
                                        JsonParser.parseString(rawUsage).asJsonObject
                                    }.getOrNull()
                                }
                                continue
                            }
                            if (patchObject != 1 || value == null) continue
                            val contentBlock = value.arrayOrNull("content_block")
                            val patchType = patch.get("patch_type")?.takeIf { it.isJsonPrimitive }?.let {
                                runCatching { it.asInt }.getOrDefault(2)
                            } ?: 2
                            applyBlocks(mid, contentBlock, patchType)
                            if (contentBlock != null && contentBlock.size() == 1) {
                                lastChunkMessageId = mid
                                lastChunkBlock = contentBlock[0].takeIf { it.isJsonObject }?.asJsonObject
                            }
                        }
                    }
                }
                "CHUNK_DELTA" -> {
                    val last = lastChunkBlock
                    val textBlock = last?.objOrNull("content")?.objOrNull("text_block")
                    if (last == null || textBlock == null) {
                        throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包增量缺少文本块上下文")
                    }
                    // 把增量拼成一次「覆盖」patch 复用 applyBlocks：delta 语义是「追加到该块末尾」
                    val synth = JsonObject().apply {
                        addProperty("block_id", last.stringOrNull("block_id").orEmpty())
                        add("content", JsonObject().apply { add("text_block", obj) })
                        addProperty("patch_type", 1)
                        // 块类型与父级原样继承：思考块（10040）的增量必须仍然算思考，
                        // 否则会被当成正文吐给客户端
                        add("block_type", last.get("block_type") ?: com.google.gson.JsonPrimitive(10000))
                        addProperty("parent_id", last.stringOrNull("parent_id").orEmpty())
                    }
                    applyBlocks(lastChunkMessageId, JsonArray().apply { add(synth) }, 1)
                }
            }
            if (pieceQueue.isNotEmpty()) return true
            if (eof) {
                if (!upstreamFinished) {
                    throw DoubaoWorkApi.Failure(502, "incomplete_stream", "豆包事件流提前结束")
                }
                return false
            }
        }
    }

    /** 读一行（限制单行长度，防上游异常时吃满内存）。 */
    private fun readLine(): String? {
        val builder = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (builder.isEmpty()) null else builder.toString()
            if (c == '\n'.code) {
                if (++frameSize > FRAME_LIMIT) {
                    throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包事件帧超过大小限制")
                }
                return builder.toString()
            }
            builder.append(c.toChar())
        }
    }

    private fun blocksOf(holder: com.google.gson.JsonElement?): JsonArray {
        if (holder == null || holder.isJsonNull) return JsonArray()
        if (holder.isJsonArray) return holder.asJsonArray
        if (holder.isJsonObject) {
            val obj = holder.asJsonObject
            obj.arrayOrNull("content_block")?.let { return it }
            val raw = obj.get("content")
            if (raw != null && !raw.isJsonNull) return blocksOf(raw)
            return JsonArray()
        }
        if (holder.isJsonPrimitive && holder.asJsonPrimitive.isString) {
            val raw = holder.asString
            val trimmed = raw.trim()
            if (trimmed.startsWith("[")) {
                runCatching { JsonParser.parseString(trimmed).asJsonArray }.getOrNull()?.let { return it }
            }
            if (trimmed.isNotEmpty()) {
                return JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("block_id", "plain_text")
                        add("content", JsonObject().apply {
                            add("text_block", JsonObject().apply { addProperty("text", raw) })
                        })
                    })
                }
            }
        }
        return JsonArray()
    }

    /**
     * 应用一批内容块 patch。
     *
     * [defaultOp]：1=追加 2=覆盖 3=删除。删除已发出的文本一律判错 ——
     * 客户端已经看到的东西收不回来，静默忽略只会让两边内容不一致。
     */
    private fun applyBlocks(messageId: String, updates: JsonArray?, defaultOp: Int) {
        if (updates == null) return
        for (element in updates) {
            val block = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val blockId = block.stringOrNull("block_id").orEmpty()
            if (blockId.isEmpty()) {
                throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包内容块缺少标识")
            }
            val key = messageId + ":" + blockId
            val state = blocks[key]
            val patchType = block.get("patch_type")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asInt }.getOrDefault(defaultOp)
            } ?: defaultOp
            val deleted = block.get("is_deleted")?.let {
                it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
            } ?: false
            if (patchType == 3 || deleted) {
                if (state != null && state.text.isNotEmpty()) {
                    throw DoubaoWorkApi.Failure(502, "replaced_stream", "豆包撤回了已发送的内容")
                }
                blocks.remove(key)
                continue
            }
            if (patchType != 1 && patchType != 2) {
                throw DoubaoWorkApi.Failure(502, "invalid_stream", "未知的内容块操作 $patchType")
            }
            val current = state ?: BlockState().also {
                it.blockId = blockId
                blocks[key] = it
            }
            block.get("block_type")?.takeIf { it.isJsonPrimitive }?.let {
                current.blockType = runCatching { it.asInt }.getOrDefault(current.blockType)
            }
            block.stringOrNull("parent_id")?.let { current.parentId = it }

            val textBlock = block.objOrNull("content")?.objOrNull("text_block") ?: continue
            val rawText = textBlock.get("text") ?: continue
            if (rawText.isJsonNull) continue
            if (!rawText.isJsonPrimitive) {
                throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包文本字段类型发生变化")
            }
            val incoming = rawText.asString
            val next = if (patchType == 1) current.text + incoming else incoming
            if (!next.startsWith(current.text)) {
                throw DoubaoWorkApi.Failure(502, "replaced_stream", "豆包改写了已发送的内容")
            }
            val delta = next.substring(current.text.length)
            current.text = next
            if (delta.isEmpty()) continue

            // 思考块：自身或任一祖先的 block_type 是 10040 即算 reasoning
            var reasoning = current.blockType == 10040
            var parentId = current.parentId
            val seen = HashSet<String>()
            while (parentId.isNotEmpty()) {
                if (!seen.add(parentId)) {
                    throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包内容块父级成环")
                }
                val parent = blocks[messageId + ":" + parentId] ?: break
                if (parent.blockType == 10040) reasoning = true
                parentId = parent.parentId
            }
            producedAny = true
            queueText(delta, reasoning)
        }
    }

    private fun queueText(delta: String, reasoning: Boolean) {
        if (reasoning) {
            // 思考内容先到就先吐：它不影响工具 JSON 的判断，压着只会让用户干等
            quotaPrefix?.let { if (it.isNotEmpty()) flushQuotaPrefix() }
            pieceQueue.addLast(DeltaPiece(null, delta))
            return
        }
        val prefix = quotaPrefix
        if (prefix != null && delta.length <= QUOTA_PREFIX_LIMIT - prefix.length) {
            prefix.append(delta)
            val match = QUOTA_NOTICE.matchEntire(prefix.toString())
            if (match != null) return
            // 还没到能排除「配额提示」的长度，继续攒
            if (match == null && prefix.length < QUOTA_PREFIX_LIMIT) {
                val partial = QUOTA_NOTICE.find(prefix.toString())
                if (partial == null || partial.range.first != 0) {
                    flushQuotaPrefix()
                } else {
                    return
                }
            }
            flushQuotaPrefix()
            return
        }
        flushQuotaPrefix()
        pieceQueue.addLast(DeltaPiece(delta, null))
    }

    /** 开头这段是不是「免费额度用尽」的提示。 */
    private fun quotaNotice(): Boolean {
        val prefix = quotaPrefix ?: return false
        val match = QUOTA_NOTICE.matchEntire(prefix.toString()) ?: return false
        val dateGroup = if (match.groupValues[2].isEmpty()) 4 else 2
        val month = match.groupValues[dateGroup].toIntOrNull() ?: return false
        val day = match.groupValues[dateGroup + 1].toIntOrNull() ?: return false
        val hour = match.groupValues[6].toIntOrNull() ?: return false
        val minute = match.groupValues[7].toIntOrNull() ?: return false
        if (month < 1 || month > DAYS_PER_MONTH.size || day < 1 || day > DAYS_PER_MONTH[month - 1] ||
            hour > 23 || minute > 59
        ) {
            return false
        }
        // 用户可能在 prompt 里引用了这句提示，模型照着念一遍不算额度用尽
        val sentence = NOTICE_SPACES.replace(match.groupValues[1], "")
        return !NOTICE_SPACES.replace(prepared.prompt, "").contains(sentence)
    }

    private fun flushQuotaPrefix() {
        val prefix = quotaPrefix ?: return
        if (prefix.isNotEmpty()) pieceQueue.addLast(DeltaPiece(prefix.toString(), null))
        quotaPrefix = null
    }

    // ------------------------------------------------------------------ 输出

    private fun emitChunk(
        out: java.io.ByteArrayOutputStream,
        delta: JsonObject,
        finishReason: String?,
        usage: JsonObject?,
    ) {
        val chunk = JsonObject().apply {
            addProperty("id", chunkId)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", modelName)
            add("choices", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("index", 0)
                    add("delta", delta)
                    if (finishReason == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
                    else addProperty("finish_reason", finishReason)
                })
            })
            if (usage != null) add("usage", usage)
        }
        val bytes = ("data: " + chunk + "\n\n").toByteArray(StandardCharsets.UTF_8)
        if (out.size() + bytes.size > TOTAL_LIMIT) {
            throw DoubaoWorkApi.Failure(502, "invalid_stream", "豆包输出超过大小限制")
        }
        out.write(bytes)
    }

    private fun emitDone(out: java.io.ByteArrayOutputStream, finishReason: String) {
        finalUsage = DoubaoWorkProtocol.buildUsage(prepared, totalOutput.toString(), reportedUsage)
        onUsage(finalUsage!!)
        emitChunk(out, JsonObject(), finishReason, finalUsage)
        out.write(SSE_DONE.toByteArray(StandardCharsets.UTF_8))
        finalAssistant = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", assistantContent.toString())
            finalToolCalls?.let { add("tool_calls", it) }
        }
        done = true
    }

    private fun safeJson(text: String?): JsonObject {
        if (text.isNullOrBlank()) return JsonObject()
        return runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: JsonObject().apply { addProperty("message", text.take(300)) }
    }

    private val chunkId: String = "chatcmpl-" + UUID.randomUUID().toString()
    private val created: Long = System.currentTimeMillis() / 1000L
}
