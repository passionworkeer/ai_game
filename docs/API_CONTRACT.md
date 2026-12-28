# API 合同

> 本页保留原型的接口结构，列出归档修订后的本地演示约束。真实支付、短信发送和 Apple 身份验证均未完成生产接入。

---

## 基本信息

| 字段 | 值 |
|------|------|
| Base URL（测试）| `http://localhost:3000/api/v1` |
| 演示监听地址 | 默认 `127.0.0.1:3000`，由 `HOST` 和 `PORT` 调整 |
| 协议 | REST |
| 认证 | JWT Bearer Token（设备匿名）|
| 编码 | UTF-8 |
| Content-Type | `application/json` |

---

## 认证方式

角色列表、购买、资料同步和账号迁移等接口通过下列 Header 携带本服务签发的 JWT。账号迁移还需要目标账号的登录凭据。

```
Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
```

`expiresAt` 与 JWT 的 `exp` 一致，单位为 Unix 秒，有效期由 `JWT_EXPIRES_IN` 控制。Android 仍支持读取旧版毫秒时间戳。购买请求的 `paidAt` 和资料响应的 `updatedAt` 则以毫秒表示。

JWT Payload 示例
```json
{
  "sub": "user_uuid",
  "deviceId": "client_generated_uuid_v4",
  "iat": 1719840000,
  "exp": 1751376000
}
```

---

## 统一响应格式

**成功：**
```json
{
  "success": true,
  "data": { ... }
}
```

**失败：**
```json
{
  "success": false,
  "error": {
    "code": "ERROR_CODE",
    "message": "人类可读错误信息"
  }
}
```

---

## 错误码

| code | HTTP | 说明 |
|------|------|------|
| INVALID_DEVICE_ID | 400 | 设备 ID 格式错误（需 UUID v4）|
| VALIDATION_ERROR | 400 | 请求参数校验失败 |
| UNAUTHORIZED | 401 | JWT 无效或过期 |
| NOT_FOUND | 404 | 请求的路由或资源不存在 |
| CHARACTER_NOT_FOUND | 404 | 角色不存在 |
| ALREADY_PURCHASED | 409 | 已购买，不能重复购买 |
| PURCHASE_VERIFY_FAILED | 422 | 支付验证失败（金额不足/签名错误）|
| USER_NOT_FOUND | 404 | 用户不存在 |
| INTERNAL_ERROR | 500 | 服务器内部错误 |

---

## 接口清单

| 方法 | 路径 | 认证 | 说明 |
|------|------|------|------|
| POST | `/auth/device` | — | 设备匿名注册 |
| POST | `/auth/merge` | 设备 JWT 和目标 JWT | 合并设备账号的购买与资料摘要 |
| GET | `/characters` | JWT | 角色列表 |
| POST | `/purchase/verify` | JWT | 购买验证（Phase 1 简化）|
| GET | `/purchases` | JWT | 已购角色列表 |
| GET | `/sync/:userId` | JWT | 拉取云端备份 |
| POST | `/sync/:userId` | JWT | 上报本地记忆 |

---

## 接口详情

### POST /auth/device

设备匿名注册，获取 JWT。

**请求：**
```json
{
  "deviceId": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
  "clientVersion": "1.0.0",
  "platform": "android"
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| deviceId | string | ✅ | 客户端生成 UUID v4，存 Android Keystore |
| clientVersion | string | ❌ | App 版本号，默认 "1.0.0" |
| platform | string | ✅ | `android` 或 `ios` |

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "expiresAt": 1751376000,
    "userId": "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
  }
}
```

---

### POST /auth/merge

请求头携带源设备账号的 Bearer JWT。请求体包含以下字段。请勿记录或提交实际凭据。

| 字段 | 要求 |
|------|------|
| `deviceId` | 已登录设备账号的本地标识 |
| `targetType` | `phone` 或 `apple` |
| `targetToken` | 完成目标账号登录后由同一服务签发的有效 JWT，最长 4096 个字符 |

服务验证目标登录凭据，在同一事务中核对两个账号及归属，转移购买记录，按顶层键合并 `profileJson`，最后删除源设备账号。相同字段保留目标账号的值，昵称也保留目标账号的值。响应 `data` 包含 `mergedUserId`、目标账号的 `purchaseCount` 总数和序列化的 `profileJson`。设备上的聊天数据库不参与此操作。

旧版只有 `deviceId` 和 `targetType` 的请求返回 400。登录凭据验证失败返回 401，设备归属或目标类型不符返回 403。重复角色购买返回 409 `PURCHASE_CONFLICT`，旧资料无法解析为对象时返回 409 `PROFILE_CONFLICT`。任何一步失败均不提交迁移。成功后没有逆向迁移接口，恢复需要使用合并前的独立备份。请只用一次性演示账号和临时数据库。

---

### GET /characters

获取角色列表（含是否已购买）。

**请求：**
```
GET /characters
Authorization: Bearer <token>
```

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "characters": [
      {
        "id": "uuid",
        "code": "gu_chen",
        "name": "顾晨",
        "description": "用户从小认识的温柔青梅竹马...",
        "price": 5800,
        "previewUrl": "[待配置] characters/gu_chen/preview.png",
        "isOwned": false
      }
    ]
  }
}
```

| 字段 | 类型 | 说明 |
|------|------|------|
| id | string | 角色 UUID |
| code | string | 角色代码，对应资源目录名 |
| name | string | 显示名称 |
| description | string | 展示用描述 |
| price | int | 价格（单位：分，5800=58元）|
| previewUrl | string | 预览图 URL |
| isOwned | boolean | 当前用户是否已购买 |

---

### POST /purchase/verify

本地购买演示只记录状态，不验证真实渠道签名。仅接受 `wechat`、`alipay`、`apple` 三种渠道。`paidAmount` 为非负整数分，`paidAt` 为非负整数毫秒时间戳。格式错误返回 400，金额低于角色价格返回 422。

**请求：**
```json
{
  "characterId": "uuid",
  "channel": "alipay",
  "channelOrderId": "202604091234567890",
  "paidAmount": 5800,
  "paidAt": 1719840000000,
  "signature": "base64_sign_data"
}
```

| 字段 | 类型 | 必填 | 说明 |
|------|------|------|------|
| characterId | string | ✅ | 角色 UUID |
| channel | string | ✅ | `wechat` / `alipay` / `apple` |
| channelOrderId | string | ❌ | 渠道订单号 |
| paidAmount | int | ✅ | 支付金额（分），需 ≥ 角色价格 |
| paidAt | long | ✅ | 支付时间戳（毫秒）|
| signature | string | ❌ | 渠道签名（Phase 2 必填）|

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "purchaseId": "uuid",
    "status": "completed",
    "modelUrl": "[待配置] characters/gu_chen/model.gguf"
  }
}
```

> Phase 1：`modelUrl` 返回明文下载地址。Phase 2 才接入 AES-256 加密。

同一用户和角色的并发请求只有第一张成功写入的订单生效。失败的重试不会覆盖首张订单的金额、渠道或订单号。

**409 ALREADY_PURCHASED：**
```json
{
  "success": false,
  "error": { "code": "ALREADY_PURCHASED", "message": "已购买此角色" }
}
```

---

### GET /purchases

查询当前用户已购买的角色。

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "purchases": [
      {
        "characterId": "uuid",
        "characterCode": "gu_chen",
        "characterName": "顾晨",
        "paidAt": "2026-04-09T12:00:00Z"
      }
    ]
  }
}
```

---

### GET /sync/:userId

拉取云端备份（仅结构化摘要，聊天原文永不上传）。

`updatedAt` 表示账号记录最近一次内容变更的 Unix 毫秒时间戳。读取、提交空对象和更新活跃时间均保留该值。两次同步之间如果没有其他账号变更，GET 返回的时间戳与 POST 回执一致。

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "nickname": "小鱼",
    "profileJson": {
      "likes": ["奶茶", "猫", "漫威电影"],
      "dislikes": ["香菜", "早起"],
      "currentMood": "stressed",
      "importantDates": { "birthday": "0312", "anniversary": "0601" }
    },
    "keyEvents": [],
    "updatedAt": 1719840000000
  }
}
```

> 当前实现返回的 `keyEvents` 固定为空数组。聊天用的 Ollama HTTP 请求包含对话上下文，独立于本同步接口。

---

### POST /sync/:userId

客户端应在用户同意后上报结构化摘要。`profileJson` 可包含字符串数组 `likes`、`dislikes`，字符串 `currentMood` 和字符串值映射 `importantDates`，兼容旧版字符串字段 `mood` 及 `theme`。未知字段或错误类型返回 400。聊天原文与好感度没有同步字段。提交 `profileJson` 会替换服务端摘要，仅修改昵称时应省略 `profileJson`。

**请求：**
```json
{
  "nickname": "小鱼",
  "profileJson": {
    "likes": ["奶茶", "猫"],
    "dislikes": ["香菜"],
    "currentMood": "neutral",
    "importantDates": { "birthday": "0312" }
  }
}
```

**响应 `200`：**
```json
{
  "success": true,
  "data": {
    "updatedAt": 1719840000000
  }
}
```

---

## 环境变量

```bash
DATABASE_URL="file:./demo.db"
HOST=127.0.0.1
JWT_SECRET="replace_with_minimum_32_char_secret"   # 生产环境至少 32 字符
JWT_EXPIRES_IN="365d"
PORT=3000
NODE_ENV="development"
```

---

## 本地开发

```bash
# 1. 启动 PostgreSQL（Docker）
docker run --name aiyougame-db \
  -e POSTGRES_PASSWORD=password \
  -e POSTGRES_DB=aiyougame_dev \
  -p 5432:5432 \
  -d postgres:16

# 2. 安装依赖
cd backend && npm install

# 3. 初始化数据库
npx prisma db push

# 4. 种子数据
npx prisma db seed   # 创建"顾晨"角色

# 5. 启动
npm run start:dev

# 验证
curl -X POST http://localhost:3000/api/v1/auth/device \
  -H "Content-Type: application/json" \
  -d '{"deviceId":"test-uuid-1234","clientVersion":"1.0.0","platform":"android"}'
```
