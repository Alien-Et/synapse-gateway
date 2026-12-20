package io.synapse.core.provider.qoder

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.intOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.security.MessageDigest
import java.util.UUID

/**
 * OpenAI 请求 → Qoder agent 聊天信封。
 *
 * ## 信封长什么样
 *
 * ```json
 * { "request_id": "<uuid>", "session_id": "<uuid>", "request_set_id": "<uuid>",
 *   "stream": true, "chat_task": "FREE_INPUT", "source": 1, "version": "3",
 *   "parameters": { "enable_thinking": true, "max_tokens": 32000, "context_length": 200000 },
 *   "business": { "product": "app", "version": "<cosy>", "type": "agent", "id": "...", "begin_at": ... },
 *   "agent_id": "agent_common", "task_id": "common", "session_type": "app",
 *   "model_config": { "key": "...", "format": "openai", ... },
 *   "system": [ { "type": "text", "text": "<Qoder 系统行>\n\n<用户 system>" } ],
 *   "messages": [ {"role":"system","content":[块]}, {"role":"user","content":[块],"contents":[块]} ],
 *   "tools": [ {"type":"function","function":{...}} ] }
 * ```
 *
 * ## 三个 id 各有分工
 *
 * - `session_id`：**会话**。同一段对话必须一直用同一个值，否则上游缓存全失效、每次都从头算；
 *   由「账号 + 会话种子」确定性派生（见 [sessionId]）。
 * - `request_set_id` / `business.id`：**任务**。一次用户提问算一个任务，工具循环里重复的同一条
 *   user 消息算同一个任务（否则一次工具调用会被拆成多个任务，上游排队逻辑会乱）。
 * - `request_id` / `chat_record_id`：**这一次请求**，随机。
 *
 * ## 消息要重排
 *
 * 上游只认「system 一条 + user/assistant/tool 交替」，且：
 *
 * - 所有 system / developer 消息**合并进第一条 system**（[QoderCrypto.QODER_SYS] + 用户提示词）；
 * - user 消息的 content 是文本块数组，并且**额外带一份 `contents`**（缺了上游可能 500）；
 * - assistant 的 `tool_calls` 原样保留，缺 id 的补一个确定性 id（同一段历史每次算出同一个 id，
 *   否则工具结果对不上，上游会判「没结果的调用」）；
 * - tool 结果对不上任何调用时，降级成 user 轮的文本 —— 宁可让模型看到结果，也不要整轮被拒。
 */
internal object QoderProtocol {

    /** 会话种子的域标签（换域就等于换一套会话空间）。 */
    private const val SESSION_DOMAIN = "synapse/qoder/session"

    /** 会话 id 最多取种子的长度。 */
    private const val SEED_MAX = 1024

    /** 一次对话最多带多少个工具调用（防御性上限）。 */
    private const val MAX_TOOL_CALLS = 128

    /** 构造请求信封。 */
    fun buildRequest(
        openAi: JsonObject,
        credential: QoderCredential,
        modelKey: String,
        modelEntry: JsonObject?,
        maxTokens: Int,
    ): JsonObject {
        val input = openAi.arrayOrNull("messages") ?: JsonArray()
        val thinking = reasoningEnabled(openAi, modelEntry)

        // system：Qoder 系统行 + 用户 system（做一次 CLI 句式规避）
        val userSystem = StringBuilder()
        for (element in input) {
            val message = element.asObjectOrNull() ?: continue
            val role = message.stringOrNull("role").orEmpty()
            if (role != "system" && role != "developer") continue
            val text = contentText(message.get("content"))
            if (text.isEmpty()) continue
            if (userSystem.isNotEmpty()) userSystem.append("\n\n")
            userSystem.append(text)
        }
        val systemText = StringBuilder(QoderCrypto.QODER_SYS)
        if (userSystem.isNotEmpty()) {
            systemText.append("\n\n").append(QoderCrypto.sanitizeSystemPrompt(userSystem.toString()))
        }
        val systemBlock = JsonObject().apply {
            addProperty("type", "text")
            addProperty("text", systemText.toString())
        }

        val sessionId = sessionId(credential.uid, openAi, input)
        val taskId = taskIdOf(sessionId, input)

        val parameters = JsonObject().apply {
            addProperty("enable_thinking", thinking)
            addProperty("max_tokens", QoderFailure.modelLimit(maxTokens, modelKey, modelEntry))
            val window = QoderCatalog.contextWindow(modelEntry)
            if (window > 0) addProperty("context_length", window)
        }

        val business = JsonObject().apply {
            addProperty("product", "app")
            addProperty("version", QoderCrypto.COSY_VERSION)
            addProperty("type", "agent")
            addProperty("id", taskId)
            addProperty("name", "")
            addProperty("begin_at", System.currentTimeMillis())
            addProperty("stage", "start")
            addProperty("model_key", modelKey)
        }

        val requestId = UUID.randomUUID().toString()
        val body = JsonObject().apply {
            addProperty("request_id", requestId)
            addProperty("request_set_id", taskId)
            addProperty("chat_record_id", requestId)
            addProperty("session_id", sessionId)
            addProperty("stream", true)
            addProperty("chat_task", "FREE_INPUT")
            addProperty("is_reply", true)
            addProperty("is_retry", false)
            addProperty("source", 1)
            addProperty("version", "3")
            addProperty("aliyun_user_type", "")
            add("parameters", parameters)
            add("business", business)
            addProperty("agent_id", "agent_common")
            addProperty("task_id", "common")
            addProperty("session_type", "app")
            modelConfig(modelKey, modelEntry, thinking)?.let { add("model_config", it) }
            add("system", JsonArray().apply { add(systemBlock) })
            add("messages", buildMessages(input, systemBlock))
        }

        val tools = convertTools(openAi.arrayOrNull("tools"), openAi.get("tool_choice"))
        if (tools != null && tools.size() > 0) body.add("tools", tools)
        return body
    }

    /** 是否开启思考（客户端显式 `enable_thinking=false` 或 `reasoning_effort=none` 时关）。 */
    private fun reasoningEnabled(openAi: JsonObject, modelEntry: JsonObject?): Boolean {
        val effort = openAi.stringOrNull("reasoning_effort")?.trim()?.lowercase().orEmpty()
        if (effort == "none" || effort == "minimal") return false
        val declared = modelEntry?.get("is_reasoning")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asBoolean }.getOrDefault(true)
        } ?: true
        if (!declared) return false
        // 预算很小的时候通常是想「别想了直接答」
        val budget = openAi.intOrNull("max_tokens") ?: 0
        if (effort.isEmpty() && budget in 1..1024) return false
        return true
    }

    /** `model_config`：上游按它选模型与计费口径。 */
    private fun modelConfig(modelKey: String, entry: JsonObject?, thinking: Boolean): JsonObject? {
        if (modelKey.isEmpty()) return null
        return JsonObject().apply {
            addProperty("key", modelKey)
            addProperty("display_name", QoderCatalog.displayName(entry, modelKey))
            val outer = entry?.stringOrNull("outer_provider").orEmpty()
            if (outer.isNotEmpty()) addProperty("outer_provider", outer) else addProperty("model", "")
            addProperty("format", entry?.stringOrNull("format").orEmpty().ifEmpty { "openai" })
            addProperty("is_vl", QoderCatalog.vision(entry))
            addProperty("is_reasoning", QoderCatalog.reasoning(entry) && thinking)
            addProperty("api_key", "")
            addProperty("url", "")
            addProperty("source", QoderCatalog.modelSource(entry).ifEmpty { "system" })
            addProperty("max_input_tokens", QoderCatalog.contextWindow(entry).takeIf { it > 0 } ?: 200_000L)
        }
    }

    /**
     * 把 OpenAI messages 重排成 Qoder 的形态。
     *
     * 返回值里第一条恒为 system（承载合并后的系统提示词），其余是 user / assistant / tool。
     */
    private fun buildMessages(input: JsonArray, systemBlock: JsonObject): JsonArray {
        val out = JsonArray()
        out.add(
            JsonObject().apply {
                addProperty("role", "system")
                add("content", JsonArray().apply { add(systemBlock) })
            },
        )

        val names = LinkedHashMap<String, String>()
        val seenIds = HashSet<String>()
        var open: MutableList<String>? = null
        var kept = HashSet<String>()
        var buffered = JsonArray()

        fun flushBuffered() {
            if (buffered.size() > 0) {
                out.add(userMessage(buffered))
                buffered = JsonArray()
            }
        }

        for ((index, element) in input.withIndex()) {
            val message = element.asObjectOrNull() ?: continue
            val role = message.stringOrNull("role").orEmpty()
            if (role == "system" || role == "developer") continue
            if (role == "user") {
                open = null
                kept = HashSet()
            }
            if (role != "user" && role != "tool" && buffered.size() > 0) flushBuffered()

            if (role == "tool") {
                val rawId = message.stringOrNull("tool_call_id").orEmpty().trim()
                val blocks = contentBlocks(message.get("content"), allowImages = true)
                val text = textOfBlocks(blocks)
                val images = JsonArray()
                for (block in blocks) {
                    val obj = block.asObjectOrNull() ?: continue
                    if (obj.stringOrNull("type").orEmpty() == "image_url") images.add(block)
                }
                val current = open
                val picked = when {
                    current == null -> -1
                    rawId.isNotEmpty() && current.contains(rawId) -> current.indexOf(rawId)
                    else -> openUnnamed(current, kept)
                }
                if (picked < 0 || current == null) {
                    // 没有对应的调用可答：把结果并进 user 轮，让模型至少能看到内容
                    buffered = appendText(buffered, text, images)
                    continue
                }
                val answered = current.removeAt(picked)
                var value = text
                if (images.size() > 0) {
                    val called = names[answered].orEmpty()
                    val of = if (called.isEmpty()) "tool call $answered" else "$called (tool call $answered)"
                    buffered.add(textBlock("[From the result of $of:]"))
                    for (image in images) buffered.add(image)
                    value += (if (value.trim().isEmpty()) "" else "\n\n") +
                        if (images.size() == 1) {
                            "[The tool returned an image; it follows in the next message.]"
                        } else {
                            "[The tool returned ${images.size()} images; they follow in the next message.]"
                        }
                }
                out.add(
                    JsonObject().apply {
                        addProperty("role", "tool")
                        addProperty("tool_call_id", answered)
                        addProperty("content", value)
                    },
                )
                continue
            }

            if (role == "assistant") {
                val rawCalls = message.arrayOrNull("tool_calls")
                if (rawCalls != null && rawCalls.size() > 0) {
                    val made = JsonArray()
                    val turned = ArrayList<String>()
                    for ((k, callElement) in rawCalls.withIndex()) {
                        val call = callElement.asObjectOrNull() ?: continue
                        val function = call.objOrNull("function") ?: continue
                        val name = function.stringOrNull("name").orEmpty().trim()
                        if (name.isEmpty()) continue
                        var id = call.stringOrNull("id").orEmpty().trim()
                        if (id.isEmpty()) id = deterministicCallId(index, k, call)
                        if (!seenIds.add(id)) continue
                        names[id] = name
                        turned.add(id)
                        val args = function.get("arguments")
                        made.add(
                            JsonObject().apply {
                                addProperty("id", id)
                                addProperty("type", "function")
                                add("function", JsonObject().apply {
                                    addProperty("name", name)
                                    add("arguments", args ?: com.google.gson.JsonPrimitive("{}"))
                                })
                            },
                        )
                        if (made.size() >= MAX_TOOL_CALLS) break
                    }
                    if (made.size() > 0) {
                        val callText = textOfBlocks(contentBlocks(message.get("content"), allowImages = false))
                        out.add(
                            JsonObject().apply {
                                addProperty("role", "assistant")
                                addProperty("content", callText)
                                add("tool_calls", made)
                            },
                        )
                        open = turned.toMutableList()
                        kept = HashSet()
                        // 后面紧跟的、确实答了本轮某个调用的 tool 消息算「已点名」，
                        // 这样丢 id 的结果不会抢走它们的答案
                        for (j in index + 1 until input.size()) {
                            val follow = input[j].asObjectOrNull() ?: break
                            if (follow.stringOrNull("role").orEmpty() != "tool") break
                            val id = follow.stringOrNull("tool_call_id").orEmpty().trim()
                            if (id.isNotEmpty() && turned.contains(id)) kept.add(id)
                        }
                        continue
                    }
                }
                val blocks = contentBlocks(message.get("content"), allowImages = false)
                if (blocks.size() > 0) {
                    out.add(
                        JsonObject().apply {
                            addProperty("role", "assistant")
                            add("content", blocks)
                        },
                    )
                }
                open = null
                kept = HashSet()
                continue
            }

            if (role != "user") continue
            var blocks = contentBlocks(message.get("content"), allowImages = true)
            if (buffered.size() > 0) {
                val merged = JsonArray()
                for (block in buffered) merged.add(block)
                for (block in blocks) merged.add(block)
                blocks = merged
                buffered = JsonArray()
            }
            if (blocks.size() > 0) out.add(userMessage(blocks))
        }
        flushBuffered()
        return out
    }

    private fun userMessage(blocks: JsonArray): JsonObject = JsonObject().apply {
        addProperty("role", "user")
        add("content", blocks)
        // 上游要求 user 轮同时带一份 contents，缺了可能 500
        add("contents", blocks.deepCopy())
    }

    private fun textBlock(text: String): JsonObject = JsonObject().apply {
        addProperty("type", "text")
        addProperty("text", text)
    }

    private fun appendText(buffered: JsonArray, text: String, images: JsonArray): JsonArray {
        val said = text.trim()
        if (said.isEmpty() && images.size() == 0) return buffered
        if (buffered.size() > 0) buffered.add(textBlock("\n\n"))
        if (said.isNotEmpty()) buffered.add(textBlock(said))
        for (image in images) buffered.add(image)
        return buffered
    }

    /** 找最早一个「本轮还没有别的结果点名」的调用，给丢了 id 的结果答。 */
    private fun openUnnamed(open: MutableList<String>?, kept: Set<String>): Int {
        if (open == null) return -1
        for (i in open.indices) if (!kept.contains(open[i])) return i
        return -1
    }

    /** 缺 id 的调用补一个确定性 id：同一段历史每次算出同一个值，工具结果才对得上。 */
    private fun deterministicCallId(at: Int, index: Int, call: JsonObject): String {
        val function = call.objOrNull("function")
        val name = function?.stringOrNull("name").orEmpty()
        val args = function?.get("arguments")?.let { element ->
            if (element.isJsonPrimitive) element.asString else element.toString()
        } ?: "{}"
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$at\u0000$index\u0000$name\u0000".toByteArray(Charsets.UTF_8))
        digest.update(args.toByteArray(Charsets.UTF_8))
        val hex = digest.digest().take(16).joinToString("") { "%02x".format(it) }
        return "call_$hex"
    }

    /** 把消息 content 摊平成块数组（字符串 → 一个 text 块；数组 → 逐块校验）。 */
    private fun contentBlocks(content: com.google.gson.JsonElement?, allowImages: Boolean): JsonArray {
        val out = JsonArray()
        if (content == null || content.isJsonNull) return out
        if (content.isJsonPrimitive) {
            val text = runCatching { content.asString }.getOrDefault("")
            if (text.isNotEmpty()) out.add(textBlock(text))
            return out
        }
        if (!content.isJsonArray) return out
        for (element in content.asJsonArray) {
            val part = element.asObjectOrNull() ?: continue
            when (part.stringOrNull("type").orEmpty()) {
                "text" -> {
                    val text = part.stringOrNull("text").orEmpty()
                    if (text.isNotEmpty()) out.add(textBlock(text))
                }
                "image_url" -> {
                    if (!allowImages) continue
                    val url = imageUrl(part) ?: continue
                    out.add(
                        JsonObject().apply {
                            addProperty("type", "image_url")
                            add("image_url", JsonObject().apply { addProperty("url", url) })
                        },
                    )
                }
                else -> Unit
            }
        }
        return out
    }

    /** 取图片地址：只接受 http/https 与 data URL，别的 scheme 一律丢。 */
    private fun imageUrl(part: JsonObject): String? {
        val raw = when (val value = part.get("image_url")) {
            null -> return null
            else -> when {
                value.isJsonPrimitive -> runCatching { value.asString }.getOrNull()
                value.isJsonObject -> value.asJsonObject.stringOrNull("url")
                else -> null
            }
        } ?: return null
        val url = raw.trim()
        if (url.isEmpty()) return null
        val lower = url.lowercase()
        return when {
            lower.startsWith("https://") || lower.startsWith("http://") -> url
            lower.startsWith("data:image/") -> url
            else -> null
        }
    }

    private fun textOfBlocks(blocks: JsonArray): String {
        val sb = StringBuilder()
        for (element in blocks) {
            val block = element.asObjectOrNull() ?: continue
            if (block.stringOrNull("type").orEmpty() != "text") continue
            sb.append(block.stringOrNull("text").orEmpty())
        }
        return sb.toString()
    }

    /** 消息 content 的纯文本（兼容字符串与块数组）。 */
    fun contentText(content: com.google.gson.JsonElement?): String {
        if (content == null || content.isJsonNull) return ""
        if (content.isJsonPrimitive) return runCatching { content.asString }.getOrDefault("")
        if (!content.isJsonArray) return ""
        val sb = StringBuilder()
        for (element in content.asJsonArray) {
            val part = element.asObjectOrNull() ?: continue
            val text = part.stringOrNull("text").orEmpty()
            if (text.isNotEmpty()) sb.append(text)
        }
        return sb.toString()
    }

    /**
     * 工具定义转换。
     *
     * `tool_choice: "none"` 时一个工具都不带（上游就不会调工具）；
     * 其余情况把工具原样转过去，`strict` 一律去掉（上游不认）。
     */
    private fun convertTools(tools: JsonArray?, toolChoice: com.google.gson.JsonElement?): JsonArray? {
        if (tools == null || tools.size() == 0) return null
        if (toolChoice != null && toolChoice.isJsonPrimitive) {
            val choice = runCatching { toolChoice.asString }.getOrDefault("")
            if (choice == "none") return null
        }
        val out = JsonArray()
        val names = HashSet<String>()
        for (element in tools) {
            val tool = element.asObjectOrNull() ?: continue
            val function = tool.objOrNull("function") ?: continue
            val name = function.stringOrNull("name").orEmpty().trim()
            if (name.isEmpty() || !names.add(name)) continue
            out.add(
                JsonObject().apply {
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", name)
                        addProperty("description", function.stringOrNull("description").orEmpty())
                        val parameters = function.get("parameters")
                        add(
                            "parameters",
                            if (parameters != null && parameters.isJsonObject) parameters else {
                                JsonObject().apply {
                                    addProperty("type", "object")
                                    add("properties", JsonObject())
                                }
                            },
                        )
                    })
                },
            )
        }
        return if (out.size() > 0) out else null
    }

    /**
     * 会话 id：由「账号 + 会话种子」确定性派生。
     *
     * 种子按优先级取：客户端给的 `prompt_cache_key` → `user` → 对话开头（system + 第一条 user）。
     * 全都没有就随机一个（说明客户端没给任何稳定标识，复用会话反而会串台）。
     *
     * 账号参与派生：同一个客户端会话换账号必须算另一段会话，否则两个账号的上下文会互相污染。
     */
    fun sessionId(accountScope: String, openAi: JsonObject, messages: JsonArray): String {
        val explicit = openAi.stringOrNull("prompt_cache_key")?.trim().orEmpty()
        val user = openAi.stringOrNull("user")?.trim().orEmpty()
        val seed = when {
            explicit.isNotEmpty() && explicit.length <= SEED_MAX -> "key\u0000$explicit"
            user.isNotEmpty() && user.length <= SEED_MAX -> "user\u0000$user"
            else -> {
                val opening = chatOpening(messages)
                if (opening.isEmpty()) return UUID.randomUUID().toString()
                "chat\u0000$opening"
            }
        }
        return uuidOf("$SESSION_DOMAIN\u0000$accountScope\u0000$seed")
    }

    /** 对话开头：全部 system 提示词 + 第一条 user 消息（用来给「没给会话标识」的客户端定型）。 */
    private fun chatOpening(messages: JsonArray): String {
        val systems = JsonArray()
        var first: com.google.gson.JsonElement? = null
        for (element in messages) {
            val message = element.asObjectOrNull() ?: continue
            val role = message.stringOrNull("role").orEmpty()
            if (role == "system" || role == "developer") {
                systems.add(com.google.gson.JsonPrimitive(contentText(message.get("content"))))
            } else if (first == null && role == "user") {
                first = message.get("content")
            }
        }
        if (systems.size() == 0 && first == null) return ""
        val pair = JsonArray().apply {
            add(systems)
            add(first ?: com.google.gson.JsonPrimitive(""))
        }
        return pair.toString()
    }

    /**
     * 任务 id：同一段会话里「同一条 user 提问」算同一个任务。
     *
     * 工具循环会重复同一条 user 消息，所以按「最后一条 user 消息的位置 + 内容」派生；
     * 用户下一句话内容不同 → 新任务。
     */
    fun taskIdOf(sessionId: String, messages: JsonArray): String {
        var at = -1
        var content: com.google.gson.JsonElement? = null
        for (i in messages.size() - 1 downTo 0) {
            val message = messages[i].asObjectOrNull() ?: continue
            if (message.stringOrNull("role").orEmpty() != "user") continue
            at = i
            content = message.get("content")
            break
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$SESSION_DOMAIN\u0000task\u0000$sessionId\u0000$at\u0000".toByteArray(Charsets.UTF_8))
        digest.update((content?.toString() ?: "").toByteArray(Charsets.UTF_8))
        return uuidOf(digest.digest())
    }

    private fun uuidOf(seed: String): String =
        uuidOf(MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8)))

    private fun uuidOf(hash: ByteArray): String {
        val hex = hash.take(16).joinToString("") { "%02x".format(it) }
        return hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) +
            "-" + hex.substring(16, 20) + "-" + hex.substring(20, 32)
    }

    /** 从请求体里取 `max_tokens` / `max_completion_tokens`（取较小的那个；都没有用默认值）。 */
    fun payloadLimit(openAi: JsonObject): Int {
        val a = openAi.intOrNull("max_tokens") ?: 0
        val b = openAi.intOrNull("max_completion_tokens") ?: 0
        return when {
            a > 0 && b > 0 -> minOf(a, b)
            a > 0 -> a
            b > 0 -> b
            else -> QoderFailure.DEFAULT_MAX_TOKENS
        }
    }

    /** 请求里有没有图片（模型不支持看图时要提前拒）。 */
    fun hasImages(openAi: JsonObject): Boolean {
        val messages = openAi.arrayOrNull("messages") ?: return false
        for (element in messages) {
            val message = element.asObjectOrNull() ?: continue
            val content = message.get("content") ?: continue
            if (!content.isJsonArray) continue
            for (part in content.asJsonArray) {
                val block = part.asObjectOrNull() ?: continue
                if (block.stringOrNull("type").orEmpty() == "image_url") return true
            }
        }
        return false
    }

    /** 解析请求体；不是合法 JSON 时返回 null。 */
    fun parse(openAiBody: String): JsonObject? =
        runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull()
}
