# Nekogram Private Protocol (NP/1)

自建后端使用的私有协议：**HTTPS REST + WebSocket**，JSON 字段统一 camelCase。
它不实现 Telegram MTProto；Nekogram fork 的网络层按本协议重写，UI 仍保留 Nekogram 设计。

- Base URL：`http(s)://<host>/api/v1`
- 鉴权：`Authorization: Bearer <token>`（除注册、登录、health、媒体下载外）
- 错误格式：`{ "error": { "code": "bad_request|unauthorized|forbidden|not_found|conflict|internal", "message": "..." } }`
- 时间戳：Unix 毫秒（int64）
- 媒体上限：25 MB/文件（`POST /media` 原始字节流）

## 1. 认证与用户

| 方法 | 路径 | 请求 | 响应 |
|---|---|---|---|
| GET | `/health` | - | `{ok, service, time}` |
| POST | `/auth/register` | `{username, password, displayName?, inviteCode?}` | `201 {user, token}`；首个注册用户自动成为 `isSuperAdmin` |
| POST | `/auth/login` | `{username, password}` | `{user, token}` |
| GET | `/users/me` | - | `User` |
| PATCH | `/users/me` | `{displayName?, bio?}` | `User` |
| GET | `/users/search?q=` | - | `{users: [User]}` |
| GET | `/users/{id}` | - | `User` |

`User = {id, username, displayName, bio, isAdmin, isSuperAdmin, createdAt}`

## 2. 会话

| 方法 | 路径 | 请求 | 说明 |
|---|---|---|---|
| GET | `/chats` | - | 返回当前用户的 `{chats:[Chat]}`，按 `updatedAt` 倒序 |
| POST | `/chats` | dm: `{kind:"dm", userId}`；group: `{kind:"group", title, memberIds?}`；channel: `{kind:"channel", title, username?, about?}` | 创建或复用 DM；返回 `{chat}` |
| GET | `/chats/{id}` | - | `{chat, members:[{user, role, joinedAt, lastReadId}]}` |
| POST | `/chats/{id}/members` | `{userIds:[...]}` | 仅 owner/admin |
| DELETE | `/chats/{id}/members/{uid}` | - | 自己退出，或 owner/admin 移除他人 |
| POST | `/channels/join` | `{username}` | 通过公开用户名加入频道 |
| POST | `/chats/{id}/read` | `{lastReadId?}` | 不传则标记到最新消息 |
| POST | `/chats/{id}/typing` | - | 广播 typing |

`Chat = {id, kind:"dm|group|channel", title, rawTitle, username, about, ownerId, createdAt, updatedAt, memberCount, myRole, lastReadId, unreadCount, lastMessage, peer?}`
其中 DM 的 `title`/`peer` 是对方用户；`myRole = owner|admin|member`。

## 3. 消息

| 方法 | 路径 | 请求 | 说明 |
|---|---|---|---|
| GET | `/chats/{id}/messages?beforeId=&limit=` | - | `{messages:[Message], hasMore}`，只返回未删除消息，按 id 升序 |
| POST | `/chats/{id}/messages` | `{text?, clientMsgId?, replyToId?, mediaId?, type?, ttlSeconds?, burnMode?, viewOnce?}` | 频道仅 owner/admin 可发；`clientMsgId` 幂等：同会话同发送者重复提交返回原消息（HTTP 200） |
| PATCH | `/messages/{id}` | `{text}` | 仅发送者；保存旧版本到 `versions`，`version+1` |
| DELETE | `/messages/{id}` | - | 发送者或群主/管理员；客户端收到 `message.delete` 后移除，服务端默认保留原文 |
| GET | `/messages/{id}/versions` | - | 发送者、管理员可看；`editHistoryPublic=true` 时所有会话成员可看 |

`Message = {id, chatId, senderId, sender:{id,username,displayName}, type, text, media, replyToId, clientMsgId, createdAt, editedAt, deletedAt, deletedBy, isDeleted, version}`

`type` 取值：`text | photo | video | voice | video_note | file`。

**删除语义（默认 `deleteKeepOriginal=true`）**
- 普通客户端历史接口不再返回被删消息；通过 WS 收到 `message.delete` 后本地删除。
- 数据库保留原行、原文、媒体引用与编辑版本，供管理员审计接口查看。
- 关闭 `deleteKeepOriginal` 后再删除会清空正文、媒体引用和编辑历史。
- 阅后即焚/过期字段当前仅接收，不物理清除原文；后续可基于相同审计策略扩展。

## 4. 媒体

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/media` | 原始字节 body；Header：`Content-Type`、`X-File-Name`（percent-encoded）。返回 `Media {id, filename, mime, size, url}` |
| GET | `/media/{id}` | 下载原始字节（当前不带鉴权，便于 `<img>`/播放器直链；上线前建议加签名 URL） |

## 5. WebSocket

连接：`ws(s)://<host>/api/v1/ws?token=<token>`

客户端 → 服务端：
- `{"type":"ping"}` → `{"type":"pong","data":{"time":...}}`
- `{"type":"typing","data":{"chatId":123}}`
- `{"type":"read","data":{"chatId":123,"lastReadId":45}}`
- 也支持原生 WebSocket ping 帧；服务端每 25 秒发送 ping。

服务端 → 客户端事件（`type` + `data`）：
- `hello`：`{userId, time}`
- `message.new` / `message.edit`：`{chatId, message}`
- `message.delete`：`{chatId, messageId, deletedBy, deletedAt}`
- `typing`：`{chatId, userId, displayName}`
- `read.update`：`{chatId, userId, lastReadId}`
- `presence`：`{userId, online}`
- `chat.new`：`{chat}`
- `member.update`：`{chatId, added?, removed?}`
- `chat.deleted`：`{chatId}`（被移出会话时发给被移除者）
- `error`：`{message}`

## 6. 管理员审计

所有 `/admin/*` 需要 `isAdmin=true`；修改开关需要 `isSuperAdmin=true`（首个注册用户）。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/admin/audit/config` | 读取 5 个开关 |
| PUT | `/admin/audit/config` | 修改：`{adminViewDeleted?, adminViewDm?, adminViewGroupChats?, deleteKeepOriginal?, editHistoryPublic?}` |
| GET | `/admin/audit/chats` | 全部会话列表（按 `adminViewDm` / `adminViewGroupChats` 过滤），带 `messageCount`、`deletedCount`；DM 附带成员 |
| GET | `/admin/audit/chats/{id}/messages?beforeId=&limit=` | 管理员查看会话消息；`adminViewDeleted=true` 时包含被删消息原文和 `versions` / `originalText` |
| GET | `/admin/audit/logs?limit=` | 审计操作日志 |
| GET | `/admin/users` | 用户列表 |
| GET | `/admin/stats` | 计数与当前审计开关 |

开关默认值：

```json
{
  "adminViewDeleted": true,
  "adminViewDm": true,
  "adminViewGroupChats": true,
  "deleteKeepOriginal": true,
  "editHistoryPublic": false
}
```

## 7. 后续扩展（尚未实现）

- 语音/视频通话信令与 LiveKit/SFU 集成
- 消息回复/转发/置顶/表情回应/已读回执详情的完整模型
- 阅后即焚、消息过期定时清理（当前只保留原文字段设计）
- 限流、封禁、设备管理、APNs/FCM 推送
- 多节点存储（当前 SQLite 单机，可平滑切 PostgreSQL）