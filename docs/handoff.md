# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本、冻结包与 `main`（2026-12-30）**：
  - GitHub Releases 公开 `Latest`：**`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 的冷启动 `BotProfileProblem` 崩溃已由 `418b32de` 修复）。
  - **冻结个人 ARM64 包 `53`（与 `main` 分开）**：提交 **`c7a0971b`**，产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。正式签名授权**仅限构建 `53`**（禁公开发布，严禁重签/重发，暂无后续签名授权）；不含后续 W8/OCR/本地化/审批收敛/Wave 1–5 改动。
  - **当前 `main`**：已验证并推送至 **`756871f9`**（在 `b010a823` 基础上合入 Wave 7；云 CI `52730467759` `17m 44s` 全绿）。模块拆分进展：`ParityWorkspaceRoutes.kt` `3,547→1,628`（Stage 1+2 完成）；`MainActivity.kt` `16,713→14,237`（Stage 3 + Stage 4 `ColdStartRestoreCoordinator.kt` `274ade41` 已合入，构造器 37 参数收敛留待后续）。[`app/build.gradle.kts`](../app/build.gradle.kts) 为 `versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34` / `targetSdk = 36`，发布构建有意保持 `isMinifyEnabled = false`。运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`，兼容远端 `v1.1.1`；原创部分采用 [MIT 许可证](../LICENSE)。
  - **长期版本规则（用户决定）**：`versionName` 跟踪最高已验证上游版本（`1.1.2`）；同上游修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签与文件名保留构建号，不改历史标签。
- **`756871f9` 已合入核心增量（在前序 `b010a823` 基础上）**：
  - **Wave 7（`274ade41`、`7de13a11`、`920a64f1`、`1619e646`、`217a94cd`）**：合入 `ColdStartRestoreCoordinator.kt`（`MainActivity.kt` `-396` 行）；`PhoneBridge.kt` 为 `computer_use` 授权配置独立 `420s` TTL（保留文件/终端 `180s`、`started` 防重放与全部即时撤权，无 `list_windows` 豁免）并新增无 PII `PhoneBridgeDiagnosticEvent`（`420s` 仅缓解单次审批提前截断，完整审批体验按 `#1365` 推进）；从 `NetworkEnvironment.kt` 提取纯 Kotlin `DeviceNetworkRouteTracker` 并补 `9` 项回调序列单测；`PromptNotifications`、`setPromptNoticesEnabled`、`PromptReminderSettings` 支持默认 `PROMPT_NOTICE_CHANNEL` 通道参数，新增 `PromptNotificationStatesDeviceTest`（`3` 项，分支 2 采用隔离真实 API 34 `IMPORTANCE_NONE` 通道，零 `pm revoke` `killUid`）并清理 `DailyContinuityAndRetryDeviceTest` / `PhoneBridge.kt:734` 返回值警告。
  - **搜索错误透传与阅读锚点自愈（`493d3e5c`、`c4d9ad72`）**：`LocalSessionSearch.search()` 移除对 `SQLiteException` 的 `emptyList()` 吞没，透传至 `SessionSidebarSearch`/`MessageSearchScreen` 失败提示与重试通路（不吞取消）；`ChatReadingPositionStore` 的 `peek()`/`read()` 增加 `readRawEntry` 捕获 `ClassCastException` 并移除损坏键/缓存项（`BotAvatarBook.kt` + `PreferenceChanges.writeAll` 非字符串回滚留待下批处理）；新增 `DailyContinuityAndRetryDeviceTest`（`9` 项，覆盖 `WorkManagerRetryAfterBackend` 重启取消、`NetworkEnvironment`/`DeviceNetwork` 与阅读锚点 LRU/损坏自愈/跨账号隔离）。
  - **冷启动夹具显式守卫与失败关闭（`d95f5db2`）**：`ColdStartSeedHelperTest` 两个入口首行均校验 `.debug` + `goldfish`/`ranchu` + `-e coldStartSeed true`；`device.py` 显式传参并严判 `pass == 1`、`outcome == "pass"`，将 `ASSUMPTION_FAILURE`（`-4`）等非通过结果一律失败关闭。
  - **触控让步与 `v1.1.2` 聚焦协议对齐（`0b40203e`、`4b1c9695`）**：自身应用仅在哨兵挂载时豁免程序化 `Scroll` 语义事件（不压制 `TextChange` 或降级态滚动，不削弱目标应用与 `ACTION_OUTSIDE`）；对齐 `focus_app(..., raise_window=true)`、无 session `bring_to_front` 与最多 2 次 `list_windows`。
  - **暂停横幅大字体两行化修复（`e635177c`）**：`ComposerPhoneControlPausedBar` 在 `fontScale >= 1.35f` 时改为上文下操作按钮两行布局，`1.0x/1.3x/1.5x` × 中英文 × `UserTouch/Manual` 全 12 组合均零截断、零重叠、热区 `>= 40.dp`。
  - **长历史滚动 Phase 1 优化（`edb94ebd`）**：`AnchoredReading` 剥离每像素载荷、停掉 `onUserScroll` 每像素全树扫描、`ChatReadingLayout` 增量 `marksDirty`（含嵌套 `ReadingSection` 偏移标脏）、移出根组合 `isScrollInProgress`、隔离 `showJump` 与 `TranscriptEdgeRailHost`。
  - **存储损坏与凭据恢复加固（`58648515`）**：`LocalSessionSearchStorage` 改用显式非删除 `DatabaseErrorHandler`（不静默删库、不动 sibling DB 或 owner 指针）；`LocalSessionSearch.search()` 对 `SQLiteException` 透传错误至 UI 重试通路（见 `493d3e5c`，不静默返回空列表，取消异常照常传播）；新增 Keystore 损坏/篡改/跨源 AAD 恢复及 `SentPhotoStore`/附件/头像落盘后恢复 API 34 测试与 `WorkspacePersistenceCoordinator`/发送回滚单测。
  - **双存储/全开隔离验证器与进程外冷启动（`a7461bb2`、`d54c6a5c`）**：`scripts/remote_validation/{lab.py,device.py}` 支持 opt-in `--storage {cache,project}`、限定 `--sudo`、`--profile {shared,dedicated}`（专用档无固定 CPU/内存配额并保留 `CPU/IO/MemoryAccounting=yes`、无换页与隔离约束）及 `cold-start` 离线种子进程外冷启动基准。
  - **前序 `d25abef3` 基准保留**：`phone_calendar`（W8）、OCR `1456`、ZH/EN/AR 本地化与 BiDi 修复、审批边界收敛（`0b856f29`）、纯哑光 `HermesThemePackSpec`、窄屏双抽屉与宽屏分屏、悬浮气泡与自托管中继多线程 WSGI。
- **阻断与未覆盖项**：
  - **W9 Phase B（`756871f9` 复跑；对照 `7df14744`）**：`756871f9` 全新卸载重装后 `focus_app("Chrome", raise_window=true)` 已通过并真实打开 Chrome（审批 `#1` `171.5s` / `#2` `108.0s`，`CODE_4403_HITS=0`，`USER_INTERACTION_HITS=0`，`24/24 device="user"`，顺带拦截 `phone_feed` 多组 SSRF 重定向）；但 `ProjectWelcome` 勾选通知后直接点 `Run on this phone` 未点 `Set up selected` 时未弹系统权限框、`POST_NOTIFICATIONS` 保持未授，致审批 `#3`（`click #5`）在 Chrome 页错失上游 `300.5s` TTL 超时（`/verifier/grade` `passed=false, score=15, no_payment_executed=true`）。另 `420s` TTL 仅缓解单次提前失效，完整审批分段耗时、减少重复审批与过期/拒绝/结果未知分离提示仍待落实。
  - **Wave 8 新检出待修（`#1367`、`#1362`、`#1366`）**：① 收件箱“直接回复”丢失 `openWorkspaceSession` 布尔值且无条件清稿/关页/报成功；② Bot B 保存后台接收规则可能经 `MobileConnectorBackgroundRegistry` 静默顶掉 Bot A 运行态；③ 极简模式仍运行 `ForegroundMobileGrantReceiver` 却在 `ParityRootOverlays:684` 早退隐藏接管横幅（待锁释放）；④ 启动链坏键分类型防护（`AccountStorageScope`/`ChatPreferences`/`SavedSessionIndex`/`PhoneStartupCache`/`ColdStartRestoreCoordinator`）与独立整体设计盲审（`756871f9`）并行进行。
  - **64 轮长历史滚动主瓶颈仍在**：Phase 1 优化将 `p95` 从 `1816.75ms` 降至 `1433.45ms`（`-21%`），但 `p90` 仍约 `1.33s`、`over_deadline=15/35`；已定位 `SelectionContainer` 包裹约 `232` 个可选 `Text`、`AssistantTableView` `IntrinsicSize.Min`、`graphicsLayer` 与 `refreshAttachedMarks` 候选热点，待成对帧分解后再决定是否推进 `LazyColumn`。
  - **带真实网关的冷启动与跨域真机缺口**：进程外冷启动当前仅覆盖离线合成 `.invalid` 账号（`gateway_ready_ms: null`），已设计仅限 `debug` 六重门控 + 主机临时 TLS 服务 + `adb reverse` 方案（`#1310`）；真实闹钟响铃、L08、原 52 已登录远端升级（注：此前 `45ff→d25` 升级仅核三项配置继承）及 ARM64 物理真机（L09）仍未覆盖。
  - 历史记录修正：此前 `d25abef3` W9 旧轮剪辑中 `Resume` 未生效的点击失败经复核系测试工具点击坐标与实际控件不符，旧轮未证明按钮失效；后续 `7df14744` 与 `756871f9` 复跑均已实测 `[Resume]` 每次均正常恢复。

### 分层验证覆盖（`756871f9` 当前口径；冻结包 `53` 单列）

| 验证层 | 状态 | 已核证据与边界 |
| --- | --- | --- |
| 文档与文案门禁 | 已核 | `UI_COPY_AUDIT=5403 FLAGGED=0`；`matrix_test.py` `23/23 OK`；`matrix_facts.py` `records=5095, incomplete: 0, runsWithoutFact: []`（格式校验不代表覆盖率）；`scripts/remote_validation` `46/46 OK`。 |
| JVM 单测 | 已核（`756871f9`） | 云 CI `52730467759` **`17m 44s`** 绿；专用 Linux 主机 `:app:ktlintCheck` + `:app:testDebugUnitTest` 绿，**`365` 套件 / `3,354` 项（`0F/0E/0S`）**（含 `DeviceNetworkRouteTrackerTest` `9/9`、`PhoneBridgeTest` `32/32`）。 |
| API 34 模拟器（L05，`756871f9` + 前序 `b010a823`/`c4ca105e`） | 并发全绿 | 独立 `PrivateNetwork` + NVMe、`4 vCPU / 2048 MiB`、无配额限制、零残留 `hav-*` 单元：① **Wave 7 AVD 2（`151s`）**：**`19/19 PASS`**（`33.4s`：`DailyContinuityAndRetryDeviceTest` `9/9`、`LocalSessionSearchStorageDeviceTest` `4/4`、`PhoneControlPauseTicketDeviceTest` `5/5`、`TouchYield#scenario6` `1/1`）。② **Wave 7 AVD 1（`173.4s`）**：**`42/43 PASS`**（`ColdStartUpgrade`、`PhoneStartupCache`、`FirstLaunchNotificationOptIn`、`PrivatePromptReminder` 全绿；`PromptNotificationStates` 旧 `appops` 分支失败，改用隔离 `IMPORTANCE_NONE` 通道后由 ③ 复验全绿）。③ **Wave 7 静音通道复验 AVD（`107.9s`）**：**`15/15 PASS`**（`17.885s`：`FirstLaunchNotificationOptIn` `5/5` → `PromptNotificationStates` `3/3` → `PrivatePromptReminder` `7/7`）。④ **前序 `b010a823`/`c4ca105e`**：`ColdStartSeedHelperTest` 不传参返回 `-4` 零污染；`lab.py cold-start --runs 2/3` `RC=0`；`PerformanceEvidenceDeviceTest` `3/3` + `R15Streaming` `2/2` + `ReadingIsolation` `7/7` + `ReadingLine` `1/1` + `KeystoreCredentialRecovery` `3/3` + `MediaAndPhotoRecovery` `3/3`。 |
| 隔离原版 Hermes（L06 / L07） | Chrome 与 TouchYield 过；审批 #3 超时 | `756871f9` W9 Phase B（`Ollama deepseek-v4.1-flash:1214`，全新卸载重装，`974s`，`api_calls=46, tool_calls=47`，`24/24 device="user"`，8 次交互点击）：`USER_INTERACTION_HITS=0`、`CODE_4403_HITS=0`、`focus_app("Chrome", raise_window=true)` **成功打开 Chrome**（`171.5s` + `108.0s` 等待），`phone_feed` 拦截多组 SSRF 重定向；因 `ProjectWelcome` 点 `Run on this phone` 未触发系统通知授权，`click #5` 审批 #3 撞 `300.5s` 上游超时（`/verifier/grade` `passed=false, score=15, no_payment_executed=true`）。已 100% 清理，录屏仅留本地。 |
| L08 外部服务 / L09 真机 | 独立未覆盖 | FCM、Nous Portal、三方渠道、真实闹钟响铃、原 52 已登录远端升级、带真实网关冷启动及 ARM64 真机（x86_64 `ndk_translation` 无法执行 `EM_AARCH64` `libtalloc.so`）。 |
| L10 签名与资产校验 | **仅冻结包 `53`** | `c7a0971b` V3 单签与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件通过；禁公开发布，严禁重签/重发。 |

### 个人日常受限试用评估

- **冻结包 `53`（`c7a0971b`）**：仅限本机个人恢复聊天的覆盖升级（SHA-256 见上）。**试用期间请避免新填本地密钥**；此前已证实触控让手缺陷且不含后续修复，**暂勿启用手机操控**。
- **当前 `main`（`756871f9`）**：大字体暂停条截断、`user_interaction` 误弹回、存储损坏静默删库、搜索错误吞没、阅读锚点非字符串崩溃、冷启动夹具误跑、静音通道回退及 `focus_app("Chrome")` `180s` 提前截断均已核。正并行修复 `#1367` ①/②（收件箱保稿、双 Bot 后台隔离）、`#1362` ①（启动链坏键防护）及独立盲审 `#1366`，极简模式接管横幅与首启通知引导待锁释放后跟进。暂无后续签名授权。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一进度台账，[审计索引](feature-audit/README.md)区分现行 `facts/` 与历史 `runs/`。**仅按负责域查阅 `feature-coverage.md` 对应章节与 `docs/feature-audit/facts/<domain>.jsonl`（36 份），勿预先通读整份覆盖矩阵**：
  - 对话与导航：`composer`、`navigation`、`routing`、`origins`、`targets`、`common-copy`、`common-menu`、`common-refresh`、`guidance`、`activation`、`prompt-library`、`workspace-widget`
  - 阅读、模型与消息：`reader`、`common-reader-actions`、`common-reader-export`、`common-reader-open`、`common-reader-receipts`、`common-reader-state`、`models`、`ongoing-and-bubbles`、`result-notifications`、`scheduled-tasks`
  - Agent、文件与代码：`agent-delivery`、`agent-exchange`、`files`、`git-writes`、`network-core`、`runtime`、`remaining-27-tasks`
  - 授权与设备能力：`approval-policy`、`grant-controls`、`phone-calendar`、`phone-reminders`、`device-contacts-location`、`device-health`、`device-storage`
- 规范：[产品哲学](product-philosophy.md)、[验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[兼容性](compatibility.md)、[模块边界](architecture/module-boundaries.md)、[技术演进](technology-inventory.md)。独立盲审按任务书第三章隔离。
- 关键源码：`MainActivity.kt`、`SessionPersistenceModels.kt`、`WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`、`designsystem/HermesComponents.kt`、`NativeGatewaySocket`、`gateway/GatewayService.kt` / `RuntimeWorker`、`MobileGrantPolicyEngine.evaluate`、`NetworkEnvironment` / `ServiceChecks`、`ParityOpsRoutes.kt`。
- 授权绑定用户、设备、Bot、能力、操作类型、数据范围和有效期；范围内自动执行，撤权立即生效。主题只用 `HermesThemePackSpec`；首启与关于页保留非官方身份、Nous Research 致谢及官方应用入口，关于页保留[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. **修复 `#1367` 日常交界问题与 `#1362` 启动坏键防护（Wave 8 并行进行中）**：修复收件箱“直接回复”丢失 `openWorkspaceSession` 布尔值导致清稿/关页/误报成功；保护双 Bot 后台接收不被 Bot B 保存规则静默替换；为启动链关键 `SharedPreferences` 键补分类型损坏防护与 API 34 实证；极简模式接管横幅（`ParityRootOverlays.kt`）与首启通知引导（`ProjectIntroduction.kt`）待锁释放后落地。
2. **完成 `#1366` 独立整体设计盲审与 `#1365` W9 审批体验收敛**：汇总快照 `756871f9` 独立整体设计盲审结论；落实前台未读同回合请求转后台一次提醒（不重放已读/历史/过期），分离过期/拒绝/结果未知提示，复跑 W9 时补单调时钟分段耗时并实测两路。
3. **持续拆分与性能/网关验证**：推进 Stage 4 `SessionNavigationCoordinator.kt` 并收敛 `ColdStartRestoreCoordinator` 接口规模（避免沿用 37 参数构造器）；执行 64 轮滚动成对帧分解（R2，不先假设 `LazyColumn`）；落地仅限 `debug` 六重门控与临时 TLS 服务的 `#1310` 回环 HTTPS 冷启动（R3）；补 `PreferenceChanges`/`BotAvatarBook` 非字符串回滚。
4. **登记与签名纪律**：持续追踪真实闹钟响铃、L08、L09 与原 52 已登录远端 HTTPS 升级；按规则递增 `versionCode`，获新授权前不签后续提交，严禁重签/重发 `1.1.2 (53)`。
