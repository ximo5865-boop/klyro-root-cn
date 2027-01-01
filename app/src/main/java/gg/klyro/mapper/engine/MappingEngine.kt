package gg.klyro.mapper.engine

import gg.klyro.mapper.mapping.Trigger
import android.view.KeyEvent
import gg.klyro.mapper.inject.TouchInjector
import gg.klyro.mapper.mapping.ControlsSettings
import gg.klyro.mapper.mapping.HudMapping
import gg.klyro.mapper.mapping.MappingComponent
import gg.klyro.mapper.mapping.MappingType
import gg.klyro.mapper.mapping.MouseButton
import gg.klyro.mapper.mapping.defaultSizeDp
import gg.klyro.mapper.mapping.normalizeKeyCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Transforma teclado e mouse em toques na tela, seguindo o perfil em uso.
 *
 *  - Botão: apertou = dedo na tela; soltou = tirou o dedo.
 *  - Toque repetido: enquanto segura, toca de novo a cada intervalo.
 *  - Analógico: põe o dedo no centro e arrasta na direção das teclas apertadas (360°, diagonais).
 *  - Mira / Destravar mouse: com o mouse travado (por padrão na tecla Ctrl, estilo Panda Mouse Pro / BlueStacks),
 *    o movimento do mouse arrasta o dedo continuamente numa área ampla de câmera ao redor do ponto da mira;
 *    ao atingir o limite da área, reposiciona no centro para girar 360° sem fim.
 *  - Tiro: igual ao botão; por padrão usa o clique esquerdo.
 */
class MappingEngine(
    private val injector: TouchInjector,
    private val density: Float,
    @Volatile var screenWidth: Float = 1920f,
    @Volatile var screenHeight: Float = 1080f,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile var mapping: HudMapping = HudMapping()
        set(value) { releaseAll(); field = value }

    @Volatile var settings: ControlsSettings = ControlsSettings()

    /**
     * 方向摇杆按键顺序栈，同时支持两种对向键模式（按每个游戏的摇杆控件独立配置）：
     * - lastPriority = false（默认急停 / FPS）：W+S 或 A+D 同时按住时输出 0（原地急停），松开其一立刻恢复另一方向。
     * - lastPriority = true（后按优先 / 火影格斗）：后按下的方向覆盖先按方向，松开后自动弹回先按方向。
     */
    private class DpadAxes {
        val vertical = ArrayList<Int>(2)   // 0=上, 2=下（末尾为最后按下的方向）
        val horizontal = ArrayList<Int>(2) // 1=左, 3=右（末尾为最后按下的方向）

        fun press(dir: Int) {
            val list = if (dir == 0 || dir == 2) vertical else horizontal
            list.remove(dir)
            list.add(dir)
        }

        fun release(dir: Int) {
            val list = if (dir == 0 || dir == 2) vertical else horizontal
            list.remove(dir)
        }

        fun dx(lastPriority: Boolean): Float = when {
            horizontal.isEmpty() -> 0f
            !lastPriority && horizontal.size >= 2 -> 0f
            horizontal.last() == 1 -> -1f
            else -> 1f
        }

        fun dy(lastPriority: Boolean): Float = when {
            vertical.isEmpty() -> 0f
            !lastPriority && vertical.size >= 2 -> 0f
            vertical.last() == 0 -> -1f
            else -> 1f
        }
    }

    /** Tecla física (normalizada) → controles que ela acionou. */
    private val activeByKey = HashMap<Int, MutableList<Int>>()
    private val activeByMouse = HashMap<MouseButton, MutableList<Int>>()
    private val repeatJobs = HashMap<Int, Job>()
    private val dpadAxes = HashMap<Int, DpadAxes>()
    private val dpadDown = HashSet<Int>()
    private val dpadDownAt = HashMap<Int, Long>()
    private val dpadJobs = HashMap<Int, Job>()
    private var aimActive = false
    private var aimPointerId = 2000
    private var aimX = 0f
    private var aimY = 0f
    /** 待按 144Hz VSYNC 消费的鼠标累计增量（像素），避免每微移都创建/销毁协程。 */
    private var pendingAimDx = 0f
    private var pendingAimDy = 0f
    private var lastAimInputAt = 0L

    private fun sizePx(c: MappingComponent) = if (c.size > 0) c.size else c.type.defaultSizeDp() * density
    private fun cx(c: MappingComponent) = c.x + sizePx(c) / 2
    private fun cy(c: MappingComponent) = c.y + sizePx(c) / 2

    private fun pid(c: MappingComponent) = when (c.type) {
        MappingType.Dpad -> 1000 + c.id
        MappingType.Aim, MappingType.MouseUnlock -> 2000 + c.id
        else -> c.id
    }

    /**
     * A tecla trava/solta o mouse?
     * - Verifica qualquer controle [MappingType.MouseUnlock] ou [MappingType.Aim] que tenha tecla configurada.
     * - Se o perfil não tiver outra tecla de trava configurada, aceita **Ctrl** como padrão
     *   (igual ao Panda Mouse Pro / GG Mouse Pro / BlueStacks).
     */
    fun isLockKey(keyCode: Int, meta: Int): Boolean {
        val unlockControls = mapping.components.filter { it.type == MappingType.MouseUnlock && it.binding.mouse == MouseButton.None && it.binding.keyCode != KeyEvent.KEYCODE_UNKNOWN }
        if (unlockControls.isNotEmpty()) {
            return unlockControls.any { it.binding.matchesKey(keyCode, meta) }
        }
        val aimControls = mapping.components.filter { it.type == MappingType.Aim && it.binding.mouse == MouseButton.None && it.binding.keyCode != KeyEvent.KEYCODE_UNKNOWN }
        if (aimControls.isNotEmpty()) {
            return aimControls.any { it.binding.matchesKey(keyCode, meta) }
        }
        // Fallback padrão: Ctrl sempre trava/destrava o mouse se o usuário não escolheu outra tecla.
        return normalizeKeyCode(keyCode) == KeyEvent.KEYCODE_CTRL_LEFT
    }

    /** O botão do mouse trava/solta o mouse? (Clique esquerdo NUNCA trava/destrava o mouse para não interferir no tiro!) */
    fun isLockButton(button: MouseButton): Boolean =
        button != MouseButton.Left && mapping.components.any { it.type == MappingType.MouseUnlock && it.binding.mouse == button }

    /** Onde o cursor deve aparecer ao destravar (centro do controle "Destravar mouse"), ou null. */
    fun unlockPoint(): Pair<Float, Float>? =
        mapping.components.firstOrNull { it.type == MappingType.MouseUnlock }?.let { cx(it) to cy(it) }

    // ---------- Camadas ----------
    private val _layer = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Camada ligada (0 = nenhuma: só os controles "sempre"). */
    val activeLayer: kotlinx.coroutines.flow.StateFlow<Int> = _layer

    private fun visible(c: MappingComponent) = c.layer == 0 || c.layer == _layer.value

    private fun switchLayer(target: Int) {
        releaseAll()
        _layer.value = if (_layer.value == target) 0 else target
    }

    // ---------- Toque, segurar, toque duplo ----------
    private val keyDownAt = HashMap<Int, Long>()
    private val lastTapAt = HashMap<Int, Long>()
    private val holdJobs = HashMap<Int, Job>()
    private val holding = HashSet<Int>()

    /** 快速单点（25 ms，降低点击延迟）。 */
    private fun quickTap(c: MappingComponent) {
        scope.launch {
            injector.down(pid(c), cx(c), cy(c))
            delay(25)
            injector.up(pid(c))
        }
    }

    private fun triggerDown(c: MappingComponent) {
        when (c.trigger) {
            Trigger.Press -> press(c)
            Trigger.Tap -> keyDownAt[c.id] = android.os.SystemClock.uptimeMillis()
            Trigger.Hold -> {
                holdJobs.remove(c.id)?.cancel()
                holdJobs[c.id] = scope.launch {
                    delay(c.holdMs.toLong().coerceIn(100, 2000))
                    synchronized(this@MappingEngine) { holding.add(c.id); press(c) }
                }
            }
            Trigger.DoubleTap -> {
                val now = android.os.SystemClock.uptimeMillis()
                val last = lastTapAt[c.id] ?: 0L
                if (now - last < 250) {
                    lastTapAt.remove(c.id)
                    quickTap(c)
                } else {
                    lastTapAt[c.id] = now
                }
            }
        }
    }

    private fun triggerUp(c: MappingComponent) {
        when (c.trigger) {
            Trigger.Press -> release(c)
            Trigger.Tap -> {
                val at = keyDownAt.remove(c.id) ?: return
                if (android.os.SystemClock.uptimeMillis() - at < c.holdMs) quickTap(c)
            }
            Trigger.Hold -> {
                holdJobs.remove(c.id)?.cancel()
                if (holding.remove(c.id)) release(c)
            }
            Trigger.DoubleTap -> Unit
        }
    }

    // ---------- 滚轮与防误触冷却 ----------
    private val cycleIndex = HashMap<Int, Int>()
    private val lastWheelAt = HashMap<Int, Long>()

    private fun effectiveWheelCooldown(c: MappingComponent, dir: Int): Long =
        if (c.wheelCooldownMs >= 0) c.wheelCooldownMs.toLong()
        else if (dir < 0) DEFAULT_WHEEL_DOWN_COOLDOWN_MS else 0L

    /** 鼠标滚轮：+1 = 向上滚，-1 = 向下滚（支持独立防连滚冷却，滚轮↓默认 1000ms）。 */
    @Synchronized
    fun onWheel(dir: Int) {
        if (dir == 0) return
        val now = android.os.SystemClock.uptimeMillis()
        val button = if (dir > 0) MouseButton.WheelUp else MouseButton.WheelDown
        mapping.components.filter { visible(it) && it.binding.mouse == button && it.type in TAP_TYPES }.forEach { c ->
            val cd = effectiveWheelCooldown(c, dir)
            val last = lastWheelAt[c.id] ?: 0L
            if (cd > 0 && now - last < cd) return@forEach
            lastWheelAt[c.id] = now
            quickTap(c)
        }
        mapping.components.filter { visible(it) && it.type == MappingType.WheelCycle && it.cycleIds.isNotEmpty() }.forEach { cyc ->
            val cd = effectiveWheelCooldown(cyc, dir)
            val last = lastWheelAt[cyc.id] ?: 0L
            if (cd > 0 && now - last < cd) return@forEach
            val targets = cyc.cycleIds.mapNotNull { mapping[it] }
            if (targets.isEmpty()) return@forEach
            lastWheelAt[cyc.id] = now
            val cur = cycleIndex[cyc.id]
            val next = if (cur == null) (if (dir > 0) 0 else targets.size - 1) else Math.floorMod(cur + dir, targets.size)
            cycleIndex[cyc.id] = next
            quickTap(targets[next])
        }
    }

    /** Tecla do teclado. Devolve true se a tecla é usada pelo perfil. */
    @Synchronized
    fun onKey(keyCode: Int, meta: Int, down: Boolean, repeat: Boolean): Boolean {
        val norm = normalizeKeyCode(keyCode)
        if (down) {
            if (repeat) return activeByKey.containsKey(norm) || dpadUses(keyCode, meta)
            // 如果之前因状态重置导致旧映射残留，先去重，确保重新按下一定生效
            if (activeByKey.containsKey(norm)) return true
            var used = false
            mapping.components.filter { visible(it) }.forEach { c ->
                when (c.type) {
                    MappingType.Button, MappingType.RepeatTap, MappingType.FireButton ->
                        if (c.binding.matchesKey(keyCode, meta)) {
                            used = true
                            triggerDown(c)
                            activeByKey.getOrPut(norm) { mutableListOf() }.add(c.id)
                        }
                    MappingType.LayerSwitch ->
                        if (c.binding.matchesKey(keyCode, meta)) {
                            switchLayer(c.targetLayer)
                            return true
                        }
                    MappingType.WheelCycle -> Unit
                    MappingType.Dpad -> c.dpad.all().forEachIndexed { dir, b ->
                        if (b.matchesKey(keyCode, meta)) {
                            used = true
                            dpadAxes.getOrPut(c.id) { DpadAxes() }.press(dir)
                            activeByKey.getOrPut(norm) { mutableListOf() }.add(-(c.id * 10 + dir) - 1)
                            updateDpad(c)
                        }
                    }
                    MappingType.Aim, MappingType.MouseUnlock -> Unit
                }
            }
            return used
        }
        val ids = activeByKey.remove(norm) ?: return false
        ids.forEach { token ->
            if (token >= 0) mapping[token]?.let { triggerUp(it) }
            else {
                val v = -(token + 1)
                val id = v / 10
                val dir = v % 10
                dpadAxes[id]?.release(dir)
                mapping[id]?.let { updateDpad(it) }
            }
        }
        return true
    }

    private fun dpadUses(keyCode: Int, meta: Int) =
        mapping.components.any { it.type == MappingType.Dpad && it.dpad.all().any { b -> b.matchesKey(keyCode, meta) } }

    /** Botão do mouse (com o mouse travado). */
    @Synchronized
    fun onMouseButton(button: MouseButton, down: Boolean) {
        if (down) {
            val matched = mapping.components.filter { visible(it) && it.binding.mouse == button && it.type in TAP_TYPES }
            val targets = if (matched.isNotEmpty()) matched
            else if (button == MouseButton.Left) mapping.components.filter { it.type == MappingType.FireButton }
            else emptyList()
            targets.forEach { c -> press(c); activeByMouse.getOrPut(button) { mutableListOf() }.add(c.id) }
        } else {
            activeByMouse.remove(button)?.forEach { id -> mapping[id]?.let { release(it) } }
        }
    }

    private fun press(c: MappingComponent) {
        if (c.type == MappingType.RepeatTap || (c.type == MappingType.FireButton && c.rapidFire)) startRepeat(c)
        else injector.down(pid(c), cx(c), cy(c))
    }

    private fun release(c: MappingComponent) {
        repeatJobs.remove(c.id)?.cancel()
        injector.up(pid(c))
    }

    private fun startRepeat(c: MappingComponent) {
        repeatJobs.remove(c.id)?.cancel()
        repeatJobs[c.id] = scope.launch {
            val half = (c.intervalMs.coerceIn(24, 1000) / 2L).coerceAtLeast(12)
            while (isActive) {
                injector.down(pid(c), cx(c), cy(c))
                delay(half)
                injector.up(pid(c))
                delay(half)
            }
        }
    }

    private fun updateDpad(c: MappingComponent) {
        val axes = dpadAxes[c.id]
        val dx = axes?.dx(c.lastInputPriority) ?: 0f
        val dy = axes?.dy(c.lastInputPriority) ?: 0f
        val id = pid(c)
        if (dx == 0f && dy == 0f) {
            dpadJobs.remove(c.id)?.cancel()
            dpadDownAt.remove(c.id)
            if (dpadDown.remove(c.id)) injector.up(id)
            return
        }
        val len = hypot(dx, dy)
        val centerX = cx(c)
        val centerY = cy(c)
        val reach = sizePx(c) / 2f * c.sensitivity.coerceIn(0.3f, 1f)
        val targetX = centerX + dx / len * reach
        val targetY = centerY + dy / len * reach
        val now = android.os.SystemClock.uptimeMillis()
        if (dpadDown.add(c.id)) {
            // 两段极速拉出（8ms 到 55% 行程，16ms 到 100% 满速）：
            // 高刷屏 8ms 即起步；60fps 或虚幻引擎动态摇杆（无畏契约手游）即便首帧合并，第二帧仍有 45% 半径拖拽确保 100% 响应。
            dpadDownAt[c.id] = now
            dpadJobs.remove(c.id)?.cancel()
            injector.down(id, centerX, centerY)
            val midX = centerX + dx / len * (reach * 0.55f)
            val midY = centerY + dy / len * (reach * 0.55f)
            dpadJobs[c.id] = scope.launch {
                delay(8)
                synchronized(this@MappingEngine) {
                    if (c.id !in dpadDown) return@launch
                    injector.move(id, midX, midY)
                }
                delay(8)
                synchronized(this@MappingEngine) {
                    if (c.id !in dpadDown) return@launch
                    injector.move(id, targetX, targetY)
                }
            }
        } else {
            // 已按住期间换向：立刻移动到新方向；若距落指不足 18ms，补发一次确保动态摇杆不吞斜向起手
            dpadJobs.remove(c.id)?.cancel()
            injector.move(id, targetX, targetY)
            val elapsed = now - (dpadDownAt[c.id] ?: 0L)
            if (elapsed in 0..18) {
                dpadJobs[c.id] = scope.launch {
                    delay(18 - elapsed)
                    synchronized(this@MappingEngine) {
                        if (c.id !in dpadDown) return@launch
                        val cur = dpadAxes[c.id] ?: return@launch
                        val cdx = cur.dx(c.lastInputPriority)
                        val cdy = cur.dy(c.lastInputPriority)
                        if (cdx != 0f || cdy != 0f) {
                            val clen = hypot(cdx, cdy)
                            injector.move(id, centerX + cdx / clen * reach, centerY + cdy / clen * reach)
                        }
                    }
                }
            }
        }
    }

    /**
     * 接收锁定鼠标的相对位移：零协程分配直接累计，由 144Hz VSYNC 节拍（[onAimFrame]）平滑推送；
     * 若用户关闭「视角平滑」，则立即零延迟直出。
     */
    @Synchronized
    fun onMouseMove(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        pendingAimDx += dx
        pendingAimDy += dy
        lastAimInputAt = android.os.SystemClock.uptimeMillis()
        if (!settings.smoothAim) {
            val sendDx = pendingAimDx
            val sendDy = pendingAimDy
            pendingAimDx = 0f
            pendingAimDy = 0f
            applyAimDelta(sendDx, sendDy)
        }
    }

    /**
     * 由 OverlayService 的 Choreographer 按屏幕最高刷新率（如 144Hz / 每 6.9ms）调用：
     * - 开启「视角平滑」时，将 90~125Hz 蓝牙鼠标的增量按自适应比例平滑分摊到相邻 144Hz 帧中，消除隔帧停顿；
     * - 同时以零分配方式检测静止超时自动抬手。
     */
    @Synchronized
    fun onAimFrame() {
        val now = android.os.SystemClock.uptimeMillis()
        val adx = abs(pendingAimDx)
        val ady = abs(pendingAimDy)
        if (adx > 0.01f || ady > 0.01f) {
            val mag = hypot(pendingAimDx, pendingAimDy)
            val stepDx: Float
            val stepDy: Float
            if (!settings.smoothAim || mag < 1.0f) {
                stepDx = pendingAimDx
                stepDy = pendingAimDy
                pendingAimDx = 0f
                pendingAimDy = 0f
            } else {
                // 常规拉枪取 0.56（将 90~125Hz 蓝牙包平滑铺满 144Hz 帧）；大幅甩枪提速到 0.70 保持跟手不拖泥带水
                val alpha = if (mag > 90f) 0.70f else 0.56f
                stepDx = pendingAimDx * alpha
                stepDy = pendingAimDy * alpha
                pendingAimDx -= stepDx
                pendingAimDy -= stepDy
            }
            applyAimDelta(stepDx, stepDy)
        } else {
            pendingAimDx = 0f
            pendingAimDy = 0f
            if (aimActive) {
                val aim = mapping.components.firstOrNull { it.type == MappingType.Aim }
                    ?: mapping.components.firstOrNull { it.type == MappingType.MouseUnlock }
                if (aim?.releaseIdle != false && now - lastAimInputAt >= AIM_IDLE_MS) {
                    releaseAim()
                }
            }
        }
    }

    private fun applyAimDelta(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        val aim = mapping.components.firstOrNull { it.type == MappingType.Aim }
            ?: mapping.components.firstOrNull { it.type == MappingType.MouseUnlock }
        val rawCenterX = aim?.let { cx(it) } ?: (screenWidth * 0.68f)
        val rawCenterY = aim?.let { cy(it) } ?: (screenHeight * 0.45f)
        val centerX = rawCenterX.coerceIn(screenWidth * 0.35f, screenWidth * 0.85f)
        val centerY = rawCenterY.coerceIn(screenHeight * 0.20f, screenHeight * 0.78f)
        val id = aim?.let { pid(it) } ?: 2000
        val sensX = (aim?.sensitivity ?: 1.2f) * settings.mouseSensitivity
        val sensY = (aim?.sensitivityY ?: 1.2f) * settings.mouseSensitivity

        val maxRadius = max(aim?.let { sizePx(it) } ?: 0f, 300f * density)
        val margin = 56f * density
        val minX = (screenWidth * 0.28f).coerceAtLeast(margin)
        val maxX = (screenWidth - margin).coerceAtLeast(minX + 200f)
        val minY = margin
        val maxY = (screenHeight - margin).coerceAtLeast(minY + 200f)

        if (!aimActive) {
            aimPointerId = id
            aimX = centerX.coerceIn(minX, maxX)
            aimY = centerY.coerceAtLeast(minY).coerceAtMost(maxY)
            injector.down(id, aimX, aimY)
            aimActive = true
        }

        val totalDx = dx * sensX
        val totalDy = dy * sensY
        // 单帧仅做 1 次干净的 MOVE 注入（仅极大甩枪超过 120dp 时拆步），确保每个 VSYNC 帧时间戳唯一且不拥塞 IPC
        val steps = (max(abs(totalDx), abs(totalDy)) / (120f * density)).roundToInt().coerceIn(1, 3)
        val stepX = totalDx / steps
        val stepY = totalDy / steps

        repeat(steps) {
            aimX += stepX
            aimY += stepY
            injector.move(id, aimX.coerceIn(minX, maxX), aimY.coerceIn(minY, maxY))

            val outOfBounds = hypot(aimX - centerX, aimY - centerY) > maxRadius ||
                aimX <= minX || aimX >= maxX || aimY <= minY || aimY >= maxY
            if (outOfBounds) {
                injector.up(id)
                aimX = centerX.coerceIn(minX, maxX)
                aimY = centerY.coerceIn(minY, maxY)
                injector.down(id, aimX, aimY)
            }
        }
    }

    @Synchronized
    private fun releaseAim() {
        if (!aimActive) return
        injector.up(aimPointerId)
        aimActive = false
        pendingAimDx = 0f
        pendingAimDy = 0f
    }

    /** Solta tudo (ao travar/destravar, perder o foco ou trocar de perfil). */
    @Synchronized
    fun releaseAll() {
        repeatJobs.values.forEach { it.cancel() }
        repeatJobs.clear()
        holdJobs.values.forEach { it.cancel() }
        holdJobs.clear()
        holding.clear()
        keyDownAt.clear()
        activeByKey.clear()
        activeByMouse.clear()
        dpadJobs.values.forEach { it.cancel() }
        dpadJobs.clear()
        dpadAxes.clear()
        dpadDownAt.clear()
        dpadDown.clear()
        if (aimActive) injector.up(aimPointerId)
        aimActive = false
        pendingAimDx = 0f
        pendingAimDy = 0f
        injector.releaseAll()
    }

    /** Há algum controle que usa botões do mouse? */
    fun usesMouseButtons(): Boolean = mapping.components.any { it.binding.mouse != MouseButton.None }

    private companion object {
        const val AIM_IDLE_MS = 650L
        const val DEFAULT_WHEEL_DOWN_COOLDOWN_MS = 1000L
        val TAP_TYPES = setOf(MappingType.Button, MappingType.RepeatTap, MappingType.FireButton)
    }
}
