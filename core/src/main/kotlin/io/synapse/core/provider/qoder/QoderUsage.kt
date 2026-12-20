package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * Qoder 的用量信封与额度判定。
 *
 * ## 为什么不能只看「套餐用完」
 *
 * Qoder 分三轮花额度：**套餐额度 → 账号附加额度 → 团队共享额度**。只有三个池**同时**见底，
 * 这个账号才算没额度。套餐用完但附加额度还在，账号依然能用 —— 把这两种混为一谈，
 * 会让还能用的账号被整家跳过。
 *
 * 所以 [spent] 返回空串的含义是**「未知或还有额度」**，绝不是「有额度」；
 * 调用方只能把它当「不下结论」。
 *
 * ## 数据从哪来
 *
 * `GET https://openapi.qoder.com.cn/sash/api/v2/me/usage`，用 **deviceToken** 打
 * （不是聊天用的 jobToken）。响应形如
 *
 * ```json
 * { "displayMode": "qoder",
 *   "qoderUsage": { "userQuota": {"total": 800, "used": 800},
 *                   "addOnQuota": {"total": 0, "used": 0},
 *                   "orgResourcePackage": null } }
 * ```
 *
 * `displayMode` 不是 `qoder` 的（企业账号）不算这三个池，直接给空串。
 */
internal object QoderUsage {

    const val PATH = "/sash/api/v2/me/usage"

    /** 信封的读取上限：几 KB 的东西，不该无界。 */
    const val MAX_BYTES = 512 * 1024

    private val POOL_FIELDS = listOf(
        arrayOf("userQuota", "user_quota"),
        arrayOf("addOnQuota", "add_on_quota"),
        arrayOf("orgResourcePackage", "org_resource_package"),
    )

    /**
     * 解析用量响应体。
     *
     * 只接受 `qoder` / `enterprise` 两种 `displayMode`，且 `qoder` 必须带 `qoderUsage`；
     * 别的形状一律判为「不是信封」，让调用方按未知处理。
     */
    fun decode(body: String): JsonObject? {
        val text = body.trim()
        if (text.isEmpty()) return null
        val envelope = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        val mode = envelope.stringOrNull("displayMode").orEmpty()
        if (mode != "qoder" && mode != "enterprise") return null
        if (mode == "qoder" && envelope.get("qoderUsage")?.takeIf { it.isJsonObject } == null) return null
        return envelope
    }

    /**
     * 三个池**全部**用完时返回 `"800 / 800 credits"` 这样的文案；否则返回空串。
     *
     * 空串 = 未知或还有额度，**不是**「有额度」。
     */
    fun spent(envelope: JsonObject?): String {
        if (envelope == null) return ""
        if (envelope.stringOrNull("displayMode").orEmpty() != "qoder") return ""
        val usage = envelope.objOrNull("qoderUsage") ?: return ""
        var used = 0.0
        var total = 0.0
        var pools = 0
        for (names in POOL_FIELDS) {
            // 「字段存在」优先于「字段有值」：上游给 null 表示这个池不适用，
            // 这时不能退回 snake_case 的另一个拼法，否则会把上游明确跳过的池算进来。
            val present: Boolean
            val value: com.google.gson.JsonElement?
            if (usage.has(names[0])) {
                present = true
                value = usage.get(names[0])
            } else if (usage.has(names[1])) {
                present = true
                value = usage.get(names[1])
            } else {
                present = false
                value = null
            }
            if (!present || value == null || !value.isJsonObject) continue
            val pool = value.asJsonObject
            val cap = number(pool, "total") ?: number(pool, "cap")
            if (cap == null || cap < 0.0) continue
            val have = cap
            var left = number(pool, "used")
            if (left == null) {
                val remaining = number(pool, "remaining")
                if (remaining != null) left = have - remaining
            }
            // 有额度却既不说用了多少也不说剩多少：整个信封都是未知
            if (have > 0.0 && left == null) return ""
            pools++
            total += have
            used += if (have > 0.0) left!!.coerceIn(0.0, have) else 0.0
        }
        if (pools == 0 || used < total) return ""
        return "${creditCount(used)} / ${creditCount(total)} credits"
    }

    /** 专用资源包（不参与「用完」判定，单独列给用户看）。 */
    fun packs(envelope: JsonObject?): List<Pair<String, JsonObject>> {
        val usage = envelope?.objOrNull("qoderUsage") ?: return emptyList()
        val out = ArrayList<Pair<String, JsonObject>>()
        val list = usage.arrayOrNull("resourcePackages") ?: usage.arrayOrNull("resource_packages")
        if (list != null) {
            for (element in list) {
                val pack = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val name = pack.firstString("name", "title", "packageName").ifEmpty { "资源包" }
                out.add(name to pack)
            }
        }
        return out
    }

    /**
     * 用量信封的展示文案（给账号详情用）。
     *
     * 只把信封里**真的写着**的数字列出来，不推算、不补 0。
     */
    fun describe(envelope: JsonObject?): String {
        if (envelope == null) return ""
        val parts = ArrayList<String>()
        val mode = envelope.stringOrNull("displayMode").orEmpty()
        if (mode == "enterprise") parts.add("企业账号（额度由组织统一管理）")
        val usage = envelope.objOrNull("qoderUsage")
        if (usage != null) {
            val labels = listOf("套餐额度", "附加额度", "团队共享")
            POOL_FIELDS.forEachIndexed { index, names ->
                val value = usage.get(names[0]) ?: usage.get(names[1]) ?: return@forEachIndexed
                if (!value.isJsonObject) return@forEachIndexed
                val pool = value.asJsonObject
                val cap = number(pool, "total") ?: number(pool, "cap") ?: return@forEachIndexed
                if (cap <= 0.0) return@forEachIndexed
                var left = number(pool, "used")
                if (left == null) {
                    val remaining = number(pool, "remaining")
                    if (remaining != null) left = cap - remaining
                }
                val usedValue = left?.coerceIn(0.0, cap) ?: 0.0
                parts.add("${labels[index]} ${creditCount(usedValue)} / ${creditCount(cap)}")
            }
        }
        packs(envelope).forEach { (name, pack) ->
            val cap = number(pack, "total") ?: number(pack, "cap")
            val used = number(pack, "used")
            if (cap != null && cap > 0.0) {
                parts.add("$name ${creditCount(used ?: 0.0)} / ${creditCount(cap)}")
            }
        }
        return parts.joinToString("；")
    }

    /** 池里的数字：只认 JSON number（字符串 `"800"` 不算，上游不会那样给）。 */
    private fun number(pool: JsonObject, key: String): Double? {
        val value = pool.get(key) ?: return null
        if (value.isJsonNull || !value.isJsonPrimitive) return null
        val n = runCatching { value.asDouble }.getOrNull() ?: return null
        if (n.isNaN() || n.isInfinite()) return null
        return n
    }

    /** 额度数字的展示形式：整数原样，小数取最短写法（不编造精度）。 */
    fun creditCount(n: Double): String {
        if (n.isNaN() || n.isInfinite() || n == 0.0) return "0"
        if (n == Math.rint(n) && Math.abs(n) < 1e15) return n.toLong().toString()
        return java.math.BigDecimal.valueOf(n).stripTrailingZeros().toPlainString()
    }
}
