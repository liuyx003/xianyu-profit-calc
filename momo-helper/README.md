# 陌陌助手 (Momo Helper)

让云端 AI agent 通过无障碍服务操作安卓手机上的陌陌：看附近的人、打招呼、读消息列表、回消息。手机只装一个壳当手和眼，大脑在云端。

## 架构

```
云端 AI agent ──HTTP──▶ server/server.py（中继） ──MQTT over WSS──▶ 手机 BridgeService
                                                                    │
                                                              无障碍服务操作陌陌
```

- 手机端：Kotlin，AccessibilityService + 通知监听 + 前台 BridgeService；可选 Shizuku 通道做锁屏 PIN 解锁（PIN 只存在手机本地加密存储，只输进系统锁屏）。
- 中继：Python，HTTP API 给 agent 调用，MQTT（默认公共 broker `broker.emqx.io:8084`，WSS）连手机；载荷 AES-256-GCM 加密，密钥由令牌派生。
- 令牌与主题前缀运行时生成/填写，不写死在代码里。

## 能力

- `list_nearby`：附近的人列表（名字、年龄、距离、在线状态）
- `open_nearby_chat`：打开附近某人的聊天，可带一句打招呼直接发
- `list_conversations`：消息列表
- `read_chat`：读聊天记录（截图 + ML Kit 中文 OCR，聊天文字不在无障碍树里）
- `send_text`：给已有会话发消息
- `home`：退回陌陌主页
- `unlock`：Shizuku 通道输 PIN 解锁
- 每日新打招呼上限（默认 5 个，回复不占名额）

## 运行

1. 服务端：`cd server && ./start.sh`，首次运行自动生成 `token.txt` / `topic.txt`（切勿提交到仓库）。
2. 手机装好 App，授予无障碍、通知监听、忽略电池优化；在 App 里填中继的主题前缀与令牌，启动服务。
3. 调用方：`python3 momo_cmd.py <action> '<json params>'`，或直接调中继 HTTP API（`POST /api/muse/command`，Bearer 令牌）。

构建：`app/build.sh`（手动流水线，需要 JDK 17 与 Android SDK build-tools；签名密钥自备，`debug.keystore` 不入库）。

## 注意

- 自动化操作陌陌有封号风险，自行承担。
- 不要把 `token.txt`、`topic.txt`、`server/data/`、聊天记录提交到任何仓库。
