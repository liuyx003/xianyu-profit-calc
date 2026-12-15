package com.liu.momohelper

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * AES-256-GCM 端到端加密（与服务器 server.py 的实现对齐）。
 * 密钥 = SHA-256(Token)。信封：{"v":1,"n":base64(nonce),"c":base64(密文+tag)}。
 */
object Crypto {
    private fun key(token: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))

    fun encrypt(token: String, plainJson: String): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(token), "AES"), GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        val env = JSONObject()
        env.put("v", 1)
        env.put("n", Base64.encodeToString(nonce, Base64.NO_WRAP))
        env.put("c", Base64.encodeToString(ct, Base64.NO_WRAP))
        return env.toString()
    }

    /** 解密失败返回 null（不要抛异常到调用方）。 */
    fun decrypt(token: String, envelope: String): String? {
        return try {
            val env = JSONObject(envelope)
            if (env.optInt("v", 0) != 1) return null
            val nonce = Base64.decode(env.getString("n"), Base64.NO_WRAP)
            val ct = Base64.decode(env.getString("c"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key(token), "AES"), GCMParameterSpec(128, nonce))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
