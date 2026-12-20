package io.synapse.core.provider.qoder

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.intOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Qoder 的事件流 → OpenAI `chat.completion.chunk` SSE。
 *
 * ## 上游是「信封套信封」
 *
 * 每一行 `data:` 里不是 chunk，而是一个**信封**：
 *
 * ```json
 * {"body":"<内层 JSON 字符串>","statusCodeValue":200}
 * ```
 *
 * 内层才是 `{"choices":[{"delta":{...},"finish_reason":null}]}`。所以必须两级解析：
 * 外层拿状态码（非 200 就是拒绝），内层拿增量。
 *
 * ## 三种增量，三种处理
 *
 * - `reasoning_content` → 直接转成 `reasoning_content` 增量（思考链，客户端会单独渲染）；
 * - `content` → 可能夹着**文本形式的工具调用**，先过 [QoderTextTools]，剩下的才是正文；
 * - `tool_calls` → 原生调用，按 `index` 归并（同一 index 的 `arguments` 是**追加**，
 *   而且可能被切成多段，必须拼起来；名字变了 / id 变了都判错，因为那说明上游在换调用）。
 *
 * ## 结束必须看到 finish_reason
 *
 * 上游可能不发 `[DONE]` 就断流。**没看到 `finish_reason` 就结束一律判错** ——
 * 静默截断会让客户端以为回答就这么多，用户看到的是「答到一半没了」。
 *
 * ## 空回答也是失败
 *
 * 一轮下来既没有正文、没有思考、也没有工具调用，说明上游给了个空壳。
 * 当成成功会让客户端显示「完成但什么都没有」，所以判成流内错误让网关换号。
 */
internal class QoderStream(
    private val upstream: InputStream,
    private val requestedModel: String,
    private val originalBody: JsonObject,
    private val onUsage: (JsonObject) -> Unit = {},
    private val onFinish: (clean: Boolean) -> Unit = {},
) : InputStream() {

    private companion object {
        const val FRAME_LIMIT = 4 * 1024 * 1024
        const val TOTAL_LIMIT = 16 * 1024 * 1024
        const val TOOL_LIMIT = 4 * 1024 * 1024
        const val MAX_TOOL_CALLS = 128
    }

    /** 一次调用的累积状态。 */
    private class Call {
        var id: String = ""
        var name: String = ""
        var outputIndex: Int = -1
        var emitted: Boolean = false
        var evicted: Boolean = false
        var sentArgs: Int = 0
        val args = StringBuilder()
    }

    private val reader = InputStreamReader(upstream, StandardCharsets.UTF_8)
    private val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "")
    private val created = System.currentTimeMillis() / 1000

    private val calls = java.util.TreeMap<Int, Call>()
    private val begunCalls = ArrayList<Call>()
    private val textCalls = ArrayList<Call>()
    private val textTools = QoderTextTools(originalBody.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray)
    private val allowTextTools = originalBody.stringOrNull("tool_choice").orEmpty() != "none"

    private var nextToolIndex = 0
    private var toolBytes = 0
    private var textFlushed = false
    private var business = false
    private var finishSeen = false
    private var finish = ""
    private var terminal = false
    private var closed = false
    private var failed: Exception? = null
    private var drained = false
    private var pending = ByteArray(0)
    private var offset = 0
    private var frameBytes = 0

    /** CR 后多读到的那个字符（下一次 [nextChar] 先吐它）。 */
    private var held = -1
    private var skippedBytes = 0
    private var usage: JsonObject? = null

    /** 流内累积的用量（非流式聚合时用）。 */
    fun usage(): JsonObject? = usage

    // ------------------------------------------------------------------ InputStream

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        require(off >= 0 && len >= 0 && off <= b.size - len) { "越界读取" }
        if (len == 0) return 0
        if (closed) throw java.io.IOException("流已关闭")
        failed?.let { throw it }
        try {
            fill()
        } catch (e: Exception) {
            failed = e
            throw e
        }
        if (offset >= pending.size) {
            drained = true
            return -1
        }
        val n = minOf(len, pending.size - offset)
        System.arraycopy(pending, offset, b, off, n)
        offset += n
        return n
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            reader.close()
        } finally {
            onFinish(drained && failed == null)
        }
    }

    // ------------------------------------------------------------------ 主循环

    private fun fill() {
        while (!terminal && offset >= pending.size) {
            val out = java.io.ByteArrayOutputStream()
            readEvent(out)
            pending = out.toByteArray()
            offset = 0
            if (pending.isEmpty()) {
                skippedBytes += frameBytes
                if (skippedBytes > TOTAL_LIMIT) throw java.io.IOException("Qoder 流里没有任何业务事件")
            } else {
                skippedBytes = 0
            }
        }
    }

    /** 读一个完整的 SSE 事件（到空行为止），把 `data:` 拼起来交给 [acceptEnvelope]。 */
    private fun readEvent(out: java.io.ByteArrayOutputStream) {
        frameBytes = 0
        val data = StringBuilder()
        var hasData = false
        var complete = false
        var sawLine = false
        while (true) {
            val line = readLine() ?: break
            sawLine = true
            if (line.isEmpty()) {
                complete = true
                break
            }
            if (line[0] == ':') continue
            val colon = line.indexOf(':')
            val key = if (colon < 0) line else line.substring(0, colon)
            var value = if (colon < 0) "" else line.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
            if (key == "data") {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
        if (!complete) {
            // 干净的 EOF 且已经收过 finish：合法终止；否则是截断。
            // 注意这里不能「什么都不做就返回」—— 那会让 fill() 的循环原地打转。
            if (!sawLine && finishSeen) {
                finishStream(out)
                return
            }
            throw java.io.IOException("Qoder 流被截断")
        }
        if (hasData) acceptEnvelope(QoderFailure.trimBom(data.toString()), out)
    }

    /** 读一行（按字节计帧大小，防单帧过大）。 */
    private fun nextChar(): Int {
        val h = held
        if (h >= 0) {
            held = -1
            return h
        }
        return reader.read()
    }

    private fun readLine(): String? {
        val line = StringBuilder()
        while (true) {
            val c = nextChar()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            frameBytes += if (c <= 0x7F) 1 else if (c <= 0x7FF) 2 else 3
            if (frameBytes > FRAME_LIMIT) throw java.io.IOException("Qoder SSE 帧过大")
            if (c == '\n'.code) return line.toString()
            if (c == '\r'.code) {
                // SSE 只认 CRLF / LF。CR 后面若是 LF 就一起吃掉；
                // 若读了别的字符，它是下一行的第一个字符 —— 但 InputStreamReader 无法回退，
                // 所以这里只在确实是 LF 时才消费，避免吞掉正文。
                val next = nextChar()
                if (next >= 0 && next != '\n'.code) {
                    // 退回多读的那个字符：用一层单字符缓冲，不动 reader 的 mark/reset
                    held = next
                }
                return line.toString()
            }
            line.append(c.toChar())
        }
    }

    /** 解析一个信封。 */
    private fun acceptEnvelope(text: String, out: java.io.ByteArrayOutputStream) {
        if (text == "[DONE]") {
            finishStream(out)
            return
        }
        val envelope = parseObject(text) ?: throw java.io.IOException("Qoder SSE 信封不是 JSON")
        val statusElement = envelope.get("statusCodeValue")
        val bodyElement = envelope.get("body")
        if (statusElement != null && !statusElement.isJsonNull) {
            val code = runCatching { statusElement.asInt }.getOrNull()
                ?: throw java.io.IOException("Qoder SSE 状态码不合法")
            if (code != 200) {
                val inner = bodyElement?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asString }.getOrDefault(text)
                } ?: text
                throw streamFailure(code, inner)
            }
        }
        if (bodyElement == null || !bodyElement.isJsonPrimitive) {
            throw java.io.IOException("Qoder SSE 信封缺少 body")
        }
        val payload = QoderFailure.trimBom(runCatching { bodyElement.asString }.getOrDefault(""))
        if (payload == "[DONE]") {
            finishStream(out)
            return
        }
        val chunk = parseObject(payload) ?: throw java.io.IOException("Qoder SSE body 不是 JSON")
        acceptChunk(chunk, out)
    }

    private fun parseObject(text: String): JsonObject? {
        if (text.toByteArray(Charsets.UTF_8).size > FRAME_LIMIT) {
            throw java.io.IOException("Qoder JSON 过大")
        }
        return runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
    }

    /** 把上游拒绝翻成流内异常。 */
    private fun streamFailure(status: Int, body: String): java.io.IOException {
        val refusal = QoderFailure.classify(status, body)
        if (refusal.maxTokensCap > 0) QoderFailure.rememberCap(currentModelKey(), refusal.maxTokensCap)
        return QoderStreamFailure(refusal)
    }

    private fun currentModelKey(): String =
        originalBody.objOrNull("model_config")?.stringOrNull("key").orEmpty()
            .ifEmpty { originalBody.stringOrNull("model").orEmpty() }

    /** 处理一个内层 chunk。 */
    private fun acceptChunk(chunk: JsonObject, out: java.io.ByteArrayOutputStream) {
        val choices = chunk.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray
        if (choices == null) {
            // 没有 choices 但有 error / code+message：上游在流里报错
            if (chunk.has("error") || (chunk.has("code") && chunk.has("message"))) {
                throw streamFailure(502, chunk.toString())
            }
            val usageElement = chunk.get("usage")
            if (usageElement != null && usageElement.isJsonObject) {
                acceptUsage(usageElement.asJsonObject)
                return
            }
            throw java.io.IOException("无法识别的 Qoder 事件")
        }
        if (choices.size() == 0) return
        if (choices.size() != 1) throw java.io.IOException("不支持多个 Qoder choice")
        val choice = choices[0].asObjectOrNull() ?: throw java.io.IOException("Qoder choice 不合法")
        val choiceIndex = choice.intOrNull("index")
        if (choiceIndex != null && choiceIndex != 0) throw java.io.IOException("Qoder choice index 不合法")

        val reason = choice.stringOrNull("finish_reason").orEmpty()
        val delta = choice.objOrNull("delta")

        // usage 可能在任意 chunk 上（最后那个通常带）
        chunk.objOrNull("usage")?.let { acceptUsage(it) }

        if (delta != null) {
            val reasoning = delta.stringOrNull("reasoning_content").orEmpty()
            val content = delta.stringOrNull("content").orEmpty()
            if ((reasoning.isNotEmpty() || content.isNotEmpty()) && finishSeen) {
                throw java.io.IOException("Qoder 在 finish 之后还有内容")
            }
            if (reasoning.isNotEmpty()) {
                business = true
                emit(out, chunkOf(JsonObject().apply { addProperty("reasoning_content", reasoning) }, null))
            }
            if (content.isNotEmpty()) {
                if (allowTextTools) {
                    textPieces(textTools.feed(content), out)
                } else {
                    business = true
                    emit(out, chunkOf(JsonObject().apply { addProperty("content", content) }, null))
                }
            }
            val toolCalls = delta.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray
            if (toolCalls != null) {
                if (finishSeen) throw java.io.IOException("Qoder 在 finish 之后还有工具调用")
                collectTools(toolCalls, out)
            }
        }
        if (reason.isNotEmpty()) {
            if (finishSeen && finish != reason) throw java.io.IOException("Qoder finish_reason 前后不一致")
            finish = reason
            finishSeen = true
        }
    }

    private fun acceptUsage(raw: JsonObject) {
        val prompt = countOf(raw.get("prompt_tokens"))
        val completion = countOf(raw.get("completion_tokens"))
        val normalized = JsonObject().apply {
            addProperty("prompt_tokens", prompt)
            addProperty("completion_tokens", completion)
            addProperty("total_tokens", prompt + completion)
            val promptDetails = raw.objOrNull("prompt_tokens_details") ?: raw.objOrNull("details")
            val cached = promptDetails?.let { countOf(it.get("cached_tokens")) } ?: 0
            if (cached > 0) {
                add("prompt_tokens_details", JsonObject().apply { addProperty("cached_tokens", cached) })
            }
            val completionDetails = raw.objOrNull("completion_tokens_details")
            val reasoning = completionDetails?.let { countOf(it.get("reasoning_tokens")) } ?: 0
            if (reasoning > 0) {
                add("completion_tokens_details", JsonObject().apply { addProperty("reasoning_tokens", reasoning) })
            }
        }
        usage = normalized
        onUsage(normalized)
    }

    private fun countOf(element: com.google.gson.JsonElement?): Int {
        if (element == null || element.isJsonNull) return 0
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isNumber) {
            throw java.io.IOException("Qoder 用量字段不合法")
        }
        val n = element.asDouble
        if (n.isNaN() || n.isInfinite() || n < 0 || n > Int.MAX_VALUE || n != Math.rint(n)) {
            throw java.io.IOException("Qoder 用量字段不合法")
        }
        return n.toInt()
    }

    /** 原生工具调用：按 index 归并，同一 index 的 arguments 是追加。 */
    private fun collectTools(list: JsonArray, out: java.io.ByteArrayOutputStream) {
        if (list.size() > 0 && textCalls.isNotEmpty()) throw java.io.IOException("Qoder 工具编码混用")
        for (element in list) {
            val item = element.asObjectOrNull() ?: throw java.io.IOException("Qoder 工具调用不合法")
            var rawIndex = item.get("index")
            // 上游有时不给 index：只有一个调用时可以安全地当 0
            if (rawIndex == null && list.size() == 1 && (calls.isEmpty() || (calls.size == 1 && calls.containsKey(0)))) {
                rawIndex = com.google.gson.JsonPrimitive(0)
            }
            if (rawIndex == null || !rawIndex.isJsonPrimitive) throw java.io.IOException("Qoder 工具 index 不合法")
            val indexValue = rawIndex.asDouble
            if (indexValue != Math.rint(indexValue) || indexValue < 0 || indexValue > 1024) {
                throw java.io.IOException("Qoder 工具 index 不合法")
            }
            val index = indexValue.toInt()
            var call = calls[index]
            val callId = item.stringOrNull("id").orEmpty()
            val type = item.stringOrNull("type").orEmpty()
            if (call == null || (callId.isNotEmpty() && call.id.isNotEmpty() && call.id != callId)) {
                call?.evicted = true
                if (begunCalls.size >= MAX_TOOL_CALLS) throw java.io.IOException("Qoder 工具调用过多")
                call = Call()
                calls[index] = call
                begunCalls.add(call)
            }
            if (type.isNotEmpty() && type != "function") throw java.io.IOException("Qoder 工具类型不合法")
            if (callId.isNotEmpty()) call.id = callId
            val functionElement = item.get("function")
            if (functionElement != null && !functionElement.isJsonNull && !functionElement.isJsonObject) {
                throw java.io.IOException("Qoder 工具 function 不合法")
            }
            if (functionElement != null && functionElement.isJsonObject) {
                val function = functionElement.asJsonObject
                val name = function.stringOrNull("name").orEmpty()
                val args = function.stringOrNull("arguments").orEmpty()
                if (name.isNotEmpty()) {
                    if (call.name.isNotEmpty() && call.name != name) throw java.io.IOException("Qoder 工具名中途改变")
                    call.name = name
                    if (call.outputIndex < 0) call.outputIndex = nextToolIndex++
                }
                toolBytes += args.toByteArray(Charsets.UTF_8).size
                if (toolBytes > TOOL_LIMIT) throw java.io.IOException("Qoder 工具参数过大")
                call.args.append(args)
            }
            // 原生调用一出现，先把已经攒够的文本吐出去（用户等不起）
            if (!call.emitted && call.id.isNotEmpty() && call.name.isNotEmpty() && allowTextTools) {
                textPieces(textTools.checkpoint(), out)
            }
            forwardTool(call, out)
        }
    }

    /** 把一次调用增量写出去（已发出的部分不重复）。 */
    private fun forwardTool(call: Call, out: java.io.ByteArrayOutputStream) {
        if (call.id.isEmpty() || call.name.isEmpty()) return
        if (!declared(call.name)) throw java.io.IOException("Qoder 调用了没声明的工具：${call.name}")
        val active = JsonArray()
        val ids = HashSet<String>()
        val all = ArrayList(begunCalls)
        all.addAll(textCalls)
        for (other in all) {
            if (other.emitted || other === call) {
                if (!ids.add(other.id)) throw java.io.IOException("Qoder 工具 id 重复")
                active.add(
                    JsonObject().apply {
                        add("function", JsonObject().apply { addProperty("name", other.name) })
                    },
                )
            }
        }
        checkToolChoice(active)
        var end = call.args.length
        // 别把代理对切成两半：等下一个增量补上低代理再发
        if (end > 0 && Character.isHighSurrogate(call.args[end - 1])) end--
        if (end < call.sentArgs) throw java.io.IOException("Qoder 工具参数被改写")
        val chunkArgs = call.args.substring(call.sentArgs, end)
        val function = JsonObject().apply { addProperty("arguments", chunkArgs) }
        val part = JsonObject().apply {
            addProperty("index", call.outputIndex)
            add("function", function)
        }
        if (!call.emitted) {
            part.addProperty("id", call.id)
            part.addProperty("type", "function")
            function.addProperty("name", call.name)
            call.emitted = true
        } else if (chunkArgs.isEmpty()) {
            return
        }
        call.sentArgs = end
        business = true
        emit(
            out,
            chunkOf(
                JsonObject().apply { add("tool_calls", JsonArray().apply { add(part) }) },
                null,
            ),
        )
    }

    /** 文本工具解析出的内容：正文照发，调用转成 tool_calls。 */
    private fun textPieces(pieces: List<QoderTextTools.Piece>, out: java.io.ByteArrayOutputStream) {
        for (piece in pieces) {
            val text = piece.text
            if (!text.isNullOrEmpty()) {
                business = true
                emit(out, chunkOf(JsonObject().apply { addProperty("content", text) }, null))
            }
            val parsed = piece.call ?: continue
            if (calls.isNotEmpty()) throw java.io.IOException("Qoder 工具编码混用")
            if (textCalls.size >= MAX_TOOL_CALLS) throw java.io.IOException("Qoder 工具调用过多")
            val call = Call()
            call.id = "call_" + UUID.randomUUID().toString().replace("-", "")
            call.name = parsed.stringOrNull("name").orEmpty()
            val args = parsed.stringOrNull("args").orEmpty()
            toolBytes += args.toByteArray(Charsets.UTF_8).size
            if (toolBytes > TOOL_LIMIT) throw java.io.IOException("Qoder 工具参数过大")
            call.args.append(args)
            if (runCatching { JsonParser.parseString(args).asJsonObject }.getOrNull() == null) {
                throw java.io.IOException("Qoder 文本工具参数不是合法 JSON 对象")
            }
            call.outputIndex = nextToolIndex++
            textCalls.add(call)
            forwardTool(call, out)
        }
    }

    private fun declared(name: String): Boolean {
        val tools = originalBody.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        for (element in tools) {
            val function = element.asObjectOrNull()?.objOrNull("function") ?: continue
            if (function.stringOrNull("name").orEmpty() == name) return true
        }
        return false
    }

    /** 客户端 `tool_choice` 的约束：none 不许有调用，required 必须有，点名只能点那一个。 */
    private fun checkToolChoice(result: JsonArray) {
        val choice = originalBody.get("tool_choice") ?: return
        val choiceText = if (choice.isJsonPrimitive) runCatching { choice.asString }.getOrDefault("") else ""
        if (choiceText == "none" && result.size() > 0) throw java.io.IOException("Qoder 违反了 tool_choice=none")
        if (choiceText == "required" && result.size() == 0) throw java.io.IOException("Qoder 没有给出 required 的工具调用")
        var selected = ""
        if (choice.isJsonObject) {
            val select = choice.asJsonObject
            selected = select.objOrNull("function")?.stringOrNull("name").orEmpty()
                .ifEmpty { select.stringOrNull("name").orEmpty() }
        } else if (choiceText.isNotEmpty() && choiceText != "auto" && choiceText != "none" && choiceText != "required" && choiceText != "any") {
            selected = choiceText.trim()
        }
        if (selected.isNotEmpty()) {
            if (result.size() == 0) throw java.io.IOException("Qoder 没有给出点名的工具调用")
            for (element in result) {
                val name = element.asObjectOrNull()?.objOrNull("function")?.stringOrNull("name").orEmpty()
                if (name != selected) throw java.io.IOException("Qoder 调用了不是点名要求的工具")
            }
        }
        if (originalBody.get("parallel_tool_calls")?.let { it.isJsonPrimitive && !it.asBoolean } == true && result.size() > 1) {
            throw java.io.IOException("Qoder 在禁用并行时返回了多个工具调用")
        }
    }

    // ------------------------------------------------------------------ 收尾

    private fun finishStream(out: java.io.ByteArrayOutputStream) {
        if (terminal) return
        if (!finishSeen) throw java.io.IOException("Qoder 流缺少 finish_reason")
        // 文本工具解析器里可能还有尾巴
        if (!textFlushed) {
            textFlushed = true
            if (allowTextTools) textPieces(textTools.flush(), out)
        }
        val result = JsonArray()
        val ids = HashSet<String>()
        var index = 0
        val all = ArrayList<Call>()
        var droppedNameless = 0
        for (call in begunCalls) {
            // 上游偶尔在流尾塞一个没名字的残缺原生调用：整轮有正常输出时丢掉它，
            // 整轮什么都没有时让它掉进下面的「空回答」判定
            if (!call.emitted && !call.evicted && call.name.trim().isEmpty()) {
                droppedNameless++
                continue
            }
            all.add(call)
        }
        if (droppedNameless > 0 && !business && all.isEmpty() && textCalls.isEmpty()) {
            throw java.io.IOException("Qoder 的原生工具调用没有名字")
        }
        all.sortBy { it.outputIndex }
        all.addAll(textCalls)
        for (call in all) {
            if (call.id.trim().isEmpty() || !ids.add(call.id) || call.name.trim().isEmpty() || !declared(call.name)) {
                throw java.io.IOException("Qoder 工具调用身份不合法或工具未声明")
            }
            if (runCatching { JsonParser.parseString(call.args.toString()) }.getOrNull() == null) {
                throw java.io.IOException("Qoder 工具参数不合法")
            }
            result.add(
                JsonObject().apply {
                    addProperty("index", index++)
                    addProperty("id", call.id)
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", call.name)
                        addProperty("arguments", call.args.toString())
                    })
                },
            )
        }
        checkToolChoice(result)
        if (finish == "tool_calls" && result.size() == 0) {
            if (droppedNameless > 0 && business) finish = "stop" else throw java.io.IOException("Qoder 缺少工具调用")
        }
        if (result.size() > 0 && finish == "length") throw java.io.IOException("Qoder 工具调用被截断")
        if (finish != "stop" && finish != "length" && finish != "tool_calls" && finish != "content_filter") {
            finish = "stop"
        }
        // 只补发还没发出去的那截（Unicode 尾巴），不重复整批
        for (call in all) forwardTool(call, out)
        if (!business) throw java.io.IOException("Qoder 返回了空回答")
        val reason = if (result.size() > 0) "tool_calls" else finish
        val last = chunkOf(JsonObject(), reason)
        usage?.let { last.add("usage", it) }
        emit(out, last)
        out.write(SSE_DONE.toByteArray(Charsets.UTF_8))
        terminal = true
    }

    private fun chunkOf(delta: JsonObject, reason: String?): JsonObject {
        val choice = JsonObject().apply {
            addProperty("index", 0)
            add("delta", delta)
            if (reason == null) add("finish_reason", com.google.gson.JsonNull.INSTANCE)
            else addProperty("finish_reason", reason)
        }
        return JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", requestedModel)
            add("choices", JsonArray().apply { add(choice) })
        }
    }

    private fun emit(out: java.io.ByteArrayOutputStream, chunk: JsonObject) {
        val bytes = ("data: $chunk\n\n").toByteArray(Charsets.UTF_8)
        if (out.size() + bytes.size > TOTAL_LIMIT) throw java.io.IOException("Qoder 输出过大")
        out.write(bytes)
    }
}

/**
 * 流内拒绝。
 *
 * 继承 [java.io.IOException]，这样上层「读流失败」的既有处理不用改一行；
 * 额外带上分类结果，让 provider 能把它翻成 [io.synapse.core.provider.UpstreamError]。
 */
internal class QoderStreamFailure(val refusal: QoderFailure.Refusal) : java.io.IOException(refusal.message)
