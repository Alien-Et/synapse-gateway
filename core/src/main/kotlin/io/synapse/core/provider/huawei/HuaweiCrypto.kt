package io.synapse.core.provider.huawei

import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 华为云两套签名与登录用到的密码学原件。
 *
 * - PKCE（S256）：授权码换 token 时防截获；
 * - DPoP（ES256）：STS 的 token 请求必须带一个由本机私钥签的 `dpop+jwt`；
 * - SDK-HMAC-SHA256：CodeArts / IAM / CLAW 这些华为 API 网关的请求签名；
 * - V11-HMAC-SHA256：OfficeAce 订阅接口的另一套签名（密钥要派生）。
 */
object HuaweiCrypto {
    private val random = SecureRandom()

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun randomHex(n: Int): String = randomBytes(n).joinToString("") { "%02x".format(it) }

    fun b64url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun b64url(text: String): String = b64url(text.toByteArray(Charsets.UTF_8))

    fun b64decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    fun sha256(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = sha256(data).toHex()

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    fun hmacSha256Hex(key: String, data: String): String =
        hmacSha256(key.toByteArray(Charsets.UTF_8), data.toByteArray(Charsets.UTF_8)).toHex()

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** RFC 3986：除 unreserved 字符外全部百分号编码（网关校验签名时的编码方式）。 */
    fun rfc3986(s: String): String {
        val out = StringBuilder()
        for (ch in s) {
            val c = ch.code
            val unreserved = (c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) ||
                (c in '0'.code..'9'.code) || c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (unreserved) out.append(ch) else {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) out.append("%%%02X".format(b))
            }
        }
        return out.toString()
    }

    /** `20261030T081500Z`：两种签名共用的 X-Sdk-Date 形式。 */
    fun sdkDate(nowMillis: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(java.util.Date(nowMillis))
    }

    /** 查询串按签名口径排列：键排序、再按值排序，逐对 RFC 3986 编码。 */
    internal fun canonicalQuery(query: String?): String {
        if (query.isNullOrEmpty()) return ""
        return query.split('&').filter { it.isNotEmpty() }.map { pair ->
            val i = pair.indexOf('=')
            if (i < 0) URLDecoder.decode(pair, "UTF-8") to "" else
                URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8")
        }.sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${rfc3986(it.first)}=${rfc3986(it.second)}" }
    }

    // ------------------------------------------------------------------ PKCE

    class Pkce(val verifier: String, val challenge: String)

    fun newPkce(): Pkce {
        val verifier = b64url(randomBytes(48))
        return Pkce(verifier, b64url(sha256(verifier.toByteArray(Charsets.UTF_8))))
    }

    // ------------------------------------------------------------------ DPoP

    /** ES256 (P-256) 密钥对，三段都是 base64url 的坐标 / 私钥标量，可直接存进凭证 JSON。 */
    class DpopKey(val x: String, val y: String, val d: String) {
        fun publicJwk(): String = """{"kty":"EC","crv":"P-256","x":"$x","y":"$y"}"""
    }

    fun newDpopKey(): DpopKey {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pair = generator.generateKeyPair()
        val pub = pair.public as ECPublicKey
        val priv = pair.private as java.security.interfaces.ECPrivateKey
        return DpopKey(
            x = b64url(pub.w.affineX.toPadded()),
            y = b64url(pub.w.affineY.toPadded()),
            d = b64url(priv.s.toPadded()),
        )
    }

    private fun BigInteger.toPadded(): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun restorePublic(key: DpopKey): ECPublicKey {
        val x = BigInteger(1, b64decode(key.x))
        val y = BigInteger(1, b64decode(key.y))
        val params = java.security.AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val point = java.security.spec.ECPoint(x, y)
        val pubSpec = java.security.spec.ECPublicKeySpec(point, params)
        return KeyFactory.getInstance("EC").generatePublic(pubSpec) as ECPublicKey
    }

    private fun privateKeyOf(key: DpopKey): java.security.interfaces.ECPrivateKey {
        // 从公钥坐标重建参数，再用私钥标量构造 PKCS#8 形式的 EC 私钥
        val params = (restorePublic(key).params)
        val d = BigInteger(1, b64decode(key.d))
        val privSpec = java.security.spec.ECPrivateKeySpec(d, params)
        return KeyFactory.getInstance("EC").generatePrivate(privSpec) as java.security.interfaces.ECPrivateKey
    }

    /**
     * 一个 `dpop+jwt` 证明：头部带公钥 JWK，载荷是 htm / htu / iat / jti，ES256 签名。
     * WebCrypto 给的签名是裸的 r‖s，JWS 的 ES256 正是这个形状；Java 给的是 DER，要拆开。
     */
    fun dpopProof(key: DpopKey, htm: String, htu: String, nowMillis: Long): String {
        val header = """{"alg":"ES256","typ":"dpop+jwt","jwk":${key.publicJwk()}}"""
        val payload = """{"htm":"$htm","htu":"$htu","iat":${nowMillis / 1000},"jti":"${randomHex(32)}"}"""
        val signingInput = "${b64url(header)}.${b64url(payload)}"
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKeyOf(key))
            update(signingInput.toByteArray(Charsets.UTF_8))
        }.sign()
        return "$signingInput.${b64url(derToRaw(signature))}"
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        // SEQUENCE { INTEGER r, INTEGER s }
        var offset = 2
        fun readInt(): ByteArray {
            val len = der[offset + 1].toInt() and 0xff
            val start = offset + 2
            var value = der.copyOfRange(start, start + len)
            // 去掉前导 0
            while (value.size > 1 && value[0] == 0.toByte()) value = value.copyOfRange(1, value.size)
            offset = start + len
            return value
        }
        val r = readInt()
        val s = readInt()
        fun pad(b: ByteArray) = if (b.size < 32) ByteArray(32 - b.size) + b else b
        return pad(r) + pad(s)
    }

    /** 用公钥验一个 dpop 证明（测试与自检用）。 */
    fun verifyDpop(proof: String): Boolean = try {
        val parts = proof.split('.')
        require(parts.size == 3)
        val headerJson = String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8)
        val m = Regex(""""x":"([^"]+)","y":"([^"]+)"""").find(headerJson) ?: return false
        val key = DpopKey(m.groupValues[1], m.groupValues[2], "")
        val ok = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(restorePublic(key))
            update("${parts[0]}.${parts[1]}".toByteArray(Charsets.UTF_8))
        }.verify(rawToDer(Base64.getUrlDecoder().decode(parts[2])))
        ok
    } catch (e: Exception) {
        false
    }

    private fun rawToDer(raw: ByteArray): ByteArray {
        fun int(b: ByteArray): ByteArray {
            var v = b
            if (v[0].toInt() < 0) v = byteArrayOf(0) + v
            while (v.size > 1 && v[0] == 0.toByte() && v[1].toInt() >= 0) v = v.copyOfRange(1, v.size)
            return byteArrayOf(0x02, v.size.toByte()) + v
        }
        val r = int(raw.copyOfRange(0, 32))
        val s = int(raw.copyOfRange(32, 64))
        val body = r + s
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    // ------------------------------------------------------------------ SDK-HMAC-SHA256

    /**
     * 华为 APIG 的请求签名。返回的头要**原样**随请求发出（含参与签名的附加头）。
     *
     * 规范请求 = 方法、路径（补 `/`）、排好序的查询串、按名排序的头、空行、签名头清单、body 哈希；
     * 再对 `SDK-HMAC-SHA256\n日期\n规范请求哈希` 做 HMAC-SHA256。
     */
    fun signSdkHmacSha256(
        accessKey: String,
        secretKey: String,
        securityToken: String,
        method: String,
        url: String,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
        nowMillis: Long,
    ): Map<String, String> {
        val uri = URI(url)
        var path = uri.rawPath.orEmpty().ifEmpty { "/" }
        if (!path.endsWith("/")) path += "/"
        val date = sdkDate(nowMillis)
        val payloadHash = sha256Hex(body ?: "")
        val headers = LinkedHashMap<String, String>()
        headers["host"] = uri.host
        headers["x-sdk-date"] = date
        headers["x-sdk-content-sha256"] = payloadHash
        headers["x-security-token"] = securityToken
        // 参与签名的头名一律**小写**：华为官方 SDK 与 APIG 服务端重建 canonical 时
        // 都把头名转小写（参考实现的 inferenceHeaders 也经 `new Headers()` 规范化）。
        // 客户端若用 `X-Language` 这类混合大小写签名，服务端按小写重算就对不上——
        // 表现正是 APIG.0301 verify ak sk signature fail。
        extraHeaders.forEach { (k, v) -> headers[k.lowercase()] = v }
        if (!method.equals("GET", ignoreCase = true)) headers["content-type"] = "application/json"
        val signed = headers.keys.sorted()
        val canonical = buildString {
            append(method.uppercase()).append('\n')
            append(path).append('\n')
            append(canonicalQuery(uri.rawQuery)).append('\n')
            signed.forEach { append(it).append(':').append(headers[it]).append('\n') }
            append('\n')
            append(signed.joinToString(";")).append('\n')
            append(payloadHash)
        }
        val stringToSign = "SDK-HMAC-SHA256\n$date\n${sha256Hex(canonical)}"
        val signature = hmacSha256Hex(secretKey, stringToSign)
        val out = LinkedHashMap<String, String>()
        signed.forEach { out[it] = headers[it]!! }
        out["Authorization"] = "SDK-HMAC-SHA256 Access=$accessKey,SignedHeaders=${signed.joinToString(";")},Signature=$signature"
        return out
    }

    // ------------------------------------------------------------------ V11-HMAC-SHA256

    /**
     * OfficeAce 订阅接口的签名。与 SDK 签名的差别都是实测出来的，缺一不可：
     * 签名密钥是派生的（HMAC(HMAC(ak, sk), scope‖0x01) 的前 32 字节再转 hex）；
     * `X-Security-Token` 与 `x-subscription-type: v2` 必签；路径逐段解码再编码。
     */
    fun signV11HmacSha256(
        accessKey: String,
        secretKey: String,
        securityToken: String,
        method: String,
        url: String,
        body: String?,
        projectId: String = "",
        nowMillis: Long,
        region: String = "cn-southwest-2",
        service: String = "apic",
    ): Map<String, String> {
        val uri = URI(url)
        val date = sdkDate(nowMillis)
        val path = uri.rawPath.orEmpty().split('/').joinToString("/") { rfc3986(URLDecoder.decode(it, "UTF-8")) }
        val canonicalUri = if (path.endsWith("/")) path else "$path/"
        val original = LinkedHashMap<String, String>()
        original["x-subscription-type"] = "v2"
        original["X-Sdk-Date"] = date
        original["X-Security-Token"] = securityToken.trim()
        original["Host"] = uri.host
        if (method == "POST") original["Content-Type"] = "application/json;charset=utf8"
        if (projectId.isNotEmpty()) original["X-Project-ID"] = projectId
        val lower = original.entries.associate { it.key.lowercase() to it.value.trim().replace(Regex("\\s+"), " ") }
        val signed = lower.keys.sorted()
        val canonicalHeaders = signed.joinToString("") { "$it:${lower[it]}\n" }
        val payloadHash = sha256Hex(body ?: "")
        val canonical = listOf(method, canonicalUri, canonicalQuery(uri.rawQuery), canonicalHeaders, signed.joinToString(";"), payloadHash)
            .joinToString("\n")
        val scope = "${date.substring(0, 8)}/$region/$service"
        val stringToSign = listOf("V11-HMAC-SHA256", date, scope, sha256Hex(canonical)).joinToString("\n")
        val u1 = hmacSha256(accessKey.toByteArray(Charsets.UTF_8), secretKey.toByteArray(Charsets.UTF_8))
        val derived = hmacSha256(u1, scope.toByteArray(Charsets.UTF_8) + byteArrayOf(1)).copyOfRange(0, 32).toHex()
        val signature = hmacSha256Hex(derived, stringToSign)
        val out = LinkedHashMap<String, String>()
        original.forEach { out[it.key] = it.value }
        out["Authorization"] = "V11-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=${signed.joinToString(";")}, Signature=$signature"
        return out
    }
}
