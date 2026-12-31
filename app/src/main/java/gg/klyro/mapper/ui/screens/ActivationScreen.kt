package gg.klyro.mapper.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import gg.klyro.mapper.R
import gg.klyro.mapper.adb.AdbRepository
import gg.klyro.mapper.adb.AdbStatus
import gg.klyro.mapper.data.ActivationMethod
import gg.klyro.mapper.data.Settings
import gg.klyro.mapper.inject.Backend
import gg.klyro.mapper.inject.RootGate
import gg.klyro.mapper.inject.RootState
import gg.klyro.mapper.inject.TouchInjector
import gg.klyro.mapper.mapping.Hotkeys
import gg.klyro.mapper.ui.Lang
import gg.klyro.mapper.ui.components.KlyroButton
import gg.klyro.mapper.ui.components.KlyroCard
import gg.klyro.mapper.ui.components.KlyroDivider
import gg.klyro.mapper.ui.components.KlyroSegmented
import gg.klyro.mapper.ui.components.KlyroStep
import gg.klyro.mapper.ui.components.KlyroTopBar
import gg.klyro.mapper.ui.theme.KlyroColors
import gg.klyro.mapper.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class TestResult { Idle, Running, Ok, Failed }

/** 检查系统是否已对本应用关闭电池优化（允许后台常驻）。 */
private fun ignoringBattery(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

@SuppressLint("BatteryLife")
private fun askIgnoreBattery(context: Context) {
    val direct = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(direct) }
        .onFailure { context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActivationScreen(onBack: () -> Unit, onOpenPairing: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val injector = remember { TouchInjector.get(context) }
    val adb = remember { AdbRepository.get(context) }
    val status by injector.status.collectAsStateWithLifecycle()
    val adbStatus by adb.status.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(settings.activationMethod.ordinal) }
    var rootState by remember { mutableStateOf(if (status.backend == Backend.Root) RootState.Ready else RootState.Unknown) }
    var checkingRoot by remember { mutableStateOf(false) }
    var battery by remember { mutableStateOf(ignoringBattery(context)) }
    var test by remember { mutableStateOf(TestResult.Idle) }
    var testTarget by remember { mutableStateOf<Offset?>(null) }
    var testHit by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val rootView = LocalView.current

    fun refreshRoot(andStart: Boolean = false) {
        if (checkingRoot) return
        checkingRoot = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { RootGate.check(15_000L) }
            rootState = res
            checkingRoot = false
            if (andStart && res == RootState.Ready) {
                settings.activationMethod = ActivationMethod.Root
                test = TestResult.Idle
                injector.restart()
            }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        battery = ignoringBattery(context)
    }
    LaunchedEffect(status.backend) {
        if (status.backend == Backend.Root) rootState = RootState.Ready
    }

    fun startWith(method: ActivationMethod) {
        settings.activationMethod = method
        test = TestResult.Idle
        injector.restart()
    }

    fun runTest() {
        val target = testTarget ?: return
        test = TestResult.Running
        testHit = false
        scope.launch {
            val loc = IntArray(2).also { rootView.getLocationOnScreen(it) }
            injector.down(TEST_POINTER, target.x + loc[0], target.y + loc[1])
            delay(60)
            injector.up(TEST_POINTER)
            repeat(20) {
                if (testHit) {
                    test = TestResult.Ok
                    return@launch
                }
                delay(100)
            }
            test = TestResult.Failed
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(KlyroColors.Background),
    ) {
        KlyroTopBar(stringResource(R.string.activation_title), onBack)
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 服务状态 + 虚拟触控实测
            KlyroCard {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (status.ready) KlyroColors.Green else KlyroColors.Red),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                when (status.backend) {
                                    Backend.Root -> R.string.act_status_root
                                    Backend.Adb -> R.string.act_status_adb
                                    Backend.None -> R.string.act_status_off
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                        status.error?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = KlyroColors.TextMuted)
                        }
                    }
                }
                KlyroDivider()
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                when (test) {
                                    TestResult.Ok -> KlyroColors.Green.copy(alpha = 0.14f)
                                    TestResult.Failed -> KlyroColors.Red.copy(alpha = 0.14f)
                                    else -> KlyroColors.CardElevated
                                },
                            )
                            .border(1.dp, KlyroColors.Border, RoundedCornerShape(10.dp))
                            .onGloballyPositioned { testTarget = it.boundsInWindow().center }
                            .pointerInput(Unit) { detectTapGestures { testHit = true } },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(
                                when (test) {
                                    TestResult.Idle -> R.string.act_test_area
                                    TestResult.Running -> R.string.act_test_running
                                    TestResult.Ok -> R.string.act_test_ok
                                    TestResult.Failed -> R.string.act_test_failed
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = when (test) {
                                TestResult.Ok -> KlyroColors.Green
                                TestResult.Failed -> KlyroColors.Red
                                else -> KlyroColors.TextMuted
                            },
                        )
                    }
                    KlyroButton(
                        stringResource(R.string.act_test),
                        onClick = { runTest() },
                        primary = true,
                        enabled = status.ready && test != TestResult.Running,
                    )
                }
            }

            KlyroSegmented(
                listOf(stringResource(R.string.method_root), stringResource(R.string.method_wireless)),
                selected = tab,
                onSelect = { tab = it },
            )

            KlyroCard {
                when (tab) {
                    0 -> {
                        val rootNote = when (rootState) {
                            RootState.Ready -> stringResource(R.string.act_root_granted)
                            RootState.NotRooted -> stringResource(R.string.act_root_not_found)
                            RootState.Denied -> stringResource(R.string.act_root_denied)
                            RootState.Unknown -> stringResource(R.string.act_root_note)
                        }
                        KlyroStep(1, stringResource(R.string.act_root_permission), done = rootState == RootState.Ready, note = rootNote) {
                            if (rootState != RootState.Ready) {
                                KlyroButton(
                                    if (checkingRoot) tr("Checking…", "Verificando…", "检测中…") else stringResource(R.string.act_root_grant),
                                    enabled = !checkingRoot,
                                    onClick = { refreshRoot(andStart = false) },
                                )
                            }
                        }
                        KlyroDivider()
                        KlyroStep(2, stringResource(R.string.act_start_service), done = status.backend == Backend.Root) {
                            KlyroButton(
                                stringResource(R.string.act_start),
                                primary = true,
                                enabled = !checkingRoot,
                                onClick = {
                                    if (rootState == RootState.Ready) startWith(ActivationMethod.Root)
                                    else refreshRoot(andStart = true)
                                },
                            )
                        }
                    }
                    else -> {
                        KlyroStep(1, stringResource(R.string.act_wireless_pair), done = adbStatus == AdbStatus.Connected, note = stringResource(R.string.act_wireless_note)) {
                            KlyroButton(stringResource(R.string.act_wireless_open), onClick = onOpenPairing)
                        }
                        KlyroDivider()
                        KlyroStep(2, stringResource(R.string.act_start_service), done = status.backend == Backend.Adb && settings.activationMethod == ActivationMethod.WirelessDebugging) {
                            KlyroButton(stringResource(R.string.act_start), primary = true, enabled = adbStatus == AdbStatus.Connected, onClick = {
                                startWith(ActivationMethod.WirelessDebugging)
                            })
                        }
                    }
                }
            }

            // 系统权限
            Text(
                stringResource(R.string.perm_title),
                style = MaterialTheme.typography.labelLarge,
                color = KlyroColors.TextMuted,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
            KlyroCard {
                KlyroStep(1, stringResource(R.string.perm_background), done = battery, note = stringResource(R.string.perm_background_note)) {
                    if (!battery) KlyroButton(stringResource(R.string.perm_allow), onClick = { askIgnoreBattery(context) })
                }
            }

            // 键位映射总开关热键
            Text(
                tr("Controls on/off key", "Tecla de liga/desliga dos controles", "键位映射开关快捷键"),
                style = MaterialTheme.typography.labelLarge,
                color = KlyroColors.TextMuted,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
            var toggleKey by remember { mutableIntStateOf(Hotkeys.toggleKey) }
            KlyroCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        tr(
                            "Press it in-game to turn the controls off and type in the chat. Shift + Esc + K is an emergency stop.",
                            "Aperte no jogo para desligar os controles e digitar no chat. Shift + Esc + K é a parada de emergência.",
                            "游戏中按下此键可一键暂停映射方便打字；按 Shift + Esc + K 可紧急停止所有映射。",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = KlyroColors.TextMuted,
                    )
                    val keys = listOf(
                        0 to tr("None", "Nenhuma", "无"),
                        KeyEvent.KEYCODE_GRAVE to "` (~)",
                        KeyEvent.KEYCODE_F8 to "F8", KeyEvent.KEYCODE_F9 to "F9", KeyEvent.KEYCODE_F10 to "F10",
                        KeyEvent.KEYCODE_F11 to "F11", KeyEvent.KEYCODE_F12 to "F12",
                        KeyEvent.KEYCODE_BREAK to "Pause", KeyEvent.KEYCODE_SCROLL_LOCK to "ScrLk",
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        keys.forEach { (code, name) ->
                            val on = toggleKey == code
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (on) KlyroColors.Blue else KlyroColors.CardElevated)
                                    .clickable {
                                        toggleKey = code
                                        Hotkeys.toggleKey = code
                                        Hotkeys.save(context)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) { Text(name, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White) }
                        }
                    }
                }
            }

            // 已连接的键鼠设备过滤
            Text(
                tr("Keyboards and mice", "Teclados e mouses", "已识别的键盘与鼠标"),
                style = MaterialTheme.typography.labelLarge,
                color = KlyroColors.TextMuted,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
            val devices = remember { inputDeviceNames() }
            var ignored by remember { mutableStateOf(Hotkeys.ignoredDevices) }
            KlyroCard {
                if (devices.isEmpty()) {
                    Text(
                        tr("No keyboard or mouse connected.", "Nenhum teclado ou mouse conectado.", "当前未检测到外接键盘或鼠标。"),
                        style = MaterialTheme.typography.bodySmall,
                        color = KlyroColors.TextMuted,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                devices.forEachIndexed { i, (name, kind) ->
                    if (i > 0) KlyroDivider()
                    val used = name !in ignored
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1)
                            Text(kind, style = MaterialTheme.typography.bodySmall, color = KlyroColors.TextMuted)
                        }
                        Switch(
                            checked = used,
                            onCheckedChange = { on ->
                                ignored = if (on) ignored - name else ignored + name
                                Hotkeys.ignoredDevices = ignored
                                Hotkeys.save(context)
                                injector.sendIgnoredDevices()
                            },
                        )
                    }
                }
            }

            // 底层输入诊断（方便排查特定键盘节点）
            Text(
                tr("Input diagnostics", "Diagnóstico de entrada", "底层输入诊断"),
                style = MaterialTheme.typography.labelLarge,
                color = KlyroColors.TextMuted,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
            var diagLog by remember { mutableStateOf<String?>(null) }
            KlyroCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            tr("Check detected /dev/input devices & server log", "Ver dispositivos /dev/input e log do servidor", "查看服务端识别到的键盘节点与运行日志"),
                            style = MaterialTheme.typography.bodySmall,
                            color = KlyroColors.TextMuted,
                            modifier = Modifier.weight(1f),
                        )
                        KlyroButton(
                            tr("Inspect", "Ver log", "查看日志"),
                            onClick = {
                                scope.launch {
                                    diagLog = withContext(Dispatchers.IO) {
                                        RootGate.execOutput("tail -n 25 /data/local/tmp/klyro-server.log 2>&1; echo '--- input devices ---'; grep -E '^(N:|H:)' /proc/bus/input/devices 2>&1 | tail -n 24")
                                            .ifBlank { tr("(log is empty)", "(log vazio)", "（暂无日志，请先启动映射服务）") }
                                    }
                                }
                            },
                        )
                    }
                    diagLog?.let { logText ->
                        Text(
                            logText,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.85f),
                        )
                    }
                }
            }

            // 界面语言（默认简体中文）
            Text(
                stringResource(R.string.lang_title),
                style = MaterialTheme.typography.labelLarge,
                color = KlyroColors.TextMuted,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
            val currentLang = Lang.current(context)
            KlyroSegmented(
                listOf("简体中文", "English", "Português"),
                selected = when (currentLang) {
                    Lang.EN -> 1
                    Lang.PT -> 2
                    else -> 0
                },
                onSelect = { i ->
                    val code = when (i) {
                        1 -> Lang.EN
                        2 -> Lang.PT
                        else -> Lang.ZH
                    }
                    if (code != currentLang) {
                        Lang.set(context, code)
                        (context as? android.app.Activity)?.recreate()
                    }
                },
            )
        }
    }
}

private const val TEST_POINTER = 9001

/** 获取当前已连接的物理键盘和鼠标（名称，类型）。 */
private fun inputDeviceNames(): List<Pair<String, String>> =
    android.view.InputDevice.getDeviceIds().toList().mapNotNull { android.view.InputDevice.getDevice(it) }
        .filter { !it.isVirtual }
        .mapNotNull { d ->
            val keyboard = d.keyboardType == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC
            val hasMouseSource = d.supportsSource(android.view.InputDevice.SOURCE_MOUSE) ||
                d.supportsSource(android.view.InputDevice.SOURCE_MOUSE_RELATIVE)
            val nameLooksLikePointer = d.name.contains("Mouse", ignoreCase = true) ||
                d.name.contains("Touchpad", ignoreCase = true) ||
                d.name.contains("Trackpad", ignoreCase = true)
            val mouse = if (keyboard) nameLooksLikePointer && hasMouseSource else hasMouseSource
            when {
                keyboard && mouse -> d.name to tr("Keyboard + mouse", "Teclado + mouse", "键盘 + 鼠标")
                keyboard -> d.name to tr("Keyboard", "Teclado", "键盘")
                mouse -> d.name to tr("Mouse", "Mouse", "鼠标")
                else -> null
            }
        }
        .distinctBy { it.first }
