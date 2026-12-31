package gg.klyro.mapper.inject

import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/** Root 权限检测与授权状态。 */
enum class RootState { Unknown, NotRooted, Denied, Ready }

/**
 * 直连 Root (su) 管理器：检测 su、请求 Magisk / KernelSU / APatch 授权，并以前台/后台分离方式执行特权命令。
 */
object RootGate {
    private const val TAG = "RootGate"

    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )

    /** 快速检查常见路径下是否存在 su（注意 KernelSU/APatch 在未授权前可能隐藏 su，故仅作参考）。 */
    fun hasSuBinary(): Boolean =
        SU_PATHS.any { runCatching { File(it).exists() }.getOrDefault(false) }

    /**
     * 通过执行 `su -c id` 验证（或首次触发弹窗请求）Root 权限。
     * 请在后台线程调用，避免阻塞主线程。
     */
    fun check(timeoutMs: Long = 15_000L): RootState {
        return try {
            val proc = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return RootState.Denied
            }
            val out = runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
            if (proc.exitValue() == 0 && out.contains("uid=0")) {
                RootState.Ready
            } else {
                Log.w(TAG, "su check failed (code=${proc.exitValue()}): $out")
                RootState.Denied
            }
        } catch (e: Exception) {
            Log.w(TAG, "su not available: ${e.message}")
            if (hasSuBinary()) RootState.Denied else RootState.NotRooted
        }
    }

    /** 同步执行一条短时 Root 命令，返回退出码（失败或超时返回 -1）。 */
    fun exec(command: String, timeoutMs: Long = 5_000L): Int {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return -1
            }
            proc.exitValue()
        } catch (e: Exception) {
            Log.w(TAG, "root exec failed: ${e.message}")
            -1
        }
    }

    /** 同步执行 Root 命令并返回标准输出（用于诊断日志查看）。 */
    fun execOutput(command: String, timeoutMs: Long = 5_000L): String {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return "(timeout)"
            }
            runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
        } catch (e: Exception) {
            "error: ${e.message}"
        }
    }

    /**
     * 以脱离会话（setsid / 子 shell 后台）的方式启动常驻 Root 守护进程，
     * 确保 su 父进程退出后映射服务继续在后台稳定运行。
     */
    fun launchDetached(command: String): Boolean {
        return try {
            val escaped = command.replace("\"", "\\\"")
            val script = "if command -v setsid >/dev/null 2>&1; then " +
                "setsid sh -c \"$escaped\" </dev/null >/dev/null 2>&1 & " +
                "else (sh -c \"$escaped\" </dev/null >/dev/null 2>&1 &); fi"
            val proc = ProcessBuilder("su", "-c", script)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(5_000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                // 部分设备上后台子进程会继承管道导致 waitFor 稍慢，直接视为已拉起
                Log.i(TAG, "root launcher still open; assuming server started")
                return true
            }
            proc.exitValue() == 0
        } catch (e: Exception) {
            Log.w(TAG, "root launchDetached failed", e)
            false
        }
    }
}
