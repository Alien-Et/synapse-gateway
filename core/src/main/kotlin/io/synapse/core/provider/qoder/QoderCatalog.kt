package io.synapse.core.provider.qoder

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.stringOrNull

/**
 * Qoder 的模型目录解析。
 *
 * ## 两个场景要合并
 *
 * 上游 `/algo/api/v2/model/list` 回的是 `{app: [...], chat: [...]}` 两个场景数组：
 *
 * - `app` 是 App / 桌面端能用的模型，**顺序就是客户端里看到的顺序**；
 * - `chat` 是网页聊天能用的，里面有些模型 `app` 没有。
 *
 * 合并规则照上游客户端：先全收 `app`，再把 `chat` 里 `app` 没有的插到「它前面那个模型」之后。
 * 直接拼两个数组会把顺序打乱，界面上就成了随机排列。
 *
 * ## 「关闭」只认明确写法
 *
 * `enable` 只接受 boolean（或数字 0）。字符串 `"false"` **不算关闭** —— 上游客户端读这个字段
 * 用的是 JS 真值判断，`!"false"` 是 false，也就是「开着」。按字符串判会把上游正常提供的模型
 * 判成不可用，比漏判严重得多。
 */
internal object QoderCatalog {

    /**
     * 解析目录响应。
     *
     * 响应体可能被 Qoder 的自定义 base64 编码过（看首字符是不是 `{`）。
     */
    fun parse(body: String): QoderCatalogSnapshot? {
        val text = body.trim()
        if (text.isEmpty()) return null
        val json = if (text.startsWith("{")) text else QoderCrypto.decodeBody(text)
        val root = runCatching { com.google.gson.JsonParser.parseString(json).asJsonObject }.getOrNull()
            ?: return null
        return parseRoot(root)
    }

    fun parseRoot(root: JsonObject): QoderCatalogSnapshot? {
        if (!root.has("app") && !root.has("chat")) return null
        val entries = mergeScenes(root)
        if (entries.isEmpty()) return null
        val disabled = LinkedHashMap<String, String>()
        var paidOn = false
        var paidOff = false
        val kept = ArrayList<JsonObject>()
        for (entry in entries) {
            val key = modelKey(entry.get("key"))
            if (key.isEmpty()) continue
            // 按上游客户端的 JS 真值语义读 enable：字符串 "false" 是真值（开着）、数字 0 是关。
            val enabled = truthy(entry.get("enable"))
            val free = freeOf(entry)
            if (!free) {
                if (enabled) paidOn = true else paidOff = true
            }
            if (!enabled) {
                disabled[key] = displayName(entry, key)
                continue
            }
            kept.add(entry)
        }
        if (kept.isEmpty()) return null
        return QoderCatalogSnapshot(
            entries = kept,
            disabled = disabled,
            paidAllOff = paidOff && !paidOn,
            statedOffKeys = statedOffKeys(entries),
        )
    }

    /** 按上游客户端的场景合并顺序摊平。 */
    private fun mergeScenes(root: JsonObject): List<JsonObject> {
        val ordered = LinkedHashMap<String, JsonObject>()
        root.arrayOrNull("app")?.forEach { element ->
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val key = modelKey(entry.get("key"))
            if (key.isEmpty()) return@forEach
            ordered.putIfAbsent(key, entry)
        }
        var after = -1
        root.arrayOrNull("chat")?.forEach { element ->
            val entry = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val key = modelKey(entry.get("key"))
            if (key.isEmpty()) return@forEach
            val keys = ordered.keys.toMutableList()
            val index = keys.indexOf(key)
            if (index >= 0) {
                after = index
                return@forEach
            }
            after++
            val merged = LinkedHashMap<String, JsonObject>()
            keys.add(after.coerceIn(0, keys.size), key)
            for (name in keys) merged[name] = if (name == key) entry else ordered.getValue(name)
            ordered.clear()
            ordered.putAll(merged)
        }
        return ordered.values.toList()
    }

    /**
     * 按上游客户端的 JS 真值语义读 `enable`：
     * boolean → 原值；数字 → 非 0；字符串 → 非空；对象 / 数组 → true；缺省 / null → false。
     *
     * 字符串 `"false"` 在 JS 里是真值 → 开着（按字符串判会把上游正常提供的模型判成不可用，
     * 见 docs/08）；只有 boolean `false` 或数字 `0` 才算「明确关闭」（[statedOffKeys]）。
     */
    private fun truthy(element: JsonElement?): Boolean {
        if (element == null || element.isJsonNull) return false
        if (!element.isJsonPrimitive) return true
        val primitive = element.asJsonPrimitive
        return when {
            primitive.isBoolean -> primitive.asBoolean
            primitive.isNumber -> {
                val value = primitive.asDouble
                value != 0.0 && !value.isNaN()
            }
            primitive.isString -> primitive.asString.isNotEmpty()
            else -> true
        }
    }

    /** 目录条目是否「免费」（`price_factor == 0` 且没有生效中的原价促销，或 `is_free`）。 */
    fun freeOf(entry: JsonObject): Boolean {
        val price = entry.get("price_factor")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?: entry.get("priceFactor")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
        if (price != null) {
            val value = runCatching { price.asDouble }.getOrNull()
            if (value == null || value.isNaN() || value.isInfinite()) return false
            if (value != 0.0) return false
            val promotion = entry.get("promotion")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: entry.get("prommotion")?.takeIf { it.isJsonObject }?.asJsonObject
            if (promotion != null && promotion.get("active")?.let {
                    it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
                } == true
            ) {
                val before = promotion.get("before_promotion_price_factor")
                    ?: promotion.get("beforePromotionPriceFactor")
                val beforeValue = before?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    ?.let { runCatching { it.asDouble }.getOrNull() }
                if (beforeValue != null && beforeValue > 0.0) return false
            }
            return true
        }
        val free = entry.get("is_free")?.takeIf { it.isJsonPrimitive }
            ?: entry.get("isFree")?.takeIf { it.isJsonPrimitive }
        return free != null && runCatching { free.asBoolean }.getOrDefault(false)
    }

    /**
     * 模型 key 的合法性判据：非空、可打印 ASCII、不超长，且不是上游自己路由用的 `auto` / `default`。
     */
    fun modelKey(value: com.google.gson.JsonElement?): String {
        if (value == null || !value.isJsonPrimitive) return ""
        val text = runCatching { value.asString }.getOrDefault("").trim()
        if (text.isEmpty() || text.length > MAX_MODEL_KEY) return ""
        for (c in text) if (c.code < 0x20 || c.code > 0x7E) return ""
        if (text == "auto" || text == "default") return ""
        return text
    }

    /** 目录条目的展示名（`display_name` → `displayName` → `name` → key）。 */
    fun displayName(entry: JsonObject?, fallback: String): String {
        if (entry == null) return fallback
        for (field in listOf("display_name", "displayName", "name")) {
            val text = entry.stringOrNull(field)?.trim().orEmpty()
            if (text.isEmpty() || text.length > 256) continue
            if (text.any { it.isISOControl() }) continue
            return text
        }
        return fallback
    }

    /** 目录条目声明的上下文窗口（`max_input_tokens`）；0 表示没声明。 */
    fun contextWindow(entry: JsonObject?): Long {
        val raw = entry?.get("max_input_tokens") ?: return 0L
        if (!raw.isJsonPrimitive || !raw.asJsonPrimitive.isNumber) return 0L
        val n = runCatching { raw.asLong }.getOrDefault(0L)
        return if (n in 1..Int.MAX_VALUE.toLong()) n else 0L
    }

    /** 目录条目是否声明了「能看图」（`is_vl`）。 */
    fun vision(entry: JsonObject?): Boolean =
        entry?.get("is_vl")?.let { it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false) } == true

    /** 目录条目是否声明了「会思考」（`is_reasoning`）。 */
    fun reasoning(entry: JsonObject?): Boolean =
        entry?.get("is_reasoning")?.let { it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false) } == true

    /** 目录条目的来源标记（聊天头 `X-Model-Source` 要用）。 */
    fun modelSource(entry: JsonObject?): String = entry?.stringOrNull("source")?.trim().orEmpty()

    /**
     * 上游明确标为关闭的模型 key。
     *
     * 只认 boolean false 或数字 0；字符串 `"false"` 不算（理由见类注释）。
     */
    fun statedOffKeys(entries: List<JsonObject>): Set<String> {
        val out = LinkedHashSet<String>()
        for (entry in entries) {
            val key = modelKey(entry.get("key"))
            if (key.isEmpty()) continue
            val enable = entry.get("enable") ?: continue
            val off = when {
                enable.isJsonPrimitive && enable.asJsonPrimitive.isBoolean -> !enable.asBoolean
                enable.isJsonPrimitive && enable.asJsonPrimitive.isNumber -> enable.asDouble == 0.0
                else -> false
            }
            if (off) out.add(key)
        }
        return out
    }

    private const val MAX_MODEL_KEY = 128
}

/** 目录快照：同步一次的结果。 */
internal data class QoderCatalogSnapshot(
    /** 可用的目录条目（保持上游顺序，原始 JSON）。 */
    val entries: List<JsonObject>,
    /** 上游标记为关闭的模型（key → 展示名）。 */
    val disabled: Map<String, String>,
    /**
     * 全部条目里是否只剩「关闭的付费模型」。
     *
     * 额度耗尽的账号会出现这种目录：付费模型全被标成关闭，免费的还在。
     * 它只是**线索**，判定「额度用完」还要用量信封一起确认（见 [QoderRefusal]）。
     */
    val paidAllOff: Boolean,
    /**
     * 目录**明确**标成关闭的模型 key（只认 boolean false 或数字 0，字符串 `"false"` 不算）。
     * 用于「额度耗尽 + 模型被关闭」的 429 判定；与 [disabled] 的区别是这里不做宽松判定。
     */
    val statedOffKeys: Set<String> = emptySet(),
) {
    val isEmpty: Boolean get() = entries.isEmpty()

    fun toModelsJson(): Map<String, String> =
        entries.associate { entry ->
            QoderCatalog.modelKey(entry.get("key")) to entry.toString()
        }

    fun toNamesJson(): Map<String, String> =
        entries.associate { entry ->
            val key = QoderCatalog.modelKey(entry.get("key"))
            key to QoderCatalog.displayName(entry, key)
        }
}

/**
 * 「额度用完 + 目录把这个模型标成关闭」这一种拒绝。
 *
 * ## 为什么需要它
 *
 * 有的账号额度耗尽后，上游**不报错**，而是把付费模型在目录里标成关闭。客户端拿到这种目录
 * 会显示「模型不可用」，但网关如果只按目录过滤，就变成「模型消失了」，用户不知道原因，
 * 也不会触发换号。
 *
 * 所以：目录**明确**关闭 + 用量信封显示三个池都用完，两个条件同时成立时，回 429，
 * 让调度层换号/歇一歇。任一条件不成立就返回 null（保持原有行为，不凭空造拒绝）。
 */
internal object QoderRefusal {

    const val QUOTA_STATUS = 429

    /**
     * 判定一次「额度耗尽导致的模型关闭」。
     *
     * @param liveOff 本次请求**当场读到**的目录里被标为关闭的模型 key；null 表示没读到目录（不下结论）
     * @param model 请求的模型 key
     * @param spent 用量信封给出的「用完」文案（[QoderUsage.spent] 的结果，空串表示未知/还有）
     * @return 命中时返回给人看的一句话，否则 null
     */
    fun disabledModel(liveOff: Set<String>?, model: String, spent: String): String? {
        val key = QoderCatalog.modelKey(com.google.gson.JsonPrimitive(model))
        if (key.isEmpty()) return null
        if (liveOff == null || !liveOff.contains(key)) return null
        if (spent.isEmpty()) return null
        return "Qoder 额度已用完（$spent），上游已把这个模型下架，等额度刷新后自动恢复"
    }

    /** 命中时转成网关可识别的 QUOTA 拒绝（429）；未命中返回 null（保持原流程）。 */
    fun refusal(liveOff: Set<String>?, model: String, spent: String): QoderFailure.Refusal? {
        val message = disabledModel(liveOff, model, spent) ?: return null
        return QoderFailure.Refusal(
            kind = io.synapse.core.provider.ErrorKind.QUOTA,
            status = QUOTA_STATUS,
            message = message,
            code = "",
        )
    }
}
