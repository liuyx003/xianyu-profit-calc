package com.liu.momohelper

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

/**
 * 通知监听：陌陌来新消息时最先知道（即使陌陌在后台、无障碍拿不到界面时也能抓到）。
 * 只处理 com.immomo.momo 的通知；长消息通知会被截断，截断时再由无障碍进聊天读全文。
 */
class MomoNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        MomoBridge.log("通知监听已连接")
    }

    override fun onListenerDisconnected() {
        MomoBridge.log("通知监听已断开")
        // 系统偶尔会断开它；让它自己重连（框架会处理），同时记一笔
        requestRebind(android.content.ComponentName(this, MomoNotificationListener::class.java))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName != MomoAccessibilityService.MOMO_PKG) return
        // 用户自己在陌陌里操作时也会有通知？只处理新消息通知：ongoing 的跳过
        if (sbn.isOngoing) return
        val extras = sbn.notification.extras
        val title = extras.getString(Notification.EXTRA_TITLE) ?: return
        var text: String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        // MessagingStyle 会把多条消息打进 EXTRA_MESSAGES，取最后一条
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null && messages.isNotEmpty()) {
            val last = messages.last() as? Notification.MessagingStyle.Message
            text = last?.text?.toString() ?: text
        }
        if (text.isNullOrBlank()) return
        MomoBridge.postEvent(JSONObject().apply {
            put("type", "notification")
            put("peer", title)
            put("direction", "in")
            put("text", text)
            put("at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
                .format(java.util.Date()))
        })
        // 1.0.37：亮屏保活——新消息到了，屏幕若亮着且没锁就续 5 分钟亮屏，
        // 让接下来的回话不用重新点亮；屏关着/锁着时 poke 自己返回，不唤醒。
        MomoBridge.a11y?.pokeKeepAlive()
    }
}
