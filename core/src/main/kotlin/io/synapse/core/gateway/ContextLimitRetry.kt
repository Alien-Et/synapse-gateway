package io.synapse.core.gateway

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * 上下文窗口 / 输出上限超限时的自动收紧重试（纯函数，无网络）。
 *
 * 上游 400/422 常见两类「参数超限」错误：
 *
 * 1. **上下文窗口超了**：`maximum context length is N tokens. However, you requested M
 *    tokens (P in the messages, ...)` —— 算一下窗口还剩多少（`N - P`），把
 *    `max_tokens` / `max_completion_tokens` 调到剩余量后同账号重放一次；
 *    剩余不足 [MIN_REPLY_LEFT]（8192）就不试了，直接把原错误还给客户端触发压缩。
 * 2. **纯输出上限超限**：`max_tokens ... maximum allowed is 8192` —— 把输出上限调到
 *    报错里声明的上限再重试一次。
 *
 * 只认明确语境（错误文案里出现 max_tokens 等参数名附近 80 字符内的上界），
 * 不抓裸数字、不抓下界提示（`must be at least ...` / `thinking.budget_tokens`）。
 * 与 magpie `maxoutput.go` / All-in `ContextLimitRetry` 的口径对齐。
 */
internal object ContextLimitRetry {

    /** 窗口剩余输出空间低于该值时不再重试，直接把原始溢出错误还给客户端。 */
    const val MIN_REPLY_LEFT = 8192

    /** 报错声明的输出上限低于该值时忽略（太小说明不是我们要找的上限）。 */
    const val MIN_STATED_OUTPUT_CAP = 256

    private val WHITESPACE = Regex("""\s+""")
    private val CLAUSE_SPLIT = Regex("""(?:[;；。\n]+|\.(?=\s|$))""")

    private val WINDOW_AND_PROMPT = Regex(
        """(?i)maximum context length is (\d+) tokens\.\s*(?:however,\s*)?you requested \d+ tokens\s*\(\s*(\d+)\s+in\s+the\s+messages""",
    )
    private val WINDOW_AND_MIN_INPUT = Regex(
        """(?i)maximum context length is (\d+) tokens\.\s*(?:however,\s*)?you requested \d+ output tokens and your prompt contains at least (\d+) input tokens""",
    )
    private val OPENROUTER_WINDOW = Regex(
        """(?i)maximum context length is (\d+) tokens\.\s*(?:however,\s*)?you requested (?:about\s+)?\d+ tokens\s*\(([^()]+?),\s*\d+\s+in\s+the\s+output\s*\)""",
    )
    private val OPENROUTER_PART = Regex("""(?i)(\d+)\s+of\s+[a-z0-9_-]+\s+input""")
    private val ANTHROPIC_INPUT_PLUS_MAX = Regex(
        """(?i)input length and [`'"]?max_tokens[`'"]? exceed context limit:\s*(\d+)\s*\+\s*\d+\s*>\s*(\d+)""",
    )

    private val OUTPUT_PARAM_MENTION = Regex(
        """(?i)(?:max_tokens|max_completion_tokens|max_output_tokens|output\s+tokens|最大输出)""",
    )
    private val LOWER_BOUND_EXCLUSION = Regex(
        """(?i)(?:must\s+be\s+(?:greater\s+than|at\s+least|>=)|thinking\.budget_tokens|minimum\s+(?:is|of|:)?\s*\d+)""",
    )
    private val OTHER_PARAM_MENTION = Regex(
        """(?i)\b(?:temperature|top_p|top_k|frequency_penalty|presence_penalty|messages|stop|n|prompt(?:_tokens|\s+tokens)?|input(?:_tokens|\s+tokens)|timeout|seed|batch_size)\b""",
    )
    private val STATED_OUTPUT_CAP_PATTERNS = listOf(
        Regex("""(?i)(?:less\s+than\s+or\s+equal\s+to|at\s+most|<=)\s*(\d{3,7})\b"""),
        Regex("""(?i)(?:valid\s+range|range)\s+(?:of\s+[`'"]?(?:max_tokens|max_completion_tokens|max_output_tokens)[`'"]?\s+)?(?:is\s*)?[\[(]\s*\d+\s*,\s*(\d{3,7})\s*[\])]"""),
        Regex("""(?i)maximum(?:\s+allowed)?(?:\s+output)?(?:\s+tokens)?(?:\s+limit)?\s*(?:is|of|:)?\s*(\d{3,7})\b"""),
        Regex("""(?i)exceeds?(?:\s+the)?(?:\s+model(?:'s)?)?\s+max(?:imum)?(?:\s+output)?(?:\s+tokens|\s+limit)?\s*(?:of|:)?\s*(\d{3,7})\b"""),
        Regex("""(?i)>\s*(\d{3,7})\s*,\s*which\s+is\s+the\s+maximum"""),
        Regex("""(?:不能超过|不得超过|不超过|最大(?:输出)?(?:值)?(?:为|是|:|：)?)\s*(\d{3,7})\b"""),
    )

    /**
     * 从错误响应体里解析「窗口剩余可用输出 token」；未命中或提示词已占满窗口返回 0。
     */
    fun replyLeft(rawBody: String): Int {
        val text = WHITESPACE.replace(extractErrorText(rawBody), " ").trim()
        if (text.isEmpty()) return 0
        WINDOW_AND_PROMPT.find(text)?.let { m ->
            return diffPositive(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
        }
        WINDOW_AND_MIN_INPUT.find(text)?.let { m ->
            return diffPositive(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
        }
        OPENROUTER_WINDOW.find(text)?.let { m ->
            val window = m.groupValues[1].toIntOrNull() ?: return@let
            var prompt = 0
            for (component in m.groupValues[2].split(",")) {
                val part = OPENROUTER_PART.matchEntire(component.trim()) ?: return 0
                val value = part.groupValues[1].toIntOrNull() ?: return 0
                prompt += value
            }
            return diffPositive(window, prompt)
        }
        ANTHROPIC_INPUT_PLUS_MAX.find(text)?.let { m ->
            val input = m.groupValues[1].toIntOrNull() ?: 0
            val window = m.groupValues[2].toIntOrNull() ?: 0
            return diffPositive(window, input)
        }
        return 0
    }

    /**
     * 解析「纯输出上限超限」（400/422）里厂商明确声明的单次输出上限。
     * 未命中明确上界语境、命中下界提示、或未严格小于 [asked] 时返回 0。
     */
    fun statedOutputCap(rawBody: String, asked: Int): Int {
        val rawText = extractErrorText(rawBody)
        if (rawText.isBlank()) return 0
        val low = WHITESPACE.replace(rawText, " ").trim().lowercase()
        if (low.contains("context length") || low.contains("context limit") || low.contains("context window")) return 0
        val clauses = rawText.split(CLAUSE_SPLIT)
        for (rawClause in clauses) {
            val clause = WHITESPACE.replace(rawClause, " ").trim()
            if (clause.isEmpty()) continue
            if (LOWER_BOUND_EXCLUSION.containsMatchIn(clause)) continue
            val mentions = OUTPUT_PARAM_MENTION.findAll(clause).map { it.range }.toList()
            if (mentions.isEmpty()) continue
            for (pattern in STATED_OUTPUT_CAP_PATTERNS) {
                val match = pattern.find(clause) ?: continue
                val best = mentions.minByOrNull { range -> gap(range, match.range) } ?: continue
                val distance = gap(best, match.range)
                val between = if (best.first >= match.range.last + 1) {
                    clause.substring(match.range.last + 1, best.first)
                } else if (match.range.first >= best.last + 1) {
                    clause.substring(best.last + 1, match.range.first)
                } else {
                    ""
                }
                if (distance <= 80 && !OTHER_PARAM_MENTION.containsMatchIn(between)) {
                    val cap = match.groupValues[1].toIntOrNull() ?: continue
                    if (cap >= MIN_STATED_OUTPUT_CAP && (asked <= 0 || cap < asked)) return cap
                }
            }
        }
        // 第二遍：相邻句兜底（如 "Invalid max_tokens. The maximum allowed is 8192."）
        val normalized = clauses.map { WHITESPACE.replace(it, " ").trim() }.filter { it.isNotEmpty() }
        for (i in 0 until normalized.size - 1) {
            val first = normalized[i]
            val second = normalized[i + 1]
            if (LOWER_BOUND_EXCLUSION.containsMatchIn(first) || LOWER_BOUND_EXCLUSION.containsMatchIn(second)) continue
            if (!OUTPUT_PARAM_MENTION.containsMatchIn(first)) continue
            if (OTHER_PARAM_MENTION.containsMatchIn(first) || OTHER_PARAM_MENTION.containsMatchIn(second)) continue
            for (pattern in STATED_OUTPUT_CAP_PATTERNS) {
                val match = pattern.find(second) ?: continue
                val cap = match.groupValues[1].toIntOrNull() ?: continue
                if (cap >= MIN_STATED_OUTPUT_CAP && (asked <= 0 || cap < asked)) return cap
            }
        }
        return 0
    }

    /**
     * 根据 400/422 错误体生成收紧输出上限后的新请求体（JSON 字符串）；不需要 / 无法收紧返回 null。
     *
     * 只处理 `max_tokens` / `max_completion_tokens`（OpenAI Chat 请求体）。两者都有时同步改；
     * 都没写时补 `max_tokens`。`thinking.budget_tokens` 越界时同步收紧，目标太小（≤1024）
     * 且开了思考时放弃重试，不静默关掉思考。
     */
    fun planChatCap(payloadText: String, status: Int, rawBody: String): String? {
        if (status != 400 && status != 422) return null
        val payload = runCatching { JsonParser.parseString(payloadText).asJsonObject }.getOrNull() ?: return null
        val curTok = positiveInt(payload.get("max_tokens"))
        val curComp = positiveInt(payload.get("max_completion_tokens"))
        val curMax = if (curTok > 0 && curComp > 0) minOf(curTok, curComp) else maxOf(curTok, curComp)

        var target = replyLeft(rawBody).takeIf { it >= MIN_REPLY_LEFT } ?: 0
        if (target <= 0) {
            val stated = statedOutputCap(rawBody, curMax)
            if (stated > 0) target = stated
        }
        if (target <= 0) return null
        if (curMax > 0 && target >= curMax) return null

        val out = runCatching { JsonParser.parseString(payloadText).asJsonObject }.getOrNull() ?: return null
        val thinking = out.objOrNull("thinking")
        val thinkingEnabled = thinking?.stringOrNull("type") == "enabled"
        if (thinkingEnabled && target <= 1024) return null

        if (curComp > 0) out.addProperty("max_completion_tokens", target)
        if (curTok > 0) out.addProperty("max_tokens", target)
        if (curComp <= 0 && curTok <= 0) out.addProperty("max_tokens", target)
        if (thinkingEnabled) {
            val budget = thinking?.get("budget_tokens")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
            if (budget >= target) {
                if (target > 1024) thinking?.addProperty("budget_tokens", target - 1) else out.remove("thinking")
            }
        }
        return out.toString()
    }

    /** 从错误响应体里取人话文本（`error.message` / `error` 字符串 / `message` / `msg` / 裸文本）。 */
    fun extractErrorText(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("<") || trimmed.startsWith("[")) return ""
        if (!trimmed.startsWith("{")) return trimmed
        val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrNull() ?: return ""
        val error = obj.get("error")
        if (error != null) {
            if (error.isJsonPrimitive) {
                runCatching { error.asString }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            } else if (error.isJsonObject) {
                error.asJsonObject.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        obj.stringOrNull("message")?.takeIf { it.isNotBlank() }?.let { return it }
        obj.stringOrNull("msg")?.takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    private fun gap(a: IntRange, b: IntRange): Int = when {
        a.last < b.first -> b.first - a.last
        b.last < a.first -> a.first - b.last
        else -> 0
    }

    private fun diffPositive(window: Int, prompt: Int): Int {
        if (window <= 0 || prompt < 0 || window <= prompt) return 0
        return window - prompt
    }

    private fun positiveInt(element: com.google.gson.JsonElement?): Int {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isNumber) return 0
        val value = runCatching { element.asDouble }.getOrNull() ?: return 0
        if (!value.isFinite() || value <= 0.0 || value > Int.MAX_VALUE) return 0
        return value.toInt()
    }
}
