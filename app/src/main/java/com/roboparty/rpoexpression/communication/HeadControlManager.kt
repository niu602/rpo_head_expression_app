/*
 * SPDX-FileCopyrightText: 2026 Roboparty Camp
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.roboparty.rpoexpression.communication

import android.util.Log
import com.roboparty.rpoexpression.config.ConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 机器人头部控制管理器
 *
 * 功能：
 * 1. TCP长连接管理（连接/断开/自动重连）
 * 2. 4字节长度头 + Protobuf二进制 封包解包，解决粘包问题
 * 3. 统一使用 PhoneMessage 封装下发消息（oneof: face/command/body/heartbeat）
 * 4. 业务指令构建与发送（疑惑摇头、开心点头、停止动作、人脸追踪）
 * 5. 心跳保活：连接建立后每300ms发送心跳，并作为板端失效保护触发信号
 * 6. 后台数据监听线程，接收设备传感器事件
 * 7. 看门狗：连续2s无任何板端回包判定断连，强制重连（接收循环阻塞时唯一发现手段）
 * 8. 所有网络操作在IO线程执行，不阻塞主线程
 *
 * 协议规范（按 robothead.proto）：
 * - 手机→板端：PhoneMessage（oneof: FaceOffset / HeadControlCmd）
 * - 板端→手机：DeviceFeedbackEvent
 * - 封包格式：[4字节大端长度][protobuf二进制数据]
 * - 长度字段：int32大端序，表示后续protobuf数据的字节数
 */
class HeadControlManager private constructor() {

    companion object {
        private const val TAG = "HeadControlManager"

        // 默认RDK板子IP与端口（可通过setTarget修改）
        // 按协议要求：人脸追踪端口 8765
        private const val DEFAULT_HOST = "10.43.2.69"
        private  const val DEFAULT_PORT = 8765

        // 重连间隔（毫秒）
        private const val RECONNECT_INTERVAL_MS = 3000L

        // 读取超时（毫秒），0表示无限等待
        private const val SO_TIMEOUT_MS = 0

        // 人脸追踪发送频率限制：约50fps（20ms间隔），保证头部跟踪流畅
        private const val FACE_SEND_INTERVAL_MS = 20L
        @Volatile
        private var instance: HeadControlManager? = null

        fun getInstance(): HeadControlManager {
            return instance ?: synchronized(this) {
                instance ?: HeadControlManager().also { instance = it }
            }
        }
    }

    // ========== 连接配置 ==========
    private var targetHost: String = DEFAULT_HOST
    private var targetPort: Int = DEFAULT_PORT

    // ========== 网络资源 ==========
    private var socket: Socket? = null
    private var outputStream: DataOutputStream? = null
    private var inputStream: DataInputStream? = null

    // ========== 协程作用域（IO线程） ==========
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private var connectJob: Job? = null
    private var receiveJob: Job? = null
    private var reconnectJob: Job? = null  // 待执行的重连任务

    // ========== 状态 ==========
    private val _connectionState = MutableStateFlow(HeadConnectionState.DISCONNECTED)
    val connectionState: StateFlow<HeadConnectionState> = _connectionState.asStateFlow()

    /**
     * 头部控制连接状态枚举
     */
    enum class HeadConnectionState {
        DISCONNECTED,  // 已断开
        CONNECTING,    // 连接中
        CONNECTED,     // 已连接
        ERROR          // 错误
    }

    @Volatile
    private var isManualStop = false // 是否手动停止，用于区分异常断开

    // ========== 心跳与失效保护看门狗 ==========
    // 最近一次收到板端任何回包的时间戳(ms)，接收循环更新，心跳协程读取
    @Volatile private var lastReceiveTimeMs: Long = 0L
    // 心跳发送协程（同时承担看门狗检查）
    private var heartbeatJob: Job? = null
    // 心跳序号，自增
    private var heartbeatSeq: Int = 0

    // ========== 人脸追踪发送 ==========
    // 最新的人脸偏移目标值（生产者-消费者模式：视觉线程写，发送线程读）
    @Volatile private var latestFaceOffset: FaceOffset? = null
    // 固定频率发送协程
    private var faceSendJob: Job? = null
    // 发送频率


    // ========== 事件回调 ==========
    interface OnDeviceFeedbackListener {
        /**
         * 收到设备上报的传感器交互事件
         * @param event 设备反馈事件
         */
        fun onDeviceFeedback(event: DeviceFeedbackEvent)
    }

    private var feedbackListener: OnDeviceFeedbackListener? = null

    fun setOnDeviceFeedbackListener(listener: OnDeviceFeedbackListener?) {
        feedbackListener = listener
    }

    // ========== 连接管理 ==========

    /**
     * 设置目标设备地址
     * @param host RDK板子IP
     * @param port 端口号，默认8765
     */
    fun setTarget(host: String, port: Int = DEFAULT_PORT) {
        targetHost = host
        targetPort = port
        Log.d(TAG, "Target updated: $host:$port")
    }

    /**
     * 热更新TCP连接配置（运行时修改IP/端口，自动重连）
     * 支持配置热更新：不重启APP即可切换目标设备
     *
     * @param host 新的RDK板子IP
     * @param port 新的端口号
     */
    fun updateConfig(host: String, port: Int = DEFAULT_PORT) {
        val oldHost = targetHost
        val oldPort = targetPort
        targetHost = host
        targetPort = port
        Log.i(TAG, "Config hot-update: $oldHost:$oldPort -> $host:$port, reconnecting...")

        // 如果正在连接或已连接，先断开再重连
        if (_connectionState.value != HeadConnectionState.DISCONNECTED) {
            isManualStop = false // 标记为非手动停止，允许自动重连
            disconnectInternal()
        }
        // 自动重连到新地址
        connect()
    }

    /**
     * 内部断开连接（不设置手动停止标志，用于重连场景）
     */
    private fun disconnectInternal() {
        _connectionState.value = HeadConnectionState.DISCONNECTED
        receiveJob?.cancel()
        receiveJob = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        stopHeartbeatLoop()
        stopFaceSendLoop()
        try {
            outputStream?.close()
            inputStream?.close()
            socket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Internal disconnect error: ${e.message}")
        } finally {
            outputStream = null
            inputStream = null
            socket = null
        }
    }

    /**
     * 建立TCP长连接
     * 异步执行，连接成功后自动启动接收线程
     */
    fun connect() {
        if (_connectionState.value == HeadConnectionState.CONNECTED) {
            Log.w(TAG, "Already connected, skip connect")
            return
        }
        isManualStop = false
        _connectionState.value = HeadConnectionState.CONNECTING

        // 取消之前的重连任务，避免重复建连
        reconnectJob?.cancel()
        connectJob?.cancel()

        connectJob = scope.launch {
            try {
                Log.d(TAG, "Connecting to $targetHost:$targetPort ...")
                socket = Socket(targetHost, targetPort).apply {
                    soTimeout = SO_TIMEOUT_MS
                    tcpNoDelay = true // 禁用Nagle算法，降低延迟
                    keepAlive = true
                }
                outputStream = DataOutputStream(socket!!.getOutputStream())
                inputStream = DataInputStream(socket!!.getInputStream())
                _connectionState.value = HeadConnectionState.CONNECTED
                // 连接建立即刷新回包时间戳，避免看门狗在首个回包到来前误判
                lastReceiveTimeMs = System.currentTimeMillis()
                Log.i(TAG, "Connected successfully to $targetHost:$targetPort")

                // 启动后台接收线程
                startReceiveLoop()
                // 启动人脸偏移固定频率发送循环
                startFaceSendLoop()
                // 启动心跳发送与板端失效保护看门狗
                startHeartbeatLoop()
            } catch (e: Exception) {
                Log.e(TAG, "Connect failed: ${e.message}", e)
                _connectionState.value = HeadConnectionState.ERROR
                // 非手动停止时自动重连
                if (!isManualStop) {
                    scheduleReconnect()
                }
            }
        }
    }

    /**
     * 断开TCP连接
     * 手动断开不会触发自动重连
     */
    fun disconnect() {
        isManualStop = true
        _connectionState.value = HeadConnectionState.DISCONNECTED

        receiveJob?.cancel()
        receiveJob = null
        connectJob?.cancel()
        connectJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        stopHeartbeatLoop()
        stopFaceSendLoop()

        try {
            outputStream?.close()
            inputStream?.close()
            socket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Close socket error: ${e.message}", e)
        } finally {
            outputStream = null
            inputStream = null
            socket = null
        }
        Log.i(TAG, "Disconnected")
    }

    /**
     * 调度自动重连
     */
    private fun scheduleReconnect() {
        // 如果已经有重连任务在排队，直接返回，不重复调度
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            Log.d(TAG, "Schedule reconnect after ${RECONNECT_INTERVAL_MS}ms ...")
            delay(RECONNECT_INTERVAL_MS)
            if (!isManualStop && _connectionState.value != HeadConnectionState.CONNECTED) {
                connect()
            }
        }
    }

    // ========== 封包与发送 ==========

    /**
     * 发送统一封装消息 PhoneMessage（内部方法，IO线程执行）
     * 封包格式：4字节大端长度 + Protobuf二进制数据
     */
    private fun sendPhoneMessageInternal(message: PhoneMessage) {
        if (_connectionState.value != HeadConnectionState.CONNECTED || outputStream == null) {
            return
        }

        try {
            val protoBytes = message.toByteArray()
            // 4字节长度头：大端序int32
            val lengthBytes = ByteBuffer.allocate(4)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(protoBytes.size)
                .array()

            synchronized(this) {
                outputStream?.write(lengthBytes)
                outputStream?.write(protoBytes)
                outputStream?.flush()
            }

            // 日志：区分人脸数据和指令
            when {
                message.face != null -> {
                    // 50Hz 高频发送日志已移除，避免 logcat 刷屏
                }
                message.command != null -> {
                    Log.d(TAG, "Sent command: emotion=${message.command.emotion}, size=${protoBytes.size}B")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Send message failed: ${e.message}", e)
            // 发送失败，标记断开并触发重连
            _connectionState.value = HeadConnectionState.ERROR
            if (!isManualStop) {
                scheduleReconnect()
            }
        }
    }

    /**
     * 启动人脸偏移固定频率发送循环
     * 生产者-消费者模式：视觉线程更新 latestFaceOffset，本协程固定频率读取并发送
     * 优点：
     * 1. 发送频率稳定，电机运动平滑
     * 2. 不需要每次都创建新协程
     * 3. 自动丢弃旧帧，永远发送最新位置
     */
    private fun startFaceSendLoop() {
        faceSendJob?.cancel()
        faceSendJob = scope.launch {
            Log.d(TAG, "Face send loop started, interval=${FACE_SEND_INTERVAL_MS}ms")
            while (isActive && _connectionState.value == HeadConnectionState.CONNECTED) {
                val offset = latestFaceOffset
                if (offset != null) {
                    sendPhoneMessageInternal(PhoneMessage.face(offset))
                }
                delay(FACE_SEND_INTERVAL_MS)
            }
            Log.d(TAG, "Face send loop stopped")
        }
    }

    /**
     * 停止人脸偏移发送循环
     */
    private fun stopFaceSendLoop() {
        faceSendJob?.cancel()
        faceSendJob = null
        latestFaceOffset = null
    }

    // ========== 心跳与失效保护看门狗 ==========

    /**
     * 启动心跳发送与看门狗循环
     *
     * 职责：
     * 1. 每 heartbeatIntervalMs（默认300ms）向板端发送心跳（PhoneMessage oneof heartbeat=4），
     *    保持连接保活，同时作为板端失效保护（500ms无消息电机缓动回中）的触发信号
     * 2. 看门狗：连续 disconnectTimeoutMs（默认2s）未收到板端任何回包，判定静默断连，
     *    关闭当前连接并触发自动重连（接收循环SO_TIMEOUT=0无限阻塞时的唯一发现手段）
     *
     * 实现要点：
     * - 心跳共用 sendPhoneMessageInternal 发送通道，oneof 独立，不承载业务数据，
     *   不打断 face(50Hz)/command 的发送节奏
     * - 每次tick直接读取 ConfigManager 最新配置，支持配置热更新，无需重启协程
     * - 发送失败时由 sendPhoneMessageInternal 内部统一处理（标记ERROR+重连），本循环不重复处理
     */
    private fun startHeartbeatLoop() {
        stopHeartbeatLoop()
        heartbeatJob = scope.launch {
            Log.d(TAG, "Heartbeat loop started")
            while (isActive && _connectionState.value == HeadConnectionState.CONNECTED) {
                try {
                    // 1. 读取最新配置（支持热更新）
                    val hcConfig = ConfigManager.getInstance().config.value.headControl

                    // 2. 看门狗检查：连续无回包判定静默断连
                    if (hcConfig.boardFailSafeEnabled &&
                        System.currentTimeMillis() - lastReceiveTimeMs > hcConfig.disconnectTimeoutMs
                    ) {
                        Log.w(
                            TAG,
                            "Heartbeat watchdog: no board response for ${hcConfig.disconnectTimeoutMs}ms, forcing reconnect"
                        )
                        _connectionState.value = HeadConnectionState.ERROR
                        if (!isManualStop) {
                            // 关闭底层连接让接收循环退出，再走统一重连流程
                            disconnectInternal()
                            scheduleReconnect()
                        }
                        return@launch
                    }

                    // 3. 发送心跳，序号自增便于板端统计丢包
                    heartbeatSeq++
                    sendPhoneMessageInternal(
                        PhoneMessage.heartbeat(HeartbeatCmd(seq = heartbeatSeq))
                    )
                } catch (e: Exception) {
                    if (isActive && !isManualStop) {
                        Log.e(TAG, "Heartbeat loop error: ${e.message}", e)
                    }
                    break
                }
                // 按最新配置的心跳间隔继续
                delay(ConfigManager.getInstance().config.value.headControl.heartbeatIntervalMs)
            }
            Log.d(TAG, "Heartbeat loop stopped")
        }
    }

    /**
     * 停止心跳与看门狗循环
     */
    private fun stopHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    /**
     * 发送头部控制指令（异步，内部自动切到IO线程）
     * 封装为 PhoneMessage(command=cmd) 发送
     *
     * @param cmd 头部控制指令
     * @return 是否已提交发送（不代表最终发送成功）
     */
    fun sendCommand(cmd: HeadControlCmd): Boolean {
        if (_connectionState.value != HeadConnectionState.CONNECTED) {
            Log.w(TAG, "Not connected, cannot send command")
            return false
        }

        scope.launch {
            sendPhoneMessageInternal(PhoneMessage.command(cmd))
        }
        return true
    }

    /**
     * 发送人脸偏移数据（高频，约30fps）
     * 封装为 PhoneMessage(face=offset) 发送
     *
     * 内置简单时间节流：距上次发送不足间隔时直接丢弃（上层VisionManager已控制约30fps检测频率）
     *
     * @param ox 水平偏移 [-1,1]，0=居中，正=人脸在右
     * @param oy 垂直偏移 [-1,1]，0=居中，正=人脸在下
     * @param confidence 置信度 [0,1]，>0.5 板端才跟踪
     * @return 是否已提交发送
     */
    /**
     * 发送人脸偏移（生产者-消费者模式）
     * 只更新最新目标值，由独立的发送协程固定频率发送
     * 这样即使视觉帧率不稳定，电机也能平滑运动
     *
     * @param ox 水平偏移 [-1,1]，0=居中，正=人脸在右
     * @param oy 垂直偏移 [-1,1]，0=居中，正=人脸在下
     * @param confidence 置信度 [0,1]，>0.5 板端才跟踪
     * @return 是否已提交（不代表最终发送成功）
     */
    fun sendFaceOffset(ox: Float, oy: Float, confidence: Float): Boolean {
        if (_connectionState.value != HeadConnectionState.CONNECTED) {
            return false
        }
        // 只更新最新值，发送协程会自动读取
        latestFaceOffset = FaceOffset(ox = ox, oy = oy, confidence = confidence)
        return true
    }

    // ========== 业务指令构建函数 ==========
    // 设计说明：新协议中板端根据 emotion 自动查动作库执行对应动作，
    // APP无需再单独指定 moveMode，动作细节（点头/摇头/低头等）由嵌入式封装。

    /**
     * 发送【开心】情绪指令 → 板端执行点头动作
     */
    fun sendHappy(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_HAPPY)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【疑惑】情绪指令 → 板端执行摇头动作
     */
    fun sendConfusion(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_CONFUSION)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【难过】情绪指令 → 板端执行低头动作
     */
    fun sendSad(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_SAD)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【生气】情绪指令 → 板端执行快摇动作
     */
    fun sendAngry(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_ANGRY)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【惊讶】情绪指令 → 板端执行抬头动作
     */
    fun sendSurprised(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_SURPRISED)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【害羞】情绪指令 → 板端执行低头偏头动作
     */
    fun sendShy(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_SHY)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送【停止/回中】指令 → 板端停止所有动作，电机回中
     * 表情回到待机/切换其他表情时调用
     */
    fun sendStop(): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(EmotionType.EMOTION_NONE)
            .build()
        return sendCommand(cmd)
    }

    /**
     * 发送情绪指令（统一入口）
     *
     * 板端根据 EmotionType 自动查动作库执行对应头部动作：
     * - EMOTION_HAPPY(1)     → 点头
     * - EMOTION_CONFUSION(2) → 摇头
     * - EMOTION_SAD(3)       → 低头
     * - EMOTION_ANGRY(4)     → 快摇
     * - EMOTION_SURPRISED(5) → 抬头
     * - EMOTION_SHY(6)       → 低头偏头
     * - EMOTION_NONE(0)      → 停止/回中
     *
     * 与 ExpressionEmotionMapper 配合使用：表情变化 → mapper.toEmotion() → sendEmotion()
     *
     * @param emotion 情绪类型（与 robothead.proto 中 EmotionType 枚举值一致）
     * @return 是否已提交发送
     */
    fun sendEmotion(emotion: EmotionType): Boolean {
        val cmd = HeadControlCmd.newBuilder()
            .setEmotion(emotion)
            .build()
        return sendCommand(cmd)
    }

    // ========== 身体动作指令 ==========
    // 设计说明：板端 beyondmimic 动作库按 motion 索引查表执行对应动作，
    // 到期自动回行走。APP只需发送动作类型，动作细节由嵌入式封装。

    /**
     * 发送身体动作指令（异步，内部自动切到IO线程）
     * 封装为 PhoneMessage(body=cmd) 发送
     *
     * @param cmd 身体动作指令
     * @return 是否已提交发送（不代表最终发送成功）
     */
    fun sendBodyCommand(cmd: BodyMotionCmd): Boolean {
        if (_connectionState.value != HeadConnectionState.CONNECTED) {
            Log.w(TAG, "Not connected, cannot send body command")
            return false
        }

        scope.launch {
            sendPhoneMessageInternal(PhoneMessage.body(cmd))
        }
        return true
    }

    /**
     * 发送【挥手】动作 → 板端执行挥手，17.5s 后自动回行走
     */
    fun sendWave(): Boolean {
        val cmd = BodyMotionCmd.newBuilder()
            .setMotion(BodyMotionType.BODY_WAVE)
            .build()
        return sendBodyCommand(cmd)
    }

    /**
     * 发送【跳舞】动作 → 板端执行跳舞，21s 后自动回行走
     */
    fun sendDance(): Boolean {
        val cmd = BodyMotionCmd.newBuilder()
            .setMotion(BodyMotionType.BODY_DANCE)
            .build()
        return sendBodyCommand(cmd)
    }

    /**
     * 发送【出拳】动作 → 板端执行出拳，13s 后自动回行走
     */
    fun sendPunch(): Boolean {
        val cmd = BodyMotionCmd.newBuilder()
            .setMotion(BodyMotionType.BODY_PUNCH)
            .build()
        return sendBodyCommand(cmd)
    }

    /**
     * 发送【走路】动作 → 板端立即回到行走状态
     */
    fun sendWalk(): Boolean {
        val cmd = BodyMotionCmd.newBuilder()
            .setMotion(BodyMotionType.BODY_WALK)
            .build()
        return sendBodyCommand(cmd)
    }

    // ========== 兼容旧方法名（避免大面积修改调用方） ==========

    /** @deprecated 用 sendHappy() 替代，新协议自动映射点头 */
    fun sendHappyNod(): Boolean = sendHappy()

    /** @deprecated 用 sendConfusion() 替代，新协议自动映射摇头 */
    fun sendConfusionShake(): Boolean = sendConfusion()

    // ========== 后台数据接收循环 ==========

    /**
     * 启动后台接收线程
     * 持续读取设备回传的二进制数据并解析
     * 板端→手机：DeviceFeedbackEvent
     */
    private fun startReceiveLoop() {
        receiveJob?.cancel()
        receiveJob = scope.launch {
            Log.d(TAG, "Receive loop started")
            val buffer = ByteArray(4096)

            while (isActive && _connectionState.value == HeadConnectionState.CONNECTED && inputStream != null) {
                try {
                    // 第1步：读取4字节长度头（大端序）
                    val lengthBytes = ByteArray(4)
                    var totalRead = 0
                    while (totalRead < 4) {
                        val n = inputStream!!.read(lengthBytes, totalRead, 4 - totalRead)
                        if (n == -1) {
                            // 连接断开
                            throw java.net.SocketException("Connection closed by peer")
                        }
                        totalRead += n
                    }
                    val dataLength = ByteBuffer.wrap(lengthBytes)
                        .order(ByteOrder.BIG_ENDIAN)
                        .int

                    if (dataLength <= 0 || dataLength > 65536) {
                        Log.w(TAG, "Invalid data length: $dataLength, skip")
                        continue
                    }

                    // 第2步：读取完整的protobuf数据
                    val dataBuffer = ByteArray(dataLength)
                    totalRead = 0
                    while (totalRead < dataLength) {
                        val n = inputStream!!.read(dataBuffer, totalRead, dataLength - totalRead)
                        if (n == -1) {
                            throw java.net.SocketException("Connection closed by peer")
                        }
                        totalRead += n
                    }

                    // 第3步：解析protobuf消息（设备反馈事件）
                    val event = DeviceFeedbackEvent.parseFrom(dataBuffer)
                    // 刷新回包时间戳：任何板端回包都视为存活证据，供心跳看门狗判断
                    lastReceiveTimeMs = System.currentTimeMillis()
                    Log.d(TAG, "Received device feedback: eventCode=${event.eventCode}, value=${event.sensorValue}, online=${event.deviceOnline}")

                    // 回调到上层（切到主线程由调用方决定）
                    feedbackListener?.onDeviceFeedback(event)

                } catch (e: Exception) {
                    if (isActive && !isManualStop) {
                        Log.e(TAG, "Receive loop error: ${e.message}", e)
                    }
                    break
                }
            }

            // 接收循环结束，更新状态并触发重连
            if (!isManualStop) {
                _connectionState.value = HeadConnectionState.DISCONNECTED
                scheduleReconnect()
            }
            Log.d(TAG, "Receive loop ended")
        }
    }

    // ========== 资源释放 ==========

    /**
     * 释放所有资源
     */
    fun release() {
        disconnect()
        scope.cancel()
        instance = null
    }
}
