package com.liu.momohelper

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * 前台桥接服务：维持 MQTT 连接；收命令 → 交给无障碍服务执行 → 回执发回服务器；
 * 收事件（无障碍/通知）→ 发往服务器；每 60 秒发一次心跳。
 * 保活：前台服务 + START_STICKY + 15 分钟自检闹钟 + 开机自启（见 BootReceiver）。
 * 注意：三星仍可能休眠长期无前台活动的 App，状态页会显示上次心跳，掉线能被发现。
 * 1.0.50：断线自重连。之前断线只靠 Paho 自带的 automaticReconnect 和
 * 15 分钟自检闹钟，但自检只在服务没跑时才拉起——服务活着、MQTT 死了
 * （如 2026-11-25 15:00 那次：14:59 断、15:00 回一条心跳后就没动静，
 * 47 分钟后 liu 打开 App 才连回来），谁也不管。现在心跳里加看门狗：
 * 连续 2 次心跳发现 MQTT 断着，就地拆掉旧客户端重连；自检闹钟在服务
 * 活着时也发 ACTION_RECONNECT，同一条路再兜一遍。
 * 1.0.51：1.0.50 没修住——11-25 22:30（北京时间）断线后 2 小时 07 分
 * 才自己回来，排队的心跳攒满 50 条；11-26 07:21 断后到现在也没回来。
 * 服务器上能看到排队的心跳都报 mqtt=disconnected，说明服务活着、手
 * 册每分钟都在跑，看门狗按理该触发。1.0.50 的三个洞：①每 2 分钟造一
 * 个新客户端（同一个 clientId），旧客户端的 automaticReconnect 还在后
 * 台重试，几个同名会话在 Broker 上互相踢；②只信 connected 标志，半开
 * 连接下标志一直是 true、心跳发出去却收不到回执；③重连那步一旦抛异常，
 * 心跳循环就死了（postDelayed 在异常后面）。这版三处一起补：同一客户
 * 端上重连、看 QoS1 回执、循环包 try/finally；看门狗每次动作都发一条
 * diag 事件回服务器，下次再断不用猜、直接看记录。
 * 1.0.52：1.0.51 还是没修住——11-26 全天又断了 6 次（14:30、17:20、
 * 17:43、19:44、21:07、21:38），看门狗 21:07、21:38、22:08 三次重连
 * 均未恢复，diag“超过 2 分钟没收到 MQTT 回执”当天触发 19 次。根因在
 * MqttManager.reconnect()：半开连接下 isConnected 照样报 true，重连
 * 直接 return、一次也没真连过。这版：强制先断开再重连、关掉 Paho 自带
 * 的 automaticReconnect（重连只由看门狗一家说了算）、重连尝试 45 秒
 * 没结果就放行重试、keepAlive 60 秒改 30 秒；连续 3 次看门狗重连都
 * 没等来回执，就整机重建客户端（connectMqtt），防客户端对象本身卡死。
 * 另有一点要分清：11-26 晚上的几次“断线”其实是中继服务器自己掉线
 * （relay 的 MQTT 每 20–30 分钟断一次、重启要 10–30 分钟），手机那
 * 边心跳照发、只是中继收不到，重连后一次冲回来——那种情况手机不用修，
 * 是服务器那边要另想办法。
 * 1.0.53：1.0.52 的全部改动 + F4。① BootReceiver 拉起服务失败不再
 * 断掉自检闹钟链（start 包 try/catch，scheduleSelfCheck 放 finally）；
 * ② 本地诊断日志 service_diag.log：记 onCreate / onDestroy /
 * onTaskRemoved 和自检闹钟触发，下次出问题先看文件分清进程是被杀
 * 还是被冻住了。解锁、每天 5 条打招呼上限、前台服务都不动。
 * 1.0.55：service_diag.log 终于能从服务器读到了。① status 回执事件
 * 里加 diag 字段（最近 100 行、截 8KB），status 本来就在中继白名单
 * 里，装上就能读，不用改中继；② 再加独立动作 read_diag（和 logs 一样
 * 不走唤醒/解锁），等中继白名单加了它就能直接发。解锁、5 条上限、
 * 回消息不占名额、亮屏保活、MQTT 都不动。
 */
class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "momo_helper_fg"
        const val NOTIF_ID = 1
        const val ACTION_SELF_CHECK = "com.liu.momohelper.SELF_CHECK"
        // 1.0.50：自检闹钟在服务活着时也发这个动作，让服务自己检查 MQTT。
        const val ACTION_RECONNECT = "com.liu.momohelper.RECONNECT"
        // 1.0.15：单条命令超时（秒）。openNearbyChat 内限 60 秒，90 秒只是兜底。
        const val CMD_TIMEOUT_SEC = 90L

        @Volatile
        var isRunning = false

        @Volatile
        var mqttConnected = false

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun scheduleSelfCheck(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, BootReceiver::class.java).setAction(ACTION_SELF_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 15 * 60 * 1000, pi
            )
        }
    }

    private lateinit var prefs: Prefs
    private var mqtt: MqttManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())

    // 1.0.15：命令超时看门狗。命令在无障碍工作线程（momo-a11y-worker）上
    // 串行跑，慢命令会拖住后面所有命令；90 秒没回就先回 cmd_timeout，
    // 别让服务器一直等。（openNearbyChat 自身有 60 秒内限，90 秒只是兜底。
    // 注意：看门狗的回执也要走 MQTT，MQTT 断了它也发不出去——那次
    // 02:27:42–02:30:51 的 3 分钟“假死”就是 MQTT 断了，心跳照发只是
    // 发不出去，重连后一次冲回来 3 条；App 本身并没有卡死。）
    private val timeoutScheduler = Executors.newScheduledThreadPool(1)

    // 1.0.50：断线看门狗。连续几次心跳都发现 MQTT 断着，就重连。
    // 2 次 = 约 2 分钟：既不会把一次短暂抖动当断线，也不会像 11-25
    // 15:00 那次一样干等 47 分钟。Paho 自带的 automaticReconnect 只在
    // “连上过、之后丢了”时才起作用，首次连接失败它不管，这层兜底补上。
    // 1.0.51：再加一条不看标志的判断——上次收到 QoS1 回执超过 2 分钟，
    // 不管标志说连着还是断着，都重连（半开连接的死角）。两条判断都走
    // 同一个客户端上的重连，不再造新客户端。
    private var disconnectStreak = 0

    // 1.0.52：看门狗连续触发却等不来回执的次数。回执一到就清零；连续
    // 3 次都救不回来，说明不是某一次重连没打中、是这个客户端对象本身
    // 卡死了，整机重建一个（connectMqtt），别再对着同一个客户端死磕。
    private var watchdogStreak = 0
    private var lastSeenAckMillis = 0L

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            try {
                val m = mqtt
                // 回执刚到过：说明链路活着，前面攒的看门狗次数作废。
                val lastAckNow = m?.lastAckAtMillis ?: 0L
                if (lastAckNow > lastSeenAckMillis) {
                    lastSeenAckMillis = lastAckNow
                    watchdogStreak = 0
                }
                var reason: String? = null
                if (m != null && !mqttConnected) {
                    disconnectStreak++
                    if (disconnectStreak >= 2) {
                        reason = "MQTT 已断 $disconnectStreak 次心跳"
                    }
                } else {
                    disconnectStreak = 0
                }
                // 1.0.51：回执看门狗。心跳每分钟发一次，QoS1 回执正常几秒
                // 就到；超过 2 分钟没回执，说明发出去的东西 Broker 没收到，
                // 标志位说“连着”也不可信。没收到过回执时（刚装好、一次没连
                // 上）跳过这条，只看上面那条标志判断。
                val lastAck = m?.lastAckAtMillis ?: 0L
                if (reason == null && m != null && lastAck > 0 &&
                    System.currentTimeMillis() - lastAck > 120_000
                ) {
                    reason = "超过 2 分钟没收到 MQTT 回执"
                }
                if (reason != null) {
                    disconnectStreak = 0
                    watchdogStreak++
                    MomoBridge.log("看门狗：$reason，就地重连（连续第 $watchdogStreak 次）")
                    postDiag("watchdog reconnect: $reason")
                    if (watchdogStreak >= 3) {
                        // 连续 3 次强制重连都没等来回执：客户端对象本身
                        // 可能卡死了，整机重建，顺便把次数清零。
                        watchdogStreak = 0
                        postDiag("watchdog: 连续 3 次重连无回执，整机重建客户端")
                        connectMqtt()
                    } else {
                        reconnectMqtt()
                    }
                }
                sendHeartbeat()
            } finally {
                // 1.0.51：以前 postDelayed 在 run() 末尾，重连那步一抛异常
                // 循环就死了、再也没心跳。放 finally 里，任何情况下都续上。
                handler.postDelayed(this, 60_000)
            }
        }
    }

    /** 1.0.51：同一个客户端上重连（MqttManager.reconnect），不再造新客户
     *  端。1.0.50 每 2 分钟 new 一个 MqttManager 是 11-25 那晚 2 小时没回
     *  来的头号嫌疑：几个同 clientId 的客户端在 Broker 上互相踢。只在客
     *  户端还没建出来时才走 connectMqtt() 全新建。 */
    private fun reconnectMqtt() {
        MomoBridge.log("重连 MQTT（看门狗/自检触发）")
        val m = mqtt
        if (m != null) m.reconnect() else connectMqtt()
    }

    /** 1.0.51：看门狗动作记一条诊断事件回服务器。断线时它进 pending 队
     *  列、重连后补发，下次再断直接看服务器记录，不用猜手机上发生了什么。 */
    private fun postDiag(detail: String) {
        MomoBridge.postEvent(JSONObject().apply {
            put("type", "diag")
            put("text", detail)
        })
    }

    override fun onCreate() {
        super.onCreate()
        // 1.0.53：本地诊断日志（F4）。服务起来先记一笔——下次再断，
        // 先看文件里有没有这条，就知道进程是被杀/被冻住（没有）、
        // 还是正常销毁后没拉起来。
        DiagLog.append(this, "BridgeService onCreate")
        prefs = Prefs(this)
        createChannel()
        startForeground(NOTIF_ID, buildNotification("陌陌助手运行中"))
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "momo-helper:bridge").apply {
            acquire()
        }
        isRunning = true
        MomoBridge.eventSink = { event -> mqtt?.publishEvent(event) ?: false }
        connectMqtt()
        handler.post(heartbeatRunnable)
        scheduleSelfCheck(this)
        MomoBridge.log("桥接服务已启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 1.0.50：自检闹钟在服务活着时发来的重连请求。连着就什么都不做，
        // 断着才重连——开着 App 点一下能恢复的，这下不用他点了。
        // 1.0.52：原来只看 mqttConnected，半开连接下标志照样是 true、
        // 闹钟来了也白来；回执超过 2 分钟没到也算断着，一起触发。
        if (intent?.action == ACTION_RECONNECT) {
            val lastAck = mqtt?.lastAckAtMillis ?: 0L
            val ackStale = lastAck > 0 &&
                System.currentTimeMillis() - lastAck > 120_000
            if (!mqttConnected || ackStale) {
                MomoBridge.log("自检触发重连：MQTT 断着或回执已停 2 分钟")
                reconnectMqtt()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // 1.0.53：本地诊断日志（F4）。onDestroy 跑了 = 服务正常走完销毁；
        // 心跳停了、但文件里没有这条 = 进程被系统直接杀掉/冻住，连回调
        // 都没机会跑——这正是要分清的两种情况。
        DiagLog.append(this, "BridgeService onDestroy")
        handler.removeCallbacks(heartbeatRunnable)
        timeoutScheduler.shutdown()
        mqtt?.disconnect()
        mqtt = null
        MomoBridge.eventSink = null
        wakeLock?.let { if (it.isHeld) it.release() }
        isRunning = false
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 1.0.53：本地诊断日志（F4）。用户从最近任务划掉 App 时系统调
        // 这个——记一笔，才能分清“用户划掉的”和“系统杀掉的”。
        DiagLog.append(this, "BridgeService onTaskRemoved")
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "陌陌助手后台服务",
                NotificationManager.IMPORTANCE_MIN
            ).apply { description = "保持与服务器的连接，收到陌陌消息时上报" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("陌陌助手")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
    }

    private fun connectMqtt() {
        if (!prefs.configured) {
            MomoBridge.log("MQTT 未连接：请先在设置页填 Broker/主题前缀/Token")
            return
        }
        mqtt?.disconnect()
        mqtt = MqttManager(
            brokerHostPort = prefs.broker,
            topicPrefix = prefs.topicPrefix,
            token = prefs.token,
            onCommand = { id, action, params ->
                val exec = MomoBridge.executeCommand
                if (exec == null) {
                    // 无障碍没开：回执失败，Muse 能看到原因
                    sendAck(id, false, "a11y_not_enabled")
                } else {
                    // 1.0.15：90 秒看门狗。命令在无障碍工作线程上串行跑，
                    // 慢命令会拖住后面所有命令；超时先回 cmd_timeout，
                    // 别让服务器一直等。ack 只发一次（正常回执和超时看门狗谁先到算谁的）。
                    val acked = AtomicBoolean(false)
                    fun doAck(ok: Boolean, detail: String) {
                        if (acked.compareAndSet(false, true)) sendAck(id, ok, detail)
                    }
                    val timeoutFuture = timeoutScheduler.schedule(
                        { doAck(false, "cmd_timeout") },
                        CMD_TIMEOUT_SEC, TimeUnit.SECONDS
                    )
                    exec(id, action, params) { ok, detail ->
                        timeoutFuture.cancel(false)
                        doAck(ok, detail)
                    }
                }
            },
            onStateChange = { connected ->
                mqttConnected = connected
                if (connected) {
                    val n = MomoBridge.flushPending()
                    if (n > 0) MomoBridge.log("MQTT 重连，补发 $n 条事件")
                }
            }
        ).also { it.connect() }
    }

    private fun sendAck(id: Int, ok: Boolean, detail: String) {
        val ack = JSONObject().apply {
            put("kind", "ack")
            put("id", id)
            put("ok", ok)
            put("detail", detail)
        }
        // 1.0.35：直接发失败时走 MomoBridge.postEvent 进 pendingEvents，
        // 重连后补发，别让回执在 MQTT 断的瞬间丢掉。doAck 的 AtomicBoolean
        // 保证正常回执和看门狗回执只发一次，postEvent 不会造成重复 ack。
        val sent = mqtt?.publishEvent(ack) ?: false
        if (!sent) {
            MomoBridge.log("ack 直发失败，转 pendingEvents 补发 id=$id")
            MomoBridge.postEvent(ack)
        } else {
            MomoBridge.log("ack 已发出 id=$id ok=$ok")
        }
    }

    private fun sendHeartbeat() {
        val ev = JSONObject().apply {
            put("type", "heartbeat")
            put("app_version", "1.0.55")
            put("service_on", MomoBridge.a11y != null)
            put("mqtt", if (mqttConnected) "connected" else "disconnected")
            // 1.0.42：心跳里带上 PIN 是否已设置（只读本地偏好，不含 PIN 本身），
            // 服务器上不用发命令就能看自动解锁有没有配好。
            put("unlock_pin_set", Prefs(this@BridgeService).lockPinSet)
            // 1.0.50：再带上“失败 3 次后停用”这个真实状态。以前只报 PIN 已存，
            // 2026-11-25 白天心跳一直说 unlock_pin_set=true，实际自动解锁
            // 早被停用了——光看心跳分不清“没存 PIN”和“存了但被停用”，
            // 下次不用再发一条命令试探才知道锁打不开。
            put("unlock_disabled", Prefs(this@BridgeService).unlockDisabled)
        }
        MomoBridge.postEvent(ev)
    }
}
