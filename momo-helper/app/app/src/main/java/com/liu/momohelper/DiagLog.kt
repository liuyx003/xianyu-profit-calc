package com.liu.momohelper

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 1.0.53：本地诊断日志（F4）。服务进程被系统杀掉或冻住时 MQTT 发不出
 * 去，服务器上什么都看不到，只能靠本地文件事后取证。
 * 记 BridgeService 的 onCreate / onDestroy / onTaskRemoved 和自检闹钟
 * 触发，带时间戳，写进应用私有文件 service_diag.log。
 * 注意：不要走 MQTT（死的时候发不出去），也不要走 MomoBridge.log
 * （那只是内存里的 200 条，进程一死就没了）。
 * 怎么读（1.0.55 已接通）：① 发 status 命令，回执事件里带 diag 字段
 * （最近 100 行、截 8KB），status 本来就在中继白名单里，装上就能读，
 * 不用改中继；② 发 read_diag 命令直接读全文（同上截断），但中继
 * /api/muse/command 的白名单目前没有 read_diag，要当中继加了它才能用。
 * ③ 兜底仍可用 adb pull /data/data/com.liu.momohelper/files/service_diag.log。
 * 文件超过 64KB 就截掉前半段，只留最近的记录。
 * 怎么分清被杀还是被冻住：onDestroy 有记录 = 服务正常走完销毁；
 * onTaskRemoved 有记录 = 用户从最近任务划掉了 App；两条都没有、
 * 但心跳停了 = 进程被系统直接杀掉或冻住，连回调都没机会跑。
 */
object DiagLog {
    private const val FILE_NAME = "service_diag.log"
    private const val MAX_BYTES = 64 * 1024L

    @Synchronized
    fun append(context: Context, msg: String) {
        try {
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists() && file.length() > MAX_BYTES) {
                // 截掉前半段，只留最近的记录。
                val bytes = file.readBytes()
                val keepFrom = (bytes.size / 2).coerceAtMost(bytes.size)
                file.writeBytes(bytes.copyOfRange(keepFrom, bytes.size))
            }
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("[$ts] $msg\n")
        } catch (e: Exception) {
            // 诊断日志自己不能抛异常，别影响主流程。
        }
    }

    fun readAll(context: Context): String {
        return try {
            File(context.filesDir, FILE_NAME).readText()
        } catch (e: Exception) {
            ""
        }
    }
}
