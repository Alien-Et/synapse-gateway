package io.synapse.core.provider.minimax

import java.security.MessageDigest
import java.util.TimeZone

/**
 * MiniMax Code 的「签名账号 API」：签到、user/info、额度流水。
 *
 * ## 为什么不能只用 Bearer
 *
 * 这组接口挂在 `agent.minimaxi.com`（不是聊天用的 `agent.minimax.cn`），除了
 * `Authorization: Bearer` 之外还要两套 MD5 签名与一整套 mcode 客户端 query 参数：
 *
 * ```text
 * yy           = md5hex(encodeURIComponent(pathWithQuery) + "_" + body + md5hex(now) + "ooui")
 * x-signature  = md5hex(ts + SIGN_SECRET + body)      // body 为空时 md5hex(ts + SIGN_SECRET)
 * ```
 *
 * 少一个头、query 少一个参数，上游都回业务错误而不是 401 —— 看起来像「签到失败」，
 * 其实是签名不对。所以这里把签名与 query 生成集中成一处，调用点只给 path 与 body。
 */
internal object MiniMaxSigning {

    /** 客户端签名密钥（来自官方客户端二进制）。 */
    const val SIGN_SECRET = "I*7Cf%WZ#S&%1RlZJ&C2"

    /** 签名账号 API 主 host。 */
    const val AGENT = "https://agent.minimaxi.com"

    /** 签名账号 API 备用 host（主 host 建连/TLS 失败时回退一次）。 */
    const val AGENT_FALLBACK = "https://agent.minimax.cn"

    private const val LANG = "zh"

    fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 与 JS `encodeURIComponent` 完全一致：保留 `A-Za-z0-9-_.!~*'()`，其余按 UTF-8 百分号编码。
     *
     * 用 `URLEncoder` 不行 —— 它把空格编成 `+`、把 `!~*'()` 也编掉，签名就对不上。
     */
    fun encodeUriComponent(text: String): String {
        val builder = StringBuilder()
        for (ch in text) {
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '!' || ch == '~' ||
                ch == '*' || ch == '\'' || ch == '(' || ch == ')'
            ) {
                builder.append(ch)
            } else {
                for (byte in ch.toString().toByteArray(Charsets.UTF_8)) {
                    builder.append('%').append("%02X".format(byte))
                }
            }
        }
        return builder.toString()
    }

    /** 拼出带 mcode 固定参数的完整 URL。 */
    fun signedUrl(origin: String, path: String, userId: String, nowMillis: Long): String {
        val timezoneOffsetSeconds = TimeZone.getDefault().getOffset(nowMillis) / 1000
        val query = buildString {
            append("device_platform=web")
            append("&biz_id=3")
            append("&app_id=3001")
            append("&version_code=22201")
            append("&is_desktop=1")
            append("&desktop_version=0.6.12")
            append("&unix=").append(nowMillis)
            append("&timezone_offset=").append(timezoneOffsetSeconds)
            append("&sys_language=").append(LANG)
            append("&lang=").append(LANG)
            append("&device_id=0")
            append("&os_name=android")
            append("&browser_name=mcode")
            append("&user_id=").append(userId.trim().ifEmpty { "0" })
            append("&client=mcode")
        }
        val queryAt = path.indexOf('?')
        val basePath = if (queryAt < 0) path else path.substring(0, queryAt)
        val extra = if (queryAt < 0) "" else path.substring(queryAt + 1)
        return origin + basePath + "?" + query + if (extra.isEmpty()) "" else "&" + extra
    }

    /** 生成签名头。`body` 为空串表示 GET（无请求体）。 */
    fun headers(
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        nowMillis: Long,
    ): Map<String, String> {
        val ts = nowMillis / 1000
        val body = jsonBody ?: ""
        val yy = md5Hex(encodeUriComponent(pathWithQuery) + "_" + body + md5Hex(nowMillis.toString()) + "ooui")
        val signature = if (jsonBody == null) {
            md5Hex(ts.toString() + SIGN_SECRET)
        } else {
            md5Hex(ts.toString() + SIGN_SECRET + jsonBody)
        }
        return buildMap {
            put("Accept", "application/json")
            put("Content-Type", "application/json")
            put("User-Agent", "MiniMaxCode")
            put("Authorization", "Bearer $accessToken")
            put("yy", yy)
            put("x-timestamp", ts.toString())
            put("x-signature", signature)
        }
    }
}
