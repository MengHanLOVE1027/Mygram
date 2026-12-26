# Nekogram Fork 改造方案（路线 B）

目标：保留 Nekogram 的界面风格与交互习惯，**不实现 Telegram MTProto**，把数据层换成 NP/1 私有协议
（见 `docs/protocol.md`），默认连接自建 Rust 后端。

## 1. 上游基线（已核对）

- 仓库：`https://github.com/Nekogram/Nekogram`
- 固定提交：`059479b0b19ef918c000246a928ffd04ee9a2188`（2026-12-09）
- 应用版本：`13.4.6`（`gradle.properties` 中 `APP_VERSION_NAME`，`APP_PACKAGE=tw.nekomimi.nekogram`）
- 语言/构建：Java + Kotlin + 大量 C/C++/Rust 原生库，Gradle 多模块（`:TMessagesProj`、`:TMessagesProj_App` 等）
- 当前网络架构：
  - `TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java`
    - `init(...)`（约 675 行）组装参数后调用 `native_setRustEngine` / `native_init`（约 720-721 行）
    - `sendRequest(TLObject, ...)`（约 384-520 行）把 TLRPC 对象序列化后交给 `native_sendRequest`
  - `TMessagesProj/jni/tgnet/`：老 MTProto 实现（`Datacenter.cpp` 约 1512 行内置 Telegram RSA 公钥）
  - `TMessagesProj/jni/tgnet/ENGINE_MODE.md`：Nekogram 已把会话层切到 Rust `mtproto-engine`（`jni/mtproto-engine`）
  - UI/控制器（`MessagesController`、`SendMessagesHelper`、`DialogsActivity`、`ChatActivity` 等）大量直接构造 `TLRPC.*` 对象并调用 `ConnectionsManager.sendRequest`
- 构建还依赖 `.gitmodules` 中的 FFmpeg、libvpx、boringssl、td、webrtc 等 20+ 子模块。

### 为什么不建议直接改 `ConnectionsManager`

如果只替换 `native_init` 之下的传输，Java/UI 层仍会发送 Telegram TL 方法（`messages.getDialogs`、
`messages.sendMessage`、`updates.getDifference`...），后端就得实现 A 路线的 TL Schema 兼容层。
因此路线 B 的正确切入点是：**绕开 `ConnectionsManager`/`MessagesController`，在 fork 里新增私有协议数据层与页面，
复用 Nekogram 的主题、图标、字体、交互风格；先让私有模式跑通，再逐步替换更多页面。**

## 2. 客户端改动清单

### 2.1 新增网络层（已提供代码）

- 文件：`client/PrivateApiClient.kt`
- 放置位置：`TMessagesProj/src/main/java/tw/nekomimi/privatechat/net/PrivateApiClient.kt`
- 依赖：Nekogram 已包含 `okhttp 5.5.1` 与 `gson 2.15.0`（见 `TMessagesProj/build.gradle`），无需新增依赖。
- 能力：注册/登录、会话列表、创建 DM/群组/频道、加入频道、历史消息、发送/编辑/删除消息、
  已读/输入中、媒体上传、WebSocket 事件订阅。
- 注意：当前文件在云端环境未编译验证（本机没有 Android SDK / Kotlin 编译器），首次放进 fork 需要在 Android 工程里跑一次编译修正。

### 2.2 新增私有模式会话与控制器

建议新建包 `tw.nekomimi.privatechat`：

| 文件 | 作用 |
|---|---|
| `PrivateSession.java` | `SharedPreferences` 保存 `baseUrl`、`token`、当前用户 JSON、私有模式开关；默认地址 `https://<server>` |
| `PrivateChatController.java` | 单例；持有 `PrivateApiClient`、会话列表、每个会话的消息缓存；处理 WS 事件并通知 UI 刷新 |
| `PrivateWsService.java`（可选） | 前台服务维持 WebSocket，通知栏显示连接状态；后续接 FCM 可替换 |
| `ui/PrivateLoginActivity.java` | 服务器地址、用户名、密码、注册/登录（复用 Nekogram 主题与输入框样式） |
| `ui/PrivateDialogsActivity.java` | 仿 Nekogram 抽屉/主界面：会话列表、未读角标、搜索、新建私聊/群组/频道 |
| `ui/PrivateChatActivity.java` | 消息列表（气泡、时间、发送中/已发送状态）、文本/语音/图片入口、长按编辑/删除 |
| `ui/PrivateAdminActivity.java` | 管理员入口：审计开关、全部会话、已删除消息与版本、日志（仅 `isAdmin` 显示） |

实现要点：
- 所有网络调用放到后台线程（`Executors.newCachedThreadPool()` 或现有 `DispatchQueue`），回调切回主线程。
- 文本消息发送时生成 `clientMsgId`（UUID），先插入本地"发送中"消息，失败保留重试，成功用服务端返回的 `id` 替换，重复提交依赖服务端幂等。
- 删除消息：收到 `message.delete` WS 事件或本地删除成功后直接从列表移除；不依赖 Telegram 的 `MessagesStorage`。
- 本地缓存可先用 `SharedPreferences` + 内存；后续需要离线历史再接 SQLite（不要复用 Telegram 的 `messages_v2` 库表结构）。
- 主题：直接复用 Nekogram 现有 `Theme`/颜色资源和 `R.drawable` 图标；避免引用 `MessagesController`/`UserConfig`，否则会把 Telegram 账号状态带进来。

### 2.3 入口切换

1. `TMessagesProj/src/main/AndroidManifest.xml` 注册上述 Activity（`PrivateLoginActivity` 不设为 launcher）。
2. 在 `TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java` 的 `onCreate` 最前面增加：
   ```java
   if (PrivateSession.isPrivateMode(this)) {
       startActivity(new Intent(this, PrivateLoginActivity.class));
       finish();
       return;
   }
   ```
   （`LaunchActivity` 当前在 manifest 中是启动 Activity，约 345 行。）
3. 私有模式下**不要**调用 `ConnectionsManager.init` / `native_init`，避免 Nekogram 启动时连接 Telegram、同步联系人、走官方推送；把 Telegram 登录、更新检查、统计、翻译等网络请求隔离在私有模式之外。
4. 后续可把私有模式做成首次启动选择页："Telegram 账号 / 私有服务器"，或者直接删掉 Telegram 入口做一个纯私有版。

### 2.4 不建议第一版做的事

- 直接改 `ConnectionsManager.sendRequest` 把 TLRPC 对象映射成 JSON：启动时会触发大量 TL 方法，工作量等于在客户端内重写 A 路线的兼容层，且 Nekogram 升级即坏。
- 修改 `TMessagesProj/jni/tgnet/Datacenter.cpp` 的 IP/公钥：那是路线 A（MTProto 自建服务端），与 B 无关。
- 改 `TLRPC.java` 生成代码。

## 3. 里程碑

| 阶段 | 内容 | 验收 |
|---|---|---|
| M0 | 本仓库后端跑通（已完成并用 `server/scripts/smoke.mjs` 验证） | 注册/登录/私聊/群组/频道/编辑/删除保留/管理员审计/媒体/WS 全通过 |
| M1 | fork 新增 `PrivateApiClient.kt` + 登录页 + 会话列表页，入口切到私有模式 | 真机连接自建后端，能登录并看到会话列表 |
| M2 | 私聊页：历史消息、发送文本（乐观消息 + `clientMsgId` 幂等）、WS 实时收发、编辑/删除 | 两台设备互发消息、删除后对方消失、管理员后台可见原文 |
| M3 | 群组/频道页、成员管理、频道发帖权限、已读/typing | 群聊与频道订阅流程可用 |
| M4 | 媒体（图片/语音/文件）上传下载、本地缓存、断线重连、离线待发 | 语音与图片消息可收发 |
| M5 | 通话（LiveKit）、推送（FCM）、阅后即焚、管理端页面 | 后续按需实现 |

## 4. 构建环境要求与当前限制

- Nekogram fork 完整构建需要：JDK 17+、Android SDK + NDK + CMake、Gradle 缓存、20+ git 子模块，推荐 ≥16 GB 内存、≥30 GB 磁盘。
- 当前云端执行环境只有 2 核 / 3.9 GB 内存 / 9.7 GB 磁盘，且没有 Android SDK、JDK 编译器与 Docker，**无法在此构建 APK**；本仓库在这里完成并验证了 Rust 后端、协议文档和客户端网络层源码。
- 构建命令（在具备工具链的机器上）：
  ```bash
  git clone --recursive https://github.com/Nekogram/Nekogram.git nekogram-fork
  cd nekogram-fork && git checkout 059479b0b19ef918c000246a928ffd04ee9a2188
  git submodule update --init --recursive
  # 将 client/PrivateApiClient.kt 复制到 TMessagesProj/src/main/java/tw/nekomimi/privatechat/net/
  # 按第 2 节新增 Activity 与入口切换
  ./gradlew :TMessagesProj_App:assembleDebug
  ```
- 若只想验证私有模式，不必一开始编译全部原生库：可先新建独立 Android 模块/工程，只依赖 `PrivateApiClient.kt` + 自定义 Compose/View 页面，复用 Nekogram 的颜色/图标资源；跑通后再并回 fork。

## 5. 合规提示

- 修改并分发 Nekogram 衍生版本需要遵守其 GPL 许可并公开对应源码；
- 需改名、换图标、使用自己的包名，不得使用 Telegram/Nekogram 商标与官方标识；
- 仅个人自用不对外分发时风险较低，但建议仍使用独立包名避免与原版共存冲突。