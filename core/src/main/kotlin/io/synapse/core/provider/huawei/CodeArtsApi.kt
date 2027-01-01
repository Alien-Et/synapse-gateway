package io.synapse.core.provider.huawei

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.ProviderModel
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.bool
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.intOrNull
import io.synapse.core.util.long
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.URLEncoder

/**
 * 码道（CodeArts）的**签名读接口**：模型目录、额度统计、每日签到、免费额度。
 *
 * 对话（`CodeArtsChat` + Provider 的 openChat）走的是同一套签名，但它有自己的
 * 流解析与排队逻辑，单独放一个文件。这里只收编「一问一答」的 REST 调用。
 *
 * 站点差异是本文件的主线：国内站有 opengw（免费额度 / benefit），国际站
 * `ap-southeast-1` 没有（gateway/config、benefit claim、余额读数全是 404），
 * 因此**国际站一切 opengw 的请求都不发**——不是失败兜底，是压根不问。
 */
object CodeArtsApi {

    // ------------------------------------------------------------------ 站点与端点

    /** 一个站点的全部 API 主机。 */
    data class Station(val id: String, val snap: String, val opengw: String, val chat: String, val locale: String) {
        /** 国际站没有 opengw：opengw 为空串。 */
        val hasOpengw: Boolean get() = opengw.isNotEmpty()
    }

    val MAINLAND = Station(
        id = "cn",
        snap = "https://snap-access.cn-north-4.myhuaweicloud.com",
        opengw = "https://opengw.developer.huaweicloud.com",
        chat = "https://snap-access.cn-north-4.myhuaweicloud.com",
        locale = "zh-cn",
    )

    val INTERNATIONAL = Station(
        id = "global",
        snap = "https://snap-access.ap-southeast-1.myhuaweicloud.com",
        opengw = "",
        chat = "https://snap-access.ap-southeast-1.myhuaweicloud.com",
        locale = "en-us",
    )

    /** 按凭证里的站点标记选站点；认不出的标记按国内算（浏览器登录默认落在国内）。 */
    fun stationOf(credential: HuaweiCredential): Station =
        if (credential.station == "global") INTERNATIONAL else MAINLAND

    // 端点常量（与站点无关的路径部分）
    const val PATH_MODEL_BUILTIN = "/v1/model/builtin"
    const val PATH_STATISTICS = "/snap-manager/v1/statistics/plugin"
    const val PATH_PACKAGE_CREDIT_PAGE = "/snap-manager/v1/package/credit/page"
    const val PATH_OPS_DELIVERY = "/v1/ops/delivery?channel=IDE"
    const val PATH_OPS_CLAIM = "/v1/ops/claim"
    const val PATH_OPS_CONFIRM = "/v1/ops/confirm"
    const val PATH_AGENT_LIST = "/v1/agent-center/agents/useragents?offset=0&limit=100"
    fun agentDetailPath(agentId: String) =
        "/v1/agent-center/agents/detail?agent_id=" + URLEncoder.encode(agentId, "UTF-8")

    const val OPENGW_GATEWAY_CONFIG_PATH = "/api/v1/gateway/config"
    const val OPENGW_BENEFIT_CLAIM_PATH = "/api/v1/benefit/claim"
    const val OPENGW_BENEFIT_BALANCE_PATH = "/api/v1/user/tokens/balance"

    /**
     * snap-access 按**未签名的头**路由（Agent-Type / X-Language）；把它们也放进签名会
     * 把签名算错。这两个头单独随请求带，不参与签名。
     */
    val SNAP_EXTRA_HEADERS = mapOf("Agent-Type" to "PromptCenter", "X-Language" to "zh-cn")

    /** agent-center 的头：Agent-Type 值不同。 */
    val AGENT_CENTER_HEADERS = mapOf("Agent-Type" to "AgentCenter", "X-Language" to "zh-cn")

    // ------------------------------------------------------------------ 签名请求

    /** 一次签名请求的结果；`status == 0` 表示没连上（网络失败）。 */
    data class Answer(val status: Int, val body: String) {
        val ok: Boolean get() = status in 200..299
    }

    /**
     * 发一次 SDK-HMAC-SHA256 签名的请求。
     *
     * [extraSigned] 会**参与签名**（如对话的身份头），[extraUnsigned] 只随请求带
     * （如 Agent-Type——snap-access 按它路由，参与签名反而把签名算错）。
     * 返回 [Answer]；网络异常不抛，折成 `status == 0` 让调用方自己决定兜底。
     */
    fun signedRequest(
        method: String,
        url: String,
        credential: HuaweiCredential,
        body: String? = null,
        extraSigned: Map<String, String> = emptyMap(),
        extraUnsigned: Map<String, String> = emptyMap(),
        nowMillis: Long,
        readTimeoutMs: Int = 20_000,
    ): Answer {
        val signed = HuaweiCrypto.signSdkHmacSha256(
            accessKey = credential.accessKeyId,
            secretKey = credential.secretAccessKey,
            securityToken = credential.securityToken,
            method = method,
            url = url,
            body = body,
            extraHeaders = extraSigned,
            nowMillis = nowMillis,
        )
        val headers = buildMap {
            signed.forEach { (k, v) -> if (!k.equals("host", ignoreCase = true)) put(k, v) }
            putAll(extraUnsigned)
        }
        return try {
            val conn = HttpSupport.open(url, method, headers, body, 15_000, readTimeoutMs)
            val status = conn.responseCode
            val text = HttpSupport.readBody(conn)
            conn.disconnect()
            Answer(status, text)
        } catch (e: Exception) {
            Answer(0, NetworkErrorText.logText(e, NetworkErrorText.hostOf(url)))
        }
    }

    /** GET 简写：成功回 body，失败回 null（调用方各自兜底）。 */
    private fun signedGet(url: String, credential: HuaweiCredential, unsigned: Map<String, String>, nowMillis: Long): String? {
        val answer = signedRequest("GET", url, credential, extraUnsigned = unsigned, nowMillis = nowMillis)
        return if (answer.ok) answer.body else null
    }

    // ------------------------------------------------------------------ 模型目录

    /**
     * 远端模型目录：三级合并（官方插件同款顺序）。
     *
     * ① opengw gateway/config 的免费模型——**只有今天领过 benefit 才列**（没领的免费
     *    模型请求回 `benefit not found`，列出来只会让用户一发就失败）；国际站跳过；
     * ② snap-access `/v1/model/builtin` 的常规模型；
     * ③ agent-center 主 agent（`original_id=build`）的 `gpts.models`——给倍率与参数，
     *    并补上 builtin 漏掉的模型。
     *
     * 没账号返回空列表（本项目纪律：不把硬编码清单当可用模型）。
     */
    fun fetchRemoteModels(
        credential: HuaweiCredential,
        nowMillis: Long,
        benefitClaimed: Boolean,
    ): List<ProviderModel> {
        val station = stationOf(credential)
        val models = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        val benefitIds = ArrayList<String>()

        if (station.hasOpengw && benefitClaimed) {
            val gateway = signedRequest("GET", station.opengw + OPENGW_GATEWAY_CONFIG_PATH, credential, nowMillis = nowMillis)
            if (gateway.ok) {
                val list = extractArray(gateway.body, listOf("result", "models"))
                for (item in list) {
                    val model = parseModelInfo(item, seen) ?: continue
                    benefitIds.add(model.id)
                    models.add(model.copy(extra = model.extra + mapOf("benefit" to "true")))
                }
            }
        }

        val builtin = signedRequest("GET", station.snap + PATH_MODEL_BUILTIN, credential,
            extraUnsigned = SNAP_EXTRA_HEADERS, nowMillis = nowMillis)
        val regularIds = ArrayList<String>()
        if (builtin.ok) {
            for (item in extractArray(builtin.body, listOf("builtinModels"))) {
                val model = parseModelInfo(item, seen) ?: continue
                regularIds.add(model.id)
                models.add(model)
            }
        }

        // agent-center：拿不到不报错（目录合并的第三级，best effort）。
        val agentModels = fetchAgentModels(credential, station, nowMillis)
        for (agent in agentModels) {
            val existing = models.firstOrNull { it.id == agent.id }
            if (existing != null) {
                val merged = existing.extra.toMutableMap()
                if (agent.rate > 0 && existing.extra["benefit"] == null) merged["rate"] = "${agent.rate}×"
                if (agent.reasoning) merged["reasoning"] = "true"
                models[models.indexOf(existing)] = existing.copy(extra = merged)
            } else {
                models.add(
                    ProviderModel(
                        id = agent.id,
                        name = agent.name,
                        extra = buildMap {
                            if (agent.rate > 0) put("rate", "${agent.rate}×")
                            if (agent.reasoning) put("reasoning", "true")
                        },
                    ),
                )
                regularIds.add(agent.id)
            }
        }
        return models
    }

    /**
     * agent-center：主 agent 的模型清单（带倍率与参数）。
     *
     * 候选顺序：`original_id=build` 优先，其次 CodeAgent，最后 IDE 内置的兜底 id。
     * 最多试 3 个；都拿不到返回空表（目录还有前两级撑着）。
     */
    private fun fetchAgentModels(credential: HuaweiCredential, station: Station, nowMillis: Long): List<AgentModel> {
        val candidates = runCatching {
            val list = signedRequest("GET", station.snap + PATH_AGENT_LIST, credential,
                extraUnsigned = AGENT_CENTER_HEADERS, nowMillis = nowMillis)
            if (!list.ok) return emptyList()
            val root = JsonParser.parseString(list.body).asJsonObject
            val agents = root.arrayOrNull("agents") ?: root.objOrNull("data")?.arrayOrNull("agents") ?: JsonArray()
            agents.mapNotNull { it.asObjectOrNull() }
                .filter { it.stringOrNull("agent_id").orEmpty().isNotEmpty() }
                .sortedBy { a -> MAIN_AGENT_ORIGINAL_IDS.indexOf(a.firstString("original_id", "agent_id")).let { if (it < 0) Int.MAX_VALUE else it } }
                .map { it.stringOrNull("agent_id")!! }
        }.getOrDefault(emptyList())
        val all = LinkedHashSet(candidates)
        all.add(MAIN_AGENT_FALLBACK_ID)
        for (id in all.take(3)) {
            val detail = signedRequest("GET", station.snap + agentDetailPath(id), credential,
                extraUnsigned = AGENT_CENTER_HEADERS, nowMillis = nowMillis)
            if (!detail.ok) continue
            val root = runCatching { JsonParser.parseString(detail.body).asJsonObject }.getOrNull() ?: continue
            val gpts = root.objOrNull("gpts") ?: root.objOrNull("data")?.objOrNull("gpts") ?: continue
            val models = gpts.arrayOrNull("models") ?: continue
            val parsed = models.mapNotNull { e -> parseAgentModel(e.asObjectOrNull() ?: return@mapNotNull null) }
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    /** agent 清单里的一个模型条目。 */
    private data class AgentModel(val id: String, val name: String, val rate: Long, val reasoning: Boolean)

    private fun parseAgentModel(item: JsonObject): AgentModel? {
        val params = item.objOrNull("model_parameters")
        val id = params?.stringOrNull("model_id") ?: item.stringOrNull("model_id")
        if (id.isNullOrEmpty()) return null
        val rate = item.longOrNull("credit_rate") ?: params?.longOrNull("credit_rate")
            ?: params?.longOrNull("max_tokens_ratio") ?: 0L
        val reasoning = params?.has("thinking_type") == true
        return AgentModel(id, item.stringOrNull("display_name") ?: id, rate, reasoning)
    }

    /** 单条目录解析；`seen` 去重。 */
    private fun parseModelInfo(item: JsonObject, seen: MutableSet<String>): ProviderModel? {
        val id = item.stringOrNull("model_id").orEmpty()
        if (id.isEmpty() || !seen.add(id)) return null
        return ProviderModel(
            id = id,
            name = item.stringOrNull("display_name").orEmpty().ifEmpty { id },
            contextWindow = item.longOrNull("context_window") ?: 0,
            extra = buildMap {
                item.longOrNull("max_output_tokens")?.takeIf { it > 0 }?.let { put("maxOutput", it.toString()) }
                item.stringOrNull("vendor")?.takeIf { it.isNotBlank() }?.let { put("vendor", it) }
            },
        )
    }

    private fun extractArray(body: String, path: List<String>): List<JsonObject> {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return emptyList()
        var current: JsonObject? = root
        for (i in 0 until path.size - 1) current = current?.objOrNull(path[i])
        val arr = current?.arrayOrNull(path.last()) ?: return emptyList()
        return arr.mapNotNull { it.asObjectOrNull() }
    }

    private val MAIN_AGENT_ORIGINAL_IDS = listOf("build", "CodeAgent")
    private const val MAIN_AGENT_FALLBACK_ID = "a8bcb36232554267a5142361cc25a393"

    // ------------------------------------------------------------------ 免费额度

    /** 领取今日 benefit（免费模型池）。成功 `code=0000`。 */
    fun claimBenefit(credential: HuaweiCredential, nowMillis: Long): Pair<Boolean, String> {
        val station = stationOf(credential)
        if (!station.hasOpengw) return false to "该站点没有免费额度通道"
        val answer = signedRequest(
            "POST", station.opengw + OPENGW_BENEFIT_CLAIM_PATH, credential,
            body = "{}",
            extraSigned = mapOf("x-snap-traceid" to HuaweiCrypto.randomHex(16)),
            nowMillis = nowMillis,
        )
        if (!answer.ok) return false to "HTTP ${answer.status} ${answer.body.take(120)}"
        val root = runCatching { JsonParser.parseString(answer.body).asJsonObject }.getOrNull()
            ?: return false to "benefit 响应不是 JSON"
        val code = root.stringOrNull("error_code").orEmpty()
        return (code == "0000") to (root.stringOrNull("error_msg") ?: root.stringOrNull("message") ?: code)
    }

    /** 免费模型池余额（每日 token 池）。国际站/未领取返回 null。 */
    fun fetchBenefitBalance(credential: HuaweiCredential, nowMillis: Long): JsonObject? {
        val station = stationOf(credential)
        if (!station.hasOpengw) return null
        val body = signedRequest("GET", station.opengw + OPENGW_BENEFIT_BALANCE_PATH, credential, nowMillis = nowMillis)
        if (!body.ok) return null
        return runCatching { JsonParser.parseString(body.body).asJsonObject }.getOrNull()
    }

    // ------------------------------------------------------------------ 额度统计

    /**
     * 从 `statistics/plugin` 抽额度：总积分 / 基础 / 按需 / 赠送包（`package_credit_amount`
     * 与 `package_credit_remain`），再加免费 token 池（`daily_token_limit`）。
     *
     * 只挑**用户能看懂**的字段：到期时间、批量账本这些只在官方控制台才有意义的
     * 数据不进来——额度页一句话说清「还剩多少」比铺一堆数字有用。
     */
    fun usageFromStatistics(statisticsBody: String, benefitBody: String?, international: Boolean): CreditSummary {
        val root = runCatching { JsonParser.parseString(statisticsBody).asJsonObject }.getOrNull()
            ?: return CreditSummary(known = false, detail = "统计响应不是 JSON")
        val data = root.objOrNull("data") ?: root
        val pkg = data.objOrNull("package")
        val metrics = data.arrayOrNull("metrics") ?: JsonArray()
        val parts = ArrayList<String>()
        var totalRemain = 0L
        for (item in metrics) {
            val rec = item.asObjectOrNull() ?: continue
            val name = CREDIT_METRIC_LABELS[rec.stringOrNull("name").orEmpty()] ?: continue
            val limit = rec.long("package_credit_amount")
            val remain = rec.long("package_credit_remain")
            if (rec.stringOrNull("name").orEmpty() == "usageTotalPackageCredit") totalRemain = remain
            if (limit <= 0 && remain <= 0) continue
            parts.add("$name ${remain}/${limit}")
        }
        val plan = pkg?.firstString("package_name_cn", "package_name_en", "spec_code").orEmpty()
        if (parts.isEmpty()) {
            // 国际站的计划按 token 计量。
            val tokens = metrics.mapNotNull { it.asObjectOrNull() }
                .filter { it.long("package_token_amount") > 0 }
                .map { "${it.long("usage_token_num")}/${it.long("package_token_amount")} tokens" }
            if (tokens.isEmpty()) {
                return CreditSummary(known = false, detail = plan.ifEmpty { "该账号无积分额度" })
            }
            parts.addAll(tokens)
        }
        val benefit = benefitBody?.let { parseBenefitWindow(it) }
        if (benefit != null) parts.add(benefit)
        return CreditSummary(known = true, detail = parts.joinToString(" · "), plan = plan, totalRemain = totalRemain)
    }

    /** 额度快照。 */
    data class CreditSummary(val known: Boolean, val detail: String, val plan: String = "", val totalRemain: Long = 0)

    /** 中文标签（对齐官方控制台叫法）。 */
    private val CREDIT_METRIC_LABELS = mapOf(
        "usageTotalPackageCredit" to "总积分",
        "usageBasicPackageCredit" to "基础积分包",
        "usageOnDemandPackageCredit" to "按需积分包",
        "usageBonusPackageCredit" to "赠送积分包",
    )

    /** 免费池的一行描述；limit 缺失或为 0 返回 null（没有免费池是正常状态）。 */
    private fun parseBenefitWindow(body: String): String? {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val data = root.objOrNull("result") ?: root.objOrNull("data") ?: root
        val limit = data.longOrNull("daily_token_limit") ?: return null
        if (limit <= 0) return null
        val used = (data.longOrNull("daily_tokens_used") ?: 0L).coerceIn(0, limit)
        return "免费额度 $used/$limit"
    }

    // ------------------------------------------------------------------ 每日签到

    /**
     * 每日签到：`/v1/ops/delivery?channel=IDE` 列活动 → `/v1/ops/claim` 领取 →
     * `/v1/ops/confirm` 确认。国际站的 ops/delivery 回 400 HDN.1000：直接报「国际站无签到」。
     */
    fun dailyCheckin(credential: HuaweiCredential, nowMillis: Long): ProviderActionResultLike {
        // 国际站没有「每日领取」（ops/delivery 回 400 HDN.1000）：直接短路，不发请求。
        if (stationOf(credential).id != "cn") {
            return ProviderActionResultLike(ok = false, message = "国际站没有每日领取")
        }
        val station = stationOf(credential)
        val listed = snapRequest("GET", station.snap + PATH_OPS_DELIVERY, credential, null, nowMillis)
        if (!listed.ok) {
            return ProviderActionResultLike(ok = false, message = "活动列表读取失败：${listed.message.ifEmpty { "HTTP ${listed.status}" }}")
        }
        val root = runCatching { JsonParser.parseString(listed.body).asJsonObject }.getOrNull()
            ?: return ProviderActionResultLike(ok = false, message = "活动列表不是 JSON")
        val data = root.objOrNull("data") ?: root
        val items = data.arrayOrNull("items") ?: JsonArray()
        val daily = items.mapNotNull { it.asObjectOrNull() }
            .filter { it.stringOrNull("type") == "USER_LOGIN" && DAILY_CHECKIN_TITLE.containsMatchIn(it.stringOrNull("title").orEmpty()) }
        if (daily.isEmpty()) return ProviderActionResultLike(ok = false, message = "当前没有每日领取活动")

        var claimedTotal = 0L
        var alreadyDone = false
        val failures = ArrayList<String>()
        val ineligibles = ArrayList<String>()
        for (item in daily) {
            val campaignId = item.stringOrNull("campaignId") ?: continue
            val status = item.stringOrNull("status").orEmpty()
            val amount = item.longOrNull("benefitAmount") ?: 0L
            if (status in CLAIMED_STATUSES) {
                alreadyDone = true
                claimedTotal += amount
                continue
            }
            // 可领取与否以**上游的 claimable 字段**为准（IDE 的领取按钮也按它置灰）：
            // 状态词表很宽（ELIGIBLE/PUBLISHED/…），自己维护白名单必然漏判——
            // `ELIGIBLE` 明明有资格，按白名单会被误报成「不可领取」。
            if (!item.bool("claimable")) {
                ineligibles.add("活动「${item.stringOrNull("title").orEmpty()}」当前不可领取（$status）")
                continue
            }
            val claim = snapRequest("POST", station.snap + PATH_OPS_CLAIM, credential,
                """{"campaignId":"$campaignId","channel":"IDE"}""", nowMillis)
            if (!claim.ok) {
                // 在别处（IDE、桌面端）刚领完：重新看一眼列表，别急着报错。
                val again = runCatching {
                    val reList = snapRequest("GET", station.snap + PATH_OPS_DELIVERY, credential, null, nowMillis)
                    if (reList.ok) {
                        val r = JsonParser.parseString(reList.body).asJsonObject
                        val d = r.objOrNull("data") ?: r
                        d.arrayOrNull("items")?.mapNotNull { it.asObjectOrNull() }
                            ?.firstOrNull { it.stringOrNull("campaignId") == campaignId }
                    } else null
                }.getOrNull()
                if (again != null && again.stringOrNull("status").orEmpty() in CLAIMED_STATUSES) {
                    alreadyDone = true
                    claimedTotal += amount
                    continue
                }
                failures.add("领取失败：${claim.message.ifEmpty { "HTTP ${claim.status}" }}")
                continue
            }
            val confirm = snapRequest("POST", station.snap + PATH_OPS_CONFIRM, credential,
                """{"campaignId":"$campaignId"}""", nowMillis)
            if (!confirm.ok) {
                failures.add("领取确认失败：${confirm.message.ifEmpty { "HTTP ${confirm.status}" }}")
                continue
            }
            claimedTotal += amount
        }
        return when {
            failures.isNotEmpty() -> ProviderActionResultLike(ok = false, message = failures.joinToString("；"))
            claimedTotal > 0 && !alreadyDone -> ProviderActionResultLike(ok = true, message = "+$claimedTotal 积分")
            alreadyDone -> ProviderActionResultLike(ok = true, message = "今天已领取")
            ineligibles.isNotEmpty() -> ProviderActionResultLike(ok = false, message = ineligibles.joinToString("；"))
            else -> ProviderActionResultLike(ok = false, message = "当前没有可领取的每日活动")
        }
    }

    private val DAILY_CHECKIN_TITLE = Regex("签到|每日")
    private val CLAIMED_STATUSES = setOf("CLAIMED", "CONFIRMED", "CONSUMED")

    /**
     * 从 `statistics/plugin` 的 metrics 抽额度包明细（总积分以外的三类 + 每类剩余）。
     *
     * 与 [usageFromStatistics] 的分工：那个给账号卡片的一行摘要，
     * 这个给额度包列表（`Provider.creditPacks`）。解析失败/没有指标返回空表。
     */
    fun packsFromStatistics(statisticsBody: String): List<QuotaPackLike> {
        val root = runCatching { JsonParser.parseString(statisticsBody).asJsonObject }.getOrNull() ?: return emptyList()
        val metrics = root.objOrNull("data")?.arrayOrNull("metrics") ?: root.arrayOrNull("metrics") ?: return emptyList()
        return metrics.mapNotNull { item ->
            val rec = item.asObjectOrNull() ?: return@mapNotNull null
            val raw = rec.stringOrNull("name").orEmpty()
            val name = CREDIT_METRIC_LABELS[raw] ?: return@mapNotNull null
            if (raw == "usageTotalPackageCredit") return@mapNotNull null
            val limit = rec.long("package_credit_amount")
            val remain = rec.long("package_credit_remain")
            if (limit <= 0 && remain <= 0) return@mapNotNull null
            QuotaPackLike(name, limit, limit - remain, remain)
        }
    }

    /** 一个额度包的轻量快照（Provider 层转 [io.synapse.core.provider.QuotaPack]）。 */
    data class QuotaPackLike(val name: String, val limit: Long, val used: Long, val remain: Long)

    /** snap-access 的 POST/GET 封装（带 Agent-Type 未签名头 + code 判定）。 */
    private data class SnapAnswer(val ok: Boolean, val status: Int, val body: String, val message: String)

    private fun snapRequest(method: String, url: String, credential: HuaweiCredential, body: String?, nowMillis: Long): SnapAnswer {
        val answer = signedRequest(method, url, credential, body = body,
            extraUnsigned = SNAP_EXTRA_HEADERS, nowMillis = nowMillis)
        if (answer.status == 0) return SnapAnswer(false, 0, "", NetworkErrorText.describe(Exception(answer.body)))
        if (!answer.ok) return SnapAnswer(false, answer.status, answer.body, describeHttp(answer.status, answer.body))
        val root = runCatching { JsonParser.parseString(answer.body).asJsonObject }.getOrNull()
            ?: return SnapAnswer(false, answer.status, answer.body, "响应不是 JSON")
        val code = root.get("code")
        if (code != null && code.isJsonPrimitive && runCatching { code.asLong }.getOrDefault(0L) != 0L) {
            return SnapAnswer(false, answer.status, answer.body,
                root.stringOrNull("message") ?: root.stringOrNull("msg") ?: "code=$code")
        }
        return SnapAnswer(true, answer.status, answer.body, "")
    }

    /** 非 2xx 的失败描述：先看业务错误消息，再退到 HTTP 状态。 */
    private fun describeHttp(status: Int, body: String): String {
        val message = runCatching {
            JsonParser.parseString(body).asJsonObject.firstString("message", "error_msg", "msg")
        }.getOrDefault("")
        if (message.isNotEmpty()) return message
        return "HTTP $status ${body.take(120)}"
    }
}

/** provider 动作结果的轻量载体（供 Provider 层映射成 [io.synapse.core.provider.ProviderActionResult]）。 */
data class ProviderActionResultLike(val ok: Boolean, val message: String)

