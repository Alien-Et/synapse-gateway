package io.synapse.core.provider.meoo

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * 一次归一化之后的工具调用：名字 + 参数（已是 JSON 文本）。
 */
internal data class RoutedCall(val name: String, val arguments: String)

/**
 * 分流结果：`text` 是应该当作正文显示的部分，`calls` 是要执行的工具调用。
 *
 * 关键点：**文本不再只有「JSON 之前那句话」**。模型常常写成
 * 「我先读一下文件 {\"tool_calls\":…} 读完再改」，JSON 后面的说明同样属于正文，
 * 早先直接丢掉了，用户只看到半句。
 */
internal data class RoutedContent(val text: String, val calls: List<RoutedCall>) {
    val hasCalls: Boolean get() = calls.isNotEmpty()
}

/**
 * 无状态模型输出 → 正文 + 工具调用 的分流器。
 *
 * 定位：**模型不需要懂「怎么用工具」**。它只管把内容写出来，调用可能长成十几种样子；
 * 识别、去噪、归一成 OpenAI `tool_calls` 全部由网关这一层做。
 *
 * 认得的形态：
 *  - `{"tool_calls":[{"name":"x","arguments":{…}}]}`（约定格式）
 *  - OpenAI 形状 `{"tool_calls":[{"type":"function","function":{"name":"x","arguments":"{…}"}}]}`，
 *    arguments 是**字符串**
 *  - 单个调用 `{"name":"x","arguments":{…}}` / `{"tool":"x","parameters":{…}}`
 *  - `<tool_calls>…</tool_calls>` 标签（内外都行，里面可以是数组或对象）
 *  - ```json 围栏、前后废话、同一段重复吐两遍
 *  - 流被截断，末尾少 `}` / `]`
 *  - 函数调用式文本：`workspace_read_file({"path":"/a"})`、`workspace_shell(command="ls", timeoutMs=30)`
 *  - 上面几种混在一段文字里（一次分流全部，按出现顺序拼回正文）
 *
 * [allowedTools] 非空时，名字不在名单里的调用一律不认（防模型幻觉出乱名字，也防正文
 * 里的普通 JSON 被误执行）。为空表示不限 —— 只给没有工具清单的场景（如非流式聚合）兜底用。
 */
internal fun routeMeooContent(
    content: String,
    allowedTools: Collection<String> = emptyList(),
): RoutedContent {
    if (content.isBlank()) return RoutedContent("", emptyList())
    val spans = collectSpans(content, allowedTools)
    if (spans.isEmpty()) return RoutedContent(scrubFabricatedLines(content), emptyList())

    val calls = LinkedHashMap<String, JsonObject>()
    for (span in spans) {
        for (call in span.calls) {
            val fn = call.objOrNull("function") ?: continue
            val name = fn.stringOrNull("name").orEmpty()
            val args = fn.stringOrNull("arguments").orEmpty()
            calls.putIfAbsent("$name|$args", call)
        }
    }

    // 把调用块从正文里挖掉，剩下的按原顺序拼回去
    val sb = StringBuilder(content.length)
    var cursor = 0
    for (span in spans) {
        if (span.start > cursor) sb.append(content, cursor, span.start)
        cursor = maxOf(cursor, span.end)
    }
    if (cursor < content.length) sb.append(content, cursor, content.length)

    return RoutedContent(
        text = tidyRoutedText(sb.toString()),
        calls = calls.values.map {
            val fn = it.objOrNull("function")!!
            RoutedCall(
                name = fn.stringOrNull("name").orEmpty(),
                arguments = fn.stringOrNull("arguments").orEmpty().ifBlank { "{}" },
            )
        },
    )
}

/** 兼容旧调用点：只要调用列表。 */
internal fun extractMeooToolCalls(content: String): JsonArray? =
    extractMeooToolRequest(content)?.calls

/** 兼容旧调用点：调用列表 + 正文（正文 = 分流后剩下的全部文字）。 */
internal fun extractMeooToolRequest(
    content: String,
    allowedTools: Collection<String> = emptyList(),
): MeooToolExtraction? {
    val routed = routeMeooContent(content, allowedTools)
    if (!routed.hasCalls) return null
    val arr = JsonArray()
    routed.calls.forEach { call ->
        arr.add(
            JsonObject().apply {
                addProperty("id", newCallId())
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", call.name)
                    addProperty("arguments", call.arguments)
                })
            },
        )
    }
    return MeooToolExtraction(arr, routed.text)
}

/** 旧结构：调用数组 + 正文。 */
internal data class MeooToolExtraction(val calls: JsonArray, val preamble: String)

/** 从 OpenAI `tools[]` 里取工具名，分流时用来收紧白名单。 */
internal fun meooToolNames(tools: JsonArray?): List<String> {
    if (tools == null) return emptyList()
    val out = LinkedHashSet<String>()
    for (element in tools) {
        val obj = element.asObjectOrNull() ?: continue
        val fn = obj.objOrNull("function") ?: obj
        fn.stringOrNull("name")?.takeIf { it.isNotBlank() }?.let { out.add(it) }
    }
    return out.toList()
}

// ---------------------------------------------------------------- 扫描

/** 一段被识别成「工具调用」的原文区间。 */
private class CallSpan(val start: Int, val end: Int, val calls: List<JsonObject>)

private fun collectSpans(content: String, allowed: Collection<String>): List<CallSpan> {
    val found = ArrayList<CallSpan>()

    fun accepted(call: JsonObject): Boolean {
        if (allowed.isEmpty()) return true
        val name = call.objOrNull("function")?.stringOrNull("name").orEmpty()
        return name in allowed
    }

    // ① 全文所有配平的 JSON 对象（不只第一个）
    val scan = scanJsonObjects(content)
    for (span in scan.spans) {
        val obj = runCatching {
            JsonParser.parseString(content.substring(span.first, span.last + 1)).asJsonObject
        }.getOrNull() ?: continue
        val calls = callsInJson(obj)?.filter { accepted(it) }.orEmpty()
        if (calls.isNotEmpty()) found += CallSpan(span.first, span.last + 1, calls)
    }

    // ② 末尾没闭合（流被截断）：补 `}`/`]` 组合再试
    if (found.isEmpty() && scan.unclosedStart >= 0) {
        // 修复前先去掉尾部的 ``` 围栏/空白：模型经常在 JSON 后面跟 ```json ... ```，
        // 不剥掉的话 tail+"}" 会变成 `...}\n```}`，JSON 解析直接失败。
        val rawTail = content.substring(scan.unclosedStart).trimEnd()
        val tail = when {
            rawTail.endsWith("```") -> rawTail.dropLast(3).trimEnd()
            rawTail.endsWith("`") -> rawTail.dropLast(1).trimEnd()
            else -> rawTail
        }
        for (suffix in closingVariants(4)) {
            val obj = runCatching {
                JsonParser.parseString(tail + suffix).asJsonObject
            }.getOrNull() ?: continue
            val calls = callsInJson(obj)?.filter { accepted(it) }.orEmpty()
            if (calls.isNotEmpty()) {
                found += CallSpan(scan.unclosedStart, content.length, calls)
                break
            }
        }
    }

    // ③ <tool_calls>…</tool_calls> 标签
    val tagStart = content.indexOf("<tool_calls>")
    if (tagStart >= 0) {
        val tagEnd = content.indexOf("</tool_calls>", tagStart)
        val bodyEnd = if (tagEnd >= 0) tagEnd else content.length
        val inner = content.substring(tagStart + "<tool_calls>".length, bodyEnd).trim()
        val calls = callsFromLooseText(inner)?.filter { accepted(it) }.orEmpty()
        if (calls.isNotEmpty()) {
            val end = if (tagEnd >= 0) tagEnd + "</tool_calls>".length else content.length
            found += CallSpan(tagStart, end, calls)
        }
    }

    // ④ 函数调用式文本（必须有白名单才认，否则正文里随便一个 foo(...) 都会中招）
    if (allowed.isNotEmpty()) {
        found += textStyleCalls(content, allowed)
    }

    return mergeSpans(found)
}

/** 按起点排序并丢掉重叠区间（同一个调用可能同时被 JSON 与文本式规则命中）。 */
private fun mergeSpans(spans: List<CallSpan>): List<CallSpan> {
    val sorted = spans.sortedBy { it.start }
    val out = ArrayList<CallSpan>(sorted.size)
    for (span in sorted) {
        val last = out.lastOrNull()
        if (last != null && span.start < last.end) {
            // 完全被包住的忽略；部分重叠就只保留前一个的位置，调用合到一起
            if (span.end <= last.end) {
                val merged = last.calls + span.calls
                out[out.lastIndex] = CallSpan(last.start, last.end, merged)
            } else {
                val merged = last.calls + span.calls
                out[out.lastIndex] = CallSpan(last.start, span.end, merged)
            }
            continue
        }
        out += span
    }
    return out
}

private class JsonScan(val spans: List<IntRange>, val unclosedStart: Int)

private fun scanJsonObjects(text: String): JsonScan {
    val spans = ArrayList<IntRange>()
    var unclosed = -1
    var i = 0
    while (i < text.length) {
        if (text[i] != '{') {
            i++
            continue
        }
        val start = i
        var depth = 0
        var inString = false
        var escaped = false
        var j = i
        var closed = false
        while (j < text.length) {
            val c = text[j]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            spans += start..j
                            closed = true
                            break
                        }
                    }
                }
            }
            j++
        }
        if (!closed) unclosed = start
        i = j + 1
    }
    return JsonScan(spans, unclosed)
}

/** `}` 和 `]` 的所有短组合，短的在前（补截断 JSON 用）。 */
private fun closingVariants(maxLen: Int): List<String> {
    val out = ArrayList<String>()
    fun walk(prefix: String) {
        if (prefix.isNotEmpty()) out += prefix
        if (prefix.length >= maxLen) return
        walk(prefix + "}")
        walk(prefix + "]")
    }
    walk("")
    return out
}

// ---------------------------------------------------------------- 识别

/** 从一个 JSON 对象里读出调用列表；不是调用就返回 null。 */
private fun callsInJson(obj: JsonObject): List<JsonObject>? {
    val node = obj.get("tool_calls") ?: obj.get("toolCalls") ?: obj.get("tool_call") ?: obj.get("calls")
    if (node != null && !node.isJsonNull) {
        val arr = when {
            node.isJsonArray -> node.asJsonArray
            node.isJsonObject -> JsonArray().apply { add(node) }
            node.isJsonPrimitive && node.asJsonPrimitive.isString -> parseJsonArray(node.asString)
            else -> null
        }
        val out = ArrayList<JsonObject>()
        if (arr != null) {
            for (element in arr) {
                element.asObjectOrNull()?.let { callOf(it, lenient = true) }?.let { out.add(it) }
            }
        }
        if (out.isNotEmpty()) return out
    }
    // 单个调用：必须有 name/tool 且有参数键，否则正文里 {"name":"张三","age":3} 也会被误判
    val wrapped = obj.objOrNull("function")?.let { fn ->
        if (fn.stringOrNull("name").isNullOrBlank()) null else obj
    }
    val single = wrapped ?: obj.takeIf { hasArgKey(it) }
    return single?.let { callOf(it, lenient = false) }?.let { listOf(it) }
}

private fun hasArgKey(obj: JsonObject): Boolean =
    listOf("arguments", "parameters", "args", "params", "input").any { obj.has(it) } &&
        listOf("name", "tool", "tool_name", "toolName", "action")
            .any { !obj.stringOrNull(it).isNullOrBlank() }

private fun callOf(o: JsonObject, lenient: Boolean): JsonObject? {
    val fn = o.objOrNull("function")
    val name = listOf("name", "tool", "tool_name", "toolName", "action")
        .firstNotNullOfOrNull { key -> o.stringOrNull(key)?.takeIf { it.isNotBlank() } }
        ?: fn?.stringOrNull("name")?.takeIf { it.isNotBlank() }
        ?: return null
    if (!lenient && fn == null && !hasArgKey(o)) return null
    val raw = o.get("arguments") ?: o.get("parameters") ?: o.get("args")
        ?: o.get("params") ?: o.get("input") ?: fn?.get("arguments")
    return JsonObject().apply {
        addProperty("id", newCallId())
        addProperty("type", "function")
        add("function", JsonObject().apply {
            addProperty("name", name)
            addProperty("arguments", argumentsText(raw))
        })
    }
}

/** 参数可能是对象，也可能是 **字符串形式的 JSON**（OpenAI 就是这么传的）。 */
private fun argumentsText(raw: JsonElement?): String {
    if (raw == null || raw.isJsonNull) return "{}"
    if (raw.isJsonObject) return raw.toString()
    if (raw.isJsonPrimitive && raw.asJsonPrimitive.isString) {
        val text = raw.asString.trim()
        if (text.isEmpty()) return "{}"
        val parsed = runCatching { JsonParser.parseString(text) }.getOrNull()
        if (parsed != null && parsed.isJsonObject) return parsed.toString()
        return JsonObject().apply { addProperty("_raw", text) }.toString()
    }
    return "{}"
}

private fun newCallId(): String =
    "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24)

/** 标签体里可能直接是数组或对象。 */
private fun callsFromLooseText(text: String): List<JsonObject>? {
    if (text.isBlank()) return null
    parseJsonArray(text.trim())?.let { arr ->
        val out = arr.mapNotNull { it.asObjectOrNull()?.let { o -> callOf(o, lenient = true) } }
        if (out.isNotEmpty()) return out
    }
    val obj = runCatching { JsonParser.parseString(text.trim()).asJsonObject }.getOrNull()
    if (obj != null) callsInJson(obj)?.let { return it }
    // 内部还是一堆文字：按 JSON 对象扫一遍
    val out = ArrayList<JsonObject>()
    for (span in scanJsonObjects(text).spans) {
        val each = runCatching {
            JsonParser.parseString(text.substring(span.first, span.last + 1)).asJsonObject
        }.getOrNull() ?: continue
        callsInJson(each)?.let { out.addAll(it) }
    }
    return out.ifEmpty { null }
}

private fun parseJsonArray(text: String): JsonArray? = runCatching {
    JsonParser.parseString(text).asJsonArray
}.getOrNull()

/**
 * `name({...})` / `name(key="v", n=3)` 两种文本式调用。
 *
 * 注意：这里**不能用 lookbehind**（`(?<![A-Za-z0-9_.])`）。Android 的 ICU 正则在真机上
 * 会对它抛 `PatternSyntaxException`（JVM 单测却正常），而 `LineTransformStream` 会把
 * 解析异常静默吞掉 —— 表现就是「上游给了几百 KB，客户端却说没有返回任何内容」。
 * 现在改成匹配完再手工检查前一个字符。
 */
private fun textStyleCalls(text: String, allowed: Collection<String>): List<CallSpan> {
    val out = ArrayList<CallSpan>()
    val brace = safeRegex("""([A-Za-z_][A-Za-z0-9_.]*)\s*\(\s*(\{.*?})\s*\)""") ?: return out
    for (m in brace.findAll(text)) {
        if (isNameCharBefore(text, m.range.first)) continue
        val name = m.groupValues[1].substringAfterLast('.')
        if (name !in allowed) continue
        val args = runCatching { JsonParser.parseString(m.groupValues[2]).asJsonObject }.getOrNull()
            ?: continue
        val call = callOf(
            JsonObject().apply {
                addProperty("name", name)
                add("arguments", args)
            },
            lenient = true,
        ) ?: continue
        out += CallSpan(m.range.first, m.range.last + 1, listOf(call))
    }
    if (out.isNotEmpty()) return out
    val kwargs = safeRegex("""([A-Za-z_][A-Za-z0-9_.]*)\s*\(([^()]*)\)""") ?: return out
    for (m in kwargs.findAll(text)) {
        if (isNameCharBefore(text, m.range.first)) continue
        val name = m.groupValues[1].substringAfterLast('.')
        if (name !in allowed) continue
        val args = parseKwargs(m.groupValues[2]) ?: continue
        val call = callOf(
            JsonObject().apply {
                addProperty("name", name)
                add("arguments", args)
            },
            lenient = true,
        ) ?: continue
        out += CallSpan(m.range.first, m.range.last + 1, listOf(call))
    }
    return out
}

/** 正则编译失败（不同平台的语法差异）时不能把整轮回答搞挂。 */
private fun safeRegex(pattern: String): Regex? = runCatching { Regex(pattern) }.getOrNull()

/** 调用名前一个字符是标识符组成部分 → 说明这是 `abc workspace_read_file(...)` 的尾串，不认。 */
private fun isNameCharBefore(text: String, index: Int): Boolean {
    if (index <= 0) return false
    val c = text[index - 1]
    return c.isLetterOrDigit() || c == '_' || c == '.'
}

/** `key="v", n=3` → JSON 对象。值按 JSON 解析，失败就当字符串。 */
private fun parseKwargs(raw: String): JsonObject? {
    val text = raw.trim()
    if (text.isEmpty()) return JsonObject()
    val out = JsonObject()
    var i = 0
    while (i < text.length) {
        while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
        val keyStart = i
        while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
        if (i == keyStart) return out.takeIf { it.size() > 0 }
        val key = text.substring(keyStart, i)
        while (i < text.length && (text[i].isWhitespace() || text[i] == '=')) i++
        val valueStart = i
        var inString = false
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else if (c == '"') {
                inString = true
            } else if (c == ',') {
                break
            }
            i++
        }
        val valueText = text.substring(valueStart, i).trim().trim('"', '\'')
        val parsed = runCatching { JsonParser.parseString(valueText) }.getOrNull()
        if (parsed != null && (parsed.isJsonPrimitive || parsed.isJsonObject || parsed.isJsonArray)) {
            out.add(key, parsed)
        } else {
            out.addProperty(key, valueText)
        }
    }
    return out.takeIf { it.size() > 0 }
}

// ---------------------------------------------------------------- 文本修边

/**
 * 模型有时会**复述**工具返回（我们的 prompt 里工具返回带标签，它照着写）：
 * `工具结果：{"path":"/workspace/a.html","text":"<整份文件>"}`。
 * 这不是回答、也不是调用，只是把几十 KB 文件又贴了一遍，所以整行丢掉。
 * 只丢「有标签 + 像 JSON」的，短句「工具结果：写入成功」照常保留。
 */
/** 只丢掉「复述工具返回」的行，其它字符一个不动（没有调用时走这条路）。 */
private fun scrubFabricatedLines(text: String): String {
    if (!text.contains("工具结果") && !text.contains("工具返回") && !text.contains("tool_result")) return text
    return text.lines()
        .filterNot { looksLikeFabricatedToolResult(it.trim()) }
        .joinToString("\n")
}

private fun looksLikeFabricatedToolResult(line: String): Boolean {
    // 模型会把我们 prompt 里的标签一起抄出来（「【系统注入｜工具返回…】」也照抄过），
    // 所以标签名单要跟着 prompt 的措辞一起维护。这几类是纯系统标记，出现即为复述。
    val hard = listOf("【系统注入", "【资料 #", "【工具返回", "【参考资料")
    if (hard.any { line.startsWith(it) }) return true
    // 这几类是“可能的正常表述”，只有跟着一大段 JSON 时才算复述
    val soft = listOf("工具结果：", "工具结果:", "工具返回：", "工具返回:", "tool_result:", "tool_result：")
    if (soft.any { line.startsWith(it) }) return line.contains('{') || line.contains("\"path\"")
    // 或者干脆就是参数 JSON 开头的一整坨（整份文件）
    return line.length > 200 && (line.startsWith("{\"path\"") || line.contains("\"text\":\""))
}

/**
 * 把挖掉调用之后剩下的文字整理成人能看的样子：
 * 去掉空的代码围栏行、收缩多余空行、去掉首尾空白。
 */
private fun tidyRoutedText(text: String): String {
    if (text.isBlank()) return ""
    val lines = text.lines().map { it.trimEnd() }
    val kept = lines.filterNot { line ->
        val t = line.trim()
        t == "```" || t.startsWith("```") || looksLikeFabricatedToolResult(t)
    }
    val out = StringBuilder()
    var blank = 0
    for (line in kept) {
        if (line.isBlank()) {
            blank++
            if (blank > 1) continue
        } else {
            blank = 0
        }
        if (out.isNotEmpty()) out.append('\n')
        out.append(line)
    }
    return out.toString().trim()
}
