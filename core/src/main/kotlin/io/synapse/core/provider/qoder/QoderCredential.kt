package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull

/**
 * Qoder 凭证的唯一形态。
 *
 * ## 两种 token，必须都留着
 *
 * 登录先拿到 **deviceToken**，再尝试用它换 **jobToken**：
 *
 * - 换到 jobToken：聊天、目录、用量都走 jobToken（部分账号走这条）；
 * - 换不到（4xx，或 200 但没 token）：国内站 CLI 从不换 jobToken，**deviceToken 本身就是聊天 token**，
 *   这时 [deviceChat] = true，[access] 直接等于 deviceToken。
 *
 * 活动/签到接口（`/sash/api/v1/me/campaigns`）只认 deviceToken，所以 [deviceToken] 必须单独存一份，
 * 不能只留 [access]。
 *
 * ## [machineId] 为什么一定要留着
 *
 * COSY 签名里 `Cosy-MachineId` / `Cosy-ClientIp` 都取它，聊天头还要求它非空（空了直接判错）。
 * 每次登录生成一个新的 UUID，之后这个账号所有请求都用同一个 —— 换来换去等于「同一账号
 * 每分钟换一台机器」，反而更像异常。
 */
internal data class QoderCredential(
    /** 当前聊天/目录用的 token（jobToken，或 deviceChat 时的 deviceToken）。 */
    val access: String = "",
    /** [access] 的续期令牌（可能为空：国内站常常不给）。 */
    val refresh: String = "",
    /** 登录拿到的 deviceToken；活动接口只认它。 */
    val deviceToken: String = "",
    /** deviceToken 的续期令牌。 */
    val deviceRefresh: String = "",
    /** true = 直接用 deviceToken 聊天（没换成 jobToken）。 */
    val deviceChat: Boolean = false,
    /** 上游用户 id（COSY 信封的 `Cosy-User`，也是账号池的 uid）。 */
    val uid: String = "",
    val email: String = "",
    val name: String = "",
    /** 登录时生成的机器标识（COSY 头必带）。 */
    val machineId: String = "",
    /** [access] 的到期毫秒；0 表示上游没给。 */
    val expiresAt: Long = 0L,
    /** 上次同步到的模型目录（键 = 上游模型 key，值 = 目录条目原始 JSON）。 */
    val models: Map<String, String> = emptyMap(),
    /** 目录条目的展示名（键 = 上游模型 key）。 */
    val modelNames: Map<String, String> = emptyMap(),
    /** 上次同步时上游标记为关闭的模型（key → 展示名）。 */
    val disabledModels: Map<String, String> = emptyMap(),
) {
    /** 活动接口可用的 token：优先 deviceToken，其次 deviceChat 账号的 access。 */
    val campaignToken: String
        get() = deviceToken.ifEmpty { if (deviceChat) access else "" }

    /** [access] 是否已在 [skewSeconds] 秒内到期。 */
    fun expiresWithin(skewSeconds: Long, nowMillis: Long): Boolean {
        if (expiresAt <= 0L) return false
        return expiresAt - nowMillis <= skewSeconds * 1000L
    }

    fun toSecret(): String = JsonObject().apply {
        addProperty("access", access)
        if (refresh.isNotEmpty()) addProperty("refresh", refresh)
        if (deviceToken.isNotEmpty()) addProperty("deviceToken", deviceToken)
        if (deviceRefresh.isNotEmpty()) addProperty("deviceRefresh", deviceRefresh)
        if (deviceChat) addProperty("deviceChat", true)
        addProperty("uid", uid)
        if (email.isNotEmpty()) addProperty("email", email)
        if (name.isNotEmpty()) addProperty("name", name)
        addProperty("machineId", machineId)
        if (expiresAt > 0L) addProperty("expiresAt", expiresAt)
        if (models.isNotEmpty()) {
            add("models", JsonObject().apply { models.forEach { (k, v) -> addProperty(k, v) } })
        }
        if (modelNames.isNotEmpty()) {
            add("modelNames", JsonObject().apply { modelNames.forEach { (k, v) -> addProperty(k, v) } })
        }
        if (disabledModels.isNotEmpty()) {
            add("disabledModels", JsonObject().apply { disabledModels.forEach { (k, v) -> addProperty(k, v) } })
        }
    }.toString()
}

internal fun parseQoderCredential(secret: String): QoderCredential? {
    val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull() ?: return null
    val access = obj.firstString("access", "token")
    if (access.isEmpty()) return null
    val uid = obj.firstString("uid", "user_id", "userId")
    if (uid.isEmpty()) return null
    return QoderCredential(
        access = access,
        refresh = obj.firstString("refresh", "refresh_token"),
        deviceToken = obj.firstString("deviceToken", "device_token"),
        deviceRefresh = obj.firstString("deviceRefresh", "device_refresh_token"),
        deviceChat = obj.get("deviceChat")?.let { it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false) }
            ?: false,
        uid = uid,
        email = obj.firstString("email"),
        name = obj.firstString("name"),
        machineId = obj.firstString("machineId", "machine_id"),
        expiresAt = obj.longOrNull("expiresAt") ?: 0L,
        models = obj.objOrNull("models")?.let { mapOfStrings(it) }.orEmpty(),
        modelNames = obj.objOrNull("modelNames")?.let { mapOfStrings(it) }.orEmpty(),
        disabledModels = obj.objOrNull("disabledModels")?.let { mapOfStrings(it) }.orEmpty(),
    )
}

private fun mapOfStrings(obj: JsonObject): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for ((key, value) in obj.entrySet()) {
        if (!value.isJsonPrimitive) continue
        out[key] = runCatching { value.asString }.getOrDefault("")
    }
    return out
}
