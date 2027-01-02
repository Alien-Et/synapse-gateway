package io.synapse.core.provider.raccoon

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小浣熊手机号密码登录的凭证加密。
 *
 * 密码端点要求 phone 与 password 都先经 AES-CFB 加密（IV 随机 16 字节，密文 = IV+密文
 * 整体 Base64）。密钥是客户端内置的固定传输密钥，与参考实现保持同一把。
 */
internal const val RACCOON_PASSWORD_KEY = "senseraccoon2023"

internal fun raccoonEncryptCredential(value: String): String {
    val key = RACCOON_PASSWORD_KEY.toByteArray(Charsets.UTF_8)
    require(key.size == 16 || key.size == 24 || key.size == 32) { "密码加密密钥长度不合法" }
    val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/CFB/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    return Base64.getEncoder().encodeToString(iv + encrypted)
}
