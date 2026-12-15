package com.liu.momohelper

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * 透明解开锁屏 Activity（1.0.13）。
 *
 * 背景：KeyguardManager.requestDismissKeyguard(Activity, callback) 是官方
 * 解开锁屏的 API——锁不安全（滑动/无）时不用人操作直接解开，比上滑手势稳；
 * 但它的第一个参数必须是 Activity，无障碍服务是 Service，调不了。1.0.12
 * 只用上滑手势，真机实测两次都没解开三星锁屏（2026-11-07，dump_tree
 * 回 keyguard_dismiss_failed），所以 1.0.13 加了这个最小 Activity 专门调它，
 * 上滑手势只留作兜底。
 *
 * 行为：
 *  - 透明主题、无界面；onCreate 里 setShowWhenLocked + setTurnScreenOn，
 *    让它盖在锁屏之上、点亮屏幕（API 27+ 用新 API，26 用旧 window flag）。
 *  - onResume 里调 requestDismissKeyguard（这时 Activity 已可见，回调才可靠）；
 *    回调结果写进 companion 的 @Volatile lastResult（"succeeded" / "cancelled" /
 *    "error" / "already_unlocked"），供 Service 诊断；调完就 finish。
 *  - 2 秒兜底 finish：回调一直不来也不悬着。Service 以 isKeyguardLocked
 *    为 ground truth 轮询确认是否解开，不依赖回调。
 *  - 安全锁（PIN/图案/密码/指纹）时 requestDismissKeyguard 只会弹出解锁界面
 *    等人输密码，不会静默解开——调用方（ensureAwakeAndUnlocked）已先判过
 *    isKeyguardSecure，安全锁根本不会走到这里。
 */
class DismissKeyguardActivity : Activity() {

    companion object {
        /** 最近一次 requestDismissKeyguard 的回调结果，供 Service 诊断。 */
        @Volatile
        var lastResult: String? = null
    }

    private var dismissRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 盖在锁屏之上、点亮屏幕
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        lastResult = null
        MomoBridge.log("dismiss-activity: created, showWhenLocked set")
        // 兜底：2 秒后自己 finish，避免回调不来一直悬着
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing && !isDestroyed) {
                MomoBridge.log("dismiss-activity: finishing on timeout (callback=$lastResult)")
                finish()
            }
        }, 2000)
    }

    override fun onResume() {
        super.onResume()
        if (dismissRequested) return
        dismissRequested = true
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) {
            lastResult = "already_unlocked"
            MomoBridge.log("dismiss-activity: keyguard already unlocked")
            finish()
            return
        }
        MomoBridge.log("dismiss-activity: requestDismissKeyguard")
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                lastResult = "succeeded"
                MomoBridge.log("dismiss-activity: onDismissSucceeded")
                finish()
            }

            override fun onDismissCancelled() {
                lastResult = "cancelled"
                MomoBridge.log("dismiss-activity: onDismissCancelled")
                finish()
            }

            override fun onDismissError() {
                lastResult = "error"
                MomoBridge.log("dismiss-activity: onDismissError")
                finish()
            }
        })
    }
}
