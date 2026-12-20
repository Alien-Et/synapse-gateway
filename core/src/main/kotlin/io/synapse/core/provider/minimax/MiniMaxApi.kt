package io.synapse.core.provider.minimax

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.asObjectOrNull
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.InterruptedIOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * MiniMax Code 的签名账号 API 封装：身份、签到、模型目录、额度。
 *
 * 全部走 [MiniMaxSigning] 的签名头；建连 / TLS 握手失败时自动回退一次备用 host
 * （`agent.minimaxi.com` → `agent.minimax.cn`）—— 已发出字节的请求**绝不重放**
 * （签到是写操作，重放等于多签一次）。
 */
internal object MiniMaxApi {

    /** 账号身份。 */
    data class Identity(val userId: String, val displayName: String)

    /** 一次签名请求的结果。 */
    internal data class SignedResponse(val status: Int, val body: JsonObject?)

    /** 短超时尽力查询账号身份；失败返回 null（不阻塞登录）。 */
    fun fetchIdentity(accessToken: String): Identity? {
        val response = signedGet("/v1/api/user/info", accessToken, "", shortTimeout = true) ?: return null
        if (response.status != 200) return null
        val body = response.body ?: return null
        if (!businessOk(body)) return null
        val userInfo = extractUserInfo(body) ?: return null
        val userId = firstTrimmed(userInfo, "realUserID", "real_user_id")
        if (userId.isEmpty()) return null
        return Identity(userId = userId, displayName = displayNameOf(userInfo, userId))
    }

    /**
     * 每日签到。
     *
     * 返回给用户看的一句话。上游的签到面板是 7 天制，`status`：1 未开始 / 2 可领 / 3 已领 / 4 不可领。
     * 只有今天状态为 2 才发领取请求；其它状态如实报告，不猜。
     */
    fun checkin(accessToken: String, userId: String): String {
        var uid = userId.trim()
        if (uid.isEmpty()) {
            val info = signedGet("/v1/api/user/info", accessToken, "")
                ?: return "签到失败：连不上 MiniMax 账号接口"
            if (info.status == 401) return "MiniMax 登录态已失效，需要重新登录"
            uid = extractUserInfo(info.body ?: JsonObject())
                ?.let { firstTrimmed(it, "realUserID", "real_user_id") }
                .orEmpty()
            if (uid.isEmpty()) return "签到失败：读不到 MiniMax 账号的 realUserID"
        }
        val statusResponse = signedGet("/minimax-cloud/api/v1/signin/status", accessToken, uid)
            ?: return "签到失败：连不上 MiniMax 签到接口"
        if (statusResponse.status == 401) return "MiniMax 登录态已失效，需要重新登录"
        val body = statusResponse.body ?: return "签到失败：签到面板返回非 JSON"
        if (statusResponse.status !in 200..299 || !businessOk(body)) {
            return "签到失败：官方签到状态未成功返回，未发送领取请求"
        }
        val days = body.objOrNull("data")?.arrayOrNull("days")
            ?: return "签到失败：官方签到面板缺少天数列表"
        if (days.size() != 7) return "签到失败：官方签到面板须包含完整七天，未发送领取请求"
        val entries = days.mapNotNull { it.asObjectOrNull() }
            .sortedBy { it.longOrNull("day_no") ?: 0L }
        val today = entries.firstOrNull { it.get("is_today")?.takeIf { e -> e.isJsonPrimitive }?.asBoolean == true }
            ?: return "今日不在签到活动期内"
        val dayStatus = today.longOrNull("status") ?: return "签到失败：官方今日状态不完整"
        return when (dayStatus) {
            3L -> "今日已签到" + today.longOrNull("points")?.let { "（+$it 积分）" }.orEmpty()
            4L -> "今日不可签到（活动条件未满足）"
            2L -> {
                val claim = signedPost("/minimax-cloud/api/v1/signin/claim", accessToken, uid, "{}")
                    ?: return "签到失败：领取请求没有响应"
                if (claim.status !in 200..299) return "签到失败：领取返回 HTTP ${claim.status}"
                val claimBody = claim.body ?: return "签到失败：领取返回非 JSON"
                val result = claimBody.objOrNull("data")?.longOrNull("claim_result") ?: 0L
                if (result == 1L || result == 2L) {
                    val points = claimBody.objOrNull("data")?.longOrNull("points")
                    "签到成功" + points?.let { "（+$it 积分）" }.orEmpty()
                } else {
                    "签到失败：领取结果无法确认"
                }
            }
            else -> "今日尚不可签到"
        }
    }

    /** 模型目录：`GET {llm}/mavis/api/v1/models?region=cn&buildEnv=prod`。 */
    fun models(accessToken: String): List<Pair<String, Long>> {
        val url = "${MiniMaxProvider.LLM}/mavis/api/v1/models?region=${MiniMaxProvider.SITE}&buildEnv=prod"
        val headers = mapOf(
            "Accept" to "application/json",
            "Authorization" to "Bearer $accessToken",
        )
        val (status, text) = get(url, headers)
        if (status !in 200..299) throw IllegalStateException("MiniMax 模型目录 HTTP $status")
        val payload = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw IllegalStateException("MiniMax 模型目录不是合法 JSON")
        val providers = payload.arrayOrNull("providers") ?: return emptyList()
        val result = ArrayList<Pair<String, Long>>()
        for (element in providers) {
            val provider = element.asObjectOrNull() ?: continue
            if (provider.stringOrNull("providerId").orEmpty() != "minimax") continue
            val config = provider.objOrNull("config") ?: continue
            val entries = config.objOrNull("models") ?: continue
            val order = config.arrayOrNull("model_order")
            val ordered = ArrayList<String>()
            for (item in (order ?: com.google.gson.JsonArray())) {
                val id = runCatching { item.asString }.getOrNull().orEmpty()
                if (id.isNotEmpty() && entries.has(id) && !ordered.contains(id)) ordered.add(id)
            }
            for (key in entries.keySet()) if (!ordered.contains(key)) ordered.add(key)
            for (id in ordered) {
                val entry = entries.objOrNull(id) ?: continue
                val context = entry.objOrNull("limit")?.longOrNull("context") ?: 0L
                result.add(id to context)
            }
        }
        return result
    }

    /**
     * 额度：Coding Plan 的剩余百分比（主路径 `token_plan/remains_percent`）。
     *
     * [log] 会收到每条路径的失败原因（HTTP 状态 / 业务码 / 响应摘要），
     * 排查「上游未返回可解析的额度字段」时看运行日志就知道是哪一步。
     */
    fun allowance(accessToken: String, log: (String) -> Unit = {}): JsonObject? {
        val paths = listOf(
            "/backend/account/token_plan/remains_percent",
            "/v1/api/openplatform/coding_plan/remains",
        )
        for (path in paths) {
            val headers = mapOf(
                "Accept" to "application/json",
                "Authorization" to "Bearer $accessToken",
            )
            val response = try {
                get("${MiniMaxProvider.ALLOWANCE_BASE}$path", headers, connectTimeoutMs = 5000, readTimeoutMs = 5000)
            } catch (e: Exception) {
                log("$path 请求异常：${e.javaClass.simpleName} ${e.message.orEmpty()}")
                continue
            }
            val (status, text) = response
            if (status != 200) {
                log("$path HTTP $status：${text.take(200)}")
                continue
            }
            val body = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            if (body == null) {
                log("$path 响应不是 JSON：${text.take(200)}")
                continue
            }
            val base = body.objOrNull("base_resp")
            if (base != null && (base.longOrNull("status_code") ?: 0L) != 0L) {
                log("$path 业务错误：${text.take(200)}")
                continue
            }
            if (body.arrayOrNull("model_remains")?.size() ?: 0 > 0) return body
            log("$path 响应缺少 model_remains：${text.take(200)}")
        }
        return null
    }

    /**
     * 积分余额（`/minimax-cloud/api/v1/credit/details`，签名接口）。
     *
     * 没有 Token Plan / Coding Plan 订阅的账号，两条 `remains` 接口都查不到额度
     * （一条只回 `base_resp`，另一条回 2062 `no active token plan subscription`），
     * 此时可用额度来自账号积分：把未过期、`credit_type` 为 1 / 2 的明细
     * `remaining_amount` 求和。
     *
     * 返回 `剩余积分 to 总积分`；分页或解析不完整时返回 null（不拿半截数字充数）。
     */
    fun credits(accessToken: String, userId: String): Pair<Long, Long>? {
        val now = System.currentTimeMillis()
        var uid = userId.trim()
        if (uid.isEmpty()) {
            uid = fetchIdentity(accessToken)?.userId.orEmpty()
            if (uid.isEmpty()) return null
        }
        var remaining = BigDecimal.ZERO
        var total = BigDecimal.ZERO
        var expected = -1
        var collected = 0
        val seen = HashSet<String>()
        for (page in 1..10) {
            val path = "/minimax-cloud/api/v1/credit/details?page_number=$page&page_size=20&include_expired=true"
            val response = signedGet(path, accessToken, uid) ?: return null
            if (response.status != 200) return null
            val body = response.body ?: return null
            if (!businessOk(body)) return null
            val ledger = body.objOrNull("data") ?: body
            val totalCount = ledger.longOrNull("total_count") ?: return null
            val rows = ledger.arrayOrNull("details") ?: return null
            if (rows.size() > 20) return null
            if (expected >= 0 && totalCount.toInt() != expected) return null
            expected = totalCount.toInt()
            if (rows.size() > 0 && !seen.add(rows.toString())) return null
            for (element in rows) {
                val row = element.asObjectOrNull() ?: return null
                val kind = row.longOrNull("credit_type") ?: return null
                if (kind != 1L && kind != 2L) continue
                val expire = row.longOrNull("expire_at_ms") ?: return null
                if (expire <= now) continue
                val granted = amountOf(row.get("granted_amount"), clampNegative = false) ?: return null
                val left = amountOf(row.get("remaining_amount"), clampNegative = true) ?: return null
                remaining = remaining.add(left.min(granted))
                total = total.add(granted)
            }
            collected += rows.size()
            if (collected >= expected) {
                return remaining.setScale(0, RoundingMode.DOWN).toLong() to
                    total.setScale(0, RoundingMode.DOWN).toLong()
            }
            if (rows.size() == 0) return null
        }
        return null
    }

    /** 积分金额：字符串或数字；缺失或非法返回 null。负数只在 [clampNegative] 时归零。 */
    private fun amountOf(raw: JsonElement?, clampNegative: Boolean): BigDecimal? {
        val primitive = raw?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        val text = runCatching { primitive.asString }.getOrNull()?.replace(",", "")?.trim() ?: return null
        if (!text.matches(Regex("-?[0-9]+(?:\\.[0-9]+)?"))) return null
        val value = runCatching { BigDecimal(text) }.getOrNull() ?: return null
        if (value.signum() < 0) {
            if (!clampNegative) return null
            return BigDecimal.ZERO
        }
        return value
    }

    // ------------------------------------------------------------------ 签名请求

    /** 签名 GET；主 host 建连/TLS 失败时回退备用 host 一次。 */
    fun signedGet(
        path: String,
        accessToken: String,
        userId: String,
        shortTimeout: Boolean = false,
    ): SignedResponse? {
        val now = System.currentTimeMillis()
        return withFallback { origin ->
            val url = MiniMaxSigning.signedUrl(origin, path, userId, now)
            val headers = MiniMaxSigning.headers(url.substring(origin.length), accessToken, null, now)
            val (status, text) = get(
                url,
                headers,
                connectTimeoutMs = if (shortTimeout) 3000 else MiniMaxProvider.CONNECT_TIMEOUT_MS,
                readTimeoutMs = if (shortTimeout) 5000 else MiniMaxProvider.READ_TIMEOUT_MS,
            )
            SignedResponse(status, runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull())
        }
    }

    /** 签名 POST；只在**写入首字节前**建连/TLS 失败时回退一次，已发字节绝不重放。 */
    fun signedPost(path: String, accessToken: String, userId: String, jsonBody: String): SignedResponse? {
        val now = System.currentTimeMillis()
        val body = jsonBody.ifBlank { "{}" }
        return withFallback { origin ->
            val url = MiniMaxSigning.signedUrl(origin, path, userId, now)
            val headers = MiniMaxSigning.headers(url.substring(origin.length), accessToken, body, now)
            val (status, text) = post(url, headers, body)
            SignedResponse(status, runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull())
        }
    }

    private inline fun withFallback(request: (origin: String) -> SignedResponse): SignedResponse? {
        return try {
            request(MiniMaxSigning.AGENT)
        } catch (primary: Exception) {
            if (!unreachedBeforeResponse(primary)) throw primary
            try {
                request(MiniMaxSigning.AGENT_FALLBACK)
            } catch (fallback: Exception) {
                if (!unreachedBeforeResponse(fallback)) throw fallback
                null
            }
        }
    }

    /**
     * 只认「发包前建连 / DNS / TLS 握手就失败」的错误。
     *
     * 超时与线程中断**不算**：弱网下超时重放会让延迟翻倍，写操作还可能被重复执行。
     */
    private fun unreachedBeforeResponse(error: Throwable): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        var cause: Throwable? = error
        var depth = 0
        var connectionFailure = false
        while (cause != null && depth++ < 8) {
            if (cause is InterruptedIOException || cause is InterruptedException) return false
            if (cause is SSLHandshakeException || cause is SSLPeerUnverifiedException ||
                cause is ConnectException || cause is UnknownHostException
            ) {
                connectionFailure = true
            }
            cause = cause.cause
        }
        return connectionFailure
    }

    private fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int = MiniMaxProvider.CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = MiniMaxProvider.READ_TIMEOUT_MS,
    ): Pair<Int, String> {
        val conn = HttpSupport.open(
            url = url,
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun post(url: String, headers: Map<String, String>, body: String): Pair<Int, String> {
        val conn = HttpSupport.open(
            url = url,
            method = "POST",
            headers = headers,
            body = body,
            connectTimeoutMs = MiniMaxProvider.CONNECT_TIMEOUT_MS,
            readTimeoutMs = MiniMaxProvider.READ_TIMEOUT_MS,
        )
        return try {
            conn.responseCode to HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------ 响应解析

    private fun extractUserInfo(body: JsonObject): JsonObject? {
        val data = body.objOrNull("data")
        return data?.objOrNull("userInfo")
            ?: data?.objOrNull("user_info")
            ?: body.objOrNull("userInfo")
            ?: body.objOrNull("user_info")
    }

    private fun firstTrimmed(obj: JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj.stringOrNull(key).orEmpty().trim()
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    /** 显示名：优先邮箱，其次昵称，最后 userId。手机号做掩码，不把完整号码写进账号名。 */
    private fun displayNameOf(userInfo: JsonObject, userId: String): String {
        for (key in listOf("userEmail", "email", "userMail", "user_email", "name", "userName", "user_name")) {
            val value = userInfo.stringOrNull(key).orEmpty().trim()
            if (value.isNotEmpty() && value.length <= 80) return value
        }
        for (key in listOf("phone", "mobile")) {
            val value = userInfo.stringOrNull(key).orEmpty().trim()
            if (value.length >= 7) {
                return value.take(3) + "****" + value.takeLast(4)
            }
        }
        return userId
    }

    /** 业务状态码判定：`code` / `base_resp.status_code` / `statusInfo.code` 全为 0 才算成功。 */
    private fun businessOk(body: JsonObject): Boolean {
        body.longOrNull("code")?.let { if (it != 0L) return false }
        body.objOrNull("base_resp")?.longOrNull("status_code")?.let { if (it != 0L) return false }
        body.objOrNull("statusInfo")?.longOrNull("code")?.let { if (it != 0L) return false }
        return true
    }
}
