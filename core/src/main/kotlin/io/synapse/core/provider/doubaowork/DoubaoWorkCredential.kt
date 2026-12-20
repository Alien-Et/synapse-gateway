package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * 豆包工作凭证的唯一形态。
 *
 * ## 它不只是 Cookie
 *
 * 光有 Cookie 能登录，但**发不出请求**：上游要求每个请求都带设备身份
 * （`web_id` / `device_id` / `tea_uuid` / `ttwid`），而且这些值要出现在查询串里。
 * 所以凭证里除了 [cookie] 还必须存这几个值 —— 它们在登录时从 Cookie 与
 * `/alice/user/launch` 的响应里一起收集，之后固定不变。
 *
 * ## 模型目录也存在这里
 *
 * 豆包没有「列出模型」的稳定接口：模型清单藏在 `/chat/` 的 SSR HTML 或
 * `brief_list` 的响应里，而且每个模型的 `model_item_key` / `mode_id` / `agent_mode`
 * 都必须原样回传才能用。所以目录（[models] + [modelMeta]）跟着凭证一起落盘，
 * 拉不到新目录时继续用旧的 —— 否则一次网络抖动就会让所有模型从界面上消失。
 *
 * ## [campaignGroup] 是签到活动码
 *
 * 上游按账号下发 `campaign_group_code`（默认 [DoubaoWorkApi.CAMPAIGN_SCENE]）。
 * 拿错活动码查询会返回「活动不存在」，看起来像接口坏了。
 */
internal data class DoubaoWorkCredential(
    val cookie: String,
    val uid: String,
    val name: String,
    /** 网页工作台的机器人 id，对话请求必须带。 */
    val botId: String = DoubaoWorkApi.FALLBACK_BOT,
    val deviceId: String = "",
    val webId: String = "",
    val teaUuid: String = "",
    val fingerprint: String = "",
    val ttwid: String = "",
    /** 上游下发的国家/地区码（影响 `region` / `sys_region` 查询参数）。 */
    val country: String = "",
    val campaignGroup: String = DoubaoWorkApi.CAMPAIGN_SCENE,
    /** 模型目录（对外稳定 id）。 */
    val models: List<String> = emptyList(),
    /** 模型元数据（`model_item_key` / 档位 / 倍率 / 上下文窗口）。 */
    val modelMeta: Map<String, JsonObject> = emptyMap(),
    /** 目录观测时间（毫秒），用于界面显示「多久前同步的」。 */
    val catalogObservedAt: Long = 0L,
) {
    /** 还原成请求要用的账号 JSON（协议层只认这个形状）。 */
    fun toAccountJson(): JsonObject = JsonObject().apply {
        addProperty("cookie", cookie)
        addProperty("token", cookie)
        addProperty("uid", uid)
        addProperty("name", name)
        addProperty("botId", botId)
        if (deviceId.isNotEmpty()) addProperty("deviceId", deviceId)
        if (webId.isNotEmpty()) addProperty("webId", webId)
        if (teaUuid.isNotEmpty()) addProperty("teaUuid", teaUuid)
        if (fingerprint.isNotEmpty()) addProperty("fingerprint", fingerprint)
        if (ttwid.isNotEmpty()) addProperty("ttwid", ttwid)
        if (country.isNotEmpty()) addProperty("country", country)
        if (campaignGroup.isNotEmpty()) addProperty("campaignGroup", campaignGroup)
    }

    /** 还原成模型目录（`id -> Entry`）。 */
    fun catalog(): Map<String, DoubaoWorkModels.Entry> {
        val out = LinkedHashMap<String, DoubaoWorkModels.Entry>()
        for (id in models) {
            val entry = DoubaoWorkModels.Entry.fromMeta(id, modelMeta[id]) ?: continue
            out[id] = entry
        }
        return out
    }
}

internal fun parseDoubaoWorkCredential(secret: String): DoubaoWorkCredential? {
    val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull() ?: return null
    val cookie = obj.stringOrNull("cookie").orEmpty().ifEmpty { obj.stringOrNull("token").orEmpty() }
    if (cookie.isEmpty()) return null
    val models = obj.arrayOrNull("models")?.mapNotNull {
        runCatching { it.asString }.getOrNull()?.takeIf { id -> id.isNotEmpty() }
    } ?: emptyList()
    val meta = LinkedHashMap<String, JsonObject>()
    obj.objOrNull("modelMeta")?.entrySet()?.forEach { (id, value) ->
        if (value.isJsonObject) meta[id] = value.asJsonObject
    }
    return DoubaoWorkCredential(
        cookie = cookie,
        uid = obj.stringOrNull("uid").orEmpty(),
        name = obj.stringOrNull("name").orEmpty(),
        botId = obj.stringOrNull("botId").orEmpty().ifEmpty { DoubaoWorkApi.FALLBACK_BOT },
        deviceId = obj.stringOrNull("deviceId").orEmpty(),
        webId = obj.stringOrNull("webId").orEmpty(),
        teaUuid = obj.stringOrNull("teaUuid").orEmpty(),
        fingerprint = obj.stringOrNull("fingerprint").orEmpty(),
        ttwid = obj.stringOrNull("ttwid").orEmpty(),
        country = obj.stringOrNull("country").orEmpty(),
        campaignGroup = obj.stringOrNull("campaignGroup").orEmpty().ifEmpty { DoubaoWorkApi.CAMPAIGN_SCENE },
        models = models,
        modelMeta = meta,
        catalogObservedAt = obj.get("catalogObservedAt")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asLong }.getOrNull()
        } ?: 0L,
    )
}

internal fun DoubaoWorkCredential.toSecret(): String = JsonObject().apply {
    addProperty("cookie", cookie)
    addProperty("uid", uid)
    addProperty("name", name)
    addProperty("botId", botId)
    if (deviceId.isNotEmpty()) addProperty("deviceId", deviceId)
    if (webId.isNotEmpty()) addProperty("webId", webId)
    if (teaUuid.isNotEmpty()) addProperty("teaUuid", teaUuid)
    if (fingerprint.isNotEmpty()) addProperty("fingerprint", fingerprint)
    if (ttwid.isNotEmpty()) addProperty("ttwid", ttwid)
    if (country.isNotEmpty()) addProperty("country", country)
    addProperty("campaignGroup", campaignGroup)
    add("models", JsonArray().apply { models.forEach { add(it) } })
    if (modelMeta.isNotEmpty()) {
        add("modelMeta", JsonObject().apply { modelMeta.forEach { (id, meta) -> add(id, meta) } })
    }
    if (catalogObservedAt > 0) addProperty("catalogObservedAt", catalogObservedAt)
}.toString()
