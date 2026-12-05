package io.synapse.core.provider.meoo

import com.google.gson.JsonParser

/**
 * 被 4KB 输出上限截断的 tool_calls 文本的「自救」工具。
 *
 * 截断有两种形态，处理方式完全不同：
 *  1. 内容写完了，只是收尾的 `"}]}` 没吐出来 → 直接补齐括号就能解析（最省事）；
 *  2. 内容写到一半断在字符串里 → 只能让模型接着写（续写），再由网关自己拼调用。
 *
 * 这一层刻意不依赖网络，纯文本处理，方便单测。
 */
internal class PartialCall(
    val name: String,
    val path: String,
    /** 断在哪个字符串字段上：`text` / `new_text` / `old_text`。 */
    val field: String,
    /** 该字段已经写出的内容（已反转义）。 */
    val value: String,
    /** edit_file 用的完整 old_text（如果它在断点之前、且已闭合）。 */
    val oldText: String?,
)

/** 括号/引号状态：返回「是否还在字符串里」和未闭合的括号栈。 */
internal fun jsonTailState(text: String): Pair<Boolean, List<Char>> {
    val stack = ArrayList<Char>()
    var inString = false
    var escaped = false
    var started = false
    for (ch in text) {
        if (!started) {
            if (ch == '{') {
                started = true
                stack.add('{')
            }
            continue
        }
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{', '[' -> stack.add(ch)
            '}', ']' -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
        }
    }
    return inString to stack
}

/** 补上缺失的引号 + 右括号；调用方负责再试一次 JSON 解析。 */
internal fun closeJsonTail(text: String): String {
    val (inString, stack) = jsonTailState(text)
    val sb = StringBuilder(text)
    if (inString) sb.append('"')
    for (ch in stack.asReversed()) sb.append(if (ch == '{') '}' else ']')
    return sb.toString()
}

/** 把 JSON 字符串片段里的转义还原；末尾半个转义直接丢掉。 */
internal fun unescapeJsonFragment(frag: String): String {
    val sb = StringBuilder(frag.length)
    var i = 0
    while (i < frag.length) {
        val ch = frag[i]
        if (ch != '\\') {
            sb.append(ch)
            i++
            continue
        }
        if (i + 1 >= frag.length) break
        when (val n = frag[i + 1]) {
            'n' -> sb.append('\n')
            't' -> sb.append('\t')
            'r' -> sb.append('\r')
            'b' -> sb.append('\b')
            'f' -> sb.append('\u000C')
            'u' -> {
                if (i + 5 < frag.length) {
                    val hex = frag.substring(i + 2, i + 6)
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 6
                        continue
                    }
                }
                break
            }
            else -> sb.append(n)
        }
        i += 2
    }
    return sb.toString()
}

/** 字段定位：返回 (值的起始下标, 原始片段, 是否已闭合)。 */
private class FieldHit(val start: Int, val raw: String, val closed: Boolean)

private fun findLastField(text: String, field: String): FieldHit? {
    val key = "\"$field\":\""
    val idx = text.lastIndexOf(key)
    if (idx < 0) return null
    val from = idx + key.length
    var i = from
    var escaped = false
    while (i < text.length) {
        val ch = text[i]
        if (escaped) {
            escaped = false
        } else if (ch == '\\') {
            escaped = true
        } else if (ch == '"') {
            return FieldHit(from, text.substring(from, i), true)
        }
        i++
    }
    return FieldHit(from, text.substring(from), false)
}

/** 找出截断的工具调用：名字、路径、断在哪个字段、已写出多少内容。 */
internal fun splitPartialToolCall(text: String): PartialCall? {
    if (!text.contains("\"tool_calls\"") && !text.contains("\"toolCalls\"")) return null
    val nameHit = run {
        val k = text.lastIndexOf("\"name\":\"")
        if (k < 0) null else findLastField(text, "name")
    } ?: return null
    val name = unescapeJsonFragment(nameHit.raw)
    if (name.isBlank()) return null
    val path = findLastField(text, "path")?.raw?.let(::unescapeJsonFragment).orEmpty()

    val candidates = listOf("new_text", "text", "old_text")
        .mapNotNull { f -> findLastField(text, f)?.let { f to it } }
    val broken = candidates.filter { !it.second.closed }.maxByOrNull { it.second.start }
        ?: candidates.maxByOrNull { it.second.start }
        ?: return null
    val (field, hit) = broken
    // 断在 old_text 里没法续写：那是在抄旧内容，续下去只会把旧内容拼错
    if (field == "old_text") return null
    val oldText = findLastField(text, "old_text")
        ?.takeIf { it.closed }
        ?.raw
        ?.let(::unescapeJsonFragment)
    return PartialCall(
        name = name,
        path = path,
        field = field,
        value = unescapeJsonFragment(hit.raw),
        oldText = oldText,
    )
}

/** 拼好的调用参数（JSON 文本）。 */
internal fun buildArguments(call: PartialCall, continued: String): String {
    val obj = com.google.gson.JsonObject()
    if (call.path.isNotBlank()) obj.addProperty("path", call.path)
    if (call.field == "new_text") {
        call.oldText?.let { obj.addProperty("old_text", it) }
        obj.addProperty("new_text", continued)
    } else {
        obj.addProperty("text", continued)
    }
    return obj.toString()
}

/** 续写片段和已有内容的重叠长度（模型常把断点前那几句又抄一遍）。 */
internal fun overlapSuffix(existing: String, piece: String): Int {
    val max = minOf(piece.length, existing.length, 400)
    for (k in max downTo 1) {
        if (existing.endsWith(piece.substring(0, k))) return k
    }
    return 0
}

/** 只缺收尾括号的情况：补齐后能解析，就直接用（不需要再请求模型）。 */
internal fun repairTruncatedCall(text: String): com.google.gson.JsonObject? {
    val start = text.indexOf('{')
    if (start < 0) return null
    val body = text.substring(start)
    val (inString, stack) = jsonTailState(body)
    if (inString) return null // 断在字符串里，补引号会把半句话当完整内容，交给续写
    if (stack.isEmpty()) return null
    val closed = closeJsonTail(body)
    val obj = runCatching { JsonParser.parseString(closed).asJsonObject }.getOrNull() ?: return null
    return if (obj.has("tool_calls") || obj.has("toolCalls")) obj else null
}

/**
 * 内容是不是已经写完了 —— 判错就会把半份文件写进磁盘，所以宁可保守。
 *
 * HTML 认 `</html>`；其它文本（CSS/JS/MD）退一步看收尾字符。
 */
internal fun looksCompleteContent(field: String, value: String): Boolean {
    val t = value.trimEnd()
    if (t.isEmpty()) return false
    if (t.endsWith("</html>")) return true
    if (field == "text" && t.length > 2000 && t.endsWith("```")) return true
    val last = t.last()
    return last == '}' || last == ';' || last == ')'
}
