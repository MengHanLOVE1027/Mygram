# Nekogram Private Protocol (NP/1)

自建后端使用的私有协议：**HTTPS REST + WebSocket**，JSON 字段统一 camelCase。
它不实现 Telegram MTProto；Nekogram fork 的网络层按本协议重写，UI 仍保留 Nekogram 设计。

- Base URL：`http(s)://<host>/api/v1`
- 鉴权：`Authorization: Bearer <token>`（注册、登录、健康检查以及公开用户主页除外）
- 错误格式：`{ "error": { "code": "bad_request|unauthorized|forbidden|not_found|conflict|internal", "message": "..." } }`
- 时间戳：Unix 毫秒（int64）
- 媒体：`POST /media` 原始字节流，单文件上限 2GB；下载需要鉴权并校验访问权限
- 这是接口概览，不是所有请求 / 响应字段的完整 schema；字段以 `server/src/` 中的 handler 为准

## 1. 认证、用户与安全

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/health` | 健康检查 |
| POST | `/auth/register` | `{username, password, displayName?, inviteCode?}`；首个用户自动成为超级管理员 |
| POST | `/auth/login` | `{username, password}`，返回当前用户和签名 Token |
| POST | `/auth/change-password` | 校验旧密码，更新密码并使旧会话失效 |
| GET / PUT | `/e2ee/vault` | 读取 / 更新当前用户的 E2EE 密钥材料 vault |
| GET / POST | `/devices` | 列出设备 / 注册设备（包含设备密钥注册与设备会话） |
| DELETE | `/devices/{device_id}` | 撤销设备及其会话 / 实时连接 |
| PUT | `/keys` | 更新公钥 |
| GET / PATCH | `/users/me` | 当前用户资料；PATCH 可更新可编辑资料 |
| GET | `/users/search?q=` | 用户搜索 |
| GET | `/users/{id}` | 用户资料；非本人返回公开字段，不包含邮箱等私有字段 |
| POST / DELETE | `/users/{id}/block` | 屏蔽 / 取消屏蔽用户 |
| GET | `/users/{id}/blocked` | 当前用户是否已屏蔽该用户 |
| GET | `/blocks` | 当前用户的屏蔽列表 |
| GET | `/privacy` | 读取隐私规则 |
| PUT | `/privacy/{key}` | 更新某一类隐私规则 |
| POST | `/reports` | 提交举报 |

Token 使用 HMAC-SHA256 签名并带过期时间；未配置 `JWT_SECRET` 时服务端在数据目录生成随机密钥。密码变更、账号封禁、设备撤销会使旧会话或实时连接失效。两步验证（TOTP）、Passkey / WebAuthn 不在当前协议中。

## 2. 同步

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/sync/state` | 当前用户的 PTS 与同步状态 |
| GET | `/sync/difference` | 按持久化更新日志补齐离线期间的事件与状态 |

## 3. 会话、群组、频道与邀请

| 方法 | 路径 | 说明 |
|---|---|---|
| GET / POST | `/chats` | 会话列表 / 创建私聊、群组或频道（频道可设置公开用户名、简介、论坛模式等） |
| GET | `/chats/{id}` | 会话详情（包含成员、封禁、加入申请、邀请链接与邀请导入者等，按角色裁剪） |
| PATCH / DELETE | `/chats/{id}` | 修改群组或频道信息 / 删除会话（按角色校验） |
| POST | `/channels/join` | 通过公开用户名加入频道 |
| GET | `/channels/search?q=` | 搜索公开频道 |
| POST | `/chats/{id}/members` | 拉人入群 / 入频道 |
| DELETE | `/chats/{id}/members/{uid}` | 移除成员；成员本人可退出（按权限校验） |
| POST | `/chats/{id}/admins/{uid}` | 设置 / 调整管理员及细分权限 |
| PUT | `/chats/{id}/banned/{uid}` | 封禁或解封成员 |
| POST | `/chats/{id}/join-requests/{uid}` | 同意或拒绝加入申请 |
| POST | `/chats/{id}/transfer-owner` | 转让群主 |
| PATCH | `/chats/{id}/settings` | 更新会话设置：慢速模式、加入审批、隐藏成员、签名、禁止转发、论坛模式、默认权限、讨论组、表情状态等 |
| GET | `/chats/{id}/admin-log` | 管理员操作日志 |
| GET | `/chats/{id}/onlines` | 当前在线成员 |
| POST | `/chats/{id}/views` | 按消息 ID 批量读取浏览数与转发数 |
| GET | `/chats/{id}/messages/{mid}/readers` | 单条消息的已读成员 |
| POST | `/chats/{id}/ttl` | 设置会话 TTL |

邀请链接：

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/chats/{id}/invites` | 创建邀请链接；支持有效期、使用次数、审批、标题等选项；永久链接最多一个 |
| GET | `/chats/{id}/invites?revoked=` | 管理员列出邀请链接，可按是否已撤销筛选 |
| PATCH | `/chats/{id}/invites` | 请求体 `{link, revoked?, expireDate?, usageLimit?, requestNeeded?, title?}`；编辑 / 撤销邀请链接（撤销永久链接会生成新的永久链接） |
| DELETE | `/chats/{id}/invites?link=` | 删除一条已撤销的邀请链接 |
| POST | `/chats/{id}/invites/delete-revoked` | 清理已撤销邀请链接 |
| GET | `/invites/{hash}` | 未加入用户预览邀请（公开标题、成员数、是否需要审批等） |
| POST | `/invites/{hash}/import` | 通过邀请链接加入；需要审批时返回待审批状态，已加入时返回已有会话 |

邀请链接的导入 / 审批记录通过 `GET /chats/{id}` 的 `inviteImporters` 返回（包含邀请链接、批准人等信息）；待处理加入申请通过同一响应的 `joinRequests` 返回，处理申请使用上面的 `join-requests` 接口。

## 4. 消息

| 方法 | 路径 | 说明 |
|---|---|---|
| GET / POST | `/chats/{id}/messages` | 分页历史 / 发送消息；支持文本、媒体、回复、相册 `groupedId`、`silent`、`scheduleDate`、`topicId` 等 |
| GET / PATCH / DELETE | `/messages/{id}` | 获取 / 编辑 / 删除消息（仅自己删除使用 `hide`，向所有人删除按权限与审计策略处理） |
| POST | `/messages/{id}/hide` | 仅从当前用户的历史隐藏该消息（单条） |
| DELETE | `/chats/{id}/history` | 清空当前用户可见的历史或按权限清空会话历史 |
| GET | `/messages/{id}/versions` | 编辑历史；受 `editHistoryPublic` 与权限控制 |
| PUT | `/messages/{id}/reaction` | 设置 / 取消表情回应 |
| PUT | `/messages/{id}/pin` | 置顶 / 取消置顶 |
| POST | `/chats/{id}/forward` | 转发单条或多条消息，支持相册、定时、静默和目标话题，并记录转发来源 |
| GET | `/chats/{id}/scheduled` | 加载会话中尚未到期的定时消息 |
| POST | `/chats/{id}/scheduled/send` | 立即发送一条或一批已排程消息 |
| GET | `/chats/{id}/replies` | 加载消息线程 / 回复 |
| GET / POST | `/chats/{id}/forum/topics` | 列出 / 创建论坛话题 |
| GET | `/chats/{id}/forum/topics/by-id` | 按 ID 获取话题（包含隐藏 / General 的兼容信息） |
| POST | `/chats/{id}/forum/topics/pin` | 置顶 / 取消置顶话题 |
| POST | `/chats/{id}/forum/topics/reorder` | 调整话题顺序 |
| PATCH / DELETE | `/chats/{id}/forum/topics/{tid}` | 编辑 / 删除话题；关闭 / 重开属于编辑属性 |

`Message` 的基本字段包含 `id, chatId, senderId, sender, type, text, media, videoMedia, replyToId, groupedId, clientMsgId, createdAt, editedAt, deletedAt, deletedBy, isDeleted, version` 以及定时、静默、话题、转发来源、TTL 等扩展字段。`type` 覆盖 `text / photo / video / voice / video_note / file / gif / sticker` 等；媒体消息可关联 `mediaId` 与动态照片的 `videoMediaId`。

删除语义：

- 普通客户端历史接口不再返回已删除或对当前用户隐藏的消息；被删消息不参与同步与通知。
- 管理员可在审计接口查看保留的原文、编辑历史与删除信息（受审计开关和查看范围约束）；关闭保留原文后删除会清理正文、媒体引用和版本。
- TTL / 阅后即焚由服务端在到期后清理；它不是密码学双端销毁协议。

## 5. 媒体、贴纸、已保存内容与 GIF

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/media` | 上传原始字节；Header：`Content-Type`、`X-File-Name`（percent-encoded），返回 `Media` |
| GET | `/media/{id}` | 鉴权下载；需为媒体所有者、头像、已安装贴纸素材，或有权查看所在会话的成员 |
| GET / DELETE | `/saved-media/{kind}` | 列出 / 清空 `gif`、`recent`、`fav` 类已保存媒体 |
| PUT / POST / DELETE | `/saved-media/{kind}/{id}` | 收藏 / 保存 / 取消保存媒体 |
| GET | `/gifs/search?q=&offset=&limit=` | 搜索当前账号可见的共享 GIF、收藏 GIF 与已保存 GIF；不请求第三方在线 GIF 服务 |
| GET / POST | `/sticker-sets` | 列出 / 创建用户贴纸包 |
| GET / PATCH | `/sticker-sets/{id}` | 获取 / 重命名贴纸包 |
| POST | `/sticker-sets/{id}/items` | 添加贴纸项 |
| PATCH / DELETE | `/sticker-sets/{id}/items/{media_id}` | 修改 / 移除贴纸项 |
| POST / DELETE | `/sticker-sets/{id}/install` | 安装 / 卸载贴纸包 |

## 6. 对话框筛选与云端配置

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/dialog-filters` | 加载当前用户的对话框筛选；首次访问时包含默认筛选 |
| PUT | `/dialog-filters/{id}` | 新建（id 为 0 时）或更新筛选，属性包含标题、是否显示已读 / 未读 / 归档 / 群组 / 频道 / 联系人 / 非联系人 / 排除已读 / 排除未读及包含 / 排除会话 |
| DELETE | `/dialog-filters/{id}` | 删除筛选 |
| PUT | `/dialog-filters/order` | 保存筛选排序 |
| GET | `/cloud` | 列出云端配置 key |
| GET / PUT / DELETE | `/cloud/{key}` | 读取 / 写入 / 删除当前用户的云端配置 |

## 7. WebSocket

连接：`ws(s)://<host>/api/v1/ws?token=<token>`

客户端 → 服务端：
- `{"type":"ping"}` → `{"type":"pong","data":{"time":...}}`
- `{"type":"typing","data":{"chatId":123}}`
- `{"type":"read","data":{"chatId":123,"lastReadId":45}}`
- 也支持原生 WebSocket ping 帧；服务端定时发送 ping。

服务端 → 客户端事件（`type` + `data`），包括：
- `hello`、`message.new`、`message.edit`、`message.delete`、`message.reaction`、`typing`、`read.update`、`presence`
- 会话 / 成员 / 权限 / 设置变更、置顶与文件夹更新、管理员操作事件
- 设备与密码安全事件：`device.revoked`、`session.revoked`、`password.changed` 等；收到后客户端应清理或刷新对应会话状态
- `error`：`{message}`

同步接口 `/sync/difference` 会通过持久化更新日志补偿断线期间遗漏的事件和状态。

## 8. 管理员审计与治理

所有 `/api/v1/admin/*` 都需要 `isAdmin=true`；修改审计开关等全局配置需要 `isSuperAdmin=true`。管理员查看私聊 / 群聊及已删消息仍受审计开关和范围校验限制。

| 方法 | 路径 | 说明 |
|---|---|---|
| GET / PUT | `/admin/audit/config` | 读取 / 修改审计开关 |
| GET | `/admin/audit/chats` | 审计可见的会话列表 |
| GET | `/admin/audit/chats/{id}/messages` | 管理员查看会话消息（按开关包含已删原文、版本） |
| GET | `/admin/audit/logs` | 管理员操作日志 |
| GET | `/admin/users` | 用户列表 |
| PATCH | `/admin/users/{id}` | 封禁 / 解封、管理员权限、资料与密码管理 |
| GET | `/admin/reports` | 举报列表 |
| GET | `/admin/stats`、`/admin/overview` | 统计与概览 |
| GET | `/admin/chats`、`/admin/chats/{id}` | 全部会话列表 / 会话详情 |
| PATCH / DELETE | `/admin/chats/{id}` | 修改 / 删除会话 |
| GET | `/admin/media`、DELETE `/admin/media/{id}` | 媒体列表 / 删除媒体并解除引用 |
| DELETE / POST | `/admin/messages/{id}`、`/admin/messages/{id}/restore` | 管理员删除 / 恢复消息 |
| POST | `/admin/chats/{id}/members` | 管理员添加成员 |
| PATCH / DELETE | `/admin/chats/{id}/members/{uid}` | 管理员修改成员角色 / 移除成员 |

审计开关默认值：

```json
{
  "adminViewDeleted": true,
  "adminViewDm": true,
  "adminViewGroupChats": true,
  "deleteKeepOriginal": true,
  "editHistoryPublic": false
}
```

## 9. 明确尚未实现

- 音视频通话与 LiveKit / SFU 集成
- 两步验证（TOTP）、Passkey / WebAuthn
- 完整 E2EE 历史备份 / 恢复、账号自助注销
- 第三方在线 GIF 搜索、贴纸商店、自定义表情文档 / 用户动态表情状态
- 外部推送、限流与多节点存储（当前为 SQLite 单机；数据库本身可由运维自行备份）
