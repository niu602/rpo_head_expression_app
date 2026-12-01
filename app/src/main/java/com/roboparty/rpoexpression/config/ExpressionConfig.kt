/*
 * SPDX-FileCopyrightText: 2026 Roboparty Camp
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.roboparty.rpoexpression.config

/**
 * 表情系统完整配置
 * 所有可调参数都在这里，支持JSON序列化/反序列化
 */
data class ExpressionConfig(
    // ========== 版本信息 ==========
    val version: String = "1.0",
    val configName: String = "default",

    // ========== 人脸检测阈值 ==========
    val faceDetection: FaceDetectionConfig = FaceDetectionConfig(),
    // ========== 睡眠系统参数 ==========
    val sleep: SleepConfig = SleepConfig(),
    // ========== 表情动画参数 ==========
    val animation: AnimationConfig = AnimationConfig(),
    // ========== 瞳孔平滑参数（帧率无关指数插值） ==========
    val pupilSmoothing: PupilSmoothingConfig = PupilSmoothingConfig(),
    // ========== 颜色配置 ==========
    val colors: ColorConfig = ColorConfig(),
    // ========== 通信参数 ==========
    val communication: CommunicationConfig = CommunicationConfig(),
    // ========== 头部控制（robothead协议）通信参数 ==========
    val headControl: HeadControlConfig = HeadControlConfig(),
    // ========== 渲染参数 ==========
    val render: RenderConfig = RenderConfig(),
    // ========== 系统状态阈值 ==========
    val systemStatus: SystemStatusConfig = SystemStatusConfig()
)

/**
 * 人脸检测相关阈值
 */
data class FaceDetectionConfig(
    // 微笑检测
    val smileThreshold: Float = 0.95f,
    val smileFrameCount: Int = 8,
    val smileCooldownMs: Long = 2500L,
    // 眨眼检测
    val eyeClosedThreshold: Float = 0.4f,
    val blinkMinDurationMs: Long = 80L,
    val blinkMaxDurationMs: Long = 500L,
    val blinkCooldownMs: Long = 300L,
    // 人脸丢失/休眠
    val noFaceSleepDelayMs: Long = 9000L,
    val sleepFrameSkip: Int = 5,
    // 多人脸
    val multiFaceConfusedThreshold: Int = 3,
    val multiFaceConfusedCooldownMs: Long = 3000L,
    val twoFaceSweepPeriodMs: Long = 2500L,
    // 距离感知
    val distancePupilMinScale: Float = 0.85f,
    val distancePupilMaxScale: Float = 1.15f,
    // 滤波
    val expressionFilterCount: Int = 5,
    val faceSmoothFactor: Float = 0.2f,
    // ML Kit 人脸检测时间节流(ms)：跟踪模式下检测频率上限，100ms=10Hz
    // 降低检测频率可显著降低发热，瞳孔/电机链路频率不受影响
    val faceDetectThrottleMs: Long = 100L,
    // ========== 摄像头位置校正 ==========
    // 坐标系约定：X 正值=机器人视角向右（用户的左边），Y 正值=向下
    // correction 正值 = 最终目标向对应正方向移动
    // 公式：corrected = raw + correction（加法统一）
    // 摄像头在屏幕顶部偏右，正视机器人眼睛时人脸在画面偏左偏下
    val cameraOffsetCorrectionX: Float = -0.30f,  // 摄像头偏右，需将目标向左（负方向）校正
    val cameraOffsetCorrectionY: Float = 0.05f,   // 摄像头偏高，需将目标向下（正方向）校正
    // 瞳孔跟随系数（统一所有风格的跟随幅度）
    // 传统风格历史值为0.8，形状风格历史值为1.0，现统一为0.8
    val pupilFollowFactor: Float = 1.0f,
    // ========== 注视点融合参数 ==========
    // 双眼中心与人脸框中心的融合权重（双眼中心 * weight + 人脸框中心 * (1-weight)）
    // X轴：双眼权重0.65，人脸框权重0.35
    val gazeEyeWeightX: Float = 0.65f,
    // Y轴：双眼权重0.55，人脸框权重0.45（Y轴 landmark 噪声更大，人脸框权重更高）
    val gazeEyeWeightY: Float = 0.55f,
    // ========== 电机控制参数 ==========
    // 电机增益：归一化坐标 [-1,1] 乘以该系数后再发送给电机
    // 减小该值可降低电机移动幅度（0.5 = 最大只转一半行程）
    val motorGainX: Float = 0.5f,
    val motorGainY: Float = 0.5f,
    // 死区：小于该阈值的位置变化不发送电机指令（抑制 landmark 噪声）
    val motorDeadZoneX: Float = 0.04f,
    val motorDeadZoneY: Float = 0.05f,
    // 最大步长：单次发送的位置变化不超过该值（防止跳变）
    val motorMaxStep: Float = 0.06f,
    // 电机发送间隔(ms)，33ms≈30Hz，平衡响应速度和稳定性
    val motorSendIntervalMs: Long = 33L,
    // 电机 One Euro Filter 参数（独立于屏幕瞳孔的5帧均值）
    val motorOneEuroMinCutoff: Float = 1.0f,
    val motorOneEuroBeta: Float = 0.05f,
    val motorOneEuroDCutoff: Float = 1.0f,
    // 大跳变丢弃阈值（增益后坐标系）：单帧帧间变化 > 此值视为 outlier，丢弃本帧保持上一帧
    val motorOutlierThreshold: Float = 0.3f
)

/**
 * 睡眠系统参数
 */
data class SleepConfig(
    val yawningDurationMs: Long = 2500L,
    val lightSleepDurationMs: Long = 15000L,
    val lightSleepEyelidOpen: Float = 0.45f,
    val deepSleepEyelidOpen: Float = 0.12f,
    val lightMicroIntervalMs: Long = 1500L,
    val lightMicroAmplitude: Float = 0.12f,
    val deepSleepBreathPeriodMs: Long = 4000L,
    val deepSleepBreathAmplitude: Float = 0.02f,
    val deepSleepFps: Int = 30
)

/**
 * 表情动画参数
 */
data class AnimationConfig(
    val transitionDurationMs: Long = 600L,
    val debounceIntervalMs: Long = 100L,
    val blinkDurationMs: Long = 150L,
    val autoBlinkMinIntervalMs: Long = 2000L,
    val autoBlinkMaxIntervalMs: Long = 6000L,
    // 双连眨：主眨后以该概率追加一次快速连眨，模拟自然眨眼中的连眨行为
    val doubleBlinkProbability: Float = 0.15f,
    // 双连眨两次眨眼的间隔(ms)
    val doubleBlinkGapMs: Long = 120L,
    // ========== 微扫视（活感） ==========
    // 是否启用微扫视：每 350-1750ms 随机生成小幅瞳孔偏移，睡眠/待机时自动禁用
    val microSaccadeEnabled: Boolean = true,
    // 微扫视生成间隔范围(ms)
    val microSaccadeIntervalMinMs: Long = 350L,
    val microSaccadeIntervalMaxMs: Long = 1750L,
    // 微扫视幅度（归一化坐标）：X ±0.07 / Y ±0.05
    val microSaccadeAmplitudeX: Float = 0.07f,
    val microSaccadeAmplitudeY: Float = 0.05f,
    // 各表情默认时长
    val responseDurationMs: Long = 1500L,
    val happyDurationMs: Long = 1800L,
    val confusedDurationMs: Long = 1500L,
    val sadDurationMs: Long = 1800L,
    val angryDurationMs: Long = 1500L,
    val shyDurationMs: Long = 1200L,
    // 装饰元素动画
    val questionMarkSize: Float = 60f,
    val heartSize: Float = 45f,
    val blushRadiusXScale: Float = 0.4f,
    val blushRadiusYScale: Float = 0.25f
)

/**
 * 颜色配置（ARGB，十六进制）
 */
data class ColorConfig(
    val eyeWhite: Long = 0xFFFFFFFF,
    val pupil: Long = 0xFF1A1A2E,
    val iris: Long = 0xFF16213E,
    // 系统状态
    val alertColor: Long = 0xFFE53935,
    // 情绪装饰
    val happyHeartColor: Long = 0xFFFF4081,
    val confusedQuestionColor: Long = 0xFFFFC107,
    val shyBlushColor: Long = 0xFFFF8A95,
    val angryPulseColor: Long = 0xFFE53935,
    // 眼内特效
    val thinkingArcColor: Long = 0xFF90CAF9,
    val successStarColor: Long = 0xFFFFD700,
    val happyStarColor: Long = 0xFFFFB6C1,
    val errorPulseColor: Long = 0xFFFF5252
)

/**
 * 通信参数（EyeBot协议主控链路：TCP/UDP 8899/8900）
 */
data class CommunicationConfig(
    val defaultHost: String = "192.168.1.100",
    val tcpPort: Int = 8899,
    val udpPort: Int = 8900,
    val heartbeatIntervalMs: Long = 3000L,
    val statusReportIntervalMs: Long = 1000L,
    val healthCheckIntervalMs: Long = 500L,
    val linkTimeoutMs: Long = 1000L,
    val linkRecoveryCheckCount: Int = 3,
    val allLinkLostAlertMs: Long = 5000L,
    val connectTimeoutMs: Long = 3000L
)

/**
 * 头部控制（robothead协议，TCP 8765）通信参数
 * 心跳与断连判定均支持配置热更新，禁止在业务代码中硬编码
 */
data class HeadControlConfig(
    // 心跳间隔(ms)：连接建立后每300ms向板端发送一次心跳
    // 心跳用于保活，并作为板端失效保护的触发信号（板端500ms无消息将电机缓动回中）
    val heartbeatIntervalMs: Long = 300L,
    // 断连判定(ms)：连续该时长未收到板端任何回包，判定断连并触发自动重连
    val disconnectTimeoutMs: Long = 2000L,
    // 板端失效保护开关：旧板端固件（收到心跳但不回包）无法提供存活证据，
    // 若开启会在静默2秒后误判断连并反复重连，可经配置热更新关闭
    val boardFailSafeEnabled: Boolean = true
)

/**
 * 瞳孔平滑配置（帧率无关指数插值）
 *
 * 瞳孔目标 → 瞳孔位置的平滑采用 alpha = 1 - exp(-dt * k) 的指数插值，
 * 替代原先固定系数 0.3 的低通，保证不同帧率下平滑手感一致（帧率无关）。
 * dt 取真实帧间隔并 clamp 到 [0, maxDtMs]，防止掉帧时插值跳变。
 *
 * 参考 orbot 机器人头部表情实现（robot_face.dart:216，k=14）。
 */
data class PupilSmoothingConfig(
    // 插值速度系数 k：越大瞳孔跟随越快。k=14 时时间常数约 71ms，300ms 内完成 97%
    val pupilSmoothingK: Float = 14f,
    // 帧间隔 dt 上限(ms)，clamp 到 [0, maxDtMs]，防掉帧/卡顿导致的插值跳变
    val pupilSmoothingMaxDtMs: Long = 100L
)

/**
 * 渲染参数
 */
data class RenderConfig(
    val eyeWidthRatio: Float = 0.28f,
    val eyeHeightRatio: Float = 0.35f,
    val eyeSeparationRatio: Float = 0.18f,
    val pupilSizeRatio: Float = 0.45f,
    val irisSizeRatio: Float = 0.7f,
    val cornerRadiusRatio: Float = 0.5f,
    val maxFps: Int = 60,
    val eyeBorderWidth: Float = 4f
)

/**
 * 系统状态阈值
 */
data class SystemStatusConfig(
    val lowBatteryThreshold: Int = 20,
    val criticalBatteryThreshold: Int = 5,
    val overTemperatureThreshold: Float = 45f,
    val alertCooldownMs: Long = 10000L
)
