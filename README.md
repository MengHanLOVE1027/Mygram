<div align="center">
  <img src="TMessagesProj/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" height="96" alt="Mygram" />
  <h1>Mygram</h1>
  <p>保留 Nekogram 原版界面与动画、使用自研 NP/1 协议和自建 Rust 后端的自托管即时通讯项目。</p>

  [![License](https://img.shields.io/badge/license-AGPL--3.0-blue.svg)](LICENSE)
  [![Release](https://img.shields.io/github/v/release/MengHanLOVE1027/Mygram?label=release&color=green)](https://github.com/MengHanLOVE1027/Mygram/releases)
  [![Beta](https://img.shields.io/github/v/release/MengHanLOVE1027/Mygram?include_prereleases&label=beta&color=orange)](https://github.com/MengHanLOVE1027/Mygram/releases)
  [![Release Build](https://github.com/MengHanLOVE1027/Mygram/actions/workflows/release.yml/badge.svg?branch=main)](https://github.com/MengHanLOVE1027/Mygram/actions/workflows/release.yml)
  [![Beta Build](https://github.com/MengHanLOVE1027/Mygram/actions/workflows/beta.yml/badge.svg?branch=dev)](https://github.com/MengHanLOVE1027/Mygram/actions/workflows/beta.yml)
</div>

## 项目简介

Mygram 是一个基于 **Nekogram（Telegram Android 分支）** 改造的自托管即时通讯项目：

- **Android 客户端**：保留 Nekogram 的界面、动画与交互，将网络层替换为自研 **NP/1** 协议（HTTPS REST + WebSocket），不再依赖 Telegram MTProto / Telegram 官方服务器。
- **Rust 后端**：独立实现的 `nekogram-private-server`，提供注册登录、私聊、群组、频道、媒体、WebSocket 实时事件和管理后台。
- **自托管**：客户端可配置自己的 Mygram 服务器地址，通过 TLS 证书固定连接后端；应用内更新直接从 GitHub Releases 获取版本并下载安装。

当前版本：**13.4.6（versionCode 7433）**，包名 `tw.nekomimi.nekogram`（debug / beta 为 `tw.nekomimi.nekogram.beta`）。

## 已实现功能

> 下面描述的是仓库源码中已经实现的能力；已运行的后端不会因源码更新自动变化，需要重新构建并重启后端。

### 账号、设备与安全

- 用户名 + 密码注册 / 登录 / 修改密码；密码使用 Argon2 哈希，登录令牌使用 HMAC-SHA256 签名并带有效期
- 未配置 `JWT_SECRET` 时会在数据目录生成随机 `jwt_secret`（权限 0600），不再使用固定开发密钥；密码变更、封禁或设备撤销会使对应会话失效
- 首个注册用户自动成为管理员 / 超级管理员，支持可选邀请码
- 用户设备列表、设备注册与撤销、每设备独立 E2EE 密钥及服务端 vault
- 个人资料读取与修改（显示名称、简介、头像等）、用户搜索、用户主页
- 屏蔽 / 取消屏蔽、隐私规则读写、举报提交
- 自定义服务器管理：可添加 / 切换多个服务器，默认服务器不可删除

### 会话、群组与频道

- 私聊、群组、频道三种会话类型；公开频道支持用户名搜索与加入
- 群主 / 管理员 / 成员角色与管理员细分权限；拉人、移除成员、封禁 / 解封、转让群主
- 私密频道邀请链接：创建、编辑、撤销、重新生成、查看、通过链接加入，以及加入审批名单
- 加入审批 / 加入请求处理、默认权限、慢速模式、禁止转发、隐藏成员、签名、论坛模式等会话设置
- 群组 / 频道名称、简介、公开用户名与头像管理
- 频道 / 群组已读状态、在线成员、浏览数、消息已读成员
- 管理日志与审计事件
- 云端配置存储与同步（`/api/v1/cloud`）

### 消息与互动

- 文本、图片、视频、语音、圆形视频、文件、GIF、贴纸、动态照片等消息
- 客户端消息 ID 幂等发送，历史消息分页，回复与消息线程
- 文本、媒体消息和内联按钮编辑，保留历史版本
- 仅自己删除、向所有人删除、撤回消息、清空历史；不可见的已删消息不会继续出现在普通历史接口中
- 定时发送、立即发送已排程消息、静默发送
- 合并转发 / 多选转发、相册转发与转发来源归属
- 置顶 / 取消置顶、置顶列表、表情回应
- 已读回执、输入状态、在线状态、浏览数与已读成员
- 阅后即焚 / TTL 过期字段、按 TTL 清理与定时消息投递
- 共享 GIF 与已保存 GIF 搜索、收藏和最近使用
- 服务端消息与媒体筛选、推荐和对话框筛选
- 论坛话题：创建、编辑、关闭 / 重新打开、置顶、排序、删除、按话题加载和发送消息、按标题搜索及分页
- WebSocket 实时同步会话、消息、回应、已读、输入状态、在线状态、会话更新与设备撤销事件

### 媒体与端到端加密

- 媒体上传 / 下载，单文件上限 2GB；下载需登录并校验媒体归属、会话成员或可查看权限
- 大尺寸图片下载修复（修正 E2EE 加密体比明文多 32 字节导致的下载卡住问题）
- 动态照片（Live Photo）：封面图与关联 mp4 视频绑定并通过 `videoMediaId` 播放
- 已保存媒体、最近使用、收藏；用户可创建和管理自己的贴纸包并安装 / 卸载
- 消息正文、媒体及转发说明在客户端使用设备密钥加密，服务端和管理后台只保存 / 展示密文
- 每台设备有独立密钥，E2EE envelope 在会话成员之间分发；新设备通过 vault 同步密钥材料
- 删除仅自己可见的消息、清空个人历史等不会误删其他成员的数据

### 通知、日志与自动更新

- 保留 Nekogram 原有通知推送链路，后台常驻连接与离线消息补偿
- 通知权限引导与通知诊断页面，适配一加 / ColorOS 等系统
- Debug 悬浮窗实时日志（实时刷新、可调整大小、临时存储）
- 客户端检查更新、下载、校验并安装都由 GitHub Releases 驱动，版本发布通过 GitHub Actions 完成
- 更新包来自 Release 资产（`update.json` 与按 ABI 拆分的 APK），服务端不再提供版本检查或发版接口
- 下载更新时校验 SHA-256，支持强制更新与复用已下载的安装包
- 修复从系统设置允许安装未知应用并返回后不会继续安装的问题，授权后自动拉起系统安装器

### 管理后台

- 内嵌 Web 管理后台（`/admin`），现代化页面设计
- 用户管理、会话列表、消息审计、编辑历史与已删除消息查看
- 管理员封禁 / 解封、调整管理员权限、会话与成员管理、消息删除 / 恢复、媒体删除
- 举报列表、系统概览与统计
- 审计开关：管理员查看已删除消息、私聊、群聊，删除是否保留原文，编辑历史是否公开等
- 服务端权限校验覆盖管理员查看范围、敏感用户字段脱敏以及会话成员操作

### 界面与语言

- 保留 Nekogram 原版 UI、动画与交互，不手写替代界面
- 简体中文 / 英文支持，简体中文翻译基于 Telegram Android 官方语言包
- 关闭付费内容入口；默认官方服务器不可删除
- 安装后不自动启动应用，不添加自动保活任务

## 技术栈

| 模块 | 技术 |
| --- | --- |
| Android 客户端 | Java / Kotlin，Gradle 9.9.3，Android Gradle Plugin 9.5.3，Android SDK 37，minSdk 23 / targetSdk 36，NDK 27.3.13750724，CMake 3.22.1，arm64-v8a |
| 客户端依赖与协议 | Nekogram / Telegram Android UI，OkHttp 5，Gson，SQLite，WebSocket，自研 NP/1（HTTPS REST + WSS），TLS 证书固定 |
| 后端 | Rust 2021，Axum 0.8，Tokio，axum-server（rustls TLS），SQLite（rusqlite bundled），Argon2，HMAC-SHA256，WebSocket |
| 管理后台 | 原生 HTML / CSS / JavaScript（编译进 Rust 后端静态资源） |
| 实时与推送 | WebSocket 实时事件 + 后台常驻连接服务，离线消息补偿 |
| CI/CD | GitHub Actions：`dev` 推送构建 Beta Pre-release；经审核 PR 合并到 `main` 构建 Release，APK + SHA-256 自动上传至 GitHub Releases |
| 开源协议 | GNU Affero General Public License v3.0（AGPL-3.0） |

## 未实现功能与边界

以下能力尚未实现，或只实现了站内版本，文档不把它们列为已完成。

### 通话与实时音视频

- 1v1 音视频通话、群组音视频通话、语音聊天、屏幕共享、直播推流均未实现
- 未接入 FCM 等系统级云推送，通知依赖后台常驻连接服务

### 账号安全与端到端加密边界

- 两步验证（TOTP / 邮箱验证码）、Passkey / WebAuthn 尚未实现
- 当前 E2EE 是客户端设备密钥加密，不是 Telegram MTProto Secret Chat 协议；自行删除账号与完整 E2EE 历史消息备份 / 恢复流程仍未实现
- 服务端仍保存成员公钥、成员关系、消息时间、消息大小等元数据
- 新成员看不到入群前的历史消息密文（旧密钥未封装给新成员）；重装或更换设备后旧消息可能无法解密
- 未实现安全码校验与加密备份，不能从工程上承诺“绝对无法被解密”
- 阅后即焚 / 过期消息由服务端按到期时间清理，不是双端协议级密码学销毁
- 媒体下载已要求登录并校验访问权限，但尚未实现短时签名 URL 与全局限流

### Telegram 生态与高级功能

- 完整的 Bot API、可编程机器人、第三方 Inline Bot、Bot 命令菜单、迷你应用
- 用户贴纸包已可使用，但贴纸商店、表情包制作、自定义表情文档与用户自定义动态表情状态仍未实现；GIF 选择器使用站内共享 / 收藏 GIF，不访问 Tenor、Giphy 或 Telegram 在线库
- 投票 / 测验、位置共享、附近的人、Stories、直播
- 付费内容、Telegram Stars、礼物、打赏、频道 Boost 真实等级与频道付费订阅
- 消息翻译（仅保留 Nekogram 本地入口，未接入自建后端）
- 联系人后台同步、二维码加好友
- 外部第三方内容索引与跨服务搜索

### 后台管理

- 独立频道 / 群组运营视图、内容审核队列
- 管理员与超级管理员之外的细分后台角色，以及按操作类型的后台权限策略
- 数据统计图表、数据库备份 / 恢复入口、批量导出

## 仓库结构

```text
.
├── TMessagesProj/              # Nekogram / Telegram Android 核心与 Mygram 改造代码
│   └── src/main/java/tw/nekomimi/privatechat/  # Mygram 网络层、E2EE、路由器、更新与实时模块
├── TMessagesProj_App/          # Android 应用壳（debug 为 beta 包名，release 为正式包名）
├── TMessagesProj_Modules/      # 本地依赖模块
├── server/                     # Rust 自建后端（Axum + SQLite + WebSocket）
├── docs/                       # NP/1 协议与 Nekogram fork 说明
├── ci/                         # CI 使用的配置模板
├── .github/workflows/          # GitHub Actions 构建与自动发版工作流
└── README.md
```

## 分支与自动发版

发版流程：`dev` 开发 → 自动创建 PR → 仓库所有者审核后添加 `approved` 标签 → 自动合并到 `main` → 自动编译并发布正式版。

提交信息与 Issue/PR 标签的使用约定见 [CONTRIBUTING.md](CONTRIBUTING.md)。

标签基准版本取自 `gradle.properties` 的 `APP_VERSION_NAME`（当前为 `13.4.6`），同版本的不同构建通过递增编号区分：`N` 在每个基准版本下从 1 开始分别累计，例如 `v13.4.6-beta.1`、`v13.4.6-beta.2`、`v13.4.6-release.1`、`v13.4.6-release.2`。

| 分支 / 事件 | 工作流 | 构建类型 | 产物与发布 |
| --- | --- | --- | --- |
| `dev` push | `Beta Release (dev)` | `assembleDebug`（包名 `.beta`） | 每次推送都构建并发布 Beta Pre-release，Tag 为 `v<基准版本>-beta.N`，资产为 `Mygram-<基准版本>-beta.N-arm64-v8a.apk` 与 `.sha256`；成功发布后自动更新 `Dev → Main PR` |
| `dev` push | `Dev → Main PR` | - | 仅由 `Beta Release (dev)` 成功发布后触发（或手动触发），按本次构建的 Beta 标签创建或更新 `dev → main` PR，汇总 `main...dev` 提交、贡献者与已构建 Beta 列表 |
| PR 添加 `approved` 标签（仓库所有者） | `Approve & Merge Dev PR` | - | 自动将 PR 合并到 `main`，并触发 Release 工作流 |
| PR 合并到 `main` / 手动触发 | `Release (main)` | `assembleRelease` | 发布正式 Release，Tag 为 `v<基准版本>-release.N`，资产为 `Mygram-<基准版本>-release.N-arm64-v8a.apk` 与 `.sha256` |
| 手动触发 | `Beta Release (dev)` / `Release (main)` | 同上 | 在 Actions 页面 `Run workflow` 手动构建并发布 |

说明：

- 每次推送到 `dev` 都会对应一个 `v<基准版本>-beta.N` 预发布版本；Beta 说明中的“累计更新”始终包含当前 Beta 周期（`main...dev`）的全部改动，因此 `beta.2` 的说明会包含 `beta.1` 的修改内容，`beta.3` 会包含 `beta.1 + beta.2`，后续依次累积。
- Release 说明会记录本次编译的完整 commit SHA、短 SHA、提交列表与贡献者；清理旧发版后首次正式发布为 `v13.4.6-release.1`。
- 应用内的版本号与发布 Tag 保持一致：每次构建由工作流解析下一个 `v<基准版本>-beta.N` 或 `v<基准版本>-release.N`，并通过 Gradle 参数注入 `APP_VERSION_NAME` / `TG_APP_VERSION_NAME` 与 APK `versionName`（例如 `v13.4.6-beta.1`、`v13.4.6-release.1`）。
- 默认模式只拉取构建必需的 `TMessagesProj_Modules/media` 与 `TMessagesProj_Modules/jlatexmath` 子模块（跳过其余 JNI 子模块，节省下载时间），且只安装 `build-tools` 与 `platforms`，无需 NDK/CMake；勾选 `build_native` 时才会拉取全部子模块并安装 NDK/CMake。
- **默认使用 `ci/prebuilt-native/arm64-v8a/` 中的预编译原生库**（`libtmessages.49.so`、`libtwidget.so`），跳过耗时的 C++/NDK 全量编译，使普通 Java/Kotlin 改动的云端构建显著提速；修改原生代码后，可在 Actions 页面手动触发并勾选 `build_native`，或本地执行不带 `-PprebuiltNative=true` 的完整构建。
- Sentry 符号/ProGuard/源码上传仅在存在 `sentry.properties` 或 `SENTRY_AUTH_TOKEN` 时启用，未配置时自动跳过，不会导致 Release 构建失败。
- 未配置签名密钥时，CI 构建会使用仓库内 `ci/debug.keystore` 公共调试密钥签名（仅用于测试，切勿用于正式分发）；正式发布请在仓库 Secrets 中配置签名。
- 本地提交与发布标签默认使用 GPG 签名（密钥指纹 `6322A55B99883B052F416B529ECAF7D904D58B71`，私钥已启用口令保护）；CI 通过仓库 Secrets `GPG_PRIVATE_KEY` 与 `GPG_PASSPHRASE` 为 `v*-beta.N` / `v*-release.N` 标签签名，对应公钥已绑定到 GitHub 账号，因此提交与标签在 GitHub 上显示“已验证”。

### Secrets

| Secret | 说明 |
| --- | --- |
| `GPG_PRIVATE_KEY` | 发布标签签名用 GPG 私钥（ASCII Armor，受口令保护）；未配置时发布工作流会失败，避免产出未签名的版本标签 |
| `GPG_PASSPHRASE` | `GPG_PRIVATE_KEY` 对应私钥的口令；需与 `GPG_PRIVATE_KEY` 一起配置 |
| `KEYSTORE_JKS` | 签名证书文件内容（Base64） |
| `KEYSTORE_PASSWORD` | 证书库密码 |
| `KEY_ALIAS` | 签名证书别名 |
| `KEY_PASSWORD` | 证书密码 |
| `API_ID` / `API_HASH` | 可选，写入 `local.properties` 的 `apiId` / `apiHash` |
| `MAPS_API_KEY` | 可选，写入 `local.properties` 的 `mapsApiKey` |
| `SENTRY_PROPERTIES` | 可选，写入 `sentry.properties` |

除 `GPG_PRIVATE_KEY` 与 `GPG_PASSPHRASE`（发布签名必需）外，其余 Secrets 均为可选项，未配置也可以直接完成构建与发版。

## 本地构建客户端

环境要求：

- JDK 25（Gradle 运行环境；Java 源码目标兼容 21）
- Android SDK Platform 37、Build-Tools 37.0.0、NDK 27.3.13750724、CMake 3.22.1
- 完整初始化 Git 子模块

```bash
git clone --recursive https://github.com/MengHanLOVE1027/Mygram.git
cd Mygram

cp ci/google-services.json.template TMessagesProj_App/google-services.json
cat > local.properties <<EOF
sdk.dir=$ANDROID_HOME
mapsApiKey=
EOF

# Debug / beta APK（使用预编译原生库，最快）
./gradlew :TMessagesProj_App:assembleDebug -PprebuiltNative=true --offline

# Release APK
./gradlew :TMessagesProj_App:assembleRelease -PprebuiltNative=true --offline

# 需要从源码编译原生库时去掉 -PprebuiltNative=true
./gradlew :TMessagesProj_App:assembleDebug --offline
```

产物位于 `TMessagesProj_App/build/outputs/apk/{debug,release}/`。

## 运行后端

```bash
cd server
cargo run --release
```

默认监听 `0.0.0.0:8080`，数据在 `./data`。更多环境变量、TLS 证书生成和管理后台说明见 [`server/README.md`](server/README.md)。

## 验证与更新生效

```bash
# 服务端单元测试与构建
cargo test --offline --manifest-path server/Cargo.toml
cargo build --release --offline --manifest-path server/Cargo.toml

# Android 客户端 Java/Kotlin 编译检查
./gradlew :TMessagesProj:compileDebugJavaWithJavac --offline
```

后端冒烟测试见 [`server/README.md`](server/README.md)。以上验证通过只代表源码可用；部署时请备份原二进制，将新的 `server/target/release/nekogram-private-server` 放到运行目录并重启后端，客户端功能需要重新构建或升级 APK 后才会生效。

## 致谢与许可证

本项目基于 [Nekogram](https://github.com/Nekogram/Nekogram) 与 Telegram Android 的界面及部分代码进行 fork 改造，感谢原作者及所有上游贡献者。原项目代码版权归其各自作者所有，相关原始许可证与声明继续适用。

Mygram 自身代码与整体仓库以 **GNU Affero General Public License v3.0（AGPL-3.0）** 发布，完整条款见 [`LICENSE`](LICENSE)。通过网络使用或分发 Mygram 的修改版本时，请遵守 AGPL-3.0 关于源代码公开的要求。

## Star 记录

[![Star History Chart](https://api.star-history.com/svg?repos=MengHanLOVE1027/Mygram&type=Date)](https://star-history.com/#MengHanLOVE1027/Mygram&Date)

## 贡献者名单

<a href="https://github.com/MengHanLOVE1027/Mygram/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=MengHanLOVE1027/Mygram&max=100" alt="贡献者名单" />
</a>

> 以上两张图片均为动态图片，会随仓库 Star 记录与贡献者名单自动更新。
