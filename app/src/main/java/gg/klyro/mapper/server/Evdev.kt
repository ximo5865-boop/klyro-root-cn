package gg.klyro.mapper.server

import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** 原生 evdev 辅助库（libklyroinput.so），用于打开和独占抓取输入设备。 */
object Evdev {
    @Volatile var libLoaded: Boolean = false

    @JvmStatic external fun open(path: String): Int
    @JvmStatic external fun grab(fd: Int, on: Boolean): Boolean
    @JvmStatic external fun close(fd: Int)
    @JvmStatic external fun absMax(fd: Int, code: Int): Int

    const val EV_KEY = 1
    const val EV_REL = 2
    const val EV_ABS = 3
    const val REL_X = 0
    const val REL_Y = 1
    const val REL_HWHEEL = 6
    const val REL_WHEEL = 8
    const val ABS_X = 0
    const val ABS_Y = 1
    const val ABS_MT_POSITION_X = 0x35
    const val ABS_MT_POSITION_Y = 0x36
}

/** 从 /proc/bus/input/devices 扫描到的输入设备节点。 */
data class EvdevDevice(val name: String, val path: String, val isKeyboard: Boolean, val isMouse: Boolean, val isTouch: Boolean = false)

/**
 * 读取 /proc/bus/input/devices 并筛选物理键盘与鼠标节点。
 * 兼容三模/NKRO 机械键盘（如狼途 GK65）多接口和空格分隔差异。
 */
fun scanEvdevDevices(): List<EvdevDevice> {
    val text = runCatching { File("/proc/bus/input/devices").readText() }.getOrDefault("")
    if (text.isBlank()) return emptyList()
    val ws = Regex("\\s+")
    return text.split(Regex("\\r?\\n\\r?\\n")).mapNotNull { block ->
        var name = ""
        var event: String? = null
        var hasKbdHandler = false
        var ev = 0L
        var key = emptyList<Long>()
        var rel = 0L
        var abs = 0L
        block.lines().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.startsWith("N: Name=") -> name = line.removePrefix("N: Name=").trim('"')
                line.startsWith("H: Handlers=") -> {
                    val tokens = line.removePrefix("H: Handlers=").trim().split(ws)
                    event = tokens.firstOrNull { it.startsWith("event") }
                    hasKbdHandler = "kbd" in tokens
                }
                line.startsWith("B: EV=") -> ev = line.removePrefix("B: EV=").trim().toLongOrNull(16) ?: 0L
                line.startsWith("B: KEY=") -> key = line.removePrefix("B: KEY=").trim()
                    .split(ws).filter { it.isNotEmpty() }
                    .map { it.toULongOrNull(16)?.toLong() ?: 0L }
                line.startsWith("B: REL=") -> rel = line.removePrefix("B: REL=").trim().toLongOrNull(16) ?: 0L
                line.startsWith("B: ABS=") -> abs = line.removePrefix("B: ABS=").trim()
                    .split(ws).firstOrNull()?.toULongOrNull(16)?.toLong() ?: 0L
            }
        }
        val path = event?.let { "/dev/input/$it" } ?: return@mapNotNull null
        val bits = if (Process.is64Bit()) 64 else 32
        fun hasKey(code: Int): Boolean {
            val idx = key.size - 1 - code / bits
            return idx in key.indices && (key[idx] ushr (code % bits)) and 1L == 1L
        }
        val hasEvKey = ev and (1L shl Evdev.EV_KEY) != 0L
        val hasEvRel = ev and (1L shl Evdev.EV_REL) != 0L
        val hasEvAbs = ev and (1L shl Evdev.EV_ABS) != 0L
        // 兼容标准键盘与 65% / NKRO 三模机械键盘：支持任意 WASD 键且有空格键或 kbd handler
        val hasWasd = hasKey(30) || hasKey(17) || hasKey(31) || hasKey(32) // A/W/S/D
        val keyboard = hasEvKey && hasWasd && (hasKey(57) || hasKbdHandler)
        val isTouch = hasEvAbs && !keyboard && (hasKey(0x14a) || name.contains("Touch", ignoreCase = true) || name == "input")
        val mouse = hasEvKey && !keyboard && hasKey(LinuxKeys.BTN_LEFT) && !name.contains("Touch", ignoreCase = true) &&
            ((hasEvRel && rel != 0L) || hasEvAbs)
        if (!keyboard && !mouse) null else EvdevDevice(name, path, keyboard, mouse, isTouch)
    }
}

/**
 * 持续读取单个 /dev/input/eventN 节点并上报事件。
 * 修复：
 * 1) 强引用持有 ParcelFileDescriptor，避免 GC 回收时 finalize() 提前关闭 fd 导致键盘失灵。
 * 2) 若 JNI 打开失败，自动降级为纯 Java FileInputStream 读取（Root 权限下无需 JNI 即可稳定读取）。
 * 3) 记录 alive 状态，线程退出后 scanLoop 会自动重连。
 */
class EvdevReader(val device: EvdevDevice, private val onEvent: (EvdevDevice, Int, Int, Int) -> Unit) {
    @Volatile private var fd = -1
    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var stopped = false
    @Volatile var alive = true
        private set

    fun start() = thread(name = "evdev-${device.path}", isDaemon = true, priority = Thread.MAX_PRIORITY) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val size = if (Process.is64Bit()) 24 else 16
        val buf = ByteArray(size)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var input: FileInputStream? = null
        try {
            if (Evdev.libLoaded) {
                val rawFd = runCatching { Evdev.open(device.path) }.getOrDefault(-1)
                if (rawFd >= 0) {
                    fd = rawFd
                    val owned = ParcelFileDescriptor.adoptFd(rawFd)
                    pfd = owned
                    input = FileInputStream(owned.fileDescriptor)
                }
            }
            if (input == null) {
                input = FileInputStream(device.path)
            }
            println("evdev opened: ${device.name} (${device.path}) mode=${if (fd >= 0) "jni" else "java"} 64bit=${Process.is64Bit()}")
            var loggedFirstKey = false
            while (!stopped) {
                var off = 0
                while (off < size) {
                    val n = input.read(buf, off, size - off)
                    if (n < 0) return@thread
                    off += n
                }
                val base = size - 8
                val type = bb.getShort(base).toInt() and 0xFFFF
                val code = bb.getShort(base + 2).toInt() and 0xFFFF
                val value = bb.getInt(base + 4)
                if (!loggedFirstKey && type == Evdev.EV_KEY && value == 1) {
                    loggedFirstKey = true
                    println("evdev first key: ${device.name} (${device.path}) code=$code")
                }
                if (type == Evdev.EV_KEY || type == Evdev.EV_REL ||
                    (device.isTouch && (type == Evdev.EV_ABS || type == 0))
                ) onEvent(device, type, code, value)
            }
        } catch (e: Exception) {
            if (!stopped) System.err.println("evdev closed (${device.path}): ${e.message}")
        } finally {
            alive = false
            runCatching { input?.close() }
            runCatching { pfd?.close() }
            pfd = null
            fd = -1
        }
    }

    fun grab(on: Boolean): Boolean = Evdev.libLoaded && fd >= 0 && runCatching { Evdev.grab(fd, on) }.getOrDefault(false)

    fun absMax(code: Int): Int = if (Evdev.libLoaded && fd >= 0) runCatching { Evdev.absMax(fd, code) }.getOrDefault(-1) else -1

    fun stop() {
        stopped = true
        grab(false)
        runCatching { pfd?.close() }
    }
}
