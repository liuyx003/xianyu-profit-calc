package com.liu.momohelper

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

/**
 * 设置与状态页：填服务器信息、开权限、看状态、Dump 界面树。
 * 不含任何凭证默认值；Token 由 liu 手动填入。
 *
 * 1.0.43：打不死——1.0.42 上线后点图标闪退（MainActivity 启动即崩，
 * 后台服务正常、心跳还在）。静态排查排除了缺类、缺布局 id、Provider
 * 配置错、Shizuku API 本身抛 Exception 这几条；但 Shizuku 是
 * 1.0.42 新引的，MainActivity 是全手机第一个真正摸到 Shizuku 类
 * 的地方（服务的 status 在没存 PIN 时直接回 pin_not_set，根本不调
 * Shizuku），首触即崩的可能没法只靠静态排除。所以本版把所有可疑
 * 调用都包进 try/catch(Throwable)——Error（类加载/校验失败、
 * binder 驱动层抛出的 Error）也会被接住，出错只写进 tvLog，
 * 绝不让 Activity 崩。Shizuku 监听改成 onCreate 里惰性创建，
 * 不再放字段初始化器里（字段初始化器在 onCreate 之前跑，
 * 那里抛出来谁也接不住）。
 */
class MainActivity : Activity() {

    private var prefs: Prefs? = null
    private var tvStatus: TextView? = null
    private var tvLog: TextView? = null
    private val handler = Handler(Looper.getMainLooper())

    // 1.0.42：Shizuku 授权结果监听（Shizuku.requestPermission 的结果走这里，
    // 不走 Activity.onRequestPermissionsResult）。
    // 1.0.43：改成可空 var，onCreate 里 try/catch 惰性创建——Shizuku 类
    // 首次加载万一失败，onCreate 还能接住，不至于在字段初始化时就崩。
    private var shizukuPermListener: Shizuku.OnRequestPermissionResultListener? = null

    private val refreshRunnable = object : Runnable {
        override fun run() {
            try {
                refreshStatus()
            } catch (t: Throwable) {
                safeLog("refresh 失败：${t.javaClass.simpleName}: ${t.message}")
            }
            handler.postDelayed(this, 2000)
        }
    }

    /** 出错也不崩的日志：只写界面，写不进去就算了。 */
    private fun safeLog(line: String) {
        try {
            runOnUiThread {
                try {
                    val cur = MomoBridge.recentLogs().takeLast(15).joinToString("\n")
                    tvLog?.text = "日志：\n$cur\n$line"
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 出错也不崩的 Toast。 */
    private fun safeToast(msg: String, long: Boolean = false) {
        try {
            Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 布局都 inflate 不了也别崩：代码写一个最简 TextView 兜底，把错写上去。
        try {
            setContentView(R.layout.activity_main)
        } catch (t: Throwable) {
            val tv = TextView(this)
            tv.text = "陌陌助手设置页打不开：${t.javaClass.simpleName}: ${t.message}\n请把这行字告诉 Muse。"
            tv.textSize = 15f
            tv.setPadding(32, 32, 32, 32)
            try {
                setContentView(tv)
            } catch (_: Throwable) {
            }
            return
        }
        try {
            prefs = Prefs(this)
        } catch (t: Throwable) {
            tvStatus?.text = "状态：设置读取失败：${t.javaClass.simpleName}: ${t.message}"
            return
        }
        val p = prefs ?: return

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        val etBroker = findViewById<EditText>(R.id.etBroker)
        val etTopic = findViewById<EditText>(R.id.etTopic)
        val etToken = findViewById<EditText>(R.id.etToken)
        // 1.0.43：findViewById 可能返回 null（布局缺 id 时），先判空再用，
        // 缺一个就记一笔、跳过那块，不让空指针把整个页面带走。
        if (etBroker == null || etTopic == null || etToken == null) {
            safeLog("布局缺输入框 id（etBroker/etTopic/etToken），服务器设置填不了")
        } else {
            try {
                etBroker.setText(p.broker)
                etTopic.setText(p.topicPrefix)
                etToken.setText(p.token)
            } catch (t: Throwable) {
                safeLog("回填服务器设置失败：${t.message}")
            }
        }

        MomoBridge.logSink = { _ ->
            runOnUiThread {
                try {
                    val cur = MomoBridge.recentLogs().takeLast(15).joinToString("\n")
                    tvLog?.text = "日志：\n$cur"
                } catch (_: Throwable) {
                }
            }
        }

        findViewById<Button>(R.id.btnSave)?.setOnClickListener {
            try {
                p.broker = etBroker?.text.toString()
                p.topicPrefix = etTopic?.text.toString()
                p.token = etToken?.text.toString()
                if (!p.configured) {
                    safeToast("主题前缀和 Token 都要填（至少 16 位）", true)
                    return@setOnClickListener
                }
                BridgeService.start(this)
                safeToast("后台服务已启动")
            } catch (t: Throwable) {
                safeToast("保存失败：${t.javaClass.simpleName}: ${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnStop)?.setOnClickListener {
            try {
                stopService(Intent(this, BridgeService::class.java))
                safeToast("后台服务已停止")
            } catch (t: Throwable) {
                safeToast("停止失败：${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnA11y)?.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (t: Throwable) {
                safeToast("打不开无障碍设置：${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnNotif)?.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (t: Throwable) {
                safeToast("打不开通知设置：${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnBattery)?.setOnClickListener {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                } else {
                    safeToast("已经是“不受限制”了")
                }
            } catch (t: Throwable) {
                safeToast("打不开电池设置：${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnDump)?.setOnClickListener {
            try {
                val exec = MomoBridge.executeCommand
                if (exec == null) {
                    safeToast("无障碍服务没开，先开第 1 项", true)
                } else {
                    exec(0, "dump_tree", org.json.JSONObject()) { ok, detail ->
                        runOnUiThread {
                            safeToast(if (ok) "已上报：$detail" else "失败：$detail", true)
                        }
                    }
                }
            } catch (t: Throwable) {
                safeToast("Dump 失败：${t.message}", true)
            }
        }
        // 1.0.42：锁屏自动解锁——PIN 只存本机（AndroidKeyStore 加密），
        // 解锁时才输进系统锁屏，绝不发往服务器。失败累计 3 次停用，重存 PIN 再开。
        val etLockPin = findViewById<EditText>(R.id.etLockPin)
        findViewById<Button>(R.id.btnSavePin)?.setOnClickListener {
            try {
                val pin = etLockPin?.text.toString().trim()
                if (!pin.matches(Regex("^\\d{4,16}$"))) {
                    safeToast("PIN 是 4-16 位数字", true)
                    return@setOnClickListener
                }
                if (PinStore.savePin(p, pin)) {
                    p.resetUnlockFails()
                    etLockPin?.setText("")
                    safeToast("锁屏 PIN 已保存（加密只存本机）", true)
                } else {
                    safeToast("保存失败，换个 PIN 再试", true)
                }
            } catch (t: Throwable) {
                safeToast("保存 PIN 失败：${t.javaClass.simpleName}: ${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnClearPin)?.setOnClickListener {
            try {
                p.lockPinEnc = null
                p.resetUnlockFails()
                safeToast("已清除 PIN，自动解锁已关")
            } catch (t: Throwable) {
                safeToast("清除失败：${t.message}", true)
            }
        }
        findViewById<Button>(R.id.btnShizukuPerm)?.setOnClickListener {
            try {
                if (ShizukuUnlock.isClassBroken()) {
                    safeToast("Shizuku 组件加载失败：请先装新版助手（1.0.44 起已修）", true)
                } else if (ShizukuUnlock.isPermissionGranted()) {
                    safeToast("Shizuku 已授权")
                } else if (!ShizukuUnlock.isBinderAlive()) {
                    safeToast("Shizuku 没在跑：先在 Shizuku 里点“启动”", true)
                } else {
                    Shizuku.requestPermission(1001)
                }
            } catch (t: Throwable) {
                safeToast("Shizuku 调用失败：${t.javaClass.simpleName}: ${t.message}", true)
            }
        }
        // 1.0.43：Shizuku 监听在这里惰性创建并注册，包进 try/catch(Throwable)。
        // Shizuku 类是 1.0.42 新引的，万一它在真机上加载/校验失败（Error 类，
        // 旧代码的 catch(Exception) 接不住），这里接住、记进日志，页面照开。
        try {
            val listener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
                runOnUiThread {
                    safeToast(
                        if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED)
                            "Shizuku 已授权，自动解锁可以用了"
                        else "Shizuku 没授权，自动解锁用不了",
                        true
                    )
                }
            }
            shizukuPermListener = listener
            Shizuku.addRequestPermissionResultListener(listener)
        } catch (t: Throwable) {
            safeLog("Shizuku 监听注册失败：${t.javaClass.simpleName}: ${t.message}（不影响其他功能）")
        }
        findViewById<Button>(R.id.btnCopy)?.setOnClickListener {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("momo-helper-status", tvStatus?.text ?: ""))
                safeToast("已复制")
            } catch (t: Throwable) {
                safeToast("复制失败：${t.message}", true)
            }
        }
        handler.post(refreshRunnable)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshRunnable)
        try {
            shizukuPermListener?.let { Shizuku.removeRequestPermissionResultListener(it) }
        } catch (_: Throwable) {
        }
        try {
            if (MomoBridge.logSink != null) MomoBridge.logSink = null
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun a11yEnabled(): Boolean {
        return try {
            val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.id?.contains(packageName) == true }
        } catch (_: Throwable) {
            false
        }
    }

    private fun notifEnabled(): Boolean {
        return try {
            val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
            flat.contains(packageName)
        } catch (_: Throwable) {
            false
        }
    }

    /** 锁屏类型（1.0.12 按需唤醒用；1.0.42：安全锁也能自动解——前提是已存 PIN
     *  且 Shizuku 就绪，否则命令仍回 secure_lock_cannot_wake）。 */
    private fun lockTypeLabel(): String {
        return try {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            when {
                !km.isKeyguardLocked -> "无锁"
                km.isKeyguardSecure -> "安全锁（息屏发不了）"
                else -> "滑动锁"
            }
        } catch (_: Throwable) {
            "未知"
        }
    }

    private fun refreshStatus() {
        try {
            val p = prefs ?: return
            val batteryOk = try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Throwable) {
                false
            }
            // 1.0.42：自动解锁状态（Shizuku 的 ping 是本地 binder 调用，很快）。
            // 1.0.43：Shizuku 查询包进 try/catch(Throwable)——这是全手机第一
            // 次真正调 Shizuku 的地方（服务的 status 在没存 PIN 时直接回
            // pin_not_set，根本不调 Shizuku），主线程跨进程 binder 调用万一
            // 抛 Error，旧代码接不住；这里接住，只显示“查询失败”，页面不崩。
            val unlockLine = when {
                !p.lockPinSet -> "未设置 PIN"
                p.unlockDisabled -> "已停用（失败 ${p.unlockFailCount} 次，重存 PIN 再开）"
                else -> "已设置 PIN"
            }
            val shizukuLine = try {
                when {
                    ShizukuUnlock.isClassBroken() -> "类加载失败（装新版助手）"
                    !ShizukuUnlock.isBinderAlive() -> "没在跑"
                    !ShizukuUnlock.isPermissionGranted() -> "在跑，未授权"
                    else -> "就绪"
                }
            } catch (t: Throwable) {
                safeLog("Shizuku 状态查询失败：${t.javaClass.simpleName}: ${t.message}")
                "查询失败（${t.javaClass.simpleName}）"
            }
            tvStatus?.text = """
            状态：
            后台服务：${if (BridgeService.isRunning) "运行中" else "未运行"}
            MQTT：${if (BridgeService.mqttConnected) "已连接" else "未连接"}
            无障碍：${if (a11yEnabled()) "已开" else "未开"}
            通知读取：${if (notifEnabled()) "已开" else "未开"}
            电池优化：${if (batteryOk) "已忽略（不受限制）" else "未忽略"}
            按需唤醒：开（${lockTypeLabel()}）
            锁屏自动解锁：$unlockLine
            Shizuku：$shizukuLine
            服务器配置：${if (p.configured) "已填" else "未填"}
            今日已发：${p.sentTodayCount()} / 5 条
        """.trimIndent()
        } catch (t: Throwable) {
            safeLog("refresh 失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
