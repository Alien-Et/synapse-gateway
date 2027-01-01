package io.synapse.core.provider.huawei

import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 华为云 STS 的 OAuth：PKCE + DPoP 的授权码换 token 与 refresh_token 续期。
 *
 * 与常见的 OAuth 不同处：token 请求必须带本机私钥签的 DPoP 证明；
 * STS 回答里没有用户字段，身份要从 refresh_token 的 JWT 里解（见 [HuaweiIdentity]）。
 */
object HuaweiOAuth {
    const val STS_TOKEN_URL = "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens"
    const val CLIENT_ID = "codearts-agent"
    const val CALLBACK_PATH = "/oauth/callback"
    const val MIN_CALLBACK_PORT = 10000
    const val LOGIN_PLUGIN_NAME = "snap_AIIDE"
    const val LOGIN_PLUGIN_VERSION = "5.2.0"

    /** refresh_token 一次性；被上游确认用掉的错误才算「登录失效」。 */
    private val DEAD_REFRESH = Regex("invalid_grant|STS5\\.1806|STS5\\.1001")

    class TokenException(message: String, val signInExpired: Boolean) : Exception(message)

    /** 一次 STS 成功回答：临时凭证三件套 + 新的 refresh_token。 */
    class TokenResponse(
        val accessKeyId: String,
        val secretAccessKey: String,
        val securityToken: String,
        val expiration: String,
        val refreshToken: String,
    )

    /**
     * 授权页地址（参数对齐官方 IDE 扩展）。
     *
     * [port] 是本机回调端口；redirect_uri 在换 token 时才用，授权页只靠 `port` 参数回连。
     * 国际站的授权页要先过国际登录页（`site=intl`），把授权页作为 `service` 带上。
     */
    fun buildLoginUrl(port: Int, pkce: HuaweiCrypto.Pkce, ticketId: String, international: Boolean): String {
        val authorize = if (international) {
            "https://codearts.ap-southeast-1.huaweicloud.com/portal/authorize"
        } else {
            "https://codearts.huaweicloud.com/portal/authorize"
        } +
            "?theme=2&locale=${if (international) "en-us" else "zh-cn"}" +
            "&uri_scheme=$CLIENT_ID&client_id=$CLIENT_ID&port=$port" +
            "&code_challenge=${pkce.challenge}&code_challenge_method=SHA-256" +
            "&ticket_id=$ticketId&plugin-name=$LOGIN_PLUGIN_NAME&plugin-version=$LOGIN_PLUGIN_VERSION"
        if (!international) return authorize
        return "https://auth.huaweicloud.com/authui/login?site=intl&locale=en-us&service=" +
            URLEncoder.encode(authorize, "UTF-8")
    }

    /** 用回调 URL 里的 code + PKCE verifier + DPoP 换第一份凭证。 */
    fun exchangeCode(code: String, verifier: String, port: Int, dpop: HuaweiCrypto.DpopKey, nowMillis: Long): TokenResponse =
        requestToken(
            body = mapOf(
                "client_id" to CLIENT_ID,
                "code" to code,
                "code_verifier" to verifier,
                "grant_type" to "authorization_code",
                "redirect_uri" to "http://127.0.0.1:$port$CALLBACK_PATH",
            ),
            dpop = dpop,
            nowMillis = nowMillis,
        )

    /** refresh_token 续期（同一把 verifier 与 DPoP 私钥原样复用）。 */
    fun refresh(refreshToken: String, verifier: String, dpop: HuaweiCrypto.DpopKey, client: String, nowMillis: Long): TokenResponse =
        requestToken(
            body = buildMap {
                put("client_id", client)
                put("grant_type", "refresh_token")
                put("refresh_token", refreshToken)
                if (client == CLIENT_ID) put("code_verifier", verifier)
            },
            dpop = dpop,
            nowMillis = nowMillis,
        )

    private fun requestToken(body: Map<String, String>, dpop: HuaweiCrypto.DpopKey, nowMillis: Long): TokenResponse {
        val proof = HuaweiCrypto.dpopProof(dpop, "POST", STS_TOKEN_URL, nowMillis)
        val form = body.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        val conn = io.synapse.core.util.HttpSupport.open(
            url = STS_TOKEN_URL,
            method = "POST",
            headers = mapOf("DPoP" to proof, "Content-Type" to "application/x-www-form-urlencoded"),
            body = form,
            connectTimeoutMs = 15_000,
            readTimeoutMs = 60_000,
        )
        val status = conn.responseCode
        val text = io.synapse.core.util.HttpSupport.readBody(conn)
        conn.disconnect()
        val obj = runCatching { com.google.gson.JsonParser.parseString(text).asJsonObject }.getOrNull()
        val credentials = obj?.getAsJsonObject("credentials")
        if (status !in 200..299 || credentials == null) {
            val expired = runCatching { obj?.get("error")?.asString == "invalid_grant" }.getOrDefault(false) ||
                DEAD_REFRESH.containsMatchIn(text)
            throw TokenException(
                "STS 换 token 失败（HTTP $status）：${text.take(200)}",
                signInExpired = expired,
            )
        }
        return TokenResponse(
            accessKeyId = credentials.str("access_key_id", "access"),
            secretAccessKey = credentials.str("secret_access_key", "secret"),
            securityToken = credentials.str("security_token"),
            expiration = credentials.str("expiration"),
            refreshToken = obj.str("refresh_token"),
        )
    }

    private fun com.google.gson.JsonObject.str(vararg keys: String): String =
        keys.firstNotNullOfOrNull { k ->
            (get(k) as? com.google.gson.JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { it.isNotBlank() }
        } ?: ""

    // ---- 手机号（登录后读一次，界面显示用） --------------------------------

    private val phoneCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private const val PHONE_TTL_MS = 6 * 60 * 60 * 1000L

    /**
     * 用凭证里的临时密钥向 IAM 读一次账号手机号（`138****8000` 的掩码形态）。
     *
     * IAM 不属于 CodeArts 的签名主机名单——这是插件自己为这一个 URL 发的请求，
     * 不参与对话与透传。读不到（权限不足 / 网络差）就返回空串，不影响登录。
     */
    fun fetchPhone(credential: HuaweiCredential, nowMillis: Long): String {
        if (!credential.signable) return ""
        val identity = HuaweiIdentity.of(credential)
        val iamUser = identity.principalId
        if (iamUser.isEmpty()) return ""
        phoneCache[iamUser]?.let { (at, phone) -> if (nowMillis - at < PHONE_TTL_MS) return phone }
        val url = "https://iam.cn-north-4.myhuaweicloud.com/v3.0/OS-USER/users/$iamUser"
        val signed = HuaweiCrypto.signSdkHmacSha256(
            accessKey = credential.accessKeyId,
            secretKey = credential.secretAccessKey,
            securityToken = credential.securityToken,
            method = "GET",
            url = url,
            body = null,
            nowMillis = nowMillis,
        )
        val conn = try {
            io.synapse.core.util.HttpSupport.open(url, "GET", signed.filterKeys { !it.equals("host", true) }, null, 15_000, 8_000)
        } catch (e: Exception) {
            return ""
        }
        val ok = conn.responseCode in 200..299
        val text = if (ok) io.synapse.core.util.HttpSupport.readBody(conn) else ""
        conn.disconnect()
        val phone = if (!ok) "" else runCatching {
            com.google.gson.JsonParser.parseString(text).asJsonObject
                .getAsJsonObject("user")?.get("phone")?.asString.orEmpty()
        }.getOrDefault("")
        val masked = maskPhone(phone)
        phoneCache[iamUser] = nowMillis to masked
        return masked
    }

    fun maskPhone(raw: String): String {
        val digits = raw.replace(Regex("[^0-9]"), "")
        return when {
            digits.length < 7 -> ""
            else -> "${digits.take(3)}****${digits.takeLast(4)}"
        }
    }
}
