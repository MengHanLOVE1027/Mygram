# Mygram 后端（nekogram-private-server）

Mygram 的自建后端，使用 **Rust + Axum + SQLite + WebSocket**，为 Android 客户端提供 NP/1 私有协议的 HTTPS REST 与实时事件接口；**不实现 Telegram MTProto**。

## 功能模块

- 账号登录、随机签名密钥、设备注册 / 撤销、每设备 E2EE vault、密码修改与管理员权限
- 私聊、群组、频道、邀请链接、加入审批、封禁、管理员细分权限、群主转让
- 文本与多媒体消息、编辑历史、仅自己删除 / 全部删除 / 清空历史、置顶、表情回应、已读与输入状态
- 转发来源与相册、定时消息、静默发送、TTL 过期清理、站内共享 GIF 搜索与已保存 GIF
- 论坛话题与消息线程、对话文件夹筛选、推荐、服务端搜索
- 用户自建贴纸包、安装、贴纸项管理
- 隐私规则、屏蔽、举报、管理日志、管理员日志、统计与举报管理
- WebSocket 实时事件、离线事件补偿、登录设备会话撤销

## 运行

```bash
cd server
# 首次启动前先生成 TLS 证书；本地临时使用 HTTP 可加 MYGRAM_TLS=0
bash scripts/gen_cert.sh
cargo run --release
```

首次启动会自动初始化 SQLite 表结构并执行增量迁移。默认监听 `0.0.0.0:8080`，数据目录为 `./data`。常用环境变量：

| 变量 | 说明 |
| --- | --- |
| `BIND_ADDR` | 监听地址，默认 `0.0.0.0:8080` |
| `DATABASE_PATH` | SQLite 数据库路径，默认 `data/nekogram-private.db` |
| `UPLOAD_DIR` | 媒体上传目录，默认 `data/uploads` |
| `JWT_SECRET` | 可选；未设置或不安全时自动生成随机密钥并保存到数据库同目录的 `jwt_secret`（0600） |
| `INVITE_CODE` | 可选注册邀请码 |
| `MYGRAM_TLS` | 默认启用 HTTPS/WSS；设为 `0` 时以 HTTP/WS 启动 |
| `TLS_CERT` / `TLS_KEY` | TLS 证书与私钥路径，默认 `data/tls/server.pem` / `data/tls/server.key` |

首次注册的用户自动成为管理员 / 超级管理员，后续注册用户为普通用户。媒体单文件上限为 2GB；下载需要 Bearer Token 并通过媒体归属、贴纸安装、头像或会话成员权限校验。

> 更新二进制后需要重启后端进程才会生效；运行中的实例不会热加载新版本。

## TLS 证书

```bash
cd server
bash scripts/gen_cert.sh
```

脚本在 `data/tls/` 下生成 CA 与服务端证书；将 CA 证书写入客户端 `TMessagesProj/src/main/res/raw/mygram_ca.pem` 即可启用证书固定。

## 管理后台

启动后访问：

- `https://<host>:8080/admin`（或 HTTP 环境下 `http://<host>:8080/admin`）

管理接口挂载在 `/api/v1/admin/*`，包含用户、会话、消息审计、媒体、举报、统计与审计日志等能力。所有管理接口都会校验管理员身份和查看范围。

## 协议文档

见仓库根目录的 [`docs/protocol.md`](../docs/protocol.md) 与 [`docs/nekogram-fork.md`](../docs/nekogram-fork.md)。

## 验证

```bash
# 单元测试与编译检查（在仓库根目录执行）
cargo test --offline --manifest-path server/Cargo.toml
cargo build --release --offline --manifest-path server/Cargo.toml
```

冒烟测试：

```bash
cd server
MYGRAM_TLS=0 BIND_ADDR=127.0.0.1:18999 DATABASE_PATH=/tmp/mygram-test.db UPLOAD_DIR=/tmp/mygram-uploads cargo run --release &
BASE=http://127.0.0.1:18999 node scripts/smoke.mjs
```
