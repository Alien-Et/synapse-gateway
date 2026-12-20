package io.synapse.core.provider.qoder

import com.google.gson.JsonObject
import java.net.URL
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Qoder 的线上编码与 COSY 签名。
 *
 * ## 为什么不是普通 Bearer
 *
 * Qoder 的网关（`gateway.qoder.com.cn`）不认裸 token：每个请求都要带一整套 COSY 头，
 * 其中 `Authorization` 是 `Bearer COSY` 加点号连上 payload 与 sig 的三段式，签名算法是
 *
 * ```text
 * sig = md5(payload + "\n" + 被 RSA 包裹的 AES key + "\n" + 秒级时间戳 + "\n" + 线上请求体 + "\n" + 去掉 /algo 前缀的路径)
 * ```
 *
 * `payload` 里装着**加密后的用户信息**：AES-128-CBC（key 同时当 IV）加密
 * `{uid, aid, name, email, security_oauth_token}`，再用 Qoder 客户端内置的 RSA-1024 公钥
 * 以 PKCS1 包裹那把 AES key。所以服务端既能验签，也能解出「这请求是谁发的」。
 *
 * ## 请求体还要过一次自定义 base64
 *
 * 请求体不是原样 JSON，而是：UTF-8 字节 → 用 Qoder 自己的 64 字符表做 base64（`$` 补齐）
 * → 首尾各 1/3 对调。响应体也可能这样编码回来，所以 [decodeBody] 是反向操作。
 *
 * ## 这套东西是「协议常量」，不是「用户机密」
 *
 * 字母表、RSA 公钥、client id 都是客户端内置的公开常量（谁抓一次包都能看到），
 * 属于协议本身；真正需要保密的是用户的 `access` token，它只出现在加密后的 `info` 里。
 */
internal object QoderCrypto {

    /** 官网（设备流授权页所在站点）。 */
    const val WEB = "https://qoder.cn"

    /** 账号类接口（登录轮询、jobToken、userinfo、用量、活动）。 */
    const val OPENAPI = "https://openapi.qoder.com.cn"

    /** 业务网关（模型目录、对话、队列）。 */
    const val API = "https://gateway.qoder.com.cn"

    /** 国内站 CLI 的生产环境 client id。 */
    const val CLIENT_ID = "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"

    /** 对话入口。查询参数是 Qoder 客户端固定带的，少一个就可能被判成「非官方客户端」。 */
    const val CHAT_URL = "$API/algo/api/v2/service/pro/sse/agent_chat_generation" +
        "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"

    /** 模型清单（GET，body 为空串）。 */
    const val MODELS_URL = "$API/algo/api/v2/model/list?Encode=1"

    /** 10605 排队状态查询。 */
    const val QUEUE_STATUS_URL = "$API/algo/api/v2/service/ask/queue/status"

    /** 队列租约释放（防止账号长期占坑，见 [QoderProvider] 的说明）。 */
    const val QUEUE_FINISH_URL = "$API/algo/api/v2/service/ask/finish?Encode=1"

    /**
     * 必须与 Qoder 桌面端内置 worker runtime 的版本一致。
     *
     * 信封同时声明 `Cosy-ClientType: 10`（桌面端）；旧版本号会让上游反复回 10605 死排队。
     */
    const val COSY_VERSION = "1.1.107-hotfix.5"

    /** Qoder 的系统提示词首行。上游按它认「这是自家 agent 的请求」。 */
    const val QODER_SYS = "You are a Qoder agent. Use the instructions below and the tools available to you to assist the user."

    /** Qoder 桌面端内置的 1024 位 RSA 公钥（用于包裹每次请求的 AES key）。 */
    private const val RSA_PEM = "-----BEGIN PUBLIC KEY-----\n" +
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDA8iMH5c02LilrsERw9t6Pv5Nc\n" +
        "4k6Pz1EaDicBMpdpxKduSZu5OANqUq8er4GM95omAGIOPOh+Nx0spthYA2BqGz+l\n" +
        "6HRkPJ7S236FZz73In/KVuLnwI8JJ2CbuJap8kvheCCZpmAWpb/cPx/3Vr/J6I17\n" +
        "XcW+ML9FoCI6AOvOzwIDAQAB\n" +
        "-----END PUBLIC KEY-----"

    /** Qoder 的自定义 base64 字母表（64 个字符，`$` 单独当填充）。 */
    private val COSY_ALPHABET = "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!".toCharArray()

    private val BASE64_STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val BASE64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    // ------------------------------------------------------------------ 编码

    /** 6 位一组查自定义字母表；尾部补 `$` 到 4 的倍数。 */
    private fun segmentEncode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 4 / 3 + 4)
        var acc = 0
        var nb = 0
        for (b in bytes) {
            acc = ((acc shl 8) or (b.toInt() and 0xFF)) and 0xFFFFFF
            nb += 8
            while (nb >= 6) {
                nb -= 6
                out.append(COSY_ALPHABET[(acc shr nb) and 63])
            }
        }
        if (nb > 0) out.append(COSY_ALPHABET[(acc shl (6 - nb)) and 63])
        while (out.length % 4 != 0) out.append('$')
        return out.toString()
    }

    /** 首尾各 1/3 对调；长度不足 3 时原样返回。 */
    private fun swapThirds(s: String): String {
        val t = s.length / 3
        if (t == 0) return s
        return s.substring(s.length - t) + s.substring(t, s.length - t) + s.substring(0, t)
    }

    private fun indexOfAlphabet(c: Char): Int {
        for (i in COSY_ALPHABET.indices) if (COSY_ALPHABET[i] == c) return i
        return -1
    }

    /** 请求体编码：JSON 文本 → 线上字节串。 */
    fun encodeBody(text: String): String = swapThirds(segmentEncode(text.toByteArray(Charsets.UTF_8)))

    /** 响应体解码：线上字节串 → JSON 文本。 */
    fun decodeBody(wire: String): String {
        val s = swapThirds(wire)
        val out = java.io.ByteArrayOutputStream()
        var g = 0
        while (g + 4 <= s.length) {
            val vals = IntArray(4)
            var n = 0
            for (k in 0 until 4) {
                val c = s[g + k]
                if (c == '$') continue
                val idx = indexOfAlphabet(c)
                if (idx < 0) continue
                vals[n++] = idx
            }
            if (n > 0) {
                var x = 0L
                for (k in 0 until n) x = x * 64 + vals[k]
                val bytes = (6 * n) / 8
                for (k in 0 until bytes) {
                    val shift = 6 * n - 8 * (k + 1)
                    out.write(((x shr shift) and 0xFF).toInt())
                }
            }
            g += 4
        }
        return out.toString("UTF-8")
    }

    private fun base64Encode(data: ByteArray, alphabet: String, padding: Boolean): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val remain = data.size - i
            var n = (data[i].toInt() and 0xFF) shl 16
            if (remain > 1) n = n or ((data[i + 1].toInt() and 0xFF) shl 8)
            if (remain > 2) n = n or (data[i + 2].toInt() and 0xFF)
            out.append(alphabet[(n ushr 18) and 63])
            out.append(alphabet[(n ushr 12) and 63])
            if (remain > 1) out.append(alphabet[(n ushr 6) and 63]) else if (padding) out.append('=')
            if (remain > 2) out.append(alphabet[n and 63]) else if (padding) out.append('=')
            i += 3
        }
        return out.toString()
    }

    /** 标准 base64（带填充）。 */
    fun b64(data: ByteArray): String = base64Encode(data, BASE64_STANDARD, true)

    /** URL 安全的 base64（无填充），PKCE 的 challenge 用它。 */
    fun b64UrlNoPad(data: ByteArray): String = base64Encode(data, BASE64_URL, false)

    // ------------------------------------------------------------------ 摘要

    fun md5Hex(text: String): String = hex(MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)))

    fun sha256Hex(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun sha256B64Url(text: String): String =
        b64UrlNoPad(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 15])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /** 32 位随机 hex（当 AES key 与各种一次性标识）。 */
    fun hexId(): String = UUID.randomUUID().toString().replace("-", "")

    fun randomVerifier(): String {
        val bytes = ByteArray(64)
        SecureRandom().nextBytes(bytes)
        return b64UrlNoPad(bytes)
    }

    /** 机器架构字符串，Qoder 按它判「这是哪个平台的客户端」。 */
    fun machineOS(): String {
        val arch = System.getProperty("os.arch").orEmpty().lowercase()
        val normalized = when {
            arch == "aarch64" || arch == "arm64" -> "aarch64"
            arch == "amd64" || arch == "x86_64" -> "x86_64"
            arch.isEmpty() -> "aarch64"
            else -> arch
        }
        return normalized + "_linux"
    }

    /** 机器名（只允许可打印 ASCII；拿不到就给空串，让调用方省略这个头）。 */
    fun machineHostname(): String = try {
        val raw = java.net.InetAddress.getLocalHost().hostName?.trim().orEmpty()
        if (raw.isEmpty()) {
            ""
        } else {
            val cleaned = raw.map { c -> if (c.code in 0x21..0x7E) c else '-' }
                .joinToString("")
                .replace(Regex("-{2,}"), "-")
                .trim('-')
            if (cleaned.isEmpty()) "unknown" else cleaned.take(96)
        }
    } catch (_: Throwable) {
        ""
    }

    // ------------------------------------------------------------------ COSY 信封

    private val rsaKey: PublicKey by lazy {
        val body = RSA_PEM.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "")
        val der = Base64.getDecoder().decode(body.replace(Regex("[\\s\\r\\n]"), ""))
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    }

    /** 把用户信息加密成 COSY 信封的 `info`（AES 密文）与 `key`（RSA 包裹的 AES key）两段。 */
    fun userBlob(credential: QoderCredential): Pair<String, String> {
        val raw = JsonObject().apply {
            addProperty("uid", credential.uid)
            addProperty("aid", "")
            addProperty("name", credential.name)
            addProperty("email", credential.email)
            addProperty("security_oauth_token", credential.access)
        }.toString()
        // AES-128-CBC，key 同时充当 IV，key 取 16 个 ASCII 字符
        val keyStr = hexId().substring(0, 16)
        val keyBytes = keyStr.toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(keyBytes))
        val info = b64(cipher.doFinal(raw.toByteArray(Charsets.UTF_8)))
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, rsaKey)
        val wrapped = b64(rsa.doFinal(keyBytes))
        return info to wrapped
    }

    /**
     * 为一次调用生成全套 COSY 头。
     *
     * [bodyWire] 必须是**已经过 [encodeBody] 的线上串** —— 签名算的是真正发出去的字节。
     */
    fun cosyHeaders(
        url: String,
        credential: QoderCredential,
        bodyWire: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Map<String, String> {
        val ts = nowMillis / 1000
        val (info, wrapped) = userBlob(credential)
        val payload = b64(
            JsonObject().apply {
                addProperty("version", "v1")
                addProperty("requestId", UUID.randomUUID().toString())
                addProperty("info", info)
                addProperty("cosyVersion", COSY_VERSION)
                addProperty("ideVersion", "")
            }.toString().toByteArray(Charsets.UTF_8),
        )
        var path = runCatching { URL(url).path }.getOrDefault("")
        if (path.startsWith("/algo")) path = path.substring(5)
        val sig = md5Hex("$payload\n$wrapped\n$ts\n$bodyWire\n$path")
        val machine = credential.machineId.trim().ifEmpty { hexId() }
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        headers["Accept-Encoding"] = "identity"
        headers["Content-Type"] = "application/json"
        // 关键：Authorization 不是裸签名，而是三段式（Bearer + COSY + 点号 + payload + 点号 + sig）
        headers["Authorization"] = "Bearer COSY.$payload.$sig"
        headers["Cosy-Business-Product"] = "app"
        headers["Cosy-Business-Type"] = "agent"
        headers["Cosy-ClientIp"] = machine
        headers["Cosy-ClientType"] = "10"
        headers["Cosy-Data-Policy"] = "disagree"
        headers["Cosy-Date"] = ts.toString()
        headers["Cosy-Key"] = wrapped
        headers["Cosy-MachineId"] = machine
        headers["Cosy-MachineToken"] = machine
        headers["Cosy-MachineType"] = "5"
        headers["Cosy-MachineOS"] = machineOS()
        headers["Cosy-Scene"] = "app"
        headers["Cosy-User"] = credential.uid
        headers["Cosy-Version"] = COSY_VERSION
        headers["Login-Version"] = "v2"
        return headers
    }

    /**
     * 聊天专用的头集合。
     *
     * 与 [cosyHeaders] 的差异不是随手改的：`Cosy-MachineToken` / `Cosy-MachineType` /
     * `Cosy-ClientIp` 本该是桌面端 runtime-info 里的真实设备身份，手机端拿不到，
     * **省略**才是对的（拿 machineId 顶替会让上游直接 500）。同时补 `Cosy-MachineHostname`
     * 与 SSE 相关头，以及模型定位用的 `X-Model-Key` / `X-Model-Source`。
     */
    fun chatHeaders(
        credential: QoderCredential,
        bodyWire: String,
        modelKey: String,
        modelSource: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Map<String, String> {
        val headers = LinkedHashMap(cosyHeaders(CHAT_URL, credential, bodyWire, nowMillis))
        headers.remove("Cosy-ClientIp")
        headers.remove("Cosy-MachineToken")
        headers.remove("Cosy-MachineType")
        val host = machineHostname()
        if (host.isNotEmpty()) headers["Cosy-MachineHostname"] = host
        headers["Accept"] = "text/event-stream"
        headers["Cache-Control"] = "no-cache"
        if (modelKey.isNotEmpty()) headers["X-Model-Key"] = modelKey
        if (modelSource.isNotEmpty()) headers["X-Model-Source"] = modelSource
        return headers
    }

    // ------------------------------------------------------------------ 系统提示词规避

    /**
     * 精准规避会触发 Qoder CN 400 / 10605 死排队的**外部 CLI / Agent 系统提示词句式**。
     *
     * 只认这几种确切的句式，绝不对普通角色名做宽泛改写 —— 手机端酒馆/聊天客户端的
     * 正常角色设定被误改，比死排队更糟。
     */
    fun sanitizeSystemPrompt(text: String): String {
        if (text.isEmpty()) return ""
        var out = KIMI_CODE_LINE.replace(text, "$1You are a coding agent")
        out = CLAUDE_CODE_LINE.replace(out, java.util.regex.Matcher.quoteReplacement(AGENT_SDK_LINE))
        out = HARNESS_OPENER_LINE.replace(out, "$1, $2")
        out = KNOWN_CLI_COMMA_LINE.replace(out, "You are $1. You are ")
        return out
    }

    private const val AGENT_SDK_LINE = "You are a Claude agent, built on Anthropic's Claude Agent SDK."

    private val CLAUDE_CODE_LINE = Regex(
        "You\\s+are\\s+Claude\\s+Code,\\s+Anthropic's\\s+official\\s+CLI\\s+for\\s+Claude" +
            "(?:,\\s+running\\s+within\\s+the\\s+Claude\\s+Agent\\s+SDK)?\\.",
    )

    private val HARNESS_OPENER_LINE = Regex(
        "(?i)(\\bYou are (?:an?|the)\\s[^\\n.,]{0,60}?\\b(?:agent|assistant))\\s+" +
            "(powered by|running on|running in|built on|based on)\\b",
    )

    private val KIMI_CODE_LINE = Regex("(?im)^([ \\t]*)You\\s+are\\s+Kimi\\s+Code\\b")

    private val KNOWN_CLI_COMMA_LINE = Regex(
        "(?m)\\bYou are (ZCode|Codex|Cursor|Cline|OpenCode|Claude|ChatGPT|WorkBuddy|Roo Code|" +
            "Kilo Code|Windsurf|Trae|Devin|Aider|Continue|Gemini CLI),[ \\t]*" +
            "(?=(?:an?|the|based|built|powered|running|made|created|developed|trained)\\b)",
    )

    /** URL 查询参数编码。 */
    fun urlEncode(text: String): String = URLEncoder.encode(text, "UTF-8")
}
