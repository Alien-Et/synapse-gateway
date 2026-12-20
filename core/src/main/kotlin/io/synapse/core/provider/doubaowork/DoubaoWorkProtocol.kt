package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.util.UUID

/**
 * 豆包工作的请求组装、prompt 压缩、工具调用桥接与用量估算。
 *
 * ## 为什么要把 OpenAI 请求「压成一段话」
 *
 * 豆包网页版的 `/chat/completion` 只接受**一条文本消息**（外加图片附件），
 * 没有 messages 数组、没有 system 角色、没有 function calling。
 * 所以整段对话要序列化成一段 prompt，由模型扮演「只生成下一条回复的 assistant」。
 *
 * 这套做法有三个必然的后果，都在这里处理：
 *
 * 1. **角色语义靠前言声明**：system/developer 是「指令」、tool 是「外部工具返回的数据」；
 * 2. **工具调用靠 prompt 约定**：让模型只输出 `{"content":…,"tool_calls":[…]}` 这个 JSON，
 *    再在本地解析回 OpenAI 的 `tool_calls`；
 * 3. **单条消息有硬上限**（[MAX_CHARS]）：超了要逐级裁剪，而不是直接报错。
 *
 * ## 压缩是三级降级，不是一刀切
 *
 * 先裁历史条数与单条长度 → 再裁得更狠 → 最后只留最后一条消息 + 工具名。
 * 每一级都保留前言与后缀（它们承载工具协议），只压 payload 本身 ——
 * 丢了前言，模型就不知道该怎么输出工具调用，工具桥接会全线失效。
 */
internal object DoubaoWorkProtocol {

    /** 上游单条消息的硬上限（字符）。 */
    const val MAX_CHARS = 262_144

    /** 我们自己留的安全线：贴到上限附近容易被上游判超长。 */
    const val SAFE_CHARS = 240_000

    /** 只发图片不配文字时的中性默认指令。 */
    const val DEFAULT_IMAGE_PROMPT = "请看这张图片并说明内容。"

    /**
     * 工具传输协议（写进 prompt）。
     *
     * 措辞刻意强调「只输出一个完整 JSON 对象、不加 Markdown」：
     * 模型很爱把 JSON 包进 ```json 代码块，那会让本地解析多一层容错（见 [extractToolJson]）。
     */
    private const val TOOL_INSTRUCTION =
        "工具传输协议：需要调用外部工具时，只输出一个完整 JSON 对象，不加 Markdown、不加解释，格式为" +
            "{\"content\":\"要说的文字或空字符串\",\"tool_calls\":[{\"name\":\"工具名\",\"arguments\":{}}]}。" +
            "工具名和参数必须严格使用 tools 中给出的名称与 parameters Schema；只能提出调用，不要编造执行结果。" +
            "tool_choice 为 required 或指定了工具名时必须返回对应调用；parallel_tool_calls 为 false 时最多一个。" +
            "tool_choice 为 auto 且无需调用工具时，直接输出答复正文，不要包成 JSON。"

    private val FENCE_RE = Regex("```[a-zA-Z]*\\s*([\\s\\S]*?)```")
    private val SALVAGE_CONTENT_RE = Regex("\"content\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\")")
    private val EXAMPLE_PUNCT_RE = Regex("[：:，,、（(]\\s*$")
    private val SENTENCE_END_RE = Regex("[。！？.!?]\\s*$")
    private val ACTION_VERB_RE = Regex("(?i)tool|调用|执行|读取|运行")

    /** 一次请求的解析结果。 */
    data class Prepared(
        val model: String,
        val stream: Boolean,
        val reasoningEffort: String,
        /** 最终发给豆包的整段文本。 */
        val prompt: String,
        val promptTruncated: Boolean,
        val tools: JsonArray?,
        val toolsEnabled: Boolean,
        /** `"auto"` / `"required"` / `{"type":"function",...}`。 */
        val toolChoice: Any?,
        val parallel: Boolean,
        val structured: Boolean,
        val jsonObject: Boolean,
        /** 最后一条 user 消息里的图片地址。 */
        val images: List<String>,
        val conversation: List<JsonObject>,
        val instructions: List<JsonObject>,
        val preamble: String,
        val suffix: String,
        val responseFormat: JsonObject?,
    )

    // ------------------------------------------------------------------ 组装

    /**
     * 把 OpenAI 请求体解析成 [Prepared]。
     *
     * 会顺手校验强制工具选择（`tool_choice=required` 或指定工具名时，
     * `tools` 里必须有对应声明）—— 这种错误在本地报 400 比发上去让模型瞎猜好。
     */
    fun prepareRequest(input: JsonObject?, resolvedModel: String): Prepared {
        if (input == null) throw DoubaoWorkApi.Failure(400, "invalid_request", "请求体不是对象")
        val rawChoice: Any? = when {
            input.get("tool_choice") == null || input.get("tool_choice").isJsonNull -> "auto"
            input.get("tool_choice").isJsonPrimitive -> input.get("tool_choice").asString
            input.get("tool_choice").isJsonObject -> input.get("tool_choice").asJsonObject
            else -> "auto"
        }
        val tools = validateForcedTools(input.arrayOrNull("tools"), rawChoice)
        val model = resolvedModel.trim().ifEmpty { input.stringOrNull("model").orEmpty().trim() }
        if (model.isEmpty()) throw DoubaoWorkApi.Failure(400, "invalid_request", "请求缺少 model")
        val rawMessages = input.arrayOrNull("messages")
        if (rawMessages == null || rawMessages.size() == 0) {
            throw DoubaoWorkApi.Failure(400, "invalid_request", "请求缺少 messages")
        }

        val normalized = ArrayList<JsonObject>(rawMessages.size())
        val messageImages = ArrayList<List<String>>(rawMessages.size())
        for (element in rawMessages) {
            val message = element.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw DoubaoWorkApi.Failure(400, "invalid_request", "messages 里有非对象元素")
            val images = ArrayList<String>()
            normalized.add(normalizeMessage(message, images))
            messageImages.add(images)
        }

        val toolsEnabled = tools != null && tools.size() > 0 && rawChoice != "none"
        val parallel = !input.has("parallel_tool_calls") ||
            runCatching { input.get("parallel_tool_calls").asBoolean }.getOrDefault(true)

        val format = input.objOrNull("response_format")
        val formatType = format?.stringOrNull("type").orEmpty()
        val structured = formatType.isNotEmpty() && formatType != "text"
        val jsonObject = formatType == "json_object"

        val instructions = ArrayList<JsonObject>()
        val conversation = ArrayList<JsonObject>()
        var lastUserImages: List<String> = emptyList()
        for (index in normalized.indices) {
            val message = normalized[index]
            val role = message.stringOrNull("role").orEmpty().ifEmpty { "user" }
            if (role == "system" || role == "developer") {
                instructions.add(JsonObject().apply {
                    addProperty("role", role)
                    addProperty("content", message.stringOrNull("content").orEmpty())
                })
            } else {
                conversation.add(message)
                if (role == "user") lastUserImages = messageImages[index]
            }
        }

        val preamble = StringBuilder()
        preamble.append("你在一次 API 调用中扮演 assistant，只生成下一条回复。下面是一个 JSON，其中 messages 是完整对话历史。")
            .append("保留历史中的事实与结论；system 与 developer 角色的内容是指令，tool 角色的内容是外部工具已返回的数据。")
            .append("不要复述这个 JSON，也不要输出角色标签。所有工具都由调用方执行，不要尝试使用你自己的内置工具去完成这些操作。\n")
        when {
            toolsEnabled -> preamble.append(TOOL_INSTRUCTION).append('\n')
            jsonObject -> preamble.append("只输出一个合法 JSON 对象，不加 Markdown。\n")
            formatType == "json_schema" && format != null -> {
                val schema = format.objOrNull("json_schema")?.get("schema")
                if (schema != null && !schema.isJsonNull) {
                    preamble.append("只输出符合下面这个 JSON Schema 的 JSON，不加 Markdown：")
                        .append(schema.toString()).append('\n')
                }
            }
        }
        val budget = input.get("max_completion_tokens")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        }?.takeIf { it > 0 } ?: input.get("max_tokens")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        }?.takeIf { it > 0 } ?: 0
        if (budget > 0) preamble.append("回复长度预算约 ").append(budget).append(" token。\n")

        val payload = JsonObject().apply {
            add("messages", JsonArray().apply { conversation.forEach { add(it) } })
            if (instructions.isNotEmpty()) {
                add("instructions", JsonArray().apply { instructions.forEach { add(it) } })
            }
            if (toolsEnabled && tools != null) {
                add("tools", tools)
                add("tool_choice", choiceToJson(rawChoice))
                addProperty("parallel_tool_calls", parallel)
            }
            if (structured && format != null) add("response_format", format)
        }

        val pre = preamble.toString()
        val suffix = if (toolsEnabled) {
            "\n现在输出下一条 assistant 回复。tool_choice=" + jsonLiteral(rawChoice) +
                "；parallel_tool_calls=" + parallel + "。"
        } else {
            ""
        }
        val needsPreamble = toolsEnabled || structured || instructions.isNotEmpty()
        val original = if (needsPreamble) pre + payload.toString() + suffix else plainText(conversation)
        var prompt = original

        // 三级降级：每级都保留前言与后缀，只压 payload
        if (prompt.length > SAFE_CHARS) {
            prompt = pre + compactPayload(payload, 12, 4000, 4000, 40) + suffix
        }
        if (prompt.length > SAFE_CHARS) {
            prompt = pre + compactPayload(payload, 6, 2000, 2000, 20) + suffix
        }
        if (prompt.length > SAFE_CHARS) {
            val last = conversation.lastOrNull()
                ?: JsonObject().apply { addProperty("role", "user"); addProperty("content", "") }
            val minimal = JsonObject().apply {
                add("messages", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", last.stringOrNull("role").orEmpty().ifEmpty { "user" })
                        addProperty("content", last.stringOrNull("content").orEmpty().take(2000))
                    })
                })
                if (toolsEnabled && tools != null) {
                    add("tools", JsonArray().apply {
                        for (index in 0 until minOf(20, tools.size())) {
                            val function = tools[index].takeIf { it.isJsonObject }?.asJsonObject
                                ?.objOrNull("function")
                            add(JsonObject().apply { addProperty("name", function?.stringOrNull("name").orEmpty()) })
                        }
                    })
                    add("tool_choice", choiceToJson(rawChoice))
                }
            }
            prompt = pre + minimal.toString() + suffix
        }
        if (prompt.length > MAX_CHARS) {
            throw DoubaoWorkApi.Failure(
                400,
                "prompt_too_long",
                "这次请求的正文有 ${prompt.length} 个字符，超过豆包单条消息上限 $MAX_CHARS 个字符。" +
                    "请精简对话历史、缩短系统提示词或减少工具定义后重试。",
            )
        }

        var effort = effortName(input.get("reasoning_effort"))
        if (effort.isEmpty()) {
            effort = effortName(input.objOrNull("reasoning")?.get("effort"))
        }

        return Prepared(
            model = model,
            stream = input.get("stream")?.let { it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false) } ?: false,
            reasoningEffort = effort,
            prompt = prompt,
            promptTruncated = prompt != original,
            tools = if (toolsEnabled) tools else null,
            toolsEnabled = toolsEnabled,
            toolChoice = rawChoice,
            parallel = parallel,
            structured = structured,
            jsonObject = jsonObject,
            images = lastUserImages,
            conversation = conversation,
            instructions = instructions,
            preamble = pre,
            suffix = suffix,
            responseFormat = if (structured) format else null,
        )
    }

    private fun choiceToJson(choice: Any?): com.google.gson.JsonElement = when (choice) {
        is JsonObject -> choice
        is String -> com.google.gson.JsonPrimitive(choice)
        null -> com.google.gson.JsonPrimitive("auto")
        else -> com.google.gson.JsonPrimitive(choice.toString())
    }

    private fun jsonLiteral(value: Any?): String = when (value) {
        is JsonObject, is JsonArray, is Number, is Boolean -> value.toString()
        null -> "\"auto\""
        else -> "\"" + value.toString() + "\""
    }

    /** 从 `reasoning_effort` 取档位名：字符串直接用，数字按 [DoubaoWorkModels.EFFORT_NAMES] 映射。 */
    private fun effortName(raw: com.google.gson.JsonElement?): String {
        if (raw == null || !raw.isJsonPrimitive) return ""
        val primitive = raw.asJsonPrimitive
        if (primitive.isString) return primitive.asString.trim()
        if (primitive.isNumber) {
            return DoubaoWorkModels.EFFORT_NAMES[primitive.asInt] ?: ""
        }
        return ""
    }

    /**
     * 压缩 payload（历史条数 / 单条长度 / 指令长度 / 工具数量）。
     *
     * 工具压缩时只保留**参数名与类型**：完整 JSON Schema 太长，
     * 而模型只需要知道「有哪些参数」，具体校验由调用方做。
     */
    private fun compactPayload(
        payload: JsonObject,
        historyLimit: Int,
        messageLimit: Int,
        instructionLimit: Int,
        toolLimit: Int,
    ): String {
        val out = JsonObject()
        payload.arrayOrNull("messages")?.let { messages ->
            val kept = JsonArray()
            val start = maxOf(0, messages.size() - historyLimit)
            for (index in start until messages.size()) {
                val message = messages[index].takeIf { it.isJsonObject }?.asJsonObject ?: continue
                kept.add(JsonObject().apply {
                    addProperty("role", message.stringOrNull("role").orEmpty().ifEmpty { "user" })
                    addProperty("content", message.stringOrNull("content").orEmpty().take(messageLimit))
                    message.get("tool_calls")?.let { add("tool_calls", it) }
                    message.get("tool_call_id")?.let { add("tool_call_id", it) }
                })
            }
            out.add("messages", kept)
        }
        payload.arrayOrNull("instructions")?.let { instructions ->
            val kept = JsonArray()
            for (element in instructions) {
                val instruction = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                kept.add(JsonObject().apply {
                    addProperty("role", instruction.stringOrNull("role").orEmpty().ifEmpty { "system" })
                    addProperty("content", instruction.stringOrNull("content").orEmpty().take(instructionLimit))
                })
            }
            out.add("instructions", kept)
        }
        payload.arrayOrNull("tools")?.let { tools ->
            val kept = JsonArray()
            for (index in 0 until minOf(toolLimit, tools.size())) {
                val function = tools[index].takeIf { it.isJsonObject }?.asJsonObject
                    ?.objOrNull("function")
                val properties = function?.objOrNull("parameters")?.objOrNull("properties")
                val compactProperties = JsonObject()
                properties?.let { props ->
                    var count = 0
                    for ((name, value) in props.entrySet()) {
                        if (count >= 12) break
                        val entry = value.takeIf { element -> element.isJsonObject }?.asJsonObject
                        val type = entry?.stringOrNull("type").orEmpty().ifEmpty { "string" }
                        compactProperties.add(name, JsonObject().apply { addProperty("type", type) })
                        count++
                    }
                }
                kept.add(JsonObject().apply {
                    addProperty("name", function?.stringOrNull("name").orEmpty())
                    addProperty("description", function?.stringOrNull("description").orEmpty().take(200))
                    add("parameters", JsonObject().apply {
                        addProperty("type", "object")
                        if (compactProperties.size() > 0) add("properties", compactProperties)
                    })
                })
            }
            out.add("tools", kept)
            payload.get("tool_choice")?.let { out.add("tool_choice", it) }
            payload.get("parallel_tool_calls")?.let { out.add("parallel_tool_calls", it) }
        }
        payload.get("response_format")?.let { out.add("response_format", it) }
        return out.toString()
    }

    /**
     * 归一化一条消息：content 里可能是字符串、文本片段数组、图片片段数组。
     *
     * 图片单独抽出来（豆包要求附件走独立的 `attachment_block`），文本拼成一段。
     */
    private fun normalizeMessage(message: JsonObject, imagesOut: MutableList<String>): JsonObject {
        val role = message.stringOrNull("role").orEmpty().ifEmpty { "user" }
        val content = StringBuilder()
        val rawContent = message.get("content")
        when {
            rawContent == null || rawContent.isJsonNull -> Unit
            rawContent.isJsonPrimitive -> content.append(rawContent.asString)
            rawContent.isJsonArray -> {
                for (element in rawContent.asJsonArray) {
                    if (element.isJsonPrimitive) {
                        content.append(element.asString)
                        continue
                    }
                    val part = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    when (part.stringOrNull("type").orEmpty()) {
                        "text", "input_text" -> content.append(part.stringOrNull("text").orEmpty())
                        "image_url", "input_image" -> {
                            val raw = part.get("image_url")
                            val url = when {
                                raw == null || raw.isJsonNull -> part.stringOrNull("url").orEmpty()
                                raw.isJsonPrimitive -> raw.asString
                                raw.isJsonObject -> raw.asJsonObject.stringOrNull("url").orEmpty()
                                else -> ""
                            }
                            if (url.isNotEmpty()) imagesOut.add(url)
                        }
                    }
                }
            }
            else -> content.append(rawContent.toString())
        }

        return JsonObject().apply {
            addProperty("role", role)
            addProperty("content", content.toString())
            message.arrayOrNull("tool_calls")?.let { calls ->
                if (calls.size() > 0) {
                    add("tool_calls", JsonArray().apply {
                        for (element in calls) {
                            val call = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val function = call.objOrNull("function")
                            add(JsonObject().apply {
                                addProperty("id", call.stringOrNull("id").orEmpty())
                                addProperty("type", "function")
                                add("function", JsonObject().apply {
                                    addProperty("name", function?.stringOrNull("name").orEmpty())
                                    addProperty("arguments", function?.stringOrNull("arguments").orEmpty().ifEmpty { "{}" })
                                })
                            })
                        }
                    })
                }
            }
            message.stringOrNull("tool_call_id").orEmpty().takeIf { it.isNotEmpty() }?.let {
                addProperty("tool_call_id", it)
            }
        }
    }

    /**
     * 纯文本对话（无 system / 无工具 / 无结构化输出时用）。
     *
     * 单条消息直接返回原文 —— 只包一层「用户：」前缀会让模型以为自己在读聊天记录，
     * 回答风格会变得像在转述别人说的话。
     */
    private fun plainText(conversation: List<JsonObject>): String {
        if (conversation.isEmpty()) return ""
        if (conversation.size == 1) return conversation[0].stringOrNull("content").orEmpty()
        val builder = StringBuilder()
        for ((index, message) in conversation.withIndex()) {
            if (index > 0) builder.append("\n\n")
            val role = message.stringOrNull("role").orEmpty().ifEmpty { "user" }
            val label = when (role) {
                "user" -> "用户"
                "assistant" -> "助手"
                "tool" -> "工具"
                else -> role
            }
            builder.append(label).append('：').append(message.stringOrNull("content").orEmpty())
        }
        return builder.toString()
    }

    // ------------------------------------------------------------------ 上游请求体

    /**
     * 组装 `/chat/completion` 的请求体。
     *
     * 这一坨字段看起来冗余（`conversation_init_ext` / `model_config` / `aggregate_params`
     * 里都重复了 `model_item_key` 与 `reasoning_effort`），但网页端就是全部带上发出去的：
     * 少任何一处，上游都可能回落到默认模型或默认档位，而不是报错 —— 那种静默降级最难排查。
     */
    fun upstreamBody(
        botId: String,
        prepared: Prepared,
        selected: DoubaoWorkModels.Selected,
        attachments: JsonArray,
    ): JsonObject {
        val nowMs = System.currentTimeMillis()
        val bot = botId.trim().ifEmpty { DoubaoWorkApi.FALLBACK_BOT }
        val blocks = JsonArray()
        if (attachments.size() > 0) {
            blocks.add(JsonObject().apply {
                addProperty("block_type", 10052)
                add("content", JsonObject().apply {
                    add("attachment_block", JsonObject().apply { add("attachments", attachments) })
                    addProperty("pc_event_block", "")
                })
                addProperty("block_id", UUID.randomUUID().toString())
                addProperty("parent_id", "")
                add("meta_info", JsonArray())
                add("extra_info", JsonObject())
                add("append_fields", JsonArray())
            })
        }
        var text = prepared.prompt
        if (text.isBlank() && prepared.images.isNotEmpty()) text = DEFAULT_IMAGE_PROMPT
        blocks.add(JsonObject().apply {
            addProperty("block_type", 10000)
            addProperty("block_id", UUID.randomUUID().toString())
            addProperty("parent_id", "")
            add("content", JsonObject().apply {
                add("text_block", JsonObject().apply {
                    addProperty("text", text)
                    addProperty("icon_url", "")
                    addProperty("icon_url_dark", "")
                    addProperty("summary", "")
                })
                addProperty("pc_event_block", "")
            })
            add("meta_info", JsonArray())
            add("extra_info", JsonObject())
            add("append_fields", JsonArray())
        })

        val entry = selected.entry
        val extraParams = entry.extraParams.deepCopy()
        val providerId = extraParams.stringOrNull("provider_id").orEmpty()

        val option = JsonObject().apply {
            addProperty("need_create_conversation", true)
            addProperty("send_message_scene", "")
            addProperty("create_time_ms", nowMs)
            addProperty("unique_key", UUID.randomUUID().toString())
            addProperty("agent_mode", entry.agentMode)
            addProperty("need_deep_think", entry.itemId)
            addProperty("conversation_mode", 2)
            add("conversation_init_option", JsonObject().apply { addProperty("need_ack_conversation", true) })
            add("conversation_init_ext", JsonObject().apply {
                addProperty("model_item_key", entry.key)
                addProperty("mode_id", entry.modeId)
                addProperty("reasoning_effort", selected.level.toString())
            })
            add("model_config", JsonObject().apply {
                addProperty("model_item_key", entry.key)
                add("model_extra_params", extraParams)
                addProperty("reasoning_effort", selected.level)
            })
            add("aggregate_params", JsonObject().apply {
                addProperty("conversation_mode", "2")
                addProperty("mode_id", entry.modeId)
                addProperty("model_item_key", entry.key)
                addProperty("agent_mode", entry.agentMode.toString())
                addProperty("reasoning_effort", selected.level.toString())
                addProperty("provider_id", providerId)
            })
            // 让上游按增量帧推（CHUNK_DELTA），否则每帧都带完整文本，流量翻几倍
            add("sse_recv_event_options", JsonObject().apply { addProperty("support_chunk_delta", true) })
            addProperty("support_lazy_fetch_stream", false)
            add("recovery_option", JsonObject().apply {
                addProperty("is_recovery", false)
                addProperty("req_create_time_sec", nowMs / 1000L)
                addProperty("append_sse_event_scene", 0)
            })
            addProperty("message_from", 0)
            addProperty("scene_type", 0)
            addProperty("collect_id", "")
            addProperty("is_audio", false)
            addProperty("answer_with_suggest", false)
            addProperty("tts_switch", false)
            addProperty("click_clear_context", false)
            addProperty("from_suggest", false)
            addProperty("is_regen", false)
            addProperty("is_replace", false)
            addProperty("disable_sse_cache", false)
            addProperty("select_text_action", "")
            addProperty("start_seq", 0)
            add("regen_query_id", JsonArray())
            add("edit_query_id", JsonArray())
            addProperty("regen_instruction", "")
            addProperty("is_ai_playground", false)
            addProperty("is_old_user", false)
            addProperty("message_storage_type", 0)
            add("related_deleted_message_ids", JsonObject())
            add("connector_info_list", JsonArray())
        }

        return JsonObject().apply {
            add("client_meta", JsonObject().apply {
                addProperty("bot_id", bot)
                addProperty("conversation_id", "")
                addProperty("local_conversation_id", "local_" + UUID.randomUUID().toString().replace("-", ""))
                addProperty("last_section_id", "")
                addProperty("last_message_index", 0)
                add("local_permissions", JsonArray())
            })
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("local_message_id", UUID.randomUUID().toString())
                    addProperty("message_status", 0)
                    add("content_block", blocks)
                })
            })
            add("option", option)
            add("chat_ability", JsonObject())
            add("user_context", JsonArray())
            add("ext", JsonObject().apply {
                addProperty("is_finish", "1")
                addProperty("agent_mode", entry.agentMode.toString())
                addProperty("use_deep_think", entry.itemId.toString())
            })
        }
    }

    // ------------------------------------------------------------------ 工具桥接

    /** 文本是否「看起来像工具 JSON」（决定流式时要不要先缓冲）。 */
    fun looksLikeToolJson(text: String?): Boolean {
        val head = trimStart(text)
        if (head.isEmpty()) return false
        if (head.startsWith("{") || head.startsWith("```")) return true
        val brace = head.indexOf('{')
        if (brace > 0 && brace < 200) {
            val before = head.substring(0, brace)
            // 「我需要调用工具：」后面跟 JSON 是工具调用；「示例如下：」后面跟 JSON 是正文
            if (EXAMPLE_PUNCT_RE.containsMatchIn(before)) return false
            if (SENTENCE_END_RE.containsMatchIn(before)) return false
            return ACTION_VERB_RE.containsMatchIn(before)
        }
        return false
    }

    /** 首字符是否已足够判断「这是正文还是 JSON」（流式缓冲的提前放行判据）。 */
    fun decided(text: String?): Boolean {
        val head = trimStart(text)
        if (head.isEmpty()) return false
        if (head.startsWith("{")) return true
        if (head.startsWith("`")) return head.startsWith("```")
        return true
    }

    private fun trimStart(text: String?): String {
        if (text == null) return ""
        var index = 0
        while (index < text.length && text[index].isWhitespace()) index++
        return text.substring(index)
    }

    /**
     * 把模型的整段回复解成 OpenAI 的 `assistant` 消息。
     *
     * 四种情况：
     * 1. 没开工具：原样当正文（开了结构化输出还要校验 JSON）；
     * 2. 干净的 JSON：直接解析；
     * 3. JSON 被截断/包裹：走 [salvageToolReply] 抢救 `tool_calls` 数组；
     * 4. 完全是正文：若 `tool_choice` 强制要工具则报错，否则当正文返回。
     */
    fun decodeReply(rawText: String?, prepared: Prepared): JsonObject {
        val text = rawText.orEmpty()
        if (!prepared.toolsEnabled) {
            return validateStructured(
                JsonObject().apply {
                    addProperty("role", "assistant")
                    if (text.isEmpty()) add("content", com.google.gson.JsonNull.INSTANCE) else addProperty("content", text)
                },
                prepared,
                false,
            )
        }
        val extracted = extractToolJson(text)
        if (extracted != null) return finishToolReply(extracted, prepared)

        val trimmed = text.trim()
        if (!trimmed.startsWith("{") && !trimmed.contains("tool_calls")) {
            if (requiresTool(prepared)) {
                throw DoubaoWorkApi.Failure(502, "invalid_tool_response", "豆包没有按要求返回工具调用")
            }
            return validateStructured(
                JsonObject().apply {
                    addProperty("role", "assistant")
                    if (text.isEmpty()) add("content", com.google.gson.JsonNull.INSTANCE) else addProperty("content", text)
                },
                prepared,
                false,
            )
        }
        salvageToolReply(trimmed)?.let { return finishToolReply(it, prepared) }
        if (requiresTool(prepared)) {
            throw DoubaoWorkApi.Failure(502, "invalid_tool_response", "豆包的工具回复不是合法 JSON")
        }
        val recovered = salvageContent(trimmed)
        val finalText = recovered.ifEmpty { text }
        return JsonObject().apply {
            addProperty("role", "assistant")
            if (finalText.isEmpty()) add("content", com.google.gson.JsonNull.INSTANCE)
            else addProperty("content", finalText)
        }
    }

    /**
     * 校验强制工具选择。
     *
     * `tool_choice=required` 或指定工具名时，`tools` 里必须有对应声明 ——
     * 否则模型无从调用，发上去只会得到一段解释性正文，看起来像「模型不听话」。
     */
    private fun validateForcedTools(tools: JsonArray?, choice: Any?): JsonArray? {
        if (choice !is JsonObject && choice != "required") return tools
        val named = choice is JsonObject
        val wanted = if (named) functionToolName(choice as JsonObject) else ""
        if (named && wanted.isEmpty()) {
            throw DoubaoWorkApi.Failure(400, "invalid_request", "tool_choice 必须指定有效的 function.name")
        }
        val valid = JsonArray()
        var declared = false
        if (tools != null) {
            for (element in tools) {
                val tool = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val name = functionToolName(tool)
                if (name.isEmpty()) continue
                valid.add(tool)
                if (name == wanted) declared = true
            }
        }
        if (valid.size() == 0 || (named && !declared)) {
            throw DoubaoWorkApi.Failure(
                400,
                "invalid_request",
                if (named) "tool_choice 指定的工具必须在 tools 中有效声明"
                else "tool_choice=required 时 tools 中必须声明至少一个有效函数工具",
            )
        }
        return valid
    }

    private fun functionToolName(tool: JsonObject?): String {
        if (tool == null) return ""
        val type = tool.get("type")
        if (type == null || !type.isJsonPrimitive || type.asString != "function") return ""
        val name = tool.objOrNull("function")?.get("name") ?: return ""
        if (!name.isJsonPrimitive || !name.asJsonPrimitive.isString) return ""
        val text = name.asString
        // 前后有空格说明上游工具名本身就不规范，宁可判无效也不猜
        return if (text == text.trim()) text else ""
    }

    private fun requiresTool(prepared: Prepared): Boolean =
        prepared.toolChoice == "required" || prepared.toolChoice is JsonObject

    /** 从回复里挖 JSON 对象：优先代码块、其次整段、最后首尾大括号之间。 */
    private fun extractToolJson(text: String?): JsonObject? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val attempts = ArrayList<String>(3)
        FENCE_RE.find(trimmed)?.let { attempts.add(it.groupValues[1].trim()) }
        attempts.add(trimmed)
        val first = trimmed.indexOf('{')
        val last = trimmed.lastIndexOf('}')
        if (first >= 0 && last > first) attempts.add(trimmed.substring(first, last + 1))
        for (candidate in attempts) {
            if (candidate.isEmpty() || !candidate.startsWith("{")) continue
            val parsed = runCatching { JsonParser.parseString(candidate).asJsonObject }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun salvageContent(text: String?): String {
        if (text == null) return ""
        val match = SALVAGE_CONTENT_RE.find(text) ?: return ""
        return runCatching {
            JsonParser.parseString("{\"v\":" + match.groupValues[1] + "}").asJsonObject
                .stringOrNull("v").orEmpty()
        }.getOrDefault("")
    }

    /**
     * 抢救被截断的 `tool_calls` 数组：按括号配对逐个抠出完整的调用对象。
     *
     * 模型输出到一半被上游掐断时，`tool_calls` 里前面的调用往往已经完整 ——
     * 全丢掉等于让用户白等一次，所以能救几个算几个。
     */
    private fun salvageToolReply(text: String?): JsonObject? {
        if (text == null) return null
        val start = text.indexOf("tool_calls")
        if (start < 0) return null
        val bracket = text.indexOf('[', start)
        if (bracket < 0) return null

        val items = ArrayList<String>()
        var depth = 0
        var itemStart = -1
        var inString = false
        var escape = false
        for (index in bracket until text.length) {
            val ch = text[index]
            if (escape) {
                escape = false
                continue
            }
            if (ch == '\\') {
                if (inString) escape = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            when (ch) {
                '{' -> {
                    if (depth == 1) itemStart = index
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 1 && itemStart >= 0) {
                        items.add(text.substring(itemStart, index + 1))
                        itemStart = -1
                    }
                    if (depth == 0) break
                }
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) break
                }
            }
        }

        val calls = JsonArray()
        for (raw in items) {
            val call = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: continue
            if (call.stringOrNull("name").orEmpty().trim().isNotEmpty()) calls.add(call)
        }
        if (calls.size() == 0) return null
        return JsonObject().apply {
            addProperty("content", salvageContent(text))
            add("tool_calls", calls)
        }
    }

    /**
     * 把模型给的调用整理成 OpenAI 形状。
     *
     * **丢弃未声明的工具名而不是整体报错**：靠 prompt 约束的模型多轮之后偶尔会漏写或拼错
     * 工具名，全盘拒绝等于让一次好调用陪葬。只有 `tool_choice` 强制时才算错。
     */
    private fun finishToolReply(reply: JsonObject, prepared: Prepared): JsonObject {
        val calls = reply.arrayOrNull("tool_calls") ?: JsonArray()
        val declared = HashSet<String>()
        prepared.tools?.forEach { element ->
            val name = functionToolName(element.takeIf { it.isJsonObject }?.asJsonObject).trim()
            if (name.isNotEmpty()) declared.add(name)
        }

        val outCalls = JsonArray()
        for (element in calls) {
            val call = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val rawName = call.get("name")
            val name = if (rawName != null && rawName.isJsonPrimitive && rawName.asJsonPrimitive.isString) {
                rawName.asString.trim()
            } else {
                ""
            }
            if (name.isEmpty() || !declared.contains(name)) continue
            val rawArgs = call.get("arguments")
            val args = when {
                rawArgs == null || rawArgs.isJsonNull -> "{}"
                rawArgs.isJsonPrimitive && rawArgs.asJsonPrimitive.isString -> rawArgs.asString
                else -> rawArgs.toString()
            }
            outCalls.add(JsonObject().apply {
                addProperty("id", "call_" + UUID.randomUUID().toString().replace("-", ""))
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    addProperty("name", name)
                    addProperty("arguments", args)
                })
            })
        }

        if (prepared.toolChoice == "required" && outCalls.size() == 0) {
            throw DoubaoWorkApi.Failure(502, "invalid_tool_response", "豆包返回的工具调用缺少有效的工具名")
        }
        (prepared.toolChoice as? JsonObject)?.let { choice ->
            val requiredName = choice.objOrNull("function")?.stringOrNull("name").orEmpty()
            val found = outCalls.any {
                it.takeIf { e -> e.isJsonObject }?.asJsonObject
                    ?.objOrNull("function")?.stringOrNull("name").orEmpty().trim() == requiredName
            }
            if (!found) throw DoubaoWorkApi.Failure(502, "invalid_tool_response", "豆包没有返回指定的工具调用")
        }
        if (!prepared.parallel && outCalls.size() > 1) {
            throw DoubaoWorkApi.Failure(502, "invalid_tool_response", "豆包返回了多个工具调用")
        }

        val rawContent = reply.get("content")
        return JsonObject().apply {
            addProperty("role", "assistant")
            if (rawContent == null || rawContent.isJsonNull) {
                add("content", com.google.gson.JsonNull.INSTANCE)
            } else {
                addProperty("content", rawContent.asString)
            }
            if (outCalls.size() > 0) add("tool_calls", outCalls)
        }.let { validateStructured(it, prepared, outCalls.size() > 0) }
    }

    /** 结构化输出（`response_format`）校验：不合规直接报错，别把非 JSON 当成功返回。 */
    private fun validateStructured(message: JsonObject, prepared: Prepared, hasToolCalls: Boolean): JsonObject {
        if (!prepared.structured || hasToolCalls) return message
        var text = message.stringOrNull("content").orEmpty().trim()
        if (text.startsWith("```")) {
            FENCE_RE.find(text)?.let { text = it.groupValues[1].trim() }
        }
        if (prepared.jsonObject) {
            if (runCatching { JsonParser.parseString(text).asJsonObject }.isSuccess) {
                message.addProperty("content", text)
                return message
            }
            throw DoubaoWorkApi.Failure(502, "invalid_json_response", "豆包没有返回合法 JSON 对象")
        }
        val ok = when {
            text.startsWith("{") -> runCatching { JsonParser.parseString(text).asJsonObject }.isSuccess
            text.startsWith("[") -> runCatching { JsonParser.parseString(text).asJsonArray }.isSuccess
            else -> false
        }
        if (!ok) throw DoubaoWorkApi.Failure(502, "invalid_json_response", "豆包回复不是合法 JSON")
        message.addProperty("content", text)
        return message
    }

    // ------------------------------------------------------------------ 用量

    /**
     * 估算 token 数（CJK 按 1 字 1 token，其余按 4 字符 1 token）。
     *
     * 只是给用户看的量级参考：上游不给用量，而精确分词要带一份词表，
     * 为一个显示字段背几 MB 数据不值得。
     */
    fun estimateTokens(text: String?): Int {
        if (text.isNullOrEmpty()) return 0
        var cjk = 0
        for (c in text) {
            if (c.code in 0x3040..0x30ff || c.code in 0x3400..0x9fff ||
                c.code in 0xac00..0xd7af || c.code in 0xf900..0xfaff || c.code in 0xff00..0xffef
            ) {
                cjk++
            }
        }
        return Math.ceil(cjk + (text.length - cjk) / 4.0).toInt()
    }

    /** 组装 usage 字段；上游给了真实计数就优先用真实值。 */
    fun buildUsage(prepared: Prepared?, output: String, reported: JsonObject?): JsonObject {
        val completionTokens = estimateTokens(output)
        val promptTokens = if (reported != null &&
            reported.get("system_prompt")?.isJsonPrimitive == true &&
            reported.get("messages")?.isJsonPrimitive == true
        ) {
            val system = reported.get("system_prompt").asInt
            val messages = reported.get("messages").asInt
            val skills = reported.get("skills")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            val tools = reported.get("tools")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
            maxOf(0, system + messages + skills + tools)
        } else {
            estimateTokens(prepared?.prompt)
        }
        return JsonObject().apply {
            addProperty("prompt_tokens", promptTokens)
            addProperty("completion_tokens", completionTokens)
            addProperty("total_tokens", promptTokens + completionTokens)
            if (promptTokens > 0) {
                add("prompt_tokens_details", JsonObject().apply { addProperty("cached_tokens", 0) })
            }
        }
    }
}
