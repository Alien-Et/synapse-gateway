package io.synapse.core.gateway

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.pool.AccountPool
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.OpenAiSseAggregator
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.SSE_DONE
import io.synapse.core.usage.CallLogStore
import io.synapse.core.usage.CallRecord
import io.synapse.core.usage.CallStatus
import io.synapse.core.util.CappedStringBuilder
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.longOrNull
import io.synapse.core.util.newCompletionId
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import io.synapse.core.gateway.NoticeKind
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 网关的 HTTP 层。
 *
 * 对 provider 无感知：解析模型名的 `provider/` 前缀 → 选号 → 调 `provider.openChat` →
 * 原样透传（流式）或直接返回（非流式）。协议差异全部封在各 provider 内部。
 */
class GatewayHttpServer(
    private val engine: GatewayEngine,
    host: String?,
    port: Int,
) : NanoHTTPD(host, port) {

    /**
     * 「同时在读请求体」的许可池。
     *
     * 固定的 8 个许可只是**池容量上界**：真正生效的数量是设置里的
     * [GatewaySettings.maxBodyConcurrency]（tryAcquire 时按比例判断），
     * 这样改设置不用重建信号量，而 Semaphore 本身又不需要加锁。
     *
     * 只在 [GatewaySettings.largeBodyEnabled] 为 true 时被使用。
     */
    private val bodyReadSlots = BodyReadSlots(GatewaySettings.MAX_MAX_BODY_CONCURRENCY)

    /**
     * 已经发过「模型冷却」横幅+常驻通知的 key 集合。
     *
     * 需求原话：「当账号某个模型冷却时，只提醒一次（横幅+常驻通知栏），
     * 如果客户端继续命中该模型，不用再重复提醒，直接按已设定的模式走故障转移逻辑。」
     *
     * key 里带 waitSec 是为了**冷却解封后自动重新允许提醒**：
     * 一轮冷却的 waitSec 与下一轮大概率不同；即使相同，
     * [ModelBanTracker] 的解封也会把连续失败计数带走，不会永久静默。
     * 集合只保留最近一轮，避免长跑后无限涨。
     */
    private val cooldownAlerted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 发一条「已自动故障转移」的系统吐司。
     *
     * 文案在这里统一：所有故障转移场景（冷却/禁用/熔断/额度/跨供应商）都用同一种句式，
     * 用户不用分辨是哪一套机制，只要知道「请求没断，已经换到别处了」。
     */
    private fun emitFailoverToast(kind: NoticeKind, message: String, dedupKey: String) {
        engine.noticeEvents.emit(kind, message, dedupKey)
        // 同时进日志：吐司一闪而过，事后要能查到当时到底换去了哪
        log("Toast[$kind]：$message")
        // 只清掉已经过期的冷却键（键尾是截止毫秒），不能无脑 clear：
        // 那会把「当前仍在冷却中的模型」的静默标记一起抹掉，下一笔请求又弹一次。
        if (cooldownAlerted.size > 200) {
            val now = System.currentTimeMillis()
            cooldownAlerted.removeIf { key ->
                val until = key.substringAfterLast('|').toLongOrNull()
                until != null && until <= now
            }
        }
    }

    /**
     * 记一次「模型级整体失败」，达阈值就禁用并发横幅。
     *
     * 流内错误与 HTTP 错误共用这一处，避免两处各写一遍、也避免一次失败被计两次。
     * 只在调用方确认「同家账号已全试完」时调用；单个账号的限流走换号，不计入。
     */
    private fun recordModelLimitFailure(
        providerId: String,
        resolvedModel: String,
        failoverCfg: io.synapse.core.failover.ModelFailoverSettings,
    ) {
        val banMs = failoverCfg.modelBanHours.toLong() * 60 * 60 * 1000
        val justBanned = engine.modelBansOf().recordFailure(
            providerId = providerId,
            model = resolvedModel,
            threshold = failoverCfg.modelBanThreshold,
            banDurationMs = banMs,
        )
        if (!justBanned) return
        val hours = failoverCfg.modelBanHours
        val label = routeLabelOf(providerId, null)
        log("模型 [$resolvedModel] 在 [$providerId] 解封后当天连续失败达阈值，禁用 ${hours}h")
        // 强提醒只走横幅 + 常驻通知；不叠同类 Toast（后续命中禁用模型的
        // BANNED_FAILOVER 吐司是另一个动作，仍保留）。
        engine.quotaAlerts.emit(
            QuotaAlert(
                label,
                "全部账号",
                resolvedModel,
                "该模型今天反复失败，已自动禁用 ${hours} 小时。" +
                    "禁用期间会直接改走其它候选模型，${hours} 小时后自动恢复。",
            ),
            QuotaAlert.Level.MODEL_UNAVAILABLE,
        )
    }

    fun listeningAddress(): String = (hostname ?: "0.0.0.0") + ":" + listeningPort

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        val response = try {
            when {
                session.method == NanoHTTPD.Method.OPTIONS -> run { drainBody(session); preflight() }
                session.method == NanoHTTPD.Method.POST && uri == "/v1/chat/completions" -> chatCompletions(session)
                session.method == NanoHTTPD.Method.GET && uri == "/v1/models" -> models(session)
                session.method == NanoHTTPD.Method.GET && (uri == "/v1/credits" || uri == "/credits" || uri == "/v1/v1/credits") -> credits(session)
                // 下游客户端读余额的两个事实标准路径（都是**标准 OpenAI 风格**的响应体）：
                //  · /v1/dashboard/billing/subscription → 总额度 hard_limit_usd
                //  · /v1/dashboard/billing/credit_grants → 可用/已用 total_available 等
                // 很多第三方客户端（含 RikkaHub 一类）只认这两条，用来在设置页显示「余额」。
                session.method == NanoHTTPD.Method.GET &&
                    (uri == "/v1/dashboard/billing/subscription" || uri == "/dashboard/billing/subscription") ->
                    billingSubscription(session)
                session.method == NanoHTTPD.Method.GET &&
                    (uri == "/v1/dashboard/billing/credit_grants" || uri == "/dashboard/billing/credit_grants") ->
                    billingCreditGrants(session)
                session.method == NanoHTTPD.Method.GET && uri == "/healthz" ->
                    NanoHTTPD.newFixedLengthResponse(SimpleStatus(200, "OK"), "text/plain; charset=utf-8", "ok")
                session.method == NanoHTTPD.Method.GET && uri == "/authorize" -> authorize(session)
                // 生图/语音/向量/重排/审核/视频等：声明了能力的供应商原样透传
                io.synapse.core.provider.ApiEndpoints.match(uri)?.kind ==
                    io.synapse.core.provider.EndpointKind.PASSTHROUGH -> passthrough(session, uri)
                else -> run {
                    // 错误响应前先消费掉请求体：残留字节会被 keep-alive 上的下一个请求当成请求行，
                    // 客户端看到的就是 NanoHTTPD 的「BAD REQUEST: Missing URI. Usage: GET /example/file.html」
                    drainBody(session)
                    errorResponse(404, "not_found", "未知路径：$uri")
                }
            }
        } catch (e: Exception) {
            engine.logError("处理 $uri 失败：${e.message}")
            errorResponse(500, "internal_error", e.message ?: "网关内部错误")
        }
        return response.withCors()
    }

    /**
     * 浏览器里跑的客户端（各种 Web UI）会先发 OPTIONS 预检，不答应就会被浏览器拦掉，
     * 界面上看起来就是「连不上」。
     */
    private fun preflight(): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(SimpleStatus(204, "No Content"), "text/plain; charset=utf-8", "")

    /** 流式响应自己写头（已含 CORS），这里的 addHeader 对它无效但无害。 */
    private fun NanoHTTPD.Response.withCors(): NanoHTTPD.Response = apply {
        addHeader("Access-Control-Allow-Origin", "*")
        addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        addHeader("Access-Control-Allow-Headers", "*")
        // 非流式响应一律不复用连接：NanoHTTPD 的 keep-alive 是「处理完再阻塞读下一个请求」，
        // 空闲连接会一直占着工作线程直到 socket 读超时（60s），并发一多线程就被这些空转连接吃光，
        // 真正要转发的请求只能排队。OpenAI 客户端每次请求都新建连接，放弃复用代价极小。
        if (this !is SseResponse) closeConnection(true)
    }

    // ------------------------------------------------------------------ 端点

    private fun models(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        // 只对外暴露未被本机屏蔽的模型
        return json(200, OpenAiApi.modelList(engine.exposedModels()))
    }

    /**
     * 余额汇总（供「下游客户端把额度显示成余额」用）。
     *
     * 返回所有**可查额度**账号的合计：额度池里每个账号的 credits 相加。
     * 这不是 OpenAI 官方字段，是我们自己算的——所以下面两个标准端点也用它，
     * 好让只认 OpenAI 协议的客户端能直接显示。
     *
     * 一个都查不到时 known=false：宁可让客户端显示「—」，也不能让它显示 0
     * ——0 等于告诉用户「你没钱了」，会误导。
     */
    private fun creditSummary(): CreditSummary {
        var remain = 0L
        var known = false
        for (status in engine.accounts()) {
            if (!status.creditsKnown) continue
            remain += status.credits
            known = true
        }
        return CreditSummary(remain = remain, known = known)
    }

    /** OpenAI 账单订阅端点：下游拿 `hard_limit_usd` 当余额显示。 */
    private fun billingSubscription(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val summary = creditSummary()
        val root = JsonObject().apply {
            addProperty("object", "billing_subscription")
            // 单位是「额度刻度」而不是美元：网关并不知道上游的积分怎么折算成钱，
            // 硬换算成美元只会编出一个假数字。下游大多只把这个值当余额原样显示。
            addProperty("hard_limit_usd", summary.remain.toDouble())
            addProperty("soft_limit_usd", summary.remain.toDouble())
            addProperty("system_hard_limit_usd", summary.remain.toDouble())
            addProperty("access_until", 0)
            // 额外字段：让知道内情（或我们自己）的客户端能区分「0 元」和「查不到」
            addProperty("credits_known", summary.known)
        }
        return json(200, root.toString())
    }

    /** OpenAI 额度发放端点：`total_available` 是标准里的「可用余额」。 */
    private fun billingCreditGrants(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val summary = creditSummary()
        val root = JsonObject().apply {
            addProperty("object", "credit_summary")
            addProperty("total_granted", summary.remain.toDouble())
            addProperty("total_used", 0.0)
            addProperty("total_available", summary.remain.toDouble())
            addProperty("credits_known", summary.known)
        }
        return json(200, root.toString())
    }

    private data class CreditSummary(val remain: Long, val known: Boolean)

    /**
     * 额度归一化后的总量/已用（供 `/credits` 的 OpenRouter 兼容字段用）。
     *
     * 为什么要归一：下游客户端的余额模板普遍是**减法式**的
     * （RikkaHub 的 OpenRouter 模板就是 `data.total_credits - data.total_usage`），
     * 而网关池里每个账号只存了「剩余」一个数。这里把剩余还原成
     * 「总量 = 剩余 + 已用」，让减法正好回到剩余，任何减法模板都能直接套用。
     *
     * 已用量来自账号的 detail/额度包都拿不到统一口径，所以这里只用
     * 「总量 - 剩余」这一条恒等式：把 total_usage 记为 0、total_credits 记为剩余，
     * 减法结果必然等于真实剩余。**不伪造用量**，也不算错。
     */
    private fun creditTotals(): Pair<Double, Double> {
        var remain = 0L
        var known = false
        for (status in engine.accounts()) {
            if (!status.creditsKnown) continue
            remain += status.credits
            known = true
        }
        // known=false 时给 0/0：下游算出 0，配合下面的 credits_known 字段可区分
        return if (known) remain.toDouble() to 0.0 else 0.0 to 0.0
    }

    /** 聚合额度与配额查询端点：包含各供应商剩余额度及 Antigravity 的四个进度条指标。 */
    private fun credits(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val refresh = session.parms["refresh"] == "true"
        val providers = engine.registry.all().map { it.id }.distinct()
        val root = JsonObject()
        val providerArray = com.google.gson.JsonArray()

        // 使用并发并行拉取各供应商，避免阻塞 NanoHTTPD 单连接超时；复用引擎的共享线程池
        val executor = engine.ioExecutor()
        val futures = providers.map { pid ->
            executor.submit<JsonObject> {
                val pObj = JsonObject()
                pObj.addProperty("id", pid)
                val pDisplayName = engine.registry.get(pid)?.displayName ?: pid
                pObj.addProperty("displayName", pDisplayName)

                val accounts = engine.accounts(pid)
                val accArray = com.google.gson.JsonArray()
                var totalCredits = 0L
                var creditsKnown = false

                for (acc in accounts) {
                    if (refresh) {
                        try {
                            engine.refreshCredits(pid, acc.uid)
                        } catch (_: Exception) {}
                    }
                    val current = engine.pool.status(pid, acc.uid) ?: acc
                    val aObj = JsonObject()
                    aObj.addProperty("uid", current.uid)
                    aObj.addProperty("nickname", current.nickname)
                    aObj.addProperty("credits", current.credits)
                    aObj.addProperty("creditsKnown", current.creditsKnown)
                    aObj.addProperty("detail", current.detail)
                    aObj.addProperty("enabled", current.enabled)
                    aObj.addProperty("disabled", current.disabled)

                    if (current.creditsKnown) {
                        totalCredits += current.credits
                        creditsKnown = true
                    }

                    // 额度包 / QuotaPacks
                    val packs = try {
                        engine.creditPacks(pid, current.uid)
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val packArray = com.google.gson.JsonArray()
                    for (pack in packs) {
                        val pkObj = JsonObject()
                        pkObj.addProperty("name", pack.name)
                        pkObj.addProperty("group", pack.group)
                        pkObj.addProperty("limit", pack.limit)
                        pkObj.addProperty("used", pack.used)
                        pkObj.addProperty("remain", pack.remain)
                        pkObj.addProperty("expireAt", pack.expireAt)
                        packArray.add(pkObj)
                    }
                    aObj.add("packs", packArray)
                    accArray.add(aObj)
                }
                pObj.addProperty("totalCredits", totalCredits)
                pObj.addProperty("creditsKnown", creditsKnown)
                pObj.add("accounts", accArray)
                pObj
            }
        }

        for (future in futures) {
            try {
                // 给每个上游加超时：各家读超时差异极大（Raccoon 300s），
                // 无限等会让一个半挂的上游把本机请求线程拖住几分钟。
                providerArray.add(future.get(CREDITS_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            } catch (_: Exception) {
                future.cancel(true)
            }
        }

        root.add("providers", providerArray)

        // ---- OpenRouter 兼容段（下游客户端的余额模板靠它取数）----
        //
        // 为什么不只靠 providers：RikkaHub / 多数客户端的余额查询是
        // 「一个 URL + 一条表达式」，模板默认就是 OpenRouter 的形状：
        //   {{baseUrl}}/credits  →  data.total_credits - data.total_usage
        // 没有这两个字段时，客户端会报 "Balance path not found"，
        // 用户即使把结果路径填对了也拿不到数——这正是「下游获取不了余额」的真因。
        //
        // 同时把 total_credits 填成「剩余」、total_usage 填 0，
        // 使减法结果 == 真实剩余，任何减法模板都成立。
        val (totalCredits, totalUsage) = creditTotals()
        root.add("data", JsonObject().apply {
            addProperty("total_credits", totalCredits)
            addProperty("total_usage", totalUsage)
        })
        // 直接给一个「余额」字段，供模板直接写 balance 的客户端使用
        root.addProperty("balance", totalCredits)
        // 有多少个账号真的同步到了额度。0 表示一个都没查到，
        // 客户端可据此区分「余额真的是 0」和「压根没取到数」。
        root.addProperty("credits_known", engine.accounts().count { it.creditsKnown })

        return json(200, root.toString())
    }

    /**
     * 非对话端点的通用透传（生图 / 语音 / 向量 / 重排 / 审核 / 视频 / 模型列表）。
     *
     * ## 为什么不做容灾重试
     *
     * 生图与语音都是**计费**动作：失败了换号重试会出现「同一张图生成两遍、扣两次钱」。
     * 所以这里只选一个可用账号发一次，失败如实回传上游错误，由客户端决定要不要重试。
     *
     * ## 为什么按模型名选供应商
     *
     * 这些端点同样带 `model` 字段（生图模型 `seedream-4.0`、语音 `whisper-1`），
     * 路由规则与对话一致：`标签/模型名` 决定发给谁。没写标签就报错，
     * 不做「猜一个供应商试试」——猜错了会拿着生图请求去撞对话端点。
     *
     * ## 响应体为什么原样透传
     *
     * 图片是 base64、语音是二进制、向量是几万个数。任何「解析再序列化」都可能
     * 损坏内容（浮点精度、字段顺序、二进制编码），而且完全没有必要——客户端自己会解析。
     */
    private fun passthrough(session: NanoHTTPD.IHTTPSession, uri: String): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)
        val endpoint = io.synapse.core.provider.ApiEndpoints.match(uri)
            ?: return errorResponse(404, "not_found", "未知路径：$uri")

        val (body, readResult) = readBody(session, engine.settings().effectiveBodyLimitBytes())
        if (readResult == BodyReadResult.OVER_LIMIT) {
            return errorResponse(413, "payload_too_large", "请求体超过上限")
        }

        // 生图/向量/重排类需要 model 来选供应商；模型列表/语音转写这类端点
        // 没有 model 字段，也就不该被强制校验（以前一律 400，等于这些端点全废）。
        val requestedModel = runCatching {
            JsonParser.parseString(body).asJsonObject.get("model")?.asString.orEmpty()
        }.getOrNull().orEmpty()

        // 无 model 端点：允许从「第一个支持该端点的自定义供应商」里选号
        val route = if (requestedModel.isNotBlank()) {
            when (val lookup = engine.resolveRouteDetailed(requestedModel)) {
                is RouteLookup.Ok -> lookup.route
                is RouteLookup.Failed -> return errorResponse(400, "model_not_found", lookup.reason.message)
            }
        } else if (!endpoint.requiresModel) {
            pickPassthroughRoute(endpoint)
                ?: return errorResponse(
                    404, "provider_not_found",
                    "没有已登录且支持「${endpoint.label}」的供应商",
                )
        } else {
            return errorResponse(
                400, "invalid_request",
                "${endpoint.label}请求缺少 model 参数（写成「标签/模型名」，例如「灵犀/seedream-4.0」）",
            )
        }

        val provider = engine.registry.get(route.providerId)
            ?: return errorResponse(404, "provider_not_found", "未知供应商 ${route.providerId}")

        // 该供应商是否声明支持这个端点：不支持就明确告知，别把请求打到错误端点换回一句 400
        val normalizedPath = endpoint.allPaths.firstOrNull {
            it.equals(uri.trimEnd('/'), ignoreCase = true)
        } ?: uri
        if (provider.passthroughPaths.none { it.equals(normalizedPath, ignoreCase = true) }) {
            val supported = provider.passthroughPaths
                .filter { it.startsWith("/v1/") }
                .joinToString("、")
                .ifEmpty { "无" }
            return errorResponse(
                501,
                "endpoint_not_supported",
                "${routeLabelOf(route.providerId, route.region)} 不支持「${endpoint.label}」接口。" +
                    "该供应商支持：$supported",
            )
        }

        // 与 /v1/chat/completions 的选号参数保持一致：跨区域开关同样生效，
        // 补位那次也要带 model（排除模型冷却中的号）与 allowCrossRegion。
        val passthroughCrossRegion = engine.failoverSettings().crossRegionFailover
        val account = engine.pickAccount(
            route.providerId, region = route.region, skipEmptyCredits = true, model = route.model,
            allowCrossRegion = passthroughCrossRegion,
        ) ?: engine.pickAccount(
            route.providerId, region = route.region, model = route.model,
            allowCrossRegion = passthroughCrossRegion,
        ) ?: return errorResponse(
            503,
            "no_healthy_account",
            "${routeLabelOf(route.providerId, route.region)} 没有可用账号",
        )

        val call = try {
            provider.passthrough(account, session.method.name, normalizedPath, body.ifEmpty { null })
        } catch (e: Exception) {
            log("透传 ${endpoint.label} 失败（${route.providerId}）：${e.message}")
            null
        } ?: return errorResponse(
            501,
            "endpoint_not_supported",
            "${routeLabelOf(route.providerId, route.region)} 未实现「${endpoint.label}」",
        )

        try {
            // 上游拒绝：把状态码与错误体原样回传，客户端才能看到真实原因
            if (call.status !in 200..299) {
                val reason = call.errorBody.ifEmpty { "HTTP ${call.status}" }
                log("透传 ${endpoint.label} 被上游拒绝（${route.providerId}，HTTP ${call.status}）：${reason.take(200)}")
                return errorResponse(
                    call.status.coerceIn(400, 599),
                    "upstream_error",
                    reason.take(600),
                )
            }

            // 二进制/流式（语音合成）：原样写出去
            val stream = call.stream
            if (stream != null) {
                return NanoHTTPD.newChunkedResponse(
                    SimpleStatus(200, "OK"),
                    "application/octet-stream",
                    stream,
                ).apply { closeConnection(true) }
            }

            // 普通 JSON：原样透传（不解析、不改写）
            val text = call.aggregated.orEmpty()
            return json(200, text)
        } finally {
            runCatching { call.close() }
        }
    }

    /**
     * 无 model 的透传端点（如 /v1/models、语音转写）怎么选供应商：
     * 取第一个「声明支持该端点 + 有可用账号」的供应商。
     *
     * 不用「随便挑一个」是因为内置供应商大多没实现 passthrough；
     * 而自定义供应商声明了全集，所以实际几乎总是落到自定义供应商上。
     */
    private fun pickPassthroughRoute(endpoint: io.synapse.core.provider.ApiEndpoint): Route? {
        for (provider in engine.registry.all()) {
            if (provider.passthroughPaths.none { path ->
                    endpoint.allPaths.any { it.equals(path, ignoreCase = true) }
                }
            ) continue
            // 必须真的能用：供应商已停用、或账号全部停用 / 凭证失效时选它没有意义
            if (!engine.providerSettings(provider.id).enabled) continue
            if (engine.pool.statuses(provider.id).none { it.usable }) continue
            return Route(provider.id, "", null)
        }
        return null
    }

    private fun chatCompletions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (!authorized(session)) return unauthorized(session)

        val settings = engine.settings()
        // limit = 0 表示不限：默认（开关关闭）就是这个状态，任何大小的请求体都照收。
        val bodyLimit = settings.effectiveBodyLimitBytes()
        // 只有打开「请求体限流」才走并发闸门。关闭时既不限大小也不限并发，
        // 因为「不限」的语义就是完全放任——加并发限制等于偷偷加回了限制。
        if (!settings.largeBodyEnabled) {
            return chatCompletionsWithBody(session, settings, bodyLimit)
        }
        val permit = bodyReadSlots.tryAcquire(settings.maxBodyConcurrency)
        if (!permit) {
            // 超并发直接 429，不排队：排队会让客户端干等，而且内存峰值并没有因此下降
            drainBody(session)
            return errorResponse(
                429,
                "body_concurrency_limited",
                "同时接收中的大请求已达上限（${settings.maxBodyConcurrency} 条），请稍后重试",
            )
        }
        return try {
            chatCompletionsWithBody(session, settings, bodyLimit)
        } finally {
            bodyReadSlots.release()
        }
    }

    private fun chatCompletionsWithBody(
        session: NanoHTTPD.IHTTPSession,
        settings: GatewaySettings,
        bodyLimit: Int,
    ): NanoHTTPD.Response {
        val (body, readResult) = readBody(session, bodyLimit)
        // 未限流（bodyLimit = 0）时读取路径永不返回 OVER_LIMIT，这个分支只在开启限流后触发
        if (readResult == BodyReadResult.OVER_LIMIT) {
            return errorResponse(413, "payload_too_large", "请求体超过网关 ${bodyLimit / (1024 * 1024)}MB 上限")
        }
        if (body.isEmpty()) {
            logInvalidBody(session, body, "请求体为空")
            return errorResponse(400, "invalid_request", "请求体为空")
        }
        val peek = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (peek == null) {
            if (readResult == BodyReadResult.INCOMPLETE) {
                return errorResponse(400, "invalid_request", "连接中断，请求体未接收完整（已收 ${body.length} 字节）")
            }
            logInvalidBody(session, body, "JSON 解析失败")
            return errorResponse(400, "invalid_request", "请求体不是合法 JSON")
        }

        val streaming = peek.get("stream")?.asBoolean ?: false
        val requestedModel = peek.get("model")?.asString.orEmpty()

        // 会话粘性：同一个对话优先沿用上次成功的账号（显式会话标识优先，否则按完整历史衔接；
        // 绑定失效 / 冷却 / 停用 / 额度为 0 时选号过滤照常生效，成功后绑定更新）。
        val affinityProbe = engine.sessionAffinity.probe(peek, session.headers, requestedModel)
        fun affinityUid(providerId: String, region: String?): String? =
            engine.sessionAffinity.preferredUid(affinityProbe, providerId, region)

        // 路由结果 null 只有两种情况，分开报错才看得出该干什么：
        // ① 真没传 model；② 传了但网关没有任何供应商能认出这个模型。
        if (requestedModel.isBlank()) {
            return errorResponse(400, "invalid_request", "缺少 model 参数")
        }
        // 路由失败原因逐种说清（标签不认识 / 未登录 / 未启用 / 该区域没账号 / 被屏蔽），
        // 不再把五种情况压成同一句「模型无法路由」——用户看不出到底缺哪一步。
        val primaryRoute = when (val lookup = engine.resolveRouteDetailed(requestedModel)) {
            is RouteLookup.Ok -> lookup.route
            is RouteLookup.Failed -> return errorResponse(
                400,
                if (lookup.reason.code == "blank_model") "invalid_request" else "model_not_routable",
                lookup.reason.message,
            )
        }

        val startedAt = System.currentTimeMillis()
        // 下游客户端标识：UA 解析一次，透传给所有调用记录
        val clientName = clientNameOf(session)
        // 最后一次上游响应的 HTTP 状态：成功/上游失败填 call.status，网络层失败填 0，
        // 供最终 503 的调用记录如实展示（原先 recordCall 硬编码 200，失败永远显示 200）。
        var lastHttpStatus = 0
        // 上下文窗口 / 输出上限超限的自动收紧重试：每个请求只做一次（同账号重放，不算换号）
        var contextCapRetried = false
        // 收紧重试时要沿用的账号 uid（只影响紧接着的那次选号，选中后清空）
        var replayUid: String? = null
        // 收紧重试的那一轮不要睡退避（不是上游故障，只是参数修正）
        var skipBackoffOnce = false
        // 是否真正向某个上游发起过请求（用于决定 503 要不要记一条调用记录）
        var attemptedUpstream = false
        // 是否有账号因为在途已满被拒：它既不是「没有账号」也不是上游限流，
        // 对客要如实报并发上限（429 concurrency_limit），否则 agent 端会误判根因。
        var concurrencyRejected = false
        // 本次请求所有失败尝试的分类：最终按主因决定给客户端的状态码与错误码
        // （从前一律 503 no_healthy_account，额度耗尽/凭证失效也报「没有可用账号」）
        val failureKinds = ArrayList<io.synapse.core.provider.ErrorKind>()
        val routeErrors = ArrayList<String>()
        // 逐账号的失败明细：`账号名：原因`。最终报错要把「是哪个账号出问题」说出来，
        // 否则用户看到「该模型在所有候选账号上都不可用」却不知道具体是哪几个号撞墙。
        val accountErrors = ArrayList<String>()
        // 最后一次真正打上游的账号：整体失败时把它写进调用记录，
        // 否则失败卡片上只有「失败」两个字，看不出是哪个号挂的。
        var lastAccountUid = ""
        var lastAccountNickname = ""
        // 记录最后一次实际尝试的供应商与模型，供日志卡片判定「禁用」标签。
        // 跨供应商转移后 primaryRoute 仍是原始那家，不能用它查禁用状态。
        var lastProviderId = primaryRoute.providerId
        var lastResolvedModel = primaryRoute.model
        // 本次请求试过的所有账号（按顺序、去重）：日志卡片据此打多个账号标签，
        // 否则「所有候选账号都不可用」看不出到底试了哪几个号。
        val attemptedAccountNames = LinkedHashSet<String>()
        // 请求指定的区域 + 最终账号所在区域：界面据此区分「路由 / 故障转移」。
        // 口径是**看区域**，不是看换了几个号（同区域换号仍算路由）。
        val routeRegion = primaryRoute.region.orEmpty()
        var finalAccountRegion = routeRegion
        val failoverCfg = engine.failoverSettings()
        if (engine.verboseLogging()) {
            log("收到请求 /v1/chat/completions：model=$requestedModel stream=$streaming，已解析路由 ${primaryRoute.providerId}/${primaryRoute.model}")
            engine.logVerbose("请求原文", body)
        }

        // 路由一确定就不再变：**没有跨供应商 Failover**。
        // 失败只会在同一个供应商内换号重试（下面的 while 循环）。
        //
        // triedProviders 现在只用于日志（报告请求最终落在了哪家），不再参与选择。
        val triedProviders = LinkedHashSet<String>()
        /** 熔断期间选出的「顶班」账号：只在熔断打开时用一次，用完即清。 */
        var breakerAccountOverride: ProviderAccount? = null
        var currentRoute = primaryRoute

        // ★ 跨供应商故障转移（默认关闭，独立模块）。
        // 这里只准备状态，不改变任何既有分支：开关关闭时 tryCrossProvider() 恒返回 false，
        // 循环行为与改造前逐字节一致。
        val crossProviderTried = LinkedHashSet<String>().apply {
            add(
                io.synapse.core.failover.CrossProviderCandidate(
                    primaryRoute.providerId, primaryRoute.model, primaryRoute.region,
                ).key,
            )
        }
        val crossProviderDecider = io.synapse.core.failover.CrossProviderSwitchDecider(
            config = { engine.failoverSettings().crossProvider },
            // 屏蔽名单兜底：候选配置是落盘的，用户可能在勾选之后才屏蔽某个模型。
            // 只在界面过滤列表不够 —— 这里不过一遍，故障转移照样会打到被屏蔽的模型。
            isBlocked = { candidate -> engine.isCandidateBlocked(candidate.providerId, candidate.model) },
        )
        // ★ 「按模型名自动匹配同名模型」的独立判定器（读内存目录快照，零网络）。
        // 只被下面 tryCrossProvider 的一个分支调用，主循环一行不改。
        val sameModelRouter = io.synapse.core.failover.SameModelAutoRouter(
            catalog = { engine.modelCatalogSnapshot },
        )

        /**
         * 尝试换到另一个供应商：成功则改写 [currentRoute] 并返回 true（循环继续），
         * 否则返回 false（调用方照原样 break，行为不变）。
         *
         * 候选来源**二选一**：`crossProvider.autoMatchSameModel` 打开时按模型名自动找
         * 同名模型（[io.synapse.core.failover.SameModelAutoRouter]），否则走用户手写候选
         * （[io.synapse.core.failover.CrossProviderSwitchDecider]）。两条路共用同一套
         * Trigger 语义，所以「什么算该换家」不会出现两套解释。
         */
        fun tryCrossProvider(trigger: io.synapse.core.failover.CrossProviderSwitchDecider.Trigger): Boolean {
            val crossCfg = engine.failoverSettings().crossProvider
            val verdict = if (crossCfg.autoMatchSameModel) {
                sameModelRouter.decide(
                    config = crossCfg, // 开关检查在判定器内部，这里不重复判、也不漏判
                    trigger = trigger,
                    currentProviderId = currentRoute.providerId,
                    model = currentRoute.model,
                    attempted = crossProviderTried,
                    creditsOf = { candidate -> engine.cachedCreditsOf(candidate.providerId, candidate.region) },
                )
            } else {
                crossProviderDecider.decide(
                    trigger = trigger,
                    attempted = crossProviderTried,
                    creditsOf = { candidate -> engine.cachedCreditsOf(candidate.providerId, candidate.region) },
                )
            } ?: return false
            val candidate = verdict.candidate
            // 候选带着自己的区域（区域型供应商的国内/国外是两条不同候选）：
            // 文案与 Route 都用它，否则跨过去后 region=null 会绕过区域硬约束、整池乱挑。
            val label = routeLabelOf(candidate.providerId, candidate.region)
            log("跨供应商故障转移：${verdict.reason} → 改发 $label/${candidate.model}")
            emitFailoverToast(
                NoticeKind.CROSS_PROVIDER_FAILOVER,
                "当前供应商不可用，已故障转移到「$label/${candidate.model}」",
                "cross-provider|$requestedModel",
            )
            routeErrors.add("${currentRoute.providerId}(${verdict.reason})")
            crossProviderTried += candidate.key
            currentRoute = Route(candidate.providerId, candidate.model, region = candidate.region)
            breakerAccountOverride = null
            return true
        }

        // 循环级许可兜底：异常沿着存盘/日志等调用逃逸出循环时（如加密存储写失败），
        // 各分支的显式 release 来不及执行；Handle.release 幂等，这里重复释放无副作用。
        var pendingGate: io.synapse.core.failover.ConcurrencyGate.Handle? = null

        // 在途请求打点（仅状态展示）：每次上游尝试算一笔，id 记在 activeRequestId，
        // 由 finishActiveRequest 在任意退出路径收尾；置空后重复调用无副作用（幂等）。
        var activeRequestId: String? = null
        fun finishActiveRequest() {
            val id = activeRequestId ?: return
            activeRequestId = null
            engine.activeRequests.finish(id)
        }

        try {
        while (true) {
            val providerId = currentRoute.providerId
            triedProviders.add(providerId)
            lastProviderId = providerId
            val provider = engine.registry.get(providerId) ?: break

            val pMetrics = engine.metricsOf(providerId)
            val resolvedModel = provider.resolveModel(currentRoute.model)
            lastResolvedModel = resolvedModel

            val tried = HashSet<String>()
            var attempt = 0
            // 本轮换号重试是否已经给供应商记过一次失败。
            //
            // ★ 熔断是**供应商级**信号，不是账号级：
            // 从前每次账号级失败都 cb.recordFailure()，于是「3 个号各错 2 次」= 6 次，
            // 直接越过阈值（默认 5）把整家冻住 —— 明明还有健康的号。
            // 现在只在**整轮所有号都试完仍失败**时才计一次，账号级问题靠账号自己的
            // 模型冷却/禁用来表达。
            var providerFailureCounted = false
            var providerLastError = ""
            val maxAttempts = if (failoverCfg.enabled) failoverCfg.retry.maxAttempts else settings.maxRotate.coerceAtLeast(1)

            // 1. 熔断检查：某供应商连续失败达标后，在静默期内直接跳过，避免拖慢整体响应
            val cb = engine.circuitBreakerOf(providerId)
            if (!cb.allowRequest()) {
                // ★ 熔断是「这家整体状态不好」，但它不代表**每个号**都坏了。
                // 主人要求：出现熔断/冷却时，**立即在同供应商下换号继续**。
                // 所以这里先看看是不是个别账号把熔断计数顶上去的：
                // 只要同家还有没试过的号，就让它们顶上继续试。
                val breakerRemainingMs = cb.remainingOpenMs()
                // 熔断时的「还有没有号可换」同样要尊重「跨区域」开关：
                // 开启时可以把另一个区域的号捞进来，关闭时只看本区域。
                val alt = engine.pickAccount(
                    providerId, tried, currentRoute.region,
                    skipEmptyCredits = true, model = resolvedModel,
                    allowCrossRegion = failoverCfg.crossRegionFailover,
                    preferredUid = affinityUid(providerId, currentRoute.region),
                )
                if (alt != null) {
                    breakerAccountOverride = alt
                    log(
                        "供应商 [$providerId] 熔断隔离中（剩余 ${breakerRemainingMs / 1000}s），" +
                            "同家还有可用账号 ${engine.pool.displayNameOf(alt.providerId, alt.uid)}，换号继续",
                    )
                    emitFailoverToast(
                        NoticeKind.CIRCUIT_FAILOVER,
                        "「${routeLabelOf(providerId, currentRoute.region)}」熔断中，" +
                            "已自动换到同家的 ${engine.pool.displayNameOf(alt.providerId, alt.uid)} 继续",
                        "circuit|$providerId|${alt.uid}",
                    )
                    routeErrors.add("$providerId(熔断中，已换同家其它账号继续)")
                } else {
                    // 同家没有别的号能顶了：明确区分「等冷却」还是「换供应商」
                    val waitSec = (breakerRemainingMs / 1000).coerceAtLeast(1)
                    val skipReason = if (breakerRemainingMs > 0)
                        "$providerId(熔断隔离中，约 ${waitSec}s 后恢复)"
                    else
                        "$providerId(熔断隔离中，直接跳过)"
                    log("供应商 [$providerId] 熔断隔离且同家已无其它可用账号，跳过此候选...")
                    routeErrors.add(skipReason)
                    engine.quotaAlerts.emit(
                        QuotaAlert(
                            routeLabelOf(currentRoute.providerId, currentRoute.region),
                            "熔断",
                            requestedModel,
                            if (failoverCfg.crossRegionFailover)
                                "连续失败被熔断，约 ${waitSec}s 后自动恢复；同供应商所有区域的账号都不可用，" +
                                    "建议稍等片刻重试，或改用其它供应商的模型"
                            else
                                "连续失败被熔断，约 ${waitSec}s 后自动恢复；本区域已无其它可用账号" +
                                    "（可在设置里开启「跨区域」使用另一区域的账号），或改用其它供应商的模型",
                        ),
                        QuotaAlert.Level.PROVIDER_CIRCUIT_OPEN,
                    )
                    // 默认仍不换家（会破坏标签语义）：只有用户显式开启跨供应商、
                    // 且候选里还有没试过的，才继续循环；否则照原样结束。
                    if (tryCrossProvider(
                            io.synapse.core.failover.CrossProviderSwitchDecider.Trigger
                                .ProviderCircuitOpen(providerId),
                        )
                    ) {
                        continue
                    }
                    break
                }
            }

            // 1b. 模型级冷却（**按账号**）：某个号刚才撞了「该模型已超限」，
            // 只在那个号上冷却。其它号可能完全正常，所以这里不整家跳过，
            // 而是交给选号逻辑自动换到没被冷却的号。
            //
            // ⚠️ 判定范围必须和选号一致：开启「跨区域」时，本区域号全冷却了
            // 还能跨区继续跑，所以这里也要按**全供应商**统计，否则会出现
            // 「国外只有一个号被冷却 → 整家被判定全冷却 → 连国内号都一起废掉」。
            // 1a. 模型禁用（**跨账号**）：解封后当天仍连续失败 N 次，禁用 24 小时。
            // 禁用期间连账号都不必挑，直接把请求让给故障转移；日志卡片会带「禁用」标签。
            if (engine.isModelBanned(providerId, resolvedModel)) {
                val remainMs = engine.modelBansOf().remainingBanMs(providerId, resolvedModel)
                val hours = (remainMs / (60 * 60 * 1000)).coerceAtLeast(1)
                val skipReason = "$providerId/$resolvedModel(已被禁用，约 ${hours}h 后恢复)"
                log("模型 [$resolvedModel] 在 [$providerId] 处于禁用期，跳过此候选...")
                routeErrors.add(skipReason)
                // 吐司：每次命中都提示，但同一模型 2 分钟内只弹一次
                emitFailoverToast(
                    NoticeKind.BANNED_FAILOVER,
                    "「${routeLabelOf(providerId, currentRoute.region)}/$resolvedModel」已被禁用，" +
                        "已自动走故障转移（约 ${hours}h 后恢复）",
                    "banned|${providerId}|$resolvedModel",
                )
                if (tryCrossProvider(
                        io.synapse.core.failover.CrossProviderSwitchDecider.Trigger
                            .ModelFullyCooling(providerId, resolvedModel, remainMs / 1000),
                    )
                ) {
                    continue
                }
                break
            }

            val coolingUids = engine.modelCooldownOf().coolingAccounts(providerId, resolvedModel)
            val crossRegion = failoverCfg.crossRegionFailover
            val scopeRegion = if (crossRegion) null else currentRoute.region
            val usableCount = engine.usableAccountCount(providerId, resolvedModel, scopeRegion)
            if (usableCount <= 0 && engine.isModelFullyCooling(providerId, resolvedModel, scopeRegion)) {
                // 范围内所有可用账号都在冷却：换号已经无意义，明确告诉用户「等多久 / 换供应商」
                val remainMs = engine.cooldownRemainingMs(providerId, resolvedModel)
                val waitSec = (remainMs / 1000).coerceAtLeast(1)
                val scopeLabel = if (crossRegion) "" else "本区域"
                val skipReason = "$providerId/$resolvedModel(同家${scopeLabel}账号全部冷却中，约 ${waitSec}s 后恢复)"
                log("模型 [$resolvedModel] 在 [$providerId] 的所有可用账号都在冷却，跳过此候选...")
                routeErrors.add(skipReason)
                // 「只提醒一次」：同一模型在本次冷却期内只发一次横幅+常驻通知。
                // 客户端后续继续命中该模型时不再打扰，静默按既定模式走故障转移。
                // 去重键必须在一轮冷却内**恒定**：以前拼了 waitSec（剩余秒数），
                // 每次请求都不同，等于没去重——「只提醒一次」实际失效。
                // 改用「冷却截止时刻」：同一轮冷却里它不变，解封后新一轮自动换新键。
                val cooldownUntil = System.currentTimeMillis() + remainMs
                val cooldownKey = "cooldown|${providerId}|$resolvedModel|$cooldownUntil"
                if (!failoverCfg.cooldownNotifyOnce || cooldownAlerted.add(cooldownKey)) {
                    engine.quotaAlerts.emit(
                        QuotaAlert(
                            routeLabelOf(currentRoute.providerId, currentRoute.region),
                            "全部账号",
                            requestedModel,
                            "该模型在同供应商所有账号上都被限流，约 ${waitSec}s 后自动恢复；" +
                                "也可以改用其它供应商的模型或换一个模型",
                        ),
                        QuotaAlert.Level.MODEL_UNAVAILABLE,
                    )
                }
                emitFailoverToast(
                    NoticeKind.COOLDOWN_FAILOVER,
                    "「${routeLabelOf(providerId, currentRoute.region)}/$resolvedModel」已冷却，" +
                        "已自动走故障转移（约 ${waitSec}s 后恢复）",
                    cooldownKey,
                )
                // 模型级冷却默认也只是「这家暂时不行」，不跨家；
                // 用户开启跨供应商后，才好换到别家同名/同能力的模型
                if (tryCrossProvider(
                        io.synapse.core.failover.CrossProviderSwitchDecider.Trigger
                            .ModelFullyCooling(providerId, resolvedModel, waitSec),
                    )
                ) {
                    continue
                }
                break
            }
            if (coolingUids.isNotEmpty()) {
                log("模型 [$resolvedModel] 在 [$providerId] 有 ${coolingUids.size} 个账号冷却中，本次换用其余账号继续")
            }

            val prepared = withModel(body, resolvedModel)
            val secSettings = engine.securitySettings()
            // 反审核脱敏：仅改写 system 消息内的敏感词（注入零宽空格），完全不触碰 user 输入
            // 可变：上下文/输出上限超限时会被 ContextLimitRetry 收紧后重放
            var attemptBody = engine.sanitizer.sanitizeOpenAiBody(prepared, resolvedModel, secSettings.sanitizeEnabled)

            while (attempt < maxAttempts) {
                attempt++
                // 兜底：上一笔上游尝试若在 continue 路径未显式收尾，这里先结束掉
                finishActiveRequest()
                // 选号与取许可必须在一起做：先选号再取许可的话，两个并发请求会同时选中同一个
                // 空闲账号，后一个只好排队，看起来就是「多账号却在串行」，而且工作线程会被这些
                // 等待占满，并发一多全部请求一起超时。
                // 这里改成：占到一个空闲账号的许可才算选中；它已满载就换下一个空闲账号，
                // 直到该供应商确实没有余量为止 —— 那时才对最后一个候选做一次有界排队。
                var picked: ProviderAccount? = null
                var gateHandleOrNull: io.synapse.core.failover.ConcurrencyGate.Handle? = null
                while (true) {
                    val candidate = engine.pickAccount(
                        currentRoute.providerId, tried, currentRoute.region, skipEmptyCredits = true,
                        model = resolvedModel, allowCrossRegion = failoverCfg.crossRegionFailover,
                        preferredUid = replayUid ?: affinityUid(currentRoute.providerId, currentRoute.region),
                    ) ?: break
                    val handle = engine.concurrencyGate.tryAcquireNow("${currentRoute.providerId}/${candidate.uid}")
                    if (handle != null) {
                        picked = candidate
                        gateHandleOrNull = handle
                        break
                    }
                    // 该账号在途已满：记入已试，换一个空闲账号再挑
                    tried += candidate.uid
                }
                if (picked == null) {
                    // 熔断期间选定的「顶班」账号：本轮直接用它，试过就作废，之后回到正常轮换。
                    // 它也要过闸门，否则熔断兜底路径会绕过并发上限。
                    breakerAccountOverride?.let { alt ->
                        if (alt.uid !in tried) {
                            engine.concurrencyGate.tryAcquireNow("${currentRoute.providerId}/${alt.uid}")?.let { h ->
                                picked = alt
                                gateHandleOrNull = h
                            }
                        }
                    }
                }
                breakerAccountOverride = if (picked != null && picked.uid == breakerAccountOverride?.uid) null else breakerAccountOverride
                if (picked == null) {
                    // 供应商内所有账号都满载（或都已试过）：短暂排队等一个许可（默认 30s），等不到才算并发上限。
                    // 不能像原来那样对每个账号排 120s —— 那会让工作线程被占满，所有请求一起超时。
                    val fallback = engine.pickAccount(
                        currentRoute.providerId, emptySet(), currentRoute.region, model = resolvedModel,
                        allowCrossRegion = failoverCfg.crossRegionFailover,
                        preferredUid = affinityUid(currentRoute.providerId, currentRoute.region),
                    )
                    if (fallback != null) {
                        // 允许继续完成剩余重试配额：清空已试列表再来一轮
                        if (fallback.uid in tried && tried.size < maxAttempts) tried.clear()
                        val h = engine.concurrencyGate.tryAcquire(
                            "${currentRoute.providerId}/${fallback.uid}",
                            failoverCfg.concurrency.queueTimeoutMs,
                        )
                        if (h == null) {
                            concurrencyRejected = true
                            val waitedSecs = failoverCfg.concurrency.queueTimeoutMs / 1000.0
                            providerLastError = "并发已达上限（单账号=${failoverCfg.concurrency.maxPerAccount}，" +
                                "全局=${failoverCfg.concurrency.maxGlobal}，等待 ${waitedSecs}s 超时）"
                            log(
                                "并发闸门拒入场（${currentRoute.providerId}/" +
                                    "${engine.pool.displayNameOf(fallback.providerId, fallback.uid)}）：$providerLastError",
                            )
                            // 不记进 failureKinds：本地闸门满不是上游限流，混进去会让对客错误码
                            // 变成 rate_limit_exceeded「上游限流」，属于归因造假
                            break
                        }
                        picked = fallback
                        gateHandleOrNull = h
                    }
                }
                if (picked == null) {
                    // 真的一个人都选不出来：先看看是不是账号全被停掉了。
                    //
                    // 仅当「本次一次上游请求都没发过」才告警：如果已经试过号、只是重试次数用完，
                    // 那是另一回事（报错里已有上游原因），不应误报成「账号被停用」。
                    if (!attemptedUpstream) {
                        val providerName = routeLabelOf(currentRoute.providerId, currentRoute.region)
                        val avail = engine.accountAvailability(currentRoute.providerId, currentRoute.region)
                        if (avail.allDisabled) {
                            val reason = describeDisabledAccounts(avail)
                            engine.quotaAlerts.emit(
                                QuotaAlert(providerName, "全部账号", requestedModel, reason),
                                QuotaAlert.Level.ALL_ACCOUNTS_DISABLED,
                            )
                            log("[$providerName] 账号全部不可用（$reason）：无法发出请求")
                        }
                    }
                    // 这家选不出人了：用户开启跨供应商时换到候选
                    if (tryCrossProvider(
                            io.synapse.core.failover.CrossProviderSwitchDecider.Trigger
                                .NoUsableAccount(providerId),
                        )
                    ) {
                        continue
                    }
                    break
                }
                tried += picked.uid
                replayUid = null
                lastAccountUid = picked.uid
                lastAccountNickname = engine.pool.displayNameOf(picked.providerId, picked.uid)
                attemptedAccountNames += engine.pool.displayNameOf(picked.providerId, picked.uid)
                // 区域判定必须按**当前这次选号的供应商**取 regionOf：跨供应商转移后
                // currentRoute 已经换家，用主路由那家的 regionOf 解析别家账号会得到错的值
                // （CodeBuddy / Trae 对解析不了的账号会回退成自家默认区域）。
                val pickedRegionAware = engine.registry.get(currentRoute.providerId)
                    as? io.synapse.core.provider.RegionAwareSupport
                if (pickedRegionAware != null) {
                    finalAccountRegion = pickedRegionAware.regionOf(picked) ?: routeRegion
                }

                // 许可已在选号时一并取得（picked 与句柄总是成对赋值）；这里取出非空引用，
                // 下游所有收尾路径直接用 gateHandle.release()
                val gateHandle = gateHandleOrNull ?: break
                pendingGate = gateHandle

                // 单供应商内重试退避：非首次尝试时计算指数退避 + Jitter 抖动休眠，避免冲击上游
                if (attempt > 1 && failoverCfg.enabled && !skipBackoffOnce) {
                    val backoff = failoverCfg.retry.computeBackoffMillis(attempt)
                    if (backoff > 0) {
                        if (engine.verboseLogging()) log("供应商 [$providerId] 执行第 $attempt 次尝试，指数退避休眠 ${backoff}ms...")
                        try { Thread.sleep(backoff) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                }
                skipBackoffOnce = false

                if (engine.verboseLogging()) {
                    log("第 $attempt 次选号（$providerId）：${engine.pool.displayNameOf(picked.providerId, picked.uid)}，发送模型 $resolvedModel")
                    engine.logVerbose("转发内容", attemptBody)
                }

                var account = picked
                val refreshStartedAt = System.currentTimeMillis()
                try {
                    val refreshed = provider.refreshAccount(account, settings.refreshSkewSeconds)
                    if (refreshed != null) {
                        engine.pool.saveAccount(refreshed)
                        account = refreshed
                    }
                } catch (e: Exception) {
                    providerLastError = e.message ?: "刷新凭证失败"
                    cb.recordFailure()
                    pMetrics.record(false, System.currentTimeMillis() - startedAt, "token_refresh_failed")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", "刷新凭证异常：$providerLastError")
                    gateHandle.release()
                    continue
                }

                // 凭证刷新的条件判断若失效（expiresAt 未知），每个请求都会多一次上游往返，
                // 直接体现在首字延迟上；verbose 下单独记出来便于定位
                val refreshMs = System.currentTimeMillis() - refreshStartedAt
                if (refreshMs > 200 && engine.verboseLogging()) {
                    log("凭证刷新耗时（${currentRoute.providerId}/${account.nickname}）：${refreshMs}ms")
                }

                // 账号级限速与节拍抖动：控制同一账号调用频率，规避上游自动化行为特征检测
                val waitedMs = engine.rateLimiter.acquire(
                    currentRoute.providerId,
                    account.uid,
                    secSettings.minIntervalMillis,
                    secSettings.jitterMillis,
                )
                if (waitedMs > 0 && engine.verboseLogging()) {
                    log("账号限速生效（${currentRoute.providerId}/${account.nickname}）：节拍对齐等待 ${waitedMs}ms")
                }

                // 在途请求打点：账号已选定、即将向上游发请求；换号重试/跳家各算一笔，不复用 id
                val activeId = engine.activeRequests.begin(
                    requestedModel,
                    currentRoute.providerId,
                    account.uid,
                    account.nickname,
                    engine.pool.displayNameOf(currentRoute.providerId, account.uid),
                    clientName,
                )
                activeRequestId = activeId

                val attemptStart = System.currentTimeMillis()
                attemptedUpstream = true
                val call: ChatCall = try {
                    provider.openChat(account, attemptBody)
                } catch (e: Exception) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    providerLastError = e.message ?: "上游连接失败"
                    lastHttpStatus = 0
                    cb.recordFailure()
                    pMetrics.record(false, elapsed, "connect_exception")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", "openChat 异常：$providerLastError")
                    finishActiveRequest()
                    gateHandle.release()
                    continue
                }

                // “上游已应答”= 拿到响应头（含建连/握手/上游排队），与首字出站之间的差就是模型的思考时间
                if (engine.verboseLogging()) {
                    log("上游已应答（${currentRoute.providerId}）：${System.currentTimeMillis() - attemptStart}ms")
                }
                engine.activeRequests.update(activeId, ActiveRequest.Phase.UPSTREAM_ANSWERED)

                // 流内业务错误（如 Loomy 的 HTTP 200 + 业务码）
                val failure = call.failure
                if (failure != null) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    call.close()
                    // 客户端问题（模型名/参数不对）不该连累供应商健康度，
                    // 所以先判定 CLIENT 早返回，再决定是否计入熔断与指标。
                    if (failure.kind == ErrorKind.CLIENT) {
                        lastHttpStatus = call.status
                        log("请求被上游拒绝（${currentRoute.providerId}/${account.nickname}）：${failure.message}")
                        if (engine.verboseLogging()) engine.logVerbose("返回原文", call.errorBody)
                        recordCall(
                            newCompletionId(), currentRoute.providerId, requestedModel, account.uid, account.nickname,
                            streaming, CallStatus.FAILED, call.status, null, 0L, failure.message, call.errorBody, body, startedAt,
                            resolvedModel = resolvedModel,
                            clientName = clientName,
                        )
                        finishActiveRequest()
                        gateHandle.release()
                        // 客户端侧被拒：状态码与错误码按真实分类给（不再统一写成 upstream_rejected）
                        val mapped = GatewayErrorMapping.map(listOf(failure.kind), attemptedUpstream = true)
                        return errorResponse(mapped.status, mapped.code, failure.message)
                    }
                    if (failure.kind == ErrorKind.SESSION_DEAD) {
                        engine.pool.disable(currentRoute.providerId, account.uid, failure.message)
                        log("凭证失效，已禁用账号（${currentRoute.providerId}/${account.nickname}）：${failure.message}")
                        emitFailoverToast(
                            NoticeKind.ACCOUNT_DISABLED,
                            "账号 ${engine.pool.displayNameOf(account.providerId, account.uid)} 登录已失效，已自动停用并改用其它账号",
                            "account-disabled|${currentRoute.providerId}|${account.uid}",
                        )
                        // 凭证失效是账号级问题，不代表供应商故障，不计入熔断
                        providerLastError = failure.message
                        accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${failure.message}"
                        failureKinds.add(ErrorKind.SESSION_DEAD)
                        finishActiveRequest()
                        gateHandle.release()
                        break
                    }
                    // 模型级不可用（如 CodeBuddy 429/6004「usage exceeds frequency limit」、
                    // Trae 1005 套餐权益拒绝）：
                    //
                    // **先换号，而不是直接打断用户**。上游的「频率限制」实际是按账号计的，
                    // 同一个模型换另一个号往往立刻能用。所以：
                    // 1. 同家还有没试过的号 → 继续换号（不冷却、不告警）；
                    // 2. 同家都试完了 → 才冷却该模型 + 告警告知用户。
                    if (failure.kind == ErrorKind.MODEL_LIMIT) {
                        // 「解封后当天仍连续失败 3 次 → 禁用 24 小时」。
                        //
                        // 关键在「解封后」：冷却期内的失败不该累计，那只是同一个问题在重复报。
                        // 所以只在**本次并非冷却命中**且该模型当前未被禁用时计数；
                        // 已经处于禁用中的候选在更早的分支就跳过了，不会走到这里。
                        recordModelLimitFailure(currentRoute.providerId, resolvedModel, failoverCfg)
                        // 撞墙的这个号立刻记该模型冷却：选号时会自动跳过它，
                        // 「换号继续」才有依据（否则每轮都会重新挑到同一个号）。
                        // 上游若在错误文案里给了明确重置时刻（如腾讯「将在 … UTC+8 重置」），
                        // 冷却到那一刻；没给就退回配置的默认时长。上限 24h+5min 防离谱时间。
                        val cooldownMs = minOf(
                            maxOf(failoverCfg.modelCooldown.cooldownMs, failure.cooldownMs),
                            MODEL_LIMIT_COOLDOWN_CAP_MS,
                        )
                        engine.modelCooldownOf().markCooling(
                            currentRoute.providerId, account.uid, resolvedModel, cooldownMs,
                        )
                        val hasUntried = engine
                            .pickAccount(currentRoute.providerId, tried, currentRoute.region, model = resolvedModel, allowCrossRegion = failoverCfg.crossRegionFailover) != null
                        if (hasUntried) {
                            log(
                                "模型级限流（${currentRoute.providerId}/${engine.pool.displayNameOf(account.providerId, account.uid)}），" +
                                    "已冷却该号并换同家其它账号重试：${failure.message}",
                            )
                            providerLastError = failure.message
                            accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${failure.message}"
                            lastHttpStatus = call.status
                            failureKinds.add(ErrorKind.MODEL_LIMIT)
                            finishActiveRequest()
                            gateHandle.release()
                            continue
                        }
                        // 同家每个可用号都撞了同一道墙：各号都已经记过冷却（按账号记，
                        // 后续新加的号、恢复的号仍可继续用），这里升级提醒用户
                        // 「该模型这阵子用不了，换模型或换供应商」。
                        val waitSec = (cooldownMs / 1000).coerceAtLeast(1)
                        log("模型级不可用（已试完同家账号），该号冷却 $cooldownMs ms（${currentRoute.providerId}/$resolvedModel）：${failure.message}")
                        engine.quotaAlerts.emit(
                            QuotaAlert(
                                provider.displayName,
                                engine.pool.displayNameOf(account.providerId, account.uid),
                                requestedModel,
                                "同供应商所有账号都被上游限流，约 ${waitSec}s 后自动恢复。${failure.message}",
                            ),
                            QuotaAlert.Level.MODEL_UNAVAILABLE,
                        )
                        providerLastError = failure.message
                        accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${failure.message}"
                        lastHttpStatus = call.status
                        failureKinds.add(ErrorKind.MODEL_LIMIT)
                        finishActiveRequest()
                        gateHandle.release()
                        break
                    }
                    // 到这里才是上游侧错误：计入熔断与健康指标
                    if (!providerFailureCounted) {
                        providerFailureCounted = true
                        cb.recordFailure()
                    }
                    pMetrics.record(false, elapsed, failure.kind.name)
                    providerLastError = failure.message
                    accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${failure.message}"
                    failureKinds.add(failure.kind)
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", call.errorBody)
                    finishActiveRequest()
                    gateHandle.release()
                    continue
                }

                if (call.status == 0) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    val err = call.errorBody.ifEmpty { "连接上游失败（请检查网络连接或代理设置）" }
                    call.close()
                    lastHttpStatus = 0
                    if (!providerFailureCounted) {
                        providerFailureCounted = true
                        cb.recordFailure()
                    }
                    pMetrics.record(false, elapsed, "network_status_0")
                    providerLastError = err
                    accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：$err"
                    failureKinds.add(ErrorKind.NETWORK)
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", err)
                    finishActiveRequest()
                    gateHandle.release()
                    continue
                }

                if (call.status >= 400) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    val error = provider.classify(call.status, call.errorBody)

                    if (engine.verboseLogging()) {
                        log("上游返回 HTTP ${call.status}（$providerId/${account.nickname}）：${error.message}")
                        engine.logVerbose("返回原文", call.errorBody)
                    }
                    call.close()

                    // 错误决策：客户端不可重试错误（400/审核）立即中断返回客户端，不重试不换家
                    val decision = io.synapse.core.failover.ClassifiedError(
                        statusCode = call.status,
                        errorCode = error.kind.name,
                        message = error.message,
                    ).decide()

                    if (error.kind == ErrorKind.CLIENT || decision == io.synapse.core.failover.FailoverDecision.ABORT_IMMEDIATELY) {
                        // 上下文窗口 / 输出上限超限：自动收紧 max_tokens 后同账号重放一次。
                        // 这属于「请求参数需要适配」，不是账号/供应商故障：不换号、不计失败、
                        // 不占重试预算（attempt 回退一位）。每个请求只重放一次。
                        if (!contextCapRetried) {
                            val adjusted = ContextLimitRetry.planChatCap(attemptBody, call.status, call.errorBody)
                            if (adjusted != null) {
                                contextCapRetried = true
                                attemptBody = adjusted
                                tried.remove(account.uid)
                                replayUid = account.uid
                                skipBackoffOnce = true
                                attempt = (attempt - 1).coerceAtLeast(0)
                                log(
                                    "上游报上下文/输出上限超限（${currentRoute.providerId}/$resolvedModel），" +
                                        "已下调 max_tokens 后同账号重试一次：${error.message}",
                                )
                                finishActiveRequest()
                                gateHandle.release()
                                continue
                            }
                        }
                        // 400/模型名错/内容审核：是客户端问题，健康供应商不应被计入失败计数，
                        // 否则连续几个坏请求就会把正常供应商误判进熔断隔离。
                        lastHttpStatus = call.status
                        log("请求被上游拒绝（${currentRoute.providerId}/${account.nickname}）：${error.message}")
                        recordCall(
                            newCompletionId(), currentRoute.providerId, requestedModel, account.uid, account.nickname,
                            streaming, CallStatus.FAILED, call.status, null, 0L, error.message, call.errorBody, body, startedAt,
                            resolvedModel = resolvedModel,
                            clientName = clientName,
                        )
                        finishActiveRequest()
                        gateHandle.release()
                        val mappedAbort = GatewayErrorMapping.map(listOf(error.kind), attemptedUpstream = true)
                        return errorResponse(mappedAbort.status, mappedAbort.code, error.message)
                    }

                    if (error.kind == ErrorKind.SESSION_DEAD || decision == io.synapse.core.failover.FailoverDecision.SWITCH_NEXT_PROVIDER) {
                        if (error.kind == ErrorKind.SESSION_DEAD) {
                            engine.pool.disable(currentRoute.providerId, account.uid, error.message)
                            log("凭证失效，已禁用账号（${currentRoute.providerId}/${account.nickname}）：${error.message}")
                        }
                        providerLastError = error.message
                        accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${error.message}"
                        failureKinds.add(error.kind)
                        // 不可恢复错误：直接退出当前供应商重试，迅速切换下一家候选
                        finishActiveRequest()
                        gateHandle.release()
                        break
                    }

                    // 模型级不可用：同上面的处理——**先换号，全试完才按账号冷却 + 告警**。
                    if (error.kind == ErrorKind.MODEL_LIMIT) {
                        // 同上：撞墙的号立刻单独冷却，再换同家别的号继续。
                        // 错误里带了明确重置时刻就冷却到那一刻，否则用配置的默认时长。
                        val cooldownMs = minOf(
                            maxOf(failoverCfg.modelCooldown.cooldownMs, error.cooldownMs),
                            MODEL_LIMIT_COOLDOWN_CAP_MS,
                        )
                        engine.modelCooldownOf().markCooling(
                            currentRoute.providerId, account.uid, resolvedModel, cooldownMs,
                        )
                        val hasUntried = engine
                            .pickAccount(currentRoute.providerId, tried, currentRoute.region, model = resolvedModel, allowCrossRegion = failoverCfg.crossRegionFailover) != null
                        if (hasUntried) {
                            log(
                                "模型级限流（${currentRoute.providerId}/${engine.pool.displayNameOf(account.providerId, account.uid)}），" +
                                    "已冷却该号并换同家其它账号重试：${error.message}",
                            )
                            providerLastError = error.message
                            accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${error.message}"
                            lastHttpStatus = call.status
                            failureKinds.add(error.kind)
                            finishActiveRequest()
                            gateHandle.release()
                            continue
                        }
                        val waitSec = (cooldownMs / 1000).coerceAtLeast(1)
                        log("模型级不可用（已试完同家账号），各号均已冷却 $cooldownMs ms（${currentRoute.providerId}/$resolvedModel）：${error.message}")
                        // 「解封后当天连续失败 N 次 → 禁用」的**唯一**HTTP 计数点。
                        // 以前在 HTTP 错误分支入口提前计一次、这里又走到同一分支，
                        // 一次 429 会累加 2 次，默认阈值 3 实际 2 次就禁用了。
                        // 现在只在「同家账号全试完、确认整体不可用」时计一次，
                        // 与「先换号、实在不行才认输」的语义一致。
                        recordModelLimitFailure(currentRoute.providerId, resolvedModel, failoverCfg)
                        engine.quotaAlerts.emit(
                            QuotaAlert(
                                provider.displayName,
                                engine.pool.displayNameOf(account.providerId, account.uid),
                                requestedModel,
                                "同供应商所有账号都被上游限流，约 ${waitSec}s 后自动恢复。${error.message}",
                            ),
                            QuotaAlert.Level.MODEL_UNAVAILABLE,
                        )
                        providerLastError = error.message
                        accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${error.message}"
                        lastHttpStatus = call.status
                        failureKinds.add(error.kind)
                        finishActiveRequest()
                        gateHandle.release()
                        break
                    }

                    // 额度/积分耗尽：先告警（震动+通知），并在同一个供应商内继续换号。
                    // 这是主人要的优先级：账号没额度不是「这一家不行」，先跑完同家其它账号，
                    // 真的全都没额度了才升级为「供应商没额度」的强提醒。
                    if (error.kind == ErrorKind.QUOTA) {
                        emitFailoverToast(
                            NoticeKind.QUOTA_FAILOVER,
                            "「${routeLabelOf(currentRoute.providerId, currentRoute.region)}」当前账号额度耗尽，" +
                                "已自动换用其它账号继续",
                            "quota|$providerId|$resolvedModel",
                        )
                        val providerName = provider.displayName
                        val accountName = engine.pool.displayNameOf(account.providerId, account.uid)

                        // 这个号确实空了：立刻把本地记录改成 0，后续选号就不会再白试它。
                        // （池里的额度本来只是旧快照，这次上游亲口说空了，是最权威的一次更新）
                        engine.pool.updateCredits(
                            currentRoute.providerId, account.uid, 0L, known = true,
                            detail = "上游报额度耗尽：${error.message}",
                        )

                        // 判断是否还有「额度已知 > 0」的账号可接：
                        // allowEmptyCreditFallback=false 不跑「已知 0 也捡回来」的补位轮 ——
                        // 否则刚置 0 的号会被补位轮重新选中，这个判断恒为 true，
                        // 「整家没额度」的告警永远升级不上去。
                        val hasCreditAccount = engine.pickAccount(
                            currentRoute.providerId, tried, currentRoute.region, skipEmptyCredits = true,
                            model = resolvedModel,
                            allowCrossRegion = failoverCfg.crossRegionFailover,
                            allowEmptyCreditFallback = false,
                        ) != null
                        // 还有别的号没试过（即使额度也是 0，但没试过）→ 还能再试一把。
                        // 必须带 model：该模型在冷却中的号选号时会跳过，不能算「还能换」，
                        // 否则告警等级会误报成 ACCOUNT_EXHAUSTED。
                        val hasUntriedAccount = engine
                            .pickAccount(
                                currentRoute.providerId, tried, currentRoute.region,
                                model = resolvedModel, allowCrossRegion = failoverCfg.crossRegionFailover,
                            ) != null

                        val continuesInProvider = hasCreditAccount || hasUntriedAccount
                        engine.quotaAlerts.emit(
                            QuotaAlert(providerName, accountName, requestedModel, error.message),
                            if (continuesInProvider) QuotaAlert.Level.ACCOUNT_EXHAUSTED
                            else QuotaAlert.Level.PROVIDER_EXHAUSTED,
                        )
                        log(
                            "[$providerName/$accountName] 额度耗尽（${error.message}）：" +
                                if (continuesInProvider) "自动切到同供应商其它账号继续" else "该供应商已无可用账号",
                        )
                        // 不计熔断：额度不足是账号级问题，换号后同家仍可正常服务
                        providerLastError = error.message
                        accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${error.message}"
                        lastHttpStatus = call.status
                        failureKinds.add(error.kind)
                        finishActiveRequest()
                        gateHandle.release()
                        if (continuesInProvider) continue
                        // 没有别的额度可用账号了：退出本供应商，交给下一家候选（若有）
                        break
                    }

                    // 剩余为上游侧可重试错误（5xx/429/网络/404）：计入熔断与健康指标
                    if (!providerFailureCounted) {
                        providerFailureCounted = true
                        cb.recordFailure()
                    }
                    pMetrics.record(false, elapsed, "http_${call.status}")
                    providerLastError = error.message
                    accountErrors += "${engine.pool.displayNameOf(account.providerId, account.uid)}：${error.message}"
                    lastHttpStatus = call.status
                    failureKinds.add(error.kind)
                    finishActiveRequest()
                    gateHandle.release()
                    continue
                }

                // 客户端要流式但上游只回了非流式结果：包成 SSE 再发
                val aggregated = call.aggregated
                if (aggregated != null && OpenAiSseAggregator.isEmptyCompletion(aggregated)) {
                    val elapsed = System.currentTimeMillis() - attemptStart
                    call.close()
                    if (!providerFailureCounted) {
                        providerFailureCounted = true
                        cb.recordFailure()
                    }
                    pMetrics.record(false, elapsed, "empty_completion")
                    log("${currentRoute.providerId} 返回了零内容回复，已尝试其他账号或供应商")
                    if (engine.verboseLogging()) engine.logVerbose("返回原文", aggregated)
                    providerLastError = "上游返回了空回复"
                    failureKinds.add(ErrorKind.SERVER)
                    finishActiveRequest()
                    gateHandle.release()
                    continue
                }

                // 成功链路：记录熔断器成功与度量指标，模型统一归一化为客户端请求的名称
                cb.recordSuccess()
                engine.modelCooldownOf().clear(currentRoute.providerId, account.uid, resolvedModel)
                // 成功一次说明这个模型其实能用：清掉「连续失败」计数，
                // 否则三次偶发失败（中间夹着成功）也会被误禁用。
                engine.modelBansOf().recordSuccess(currentRoute.providerId, resolvedModel)
                pMetrics.record(true, System.currentTimeMillis() - attemptStart)
                // 跨供应商转移后 providerId 已经是落点那家，模型名也要用落点那家的标签，
                // 否则调用记录里会出现「供应商=字节、模型=腾讯国内/x」的错位。
                val transparentModel = if (currentRoute.providerId != primaryRoute.providerId) {
                    "${routeLabelOf(currentRoute.providerId, currentRoute.region)}/$resolvedModel"
                } else {
                    requestedModel
                }

                if (streaming && aggregated != null) {
                    val sse = OpenAiSseAggregator.completionAsSse(aggregated).byteInputStream(Charsets.UTF_8)
                    // 会话粘性：完整回复已在手里，直接记到该对话名下
                    engine.sessionAffinity.bindDelivered(
                        affinityProbe, currentRoute.providerId, currentRoute.region, account.uid,
                        assistantMessageOf(aggregated),
                    )
                    // 非流式包 SSE：上游响应已读入内存，许可与在途打点在这里一起收尾
                    finishActiveRequest()
                    gateHandle.release()
                    return streamResponse(
                        sse, call, currentRoute.providerId, transparentModel, account.uid, account.nickname,
                        startedAt, body, call.status,
                        attemptedAccounts = attemptedAccountNames.toList(),
                        routeRegion = routeRegion,
                        finalAccountRegion = finalAccountRegion,
                        resolvedModel = resolvedModel,
                        clientName = clientName,
                    )
                }

                if (streaming) {
                    val stream = call.stream
                    if (stream == null) {
                        val elapsed = System.currentTimeMillis() - attemptStart
                        call.close()
                        if (!providerFailureCounted) {
                            providerFailureCounted = true
                            cb.recordFailure()
                        }
                        pMetrics.record(false, elapsed, "stream_null")
                        providerLastError = "上游未返回流"
                        failureKinds.add(ErrorKind.SERVER)
                        finishActiveRequest()
                        gateHandle.release()
                        continue
                    }
                    // 流式透传：在途许可要覆盖整个读流转发阶段，所有权交给 onClosed（流结束后释放），
                    // 先清空 pendingGate 以免循环级 finally 在 return 时提前释放。
                    pendingGate = null
                    // 在途打点的所有权同样交给这条流：首字出站时转 STREAMING，流真正结束时收尾；
                    // 置空 activeRequestId 以免循环级 finally 提前结束它。
                    activeRequestId = null
                    val boundProviderId = currentRoute.providerId
                    val boundRegion = currentRoute.region
                    val boundUid = account.uid
                    return streamResponse(
                        stream, call, currentRoute.providerId, transparentModel, account.uid, account.nickname, startedAt, body, call.status,
                        onFirstChunk = { engine.activeRequests.update(activeId, ActiveRequest.Phase.STREAMING) },
                        onFinished = {
                            gateHandle.release()
                            engine.activeRequests.finish(activeId)
                        },
                        attemptedAccounts = attemptedAccountNames.toList(),
                        routeRegion = routeRegion,
                        finalAccountRegion = finalAccountRegion,
                        resolvedModel = resolvedModel,
                        clientName = clientName,
                        // 会话粘性：流成功结束后按 chunk 还原 assistant 消息，记到该对话名下
                        onSuccessReply = { message ->
                            engine.sessionAffinity.bindDelivered(
                                affinityProbe, boundProviderId, boundRegion, boundUid, message,
                            )
                        },
                    )
                }

                if (aggregated != null) {
                    if (engine.verboseLogging()) {
                        log("上游返回 2xx（$providerId/${account.nickname}，非流式）")
                        engine.logVerbose("返回原文", aggregated)
                    }
                    engine.sessionAffinity.bindDelivered(
                        affinityProbe, currentRoute.providerId, currentRoute.region, account.uid,
                        assistantMessageOf(aggregated),
                    )
                    finishActiveRequest()
                    gateHandle.release()
                    return aggregatedResponse(
                        aggregated, currentRoute.providerId, transparentModel, account.uid, account.nickname,
                        startedAt, body, call.status,
                        routeRegion = routeRegion,
                        finalAccountRegion = finalAccountRegion,
                        attemptedAccounts = attemptedAccountNames.toList(),
                        resolvedModel = resolvedModel,
                        clientName = clientName,
                    )
                }

                call.close()
                providerLastError = "上游返回的内容为空"
                failureKinds.add(ErrorKind.SERVER)
                finishActiveRequest()
                gateHandle.release()
                continue
            }

            val summary = engine.pool.summary(currentRoute.providerId)
            val errDetail = if (providerLastError.isEmpty()) {
                "无可用账号（总数: ${summary.total}，可用: ${summary.usable}，停用: ${summary.disabled}）"
            } else {
                providerLastError
            }
            routeErrors.add("${currentRoute.providerId}($errDetail)")

            // 默认不换家：换家会让「标签只绑定对应供应商」形同虚设，报错也看不出是哪家不行。
            // 用户显式开启跨供应商后，这里才作为最后一层兜底（本家所有账号都试过仍失败）。
            if (tryCrossProvider(
                    io.synapse.core.failover.CrossProviderSwitchDecider.Trigger
                        .UpstreamExhausted(providerId, providerLastError),
                )
            ) {
                continue
            }
            break
        }
        } finally {
            pendingGate?.release()
            // 异常逃逸出循环（如存盘/日志抛错）时兜底收尾，避免在途请求残留
            finishActiveRequest()
        }

        val allErrors = routeErrors.joinToString("；")
        // 有账号被本地并发闸门挡回：如实告诉客户端是并发满了（429），而不是误报 503「没有可用账号」
        // 或 429「上游限流」——两种都会让 agent 端误判根因。
        if (concurrencyRejected && (!attemptedUpstream || failureKinds.isEmpty())) {
            val cfg = failoverCfg.concurrency
            val message = if (allErrors.isEmpty()) {
                "网关并发已满（单账号=${cfg.maxPerAccount}，全局=${cfg.maxGlobal}），请降低并发或稍后重试"
            } else {
                "网关并发已满（单账号=${cfg.maxPerAccount}，全局=${cfg.maxGlobal}）；$allErrors"
            }
            log("返回 429 concurrency_limit：$message")
            return errorResponse(429, "concurrency_limit", message)
        }
        val mappedFailure = GatewayErrorMapping.map(
            kinds = failureKinds,
            attemptedUpstream = attemptedUpstream,
            poolSummary = runCatching {
                val summary = engine.pool.summary(primaryRoute.providerId)
                "总数 ${summary.total}，可用 ${summary.usable}，停用 ${summary.disabled}"
            }.getOrDefault(""),
        )
        // 对客消息 = 「真实主因 + 逐家原因 + 逐账号原因」：
        // agent 端能直接看出是额度、凭证还是网络；主人也能一眼看到**具体哪个账号**撞了墙。
        //
        // 账号明细单独成段：像「该模型在所有候选账号上都不可用」这种主因完全不提账号，
        // 光看这句话根本不知道是哪个号被上游限了。明细里每条都是「账号名：原因」。
        val accountDetail = if (accountErrors.isEmpty()) "" else accountErrors.distinct().joinToString("；")
        val reason = buildString {
            append(if (allErrors.isEmpty()) mappedFailure.headline else "${mappedFailure.headline}；$allErrors")
            if (accountDetail.isNotEmpty()) append("｜涉及账号：$accountDetail")
        }
        if (engine.verboseLogging()) {
            log("全部尝试完毕返回 ${mappedFailure.status}（${mappedFailure.code}）：已试供应商 [${triedProviders.joinToString(", ")}]")
            routeErrors.forEachIndexed { index, error -> log("  原因 ${index + 1}：$error") }
            accountErrors.distinct().forEachIndexed { index, detail -> log("  账号 ${index + 1}：$detail") }
        } else {
            log("全部供应商尝试完毕，返回 ${mappedFailure.status}（${mappedFailure.code}）：$reason")
        }
        // 全部候选耗尽：记一条失败记录，httpStatus 取最后一次上游状态（网络层失败为 0）。
        // 未真正发起过上游请求（如无可用账号）就不记，避免污染调用记录。
        if (attemptedUpstream) {
            recordCall(
                newCompletionId(), primaryRoute.providerId, requestedModel, lastAccountUid, lastAccountNickname,
                streaming, CallStatus.FAILED, lastHttpStatus, null, 0L, reason, "", body, startedAt,
                attemptedAccounts = attemptedAccountNames.toList(),
                finalAccount = lastAccountNickname.ifEmpty { lastAccountUid },
                didFailover = attemptedAccountNames.size > 1,
                clientName = clientName,
                routeRegion = routeRegion,
                finalAccountRegion = finalAccountRegion,
                // 禁用表用的 key 是「providerId | 上游模型名」（见 recordModelLimitFailure），
                // 不能用 requestedModel（带标签，如 腾讯国内/qwen-max）——那个永远查不到，
                // 日志卡片上的「禁用」标签会永远不显示。
                modelBanned = engine.isModelBanned(lastProviderId, lastResolvedModel) ||
                    engine.isModelBanned(primaryRoute.providerId, primaryRoute.model),
                resolvedModel = lastResolvedModel,
            )
        }
        return errorResponse(mappedFailure.status, mappedFailure.code, reason)
    }

    // ------------------------------------------------------------------ 响应

    /**
     * 流式：逐行透传上游已转好的 OpenAI SSE，同时抽取 usage 用于记录。
     * [onFirstChunk] 在首个 `data:` 行出站时回调一次（用于标记「开始输出」等阶段），
     * [onFinished] 在流结束后回调一次（包括客户端断开导致的关闭）。
     */
    private fun streamResponse(
        stream: InputStream,
        call: ChatCall,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        startedAt: Long,
        requestBody: String,
        httpStatus: Int,
        onFirstChunk: () -> Unit = {},
        onFinished: () -> Unit = {},
        // 本次请求试过的所有账号
        attemptedAccounts: List<String> = emptyList(),
        // 区域信息：界面据 routeRegion != finalAccountRegion 判定「故障转移」
        routeRegion: String = "",
        finalAccountRegion: String = "",
        // 上游实际收到的模型名（剥掉标签后）；与请求名不同时界面才单独说一句
        resolvedModel: String = "",
        /** 下游客户端标识（UA 解析结果）。 */
        clientName: String = "",
        /** 流成功结束时回调：按 chunk 还原的 assistant 消息（会话粘性绑定用）。 */
        onSuccessReply: ((JsonObject) -> Unit)? = null,
    ): NanoHTTPD.Response {
        val id = newCompletionId()
        // 转发结果快照：由 produce 在结束时写入。header 写出失败时 produce 不执行，
        // onClosed 仍要据此释放并发许可并写一条失败记录（快照为 null 即「没进转发」）。
        var snapshot: RecordedSnapshot? = null
        return SseResponse(
            engine.schedulerExecutor(),
            onClosed = {
                onFinished()
                val result = snapshot
                if (result == null) {
                    recordCall(
                        id, providerId, model, uid, nickname, true,
                        CallStatus.FAILED, httpStatus, null, 0L, "连接在响应开始前中断", "", requestBody, startedAt,
                    finalAccount = engine.pool.displayNameOf(providerId, uid).ifEmpty { nickname.ifEmpty { uid } },
                    attemptedAccounts = attemptedAccounts,
                    didFailover = attemptedAccounts.size > 1,
                    routeRegion = routeRegion,
                    finalAccountRegion = finalAccountRegion,
                    resolvedModel = resolvedModel,
                    clientName = clientName,
                )
                } else {
                    recordCall(
                        id, providerId, model, uid, nickname, true,
                        result.status, httpStatus, result.usage, result.pointsConsumed,
                        result.failure, result.response, requestBody, startedAt, result.raw,
                        // 流式成功也要带上换号轨迹：否则界面永远显示「路由」，
                        // 明明中途换过号也看不出来。
                        finalAccount = engine.pool.displayNameOf(providerId, uid).ifEmpty { nickname.ifEmpty { uid } },
                        attemptedAccounts = attemptedAccounts,
                        didFailover = attemptedAccounts.size > 1,
                        routeRegion = routeRegion,
                        finalAccountRegion = finalAccountRegion,
                        resolvedModel = resolvedModel,
                        clientName = clientName,
                    )
                }
            },
        ) { writer ->
            // 边收边截：摘要只留前 CallLogStore.MAX_SUMMARY_CHARS 字符（进加密存储）；完整原文由
            // CappedStringBuilder 全量统计后另行溢出存盘（见 recordCall），不留在堆里。
            // 上限设为溢出单字段上限：正文远超它时多出的尾部不再保留。
            val collected = CappedStringBuilder(CallLogStore.MAX_SPILL_CHARS)
            val rawLines = CappedStringBuilder(CallLogStore.MAX_SPILL_CHARS)
            // 按 OpenAI chunk 还原 assistant 的 tool_calls（会话粘性用）：index → 累积器
            val streamToolCalls = java.util.TreeMap<Int, ToolCallAccumulator>()
            var usage: JsonObject? = null
            var pointsConsumed = 0L
            var status = CallStatus.SUCCESS
            var failure = ""
            var sawData = false
            var firstChunkLogged = false
            var sawPayload = false
            // 上游是否已自己给出 [DONE]：正常结束但没给时要补一个，否则客户端只看到截断流
            var sawDone = false
            // 网关自身转发异常（非客户端断开）：需补一个错误帧 + [DONE]，
            // 否则客户端只看到一条没有 [DONE] 的截断流，会误判为网络异常。
            var gatewayError = false
            // 每个非空行即时写出（输出仍是「每行补 \n\n」的规范帧）。
            // 曾把同一事件的多行攒到 8KB 再 flush 以减少小包，但那会让不发空行分隔的上游
            // 迟迟不出首字（客户端要等积满 8KB）——首字延迟优先级高于节省小包。
            val batch = StringBuilder(1024)
            try {
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        // 先把行原样透传，再看一眼统计：解析绝不能影响转发。
                        // 上游 chunk 里 `"usage": null` 这类字段用 Gson 裸转换是会抛异常的，
                        // 一旦抛在转发循环里，整条流就断了，客户端只看到「连接断开」。
                        // 输出恒为规范帧：跳过上游的空行，每个非空行统一补 \n\n 结尾，
                        // 否则严格解析器会把整条流当成一个没结束的事件，客户端收到空回复。
                        if (line.isBlank()) {
                            flushBatch(batch, writer)
                            continue
                        }
                        if (line.startsWith("data:")) {
                            sawData = true
                            if (line.removePrefix("data:").trim() == "[DONE]") sawDone = true
                        }
                        rawLines.append(line + "\n")
                        batch.append(line).append("\n\n")
                        flushBatch(batch, writer)
                        if (!firstChunkLogged && line.startsWith("data:")) {
                            firstChunkLogged = true
                            log("首字出站（$providerId/$model）：${System.currentTimeMillis() - startedAt}ms")
                            onFirstChunk()
                        }
                        val chunk = runCatching { parseChunk(line) }.getOrNull() ?: continue
                        chunk.usage?.let { usage = it }
                        if (chunk.pointsConsumed > 0) pointsConsumed = chunk.pointsConsumed
                        if (chunk.hasPayload) sawPayload = true
                        chunk.delta?.let { delta ->
                            delta.arrayOrNull("tool_calls")?.let { pieces ->
                                for (pi in 0 until pieces.size()) {
                                    val piece = pieces.get(pi).asObjectOrNull() ?: continue
                                    val index = piece.get("index")?.takeIf { it.isJsonPrimitive }
                                        ?.let { runCatching { it.asInt }.getOrNull() } ?: pi
                                    val acc = streamToolCalls.getOrPut(index) { ToolCallAccumulator() }
                                    piece.stringOrNull("id")?.takeIf { it.isNotEmpty() }?.let {
                                        acc.id.setLength(0)
                                        acc.id.append(it)
                                    }
                                    piece.objOrNull("function")?.let { function ->
                                        function.stringOrNull("name")?.takeIf { it.isNotEmpty() }?.let {
                                            acc.name.setLength(0)
                                            acc.name.append(it)
                                        }
                                        function.stringOrNull("arguments")?.let { acc.arguments.append(it) }
                                    }
                                }
                            }
                        }
                        chunk.error?.let {
                            status = CallStatus.FAILED
                            failure = it
                        }
                        collected.append(chunk.content)
                    }
                    // 上游没以空行收尾时的尾批
                    flushBatch(batch, writer)
                }
            } catch (e: IOException) {
                // 客户端中途断开是最常见原因，不算账号故障。
                // 但读上游超时/被上游重置也走这里：若不发终止帧，客户端只能一直等到
                // 它自己的超时（表现为「没有响应」）。所以尽最大努力补一个错误帧 +
                // [DONE]；若其实是客户端已断开，写入会失败并被忽略。
                status = CallStatus.ABORTED
                failure = e.message ?: "连接中断"
                runCatching {
                    writer.write("data: " + OpenAiApi.errorBody("upstream_interrupted", failure) + "\n\n")
                    writer.write(SSE_DONE)
                }
            } catch (e: Exception) {
                // 网关自己处理流出错：不能混进「客户端断开」里，否则线上完全看不到根因
                status = CallStatus.FAILED
                gatewayError = true
                failure = "网关转发流出错：${e.message}"
                engine.logError("转发 $providerId 的流失败：$e")
            } finally {
                // 上游一条 data 都没给：不能静默结束，否则客户端只看到「输出完成却空」
                if (status == CallStatus.SUCCESS && !sawData) {
                    status = CallStatus.FAILED
                    failure = "上游流式响应没有任何数据"
                    engine.logError("$providerId 的流式响应没有任何 data 行，已向客户端报错")
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("upstream_empty", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (status == CallStatus.SUCCESS && sawData && !sawPayload) {
                    // 有 data 行但全是元数据（role/finish/usage），零实际内容：同样不能算成功
                    status = CallStatus.FAILED
                    failure = "上游流式响应没有任何内容"
                    engine.logError("$providerId 的流式响应零内容，已向客户端报错")
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("upstream_empty", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (gatewayError) {
                    // 网关转发异常：补错误帧 + [DONE]，让客户端看到可解析的结束信号而不是截断流
                    runCatching {
                        writer.write("data: " + OpenAiApi.errorBody("internal_error", failure) + "\n\n")
                        writer.write(SSE_DONE)
                    }
                } else if (status == CallStatus.SUCCESS && !sawDone) {
                    // 上游正常结束（EOF）但没发 [DONE]：原样透传类供应商常见。
                    // 走到这里说明 sawData/sawPayload 均已满足（前两个分支已排除），
                    // 补一个结束标记，避免客户端把截断流误判为网络异常。本链保证最多补一次。
                    runCatching { writer.write(SSE_DONE) }
                }
                call.close()
                runCatching { onFinished() }
                if (status == CallStatus.SUCCESS) {
                    // 成功了就说明这个号额度不可能是 0（可能之前被误标、或额度已重置）。
                    // 先摘掉「额度耗尽」标记，再做常规补刷；否则万一补刷失败，
                    // 这个号会一直停在 0、一直被选号跳过。
                    engine.pool.clearExhaustedMark(providerId, uid)
                    engine.refreshCreditsSoon(providerId, uid)
                    // 会话粘性：流成功结束才记绑定（中途失败/截断的流不算成功交付）
                    onSuccessReply?.let { callback ->
                        val message = assistantMessageOfStream(collected.content(), streamToolCalls.values)
                        runCatching { callback(message) }
                    }
                }
                if (engine.verboseLogging()) {
                    log("流式转发结束（$providerId/$model）：$status，耗时 ${System.currentTimeMillis() - startedAt}ms" +
                        if (failure.isNotEmpty()) "，失败：$failure" else "")
                    engine.logVerbose("返回原文", rawLines.content())
                }
                // 快照交给 onClosed 统一写记录：send 的 finally 无论 produce 是否执行都会跑。
                snapshot = RecordedSnapshot(status, usage, pointsConsumed, failure, collected.content(), rawLines.content())
            }
        }
    }

    /** 流式转发结束时供 onClosed 写调用记录的结果快照。 */
    private data class RecordedSnapshot(
        val status: CallStatus,
        val usage: JsonObject?,
        val pointsConsumed: Long,
        val failure: String,
        val response: String,
        val raw: String,
    )

    /** 把累积的 SSE 行批量写出；非空则写出并清空缓冲，返回是否有内容。 */
    private fun flushBatch(batch: StringBuilder, writer: ChunkWriter): Boolean {
        if (batch.isEmpty()) return false
        writer.write(batch.toString())
        batch.setLength(0)
        return true
    }

    /** 非流式：provider 已聚合完毕，直接返回其 completion。 */
    private fun aggregatedResponse(
        aggregated: String,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        startedAt: Long,
        requestBody: String,
        httpStatus: Int,
        routeRegion: String = "",
        finalAccountRegion: String = "",
        attemptedAccounts: List<String> = emptyList(),
        // 上游实际收到的模型名（剥掉标签后）
        resolvedModel: String = "",
        /** 下游客户端标识（UA 解析结果）。 */
        clientName: String = "",
    ): NanoHTTPD.Response {
        val payload = runCatching { JsonParser.parseString(aggregated).asJsonObject }.getOrNull()
        // 对调用方透明：将响应中的 model 归一化为客户端请求的逻辑模型
        if (payload != null && model.isNotEmpty()) {
            payload.addProperty("model", model)
        }
        val normalized = payload?.toString() ?: aggregated
        val usage = payload?.objOrNull("usage")
        val content = payload?.arrayOrNull("choices")?.firstOrNull()
            ?.takeIf { it.isJsonObject }?.asJsonObject
            ?.objOrNull("message")?.get("content")?.asString.orEmpty()
        recordCall(
            newCompletionId(), providerId, model, uid, nickname, false,
            CallStatus.SUCCESS, httpStatus, usage, pointsConsumedOf(payload ?: JsonObject(), usage), "", content, requestBody, startedAt, normalized,
            finalAccount = engine.pool.displayNameOf(providerId, uid).ifEmpty { nickname.ifEmpty { uid } },
            attemptedAccounts = attemptedAccounts,
            routeRegion = routeRegion,
            finalAccountRegion = finalAccountRegion,
            resolvedModel = resolvedModel,
            clientName = clientName,
        )
        // 同上：对话成功即证明有额度，先摘掉可能残留的「额度耗尽」标记
        engine.pool.clearExhaustedMark(providerId, uid)
        engine.refreshCreditsSoon(providerId, uid)
        return json(200, normalized)
    }

    private fun authorize(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val query = session.queryParameterString.orEmpty()
        val callbackUrl = "http://127.0.0.1:${engine.settings().port}/authorize" +
            if (query.isEmpty()) "" else "?$query"
        val result = engine.completeWebLogin(TRAE_PROVIDER_ID, callbackUrl)
        val html = if (result.ok) {
            callbackPage("登录成功", "账号 ${result.nickname.ifEmpty { result.uid }} 已添加，可关闭本页面。")
        } else {
            callbackPage("登录失败", result.error)
        }
        return NanoHTTPD.newFixedLengthResponse(SimpleStatus(200, "OK"), "text/html; charset=utf-8", html)
    }

    // ------------------------------------------------------------------ 工具

    private fun isLocalhost(session: NanoHTTPD.IHTTPSession): Boolean {
        val remoteIp = session.remoteIpAddress ?: ""
        return remoteIp == "127.0.0.1" || remoteIp == "::1" || remoteIp == "localhost"
    }

    private fun authorized(session: NanoHTTPD.IHTTPSession): Boolean {
        // 本地回环地址发起额度/探活查询免 Key，方便本地 Dashboard 面板脚本在非对话时也能常驻刷新
        val uri = session.uri.trimEnd('/').ifEmpty { "/" }
        if (isLocalhost(session) && (
                uri == "/v1/credits" || uri == "/credits" || uri == "/v1/v1/credits" || uri == "/healthz" ||
                    uri == "/v1/dashboard/billing/subscription" || uri == "/dashboard/billing/subscription" ||
                    uri == "/v1/dashboard/billing/credit_grants" || uri == "/dashboard/billing/credit_grants"
                )
        ) {
            return true
        }
        val settings = engine.settings()
        if (settings.allowNoKey) return true
        val expected = settings.apiKey
        if (expected.isEmpty()) return false

        val authHeader = session.headers["authorization"]
        val googKeyHeader = session.headers["x-goog-api-key"]
        val queryKey = session.parms["key"]

        val token = when {
            authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true) -> authHeader.substring(7).trim()
            authHeader != null -> authHeader.trim()
            googKeyHeader != null -> googKeyHeader.trim()
            queryKey != null -> queryKey.trim()
            else -> return false
        }
        return MessageDigest.isEqual(
            token.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun unauthorized(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        drainBody(session)
        val settings = engine.settings()
        val message = if (settings.apiKey.isEmpty()) {
            "网关已关闭「无 Key 调用」但尚未设置 API Key，请先在 App 里设置"
        } else {
            "缺少或错误的 API Key"
        }
        return errorResponse(401, "invalid_api_key", message)
    }

    /**
     * 读取请求体。
     *
     * NanoHTTPD 自身不处理 `Transfer-Encoding: chunked` 的请求体，如果按「读到 EOF」去读会一直
     * 阻塞到连接关闭，所以这里自己解分块帧。
     */
    /**
     * 读取请求体。
     *
     * NanoHTTPD 自身不处理 `Transfer-Encoding: chunked` 的请求体，如果按「读到 EOF」去读会一直
     * 阻塞到连接关闭，所以这里自己解分块帧。
     *
     * @param limit 单条上限（字节）；`<= 0`（[GatewaySettings.UNLIMITED_BODY_BYTES]）表示
     *   **完全不限**——限流开关关闭时的默认行为。此时仍会持续读到 Content-Length 声明结束，
     *   超大请求的全部字节都会进内存（可能 OOM，这是用户选择放任的代价）。
     */
    private fun readBody(
        session: NanoHTTPD.IHTTPSession,
        limit: Int = GatewaySettings.UNLIMITED_BODY_BYTES,
    ): Pair<String, BodyReadResult> {
        val input: InputStream = session.inputStream
        val out = ByteArrayOutputStream()
        val transferEncoding = session.headers["transfer-encoding"].orEmpty()
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L

        val result = when {
            transferEncoding.contains("chunked", ignoreCase = true) -> readChunked(input, out, limit)
            declared > 0 -> readExactly(input, out, declared, limit)
            else -> BodyReadResult.COMPLETE
        }
        // Gson 不接受 UTF-8 BOM，客户端带上时合法 JSON 会被误判
        return out.toString("UTF-8").removePrefix("\uFEFF") to result
    }

    /** 把请求体读掉但不使用，避免 keep-alive 连接上的残留 body 污染下一个请求。 */
    private fun drainBody(session: NanoHTTPD.IHTTPSession) {
        val input: InputStream = session.inputStream
        val sink = ByteArrayOutputStream()
        val transferEncoding = session.headers["transfer-encoding"].orEmpty()
        val declared = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
        try {
            // 丢弃路径不需要保留任何字节，但仍然要读干净：声明不限时也照读，
            // 保证 keep-alive 连接上不留残留（残留会被下一个请求当成请求行）。
            val limit = engine.settings().effectiveBodyLimitBytes()
            when {
                transferEncoding.contains("chunked", ignoreCase = true) -> readChunked(input, sink, limit, keep = false)
                declared > 0 -> readExactly(input, sink, declared, limit, keep = false)
            }
        } catch (_: IOException) {}
    }

    /**
     * 按 Content-Length 精确读满 [length] 字节。
     *
     * @param limit `<= 0` 表示不限；否则超限后**继续读但丢弃**，把声明范围内的字节消费完，
     *   避免残留污染 keep-alive 上的下一个请求。
     * @param keep false 时一律丢弃（仅用于把请求体读干净的场景），不占内存。
     */
    private fun readExactly(
        input: InputStream,
        out: ByteArrayOutputStream,
        length: Long,
        limit: Int,
        keep: Boolean = true,
    ): BodyReadResult {
        val buffer = ByteArray(8192)
        var remaining = length
        var discarded = false
        val unlimited = limit <= 0
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.INCOMPLETE
            if (!keep) {
                // 丢弃模式：一个字节都不写，内存恒定
            } else if (unlimited || out.size() < limit) {
                out.write(buffer, 0, read)
            } else {
                discarded = true
            }
            remaining -= read
        }
        return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.COMPLETE
    }

    /**
     * 解 `大小\r\n数据\r\n` 直到 0 号结束块。
     *
     * @param limit `<= 0` 表示不限。
     * @param keep false 时一律丢弃（读干净用），不占内存。
     */
    private fun readChunked(
        input: InputStream,
        out: ByteArrayOutputStream,
        limit: Int,
        keep: Boolean = true,
    ): BodyReadResult {
        val buffer = ByteArray(8192)
        var discarded = false
        val unlimited = limit <= 0
        while (true) {
            val header = readAsciiLine(input) ?: return BodyReadResult.INCOMPLETE
            // 允许 `1a;ext=1` 这种带扩展的块头
            val size = header.substringBefore(';').trim().toIntOrNull(16) ?: return BodyReadResult.INCOMPLETE
            if (size <= 0) return if (discarded) BodyReadResult.OVER_LIMIT else BodyReadResult.COMPLETE
            var remaining = size
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) return BodyReadResult.INCOMPLETE
                if (!keep) {
                    // 丢弃模式
                } else if (unlimited || out.size() < limit) {
                    out.write(buffer, 0, read)
                } else {
                    discarded = true
                }
                remaining -= read
            }
            readAsciiLine(input)
        }
    }

    private enum class BodyReadResult { COMPLETE, INCOMPLETE, OVER_LIMIT }

    /** 非法请求体的诊断现场：摘要行含关键 header；详细日志开启时另分段记录完整原文。 */
    private fun logInvalidBody(session: NanoHTTPD.IHTTPSession, body: String, reason: String) {
        val headers = listOf("content-length", "transfer-encoding", "content-type", "content-encoding", "connection")
            .mapNotNull { key -> session.headers[key]?.let { "$key=$it" } }
            .joinToString(" ")
        log("请求体异常（$reason）：$headers 已收 ${body.length} 字符，前 256 字节=${body.take(256).escapeControl()}")
        engine.logVerbose("请求原文（$reason）", body)
    }

    private fun String.escapeControl(): String = buildString {
        for (ch in this@escapeControl) {
            when {
                ch.code in 0x20..0x7e -> append(ch)
                ch.code < 0x20 || ch.code == 0x7f -> append("\\x").append(ch.code.toString(16))
                else -> append(ch)
            }
        }
    }

    /** 逐字节读一行（不能预读，否则会把后续块数据吞掉）。 */
    private fun readAsciiLine(input: InputStream): String? {
        val line = StringBuilder(128)
        while (line.length <= 1024) {
            val byte = input.read()
            if (byte < 0) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
        return null
    }

    /**
     * 从一行 SSE 里取统计信息。纯旁路：解析失败返回 null 即可，转发已经先做完了。
     *
     * ## C3 性能
     *
     * 以前**每个 chunk**都做一次 `JsonParser.parseString`——长输出（几千个文本 chunk）
     * 时这是每请求最重的 CPU 活，而绝大多数 chunk 只是一句 content，解析出来的
     * JsonObject 里 99% 的字段都不需要。
     *
     * 现在分两级：
     * 1. 纯文本 chunk（不含任何结构关键字）走 [parseTextOnlyChunk]，只做一次
     *    `indexOf("\"content\"")` 的字符串切片，完全不建 JsonObject；
     * 2. 含 usage / points / error / tool_calls / images / reasoning_content 的帧才解析 JSON。
     *
     * 「纯文本」判定用 `structureMarker` 预检：只要 payload 里没有这些关键字，
     * 就说明这一帧不可能带 usage/积分/错误/工具调用，跳过解析是安全的。
     */
    private fun parseChunk(line: String): ChunkInfo? {
        if (!line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        val needsStructure = STRUCTURE_MARKERS.any { payload.contains(it) }
        if (!needsStructure) return parseTextOnlyChunk(payload)
        val obj = JsonParser.parseString(payload).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val delta = obj.arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()?.objOrNull("delta")
        val usage = obj.objOrNull("usage")
        val content = delta?.stringOrNull("content").orEmpty()
        // 有实际负载才算「有内容」：纯 role/finish chunk 不算，
        // 否则上游只回元数据时会被当成成功的空回复。
        // images 也算负载：图像型号可能只回图不回文本，漏了它会把纯图响应判成空并报错。
        val hasPayload = content.isNotEmpty() ||
            delta?.has("tool_calls") == true ||
            delta?.has("images") == true ||
            !delta?.stringOrNull("reasoning_content").isNullOrEmpty()
        return ChunkInfo(
            usage = usage,
            error = obj.objOrNull("error")?.stringOrNull("message"),
            content = content,
            hasPayload = hasPayload,
            // 绝大多数 chunk 不带积分字段：字符串预检跳过十几次 JSON 查找
            pointsConsumed = if (payload.contains("points")) pointsConsumedOf(obj, usage) else 0L,
            delta = delta,
        )
    }

    private data class ChunkInfo(
        val usage: JsonObject?,
        val error: String?,
        val content: String,
        val hasPayload: Boolean,
        val pointsConsumed: Long,
        /** 原始 delta（会话粘性还原 tool_calls 用）；纯文本轻量解析路径为 null。 */
        val delta: JsonObject? = null,
    )

    /** 流式 chunk 里的 tool_call 分片累积器（会话粘性还原 assistant 消息用）。 */
    private class ToolCallAccumulator {
        val id = StringBuilder()
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    /** 非流式 completion JSON 里的 assistant 消息（取不到返回 null）。 */
    private fun assistantMessageOf(completion: String): JsonObject? = runCatching {
        JsonParser.parseString(completion).asJsonObject
            .arrayOrNull("choices")?.firstOrNull()?.asObjectOrNull()
            ?.objOrNull("message")
    }.getOrNull()

    /** 按 chunk 还原的 assistant 消息（流式用）：content + tool_calls。 */
    private fun assistantMessageOfStream(
        content: String,
        calls: Collection<ToolCallAccumulator>,
    ): JsonObject {
        val message = JsonObject().apply {
            addProperty("role", "assistant")
            addProperty("content", content)
        }
        val array = JsonArray()
        for (acc in calls) {
            if (acc.id.isEmpty()) continue
            array.add(
                JsonObject().apply {
                    addProperty("id", acc.id.toString())
                    addProperty("type", "function")
                    add("function", JsonObject().apply {
                        addProperty("name", acc.name.toString())
                        addProperty("arguments", acc.arguments.toString())
                    })
                },
            )
        }
        if (array.size() > 0) message.add("tool_calls", array)
        return message
    }

    /**
     * 纯文本帧的轻量解析：不建 JsonObject，直接从 `"content":"..."` 里抠出文本。
     *
     * 转义处理交给 Gson 的 JsonPrimitive 解析单值（比解析整个对象便宜得多）；
     * 解析不出来就返回 null，调用方按「没有内容」处理——转发早已完成，不影响客户端。
     */
    private fun parseTextOnlyChunk(payload: String): ChunkInfo? {
        val key = "\"content\""
        val at = payload.indexOf(key)
        if (at < 0) return null
        val colon = payload.indexOf(':', at + key.length)
        if (colon < 0) return null
        var i = colon + 1
        while (i < payload.length && payload[i].isWhitespace()) i++
        if (i >= payload.length || payload[i] != '"') return null
        val sb = StringBuilder()
        i++
        while (i < payload.length) {
            val ch = payload[i]
            if (ch == '\\' && i + 1 < payload.length) {
                val next = payload[i + 1]
                when (next) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'u' -> {
                        // 极少见的 unicode 转义：交给 Gson 解这一段，避免自己实现 \uXXXX
                        if (i + 5 < payload.length) {
                            val hex = payload.substring(i + 2, i + 6)
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 6
                            continue
                        }
                    }
                    else -> sb.append(next)
                }
                i += 2
                continue
            }
            if (ch == '"') break
            sb.append(ch)
            i++
        }
        val text = sb.toString()
        if (text.isEmpty()) return null
        return ChunkInfo(
            usage = null,
            error = null,
            content = text,
            hasPayload = true,
            pointsConsumed = 0L,
        )
    }

    /** 出现这些关键字的帧才需要完整 JSON 解析。 */
    private val STRUCTURE_MARKERS = listOf(
        "\"usage\"", "\"points", "\"error\"", "\"tool_calls\"",
        "\"images\"", "\"reasoning_content\"", "\"finish_reason\"",
    )

    /**
     * 从 usage 里取「命中前缀缓存的输入 token」。
     *
     * 三家口径都认（先 OpenAI，再 DeepSeek/腾讯系的平铺字段，最后 Anthropic 风格）：
     * - OpenAI：`prompt_tokens_details.cached_tokens`（Gemini 路径由 [OpenAiGemini] 映射过来）
     * - DeepSeek / Hunyuan：`prompt_cache_hit_tokens`
     * - Anthropic：`cache_read_input_tokens`
     * 上游没报就是 0（不估算）。
     */
    internal fun cachedTokensOf(usage: JsonObject?): Long {
        val obj = usage ?: return 0L
        for (key in listOf("prompt_cache_hit_tokens", "cache_read_input_tokens")) {
            obj.get(key)?.takeIf { it.isJsonPrimitive }?.asLong?.let { if (it > 0) return it }
        }
        return obj.objOrNull("prompt_tokens_details")?.longOrNull("cached_tokens")?.coerceAtLeast(0L) ?: 0L
    }

    /**
     * 从流 chunk 里取「本次积分消耗」；字段清单照官方 Web 客户端的 turnPoints 解析
     * （顶层与 usage 里的 points_consumed / cost_points / consumed_points / points / total_points，
     * 先字段后来源，取第一个可解析的）。其余供应商无此字段，返回 0。
     */
    internal fun pointsConsumedOf(chunk: JsonObject, usage: JsonObject?): Long {
        for (key in listOf("points_consumed", "cost_points", "consumed_points", "points", "total_points")) {
            for (source in listOfNotNull(chunk, usage)) {
                val v = source.get(key) ?: continue
                if (v.isJsonNull) continue
                val n = runCatching { v.asLong }.getOrNull() ?: continue
                return n
            }
        }
        return 0L
    }

    private fun withModel(body: String, model: String): String {
        if (model.isEmpty()) return body
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return body
        obj.addProperty("model", model)
        return obj.toString()
    }

    private fun json(status: Int, body: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(SimpleStatus(status, statusText(status)), "application/json; charset=utf-8", body)

    private fun errorResponse(status: Int, code: String, message: String): NanoHTTPD.Response =
        json(status, OpenAiApi.errorBody(code, message)).apply {
            // 错误响应一律关闭连接：请求体的消费状态未知时，残留字节会污染 keep-alive 连接
            addHeader("Connection", "close")
        }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    /**
     * 供应商的对外标签名（带区域后缀），用于告警文案。
     *
     * 直接复用路由层那套生成逻辑，保证横幅里看到的名字和客户端里写的标签一致：
     * 「腾讯国内」「字节国外」「谷歌」「mysite」……
     */
    private fun routeLabelOf(providerId: String, region: String?): String =
        runCatching { engine.routeLabel(providerId, region) }.getOrDefault(providerId)

    /** 把「账号全停用」的成因翻译成一句人话。 */
    private fun describeDisabledAccounts(avail: AccountPool.Availability): String = when {
        avail.deadCredential > 0 && avail.offByUser > 0 ->
            "共 ${avail.total} 个账号：${avail.deadCredential} 个凭证失效（需重新登录），${avail.offByUser} 个被手动停用（去启用）"
        avail.deadCredential > 0 ->
            "共 ${avail.total} 个账号，凭证均已失效，需要重新登录"
        else ->
            "共 ${avail.total} 个账号，全部被手动停用，去「供应商」页启用即可恢复"
    }

    /**
     * 从请求头 User-Agent 解析下游客户端标识。
     *
     * 网关只有一个 API Key，没法像多 Key 那样按 Key 命名区分调用方，
     * 所以「谁在打网关」只能从 UA 认。认不出就返回空串（界面归入「未知客户端」），
     * 绝不编造名字。
     */
    private fun clientNameOf(session: NanoHTTPD.IHTTPSession): String =
        ClientNames.fromUserAgent(session.headers["user-agent"].orEmpty())

    private fun recordCall(
        id: String,
        providerId: String,
        model: String,
        uid: String,
        nickname: String,
        streaming: Boolean,
        status: CallStatus,
        httpStatus: Int,
        usage: JsonObject?,
        pointsConsumed: Long,
        error: String,
        responseText: String,
        requestBody: String,
        startedAt: Long,
        rawResponse: String = "",
        attemptedAccounts: List<String> = emptyList(),
        finalAccount: String = "",
        didFailover: Boolean = false,
        routeRegion: String = "",
        finalAccountRegion: String = "",
        /** 本次请求命中的模型是否处于禁用中（日志卡片据此打「禁用」标签）。 */
        modelBanned: Boolean = false,
        /** 上游实际收到的模型名（剥掉标签后）；与 model 相同时界面不显示。 */
        resolvedModel: String = "",
        /** 下游客户端标识（User-Agent 解析结果）；拿不到时为空串。 */
        clientName: String = "",
    ) {
        // 调用记录开关：关闭时不写任何记录（原文动辄几 KB，是存储的主要来源）；
        // 记录一 failover 链路的语义不变，只是不留痕。
        // 跳天自动清理必须照常执行：它是存量记录（含旧版本积压）的唯一运行期回收点，
        // 放在开关短路之后会让「关归档」变成「永不清理」。
        engine.autoPurgeIfDue()
        if (!engine.settings().callLoggingEnabled) return
        engine.callLogStore.add(
            CallRecord(
                id = id,
                startedAtMillis = startedAt,
                providerId = providerId,
                model = model,
                accountUid = uid,
                accountNickname = nickname,
                clientName = clientName,
                attemptedAccounts = attemptedAccounts,
                finalAccount = finalAccount,
                didFailover = didFailover,
                routeRegion = routeRegion,
                finalAccountRegion = finalAccountRegion,
                modelBanned = modelBanned,
                resolvedModel = resolvedModel,
                streaming = streaming,
                status = status,
                httpStatus = httpStatus,
                promptTokens = usage?.get("prompt_tokens")?.asLong ?: 0L,
                completionTokens = usage?.get("completion_tokens")?.asLong ?: 0L,
                totalTokens = usage?.get("total_tokens")?.asLong ?: 0L,
                cachedTokens = cachedTokensOf(usage),
                pointsConsumed = pointsConsumed,
                durationMillis = System.currentTimeMillis() - startedAt,
                error = error,
                requestBody = requestBody,
                responseBody = responseText,
                rawResponse = rawResponse,
            ),
        )
    }

    private fun log(text: String) = engine.log(text)

    companion object {
        /**
         * 历史固定上限（8MB）。**默认已不再生效**：限流开关关闭时为不限。
         * 保留常量供「开启限流」时的下限参考与旧代码引用。
         */
        const val MAX_BODY_BYTES = GatewaySettings.LEGACY_MAX_BODY_BYTES

        /** `/v1/credits` 并行拉取的单家预算；上游半挂时不能让请求线程无限等。 */
        private const val CREDITS_FETCH_TIMEOUT_SECONDS = 20L

        /** `/authorize` 回调固定归 Trae（其它供应商的登录不经过网关端口）。 */
        const val TRAE_PROVIDER_ID = "trae"

        /** 模型级冷却的上限：24 小时 + 5 分钟（上游明确给重置时刻时最多冷却这么久）。 */
        const val MODEL_LIMIT_COOLDOWN_CAP_MS = 24L * 60L * 60L * 1000L + 5L * 60L * 1000L
    }
}

/** 自建状态对象，避免依赖 NanoHTTPD 枚举里是否存在某个状态码。 */
internal class SimpleStatus(private val code: Int, private val text: String) : NanoHTTPD.Response.IStatus {
    override fun getRequestStatus(): Int = code
    override fun getDescription(): String = "$code $text"
}

/** 分块编码写出器，每次写出后立即 flush，保证 SSE 实时到达客户端。 */
internal class ChunkWriter(
    private val out: OutputStream,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    private var finished = false

    /** 最近一次真正写出数据的时刻；心跳线程据此判断是否已静默，避免活跃流期间发冗余心跳。 */
    @Volatile
    private var lastWriteAtMillis: Long = nowMillis()

    fun write(text: String) = write(text.toByteArray(StandardCharsets.UTF_8))

    /** 心跳线程与读上游的主线程会并发写，加锁避免分块帧被交错打断。 */
    @Synchronized
    fun write(bytes: ByteArray) {
        if (finished || bytes.isEmpty()) return
        out.write(Integer.toHexString(bytes.size).toByteArray(StandardCharsets.US_ASCII))
        out.write(CRLF)
        out.write(bytes)
        out.write(CRLF)
        out.flush()
        lastWriteAtMillis = nowMillis()
    }

    /** 距最近一次写出数据的毫秒数，供心跳判断活跃/静默。 */
    fun idleMillis(): Long = nowMillis() - lastWriteAtMillis

    @Synchronized
    fun finish() {
        if (finished) return
        finished = true
        out.write(ZERO_CHUNK)
        out.flush()
    }

    companion object {
        private val CRLF = "\r\n".toByteArray(StandardCharsets.US_ASCII)
        private val ZERO_CHUNK = "0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
    }
}

/** 流式响应：自己做分块编码，避免 NanoHTTPD 默认实现不逐块 flush 导致 SSE 卡顿。 */
internal class SseResponse(
    private val scheduler: ScheduledExecutorService,
    private val heartbeatIdleSeconds: Long = HEARTBEAT_IDLE_SECONDS,
    private val heartbeatCheckSeconds: Long = HEARTBEAT_CHECK_SECONDS,
    /** 流生命周期结束（含 header 写出失败等 produce 未执行的场景）后回调，且仅回调一次。 */
    private val onClosed: () -> Unit = {},
    private val produce: (ChunkWriter) -> Unit,
) : NanoHTTPD.Response(SimpleStatus(200, "OK"), "text/event-stream; charset=utf-8", null, -1) {

    init {
        setKeepAlive(false)
        closeConnection(true)
    }

    public override fun send(outputStream: OutputStream) {
        try {
            sendInternal(outputStream)
        } finally {
            // header 写出阶段就可能抛 IOException（客户端已断开）；此时 produce 从未执行，
            // 若不在这里统一回调，流式并发许可会永久泄漏、调用记录也不会写入。
            onClosed()
        }
    }

    /** 实际的发送逻辑；header 写出与 produce 全部完成后才正常返回。 */
    private fun sendInternal(outputStream: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("\r\n")
        }
        outputStream.write(header.toByteArray(StandardCharsets.US_ASCII))
        outputStream.flush()
        val writer = ChunkWriter(outputStream)

        // 上游长思考时可能几十秒不出任何 chunk，客户端会读超时并把连接判成断开；
        // 定时发 SSE 注释行（按规范客户端会忽略）把空闲连接续上。
        // 只在「已静默 ≥ heartbeatIdleSeconds」时才发：活跃流期间不制造冗余心跳，
        // 也不再无条件掩盖客户端自身的读超时。检查周期 heartbeatCheckSeconds，
        // 故最坏 keepalive 间隔 ≈ idle + check，仍远小于常见客户端读超时。
        // 复用引擎的共享定时器，只取消本流的这一个周期任务，不额外创建/销毁线程。
        val idleThresholdMillis = TimeUnit.SECONDS.toMillis(heartbeatIdleSeconds)
        val beat = scheduler.scheduleAtFixedRate(
            {
                if (writer.idleMillis() >= idleThresholdMillis) {
                    runCatching { writer.write(HEARTBEAT) }
                }
            },
            heartbeatCheckSeconds,
            heartbeatCheckSeconds,
            TimeUnit.SECONDS,
        )
        try {
            produce(writer)
        } finally {
            runCatching { beat.cancel(false) }
            runCatching { writer.finish() }
            runCatching { outputStream.flush() }
        }
    }
    private companion object {
        /** 静默多久后开始补心跳。 */
        const val HEARTBEAT_IDLE_SECONDS = 15L
        /** 心跳检查周期：最坏 keepalive 间隔 ≈ IDLE + CHECK = 20s。 */
        const val HEARTBEAT_CHECK_SECONDS = 5L
        val HEARTBEAT = ": keep-alive\n\n".toByteArray(StandardCharsets.US_ASCII)
    }
}

private fun callbackPage(title: String, message: String): String = """
    <!doctype html>
    <html lang="zh-CN"><head><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1">
    <title>$title</title>
    <style>
      body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
           font-family:system-ui,-apple-system,"PingFang SC",sans-serif;background:#f6f8fb;color:#1b1c1e}
      .card{max-width:22rem;padding:2rem;border-radius:1.75rem;background:#fff;text-align:center;
            box-shadow:0 8px 30px rgba(0,0,0,.06)}
      h1{font-size:1.25rem;margin:0 0 .75rem}
      p{font-size:.95rem;line-height:1.6;color:#5a5f66;margin:0}
    </style></head>
    <body><div class="card"><h1>$title</h1><p>$message</p></div></body></html>
""".trimIndent()

/**
 * 「同时接收请求体」的限流器。
 *
 * 为什么不用 [java.util.concurrent.Semaphore]：并发上限是**运行时可改**的设置项，
 * 而 Semaphore 的许可数只能在构造时定死（改要重建实例，正在读的请求会拿到失效引用）。
 * 这里用一个原子计数 + 一个当前上限读取函数，改设置立即生效、不影响在途请求。
 *
 * 语义上故意做成 `tryAcquire`（不阻塞）：请求体并发超限时排队会让客户端干等，
 * 而内存峰值并不会因为排队下降——直接 429 让客户端重试反而更清楚。
 */
internal class BodyReadSlots(private val maxLimit: Int) {
    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 尝试占一个名额。
     *
     * @param limit 当前生效的并发上限（1..[maxLimit]），超出 [maxLimit] 的部分直接夹回，
     *   防止设置被外部写坏后把池撑爆。
     */
    fun tryAcquire(limit: Int = maxLimit): Boolean {
        val cap = limit.coerceIn(1, maxLimit)
        while (true) {
            val current = inFlight.get()
            if (current >= cap) return false
            if (inFlight.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        // 只在 tryAcquire 成功后调用；减到负数说明调用方漏了 release，夹住不抛异常免得拖垮 serve()
        inFlight.decrementAndGet()
    }

    /** 当前在途数量（仅用于状态展示/测试）。 */
    fun current(): Int = inFlight.get()
}

/** 当前生效的单条请求体上限（字节），由设置里的开关决定。 */
internal fun GatewaySettings.effectiveBodyLimitBytes(): Int =
    GatewaySettings.effectiveMaxBodyBytes(largeBodyEnabled, maxBodyMb)
