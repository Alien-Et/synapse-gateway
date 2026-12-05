package io.synapse.core.provider.meoo

import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * 秒悟（阿里云 oneday）短信登录客户端 —— 纯 HTTP，不依赖 WebView。
 *
 * 链路：
 * 1. GET  `passport.aliyun.com/havanaone/login/login.htm` → 拿会话 Cookie、`_csrf`、随机 `state`；
 * 2. POST `/havanaone/loginLegacy/sms/sendSms.do` → 拿 `smsToken`；
 * 3. POST `/havanaone/loginLegacy/sms/login.do` → 拿 `st` / `stEncrypt`；
 * 4. GET  `account.aliyun.com/login/login_aliyun.htm?st=...&ssoParams=...` → 阿里 CAS 换 code；
 * 5. GET  `meoo.com/aliyunLogin?code=...&state=...` → 拿秒悟会话 Cookie。
 *
 * Cookie 必须按域名隔离：passport.aliyun.com 与 account.aliyun.com 都有 JSESSIONID，
 * 混用一个 Map 会互相覆盖，这是之前 SSO 一直换不到票的隐蔽原因之一。
 */
object MeooSmsClient {
    /**
     * 设备画像 —— 全部取**真机真值**，不再伪装成 PC。
     *
     * 真实成功抓包（Opera on Android，2026-11-25 13:04）：
     * ```
     * navUserAgent = Mozilla/5.0 (Linux; Android 10; K) ... Chrome/156.0.0.0 Mobile Safari/537.36 OPR/104.0.0.0
     * navPlatform  = Linux armv81
     * screenPixel  = 360x792
     * ```
     *
     * 要命的是**自洽**：请求头里的 `sec-ch-ua-platform: "Android"` 由 WebView 引擎按真实平台下发，
     * `setUserAgentString` 改不动。以前 UA 伪装成 Windows、client hint 却说 Android，
     * 风控（阿里 baxia）一眼看穿是伪造浏览器 —— 整条链一个本机画像贯穿才是最省事的。
     */
    data class DeviceProfile(
        val userAgent: String,
        val navPlatform: String,
        val screenPixel: String,
    ) {
        companion object {
            /** 兜底值：与本机 WebView（Chrome 159 / arm64-v8a / 1080x2370@480dpi）一致。 */
            val DEFAULT = DeviceProfile(
                userAgent = "Mozilla/5.0 (Linux; Android 16; PJE110) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
                navPlatform = "Linux armv8l",
                screenPixel = "360x792",
            )
        }
    }

    /**
     * 设备画像。App 侧在 WebView 就绪后把**真机真值**（UA / platform / screen）读出来写进来，
     * 原生通道与浏览器内核通道共用同一份，保证整条链自洽。
     */
    @Volatile
    var deviceProfile: DeviceProfile = DeviceProfile.DEFAULT

    data class Session(
        val cookies: MutableMap<String, StoredCookie> = LinkedHashMap(),
        var csrf: String = "",
        var smsToken: String = "",
        var umidToken: String = "",
        var bxUa: String = "",
        var bxUmidToken: String = "",
        var ssoParamsRaw: String = "",
        var state: String = randomHex(16),
        val traceId: String = randomHex(16),
        /** 真实落地页 URL（account.aliyun.com 前置跳转后的 passport 登录页）。 */
        var loginPageUrl: String = "",
        /**
         * `account.aliyun.com/sso/login.htm?...` 的完整 URL（含服务端 state）。
         * 换票那一跳的 Referer 必须是它——真实抓包如此，服务端据此认出这是 oneday 的 SSO 回调流程。
         */
        var ssoUrl: String = "",
        /** 服务端下发的 oauth 参数 JSON（含 state / redirect_uri）。 */
        var oauthParams: String = "",
        /** 本次会话使用的设备画像（真机真值）。 */
        var device: DeviceProfile = DeviceProfile.DEFAULT,
    ) {
        fun passportCookieHeader(): String = cookies.values
            .filter { "passport.aliyun.com" == it.domain || "passport.aliyun.com".endsWith(".${it.domain}") }
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    data class StoredCookie(
        val name: String,
        val value: String,
        val domain: String,
    )

    data class LoginTicket(
        val st: String,
        val stEncrypt: String,
        val phone: String,
        val code: String,
        val state: String,
        val traceId: String = "",
        /**
         * login.do 响应里的 `returnUrl`（带 oauth 参数与 st）。
         * 这是换票链的**第一跳**：服务端校验 st 并在这里下发 account 域全局票，再 302 到
         * `login_aliyun.htm`（不带 oauth）→ 302 到 `meoo.com/aliyunLogin`。
         * 少了这一跳，account 域没有全局票，换票会被踢回 www.aliyun.com。
         */
        val returnUrl: String = "",
    )

    data class LoginResult(
        val cookie: String,
        val callbackUrl: String,
    )

    class LoginException(message: String) : Exception(message)

    /**
     * 诊断钩子：把关键响应的**形状**写出去（字段名 + 值长度 + 短值），
     * 绝不输出 token / st 这类敏感值本身。App 侧接到本地诊断文件。
     */
    @Volatile
    var responseLogger: ((String, String) -> Unit)? = null

    private fun logShape(tag: String, body: String) {
        runCatching { responseLogger?.invoke(tag, shapeOf(body)) }
    }

    /** 只描述响应形状：字段名、值长度；短值（≤ 12 字符）才给原文。 */
    private fun shapeOf(body: String): String =
        runCatching {
            val json = JsonParser.parseString(body).asJsonObject
            buildString {
                fun walk(prefix: String, obj: com.google.gson.JsonObject) {
                    obj.keySet().forEach { key ->
                        val value = obj.get(key)
                        when {
                            value.isJsonObject -> {
                                append("$prefix$key={")
                                walk("$prefix  ", value.asJsonObject)
                                append("}")
                            }
                            value.isJsonArray -> append("$prefix$key=[${value.asJsonArray.size()}]")
                            else -> {
                                val text = runCatching { value.asString }.getOrDefault("")
                                append("$prefix$key(")
                                if (text.length <= 12) {
                                    append(text)
                                } else {
                                    append(text.take(12)).append("…len=").append(text.length)
                                }
                                append(")")
                            }
                        }
                    }
                }
                walk("", json)
            }
        }.getOrElse { "shape-parse-failed(len=${body.length})" }

    private const val PASSPORT = "https://passport.aliyun.com"
    private const val PASSPORT_ROOT = "https://passport.aliyun.com/"
    private const val ACCOUNT = "https://account.aliyun.com"
    private const val ACCOUNT_ROOT = "https://account.aliyun.com/"
    private const val MEOO = "https://meoo.com"
    private const val REDIRECT_URI = "https://meoo.com/aliyunLogin"

    /** 真实抓包：JSON 接口（sendSms.do / login.do）的 Accept。 */
    private const val ACCEPT_JSON = "application/json, text/plain, */*"

    /** baxia 版本号（与真实抓包里 URL 参数 `_bx-v` 和请求头 `bx-v` 一致）。 */
    private const val BX_VERSION = "2.5.11"

    /** 真实抓包：HTML 页面（sso/login.htm、login_aliyun.htm、pass/add、秒悟回调）的 Accept。 */
    private const val ACCEPT_HTML =
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
    /**
     * 表单里的 `navUserAgent` / `navPlatform` / `screenPixel` 一律取**真机真值**（见 [DeviceProfile]）。
     * 真实网页端（移动浏览器）就是把它们写成自己浏览器的真实值，
     * 改成 PC 画像反而与请求头里的 `sec-ch-ua-platform` 打架。
     */
    private val SECURE_RANDOM = SecureRandom()

    private fun returnUrl(): String =
        "$ACCOUNT/login/login_aliyun.htm?ft=pc_pwd_m&log_channel=indep&log_platform=h5" +
            "&login_log_entrance=official_new&register_method=mobile_login2reg" +
            "&log_biz=oneday&login_method=sms_login&log_entrance=official_new"

    /**
     * 第 1 步：建立会话。
     *
     * 真实网页端链路是 `meoo.com → account.aliyun.com/sso/login.htm → passport.aliyun.com/.../login.htm`，
     * 中间那跳会下发 account 域的 csrf / partitioned_cookie_flag 等，并把**服务端生成的 oauth 参数**
     * （含 state）带进 passport 登录页 URL。原生以前直接自建 passport URL，等于绕过这一跳。
     *
     * 这里先走真实链路；落不到 passport 登录页时回退到自建 URL，保证链路仍能继续。
     */
    fun prepare(): Session {
        val session = Session()
        session.device = deviceProfile
        val (landing, html) = followToPassportLogin(session)
        val csrf = Regex("\"loginFormData\":\\{[^}]*\"_csrf\":\"([0-9a-f]+)\"")
            .find(html)?.groupValues?.get(1)
            ?: throw LoginException("登录页没有 _csrf（页面结构可能改了）")
        session.csrf = csrf
        session.loginPageUrl = landing
        session.oauthParams = extractOauthParams(landing)
        if (session.oauthParams.isNotBlank()) {
            // state 必须用服务端下发的，否则 meoo 回调时对不上。
            val remoteState = Regex("\"state\"\\s*:\\s*\"([^\"]+)\"")
                .find(session.oauthParams)?.groupValues?.get(1)
            if (!remoteState.isNullOrBlank()) session.state = remoteState
        } else {
            session.oauthParams = ssoParams(session)
        }
        session.ssoParamsRaw = session.oauthParams
        session.umidToken = Regex("\"umidToken\":\"([^\"]+)\"").find(html)?.groupValues?.get(1).orEmpty()
        return session
    }

    /**
     * 走真实前置跳转链，落到 passport 登录页并返回（落地 URL, 页面 HTML）。
     *
     * 入口是 `meoo.com/api/auth/login_redirect`——真实网页端就是从这里点进阿里 SSO 的，
     * 这一跳同时建立 **meoo 域的访客 cookie**（`__meeo_device_id__` 等）。
     * 少了它，最后回调 `meoo.com/aliyunLogin` 时服务端认不出访客，就只会回一个页面而不下发 `oneday_sid`。
     *
     * 落不到 passport 登录页时回退到自建 URL，保证链路仍能继续。
     */
    private fun followToPassportLogin(session: Session): Pair<String, String> {
        var url = "$MEOO/api/auth/login_redirect?redirect=%2F"
        // 起始文档 = 秒悟首页；整条重定向链里 Referer 一直是它，跨域时退化为 origin。
        val refererDoc = "$MEOO/"
        for (step in 0 until 12) {
            // passport 登录页是 sso 页里的 **iframe**，Referer 指向父文档（sso 页）；
            // 其它跳都是重定向，Referer 指向原始文档。
            val referer = if (isPassportLogin(url)) {
                session.ssoUrl.ifBlank { refererDoc }
            } else {
                refererFor(url, refererDoc)
            }
            val (status, location, body) = request(GET, url, session, referer = referer)
            // 记下 SSO 那一跳的 URL：换票时的 Referer 必须是它。
            if (isSsoLogin(url)) session.ssoUrl = url
            val next = when {
                status in 300..399 && !location.isNullOrBlank() -> resolve(url, location)
                else -> findRedirectInBody(body, url)
            }
            if (isPassportLogin(url) && status !in 300..399) return url to body
            if (next.isNullOrBlank() || next == url) break
            url = next
        }
        val fallback = if (isPassportLogin(url)) url else loginPageUrl(session)
        val (_, _, html) = request(GET, fallback, session)
        return fallback to html
    }

    private fun isPassportLogin(url: String): Boolean =
        runCatching {
            val u = URL(url)
            u.host == "passport.aliyun.com" && u.path.contains("/havanaone/login/login.htm")
        }.getOrDefault(false)

    private fun isSsoLogin(url: String): Boolean =
        runCatching {
            val u = URL(url)
            u.host == "account.aliyun.com" && u.path.contains("/sso/login.htm")
        }.getOrDefault(false)

    /**
     * 从落地页 URL 里取服务端下发的 oauth 参数 JSON。
     * 参数名可能被改，不按名字猜，按「值是含 client_id 的 JSON 对象」识别。
     */
    private fun extractOauthParams(url: String): String {
        val query = runCatching { URL(url).query }.getOrNull().orEmpty()
        if (query.isBlank()) return ""
        return query.split("&")
            .mapNotNull { part ->
                val value = part.substringAfter('=', "")
                runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrNull()
            }
            .firstOrNull { it.startsWith("{") && it.contains("client_id") }
            .orEmpty()
    }

    /** 第 2 步：发短信。返回的 session 里带 smsToken，必须保存。 */
    fun sendSms(session: Session, phone: String, ccode: String): Session {
        val (_, _, body) = request(
            method = POST,
            url = "$PASSPORT/havanaone/loginLegacy/sms/sendSms.do?_bx-v=2.5.11",
            session = session,
            form = baseForm(session, phone, ccode),
            // 真实抓包：发码是 passport 登录页里的同源 XHR，Referer 就是 passport 根路径。
            referer = PASSPORT_ROOT,
            accept = ACCEPT_JSON,
        )
        logShape("sendSms", body)
        return parseSendSmsResponse(body, session)
    }

    /** 发码请求体（浏览器内核通道复用，与原生通道同一份字段）。 */
    fun sendSmsBody(session: Session, phone: String, ccode: String): String =
        baseForm(session, phone, ccode).entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    /** 解析 sendSms.do 响应，取出 smsToken。 */
    fun parseSendSmsResponse(body: String, session: Session): Session {
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (json == null || json.get("hasError")?.asBoolean != false) {
            throw LoginException("发送验证码失败：$body")
        }
        val data = runCatching {
            json.getAsJsonObject("content").getAsJsonObject("data")
        }.getOrNull() ?: throw LoginException("发送验证码响应异常：$body")
        if (data.get("apiResult")?.asBoolean != true) {
            throw LoginException("发送验证码被拒绝：$body")
        }
        session.smsToken = data.get("smsToken")?.asString.orEmpty()
        if (session.smsToken.isBlank()) throw LoginException("响应里没有 smsToken")
        return session
    }

    /** 第 3 步：校验验证码，拿到 CAS `st`，并预取阿里全局登录票。 */
    fun login(session: Session, phone: String, code: String, ccode: String): LoginTicket {
        val (_, _, body) = request(
            method = POST,
            url = "$PASSPORT/havanaone/loginLegacy/sms/login.do?_bx-v=2.5.11",
            session = session,
            form = loginForm(session, phone, code, ccode),
            // 真实抓包：登录同样是 passport 登录页里的同源 XHR。
            referer = PASSPORT_ROOT,
            accept = ACCEPT_JSON,
        )
        logShape("login", body)
        return parseLoginResponse(body, session, phone, code)
    }

    /** 登录请求体（浏览器内核通道复用）。 */
    fun loginBody(session: Session, phone: String, code: String, ccode: String): String =
        loginForm(session, phone, code, ccode).entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

    // WebReverse 真实抓包：login.do 只提交 5 个字段，不带 sendSms 阶段的设备指纹。
    private fun loginForm(
        session: Session,
        phone: String,
        code: String,
        ccode: String,
    ): Map<String, String> =
        linkedMapOf(
            "loginId" to phone,
            "phoneCode" to ccode,
            "countryCode" to "CN",
            "smsCode" to code,
            "smsToken" to session.smsToken,
        )

    /**
     * 解析 login.do 响应：成功给出 `st` / `stEncrypt`；触发阿里风控时抛出带验证地址的异常。
     * 浏览器内核通道拿到响应体后走这里，与原生通道共用一套判定。
     */
    fun parseLoginResponse(body: String, session: Session, phone: String, code: String): LoginTicket {
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        if (json == null || json.get("hasError")?.asBoolean != false) {
            throw LoginException("验证码校验失败：$body")
        }
        val data = runCatching {
            json.getAsJsonObject("content").getAsJsonObject("data")
        }.getOrNull() ?: throw LoginException("登录响应异常：$body")
        if (runCatching { data.get("redirect")?.asBoolean }.getOrDefault(false) == true) {
            val riskUrl = runCatching { data.get("redirectUrl")?.asString }.getOrNull().orEmpty()
            throw LoginException(
                "验证码已提交，但阿里云触发风控验证（不是验证码错误）。" +
                    if (riskUrl.isBlank()) "" else "验证地址：$riskUrl",
            )
        }
        // PC 形态的风控走 iframeRedirect 字段（网页端把它塞进 iframe 的 mini_login_check 页）。
        if (runCatching { data.get("iframeRedirect")?.asBoolean }.getOrDefault(false) == true) {
            val riskUrl = runCatching { data.get("iframeRedirectUrl")?.asString }.getOrNull().orEmpty()
            throw LoginException(
                "验证码已提交，但阿里云触发风控验证（不是验证码错误）。" +
                    if (riskUrl.isBlank()) "" else "验证地址：$riskUrl" +
                    "（本次请求 Cookie：${cookieNames(session, "passport.aliyun.com")}）",
            )
        }
        val loginResult = runCatching { data.get("loginResult")?.asString }.getOrNull()
        if (loginResult != "success") {
            val detail = listOf("message", "errorMsg", "msg", "resultMessage", "tips", "loginResult")
                .firstNotNullOfOrNull { key ->
                    runCatching {
                        when {
                            data.has(key) -> data.get(key).asString
                            json.has(key) -> json.get(key).asString
                            else -> null
                        }
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                }
            throw LoginException(
                buildString {
                    append("登录被上游拒绝")
                    if (!detail.isNullOrBlank()) append("：$detail")
                    append("（响应：")
                    append(body.take(500))
                    append("）")
                },
            )
        }
        val st = data.get("st")?.asString.orEmpty()
        if (st.isBlank()) throw LoginException("登录成功但没有 st")

        // 这里**不能**单独再请求一次 returnUrl 当"预取"：
        // 网页端是把 returnUrl 当作换票链的第一跳，服务端在这一跳校验 st 并下发 account 域全局票，
        // 再 302 到 login_aliyun.htm（不带 oauth）→ 302 到 meoo.com/aliyunLogin。
        // 我们以前"预取一次 returnUrl、再单独访问一次 login_aliyun.htm"，
        // 等于把 st 用掉两次 → 被踢回 www.aliyun.com。
        // 这里只把 returnUrl 记下来，由换票链去走。

        return LoginTicket(
            st = st,
            stEncrypt = data.get("stEncrypt")?.asString.orEmpty(),
            phone = phone,
            code = code,
            state = session.state,
            traceId = session.traceId,
            returnUrl = data.get("returnUrl")?.asString.orEmpty(),
        )
    }

    /**
     * 第 4、5 步：CAS `st` 换 meoo 会话 Cookie。
     *
     * 页面里的前端逻辑是先跳 `login_aliyun.htm?st=...&ssoParams=...`，
     * 服务端校验 st 后 302 到 `meoo.com/aliyunLogin?code=...&state=...`。
     */
    /**
     * 换票请求 URL：严格照抄网页端真实抓包的参数集。
     *
     * 真实请求里**没有** oauth 参数、也没有 `oauth_callback` —— `redirect_uri` 与 `state`
     * 都编码在 `st` 里，由服务端自己解。我们以前多传了一份 oauth JSON，反而可能让服务端
     * 拿错 state，回调 meoo 时认不出来、就不下发 `oneday_sid`。
     */
    fun exchangeSsoUrl(ticket: LoginTicket): String {
        val query = linkedMapOf(
            "accounttraceid" to ticket.traceId,
            "st" to ticket.st,
            "stEncrypt" to ticket.stEncrypt,
            "nCode" to "",
            "rType" to "undefined",
            "action" to "undefined",
            "register_method" to "mobile_login2reg",
            "login_method" to "sms_login",
            "log_biz" to "oneday",
            "log_channel" to "indep",
            "log_entrance" to "official_new",
            "login_log_entrance" to "official_new",
            "log_platform" to "h5",
            "tenantName" to "",
        )
        return "$ACCOUNT/login/login_aliyun.htm?" +
            query.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    }

    fun exchangeSso(session: Session, ticket: LoginTicket): LoginResult {
        // 换票链的第一跳是「不带 oauth 参数」的 login_aliyun.htm（真实抓包如此）：
        //   login_aliyun.htm?accounttraceid=..&st=..&stEncrypt=..&nCode=&rType=undefined&action=undefined
        //                &register_method=mobile_login2reg&login_method=sms_login&log_biz=oneday
        //                &log_channel=indep&log_entrance=official_new&login_log_entrance=official_new
        //                &log_platform=pc&tenantName=
        // login.do 响应里那个带 oauth 的 returnUrl 是另一条路径，网页端并没有用它。
        var url = exchangeSsoUrl(ticket)
        val visited = HashSet<String>()
        // 「原始文档」：第一跳是 sso 页；一旦跳进 pass/add，原始文档就变成 login_aliyun.htm 本身。
        var refererDoc = session.ssoUrl.ifBlank { url }

        repeat(16) {
            if (!visited.add(url)) throw LoginException("换票发生循环跳转")
            val (status, location, body) = request(
                GET,
                url,
                session,
                referer = refererFor(url, refererDoc),
            )
            // 会话 Cookie 可能在重定向后的下一跳才下发，先看有没有拿到再决定是否继续。
            val cookie = collectCookies(session, "meoo.com")
            if (cookie.contains("${MeooCredential.SESSION_COOKIE}=")) {
                return LoginResult(cookie, url)
            }
            val next = when {
                status in 300..399 && !location.isNullOrBlank() -> resolve(url, location)
                else -> findRedirectInBody(body, url)
            }
            if (next.isNullOrBlank() || next == url) {
                if (isMeooCallback(url)) {
                    throw LoginException(
                        "回调已到达，但没拿到秒悟会话 Cookie" +
                            "（meoo 域现有 Cookie：${cookieNames(session, "meoo.com")}）",
                    )
                }
                throw LoginException("换票没有跳回秒悟（status=$status，url=$url）")
            }
            // 只有「文档内跳转」（location.replace）才会换掉原始文档；
            // 302 重定向的 Referer 始终是最初那个文档
            // （真实抓包：pass/adding 的 Referer 仍然是 login_aliyun.htm，不是 pass/add）。
            if (status !in 300..399) refererDoc = url
            url = next
        }
        throw LoginException("换票跳转次数过多")
    }

    /**
     * 发码表单：与 WebReverse 真实成功抓包**逐字段一致**（20 个字段）。
     * 之前多带的 `umidTag` / `bx-ua` / `bx-umidtoken` / `keepLogin` 等真实网页端一个都没有，
     * 多带反而是可疑特征。
     */
    private fun baseForm(session: Session, phone: String, ccode: String): MutableMap<String, String> =
        linkedMapOf(
            "phoneCode" to ccode,
            "loginId" to phone,
            "countryCode" to "CN",
            "codeLength" to "6",
            "isIframe" to "true",
            "banThirdPartyCookie" to "false",
            "documentReferer" to ACCOUNT_ROOT,
            "ua" to "",
            "umidGetStatusVal" to "",
            "screenPixel" to session.device.screenPixel,
            "navlanguage" to "zh-CN",
            "navUserAgent" to session.device.userAgent,
            "navPlatform" to session.device.navPlatform,
            "hitRSA2048Gray" to "true",
            "bizEntrance" to "oneday_sms",
            "bizName" to "oneday",
            "_csrf" to session.csrf,
            "returnUrl" to returnUrl(),
            "bizPassParams" to "{\"tenantName\":\"oneday\"}",
            "umidToken" to session.umidToken,
        )

    fun loginPageUrl(session: Session): String =
        "$PASSPORT/havanaone/login/login.htm?lang=zh_CN&appName=oneday&appEntrance=oneday_sms" +
            "&styleType=vertical&bizParams=&notLoadSsoView=true&notKeepLogin=true&isMobile=false" +
            "&targetId=alibaba-mobile-login-iframe" +
            "&regUrl=https%3A%2F%2Faccount.aliyun.com%2Fregister%2Fqr_register.htm" +
            "&returnUrl=${enc(returnUrl())}" +
            "&cssUrl=https%3A%2F%2Fg.alicdn.com%2Fdawn%2Faliyun-account-styles%2F0.0.1%2Flogin-embedder.css" +
            "&pageversion=v2&bizPassParams=%7B%22tenantName%22%3A%22oneday%22%7D" +
            "&ssoParams=${enc(ssoParams(session))}"

    private fun ssoParams(session: Session): String =
        "{\"client_id\":\"oneday\",\"response_type\":\"code\",\"scope\":\"openid\"," +
            "\"state\":\"${session.state}\",\"redirect_uri\":\"$REDIRECT_URI\"," +
            "\"biz_variant\":\"personal\"}"

    private fun isMeooCallback(url: String): Boolean =
        runCatching {
            val u = URL(url)
            u.host == "meoo.com" && u.path.contains("aliyunLogin")
        }.getOrDefault(false)

    private fun findRedirectInBody(html: String, base: String): String? {
        // 阿里「跳转中」页面的结构（真实抓包）：
        //   let targetUrl = '/login/login.htm';
        //   let escapeTargetUrl = 'https://account.aliyun.com/pass/add?...&ap_callback=<meoo 回调 URL>';
        //   if (escapeTargetUrl != "") { targetUrl = escapeTargetUrl; }
        //   location.replace(targetUrl);
        // 注意 location.replace 的参数是**变量**而不是字符串字面量，
        // 所以必须先取 escapeTargetUrl 的赋值；targetUrl 只是默认值，优先级更低。
        val escape = Regex("""escapeTargetUrl\s*=\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1)
        if (!escape.isNullOrBlank()) return resolve(base, escape)
        val target = Regex("""\btargetUrl\s*=\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1)
        if (!target.isNullOrBlank()) return resolve(base, target)
        val regex = Regex(
            """(?:location\.(?:href|replace)|window\.location(?:\.href)?)\s*(?:=|\()\s*['"]([^'"]+)['"]""",
            RegexOption.IGNORE_CASE,
        )
        val match = regex.find(html) ?: return null
        return resolve(base, match.groupValues[1])
    }

    private fun resolve(base: String, location: String): String = when {
        location.startsWith("http://", true) || location.startsWith("https://", true) -> location
        location.startsWith("//") -> "https:" + location
        location.startsWith("/") -> {
            val u = URL(base)
            "${u.protocol}://${u.host}${if (u.port > 0) ":${u.port}" else ""}$location"
        }
        else -> {
            val u = URL(base)
            val prefix = base.substringBeforeLast('/', "")
            if (prefix.startsWith("http")) "$prefix/$location" else "${u.protocol}://${u.host}/$location"
        }
    }

    /**
     * Referer 计算：同源用**原始文档的完整 URL**，跨域退化为**origin**。
     *
     * 真实抓包对照：
     * - `login_aliyun.htm` ← `sso/login.htm?...`（同域 account，完整 URL）
     * - `pass/add` / `pass/adding` ← `login_aliyun.htm?...`（同域，完整 URL）
     * - `meoo.com/aliyunLogin` ← `https://account.aliyun.com/`（跨域，只带 origin）
     */
    private fun refererFor(url: String, doc: String): String {
        if (doc.isBlank()) return ""
        val target = runCatching { URL(url) }.getOrNull() ?: return doc
        val source = runCatching { URL(doc) }.getOrNull() ?: return doc
        if (target.host.equals(source.host, ignoreCase = true)) return doc
        // 跨域只带 origin，且带尾部斜杠（真实抓包：https://account.aliyun.com/）。
        val port = if (source.port > 0) ":${source.port}" else ""
        return "${source.protocol}//${source.host}$port/"
    }

    private fun request(
        method: String,
        url: String,
        session: Session,
        form: Map<String, String> = emptyMap(),
        referer: String = "",
        accept: String = ACCEPT_HTML,
    ): Triple<Int, String?, String> {
        if (url.isBlank()) throw LoginException("请求地址为空")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", session.device.userAgent)
        conn.setRequestProperty("Accept", accept)
        val host = URL(url).host
        val cookie = cookieHeader(session, host)
        if (cookie.isNotBlank()) conn.setRequestProperty("Cookie", cookie)
        // Referer 规则（真实抓包）：**发起导航的原始文档 URL**；跨域时退化为 origin
        // （Chromium 的 strict-origin-when-cross-origin）。调用方没给就退回旧逻辑。
        val effectiveReferer = referer.ifBlank {
            if (host == "passport.aliyun.com" || host == "account.aliyun.com") {
                session.ssoUrl.ifBlank { session.loginPageUrl.ifBlank { loginPageUrl(session) } }
            } else {
                ""
            }
        }
        if (effectiveReferer.isNotBlank()) conn.setRequestProperty("Referer", effectiveReferer)
        if (method == POST) {
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("Origin", PASSPORT)
            // 真实抓包：passport 的 POST 带 baxia 版本号头（与 URL 上的 `_bx-v` 同值）。
            // 浏览器内核通道由页面 JS 的 XHR 拦截器自动加（baxia hook 了 XMLHttpRequest.prototype.send），
            // 原生通道没有页面，必须手动补，否则服务端会当作非官方客户端。
            conn.setRequestProperty("bx-v", BX_VERSION)
            conn.doOutput = true
            conn.outputStream.use { out ->
                out.write(
                    form.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
                        .toByteArray(Charsets.UTF_8),
                )
            }
        }
        return try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            storeCookies(session, host, conn.headerFields["Set-Cookie"].orEmpty())
            Triple(status, conn.headerFields["Location"]?.firstOrNull(), body.orEmpty())
        } finally {
            conn.disconnect()
        }
    }

    /** 把隐藏 WebView 生成的同域 Cookie 合并进原生会话，避免票据与会话不匹配。 */
    fun mergeWebViewCookies(
        session: Session,
        cookieHeader: String,
        domain: String = "passport.aliyun.com",
    ) {
        val rawCookies = cookieHeader.split(";")
            .map { it.trim() }
            .filter { it.contains("=") && it.isNotBlank() }
            .map { "$it; Domain=$domain; Path=/" }
        storeCookies(session, domain, rawCookies)
    }

    /**
     * 用原生 HTTP 请求秒悟的回调地址，取回会话 Cookie。
     *
     * 必须走原生：`oneday_sid` / `oneday_sid.sig` 是 **HttpOnly**，
     * 浏览器内核（CookieManager / document.cookie）都读不出来，只有 HTTP 响应头能拿到。
     */
    fun fetchMeooSession(session: Session, url: String): String {
        // 真实抓包：这一跳是从 account.aliyun.com 的页面跳到 meoo.com，跨域 → Referer 只带 origin。
        request(GET, url, session, referer = ACCOUNT_ROOT)
        val cookie = collectCookies(session, "meoo.com")
        if (!cookie.contains("${MeooCredential.SESSION_COOKIE}=")) {
            throw LoginException(
                "回调已完成，但没拿到秒悟会话 Cookie" +
                    "（meoo 域现有 Cookie：${cookieNames(session, "meoo.com")}）",
            )
        }
        return cookie
    }

    private fun storeCookies(session: Session, host: String, rawCookies: List<String>) {
        rawCookies.forEach { raw ->
            val pair = raw.substringBefore(";")
            val name = pair.substringBefore("=").trim()
            val value = pair.substringAfter("=", "").trim()
            if (name.isBlank()) return@forEach
            val domain = raw.split(";")
                .map { it.trim() }
                .firstOrNull { it.startsWith("Domain=", ignoreCase = true) }
                ?.substringAfter("=")
                ?.trim()
                ?.trimStart('.')
                ?.ifBlank { host }
                ?: host
            val key = "$domain\t$name"
            val deleted = value.isEmpty() ||
                raw.contains("Max-Age=0", ignoreCase = true) ||
                raw.contains("Expires=Thu, 01 Jan 1970", ignoreCase = true)
            if (deleted) session.cookies.remove(key)
            else session.cookies[key] = StoredCookie(name, value, domain)
        }
    }

    private fun cookieHeader(session: Session, host: String): String =
        session.cookies.values
            .filter { host == it.domain || host.endsWith(".${it.domain}") }
            .joinToString("; ") { "${it.name}=${it.value}" }

    /** 只列 Cookie 名字，用于诊断（不泄露值）。 */
    fun cookieNames(session: Session, host: String): String =
        session.cookies.values
            .filter { host == it.domain || host.endsWith(".${it.domain}") }
            .joinToString(",") { it.name }

    private fun collectCookies(session: Session, domain: String): String =
        session.cookies.values
            .filter { it.domain == domain || it.domain.endsWith(".$domain") || domain.endsWith(".${it.domain}") }
            .joinToString("; ") { "${it.name}=${it.value}" }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        SECURE_RANDOM.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private const val GET = "GET"
    private const val POST = "POST"
}
