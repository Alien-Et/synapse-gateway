package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull

/**
 * 豆包工作的「登录」= 用一段 Cookie 换出一个可用账号。
 *
 * 与其它供应商不同，这里没有授权页、没有轮询：Cookie 由界面里的 WebView 攒下来
 * （`AuthKind.WEBVIEW_COOKIE`），本类负责**校验它真的能登录**，并顺手把
 * 设备身份、bot id、活动码、模型目录一次性收集齐。
 *
 * ## 校验要打两个接口，缺一不可
 *
 * 1. `/passport/account/info/v2/` —— 拿 `user_id_str`。**游客号也返回 200**，
 *    所以必须看 `is_visitor_account` 与 uid 是否为空：只看 HTTP 状态会把游客当登录成功。
 * 2. `/alice/user/launch` —— 拿 `assistant_bot_id` 与 `web_id`。
 *    bot id 是对话请求的必填项，缺了只能退回 [DoubaoWorkApi.FALLBACK_BOT]，
 *    而那个兜底值不保证对每个账号都可用。
 *
 * ## 目录同步失败不能阻断登录
 *
 * 模型目录要从 `/chat/` 的 SSR HTML 里挖，比接口脆弱得多（页面改版就没了）。
 * 所以这里做成「尽力而为」：拉不到就用兜底表，登录照样成功 ——
 * 否则一次前端改版会让所有人都登不进来。
 */
internal class DoubaoWorkLogin(
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
) {

    /** 用 Cookie 换账号；Cookie 不可用时抛 [DoubaoWorkApi.Failure]。 */
    fun login(rawCookie: String, preferredName: String, baseUrlOverride: String = ""): ProviderAccount {
        var liveCookie = DoubaoWorkApi.normalizeCookieHeader(rawCookie)
        val clientInfo = DoubaoWorkApi.clientInfoFromCookie(liveCookie)
        val probe = JsonObject().apply {
            addProperty("cookie", liveCookie)
            addProperty("token", liveCookie)
            for (key in listOf("deviceId", "webId", "teaUuid", "fingerprint", "ttwid")) {
                val value = clientInfo.stringOrNull(key).orEmpty()
                if (value.isNotEmpty()) addProperty(key, value)
            }
        }
        // 上游会在响应里轮换 Cookie：每次调用都把新的合并进 probe，后续请求才能继续用
        val absorb: (List<String>) -> Unit = { setCookies ->
            val merged = DoubaoWorkApi.mergeSetCookies(liveCookie, setCookies)
            if (merged != null && merged != liveCookie) {
                liveCookie = merged
                probe.addProperty("cookie", merged)
                probe.addProperty("token", merged)
            }
        }

        val identity = DoubaoWorkApi.apiJson(
            account = probe,
            path = "/passport/account/info/v2/",
            body = null,
            extraParams = linkedMapOf("account_sdk_source" to "web", "sdk_version" to "2.2.5"),
            baseUrlOverride = baseUrlOverride,
            onSetCookies = absorb,
        )
        var uid = identity.stringOrNull("user_id_str").orEmpty()
        if (uid.isEmpty()) {
            val numeric = identity.get("user_id")?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { it.asLong }.getOrNull()
            } ?: 0L
            if (numeric > 0) uid = numeric.toString()
        }
        val visitor = identity.get("is_visitor_account")?.let {
            it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
        } ?: false
        if (uid.isEmpty() || uid == "0" || visitor) {
            throw DoubaoWorkApi.Failure(401, "session_expired", "豆包工作登录态无效或为游客账号，请重新登录")
        }

        val launch = DoubaoWorkApi.apiJson(
            account = probe,
            path = "/alice/user/launch",
            body = JsonObject(),
            baseUrlOverride = baseUrlOverride,
            onSetCookies = absorb,
        )
        var bot = launch.stringOrNull("assistant_bot_id").orEmpty().trim()
        if (!bot.matches(Regex("[1-9][0-9]*"))) bot = DoubaoWorkApi.FALLBACK_BOT
        val country = launch.stringOrNull("country").orEmpty().trim()
        val launchConfig = launch.objOrNull("config")
        var launchWebId = launchConfig?.stringOrNull("web_id").orEmpty()
            .ifEmpty { launch.stringOrNull("web_id").orEmpty() }
        var launchTtwid = launchConfig?.stringOrNull("ttwid").orEmpty()
            .ifEmpty { launch.stringOrNull("ttwid").orEmpty() }
        val campaignGroup = launch.objOrNull("ug_campaign_info")
            ?.stringOrNull("campaign_group_code").orEmpty().trim()
        if (launchWebId.matches(Regex("[1-9][0-9]*"))) {
            if (probe.stringOrNull("webId").orEmpty().isEmpty()) probe.addProperty("webId", launchWebId)
            if (probe.stringOrNull("deviceId").orEmpty().isEmpty()) probe.addProperty("deviceId", launchWebId)
            if (probe.stringOrNull("teaUuid").orEmpty().isEmpty()) probe.addProperty("teaUuid", launchWebId)
        }
        if (launchTtwid.isNotEmpty()) probe.addProperty("ttwid", launchTtwid)

        val screenName = identity.stringOrNull("screen_name").orEmpty()
            .ifEmpty { identity.stringOrNull("name").orEmpty() }.trim()
        val finalName = screenName.ifEmpty {
            preferredName.trim().ifEmpty { "豆包-" + uid.takeLast(4) }
        }

        var credential = DoubaoWorkCredential(
            cookie = liveCookie,
            uid = uid,
            name = finalName,
            botId = bot,
            deviceId = probe.stringOrNull("deviceId").orEmpty(),
            webId = probe.stringOrNull("webId").orEmpty(),
            teaUuid = probe.stringOrNull("teaUuid").orEmpty(),
            fingerprint = probe.stringOrNull("fingerprint").orEmpty(),
            ttwid = probe.stringOrNull("ttwid").orEmpty(),
            country = country,
            campaignGroup = campaignGroup.ifEmpty { DoubaoWorkApi.CAMPAIGN_SCENE },
        )

        // 目录同步尽力而为：失败用兜底表，登录仍然成功
        credential = try {
            syncCatalog(credential, baseUrlOverride)
        } catch (failure: DoubaoWorkApi.Failure) {
            if (failure.signInExpired) throw failure
            hooks.onLog("豆包工作目录同步失败，使用兜底模型表：${failure.message}")
            withFallbackCatalog(credential)
        } catch (e: Exception) {
            hooks.onLog("豆包工作目录同步异常，使用兜底模型表：${DoubaoWorkApi.scrubSecrets(e.message)}")
            withFallbackCatalog(credential)
        }

        return ProviderAccount(
            providerId = DoubaoWorkProvider.ID,
            uid = uid,
            nickname = finalName,
            secret = credential.toSecret(),
        )
    }

    /**
     * 同步模型目录：先试 SSR HTML（最全，带倍率与档位），失败再试 `brief_list`。
     *
     * SSR 优先是因为它带 `tag_list`（倍率）与 `reasoning_effort_config`（档位），
     * `brief_list` 的结构更简陋。两边都失败才用兜底表。
     */
    fun syncCatalog(
        credential: DoubaoWorkCredential,
        baseUrlOverride: String = "",
    ): DoubaoWorkCredential {
        var cookie = credential.cookie
        val absorb: (List<String>) -> Unit = { setCookies ->
            DoubaoWorkApi.mergeSetCookies(cookie, setCookies)?.let { cookie = it }
        }
        val account = credential.toAccountJson()

        var ssr: Map<String, DoubaoWorkModels.Entry>? = null
        try {
            val html = DoubaoWorkApi.apiHtml(account, "/chat/", baseUrlOverride, absorb)
            ssr = DoubaoWorkModels.parseSsrModels(html)
        } catch (failure: DoubaoWorkApi.Failure) {
            if (failure.signInExpired) throw failure
        } catch (_: Exception) {
            // 页面结构变化不阻断，下面还有 brief_list 兜底
        }

        var live: Map<String, DoubaoWorkModels.Entry>? = null
        if (ssr.isNullOrEmpty()) {
            try {
                val brief = DoubaoWorkApi.apiJson(
                    account = account,
                    path = "/alice/slot/action_bar_v3/brief_list",
                    body = JsonObject().apply {
                        addProperty("language_code", "zh")
                        addProperty("bot_id", credential.botId)
                    },
                    baseUrlOverride = baseUrlOverride,
                    onSetCookies = absorb,
                )
                live = DoubaoWorkModels.parseModels(brief)
            } catch (failure: DoubaoWorkApi.Failure) {
                if (failure.signInExpired) throw failure
            } catch (_: Exception) {
                // 同 SSR
            }
        }

        val merged = DoubaoWorkModels.mergeCatalogs(ssr, live, DoubaoWorkModels.fallbackModels())
        val (models, meta) = DoubaoWorkModels.toCatalogPayload(merged, nowMillis())
        return credential.copy(
            cookie = cookie,
            models = models.map { it.asString },
            modelMeta = meta.entrySet().associate { (id, value) -> id to value.asJsonObject },
            catalogObservedAt = nowMillis(),
        )
    }

    private fun withFallbackCatalog(credential: DoubaoWorkCredential): DoubaoWorkCredential {
        val fallback = DoubaoWorkModels.fallbackModels()
        val (models, meta) = DoubaoWorkModels.toCatalogPayload(fallback, nowMillis())
        return credential.copy(
            models = models.map { it.asString },
            modelMeta = meta.entrySet().associate { (id, value) -> id to value.asJsonObject },
            catalogObservedAt = nowMillis(),
        )
    }

    /**
     * 读额度与签到状态（**只读，不代签**）。
     *
     * 豆包的签到只能在电脑客户端完成，网页接口一律 `710010702` 拒绝。
     * 所以这里只把「今天签没签、签了给多少」读出来给用户看，不发任何写请求 ——
     * 假装能签再失败，比直接说「这里不能签」更糟。
     */
    fun fetchAllowance(credential: DoubaoWorkCredential, baseUrlOverride: String = ""): JsonObject {
        val account = credential.toAccountJson()
        var cookie = credential.cookie
        val absorb: (List<String>) -> Unit = { setCookies ->
            DoubaoWorkApi.mergeSetCookies(cookie, setCookies)?.let { cookie = it }
        }
        val summary = settleJson(account, "/alice/commerce/sale/subscription/quota/summary/",
            JsonObject().apply { addProperty("product_line", "membership") }, baseUrlOverride, absorb)
            ?: throw DoubaoWorkApi.Failure(502, "quota_unavailable", "豆包工作额度汇总暂时不可用")
        val overview = settleJson(account, "/alice/commerce/sale/subscription/overview/",
            JsonObject().apply { addProperty("product_line", "membership") }, baseUrlOverride, absorb)
        val cards = settleJson(account, "/alice/commerce/marketing/card/list/",
            JsonObject().apply {
                add("status_in", JsonArray().apply { add(1); add(2); add(3); add(4) })
                addProperty("with_limit_status", true)
            }, baseUrlOverride, absorb)
        val group = credential.campaignGroup.ifEmpty { DoubaoWorkApi.CAMPAIGN_SCENE }
        val checkin = settleJson(account, "/alice/ug/campaign/v3/detail/",
            JsonObject().apply { addProperty("campaign_group_code", group) }, baseUrlOverride, absorb)
        return normalizeAllowance(overview, summary, cards, checkin)
    }

    /** 重试一次就放弃：额度是辅助信息，失败不该让界面卡住。 */
    private fun settleJson(
        account: JsonObject,
        path: String,
        body: JsonObject,
        baseUrlOverride: String,
        onSetCookies: (List<String>) -> Unit,
    ): JsonObject? {
        repeat(2) { attempt ->
            try {
                return DoubaoWorkApi.apiJson(account, path, body, baseUrlOverride = baseUrlOverride, onSetCookies = onSetCookies)
            } catch (failure: DoubaoWorkApi.Failure) {
                if (failure.signInExpired) throw failure
                if (attempt == 1) return null
            } catch (_: Exception) {
                if (attempt == 1) return null
            }
        }
        return null
    }

    /**
     * 把上游的三段响应归一成一份可读额度。
     *
     * 关键取舍：**`remaining` 只统计真正有数字的窗口**。上游的窗口里既有
     * 「已用/总量」也有只有「已用百分比」的，混在一起求和会得出一个假总数。
     */
    private fun normalizeAllowance(
        overview: JsonObject?,
        summary: JsonObject,
        cards: JsonObject?,
        checkin: JsonObject?,
    ): JsonObject {
        val out = JsonObject().apply {
            addProperty("kind", "allowance")
            addProperty("scope", "account")
            addProperty("unit", "credits")
            addProperty("observedAt", nowMillis())
        }
        val windows = JsonArray()

        val sections = listOf(
            Triple("window_limit_section", "订阅额度", "subscription"),
            Triple("incentive_quota_section", "活动赠送", "bonus"),
            Triple("enterprise_window_limit_section", "企业额度", "subscription"),
        )
        val present = sections.filter { (key, _, _) ->
            (summary.objOrNull(key)?.arrayOrNull("window_limit_groups")?.size() ?: 0) > 0
        }
        var totalRemaining = 0.0
        var totalCap = 0.0
        var hasAnyCount = false

        for ((sectionKey, sectionLabel, prefix) in present) {
            val section = summary.objOrNull(sectionKey) ?: continue
            val thisExhausted = sectionExhausted(section)
            val hasAlternative = present.any { (otherKey, _, _) ->
                otherKey != sectionKey && !sectionExhausted(summary.objOrNull(otherKey))
            }
            val groups = section.arrayOrNull("window_limit_groups") ?: continue
            for (groupElement in groups) {
                val group = groupElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val groupName = group.stringOrNull("feature_group_name").orEmpty().trim()
                    .ifEmpty { sectionLabel }
                val limits = group.arrayOrNull("window_limits") ?: continue
                for ((index, limitElement) in limits.withIndex()) {
                    val window = limitElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val used = num(window.get("used_amount"))
                    val limit = num(window.get("total_amount"))
                    val usedPercent = num(window.get("used_percent"))
                    val endMs = epochMillis(window.get("end_time"))
                    var name = prefix + "_" + window.stringOrNull("window_type").orEmpty()
                        .replace(Regex("[^A-Za-z0-9_-]"), "")
                        .ifEmpty { (index + 1).toString() }
                    if (name.length > 31) name = name.take(31)
                    val item = JsonObject().apply {
                        addProperty("name", name)
                        addProperty("unit", "credits")
                        addProperty("group", groupName)
                    }
                    if (used != null && limit != null && limit > 0) {
                        val remain = maxOf(0.0, limit - used)
                        item.addProperty("remaining", remain)
                        item.addProperty("total", limit)
                        item.addProperty("remainingPercent", maxOf(0.0, minOf(100.0, 100.0 * remain / limit)))
                        totalRemaining += remain
                        totalCap += limit
                        hasAnyCount = true
                    } else if (usedPercent != null) {
                        item.addProperty("remainingPercent", maxOf(0.0, minOf(100.0, 100.0 - usedPercent)))
                    }
                    endMs?.let { item.addProperty("resetAt", it) }
                    if (thisExhausted && hasAlternative) item.addProperty("aside", true)
                    windows.add(item)
                }
            }
        }

        // 营销赠金卡
        cards?.let { payload ->
            val list = payload.arrayOrNull("cards") ?: payload.objOrNull("data")?.arrayOrNull("cards")
            list?.forEachIndexed { index, element ->
                val card = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEachIndexed
                val remain = num(card.objOrNull("track_params")?.get("card_balance")) ?: return@forEachIndexed
                windows.add(JsonObject().apply {
                    addProperty("name", "gift_card_${index + 1}")
                    addProperty("unit", "credits")
                    addProperty("remaining", remain)
                    val usable = card.get("usable_on_current_device")
                    if (usable != null && usable.isJsonPrimitive &&
                        !runCatching { usable.asBoolean }.getOrDefault(true)
                    ) {
                        addProperty("aside", true)
                    }
                })
                totalRemaining += remain
                hasAnyCount = true
            }
        }

        // 签到状态（只读）
        checkin?.let { payload ->
            parseCheckin(payload)?.let { status ->
                if (status.first) {
                    windows.add(JsonObject().apply {
                        addProperty("name", if (status.second) "daily_checkin_done" else "daily_checkin_ready")
                        addProperty("remaining", if (status.second) 0 else maxOf(0, status.third))
                        addProperty("aside", true)
                        addProperty("unit", "credits")
                    })
                }
            }
        }

        if (!hasAnyCount) {
            val direct = num(summary.get("quota_remaining_amount"))
                ?: num(overview?.objOrNull("quota_balance_overview")?.get("total_remaining_amount"))
            if (direct != null) {
                totalRemaining = direct
                hasAnyCount = true
            }
        }
        if (hasAnyCount) out.addProperty("remaining", totalRemaining)
        if (totalCap > 0) out.addProperty("total", totalCap)
        out.add("windows", windows)
        val subscription = overview?.objOrNull("current_subscription") ?: summary.objOrNull("current_subscription")
        if (subscription != null) {
            val display = subscription.objOrNull("display")
            var plan = display?.stringOrNull("short_name").orEmpty()
                .ifEmpty { display?.stringOrNull("product_name").orEmpty() }
                .ifEmpty { "豆包工作" }
            val gift = overview?.get("is_membership_gift")?.let {
                it.isJsonPrimitive && runCatching { it.asBoolean }.getOrDefault(false)
            } ?: false
            if (gift && !plan.contains("赠送")) plan += "（赠送）"
            out.addProperty("plan", plan)
        }
        return out
    }

    private fun sectionExhausted(section: JsonObject?): Boolean {
        val groups = section?.arrayOrNull("window_limit_groups") ?: return false
        var sawAny = false
        for (element in groups) {
            val group = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val limits = group.arrayOrNull("window_limits") ?: continue
            for (limitElement in limits) {
                val window = limitElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val used = num(window.get("used_amount"))
                val limit = num(window.get("total_amount"))
                if (used == null || limit == null || limit <= 0) continue
                sawAny = true
                if (used < limit) return false
            }
        }
        return sawAny
    }

    /**
     * 读签到状态，返回 `(找到了活动, 今天已签, 签到可得积分)`。
     *
     * 上游结构随活动改版会变，所以按「有没有 `claimed` 之类的字段」宽松找，
     * 找不到就返回 null 而不是猜一个「未签到」—— 猜错会让用户白点一次。
     */
    private fun parseCheckin(payload: JsonObject): Triple<Boolean, Boolean, Int>? {
        var found = false
        var claimed = false
        var points = 0
        fun walk(node: com.google.gson.JsonElement?, depth: Int) {
            if (node == null || depth > 6) return
            if (node.isJsonArray) {
                node.asJsonArray.forEach { walk(it, depth + 1) }
                return
            }
            if (!node.isJsonObject) return
            val obj = node.asJsonObject
            val claimedFlag = obj.get("claimed") ?: obj.get("is_claimed") ?: obj.get("has_claimed")
            val reward = obj.get("reward_amount") ?: obj.get("points") ?: obj.get("reward")
            if (claimedFlag != null && claimedFlag.isJsonPrimitive) {
                found = true
                if (runCatching { claimedFlag.asBoolean }.getOrDefault(false)) claimed = true
            }
            if (reward != null && reward.isJsonPrimitive) {
                val value = runCatching { reward.asInt }.getOrDefault(0)
                if (value > 0 && value < 1_000_000) points = maxOf(points, value)
            }
            for ((_, value) in obj.entrySet()) {
                if (value.isJsonObject || value.isJsonArray) walk(value, depth + 1)
            }
        }
        walk(payload, 0)
        return if (found) Triple(true, claimed, points) else null
    }

    private fun num(element: com.google.gson.JsonElement?): Double? {
        if (element == null || !element.isJsonPrimitive) return null
        val value = runCatching { element.asDouble }.getOrNull() ?: return null
        return if (value.isFinite()) value else null
    }

    /** 上游的时间字段可能是秒、毫秒或带小数的字符串，统一成毫秒。 */
    private fun epochMillis(element: com.google.gson.JsonElement?): Long? {
        val value = num(element) ?: return null
        if (value <= 0) return null
        return if (value < 1e12) (value * 1000).toLong() else value.toLong()
    }
}
