package io.synapse.core.provider.raccoon

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.firstString
import java.security.MessageDigest

/**
 * 小浣熊对话身份与请求体裁剪的纯函数集（对照上游桌面客户端行为逐函数复刻）。
 * 这些函数都不发网络请求，便于单测；真实调用链在 [RaccoonProvider.openChat]。
 */

// ---------------------------------------------------------------- 对话身份

/**
 * v4 形状的 UUID：种子哈希的前 16 字节 + 版本/变体位。
 * 上游桌面客户端的会话 id 就是这个形状；风控（200109「非官方客户端访问」）会看
 * 请求带的 X-RACCOON-Session-ID 长得像不像自家客户端发的。
 */
internal fun raccoonUuidish(seed: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8)).copyOf(16)
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    val h = bytes.joinToString("") { "%02x".format(it) }
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-" +
        "${h.substring(16, 20)}-${h.substring(20)}"
}

/** 消息 content 的文本（字符串或分段数组）。 */
internal fun raccoonTextOfContent(content: JsonElement?): String {
    if (content == null || content.isJsonNull) return ""
    if (content.isJsonPrimitive) return content.asString
    if (!content.isJsonArray) return ""
    val sb = StringBuilder()
    for (part in content.asJsonArray) {
        if (part.isJsonObject) {
            part.asJsonObject.get("text")?.takeIf { it.isJsonPrimitive }?.let { sb.append(it.asString) }
        }
    }
    return sb.toString()
}

/** 请求体里第一条用户消息的文本：会话 id 由「账号 + 首条用户消息」派生，多轮复用同一个 id。 */
internal fun raccoonFirstUserText(body: JsonObject?): String {
    val messages = body?.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return ""
    for (message in messages) {
        val obj = message.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        if (obj.firstString("role") == "user") return raccoonTextOfContent(obj.get("content")).trim()
    }
    return ""
}

/**
 * 一次对话的会话 id：同一段对话（首条用户消息相同）的每一轮复用同一个 id，
 * 与桌面客户端「一个会话一个 Session-ID」的行为一致。
 */
internal fun raccoonSessionFor(accountUid: String, body: JsonObject?): String {
    val first = raccoonFirstUserText(body)
    if (accountUid.isEmpty() || first.isEmpty()) return ""
    return raccoonUuidish("raccoon-session|$accountUid $first")
}

/** 轮次 id：数用户消息条数，一次提问的工具调用分步共享同一个 id，下一条提问换新的。 */
internal fun raccoonTurnOf(session: String, body: JsonObject?): String {
    val messages = body?.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return ""
    var users = 0
    for (message in messages) {
        val obj = message.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        if (obj.firstString("role") == "user") users++
    }
    if (users == 0) return ""
    return "$session-turn-$users"
}

// ---------------------------------------------------------------- 思考等级

/** 上游不吃 OpenAI 的 reasoning_effort，吃私有字段 raccoon_thinking_level（level_1…level_5），且每个模型的合法档位不同。 */
data class RaccoonThinkingLevel(val value: String, val label: String)

data class RaccoonThinking(
    val supported: Boolean,
    val canDisable: Boolean,
    val defaultLevel: String,
    val levels: List<RaccoonThinkingLevel>,
)

/** effort 名称 → 等级号（上游自己的文案：level_1 Minimal … level_5 Max）。 */
private val EFFORT_LEVEL = mapOf(
    "minimal" to 1, "low" to 2, "medium" to 3, "high" to 4, "max" to 5, "xhigh" to 5,
)

internal fun raccoonNormalizeThinking(raw: JsonElement?): RaccoonThinking? {
    if (raw == null || raw.isJsonNull || !raw.isJsonObject) return null
    val obj = raw.asJsonObject
    val levels = (obj.get("display_levels")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray())
        .mapNotNull { element ->
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val value = entry.firstString("value", "level").trim()
            val label = entry.firstString("label").trim()
            if (value.isEmpty()) null else RaccoonThinkingLevel(value, label)
        }
    val supported = obj.boolOrNull("supported") == true
    val canDisable = obj.boolOrNull("can_disable") == true
    val defaultLevel = obj.firstString("default_level").trim()
    if (!supported && levels.isEmpty()) return null
    return RaccoonThinking(supported, canDisable, defaultLevel, levels)
}

/** 读 level_N 里的 N：跳档发布的模型（level_1/3/5）也能正确排序。 */
internal fun raccoonLevelNumber(value: String): Int =
    Regex("^level[_-]?(\\d+)$", RegexOption.IGNORE_CASE).find(value.trim())?.groupValues?.get(1)?.toIntOrNull()
        ?: Int.MIN_VALUE

private fun levelsOf(thinking: RaccoonThinking): List<RaccoonThinkingLevel> =
    thinking.levels.sortedBy { raccoonLevelNumber(it.value) }

/**
 * effort 名 → 该模型发布的一个档位；模型没有这个档位时取再上一档，没有更高的取最高。
 * 模型一个档位都不发布时返回 null（请求保持原样）。
 */
internal fun raccoonLevelForEffort(effort: String?, thinking: RaccoonThinking?): String? {
    if (thinking == null || levelsOf(thinking).isEmpty()) return null
    val name = (effort ?: "").trim().lowercase()
    if (name.isEmpty()) return null
    if (name == "off" || name == "none") return if (thinking.canDisable) "off" else null
    val ordered = levelsOf(thinking)
    // 名称本身可以是档位（level_3）、档位号（3）或文案（Medium）
    val byName = ordered.firstOrNull { level ->
        level.value.lowercase() == name ||
            level.label.lowercase() == name ||
            (name.toIntOrNull() != null && raccoonLevelNumber(level.value) == name.toInt())
    }
    if (byName != null) return byName.value
    val target = EFFORT_LEVEL[name] ?: return null
    val numbers = ordered.map { raccoonLevelNumber(it.value) }
    return if (numbers.all { it != Int.MIN_VALUE }) {
        ordered.firstOrNull { raccoonLevelNumber(it.value) >= target }?.value
            ?: ordered.last().value
    } else {
        // 不是 level_N 形状的档位：按排序后的位置折算
        val index = ((ordered.size - 1) * (target - 1) + 2) / 4
        ordered.getOrNull(index)?.value
    }
}

/**
 * 把请求体改写成上游认的档位：effort 名换算后写进 raccoon_thinking_level，且 effort
 * 字段本身绝不外发——上游把它当成另一个旋钮，见到它思考量会明显缩水，所以哪怕
 * 没有匹配的档位也要把 effort 删掉。无可改写时返回 null。
 */
internal fun raccoonApplyThinkingLevel(bodyText: String, thinking: RaccoonThinking?): String? {
    if (bodyText.isBlank()) return null
    if (thinking == null || levelsOf(thinking).isEmpty()) return null
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    var changed = false
    val level = raccoonLevelForEffort(body.firstString("reasoning_effort"), thinking)
    if (level == "off") {
        // 上游的 "off" 拦不住默认就思考的模型（实测关掉反而更短），只能退回模型默认（删掉档位字段）
        if (body.has("raccoon_thinking_level")) {
            body.remove("raccoon_thinking_level")
            changed = true
        }
    } else if (level != null && body.firstString("raccoon_thinking_level") != level) {
        body.addProperty("raccoon_thinking_level", level)
        changed = true
    }
    if (body.has("reasoning_effort")) {
        body.remove("reasoning_effort")
        changed = true
    }
    return if (changed) body.toString() else null
}

/**
 * 在缓存的模型目录里找请求模型的思考档位。三种写法要能对上：目录里的 id（有的带 -p）、
 * 客户端请求的裸 id、带供应商前缀的 id。
 */
internal fun raccoonThinkingOf(modelId: String, models: List<RaccoonCatalogModel>): RaccoonThinking? {
    val id = modelId.trim()
    if (id.isEmpty()) return null
    val bare = if (id.contains("/")) id.substringAfterLast('/') else id
    val wanted = bare.trim().lowercase().removeSuffix("-p")
    if (wanted.isEmpty()) return null
    return models.firstOrNull { it.id.trim().lowercase().removeSuffix("-p") == wanted }?.thinking
}

// ---------------------------------------------------------------- 工具 schema

/** SenseTime 会把 `parameters: {}` 的工具整个 400 掉；补上 type: object 与空 properties。 */
internal fun raccoonObjectParams(bodyText: String): String? {
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    val tools = body.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    var changed = false
    for (tool in tools) {
        val fn = tool.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        val params = fn.get("parameters")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        if (params.has("type")) continue
        val fixed = JsonObject()
        fixed.addProperty("type", "object")
        for ((k, v) in params.entrySet()) fixed.add(k, v)
        if (!params.has("properties")) fixed.add("properties", JsonObject())
        fn.add("parameters", fixed)
        changed = true
    }
    return if (changed) body.toString() else null
}

/** 工具 schema 的 $ref 指回自身（直接或经多条引用）时，上游会在生成前 400「contains cyclic $ref」。 */
internal fun raccoonCyclicRefs(root: JsonObject): Set<String> {
    fun named(node: JsonElement, into: MutableSet<String>) {
        if (node.isJsonArray) {
            for (v in node.asJsonArray) named(v, into)
            return
        }
        if (!node.isJsonObject) return
        val obj = node.asJsonObject
        obj.get("\$ref")?.takeIf { it.isJsonPrimitive }?.let { into.add(it.asString) }
        for ((_, v) in obj.entrySet()) named(v, into)
    }

    // leads：每个引用指针 → 它所指的 schema 里又出现的所有引用
    val leads = HashMap<String, Set<String>>()
    val todo = ArrayDeque<String>()
    val rootRefs = mutableSetOf<String>()
    named(root, rootRefs)
    todo.addAll(rootRefs)
    while (todo.isNotEmpty()) {
        val ref = todo.removeLast()
        if (leads.containsKey(ref)) continue
        val found = mutableSetOf<String>()
        raccoonRefTarget(root, ref)?.let { named(it, found) }
        leads[ref] = found
        todo.addAll(found)
    }

    // 自环判定：从 ref 出发沿引用闭包能否回到自己
    fun back(ref: String): Boolean {
        val been = HashSet<String>()
        val queue = ArrayDeque<String>()
        leads[ref]?.forEach { queue.add(it) }
        while (queue.isNotEmpty()) {
            val next = queue.removeLast()
            if (next == ref) return true
            if (!been.add(next)) continue
            leads[next]?.forEach { queue.add(it) }
        }
        return false
    }
    return leads.keys.filter { back(it) }.toSet()
}

/** 解析 schema 内部的 JSON 指针（"#"、"#/$defs/X"），解析不到返回 null。 */
internal fun raccoonRefTarget(root: JsonObject, ref: String): JsonObject? {
    if (ref == "#") return root
    if (!ref.startsWith("#/")) return null
    var at: JsonElement = root
    for (raw in ref.substring(2).split("/")) {
        var key = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        key = key.replace("~1", "/").replace("~0", "~")
        val obj = at.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        at = obj.get(key) ?: return null
    }
    return at.takeIf { it.isJsonObject }?.asJsonObject
}

/**
 * 把 schema 里的循环引用就地展开：指针所指的定义写在原地，指针旁的旁注字段保留。
 * 超过深度的循环只写下一定义的类型（循环里的定义不写全，缺省即「任意」）。
 */
internal fun raccoonUncycled(schema: JsonObject, cyclic: Set<String>): JsonObject {
    val rest = JsonObject()
    for ((k, v) in schema.entrySet()) {
        if (k != "\$defs" && k != "definitions") rest.add(k, v)
    }
    val cycleDepth = 4
    val deepNodes = 1_000
    val refNodes = 20_000
    for (depth in cycleDepth downTo 1) {
        var left = if (depth > 1) deepNodes else refNodes
        fun walk(node: JsonElement, inside: Int): JsonElement {
            if (node.isJsonArray) {
                val out = JsonArray()
                for (v in node.asJsonArray) out.add(walk(v, inside))
                return out
            }
            if (!node.isJsonObject) return node
            val obj = node.asJsonObject
            left--
            if (left < 0 && depth > 1) return JsonObject()
            val ref = obj.get("\$ref")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val own = JsonObject()
            for ((k, v) in obj.entrySet()) {
                if (k == "\$ref" && ref.isNotEmpty()) continue
                own.add(k, walk(v, inside))
            }
            if (ref.isEmpty()) return own
            val at = if (ref == "#") rest else raccoonRefTarget(schema, ref)
            if (at == null) return own
            val turns = cyclic.contains(ref)
            if (left < 0 || (turns && inside >= depth)) {
                // 循环到此收口：只留下所指定义的类型，数组补一个空 items（任意元素）
                val end = JsonObject()
                val type = at.get("type")
                if (type?.isJsonPrimitive == true) {
                    end.addProperty("type", type.asString)
                    if (type.asString == "array") end.add("items", JsonObject())
                }
                for ((k, v) in own.entrySet()) end.add(k, v)
                return end
            }
            val expanded = walk(at, if (turns) inside + 1 else inside) as? JsonObject
            val out = JsonObject()
            expanded?.entrySet()?.forEach { (k, v) -> out.add(k, v) }
            for ((k, v) in own.entrySet()) out.add(k, v)
            return out
        }
        val out = walk(rest, 0)
        if (left >= 0 || depth == 1) return out as? JsonObject ?: rest
    }
    return rest
}

/** 请求体里带循环的工具展开裁剪；没有任何循环时返回 null（原样发送）。 */
internal fun raccoonUncycledTools(bodyText: String): String? {
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    val tools = body.get("tools")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    var changed = false
    for (tool in tools) {
        val fn = tool.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("function")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        val params = fn.get("parameters")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        val cyclic = raccoonCyclicRefs(params)
        if (cyclic.isEmpty()) continue
        fn.add("parameters", raccoonUncycled(params, cyclic))
        changed = true
    }
    return if (changed) body.toString() else null
}

// ---------------------------------------------------------------- 模型解析

/**
 * 请求模型 → 账号自己目录里的写法：目录里就是这个 id 就原样发；目录里只有另一种
 * 拼法（付费账号的 -p / 免费账号的裸 id）就换成目录写法；两种都没有返回 null——
 * 付费账号对不认识的 id 会静默换成默认模型计费（实测），所以宁可拒绝也不盲发。
 */
internal fun raccoonModelFor(requestedModel: String, ids: Collection<String>): String? {
    val asked = requestedModel.trim()
    if (asked.isEmpty()) return null
    val bare = if (asked.contains("/")) asked.substringAfterLast('/') else asked
    if (ids.contains(bare)) return asked
    val other = if (bare.endsWith("-p")) bare.removeSuffix("-p") else "$bare-p"
    return if (ids.contains(other)) other else null
}

// ---------------------------------------------------------------- 手机号密码登录

/** 密码端点认的国家码（登录页自己的区域表），之外的码上游直接拒。 */
internal val RACCOON_NATION_CODES = listOf("+852", "+853", "+86", "+81")
private const val RACCOON_DEFAULT_NATION = "+86"

/** 把用户输入拆成国家码 + 号码；没写 + 的按中国大陆处理，别的国家码如实报错不截断。 */
internal fun raccoonSplitPhone(raw: String): Pair<String, String> {
    val text = raw.trim().replace(Regex("[\\s-]"), "")
    if (!text.startsWith("+")) {
        if (!Regex("^\\d{6,15}$").matches(text)) throw IllegalArgumentException("手机号格式不正确")
        return RACCOON_DEFAULT_NATION to text
    }
    for (code in RACCOON_NATION_CODES) {
        if (!text.startsWith(code)) continue
        val phone = text.substring(code.length)
        if (!Regex("^\\d{6,15}$").matches(phone)) throw IllegalArgumentException("手机号格式不正确")
        return code to phone
    }
    throw IllegalArgumentException(
        "小浣熊的密码登录只支持 ${RACCOON_NATION_CODES.joinToString(" / ")}，不支持 $text",
    )
}
