# PhoneLink Fork 自定义改动与上游合并指南

> 本文档用于在合并上游更新时，帮助人工或 AI 准确识别本 Fork（`sjnhnp/phonelink`）的专属功能、保留关键不变量并快速解决冲突。

## 1. 基线信息

- **上游基线提交**：`405e361`（`fix: iOS 构建改为发版时独立附加 IPA`，已合并 `50da46e..405e361` 全部 8 个提交）
- **Fork 专属提交起点**：`5755e5b`（`feat: add end-to-end encryption (E2EE) for SMS bodies`）
- **核心原则**：
  - E2EE 仅在 `host/`、`client/`、`server/`、`src/` 层实现（`bridge/telephony/` 中仅保留 Xiaomi Android 14 `AudioPolicyRoute` `IOProfile name:` 兼容与 `CallAudio` `CHANNEL_OUT_MONO` 自动回退两处最小修复）。
  - **私钥永不上传、永不落盘至服务端**（仅存浏览器 `localStorage` 与 `client/` 原生 `SharedPreferences`）。
  - 未配置公钥时必须**向后兼容明文模式**；已配置公钥但加解密失败时必须**失败封闭（fail-closed）**，禁止回退明文上报或误发密文。
  - 不提交 `phonelink部署指南_xp版.md`、`config.yaml`、`*.local.properties`、`.data/` 等本地文件。

---

## 2. 本 Fork 新增的专属文件（合并时直接保留）

| 文件 | 作用 |
| --- | --- |
| `server/e2ee.js` | Node.js 端 E2EE 加解密、信封与密钥校验、SHA-256 指纹 |
| `src/lib/e2ee.ts` | 前端 WebCrypto 实现、`localStorage` 存取、内存解密缓存、原生壳私钥同步 |
| `host/app/src/main/java/app/phonelink/host/E2eeCrypto.java` | 备用机纯 Java（API 26+）ECDH P-256 + HKDF-SHA256 + AES-256-GCM 加解密 |
| `client/app/src/main/java/app/phonelink/client/E2eeCrypto.java` | 主力机客户端壳通知解密与缺钥/错钥友好文案兜底 |
| `scripts/gen-e2ee-keypair.mjs` | 命令行生成 E2EE 密钥对辅助脚本 |
| `tests/e2ee.test.js` | E2EE 往返、篡改拒绝、WebCrypto 互通、`protocol.js` 与 `host-manager.js` 集成测试 |
| `UPSTREAM_SYNC.md` | 本文件 |

---

## 3. 上游共有文件中的改动点与冲突解决规则

合并上游时，若以下文件发生冲突，**在保留上游新功能/修复的前提下，必须同时保留下列 E2EE 逻辑**：

### 服务端（`server/`）
- **`server/index.js`**
  - `GET /api/client/apk` 使用 `createReadStream` 流式返回 APK，避免大文件 `readFileSync` 阻塞 Node 事件循环和 WebRTC 实时音频泵。
- **`server/protocol.js`**
  - 引入 `isEncryptedBody` / `isValidEnvelope`。
  - `raw.op === 'send'`：当 `isEncryptedBody(args.body)` 为真时，改用 `isValidEnvelope(args.body)` 校验（允许最长 `16384` 字符）；明文分支继续保留上游原有校验规则。
- **`server/host-manager.js`**
  - 引入 `isEncryptedBody`。
  - `storeSms()` 发送 `alert` 时，对密文**禁止 `.slice(0, 120)` 截断**：
    ```js
    const alertBody = isEncryptedBody(message.body) ? message.body : message.body.slice(0, 120);
    ```
  - 确保 `syncHost()` 继续通过 `...status` 透传 `e2eePublicKey` 与 `e2eeClientEnabled`。
  - 保留 `setProfileHidden()` 与 `hidden_profiles` meta 持久化，支持按 `hostId` 隐藏/恢复未激活的历史 SIM 卡（已激活卡永不隐藏，兼容 BeeSIM 远程切卡）。
  - `onEvent()` 中 `message.event === 'media'` 时保留 `message.data?.error` 告警日志。

### 桥接音频与来电号码兼容（`bridge/telephony/`）
- **`bridge/telephony/AudioPolicyRoute.java`**
  - 兼容 Android 14 / Xiaomi ROM 在 `I/O handle:` 与 `0x... (...)` 之间附加 `IOProfile name:...;` 等字段的输出头格式。
  - 新增 `hasRoutedIncallMusic(dump)`（识别 `incall_music` 无 `TELEPHONY_TX` 路由的 ROM）与 `prefersMonoIncallMusic(dump)`（识别仅声明单声道 `0x0001`/`AUDIO_CHANNEL_OUT_MONO` 的 `incall_music` MixPort）。
- **`bridge/telephony/CallAudio.java`**
  - 当 ROM 的 `incall_music` 仅支持单声道（如 Xiaomi MIX 2S Android 14）时优先以 `CHANNEL_OUT_MONO` 打开 `AudioTrack`，`openTrackBest` 失败时自动回退另一声道并按 `AudioTrack.getMinBufferSize()` 钳制最小缓冲。
  - `start()` 允许 `TYPE_TELEPHONY` 设备缺席或直通轨预开失败时延迟至 `MODE_IN_CALL` 后 3 秒窗口内重试发现/打开；若仍不可用则 `degradeUplinkOnly()` 仅停上行并始终保留 `VOICE_DOWNLINK` 与通话接听。
  - 若 ROM 根本未将 `incall_music` 路由至 `TELEPHONY_TX`，则允许直接放行已处于 `active && telephony` 的 `voice_tx` 输出。
  - `AudioRecord.Builder.setContext(context)` 仅在 `SDK_INT >= 31` 调用，避免 Android 11（API 30）来电/拨号初始化音频时触发 `NoSuchMethodError` 导致 `:privileged` 进程崩溃。
- **`bridge/telephony/TelephonyCore.java`**
  - `prepareAudio()` 捕获 `Throwable` 防止底层 ROM `Error` 导致 `:privileged` 整个进程退出。
- **`scripts/activate-host.sh` / `host/app/src/main/java/app/phonelink/host/Activation.java`**
  - 保留上游移除 `pm grant app.phonelink.host android.permission.POST_NOTIFICATIONS` 的修复（避免 MIUI/HyperOS 权限云同步回滚强杀进程）。
  - 按 `ro.build.version.sdk` 动态使用 `if/else`（默认回退 `0`，Android 12+ 启动 `PrivilegeAnchor` 并带 `--no-restart`，Android 11 直接省略 `--no-restart` 避免 `Error: Unknown option: --no-restart`）；激活命令统一推荐跨平台 `adb push activate-host.sh /data/local/tmp/activate-host.sh && adb shell sh /data/local/tmp/activate-host.sh`（避免 Windows PowerShell `$(cat ...)` 将脚本拼成 `#` 注释行）。
- **`bridge/telephony/ShellPlatform.java` / `CallState.java` / `TelephonyCore.java`**
  - 合并上游按活跃 SIM 独立监听来电号码、隔离每通通话号码生命周期（`coarseForSub`/`preciseForSub`/`phoneStateBroadcast`/`armPendingDial`）、`call_log` 兜底上报及 `SmsConfirmGuard` 系统二次确认弹窗守卫（与 `StkProfileSwitcher` 共享 `UI_AUTOMATION_LOCK`）。
  - 保留 `CallState.cleanNumber()` 别名并将 `"unknown"` 过滤并入 `normalizeNumber()`；保留 `scheduleRegistryNumberLookup()` 振铃期 `telephony.registry` 实时取号补盲。
  - 新增 `ShellPlatform.adoptBaselinePermissions(UiAutomation, Context)`，供 `HostInstrumentation`、`releaseAccessibilityAutomation()`、`SmsConfirmGuard` 与 `StkProfileSwitcher` 共用，确保 Android 11（API 30）借权/切卡/发信弹窗守卫结束后始终排除 `RECORD_AUDIO`（避免 `OP_RECORD_AUDIO (27)` 重定向至 `uid 2000` 被拒绝）。
  - 兼容 Android 11（API 30）：移除 `AttributionSource` 硬类型依赖、`queryProvider()` 兼容旧版 `query(String, String, ...)` 签名、`receive()` 兼容 9/8/7 参数 `registerReceiverWithFeature`/`registerReceiver`（Android 13+ 携带 `Context.RECEIVER_EXPORTED`）、精确通话监听回退 `ITelephonyRegistry.listenForSubscriber` + `PhoneStateListener` 掩码、短信发送回退 `SmsManager.getSmsManagerForSubscriptionId(subId)`。
  - 保留上游 `seedSmsState()`、`ACTION_OPPO_SPEECH_SMS_RECEIVED` 与广播 PDU 直采去重逻辑。
- **`server/store.js`**
  - 保留上游外发短信 SQLite 持久化状态机（`createOutgoingSms` / `updateOutgoingSmsAfterDispatch` / `markOutgoingSmsFailed` / `applySmsStatusReceipt`）、`backfillCallNumbers` 及 `observeCall()` 延迟回填。
  - `upsertSms()` 在上游单调主键与双源去重基础上兼容 `PLE2EE1:` 非确定性密文：`provider` 精确匹配按 `device_sms_id + date + type + norm_number` 去重，`broadcast`/`provider` 入站跨源合并（15 秒窗口）及 `outgoing`/`provider` 出站跨源合并（`2b`）均兼容密文；出站 `2b` 合并时若两端均为密文，以托管机回传的客户端公钥密文替换原发往托管机的在途密文，保证客户端可解密归档历史。
- **`tests/java/AudioPolicyRouteTest.java`**
  - 保留 Android 14 `IOProfile name:incall_music;` 与单声道/孤立 `incall_music` 回归测试，并在 `release.yml` 同步接入上游新增的 `CallStateTest` 与 `SmsConfirmPolicyTest`。

### 备用机托管端（`host/`）
- **`host/app/src/main/AndroidManifest.xml` / `HostService.java` / `MainActivity.java` / `HostInstrumentation.java`**
  - 为 Android 11（API 30，`targetSdk 32`）声明 `RECORD_AUDIO` 与 `HostService` `android:foregroundServiceType="microphone"`，在已授录音权限时以 `FOREGROUND_SERVICE_TYPE_MICROPHONE` 启动前台服务并在界面提供一键授权；同时在 `HostInstrumentation` 中仅于 Android 11 借用 `com.android.shell` 除 `RECORD_AUDIO` 外的全部权限（保留 `CAPTURE_AUDIO_OUTPUT` 等），避免 `ShellDelegate` 将 `OP_RECORD_AUDIO (27)` 重定向到处于 `[cch-s]` 缓存态的 `com.android.shell`（uid 2000）而被 `AudioPolicyService` 拒绝。
- **`host/app/src/main/java/app/phonelink/host/HostService.java`**
  - 保留 `getClientE2eePublicKey()`、`encryptSmsIfConfigured(JSONObject)`、`ensureHostKeyPair(Context)`。
  - 保留 `events.event()` 中 `evName.equals("sms")` 时的加密（失败则 `return` 拒绝明文上报）。
  - 保留 `op.equals("send")` 时对 `PLE2EE1:` 正文解密后再调用 `bridge.request(...)`（失败直接抛错）。
  - 保留 `op.equals("status")` 注入 `e2eePublicKey` / `e2eeClientEnabled`，以及 `op.equals("history")` 逐条加密 `messages[]`。
  - 保留 `READ_CALL_LOG` 可选权限（仅由用户在 App 内手动授权，禁止写入 `activate-host.sh` `pm grant`）及 `HostService` 挂断后 `CallLog` 延迟回填兜底，用于 Android 11 / MIUI 12.5 `shell` 无 `READ_CALL_LOG` 权限时的备用机物理拨号盘呼出取号。
- **`host/app/src/main/java/app/phonelink/host/MainActivity.java`**
  - 保留 `e2eePublicKey`（可选）输入框、校验与 `SharedPreferences("host")` 保存逻辑，以及本机发送加密指纹展示。
- **`host/app/build.gradle`**
  - `minSdk` 为 `30`（Android 11+）；统一版本号支持 `PHONELINK_VERSION_NAME` / `PHONELINK_VERSION_CODE` 环境变量覆盖（默认 `3.0.0` / `30000`）。

### 主力机保活壳（`client/`）
- **`client/app/src/main/java/app/phonelink/client/ClientConfig.java`**
  - 保留 `KEY_E2EE_PRIVATE_KEY`、`e2eePrivateKey` 字段、`setE2eePrivateKey(Context, String)` 与兼容旧签名的重载构造函数。
- **`client/app/src/main/java/app/phonelink/client/MainActivity.java`**
  - 保留 `NativeBridge` 中的 `getE2eePrivateKey()` 与 `setE2eePrivateKey(String)`。
- **`client/app/src/main/java/app/phonelink/client/KeepAliveService.java`**
  - 处理 `alert` 且 `kind === "sms"` 时，实时读取 `ClientConfig.load(this).e2eePrivateKey`，调用 `E2eeCrypto.decryptForNotification(privKey, body)` 后再通知。
- **`client/app/src/main/java/app/phonelink/client/KeepAliveService.java` / `AudioRouteHelper.java` / `IncomingCallActivity.java` / `NotificationHelper.java`**
  - 合并上游振铃中途收到真实号码/详情时的静默就地刷新（`updateOnly` / `updateIncomingCall` / `IncomingCallActivity.updateUi`，不中断响铃），同时保留 Fork 的锁屏/亮屏分流（`useFullScreen`）、单一铃声/震动源、接听/挂断后短时抑制重复 `ringing`、`connected == true` 防假来电死循环与本地通讯录 `contactName` + 原号码展示。
  - 合并上游 `AudioRouteHelper` 单一后台线程 `HandlerThread("phonelink-audio-route")` 改造（修复通话中切换免提触发 ANR），`applyLatest()` 在 `callAudioActive` 为真时始终优先维持 `MODE_IN_COMMUNICATION` 并放弃铃声焦点，保留防上行静音 `-70 dBFS` 不变量；`KeepAliveService.stopRingtoneAndVibration()` 统一调用 `AudioRouteHelper.stopRingtone(this)`，`IncomingCallActivity` 移除上游重复的 `startAlert()`/`stopAlert()` 以维持单一铃声/震动源。
  - 使用 `ContactsHelper`（`READ_CONTACTS`）在主力机本地将号码映射为系统通讯录姓名（如「小明」），绝不上传服务器。
- **`client/app/src/main/res/drawable/ic_message.xml` / `NotificationHelper.java`**
  - 新短信通知（`path` 以 `/sms` 开头）使用白色单色气泡图标 `ic_message`，来电/保活/上下线保持 `ic_phone`。
- **`client/app/src/main/java/app/phonelink/client/ContactsHelper.java` / `src/lib/contacts.ts`**
  - 仅在主力机本地读取通讯录姓名并匹配来电画面、通知、通话记录与短信会话标题。
- **`client/app/build.gradle`**
  - 统一版本号支持 `PHONELINK_VERSION_NAME` / `PHONELINK_VERSION_CODE` 环境变量覆盖（默认 `3.0.0` / `30000`）。

### 前端 PWA（`src/`）
- **`src/lib/types.ts`**：`HostState` 保留 `e2eePublicKey?: string; e2eeClientEnabled?: boolean;`。
- **`src/lib/native.ts`**：保留 `getNativeE2eePrivateKey` / `setNativeE2eePrivateKey` 桥接方法。
- **`src/lib/client.tsx`**：保留启动时 `syncStoredE2eeKeyToNative()`、`e2eeVersion` / `bumpE2eeVersion`，以及 `alert` (`kind === 'sms'`) 密文异步解密后再写入弹窗和响铃；合并上游 `updateOnly` 来电提醒就地刷新；将 `selectedHostId` 持久化至 `localStorage`（`phonelink:active-host:v1`），无有效记忆时优先回退至首个在线线路而非盲选离线的 `hosts[0]`。
- **`src/pages/SmsPage.tsx`**：
  - 合并上游 `HostChipStrip` 多线路切换与跨线路自动清筛选、`phoneNumbersMatch` 会话归并、外发短信持久化状态图标（发送中/已发送/已送达/发送失败）与气泡重发交互。
  - 保留 `decryptedMap` 异步解密、`resolveDisplayBody()`（验证码提取、正文预览、复制均基于解密结果；未解密时显示提示且不提取验证码）、`Lock` 加密标记与 `useContacts()` 本地联系人姓名。
  - 保留 `appliedQ` 搜索与 `upsertMessageIntoState` 实时消息对密文的客户端过滤放行。
  - 保留 `handleReplySend()`、`handleComposeSend()` 与 `handleRetrySms()` 在 `outgoingE2eePub` 有效时加密（重发若已是 `PLE2EE1:` 密文则不重复加密）。
- **`src/lib/e2ee.ts`**
  - 缓存已导入的 PKCS#8 `CryptoKey`（私钥变更/清除时失效）并对 `decryptCache` 设上限（2000 条 FIFO 淘汰），避免列表渲染重复导入密钥与长驻页面内存无限增长。
- **`src/pages/CallsPage.tsx`**
  - 合并上游 `HostChipStrip` 多线路切换与跨线路自动清筛选；保留 `useContacts()` 本地联系人姓名与通话结束/延迟 CallLog 回填自动刷新列表。
- **`src/pages/Dialer.tsx` / `src/components/ProfilePicker.tsx`**：多设备且存在已激活卡时合并为一排一键切卡胶囊条（同时切换 `hostId` 与 `profileId`，避免历史未激活卡混淆）；单设备与短信页未激活胶囊显式标注「未激活」。
- **`src/lib/theme.ts` / `src/App.tsx`**：支持「跟随系统 / 浅色 / 深色」三模式并实时同步 `prefers-color-scheme` 与原生状态栏。
- **`Dockerfile` / `.dockerignore`**：合入上游 `COPY --chown=node:node client/app ./client/app` 配合 `.dockerignore` 白名单，确保单独勾选 `build_docker`（不预编客户端 APK）也能构建镜像。
- **`client/app/build.gradle` / `host/app/build.gradle`**：同时兼容 Fork 环境变量 `PHONELINK_KEYSTORE_*` 与上游 `scripts/signing.gradle`（`PHONELINK_SIGNING_*`）。
- **`ios/`（上游新增实验性 iPhone 客户端）**：保留上游 `ios/`、`scripts/build-ios.sh` 与 `.github/workflows/ios.yml`（需 macOS 构建，未纳入本 Fork `release.yml`）；注：`ios/PhoneLink/RealtimeClient.swift` 尚未实现本地 E2EE 通知解密（启用 E2EE 时 iOS 系统通知会显示密文，打开 `WKWebView` 界面可正常 WebCrypto 解密）。
- **`src/pages/StatusPage.tsx`**：保留「端到端加密 (E2EE)」设置区块与检查更新逻辑，合入上游 iOS 平台隐藏 APK 更新入口并将 iOS 发布页链接指向 `sjnhnp/phonelink/releases`。

---

## 4. 协议不变量（严禁随意改动）

改动以下参数会破坏历史密文兼容与跨端互通：

- 前缀：`PLE2EE1:`
- 曲线：`P-256`（`secp256r1` / `prime256v1`）
- 公钥格式：未压缩 65 字节 `0x04 || X(32) || Y(32)`，无填充 base64url（87 字符）
- 私钥格式：PKCS#8 DER，无填充 base64url
- KDF：`HKDF-SHA256`，`salt` 为空（32 个零字节），`info` 为 UTF-8 `"phonelink-e2ee-v1"`，输出 32 字节
- AEAD：`AES-256-GCM`，IV 12 字节，tag 128-bit，AAD 为 UTF-8 `"PLE2EE1:<ephPub65_b64url>"`
- 最大信封长度：`16384` 字符
- 指纹：`SHA-256(rawPub65)` 前 8 字节大写十六进制，格式 `XXXX-XXXX-XXXX-XXXX`

---

## 5. 标准合并上游与验证流程

```bash
# 1. 拉取上游（若未添加 remote，先替换为实际原始仓库地址）
git remote add upstream <ORIGINAL_UPSTREAM_REPO_URL> 2>/dev/null || true
git fetch upstream

# 2. 创建合并分支，合并上游（对照第 2、3 节解决冲突）
git checkout -b sync/upstream-$(date +%Y%m%d)
git merge upstream/main

# 3. 核对版本递增：确保 client/app/build.gradle 与 host/app/build.gradle 高于合并前和上游版本

# 4. 本地验证
npm ci
npm test
npm run build
```

> 注：`tests/auth-config.test.js` 已使用 `pathToFileURL()` 兼容 Windows ESM 导入，`npm test` 在 Windows 与 Linux 下均应全部通过。

### 发版流程（GitHub Actions）

本仓库 `.github/workflows/release.yml` 已配置单 Job 一键构建与发布（不残留临时 Artifact 附件），**Docker 镜像、客户端 APK、托管端 APK 与服务端 `/api/client/apk/info` 统一使用同一个版本号**，支持 `workflow_dispatch` 手动勾选构建目标（`build_all` / `build_client` / `build_host` / `build_docker` / `include_activate_script`），并支持：
- 推送 `v*` 标签，或
- 在 GitHub 网页进入 **Actions → Release → Run workflow**，**`tag` 留空会自动读取 `package.json` 基线与最新 Git tag，递增 patch 版本号**（首次发布为 `v3.0.0`，后续为 `v3.0.1`、`v3.0.2`；同步通过 `PHONELINK_VERSION_NAME` / `PHONELINK_VERSION_CODE` 注入双端 APK，并通过 `APP_VERSION` build-arg 注入 Docker 镜像 `PHONELINK_VERSION`）。

Android APK 固定签名：
- `client/app/build.gradle` 与 `host/app/build.gradle` 支持读取环境变量 `PHONELINK_KEYSTORE_PATH` / `PHONELINK_KEYSTORE_PASSWORD` / `PHONELINK_KEY_ALIAS` / `PHONELINK_KEY_PASSWORD` 覆盖 `debug` 签名，避免每次 CI 随机生成签名导致覆盖安装必须先卸载。
- 在 GitHub Secrets 配置 `ANDROID_KEYSTORE_BASE64`（可选配合 `ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）后自动启用；**严禁将 `.jks` / `.keystore` 提交到仓库**。

单次运行会自动产出并发布以下全部资产（统一为 `v<ver>`）：
1. **主力机客户端 APK**：`phonelink-client-v<ver>.apk`
2. **备用机托管端 APK**：`phonelink-host-v<ver>.apk`
3. **激活脚本**：`activate-host.sh`
4. **多架构 Docker 镜像（`linux/amd64` + `linux/arm64`，已内置同版本客户端 APK 与 `PHONELINK_VERSION`）**：`ghcr.io/sjnhnp/phonelink:v<ver>`（正式版同步更新 `:latest`）
5. **校验文件**：`SHA256SUMS.txt`
