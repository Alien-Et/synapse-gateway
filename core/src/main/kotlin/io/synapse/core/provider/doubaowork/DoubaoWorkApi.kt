package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/**
 * 豆包工作（`www.doubao.com` 的网页会话）协议层。
 *
 * ## 与「豆包APP」是两家，别混
 *
 * 本项目的 `doubao` 打的是 `api-normal.doubao.com`（App 端信封协议）；
 * 这里打的是 `www.doubao.com` 的 **`/alice/...` + `/passport/...`** 那套网页接口。
 * 两套接口的鉴权、参数、返回结构**完全无交集**，共用一套代码只会互相污染。
 *
 * ## 鉴权只有 Cookie
 *
 * 没有 token 接口、没有刷新：会话就是 Cookie。所以：
 *
 * - 判据是必须有 `sessionid` 或 `sessionid_ss`（缺一个都不行，游客号也是这种形态）；
 * - 上游会通过 `Set-Cookie` **轮换** Cookie，必须合并回账号并落盘，否则过一阵就掉线；
 * - 合并时要处理删除语义（`Max-Age=0` / 值为 `deleted`）与异域 Domain，
 *   否则一个第三方 Cookie 就能把会话写坏。
 *
 * ## 固定查询参数不是可选项
 *
 * `aid=497858` / `version_code=20800` / `samantha_web=1` 等是网页端的设备画像；
 * 少一个，上游要么回 `invalid_param`，要么直接按「异常客户端」触发风控。
 */
internal object DoubaoWorkApi {

    const val BASE = "https://www.doubao.com"

    const val LOGIN_URL = "$BASE/chat/"

    /** 上游没给 bot_id 时的兜底（网页工作台的默认机器人）。 */
    const val FALLBACK_BOT = "7338286299411103781"

    /** 签到活动的场景码。 */
    const val CAMPAIGN_SCENE = "pc_incentive_task_mvp_v3"

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"

    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 30_000

    /** 触发风控后的本地冷却时长（上游不告诉你要等多久，取保守值）。 */
    const val CHALLENGE_COOLDOWN_MS = 5L * 60 * 1000

    /** 冷却期内探测「风控是否已解除」的最小间隔。 */
    const val PROBE_INTERVAL_MS = 30L * 1000

    /**
     * 上游业务错误。
     *
     * [signInExpired] 与 [captchaRequired] 分开是有意的：前者必须让用户重新登录，
     * 后者只需等冷却或去网页手动过验证 —— 混成一个「失败」会让用户白白重登。
     */
    class Failure(
        val status: Int,
        val code: String,
        message: String,
        val signInExpired: Boolean = status == 401,
        val captchaRequired: Boolean = code == "captcha_required",
        val upstreamCode: Long = 0L,
    ) : Exception(message)

    // ------------------------------------------------------------------ Cookie

    /** 把 `a=1; b=2` 或 `Cookie: a=1; b=2` 解析成有序表（保持上游顺序，合并时可比对）。 */
    fun parseCookieHeader(raw: String?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        if (raw == null) return out
        val body = raw.trim().replaceFirst(Regex("(?i)^cookie\\s*:\\s*"), "")
        for (part in body.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val name = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (name.isEmpty()) continue
            // 头注入防线：Cookie 来自 WebView 或用户粘贴，绝不能带控制字符出去
            if (name.any { it == '\r' || it == '\n' }) continue
            if (value.any { it == '\r' || it == '\n' }) continue
            out[name] = value
        }
        return out
    }

    /** 校验并规范化 Cookie 串；缺会话 Cookie 直接报错（游客号也是这种形态，不能放过去）。 */
    fun normalizeCookieHeader(raw: String): String {
        val map = parseCookieHeader(raw)
        if (!hasSessionCookie(map)) {
            throw Failure(400, "invalid_cookie", "Cookie 里没有 sessionid 或 sessionid_ss，请登录后复制完整 Cookie")
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun hasSessionCookie(raw: String): Boolean = hasSessionCookie(parseCookieHeader(raw))

    private fun hasSessionCookie(map: Map<String, String>): Boolean =
        !map["sessionid"].isNullOrEmpty() || !map["sessionid_ss"].isNullOrEmpty()

    /**
     * 两份 Cookie 是否属于同一个登录身份。
     *
     * 用于「用户重新登录时判断是不是同一个号」：两个都有的字段必须相等，
     * 且至少有一个字段真正相等（不能因为两边都是空就判相等）。
     */
    fun sameSessionIdentity(a: String, b: String): Boolean {
        val left = parseCookieHeader(a)
        val right = parseCookieHeader(b)
        val leftSid = left["sessionid"].orEmpty()
        val leftSs = left["sessionid_ss"].orEmpty()
        val rightSid = right["sessionid"].orEmpty()
        val rightSs = right["sessionid_ss"].orEmpty()
        if (leftSid.isNotEmpty() && rightSid.isNotEmpty() && leftSid != rightSid) return false
        if (leftSs.isNotEmpty() && rightSs.isNotEmpty() && leftSs != rightSs) return false
        return (leftSid.isNotEmpty() && leftSid == rightSid) || (leftSs.isNotEmpty() && leftSs == rightSs)
    }

    /** 从 Cookie 里取设备身份（`device_id` / `web_id` / `tea_uuid` / `fp` / `ttwid`）。 */
    fun clientInfoFromCookie(cookie: String): JsonObject {
        val map = parseCookieHeader(cookie)
        var deviceId = pickNumeric(map, "device_id", "deviceid", "s_v_web_id_number")
        var webId = pickNumeric(map, "web_id", "webid")
        if (webId.isEmpty()) webId = deviceId
        if (deviceId.isEmpty()) deviceId = webId
        var teaUuid = pickNumeric(map, "tea_uuid", "user_unique_id", "uuid")
        if (teaUuid.isEmpty()) teaUuid = deviceId
        val fp = map["s_v_web_id"] ?: map["fp"].orEmpty()
        val ttwid = map["ttwid"].orEmpty()
        return JsonObject().apply {
            if (deviceId.isNotEmpty()) addProperty("deviceId", deviceId)
            if (webId.isNotEmpty()) addProperty("webId", webId)
            if (teaUuid.isNotEmpty()) addProperty("teaUuid", teaUuid)
            if (fp.isNotEmpty()) addProperty("fingerprint", fp)
            if (ttwid.isNotEmpty()) addProperty("ttwid", ttwid)
        }
    }

    private fun pickNumeric(map: Map<String, String>, vararg keys: String): String {
        for (key in keys) {
            val value = map[key] ?: continue
            if (value.matches(Regex("[1-9][0-9]*"))) return value
        }
        return ""
    }

    /**
     * 把响应里的 `Set-Cookie` 合并进现有 Cookie 串；没有实际变化返回 null。
     *
     * 三件事必须做对：
     * 1. **删除语义**：`Max-Age=0` 或值为 `deleted` 表示上游要求删掉这个 Cookie，
     *    当成普通赋值会把已登出的会话又写回去；
     * 2. **`Max-Age` 优先于 `Expires`**（RFC 6265 §5.3），两者同时给时以前者为准；
     * 3. **异域 Domain 丢弃**：第三方 Cookie 混进来会污染整串会话。
     */
    fun mergeSetCookies(existing: String, setCookies: List<String>): String? {
        if (setCookies.isEmpty()) return null
        val merged = parseCookieHeader(existing)
        var changed = false
        for (raw in setCookies) {
            if (raw.isBlank() || isForeignCookieDomain(raw)) continue
            val semi = raw.indexOf(';')
            val pair = (if (semi >= 0) raw.substring(0, semi) else raw).trim()
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (name.isEmpty() || hasControlChars(name) || hasControlChars(value)) continue
            if (isExpiredSetCookie(raw, value)) {
                if (merged.remove(name) != null) changed = true
                continue
            }
            if (merged[name] != value) {
                merged[name] = value
                changed = true
            }
        }
        if (!changed) return null
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun isForeignCookieDomain(raw: String): Boolean {
        val parts = raw.split(';')
        for (index in 1 until parts.size) {
            val attr = parts[index].trim()
            val eq = attr.indexOf('=')
            if (eq <= 0) continue
            if (!attr.substring(0, eq).trim().equals("domain", ignoreCase = true)) continue
            var domain = attr.substring(eq + 1).trim().lowercase(Locale.ROOT)
            while (domain.startsWith(".")) domain = domain.substring(1)
            if (domain.isEmpty()) continue
            if (domain != "doubao.com" && !domain.endsWith(".doubao.com") &&
                domain != "127.0.0.1" && domain != "localhost"
            ) {
                return true
            }
        }
        return false
    }

    private fun isExpiredSetCookie(raw: String, value: String): Boolean {
        if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) return true
        val now = System.currentTimeMillis()
        var hasMaxAge = false
        var maxAgeExpired = false
        var expiresExpired = false
        val parts = raw.split(';')
        for (index in 1 until parts.size) {
            val attr = parts[index].trim()
            val eq = attr.indexOf('=')
            if (eq <= 0) continue
            val key = attr.substring(0, eq).trim()
            val v = attr.substring(eq + 1).trim()
            when {
                key.equals("max-age", ignoreCase = true) -> {
                    val seconds = v.toLongOrNull() ?: continue
                    hasMaxAge = true
                    maxAgeExpired = seconds <= 0L
                }
                key.equals("expires", ignoreCase = true) && v.isNotEmpty() -> {
                    expiresExpired = parseExpires(v)?.let { it <= now } ?: false
                }
            }
        }
        return if (hasMaxAge) maxAgeExpired else expiresExpired
    }

    private val EXPIRES_PATTERNS = listOf(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEE, d MMM yyyy HH:mm:ss zzz",
        "EEE, dd-MMM-yyyy HH:mm:ss zzz",
        "EEE, d-MMM-yyyy HH:mm:ss zzz",
        "EEE, dd-MMM-yy HH:mm:ss zzz",
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
    )

    private fun parseExpires(text: String): Long? {
        for (pattern in EXPIRES_PATTERNS) {
            val parsed = runCatching {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("GMT")
                format.isLenient = false
                format.parse(text)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun hasControlChars(text: String): Boolean =
        text.any { it.code < 0x20 || it.code == 0x7f }

    /** 提取响应里全部 `Set-Cookie`（多值，`HttpURLConnection` 会按同名头合并成 List）。 */
    fun extractSetCookies(conn: HttpURLConnection): List<String> {
        val headers = conn.headerFields ?: return emptyList()
        val out = ArrayList<String>()
        for ((key, values) in headers) {
            if (key == null || !key.equals("set-cookie", ignoreCase = true)) continue
            for (value in values.orEmpty()) {
                if (value.isNotBlank()) out.add(value.trim())
            }
        }
        return out
    }

    // ------------------------------------------------------------------ URL / 头

    /**
     * 拼一个带固定查询参数的 URL。
     *
     * 账号侧参数（`web_id` / `device_id` / `ttwid` / `region`）只在账号有值时带 ——
     * 空串传上去会被上游当成「设备号为空」，反而更容易触发风控。
     */
    fun buildUrl(
        account: JsonObject?,
        path: String,
        extraParams: Map<String, String>? = null,
        baseUrlOverride: String = "",
    ): String {
        var origin = baseUrlOverride.ifEmpty { BASE }
        while (origin.endsWith("/")) origin = origin.dropLast(1)
        val query = LinkedHashMap<String, String>()
        query["aid"] = "497858"
        query["real_aid"] = "497858"
        query["device_platform"] = "web"
        query["doubao_device_platform"] = "web"
        query["version_code"] = "20800"
        query["language"] = "zh"
        query["samantha_web"] = "1"
        query["use-olympus-account"] = "1"
        query["pkg_type"] = "release_version"
        query["web_platform"] = "browser"

        if (account != null) {
            val webId = account.stringOrNull("webId").orEmpty()
            val deviceId = account.stringOrNull("deviceId").orEmpty().ifEmpty { webId }
            val teaUuid = account.stringOrNull("teaUuid").orEmpty().ifEmpty { webId }
            val fp = account.stringOrNull("fingerprint").orEmpty()
            val ttwid = account.stringOrNull("ttwid").orEmpty()
            val country = account.stringOrNull("country").orEmpty()
            if (webId.isNotEmpty()) query["web_id"] = webId
            if (deviceId.isNotEmpty()) query["device_id"] = deviceId
            if (teaUuid.isNotEmpty()) query["tea_uuid"] = teaUuid
            if (fp.isNotEmpty()) query["fp"] = fp
            if (ttwid.isNotEmpty()) query["ttwid"] = ttwid
            query["tz_name"] = TimeZone.getDefault().id
            if (country.isNotEmpty()) {
                query["region"] = country
                query["sys_region"] = country
            }
        }
        extraParams?.let { query.putAll(it) }

        val builder = StringBuilder(origin)
        builder.append(if (path.startsWith("/")) path else "/$path")
        builder.append('?')
        var first = true
        for ((key, value) in query) {
            if (!first) builder.append('&')
            first = false
            builder.append(URLEncoder.encode(key, "UTF-8")).append('=').append(URLEncoder.encode(value, "UTF-8"))
        }
        return builder.toString()
    }

    /** 标准请求头（少一个都可能被当成异常客户端）。 */
    fun standardHeaders(cookie: String, accept: String): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["Agw-Js-Conv"] = "str"
        headers["Origin"] = BASE
        headers["Referer"] = "$BASE/"
        headers["User-Agent"] = UA
        headers["Accept"] = accept.ifEmpty { "application/json" }
        // SSE 必须显式不压缩：上游会把整轮 gzip 到末尾才 flush，流式会一直等到结束
        headers["Accept-Encoding"] = if (accept == "text/event-stream") "identity" else "gzip"
        headers["Connection"] = "close"
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        return headers
    }

    fun accountCookie(account: JsonObject?): String {
        if (account == null) return ""
        val cookie = account.stringOrNull("cookie").orEmpty()
        return (cookie.ifEmpty { account.stringOrNull("token").orEmpty() }).trim()
    }

    // ------------------------------------------------------------------ HTTP

    /** 一次 JSON 调用，返回 `data` 对象；`Set-Cookie` 交给 [onSetCookies]。 */
    fun apiJson(
        account: JsonObject,
        path: String,
        body: JsonObject? = null,
        extraParams: Map<String, String>? = null,
        baseUrlOverride: String = "",
        onSetCookies: (List<String>) -> Unit = {},
    ): JsonObject {
        val url = buildUrl(account, path, extraParams, baseUrlOverride)
        val cookie = accountCookie(account)
        val conn = HttpSupport.open(
            url = url,
            method = if (body == null) "GET" else "POST",
            headers = standardHeaders(cookie, "application/json"),
            body = body?.toString(),
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            allowCompression = true,
        )
        val status: Int
        val text: String
        try {
            status = conn.responseCode
            if (status in 200..299) {
                val cookies = extractSetCookies(conn)
                if (cookies.isNotEmpty()) onSetCookies(cookies)
            }
            text = readMaybeGzip(conn, status >= 400, 1 shl 20)
        } finally {
            conn.disconnect()
        }
        if (status !in 200..299) {
            val errorObj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: JsonObject().apply { addProperty("message", "HTTP $status") }
            throw mapUpstreamError(errorObj, status, account)
        }
        val parsed = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw Failure(502, "invalid_response", "豆包返回的不是合法 JSON")
        val bizCode = parsed.stringOrNull("code").orEmpty()
        if ((bizCode.isNotEmpty() && bizCode != "0") || parsed.stringOrNull("message").orEmpty() == "error") {
            val data = parsed.objOrNull("data")
            val errorPayload = if (data != null && data.has("error_code")) data else parsed
            throw mapUpstreamError(errorPayload, 502, account)
        }
        return parsed.objOrNull("data") ?: throw Failure(502, "invalid_response", "豆包响应缺少 data 字段")
    }

    /** 一次 HTML 调用（`/chat/` 的 SSR 里有模型目录），最多跟 3 跳同域重定向。 */
    fun apiHtml(
        account: JsonObject,
        path: String,
        baseUrlOverride: String = "",
        onSetCookies: (List<String>) -> Unit = {},
    ): String {
        var url = buildUrl(account, path, null, baseUrlOverride)
        val cookie = accountCookie(account)
        repeat(3) {
            val conn = HttpSupport.open(
                url = url,
                method = "GET",
                headers = standardHeaders(cookie, "text/html"),
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
                allowCompression = true,
            )
            val status: Int
            var text = ""
            try {
                status = conn.responseCode
                if (status in 200..299) {
                    val cookies = extractSetCookies(conn)
                    if (cookies.isNotEmpty()) onSetCookies(cookies)
                }
                if (status == 301 || status == 302 || status == 307 || status == 308) {
                    val location = conn.getHeaderField("Location").orEmpty().trim()
                    if (location.isNotEmpty()) {
                        val next = runCatching { URI(url).resolve(location) }.getOrNull()
                        val host = next?.host?.lowercase(Locale.ROOT).orEmpty()
                        // 只跟同域：跨域跳转多半是被劫持或登录页，跟过去拿不到模型目录
                        if (host == "www.doubao.com" || host == "127.0.0.1") {
                            url = next.toString()
                            return@repeat
                        }
                    }
                }
                text = readMaybeGzip(conn, status >= 400, 4 shl 20)
                if (status !in 200..299) {
                    throw Failure(if (status >= 400) status else 502, "upstream_error", "获取豆包页面失败（HTTP $status）")
                }
                return text
            } finally {
                conn.disconnect()
            }
        }
        throw Failure(502, "upstream_error", "获取豆包页面重定向过多")
    }

    private fun readMaybeGzip(conn: HttpURLConnection, useError: Boolean, limit: Int): String {
        val raw = try {
            if (useError) conn.errorStream else conn.inputStream
        } catch (_: Exception) {
            conn.errorStream
        } ?: return ""
        val stream = if (conn.contentEncoding.orEmpty().equals("gzip", ignoreCase = true)) {
            runCatching { GZIPInputStream(raw) as java.io.InputStream }.getOrDefault(raw)
        } else {
            raw
        }
        return stream.use { HttpSupport.readLimited(it, limit) }
    }

    // ------------------------------------------------------------------ 错误映射

    /**
     * 上游错误码 → 我们的错误。
     *
     * 码表是实测出来的（见类注释里的来源），**不要按 HTTP 状态猜**：
     * 上游把「登录失效」和「风控」都放在 200 响应体的 `error_code` 里，
     * 只看 HTTP 状态会把这两种都当成成功。
     */
    fun mapUpstreamError(payload: JsonObject?, fallbackStatus: Int, account: JsonObject? = null): Failure {
        var code = 0L
        var message = ""
        if (payload != null) {
            payload.objOrNull("error")?.let { error ->
                code = error.get("code")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asLong }.getOrNull()
                } ?: 0L
                message = error.stringOrNull("message").orEmpty()
            }
            if (code == 0L) {
                code = payload.get("error_code")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asLong }.getOrNull()
                } ?: payload.get("code")?.takeIf { it.isJsonPrimitive }?.let {
                    runCatching { it.asLong }.getOrNull()
                } ?: 0L
            }
            if (message.isEmpty()) {
                message = payload.stringOrNull("error_msg").orEmpty()
                    .ifEmpty { payload.stringOrNull("message").orEmpty() }
                    .ifEmpty { payload.stringOrNull("msg").orEmpty() }
            }
            if (message.isEmpty()) {
                message = payload.objOrNull("error_details")?.stringOrNull("error_message").orEmpty()
            }
        }
        message = scrubSecrets(message, account).trim().ifEmpty { "豆包上游返回错误" }

        var status = if (fallbackStatus >= 400) fallbackStatus else 502
        var ourCode = "upstream_error"
        when (code) {
            710012000L -> { status = 401; ourCode = "sign_in_required" }
            710012001L -> { status = 401; ourCode = "sign_in_expired" }
            710010202L, 710020202L -> { status = 400; ourCode = "invalid_param" }
            710022004L -> { status = 403; ourCode = "captcha_required" }
            710012004L -> { status = 429; ourCode = "rate_limited" }
            710010702L -> { status = 403; ourCode = "checkin_rejected" }
        }

        val decision = readDecision(payload)
        val challenge = code == 710022004L || (code == 710012004L && decision != null)
        if (challenge) ourCode = "captcha_required"

        val hint = when {
            challenge -> {
                val subtype = decision?.stringOrNull("subtype").orEmpty()
                when {
                    Regex("(?i).*(device|session|fingerprint).*").containsMatchIn(subtype) ->
                        "请求缺少有效设备标识，请重新登录豆包工作账号"
                    Regex("(?i).*(rate|frequen|speed).*").containsMatchIn(subtype) ->
                        "请求频率过高触发风控，请暂停几分钟后再试"
                    else -> "豆包要求人工验证：请打开 $LOGIN_URL 手动发一句话过掉验证后再试"
                }
            }
            ourCode == "sign_in_required" || ourCode == "sign_in_expired" -> "豆包工作登录态已失效，请重新登录"
            ourCode == "invalid_param" -> "豆包拒绝了请求参数（常见原因是单条内容超长），请精简上下文后重试"
            ourCode == "rate_limited" -> "豆包侧限流，请稍后再试"
            ourCode == "checkin_rejected" ->
                "签到只能在豆包电脑版完成，网页接口会被服务端拒绝，这里只显示状态不代签"
            else -> ""
        }
        var text = if (hint.isEmpty()) message else "$message（$hint）"
        if (text.length > 360) text = text.take(360)
        val expired = status == 401 || ourCode == "sign_in_required" || ourCode == "sign_in_expired"
        return Failure(status, ourCode, text, expired, challenge, code)
    }

    private fun readDecision(payload: JsonObject?): JsonObject? {
        if (payload == null) return null
        val extra = payload.objOrNull("extra")
        val raw = if (extra != null && extra.has("decision")) extra.get("decision") else payload.get("decision")
        if (raw == null || raw.isJsonNull) return null
        if (raw.isJsonObject) return raw.asJsonObject
        if (raw.isJsonPrimitive && raw.asJsonPrimitive.isString) {
            return runCatching { JsonParser.parseString(raw.asString).asJsonObject }.getOrNull()
        }
        return null
    }

    // ------------------------------------------------------------------ 脱敏

    private val SECRET_KV = Regex(
        "(?i)([\"']?\\b(?:cookie|set-cookie|authorization|sessionid_ss|sessionid|session_id|sid_tt|" +
            "sid_guard|odin_tt|uid_tt|sso_uid_tt|mstoken|ttwid|passport_csrf_token|api[_-]?key|" +
            "access[_-]?token|refresh[_-]?token|secret|token)[\"']?\\s*[=:]\\s*[\"']?)(?:Bearer\\s+)?" +
            "([^\\s;,\"'&\\r\\n}]{4,})",
    )
    private val SECRET_BEARER = Regex("(?i)\\b(Bearer)\\s+([A-Za-z0-9._~+/=-]{8,})")
    private val SECRET_SK = Regex("\\b(sk-[A-Za-z0-9_-]{8,}|sk_[A-Za-z0-9_-]{8,})")
    private val SECRET_JWT = Regex("\\beyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\b")
    private val SECRET_URL_QUERY = Regex("(https?://[^\\s\"'<>?]+)\\?[^\\s\"'<>]+")

    /** 把上游回显或异常里可能出现的 Cookie / 令牌打码（日志与错误提示都要过一遍）。 */
    fun scrubSecrets(text: String?, account: JsonObject? = null): String {
        if (text.isNullOrEmpty()) return ""
        var out: String = text
        if (account != null) {
            val fields = listOf("cookie", "sessionid", "sessionid_ss", "msToken", "mstoken", "token", "refresh_token", "apiKey")
            for (field in fields) {
                val value = account.stringOrNull(field).orEmpty().trim()
                if (value.length >= 6) out = out.replace(value, "[REDACTED]")
            }
            val cookie = account.stringOrNull("cookie").orEmpty()
            if (cookie.isNotEmpty()) {
                for (part in cookie.split(';')) {
                    val eq = part.indexOf('=')
                    if (eq <= 0 || eq + 1 >= part.length) continue
                    val value = part.substring(eq + 1).trim()
                    if (value.length >= 8) out = out.replace(value, "[REDACTED]")
                }
            }
        }
        out = SECRET_URL_QUERY.replace(out) { "${it.groupValues[1]}?[REDACTED]" }
        out = SECRET_BEARER.replace(out) { "${it.groupValues[1]} [REDACTED]" }
        out = SECRET_SK.replace(out, "[REDACTED]")
        out = SECRET_JWT.replace(out, "[REDACTED]")
        out = SECRET_KV.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        return out
    }

    // ------------------------------------------------------------------ 风控冷却

    private val challengeUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastProbeAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val accountLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** 该账号还要冷却多久（毫秒）；0 表示不在冷却中。 */
    fun challengeLeft(accountKey: String): Long {
        if (accountKey.isEmpty()) return 0
        val until = challengeUntil[accountKey] ?: return 0
        val left = until - System.currentTimeMillis()
        if (left <= 0) {
            challengeUntil.remove(accountKey, until)
            return 0
        }
        return left
    }

    fun noteChallenge(accountKey: String, durationMs: Long) {
        if (accountKey.isEmpty()) return
        val now = System.currentTimeMillis()
        val target = now + maxOf(30_000L, durationMs)
        challengeUntil.merge(accountKey, target) { old, new -> maxOf(old, new) }
        lastProbeAt[accountKey] = now
    }

    fun clearChallenge(accountKey: String) {
        if (accountKey.isEmpty()) return
        challengeUntil.remove(accountKey)
        lastProbeAt.remove(accountKey)
    }

    /**
     * 冷却期内探测一次「风控是否已解除」。
     *
     * 限频到 [PROBE_INTERVAL_MS]：探测本身也会被计进风控，探得太勤只会把冷却期越拖越长。
     */
    fun probeChallengeIfDue(account: JsonObject, accountKey: String, baseUrlOverride: String = ""): Boolean {
        if (challengeLeft(accountKey) <= 0) return true
        val now = System.currentTimeMillis()
        val prev = lastProbeAt[accountKey]
        if (prev != null && now - prev < PROBE_INTERVAL_MS) return false
        lastProbeAt[accountKey] = now
        return try {
            apiJson(account, "/alice/user/launch", JsonObject(), null, baseUrlOverride)
            clearChallenge(accountKey)
            true
        } catch (f: Failure) {
            if (f.captchaRequired || f.status == 403 || f.status == 429) {
                challengeUntil.merge(accountKey, System.currentTimeMillis() + PROBE_INTERVAL_MS) { old, new ->
                    maxOf(old, new)
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /** 账号级串行锁：同一账号的 Cookie 轮换必须串行，否则并发请求会互相覆盖会话。 */
    fun accountLock(accountKey: String): Any {
        val key = accountKey.ifEmpty { "default" }
        return accountLocks.computeIfAbsent(key) { Any() }
    }
}
