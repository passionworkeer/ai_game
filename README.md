# AI 角色陪伴 App 工程原型

> **归档日期：2026-09-21。** 本项目停止主动维护，作为 AI 角色陪伴 App 的工程原型公开保留。历史计划不代表所有功能已实现或完成真机验证；欢迎 fork 后自行研究与更新。

仓库保留 Android 客户端、NestJS 后端、角色提示词、记忆模块与本地模型接入实验。归档前于 2026-04-14 接入 Ollama HTTP 引擎，后续复现修订见 [CHANGELOG.md](CHANGELOG.md)。早期 JNI / NDK 方案的部分脚本已移至 `archive/`。

## 在本地复现

完整启动步骤见 [Android 本地演示](PHONE_DEMO_GUIDE.md)。首次登录依赖本地 NestJS 后端。没有推理服务时应用会标注预设回复模式。聊天记录保存在设备端，启用 Ollama 后会向目标主机发送本轮输入和上下文摘要。

以下命令从仓库根目录运行。后端测试会建立临时 SQLite 库、调用环回地址上的 NestJS 服务，并在结束时清理测试库。Android 的网络测试使用 MockWebServer，数据库升级测试使用 Robolectric。首次安装需要下载构建工具和依赖，不需要实际账户、模型、手机或 NDK。

```bash
# Node.js 22.12+ 和 npm
(cd backend && npm ci --ignore-scripts && npm run prisma:generate && npm run build && npm test -- --runInBand)

# JDK 17 和 Android SDK 34
(cd android && bash gradlew --max-workers=1 :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest)
```

界面测试在 Robolectric 上检查聊天、角色列表和购买结果。生成 Android 测试包不会自动连接手机。历史 `PerformanceTest` 的四个时间阈值用例仍保留忽略标记，不能从这些测试推断真机性能。

账号迁移现在要求同时确认设备账号和目标账号。旧客户端缺少目标登录凭据时，服务会返回校验错误并保留原数据。使用任何历史数据前先备份，具体兼容范围见 [API 契约](docs/API_CONTRACT.md)。

## 阅读入口

| 内容 | 位置 |
|------|------|
| Android 客户端与构建配置 | [android/](android/) |
| NestJS 后端与 Prisma 数据模型 | [backend/](backend/) |
| Ollama HTTP 接入与本地演示步骤 | [PHONE_DEMO_GUIDE.md](PHONE_DEMO_GUIDE.md) |
| 变更记录与历史设计决策 | [CHANGELOG.md](CHANGELOG.md) |
| 系统设计 | [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) |
| API 契约 | [docs/API_CONTRACT.md](docs/API_CONTRACT.md) |
| 数据库设计 | [docs/DATABASE.md](docs/DATABASE.md) |
| 历史测试记录 | [docs/TEST_REPORT.md](docs/TEST_REPORT.md) |
| 已停用的方案与脚本 | [archive/README.md](archive/README.md) |

## 历史状态与复现边界

- `docs/README.md` 等早期文档仍保留 Phase 0 / Phase 1 排期；当前代码与后续进展请结合变更日志和实际源码查看。
- 默认使用 HTTP 推理。原生 JNI、手机端语音和真实模型性能需要在相应设备上另行验证。历史测试记录仅对应当时的环境与代码。
- 短信、Apple 登录和支付模块保留演示实现。后端默认只监听本机回环地址，请勿将其作为线上服务或使用真实订单。
- 模型权重和本地运行配置需要自行准备；第三方代码、模型与材料继续遵循其原有许可与使用条件。
