package io.synapse.core.provider.codebuddy

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.objOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * 腾讯（WorkBuddy / CodeBuddy）流式安全过滤拒绝文案抑制。
 *
 * 上游安全过滤拒绝时会把一句道歉当正文正常流出来，并给 `finish_reason=content_filter`
 * （`"\nSorry, I can't respond to this question.\n"`，输出 token 计 0）。直接透传会让
 * 客户端把它当成正常回答，用户只看到一句道歉，也看不出这是拒绝。
 *
 * 本类只做两件事（事件级 SSE 包装，放在流式输出与本地聚合之前）：
 * 1. 只有「到目前为止的正文仍是那句话的前缀」时才把事件压住（hold）；出现正文之外的
 *    任何证据（工具调用、正文偏离前缀）立即放开，并把压住的按原序一起吐出。
 *    正文是那句话且本事件带 `finish_reason` 时，仅当 finish 恰为 `content_filter`
 *    才把 `delta.content` 摘掉（保留 finish、usage、其他 delta 字段）；finish 是别的值
 *    则原样放行——那句话就是它真的回答的内容。
 * 2. 输出每个事件前移除空的 `delta.tool_calls` 数组（上游每个流式 delta 都会带
 *    `"tool_calls": []`，部分 OpenAI 兼容客户端会误判思考块结束）；真实工具调用与
 *    其他字段不动。
 *
 * 与上游一致：抑制只在明确收到 `content_filter` 时发生；流在没有 finish 的情况下结束时，
 * 压住的事件原样吐出（不把截断当拒绝）。压住的缓冲有上限（2048 个事件 / 8 MiB），
 * 超限就放开并停止抑制，不把内存吃光也不把正常流判死。
 */
internal class CodeBuddyFilterRefusalStream(source: InputStream) : InputStream() {
    private val reader = source.bufferedReader(StandardCharsets.UTF_8)
    private var buffer = ByteArray(0)
    private var offset = 0
    private var finished = false

    /** 回复仍可能是那句拒绝文案；一旦为 false 就不再抑制。 */
    private var open = true

    /** 到目前为止压住的正文（未 trim，比较时再 trim）。 */
    private val said = StringBuilder()
    private val held = ArrayList<String>()
    private var heldChars = 0L
    private val pending = ArrayList<String>()
    private var eofDrained = false

    override fun read(): Int {
        if (!fill()) return -1
        return buffer[offset++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, buffer.size - offset)
        System.arraycopy(buffer, offset, b, off, n)
        offset += n
        return n
    }

    override fun close() {
        finished = true
        reader.close()
    }

    private fun fill(): Boolean {
        pump()
        return offset < buffer.size
    }

    private fun pump() {
        while (offset >= buffer.size) {
            if (pending.isEmpty()) {
                if (eofDrained) {
                    finished = true
                    return
                }
                step()
                if (pending.isEmpty() && eofDrained) {
                    finished = true
                    return
                }
                if (pending.isEmpty()) continue
            }
            val out = StringBuilder()
            for (event in pending) out.append(event).append("\n\n")
            pending.clear()
            buffer = out.toString().toByteArray(StandardCharsets.UTF_8)
            offset = 0
        }
    }

    /** 读一个事件，决定它和可能压住的事件是否此刻放出。 */
    private fun step() {
        val event = readEvent()
        if (event == null) {
            // 上游结束而抑制还没定论：压住的原样吐出，不把截断当拒绝
            for (item in held) pending.add(tidy(item))
            held.clear()
            heldChars = 0
            open = false
            eofDrained = true
            return
        }
        pending.addAll(accept(event))
    }

    /** 一个完整 SSE 事件（不含结尾空行）；null 表示上游结束。 */
    private fun readEvent(): String? {
        val sb = StringBuilder()
        var any = false
        while (true) {
            val line = reader.readLine() ?: return if (any) sb.toString() else null
            if (line.isEmpty()) return if (any) sb.toString() else ""
            if (any) sb.append('\n')
            sb.append(line)
            any = true
            if (sb.length > MAX_EVENT_CHARS) throw IOException("CodeBuddy event exceeds size limit")
        }
    }

    /** 一个事件的处理结果，顺序即输出顺序；空列表表示被压住。 */
    private fun accept(event: String): List<String> {
        val out = ArrayList<String>(2)
        if (!open) {
            out.add(tidy(event))
            return out
        }
        val body = chunkOf(event)
        val choice = body?.let { firstChoice(it) }
        val delta = choice?.objOrNull("delta")
        val text = delta?.get("content")?.let { raw ->
            if (raw.isJsonPrimitive && raw.asJsonPrimitive.isString) raw.asString else ""
        }.orEmpty()
        val finishRaw = choice?.get("finish_reason")
        val hasFinish = finishRaw != null && !finishRaw.isJsonNull &&
            !(finishRaw.isJsonPrimitive && finishRaw.asJsonPrimitive.isString && finishRaw.asString.isEmpty())
        val finish = if (finishRaw != null && finishRaw.isJsonPrimitive && finishRaw.asJsonPrimitive.isString) {
            finishRaw.asString
        } else {
            ""
        }
        val tools = delta?.get("tool_calls")
        val calls = when {
            tools == null || tools.isJsonNull -> false
            tools.isJsonArray -> tools.asJsonArray.size() > 0
            else -> true
        }

        // 工具调用，或正文已经偏离那句话：这是真答案，压住的一起放出去
        if (calls || (text.isNotEmpty() && !filterSaid(said.toString() + text))) {
            open = false
            release(out)
            out.add(tidy(event))
            return out
        }

        said.append(text)

        // 那句话 + content_filter：只摘正文，finish 与 usage 留着给宿主判断
        if ("content_filter" == finish && said.isNotEmpty()) {
            open = false
            for (item in held) {
                val without = without(tidy(item))
                if (without.isNotEmpty()) out.add(without)
            }
            held.clear()
            heldChars = 0
            val stripped = without(tidy(event))
            if (stripped.isNotEmpty()) out.add(stripped)
            return out
        }
        // 别的 finish：那句话就是它的回答，原样放行
        if (hasFinish) {
            open = false
            release(out)
            out.add(tidy(event))
            return out
        }
        // 还没出现任何正文（role / reasoning / usage / 心跳）：立即放行，不拖慢普通回复
        if (said.isEmpty()) {
            out.add(tidy(event))
            return out
        }
        held.add(tidy(event))
        heldChars += event.length
        if (held.size > MAX_HELD_EVENTS || heldChars > MAX_HELD_CHARS) {
            // 超限按「不是那句拒绝」处理：放开并停止抑制，绝不无限压住一个正常流
            open = false
            release(out)
        }
        return out
    }

    private fun release(out: MutableList<String>) {
        for (item in held) out.add(tidy(item))
        held.clear()
        heldChars = 0
    }

    /** 仅剥离 delta.tool_calls 空数组；真实调用及其他帧不动。 */
    private fun tidy(event: String): String {
        val body = chunkOf(event) ?: return event
        val choice = firstChoice(body) ?: return event
        val delta = choice.objOrNull("delta") ?: return event
        val tools = delta.get("tool_calls") ?: return event
        if (!tools.isJsonArray || tools.asJsonArray.size() > 0) return event
        delta.remove("tool_calls")
        return "data: $body"
    }

    /**
     * 把事件里的过滤正文摘掉；事件因此再无内容时返回空串（调用方丢弃）。
     * 不带正文字符串的事件原样返回，所以 usage 与 finish 帧保留。
     */
    private fun without(event: String): String {
        val body = chunkOf(event) ?: return event
        val choice = firstChoice(body) ?: return event
        val delta = choice.objOrNull("delta") ?: return event
        val content = delta.get("content")
        if (content == null || !content.isJsonPrimitive || !content.asJsonPrimitive.isString) return event
        delta.remove("content")
        var left = false
        for (key in delta.keySet()) {
            if (key != "role") {
                left = true
                break
            }
        }
        val finish = choice.get("finish_reason")
        val noFinish = finish == null || finish.isJsonNull
        val usage = body.get("usage")
        val noUsage = usage == null || usage.isJsonNull
        if (!left && noFinish && noUsage) return ""
        return "data: $body"
    }

    companion object {
        /** 过滤拒绝时代替正文流出的那句话。 */
        const val FILTER_SAYS = "Sorry, I can't respond to this question."
        const val MAX_HELD_EVENTS = 2048
        const val MAX_HELD_CHARS = 8L * 1024 * 1024
        private const val MAX_EVENT_CHARS = 8 * 1024 * 1024

        /** 到目前为止的正文是否仍是那句拒绝文案的前缀（忽略两侧空白、弯引号）。 */
        fun filterSaid(text: String?): Boolean {
            if (text == null) return false
            val said = text.replace('\u2019', '\'').trim()
            return FILTER_SAYS.startsWith(said)
        }

        /** 事件里第一条 `data:` 行的 JSON 对象；不是数据帧、不是对象、是 [DONE] 时为 null。 */
        private fun chunkOf(event: String): JsonObject? {
            if (event.isEmpty()) return null
            var at = 0
            while (at <= event.length) {
                var end = event.indexOf('\n', at)
                if (end < 0) end = event.length
                val line = event.substring(at, end)
                if (line.startsWith("data:")) {
                    var payload = line.substring(5)
                    if (payload.startsWith(" ")) payload = payload.substring(1)
                    payload = payload.trim()
                    if (payload.isEmpty() || payload == "[DONE]") return null
                    return runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                }
                if (end >= event.length) break
                at = end + 1
            }
            return null
        }

        private fun firstChoice(body: JsonObject): JsonObject? {
            val choices: JsonElement = body.get("choices") ?: return null
            if (!choices.isJsonArray) return null
            val array: JsonArray = choices.asJsonArray
            if (array.size() == 0) return null
            val first = array.get(0)
            return if (first.isJsonObject) first.asJsonObject else null
        }
    }
}
