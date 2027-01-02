package io.synapse.core.provider.codebuddy

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.ACTION_CHECKIN
import io.synapse.core.provider.ACTION_TASKS
import io.synapse.core.provider.ACTION_COMPLETE_TASKS
import io.synapse.core.provider.AggregatedChatCall
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.CreditInfo
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.DeviceCodeSupport
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.FailedChatCall
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderActionResult
import io.synapse.core.provider.ProviderCapability
import io.synapse.core.provider.ProviderModel
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.ProviderTask
import io.synapse.core.provider.isStreamingBody
import io.synapse.core.provider.requestedModelOf
import io.synapse.core.provider.ProviderTaskListView
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.StreamFailureChatCall
import io.synapse.core.provider.StreamingChatCall
import io.synapse.core.provider.UpstreamError
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.boolOrNull
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.bodySnippet
import io.synapse.core.protocol.FALLBACK_CONVERSATION_ID
import io.synapse.core.protocol.stableConversationId
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.firstLong
import io.synapse.core.util.firstString
import io.synapse.core.util.jwtClaim
import io.synapse.core.util.jwtClaimLong
import io.synapse.core.util.longOrNull
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.objOrNull
import io.synapse.core.util.str
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 腾讯 WorkBuddy / CodeBuddy（`copilot.tencent.com`，国际版 `workbuddy.ai`）。
 *
 * 登录是设备授权：`POST /v2/plugin/auth/state?platform=CLI` 拿授权链接，
 * 用户在 WebView 里扫码/登录后，`GET /v2/plugin/auth/token?state=…` 轮询拿 token。
 * 对话走 `/v2/chat/completions`（OpenAI 兼容，但**上游拒绝非流式**，必须强制 `stream:true`）。
 */
class CodeBuddyProvider internal constructor(
    private val region: () -> String = { REGION_CN },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
    /** 端点解析：默认按区域取官方端点，测试可指向本地假上游。 */
    private val endpointFor: (String) -> Endpoint = { endpointOf(it) },
    /** 写动作之间的停顿（上游对密集写有风控）；测试里换成空实现。 */
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) : Provider, DeviceCodeSupport, io.synapse.core.provider.RegionAwareSupport {

    override val id: String = ID
    override val displayName: String = "腾讯"
    override val authKind: AuthKind = AuthKind.DEVICE_CODE
    override val capabilities: Set<ProviderCapability> = setOf(
        ProviderCapability.CREDIT_REFRESH,
        ProviderCapability.CHECKIN,
        ProviderCapability.TASKS,
        ProviderCapability.TASK_AUTO_COMPLETE,
    )

    // ------------------------------------------------------------------ 模型

    /**
     * 模型目录**只在登录后**向官方接口拉取。
     *
     * 没有账号时不返回任何模型：拉取不到真实目录就返回空列表，
     * 不能把硬编码清单当成可用模型列出来，否则用户会以为能直接调用，实际一发请求就 401。
     */
    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        // 没有账号不算「失败」——登录前本就不该有模型，不能报红吓人。
        val credential = account?.let { parse(it) }
            ?: return ProviderModelCatalogView(emptyList(), fromFallback = false, error = "")
        return try {
            val models = fetchModels(credential)
            if (models.isEmpty()) {
                ProviderModelCatalogView(emptyList(), fromFallback = false, error = "上游返回空模型列表")
            } else {
                ProviderModelCatalogView(models, fromFallback = false, error = "")
            }
        } catch (e: Exception) {
            ProviderModelCatalogView(emptyList(), fromFallback = false, error = NetworkErrorText.describe(e, NetworkErrorText.hostOf(chatBase(null))))
        }
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        // 默认走官方的 Auto（id = default-model）；模型列表里首位顺序会随上游变化，不能拿它当默认。
        if (model.isEmpty() || model == "auto") return DEFAULT_MODEL_ID
        return model
    }

    /**
     * 上游域名后缀（代理分流的判定依据）。
     *
     * 注意成长中心分为**插件链路**（`copilot.tencent.com` / `codebuddy.cn`）与
     * **网页链路**（`workbuddy.cn`），两条路用的是不同身份头，域名都要列上，
     * 否则代理开关对网页链路不生效。
     */
    override fun hosts(): List<String> =
        listOf("copilot.tencent.com", "codebuddy.cn", "workbuddy.cn", "codebuddy.ai", "workbuddy.ai")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val credential = parse(account) ?: return FailedChatCall(401, "凭证无法解析")
        // 已确定过期、且刷新刚刚连续失败：如实报一个**可重试**的错误。
        // 不能带着过期 token 打上游——那会拿到 401，被分类成 SESSION_DEAD 而把账号硬禁用，
        // 一次瞬时刷新失败就变成了用户看到的「登录失效」。连续失败超过上限就不再护着，
        // 让真正的死会话（refresh_token 已被吊销）照常暴露出来。
        if (shouldShieldExpiredCredential(
                expiresAt = credential.expiresAt,
                streak = synchronized(refreshLock) { refreshFailureStreak[account.uid] ?: 0 },
                nowSeconds = nowMillis() / 1000,
            )
        ) {
            return FailedChatCall(503, "凭证已过期且刷新未成功，稍后会自动重试")
        }
        val streaming = isStreamingBody(openAiBody)
        val model = resolveModel(requestedModelOf(openAiBody))
        val request = prepareCodeBuddyRequest(openAiBody)
        val prepared = request.body
        // 工具名被改写过时，响应里的调用名要还原（空表 = 直接透传）
        val restoreNames = request.toolNameRestore

        val conn = try {
            open("${chatBase(credential)}$PATH_CHAT", credential, prepared, chatHeaders(credential, prepared))
        } catch (e: Exception) {
            val where = NetworkErrorText.hostOf(chatBase(credential))
            hooks.onLog("腾讯请求异常：${NetworkErrorText.logText(e, where)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, where))
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect()
            val where = NetworkErrorText.hostOf(chatBase(credential))
            hooks.onLog("腾讯请求异常：${NetworkErrorText.logText(e, where)}")
            return FailedChatCall(0, NetworkErrorText.describe(e, where))
        }
        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readLimited(conn.errorStream) }.getOrDefault("")
            // WWW-Authenticate 必须在断开连接前读：它是区分「真失效」与「裸 401」的权威信号
            val wwwAuth = conn.getHeaderField("WWW-Authenticate")
            conn.disconnect()
            if (isBareUnauthorized(status, errorBody, wwwAuth)) {
                // 裸 401 ≠ 登录失效：账号保持可用、绝不去花一次性 refresh_token，
                // 按「可退避重试」（429 → SOFT_RATE）交回引擎。
                hooks.onLog("腾讯裸 401（凭证未判定失效，保持登录态）：${errorBody.trim().take(120)}")
                return FailedChatCall(429, BARE_401_MESSAGE)
            }
            return FailedChatCall(status, errorBody)
        }

        val contentType = conn.contentType.orEmpty()
        val stream = conn.inputStream
        if (contentType.contains("event-stream", ignoreCase = true)) {
            // 安全过滤拒绝时上游会把一句道歉当正文流出来并给 finish_reason=content_filter：
            // 把这句话摘掉、保留 finish/usage，避免客户端把它当成正常回答。
            val filtered = CodeBuddyFilterRefusalStream(stream)
            if (streaming) {
                val body = if (restoreNames.isEmpty()) filtered else ToolNameRestoringStream(filtered, restoreNames)
                return StreamingChatCall(status, body) { conn.disconnect() }
            }
            val aggregated = try {
                OpenAiSseAggregator.aggregate(filtered, model)
            } finally {
                conn.disconnect()
            }
            return AggregatedChatCall(status, restoreToolNames(aggregated, restoreNames))
        }

        val text = runCatching { stream.use { HttpSupport.readLimited(it) } }.getOrDefault("")
        conn.disconnect()
        // 200 也可能是「HTTP 200 + 业务错误码」（与 Loomy 同形）：不校验会把真实错误
        // 当成正常聚合结果，下游只会报「上游返回了空回复」，用户看不到真正原因。
        val businessCode = runCatching { JsonParser.parseString(text).asJsonObject.get("code")?.asLong }
            .getOrNull()
        if (businessCode != null && businessCode != 0L) {
            return StreamFailureChatCall(200, classify(200, text))
        }
        return AggregatedChatCall(status, restoreToolNames(text, restoreNames))
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val message = extractMessage(body)
        val kind = when {
            // 401/403 是凭证失效：必须判 SESSION_DEAD，网关才会禁用该账号并换家。
            // 落到下面的 400..499 → CLIENT 的话会被当作客户端错误早返回，
            // 死账号被反复选中、用户持续收到「请求被上游拒绝」。其余五家都这么映射。
            status == 401 || status == 403 -> ErrorKind.SESSION_DEAD
            status == 402 -> ErrorKind.QUOTA
            // 429 分两种：业务码 6004 **或**「该模型频率超限」文案，是**该模型**超限；
            // 其余 429（账号级限流）才按可退避的限流处理。
            status == 429 -> if (isModelLimited(body)) ErrorKind.MODEL_LIMIT else ErrorKind.SOFT_RATE
            status == 404 -> ErrorKind.NOT_FOUND
            status in 500..599 -> ErrorKind.SERVER
            isModelLimited(body) -> ErrorKind.MODEL_LIMIT
            matchesQuota(body) -> ErrorKind.QUOTA
            matchesSessionDead(body) -> ErrorKind.SESSION_DEAD
            status in 400..499 -> ErrorKind.CLIENT
            else -> ErrorKind.CLIENT
        }
        val cooldownMs = if (kind == ErrorKind.MODEL_LIMIT) {
            modelResetCooldownMs(message.ifEmpty { body }, nowMillis())
        } else {
            0L
        }
        return UpstreamError(
            kind,
            message.ifEmpty { "上游 HTTP $status" + bodySnippet(body) },
            cooldownMs = cooldownMs,
        )
    }

    /**
     * 从「该模型频率超限」的文案里解析**明确的重置时刻**，返回距 [now] 的毫秒数。
     *
     * 上游原话形如：
     * - 中文：`您的使用量已超出频率限制，将在 2026-10-31 19:26:07 UTC+8 重置`
     * - 英文：`usage exceeds frequency limit, but don't worry, your usage will reset at 2026-10-31 19:26:07 UTC+8, ...`
     *
     * 文案里的时间带 `UTC±X` 时区：按 UTC 解析后减去 `sign * 偏移` 得到真实时刻
     * （`UTC+8` 的本地时刻比 UTC 早 8 小时）。只在「解析成功、是未来、且不超过
     * [MAX_RESET_WINDOW_MS]」时采用；解析不到或时间离谱返回 0，调用方退回默认冷却。
     */
    private fun modelResetCooldownMs(text: String, now: Long): Long {
        val match = MODEL_RESET_AT_REGEX.find(text) ?: return 0L
        val parts = match.groupValues
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        val base = runCatching {
            formatter.parse("${parts[1]}-${parts[2]}-${parts[3]} ${parts[4]}:${parts[5]}:${parts[6]}")
        }.getOrNull()?.time ?: return 0L
        val sign = if (parts[7] == "-") -1 else 1
        val offsetHours = parts[8].toIntOrNull() ?: return 0L
        val offsetMinutes = parts[9].ifEmpty { "0" }.toIntOrNull() ?: return 0L
        if (offsetHours > 14 || offsetMinutes > 59) return 0L
        val resetAt = base - sign * (offsetHours * 60L + offsetMinutes) * 60_000L
        val delta = resetAt - now
        if (delta <= 0L || delta > MAX_RESET_WINDOW_MS) return 0L
        return delta
    }

    /**
     * 是不是「该模型频率超限」。
     *
     * 上游并不总是带业务码 6004：实测 `usage exceeds frequency limit, but don't worry,
     * your usage will reset at ...` 这种回包可能没有 code 字段。只认 6004 会把它
     * 误判成账号级限流（SOFT_RATE），于是网关只在**同一个号**上退避重试，不会换号——
     * 而这类限制恰恰是**按账号算的**，换个号立刻就能用。
     *
     * 注意匹配顺序：`usage exceeds frequency limit` 先于普通限流判断，
     * 否则会被 SOFT_RATE 抢先。
     */
    private fun isModelLimited(body: String): Boolean {
        if (businessCode(body) == CODE_MODEL_LIMITED) return true
        val lower = body.lowercase()
        return MODEL_LIMITED_MARKERS.any { lower.contains(it) }
    }

    /** 取响应体里的业务码；取不到/非数字返回 null。 */
    private fun businessCode(body: String): Long? =
        runCatching { JsonParser.parseString(body).asJsonObject.get("code")?.asLong }.getOrNull()

    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val credential = parse(account) ?: return null
        return try {
            val (status, text) = postJson(
                "${billingBase(credential)}$PATH_USER_RESOURCE",
                credential,
                userResourceBody(),
                billingHeaders(credential),
            )
            if (status !in 200..299) {
                return CreditInfo(
                    0,
                    known = false,
                    detail = failure("额度接口", endpoint(credential), "${billingBase(credential)}$PATH_USER_RESOURCE", status, text),
                )
            }
            val data = envelopeData(text) ?: return CreditInfo(0, known = false, detail = "响应缺少 data")
            val accounts = data.objOrNull("Response")?.objOrNull("Data")?.arrayOrNull("Accounts")
                ?: return CreditInfo(0, known = false, detail = "响应缺少 Response.Data.Accounts")
            var remain = 0L
            var fieldSeen = false
            accounts.forEach { element ->
                val item = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
                // 字段缺失（结构改口径）不能当成「额度就是 0」：三个键全缺时视为解析不了，报 known=false
                val size = item.longOrNull("CycleCapacitySize")
                val cycleRemain = item.longOrNull("CycleCapacityRemain")
                val capacityRemain = item.longOrNull("CapacityRemain")
                if (size == null && cycleRemain == null && capacityRemain == null) return@forEach
                fieldSeen = true
                val value = if ((size ?: 0L) > 0 || (cycleRemain ?: 0L) > 0) {
                    cycleRemain ?: 0L
                } else {
                    capacityRemain ?: 0L
                }
                if (value > 0) remain += value
            }
            if (!fieldSeen) return CreditInfo(0, known = false, detail = "响应里没有可识别的额度字段")
            CreditInfo(remain, known = true, detail = "周期剩余 $remain")
        } catch (e: Exception) {
            CreditInfo(0, known = false, detail = NetworkErrorText.describe(e, NetworkErrorText.hostOf(billingBase(null))))
        }
    }

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult {
        // 国际版（workbuddy.ai）没有签到制度与成长中心，这两个操作只对国内版有意义。
        // 选目标时已由 [supportsAction] 排掉，这里只是兵底（防止直接调用绕过过滤）。
        val credential = parse(account)
        if (credential != null && regionOf(credential) == REGION_GLOBAL) {
            return when (action) {
                ACTION_CHECKIN, ACTION_TASKS, ACTION_COMPLETE_TASKS ->
                    ProviderActionResult.failure("国外账号没有签到与成长中心")
                else -> ProviderActionResult.unsupported(action)
            }
        }
        // 企业账号没有个人成长体系：同属不适用，选目标时已排掉
        if (credential != null && credential.enterpriseId.isNotEmpty()) {
            return when (action) {
                ACTION_CHECKIN, ACTION_TASKS, ACTION_COMPLETE_TASKS ->
                    ProviderActionResult.failure("企业账号没有个人成长体系（签到/任务仅个人账号可用）")
                else -> ProviderActionResult.unsupported(action)
            }
        }
        // 指定了具体任务就是「只领这一个」（详情页单个任务上的领取按钮）
        val singleTask = payload.get("task_code")?.asString.orEmpty()
        return when (action) {
            ACTION_CHECKIN -> checkin(account)
            ACTION_TASKS -> if (singleTask.isEmpty()) growth(account) else claimSingleTask(account, singleTask)
            ACTION_COMPLETE_TASKS -> completeTasks(account, singleTask)
            else -> ProviderActionResult.unsupported(action)
        }
    }

    /** 单个任务的领奖（详情页用）：先确保已接单，再领奖。 */
    private fun claimSingleTask(account: ProviderAccount, taskCode: String): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val base = "${chatBase(credential)}$PATH_GROWTH"
        val headers = billingHeaders(credential)
        val parts = ArrayList<String>()
        acceptTaskCodes(credential, base, headers, listOf(taskCode), parts)
        val body = fetchTasksBody(credential, base, headers)
            ?: return ProviderActionResult.failure("拉取任务列表失败")
        val task = parseGrowthTasks(body).tasks.firstOrNull { it.code == taskCode }
            ?: return ProviderActionResult.failure("任务不存在：$taskCode")
        if (!task.progressDone) {
            return ProviderActionResult.failure("「${task.title}」还没完成，无法领奖")
        }
        claimTaskReward(credential, task, parts)
        return ProviderActionResult.success(parts.joinToString("；").ifEmpty { "「${task.title}」暂无可领取的奖励" })
    }

    /**
     * 成长中心一键领取（WorkBuddy 的「任务」就在这里）。
     *
     * 顺序按官方客户端的行为链：
     *   签到日历 → 新手礼包 / 补偿 → 领养 Buddy → 连登档位兑奖 → 抽奖
     *   → 领旅行礼物 / 派 Buddy 出发 → 领任务 → 开盲盒 → 开学季
     *
     * 各步单独容错：某一步的业务拒绝（活动未开、无配额、条件未达）不该让其它步失败。
     */
    private fun growth(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val base = "${chatBase(credential)}$PATH_GROWTH"
        val headers = billingHeaders(credential)
        val parts = ArrayList<String>()

        claimGiftAndCompensation(credential, headers, parts)
        adoptBuddy(credential, headers, parts)
        redeemStreak(credential, headers, parts)
        drawLottery(credential, headers, parts)
        claimTravel(credential, base, headers, parts)
        claimTasks(credential, base, headers, parts)
        openBlindBox(credential, base, headers, parts)
        claimSchoolSeason(credential, headers, parts)

        return ProviderActionResult.success(
            if (parts.isEmpty()) "成长中心没有可领取的内容" else parts.joinToString("；"),
        )
    }

    /** 新手礼包与补偿：两个独立的一次性领取，各自容错。 */
    private fun claimGiftAndCompensation(
        credential: Credential,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        val billingRoot = chatBase(credential)
        for ((path, label) in listOf(
            "/billing/meter/claim-gift" to "新手礼包",
            "/billing/meter/claim-compensation" to "补偿",
        )) {
            runCatching {
                val (status, body) = postJson("${billingRoot}$path", credential, "{}", headers)
                if (status !in 200..299) return@runCatching
                val credit = jsonOf(body)?.firstNumber("credit", "reward_credit", "amount")
                if (credit != null) parts.add("$label +$credit")
            }
        }
    }

    /**
     * 领养 Buddy：先报「完成任务」，再同意协议，最后触发领养。
     *
     * 三步有先后依赖，任一步失败就停（上游会以 `first_buddy task not completed yet` 拒绝）。
     * 注意路径**没有 /v2 前缀**（与其它成长接口不同）。
     */
    private fun adoptBuddy(
        credential: Credential,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        val root = chatBase(credential)
        runCatching {
            val (infoStatus, infoBody) = getJson("$root$PATH_GROWTH/buddy/info", headers)
            if (infoStatus !in 200..299) return@runCatching
            val adopted = jsonOf(infoBody)?.let { obj ->
                val buddy = obj.objOrNull("buddy") ?: obj.objOrNull("data")?.objOrNull("buddy")
                buddy != null && buddy.entrySet().isNotEmpty()
            } ?: false
            if (adopted) return@runCatching

            val agree = "${chatBase(credential)}/activity/growth/buddy/agreement"
            runCatching { postJson(agree, credential, """{"agree":true}""", headers) }
            val first = "${chatBase(credential)}/activity/growth/buddy/first"
            val (status, body) = postJson(first, credential, "{}", headers)
            if (status in 200..299) {
                val credit = jsonOf(body)?.firstNumber("credit", "reward_credit")
                parts.add(if (credit != null) "领养 Buddy +$credit" else "领养 Buddy")
            }
        }
    }

    /**
     * 连登档位兑奖：查连登状态，对**已达标但未领取**的档位调 redeem。
     *
     * 档位固定 `7d` / `14d` / `28d`；每次请求要带一个全新的小写 UUIDv4 作为幂等键。
     */
    private fun redeemStreak(
        credential: Credential,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = chatBase(credential)
            val (status, body) = getJson("$root/activity/growth/streak", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val entitle = obj.objOrNull("redemption_status") ?: obj.objOrNull("data")?.objOrNull("redemption_status")
            for (tier in listOf("7d", "14d", "28d")) {
                val state = entitle?.str("tier_${tier}_status").orEmpty().lowercase()
                // 已领过 / 未达标都跳过；只处理明确可领的
                if (state.isEmpty() || state == "claimed" || state == "redeemed" || state == "false") continue
                if (state != "true" && state != "available" && state != "claimable") continue
                val (rs, _) = postJson("$root/activity/growth/redeem", credential, """{"tier":"$tier","client_token":"${uuid4()}"}""", headers)
                if (rs in 200..299) parts.add("连登 $tier 兑奖")
            }
        }
    }

    /** 抽奖：先查次数，有剩余就抽（每次全新 client_token）。 */
    private fun drawLottery(
        credential: Credential,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = chatBase(credential)
            val (status, body) = getJson("$root/activity/growth/lottery/summary", headers)
            if (status !in 200..299) return@runCatching
            val chances = jsonOf(body)?.firstNumber("chances", "chance", "count") ?: return@runCatching
            if (chances <= 0) return@runCatching
            val draws = minOf(chances.toInt(), MAX_LOTTERY_DRAWS)
            repeat(draws) {
                val (rs, rb) = postJson(
                    "$root/activity/growth/lottery/draw",
                    credential,
                    """{"client_token":"${uuid4()}"}""",
                    headers,
                )
                if (rs in 200..299) {
                    val prize = jsonOf(rb)?.firstString("prize_code").orEmpty()
                    parts.add(if (prize.isEmpty()) "抽奖" else "抽奖 $prize")
                }
            }
        }
    }

    /** 开学季：活动在期时领任务奖、再用获得的机会抽转盘。 */
    private fun claimSchoolSeason(
        credential: Credential,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val root = chatBase(credential)
            val (status, body) = getJson("$root/portal/activity/school/tasks", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val payload = obj.objOrNull("data") ?: obj
            if (payload.get("in_period")?.asBoolean != true) return@runCatching
            payload.arrayOrNull("tasks")?.forEach { element ->
                val task = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
                val code = task.firstString("task_code")
                if (code.isEmpty()) return@forEach
                val done = task.objOrNull("progress")?.let { p ->
                    val cur = p.firstNumber("current", "progress") ?: 0.0
                    val target = p.firstNumber("target", "target_count") ?: 1.0
                    cur >= target && target > 0
                } ?: false
                val st = task.firstString("status").lowercase()
                if (!done || st == "claimed" || st == "received") return@forEach
                val (rs, _) = postJson("$root/portal/activity/school/tasks/$code/claim", credential, "{}", headers)
                if (rs in 200..299) parts.add("开学季任务 $code")
            }
            // 有抽奖机会就转一次
            val (cs, cb) = getJson("$root/portal/activity/school/config", headers)
            if (cs in 200..299) {
                val balance = jsonOf(cb)?.let { o ->
                    (o.objOrNull("chance") ?: o.objOrNull("data")?.objOrNull("chance"))?.let {
                        it.firstNumber("balance", "count")
                    }
                } ?: 0.0
                if (balance > 0) {
                    val (ws, wb) = postJson(
                        "$root/portal/activity/school/wheel/draw",
                        credential,
                        """{"draw_uuid":"${uuid4()}"}""",
                        headers,
                    )
                    if (ws in 200..299) {
                        val prize = jsonOf(wb)?.firstString("prize_code").orEmpty()
                        parts.add(if (prize.isEmpty()) "开学季转盘" else "开学季转盘 $prize")
                    }
                }
            }
        }
    }

    /** 旅行：已到达先领礼物，空闲则派 Buddy 出发。 */
    private fun claimTravel(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val (status, body) = getJson("$base/buddy/travel/status", headers)
            if (status !in 200..299) return@runCatching
            val obj = jsonOf(body) ?: return@runCatching
            val state = obj.firstString("state")
            val dailyLimit = obj.get("daily_limit_reached")?.asBoolean ?: false
            when {
                state == "arrived" -> {
                    val recordId = obj.firstString("record_id")
                    if (recordId.isEmpty()) return@runCatching
                    val payload = JsonObject().apply { addProperty("record_id", recordId) }.toString()
                    val (code, text) = postJson("$base/buddy/travel/claim", credential, payload, headers)
                    if (code in 200..299) {
                        val credit = jsonOf(text)?.firstLong("reward_credit") ?: 0L
                        parts.add(if (credit > 0) "旅行礼物 +$credit" else "已领旅行礼物")
                    }
                }
                state == "idle" && !dailyLimit -> {
                    val (cfgCode, cfgBody) = getJson("$base/buddy/travel/config", headers)
                    if (cfgCode !in 200..299) return@runCatching
                    val location = jsonOf(cfgBody)?.arrayOrNull("locations")?.firstOrNull()
                        ?.let { runCatching { it.asJsonObject }.getOrNull() } ?: return@runCatching
                    val locationId = location.firstString("id")
                    if (locationId.isEmpty()) return@runCatching
                    val payload = JsonObject().apply { addProperty("location_id", locationId) }.toString()
                    val (code, text) = postJson("$base/buddy/travel/depart", credential, payload, headers)
                    if (code in 200..299) {
                        val name = jsonOf(text)?.objOrNull("location")?.firstString("name").orEmpty()
                        parts.add(if (name.isEmpty()) "已派 Buddy 出发" else "派 Buddy 去$name")
                    }
                }
            }
        }
    }

    /**
     * 取 CodeBuddy 响应里的 `data` 外层。
     *
     * 该供应商大部分接口把业务字段包在 `{code,msg,data}` 里，个别接口直接给顶层对象，
     * 少了这一步会静默地「什么都读不到」——而且看上去像上游没有数据（例如成长任务中心
     * 会显示「活动未开启」、「领取」按钮点了没反应）。
     */
    private fun dataOrRoot(obj: JsonObject): JsonObject = obj.objOrNull("data") ?: obj

    /**
     * 任务：未领取的先接单（进度从接单那刻才开始计），已接单且达标的领奖。
     */
    private fun claimTasks(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val tasks = fetchTasksBody(credential, base, headers)
                ?.let { parseGrowthTasks(it).tasks }
                .orEmpty()
            if (tasks.isEmpty()) return@runCatching
            // 1) 先接单：上游要求先接单才记进度（官方客户端上的「去完成」）
            acceptTaskCodes(credential, base, headers, tasks.filter { needsTaskAccept(it) }.map { it.code }, parts)
            // 2) 再领奖：奖励不在 accept 响应里，要单独调 claim（官方客户端上的「领取奖励」）
            for (task in tasks) {
                if (!task.claimable) continue
                claimTaskReward(credential, task, parts)
            }
        }
    }

    /** 拉任务列表原始报文；上游非 2xx 时返回 null（调用方各自处理）。 */
    private fun fetchTasksBody(credential: Credential, base: String, headers: Map<String, String>): String? {
        val (status, body) = getJson("$base/tasks", headers)
        return body.takeIf { status in 200..299 }
    }

    /**
     * 批量接单：上游按批接收 `task_codes`（参照实现一次最多 20 个）。
     *
     * 接单失败过去被静默吞掉，任务自然永远不点亮，看上去像「这个按钮没用」。
     */
    private fun acceptTaskCodes(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        codes: List<String>,
        parts: MutableList<String>,
    ) {
        if (codes.isEmpty()) return
        for (chunk in codes.distinct().chunked(ACCEPT_CHUNK_SIZE)) {
            runCatching {
                val (status, _) = postJson("$base/tasks/accept", credential, acceptPayload(chunk), headers)
                if (status !in 200..299) return@runCatching
                parts.add("接取任务 ${chunk.size} 个")
            }
        }
    }

    /**
     * 领单个任务的奖励。
     *
     * 注意路径**没有 `/v2` 前缀**（与领养 Buddy 等接口一致），响应里是 `data.credit` / `data.energy`。
     */
    private fun claimTaskReward(credential: Credential, task: ProviderTask, parts: MutableList<String>) {
        runCatching {
            val url = "${chatBase(credential)}$PATH_GROWTH/tasks/${task.code}/claim"
            val (status, body) = postJson(url, credential, "{}", billingHeaders(credential))
            if (status !in 200..299) return@runCatching
            val envelope = jsonOf(body)
            // 200 + 非 0 业务码（典型：task not completed）算失败，不能当领到奖
            if (envelope?.get("code")?.asLong?.let { it != 0L } == true) return@runCatching
            val credit = envelope?.let { dataOrRoot(it) }?.firstLong("credit") ?: 0L
            parts.add(if (credit > 0) "领任务奖「${task.title}」+$credit" else "领取任务「${task.title}」")
        }
    }

    /** 该任务现在是否要发 accept 请求。
     *
     * 上游 `accept_status` 取值是 `not_accepted` / `in_progress` / `claimed`：
     * - `claimed` 已领完，不再打；
     * - `in_progress` 且未做完：已经接单，等用户完成，不重复提交；
     * - 其余（含 `not_accepted`）要接单——按官方说明，**不先接单就不会记进度**；
     * - 已完成且未领取：这次请求就是领奖。
     */
    internal fun needsTaskAccept(task: ProviderTask): Boolean = when {
        task.claimed -> false
        task.status.equals("in_progress", ignoreCase = true) && !task.progressDone -> false
        else -> true
    }

    /** 接单请求体：上游要 `task_codes` 数组；提出来便于单测锁定形状。 */
    internal fun acceptPayload(codes: List<String>): String =
        JsonObject().apply {
            add("task_codes", JsonArray().apply { codes.forEach { add(it) } })
        }.toString()

    /**
     * 自动完成成长任务：先接单，再按 [CodeBuddyTaskComplete] 的配方推进进度，最后领奖。
     *
     * 与 [growth] 的分工：[growth] 只是「一键领取」（接单 + 领已达标奖励），任务本身要用户自己去官方
     * 客户端做；这里把任务也做完——上游把进度记在客户端埋点事件上，逐条上报对应事件即可推进，
     * 对话类任务还会真发一次对话。
     *
     * 顺序与官方客户端一致：**先接单再做事**（没接单不计进度），最后领奖。
     * 没有配方的任务不假装完成，在结果里点名列出。
     *
     * [singleTask] 非空时只处理这一条（详情页单条任务上的按钮）。
     */
    private fun completeTasks(account: ProviderAccount, singleTask: String): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        val base = "${chatBase(credential)}$PATH_GROWTH"
        val headers = billingHeaders(credential)
        val adopted = ArrayList<String>()
        val notes = ArrayList<String>()
        val pushed = ArrayList<String>()
        val claimed = ArrayList<String>()
        fun scoped(task: ProviderTask): Boolean = singleTask.isEmpty() || task.code == singleTask

        // 前置：没有 Buddy 实例时上游会拒掉其余任务的接单（prerequisite not met: first_buddy）
        runCatching { adoptBuddy(credential, headers, adopted) }

        val before = fetchTasksBody(credential, base, headers)?.let { parseGrowthTasks(it).tasks }
            ?: return ProviderActionResult.failure("拉取任务列表失败")
        acceptTaskCodes(
            credential,
            base,
            headers,
            // 未解锁的先不接：接了也只会拿到「task locked until …」
            before.filter { scoped(it) && !it.locked && needsTaskAccept(it) }.map { it.code },
            notes,
        )

        for (task in before.filter { scoped(it) && !it.completed && !it.locked }) {
            val recipe = CodeBuddyTaskComplete.recipeFor(task.code) ?: continue
            if (recipe.nightOnly && !isNightWindow()) {
                notes.add("「${recipe.label}」只在 23:00-08:00 计数，已跳过")
                continue
            }
            val gap = if (task.target > 0) (task.target - task.current).toInt().coerceAtLeast(1) else 1
            var rounds = 0
            repeat(minOf(gap, recipe.maxRounds)) { round ->
                // 先真发对话、再拿它的会话 id 上报：埋点里的会话必须真实存在，否则不计进度
                val prompt = recipe.chatFor?.invoke(round)
                val session = prompt?.let { runCatching { growthChat(account, it) }.getOrNull() }
                val events = recipe.events(
                    GrowthContext(
                        uid = credential.uid.ifEmpty { account.uid },
                        nickname = account.nickname,
                        nowMillis = nowMillis(),
                    ),
                    round,
                    session,
                )
                val (status, _) = reportEvents(credential, events)
                if (status !in 200..299) return@repeat
                rounds++
                pause(WRITE_GAP_MS)
            }
            if (rounds > 0) pushed.add("${recipe.label}×$rounds")
        }

        // 回读一次再领奖：上游记进度有延迟，判据用进度本身而不是 accept_status
        val after = fetchTasksBody(credential, base, headers)?.let { parseGrowthTasks(it).tasks }.orEmpty()
        for (task in after.filter { scoped(it) && !it.locked && it.claimable }) {
            claimTaskReward(credential, task, claimed)
        }

        val summary = ArrayList<String>()
        summary.addAll(adopted)
        if (pushed.isNotEmpty()) summary.add("已推进 " + pushed.joinToString("、"))
        summary.addAll(claimed)
        summary.addAll(notes)
        var message = summary.joinToString("；")
        val unsupported = after
            .filter { scoped(it) && !it.completed && !it.locked && CodeBuddyTaskComplete.recipeFor(it.code) == null }
            .map { it.title }
        if (unsupported.isNotEmpty()) {
            val tail = "暂不支持自动完成：" + unsupported.joinToString("、")
            message = if (message.isEmpty()) tail else "$message；$tail"
        }
        return ProviderActionResult.success(message.ifEmpty { "没有需要完成的任务" })
    }

    /**
     * 桌面域埋点上报：`POST /v2/report`，请求体是**裸数组**（不是 `{code,msg,data}` 信封）。
     *
     * 官方客户端的「去完成」就是这个请求；X-Domain 固定声明 `copilot.tencent.com`
     * （与桌面客户端的 chatBase 一致，区域分叉只发生在对话/额度链路）。
     */
    private fun reportEvents(credential: Credential, events: List<JsonObject>): Pair<Int, String> {
        if (events.isEmpty()) return 200 to ""
        val body = JsonArray().apply { events.forEach { add(it) } }.toString()
        val headers = buildMap {
            put("Authorization", "Bearer ${credential.accessToken}")
            put("Accept", "application/json, text/plain, */*")
            put("X-Domain", "copilot.tencent.com")
            put("X-Product", "SaaS")
            put("X-Request-ID", CodeBuddyTaskComplete.newMessageId(nowMillis()))
            put("User-Agent", CodeBuddyTaskComplete.DESKTOP_UA)
            if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
        }
        return runCatching {
            postJson("${chatBase(credential)}$PATH_REPORT", credential, body, headers)
        }.getOrElse { e ->
            // 网络异常不该中断整个账号：单条上报失败按「没生效」处理，后面的任务照常走
            0 to (e.message ?: "上报失败")
        }
    }

    /**
     * 任务推进用的一次真实对话，返回这次对话的会话标识。
     *
     * 埋点里的 conversationId 必须指向**真实发出的那次对话**（自造 UUID 上游不认），
     * 所以这里把请求头里声明的会话 id（`X-Conversation-ID`，与 [stableConversationId] 同值）
     * 与响应回传的服务端消息 id 一并返回，交给 [CodeBuddyTaskComplete] 组装事件。
     * 对话没发成（或响应不可解析）时返回 null，配方退回合成的 id 兜底。
     */
    private fun growthChat(account: ProviderAccount, prompt: String): GrowthSession? {
        val body = JsonObject().apply {
            addProperty("model", CodeBuddyTaskComplete.GROWTH_CHAT_MODEL)
            addProperty("stream", false)
            add(
                "messages",
                JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "system")
                        addProperty("content", GROWTH_CHAT_SYSTEM)
                    })
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        addProperty("content", prompt)
                    })
                },
            )
        }.toString()
        val call = openChat(account, body)
        val aggregated = try {
            (call as? AggregatedChatCall)?.aggregated
        } finally {
            call.close()
        }
        if (call.status !in 200..299 || aggregated == null) return null
        val conversationId = stableConversationId(body).ifEmpty { FALLBACK_CONVERSATION_ID }
        val serverId = runCatching {
            JsonParser.parseString(aggregated).asJsonObject.get("id")?.asString
        }.getOrNull().orEmpty()
        val messageId = serverId
            .takeIf { it.isNotEmpty() && it != OpenAiSseAggregator.FALLBACK_ID }
            ?: CodeBuddyTaskComplete.newMessageId(nowMillis())
        return GrowthSession(conversationId, messageId)
    }

    /** 夜猫子活动只在 CST 23:00-08:00 计数（UTC+8 小时）。 */
    private fun isNightWindow(): Boolean {
        val hour = ((nowMillis() / 3_600_000L + 8) % 24).toInt()
        return hour >= 23 || hour < 8
    }

    /** 盲盒：有配额才开。 */
    private fun openBlindBox(
        credential: Credential,
        base: String,
        headers: Map<String, String>,
        parts: MutableList<String>,
    ) {
        runCatching {
            val (status, body) = getJson("$base/buddy/quota", headers)
            if (status !in 200..299) return@runCatching
            val quota = jsonOf(body) ?: return@runCatching
            val remain = quota.firstLong("remaining", "quota", "count", "balance", "left")
            if (remain <= 0) return@runCatching
            val (code, text) = postJson("$base/buddy/open", credential, "{}", headers)
            if (code !in 200..299) return@runCatching
            val credit = jsonOf(text)?.firstLong("credit", "reward_credit") ?: 0L
            parts.add(if (credit > 0) "开盲盒 +$credit" else "已开盲盒")
        }
    }

    /**
     * 解析成长任务报文（单独提出供单测）：任务挂在 `data.tasks` 下，与其它 CodeBuddy 接口一致。
     *
     * 上游不保证返回 `in_period`（成长任务接口就没有这个字段），缺失时记为 null（未知），
     * 不能默认成“不在期”——那会在界面上伪造一条「活动未开启」。
     */
    internal fun parseGrowthTasks(body: String): ProviderTaskListView {
        val obj = jsonOf(body) ?: return ProviderTaskListView(emptyList(), error = "响应不是合法 JSON")
        val payload = dataOrRoot(obj)
        val inPeriod = payload.get("in_period")?.let { if (it.isJsonPrimitive) it.asBoolean else null }
        val array = payload.arrayOrNull("tasks") ?: JsonArray()
        val tasks = array.mapNotNull { element ->
            val task = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
            val code = task.firstString("task_code")
            if (code.isEmpty()) return@mapNotNull null
            // 进度既可能在顶层 current/target，也可能藏在 progress 对象里，后者优先
            var current = task.firstLong("current")
            var target = task.firstLong("target")
            task.objOrNull("progress")?.let { progress ->
                val pc = progress.firstLong("current")
                val pt = progress.firstLong("target")
                if (pt > 0 || pc > 0) {
                    current = pc
                    target = pt
                }
            }
            val acceptStatus = task.firstString("accept_status")
            ProviderTask(
                code = code,
                title = task.firstString("title").ifEmpty { code },
                description = task.firstString("description"),
                current = current,
                target = target,
                status = acceptStatus,
                locked = task.get("locked")?.asBoolean ?: false,
                // 上游同时下发 accept_status 与 claimed 布尔；两个都要认（领奖前靠它避免重复领）
                claimed = acceptStatus == "claimed" || task.get("claimed")?.asBoolean == true,
                rewardCredit = task.firstLong("reward_credit"),
            )
        }
        return ProviderTaskListView(tasks, inPeriod = inPeriod)
    }

    /**
     * 成长任务明细：读 `/v2/activity/growth/tasks`，把 `data.tasks[]` 映射成 [ProviderTask]。
     *
     * 只读，不触发任何领取动作，供任务中心展示「哪些做了、哪些没做」。
     * 国际版（workbuddy.ai）没有成长中心，直接返回空列表。
     */
    /**
     * 签到/成长中心只对国内个人账号存在：国际版没有这套体系，企业账号走企业额度口径。
     * 批量选目标时就会把这两种排掉，不会跑完再报错。
     */
    override fun supportsAction(account: ProviderAccount, action: String): Boolean {
        if (action != ACTION_CHECKIN && action != ACTION_TASKS && action != ACTION_COMPLETE_TASKS) return true
        val credential = parse(account) ?: return true
        if (regionOf(credential) == REGION_GLOBAL) return false
        return credential.enterpriseId.isEmpty()
    }

    override fun taskList(account: ProviderAccount): ProviderTaskListView? {
        val credential = parse(account) ?: return ProviderTaskListView(emptyList(), error = "凭证无法解析")
        if (regionOf(credential) == REGION_GLOBAL) return ProviderTaskListView(emptyList())
        // 企业账号没有个人成长体系，不发请求（上游会回 403/10001）
        if (credential.enterpriseId.isNotEmpty()) return ProviderTaskListView(emptyList())
        return try {
            val (status, body) = getJson("${chatBase(credential)}$PATH_GROWTH/tasks", billingHeaders(credential))
            if (status !in 200..299) {
                return ProviderTaskListView(
                    emptyList(),
                    error = failure("成长中心", endpoint(credential), "${chatBase(credential)}$PATH_GROWTH/tasks", status, body),
                )
            }
            parseGrowthTasks(body)
        } catch (e: Exception) {
            ProviderTaskListView(emptyList(), error = NetworkErrorText.describe(e, NetworkErrorText.hostOf(chatBase(null))))
        }
    }

    /** WorkBuddy 的额度包明细（周期额度 / 容量包）。 */
    override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
        val credential = parse(account) ?: return emptyList()
        return try {
            val (status, text) = postJson(
                "${billingBase(credential)}$PATH_USER_RESOURCE",
                credential,
                userResourceBody(),
                billingHeaders(credential),
            )
            if (status !in 200..299) return emptyList()
            val data = envelopeData(text) ?: return emptyList()
            val accounts = data.objOrNull("Response")?.objOrNull("Data")
                ?.arrayOrNull("Accounts") ?: return emptyList()
            accounts.mapNotNull { element ->
                val item = runCatching { element.asJsonObject }.getOrNull() ?: return@mapNotNull null
                val cycleSize = item.get("CycleCapacitySize")?.asLong ?: 0L
                val capacitySize = item.get("CapacitySize")?.asLong ?: 0L
                QuotaPack(
                    name = item.firstString("PackageName").ifEmpty { "额度包" },
                    group = if (cycleSize > 0) "周期额度" else "容量包",
                    limit = if (cycleSize > 0) cycleSize else capacitySize,
                    used = if (cycleSize > 0) {
                        item.get("CycleCapacityUsed")?.asLong ?: 0L
                    } else {
                        item.get("CapacityUsed")?.asLong ?: 0L
                    },
                    remain = if (cycleSize > 0) {
                        item.get("CycleCapacityRemain")?.asLong ?: 0L
                    } else {
                        item.get("CapacityRemain")?.asLong ?: 0L
                    },
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val credential = parse(account) ?: return ProviderActionResult.failure("凭证无法解析")
        return try {
            // 签到端点要用 Electron UA（见 checkinAgent），普通 UA 会被边缘层裸 401
            val headers = billingHeaders(credential).toMutableMap()
            headers["User-Agent"] = checkinAgent(endpoint(credential))
            val base = billingBase(credential)

            // 1. 活动状态先行（官方客户端同款流程）：已签/未激活直接给准确结果，
            //    不去碰领取端点
            val (statusStatus, statusBody) = postJson("$base$PATH_CHECKIN_STATUS", credential, "{}", headers)
            if (statusStatus in 200..299) {
                val data = envelopeData(statusBody)
                if (data?.boolOrNull("today_checked_in") == true ||
                    data?.boolOrNull("todayCheckedIn") == true
                ) {
                    val credit = data.firstNumber("today_credit", "daily_credit") ?: 0.0
                    val creditText = if (credit > 0 && credit == credit.toLong().toDouble()) {
                        "（+${credit.toLong()}）"
                    } else if (credit > 0) {
                        "（+$credit）"
                    } else {
                        ""
                    }
                    return ProviderActionResult.success("今日已签到$creditText")
                }
                if (data?.boolOrNull("active") == false) {
                    return ProviderActionResult.failure("签到活动当前未激活")
                }
            }

            // 2. 领取
            val url = "$base$PATH_CHECKIN"
            val (status, text) = postJson(url, credential, "{}", headers)
            val message = extractMessage(text)
            // 「今天已签到」不是失败：上游用 HTTP 400 + 一句中文表达，
            // 如果按失败处理，用户看到的是一条红字报错，其实今天完全没事。
            if (isAlreadyCheckedIn(message)) {
                return ProviderActionResult.success("今日已签到")
            }
            if (status == 401) {
                // daily-checkin 对第三方客户端一律 401——官方参考实现带全套 Electron
                // UA 也一样，它的结论就是「签到只认官方客户端」。这里用一次额度读
                // 验证登录态：活着 → 如实告知；也 401 → 才是真登录失效。
                return checkinIneligible(credential, headers)
            }
            if (status !in 200..299) {
                hooks.onLog("签到失败（HTTP $status）：$url" + describeBody(text))
                return ProviderActionResult.failure(failure("签到", endpoint(credential), url, status, text))
            }
            val code = runCatching { JsonParser.parseString(text).asJsonObject.get("code")?.asLong }.getOrNull() ?: -1L
            if (code == 0L) return ProviderActionResult.success("签到成功")
            ProviderActionResult.failure(message.ifEmpty { "签到没有成功，请稍后再试" })
        } catch (e: Exception) {
            ProviderActionResult.failure(NetworkErrorText.describe(e, NetworkErrorText.hostOf(billingBase(credential))))
        }
    }

    /** daily-checkin 拒了第三方：先验证登录态活着，再给「只认官方客户端」的结论。 */
    private fun checkinIneligible(credential: Credential, headers: Map<String, String>): ProviderActionResult {
        val alive = runCatching {
            val (status, _) = postJson(
                "${billingBase(credential)}$PATH_USER_RESOURCE",
                credential,
                userResourceBody(),
                headers,
            )
            status in 200..299
        }.getOrDefault(false)
        return if (alive) {
            ProviderActionResult.failure(CHECKIN_APP_ONLY_MESSAGE)
        } else {
            ProviderActionResult.failure("账号登录已失效，请重新登录")
        }
    }

    // ------------------------------------------------------------------ 凭证

    private val refreshLock = Any()

    /**
     * 最近一次成功刷新的凭证，按账号 uid 记录。
     *
     * 用 uid 而不是 refresh_token 作键：上游会轮换 refresh_token，旧值随即作废，
     * 以旧值为键会查不到刚写入的缓存而重复刷新。
     */
    @Volatile
    private var lastRefreshed: Map<String, Credential> = emptyMap()

    /** 各账号最近一次刷新失败的秒级时间戳（按 uid），用于失败冷却。 */
    @Volatile
    private var lastRefreshFailedAt: Map<String, Long> = emptyMap()

    /** 连续刷新失败次数（按账号）：用于决定还要不要护着过期凭证，避免瞬时失败把账号弄成「失效」。 */
    private var refreshFailureStreak: Map<String, Int> = emptyMap()

    override fun refreshAccount(account: ProviderAccount, skewSeconds: Long): ProviderAccount? {
        val credential = parse(account) ?: return null
        val nowSeconds = nowMillis() / 1000
        if (credential.expiresAt > 0 && credential.expiresAt - nowSeconds > skewSeconds) return null
        if (credential.refreshToken.isEmpty()) return null
        val uid = account.uid
        synchronized(refreshLock) {
            // 锁内复查：并发请求跨入同一临期窗口时，复用别的线程刚刷出的凭证，绝不重复刷新。
            // 必须返回新凭证——返回 null 会让调用方拿旧 token 去请求（直接 401）。
            val cached = lastRefreshed[uid]
            if (cached != null && cached.expiresAt - nowSeconds > skewSeconds) {
                return toProviderAccount(cached)
            }
            // 失败冷却：刷新失败后短时间内不再重打，否则 token 被吊销后会按请求频率轰炸端点。
            val failedAt = lastRefreshFailedAt[uid]
            if (failedAt != null && nowSeconds - failedAt < REFRESH_COOLDOWN_SECONDS) return null
            return try {
                val (status, text) = postJson(
                    "${chatBase(credential)}$PATH_TOKEN_REFRESH",
                    credential,
                    null,
                    refreshHeaders(credential),
                )
                if (status !in 200..299) {
                    hooks.onLog("刷新凭证失败（HTTP $status）" + describeBody(text))
                    return refreshFailed(uid, nowSeconds, httpStatusHint(status))
                }
                val data = refreshEnvelopeData(text)
                    ?: return refreshFailed(uid, nowSeconds, "响应不是预期信封" + describeBody(text))
                // 走 credentialOf 而不是逐字段 get("accessToken")：上游两个站点用过 camelCase 与
                // snake_case 两套命名，只认 camelCase 时国际版的刷新会被误判成失败 → 冷却期内
                // 继续用旧 token → 上游 401 → 账号被硬禁用（用户看到的「登录失效」）。
                val parsed = credentialOf(data)
                if (parsed.accessToken.isEmpty()) {
                    return refreshFailed(uid, nowSeconds, "响应里没有 accessToken" + describeBody(text))
                }
                val refreshed = credential.copy(
                    accessToken = parsed.accessToken,
                    refreshToken = parsed.refreshToken.ifEmpty { credential.refreshToken },
                    domain = parsed.domain.ifEmpty { credential.domain },
                    expiresAt = resolveRefreshedExpiry(parsed.expiresAt, parsed.accessToken, nowSeconds),
                )
                lastRefreshed = lastRefreshed + (uid to refreshed)
                if (lastRefreshFailedAt.containsKey(uid)) lastRefreshFailedAt = lastRefreshFailedAt - uid
                if (refreshFailureStreak.containsKey(uid)) refreshFailureStreak = refreshFailureStreak - uid
                hooks.onVerbose("刷新凭证", text)
                toProviderAccount(refreshed)
            } catch (e: Exception) {
                refreshFailed(uid, nowSeconds, "异常：${e.message ?: e::class.simpleName}")
            }
        }
    }

    /** 记录一次刷新失败并返回 null（调用方据此沿用旧凭证/除障）。 */
    private fun refreshFailed(uid: String, nowSeconds: Long, detail: String): ProviderAccount? {
        // 刷新失败从前是静默的（返回 null 而不抛异常），用户只看到「登录失效」却查不到原因；
        // 这里把状态码与响应片段写进日志，排查时能直接看出是哪一侧的问题。
        hooks.onLog("WorkBuddy 刷新凭证失败（$uid）：$detail")
        lastRefreshFailedAt = lastRefreshFailedAt + (uid to nowSeconds)
        refreshFailureStreak = refreshFailureStreak + (uid to ((refreshFailureStreak[uid] ?: 0) + 1))
        return null
    }

    /**
     * 是否应该拦住「带过期凭证去打上游」。
     *
     * 条件：凭证确实已过期 + 刷新刚失败过 + 连续失败次数还没超过上限。
     * 上限存在的意义：真正被吊销的会话（refresh_token 失效）也得能走到 401 → 禁用 → 提醒重新登录，
     * 不能被这个护盾永久堵住。
     */
    internal fun shouldShieldExpiredCredential(expiresAt: Long, streak: Int, nowSeconds: Long): Boolean {
        if (expiresAt <= 0) return false
        if (expiresAt > nowSeconds) return false
        return streak in 1..MAX_SHIELD_STREAK
    }

    /**
     * 刷新响应的 `data`：对 `code` 比对其它端点宽容。
     *
     * 其它端点的信封只有 `code == 0` 才算成功；刷新这条不行——有站点回 200 却不带 `code`
     * （或把 token 平铺在顶层）。一律当失败会让刷新永远失败、账号被反复判成失效。
     * 带了 `code` 且非 0 仍按失败处理（那确实是业务错误）。
     */
    internal fun refreshEnvelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val code = obj.get("code")
        if (code != null && code.takeIf { it.isJsonPrimitive }?.asLong != 0L) return null
        obj.objOrNull("data")?.let { return it }
        // 没有 data 包装时，只有看起来像凭证的顶层才认，避免把 {"code":0} 这种空响应当成 token
        val looksLikeCredential = obj.get("accessToken") != null || obj.get("access_token") != null
        return obj.takeIf { looksLikeCredential }
    }

    /**
     * 刷新后的绝对过期时间：响应里的绝对/相对时间 → 新 access_token 的 JWT `exp` → 保守兜底 TTL。
     *
     * 绝不能沿用旧值：能走到刷新这一步就说明旧凭证已经临期，沿用会让之后**每个请求**都再刷一次，
     * 刷新频率等于请求频率——正是上游风控吊销 token、账号「登录失效」的触发条件。
     */
    internal fun resolveRefreshedExpiry(responseExpiresAt: Long, accessToken: String, nowSeconds: Long): Long = when {
        responseExpiresAt > nowSeconds -> responseExpiresAt
        else -> jwtClaimLong(accessToken, "exp") ?: (nowSeconds + REFRESH_FALLBACK_TTL_SECONDS)
    }

    /**
     * 粘贴凭证 JSON 导入。
     *
     * 上游没有回调链接端点，浏览器授权错过后只能手工把凭证 JSON 贴进来。
     * 解析走与设备授权相同的 [credentialOf] → [toProviderAccount] 链路，
     * 因此导入的账号与轮询登录得到的账号结构完全一致，账号池无需区分来源。
     *
     * [credentialOf] 已经兼容 camelCase / snake_case 两套字段名并在 uid 缺失时从 JWT 兜底，
     * 这里只负责报错——非法输入必须给出可读原因（`importAccountJson` 会把 message 当错误回传）。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) throw IllegalStateException("凭证 JSON 不能为空")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("不是合法的 JSON，请粘贴完整凭证")
        val credential = credentialOf(obj)
        if (credential.accessToken.isEmpty()) {
            throw IllegalStateException("凭证缺少 accessToken（access_token）字段")
        }
        return toProviderAccount(credential)
    }

    // ------------------------------------------------------------------ 设备授权登录

    /**
     * 授权端点专用请求头。
     *
     * 这两个接口必须在头上**明确声明自己不携带鉴权信息**（`X-No-Authorization` 等），
     * 否则网关会当成一个缺少凭据的普通请求而拒掉——表现就是「浏览器里登录完了，回到 App 报错」。
     * 依据两份独立实现：`cainiao1992/dsh-codebuddy-auth` 的 `NO_AUTH_HEADERS` 与
     * `CLIProxyAPIPlus` 的 `applyPollHeaders` / `FetchAuthState`。
     */
    internal fun authHeaders(base: String, withBody: Boolean): Map<String, String> = buildMap {
        put("Accept", "application/json")
        if (withBody) put("Content-Type", "application/json")
        put("X-Requested-With", "XMLHttpRequest")
        put("X-Domain", base)
        put("X-No-Authorization", "true")
        put("X-No-User-Id", "true")
        put("X-No-Enterprise-Id", "true")
        put("X-No-Department-Info", "true")
        put("X-Product", "SaaS")
        put("User-Agent", "WorkBuddy/" + endpointForBase(base).appVersion)
        put("X-Request-ID", java.util.UUID.randomUUID().toString())
    }

    /** 按 base 找回端点（授权头里的 User-Agent 要带该区域的客户端版本）。 */
    private fun endpointForBase(base: String): Endpoint =
        if (base == GLOBAL_ENDPOINT.chatBase) GLOBAL_ENDPOINT else CN_ENDPOINT

    override fun startDeviceAuth(region: String): DeviceAuthTicket {
        val ep = endpointOf(region)
        val base = ep.chatBase
        val (status, text) = try {
            postJson("$base$PATH_AUTH_STATE?platform=${ep.platform}", null, "{}", authHeaders(base, withBody = true))
        } catch (e: Exception) {
            throw IllegalStateException("请求授权链接失败：${e.message}")
        }
        if (status !in 200..299) throw IllegalStateException("请求授权链接失败（HTTP $status）：${text.take(160)}")
        val data = envelopeData(text) ?: throw IllegalStateException("授权响应异常：${text.take(200)}")
        val state = data.get("state")?.asString.orEmpty()
        val authUrl = data.get("authUrl")?.asString.orEmpty()
        if (state.isEmpty() || authUrl.isEmpty()) throw IllegalStateException("授权响应缺少 state 或 authUrl")
        // 官方桌面端打开授权页会带 version 与 loginSessionId：国内页面在 version < 5.8.0 时
        // 隐藏企业微信登录入口，所以必须按当前 app 版本带
        return DeviceAuthTicket(loginUrl = signinUrlWith(authUrl, ep.appVersion), state = state)
    }

    /** 给授权页链接补上官方客户端必带的 `version` 与 `loginSessionId` 查询参数。 */
    internal fun signinUrlWith(authUrl: String, appVersion: String): String {
        val sep = if (authUrl.contains("?")) "&" else "?"
        val session = java.util.UUID.randomUUID().toString().replace("-", "").take(32)
        return "$authUrl${sep}version=${URLEncoder.encode(appVersion, "UTF-8")}&loginSessionId=$session"
    }

    override fun pollDeviceAuth(state: String, region: String): DeviceAuthPoll {
        val base = endpointOf(region).chatBase
        val encoded = URLEncoder.encode(state, "UTF-8")
        val (status, text) = try {
            getJson("$base$PATH_AUTH_TOKEN?state=$encoded", authHeaders(base, withBody = false))
        } catch (e: Exception) {
            return DeviceAuthPoll.Failed(NetworkErrorText.describe(e, NetworkErrorText.hostOf(chatBase(null))))
        }
        if (status !in 200..299) return DeviceAuthPoll.Failed("轮询失败（HTTP $status）：${text.take(160)}")
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return DeviceAuthPoll.Failed("轮询响应不是合法 JSON")
        val code = obj.get("code")?.asLong ?: CODE_LOGIN_PENDING
        val data = obj.objOrNull("data")
        // 只有拿到 accessToken 才算成功；其余业务码一律继续轮询（与参照实现一致：
        // 非 0 只是“还没好”，当错误会让用户在浏览器里刚登录完就看到报错）
        if (code == 0L && !data?.get("accessToken")?.asString.isNullOrEmpty()) {
            val credential = credentialOf(data!!)
            val who = fetchLoginAccount(endpointOf(region), state, credential.accessToken)
            return DeviceAuthPoll.Success(toProviderAccount(mergeLoginWho(credential, who)))
        }
        // 非 0 业务码（含未预期的）继续轮询，不中断登录：
        // 参照实现也把所有非成功码当「还没好」，当错误会让用户刚在浏览器里登录完就看到报错
        return DeviceAuthPoll.Pending
    }

    /**
     * 登录成功后取账号资料：`GET /v2/plugin/login/account?state=…`。
     *
     * 官方桌面端登录后靠它拿 uid / 企业 id / 昵称——token 响应里没这些字段。
     * `12151` 是「还没好」（刚拿到 token 时上游还在建会话），等一会再试；
     * 其它失败只当没有额外资料（uid 还能从 JWT 解，不阻塞登录）。
     */
    private fun fetchLoginAccount(ep: Endpoint, state: String, accessToken: String): JsonObject? {
        val encoded = URLEncoder.encode(state, "UTF-8")
        var attempt = 0
        while (attempt < LOGIN_PROFILE_TRIES) {
            attempt++
            val (status, text) = try {
                getJson(
                    "${ep.chatBase}$PATH_LOGIN_ACOUNT?state=$encoded",
                    buildMap {
                        put("Authorization", "Bearer $accessToken")
                        put("X-Domain", ep.origin)
                        put("X-No-User-Id", "true")
                        put("X-No-Enterprise-Id", "true")
                        put("Accept", "application/json")
                        put("User-Agent", "WorkBuddy/${ep.appVersion}")
                    },
                )
            } catch (e: Exception) {
                return null
            }
            val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
            val code = obj.get("code")?.asLong ?: 0L
            if (status in 200..299 && code == 0L) {
                obj.objOrNull("data")?.let { return it }
                return obj
            }
            if (code == CODE_LOGIN_PROFILE_PENDING) {
                pause(LOGIN_PROFILE_GAP_MS)
                continue
            }
            return null
        }
        return null
    }

    /** 把 login/account 的资料并进凭证（只填凭证里缺的字段，不覆盖已有）。 */
    private fun mergeLoginWho(credential: Credential, who: JsonObject?): Credential {
        if (who == null) return credential
        val uid = who.firstString("uid", "userId", "user_id").ifEmpty { credential.uid }
        val enterpriseId = who.firstString("enterpriseId", "enterprise_id", "entId", "tenantId", "tenant_id")
            .ifEmpty { credential.enterpriseId }
        val nick = who.firstString("nickname", "nickName", "displayName", "enterpriseUserName", "name", "phoneNumber")
            .ifEmpty { credential.nickname }
        return credential.copy(uid = uid, enterpriseId = enterpriseId, nickname = nick)
    }

    // ------------------------------------------------------------------ 上游

    private fun fetchModels(credential: Credential): List<ProviderModel> {
        val ep = endpoint(credential)
        val host = ep.chatBase
        val path = ep.modelsPath
        val (status, text) = try {
            // 目录响应带内嵌图标，可能上百 KB：允许 gzip（平台自己带上并透明解压）
            getJson("$host$path", modelsHeaders(credential), MODELS_READ_TIMEOUT_MS, allowCompression = true)
        } catch (e: Exception) {
            throw IllegalStateException("模型接口请求失败（${ep.label} $host$path）：${e.message}", e)
        }
        if (status !in 200..299) {
            throw IllegalStateException(failure("模型接口", ep, "$host$path", status, text))
        }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("模型响应不是合法 JSON：${text.trim().take(160)}")
        if (obj.get("code")?.asLong != 0L) {
            throw IllegalStateException("模型接口 code=${obj.get("code")}" + describeBody(text))
        }
        return parseModelsCatalog(obj.objOrNull("data") ?: return emptyList())
    }

    /**
     * 从目录响应解析模型清单。
     *
     * 国内（网页控制台）与国际（客户端 product config）两份响应的结构相同：
     * `data.models[]` 是模型定义，`data.agents[name=cli].models` 是 CLI 可用的白名单，
     * 所以解析逻辑共用。
     */
    internal fun parseModelsCatalog(data: JsonObject): List<ProviderModel> {
        val cliIds = LinkedHashSet<String>()
        data.arrayOrNull("agents")?.forEach { element ->
            val agent = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
            if (agent.get("name")?.asString == "cli") {
                agent.arrayOrNull("models")?.forEach { cliIds.add(it.asString) }
            }
        }
        val result = ArrayList<ProviderModel>()
        val seen = HashSet<String>()
        data.arrayOrNull("models")?.forEach { element ->
            val item = runCatching { element.asJsonObject }.getOrNull() ?: return@forEach
            val modelId = item.get("id")?.asString.orEmpty()
            if (modelId.isEmpty() || seen.contains(modelId)) return@forEach
            if (cliIds.isNotEmpty() && !cliIds.contains(modelId)) return@forEach
            if (item.get("disabled")?.asBoolean == true) return@forEach
            seen.add(modelId)
            result.add(
                ProviderModel(
                    id = modelId,
                    name = item.get("name")?.asString.orEmpty().ifEmpty { modelId },
                    contextWindow = item.get("maxInputTokens")?.asLong ?: 0L,
                    extra = buildMap {
                        // 上游给的是 "x0.79 credits" 这种串，抽出数值作为倍率展示
                        val rate = parseCreditsStatic(item.get("credits")?.asString)
                        rate?.let { put("rate", "$it×") }
                        // 限时活动在 tags 里以 `badge:<文案>:<颜色>` 下发（如「限时免费」）。
                        // 有 badge 且倍率被压到 0 时，按「限时 0×」展示，与商汤/字节同一套字段。
                        val badge = item.arrayOrNull("tags")
                            ?.mapNotNull { it.takeIf { t -> t.isJsonPrimitive }?.asString }
                            ?.firstOrNull { it.startsWith("badge:") }
                            ?.split(':')?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                        if (badge != null) {
                            val effective = if (rate == "0") "0" else rate
                            effective?.let { put("rateDiscount", "$it×") }
                            put("rateDiscountTag", badge)
                        }
                        item.get("maxOutputTokens")?.asLong?.takeIf { it > 0 }?.let {
                            put("maxOutput", it.toString())
                        }
                        if (item.get("supportsReasoning")?.asBoolean == true) put("reasoning", "true")
                        if (item.get("supportsImages")?.asBoolean == true) put("vision", "true")
                        if (item.get("supportsToolCall")?.asBoolean == true) put("tools", "true")
                        item.get("vendor")?.asString?.takeIf { it.isNotBlank() }?.let { put("vendor", it) }
                    },
                ),
            )
        }
        return result
    }

    // ------------------------------------------------------------------ HTTP

    private fun open(
        url: String,
        credential: Credential?,
        body: String?,
        headers: Map<String, String>,
        method: String = if (body == null) "GET" else "POST",
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowCompression: Boolean = false,
    ): HttpURLConnection {
        val merged = buildMap {
            putAll(headers)
            if (body != null) put("Content-Type", "application/json")
        }
        return HttpSupport.open(url, method, merged, body, CONNECT_TIMEOUT_MS, readTimeoutMs, allowCompression)
    }

    private fun postJson(
        url: String,
        credential: Credential?,
        body: String?,
        headers: Map<String, String>,
    ): Pair<Int, String> {
        val conn = open(url, credential, body, headers)
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun getJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        allowCompression: Boolean = false,
    ): Pair<Int, String> {
        val conn = open(url, null, null, headers, method = "GET", readTimeoutMs = readTimeoutMs, allowCompression = allowCompression)
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 官方客户端对每个请求都带的身份头（对齐 magpie 社区 workbuddy 插件 0.2.103）。
     *
     * - `User-Agent` 必须以 `WorkBuddy/<版本>` 开头，否则上游直接回 10085 拒绝；
     * - `X-IDE-Type` / `X-IDE-Name` 都是 WorkBuddy，`X-IDE-Version` 是当前 app 版本；
     * - `X-Agent-Intent: craft` + `X-Agent-Purpose: conversation` 是「使用端」归因头，
     *   少了它们请求会被记成「无客户端」；
     * - 企业账号必须同时带 X-Enterprise-Id 与 X-Tenant-Id，只带一个上游会按个人账号回答。
     */
    private fun signHeaders(credential: Credential): Map<String, String> = buildMap {
        val ep = endpoint(credential)
        put("Authorization", "Bearer ${credential.accessToken}")
        if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
        put("X-Domain", domainOf(credential))
        put("X-Product", "SaaS")
        put("X-IDE-Type", "WorkBuddy")
        put("User-Agent", userAgentOf(ep))
        put("X-Requested-With", "XMLHttpRequest")
        put("X-Agent-Intent", "craft")
        put("X-Agent-Purpose", "conversation")
        put("X-IDE-Name", "WorkBuddy")
        put("X-IDE-Version", ep.appVersion)
        if (credential.enterpriseId.isNotEmpty()) {
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
    }

    /** 官方 CLI 的 User-Agent：`WorkBuddy/<app> <appName>/<app> CLI/<cli>`。 */
    private fun userAgentOf(ep: Endpoint): String =
        "WorkBuddy/${ep.appVersion} ${ep.appName}/${ep.appVersion} CLI/$CLI_VERSION"

    /** X-Domain 的取值：凭证里记的域名，没有就用该区域官方主机（与官方客户端一致）。 */
    private fun domainOf(credential: Credential): String =
        credential.domain.ifEmpty { if (regionOf(credential) == REGION_GLOBAL) "www.workbuddy.ai" else "copilot.tencent.com" }

    /**
     * 对话请求头：signHeaders + 官方 CLI 在模型请求上额外带的头。
     *
     * `X-Private-Data: true` 表示用户数据不用于模型优化；
     * `X-Agent-Type: main` / `X-Agent-Runtime: local-agent` 是 5.9 起 CLI 带的；
     * `X-Stainless-*` 是 CLI 打包的 OpenAI SDK（7.39.0 / Node v22.21.1）自带的一整套；
     * 会话 ID 头族（`X-Conversation-ID` 等）在 [conversationHeaders]。
     */
    private fun chatHeaders(credential: Credential, body: String? = null): Map<String, String> = buildMap {
        putAll(signHeaders(credential))
        put("Accept", "application/json")
        put("X-Private-Data", "true")
        put("X-Agent-Type", "main")
        put("X-Agent-Runtime", "local-agent")
        put("X-Stainless-Retry-Count", "0")
        put("X-Stainless-Timeout", "1200")
        put("X-Stainless-Lang", "js")
        put("X-Stainless-Package-Version", STAINLESS_SDK_VERSION)
        put("X-Stainless-OS", "Android")
        put("X-Stainless-Arch", "arm64")
        put("X-Stainless-Runtime", "node")
        put("X-Stainless-Runtime-Version", STAINLESS_NODE_VERSION)
        if (body != null) putAll(conversationHeaders(body))
    }

    /**
     * 会话 ID 头族。
     *
     * 两个必须区分开的语义：
     * - `X-Conversation-ID` **在同一个会话内必须稳定**：上游按它给提示词缓存分桶，
     *   每请求一个新 id 会让每次请求落到不同桶——长上下文下实测 0% 前缀命中、
     *   积分多花约 3 倍。所以它由消息前缀确定性派生（同会话同值）。
     * - `X-Conversation-Request-ID` / `X-Conversation-Message-ID` / `X-Request-ID`
     *   每个请求都换新（官方 CLI 也是如此，参照实现用抓包验证过）。
     */
    private fun conversationHeaders(body: String): Map<String, String> {
        val traceId = uuid4()
        // 派生不出会话指纹时**不能**改成随机：那会让每次请求落到不同缓存桶。
        // 退回一个固定 UUID（与官方 CLI 的「会话内稳定」语义一致）。
        val conversationId = stableConversationId(body).ifEmpty { FALLBACK_CONVERSATION_ID }
        return mapOf(
            "X-Conversation-ID" to conversationId,
            "X-Conversation-Request-ID" to uuid4(),
            "X-Conversation-Message-ID" to uuid4(),
            "X-Request-ID" to traceId,
            "X-Trace-ID" to traceId,
            "x-codebuddy-request" to "1",
        )
    }

    /**
     * 模型目录请求头：官方 CLI 读 `/v3/config` 时只带 signHeaders + Accept
     * （不装对话那套 X-Agent-*，也不带 X-Private-Data）。
     */
    private fun modelsHeaders(credential: Credential): Map<String, String> = buildMap {
        putAll(signHeaders(credential))
        put("Accept", "application/json")
    }

    /**
     * 额度 / 成长 / 签到接口请求头（对齐 magpie meterAsked）。
     *
     * `X-IDE-Type` 同为 WorkBuddy；`User-Agent` 是 `WorkBuddy/<app>`。
     */
    private fun billingHeaders(credential: Credential): Map<String, String> = buildMap {
        val ep = endpoint(credential)
        put("Authorization", "Bearer ${credential.accessToken}")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("X-Requested-With", "XMLHttpRequest")
        put("User-Agent", "WorkBuddy/${ep.appVersion}")
        put("X-Product", "SaaS")
        put("X-IDE-Type", "WorkBuddy")
        if (credential.uid.isNotEmpty()) put("X-User-Id", credential.uid)
        if (credential.enterpriseId.isNotEmpty()) {
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
        put("X-Domain", domainOf(credential))
    }

    /** refresh 是唯一允许携带 X-Refresh-Token 的端点。 */
    private fun refreshHeaders(credential: Credential): Map<String, String> = buildMap {
        val ep = endpoint(credential)
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("User-Agent", "WorkBuddy/${ep.appVersion}")
        put("X-Refresh-Token", credential.refreshToken)
        if (credential.enterpriseId.isNotEmpty()) {
            put("X-Enterprise-Id", credential.enterpriseId)
            put("X-Tenant-Id", credential.enterpriseId)
        }
        put("X-Domain", domainOf(credential))
        put("X-Auth-Refresh-Source", "plugin")
    }

    /**
     * 上游失败的统一描述：`<前缀>（<区域> <URL>）HTTP <状态码>：<上游原文>`。
     *
     * 只报状态码无法定位（同一个 500 可能来自完全不同的原因），所以原文一律带出来。
     */
    /**
     * 拼一条**给用户看**的失败说明。
     *
     * 以前会把 `（国内 https://www.codebuddy.cn/v2/billing/meter/daily-checkin）HTTP 400`
     * 整串显示在弹窗里：那条 URL 对用户完全没意义，还把真正的关键信息（「今天已签到」）
     * 挤到第二屏。
     *
     * 现在只保留三样东西：**动作** + **中文原因** + **可执行的下一步**。
     * 完整 URL 与状态码降级到 `hooks.onLog`（排查用），界面不再展示。
     */
    private fun failure(prefix: String, endpoint: Endpoint, url: String, status: Int, body: String): String {
        // 裸 401（HTML 页）不是登录失效：文案要直接说清，别让用户去重新登录
        if (isBareUnauthorized(status, body)) {
            return "$prefix：$BARE_401_MESSAGE"
        }
        val detail = describeBody(body).removePrefix("：")
        val region = endpoint.label
        // 已经有可读原因：直接给「签到：今天已签到，请明天再来」
        if (detail.isNotEmpty()) return "$prefix：$detail"
        // 没有可读原因：按状态码给一句能指导行动的话
        return "$prefix：" + httpStatusHint(status, region)
    }

    /** 状态码 → 一句能指导用户行动的中文（不再把 `HTTP 5xx` 原样甩给用户）。 */
    private fun httpStatusHint(status: Int, region: String = ""): String {
        val where = if (region.isEmpty()) "" else "（$region）"
        return when (status) {
            401, 403 -> "账号凭证已失效，请重新登录"
            404 -> "该接口不存在$where，可能上游已调整"
            429 -> "请求太频繁，请稍后再试"
            in 500..599 -> "上游服务异常，请稍后再试"
            else -> "上游返回了异常状态$where"
        }
    }

    private fun userResourceBody(): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val now = Date(nowMillis())
        val far = Date(nowMillis() + 101L * 365 * 24 * 3600 * 1000)
        return JsonObject().apply {
            addProperty("PageNumber", 1)
            addProperty("PageSize", 100)
            addProperty("ProductCode", PRODUCT_CODE)
            add("Status", JsonArray().apply { add(0); add(3) })
            addProperty("PackageEndTimeRangeBegin", format.format(now))
            addProperty("PackageEndTimeRangeEnd", format.format(far))
        }.toString()
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 区域判定：
     * 1. access_token 的 JWT `iss` 是权威依据——上游两个 realm（国内 codebuddy.cn / 国际
     *    workbuddy.ai）就靠它区分，而拿国际版 token 打国内站点会被直接回 500；
     * 2. 否则看凭证里的 `domain`：`workbuddy.ai` / `codebuddy.ai`（国际历史域名）为国际，
     *    其余非空值为国内；
     * 3. 都没有时回退到供应商设置里的区域。
     */
    private fun regionOf(credential: Credential?): String {
        val issuer = jwtClaim(credential?.accessToken.orEmpty(), "iss", "issuer").lowercase()
        if (issuer.contains("workbuddy.ai") || issuer.contains("codebuddy.ai")) return REGION_GLOBAL

        val domain = credential?.domain.orEmpty().trim().lowercase()
        if (
            domain == REGION_GLOBAL ||
            domain == "workbuddy.ai" ||
            domain.endsWith(".workbuddy.ai") ||
            domain == "codebuddy.ai" ||
            domain.endsWith(".codebuddy.ai")
        ) {
            return REGION_GLOBAL
        }
        if (domain.isNotEmpty()) return REGION_CN
        return region()
    }

    /** 网关按账号区域选号用的公开入口（见 [RegionAwareSupport]）。 */
    override fun regionOf(account: ProviderAccount): String? = regionOf(parse(account))

    override fun regions(): List<String> = listOf(REGION_CN, REGION_GLOBAL)

    /** 该凭证的区域端点；所有按区域分叉的 host / 路径 / 头都从这里取。 */
    private fun endpoint(credential: Credential?): Endpoint = endpointFor(regionOf(credential))

    private fun chatBase(credential: Credential?): String = endpoint(credential).chatBase

    private fun billingBase(credential: Credential?): String = endpoint(credential).billingBase

    private fun originFor(credential: Credential?): String = endpoint(credential).origin

    private fun parse(account: ProviderAccount): Credential? {
        val obj = runCatching { JsonParser.parseString(account.secret).asJsonObject }.getOrNull() ?: return null
        return credentialOf(obj).takeIf { it.accessToken.isNotEmpty() }
    }

    private fun credentialOf(obj: JsonObject): Credential {
        // 上游不同版本/站点用过 camelCase 与 snake_case 两套字段名，都要兼容：
        // 少一个 uid 就会让 billing 接口缺 X-User-Id 头而报 400。
        val accessToken = obj.firstString("accessToken", "access_token")
        return Credential(
            accessToken = accessToken,
            refreshToken = obj.firstString("refreshToken", "refresh_token"),
            // 设备授权/刷新返回的是**相对的** expiresIn（秒），没有绝对时间戳。不换算成绝对时间的话
            // expiresAt 恒为 0，[refreshAccount] 的「距过期还早就不刷」判断失效，
            // 每个请求都会先做一次 token 刷新往返（首字延迟平白多一跳）。
            expiresAt = obj.firstLong("expiresAt", "expires_at").takeIf { it > 0 }
                ?: obj.firstLong("expiresIn", "expires_in").takeIf { it > 0 }
                    ?.let { nowMillis() / 1000 + it }
                ?: 0L,
            domain = obj.firstString("domain"),
            // 响应里没给时从 access_token（JWT）里解，旧的存量账号也能自动修好
            uid = obj.firstString("uid", "userId", "user_id")
                .ifEmpty { jwtClaim(accessToken, "user_id", "userId", "uid", "sub") },
            enterpriseId = obj.firstString("enterpriseId", "enterprise_id", "entId", "tenantId", "tenant_id")
                .ifEmpty { jwtClaim(accessToken, "tenant_id", "tenantId", "enterprise_id", "enterpriseId") },
            // 用户名：优先上游显式返回，其次从 JWT 里解（Google/GitHub 等第三方登录的
            // 邮箱或用户名往往就在这里），最后才回退到 uid。
            // 之前只看 nickname/nickName/name，而设备授权返回里根本没这几个字段，
            // 于是账号卡片上只看得到一串 UUID。
            nickname = obj.firstString("nickname", "nickName", "name", "email", "preferred_username")
                .ifEmpty { jwtClaim(accessToken, "email") }
                .ifEmpty { jwtClaim(accessToken, "preferred_username") }
                .ifEmpty { jwtClaim(accessToken, "name") },
        )
    }

    private fun toProviderAccount(credential: Credential): ProviderAccount {
        val secret = JsonObject().apply {
            addProperty("accessToken", credential.accessToken)
            addProperty("refreshToken", credential.refreshToken)
            addProperty("expiresAt", credential.expiresAt)
            addProperty("domain", credential.domain)
            addProperty("uid", credential.uid)
            addProperty("enterpriseId", credential.enterpriseId)
            addProperty("nickname", credential.nickname)
        }.toString()
        val uid = credential.uid.ifEmpty {
            "codebuddy-" + credential.accessToken.hashCode().toUInt().toString(16)
        }
        // 昵称拿不到时不要留空：账号列表会显示一片空白，没法区分是谁。
        // 退化成 uid 前几位，至少能区分账号，也方便对着上游控制台自查。
        val nickname = credential.nickname.ifEmpty {
            if (uid.length > 12) uid.take(8) + "…" else uid
        }
        return ProviderAccount(id, uid, nickname, secret)
    }

    private fun envelopeData(body: String): JsonObject? {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        if (obj.get("code")?.asLong != 0L) return null
        return obj.objOrNull("data")
    }

    private fun extractMessage(body: String): String = extractCodeBuddyMessage(body)

    /**
     * 上游是否在表达「今天已经签到过了」。
     *
     * 换账号签到要撞的正是这一句，而各家措辞差别很大：
     * 「今天已签到，请明天再来」/「今日已领取」/「already checked in」……
     * 只匹配 `已签到` 会漏掉「已经签到」「今日已完成」这类说法，于是被当成失败。
     */
    private fun isAlreadyCheckedIn(message: String): Boolean = isAlreadyCheckedInText(message)

    /** 响应体里是否含配额/限频标记词（标记词均为小写）。 */
    private fun matchesQuota(body: String): Boolean {
        // 标记词已是小写，只需比一次（lower 就是 body 的小写，比两次是冗余）
        val lower = body.lowercase()
        return QUOTA_MARKERS.any { lower.contains(it) }
    }

    private fun matchesSessionDead(body: String): Boolean =
        SESSION_DEAD_MARKERS.any { body.contains(it) }

    private data class Credential(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val domain: String,
        val uid: String,
        val enterpriseId: String,
        val nickname: String,
    )

    companion object {
        const val ID = "codebuddy"

        /** 裸 401 的统一文案：账号没坏，只是边缘层临时拒绝。 */
        const val BARE_401_MESSAGE =
            "上游边缘层临时拒绝了这次请求（裸 401）；账号凭证未被判定失效，稍后再试即可，无需重新登录"

        const val ACTION_CHECKIN = io.synapse.core.provider.ACTION_CHECKIN

        const val REGION_CN = "cn"
        const val REGION_GLOBAL = "global"

        /** 业务码：该模型已超限（换号无用，换模型立刻可用）。 */
        const val CODE_MODEL_LIMITED = 6004L

        /**
         * 「该模型频率超限」的文案标记（统一小写后比对）。
         *
         * 上游不一定带 6004 业务码，但这句话是稳定的：
         * `usage exceeds frequency limit, but don't worry, your usage will reset at ...`
         * 命中即按模型级限制处理——**先换同家其它账号**，而不是在同一个号上退避重试。
         */
        private val MODEL_LIMITED_MARKERS = listOf(
            "usage exceeds frequency limit",
            "frequency limit",
            "rate limit exceeded for this model",
            "该模型已超限",
            "模型使用频率",
            "您的使用量已超出频率限制",
            "使用量已超出频率限制",
        )

        /**
         * 频率限制文案里的「重置时刻」：`(?:您的使用量已超出频率限制，将在 |usage exceeds
         * frequency limit, but don't worry, your usage will reset at )` + `YYYY-MM-DD
         * HH:mm:ss UTC±X`。与 All-in 的 WorkBuddyQuotaCooldown 同一口径：只认这句
         * 固定文案后面的时间，避免把错误体里别的时刻误当重置时间。
         */
        private val MODEL_RESET_AT_REGEX = Regex(
            """(?:您的使用量已超出频率限制[，,]\s*将在\s*|usage\s+exceeds\s+frequency\s+limit[,，]\s*but\s+don['’]t\s+worry[,，]\s*your\s+usage\s+will\s+reset\s+at\s+)(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})\s*(?:UTC|GMT)\s*([+-])\s*(\d{1,2})(?::?(\d{2}))?(?![\w:+-])""",
            RegexOption.IGNORE_CASE,
        )

        /** 重置时刻的合理窗口上限：24 小时 + 5 分钟（与 All-in 对齐）。 */
        private const val MAX_RESET_WINDOW_MS = 24L * 60L * 60L * 1000L + 5L * 60L * 1000L

        /** 刷新失败后的冷却秒数：期间不再重打上游刷新端点。 */
        const val REFRESH_COOLDOWN_SECONDS = 60L

        /** 连续刷新失败几次之后不再拦过期凭证（把真正的死会话还给 401 路径去禁用+提醒重登）。 */
        internal const val MAX_SHIELD_STREAK = 2

        /**
         * 一个区域对应的出站端点。
         *
         * 按区域分叉的一切（host / Origin / 模型目录路径 / 附加头 / 展示名）都收在这里：
         * 同一个账号的每个请求都必须从同一处取端点，否则会出现「一部分请求打到另一个站点」
         * （见项目记忆 provider-region-consistency）。
         */
        internal data class Endpoint(
            val label: String,
            val chatBase: String,
            val billingBase: String,
            val origin: String,
            val modelsPath: String,
            /** 官方客户端 app 版本：X-IDE-Version 与 User-Agent 里的 app 版本。 */
            val appVersion: String = APP_VERSION_CN,
            /** 官方 CLI 的 product.json applicationName（User-Agent 第二段：WorkBuddy / workbuddy-ai）。 */
            val appName: String = "WorkBuddy",
            /** 授权页 platform 参数。 */
            val platform: String = "workbuddy",
        )

        internal val CN_ENDPOINT = Endpoint(
            label = "国内",
            chatBase = "https://copilot.tencent.com",
            billingBase = "https://www.codebuddy.cn",
            origin = "https://www.codebuddy.cn",
            modelsPath = PATH_MODELS_CN,
            appVersion = APP_VERSION_CN,
            appName = "WorkBuddy",
            platform = "workbuddy",
        )

        internal val GLOBAL_ENDPOINT = Endpoint(
            label = "国外",
            chatBase = "https://www.workbuddy.ai",
            billingBase = "https://www.workbuddy.ai",
            origin = "https://www.workbuddy.ai",
            modelsPath = PATH_MODELS_GLOBAL,
            appVersion = APP_VERSION_GLOBAL,
            appName = "workbuddy-ai",
            platform = "workbuddy-ai",
        )

        internal fun endpointOf(region: String): Endpoint =
            if (region == REGION_GLOBAL) GLOBAL_ENDPOINT else CN_ENDPOINT

        /**
         * 客户端版本：对齐 magpie 社区 workbuddy 插件 0.2.103（2026-12-29）。
         *
         * 上游按 User-Agent 判客户端：该头不以 `WorkBuddy/<版本>` 开头直接回 **10085**。
         * 所以版本得跟着官方客户端走，不能停在旧版本上。
         */
        const val APP_VERSION_CN = "5.13.2"
        const val APP_VERSION_GLOBAL = "5.13.4"

        /** 签到 UA 里的 Electron 标识（官方桌面构建 5.13.x 实测值）。 */
        const val CHECKIN_ELECTRON_CHROME = "138.0.7204.251"
        const val CHECKIN_ELECTRON_VERSION = "37.10.3"

        /** 签到活动状态端点（官方客户端先查它再领取）。 */
        const val PATH_CHECKIN_STATUS = "/v2/billing/meter/checkin-activity-status"

        /** daily-checkin 拒第三方后的结论口径。 */
        const val CHECKIN_APP_ONLY_MESSAGE =
            "WorkBuddy 的每日签到只认官方客户端，第三方无法代签；账号登录态正常，无需重新登录"

        internal fun checkinAgent(endpoint: Endpoint): String {
            val electronName = if (endpoint.appName.equals("WorkBuddy", ignoreCase = true)) "WorkBuddy" else "WorkBuddyAI"
            val app = endpoint.appVersion
            val names = if (electronName.equals(endpoint.appName, ignoreCase = true)) {
                "$electronName/$app"
            } else {
                "$electronName/$app ${endpoint.appName}/$app"
            }
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) $names Chrome/$CHECKIN_ELECTRON_CHROME " +
                "Electron/$CHECKIN_ELECTRON_VERSION Safari/537.36"
        }
        const val CLI_VERSION = "2.185.0"

        /** 官方 CLI 打包的 OpenAI SDK 版本 / Node（Electron 37）版本（X-Stainless-* 头）。 */
        const val STAINLESS_SDK_VERSION = "7.39.0"
        const val STAINLESS_NODE_VERSION = "v22.21.1"

        /**
         * 刷新响应既没给过期时间、新 token 也不是 JWT 时的兜底有效期（秒）。
         *
         * 取 30 分钟：足够避开「每请求都刷」的频率放大，又不会短到把上游额度刷爆。
         */
        internal const val REFRESH_FALLBACK_TTL_SECONDS = 1800L

        const val PATH_AUTH_STATE = "/v2/plugin/auth/state"
        const val PATH_AUTH_TOKEN = "/v2/plugin/auth/token"
        /** 登录完成后取账号资料（uid / 企业 id / 昵称）。 */
        const val PATH_LOGIN_ACOUNT = "/v2/plugin/login/account"

        /** login/account 的「还没好」业务码：刚拿 token 时要等一下才能读到账号。 */
        const val CODE_LOGIN_PROFILE_PENDING = 12151L
        private const val LOGIN_PROFILE_TRIES = 4
        private const val LOGIN_PROFILE_GAP_MS = 500L

        /** 接单接口按批接收 task_codes（参照实现一次最多 20 个）。 */
        private const val ACCEPT_CHUNK_SIZE = 20
        const val PATH_TOKEN_REFRESH = "/v2/plugin/auth/token/refresh"
        const val PATH_CHAT = "/v2/chat/completions"
        /**
         * 模型目录：两个区都走客户端 product config（`/v3/config`）。
         *
         * 旧版国内走网页控制台的 `/console/enterprises/personal/models`，
         * 该接口已不再对 Bearer token 生效（返回 404），官方 CLI 与 magpie 社区插件
         * 现在都用 `/v3/config` 的 `data.agents[cli].models` 白名单。
         */
        const val PATH_MODELS_CN = "/v3/config"
        const val PATH_MODELS_GLOBAL = "/v3/config"

        /** 模型目录路径（两个区统一）。 */
        internal fun modelsPath(region: String): String = endpointOf(region).modelsPath
        /** 客户端埋点上报：成长任务的进度就记在这里（裸数组 body，见 [reportEvents]）。 */
        const val PATH_REPORT = "/v2/report"

        /** 写动作之间的停顿：上游对密集写有风控，参照实现用 1.2s。 */
        internal const val WRITE_GAP_MS = 1200L

        /** 任务推进发的真实对话的系统提示词：上游要求首条消息必须是 system。 */
        private const val GROWTH_CHAT_SYSTEM = "你是 WorkBuddy 助手，请简短回答用户的问题。"

        const val PATH_USER_RESOURCE = "/v2/billing/meter/get-user-resource"
        const val PATH_CHECKIN = "/v2/billing/meter/daily-checkin"

        /** 成长中心：任务、Buddy 旅行、盲盒都在这个前缀下。 */
        const val PATH_GROWTH = "/v2/activity/growth"

        /** 抽奖单次最多抽几次（官方客户端有硬上限，这里取一个保守值）。 */
        const val MAX_LOTTERY_DRAWS = 10

        /** 官方默认模型（`name = "Auto"`）。 */
        const val DEFAULT_MODEL_ID = "default-model"

        /** 设备授权等待中的业务码。 */
        const val CODE_LOGIN_PENDING = 11217L

        const val PRODUCT_CODE = "p_tcaca"

        /** 余额不足关键词（上游没有稳定错误码，按文案兜底）。 */
        private val QUOTA_MARKERS = listOf(
            "insufficient credit", "no credit", "credit exhausted", "out of credit",
            "quota exceeded", "quota exhaust", "payment required", "credit not enough",
            "not enough credit", "积分不足", "额度不足", "余额不足", "积分用完", "额度用尽", "没有积分",
        )

        private val SESSION_DEAD_MARKERS = listOf("Offline user session not found", "12153")

        /** 解析 `"x0.79 credits"` 这类串；不合法返回 null。 */
        fun parseCreditsStatic(raw: String?): String? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            val token = text.removePrefix("x").removePrefix("X").trim().split(' ').firstOrNull().orEmpty()
            val value = token.toDoubleOrNull() ?: return null
            if (!value.isFinite() || value < 0) return null
            return if (value == value.toLong().toDouble()) value.toLong().toString()
            else value.toString().trimEnd('0').trimEnd('.')
        }

        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 300_000

        /** 模型目录是普通 JSON 接口（非流式），给它一个短超时：
         *  用对话那套 300s 会被网关侧的 20s 聚合超时盖掉，看不到真实错误。 */
        private const val MODELS_READ_TIMEOUT_MS = 15_000
    }
}

/**
 * 改写发往 CodeBuddy 的请求体：
 * 1. 强制 `stream:true`（上游拒绝非流式）；
 * 2. `tool_choice` 归一化成字符串（上游该字段是 string，对象形式会 400）；
 * 3. 消息形状对齐上游要求（首条必须 system、`developer` 改叫 `system`）
 *    与 `max_completion_tokens` → `max_tokens`；
 * 4. 去掉上游会拦的特征文本（Claude Code / Codex CLI 的系统提示词片段）。
 */
internal fun prepareCodeBuddyBody(src: String): String = prepareCodeBuddyRequest(src).body

/** 归一化后的请求体 + 工具名还原表（空表 = 无需还原，响应可原样透传）。 */
internal data class PreparedCodeBuddyRequest(
    val body: String,
    val toolNameRestore: Map<String, String>,
)

internal fun prepareCodeBuddyRequest(src: String): PreparedCodeBuddyRequest {
    val obj = runCatching { JsonParser.parseString(src).asJsonObject }.getOrNull()
        ?: return PreparedCodeBuddyRequest(src, emptyMap())
    obj.addProperty("stream", true)
    normalizeCodeBuddyToolChoice(obj)
    normalizeCodeBuddyMessages(obj)
    normalizeCodeBuddyMaxTokens(obj)
    unflagCodeBuddyMessages(obj)
    val restore = normalizeCodeBuddyTools(obj)
    return PreparedCodeBuddyRequest(obj.toString(), restore)
}

/**
 * 工具形状归一：schema 按上游能接受的形状改写，工具名里的非法字符换成 `_`。
 *
 * 不做这两件事时，国际版会直接回 400「Invalid request parameters」（11133）。
 * 返回「改写后的名字 → 原名」，供响应侧还原调用名。
 */
private fun normalizeCodeBuddyTools(obj: JsonObject): Map<String, String> {
    val tools = obj.arrayOrNull("tools") ?: return emptyMap()
    val restore = LinkedHashMap<String, String>()
    for (element in tools) {
        val tool = runCatching { element.asJsonObject }.getOrNull() ?: continue
        val function = tool.objOrNull("function") ?: continue
        function.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.let { name ->
            val original = name.asString
            val sanitized = sanitizeToolName(original)
            if (sanitized != original) {
                function.addProperty("name", sanitized)
                restore.putIfAbsent(sanitized, original)
            }
        }
        function.get("parameters")?.let { function.add("parameters", normalizeToolParameters(it)) }
    }
    return restore
}

/** 上游不认 `max_completion_tokens`（新版 OpenAI 客户端会发它），只认 `max_tokens`。 */
private fun normalizeCodeBuddyMaxTokens(obj: JsonObject) {
    val legacy = obj.get("max_completion_tokens") ?: return
    obj.remove("max_completion_tokens")
    if (!obj.has("max_tokens")) obj.add("max_tokens", legacy)
}

/** 缺 system 消息时补的默认提示词（与公开实现一致的中性文本，能过上游的内容检查）。 */
private const val DEFAULT_SYSTEM_PROMPT = "You are a helpful assistant."

/**
 * 消息形状归一。
 *
 * 上游把「首条消息不是 system」当成错误拒绝（HTTP 400 code=11128
 * "first message is not system prompt"），所以缺就补一条；
 * 只要不是 system 的 `developer` 角色也改叫 `system`。
 */
private fun normalizeCodeBuddyMessages(obj: JsonObject) {
    val messages = obj.arrayOrNull("messages") ?: return
    for (element in messages) {
        val message = runCatching { element.asJsonObject }.getOrNull() ?: continue
        if (message.get("role")?.asString == "developer") message.addProperty("role", "system")
    }

    // 11153「the conversation must end with a user message」：工具结果之后紧跟 user 消息
    // （Claude Code 的提醒、任务中途输入、工具图片）会被上游拒；中间插一条空 assistant 即可通过。
    // Gson 的 JsonArray 没有 add(index, e)，所以新数组重建。
    val rebuilt = JsonArray()
    var prevRole: String? = null
    for (element in messages) {
        val role = runCatching { element.asJsonObject.get("role")?.asString }.getOrNull()
        if (prevRole == "tool" && role == "user") {
            rebuilt.add(
                JsonObject().apply {
                    addProperty("role", "assistant")
                    addProperty("content", "")
                },
            )
        }
        rebuilt.add(element)
        prevRole = role
    }
    obj.add("messages", rebuilt)

    val first = rebuilt.firstOrNull()?.let { runCatching { it.asJsonObject }.getOrNull() }
    if (first != null && first.get("role")?.asString == "system") return
    val withSystem = JsonArray()
    withSystem.add(
        JsonObject().apply {
            addProperty("role", "system")
            addProperty("content", DEFAULT_SYSTEM_PROMPT)
        },
    )
    for (element in rebuilt) withSystem.add(element)
    obj.add("messages", withSystem)
}

/**
 * 上游会以「Illegal API invocation from an unapproved channel」拦下带第三方 CLI 特征文本的请求
 * （Claude Code / Codex CLI 的系统提示词片段），这几处按等义写法替换即可通过。
 *
 * 替换表来自公开实现 magpie（MIT，yetone，https://github.com/yetone/magpie；
 * 用真实客户端逐词实测得出），两套发行版都适用。
 */
private val FLAGGED_TEXT = listOf(
    Regex("x-anthropic-billing-header:[^\\n]*\\n?", RegexOption.IGNORE_CASE) to "",
    Regex("You are Claude Code, Anthropic['’]s official CLI for Claude", RegexOption.IGNORE_CASE) to
        "You are Claude Code, Anthropic's CLI for Claude",
    Regex("Main branch \\(you will usually use this for PRs\\)", RegexOption.IGNORE_CASE) to
        "Main branch (usually the base for PRs)",
    Regex("(?<!the )Codex CLI is an open source project led by OpenAI\\.", RegexOption.IGNORE_CASE) to
        "The Codex CLI is an open source project led by OpenAI.",
)

/** 去掉消息里的敏感特征文本；字符串内容与多模态 parts 都处理。 */
private fun unflagCodeBuddyMessages(obj: JsonObject) {
    val messages = obj.arrayOrNull("messages") ?: return
    for (element in messages) {
        val message = runCatching { element.asJsonObject }.getOrNull() ?: continue
        val content = message.get("content") ?: continue
        when {
            content.isJsonPrimitive && content.asJsonPrimitive.isString ->
                message.addProperty("content", unflagText(content.asString))
            content.isJsonArray -> {
                for (part in content.asJsonArray) {
                    val partObj = runCatching { part.asJsonObject }.getOrNull() ?: continue
                    val text = partObj.get("text") ?: continue
                    if (text.isJsonPrimitive && text.asJsonPrimitive.isString) {
                        partObj.addProperty("text", unflagText(text.asString))
                    }
                }
            }
        }
    }
}

internal fun unflagText(text: String): String {
    var result = text
    for ((pattern, replacement) in FLAGGED_TEXT) result = pattern.replace(result, replacement)
    return result
}

internal fun normalizeCodeBuddyToolChoice(obj: JsonObject) {
    val choice = obj.get("tool_choice") ?: return
    when {
        choice.isJsonPrimitive -> {
            if (choice.asString.equals("none", ignoreCase = true)) {
                obj.remove("tool_choice")
                obj.remove("tools")
                obj.remove("functions")
            }
        }
        choice.isJsonObject -> {
            val type = choice.asJsonObject.get("type")?.asString.orEmpty().lowercase()
            when (type) {
                "none" -> {
                    obj.remove("tool_choice")
                    obj.remove("tools")
                    obj.remove("functions")
                }
                "auto", "required" -> obj.addProperty("tool_choice", type)
                "function" -> {
                    val name = choice.asJsonObject.objOrNull("function")?.get("name")?.asString.orEmpty()
                    obj.addProperty("tool_choice", name.ifEmpty { "auto" })
                }
                else -> obj.remove("tool_choice")
            }
        }
        else -> obj.remove("tool_choice")
    }
}

/** 解析响应体；不是合法 JSON 时返回 null。 */
private fun jsonOf(body: String): JsonObject? =
    runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()

/** 按顺序取第一个能解析成数字的字段（用于 credits / reward_credit 这类可能是字符串的字段）。 */
internal fun JsonObject.firstNumber(vararg keys: String): Double? {
    for (key in keys) {
        val value = get(key) ?: continue
        if (value.isJsonNull) continue
        if (value.isJsonPrimitive) {
            val prim = value.asJsonPrimitive
            if (prim.isNumber) return prim.asDouble
            prim.asString.trim().toDoubleOrNull()?.let { return it }
        }
    }
    return null
}

/** 生成一个小写 UUIDv4（幂等键用，每次请求都要全新）。 */
internal fun uuid4(): String = java.util.UUID.randomUUID().toString()

/**
 * 从上游响应体里抠出**一句给人看的原因**。
 *
 * 与 [describeCodeBuddyBody] 必须保持同一套字段与顺序：两者读的字段不一致，
 * 会出现「界面能显示原因、逻辑却识别不出原因」的错位——签到那句
 * 「今天已签到，请明天再来」就是这样被当成失败显示的
 * （上游把话放在 `error` 字符串字段里，旧实现只认 `error.message` 对象形式）。
 */
internal fun extractCodeBuddyMessage(body: String): String {
    if (body.isEmpty()) return ""
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return ""
    obj.get("msg")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
    obj.get("message")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
    obj.get("desc")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
    val error = obj.get("error")
    if (error != null) {
        if (error.isJsonPrimitive) {
            runCatching { error.asString }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        } else {
            obj.objOrNull("error")?.get("message")?.takeIf { it.isJsonPrimitive }
                ?.asString?.takeIf { it.isNotEmpty() }?.let { return it }
        }
    }
    return ""
}

/**
 * 「今天已经签到过了」的各种说法（统一小写后比对）。
 *
 * 上游对重复签到多数回 HTTP 400 + 一句中文，措辞并不固定；
 * 只要命中任一说法，就该按「今日已签到」的成功处理，而不是红字失败。
 */
private val CODEBUDDY_CHECKED_IN_MARKERS = listOf(
    "已签到", "已经签到", "签到过了", "今日已签", "今天已签",
    "明日再来", "明天再来", "今日已完成", "今日已领取",
    "already", "checked in", "checked-in",
    // 英文站点的常见措辞：come back tomorrow / 明天再来
    "come back tomorrow",
)

/** 上游这句话是不是在说「今天已经签到过了」。 */
internal fun isAlreadyCheckedInText(message: String): Boolean {
    if (message.isEmpty()) return false
    val text = message.lowercase()
    return CODEBUDDY_CHECKED_IN_MARKERS.any { text.contains(it) }
}


/**
 * 把上游响应体整理成一句可读的补充说明。
 *
 * 上游报错时只给 HTTP 状态码是不够的（400 可能是参数、头、或账号状态问题），
 * 必须把 `msg` 或响应原文带出来，用户才能反馈、我们才能定位。
 */
private fun describeBody(body: String): String {
    if (body.isBlank()) return ""
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
    val message = obj?.firstString("msg", "message", "desc", "error") ?: ""
    if (message.isNotEmpty()) return "：$message"
    return "：${body.trim().take(160)}"
}

/**
 * 裸 401 判定：上游边缘层（openresty）对**凭证完全有效**的请求也会回的 HTML 401 页。
 *
 * 真正的凭证失效只有两种可信信号：
 * 1. 401 + `WWW-Authenticate` 带 `error="invalid_token"`；
 * 2. 401 的 JSON 体里带业务码。
 *
 * 其余（HTML 页 / 空 body / 解析不出业务码）都是裸 401，绝不能按登录失效处理——
 * refresh_token 一次一用，为裸 401 去刷新一旦被拒就是 12153「refresh token 已吊销」，
 * 账号被永久登出（实测案例：一批账号因此一夜全灭）。
 */
internal fun isBareUnauthorized(status: Int, body: String, wwwAuthenticate: String? = null): Boolean {
    if (status != 401) return false
    if (wwwAuthenticate?.contains("invalid_token", ignoreCase = true) == true) return false
    val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
    if (obj != null && obj.firstString("code").isNotEmpty()) return false
    return true
}
