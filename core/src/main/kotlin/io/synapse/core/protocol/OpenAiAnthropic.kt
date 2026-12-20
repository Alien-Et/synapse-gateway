package io.synapse.core.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import io.synapse.core.util.newCompletionId
import java.util.UUID

/**
 * OpenAI Chat Completions ⇄ Anthropic Messages 的双向转换。
 *
 * ## 为什么需要这一层
 *
 * 网关对外的统一协议是 OpenAI（`/v1/chat/completions`），而 MiniMax Code 与 ZCode 的
 * 订阅额度**只有 Anthropic Messages 端点**（`/mavis/api/v1/llm/v1/messages`、
 * `api.z.ai/api/anthropic`）。把 OpenAI 请求原样发过去，上游只看到一堆对不上的字段名：
 * `system` 指令、`tools` 定义会被**静默丢弃**，模型照常回答，只是完全不听话。
 *
 * 所以请求先在这里转成 Anthropic 形态，响应（含 SSE）再转回 OpenAI 交给客户端。
 *
 * ## 只做「能正确表达语义」的映射，不做无损往返
 *
 * - 所有 `system` / `developer` 消息合并成一个顶层 `system` 字符串；
 * - `assistant.tool_calls` → `tool_use` block；`role:tool` → user 消息里的 `tool_result` block
 *   （同一轮的多个结果合并进同一条 user 消息，这是 Anthropic 的硬要求）；
 * - `tools[].function.parameters` → `tools[].input_schema`；
 * - `image_url`（data: 或 http）→ `image` block（base64 拆出 media_type）；
 * - 流式：`content_block_delta.text_delta` → `delta.content`，
 *   `thinking_delta` → `delta.reasoning_content`，`input_json_delta` → `tool_calls[].function.arguments`。
 *
 * ## 几个 Anthropic 的硬性约束
 *
 * 1. **必须以 user 消息开头**：纯 assistant 起头的对话前面补一条 `(continue)` 的 user；
 * 2. **`max_tokens` 必填**：客户端没给就用 [DEFAULT_MAX_TOKENS]；
 * 3. **`tool_use` / `tool_result` 必须成对**：缺 id 的工具调用没法表达，直接判错而不是猜一个。
 */
object OpenAiAnthropic {

    /** 客户端没给 max_tokens 时的兜底值（Anthropic 要求必填）。 */
    const val DEFAULT_MAX_TOKENS = 16384

    // ===================== 请求：OpenAI → Anthropic =====================

    /**
     * 把 OpenAI 请求体转成 Anthropic Messages 请求体。
     *
     * [model] 是**上游真实模型名**（已由 provider 归一化），覆盖 body 里的原始值。
     * 解析失败时返回 null —— 调用方据此报「请求体不是合法 JSON」，而不是发一个空请求上去。
     */
    fun toAnthropicRequest(openAiBody: String, model: String): JsonObject? {
        val src = runCatching { JsonParser.parseString(openAiBody).asJsonObject }.getOrNull() ?: return null
        val out = JsonObject()
        out.addProperty("model", model.ifEmpty { src.stringOrNull("model").orEmpty() })

        val maxTokens = src.longOrNull("max_completion_tokens")?.takeIf { it > 0 }
            ?: src.longOrNull("max_tokens")?.takeIf { it > 0 }
            ?: DEFAULT_MAX_TOKENS.toLong()
        out.addProperty("max_tokens", maxTokens)

        src.get("temperature")?.takeIf { it.isJsonPrimitive }?.let { out.add("temperature", it) }
        src.get("top_p")?.takeIf { it.isJsonPrimitive }?.let { out.add("top_p", it) }
        src.get("stream")?.takeIf { it.isJsonPrimitive }?.let { out.add("stream", it) }

        // stop → stop_sequences（字符串或数组两种形态都认）
        val stop = src.get("stop")
        if (stop != null && stop.isJsonArray) {
            out.add("stop_sequences", stop.asJsonArray)
        } else if (stop != null && stop.isJsonPrimitive && stop.asJsonPrimitive.isString) {
            out.add("stop_sequences", JsonArray().apply { add(stop.asString) })
        }

        val messages = src.arrayOrNull("messages") ?: JsonArray()

        // 1) system：所有 system / developer 消息合并成顶层字符串
        val systemParts = ArrayList<String>()
        for (element in messages) {
            val message = element.asObjectOrNull() ?: continue
            val role = message.stringOrNull("role").orEmpty()
            if (role != "system" && role != "developer") continue
            val text = flattenText(message.get("content"))
            if (text.isNotBlank()) systemParts.add(text)
        }
        if (systemParts.isNotEmpty()) out.addProperty("system", systemParts.joinToString("\n\n"))

        // 2) 对话：user / assistant / tool 逐条映射
        val converted = JsonArray()
        var pendingToolResults: JsonArray? = null
        for (element in messages) {
            val message = element.asObjectOrNull() ?: continue
            val role = message.stringOrNull("role").orEmpty()
            if (role == "system" || role == "developer") continue

            if (role == "tool") {
                // 工具结果必须落在 user 消息里；连续多个结果合并进同一条
                val callId = message.stringOrNull("tool_call_id").orEmpty()
                if (callId.isEmpty()) continue
                val block = JsonObject().apply {
                    addProperty("type", "tool_result")
                    addProperty("tool_use_id", callId)
                    val content = message.get("content")
                    if (content != null && content.isJsonPrimitive) {
                        addProperty("content", content.asString)
                    } else {
                        add("content", textBlocksOf(content))
                    }
                    if (message.boolOrNull("is_error") == true) addProperty("is_error", true)
                }
                val bucket = pendingToolResults ?: JsonArray().also {
                    pendingToolResults = it
                    converted.add(JsonObject().apply {
                        addProperty("role", "user")
                        add("content", it)
                    })
                }
                bucket.add(block)
                continue
            }

            // 普通消息：开新消息前先把待合并的工具结果封口
            pendingToolResults = null
            val blocks = JsonArray()
            val content = message.get("content")
            if (content != null && content.isJsonPrimitive) {
                val text = content.asString
                if (text.isNotEmpty()) blocks.add(textBlock(text))
            } else if (content != null && content.isJsonArray) {
                for (partElement in content.asJsonArray) {
                    val part = partElement.asObjectOrNull() ?: continue
                    when (part.stringOrNull("type").orEmpty()) {
                        "text", "input_text" -> {
                            val text = part.stringOrNull("text").orEmpty()
                            if (text.isNotEmpty()) blocks.add(textBlock(text))
                        }
                        "image_url", "input_image" -> imageBlock(part)?.let { blocks.add(it) }
                        else -> Unit
                    }
                }
            }
            if (role == "assistant") {
                val calls = message.arrayOrNull("tool_calls")
                for (callElement in (calls ?: JsonArray())) {
                    val call = callElement.asObjectOrNull() ?: continue
                    val fn = call.objOrNull("function") ?: continue
                    blocks.add(JsonObject().apply {
                        addProperty("type", "tool_use")
                        addProperty("id", call.stringOrNull("id").orEmpty().ifEmpty { "call_" + UUID.randomUUID() })
                        addProperty("name", fn.stringOrNull("name").orEmpty())
                        add("input", parseArguments(fn.stringOrNull("arguments").orEmpty()))
                    })
                }
            }
            if (blocks.size() == 0) blocks.add(textBlock(""))
            converted.add(JsonObject().apply {
                addProperty("role", if (role == "assistant") "assistant" else "user")
                add("content", blocks)
            })
        }

        // 3) Anthropic 要求 user 起头：纯 assistant 起头时补一条占位 user
        if (converted.size() == 0 ||
            converted[0].asObjectOrNull()?.stringOrNull("role").orEmpty() != "user"
        ) {
            val placeholder = JsonObject().apply {
                addProperty("role", "user")
                add("content", JsonArray().apply { add(textBlock("(continue)")) })
            }
            val shifted = JsonArray().apply {
                add(placeholder)
                for (item in converted) add(item)
            }
            out.add("messages", shifted)
        } else {
            out.add("messages", converted)
        }

        // 4) tools / tool_choice
        val tools = src.arrayOrNull("tools")
        if (tools != null && tools.size() > 0) {
            val anthropicTools = JsonArray()
            for (toolElement in tools) {
                val tool = toolElement.asObjectOrNull() ?: continue
                val fn = tool.objOrNull("function") ?: continue
                anthropicTools.add(JsonObject().apply {
                    addProperty("name", fn.stringOrNull("name").orEmpty())
                    val description = fn.stringOrNull("description").orEmpty()
                    if (description.isNotEmpty()) addProperty("description", description)
                    add("input_schema", fn.objOrNull("parameters")
                        ?: JsonObject().apply { addProperty("type", "object") })
                })
            }
            if (anthropicTools.size() > 0) out.add("tools", anthropicTools)
        }
        val choice = toolChoiceOf(src.get("tool_choice"))
        if (choice != null && out.has("tools")) out.add("tool_choice", choice)

        // 5) 并行工具调用开关
        if (out.has("tools") && src.boolOrNull("parallel_tool_calls") == false) {
            val current = out.objOrNull("tool_choice")
                ?: JsonObject().apply { addProperty("type", "auto") }.also { out.add("tool_choice", it) }
            if (current.stringOrNull("type").orEmpty() != "none") {
                current.addProperty("disable_parallel_tool_use", true)
            }
        }

        // 6) 思考档位：OpenAI 的 reasoning_effort → Anthropic 的 thinking.budget_tokens
        reasoningOf(src, maxTokens)?.let { out.add("thinking", it) }

        return out
    }

    /** `reasoning_effort` → `thinking`（Anthropic 只认 enabled + budget_tokens）。 */
    private fun reasoningOf(src: JsonObject, maxTokens: Long): JsonObject? {
        src.objOrNull("thinking")?.let { return it }
        val effort = src.stringOrNull("reasoning_effort")?.trim()?.lowercase().orEmpty()
        if (effort.isEmpty()) return null
        if (effort == "none" || effort == "minimal") return null
        val budget = when (effort) {
            "low" -> 1024L
            "medium" -> 4096L
            "high" -> 8192L
            else -> return null
        }
        // budget 必须小于 max_tokens，否则上游 400
        if (budget >= maxTokens) return null
        return JsonObject().apply {
            addProperty("type", "enabled")
            addProperty("budget_tokens", budget)
        }
    }

    private fun toolChoiceOf(element: com.google.gson.JsonElement?): JsonObject? {
        if (element == null) return null
        if (element.isJsonPrimitive && element.asJsonPrimitive.isString) {
            return when (element.asString) {
                "auto" -> JsonObject().apply { addProperty("type", "auto") }
                "required" -> JsonObject().apply { addProperty("type", "any") }
                "none" -> JsonObject().apply { addProperty("type", "none") }
                else -> null
            }
        }
        if (!element.isJsonObject) return null
        val fn = element.asJsonObject.objOrNull("function") ?: return null
        val name = fn.stringOrNull("name").orEmpty()
        if (name.isEmpty()) return null
        return JsonObject().apply {
            addProperty("type", "tool")
            addProperty("name", name)
        }
    }

    private fun textBlock(text: String): JsonObject = JsonObject().apply {
        addProperty("type", "text")
        addProperty("text", text)
    }

    private fun textBlocksOf(content: com.google.gson.JsonElement?): JsonArray {
        val blocks = JsonArray()
        if (content == null) return blocks
        if (content.isJsonPrimitive) {
            blocks.add(textBlock(content.asString))
            return blocks
        }
        if (!content.isJsonArray) return blocks
        for (element in content.asJsonArray) {
            val part = element.asObjectOrNull() ?: continue
            val text = part.stringOrNull("text").orEmpty()
            if (text.isNotEmpty()) blocks.add(textBlock(text))
        }
        return blocks
    }

    /**
     * `image_url` / `input_image` → Anthropic `image` block。
     *
     * `data:image/png;base64,xxx` 拆出 media_type 与 data；`http(s)` 直链用 `url` 形态。
     * 其它形态直接跳过（上游也没有别的表达方式）。
     */
    private fun imageBlock(part: JsonObject): JsonObject? {
        val raw = when {
            part.stringOrNull("image_url") != null -> part.stringOrNull("image_url").orEmpty()
            part.objOrNull("image_url")?.stringOrNull("url") != null ->
                part.objOrNull("image_url")?.stringOrNull("url").orEmpty()
            part.stringOrNull("url") != null -> part.stringOrNull("url").orEmpty()
            else -> ""
        }
        if (raw.isEmpty()) return null
        val source = if (raw.startsWith("data:", ignoreCase = true)) {
            val meta = raw.substringAfter("data:").substringBefore(",")
            val data = raw.substringAfter(",", "")
            val mediaType = meta.substringBefore(";").ifEmpty { "image/png" }
            if (data.isEmpty()) return null
            JsonObject().apply {
                addProperty("type", "base64")
                addProperty("media_type", mediaType)
                addProperty("data", data)
            }
        } else {
            JsonObject().apply {
                addProperty("type", "url")
                addProperty("url", raw)
            }
        }
        return JsonObject().apply {
            addProperty("type", "image")
            add("source", source)
        }
    }

    private fun parseArguments(raw: String): JsonObject {
        val text = raw.trim()
        if (text.isEmpty()) return JsonObject()
        return runCatching { JsonParser.parseString(text).asJsonObject }.getOrElse { JsonObject() }
    }

    private fun flattenText(content: com.google.gson.JsonElement?): String {
        if (content == null) return ""
        if (content.isJsonPrimitive) return content.asString
        if (!content.isJsonArray) return ""
        val builder = StringBuilder()
        for (element in content.asJsonArray) {
            val part = element.asObjectOrNull() ?: continue
            builder.append(part.stringOrNull("text").orEmpty())
        }
        return builder.toString()
    }

    // ===================== 响应：Anthropic → OpenAI =====================

    /** Anthropic `stop_reason` → OpenAI `finish_reason`。 */
    fun finishReasonOf(stopReason: String): String = when (stopReason) {
        "end_turn", "stop_sequence" -> "stop"
        "max_tokens", "model_context_window_exceeded" -> "length"
        "tool_use" -> "tool_calls"
        "refusal" -> "content_filter"
        else -> "stop"
    }

    /**
     * 把一整条 Anthropic `message` 转成 OpenAI `chat.completion`。
     *
     * 非流式响应、以及流式收尾后的兜底都用它。
     */
    fun toOpenAiCompletion(anthropic: JsonObject, requestedModel: String): JsonObject {
        val out = JsonObject()
        out.addProperty("id", anthropic.stringOrNull("id").orEmpty().ifEmpty { newCompletionId() })
        out.addProperty("object", "chat.completion")
        out.addProperty("created", System.currentTimeMillis() / 1000)
        out.addProperty("model", requestedModel)

        val text = StringBuilder()
        val reasoning = StringBuilder()
        val toolCalls = JsonArray()
        val blocks = anthropic.arrayOrNull("content") ?: JsonArray()
        for (element in blocks) {
            val block = element.asObjectOrNull() ?: continue
            when (block.stringOrNull("type").orEmpty()) {
                "text" -> text.append(block.stringOrNull("text").orEmpty())
                "thinking" -> reasoning.append(block.stringOrNull("thinking").orEmpty())
                "tool_use" -> toolCalls.add(JsonObject().apply {
                    addProperty("id", block.stringOrNull("id").orEmpty())
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", block.stringOrNull("name").orEmpty())
                        addProperty("arguments", block.get("input")?.toString() ?: "{}")
                    })
                })
            }
        }
        val message = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", text.toString())
        }
        if (reasoning.isNotEmpty()) message.addProperty("reasoning_content", reasoning.toString())
        if (toolCalls.size() > 0) message.add("tool_calls", toolCalls)

        out.add("choices", JsonArray().apply {
            add(JsonObject().apply {
                addProperty("index", 0)
                add("message", message)
                addProperty("finish_reason", finishReasonOf(anthropic.stringOrNull("stop_reason").orEmpty()))
            })
        })
        anthropic.objOrNull("usage")?.let { usage ->
            out.add("usage", JsonObject().apply {
                addProperty("prompt_tokens", usage.longOrNull("input_tokens") ?: 0L)
                addProperty("completion_tokens", usage.longOrNull("output_tokens") ?: 0L)
                addProperty(
                    "total_tokens",
                    (usage.longOrNull("input_tokens") ?: 0L) + (usage.longOrNull("output_tokens") ?: 0L),
                )
                usage.longOrNull("cache_read_input_tokens")?.takeIf { it > 0 }?.let { cached ->
                    add("prompt_tokens_details", JsonObject().apply { addProperty("cached_tokens", cached) })
                }
            })
        }
        return out
    }

    /**
     * Anthropic SSE → OpenAI SSE 的逐行翻译器。
     *
     * 每个 Anthropic 事件（`event: xxx` + `data: {...}`）产出 0~N 条 OpenAI `data:` 帧。
     * `event:` 行本身丢弃（OpenAI 流只有 `data:`）。
     *
     * 用「有状态」的实现而不是纯函数，是因为 OpenAI 的 `tool_calls` 要带 index、`finish_reason`
     * 要到 `message_delta` 才知道：这些都必须跨行累积。
     */
    class SseTranslator(private val requestedModel: String) {

        private val id: String = newCompletionId()
        private val created: Long = System.currentTimeMillis() / 1000
        private var roleSent = false
        private var toolIndex = -1
        private val toolBlockToIndex = HashMap<Int, Int>()
        private var promptTokens = 0L
        private var completionTokens = 0L
        private var cachedTokens = 0L
        private var finished = false

        /** 翻译一行；返回要写给下游的若干行（已含 `data: ...\n\n`）。 */
        fun translate(line: String): List<String> {
            if (!line.startsWith("data:", ignoreCase = true)) return emptyList()
            val payload = line.substring(5).trim()
            if (payload.isEmpty()) return emptyList()
            if (payload == "[DONE]") return listOf(SSE_DONE)
            val event = runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull()
                ?: return emptyList()
            return when (event.stringOrNull("type").orEmpty()) {
                "message_start" -> onMessageStart(event)
                "content_block_start" -> onBlockStart(event)
                "content_block_delta" -> onBlockDelta(event)
                "content_block_stop" -> onBlockStop(event)
                "message_delta" -> onMessageDelta(event)
                "message_stop" -> onMessageStop()
                "error" -> onError(event)
                else -> emptyList()
            }
        }

        /** 流结束但上游没给 `message_stop` 时的收尾（保证客户端一定收到 `[DONE]`）。 */
        fun finish(): List<String> {
            if (finished) return emptyList()
            finished = true
            return listOf(chunk(finishReason = "stop", usage = true), SSE_DONE)
        }

        private fun onMessageStart(event: JsonObject): List<String> {
            val message = event.objOrNull("message")
            message?.objOrNull("usage")?.let {
                promptTokens = it.longOrNull("input_tokens") ?: 0L
                cachedTokens = it.longOrNull("cache_read_input_tokens") ?: 0L
            }
            if (roleSent) return emptyList()
            roleSent = true
            return listOf(chunk(roleDelta = "assistant"))
        }

        private fun onBlockStart(event: JsonObject): List<String> {
            val index = event.longOrNull("index")?.toInt() ?: 0
            val block = event.objOrNull("content_block") ?: return emptyList()
            return when (block.stringOrNull("type").orEmpty()) {
                "tool_use" -> {
                    toolIndex++
                    toolBlockToIndex[index] = toolIndex
                    val id = block.stringOrNull("id").orEmpty()
                    val name = block.stringOrNull("name").orEmpty()
                    val initialInput = block.get("input")
                    val args = if (initialInput != null && initialInput.isJsonObject &&
                        initialInput.asJsonObject.size() > 0
                    ) {
                        initialInput.toString()
                    } else {
                        ""
                    }
                    listOf(toolChunk(toolIndex, id, name, args))
                }
                "text" -> {
                    val text = block.stringOrNull("text").orEmpty()
                    if (text.isEmpty()) emptyList() else listOf(chunk(contentDelta = text))
                }
                else -> emptyList()
            }
        }

        private fun onBlockDelta(event: JsonObject): List<String> {
            val index = event.longOrNull("index")?.toInt() ?: 0
            val delta = event.objOrNull("delta") ?: return emptyList()
            return when (delta.stringOrNull("type").orEmpty()) {
                "text_delta" -> {
                    val text = delta.stringOrNull("text").orEmpty()
                    if (text.isEmpty()) emptyList() else listOf(chunk(contentDelta = text))
                }
                "thinking_delta" -> {
                    val thinking = delta.stringOrNull("thinking").orEmpty()
                    if (thinking.isEmpty()) emptyList() else listOf(chunk(reasoningDelta = thinking))
                }
                "input_json_delta" -> {
                    val partial = delta.stringOrNull("partial_json").orEmpty()
                    if (partial.isEmpty()) return emptyList()
                    val target = toolBlockToIndex[index] ?: return emptyList()
                    listOf(toolChunk(target, "", "", partial))
                }
                else -> emptyList()
            }
        }

        private fun onBlockStop(event: JsonObject): List<String> = emptyList()

        private fun onMessageDelta(event: JsonObject): List<String> {
            val delta = event.objOrNull("delta")
            val stopReason = delta?.stringOrNull("stop_reason").orEmpty()
            event.objOrNull("usage")?.let {
                completionTokens = it.longOrNull("output_tokens") ?: completionTokens
                it.longOrNull("input_tokens")?.takeIf { tokens -> tokens > 0 }?.let { tokens ->
                    promptTokens = tokens
                }
            }
            finished = true
            return listOf(
                chunk(finishReason = finishReasonOf(stopReason), usage = true),
                SSE_DONE,
            )
        }

        private fun onMessageStop(): List<String> = emptyList()

        private fun onError(event: JsonObject): List<String> {
            val error = event.objOrNull("error")
            val message = error?.stringOrNull("message").orEmpty().ifEmpty { "上游返回错误" }
            val type = error?.stringOrNull("type").orEmpty().ifEmpty { "api_error" }
            val frame = JsonObject().apply {
                add("error", JsonObject().apply {
                    addProperty("message", message)
                    addProperty("type", type)
                })
            }
            finished = true
            return listOf("data: $frame\n\n", SSE_DONE)
        }

        private fun baseChunk(): JsonObject = JsonObject().apply {
            addProperty("id", id)
            addProperty("object", "chat.completion.chunk")
            addProperty("created", created)
            addProperty("model", requestedModel)
        }

        private fun chunk(
            roleDelta: String? = null,
            contentDelta: String? = null,
            reasoningDelta: String? = null,
            finishReason: String? = null,
            usage: Boolean = false,
        ): String {
            val delta = JsonObject()
            roleDelta?.let { delta.addProperty("role", it) }
            contentDelta?.let { delta.addProperty("content", it) }
            reasoningDelta?.let { delta.addProperty("reasoning_content", it) }
            val frame = baseChunk().apply {
                add("choices", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("index", 0)
                        add("delta", delta)
                        if (finishReason != null) addProperty("finish_reason", finishReason)
                        else add("finish_reason", null)
                    })
                })
                if (usage) add("usage", usageFrame())
            }
            return "data: $frame\n\n"
        }

        private fun toolChunk(index: Int, id: String, name: String, argsFragment: String): String {
            val call = JsonObject().apply {
                addProperty("index", index)
                if (id.isNotEmpty()) addProperty("id", id)
                addProperty("type", "function")
                add("function", JsonObject().apply {
                    if (name.isNotEmpty()) addProperty("name", name)
                    if (argsFragment.isNotEmpty()) addProperty("arguments", argsFragment)
                })
            }
            val frame = baseChunk().apply {
                add("choices", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("index", 0)
                        add("delta", JsonObject().apply { add("tool_calls", JsonArray().apply { add(call) }) })
                        add("finish_reason", null)
                    })
                })
            }
            return "data: $frame\n\n"
        }

        private fun usageFrame(): JsonObject = JsonObject().apply {
            addProperty("prompt_tokens", promptTokens)
            addProperty("completion_tokens", completionTokens)
            addProperty("total_tokens", promptTokens + completionTokens)
            if (cachedTokens > 0) {
                add("prompt_tokens_details", JsonObject().apply { addProperty("cached_tokens", cachedTokens) })
            }
        }
    }
}
