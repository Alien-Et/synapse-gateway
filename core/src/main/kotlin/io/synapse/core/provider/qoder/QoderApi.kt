package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.util.UUID

/**
 * Qoder 的上游协议层：怎么打、打哪、信封怎么拆。
 *
 * 登录流程在 [QoderLogin]，凭证形态在 [QoderCredential]，对话转换在 [QoderProtocol] /
 * [QoderStream]，这一层只管 HTTP。
 *
 * ## 三个站点，各管一段
 *
 * | 站点 | 基址 | 干什么 |
 * |---|---|---|
 * | 官网 | `https://qoder.cn` | 设备流授权页（用户在 WebView 里登录） |
 * | openapi | `https://openapi.qoder.com.cn` | 登录轮询、jobToken、userinfo、用量、奖励活动 |
 * | gateway | `https://gateway.qoder.com.cn` | 模型目录、对话、排队状态 —— **这些要 COSY 签名** |
 *
 * 分成两套鉴权的根因：openapi 认普通 `Bearer <token>`，gateway 认三段式 Authorization（Bearer + COSY + 点号 + payload + 点号 + sig）
 * 加一整套 `Cosy-*` 头。混用会得到 401，而不是「参数错」这种好排查的东西。
 *
 * ## 只做国内站
 *
 * 国际站 `qoder.com` 在部分国内网络被解析到 `28.0.0.0/8`，TLS 根本建不起来。
 * 与其做一个「登录页打不开」的入口，不如只做能用的那一个。
 */
internal object QoderApi {

    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 30_000

    /** 上游 HTTP 拒绝（带状态码与原文，供上层分类）。 */
    class QoderHttpException(
        val status: Int,
        val body: String,
        message: String = "Qoder HTTP $status",
    ) : Exception(message)

    private data class Response(val status: Int, val text: String)

    // ------------------------------------------------------------------ 基础 HTTP

    private fun request(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): Response {
        val conn = HttpSupport.open(
            url = url,
            method = method,
            headers = headers,
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeoutMs,
        )
        return try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            Response(status, HttpSupport.readLimited(stream, 512 * 1024))
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 普通 Bearer 调用（openapi 那一套）。
     *
     * 非 2xx 一律抛 [QoderHttpException]，把状态码与原文一起带出去 —— 登录轮询要靠 404 判「还在等」，
     * 奖励活动要靠 401/403 判「token 不对」，丢掉状态码就什么都判不了。
     */
    private fun callBearer(
        url: String,
        method: String = "GET",
        token: String = "",
        body: String? = null,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonObject {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["User-Agent"] = "Qoder"
        if (body != null) headers["Content-Type"] = "application/json"
        if (token.isNotEmpty()) headers["Authorization"] = "Bearer $token"
        headers.putAll(extraHeaders)
        val response = request(url, method, headers, body, readTimeoutMs)
        if (response.status !in 200..299) {
            throw QoderHttpException(response.status, response.text)
        }
        return runCatching { JsonParser.parseString(response.text).asJsonObject }.getOrNull()
            ?: throw QoderHttpException(response.status, response.text, "Qoder 返回的不是 JSON")
    }

    /** 带 COSY 签名的调用（gateway 那一套）。 */
    private fun callCosy(
        url: String,
        method: String,
        credential: QoderCredential,
        body: String?,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        extraHeaders: Map<String, String> = emptyMap(),
        chat: Boolean = false,
        modelKey: String = "",
        modelSource: String = "",
    ): Response {
        // 签名算的是「真正发出去的字节」，所以空 body 也必须先过 encodeBody 得到空串
        val wire = if (body == null) "" else QoderCrypto.encodeBody(body)
        val headers = if (chat) {
            QoderCrypto.chatHeaders(credential, wire, modelKey, modelSource)
        } else {
            QoderCrypto.cosyHeaders(url, credential, wire)
        }
        val merged = LinkedHashMap(headers)
        if (!chat) {
            // 非聊天请求不需要 Content-Type（GET 没有 body），带着反而和官方客户端不一致
            if (method == "GET") merged.remove("Content-Type")
        }
        merged.putAll(extraHeaders)
        return request(url, method, merged, if (body == null) null else wire, readTimeoutMs)
    }

    // ------------------------------------------------------------------ 登录

    /** 开一个设备流：返回授权页地址与要落进 state 的定位信息。 */
    fun startDeviceFlow(): DeviceFlow {
        val verifier = QoderCrypto.randomVerifier()
        val nonce = UUID.randomUUID().toString()
        val machineId = UUID.randomUUID().toString()
        val challenge = QoderCrypto.sha256B64Url(verifier)
        val url = QoderCrypto.WEB + "/device/selectAccounts" +
            "?challenge=" + QoderCrypto.urlEncode(challenge) +
            "&challenge_method=S256" +
            "&nonce=" + QoderCrypto.urlEncode(nonce) +
            "&machine_id=" + QoderCrypto.urlEncode(machineId) +
            "&client_id=" + QoderCrypto.urlEncode(QoderCrypto.CLIENT_ID)
        return DeviceFlow(
            verifier = verifier,
            nonce = nonce,
            machineId = machineId,
            authorizeUrl = url,
            deadline = System.currentTimeMillis() + DEVICE_FLOW_TTL_MS,
        )
    }

    data class DeviceFlow(
        val verifier: String,
        val nonce: String,
        val machineId: String,
        val authorizeUrl: String,
        val deadline: Long,
    )

    /** 一次轮询的结果。 */
    sealed interface PollResult {
        /** 还没授权（上游 404 / 200 但没 token）。 */
        data object Pending : PollResult

        data class Ready(val credential: QoderCredential) : PollResult

        data class Failed(val message: String) : PollResult
    }

    /**
     * 轮询一次。
     *
     * 拿到 deviceToken 之后还要做两件事：换 jobToken（换不到就退回 deviceToken 直接聊天）、
     * 读 userinfo 补 uid/邮箱/昵称。**uid 为空必须判失败** —— 没有 uid 就没法签名，
     * 存下来的账号每次请求都会 401，不如当场告诉用户重来。
     */
    fun pollDevice(flow: DeviceFlow): PollResult {
        val url = QoderCrypto.OPENAPI + "/api/v1/deviceToken/poll" +
            "?nonce=" + QoderCrypto.urlEncode(flow.nonce) +
            "&verifier=" + QoderCrypto.urlEncode(flow.verifier) +
            "&challenge_method=S256"
        val root = try {
            callBearer(url)
        } catch (e: QoderHttpException) {
            // 未授权时 openapi 回 404，这是「还在等」，不是错误
            if (e.status == 404 || e.status == 401 || e.status == 403) return PollResult.Pending
            if (e.status in 500..599) return PollResult.Pending
            return PollResult.Failed("Qoder 登录轮询失败（HTTP ${e.status}）")
        } catch (_: Exception) {
            // 单次网络抖动不算失败：轮询每 2 秒一次，等下一轮就好
            return PollResult.Pending
        }

        val data = root.objOrNull("data")
        var token = root.firstString("token", "device_token")
        var holder = root
        if (token.isEmpty() && data != null) {
            token = data.firstString("token", "device_token")
            if (token.isNotEmpty()) holder = data
        }
        if (token.isEmpty()) return PollResult.Pending

        val deviceRefresh = holder.firstString("refresh_token")
            .ifEmpty { root.firstString("refresh_token") }
        var uid = holder.firstString("user_id")
            .ifEmpty { root.firstString("user_id") }
        var name = holder.stringOrNull("user_name").orEmpty()
            .ifEmpty { root.stringOrNull("user_name").orEmpty() }
        var email = holder.stringOrNull("email").orEmpty()
            .ifEmpty { root.stringOrNull("email").orEmpty() }

        // 换 jobToken：4xx 或 200 无 token 都退回 deviceChat；5xx/网络异常判失败（不污染刷新路径）
        var access = ""
        var refresh = ""
        var deviceChat = false
        var expiresAt = 0L
        try {
            val body = JsonObject().apply { addProperty("clientId", QoderCrypto.CLIENT_ID) }.toString()
            val job = callBearer(
                QoderCrypto.OPENAPI + "/api/v1/me/jobToken",
                method = "POST",
                token = token,
                body = body,
            )
            val jobToken = job.firstString("token", "device_token", "access_token")
            if (jobToken.isEmpty()) {
                deviceChat = true
            } else {
                access = jobToken
                refresh = job.firstString("refresh_token")
                expiresAt = expiresAtOf(job)
            }
        } catch (e: QoderHttpException) {
            if (e.status in 400..499) {
                deviceChat = true
            } else {
                return PollResult.Failed("Qoder 换取作业令牌失败（HTTP ${e.status}），请重试")
            }
        } catch (_: Exception) {
            return PollResult.Failed("Qoder 换取作业令牌网络异常，请重试")
        }
        if (deviceChat) {
            // 国内站的常见路径：deviceToken 本身就是聊天 token
            access = token
            refresh = deviceRefresh
            expiresAt = expiresAtOf(holder, device = true)
        }

        // 读用户信息补 uid / 邮箱 / 昵称（读失败不致命，uid 能从轮询结果拿到就用它）
        try {
            val info = callBearer(QoderCrypto.OPENAPI + "/api/v1/userinfo", token = token)
            val id = info.firstString("id", "user_id", "uid")
            if (id.isNotEmpty()) uid = id
            val infoEmail = info.stringOrNull("email").orEmpty().trim()
            if (infoEmail.isNotEmpty()) email = infoEmail
            val infoName = info.stringOrNull("name").orEmpty().trim()
            if (infoName.isNotEmpty()) name = infoName
        } catch (_: Exception) {
            // 忽略：uid 已在上面拿过一次
        }

        if (uid.isBlank()) return PollResult.Failed("Qoder 登录未返回用户标识，请重新授权")
        return PollResult.Ready(
            QoderCredential(
                access = access,
                refresh = refresh,
                deviceToken = token,
                deviceRefresh = deviceRefresh,
                deviceChat = deviceChat,
                uid = uid.trim(),
                email = email.trim(),
                name = name.trim(),
                machineId = flow.machineId,
                expiresAt = expiresAt,
            ),
        )
    }

    /** 令牌到期时间：优先 `expires_at` / `expire_time`（秒或毫秒都兼容），其次 `expires_in`。 */
    private fun expiresAtOf(obj: JsonObject, device: Boolean = false): Long {
        val now = System.currentTimeMillis()
        if (device) {
            val end = epochOf(obj.get("expires_at"))
            if (end > 0) return end
        } else {
            for (key in listOf("expire_time", "expires_at")) {
                val end = epochOf(obj.get(key))
                if (end > now) return end
            }
        }
        val raw = obj.get("expires_in")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asDouble }.getOrNull()
        }
        if (raw != null && raw > 0 && !raw.isNaN() && !raw.isInfinite()) {
            val ms = raw * if (device) 1000.0 else 1.0
            if (ms < Long.MAX_VALUE - now) return now + ms.toLong()
        }
        return now + DEFAULT_TOKEN_TTL_MS
    }

    /** epoch 解析：小于 1e12 的按秒、否则按毫秒；认不出返回 0。 */
    private fun epochOf(value: com.google.gson.JsonElement?): Long {
        if (value == null || !value.isJsonPrimitive) return 0L
        val raw = runCatching { value.asDouble }.getOrNull() ?: return 0L
        if (raw.isNaN() || raw.isInfinite() || raw <= 0) return 0L
        return if (raw < 1_000_000_000_000.0) (raw * 1000).toLong() else raw.toLong()
    }

    /**
     * 续期令牌。
     *
     * **一次性**：换成功之后旧 refresh 立即作废，所以调用方必须先落盘再用新的一对。
     * 这里不做任何自动重试 —— 重试一次就等于白花一个 refresh token。
     */
    fun refresh(credential: QoderCredential): QoderCredential {
        val token = credential.refresh.ifEmpty { if (credential.deviceChat) credential.deviceRefresh else "" }
        if (token.isEmpty()) throw QoderHttpException(401, "", "Qoder 没有可用的续期令牌")
        val url = QoderCrypto.OPENAPI + if (credential.deviceChat) {
            "/api/v1/deviceToken/refresh"
        } else {
            "/api/v1/jobToken/refresh"
        }
        val body = JsonObject().apply { addProperty("refresh_token", token) }.toString()
        val answer = callBearer(url, method = "POST", body = body)
        var access = answer.firstString("token")
        if (credential.deviceChat && access.isEmpty()) access = answer.firstString("device_token")
        val refresh = answer.firstString("refresh_token")
        if (access.isEmpty() || refresh.isEmpty()) {
            throw QoderHttpException(200, "", "Qoder 续期没有返回完整的令牌对")
        }
        val rotated = credential.copy(
            access = access,
            refresh = refresh,
            expiresAt = expiresAtOf(answer, device = credential.deviceChat),
        )
        return if (credential.deviceChat) {
            rotated.copy(deviceToken = access, deviceRefresh = refresh)
        } else {
            rotated
        }
    }

    // ------------------------------------------------------------------ 模型目录

    /**
     * 拉一次模型目录。
     *
     * 响应可能是被 [QoderCrypto.decodeBody] 编码过的（看首字符是不是 `{`），由 [QoderCatalog.parse] 处理。
     */
    fun catalog(credential: QoderCredential): QoderCatalogSnapshot {
        val response = callCosy(QoderCrypto.MODELS_URL, "GET", credential, null)
        if (response.status !in 200..299) {
            throw QoderHttpException(response.status, response.text)
        }
        return QoderCatalog.parse(response.text)
            ?: throw QoderHttpException(response.status, response.text, "Qoder 模型目录无法解析")
    }

    // ------------------------------------------------------------------ 用量

    /** 读用量信封（用 deviceToken 打，不是聊天用的 jobToken）。 */
    fun usage(credential: QoderCredential): JsonObject {
        val token = credential.campaignToken.ifEmpty { credential.access }
        return callBearer(QoderCrypto.OPENAPI + QoderUsage.PATH, token = token)
    }

    // ------------------------------------------------------------------ 奖励活动（签到）

    /**
     * 奖励活动列表。
     *
     * 这条**不需要 COSY 签名**，只要普通 Bearer + `Cosy-ClientType: 10`。
     */
    fun campaigns(token: String): JsonObject = callBearer(
        url = CAMPAIGNS_URL,
        token = token,
        readTimeoutMs = 15_000,
        extraHeaders = mapOf("Cosy-ClientType" to "10", "Content-Type" to "application/json"),
    )

    /** 领取一个活动奖励（`POST {campaigns}/{id}/claim`，body 是空对象）。 */
    fun claimCampaign(token: String, campaignId: String): JsonObject = callBearer(
        url = "$CAMPAIGNS_URL/$campaignId/claim",
        method = "POST",
        token = token,
        body = "{}",
        readTimeoutMs = 15_000,
        extraHeaders = mapOf("Cosy-ClientType" to "10"),
    )

    /** 旧版每日签到状态（实测只有 `DISABLED`，仅用于「官方也停了」的说明）。 */
    fun dailyCheckinStatus(token: String): JsonObject = callBearer(
        url = DAILY_CHECKIN_URL,
        token = token,
        readTimeoutMs = 10_000,
        extraHeaders = mapOf("Cosy-ClientType" to "10"),
    )

    // ------------------------------------------------------------------ 排队

    /** 10605 排队状态。 */
    fun queueStatus(
        credential: QoderCredential,
        requestSetId: String,
        modelKey: String,
        queueType: String,
        requestId: String,
        sessionId: String,
    ): QueueState? {
        if (requestSetId.isEmpty() || modelKey.isEmpty()) return null
        val url = StringBuilder(QoderCrypto.QUEUE_STATUS_URL)
            .append("?requestSetId=").append(QoderCrypto.urlEncode(requestSetId))
            .append("&modelKey=").append(QoderCrypto.urlEncode(modelKey))
        if (queueType.isNotEmpty()) url.append("&queueType=").append(QoderCrypto.urlEncode(queueType))
        val extra = LinkedHashMap<String, String>()
        if (requestId.isNotEmpty()) extra["X-Request-ID"] = requestId
        if (sessionId.isNotEmpty()) extra["X-Session-ID"] = sessionId
        val response = callCosy(url.toString(), "GET", credential, null, 15_000, extra)
        if (response.status == 404) return null
        if (response.status !in 200..299) return null
        val root = runCatching { JsonParser.parseString(QoderFailure.trimBom(response.text)).asJsonObject }
            .getOrNull() ?: return null
        val state = findQueueState(root) ?: return null
        return QueueState(
            isQueued = state.get("isQueued")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asBoolean }.getOrNull() },
            serviceAvailable = state.get("serviceAvailable")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asBoolean }.getOrNull() },
            retryAfterSeconds = state.get("retryAfterSeconds")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asDouble }.getOrNull() } ?: 0.0,
            queueCount = state.get("queueCount")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asInt }.getOrNull() } ?: -1,
            queueType = state.stringOrNull("queueType").orEmpty(),
            modelKey = state.stringOrNull("modelKey").orEmpty(),
            subCode = state.stringOrNull("subCode").orEmpty(),
            raw = response.text.take(500),
        )
    }

    data class QueueState(
        val isQueued: Boolean?,
        val serviceAvailable: Boolean?,
        val retryAfterSeconds: Double,
        val queueCount: Int,
        val queueType: String,
        val modelKey: String,
        val subCode: String = "",
        /** 队列状态响应原文（截断，只供诊断日志看有没有额外字段）。 */
        val raw: String = "",
    ) {
        val ready: Boolean get() = isQueued == false && serviceAvailable != false
        val waiting: Boolean get() = isQueued == true || serviceAvailable == false

        /** 卡死判定指纹：排队人数 > 1 说明队列在动，不算卡死。 */
        fun stuckFingerprint(): String {
            if (queueCount > 1) return ""
            return "$isQueued|$serviceAvailable|$queueCount|$queueType|$subCode|$retryAfterSeconds"
        }
    }

    private fun findQueueState(root: JsonObject): JsonObject? {
        val queue = ArrayDeque<JsonObject>()
        val seen = java.util.IdentityHashMap<JsonObject, Boolean>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 32) {
            val obj = queue.removeFirst()
            if (seen.put(obj, true) != null) continue
            visited++
            if (obj.has("isQueued") || obj.has("serviceAvailable")) return obj
            for (key in listOf("data", "result", "message", "body", "queue")) {
                val value = obj.get(key) ?: continue
                if (value.isJsonObject) {
                    queue.add(value.asJsonObject)
                } else if (value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                    val text = QoderFailure.trimBom(value.asString)
                    if (text.startsWith("{")) {
                        runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()?.let { queue.add(it) }
                    }
                }
            }
        }
        return null
    }

    /**
     * 释放队列租约（best-effort，不抛异常）。
     *
     * 不释放的话账号会一直占着套餐的排队位，后面的请求越排越久。失败完全无所谓 ——
     * 租约本身会过期，这里只是让它早点放出来。
     */
    fun releaseQueueLease(
        credential: QoderCredential,
        requestSetId: String,
        modelKey: String,
        beganAtMillis: Long,
    ) {
        if (credential.uid.isEmpty() || requestSetId.isEmpty() || modelKey.isEmpty()) return
        runCatching {
            val inner = JsonObject().apply {
                addProperty("model_key", modelKey)
                addProperty("request_set_id", requestSetId)
                addProperty("user_id", credential.uid)
                addProperty("time_consumed", (System.currentTimeMillis() - beganAtMillis).coerceAtLeast(0L))
            }
            val outer = JsonObject().apply {
                addProperty("payload", inner.toString())
                addProperty("encodeVersion", "1")
            }
            callCosy(QoderCrypto.QUEUE_FINISH_URL, "POST", credential, outer.toString(), 5_000)
        }
    }

    private const val CAMPAIGNS_URL = "https://openapi.qoder.com.cn/sash/api/v1/me/campaigns"
    private const val DAILY_CHECKIN_URL = "https://gateway.qoder.com.cn/sash/api/v1/me/daily-check-in/status"

    /** 设备流有效期：15 分钟。 */
    private const val DEVICE_FLOW_TTL_MS = 15L * 60 * 1000

    /** 上游没给到期时间时的兜底：24 小时。 */
    private const val DEFAULT_TOKEN_TTL_MS = 24L * 60 * 60 * 1000

    /** 活动 ID 的合法性（拼进 URL，必须收窄）。 */
    fun validCampaignId(id: String): Boolean = id.matches(Regex("[A-Za-z0-9_-]{1,128}"))
}
