package gg.klyro.mapper.inject

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import gg.klyro.mapper.adb.AdbRepository
import gg.klyro.mapper.adb.AdbStatus
import gg.klyro.mapper.data.ActivationMethod
import gg.klyro.mapper.data.Settings
import gg.klyro.mapper.server.InjectServer
import gg.klyro.mapper.ui.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** 映射服务的启动通道。 */
enum class Backend { None, Root, Adb }

data class InjectStatus(val backend: Backend = Backend.None, val error: String? = null) {
    val ready get() = backend != Backend.None
}

/** 服务端读取到的原始键盘/鼠标 Linux 输入事件。 */
data class RawInput(val type: Int, val code: Int, val value: Int)

/**
 * 与 [InjectServer]（Root 或 ADB Shell 守护进程）通信：下发多点触控并接收物理键盘/鼠标事件。
 * 默认直连 Root (su) 启动，也兼容无线调试 ADB 作为备选方式。
 */
class TouchInjector private constructor(private val context: Context) {

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            r.run()
        }, "touch-injector").apply { priority = Thread.MAX_PRIORITY }
    }
    private var conn: Closeable? = null
    private var out: DataOutputStream? = null
    private val listeners = CopyOnWriteArrayList<(RawInput) -> Unit>()

    private val _status = MutableStateFlow(InjectStatus())
    val status: StateFlow<InjectStatus> = _status.asStateFlow()

    /** 当前前台应用包名（由特权服务端实时上报）。 */
    private val _foregroundPackage = MutableStateFlow("")
    val foregroundPackage: StateFlow<String> = _foregroundPackage.asStateFlow()

    /** 当前游戏帧率（-1 表示暂不可用）。 */
    private val _gameFps = MutableStateFlow(-1)
    val gameFps: StateFlow<Int> = _gameFps.asStateFlow()

    fun addInputListener(l: (RawInput) -> Unit) { listeners.add(l) }
    fun removeInputListener(l: (RawInput) -> Unit) { listeners.remove(l) }

    /** 按所选方式拉起（若尚未运行）并连接映射服务。 */
    fun start() = io.execute {
        if (out != null) return@execute
        val method = Settings(context).activationMethod
        Log.i(TAG, "start: method=$method")
        if (connect(method)) return@execute
        val launched = when (method) {
            ActivationMethod.Root -> launchWithRoot()
            ActivationMethod.WirelessDebugging -> launchWithAdb()
        }
        if (!launched) return@execute
        repeat(28) {
            Thread.sleep(250)
            if (connect(method)) return@execute
        }
        Log.w(TAG, "inject server did not respond")
        _status.value = InjectStatus(
            error = tr(
                "Service did not respond (check /data/local/tmp/klyro-server.log)",
                "O serviço não respondeu",
                "服务未响应，请确认已授予 Root 权限",
            ),
        )
    }

    /** 重启映射服务（切换激活方式或手动重试时调用）。 */
    fun restart() {
        stop()
        start()
    }

    private fun installStamp(): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    private fun authToken(): String {
        val prefs = context.getSharedPreferences("main", Context.MODE_PRIVATE)
        prefs.getString(KEY_TOKEN, null)?.takeIf { it.length >= 32 }?.let { return it }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    private fun killPattern(): String = InjectServer::class.java.name.replace(".InjectServer", ".[I]njectServer")

    private fun serverCommand(): String {
        val ai = context.applicationInfo
        // 按当前进程架构优先选用 /system/bin/app_process64，确保与 nativeLibraryDir 及 input_event 结构体大小完全匹配
        val preferred = if (android.os.Process.is64Bit()) "/system/bin/app_process64" else "/system/bin/app_process32"
        val proc = if (java.io.File(preferred).exists()) preferred else "app_process"
        return "CLASSPATH='${ai.sourceDir}' $proc / ${InjectServer::class.java.name} ${ai.uid} '${ai.nativeLibraryDir}' ${installStamp()} '${authToken()}' > $LOG_PATH 2>&1"
    }

    private fun launchWithRoot(): Boolean {
        val state = RootGate.check(15_000L)
        if (state != RootState.Ready) {
            _status.value = InjectStatus(
                error = when (state) {
                    RootState.NotRooted -> tr(
                        "Root (su) not detected on this device",
                        "Root (su) não detectado neste aparelho",
                        "未检测到 Root (su)，请确认设备已 Root",
                    )
                    else -> tr(
                        "Root permission denied. Grant it in Magisk / KernelSU / APatch.",
                        "Permissão root negada. Autorize no Magisk / KernelSU / APatch.",
                        "未获得 Root 授权，请在 Magisk / KernelSU / APatch 中允许",
                    )
                },
            )
            return false
        }
        Log.i(TAG, "starting InjectServer directly via Root (su)")
        // 先单独清理旧进程，避免 pkill 误杀本次启动命令本身
        RootGate.exec("pkill -f '${killPattern()}'", 3_000L)
        val ok = RootGate.launchDetached(serverCommand())
        if (!ok) {
            _status.value = InjectStatus(
                error = tr(
                    "Failed to launch root service",
                    "Falha ao iniciar o serviço via root",
                    "通过 Root 启动服务失败",
                ),
            )
        }
        return ok
    }

    private fun launchWithAdb(): Boolean {
        val adb = AdbRepository.get(context)
        if (adb.status.value != AdbStatus.Connected) {
            _status.value = InjectStatus(
                error = tr("ADB disconnected", "ADB desconectado", "无线调试 ADB 未连接"),
            )
            return false
        }
        Log.i(TAG, "starting InjectServer via Wireless ADB")
        adb.execute("pkill -f '${killPattern()}'; nohup sh -c \"${serverCommand()}\" >/dev/null 2>&1 &")
        return true
    }

    fun down(id: Int, x: Float, y: Float) = send(InjectServer.OP_DOWN) { writeInt(id); writeFloat(x); writeFloat(y) }
    fun move(id: Int, x: Float, y: Float) = send(InjectServer.OP_MOVE) { writeInt(id); writeFloat(x); writeFloat(y) }
    fun up(id: Int) = send(InjectServer.OP_UP) { writeInt(id) }
    fun releaseAll() = send(InjectServer.OP_RELEASE_ALL) {}

    /** 解锁鼠标时将指针移动到指定坐标。 */
    fun cursor(x: Float, y: Float) = send(InjectServer.OP_CURSOR) { writeFloat(x); writeFloat(y) }

    /** 锁定/解锁鼠标状态同步。 */
    fun grabMouse(on: Boolean) = send(InjectServer.OP_GRAB_MOUSE) { writeByte(if (on) 1 else 0) }

    @Volatile private var touchPassOn = false

    /** 下发需要忽略的输入设备列表。 */
    fun sendIgnoredDevices() {
        val names = gg.klyro.mapper.mapping.Hotkeys.ignoredDevices.joinToString("\n")
        send(InjectServer.OP_IGNORE_DEVICES) { writeUTF(names) }
    }

    /** 触屏透传开关（与游戏操控状态联动）。 */
    fun touchPassthrough(on: Boolean) {
        touchPassOn = on
        sendTouchPass()
    }

    private fun sendTouchPass() {
        val dm = context.resources.displayMetrics
        val w = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        val h = minOf(dm.widthPixels, dm.heightPixels).toFloat()
        val on = touchPassOn
        send(InjectServer.OP_TOUCH_PASS) { writeByte(if (on) 1 else 0); writeFloat(w); writeFloat(h) }
    }

    fun stop() = io.execute {
        runCatching { out?.apply { writeByte(InjectServer.OP_QUIT.toInt()); flush() } }
        disconnect()
        _status.value = InjectStatus()
    }

    private fun send(op: Byte, body: DataOutputStream.() -> Unit) = io.execute {
        val o = out ?: return@execute
        try {
            o.writeByte(op.toInt())
            o.body()
            o.flush()
        } catch (e: Exception) {
            Log.w(TAG, "service connection dropped", e)
            disconnect()
            _status.value = InjectStatus(
                error = tr("Service connection lost", "Conexão com o serviço caiu", "与映射服务的连接已断开"),
            )
        }
    }

    private fun connect(method: ActivationMethod): Boolean {
        if (out != null) return true
        return connectLocal(method) || connectTcp(method)
    }

    private fun connectLocal(method: ActivationMethod): Boolean {
        var s: LocalSocket? = null
        return try {
            s = LocalSocket().apply { connect(LocalSocketAddress(InjectServer.SOCKET_NAME)) }
            val o = DataOutputStream(s.outputStream.buffered())
            val input = DataInputStream(s.inputStream.buffered())
            s.soTimeout = 2000
            if (!handshake(o, input, s)) return false
            s.soTimeout = 0
            finishConnect(s, o, input, method, "local")
            true
        } catch (_: Exception) {
            runCatching { s?.close() }
            false
        }
    }

    /** 127.0.0.1 容灾通道：当部分 Root 环境的 SELinux 拦截 abstract socket 时自动启用。 */
    private fun connectTcp(method: ActivationMethod): Boolean {
        var s: Socket? = null
        return try {
            s = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress("127.0.0.1", InjectServer.TCP_PORT), 1200)
                soTimeout = 2000
            }
            val o = DataOutputStream(s.getOutputStream().buffered())
            val input = DataInputStream(s.getInputStream().buffered())
            o.writeUTF(authToken())
            o.flush()
            if (!handshake(o, input, s)) return false
            s.soTimeout = 0
            finishConnect(s, o, input, method, "tcp")
            true
        } catch (_: Exception) {
            runCatching { s?.close() }
            false
        }
    }

    private fun handshake(o: DataOutputStream, input: DataInputStream, closer: Closeable): Boolean {
        o.writeByte(InjectServer.OP_PING.toInt())
        o.flush()
        if (input.readByte() != InjectServer.MSG_PONG) error("invalid pong")
        val serverStamp = input.readLong()
        if (serverStamp != installStamp()) {
            Log.i(TAG, "stale server stamp ($serverStamp); restarting")
            o.writeByte(InjectServer.OP_QUIT.toInt())
            o.flush()
            runCatching { closer.close() }
            return false
        }
        return true
    }

    private fun finishConnect(c: Closeable, o: DataOutputStream, input: DataInputStream, method: ActivationMethod, transport: String) {
        conn = c
        out = o
        startReader(input, c)
        _status.value = InjectStatus(if (method == ActivationMethod.Root) Backend.Root else Backend.Adb)
        Log.i(TAG, "connected to InjectServer ($method via $transport)")
        if (touchPassOn) sendTouchPass()
        sendIgnoredDevices()
    }

    /** 持续接收服务端回传的键盘/鼠标事件、前台应用及帧率信息。 */
    private fun startReader(input: DataInputStream, c: Closeable) = thread(name = "server-input", isDaemon = true, priority = Thread.MAX_PRIORITY) {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        try {
            while (true) {
                when (input.readByte()) {
                    InjectServer.MSG_INPUT -> {
                        input.readByte() // 设备来源类型
                        val ev = RawInput(input.readShort().toInt() and 0xFFFF, input.readShort().toInt() and 0xFFFF, input.readInt())
                        listeners.forEach { runCatching { it(ev) } }
                    }
                    InjectServer.MSG_FOREGROUND -> {
                        val pkg = input.readUTF()
                        _foregroundPackage.value = pkg
                    }
                    InjectServer.MSG_FPS -> _gameFps.value = input.readInt()
                    InjectServer.MSG_PONG -> Unit
                }
            }
        } catch (_: Exception) {
            io.execute {
                if (conn === c) {
                    disconnect()
                    _status.value = InjectStatus(
                        error = tr("Service stopped", "O serviço foi encerrado", "映射服务已停止"),
                    )
                }
            }
        }
    }

    private fun disconnect() {
        runCatching { conn?.close() }
        conn = null
        out = null
    }

    companion object {
        private const val TAG = "TouchInjector"
        private const val LOG_PATH = "/data/local/tmp/klyro-server.log"
        private const val KEY_TOKEN = "server_token"

        @Volatile
        private var instance: TouchInjector? = null

        fun get(context: Context): TouchInjector =
            instance ?: synchronized(this) {
                instance ?: TouchInjector(context.applicationContext).also { instance = it }
            }
    }
}
