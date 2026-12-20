package io.synapse.core.provider.qoder

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * 从**正文文本**里解析工具调用。
 *
 * ## 为什么需要它
 *
 * Qoder 的某些模型（尤其带 agent 提示词的老模型）不按 OpenAI 的 `tool_calls` 增量下发，
 * 而是把调用**当成正文文本**吐出来：
 *
 * ```text
 * <tool_call>{"name":"read","arguments":{"path":"a.txt"}}</tool_call>
 * <function=read><parameter name="path">a.txt</parameter></function>
 * <invoke name="read"><antml:parameter name="path">a.txt</antml:parameter></invoke>
 * <function_calls>...多个 invoke...</function_calls>
 * ```
 *
 * 直接把这些字节转给客户端，客户端只会看到一段「模型在自言自语」的文本，工具永远不被调用。
 * 所以必须在流里认出这些标记，翻译成正常的 `tool_calls` 增量。
 *
 * ## 三条铁律
 *
 * 1. **代码块里不解析**：模型在解释「`<tool_call>` 这种格式」时，那是**正文**。
 *    所以要先跟踪 markdown 的围栏（```）与行内反引号，处在代码里时一律当文本输出。
 * 2. **fail-closed**：标记开了没关、参数不是合法 JSON、工具名没声明过 —— 一律判错。
 *    猜一个结果比报错更糟：客户端会拿一个假参数去执行真实操作。
 * 3. **增量友好**：标记可能被切成几段到达（`<tool_` + `call>`），没凑齐就缓冲等待，
 *    不能把半截标记当正文吐出去（那样用户会看到一堆碎片）。
 */
internal class QoderTextTools(private val tools: JsonArray?) {

    /** 一块输出：要么是文本，要么是一次调用。 */
    class Piece(val text: String?, val call: JsonObject?)

    private companion object {
        const val LIMIT = 4 * 1024 * 1024

        val MARKS = listOf(
            "<tool_call>",
            "<tool_use>",
            "<function=",
            "<invoke ",
            "<antml:invoke ",
            "<function_calls>",
            "<antml:function_calls>",
        )

        val OPEN = Regex("^<(?:function=([^\\s<>]+)\\s*|(?:antml:)?invoke\\s+name\\s*=\\s*\"([^\"<>]+)\"\\s*)>")
        val PARAM = Regex("<(?:antml:)?parameter(?:\\s+name\\s*=\\s*\"([^\"<>]+)\"|=([^\\s<>]+))\\s*>")
    }

    private val declared = tools ?: JsonArray()
    private val pending = StringBuilder()
    private var fence = false
    private var inline = false
    private var failed = false
    private var ended = false
    private var ticks = 0
    private var wrapper: String? = null

    /** 喂一段正文，返回可以立刻输出的内容。 */
    fun feed(input: String?): List<Piece> {
        if (failed || ended) throw IllegalStateException("文本工具解析器已关闭")
        if (input != null) pending.append(input)
        return process(end = false)
    }

    /**
     * 冲刷当前缓冲但**不结束**整个流。
     *
     * 原生 `tool_calls` 到达前先调用它：把已经攒够的正文吐出去，别让用户干等。
     */
    fun checkpoint(): List<Piece> {
        if (failed || ended) throw IllegalStateException("文本工具解析器已关闭")
        return process(end = true)
    }

    /** 流结束：把剩下的全部处理完。 */
    fun flush(): List<Piece> {
        if (failed || ended) throw IllegalStateException("文本工具解析器已关闭")
        ended = true
        return process(end = true)
    }

    private fun error(message: String): IllegalStateException {
        failed = true
        return IllegalStateException(message)
    }

    private fun bound(text: String) {
        if (text.length > LIMIT || text.toByteArray(Charsets.UTF_8).size > LIMIT) {
            throw error("文本工具调用超过上限")
        }
    }

    /** 反引号计数结算：3 个切围栏，1 个切行内代码。 */
    private fun tickFinish() {
        if (ticks >= 3) {
            fence = !fence
            inline = false
        } else if ((ticks and 1) != 0 && !fence) {
            inline = !inline
        }
        ticks = 0
    }

    private fun emit(out: MutableList<Piece>, text: String) {
        if (text.isEmpty()) return
        out.add(Piece(text, null))
        for (c in text) {
            if (c == '`') {
                ticks++
            } else {
                tickFinish()
                if (c == '\n' && !fence) inline = false
            }
        }
    }

    /** 查工具定义（允许 `{type:function,function:{...}}` 与裸 `{name:...}` 两种形状）。 */
    private fun schema(name: String): JsonObject? {
        for (element in declared) {
            val tool = element.asObjectOrNull() ?: continue
            val function = tool.objOrNull("function") ?: tool
            if (function.stringOrNull("name").orEmpty() == name) return function
        }
        return null
    }

    private fun makeCall(name: String?, args: JsonObject): JsonObject {
        val tool = name?.trim().orEmpty()
        if (tool.isEmpty() || schema(tool) == null) throw error("未声明的文本工具：$tool")
        val text = args.toString()
        bound(text)
        return JsonObject().apply {
            addProperty("name", tool)
            addProperty("args", text)
        }
    }

    private fun strict(text: String): com.google.gson.JsonElement {
        bound(text)
        return runCatching { JsonParser.parseString(text) }.getOrNull()
            ?: throw error("文本工具调用里的 JSON 不合法")
    }

    private fun parseJson(body: String): JsonObject {
        val parsed = strict(body.trim())
        if (!parsed.isJsonObject) throw error("工具调用必须是一个对象")
        val obj = parsed.asJsonObject
        val name = obj.stringOrNull("name").orEmpty()
        val args = obj.objOrNull("arguments") ?: throw error("工具调用必须带 name 与对象型 arguments")
        return makeCall(name, args)
    }

    private fun parseXml(all: String, wrapped: Boolean): JsonObject {
        bound(all)
        val match = OPEN.find(all) ?: throw error("XML 工具调用开头不合法")
        val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
        val tool = schema(name) ?: throw error("未声明的文本工具：$name")
        val close = if (match.groupValues[1].isNotEmpty()) {
            "</function>"
        } else if (all.startsWith("<antml:")) {
            "</antml:invoke>"
        } else {
            "</invoke>"
        }
        if (!all.endsWith(close)) throw error("XML 工具调用没有闭合")
        val body = all.substring(match.range.last + 1, all.length - close.length)
        val args = JsonObject()
        val properties = tool.objOrNull("parameters")?.objOrNull("properties")
        var pos = 0
        while (pos < body.length) {
            val param = PARAM.find(body, pos) ?: run {
                if (body.substring(pos).trim().isNotEmpty()) throw error("XML 参数不合法")
                return makeCall(name, args)
            }
            if (body.substring(pos, param.range.first).trim().isNotEmpty()) throw error("XML 参数不合法")
            val key = param.groupValues[1].ifEmpty { param.groupValues[2] }
            if (args.has(key)) throw error("XML 参数重复：$key")
            val end = if (param.value.startsWith("<antml:")) "</antml:parameter>" else "</parameter>"
            val at = body.indexOf(end, param.range.last + 1)
            if (at < 0) throw error("XML 参数没有闭合：$key")
            var value = body.substring(param.range.last + 1, at)
            if (value.startsWith("\r\n")) value = value.substring(2) else if (value.startsWith("\n")) value = value.substring(1)
            if (value.endsWith("\r\n")) value = value.dropLast(2) else if (value.endsWith("\n")) value = value.dropLast(1)
            if (wrapped) value = value.trim()
            val type = properties?.objOrNull(key)?.stringOrNull("type").orEmpty()
            val parsed: com.google.gson.JsonElement = if (type.isEmpty() || type == "string") {
                com.google.gson.JsonPrimitive(value)
            } else {
                val element = strict(value.trim())
                val ok = when (type) {
                    "object" -> element.isJsonObject
                    "array" -> element.isJsonArray
                    "boolean" -> element.isJsonPrimitive && element.asJsonPrimitive.isBoolean
                    "number" -> element.isJsonPrimitive && element.asJsonPrimitive.isNumber
                    "integer" -> element.isJsonPrimitive && element.asJsonPrimitive.isNumber &&
                        element.asDouble == Math.rint(element.asDouble)
                    "null" -> element.isJsonNull
                    else -> true
                }
                if (!ok) throw error("XML 参数与声明类型不符：$key")
                element
            }
            args.add(key, parsed)
            pos = at + end.length
        }
        strict(args.toString())
        return makeCall(name, args)
    }

    /** 找 `</tool_call>`，跳过 JSON 字符串里的同名文本。 */
    private fun jsonClose(text: String, close: String): Int {
        var quote = false
        var escape = false
        for (i in text.indices) {
            val c = text[i]
            if (quote) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == '"') quote = false
            } else {
                if (c == '"') {
                    quote = true
                } else if (text.startsWith(close, i)) {
                    return i
                }
            }
        }
        return -1
    }

    private fun process(end: Boolean): List<Piece> {
        val out = ArrayList<Piece>()
        while (pending.isNotEmpty()) {
            val text = pending.toString()
            val current = wrapper
            if (current != null && text[0] == '<') {
                if (text.startsWith(current)) {
                    pending.delete(0, current.length)
                    wrapper = null
                    continue
                }
                if (current.startsWith(text) && !end) break
            }
            val at = text.indexOf('<')
            if (at < 0) {
                emit(out, text)
                pending.setLength(0)
                break
            }
            if (at > 0) {
                emit(out, text.substring(0, at))
                pending.delete(0, at)
                continue
            }
            tickFinish()
            if (fence || inline) {
                // 代码块里出现的标记是正文，不是调用
                emit(out, "<")
                pending.deleteCharAt(0)
                continue
            }
            var mark: String? = null
            var partial = false
            for (candidate in MARKS) {
                if (text.startsWith(candidate)) {
                    mark = candidate
                    break
                }
                if (candidate.startsWith(text)) partial = true
            }
            if (mark == null) {
                if (partial && !end) break
                if (partial && end && text.length > 1) throw error("文本工具标记被截断")
                // 长得像标记但写坏了：宁可报错，也不要把半截标记漏给用户
                if (text.startsWith("<invoke") || text.startsWith("<antml:invoke") ||
                    text.startsWith("<function=") || text.startsWith("<tool_call") ||
                    text.startsWith("<tool_use")
                ) {
                    throw error("文本工具标记不合法")
                }
                emit(out, "<")
                pending.deleteCharAt(0)
                continue
            }
            if (mark == "<tool_use>") throw error("不支持 tool_use 这种文本包装")
            if (mark.endsWith("function_calls>")) {
                if (wrapper != null) throw error("文本工具包装嵌套")
                wrapper = if (mark.startsWith("<antml:")) "</antml:function_calls>" else "</function_calls>"
                pending.delete(0, mark.length)
                continue
            }
            if (mark == "<tool_call>") {
                val rest = text.substring(mark.length)
                val close = "</tool_call>"
                val j = jsonClose(rest, close)
                if (j < 0) {
                    bound(rest)
                    if (end) throw error("tool_call 没有闭合")
                    break
                }
                val body = rest.substring(0, j).trim()
                val call = when {
                    body.startsWith("{") -> parseJson(body)
                    body.startsWith("<function=") -> parseXml(body, wrapped = true)
                    else -> throw error("无法解析的 tool_call")
                }
                out.add(Piece(null, call))
                pending.delete(0, mark.length + j + close.length)
                continue
            }
            val open = OPEN.find(text)
            if (open == null) {
                bound(text)
                if (!end && !text.contains('>')) break
                throw error("XML 工具调用开头不合法")
            }
            val close = when {
                mark == "<function=" -> "</function>"
                mark.startsWith("<antml:") -> "</antml:invoke>"
                else -> "</invoke>"
            }
            val j = text.indexOf(close, open.range.last + 1)
            if (j < 0) {
                bound(text)
                if (end) throw error("XML 工具调用没有闭合")
                break
            }
            val n = j + close.length
            out.add(Piece(null, parseXml(text.substring(0, n), wrapped = false)))
            pending.delete(0, n)
        }
        val current = wrapper
        if (current != null && pending.isNotEmpty() && pending.toString() == current) {
            pending.setLength(0)
            wrapper = null
        }
        if (end && wrapper != null) throw error("function_calls 包装没有闭合")
        return out
    }
}
