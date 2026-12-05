package io.synapse.core.provider.meoo

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.util.stringOrNull

/**
 * 秒悟（meoo.com）的凭证。
 *
 * ## 为什么整串保存 Cookie
 *
 * 秒悟登录走阿里 oneday SSO，会话是四个 Cookie（`oneday_sid` / `oneday_sid.sig` /
 * `login_oneday_ticket` / `login_oneday_ticket.sig`）。上游加 Cookie 是常态，
 * 拆成固定字段等于每加一个就要改解析与数据结构；整串保存则多带的 Cookie 无害，少带才会 401。
 * 与豆包同一条纪律。
 *
 * ## urlId 是什么
 *
 * 秒悟的「对话」挂在**项目**下：`/api/agent/btw` 与 `/api/agent/query` 都要 `projectId`，
 * 而这个参数要传项目的 `url_id`（如 `zb7qrvzb1epq`），不是数字 id。
 * 一个账号固定复用一个项目当会话容器，第一次使用时自动创建并写回凭证。
 *
 * ## userId
 *
 * 仅用于账号池的 uid 与展示名；Cookie 里没有时留空，由 [uid] 用 Cookie 哈希兜底。
 */
data class MeooCredential(
    /** 完整 Cookie 串（`a=b; c=d` 形态，可直接作为 Cookie 头）。 */
    val cookie: String,
    /** 会话容器项目的 url_id；空串表示还没建，首次对话时自动创建。 */
    val urlId: String = "",
    /** 秒悟侧的 user_id（数字串）；仅用于展示与稳定 uid。 */
    val userId: String = "",
) {

    fun toSecret(): String = JsonObject().apply {
        addProperty("cookie", cookie)
        addProperty("urlId", urlId)
        addProperty("userId", userId)
    }.toString()

    /** 账号池用的稳定 uid：优先真实 user_id，没有就用 Cookie 哈希。 */
    fun uid(): String = userId.ifBlank { "meoo-" + cookie.hashCode().toUInt().toString(16) }

    companion object {

        /** Cookie 串里必须出现的登录主凭证。 */
        const val SESSION_COOKIE = "oneday_sid"

        fun parse(account: ProviderAccount): MeooCredential? = parseSecret(account.secret)

        fun parseSecret(secret: String): MeooCredential? {
            val obj = runCatching { JsonParser.parseString(secret).asJsonObject }.getOrNull()
            if (obj != null && obj.stringOrNull("cookie") != null) {
                val cookie = obj.stringOrNull("cookie").orEmpty()
                if (!hasSession(cookie)) return null
                return MeooCredential(
                    cookie = cookie,
                    urlId = obj.stringOrNull("urlId").orEmpty(),
                    userId = obj.stringOrNull("userId").orEmpty(),
                )
            }
            // 允许直接贴原始 Cookie 串
            val cookie = normalizeCookie(secret)
            if (!hasSession(cookie)) return null
            return MeooCredential(cookie = cookie)
        }

        /** 去掉 `Cookie:` 前缀与换行，保留 `k=v; k=v` 形态。 */
        fun normalizeCookie(raw: String): String = raw
            .trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .replace("\r", "")
            .replace("\n", " ")
            .trim()

        fun hasSession(cookie: String): Boolean =
            cookie.contains("$SESSION_COOKIE=") && cookie.length > SESSION_COOKIE.length + 4
    }
}
