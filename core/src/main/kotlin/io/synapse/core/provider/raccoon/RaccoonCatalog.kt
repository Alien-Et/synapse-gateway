package io.synapse.core.provider.raccoon

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.firstLong
import io.synapse.core.util.firstString
import io.synapse.core.util.stringOrNull
import java.time.OffsetDateTime

/** 目录里的一条模型（比 UI 的 ProviderModel 多出思考档位与「上限是否目录明示」两个内部字段）。 */
data class RaccoonCatalogModel(
    val id: String,
    val name: String,
    val context: Long,
    /** 输出上限；目录没写时是猜测值，绝不据此截短请求。 */
    val output: Long,
    val outputNamed: Boolean,
    val images: Boolean,
    val reasoning: Boolean,
    val thinking: RaccoonThinking?,
    /** 基准倍率（billing_multiplier）。 */
    val rateBase: Double?,
    /** 实际生效倍率（billing_effective_multiplier，限免时为 0）。 */
    val rateEffective: Double?,
    /** 折扣活动名与结束时刻（billing_discounts 第一条），展示用。 */
    val discountName: String = "",
    val discountEnd: String = "",
) {
    /** 目录说该模型免计费（生效倍率为 0）。 */
    val free: Boolean get() = (rateEffective ?: rateBase) == 0.0
}

private fun numOf(raw: JsonElement?): Long? {
    if (raw == null || raw.isJsonNull || !raw.isJsonPrimitive) return null
    val value = raw.asString.trim().toDoubleOrNull() ?: return null
    return if (value.isFinite() && value >= 0) value.toLong() else null
}

private fun numOfDouble(raw: JsonElement?): Double? {
    if (raw == null || raw.isJsonNull || !raw.isJsonPrimitive) return null
    val value = raw.asString.trim().toDoubleOrNull() ?: return null
    return if (value.isFinite() && value >= 0) value else null
}

private fun imagesOf(item: JsonObject): Boolean {
    val tags = item.arrayOrNull("tags")
        ?.mapNotNull { element -> element.takeIf { it.isJsonPrimitive }?.asString?.trim()?.lowercase() }
        .orEmpty()
    return tags.any { it == "vision" || it == "image" || it == "image-understanding" }
}

private fun contextOf(item: JsonObject, params: JsonObject?): Long =
    (
        numOf(item.get("context_window")) ?: numOf(item.get("contextWindow"))
            ?: numOf(item.get("max_input_tokens")) ?: numOf(item.get("maxInputTokens"))
            ?: numOf(params?.get("context_window")) ?: numOf(params?.get("contextWindow"))
        )?.takeIf { it > 0 } ?: 200_000L

private fun outputOf(item: JsonObject, params: JsonObject?): Pair<Long, Boolean> {
    val listed = numOf(item.get("max_tokens")) ?: numOf(item.get("maxTokens"))
        ?: numOf(params?.get("max_tokens")) ?: numOf(params?.get("maxTokens"))
    return (listed?.takeIf { it > 0 } ?: 64_000L) to (listed != null)
}

private fun ratesOf(item: JsonObject): Triple<Double?, Double?, Pair<String, String>> {
    val base = numOfDouble(item.get("billing_multiplier"))
    val effective = numOfDouble(item.get("billing_effective_multiplier"))
    val discount = item.arrayOrNull("billing_discounts")
        ?.firstOrNull { it.isJsonObject }?.asJsonObject
    val name = discount?.stringOrNull("name").orEmpty()
    val end = discount?.stringOrNull("end_at").orEmpty()
    return Triple(base, effective, name to end)
}

private fun buildModel(
    id: String,
    item: JsonObject,
    displayName: String,
    context: Long,
    output: Long,
    outputNamed: Boolean,
    images: Boolean,
    reasoning: Boolean,
    thinking: RaccoonThinking?,
    rateBase: Double?,
    rateEffective: Double?,
    discountName: String,
    discountEnd: String,
) = RaccoonCatalogModel(
    id = id, name = displayName, context = context, output = output, outputNamed = outputNamed,
    images = images, reasoning = reasoning, thinking = thinking,
    rateBase = rateBase, rateEffective = rateEffective,
    discountName = discountName, discountEnd = discountEnd,
)

/**
 * 上游目录 → 内部模型列表。
 *
 * 主结构是 `data.categories[].models[]`；历史上还见过 `data.models[]` 与更深的
 * 未知嵌套（老版本按「最像模型列表的数组」扫描），两种都要认，升级不炸老用户。
 * 缺 raccoon-chat-ml-5-5 时补上（目录偶发漏列默认模型）。
 */
internal fun raccoonParseCatalog(text: String): List<RaccoonCatalogModel> {
    val root = runCatching { JsonParser.parseString(text) }.getOrNull() ?: return emptyList()
    val top = root.takeIf { it.isJsonObject }?.asJsonObject
    val data = top?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: top
    val seen = HashSet<String>()
    val out = ArrayList<RaccoonCatalogModel>()

    // 主结构：categories[].models[]，id 取 name / model_name
    val categories = data?.get("categories")?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
    for (category in categories) {
        val models = category.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("models")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
        for (entry in models) {
            val item = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = item.firstString("name", "model_name").trim()
            if (id.isEmpty() || !seen.add(id)) continue
            out.add(parseCatalogItem(id, item, item.firstString("id", "model_id")))
        }
    }
    if (out.isNotEmpty()) return appendDefault(out, seen)

    // 兼容结构：data.models[] 或任意嵌套里「最像模型列表」的数组，id 取 id/name 等常见键
    val legacy = findModelArray(root) ?: return emptyList()
    for (entry in legacy) {
        val item = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        val id = item.firstString("id", "model", "model_id", "modelId", "name", "code").trim()
        if (id.isEmpty() || !seen.add(id)) continue
        // 旧结构的 description 才是给人看的名字（name/model_name 是 id），优先 description
        val display = item.firstString("display_name", "displayName", "title", "description")
            .trim().ifEmpty { id }
        out.add(parseCatalogItem(id, item, display))
    }
    return appendDefault(out, seen)
}

/** 一条目录条目 → 内部模型（思考档位、倍率、折扣、上下文/输出上限一次取齐）。 */
private fun parseCatalogItem(id: String, item: JsonObject, displayNameRaw: String?): RaccoonCatalogModel {
    val codename = item.stringOrNull("description")?.trim().orEmpty()
    val displayName = displayNameRaw?.trim().orEmpty()
        .ifEmpty { if (codename.isNotEmpty() && codename.length <= 64) codename else id }
    val params = item.get("params")?.takeIf { it.isJsonObject }?.asJsonObject
    val rawThinking = params?.get("raccoon_thinking")
    val thinking = raccoonNormalizeThinking(rawThinking)
    val declaresThinking = rawThinking != null && rawThinking.isJsonObject
    val (output, outputNamed) = outputOf(item, params)
    val (base, effective, discount) = ratesOf(item)
    return buildModel(
        id = id,
        item = item,
        displayName = displayName,
        context = contextOf(item, params),
        output = output,
        outputNamed = outputNamed,
        images = imagesOf(item),
        reasoning = if (declaresThinking) thinking?.supported == true else true,
        thinking = thinking,
        rateBase = base,
        rateEffective = effective,
        discountName = discount.first,
        discountEnd = discount.second,
    )
}

private fun appendDefault(out: MutableList<RaccoonCatalogModel>, seen: Set<String>): List<RaccoonCatalogModel> {
    if (!seen.contains("raccoon-chat-ml-5-5")) {
        out.add(
            RaccoonCatalogModel(
                id = "raccoon-chat-ml-5-5", name = "Raccoon Chat (默认)",
                context = 180_000, output = 80_000, outputNamed = true,
                images = false, reasoning = true, thinking = null,
                rateBase = 1.0, rateEffective = null,
            ),
        )
    }
    return out
}

/**
 * 兜底扫描：在任意嵌套层级里找「最像模型列表」的数组（元素是对象、且带 id/model/name 之一，
 * 命中数过半），取命中元素最多的那个。上游目录结构有多个时代的变体，主结构读不到时用它。
 */
private fun findModelArray(root: JsonElement): JsonArray? {
    val candidates = ArrayList<JsonArray>()
    fun idOf(obj: JsonObject): String =
        obj.firstString("id", "model", "model_id", "modelId", "name", "code")
    fun walk(element: JsonElement) {
        when {
            element.isJsonArray -> {
                val arr = element.asJsonArray
                val looksLikeModels = arr.size() > 0 &&
                    arr.count { it.isJsonObject && idOf(it.asJsonObject).isNotEmpty() } >= arr.size() / 2 + 1
                if (looksLikeModels) candidates.add(arr)
                arr.forEach { walk(it) }
            }
            element.isJsonObject -> element.asJsonObject.entrySet().forEach { walk(it.value) }
        }
    }
    walk(root)
    return candidates.maxByOrNull { it.size() }
}

/**
 * 目录拉取失败时的内置兜底清单：目录是「这个号能不能用」的第一印象，上游偶发拒绝
 * 模型服务（200114）时给出可用清单比空列表 + 报错有用得多。兜底清单不带思考档位。
 */
internal val RACCOON_FALLBACK_MODELS = listOf(
    RaccoonCatalogModel("raccoon-8c4485", "Raccoon-Work", 1_000_000, 100_000, true, true, true, null, 1.0, null),
    RaccoonCatalogModel("raccoon-19b265", "Raccoon-Work-260817-A", 1_000_000, 100_000, true, false, true, null, 1.0, null),
    RaccoonCatalogModel("raccoon-405a1c", "Raccoon-Work-260817-B", 1_000_000, 100_000, true, false, false, null, 1.0, null),
    RaccoonCatalogModel("sn-sensenova-6-8-flash", "SenseNova-6.8-Flash", 256_000, 63_999, true, true, true, null, 0.5, 0.0),
    RaccoonCatalogModel("sn-sensenova-6-8-flash-lite", "SenseNova-6.8-Flash-Lite", 256_000, 63_999, true, true, true, null, 0.5, 0.0),
    RaccoonCatalogModel("sn-glm-5-3", "GLM-5-3", 1_000_000, 100_000, true, true, true, null, 0.75, null),
    RaccoonCatalogModel("sn-kimi-k3", "Kimi-K3", 1_000_000, 100_000, true, true, true, null, 1.0, null),
    RaccoonCatalogModel("sn-glm-5-3-flash", "GLM-5-3-Flash", 1_000_000, 100_000, true, false, true, null, 0.2, null),
    RaccoonCatalogModel("sn-deepseek-v4-1-flash", "DeepSeek-V4.1-Flash", 1_000_000, 100_000, true, false, true, null, 0.25, null),
    RaccoonCatalogModel("raccoon-chat-ml-5-5", "Raccoon Chat (默认)", 180_000, 80_000, true, false, true, null, 1.0, null),
)

/**
 * SenseNova 6.8 Flash 两个 id 对「回放的 reasoning 别名」必回 400：仅当 assistant 消息
 * 同时带 reasoning 与 reasoning_content 时删掉 reasoning（单独的 reasoning 是真实思考
 * 文本，保留）。返回改写后的请求体，无改写时为 null。
 */
internal fun raccoonStripFlashReasoningAlias(bodyText: String): String? {
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    val model = body.firstString("model").trim().lowercase().substringAfterLast('/')
    if (model !in setOf("sn-sensenova-6-8-flash-lite", "sn-sensenova-6-8-flash", "sn-sensenova-6-8-flash-p")) {
        return null
    }
    val messages = body.get("messages")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
    var changed = false
    for (message in messages) {
        val obj = message.takeIf { it.isJsonObject }?.asJsonObject ?: continue
        if (obj.firstString("role") == "assistant" && obj.has("reasoning") && obj.has("reasoning_content")) {
            obj.remove("reasoning")
            changed = true
        }
    }
    return if (changed) body.toString() else null
}

/** 请求体的 model 字段换成账号目录里的写法；解析失败返回 null（保持原样）。 */
internal fun raccoonWithModel(bodyText: String, model: String): String? {
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    body.addProperty("model", model)
    return body.toString()
}

/**
 * 输出上限截断：上游对超过模型 `params.max_tokens` 的 `max_completion_tokens` 直接拒绝
 * （max_tokens 不受检）。只截目录明示的上限，猜测值（目录没写时的 64k 默认）从不缩短请求。
 */
internal fun raccoonCapOutput(bodyText: String, limit: Long): String? {
    if (limit <= 0) return null
    val body = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull() ?: return null
    var changed = false
    for (field in listOf("max_tokens", "max_completion_tokens")) {
        val value = body.get(field)?.takeIf { it.isJsonPrimitive }?.asLong
        if (value != null && value > limit) {
            body.addProperty(field, limit)
            changed = true
        }
    }
    return if (changed) body.toString() else null
}

/**
 * 折扣结束时间 →「10月31日 23:59」这种短标签。
 *
 * ⚠️ 上游 `end_at` 是**下一段开始的时刻**（如 `2026-11-01T00:00:00+08:00` 表示 10-31 23:59 结束），
 * 所以展示前减 1 秒，否则会和官方文案「限免至10月31日」对不上，看起来像多送一天。
 */
internal fun raccoonFormatDiscountEnd(raw: String): String? = runCatching {
    val end = OffsetDateTime.parse(raw.trim()).minusSeconds(1)
    val now = OffsetDateTime.now()
    val hh = end.hour.toString().padStart(2, '0')
    val mm = end.minute.toString().padStart(2, '0')
    if (end.year == now.year) {
        "${end.monthValue}月${end.dayOfMonth}日 $hh:$mm"
    } else {
        "${end.year}年${end.monthValue}月${end.dayOfMonth}日"
    }
}.getOrNull()
