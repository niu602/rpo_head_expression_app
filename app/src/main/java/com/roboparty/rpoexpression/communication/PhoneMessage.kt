/*
 * SPDX-FileCopyrightText: 2026 Roboparty Camp
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.roboparty.rpoexpression.communication

/**
 * 手机下发给板端的统一消息封装
 * 与 robothead.proto 中 PhoneMessage 定义一致
 *
 * oneof payload 保证一条消息只能是 face / command / body / heartbeat 四者之一：
 *   1: face (FaceOffset)        — 人脸追踪数据（高频，约15fps）
 *   2: command (HeadControlCmd) — 头部情绪/动作指令（低频，按键/大模型触发）
 *   3: body (BodyMotionCmd)     — 身体动作指令（低频，语音/按钮触发）
 *   4: heartbeat (HeartbeatCmd) — 心跳保活（约300ms，独立消息，不承载业务数据）
 *
 * 封包格式（外层）：[4字节大端长度][PhoneMessage protobuf二进制]
 */
data class PhoneMessage(
    val face: FaceOffset? = null,
    val command: HeadControlCmd? = null,
    val body: BodyMotionCmd? = null,
    val heartbeat: HeartbeatCmd? = null
) {
    init {
        // oneof 语义校验：四个字段不能同时设置多个
        val setCount = listOfNotNull(face, command, body, heartbeat).size
        require(setCount <= 1) {
            "PhoneMessage oneof payload: only one of face/command/body/heartbeat can be set at a time"
        }
    }

    /**
     * 序列化为 Protobuf 二进制数据
     * oneof 语义：只序列化设置了的那个字段
     */
    fun toByteArray(): ByteArray {
        val writer = ProtobufCodec.Writer()
        // field 1: face (FaceOffset) — 嵌套消息
        face?.let {
            writer.writeBytes(1, it.toByteArray())
        }
        // field 2: command (HeadControlCmd) — 嵌套消息
        command?.let {
            writer.writeBytes(2, it.toByteArray())
        }
        // field 3: body (BodyMotionCmd) — 嵌套消息
        body?.let {
            writer.writeBytes(3, it.toByteArray())
        }
        // field 4: heartbeat (HeartbeatCmd) — 嵌套消息
        heartbeat?.let {
            writer.writeBytes(4, it.toByteArray())
        }
        return writer.toByteArray()
    }

    companion object {
        /**
         * 构建一个人脸追踪消息
         */
        fun face(faceOffset: FaceOffset): PhoneMessage {
            return PhoneMessage(face = faceOffset, command = null, body = null)
        }

        /**
         * 构建一个头部控制指令消息
         */
        fun command(cmd: HeadControlCmd): PhoneMessage {
            return PhoneMessage(face = null, command = cmd, body = null)
        }

        /**
         * 构建一个身体动作指令消息
         */
        fun body(cmd: BodyMotionCmd): PhoneMessage {
            return PhoneMessage(face = null, command = null, body = cmd, heartbeat = null)
        }

        /**
         * 构建一个心跳消息
         */
        fun heartbeat(cmd: HeartbeatCmd): PhoneMessage {
            return PhoneMessage(face = null, command = null, body = null, heartbeat = cmd)
        }

        /**
         * 从 Protobuf 二进制数据解析
         * oneof 语义：后读到的字段会覆盖先读到的（符合Protobuf标准行为）
         */
        fun parseFrom(data: ByteArray): PhoneMessage {
            val reader = ProtobufCodec.Reader(data)
            var face: FaceOffset? = null
            var command: HeadControlCmd? = null
            var body: BodyMotionCmd? = null
            var heartbeat: HeartbeatCmd? = null

            while (!reader.isAtEnd()) {
                val (field, wireType) = reader.readTag()
                when (field) {
                    // field 1: face (FaceOffset) — 嵌套消息，length-delimited
                    1 -> {
                        val faceBytes = reader.readBytes()
                        if (faceBytes.isNotEmpty()) {
                            face = FaceOffset.parseFrom(faceBytes)
                            command = null // oneof：设置face时清空其他
                            body = null
                        }
                    }
                    // field 2: command (HeadControlCmd) — 嵌套消息，length-delimited
                    2 -> {
                        val cmdBytes = reader.readBytes()
                        if (cmdBytes.isNotEmpty()) {
                            command = parseHeadControlCmd(cmdBytes)
                            face = null // oneof：设置command时清空其他
                            body = null
                        }
                    }
                    // field 3: body (BodyMotionCmd) — 嵌套消息，length-delimited
                    3 -> {
                        val bodyBytes = reader.readBytes()
                        if (bodyBytes.isNotEmpty()) {
                            body = BodyMotionCmd.parseFrom(bodyBytes)
                            face = null // oneof：设置body时清空其他
                            command = null
                            heartbeat = null
                        }
                    }
                    // field 4: heartbeat (HeartbeatCmd) — 嵌套消息，length-delimited
                    4 -> {
                        val hbBytes = reader.readBytes()
                        if (hbBytes.isNotEmpty()) {
                            heartbeat = HeartbeatCmd.parseFrom(hbBytes)
                            face = null // oneof：设置heartbeat时清空其他
                            command = null
                            body = null
                        }
                    }
                    else -> reader.skipField(wireType)
                }
            }

            return PhoneMessage(face = face, command = command, body = body, heartbeat = heartbeat)
        }

        /**
         * 手动解析 HeadControlCmd（复用ProtobufCodec.Reader）
         * 新协议只有 emotion 一个字段，板端根据 emotion 自动映射动作
         */
        private fun parseHeadControlCmd(data: ByteArray): HeadControlCmd {
            val reader = ProtobufCodec.Reader(data)
            var emotion = EmotionType.EMOTION_NONE

            while (!reader.isAtEnd()) {
                val (field, wireType) = reader.readTag()
                when (field) {
                    1 -> emotion = EmotionType.fromValue(reader.readEnum())
                    // field 2 (moveMode) 已在新协议中移除，忽略旧数据保持兼容
                    else -> reader.skipField(wireType)
                }
            }

            return HeadControlCmd(emotion = emotion)
        }
    }
}
