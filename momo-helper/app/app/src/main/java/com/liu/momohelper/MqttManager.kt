package com.liu.momohelper

import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MQTT 客户端（手机 ↔ 中继服务器）。
 * Broker: wss://<broker>/mqtt，QoS 1，cleanSession=false（离线消息由 Broker 暂存）。
 * 全部负载 AES-GCM 加密，密钥来自 Token。
 */
class MqttManager(
    private val brokerHostPort: String,
    private val topicPrefix: String,
    private val token: String,
    private val onCommand: (cmdId: Int, action: String, params: JSONObject) -> Unit,
    private val onStateChange: (connected: Boolean) -> Unit
) {
    private val topicUp = "momo-helper/$topicPrefix/up"
    private val topicDown = "momo-helper/$topicPrefix/down"
    private var client: MqttAsyncClient? = null

    @Volatile
    var connected = false
        private set

    // 1.0.51：上次收到 QoS1 发布回执（PUBACK）的时间。心跳只管发、不看回执时，
    // 半开连接（TCP 看着通、Broker 其实收不到）会被当成“连着”——2026-11-25
    // 22:30 那次断线后 2 小时没恢复，排队的心跳攒满 50 条才冲回来，就是这
    // 个死角。看门狗改看这个时间戳，不再只信 connected 标志。
    @Volatile
    var lastAckAtMillis: Long = 0L
        private set

    // 1.0.51：同一客户端上只允许一次重连尝试在跑。1.0.50 的看门狗每 2 分钟
    // 造一个新客户端（同一个 clientId），旧客户端的 automaticReconnect 还
    // 在后台重试——几个同 clientId 的客户端互相踢，Broker 上谁也站不住。
    // 1.0.52：一次重连尝试要是既没成功也没失败（网络黑洞里 Paho 的异步
    // connect 可能永远不回调），这个标志会永远卡住、之后所有重连都被挡
    // 在门外。所以再记一个尝试开始时间，超过 45 秒没结果就当它死了、
    // 下次看门狗直接放行重试。
    private val reconnecting = AtomicBoolean(false)

    @Volatile
    private var reconnectAttemptAtMillis: Long = 0L

    private fun connectOptions() = MqttConnectOptions().apply {
        isCleanSession = false
        // 1.0.52：关掉 Paho 自带的 automaticReconnect——重连只由看门狗
        // 一家说了算。1.0.51 的教训：自动重连和手动重连是两个互相不知
        // 道的行动者，手动 connect() 撞上自动重连正在跑的那一次，结果
        // 不可预测；看门狗每分钟都在、15 分钟自检闹钟还在，兜底都在，
        // 不需要 Paho 再在后台自己重试。
        isAutomaticReconnect = false
        // 1.0.52：keepAlive 60 秒改 30 秒。半开连接靠 PINGREQ/PINGRESP
        // 才能发现，60 秒的间隔让 connectionLost 迟迟不触发；30 秒
        // 发现得更快，耗电几乎没差别（本来就是前台服务）。
        keepAliveInterval = 30
        connectionTimeout = 30
    }

    private val connectListener = object : IMqttActionListener {
        override fun onSuccess(asyncActionToken: IMqttToken?) {
            reconnecting.set(false)
        }

        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
            reconnecting.set(false)
            MomoBridge.log("MQTT connect failed: ${exception?.message}")
        }
    }

    fun connect() {
        try {
            val serverUri = "wss://$brokerHostPort/mqtt"
            val c = MqttAsyncClient(serverUri, "momo-phone-$topicPrefix", MemoryPersistence())
            val opts = connectOptions()
            c.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                    reconnecting.set(false)
                    try {
                        c.subscribe(topicDown, 1)
                    } catch (e: Exception) {
                        MomoBridge.log("MQTT subscribe failed: ${e.message}")
                    }
                    connected = true
                    onStateChange(true)
                    MomoBridge.log("MQTT connected ($serverURI)")
                }

                override fun connectionLost(cause: Throwable?) {
                    reconnecting.set(false)
                    connected = false
                    onStateChange(false)
                    MomoBridge.log("MQTT lost: ${cause?.message}")
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    val payload = message?.toString() ?: return
                    val plain = Crypto.decrypt(token, payload) ?: run {
                        MomoBridge.log("MQTT: decrypt failed, drop")
                        return
                    }
                    try {
                        val obj = JSONObject(plain)
                        if (obj.optString("kind") != "command") return
                        val params = obj.optJSONObject("params") ?: JSONObject()
                        onCommand(obj.getInt("id"), obj.getString("action"), params)
                    } catch (e: Exception) {
                        MomoBridge.log("MQTT: bad command: ${e.message}")
                    }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            client = c
            c.connect(opts, null, connectListener)
        } catch (e: Exception) {
            reconnecting.set(false)
            MomoBridge.log("MQTT connect error: ${e.message}")
        }
    }

    /**
     * 1.0.51：在同一个客户端上重连，不造新客户端。Paho 的 connect() 可以
     * 对已有客户端重复调（回调还在、clientId 不变），Broker 不会看到几个
     * 同名会话互相踢。连着就什么都不做；正在连就等那一次的结果。
     * 1.0.52：上面那版有个致命盲区——半开连接下 `isConnected` 照样报
     * true（TCP 看着通、Broker 其实收不到），看门狗明明已经靠“2 分钟
     * 没收到 QoS1 回执”发现断了，`reconnect()` 却因为 `isConnected`
     * 直接 return、一次也没真连过。服务器记录为证：2026-11-26 白天
     * 到晚上这条 diag 触发了 19 次（11:01–15:30 UTC 等），没有一次
     * 把连接救回来，最后全靠 liu 打开 App 才恢复。所以这版改成强制
     * 重连：先 disconnect() 把那条半死的 TCP 彻底掐掉（回调里再
     * connect，避免“正在断开”时调 connect() 被 Paho 拒绝），再在同
     * 一个客户端上 connect()。正在跑的重连照样只允许一个，但超过
     * 45 秒没结果就当它卡死了、放行下一次。
     */
    fun reconnect() {
        val c = client
        if (c == null) {
            connect()
            return
        }
        if (reconnecting.get() &&
            System.currentTimeMillis() - reconnectAttemptAtMillis > 45_000
        ) {
            reconnecting.set(false)
            MomoBridge.log("MQTT 重连尝试超过 45 秒没结果，当它卡死了、放行重试")
        }
        if (!reconnecting.compareAndSet(false, true)) return
        reconnectAttemptAtMillis = System.currentTimeMillis()
        try {
            val looksConnected = try {
                c.isConnected
            } catch (e: Exception) {
                false
            }
            if (looksConnected) {
                // 半开连接：isConnected 不可信，先断开再连。
                c.disconnect(null, object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        doConnect(c)
                    }

                    override fun onFailure(
                        asyncActionToken: IMqttToken?,
                        exception: Throwable?
                    ) {
                        // 断都断不干净也别卡在这里，直接连。
                        MomoBridge.log("MQTT 强制断开失败，仍尝试重连：${exception?.message}")
                        doConnect(c)
                    }
                })
            } else {
                doConnect(c)
            }
        } catch (e: Exception) {
            reconnecting.set(false)
            MomoBridge.log("MQTT reconnect error: ${e.message}")
        }
    }

    /** 同一个客户端上的 connect()。成功/失败都由 connectListener 清掉
     *  reconnecting 标志；万一回调永远不来，reconnect() 里 45 秒的
     *  看门狗会放行下一次。 */
    private fun doConnect(c: MqttAsyncClient) {
        try {
            c.connect(connectOptions(), null, connectListener)
        } catch (e: Exception) {
            reconnecting.set(false)
            MomoBridge.log("MQTT reconnect error: ${e.message}")
        }
    }

    /** 上行事件：加密后发布。返回是否已发出。QoS1 回执到时记一笔，供看门狗用。 */
    fun publishEvent(event: JSONObject): Boolean {
        val c = client ?: return false
        if (!connected) return false
        return try {
            val payload = Crypto.encrypt(token, event.toString())
            c.publish(
                topicUp,
                MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply { qos = 1 },
                null,
                object : IMqttActionListener {
                    override fun onSuccess(asyncActionToken: IMqttToken?) {
                        lastAckAtMillis = System.currentTimeMillis()
                    }

                    override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                        MomoBridge.log("MQTT publish ack failed: ${exception?.message}")
                    }
                }
            )
            true
        } catch (e: Exception) {
            MomoBridge.log("MQTT publish failed: ${e.message}")
            false
        }
    }

    fun disconnect() {
        try {
            client?.disconnect()
        } catch (e: Exception) {
        }
        client = null
        connected = false
        // 1.0.51：以前这里不通知，BridgeService 的 mqttConnected 会一直停在
        // 旧值——看门狗以为还连着。断开就同步报一次。
        onStateChange(false)
    }
}
