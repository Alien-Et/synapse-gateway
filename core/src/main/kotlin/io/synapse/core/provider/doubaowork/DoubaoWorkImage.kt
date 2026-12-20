package io.synapse.core.provider.doubaowork

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 豆包工作的图片上传（火山 ImageX + TOS 直传）。
 *
 * ## 为什么要四步
 *
 * 上游不接受「把图片塞进请求体」，也不接受外链 —— 必须先传到它自己的存储，
 * 拿到 `uri` 再作为附件块引用：
 *
 * ```text
 * 1. POST /alice/resource/prepare_upload    → 拿 AK/SK/SessionToken 与 upload_host
 * 2. GET  https://{imagex}/?Action=ApplyImageUpload  → 拿 StoreUri / Auth / SessionKey / UploadHosts
 * 3. POST https://{tos}/upload/v1/{StoreUri}         → 二进制直传（带 Content-CRC32 与 Auth）
 * 4. POST https://{imagex}/?Action=CommitImageUpload → 提交并拿最终 Uri 与尺寸
 * ```
 *
 * ## 两步都要签名，但签法不同
 *
 * - 第 2/4 步是**火山 OpenAPI 的 AWS S3 V4 签名**（`x-amz-*` 头 + Authorization 里的
 *   `Credential/SignedHeaders/Signature`），见 [signS3V4]；
 * - 第 3 步是 **TOS 自己的 `Auth` 串**，直接放 `Authorization` 头，不用再算。
 *
 * ## 上传主机必须校验
 *
 * `upload_host` 来自上游响应，直接拿去 POST 等于让上游决定「我们把图片发到哪」。
 * 所以只允许火山自家的 imagex 域名与 `tos-d-*.bytedancevod.com` 那批节点，
 * 见 [trustedUploadHost]。同理 `StoreUri` 要做路径穿越检查。
 *
 * ## 图片下载只允许公网地址
 *
 * `image_url` 来自客户端，直接去 GET 就是一个 SSRF 入口（能打内网、打元数据服务）。
 * 这里限制：只允许 http(s)、端口必须是 80/443、解析出来的地址必须是公网、不允许代理。
 */
internal object DoubaoWorkImage {

    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024

    private const val IMAGEX_SERVICE = "a9rns2rl98"
    private const val PREPARE_PATH = "/alice/resource/prepare_upload"
    private const val REGION = "cn-north-1"
    private const val SERVICE = "imagex"
    private const val IMAGEX_VERSION = "2018-08-01"

    data class ImageInfo(val format: String, val mime: String, val width: Int, val height: Int)

    // ------------------------------------------------------------------ 上传

    /**
     * 上传一张图片，返回可以直接放进 `attachment_block` 的附件对象。
     *
     * [imageUrl] 可以是 `data:` URL（内嵌 base64）或公网 http(s) 地址。
     */
    fun upload(
        account: JsonObject,
        imageUrl: String,
        baseUrlOverride: String = "",
        onSetCookies: (List<String>) -> Unit = {},
    ): JsonObject {
        val bytes = readImageBytes(imageUrl)
        val info = sniff(bytes)
            ?: throw DoubaoWorkApi.Failure(400, "unsupported_image", "只支持 png / jpeg / webp / gif 图片")
        if (bytes.size > MAX_IMAGE_BYTES) {
            throw DoubaoWorkApi.Failure(400, "image_too_large", "图片超过 20MB 限制")
        }

        // Step 1：申请上传凭据
        val prepared = DoubaoWorkApi.apiJson(
            account,
            PREPARE_PATH,
            JsonObject().apply {
                addProperty("tenant_id", "5")
                addProperty("scene_id", "5")
                addProperty("resource_type", 2)
            },
            baseUrlOverride = baseUrlOverride,
            onSetCookies = onSetCookies,
        )
        val token = prepared.objOrNull("upload_auth_token")
        var host = prepared.stringOrNull("upload_host").orEmpty()
        val serviceId = prepared.stringOrNull("service_id").orEmpty().ifEmpty { IMAGEX_SERVICE }
        if (token == null || token.stringOrNull("access_key").orEmpty().isEmpty() ||
            token.stringOrNull("secret_key").orEmpty().isEmpty() || host.isEmpty()
        ) {
            throw DoubaoWorkApi.Failure(502, "image_upload_failed", "豆包没有返回图片上传凭据")
        }
        host = trustedUploadHost(host, storage = false)

        // Step 2：ApplyImageUpload
        val applyQuery = linkedMapOf(
            "ServiceId" to serviceId,
            "NeedFallback" to "true",
            "FileSize" to bytes.size.toString(),
            "FileExtension" to "." + if (info.format == "jpeg") "jpg" else info.format,
        )
        val applied = imagexCall(token, host, "ApplyImageUpload", applyQuery, ByteArray(0), "GET")
        val address = applied.objOrNull("UploadAddress")
        val store = address?.arrayOrNull("StoreInfos")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        var uploadHost = address?.arrayOrNull("UploadHosts")?.firstOrNull()
            ?.let { runCatching { it.asString }.getOrNull() }.orEmpty()
        val storeUri = store?.stringOrNull("StoreUri").orEmpty()
        val storeAuth = store?.stringOrNull("Auth").orEmpty()
        val sessionKey = address?.stringOrNull("SessionKey").orEmpty()
        if (storeUri.isEmpty() || storeAuth.isEmpty() || uploadHost.isEmpty() || sessionKey.isEmpty()) {
            throw DoubaoWorkApi.Failure(502, "image_upload_failed", "豆包没有返回图片上传地址")
        }

        // Step 3：TOS 直传
        uploadHost = trustedUploadHost(uploadHost, storage = true)
        if (!storeUri.matches(Regex("[A-Za-z0-9_./~-]+")) || storeUri.startsWith("/") ||
            storeUri.split('/').contains("..")
        ) {
            throw DoubaoWorkApi.Failure(502, "image_upload_failed", "豆包返回的图片对象路径不受信任")
        }
        uploadToTos(uploadHost, storeUri, storeAuth, bytes, account)

        // Step 4：CommitImageUpload
        val commitBody = JsonObject().apply {
            addProperty("SessionKey", sessionKey)
            add("SuccessOids", JsonArray().apply { add(storeUri) })
        }
        val committed = imagexCall(
            token,
            host,
            "CommitImageUpload",
            linkedMapOf("ServiceId" to serviceId),
            commitBody.toString().toByteArray(StandardCharsets.UTF_8),
            "POST",
        )
        val results = committed.arrayOrNull("Results")
        val plugins = committed.arrayOrNull("PluginResult")
        val firstPlugin = plugins?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
        var imageUri = results?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?.stringOrNull("Uri").orEmpty()
        if (imageUri.isEmpty()) imageUri = firstPlugin?.stringOrNull("ImageUri").orEmpty()
        if (imageUri.isEmpty()) imageUri = storeUri

        val width = firstPlugin?.get("ImageWidth")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: info.width
        val height = firstPlugin?.get("ImageHeight")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asInt }.getOrNull()
        } ?: info.height
        val format = firstPlugin?.stringOrNull("ImageFormat").orEmpty().ifEmpty { info.format }
            .lowercase(Locale.ROOT)

        return JsonObject().apply {
            addProperty("type", 1)
            addProperty("identifier", UUID.randomUUID().toString())
            add("image", JsonObject().apply {
                addProperty("name", "image.$format")
                addProperty("uri", imageUri)
                add("image_ori", JsonObject().apply {
                    addProperty("url", "")
                    addProperty("width", width)
                    addProperty("height", height)
                    addProperty("format", format)
                    add("url_formats", JsonObject())
                })
            })
            addProperty("parse_state", 0)
            addProperty("review_state", 1)
            addProperty("upload_status", 1)
            addProperty("progress", 100)
            addProperty("src", "")
        }
    }

    private fun uploadToTos(
        host: String,
        storeUri: String,
        auth: String,
        bytes: ByteArray,
        account: JsonObject,
    ) {
        val conn = HttpSupport.open(
            url = "https://$host/upload/v1/$storeUri",
            method = "POST",
            headers = buildMap {
                put("Content-CRC32", crc32Hex(bytes))
                put("Content-Type", "application/octet-stream")
                put("Authorization", auth)
                val uid = account.stringOrNull("uid").orEmpty().trim()
                if (uid.isNotEmpty()) put("X-Storage-U", uid)
                put("Connection", "close")
            },
            connectTimeoutMs = 15_000,
            readTimeoutMs = 60_000,
        )
        try {
            // body 必须是二进制，HttpSupport.open 的 body 参数是 String，这里自己写
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            HttpSupport.readLimited(stream, 16 * 1024)
            if (status !in 200..299) {
                throw DoubaoWorkApi.Failure(502, "image_upload_failed", "图片上传到 TOS 失败（HTTP $status）")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 火山 OpenAPI 调用（S3 V4 签名）。 */
    private fun imagexCall(
        token: JsonObject,
        host: String,
        action: String,
        extraQuery: Map<String, String>,
        body: ByteArray,
        method: String,
    ): JsonObject {
        val query = linkedMapOf<String, String>()
        query["Action"] = action
        query["Version"] = IMAGEX_VERSION
        query.putAll(extraQuery)

        val headers = signS3V4(
            accessKeyId = token.stringOrNull("access_key").orEmpty(),
            secretAccessKey = token.stringOrNull("secret_key").orEmpty(),
            sessionToken = token.stringOrNull("session_token").orEmpty(),
            method = method,
            host = host,
            path = "/",
            query = query,
            body = body,
            nowMillis = System.currentTimeMillis(),
        )

        val queryString = query.entries.joinToString("&") {
            pctEncode(it.key) + "=" + pctEncode(it.value)
        }
        val conn = HttpSupport.open(
            url = "https://$host/?$queryString",
            method = method,
            headers = headers + mapOf("Connection" to "close"),
            connectTimeoutMs = 15_000,
            readTimeoutMs = 30_000,
        )
        try {
            if (method != "GET") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = HttpSupport.readLimited(stream, 256 * 1024)
            val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            val error = json?.objOrNull("ResponseMetadata")?.objOrNull("Error")
            if (status !in 200..299 || error != null) {
                val code = error?.stringOrNull("Code").orEmpty().ifEmpty { status.toString() }
                val verb = if (action == "ApplyImageUpload") "申请" else "提交"
                throw DoubaoWorkApi.Failure(502, "image_upload_failed", "豆包图片${verb}失败（$code）")
            }
            return json?.objOrNull("Result") ?: JsonObject()
        } finally {
            conn.disconnect()
        }
    }

    /** 只信任火山自家的上传主机（见类注释）。 */
    fun trustedUploadHost(value: String, storage: Boolean): String {
        val host = value.lowercase(Locale.ROOT)
        val api = host == "imagex.bytedanceapi.com" || host == "imagex.volcengineapi.com"
        // 官方 ApplyImageUpload 会在不同地域的 TOS 节点之间轮换
        val tos = host.matches(Regex("tos-d-(x-)?(hl|lf|lq)\\.bytedancevod\\.com"))
        if (host.length > 253 || (!api && !(storage && tos))) {
            throw DoubaoWorkApi.Failure(502, "image_upload_failed", "豆包返回的图片上传主机不受信任")
        }
        return host
    }

    // ------------------------------------------------------------------ 取字节

    /** 读图片字节：`data:` 内嵌或公网 http(s)。 */
    fun readImageBytes(url: String?): ByteArray {
        if (url.isNullOrBlank()) {
            throw DoubaoWorkApi.Failure(400, "unsupported_image", "图片地址为空")
        }
        val trimmed = url.trim()
        if (trimmed.startsWith("data:")) {
            val comma = trimmed.indexOf(',')
            if (comma < 0) throw DoubaoWorkApi.Failure(400, "unsupported_image", "data URL 格式无效")
            val meta = trimmed.substring(5, comma)
            val payload = trimmed.substring(comma + 1)
            val decoded = runCatching {
                if (meta.endsWith(";base64")) decodeBase64(payload)
                else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(StandardCharsets.UTF_8)
            }.getOrElse {
                throw DoubaoWorkApi.Failure(400, "unsupported_image", "图片 Base64 解码失败")
            }
            if (decoded.size > MAX_IMAGE_BYTES) {
                throw DoubaoWorkApi.Failure(400, "image_too_large", "图片超过 20MB 限制")
            }
            return decoded
        }
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            return downloadPublic(trimmed)
        }
        throw DoubaoWorkApi.Failure(400, "unsupported_image", "只支持 data: 或 http(s): 图片地址")
    }

    /**
     * 下载公网图片，最多跟 3 跳重定向。
     *
     * 每一跳都重新校验：只允许 https→https（不允许从 https 掉到 http），
     * 且目标必须仍是公网地址 —— 否则一个「公网 URL 302 到内网」就能绕过首跳检查。
     */
    private fun downloadPublic(rawUrl: String): ByteArray {
        var current = validatePublicUrl(rawUrl)
        val deadline = System.currentTimeMillis() + 30_000
        repeat(4) { hop ->
            if (System.currentTimeMillis() > deadline) {
                throw DoubaoWorkApi.Failure(502, "image_fetch_failed", "下载图片超时")
            }
            val conn = try {
                HttpSupport.open(
                    url = current,
                    method = "GET",
                    headers = mapOf("Accept" to "image/*", "User-Agent" to DoubaoWorkApi.UA),
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 15_000,
                )
            } catch (e: Exception) {
                throw DoubaoWorkApi.Failure(502, "image_fetch_failed", "下载图片失败：${e.message.orEmpty().take(120)}")
            }
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location").orEmpty()
                    if (location.isEmpty() || hop == 3) {
                        throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址重定向过多或缺少目标")
                    }
                    val next = runCatching { java.net.URI(current).resolve(location).toString() }.getOrNull()
                        ?: throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片重定向地址无效")
                    // 不允许 https 掉到 http：那一段可以被中间人改写
                    if (current.startsWith("https://") && !next.startsWith("https://")) {
                        throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片不允许从 https 跳转到 http")
                    }
                    current = validatePublicUrl(next)
                    return@repeat
                }
                if (status !in 200..299) {
                    throw DoubaoWorkApi.Failure(502, "image_fetch_failed", "下载图片失败（HTTP $status）")
                }
                val length = conn.contentLengthLong
                if (length > MAX_IMAGE_BYTES) {
                    throw DoubaoWorkApi.Failure(400, "image_too_large", "图片超过 20MB 限制")
                }
                return readBounded(conn.inputStream, MAX_IMAGE_BYTES)
            } finally {
                conn.disconnect()
            }
        }
        throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址重定向过多")
    }

    /**
     * 校验一个 URL 是否允许去下载。
     *
     * 拒绝：非 http(s)、带用户名密码、端口不是 80/443、主机是字面 IP 且不是公网、
     * 域名解析结果里出现任何非公网地址（DNS rebinding 的常见手法）。
     */
    private fun validatePublicUrl(raw: String): String {
        val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull()
            ?: throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址无效")
        val scheme = uri.scheme.orEmpty().lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片只支持 http(s) 地址")
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址不能带用户名密码")
        }
        val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
        if (port != 80 && port != 443) {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址只能用 80/443 端口")
        }
        val host = uri.host.orEmpty()
        if (host.isEmpty()) {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址缺少主机名")
        }
        val addresses = runCatching { java.net.InetAddress.getAllByName(host).toList() }.getOrElse {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "解析不了远程图片的主机名")
        }
        if (addresses.isEmpty()) {
            throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "解析不了远程图片的主机名")
        }
        for (address in addresses) {
            if (!isPublicAddress(address)) {
                throw DoubaoWorkApi.Failure(400, "unsafe_image_url", "远程图片地址指向非公网地址，已拒绝")
            }
        }
        return raw.trim()
    }

    /** 公网地址判据：排掉环回/私有/链路本地/组播/CGNAT/文档保留段等。 */
    private fun isPublicAddress(address: java.net.InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        return if (bytes.size == 4) {
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            val third = bytes[2].toInt() and 0xFF
            first != 0 && first < 224 &&
                !(first == 100 && second in 64..127) &&
                !(first == 192 && second == 0 && (third == 0 || third == 2)) &&
                !(first == 192 && second == 88 && third == 99) &&
                !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) &&
                !(first == 203 && second == 0 && third == 113)
        } else {
            // IPv6：只放 2000::/3 里的全球单播，排掉 2001::/32（Teredo）与 2001:db8::/32（文档）
            val first = bytes[0].toInt() and 0xFF
            val second = bytes[1].toInt() and 0xFF
            val third = bytes[2].toInt() and 0xFF
            (first and 0xe0) == 0x20 &&
                !(first == 0x20 && second == 2) &&
                !(first == 0x20 && second == 1 && (third < 2 ||
                    (third == 0x0d && (bytes[3].toInt() and 0xFF) == 0xb8))) &&
                !(first == 0x3f && (second and 0xf0) == 0xf0)
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw DoubaoWorkApi.Failure(400, "image_too_large", "图片超过 20MB 限制")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    /** 宽容的 base64 解码（接受 URL-safe 变体、忽略空白）。 */
    private fun decodeBase64(input: String): ByteArray {
        val out = ByteArrayOutputStream((input.length * 3) / 4)
        var buffer = 0
        var bits = 0
        for (c in input) {
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') continue
            if (c == '=') break
            val value = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> throw IllegalArgumentException("非法 base64 字符")
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 嗅探 / 签名

    /** 按文件头识别格式与尺寸（不信任扩展名与 Content-Type）。 */
    fun sniff(b: ByteArray?): ImageInfo? {
        if (b == null || b.size < 12) return null
        if ((b[0].toInt() and 0xFF) == 0x89 && b[1] == 'P'.code.toByte() &&
            b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        ) {
            val w = if (b.size >= 24) u32be(b, 16) else 0
            val h = if (b.size >= 24) u32be(b, 20) else 0
            return ImageInfo("png", "image/png", w, h)
        }
        if ((b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xFF) == 0xD8) {
            var at = 2
            while (at + 9 < b.size) {
                if ((b[at].toInt() and 0xFF) != 0xFF) {
                    at++
                    continue
                }
                val marker = b[at + 1].toInt() and 0xFF
                val isSof = (marker in 0xC0..0xC3) || (marker in 0xC5..0xC7) ||
                    (marker in 0xC9..0xCB) || (marker in 0xCD..0xCF)
                if (isSof) {
                    val h = u16be(b, at + 5)
                    val w = u16be(b, at + 7)
                    return ImageInfo("jpeg", "image/jpeg", w, h)
                }
                val segLen = u16be(b, at + 2)
                if (segLen < 2) break
                at += 2 + segLen
            }
            return ImageInfo("jpeg", "image/jpeg", 0, 0)
        }
        if (b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) {
            return ImageInfo("webp", "image/webp", 0, 0)
        }
        if (b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()) {
            return ImageInfo("gif", "image/gif", u16le(b, 6), u16le(b, 8))
        }
        return null
    }

    private fun u16be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    fun crc32Hex(data: ByteArray): String {
        val crc = CRC32()
        crc.update(data)
        return String.format(Locale.ROOT, "%08x", crc.value and 0xffffffffL)
    }

    /**
     * AWS Signature V4（火山 OpenAPI 用它）。
     *
     * 返回要带上的请求头（`x-amz-date` / `x-amz-content-sha256` /
     * 可选 `x-amz-security-token` / `Authorization`）。
     * `host` 必须参与签名但**不要**放进返回值：它是 HTTP 客户端自己带的头。
     */
    fun signS3V4(
        accessKeyId: String,
        secretAccessKey: String,
        sessionToken: String,
        method: String,
        host: String,
        path: String,
        query: Map<String, String>,
        body: ByteArray,
        nowMillis: Long,
    ): Map<String, String> {
        val format = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        val amzDate = format.format(java.util.Date(nowMillis))
        val shortDate = amzDate.substring(0, 8)
        val payloadHash = sha256Hex(body)

        val baseHeaders = TreeMap<String, String>()
        baseHeaders["host"] = host
        baseHeaders["x-amz-date"] = amzDate
        if (sessionToken.isNotEmpty()) baseHeaders["x-amz-security-token"] = sessionToken

        val canonicalHeaders = StringBuilder()
        val signedHeaders = StringBuilder()
        for ((key, value) in baseHeaders) {
            canonicalHeaders.append(key).append(':').append(value).append('\n')
            if (signedHeaders.isNotEmpty()) signedHeaders.append(';')
            signedHeaders.append(key)
        }

        val sortedQuery = TreeMap(query)
        val canonicalQuery = sortedQuery.entries.joinToString("&") {
            pctEncode(it.key) + "=" + pctEncode(it.value)
        }

        val canonicalRequest = method.uppercase(Locale.ROOT) + "\n" + path + "\n" + canonicalQuery +
            "\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash
        val scope = "$shortDate/$REGION/$SERVICE/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" + sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8))

        val kDate = hmacSha256(("AWS4$secretAccessKey").toByteArray(StandardCharsets.UTF_8), shortDate)
        val kRegion = hmacSha256(kDate, REGION)
        val kService = hmacSha256(kRegion, SERVICE)
        val kSigning = hmacSha256(kService, "aws4_request")
        val signature = hex(hmacSha256(kSigning, stringToSign))

        return linkedMapOf(
            "x-amz-date" to amzDate,
            "x-amz-content-sha256" to payloadHash,
            "x-amz-security-token" to sessionToken,
            "Authorization" to "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope" +
                ", SignedHeaders=$signedHeaders, Signature=$signature",
        ).filterValues { it.isNotEmpty() }
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sha256Hex(data: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(data))

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }

    /** AWS 规范的百分号编码：空格 `%20`、`*` 编成 `%2A`、`~` 不编。 */
    private fun pctEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
}
