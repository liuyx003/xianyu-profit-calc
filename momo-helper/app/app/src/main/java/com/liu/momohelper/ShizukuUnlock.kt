package com.liu.momohelper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shizuku 客户端（1.0.42）：绑定 UserService（特权进程），跑 `input` 命令。
 *
 * 用法：只在需要解锁时绑定一次、用完就 destroy + 解绑，不常驻特权进程。
 * 必须在工作线程调（bind 最多等 10 秒，binder 调用也可能等几秒）。
 * 授权在 MainActivity 里由 liu 点按钮完成（Shizuku.requestPermission），
 * 这里只检查、不弹授权。
 */
object ShizukuUnlock {
    private const val TAG = "unlock"
    private const val VERSION = 1

    /**
     * 1.0.44：Shizuku 类加载失败标记。1.0.42/1.0.43 上真机实测：Shizuku 类
     * 在 dex 里存在，但加载/校验时因缺 moe.shizuku.server.*（AIDL 接口，
     * 不在 api AAR 里）而失败，抛的是 Error（NoClassDefFoundError 等），
     * 旧代码只 catch Exception 接不住，status 直接报 "error:
     * rikka.shizuku.Shizuku"。一旦出现 LinkageError 就记下来，后面所有
     * 检查都直接回 shizuku_class_broken，不再反复触碰坏掉的类。
     */
    @Volatile
    private var classBroken = false

    fun isClassBroken(): Boolean = classBroken

    private fun markBroken(t: Throwable) {
        if (t is LinkageError) classBroken = true
    }

    /** Shizuku 服务是否在跑（binder 活着）。 */
    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        markBroken(t)
        false
    }

    /** 本应用有没有拿到 Shizuku 授权。 */
    fun isPermissionGranted(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        markBroken(t)
        false
    }

    /** 就绪检查：返回 null 表示就绪，否则返回原因（shizuku_class_broken / shizuku_not_running / shizuku_no_permission）。 */
    fun readinessProblem(): String? {
        if (classBroken) return "shizuku_class_broken"
        if (!isBinderAlive()) return "shizuku_not_running"
        if (!isPermissionGranted()) return "shizuku_no_permission"
        return null
    }

    private fun userServiceArgs(context: Context): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, UnlockShellService::class.java.name)
        ).daemon(false).processNameSuffix("unlock").tag(TAG).version(VERSION)

    /**
     * 绑定一次特权服务、执行 block、用完 destroy + 解绑。
     * 绑定失败返回 null；block 的返回值原样返回。
     */
    fun <T> withService(context: Context, block: (IUnlockService) -> T): T? {
        if (readinessProblem() != null) return null
        val args = try {
            userServiceArgs(context)
        } catch (t: Throwable) {
            markBroken(t)
            MomoBridge.log("unlock: userServiceArgs threw ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        val latch = CountDownLatch(1)
        val svcRef = java.util.concurrent.atomic.AtomicReference<IUnlockService?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                svcRef.set(IUnlockService.Stub.asInterface(service))
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                svcRef.set(null)
            }
        }
        try {
            Shizuku.bindUserService(args, conn)
        } catch (t: Throwable) {
            markBroken(t)
            MomoBridge.log("unlock: bindUserService threw ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        val bound = latch.await(10, TimeUnit.SECONDS)
        val s = svcRef.get()
        if (!bound || s == null) {
            MomoBridge.log("unlock: bind timeout (bound=$bound)")
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {
            }
            return null
        }
        return try {
            block(s)
        } catch (e: RemoteException) {
            MomoBridge.log("unlock: remote call failed ${e.message}")
            null
        } finally {
            try {
                s.destroy()
            } catch (_: Throwable) {
            }
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (_: Throwable) {
            }
        }
    }
}
