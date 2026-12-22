package io.synapse.core.gateway

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * 会话粘性（Session Affinity）：同一个对话优先沿用上次成功的账号。
 *
 * ## 为什么
 *
 * 账号池按优先级 / 余额轮换时，同一个对话可能在几个账号之间来回跳：上游的
 * 会话状态、提示词缓存都挂在账号上，跳号会让缓存反复重建、上下文看起来「失忆」。
 * 这里在进程内存里记一本小账：对话 → 上次成功的账号；账号失效 / 冷却 / 停用
 * 或额度为 0 时选号逻辑会自然跳过它，成功后绑定更新到新账号。
 *
 * ## 怎么认「同一个对话」
 *
 * 1. **显式会话标识**（优先）：请求头 `X-Session-ID` / `X-Conversation-ID` /
 *    `X-Thread-ID` 等，或请求体里的 `conversation_id` / `session_id` / `thread_id` /
 *    `prompt_cache_key` / `metadata.*`；用「模型 + 标识」做对话 id。
 * 2. **历史衔接**（没有显式标识时）：把 messages（跳过 system / developer）逐条
 *    做链式 SHA-256，只在 **assistant 消息处** 查历史索引 —— 索引里存的是
 *    「上一轮完整历史 + 那一轮 assistant 回复」的哈希（见 [bindDelivered]）。
 *    下一轮请求的历史前缀里一定包含上一轮的完整对话，在 assistant 回复那一条
 *    就能对上。**不拿第一句用户消息当 key**：独立会话哪怕第一句相同，只要
 *    assistant 回复不同就对不上，不会合并。
 *
 * ## 有界
 *
 * 绑定最多 [MAX_BINDINGS] 条、历史索引最多 [MAX_HISTORY] 条、TTL [TTL_MS]（30 天）；
 * 只存在进程内存里，重启清空。消息超过 [MAX_MESSAGES] 条或 1 MiB、含图片等
 * 不支持规范化的内容时不猜（本次请求不做粘性）。
 *
 * 规则参考自 All-in（https://github.com/xunianooo/All-in，MIT）的 `SessionAffinity` /
 * `ConversationHistory`，见 THIRD-PARTY-NOTICES.md；本项目做了简化（无并发租约、
 * 按 (供应商, 区域) 分别绑定、链式哈希代替全量重算）。
 */
internal class SessionAffinity(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxBindings: Int = MAX_BINDINGS,
    private val maxHistory: Int = MAX_HISTORY,
    private val ttlMs: Long = TTL_MS,
) {
    data class Binding(val providerId: String, val region: String?, val uid: String, val boundAt: Long)

    /**
     * 一次请求的会话探测结果。
     *
     * [conversationId] 是已识别的对话 id（null = 新对话 / 无法识别）；
     * [explicit] 表示走显式会话标识模式（不需要历史索引）；
     * [lastDigest] / [messageCount] / [totalBytes] 是请求历史的链式哈希状态，
     * 成功后接上 assistant 回复即可得到新历史的哈希。
     */
    class Probe internal constructor(
        val conversationId: String?,
        internal val explicit: Boolean,
        internal val lastDigest: String?,
        internal val messageCount: Int,
        internal val totalBytes: Int,
        internal val historyUsable: Boolean,
    )

    private data class IndexEntry(val conversationId: String, val savedAt: Long)

    private val bindings = object : LinkedHashMap<String, Binding>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Binding>?): Boolean =
            size > maxBindings
    }

    private val history = object : LinkedHashMap<String, IndexEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IndexEntry>?): Boolean =
            size > maxHistory
    }

    private var lastPruneAt = 0L

    /**
     * 识别本次请求属于哪个对话。
     *
     * 只读请求内容（不碰网络 / 账号），可在请求开头调用一次；结果不可变，
     * 整个请求生命周期内复用。
     */
    fun probe(body: JsonObject, headers: Map<String, String>, model: String): Probe {
        val modelKey = model.trim()
        val explicit = explicitSessionId(body, headers)
        if (explicit != null) {
            val cid = "s:" + sha256Hex("session\u0000$modelKey\u0000$explicit")
            return Probe(cid, explicit = true, lastDigest = null, messageCount = 0, totalBytes = 0, historyUsable = false)
        }
        val messages = body.arrayOrNull("messages") ?: return disabledProbe()
        var digest = sha256Hex("chat\u0000$modelKey")
        var count = 0
        var totalBytes = 0
        var identity: String? = null
        var ambiguous = false
        val now = nowMillis()
        synchronized(this) { maybePrune(now) }
        for (i in 0 until messages.size()) {
            val message = messages.get(i).asObjectOrNull() ?: return disabledProbe()
            val role = message.stringOrNull("role").orEmpty()
            if (role == "system" || role == "developer") continue
            val canonical = canonicalMessage(message) ?: return disabledProbe()
            totalBytes += canonical.toByteArray(StandardCharsets.UTF_8).size
            count++
            if (count > MAX_MESSAGES || totalBytes > MAX_BYTES) return disabledProbe()
            digest = chainDigest(digest, canonical)
            // 只在 assistant 消息处查索引：索引键是「历史 + assistant 回复」的哈希，
            // 裸的第一句用户消息永远不会命中（避免独立会话按首句合并）。
            if (role == "assistant") {
                val found = synchronized(this) {
                    val entry = history[digest] ?: return@synchronized null
                    if (expired(entry.savedAt, now)) {
                        history.remove(digest)
                        null
                    } else {
                        entry
                    }
                }
                if (found != null) {
                    if (found.conversationId.isEmpty()) ambiguous = true else identity = found.conversationId
                }
            }
        }
        if (ambiguous || count == 0) return disabledProbe()
        return Probe(identity, explicit = false, lastDigest = digest, messageCount = count, totalBytes = totalBytes, historyUsable = true)
    }

    /** 该对话在指定（供应商, 区域）下上次成功的账号；没有绑定或已过期返回 null。 */
    fun preferredUid(probe: Probe, providerId: String, region: String?): String? {
        val cid = probe.conversationId ?: return null
        val key = bindingKey(cid, providerId, region)
        synchronized(this) {
            val now = nowMillis()
            val binding = bindings[key] ?: return null
            if (expired(binding.boundAt, now)) {
                bindings.remove(key)
                return null
            }
            return binding.uid
        }
    }

    /**
     * 一次成功交付后记录「这个对话用了这个账号」。
     *
     * [assistant] 是本次回复的 assistant 消息（用于把历史索引接到下一轮请求）；
     * 非流式直接取 `choices[0].message`，流式由 [GatewayHttpServer] 按 chunk 还原。
     * 拿不到 assistant 消息（或内容无法规范化）时不写历史索引，只更新已有对话的绑定。
     */
    fun bindDelivered(probe: Probe, providerId: String, region: String?, uid: String, assistant: JsonObject?) {
        if (providerId.isEmpty() || uid.isEmpty()) return
        synchronized(this) {
            val now = nowMillis()
            maybePrune(now)
            if (probe.explicit) {
                val cid = probe.conversationId ?: return
                bindings[bindingKey(cid, providerId, region)] = Binding(providerId, region, uid, now)
                return
            }
            if (!probe.historyUsable || probe.lastDigest == null) return
            val canonicalAssistant = assistant?.let { canonicalMessage(it) } ?: return
            if (probe.messageCount + 1 > MAX_MESSAGES) return
            val bytes = probe.totalBytes + canonicalAssistant.toByteArray(StandardCharsets.UTF_8).size
            if (bytes > MAX_BYTES) return
            val newDigest = chainDigest(probe.lastDigest, canonicalAssistant)
            val cid = probe.conversationId ?: ("lineage:" + UUID.randomUUID().toString())
            bindings[bindingKey(cid, providerId, region)] = Binding(providerId, region, uid, now)
            val old = history[newDigest]
            history[newDigest] = when {
                old == null -> IndexEntry(cid, now)
                old.conversationId == cid -> IndexEntry(cid, now)
                // 两条独立对话的完整历史完全一致：标为歧义（空串），以后不再按这段历史绑定
                else -> IndexEntry("", now)
            }
        }
    }

    /** 清空全部绑定与历史（测试 / 需要重置时用）。 */
    fun clear() {
        synchronized(this) {
            bindings.clear()
            history.clear()
        }
    }

    private fun disabledProbe(): Probe = Probe(null, explicit = false, lastDigest = null, messageCount = 0, totalBytes = 0, historyUsable = false)

    private fun bindingKey(cid: String, providerId: String, region: String?): String =
        "$cid\u0000$providerId\u0000${region.orEmpty()}"

    private fun maybePrune(now: Long) {
        if (now - lastPruneAt < PRUNE_INTERVAL_MS) return
        lastPruneAt = now
        bindings.entries.removeIf { expired(it.value.boundAt, now) }
        history.entries.removeIf { expired(it.value.savedAt, now) }
    }

    private fun expired(savedAt: Long, now: Long): Boolean =
        now - savedAt > ttlMs || savedAt > now + 60_000L

    // ------------------------------------------------------------------ 会话标识

    private fun explicitSessionId(body: JsonObject, headers: Map<String, String>): String? {
        for ((name, value) in headers) {
            if (name.lowercase(Locale.ROOT) !in SESSION_HEADERS) continue
            val text = value.trim()
            if (text.isNotEmpty() && text.length <= MAX_SESSION_ID) return text
        }
        for (key in SESSION_BODY_KEYS) {
            val text = body.get(key)?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asString }.getOrNull() }?.trim().orEmpty()
            if (text.isNotEmpty() && text.length <= MAX_SESSION_ID) return text
        }
        val metadata = body.objOrNull("metadata")
        if (metadata != null) {
            for (key in SESSION_BODY_KEYS) {
                val text = metadata.get(key)?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asString }.getOrNull() }?.trim().orEmpty()
                if (text.isNotEmpty() && text.length <= MAX_SESSION_ID) return text
            }
        }
        return null
    }

    // ------------------------------------------------------------------ 消息规范化

    /**
     * 把一条消息规范化成稳定字符串（跨轮次一致才可能命中历史索引）。
     *
     * 只接受 user / assistant / tool；content 只认字符串或文本块数组
     * （`text` / `input_text` / `output_text`；`tool_use` / `thinking` 忽略），
     * 图片等其它块返回 null → 本次不做粘性（不猜）。
     * tool_calls 的参数（可能是字符串也可能是对象）解析后按键排序，避免
     * 客户端重发时 JSON 键顺序 / 空白不同导致对不上。
     */
    private fun canonicalMessage(message: JsonObject): String? {
        val role = message.stringOrNull("role").orEmpty()
        if (role != "user" && role != "assistant" && role != "tool") return null
        val content = contentText(message.get("content")) ?: return null
        val sb = StringBuilder(32 + content.length)
        sb.append(role).append('\u0000').append(content)
        if (role == "tool") sb.append('\u0000').append(message.stringOrNull("tool_call_id").orEmpty())
        val calls = toolCallsOf(message) ?: return null
        if (calls.isNotEmpty()) {
            sb.append('\u0001')
            for (call in calls) {
                sb.append(call.first).append('\u0002')
                    .append(call.second).append('\u0002')
                    .append(call.third).append('\u0003')
            }
        }
        return sb.toString()
    }

    private fun contentText(element: JsonElement?): String? {
        if (element == null || element.isJsonNull) return ""
        if (element.isJsonPrimitive) return runCatching { element.asString }.getOrNull()
        if (!element.isJsonArray) return null
        val array = element.asJsonArray
        val sb = StringBuilder()
        for (i in 0 until array.size()) {
            val block = array.get(i).asObjectOrNull() ?: return null
            when (block.stringOrNull("type").orEmpty()) {
                "text", "input_text", "output_text" -> sb.append(block.stringOrNull("text").orEmpty())
                "tool_use", "thinking", "redacted_thinking" -> Unit
                else -> return null
            }
        }
        return sb.toString()
    }

    private fun toolCallsOf(message: JsonObject): List<Triple<String, String, String>>? {
        val out = ArrayList<Triple<String, String, String>>()
        val calls = message.arrayOrNull("tool_calls")
        if (calls != null) {
            for (i in 0 until calls.size()) {
                val call = calls.get(i).asObjectOrNull() ?: return null
                val function = call.objOrNull("function") ?: return null
                out.add(
                    Triple(
                        call.stringOrNull("id").orEmpty(),
                        function.stringOrNull("name").orEmpty(),
                        canonicalArguments(function.get("arguments")),
                    ),
                )
            }
            return out
        }
        // Anthropic 风格的 content 块（tool_use）也认
        val content = message.get("content")
        if (content != null && content.isJsonArray) {
            val blocks = content.asJsonArray
            for (i in 0 until blocks.size()) {
                val block = blocks.get(i).asObjectOrNull() ?: continue
                if (block.stringOrNull("type").orEmpty() != "tool_use") continue
                out.add(
                    Triple(
                        block.stringOrNull("id").orEmpty(),
                        block.stringOrNull("name").orEmpty(),
                        canonicalArguments(block.get("input")),
                    ),
                )
            }
        }
        return out
    }

    private fun canonicalArguments(element: JsonElement?): String {
        if (element == null || element.isJsonNull) return ""
        if (element.isJsonPrimitive) {
            val raw = runCatching { element.asString }.getOrNull() ?: return element.toString()
            val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return raw
            return stableJson(parsed)
        }
        return stableJson(element)
    }

    private fun stableJson(element: JsonElement): String = when {
        element.isJsonNull -> "null"
        element.isJsonPrimitive -> element.asJsonPrimitive.toString()
        element.isJsonArray -> {
            val array = element.asJsonArray
            buildString {
                append('[')
                for (i in 0 until array.size()) {
                    if (i > 0) append(',')
                    append(stableJson(array.get(i)))
                }
                append(']')
            }
        }
        element.isJsonObject -> {
            val obj = element.asJsonObject
            buildString {
                append('{')
                var first = true
                for (key in obj.keySet().sorted()) {
                    if (!first) append(',')
                    first = false
                    append(JsonPrimitive(key).toString()).append(':').append(stableJson(obj.get(key)))
                }
                append('}')
            }
        }
        else -> element.toString()
    }

    // ------------------------------------------------------------------ 哈希

    private fun chainDigest(previous: String, canonical: String): String =
        sha256Hex(previous + "\u0000" + canonical)

    private fun sha256Hex(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0xF])
        }
        return sb.toString()
    }

    companion object {
        const val MAX_BINDINGS = 1024
        const val MAX_HISTORY = 4096
        const val TTL_MS = 30L * 24L * 60L * 60L * 1000L

        private const val MAX_MESSAGES = 512
        private const val MAX_BYTES = 1024 * 1024
        private const val MAX_SESSION_ID = 1024
        private const val PRUNE_INTERVAL_MS = 60_000L
        private const val HEX = "0123456789abcdef"

        private val SESSION_HEADERS = setOf(
            "x-session-id", "x-conversation-id", "x-thread-id",
            "session-id", "conversation-id", "thread-id",
            "x-chat-id", "x-dialog-id",
        )

        private val SESSION_BODY_KEYS = listOf(
            "conversation_id", "conversationId",
            "session_id", "sessionId",
            "thread_id", "threadId",
            "chat_id", "chatId",
            "prompt_cache_key",
        )
    }
}
