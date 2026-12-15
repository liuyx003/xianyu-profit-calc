package com.liu.momohelper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机 / 应用更新 / 15 分钟自检：把桥接服务拉起来，并重新排下一次自检。
 * 1.0.50：自检以前只在服务没跑时才拉起——服务活着、MQTT 死了（2026-11-25
 * 15:00 那次就是这样，47 分钟没人管），自检等于白跑。现在服务活着时也发
 * 一个 ACTION_RECONNECT，让服务自己看 MQTT 断没断、断了就地重连。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            BridgeService.ACTION_SELF_CHECK -> {
                // 1.0.53：自检闹钟触发也记一笔本地诊断——下次再断，
                // 先看闹钟有没有触发，再看服务有没有起来，才能分清
                // 是闹钟没响、服务起不来、还是服务起来又被冻住。
                DiagLog.append(context, "BootReceiver onReceive action=${intent?.action}")
                try {
                    if (!BridgeService.isRunning) {
                        BridgeService.start(context)
                    } else if (intent?.action == BridgeService.ACTION_SELF_CHECK) {
                        try {
                            val reconnect = Intent(context, BridgeService::class.java)
                                .setAction(BridgeService.ACTION_RECONNECT)
                            context.startService(reconnect)
                        } catch (e: Exception) {
                            MomoBridge.log("自检发重连请求失败：${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    // 1.0.53：Android 12+ 后台调 startForegroundService
                    // 可能被系统拒绝（ForegroundServiceStartNotAllowedException）。
                    // 以前这里一抛异常，下面的 scheduleSelfCheck 就走不到，
                    // 自检闹钟链断了、之后再也没人拉服务。只记一笔，别断链。
                    MomoBridge.log("拉起桥接服务失败：${e.message}")
                    DiagLog.append(context, "BootReceiver 拉起服务失败：${e.message}")
                } finally {
                    // 1.0.53：不管上面成没成，下一次自检必须排上，
                    // 闹钟链不能断。
                    try {
                        BridgeService.scheduleSelfCheck(context)
                    } catch (e: Exception) {
                        MomoBridge.log("排下一次自检失败：${e.message}")
                        DiagLog.append(context, "BootReceiver 排下一次自检失败：${e.message}")
                    }
                }
            }
        }
    }
}
