/*
 * SPDX-FileCopyrightText: 2026 Roboparty Camp
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.roboparty.rpoexpression.communication

/**
 * APP 下发给设备：心跳指令
 * 与 robothead.proto 中 HeartbeatCmd 定义严格一致
 *
 * 字段编号对应：
 *   1: seq (uint32) — 心跳序号，自增，便于板端统计与调试丢包
 *
 * 设计说明：
 * 心跳用于连接保活与板端失效保护触发（板端500ms未收到任何PhoneMessage
 * 会将电机缓动回中并停止跟踪）。心跳是独立的 PhoneMessage(oneof heartbeat=4)，
 * 不与 face/command/body 混用，不承载业务数据。
 */
data class HeartbeatCmd(
    val seq: Int = 0
) {
    /**
     * 序列化为 Protobuf 二进制数据
     * 复用项目 ProtobufCodec 的 Writer，保持编码风格一致
     */
    fun toByteArray(): ByteArray {
        val writer = ProtobufCodec.Writer()
        // field 1: seq (uint32，varint编码)
        writer.writeUint32(1, seq)
        return writer.toByteArray()
    }

    companion object {
        /**
         * 从 Protobuf 二进制数据解析
         */
        fun parseFrom(data: ByteArray): HeartbeatCmd {
            val reader = ProtobufCodec.Reader(data)
            var seq = 0

            while (!reader.isAtEnd()) {
                val (field, wireType) = reader.readTag()
                when (field) {
                    1 -> seq = reader.readUint32()
                    else -> reader.skipField(wireType)
                }
            }

            return HeartbeatCmd(seq = seq)
        }

        /**
         * 构建器，方便链式调用
         */
        fun newBuilder(): Builder = Builder()
    }

    class Builder {
        private var seq: Int = 0

        fun setSeq(value: Int) = apply { seq = value }

        fun build(): HeartbeatCmd = HeartbeatCmd(seq = seq)
    }
}
