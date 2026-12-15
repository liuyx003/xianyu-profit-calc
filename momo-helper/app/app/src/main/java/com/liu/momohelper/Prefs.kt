package com.liu.momohelper

import android.content.Context
import android.content.SharedPreferences

/** App 设置：服务器连接信息（装机时由 liu 手动填入，不内置任何凭证）。 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("momo_helper", Context.MODE_PRIVATE)

    var broker: String
        get() = sp.getString("broker", "broker.emqx.io:8084") ?: "broker.emqx.io:8084"
        set(v) = sp.edit().putString("broker", v.trim()).apply()

    var topicPrefix: String
        get() = sp.getString("topic_prefix", "") ?: ""
        set(v) = sp.edit().putString("topic_prefix", v.trim()).apply()

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v.trim()).apply()

    val configured: Boolean
        get() = topicPrefix.length >= 16 && token.length >= 16

    // ---- 锁屏自动解锁（1.0.42）----
    /** 加密后的锁屏 PIN（Base64 的 iv+密文），只存本机；明文只在解锁那一刻解密。 */
    var lockPinEnc: String?
        get() = sp.getString("lock_pin_enc", null)
        set(v) {
            if (v == null) sp.edit().remove("lock_pin_enc").apply()
            else sp.edit().putString("lock_pin_enc", v).apply()
        }

    val lockPinSet: Boolean
        get() = !lockPinEnc.isNullOrEmpty()

    /** 累计解锁失败次数（跨命令累计）。 */
    var unlockFailCount: Int
        get() = sp.getInt("unlock_fail_count", 0)
        set(v) = sp.edit().putInt("unlock_fail_count", v).apply()

    /** 失败 3 次后停用自动解锁，等 liu 重新保存 PIN 再开（Mika 同款：失败一次就停
     *  的思路，这里放宽到 3 次——三星 5 次输错才 30 秒锁定，3 次留有余量）。 */
    var unlockDisabled: Boolean
        get() = sp.getBoolean("unlock_disabled", false)
        set(v) = sp.edit().putBoolean("unlock_disabled", v).apply()

    fun recordUnlockFail() {
        val n = unlockFailCount + 1
        unlockFailCount = n
        if (n >= 3) unlockDisabled = true
    }

    fun resetUnlockFails() {
        unlockFailCount = 0
        unlockDisabled = false
    }

    // 发送计数（按天）
    fun sentTodayCount(): Int {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        return if (sp.getString("sent_date", "") == today) sp.getInt("sent_count", 0) else 0
    }

    fun recordSent() {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        val n = if (sp.getString("sent_date", "") == today) sp.getInt("sent_count", 0) else 0
        sp.edit().putString("sent_date", today).putInt("sent_count", n + 1).apply()
    }

    // ---- 自动学界面（1.0.3）：已抓过的界面结构签名 + 每日次数 ----
    private fun todayStr(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    /** 今天还能自动抓吗（每天最多 10 次）。 */
    fun autoDumpAllowed(): Boolean {
        val today = todayStr()
        val n = if (sp.getString("autodump_date", "") == today) sp.getInt("autodump_count", 0) else 0
        return n < 10
    }

    fun recordAutoDump() {
        val today = todayStr()
        val n = if (sp.getString("autodump_date", "") == today) sp.getInt("autodump_count", 0) else 0
        sp.edit().putString("autodump_date", today).putInt("autodump_count", n + 1).apply()
    }

    /** 返回 true 表示该结构签名是第一次见（已记下）；false 表示已抓过。集合最多留 200 条。 */
    fun markAutoDumpSeen(sig: String): Boolean {
        val seen = sp.getStringSet("autodump_seen", emptySet()) ?: emptySet()
        if (seen.contains(sig)) return false
        val updated = (seen + sig).toList().takeLast(200).toSet()
        sp.edit().putStringSet("autodump_seen", updated).apply()
        return true
    }
}
