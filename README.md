# AI 角色陪伴 App 工程原型

这个 Android 原型研究角色如何记住一次对话。用户退出再打开应用，聊天和好感度应留在对应角色名下。切到另一个角色时，上一轮还没生成完的文字也不能跟过去。

> 2026-09-21 归档，保留历史实现与复现修订。仓库只读。请在自己的 fork 中进行改动，参考[贡献指南](CONTRIBUTING.md)和[安全说明](SECURITY.md)。

## 先分清三份状态

| 数据 | 去向 | 可以怎样观察 |
| --- | --- | --- |
| 消息、好感度、近期记忆 | Android 设备的 [Room 与记忆模块](android/app/src/main/java/com/aiyougame/companion/memory/) | 连续发送两条消息，退出重进，核对顺序和角色 |
| 设备账号、资料摘要、角色和购买记录 | [NestJS API](backend/src/) 与 [Prisma](backend/prisma/) 管理的测试库 | 首次注册后重启同一个后端，确认资料可读且读取没有改变更新时间 |
| 本轮输入和提示词 | [推理引擎](android/app/src/main/java/com/aiyougame/companion/llm/)配置的 Ollama 主机 | 比较无服务时的预设回复标识和模型在线时的逐段输出 |

“本地保存”只描述数据的存储位置。启用 HTTP 推理会向目标主机传送本轮输入以及含近期对话、偏好和关键事件的上下文。使用虚构的角色与对话即可完成演示。

## 路线一 · 用模拟器看一轮对话

需要 Node.js 22.12+、npm、JDK 17、Android SDK Platform 34、Build Tools 34.0.0 和 adb。默认构建无需 NDK、原生子模块或模型权重。以下为 Bash 示例，在全新检出目录执行。

**终端 A** 启动仅监听本机的演示后端。这里为每次演示创建新目录。仅对新建空库使用 `db push`，旧迁移文件含 PostgreSQL 语法。

```bash
cd backend
npm ci --ignore-scripts
export DEMO_DIR="$(mktemp -d)"
echo "$DEMO_DIR"
export DATABASE_URL="file:$DEMO_DIR/demo.db"
export JWT_SECRET="$(node -p "require('node:crypto').randomUUID()")"
export HOST=127.0.0.1 PORT=3000
npm run prisma:generate
npx --no-install prisma db push --skip-generate
npm run build
node dist/prisma/seed.js
node dist/main.js
```

**终端 B** 确认只连接了一个空白测试模拟器，然后从仓库根目录安装调试包。

```bash
adb devices
cd android
bash gradlew --max-workers=1 :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

1. 打开应用，首次启动向后端注册设备。模拟器通过 `10.0.2.2` 访问宿主机。种子库只有默认角色，使用角色列表顶栏的聊天图标进入。
2. 先不启动 Ollama。观察预设回复标识，连续发送两条不同内容，再退出重进。这样能独立检查会话恢复。
3. 如需真实推理，在自己的电脑上执行 `curl http://127.0.0.1:11434/api/tags` 查看已安装模型。重新构建时加 `-PollamaModel=实际模型名` 并重新安装。服务可达但模型不存在时会提示回复失败。
4. 演示结束后停止本次后端，按终端 A 打印的路径处理临时演示库。需要复查时保留同一数据库和启动环境。若重建空库，使用新的测试设备数据，避免旧会话引用失效账号。

USB 真机转发、清理方式及 ARM64 构建详见 [Android 本地演示](PHONE_DEMO_GUIDE.md)。`demoHost` 同时影响后端和模型地址。普通 HTTP 包只验证文字流程，语音和设备内推理需显式选择原生构建。

## 路线二 · 没有手机也可以复查

在仓库根目录运行以下命令。后端测试启动临时服务和 SQLite，Android 测试使用 MockWebServer 与 Robolectric。首次获取依赖需要联网。

```bash
(cd backend && npm ci --ignore-scripts && npm run prisma:generate && npm run build && npm test -- --runInBand)
(cd android && bash gradlew --max-workers=1 :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest)
```

`assembleDebugAndroidTest` 仅生成测试 APK。历史 `PerformanceTest` 中四个时间阈值用例仍被忽略。ARM64 调试包能构建，真机、ARMv7、真实模型速度、录音和支付未验证。

## 升级和账号合并

- 升级 Room v1 到 v2 前请另存应用数据。需要降级时，使用旧版应用和升级前的数据库副本。不要用清库掩盖升级失败。
- `POST /api/v1/auth/merge` 需要设备登录凭据和目标账号的 `targetToken`。成功后购买与资料在同一事务内合并，同名字段保留目标值，源设备账号被删除。设备聊天库不会随之转移。此操作没有逆向接口。
- 遇到 400 先检查旧客户端是否缺字段。401 表示凭据无效，403 需要核实身份归属或目标类型。409 需要区分重复购买和资料损坏。请用备份与测试账号复查，详见 [API 契约](docs/API_CONTRACT.md)。

## 工程资料

[系统设计](docs/ARCHITECTURE.md) · [数据库设计](docs/DATABASE.md) · [变更记录](CHANGELOG.md) · [历史测试记录](docs/TEST_REPORT.md) · [停用方案](archive/README.md)

早期阶段计划与批处理脚本保留了当时的环境。当前默认路径是 Ollama HTTP，JNI、llama.cpp 和 Whisper 属于可选实验。短信、Apple 登录和支付保留演示实现，不应接入真实订单或个人信息。第三方代码和模型沿用各自许可。
