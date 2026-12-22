package io.synapse.core.provider.qoder

import com.google.gson.JsonParser
import java.util.Locale

/**
 * Qoder 模型的「对外展示名 ↔ 上游 key」映射。
 *
 * ## 为什么需要
 *
 * 上游目录里的模型 key 是 `gmodel` 这类内部代号，真正给人看的是目录条目里的
 * `display_name`（如 `GLM-5.3`）。`/v1/models` 只吐 key 的话，用户在客户端里
 * 看到一堆看不懂的代号；反过来把展示名直接发给上游又会被拒（上游只认 key）。
 *
 * 所以这里生成一份稳定的公开 id：
 * - 默认直接用展示名（如 `GLM-5.3`）；
 * - 展示名与别的模型冲突（重名，或撞上某个原始 key）时，追加 ` (key)` 消歧
 *   （如 `GLM-5.3 (gmodel)`）；消歧后仍冲突就退回原始 key；
 * - 对外 id 里不允许出现 `/`（网关按第一个 `/` 拆「标签/模型名」，展示名带斜杠会
 *   把路由拆坏），带斜杠的展示名直接退回 key；
 * - 旧用法（直接写原始 key）继续兼容，`upstreamKey` 原样认。
 *
 * 规则与 All-in 的 `QoderModelIdentity` 对齐，另加了斜杠保护与大小写不敏感回退。
 */
internal class QoderModelIdentity private constructor(
    /** 上游 key → 对外公开 id。 */
    private val publicIds: Map<String, String>,
    /** 上游 key → 展示名。 */
    private val displayNames: Map<String, String>,
) {
    private val keyByPublic: Map<String, String> = buildMap {
        for ((key, id) in publicIds) putIfAbsent(id, key)
    }

    private val keyByLower: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for (key in publicIds.keys) getOrPut(key.lowercase(Locale.ROOT)) { ArrayList() }.add(key)
    }

    private val publicByLower: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for ((key, id) in publicIds) getOrPut(id.lowercase(Locale.ROOT)) { ArrayList() }.add(key)
    }

    private val displayByLower: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for ((key, name) in displayNames) getOrPut(name.lowercase(Locale.ROOT)) { ArrayList() }.add(key)
    }

    /** 某个上游 key 对外的公开 id；没有展示名或展示名冲突时就是 key 本身。 */
    fun publicId(key: String): String = publicIds[key] ?: key

    /** 某个上游 key 的展示名（给模型列表的 `name` 用）。 */
    fun displayName(key: String): String = displayNames[key] ?: key

    /**
     * 把客户端请求的模型名还原成上游 key。
     *
     * 依次尝试：原始 key（旧用法）→ 公开 id 精确匹配 → 大小写不敏感的 key →
     * 大小写不敏感的公开 id → 唯一的展示名。全部落空返回 null，调用方按原样透传
     * （让上游如实报错，不猜）。
     */
    fun upstreamKey(requested: String): String? {
        val text = requested.trim()
        if (text.isEmpty()) return null
        if (publicIds.containsKey(text)) return text
        keyByPublic[text]?.let { return it }
        val lower = text.lowercase(Locale.ROOT)
        keyByLower[lower]?.singleOrNull()?.let { return it }
        publicByLower[lower]?.singleOrNull()?.let { return it }
        displayByLower[lower]?.singleOrNull()?.let { return it }
        return null
    }

    companion object {
        fun from(credential: QoderCredential): QoderModelIdentity {
            val names = LinkedHashMap<String, String>()
            for (key in credential.models.keys) {
                val raw = credential.modelNames[key].orEmpty()
                val label = sanitizeLabel(raw).ifEmpty {
                    val entry = runCatching {
                        JsonParser.parseString(credential.models[key].orEmpty()).asJsonObject
                    }.getOrNull()
                    sanitizeLabel(QoderCatalog.displayName(entry, key))
                }.ifEmpty { key }
                names[key] = label
            }

            val counts = HashMap<String, Int>()
            for (name in names.values) counts[name] = (counts[name] ?: 0) + 1
            val rawKeys = names.keys
            val ids = LinkedHashMap<String, String>()
            val idCounts = HashMap<String, Int>()
            for ((key, name) in names) {
                var id = name
                if (name != key && ((counts[name] ?: 0) > 1 || rawKeys.contains(name))) {
                    id = "$name ($key)"
                    if (rawKeys.contains(id) || counts.containsKey(id)) id = key
                }
                ids[key] = id
                idCounts[id] = (idCounts[id] ?: 0) + 1
            }
            // 消歧后仍撞车（比如两个展示名都异常）：退回原始 key，绝不把两条路由并成一条
            for ((key, id) in ids) {
                if ((idCounts[id] ?: 0) > 1) ids[key] = key
            }
            return QoderModelIdentity(ids, names)
        }

        private fun sanitizeLabel(text: String): String {
            val label = text.trim()
            if (label.isEmpty() || label.length > 256) return ""
            if (label.any { it.isISOControl() }) return ""
            if (label.contains('/')) return ""
            return label
        }
    }
}
