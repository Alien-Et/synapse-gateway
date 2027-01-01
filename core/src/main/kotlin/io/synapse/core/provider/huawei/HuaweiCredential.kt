package io.synapse.core.provider.huawei

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 华为云 STS 发的临时凭证 + 登录过程必须保留的密钥。
 *
 * 整包存进账号池的 secret（JSON 字符串）。refresh_token **只能用一次**，
 * 所以 code_verifier 与 DPoP 私钥必须跟着凭证一起存——续期时原样复用，
 * 与官方客户端一致。
 */
data class HuaweiCredential(
    val accessKeyId: String,
    val secretAccessKey: String,
    val securityToken: String,
    /** 临时凭证到期时刻（毫秒）。 */
    val expiresAt: Long,
    val refreshToken: String,
    val codeVerifier: String,
    /** DPoP ES256 私钥（x/y/d 三段 base64url 坐标）。 */
    val dpop: HuaweiCrypto.DpopKey?,
    /** 每账号固定的上游会话种子（会话 id / Chat-Id 由它派生，续期不变）。 */
    val sessionId: String,
    /** 站点：cn（国内）/ global（国际）。 */
    val station: String,
    /** STS 换 token 用的 OAuth client：codearts-agent / pdp5_for_agentarts。 */
    val oauthClient: String,
    // ---- OfficeAce 的 MaaS 一层（CLAW 权限检查读出来，随续期一起刷新） ----
    val modelAppKey: String = "",
    val modelAppSecret: String = "",
    val maasBaseUrl: String = "",
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("access_key_id", accessKeyId)
        addProperty("secret_access_key", secretAccessKey)
        addProperty("security_token", securityToken)
        addProperty("expires_at", expiresAt)
        addProperty("refresh_token", refreshToken)
        addProperty("code_verifier", codeVerifier)
        if (dpop != null) {
            addProperty("dpop_x", dpop.x)
            addProperty("dpop_y", dpop.y)
            addProperty("dpop_d", dpop.d)
        }
        addProperty("session_id", sessionId)
        addProperty("station", station)
        addProperty("oauth_client", oauthClient)
        if (modelAppKey.isNotEmpty()) addProperty("model_app_key", modelAppKey)
        if (modelAppSecret.isNotEmpty()) addProperty("model_app_secret", modelAppSecret)
        if (maasBaseUrl.isNotEmpty()) addProperty("maas_base_url", maasBaseUrl)
    }

    /** 签名主体是否齐全。 */
    val signable: Boolean get() = accessKeyId.isNotEmpty() && secretAccessKey.isNotEmpty() && securityToken.isNotEmpty()

    companion object {
        fun parse(raw: String?): HuaweiCredential? {
            if (raw.isNullOrBlank()) return null
            val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return null
            fun str(vararg keys: String): String = keys.firstNotNullOfOrNull { obj.firstNonEmpty(it) } ?: ""
            val access = str("access_key_id", "access")
            val secret = str("secret_access_key", "secret", "secretKey")
            val token = str("security_token", "securityToken")
            if (access.isEmpty() || secret.isEmpty() || token.isEmpty()) return null
            val x = str("dpop_x")
            val y = str("dpop_y")
            val d = str("dpop_d")
            val expires = run {
                val text = str("expires_at", "expiresAt", "expiration")
                parseVendorDate(text) ?: 0L
            }
            return HuaweiCredential(
                accessKeyId = access,
                secretAccessKey = secret,
                securityToken = token,
                expiresAt = expires,
                refreshToken = str("refresh_token", "refreshToken"),
                codeVerifier = str("code_verifier", "codeVerifier"),
                dpop = if (x.isNotEmpty() && y.isNotEmpty() && d.isNotEmpty()) HuaweiCrypto.DpopKey(x, y, d) else null,
                sessionId = str("session_id").ifEmpty { HuaweiCrypto.randomHex(16) },
                station = str("station").lowercase().ifEmpty { "cn" },
                oauthClient = str("oauth_client").ifEmpty { OAuthClient.CODEARTS },
                modelAppKey = str("model_app_key", "modelAppKey"),
                modelAppSecret = str("model_app_secret", "modelAppSecret"),
                maasBaseUrl = str("maas_base_url", "maasBaseUrl", "model_api_url_base"),
            )
        }

        private fun JsonObject.firstNonEmpty(key: String): String? {
            val v = get(key) ?: return null
            if (!v.isJsonPrimitive) return null
            return v.asString.takeIf { it.isNotBlank() }
        }

        /**
         * 华为写日期的几种形态：epoch 秒 / 毫秒、ISO、或不带时区的 `2026-11-01 00:00:00`
         * （那种按北京时间算）。
         */
        fun parseVendorDate(value: String): Long? {
            val text = value.trim()
            if (text.isEmpty()) return null
            if (text.all { it.isDigit() }) {
                val n = text.toLongOrNull() ?: return null
                return if (n < 1e11.toLong()) n * 1000 else n
            }
            val local = Regex("^(\\d{4}-\\d{2}-\\d{2})(?:[ T](\\d{2}:\\d{2}(?::\\d{2})?))?$").find(text)
            val at = if (local != null) {
                java.time.OffsetDateTime.parse(
                    "${local.groupValues[1]}T${local.groupValues[2].ifEmpty { "00:00:00" }}+08:00",
                ).toInstant().toEpochMilli()
            } else {
                runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()
                    ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
            }
            return at
        }
    }
}

/** STS 的 OAuth client id：码道与 AgentArts 各一个。 */
object OAuthClient {
    const val CODEARTS = "codearts-agent"
    const val AGENTARTS = "pdp5_for_agentarts"
}

/**
 * 账号身份：从 refresh_token 的 JWT `user_profile` 里解出。
 *
 * STS 换 token 的响应里没有用户字段；refresh_token 本身是个 JWT，
 * `user_profile`（字符串化的 JSON）里带 IAM 的 `principal_urn` / `account_name` 等。
 * `id` 是账号身份（同一个人重新登录值不变），`name` 只是给人看的。
 */
data class HuaweiIdentity(val id: String, val name: String, val principalId: String) {
    companion object {
        fun of(credential: HuaweiCredential): HuaweiIdentity {
            val profile = userProfile(credential.refreshToken)
            val id = firstNonEmpty(
                profile?.get("principal_urn")?.asStringOrNull(),
                profile?.get("account_name")?.asStringOrNull(),
                profile?.get("account_id")?.asStringOrNull(),
            )
            val principalId = firstNonEmpty(
                profile?.get("principal_id")?.asStringOrNull(),
                profile?.get("user_id")?.asStringOrNull(),
            ).orEmpty()
            val name = firstNonEmpty(
                profile?.get("user_name")?.asStringOrNull(),
                profile?.get("account_name")?.asStringOrNull(),
                profile?.get("domain_name")?.asStringOrNull(),
            ).orEmpty()
            return HuaweiIdentity(id = id.orEmpty(), name = name, principalId = principalId)
        }

        /** JWT 三段式，payload 是 base64url 的 JSON，`user_profile` 是其中**字符串化的** JSON。 */
        private fun userProfile(refreshToken: String): JsonObject? {
            val parts = refreshToken.split('.')
            if (parts.size != 3) return null
            val payload = runCatching {
                JsonParser.parseString(
                    String(HuaweiCrypto.b64decode(pad(parts[1])), Charsets.UTF_8),
                ).asJsonObject
            }.getOrNull() ?: return null
            val raw = payload.get("user_profile") ?: return null
            if (!raw.isJsonPrimitive) return null
            val text = raw.asString
            return runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: runCatching { JsonParser.parseString(String(HuaweiCrypto.b64decode(pad(text)), Charsets.UTF_8)).asJsonObject }.getOrNull()
        }

        private fun pad(text: String): String =
            text.replace('-', '+').replace('_', '/') + "=".repeat((4 - text.length % 4) % 4)

        private fun firstNonEmpty(vararg values: String?): String? = values.firstOrNull { !it.isNullOrBlank() }

        /** JsonElement → 字符串（非原始类型或空串返回 null）。 */
        private fun com.google.gson.JsonElement.asStringOrNull(): String? =
            takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull()?.takeIf { v -> v.isNotBlank() } }
    }
}
