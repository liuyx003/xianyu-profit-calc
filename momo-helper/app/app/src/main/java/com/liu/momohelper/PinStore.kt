package com.liu.momohelper

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 锁屏 PIN 的本机加密存储（1.0.42，Mika 同款模型）：
 *  - PIN 只由 liu 在本机助手 App 里输入，加密后存在本机 SharedPreferences；
 *  - 密钥在 AndroidKeyStore 里（AES/GCM），不出 TEE、只在本机解密；
 *  - PIN 绝不发往服务器、不进日志、不进 MQTT；
 *  - 解密只发生在解锁那一刻，存在内存里、用完即丢（不保存明文）。
 *
 * 注意：手机重启后、首次解锁前，KeyStore 是锁着的，解密会失败——
 * 此时自动解锁不可用，liu 需手动解锁一次，之后恢复。默认不设
 * setUnlockedDeviceRequired(true)，所以重启后手动解锁过一次、
 * 之后再锁屏时，密钥是可用的（这正是自动解锁要用的状态）。
 */
object PinStore {
    private const val ALIAS = "momo_helper_lock_pin"

    private fun getKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return kg.generateKey()
    }

    /** 加密并保存。返回 true 表示存好了。 */
    fun savePin(prefs: Prefs, pin: String): Boolean {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(pin.toByteArray(Charsets.UTF_8))
            val blob = ByteArray(iv.size + ct.size)
            iv.copyInto(blob)
            ct.copyInto(blob, iv.size)
            prefs.lockPinEnc = Base64.encodeToString(blob, Base64.NO_WRAP)
            true
        } catch (e: Exception) {
            MomoBridge.log("pin: save failed ${e.message}")
            false
        }
    }

    /** 解密返回 PIN；没存或解不开返回 null。调用方用完即丢。 */
    fun loadPin(prefs: Prefs): String? {
        val enc = prefs.lockPinEnc ?: return null
        return try {
            val blob = Base64.decode(enc, Base64.NO_WRAP)
            if (blob.size < 12 + 16) return null
            val iv = blob.copyOfRange(0, 12)
            val ct = blob.copyOfRange(12, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            MomoBridge.log("pin: load failed ${e.message}")
            null
        }
    }
}
