# Mygram 后端（nekogram-private-server）

Mygram 的自建后端，使用 **Rust + Axum + SQLite + WebSocket**，为 Android 客户端提供 NP/1 私有协议的 HTTPS REST 与实时事件接口；**不实现 Telegram MTProto**。

## 运行

```bash
cd server
cargo run --release
```

默认监听 `0.0.0.0:8080`，数据目录为 `./data`。常用环境变量：

| 变量 | 说明 |
| --- | --- |
| `BIND_ADDR` | 监听地址，默认 `0.0.0.0:8080` |
| `DATABASE_PATH` | SQLite 数据库路径，默认 `data/nekogram-private.db` |
| `UPLOAD_DIR` | 媒体上传目录，默认 `data/uploads` |
| `JWT_SECRET` | Token 签名密钥，生产环境务必修改 |
| `INVITE_CODE` | 可选注册邀请码 |
| `MYGRAM_TLS` | 设为 `1` 时以 HTTPS/WSS 启动 |
| `TLS_CERT` / `TLS_KEY` | TLS 证书与私钥路径 |

首次注册的用户自动成为管理员 / 超级管理员，后续注册用户为普通用户。

## TLS 证书

```bash
cd server
bash scripts/gen_cert.sh
```

脚本在 `data/tls/` 下生成 CA 与服务端证书；将 CA 证书写入客户端 `TMessagesProj/src/main/res/raw/mygram_ca.pem` 即可启用证书固定。

## 管理后台

启动后访问：

- `https://<host>:8080/admin`（或 HTTP 环境下 `http://<host>:8080/admin`）

管理接口挂载在 `/api/v1/admin/*`，包含用户、会话、消息审计、媒体、版本发布和审计日志等能力。

## 协议文档

见仓库根目录的 `docs/protocol.md` 与 `docs/nekogram-fork.md`。

## 冒烟测试

```bash
cd server
BIND_ADDR=127.0.0.1:18999 DATABASE_PATH=/tmp/mygram-test.db UPLOAD_DIR=/tmp/mygram-uploads cargo run --release &
BASE=http://127.0.0.1:18999 node scripts/smoke.mjs
```