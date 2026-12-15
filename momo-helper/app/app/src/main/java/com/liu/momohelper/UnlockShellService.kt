package com.liu.momohelper

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Shizuku UserService（1.0.42）：在 shell（uid 2000）特权进程里跑 `input` 命令。
 *
 * 注意：这个类不是 Android Service 组件——Shizuku 直接 new 它，跑在它拉起的
 * 特权进程里；它 extends IUnlockService.Stub（一个 Binder）。Manifest 里不用
 * 声明它。Shizuku v13 会先试带 Context 的构造器（没有 @Keep 也行，本工程
 * 不跑 R8/ProGuard，不会被裁剪）。
 *
 * 特权面收得极窄：
 *  - 只跑 /system/bin/input（绝对路径），参数以数组传、不经过 shell，没有注入面；
 *  - 只放行 input 的四个子命令：keyevent / text / swipe / tap，其余一律拒绝；
 *  - PIN 只以参数形式传进 input text，绝不写日志、不回传。
 * 这个进程里 Context 大多 API 不可用（README 原话），所以这里只做一件事：
 * 起进程、等结果、回字符串。编排（先按哪个键、等多久、成没成）全在 App 进程。
 */
class UnlockShellService() : IUnlockService.Stub() {

    constructor(context: Context) : this()

    override fun destroy() {
        System.exit(0)
    }

    override fun runInput(args: Array<String>): String {
        if (args.isEmpty()) return "exit=-1|out=|err=empty_args"
        val verb = args[0]
        if (verb != "keyevent" && verb != "text" && verb != "swipe" && verb != "tap") {
            return "exit=-1|out=|err=verb_not_allowed"
        }
        return try {
            val cmd = mutableListOf("/system/bin/input")
            cmd.addAll(args)
            val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return "exit=-1|out=|err=timeout"
            }
            val out = proc.inputStream.bufferedReader().readText().trim()
            val err = proc.errorStream.bufferedReader().readText().trim()
            "exit=${proc.exitValue()}|out=$out|err=$err"
        } catch (e: Exception) {
            "exit=-1|out=|err=${e.message}"
        }
    }
}
