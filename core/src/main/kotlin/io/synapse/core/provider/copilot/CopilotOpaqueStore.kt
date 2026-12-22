package io.synapse.core.provider.copilot

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * GitHub Copilot Chat API 的 `reasoning_opaque` 跨轮绑定缓存。
 *
 * ## 为什么需要
 *
 * 客户端把上一轮的 `assistant(tool_calls)` 消息连同 `tool_result` 发回下一轮时，
 * 往往会丢掉上游给的 `reasoning_opaque` 密文块（它绑定了那一轮的工具调用）。
 * 缺了它，带密封推理的模型（如 Gemini 系列）多轮工具调用会丢失上一轮的隐式推理上下文。
 *
 * 本缓存按「账号范围 + 归一化模型 + tool_call id」保存 seal：
 * - 响应里出现 seal 时（非流式 `choices[].message.reasoning_opaque`，或 SSE 的
 *   `choices[].delta.reasoning_opaque`），绑定到该 choice 的所有 tool_call id；
 * - 下一轮请求里 assistant 消息没有 `reasoning_opaque` 且带 tool_calls 时，按 tool_call id
 *   回填（同一条消息的所有 tool_call 必须指向同一个 seal，否则不填）。
 *
 * 有界：最多 [MAX_ENTRIES] 条、每条 seal 不超过 [MAX_SEAL_BYTES]、TTL [TTL_MS]；
 * 只存在进程内存里（不落盘）。
 *
 * 规则参考自 All-in（https://github.com/xunianooo/All-in，MIT）的 `CopilotOpaqueStore`，
 * 见 THIRD-PARTY-NOTICES.md。
 */
internal class CopilotOpaqueStore(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private class Record(val seal: String, val savedAt: Long)

    /** 流式解析时每个 choice 的累积状态：已见的 seal 与 tool_call id。 */
    private class ChoiceState {
        var seal: String? = null
        val callIds = LinkedHashSet<String>()
        val pendingIds = LinkedHashSet<String>()
    }

    private val entries = object : LinkedHashMap<String, Record>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Record>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun put(accountScope: String, model: String, callId: String, seal: String) {
        if (accountScope.isEmpty() || callId.trim().isEmpty() || seal.isEmpty()) return
        if (seal.toByteArray(StandardCharsets.UTF_8).size > MAX_SEAL_BYTES) return
        val key = scopedKey(accountScope, model, callId) ?: return
        val now = nowMillis()
        pruneExpired(now)
        entries[key] = Record(seal, now)
    }

    @Synchronized
    fun get(accountScope: String, model: String, callId: String): String? {
        if (accountScope.isEmpty() || callId.trim().isEmpty()) return null
        val key = scopedKey(accountScope, model, callId) ?: return null
        val record = entries[key] ?: return null
        val now = nowMillis()
        if (now - record.savedAt > TTL_MS || record.savedAt > now + 60_000L) {
            entries.remove(key)
            return null
        }
        return record.seal
    }

    /** 从非流式 completion 响应里提取 `reasoning_opaque`，并绑定该 choice 的所有 tool_call id。 */
    fun observeCompletion(accountScope: String, model: String, response: JsonObject) {
        if (accountScope.isEmpty()) return
        val choices = response.arrayOrNull("choices") ?: return
        for (element in choices) {
            val choice = element.asObjectOrNull() ?: continue
            val message = choice.objOrNull("message") ?: continue
            val seal = message.stringOrNull("reasoning_opaque").orEmpty()
            if (seal.isEmpty()) continue
            val calls = message.arrayOrNull("tool_calls") ?: continue
            for (callElement in calls) {
                val call = callElement.asObjectOrNull() ?: continue
                val id = call.stringOrNull("id").orEmpty()
                if (id.trim().isEmpty()) continue
                put(accountScope, model, id, seal)
            }
        }
    }

    /**
     * 为请求体里「缺 reasoning_opaque 的 assistant(tool_calls) 消息」回填缓存。
     * 无改动时原样返回输入字符串；有改动时返回新的 JSON 字符串。
     */
    fun withOpaque(accountScope: String, model: String, payload: String): String {
        if (accountScope.isEmpty()) return payload
        val root = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return payload
        val messages = root.arrayOrNull("messages") ?: return payload
        var copy: JsonObject? = null
        for (index in 0 until messages.size()) {
            val message = messages.get(index).asObjectOrNull() ?: continue
            if (message.stringOrNull("role") != "assistant") continue
            if (message.stringOrNull("reasoning_opaque").orEmpty().isNotEmpty()) continue
            val calls = message.arrayOrNull("tool_calls") ?: continue
            if (calls.size() == 0) continue
            var seal: String? = null
            var usable = true
            for (callElement in calls) {
                val call = callElement.asObjectOrNull() ?: continue
                val id = call.stringOrNull("id").orEmpty()
                val candidate = get(accountScope, model, id)
                if (candidate == null || (seal != null && seal != candidate)) {
                    usable = false
                    break
                }
                seal = candidate
            }
            if (!usable || seal.isNullOrEmpty()) continue
            if (copy == null) {
                copy = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return payload
            }
            val outMessages = copy.arrayOrNull("messages") ?: return payload
            outMessages.get(index).asObjectOrNull()?.addProperty("reasoning_opaque", seal)
        }
        return copy?.toString() ?: payload
    }

    /**
     * 包装上游 SSE 流：逐行旁路解析 `choices[].delta.reasoning_opaque` 与
     * `choices[].delta.tool_calls[].id`，提取并保存绑定关系；字节原样返回。
     * 任何解析异常都被吞掉，绝不破坏流读取。
     */
    fun tapSseStream(upstream: InputStream, accountScope: String, model: String): InputStream {
        if (accountScope.isEmpty()) return upstream
        return object : FilterInputStream(upstream) {
            private val lineBuf = ByteArrayOutputStream(512)
            private val choices = HashMap<Int, ChoiceState>()
            private var overflowed = false

            private fun feedByte(b: Int) {
                if (b == '\n'.code) {
                    flushLine()
                    return
                }
                if (b == '\r'.code || overflowed) return
                if (lineBuf.size() >= MAX_LINE_BYTES) {
                    overflowed = true
                    lineBuf.reset()
                    return
                }
                lineBuf.write(b)
            }

            private fun flushLine() {
                if (overflowed) {
                    overflowed = false
                    lineBuf.reset()
                    return
                }
                if (lineBuf.size() == 0) return
                val line = String(lineBuf.toByteArray(), StandardCharsets.UTF_8).trim()
                lineBuf.reset()
                if (!line.startsWith("data:")) return
                val data = line.substring(5).trim()
                if (data.isEmpty() || data == "[DONE]" || !data.startsWith("{")) return
                try {
                    val chunk = JsonParser.parseString(data).asJsonObject
                    val chs = chunk.arrayOrNull("choices") ?: return
                    for (i in 0 until chs.size()) {
                        val ch = chs.get(i).asObjectOrNull() ?: continue
                        val index = ch.get("index")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: i
                        val delta = ch.objOrNull("delta") ?: continue
                        val rawSeal = delta.stringOrNull("reasoning_opaque").orEmpty()
                        val calls = delta.arrayOrNull("tool_calls")
                        if (rawSeal.isEmpty() && calls == null) continue
                        val st = choices.getOrPut(index) { ChoiceState() }
                        if (rawSeal.isNotEmpty() && rawSeal != st.seal) {
                            st.seal = if (rawSeal.toByteArray(StandardCharsets.UTF_8).size <= MAX_SEAL_BYTES) rawSeal else null
                            st.pendingIds.addAll(st.callIds)
                        }
                        if (calls != null) {
                            for (callElement in calls) {
                                val call = callElement.asObjectOrNull() ?: continue
                                val id = call.stringOrNull("id").orEmpty()
                                if (id.trim().isEmpty()) continue
                                if (st.callIds.size < MAX_CALLS_PER_CHOICE && st.callIds.add(id)) st.pendingIds.add(id)
                            }
                        }
                        val seal = st.seal
                        if (seal != null && st.pendingIds.isNotEmpty()) {
                            for (id in st.pendingIds) put(accountScope, model, id, seal)
                            st.pendingIds.clear()
                        }
                    }
                } catch (_: Throwable) {
                    // 嗅探失败不影响流
                }
            }

            override fun read(): Int {
                val b = super.read()
                synchronized(this) {
                    if (b < 0) {
                        flushLine()
                        choices.clear()
                    } else {
                        feedByte(b)
                    }
                }
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                synchronized(this) {
                    if (n < 0) {
                        flushLine()
                        choices.clear()
                    } else {
                        for (i in 0 until n) feedByte(b[off + i].toInt() and 0xFF)
                    }
                }
                return n
            }

            override fun close() {
                try {
                    super.close()
                } finally {
                    synchronized(this) {
                        flushLine()
                        choices.clear()
                        lineBuf.reset()
                    }
                }
            }
        }
    }

    private fun pruneExpired(now: Long) {
        entries.entries.removeIf { (_, record) ->
            now - record.savedAt > TTL_MS || record.savedAt > now + 60_000L
        }
    }

    private fun scopedKey(accountScope: String, model: String, callId: String): String? {
        val modelScope = normalizeModelScope(model)
        if (modelScope.isEmpty() || callId.contains('\u0000') || callId != callId.trim()) return null
        if (accountScope.contains('\u0000')) return null
        return accountScope + "\u0000" + modelScope + "\u0000" + callId
    }

    companion object {
        const val MAX_ENTRIES = 512
        const val TTL_MS = 14L * 24L * 60L * 60L * 1000L
        const val MAX_SEAL_BYTES = 1024 * 1024
        private const val MAX_LINE_BYTES = 1024 * 1024 + 65536
        private const val MAX_CALLS_PER_CHOICE = 128

        /** 模型范围归一化：小写、去 `provider/` 前缀；Gemini 4 各档位共享同一个 seal 作用域。 */
        fun normalizeModelScope(model: String): String {
            var m = model.trim().lowercase(Locale.ROOT)
            val slash = m.indexOf('/')
            if (slash >= 0) m = m.substring(slash + 1)
            if (m == "gemini-4" || m.startsWith("gemini-4-")) return "gemini-4"
            return m
        }
    }
}
