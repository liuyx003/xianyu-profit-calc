package com.liu.momohelper

import org.json.JSONObject

/**
 * 进程内单例桥：无障碍服务 / 通知监听 / 前台服务之间传事件和命令。
 * 同一进程内使用，无跨进程 IPC。
 */
object MomoBridge {
    /** 无障碍服务实例（由服务自己在 onServiceConnected 里登记）。 */
    @Volatile
    var a11y: MomoAccessibilityService? = null

    /** 命令执行入口：由无障碍服务登记；BridgeService 收到 MQTT 命令后调它。 */
    @Volatile
    var executeCommand: ((cmdId: Int, action: String, params: JSONObject, ack: (Boolean, String) -> Unit) -> Unit)? = null

    /** 事件出口：由 BridgeService 登记，发往 MQTT。 */
    @Volatile
    var eventSink: ((JSONObject) -> Boolean)? = null

    /** 日志出口：由 MainActivity 登记，显示在界面上。 */
    @Volatile
    var logSink: ((String) -> Unit)? = null

    private val logBuffer = ArrayDeque<String>(200)

    /** MQTT 断线时攒下的事件（最多 50 条），重连后由 BridgeService 补发。 */
    private val pendingEvents = ArrayDeque<JSONObject>(50)

    fun postEvent(event: JSONObject) {
        val ok = eventSink?.invoke(event) ?: false
        if (!ok) {
            synchronized(pendingEvents) {
                if (pendingEvents.size >= 50) pendingEvents.removeFirst()
                pendingEvents.addLast(event)
            }
            log("event pending (mqtt down): ${event.optString("type")}")
        }
    }

    /** 重连后补发攒下的事件。返回发出条数。 */
    fun flushPending(): Int {
        val sink = eventSink ?: return 0
        var sent = 0
        synchronized(pendingEvents) {
            val it = pendingEvents.iterator()
            while (it.hasNext()) {
                if (sink(it.next())) {
                    it.remove()
                    sent++
                } else break
            }
        }
        return sent
    }

    /** 1.0.35：步骤诊断事件，走 MQTT 到服务器（postEvent，断线时进 pendingEvents
     *  重连后补发）。log() 只到本地界面、服务器看不见，卡在哪一步必须走这条路。
     *  服务器 store_event 通用落盘，无需服务端改动。 */
    fun postDiag(step: String, peer: String, detail: String = "") {
        postEvent(JSONObject().apply {
            put("type", "diag")
            put("step", step)
            put("peer", peer)
            put("detail", detail)
        })
    }

    fun log(msg: String) {
        val line = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg"
        synchronized(logBuffer) {
            if (logBuffer.size >= 200) logBuffer.removeFirst()
            logBuffer.addLast(line)
        }
        logSink?.invoke(line)
    }

    fun recentLogs(): List<String> = synchronized(logBuffer) { logBuffer.toList() }
}
