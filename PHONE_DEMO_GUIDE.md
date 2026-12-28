# Android 本地演示

首次启动需要 NestJS 后端完成匿名设备注册。Android 默认通过模拟器的 `10.0.2.2` 访问电脑，真机可通过 USB 反向端口转发。默认构建使用 Ollama HTTP，不编译 JNI，也不下载手机端模型。旧 NDK 演示脚本见 [archive/](archive/)。

## 1. 在电脑上启动隔离的演示后端

需要 Node.js 22.12 或更高版本和 npm。以下命令在仓库根目录的 Bash 终端中运行。SQLite 文件保存在新建的临时目录内，测试用签名密钥只对本次启动生效。

```bash
cd backend
npm ci --ignore-scripts
export DEMO_DIR="$(mktemp -d)"
export DATABASE_URL="file:$DEMO_DIR/demo.db"
export JWT_SECRET="$(node -p "require('node:crypto').randomUUID()")"
export HOST=127.0.0.1 PORT=3000
npm run prisma:generate
npx --no-install prisma db push --skip-generate
npm run build
node dist/prisma/seed.js
node dist/main.js
```

仅对新建的空库使用 `db push`。当前 `prisma/schema.prisma` 使用 SQLite，旧迁移 SQL 留有 PostgreSQL 语法，无法直接用于新建 SQLite 演示库。请保留终端中的临时目录路径，以便演示后清理。重建空库时也要使用全新的测试设备数据，避免旧的本地登录状态指向已删除的用户。

## 2. 可选的 Ollama 服务

电脑上启动已有的 Ollama 服务，并用 `curl http://127.0.0.1:11434/api/tags` 确认模型名称。通过 `-PollamaModel=模型名称` 选用自己已有的本地模型。缺省名称沿用历史配置。启动时无法连接 Ollama 会进入带标识的预设回复模式，恢复服务后重新进入聊天页。服务可用但模型不存在时会提示回复失败。

聊天原文和好感度保存在设备的 Room 数据库中。HTTP 推理会把本轮文字和包含近期对话、偏好与关键事件的提示词发给配置的 Ollama 主机。请仅在可信电脑上用虚构内容测试。后端资料同步是另一条链路，见 [API 契约](docs/API_CONTRACT.md)。

## 3. 编译并安装

准备 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 和 adb。设置 `JAVA_HOME` 与 `ANDROID_HOME` 后，另开一个 Bash 终端进入仓库根目录。以下命令适用于已启动的 Android 模拟器。将 `MODEL` 改为第 2 步中的模型名。只体验预设回复时可以省略 `-PollamaModel` 参数。

```bash
cd android
MODEL=your-local-model
bash gradlew :app:assembleDebug -PollamaModel="$MODEL"
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

用测试手机时请改用下面的命令。先确认 adb 只连接了目标测试设备，且设备上没有需要保留的同名应用数据。无需开放电脑的局域网端口。

```bash
cd android
MODEL=your-local-model
adb reverse tcp:3000 tcp:3000
adb reverse tcp:11434 tcp:11434
bash gradlew :app:assembleDebug -PdemoHost=127.0.0.1 -PollamaModel="$MODEL"
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`-PdemoHost` 同时配置后端和 Ollama 地址，只允许原网络策略中的模拟器或回环地址。Windows 可在已配置环境变量的终端中用 `gradlew.bat` 替换 `bash gradlew`。

## 4. 手动核对与恢复

1. 打开应用，确认首次注册成功并显示角色列表。种子数据仅包含默认角色。在演示构建中可使用角色列表顶栏的聊天图标进入。
2. 快速发送两条不同的文字，检查两轮回复各自在原位置结束。退出再进入，检查消息顺序。
3. 如有多个测试角色，在生成过程中切换角色，检查旧回复没有追加到新会话。
4. 停止本次启动的后端，清理演示临时目录。用过 USB 转发时分别执行 `adb reverse --remove tcp:3000` 和 `adb reverse --remove tcp:11434`，仅移除本次添加的映射。

原生 llama.cpp 与 Whisper 为历史实验。只有显式设置 `-PbuildNative=true` 或 `-PollamaEnabled=false` 才会启用 CMake 并需要仓库锁定的子模块（`git submodule update --init`）、NDK 27.1.12297006 和 CMake 3.22.1，运行推理还需要与设备兼容的本地模型文件。默认 HTTP 演示只覆盖文字，不声明麦克风权限。只有显式启用原生构建时才会声明录音权限，开始录音前仍需用户同意。语音输入和图片理解不在默认验证范围内。

以下为可选的 ARM64 调试包构建命令，从仓库根目录执行。模型不会在编译时下载。此包不包含已验证的模型、语音或真机运行结果。

```bash
git submodule update --init
(cd android && CMAKE_BUILD_PARALLEL_LEVEL=2 bash gradlew --max-workers=1 :app:assembleDebug -Pandroid.injected.build.abi=arm64-v8a -PollamaEnabled=false)
```

归档原型中的短信没有接入发送商，Apple 身份校验与支付验证也没有完成生产接入。勿使用真实个人信息、订单或付款。
