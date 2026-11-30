# roboto_origin 通信接口规范 v1.0

## 一、通信基础

- **传输协议**：TCP
- **默认端口**：8899
- **数据格式**：UTF-8编码JSON，每条指令以换行符(\n)结尾
- **连接方式**：手机端作为客户端主动连接主控
- **心跳间隔**：2秒

## 二、通用指令格式

所有指令遵循以下JSON结构：

```json
{
  "cmd": "指令类型",
  "type": "表情类型（可选）",
  "duration": 1000,
  "force": false,
  "timestamp": 1234567890123,
  "seq": 1,
  "source": "指令来源",
  "data": {}
}
```

### 字段说明

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| cmd | string | 是 | 指令类型，见下文枚举 |
| type | string | 否 | 表情类型，expression指令必填 |
| duration | number | 否 | 表情持续时长(ms)，不填使用默认值 |
| force | boolean | 否 | 是否强制切换表情，默认false |
| timestamp | number | 是 | 毫秒级时间戳 |
| seq | number | 是 | 消息序列号，递增 |
| source | string | 是 | 指令来源标识 |
| data | object | 否 | 扩展数据字段 |

### 指令类型枚举

| cmd值 | 方向 | 说明 |
|-------|------|------|
| `expression` | 主控→手机 | 切换单个表情 |
| `sequence` | 主控→手机 | 播放表情序列 |
| `clear` | 主控→手机 | 清除表情，回到待机 |
| `ping` | 双向 | 心跳检测 |
| `pong` | 双向 | 心跳回应 |
| `status` | 手机→主控 | 设备状态上报 |
| `brightness` | 主控→手机 | 设置屏幕亮度 |

### 指令来源枚举

| source值 | 说明 |
|----------|------|
| `roboto_origin` | 主控系统 |
| `asr_module` | 语音识别模块 |
| `face_recognition` | 人脸识别模块 |
| `gamepad` | 手柄按键 |
| `expression_app` | 表情APP自身 |
| `system` | 系统 |

## 三、主控→手机 指令详情

### 3.1 切换表情 (expression)

触发单个表情切换。

**请求示例**：
```json
{
  "cmd": "expression",
  "type": "speaking",
  "duration": 3000,
  "force": false,
  "timestamp": 1690000000000,
  "seq": 1,
  "source": "asr_module"
}
```

**type字段可选值**：
| type值 | 对应表情 | 默认时长 | 自动回落 |
|--------|----------|----------|----------|
| `idle` | 待机 | 永久 | 否 |
| `blink` | 眨眼 | 200ms | 是 |
| `speaking` | 说话 | 永久 | 否 |
| `thinking` | 思考 | 永久 | 否 |
| `recognizing` | 识别中 | 永久 | 否 |
| `response` | 应答反馈 | 1000ms | 是 |

### 3.2 播放表情序列 (sequence)

按顺序播放一系列表情，用于Demo演示流程。

**请求示例**：
```json
{
  "cmd": "sequence",
  "timestamp": 1690000000000,
  "seq": 2,
  "source": "gamepad",
  "data": {
    "types": ["recognizing", "response", "idle"]
  }
}
```

**说明**：
- types数组按顺序执行
- 自动回落表情使用默认时长
- 非自动回落表情默认等待1.5秒后执行下一个

### 3.3 清除表情 (clear)

立即回到待机状态。

**请求示例**：
```json
{
  "cmd": "clear",
  "timestamp": 1690000000000,
  "seq": 3,
  "source": "roboto_origin"
}
```

### 3.4 设置亮度 (brightness)

手动设置屏幕亮度，覆盖自动亮度。

**请求示例**：
```json
{
  "cmd": "brightness",
  "timestamp": 1690000000000,
  "seq": 4,
  "source": "roboto_origin",
  "data": {
    "value": 0.8
  }
}
```

**说明**：
- value范围：0.0~1.0
- 设置后自动亮度调节暂停

## 四、手机→主控 指令详情

### 4.1 状态上报 (status)

APP定期上报当前运行状态。

**上报示例**：
```json
{
  "cmd": "status",
  "timestamp": 1690000000000,
  "seq": 100,
  "source": "expression_app",
  "data": {
    "device": "redmi_note_12_turbo",
    "status": "running",
    "current_expression": "idle",
    "brightness": 0.75,
    "battery_level": 85
  }
}
```

**状态字段说明**：
| 字段 | 类型 | 说明 |
|------|------|------|
| device | string | 设备型号 |
| status | string | 运行状态：running/error |
| current_expression | string | 当前表情 |
| brightness | number | 当前屏幕亮度 |
| battery_level | number | 电池电量百分比 |

### 4.2 心跳 (ping/pong)

双向心跳检测，2秒间隔。

## 五、典型交互流程

### 5.1 手柄触发Demo流程

```
手柄按键按下
    ↓
主控发送 sequence 指令
    ↓
APP按顺序播放：识别中 → 应答 → 待机
    ↓
APP上报状态变化
```

### 5.2 ASR语音交互流程

```
用户开始说话
    ↓
ASR模块发送 expression: thinking
    ↓
识别完成，开始播报
    ↓
ASR模块发送 expression: speaking
    ↓
播报结束
    ↓
ASR模块发送 expression: response
    ↓
1秒后自动回到待机
```

### 5.3 人脸识别流程

```
开始人脸检测
    ↓
人脸识别模块发送 expression: recognizing
    ↓
识别成功
    ↓
人脸识别模块发送 expression: response
    ↓
1秒后自动回到待机
```

## 六、错误处理

1. **连接断开**：手机端3秒后自动重连
2. **JSON解析失败**：忽略该条指令，日志记录
3. **未知指令**：忽略该条指令，日志记录
4. **优先级抢占**：低优先级表情请求被拒绝时不返回错误，静默处理

---

# RPO 头部控制通信协议（robothead 协议，Protobuf 二进制）

> 手机端（APP） ↔ 机器人头部控制器（板端）的通信接口规范
> 版本：v1.0（2026-11-30 新增心跳与板端失效保护约定）
> 协议定义文件：`app/src/main/proto/head_control.proto`

## 七、通信基础（robothead 协议）

| 项目 | 说明 |
|------|------|
| 传输协议 | TCP，长连接，手机端作为客户端主动连接 |
| 默认端口 | 8765 |
| 封包格式 | `[4字节大端序长度头][Protobuf 二进制数据]` |
| 长度字段 | int32 大端序，表示后续 Protobuf 数据的字节数 |
| 编码方式 | Protobuf 手写编解码（手机端无 protoc 生成代码，字段编号以 .proto 文件为准） |
| 心跳间隔 | 300ms（手机端发送） |

## 八、统一消息封装 PhoneMessage

手机 → 板端的所有下行消息统一封装为 `PhoneMessage`，使用 protobuf `oneof` 语义：
**一条消息的 payload 只能是以下四者之一**。

```protobuf
message PhoneMessage {
  oneof payload {
    FaceOffset face         = 1;  // 人脸追踪数据（约50Hz）
    HeadControlCmd command  = 2;  // 情绪/表情指令（低频）
    BodyMotionCmd body      = 3;  // 身体动作指令（低频）
    HeartbeatCmd heartbeat  = 4;  // 心跳保活（300ms，触发板端失效保护）
  }
}
```

| field | 类型 | 方向 | 频率 | 说明 |
|-------|------|------|------|------|
| 1 | FaceOffset | 手机 → 板端 | ~50Hz | 人脸偏移数据 `ox/oy/confidence`，板端据此跟踪人脸 |
| 2 | HeadControlCmd | 手机 → 板端 | 低频 | 情绪指令 `emotion`，板端按动作库执行点头/摇头等动作 |
| 3 | BodyMotionCmd | 手机 → 板端 | 低频 | 身体动作指令 `motion`，板端按 beyondmimic 动作库执行 |
| 4 | HeartbeatCmd | 手机 → 板端 | 300ms | 心跳保活，**不承载业务数据**，见第九节 |

## 九、心跳协议

### 9.1 HeartbeatCmd 定义

```protobuf
message HeartbeatCmd {
  uint32 seq = 1;  // 心跳序号，手机端自增，便于板端统计与调试丢包
}
```

### 9.2 手机端行为

- TCP 连接建立后，手机端每 **300ms** 发送一条 `PhoneMessage(heartbeat=HeartbeatCmd(seq=n))`，`seq` 从 1 自增。
- 心跳与 face/command/body 共用同一发送通道，但 oneof 独立，互不影响；**心跳不打断 50Hz face 发送节奏**。
- 手机端看门狗：连续 **2s** 未收到板端**任何回包**（含 DeviceFeedbackEvent 或任何其他上行帧），判定连接静默失效，立即关闭当前连接并触发自动重连（重连间隔 3s）。
  - 该判据用于发现"TCP 层连上但应用层无响应"的静默故障——接收循环为无限阻塞读，无心跳回包时无法察觉断连。

### 9.3 板端应答要求（板端必须实现）

- 板端收到 `heartbeat=4` 的 PhoneMessage 后，应回送**任意一条上行帧**作为存活应答
  （推荐直接回一帧 `DeviceFeedbackEvent`，或专用心跳应答帧）。
- 应答频率应与心跳匹配（每个心跳周期至少回一次），否则手机端会在 2s 后判定断连。

### 9.4 时序约定

```
手机                                   板端
 │ ── heartbeat(seq=1) ──▶              │
 │ ── heartbeat(seq=2) ──▶              │
 │ ◀── 应答帧 ───────────────────────── │   ← 任一回包即刷新存活
 │ ── heartbeat(seq=3) ──▶              │
 │ ◀── 应答帧 ───────────────────────── │
 │     （若 2s 无任何回包：判定断连，   │
 │       关闭连接 → 3s 后自动重连）      │
```

## 十、板端失效保护约定（板端必须实现，本文档仅为约定，手机端不实现）

- 板端在**连续 500ms 未收到手机端任何下行消息**（含心跳、face、command、body 中任意一种）时，
  应执行失效保护：**电机缓动回中、停止当前跟踪/动作**，避免"链路已断但电机持续动作"的失控状态。
- 心跳（300ms < 500ms）天然满足该约定：只要链路正常，板端不会进入失效保护。
- 板端处理心跳时不得打断 50Hz face 数据的接收与跟踪逻辑。

## 十一、上行消息与旧固件兼容性

### 11.1 板端 → 手机上行消息

板端向手机上报传感器交互事件，封装为 `DeviceFeedbackEvent`：

```protobuf
message DeviceFeedbackEvent {
  int32  event_code    = 1;  // 1=拍打头部 2=触摸脸部 3=机身晃动
  float  sensor_value  = 2;  // 传感器数值
  bool   device_online = 3;  // 设备在线状态
}
```

### 11.2 旧板端固件兼容性

- **旧板端固件不识别 `heartbeat=4`**：protobuf 解码时会跳过未知字段，不会报错，心跳帧被静默忽略。
- 旧固件特征是**收包但不回包**，手机端看门狗将在 2s 后误判断连并反复重连。
  针对此类场景，手机端提供配置开关 `headControl.boardFailSafeEnabled`（默认 `true`）：
  - `true`：启用 2s 无回包看门狗（要求板端实现应答，见 9.3）
  - `false`：关闭看门狗，仅依赖 TCP 层断开检测（兼容旧板端固件）
- 建议：升级板端固件实现心跳应答后保持默认开启。

## 十二、错误处理（robothead 协议）

1. **连接断开**：手机端 3s 后自动重连
2. **帧长度非法**（长度头 ≤0 或 >65536）：跳过该帧继续读取
3. **Protobuf 解析失败**：记录日志，跳过该帧
4. **发送失败**：标记连接为 ERROR，触发自动重连
5. **看门狗超时**：强制断开并重连（见 9.2）
