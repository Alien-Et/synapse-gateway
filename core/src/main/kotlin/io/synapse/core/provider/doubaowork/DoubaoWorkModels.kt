package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.util.Locale

/**
 * 豆包工作的模型目录、思考档位与倍率。
 *
 * ## 为什么模型 id 要「洗干净」
 *
 * 上游的 `model_item_key` 是 `person-deepseek-v4-1-flash-261017` 这种带**日期后缀**的内部键，
 * 而且同一家模型在不同时间会换后缀。直接拿它当对外 id，结果是：
 *
 * - 用户在客户端配好的模型名过一周就 404；
 * - 模型列表里同一个模型出现两条（换后缀前后各一条）。
 *
 * 所以对外 id 走 [slugify]：剥掉日期后缀、按 [STABLE_IDS] 映射成稳定别名。
 * **上游真实键单独存在 `key` 里**，请求时用它 —— 两者不能混。
 *
 * ## 思考档位是数字
 *
 * 上游用 `reasoning_effort` 数字（3=low … 8=auto），不是字符串。客户端传的是字符串，
 * 这里做双向映射；客户端没传或传了不存在的档位，落到该模型的默认档。
 */
internal object DoubaoWorkModels {

    const val PROVIDER_ID = "doubaowork"

    private const val LIMIT = 256

    /** 上游档位号 → 对外档位名。 */
    val EFFORT_NAMES: Map<Int, String> = linkedMapOf(
        3 to "low",
        4 to "medium",
        5 to "high",
        6 to "xhigh",
        7 to "max",
        8 to "auto",
    )

    val EFFORT_LEVELS: Map<String, Int> = EFFORT_NAMES.entries.associate { (level, name) -> name to level }

    /**
     * 带日期后缀的上游键 → 稳定别名。
     *
     * 只收录**已经观测到**的：猜出来的别名一旦和上游未来的键冲突，会静默选错模型。
     * 没收录的走 [slugify] 的通用规则（剥日期 + 去 `person-` 前缀）。
     */
    private val STABLE_IDS: Map<String, String> = mapOf(
        "person-qwen4-max" to "qwen4-max",
        "person-qwen-4-max" to "qwen4-max",
        "person-qwen3-8-max" to "qwen3-8-max",
        "person-qwen-3.8-max" to "qwen3-8-max",
        "person-qwen3-8-flash" to "qwen3-8-flash",
        "person-qwen-3.8-flash" to "qwen3-8-flash",
        "person-mimo-v2-6-pro" to "mimo-v2-6-pro",
        "person-mimo-v2.6-pro" to "mimo-v2-6-pro",
        "person-mimo-v2-6-flash" to "mimo-v2-6-flash",
        "person-mimo-v2.6-flash" to "mimo-v2-6-flash",
        "person-glm-5-4" to "glm-5-4",
        "person-glm-5.4" to "glm-5-4",
        "person-glm-5-3" to "glm-5-3",
        "person-glm-5.3" to "glm-5-3",
        "person-glm-5-3-flash" to "glm-5-3-flash",
        "person-glm-5.3-flash" to "glm-5-3-flash",
        "person-kimi-k3" to "kimi-k3",
        "person-kimi-k3-1-pro" to "kimi-k3-1-pro",
        "person-kimi-k3.1-pro" to "kimi-k3-1-pro",
        "person-kimi-k3-1-pro-highspeed" to "kimi-k3-1-pro-highspeed",
        "person-deepseek-v4-pro-ga" to "deepseek-v4-pro-ga",
        "person-deepseek-v4-pro" to "deepseek-v4-pro",
        "person-deepseek-v4-1-flash" to "deepseek-v4-1-flash",
        "person-deepseek-v4.1-flash" to "deepseek-v4-1-flash",
    )

    private val RATE_X = Regex("(\\d+(?:\\.\\d+)?)\\s*[xX×]")
    private val RATE_BEI = Regex("(\\d+(?:\\.\\d+)?)\\s*倍")
    private val DATE_SUFFIX = Regex("-(261017|261111|260813|261010|\\d{6})$")

    /** 一个模型的全部信息。 */
    data class Entry(
        /** 对外稳定 id（`glm-5-3` 这种）。 */
        val id: String,
        val name: String,
        /** 上游真实 `model_item_key`（带日期后缀），请求时用它。 */
        val key: String,
        val itemId: Int,
        val modeId: String,
        val agentMode: Int,
        val extraParams: JsonObject,
        /** 档位名 → 上游档位号。 */
        val levels: Map<String, Int>,
        val defaultEffort: String,
        val contextWindow: Int,
        val tag: String,
        val rate: Double?,
        val free: Boolean,
        val rateText: String,
    ) {
        fun toMetaJson(observedAt: Long): JsonObject = JsonObject().apply {
            addProperty("name", name)
            addProperty("displayName", name)
            addProperty("key", key)
            addProperty("itemId", itemId)
            addProperty("modeId", modeId)
            addProperty("agentMode", agentMode)
            if (extraParams.size() > 0) add("extraParams", extraParams)
            if (contextWindow > 0) addProperty("contextWindow", contextWindow)
            addProperty("multimodal", true)
            if (levels.isNotEmpty()) {
                add("efforts", JsonArray().apply { levels.keys.forEach { add(it) } })
                add("levelMap", JsonObject().apply { levels.forEach { (k, v) -> addProperty(k, v) } })
            }
            if (defaultEffort.isNotEmpty()) addProperty("defaultEffort", defaultEffort)
            if (tag.isNotEmpty()) addProperty("tag", tag)
            if (rateText.isNotEmpty()) addProperty("rateText", rateText)
            val r = rate
            if (r != null && r.isFinite()) {
                addProperty("doubaoRate", r)
                addProperty("multiplier", r)
                addProperty("free", r == 0.0)
            } else if (free) {
                addProperty("doubaoRate", 0.0)
                addProperty("multiplier", 0.0)
                addProperty("free", true)
            }
            if (observedAt > 0) addProperty("catalogObservedAt", observedAt)
        }

        companion object {
            /** 从保存的 meta 还原（账号池里只存 meta，重启后靠它重建 Entry）。 */
            fun fromMeta(id: String, meta: JsonObject?): Entry? {
                if (meta == null) return null
                val key = meta.stringOrNull("key").orEmpty().trim()
                if (key.isEmpty()) return null
                val levels = LinkedHashMap<String, Int>()
                meta.objOrNull("levelMap")?.let { map ->
                    for ((k, v) in map.entrySet()) {
                        val level = runCatching { v.asInt }.getOrNull() ?: 0
                        if (level > 0) levels[k] = level
                    }
                }
                if (levels.isEmpty()) {
                    meta.arrayOrNull("efforts")?.forEach { element ->
                        val name = runCatching { element.asString }.getOrNull().orEmpty()
                        EFFORT_LEVELS[name]?.let { levels[name] = it }
                    }
                }
                var def = meta.stringOrNull("defaultEffort").orEmpty()
                if (def.isEmpty() || !levels.containsKey(def)) {
                    def = levels.keys.firstOrNull().orEmpty()
                }
                val extra = meta.objOrNull("extraParams")?.deepCopy() ?: JsonObject()
                val ctx = meta.get("contextWindow")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asInt }.getOrNull()
                } ?: 256_000
                if (!extra.has("total_window_size") && ctx > 0) {
                    extra.addProperty("total_window_size", ctx.toString())
                }
                if (!extra.has("memory_profile")) {
                    extra.addProperty("memory_profile", if (ctx >= 300_000) "300k_230" else "256k")
                }
                val rate = meta.get("multiplier")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asDouble }.getOrNull()
                }
                return Entry(
                    id = id,
                    name = meta.stringOrNull("name").orEmpty().ifEmpty { id },
                    key = key,
                    itemId = meta.get("itemId")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asInt }.getOrNull()
                    } ?: 10001,
                    modeId = meta.stringOrNull("modeId").orEmpty().ifEmpty { "3" },
                    agentMode = meta.get("agentMode")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asInt }.getOrNull()
                    } ?: 1,
                    extraParams = extra,
                    levels = levels,
                    defaultEffort = def,
                    contextWindow = ctx,
                    tag = meta.stringOrNull("tag").orEmpty(),
                    rate = rate,
                    free = meta.get("free")?.takeIf { it.isJsonPrimitive }?.let {
                        runCatching { it.asBoolean }.getOrNull()
                    } ?: false,
                    rateText = meta.stringOrNull("rateText").orEmpty(),
                )
            }
        }
    }

    /** 一次选中的模型 + 档位。 */
    data class Selected(val entry: Entry, val effort: String, val level: Int)

    // ------------------------------------------------------------------ 解析

    /** 上游标签里的倍率（`0.95x` / `1.44倍` / `免费`）。 */
    private data class RateInfo(val rate: Double?, val free: Boolean, val text: String)

    private fun normalizeFullwidth(raw: String?): String {
        if (raw == null) return ""
        val builder = StringBuilder(raw.length)
        for (c in raw) {
            when {
                c in '０'..'９' -> builder.append((c.code - 0xfee0).toChar())
                c == '．' -> builder.append('.')
                c == 'ｘ' || c == 'Ｘ' -> builder.append('x')
                else -> builder.append(c)
            }
        }
        return builder.toString().trim()
    }

    private fun readRate(tags: JsonArray?): RateInfo {
        if (tags == null) return RateInfo(null, false, "")
        for (element in tags) {
            val tag = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val text = normalizeFullwidth(tag.stringOrNull("text").orEmpty())
            if (text.isEmpty()) continue
            val rate = rateFromText(text)
            if (rate != null) return RateInfo(rate, rate == 0.0, text)
            if (text.contains("免费")) return RateInfo(null, true, text)
        }
        return RateInfo(null, false, "")
    }

    private fun rateFromText(raw: String): Double? {
        val text = normalizeFullwidth(raw)
        for (pattern in listOf(RATE_X, RATE_BEI)) {
            val match = pattern.find(text) ?: continue
            val value = match.groupValues[1].toDoubleOrNull() ?: continue
            if (value.isFinite() && value >= 0) return value
        }
        return null
    }

    /**
     * 上游键 → 对外稳定 id。
     *
     * 纯数字键是「模式键」（0=极速 / 3=专家 / 5=专业 / 9=自动），直接映射成可读名；
     * 其它键先剥日期后缀，再查 [STABLE_IDS]，最后按通用规则清洗。
     */
    fun slugify(name: String?, key: String?): String {
        val k = key?.trim().orEmpty()
        if (k.matches(Regex("\\d+"))) {
            return when (k.toInt()) {
                0 -> "fast"
                3 -> "expert"
                5 -> "pro"
                9 -> "auto"
                else -> {
                    val fromName = (name ?: "").replace(Regex("[^a-zA-Z0-9.]+"), "-")
                        .lowercase(Locale.ROOT).trim('-')
                    if (fromName.any { it in 'a'..'z' }) fromName else "mode-$k"
                }
            }
        }
        val bare = DATE_SUFFIX.replace(k, "")
        STABLE_IDS[bare]?.let { return it }
        STABLE_IDS[k]?.let { return it }
        val fromKey = bare.replaceFirst(Regex("^person-"), "")
        val base = if (fromKey.matches(Regex("(?i)^[a-z0-9-]+$"))) fromKey else (name ?: k)
        return base.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9.]+"), "-").trim('-')
    }

    private fun toEntry(item: JsonObject?, modeId: String, modeAgentMode: Int): Entry? {
        if (item == null) return null
        // 需要升级套餐才能用的模型直接排除：留在列表里只会让用户点了报错
        val subscribe = item.objOrNull("subscribe_config")
        if (subscribe != null && subscribe.get("need_upgrade")?.let {
                it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
            } == true
        ) {
            return null
        }
        if (item.get("needUpgrade")?.let {
                it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
            } == true
        ) {
            return null
        }
        val key = item.stringOrNull("model_item_key").orEmpty()
            .ifEmpty { item.stringOrNull("key").orEmpty() }
            .trim()
        if (key.isEmpty()) return null
        // 只保留办公（office）模式的模型：其它模式是写作/翻译等专用入口，走同一条对话协议会答非所问
        val modes = item.arrayOrNull("conversation_mode_list") ?: item.arrayOrNull("modes")
        if (modes != null && modes.size() > 0) {
            val hasOffice = modes.any { runCatching { it.asString }.getOrNull() == "office" }
            if (!hasOffice) return null
        }
        val name = item.stringOrNull("name").orEmpty().ifEmpty { key }
        val id = slugify(name, key)
        if (id.isEmpty()) return null

        val levels = LinkedHashMap<String, Int>()
        val reasoning = item.objOrNull("reasoning_effort_config")
        val options = reasoning?.arrayOrNull("option_list")
        if (options != null) {
            for (element in options) {
                val option = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val level = option.get("level")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asInt }.getOrNull()
                } ?: 0
                val effort = EFFORT_NAMES[level] ?: continue
                if (!levels.containsKey(effort)) levels[effort] = level
            }
        } else {
            item.arrayOrNull("levels")?.forEach { element ->
                val level = runCatching { element.asInt }.getOrNull() ?: 0
                val effort = EFFORT_NAMES[level]
                if (effort != null && !levels.containsKey(effort)) levels[effort] = level
            }
        }
        val rawDefault = reasoning?.get("default_level")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: item.get("defaultLevel")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 0
        var defaultEffort = EFFORT_NAMES[rawDefault].orEmpty()
        if (defaultEffort.isEmpty() || !levels.containsKey(defaultEffort)) {
            defaultEffort = levels.keys.firstOrNull().orEmpty()
        }

        val extra = item.objOrNull("model_extra_params")?.deepCopy() ?: JsonObject()
        var window = parseIntSafe(extra.get("total_window_size"))
        if (window <= 0) window = parseIntSafe(item.get("window"))
        if (!extra.has("total_window_size") && window > 0) {
            extra.addProperty("total_window_size", window.toString())
        }
        if (!extra.has("memory_profile")) {
            extra.addProperty("memory_profile", if (window >= 300_000) "300k_230" else "256k")
        }

        var tagList = item.arrayOrNull("tag_list")
        var tag = tagList?.firstOrNull()?.takeIf { it.isJsonObject }
            ?.asJsonObject?.stringOrNull("text").orEmpty()
        if (tag.isEmpty()) {
            tag = item.stringOrNull("tag").orEmpty()
            if (tag.isNotEmpty()) {
                tagList = JsonArray().apply { add(JsonObject().apply { addProperty("text", tag) }) }
            }
        }
        val rate = readRate(tagList)
        val itemId = item.get("item_id")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: item.get("itemId")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 0
        val agentMode = item.get("agent_mode")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: item.get("agentMode")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: modeAgentMode
        return Entry(
            id = id,
            name = name,
            key = key,
            itemId = itemId,
            modeId = modeId.ifEmpty { "3" },
            agentMode = agentMode,
            extraParams = extra,
            levels = levels,
            defaultEffort = defaultEffort,
            contextWindow = maxOf(0, window),
            tag = tag,
            rate = rate.rate,
            free = rate.free,
            rateText = rate.text,
        )
    }

    private fun parseIntSafe(value: com.google.gson.JsonElement?): Int {
        if (value == null || !value.isJsonPrimitive) return 0
        val primitive = value.asJsonPrimitive
        if (primitive.isNumber) {
            val d = runCatching { primitive.asDouble }.getOrNull() ?: return 0
            return if (d.isFinite() && d > 0 && d <= Int.MAX_VALUE) d.toInt() else 0
        }
        return primitive.asString.trim().toIntOrNull() ?: 0
    }

    /** 从 `brief_list` 响应里解析办公模式模型。 */
    fun parseModels(payload: JsonObject?): Map<String, Entry>? {
        if (payload == null) return null
        val data = payload.objOrNull("data") ?: payload
        val modeSelect = data.objOrNull("modeSelectData")
        val conf = modeSelect?.objOrNull("menuConfV2") ?: data.objOrNull("menuConfV2")
        val modeList = conf?.objOrNull("mode_list") ?: return null
        val modes = modeList.arrayOrNull("item_list") ?: return null
        if (modes.size() == 0) return null

        var workMode: JsonObject? = null
        for (index in 0 until minOf(modes.size(), LIMIT)) {
            val mode = modes[index].takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (mode.stringOrNull("default_conversation_mode").orEmpty() != "office") continue
            val items = mode.objOrNull("model_list")?.arrayOrNull("item_list") ?: continue
            if (items.size() > 0) {
                workMode = mode
                break
            }
        }
        val mode = workMode ?: return null
        val modeId = mode.stringOrNull("mode_id").orEmpty().ifEmpty { "3" }
        val modeAgent = mode.get("agent_mode")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: 1
        val items = mode.objOrNull("model_list")?.arrayOrNull("item_list") ?: return null
        val out = LinkedHashMap<String, Entry>()
        for (index in 0 until minOf(items.size(), LIMIT)) {
            val entry = toEntry(items[index].takeIf { it.isJsonObject }?.asJsonObject, modeId, modeAgent) ?: continue
            if (!out.containsKey(entry.id)) out[entry.id] = entry
        }
        return out.ifEmpty { null }
    }

    /**
     * 从 `/chat/` 的 HTML 里挖出 SSR 里的 `modeSelectData`。
     *
     * 网页把整个状态塞进 `<script>` 的一段 JSON，所以只能扫字符串找键再括号配对。
     * 不用正则：嵌套对象里有任意引号与转义，正则必然切错。
     */
    fun parseSsrModels(html: String?): Map<String, Entry>? {
        if (html.isNullOrEmpty()) return null
        val key = "\"modeSelectData\""
        var at = 0
        while (true) {
            val found = html.indexOf(key, at)
            if (found < 0) return null
            at = found + key.length
            var i = at
            while (i < html.length && html[i].isWhitespace()) i++
            if (i >= html.length || html[i] != ':') continue
            i++
            while (i < html.length && html[i].isWhitespace()) i++
            if (i >= html.length || html[i] != '{') continue
            val end = endOfJsonObject(html, i)
            if (end < 0) continue
            val parsed = runCatching {
                val obj = JsonParser.parseString(html.substring(i, end)).asJsonObject
                parseModels(JsonObject().apply { add("modeSelectData", obj) })
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed
        }
    }

    /** 从 `start`（必须是 `{`）找到配对的 `}`，正确处理字符串里的引号与转义。 */
    private fun endOfJsonObject(source: String, start: Int): Int {
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until source.length) {
            val c = source[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (quoted && c == '\\') {
                escaped = true
                continue
            }
            if (c == '"') {
                quoted = !quoted
                continue
            }
            if (quoted) continue
            when (c) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return -1
    }

    /**
     * 兜底模型表（拉不到目录时用）。
     *
     * 只放**确定存在**的几个：兜底表一旦写错，用户点进去就是 404，
     * 比「暂时没有模型」更让人困惑。
     */
    fun fallbackModels(): Map<String, Entry> {
        val out = LinkedHashMap<String, Entry>()
        val specs = listOf(
            listOf("9", "自动", "9", "256000", "3,8,5", "8", "小额免费"),
            listOf("seed-lite-7b", "豆包 2.1 Lite", "10001", "256000", "3,4,5", "5", "限时优惠 0.01x"),
            listOf("person-deepseek-v4-1-flash-261017", "DeepSeek V4.1 Flash", "10001", "300000", "3,4,5,6,7", "5", "限时优惠 0.01x"),
            listOf("person-kimi-k3-1-pro-261111", "Kimi K3.1 Pro", "10001", "300000", "3,4,5,6,7", "5", "0.95x"),
            listOf("person-kimi-k3-1-pro-highspeed-261111", "Kimi K3.1 Pro 高速", "10001", "300000", "3,4,5,6,7", "5", "1.44x"),
            listOf("person-kimi-k3-261111", "Kimi K3", "10001", "300000", "3,4,5,6,7", "5", "1.48x"),
            listOf("person-glm-5-3-261111", "GLM 5.3", "10001", "300000", "3,5,7", "5", "0.80x"),
            listOf("person-glm-5-3-flash-261111", "GLM 5.3 Flash", "10001", "300000", "3,5,7", "5", "0.08x"),
            listOf("person-deepseek-v4-pro-ga-260813", "DeepSeek V4 Pro", "10001", "300000", "3,4,5,6,7", "5", "0.46x"),
        )
        for (spec in specs) {
            val item = JsonObject().apply {
                addProperty("key", spec[0])
                addProperty("name", spec[1])
                addProperty("itemId", spec[2].toInt())
                addProperty("agentMode", 1)
                addProperty("window", spec[3].toInt())
                addProperty("defaultLevel", spec[5].toInt())
                addProperty("tag", spec[6])
                add("levels", JsonArray().apply {
                    spec[4].split(',').forEach { add(it.toInt()) }
                })
            }
            val entry = toEntry(item, "3", 1) ?: continue
            out[entry.id] = entry
        }
        return out
    }

    /** 多份目录按顺序合并，先到先得（SSR 比兜底表新，所以 SSR 放前面）。 */
    fun mergeCatalogs(vararg catalogs: Map<String, Entry>?): Map<String, Entry> {
        val merged = LinkedHashMap<String, Entry>()
        for (catalog in catalogs) {
            if (catalog == null) continue
            for ((key, entry) in catalog) {
                if (!merged.containsKey(key)) merged[key] = entry
            }
        }
        return merged
    }

    /** 目录 → `(models, modelMeta)` 两份结构（账号池按这个存）。 */
    fun toCatalogPayload(catalog: Map<String, Entry>, observedAt: Long): Pair<JsonArray, JsonObject> {
        val models = JsonArray()
        val meta = JsonObject()
        for (entry in catalog.values) {
            models.add(entry.id)
            meta.add(entry.id, entry.toMetaJson(observedAt))
        }
        return models to meta
    }

    /**
     * 选模型：客户端给的 id 必须是目录里有的。
     *
     * 档位不合法时**回落到该模型的默认档**而不是报错：客户端配的档位名可能是别的
     * 供应商的写法（`minimal` / `none`），为此拒绝整次请求太重。
     */
    fun selectModel(catalog: Map<String, Entry>, requestedModel: String?, requestedEffort: String?): Selected {
        val clean = requestedModel?.trim().orEmpty()
        if (clean.isEmpty()) throw DoubaoWorkApi.Failure(400, "invalid_request", "请求缺少模型名称")
        var entry = catalog[clean]
        if (entry == null && clean.startsWith("doubao-")) entry = catalog[clean.removePrefix("doubao-")]
        if (entry == null) {
            throw DoubaoWorkApi.Failure(404, "unknown_model", "当前豆包工作账号没有模型 $clean，请先同步模型列表")
        }
        var effort = requestedEffort?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (effort.isEmpty() || !entry.levels.containsKey(effort)) effort = entry.defaultEffort
        val level = entry.levels[effort] ?: 5
        return Selected(entry, effort, level)
    }
}
