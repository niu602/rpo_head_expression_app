/*
 * SPDX-FileCopyrightText: 2026 Roboparty Camp
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.roboparty.rpoexpression.expression

import android.util.Log
import androidx.compose.ui.graphics.Color
import com.roboparty.rpoexpression.RpoExpressionApp
import com.roboparty.rpoexpression.animation.MicroAnimationLayer
import com.roboparty.rpoexpression.audio.TtsManager
import com.roboparty.rpoexpression.config.ConfigManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.random.Random
import com.roboparty.rpoexpression.llm.LlmManager
import com.roboparty.rpoexpression.util.PersonaRegistry
/**
 * 表情管理器 - 核心状态机
 * 纯眼部表情系统，负责表情切换、自动眨眼、状态管理
 */
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 表情请求来源，用于优先级仲裁
 * - LLM 情绪驱动：最高优先级（force 可抢占任何触摸表情）
 * - 系统状态（电量/通信/OTA）：最高优先级
 * - 语音交互（ASR/LLM思考/TTS说话）：高优先级
 * - 触摸交互（点脸/点脸颊）：低优先级，不抢占 LLM 情绪
 */
enum class ExpressionSource(val weight: Int) {
    TOUCH(0),           // 触摸交互（最低）
    VOICE(1),            // 语音交互（ASR/TTS/LLM）
    LLM_EMOTION(2),      // LLM 情绪驱动
    SYSTEM(3),           // 系统状态（电量/通信/OTA，最高）
}

class ExpressionManager private constructor() {

    companion object {
        private const val TAG = "ExpressionManager"
        private const val TRANSITION_DURATION = 600L
        private const val DEBOUNCE_INTERVAL = 100L

        @Volatile
        private var instance: ExpressionManager? = null

        fun getInstance(): ExpressionManager {
            return instance ?: synchronized(this) {
                instance ?: ExpressionManager().also { instance = it }
            }
        }
    }

    // 上次表情切换时间，用于防抖
    private var lastSwitchTime = 0L

    // 当前渲染风格（默认形状男款）
    private var currentStyle = ExpressionStyle.SHAPE_MALE
    private var isGenderSwitching = false
    private var genderSwitchOverlay = EyeParameters()

    // 风格变更回调列表
    private val styleChangeCallbacks = mutableListOf<(ExpressionStyle) -> Unit>()
    // 电源状态回调
    private val powerStateCallbacks = mutableListOf<(Boolean) -> Unit>()
    // 表情变化回调（用于联动头部电机等外部模块）
    private val expressionChangeCallbacks = mutableListOf<(ExpressionType) -> Unit>()
    private var isPoweredOff = false
    private var powerOffOverlay = EyeParameters()
    private var longPressOverlay = EyeParameters()

    // 眨眼相关
    private var blinkJob: Job? = null
    private var isBlinking = false
    internal var blinkProgress = 0f
    internal var microPupilOffsetX = 0f
    internal var microPupilOffsetY = 0f
    internal var tempPupilOffsetY = 0f
    internal var smoothedPupilX = 0f
    internal var smoothedPupilY = 0f
    internal var distancePupilScale = 1f

    // ==================== 眼内特效状态 ====================
    private val _currentEffect = MutableStateFlow(EyeEffectType.NONE)
    val currentEffect: StateFlow<EyeEffectType> = _currentEffect.asStateFlow()
    private var effectFallbackJob: Job? = null
    // Demo演示模式
    private var demoJob: Job? = null
    private var isDemoRunning = false

    // ==================== 光晕颜色状态 ====================
    /**
     * 当前光晕颜色（全局）
     * 支持热更新：ConfigManager 更新后，渲染器在下一帧自动应用新颜色
     * 男款默认冰蓝色，女款默认粉紫色
     */
    private val _currentGlowColor = MutableStateFlow(Color(0xFFCE93D8)) // 默认女款粉紫色
    val currentGlowColor: StateFlow<Color> = _currentGlowColor.asStateFlow()

    /**
     * 设置光晕颜色
     * @param color 新的光晕颜色
     */
    fun setGlowColor(color: Color) {
        _currentGlowColor.value = color
        Log.d(TAG, "Glow color updated: $color")
    }

    /**
     * 获取当前光晕颜色（同步读取，用于渲染循环）
     */
    fun getGlowColor(): Color = _currentGlowColor.value

    // 自动回退
    private var autoFallbackJob: Job? = null

    // 当前全局表情强度 0-100
    private var currentIntensity = 100

    // 表情状态流
    private val _expressionState = MutableStateFlow(
        ExpressionState(
            type = ExpressionType.IDLE,
            style = currentStyle
        )
    )
    val expressionState: StateFlow<ExpressionState> = _expressionState.asStateFlow()

    // ==================== 表情渲染模式 ====================
    private val _currentMode = MutableStateFlow(ExpressionMode.TRADITIONAL)
    val currentMode: StateFlow<ExpressionMode> = _currentMode.asStateFlow()

    // 眼内特效状态

    enum class IdleBatteryState {
        NORMAL, LOW_BATTERY, CHARGING
    }

    private var idleBatteryState = IdleBatteryState.NORMAL

    fun getIdleBatteryState(): IdleBatteryState = idleBatteryState

    // 管理器运行状态
    private val isRunning = AtomicBoolean(false)
    private var managerJob: Job? = null
    internal val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // 瞳孔偏移（低通滤波后的最终值，每帧渲染读取）
    @Volatile var pupilOffsetX = 0f
    @Volatile var pupilOffsetY = 0f
    // 瞳孔目标值（原始输入，低通滤波源）
    private var pupilTargetX = 0f
    private var pupilTargetY = 0f

    // ========== 微扫视（活感） ==========
    // 当前扫视偏移（保持到下一次更新），叠加在瞳孔目标上经指数插值平滑
    // 睡眠/待机时禁用（置零）
    @Volatile private var saccadeOffsetX = 0f
    @Volatile private var saccadeOffsetY = 0f
    // 下次扫视生成时间(ms)
    @Volatile private var nextSaccadeTimeMs = 0L

    // ========== 帧计时 ==========
    // 状态更新循环上一帧时间(ms)，用于计算真实帧间隔dt（帧率无关插值）
    @Volatile private var lastFrameTimeMs = 0L
    
    internal var touchPupilOffsetX = 0f
    internal var touchPupilOffsetY = 0f

    // 视觉跟踪激活标志（由 VisionManager 设置）
    // 为 true 时待机微动作暂停，瞳孔完全受视觉跟踪控制
    @Volatile var visionTrackingActive = false
        private set

    fun setVisionTrackingActive(active: Boolean) {
        visionTrackingActive = active
    }

    enum class BlinkType {
        NORMAL, FAST, DOUBLE
    }
    fun setIdleBatteryState(state: IdleBatteryState) {
        idleBatteryState = state
    }

    fun start() {
        if (isRunning.get()) return
        isRunning.set(true)
        startStateUpdateLoop()
        startAutoBlink()
        startIdleMicroMotion()
        Log.i(TAG, "ExpressionManager started")
    }

    fun stop() {
        if (!isRunning.get()) return
        isRunning.set(false)
        managerJob?.cancel()
        blinkJob?.cancel()
        autoFallbackJob?.cancel()
        effectFallbackJob?.cancel()
        demoJob?.cancel()
        isDemoRunning = false
        MicroAnimationLayer.getInstance().stop()
        Log.i(TAG, "ExpressionManager stopped")
    }

    fun getCurrentStyle(): ExpressionStyle = currentStyle
    fun isPoweredOff(): Boolean = isPoweredOff
    fun isGenderSwitching(): Boolean = isGenderSwitching

    /**
     * 获取当前渲染模式
     */
    fun getCurrentMode(): ExpressionMode = _currentMode.value

    /**
     * 切换渲染模式（传统眼部 / 能量面部）
     * 线程安全：通过 StateFlow 原子更新，UI 层通过 collectAsState 自动响应
     */
    fun setMode(mode: ExpressionMode) {
        if (_currentMode.value == mode) return
        _currentMode.value = mode
        Log.i(TAG, "Expression mode switched to: $mode")
    }

    /**
     * 快捷切换：传统 ↔ 能量
     */
    fun toggleMode() {
        val newMode = if (_currentMode.value == ExpressionMode.TRADITIONAL) {
            ExpressionMode.ENERGY
        } else {
            ExpressionMode.TRADITIONAL
        }
        setMode(newMode)
    }

    fun getBlinkOverlay(): EyeParameters = EyeParameters(eyelidOpenness = 1f - blinkProgress, blinkProgress = blinkProgress)
    fun getGenderSwitchOverlay(): EyeParameters = genderSwitchOverlay
    fun getLongPressOverlay(): EyeParameters = longPressOverlay
    fun getPowerOffOverlay(): EyeParameters = powerOffOverlay

    fun addStyleChangeCallback(callback: (ExpressionStyle) -> Unit) {
        styleChangeCallbacks.add(callback)
    }

    fun addPowerStateCallback(callback: (Boolean) -> Unit) {
        powerStateCallbacks.add(callback)
    }

    /**
     * 注册表情变化回调
     * 用于联动头部电机、外部设备等模块
     * @param callback 回调参数为新的表情类型
     */
    fun addExpressionChangeCallback(callback: (ExpressionType) -> Unit) {
        expressionChangeCallbacks.add(callback)
    }

    /**
     * 统一风格切换入口
     *
     * 解决问题：
     * 1. setStyle() 与 toggleGender() 两条路径行为不一致
     * 2. 联动逻辑分散，导致 TTS 音色被切两次
     * 3. 重复调用行为不一致（一个幂等，一个不检查）
     *
     * 所有风格切换最终都汇聚到这个方法，确保：
     * - 幂等检查统一
     * - 动画/瞬切策略统一
     * - 联动回调只触发一次
     *
     * @param target 目标风格
     * @param animated 是否使用过渡动画
     * @param force 是否强制切换（即使当前风格相同也重新触发）
     */
    fun switchStyle(target: ExpressionStyle, animated: Boolean, force: Boolean = false) {
        // 1. 幂等检查：若当前风格已相同且不强制，直接返回
        if (currentStyle == target && !force) {
            Log.d(TAG, "switchStyle: already $target, skip")
            return
        }

        // 2. 防重入：如果正在动画切换中，且不强制，直接返回
        if (isGenderSwitching && !force) {
            Log.w(TAG, "switchStyle: switch in progress, skip")
            return
        }

        Log.i(TAG, "switchStyle: $currentStyle → $target, animated=$animated, force=$force")

        // 3. 策略分支
        if (animated) {
            startAnimatedSwitch(target)
        } else {
            doInstantSwitch(target)
        }
    }

    /**
     * 直接设置风格（用于冷启动恢复）
     * 与 switchStyle 的区别：
     * - 跳过幂等检查，强制设置
     * 无动画，直接瞬切
     * 不触发 styleChangeCallbacks（避免不必要的联动）
     * 不做防重入检查
     * 专门用于冷启动或底层状态修复
     *
     * @param target 目标风格
     */
    fun setStyleDirectly(target: ExpressionStyle) {
        currentStyle = target
        _expressionState.value = _expressionState.value.copy(style = target)

        // 同步设置对应风格的默认光晕颜色
        // 虽然不触发回调，但光晕颜色作为风格的一部分，需要同步设置
        val defaultGlowColor = getDefaultGlowColor(target)
        _currentGlowColor.value = defaultGlowColor

        Log.d(TAG, "Style directly set to: $target (cold start restore), glow color: $defaultGlowColor")
    }

    /**
     * 瞬切：立即更新状态，触发回调
     */
    private fun doInstantSwitch(target: ExpressionStyle) {
        currentStyle = target
        _expressionState.value = _expressionState.value.copy(style = target)

        // 触发风格变化回调（唯一的联动点）
        // 所有联动逻辑（LLM 人格、TTS 音色、持久化等）都在回调中统一处理
        notifyStyleChanged(target)
    }

    /**
     * 动画切换：三段式动画序列
     * 收缩 → 中间切换 → 展开 → 高光闪烁
     */
    private fun startAnimatedSwitch(target: ExpressionStyle) {
        if (isPoweredOff) return
        isGenderSwitching = true
        autoFallbackJob?.cancel()
        blinkJob?.cancel()

        scope.launch {
            try {
                // 阶段1：收缩
                val shrinkDuration = 200L
                val start = System.currentTimeMillis()
                var elapsed = 0L
                while (elapsed < shrinkDuration && isActive) {
                    val t = (elapsed.toFloat() / shrinkDuration).coerceIn(0f, 1f)
                    val p = t * t
                    genderSwitchOverlay = EyeParameters(
                        eyelidOpenness = 1f - p,
                        eyeHeightRatio = 0.7f - 0.6f * p,
                        pupilSize = 0.6f - 0.5f * p,
                        glowIntensity = 0.3f - 0.3f * p
                    )
                    delay(16L)
                    elapsed = System.currentTimeMillis() - start
                }

                // 中间：切换风格（在闭眼状态下切换，避免突兀）
                currentStyle = target
                _expressionState.value = _expressionState.value.copy(style = target)

                // 触发风格变化回调（唯一的联动点）
                // 所有联动逻辑（LLM 人格、TTS 音色、持久化等）都在回调中统一处理
                notifyStyleChanged(target)

                delay(100L)

                // 阶段3：展开（弹性回弹效果）
                val expandDuration = 250L
                val expandStart = System.currentTimeMillis()
                elapsed = 0L
                val s = 1.70158f
                while (elapsed < expandDuration && isActive) {
                    val t = (elapsed.toFloat() / expandDuration).coerceIn(0f, 1f)
                    val p = 1f + (s + 1f) * (t - 1f) * (t - 1f) * (t - 1f) + s * (t - 1f) * (t - 1f)
                    genderSwitchOverlay = EyeParameters(
                        eyelidOpenness = p.coerceIn(0f, 1f),
                        eyeHeightRatio = 0.1f + 0.6f * p,
                        pupilSize = 0.1f + 0.5f * p,
                        glowIntensity = 0.3f * p
                    )
                    delay(16L)
                    elapsed = System.currentTimeMillis() - expandStart
                }

                // 阶段4：高光闪烁
                val blinkDuration = 150L
                val blinkStart = System.currentTimeMillis()
                elapsed = 0L
                while (elapsed < blinkDuration && isActive) {
                    val t = (elapsed.toFloat() / blinkDuration).coerceIn(0f, 1f)
                    val p = kotlin.math.sin(t * Math.PI.toFloat())
                    genderSwitchOverlay = EyeParameters(
                        glowIntensity = 0.3f + 0.5f * p,
                        glowBlink = p > 0.5f
                    )
                    delay(16L)
                    elapsed = System.currentTimeMillis() - blinkStart
                }

                genderSwitchOverlay = EyeParameters()
                isGenderSwitching = false
                startAutoBlink()

                Log.i(TAG, "Animated switch complete: $target")
            } catch (e: Exception) {
                Log.e(TAG, "Animated switch failed", e)
                genderSwitchOverlay = EyeParameters()
                isGenderSwitching = false
                startAutoBlink()
            }
        }
    }

    /**
     * 通知风格变化（统一的回调触发点）
     * 所有联动逻辑（LLM 人格、TTS 音色、持久化、光晕颜色等）都在回调中统一处理
     */
    private fun notifyStyleChanged(style: ExpressionStyle) {
        // 设置对应风格的默认光晕颜色
        val defaultGlowColor = getDefaultGlowColor(style)
        _currentGlowColor.value = defaultGlowColor
        Log.d(TAG, "Style changed to $style, glow color updated to $defaultGlowColor")

        styleChangeCallbacks.forEach { callback ->
            try {
                callback(style)
            } catch (e: Exception) {
                Log.e(TAG, "Style change callback failed", e)
            }
        }
    }

    /**
     * 根据风格获取默认的光晕颜色
     * @param style 表情风格
     * @return 对应的默认光晕颜色
     */
    private fun getDefaultGlowColor(style: ExpressionStyle): Color {
        return when (style) {
            ExpressionStyle.MALE -> Color(0xFF4FC3F7)    // 男款：冰蓝色
            ExpressionStyle.FEMALE -> Color(0xFFCE93D8)  // 女款：粉紫色
            ExpressionStyle.SHAPE_MALE -> Color(0xFFE0E0E0) // 形状男款：浅灰白（黑白风）
            ExpressionStyle.SHAPE_FEMALE -> Color(0xFFF5F5F5) // 形状女款：亮白色（黑白风）
        }
    }

    /**
     * 设置眼内特效（瞳孔区域特效）
     * @param effect 特效类型
     * @param duration 持续时长，null表示持续直到被清除
    **/
    fun setStyle(style: ExpressionStyle) {
        // 降级为辅助方法，调用统一入口
        switchStyle(style, animated = false)
    }

    private fun syncPersonaAndVoice(style: ExpressionStyle) {
        try {
            val context = RpoExpressionApp.instance
            // 从 PersonaRegistry 反向查找人格配置
            val config = PersonaRegistry.getByStyle(style)
            if (config != null) {
                // 1. 切换 TTS 音色
                TtsManager.getInstance(context).applyVoiceStyle(style)

                // 2. 切换 LLM 人格
                LlmManager.getInstance(context).setPersona(config.persona)

                Log.i(TAG, "Persona and voice synced with style: $style -> ${config.persona}")
            } else {
                Log.w(TAG, "No persona config found for style: $style, skip sync")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync persona/voice", e)
        }
    }

    fun setLongPressProgress(progress: Float) {
        if (isPoweredOff) {
            powerOffOverlay = EyeParameters(
                eyelidOpenness = progress,
                eyeHeightRatio = progress * 0.7f,
                pupilSize = progress * 0.6f
            )
            return
        }
        longPressOverlay = EyeParameters(
            eyelidOpenness = 1f - progress * 0.3f,
            pupilSize = 1f - progress * 0.4f
        )
    }

    fun clearLongPressProgress() {
        longPressOverlay = EyeParameters()
    }
    fun setPupilOffset(x: Float, y: Float) {
        // 仅设置目标值，实际帧率无关指数插值在 updatePupilSmoothing() 中每帧执行一次
        // 避免同一帧多次调用导致插值系数叠加（VisionManager + MainActivity 回调重复调用）
        pupilTargetX = x.coerceIn(-1f, 1f)
        pupilTargetY = y.coerceIn(-1f, 1f)
    }

    /**
     * 每帧调用一次的帧率无关指数插值，将 pupilOffset 平滑逼近（瞳孔目标 + 微扫视偏移）
     * 由状态更新循环统一调用，确保每帧只滤波一次
     *
     * 平滑公式：alpha = 1 - exp(-dt * k)
     * - dt：真实帧间隔(秒)，clamp 到 [0, maxDtMs/1000]，帧率无关
     * - k：插值速度系数（默认14，参考 orbot robot_face.dart:216）
     * dt=0 时 alpha=0，瞳孔保持不动，避免同帧重复插值
     *
     * 微扫视：saccadeOffset 叠加在瞳孔目标上一起插值，避免单独一层平滑造成双重拖尾；
     * 睡眠/待机（IDLE/SLEEPY）时扫视偏移自动置零，不叠加。
     */
    internal fun updatePupilSmoothing(dtMs: Long) {
        val config = ConfigManager.getInstance().config.value.pupilSmoothing
        // dt 转秒并 clamp 到 [0, maxDtMs]，防掉帧/卡顿导致插值跳变
        val dt = (dtMs.toFloat() / 1000f).coerceIn(0f, config.pupilSmoothingMaxDtMs / 1000f)
        val alpha = 1f - exp(-dt * config.pupilSmoothingK)

        // 微扫视：睡眠/待机时禁用，不叠加扫视偏移
        val animConfig = ConfigManager.getInstance().config.value.animation
        val currentType = _expressionState.value.type
        val saccadeEnabled = animConfig.microSaccadeEnabled &&
            currentType != ExpressionType.IDLE && currentType != ExpressionType.SLEEPY
        val targetX = pupilTargetX + (if (saccadeEnabled) saccadeOffsetX else 0f)
        val targetY = pupilTargetY + (if (saccadeEnabled) saccadeOffsetY else 0f)

        pupilOffsetX += (targetX - pupilOffsetX) * alpha
        pupilOffsetY += (targetY - pupilOffsetY) * alpha
    }
    fun setPupilScale(scale: Float) {
        distancePupilScale = scale.coerceIn(0.5f, 1.2f)
    }

    fun setDistancePupilScale(scale: Float) {
        setPupilScale(scale)
    }
    fun setTouchPupilOffset(x: Float, y: Float) {
        touchPupilOffsetX = x.coerceIn(-1f, 1f)
        touchPupilOffsetY = y.coerceIn(-1f, 1f)
    }
    fun updateSmoothedPupilX(target: Float): Float {
        smoothedPupilX += (target - smoothedPupilX) * 0.2f
        return smoothedPupilX
    }

    fun updateSmoothedPupilY(target: Float): Float {
        smoothedPupilY += (target - smoothedPupilY) * 0.2f
        return smoothedPupilY
    }

    fun wakeFromSleep() {
        resetSleepState()
        startIdleMicroMotion()
        requestExpression(ExpressionType.IDLE, force = true)
    }

    fun enterSleepWithDream() {
        requestExpression(ExpressionType.SLEEPING, force = true)
        startSleepCycle()
    }

    /**
     * 切换男女风格（带动画过渡）
     *
     * 降级为辅助方法，仅计算目标风格并调用统一入口 switchStyle()
     * 动画逻辑已统一到 startAnimatedSwitch() 中
     */
    fun toggleGender() {
        val target = if (currentStyle == ExpressionStyle.MALE) {
            ExpressionStyle.FEMALE
        } else {
            ExpressionStyle.MALE
        }
        switchStyle(target, animated = true)
    }

    fun powerOff() {
        if (isPoweredOff) return
        val brightnessManager = RpoExpressionApp.instance.brightnessManager
        scope.launch {
            // 眼睛闭合动画 800ms
            val duration = 800L
            val start = System.currentTimeMillis()
            var elapsed = 0L
            while (elapsed < duration && isActive) {
                val t = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                val p = t * t
                powerOffOverlay = EyeParameters(
                    eyelidOpenness = 1f - p,
                    eyeHeightRatio = 0.7f - 0.7f * p,
                    pupilSize = 0.6f - 0.6f * p,
                    glowIntensity = 0.3f - 0.3f * p
                )
                delay(16L)
                elapsed = System.currentTimeMillis() - start
            }
            // 亮度动画
            brightnessManager.animateToPowerOff(800L) {
                isPoweredOff = true
                autoFallbackJob?.cancel()
                blinkJob?.cancel()
                powerStateCallbacks.forEach { it(true) }
                Log.i(TAG, "Power off complete")
            }
        }
    }

    fun powerOn() {
        if (!isPoweredOff) return
        val brightnessManager = RpoExpressionApp.instance.brightnessManager
        isPoweredOff = false
        powerStateCallbacks.forEach { it(false) }
        scope.launch {
            // 眼睛睁开动画 600ms
            val duration = 600L
            val start = System.currentTimeMillis()
            var elapsed = 0L
            while (elapsed < duration && isActive) {
                val t = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                val s = 1.70158f
                val p = 1f + (s + 1f) * (t - 1f) * (t - 1f) * (t - 1f) + s * (t - 1f) * (t - 1f)
                powerOffOverlay = EyeParameters(
                    eyelidOpenness = p.coerceIn(0f, 1f),
                    eyeHeightRatio = 0.7f * p,
                    pupilSize = 0.6f * p,
                    glowIntensity = 0.3f * p
                )
                delay(16L)
                elapsed = System.currentTimeMillis() - start
            }
            powerOffOverlay = EyeParameters()
            // 亮度恢复动画
            brightnessManager.animateToPowerOn(600L) {
                startAutoBlink()
                performBlinkInternal(BlinkType.NORMAL)
                Log.i(TAG, "Power on complete")
            }
        }
    }

    fun performBlink(type: BlinkType = BlinkType.NORMAL) = performBlinkInternal(type)

    private fun performBlinkInternal(blinkType: BlinkType = BlinkType.NORMAL) {
        if (isPoweredOff || isGenderSwitching || isBlinking) return
        isBlinking = true
        blinkJob?.cancel()
        blinkJob = scope.launch {
            val duration = when (blinkType) {
                BlinkType.FAST -> 80L
                BlinkType.DOUBLE -> 300L
                else -> 150L
            }
            val start = System.currentTimeMillis()
            var elapsed = 0L
            while (elapsed < duration && isActive) {
                val t = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                val p = EyeParameters.blinkEasing(t)
                blinkProgress = p
                delay(16L)
                elapsed = System.currentTimeMillis() - start
            }
            blinkProgress = 0f
            isBlinking = false
            if (blinkType == BlinkType.DOUBLE) {
                // 双连眨间隔 120ms（配置热更新）
                delay(ConfigManager.getInstance().config.value.animation.doubleBlinkGapMs)
                performBlinkInternal(BlinkType.FAST)
            }
        }
    }

    private fun startAutoBlink() {
        if (isPoweredOff) return
        blinkJob?.cancel()
        blinkJob = scope.launch {
            val animConfig = ConfigManager.getInstance().config.value.animation
            while (isActive && !isPoweredOff) {
                // 主眨间隔 2-6s 随机（配置热更新）
                delay(Random.nextLong(animConfig.autoBlinkMinIntervalMs, animConfig.autoBlinkMaxIntervalMs))
                if (!isPoweredOff && !isGenderSwitching) {
                    // 15% 概率双连眨：主眨后间隔 120ms 追加一次快速眨，更自然
                    if (Random.nextFloat() < animConfig.doubleBlinkProbability) {
                        performBlinkInternal(BlinkType.DOUBLE)
                    } else {
                        performBlinkInternal()
                    }
                }
            }
        }
    }

    // 当前表情来源（用于优先级仲裁）
    @Volatile
    private var currentSource: ExpressionSource = ExpressionSource.VOICE

    /**
     * 请求表情切换（兼容现有调用的默认方法）
     * 默认来源为 VOICE，force=true 时绕过优先级检查
     */
    fun requestExpression(
        type: ExpressionType,
        intensity: Int = 100,
        duration: Long? = null,
        force: Boolean = false
    ): Boolean = requestExpression(type, intensity, duration, force, ExpressionSource.VOICE)

    /**
     * 请求表情切换（带来源标记）
     * @param source 表情请求来源，用于优先级仲裁
     *
     * 仲裁规则：
     * - force=true 始终允许抢占
     * - 非 force 时：高 weight 来源可抢占低 weight，同等 weight 按类型 priority 抢占
     * - 触摸来源（weight=0）无法抢占 LLM 情绪（weight=2）
     */
    fun requestExpression(
        type: ExpressionType,
        intensity: Int,
        duration: Long?,
        force: Boolean,
        source: ExpressionSource
    ): Boolean {
        if (isPoweredOff) return false
        if (type == ExpressionType.BLINK) {
            performBlinkInternal()
            return true
        }

        val now = System.currentTimeMillis()

        // ===== 优先级仲裁 =====
        // 触摸来源无法抢占更高优先级来源的表情（LLM情绪/系统状态）
        if (!force && source.weight < currentSource.weight) {
            Log.d(TAG, "Expression $type blocked: source=$source weight=${source.weight} < current=$currentSource weight=${currentSource.weight}")
            return false
        }

        if (!force && now - lastSwitchTime < DEBOUNCE_INTERVAL) return false
        if (!force && type.priority < _expressionState.value.type.priority) return false

        currentSource = source
        lastSwitchTime = now
        autoFallbackJob?.cancel()

        _expressionState.value = _expressionState.value.copy(
            type = type,
            intensity = intensity.coerceIn(0, 100),
            startTime = now,
            transitionProgress = 0f
        )

        val actualDur = duration ?: type.defaultDuration
        if (actualDur != null && actualDur > 0) {
            autoFallbackJob = scope.launch {
                delay(actualDur)
                if (_expressionState.value.type == type) {
                    _expressionState.value = _expressionState.value.copy(type = ExpressionType.IDLE, startTime = System.currentTimeMillis(), transitionProgress = 0f)
                    // 表情到期回落，重置来源为默认
                    currentSource = ExpressionSource.VOICE
                }
            }
        }

        // 根据表情类型自动触发对应眼内特效
        when (type) {
            ExpressionType.HAPPY -> setEyeEffect(EyeEffectType.HAPPY, duration = actualDur)
            ExpressionType.CONFUSED -> setEyeEffect(EyeEffectType.CONFUSED, duration = actualDur)
            ExpressionType.SHY -> setEyeEffect(EyeEffectType.SHY, duration = actualDur)
            ExpressionType.RECOGNIZING -> setEyeEffect(EyeEffectType.RECOGNIZING)
            ExpressionType.ALERT -> setEyeEffect(EyeEffectType.SYSTEM_ERROR)
            ExpressionType.RESPONSE -> setEyeEffect(EyeEffectType.RESPONSE, duration = actualDur)
            else -> clearEyeEffect()
        }

        // 通知所有外部模块：表情已变化
        expressionChangeCallbacks.forEach { callback ->
            try {
                callback(type)
            } catch (e: Exception) {
                Log.e(TAG, "Expression change callback error", e)
            }
        }

        return true
    }

    fun clearExpression() {
        if (isPoweredOff) return
        autoFallbackJob?.cancel()
        currentSource = ExpressionSource.VOICE
                    _expressionState.value = _expressionState.value.copy(type = ExpressionType.IDLE, startTime = System.currentTimeMillis(), transitionProgress = 0f)
    }

    /**
     * 设置眼内特效
     * @param effect 特效类型
     * @param duration 特效持续时间，null表示不自动清除
     */
    fun setEyeEffect(effect: EyeEffectType, duration: Long? = null) {
        _currentEffect.value = effect
        effectFallbackJob?.cancel()
        if (duration != null && duration > 0 && effect != EyeEffectType.NONE) {
            effectFallbackJob = scope.launch {
                delay(duration)
                if (_currentEffect.value == effect) {
                    _currentEffect.value = EyeEffectType.NONE
                }
            }
        }
    }

    /**
     * 清除眼内特效
     */
    fun clearEyeEffect() {
        _currentEffect.value = EyeEffectType.NONE
        effectFallbackJob?.cancel()
    }

    private fun startSleepCycle() {
        // 睡眠周期：打哈欠→浅眠→慢慢闭眼→深眠
        scope.launch {
            delay(1000)
            requestExpression(ExpressionType.SLEEPY, force = true)
            delay(2000)
            if (isPoweredOff) return@launch
            // 慢慢闭眼动画，1秒完成
            val closeDuration = 1000L
            val start = System.currentTimeMillis()
            var elapsed = 0L
            while (elapsed < closeDuration && isActive && !isPoweredOff) {
                val t = (elapsed.toFloat() / closeDuration).coerceIn(0f, 1f)
                blinkProgress = t // 0→1，完全闭眼
                delay(16L)
                elapsed = System.currentTimeMillis() - start
            }
            blinkProgress = 1f // 保持完全闭眼
        }
    }
    private fun resetSleepState() {
        blinkProgress = 0f
                    _expressionState.value = _expressionState.value.copy(type = ExpressionType.IDLE, startTime = System.currentTimeMillis(), transitionProgress = 0f)
    }
    private fun startStateUpdateLoop() {
        // 启动60fps动画帧循环，驱动Canvas持续重绘
        // 所有动态效果（眨眼、瞳孔跟随、微动画、特效）都依赖此循环触发重组
        managerJob = scope.launch {
            lastFrameTimeMs = System.currentTimeMillis()
            while (isActive && isRunning.get()) {
                delay(16L) // ~60fps
                val now = System.currentTimeMillis()
                // 真实帧间隔(ms)：帧率波动时插值仍保持一致手感（帧率无关）
                val dtMs = now - lastFrameTimeMs
                lastFrameTimeMs = now

                // 微扫视：每 350-1750ms 随机生成小幅偏移（睡眠/待机时禁用）
                updateSaccade(now)

                // 递增帧计数器，触发expressionState变化，驱动Compose重绘
                // 每帧更新表情过渡进度（200ms平滑过渡）
                _expressionState.value = _expressionState.value.updateProgress(200L)
                val currentFrame = _expressionState.value.animFrame + 1
                _expressionState.value = _expressionState.value.copy(animFrame = currentFrame)
                // 每帧执行一次瞳孔帧率无关指数插值（统一入口，避免同一帧多次滤波）
                updatePupilSmoothing(dtMs)
            }
        }
        // 启动微动画层（呼吸缩放、说话晃动）
        MicroAnimationLayer.getInstance().start()
    }

    /**
     * 微扫视更新：到达下次扫视时间时生成新的小幅随机偏移
     * 偏移保持到下一次更新，由 [updatePupilSmoothing] 叠加在瞳孔目标上平滑
     *
     * 睡眠/待机（IDLE/SLEEPY）时禁用：扫视偏移置零，避免睡眠中眼球乱动
     * 参数全部来自 ExpressionConfig.animation，支持热更新
     */
    private fun updateSaccade(now: Long) {
        val animConfig = ConfigManager.getInstance().config.value.animation
        if (!animConfig.microSaccadeEnabled) {
            if (saccadeOffsetX != 0f || saccadeOffsetY != 0f) {
                saccadeOffsetX = 0f
                saccadeOffsetY = 0f
            }
            return
        }
        // 首次进入：初始化下次扫视时间
        if (nextSaccadeTimeMs == 0L) {
            nextSaccadeTimeMs = now + Random.nextLong(
                animConfig.microSaccadeIntervalMinMs,
                animConfig.microSaccadeIntervalMaxMs
            )
            return
        }
        if (now < nextSaccadeTimeMs) return

        // 睡眠/待机时禁用：不生成扫视，偏移归零
        val currentType = _expressionState.value.type
        if (currentType == ExpressionType.IDLE || currentType == ExpressionType.SLEEPY) {
            saccadeOffsetX = 0f
            saccadeOffsetY = 0f
        } else {
            // 随机小幅偏移：X ±amplitudeX / Y ±amplitudeY
            saccadeOffsetX = (Random.nextFloat() * 2f - 1f) * animConfig.microSaccadeAmplitudeX
            saccadeOffsetY = (Random.nextFloat() * 2f - 1f) * animConfig.microSaccadeAmplitudeY
        }
        // 安排下一次扫视
        nextSaccadeTimeMs = now + Random.nextLong(
            animConfig.microSaccadeIntervalMinMs,
            animConfig.microSaccadeIntervalMaxMs
        )
    }
    private fun startIdleMicroMotion() {
        // 待机微动作：随机小幅度眼球移动，恢复自动眨眼
        // 视觉跟踪激活时暂停微动作，避免与 VisionManager 争夺瞳孔控制权
        startAutoBlink()
        scope.launch {
            while (isActive && !isPoweredOff && _expressionState.value.type == ExpressionType.IDLE) {
                // 视觉跟踪激活时，等待跟踪结束后再恢复微动作
                if (visionTrackingActive) {
                    delay(100)
                    continue
                }
                delay(Random.nextLong(3000, 8000))
                if (_expressionState.value.type != ExpressionType.IDLE) continue
                if (visionTrackingActive) continue
                val targetX = Random.nextFloat() * 0.3f - 0.15f
                val targetY = Random.nextFloat() * 0.2f - 0.1f
                val duration = 500L
                val startX = pupilTargetX
                val startY = pupilTargetY
                val start = System.currentTimeMillis()
                var elapsed = 0L
                while (elapsed < duration && isActive && _expressionState.value.type == ExpressionType.IDLE) {
                    val t = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                    pupilTargetX = startX + (targetX - startX) * t
                    pupilTargetY = startY + (targetY - startY) * t
                    delay(16L)
                    elapsed = System.currentTimeMillis() - start
                }
                delay(Random.nextLong(1000, 3000))
                // 回到中心
                val backStart = System.currentTimeMillis()
                elapsed = 0L
                while (elapsed < duration && isActive && _expressionState.value.type == ExpressionType.IDLE) {
                    val t = (elapsed.toFloat() / duration).coerceIn(0f, 1f)
                    pupilTargetX = targetX + (0f - targetX) * t
                    pupilTargetY = targetY + (0f - targetY) * t
                    delay(16L)
                    elapsed = System.currentTimeMillis() - backStart
                }
                pupilTargetX = 0f
                pupilTargetY = 0f
            }
        }
    }
    /**
     * 启动Demo演示模式：自动循环展示所有表情、特效、风格
     */
    fun startDemo() {
        if (isDemoRunning) return
        isDemoRunning = true
        powerOn() // 确保开机状态

        demoJob = scope.launch {
            // 先回到IDLE
            requestExpression(ExpressionType.IDLE, force = true)
            delay(1000)

            while (isActive && isDemoRunning) {
                // 1. 依次展示所有基础表情+特效
                val demoExpressions = listOf(
                    ExpressionType.HAPPY to 2000L,
                    ExpressionType.CONFUSED to 2000L,
                    ExpressionType.RECOGNIZING to 2500L,
                    ExpressionType.SHY to 1800L,
                    ExpressionType.RESPONSE to 1800L,
                    ExpressionType.ALERT to 2000L,
                    ExpressionType.IDLE to 1000L
                )

                for ((type, duration) in demoExpressions) {
                    if (!isDemoRunning) return@launch
                    requestExpression(type, duration = duration, force = true)
                    delay(duration + 300) // 多留300ms过渡
                }

                // 2. 自动眨眼演示
                delay(500)
                performBlinkInternal()
                delay(800)
                performBlinkInternal()
                delay(500)

                // 3. 切换男/女风格展示
                setStyle(ExpressionStyle.MALE)
                requestExpression(ExpressionType.HAPPY, duration = 1500, force = true)
                delay(1800)
                if (!isDemoRunning) return@launch
                
                setStyle(ExpressionStyle.FEMALE)
                requestExpression(ExpressionType.HAPPY, duration = 1500, force = true)
                delay(1800)
                if (!isDemoRunning) return@launch

                // 4. 回到待机
                requestExpression(ExpressionType.IDLE, force = true)
                delay(1000)
            }
        }
        Log.i(TAG, "Demo演示模式已启动")
    }

    fun isDemoRunning(): Boolean = isDemoRunning
    /**
     * 软重置：不重启APP，重置所有状态到初始待机
     */
    /**
     * 软重置：不重启APP，重置所有状态到初始待机
     */
    fun softReset() {
        Log.i(TAG, "Performing soft reset...")
        // 取消所有运行中的协程
        demoJob?.cancel()
        isDemoRunning = false
        effectFallbackJob?.cancel()
        blinkJob?.cancel()
        autoFallbackJob?.cancel()

        // 重置所有状态
        clearEyeEffect()
        setLongPressProgress(0f)
        setTouchPupilOffset(0f, 0f)
        isPoweredOff = false

        // 回到女款默认风格，IDLE状态
        setStyle(ExpressionStyle.FEMALE)
        requestExpression(ExpressionType.IDLE, force = true)

        // 重启基础动画
        startAutoBlink()
        startIdleMicroMotion()

        Log.i(TAG, "Soft reset complete")
    }
        
}














