package com.liu.momohelper

/**
 * 发送限速（防封号，写死，不可由服务器绕过）：
 *  - 两次发送至少间隔 10 秒；
 *  - 每天最多 5 个新打招呼对象（1.0.46 改：liu 2026-11-20 19:37 改定
 *    “每天不要发太多，精挑细选一下，每天五个人”，40 人上限作废；
 *    1.0.23 改：只计新打招呼，回消息不计——
 *    liu 2026-11-08 23:32 纠正：40 条是指 40 个人，不是 40 条消息；
 *    回消息没有限制，之前把回消息也算进 40 条是错的，导致恩米、珍惜
 *    回了消息却发不出去）。
 */
object RateLimiter {
    private const val MIN_INTERVAL_MS = 10_000L
    private const val DAILY_MAX = 5

    @Volatile
    private var lastSendAt = 0L

    fun canSend(prefs: Prefs, isNewGreeting: Boolean = true): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        if (now - lastSendAt < MIN_INTERVAL_MS) {
            return false to "too_fast"
        }
        // 只有新打招呼才计入每天 5 人上限；回消息不限制。
        if (isNewGreeting && prefs.sentTodayCount() >= DAILY_MAX) {
            return false to "daily_limit"
        }
        return true to ""
    }

    fun recordSend(prefs: Prefs, isNewGreeting: Boolean = true) {
        lastSendAt = System.currentTimeMillis()
        // 只有新打招呼才计入每天 5 人上限；回消息不计。
        if (isNewGreeting) {
            prefs.recordSent()
        }
    }

    /** 发送前随机延迟 1~3 秒，像真人打字。1.0.7：原来 5~20 秒，用户盯着看太慢了；
     *  10 秒发送间隔和每天 40 条上限不动，只缩短这段看得见的停顿。 */
    fun humanDelayMs(): Long = 1_000L + (Math.random() * 2_000L).toLong()
}
