# 在 fork 中复现和改进角色陪伴原型

原仓库已归档。以下流程供维护个人副本或在接受贡献的 fork 中提交变更时使用。建议把 Android、后端与模型分开排查，先定位状态究竟由哪一端写入。

## 从一个可观测的问题开始

| 症状 | 可从这里补测试 | 需要同时验证 |
| --- | --- | --- |
| 切换角色后还有旧回复追加 | [ChatViewModelTest](android/app/src/test/java/com/aiyougame/companion/ui/chat/ChatViewModelTest.kt) | 旧流取消、迟到片段、快速连续发送与重进页面 |
| 输出截断或重复 | [OllamaEngineTest](android/app/src/test/java/com/aiyougame/companion/llm/OllamaEngineTest.kt) | 分段、结束标记、错误响应与空回复，原生分支另验跨片段 UTF-8 |
| 升级后消息消失 | [AppDatabaseMigrationTest](android/app/src/test/java/com/aiyougame/companion/memory/db/AppDatabaseMigrationTest.kt) | 从旧表带数据升级，重开后比较主键、角色归属和消息顺序 |
| 读取资料改变时间 | [同步服务测试](backend/src/sync/__tests__/sync.service.test.ts)与[客户端仓库测试](android/app/src/test/java/com/aiyougame/companion/data/repository/SyncRepositoryTest.kt) | 无修改的连续读取不改变更新时间，真实修改可以被客户端看到 |
| 合并失败后购买归属改变 | [合并事务测试](backend/src/auth/__tests__/account-merge.test.ts) | 缺凭据、身份不符、购买冲突、损坏资料和回滚后重读 |

写失败样例时用假的设备 UUID、虚构角色和测试目录。时间、消息与事件顺序应可重复。先确认修改前出现相同问题，再在最终代码复跑相关套件。

## 后端与客户端分别检查

从根目录准备 Node.js 22.12+ 和 npm，在 Bash 中执行。测试库由测试夹具管理，勿配置现有业务库。

```bash
(
  cd backend
  npm ci --ignore-scripts
  npm run prisma:generate
  npm run build
  npm test -- --runInBand
)
```

Android 需要设置 JDK 17 与 SDK 34。以下命令使用普通 HTTP 构建，默认无需本地模型。

```bash
(
  cd android
  bash gradlew --max-workers=1 :app:testDebugUnitTest :app:testReleaseUnitTest
  bash gradlew --max-workers=1 :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
)
```

仅筛选数据库用例时可以在 `android/` 中执行 `bash gradlew :app:testDebugUnitTest --tests '*AppDatabaseMigrationTest'`。提交流程应继续执行受影响的完整测试。记录 Lint 警告和被忽略用例。若变更触及界面、生命周期或权限，按[演示指南](PHONE_DEMO_GUIDE.md)在单独设备复查，并说明实际安装和运行了哪种包。

## 跨端契约

- 检查 [API 契约](docs/API_CONTRACT.md) 与 [Prisma 模型](backend/prisma/schema.prisma)。JWT 的 `exp` 和 `expiresAt` 使用 Unix 秒，`paidAt` 和资料的 `updatedAt` 使用毫秒。保留旧时间格式样本，验证 Android 解码。
- 改动购买或合并时，用两个独立测试账号。分别核读 HTTP 状态码、购买数、目标资料和源账号是否仍在。事务失败时任何一侧都不能出现半次迁移。
- 修改模型接入时分别试服务不可达、服务正常但模型名错误、正常返回和用户中途切换角色。把预设回复结果单独记录，避免当作真实推理证据。

## 可选原生构建

仅在修改 CMake、JNI 或语音路径时准备仓库锁定的子模块、NDK 27.1.12297006 和 CMake 3.22.1。示例只生成 ARM64 调试包。先检查 [.gitmodules](.gitmodules) 中的依赖来源。

```bash
git submodule update --init
(cd android && CMAKE_BUILD_PARALLEL_LEVEL=2 bash gradlew --max-workers=1 :app:assembleDebug -Pandroid.injected.build.abi=arm64-v8a -PollamaEnabled=false)
```

构建、动态库装载、模型实际生成与录音应分别报告。不要提交模型、录音、调试签名材料或下载缓存。

## 提交给下游维护者

摘要写出用户看到的变化，正文附最短操作顺序、修复前后结果、命令、工具链版本和未覆盖设备。涉及迁移时附兼容矩阵和恢复方案，同时更新 [CHANGELOG](CHANGELOG.md) 和相关契约。公开前按[安全说明](SECURITY.md)检查附件。
