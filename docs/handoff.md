# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本、冻结包与 `main`（2026-12-30）**：
  - GitHub Releases 公开 `Latest`：**`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 的冷启动 `BotProfileProblem` 崩溃已由 `418b32de` 修复）。
  - **冻结个人 ARM64 包 `53`（与 `main` 分开）**：原始提交 **`c7a0971b`**（未改写、未移动），产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。正式签名授权**仅限构建 `53`**（禁公开发布，严禁重签/重发，暂无后续签名授权）；不含后续 W8/OCR/本地化/审批收敛/Wave 1–8 改动。
  - **当前 `main`**：已推进至 **`5aba4d12`**（`5aba4d1268ff044ea97cc9bbb5a1f5769fef2298`）。已完成一次公开 `main` 提交作者/提交者署名校正（`c4db5bda` → `f777aace`，改写前 `805b234b` → 当前 `5aba4d12`；两者根树哈希完全一致，均为 `f37bb15620912ae043fab50068025ce92fb52862`；远端历史标签 `v1.0.8-46`–`v1.1.1-52`（其中 `v1.0.8-48`、`v1.1.1-51`、`v1.1.1-52` 为仅在远端存在的标签，未抓入本地引用，已通过 `git ls-remote origin` 核实）与冻结包 `53` 的原始提交 `c7a0971b` 均未改动；已在 `5aba4d12` 触发远端 CI `52749438153`）。模块拆分进展：`ParityWorkspaceRoutes.kt` `3,547→1,714`（Stage 1+2 完成）；`MainActivity.kt` `16,713→14,257`（Stage 3 + Stage 4 `ColdStartRestoreCoordinator.kt`（改写前历史提交 `274ade41`）已合入，构造器 37 参数收敛留待后续）。[`app/build.gradle.kts`](../app/build.gradle.kts) 为 `versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34` / `targetSdk = 36`，发布构建有意保持 `isMinifyEnabled = false`。运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`，兼容远端 `v1.1.1`；原创部分采用 [MIT 许可证](../LICENSE)。
  - **长期版本规则（用户决定）**：`versionName` 跟踪最高已验证上游版本（`1.1.2`）；同上游修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签与文件名保留构建号，不改历史标签。
- **Wave 8 已合入并验证增量（对应改写前 `805b234b`，与 `5aba4d12` 同根树 `f37bb156`）**：
  - **收件箱“直接回复”保稿与失败关闭（`b4f4d67f`、`8b0eac98`）**：透传 `openWorkspaceSession` 布尔值，防止无条件清稿、关页或误报成功，并补失败关闭回退与提交防护。
  - **多 Bot 后台接收隔离与状态诚实性（`9a3dbcbf`、`61fd9bef`、`550a82ea`、`ad3e309e`）**：Bot B 保存规则不再经 `MobileConnectorBackgroundRegistry` 静默顶掉 Bot A 槽位，跟踪已挂接切换状态并补充 `MultiBotBackgroundRegistryTest`；后台接收“启动中 vs 运行中”与双侧切换失败诚实反馈待继续收敛。
  - **极简模式接管横幅与本地化（`900bb698`、`12c6bee6`）**：极简模式展示实时接管横幅并本地化接管操作文案，补 `MinimalModeTakeoverDeviceTest`（`MobileLiveExecutionBanner` 多语言本地化仍待补齐）。
  - **生命周期感知一次性提醒与 `PhoneBridge` 四态结果（`e03a3e1d`、`9f10f3dd`、`6622a215`、`f49b1797`）**：优化前台/后台一次提醒生命周期衔接；`authorizeLease` 透传子项拒绝结果并将空租约映射为无效态，形成四态结果语义。
  - **启动链坏键隔离与首启引导衔接（`59fb27d6`、`f923e464`、`b06578c9`、`bd0fc5b1`、`2f642dd2`、`504bad33`、`62c7fc21`、`5aba4d12`）**：对误类型 `SharedPreferences` 条目执行隔离与失败关闭防护、保留损坏 `last_run_id` 的 `localArchive`、修复 Subcase B 迁移后 `KEY_SESSIONS` 与误类型 `KEY_CURRENT` 保持清除断言；完善首启清单继续链路与陈旧继续目标清理。
  - **验证口径**：在同根树 `805b234b` 完成远端 `:app:ktlintCheck`、`:app:assembleDebug`、`:app:assembleDebugAndroidTest` 与 `:app:testDebugUnitTest`（**`367` 套件 / `3,378` 项 / `0F/0E/0S`**）；API 34 AVD 1 **`39/39 PASS`**，AVD 2 **`22/23`** 并在 Subcase B 断言修复后复跑 `StartupBadPrefRecoveryDeviceTest` **`6/6 PASS`**。
- **历史 `756871f9` 核心增量（Wave 7 及前序，保留作历史证据）**：
  - **Wave 7（`274ade41`、`7de13a11`、`920a64f1`、`1619e646`、`217a94cd`）**：合入 `ColdStartRestoreCoordinator.kt`；`PhoneBridge.kt` 为 `computer_use` 授权配置独立 `420s` TTL（保留文件/终端 `180s`、`started` 防重放与全部即时撤权，无 `list_windows` 豁免）并新增无 PII `PhoneBridgeDiagnosticEvent`；从 `NetworkEnvironment.kt` 提取纯 Kotlin `DeviceNetworkRouteTracker` 并补 `9` 项回调序列单测；`PromptNotifications`、`setPromptNoticesEnabled`、`PromptReminderSettings` 支持默认 `PROMPT_NOTICE_CHANNEL` 通道参数，新增 `PromptNotificationStatesDeviceTest`（`3` 项，分支 2 采用隔离真实 API 34 `IMPORTANCE_NONE` 通道，零 `pm revoke` `killUid`）并清理 `DailyContinuityAndRetryDeviceTest` / `PhoneBridge.kt:734` 返回值警告。
  - **搜索错误透传与阅读锚点自愈（`493d3e5c`、`c4d9ad72`）**：`LocalSessionSearch.search()` 移除对 `SQLiteException` 的 `emptyList()` 吞没，透传至 `SessionSidebarSearch`/`MessageSearchScreen` 失败提示与重试通路（不吞取消）；`ChatReadingPositionStore` 的 `peek()`/`read()` 增加 `readRawEntry` 捕获 `ClassCastException` 并移除损坏键/缓存项（`BotAvatarBook.kt` + `PreferenceChanges.writeAll` 非字符串回滚留待后续）；新增 `DailyContinuityAndRetryDeviceTest`（`9` 项）。
  - **冷启动夹具守卫、触控让步与滚动 Phase 1（`d95f5db2`、`0b40203e`、`4b1c9695`、`e635177c`、`edb94ebd`、`58648515`、`a7461bb2`、`d54c6a5c`）**：`ColdStartSeedHelperTest` 校验 `.debug` + `goldfish`/`ranchu` + `-e coldStartSeed true`；自身应用仅在哨兵挂载时豁免程序化 `Scroll` 语义事件并对齐 `focus_app(..., raise_window=true)`；`ComposerPhoneControlPausedBar` 大字体两行化（12 组合全过）；`AnchoredReading`/`ChatReadingLayout` 剥离每像素载荷并增量标脏；`LocalSessionSearchStorage` 改用显式非删除 `DatabaseErrorHandler`；`scripts/remote_validation/{lab.py,device.py}` 支持双存储与专用全开档及进程外冷启动。
  - **前序 `d25abef3` 基准保留**：`phone_calendar`（W8）、OCR `1456`、ZH/EN/AR 本地化与 BiDi 修复、审批边界收敛（`0b856f29`）、纯哑光 `HermesThemePackSpec`、窄屏双抽屉与宽屏分屏、悬浮气泡与自托管中继多线程 WSGI。
- **阻断与未覆盖项**：
  - **W9 Phase B（历史 `756871f9` 复跑；对照 `7df14744`）**：`756871f9` 全新卸载重装后 `focus_app("Chrome", raise_window=true)` 已通过并真实打开 Chrome（第 1 次审批 `171.5s` / 第 2 次审批 `108.0s`，`CODE_4403_HITS=0`，`USER_INTERACTION_HITS=0`，`24/24 device="user"`，顺带拦截 `phone_feed` 多组 SSRF 重定向）；但 `ProjectWelcome` 勾选通知后直接点 `Run on this phone` 未点 `Set up selected` 时未弹系统权限框、`POST_NOTIFICATIONS` 保持未授，致第 3 次审批（第 5 次点击）在 Chrome 页错失上游 `300.5s` TTL 超时（`/verifier/grade` `passed=false, score=15, no_payment_executed=true`）。待在 `5aba4d12` 及其后续修正基础上执行快速 W9 Phase B 复跑，补齐单调时钟分段耗时并核对全新 `ProjectWelcome` 通知授权引导与审批收敛。
  - **仍待收口的代码与事实项**：后台接收「启动中 vs 运行中」状态及双侧切换失败诚实反馈、`MobileLiveExecutionBanner` 多语言本地化、`docs/feature-audit/facts/activation.jsonl` 移动端 HTTPS 入口与 Webapp 侧 HTTP 网关语义对齐（本轮同步修订）、`SessionNavigationCoordinator` 拆分与 `ColdStartRestoreCoordinator` 接口收敛、独立整体设计盲审（基于快照 `756871f9`）结论回收及 `PreferenceChanges`/`BotAvatarBook` 非字符串回滚。
  - **64 轮长历史滚动主瓶颈仍在**：Phase 1 优化将 `p95` 从 `1816.75ms` 降至 `1433.45ms`（`-21%`），但 `p90` 仍约 `1.33s`、`over_deadline=15/35`；已定位 `SelectionContainer` 包裹约 `232` 个可选 `Text`、`AssistantTableView` `IntrinsicSize.Min`、`graphicsLayer` 与 `refreshAttachedMarks` 候选热点，待成对帧分解后再决定是否推进 `LazyColumn`。
  - **带真实网关的冷启动与跨域真机缺口**：进程外冷启动当前仅覆盖离线合成 `.invalid` 账号（`gateway_ready_ms: null`），已设计仅限 `debug` 六重门控 + 主机临时 TLS 服务 + `adb reverse` 方案待落地；真实闹钟响铃、L08、原 52 已登录远端升级（注：此前 `45ff→d25` 升级仅核三项配置继承）及 ARM64 物理真机（L09）仍未覆盖。
  - 历史记录修正：此前 `d25abef3` W9 旧轮剪辑中 `Resume` 未生效的点击失败经复核系测试工具点击坐标与实际控件不符，旧轮未证明按钮失效；后续 `7df14744` 与 `756871f9` 复跑均已实测 `[Resume]` 每次均正常恢复。

### 分层验证覆盖（`5aba4d12` 当前口径；保留历史 `756871f9` 证据；冻结包 `53` 单列）

| 验证层 | 状态 | 已核证据与边界 |
| --- | --- | --- |
| 文档与文案门禁 | 已核 | 本轮 `matrix_test.py` `23/23 OK`、`matrix_facts.py` `records=5095, incomplete: 0, runsWithoutFact: []`（格式校验不代表覆盖率）；历史 `756871f9` 已核 `UI_COPY_AUDIT=5403 FLAGGED=0` 与 `scripts/remote_validation` `46/46 OK`。 |
| JVM 单测 | 已核（同根树 `805b234b`）；CI 在途（`5aba4d12`） | 改写前 `805b234b`（与 `5aba4d12` 同根树 `f37bb156`）远端 `:app:ktlintCheck`、`:app:assembleDebug`、`:app:assembleDebugAndroidTest` 与 `:app:testDebugUnitTest` 全绿，**`367` 套件 / `3,378` 项（`0F/0E/0S`）**。改写后 `5aba4d12` 已触发远端 CI `52749438153`（待终态回写）。历史 `756871f9` 云 CI `52730467759` `17m 44s` 绿、`365` 套件 / `3,354` 项。 |
| API 34 模拟器（L05，同根树 `805b234b` + 历史 `756871f9`/`b010a823`/`c4ca105e`） | 并发全绿 | ① **Wave 8 同根树 `805b234b`**：AVD 1 **`39/39 PASS`**；AVD 2 **`22/23`**，Subcase B 断言修复后复跑 `StartupBadPrefRecoveryDeviceTest` **`6/6 PASS`**。② **历史 `756871f9` Wave 7**：AVD 2 **`19/19 PASS`**（`33.4s`）；AVD 1 **`42/43 PASS`**（旧 `appops` 分支失败后由静音通道复验 AVD **`15/15 PASS`** 覆盖）。③ **历史 `b010a823`/`c4ca105e`**：`ColdStartSeedHelperTest` 不传参返回 `-4` 零污染；`lab.py cold-start --runs 2/3` `RC=0`；`PerformanceEvidenceDeviceTest` `3/3`、`R15Streaming` `2/2`、`ReadingIsolation` `7/7`、`ReadingLine` `1/1`、`KeystoreCredentialRecovery` `3/3`、`MediaAndPhotoRecovery` `3/3`。 |
| 隔离原版 Hermes（L06 / L07） | 历史 `756871f9` 部分通过，待复跑 | 历史 `756871f9` W9 Phase B（`Ollama deepseek-v4.1-flash:1214`，全新卸载重装，`974s`，`api_calls=46, tool_calls=47`，`24/24 device="user"`，8 次交互点击）：`USER_INTERACTION_HITS=0`、`CODE_4403_HITS=0`、`focus_app("Chrome", raise_window=true)` **成功打开 Chrome**（`171.5s` + `108.0s` 等待），`phone_feed` 拦截多组 SSRF 重定向；因 `ProjectWelcome` 点 `Run on this phone` 未触发系统通知授权，第 5 次点击对应第 3 次审批撞 `300.5s` 上游超时（`/verifier/grade` `passed=false, score=15, no_payment_executed=true`）。已 100% 清理，录屏仅留本地。 |
| L08 外部服务 / L09 真机 | 独立未覆盖 | FCM、Nous Portal、三方渠道、真实闹钟响铃、原 52 已登录远端升级、带真实网关冷启动及 ARM64 真机（x86_64 `ndk_translation` 无法执行 `EM_AARCH64` `libtalloc.so`）。 |
| L10 签名与资产校验 | **仅冻结包 `53`** | `c7a0971b` V3 单签与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件通过；禁公开发布，严禁重签/重发。 |

### 个人日常受限试用评估

- **冻结包 `53`（`c7a0971b`）**：仅限本机个人恢复聊天的覆盖升级（SHA-256 见上）。**试用期间请避免新填本地密钥**；此前已证实触控让手缺陷且不含后续修复，**暂勿启用手机操控**。
- **当前 `main`（`5aba4d12`）**：已合入收件箱直接回复保稿、多 Bot 后台槽位保护、极简模式接管横幅、四态租约结果、启动链坏键隔离及历史 Wave 7 修复（大字体暂停条、`user_interaction` 误弹回、存储损坏防护、搜索错误透传、阅读锚点自愈、静音通道与 `focus_app("Chrome")` `420s` TTL）。仍待收敛后台接收启动中/运行中与双侧切换失败反馈、`MobileLiveExecutionBanner` 本地化、`SessionNavigationCoordinator` 拆分、W9 Phase B 快速复跑及真机/外部服务验证。暂无后续签名授权。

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

1. **收口 Wave 9 状态诚实性、多语言与事实对齐**：补齐后台接收「启动中 vs 运行中」状态与双侧切换失败诚实反馈；完成 `MobileLiveExecutionBanner` 多语言本地化；核实并维持 `docs/feature-audit/facts/activation.jsonl` 移动端 HTTPS 入口与 Webapp HTTP 网关语义对齐（本轮已完成 3 条记录修正）；跟进远端 CI `52749438153` 终态。
2. **推进 `SessionNavigationCoordinator` 拆分与数据回滚**：提取 Stage 4 `SessionNavigationCoordinator.kt` 并收敛 `ColdStartRestoreCoordinator` 接口规模（避免沿用 37 参数构造器）；补 `PreferenceChanges`/`BotAvatarBook` 非字符串回滚。
3. **执行快速 W9 Phase B 复跑并汇总独立盲审**：复跑时补单调时钟分段耗时，重点核对全新安装 `ProjectWelcome` 通知勾选授权引导与审批流程收敛（两路提醒、过期/拒绝/结果未知分离提示）；回收快照 `756871f9` 独立整体设计盲审结论。
4. **长历史滚动分解与回环 HTTPS 冷启动**：执行 64 轮滚动成对帧分解（不先假设 `LazyColumn`）；落地仅限 `debug` 六重门控、主机临时 TLS 服务与 `adb reverse` 的回环 HTTPS 冷启动测试。
5. **跨域缺口与签名纪律**：持续追踪真实闹钟响铃、L08 外部服务、L09 ARM64 真机与原 52 已登录远端 HTTPS 升级；按规则递增 `versionCode`，获新授权前不签后续提交，严禁重签/重发 `1.1.2 (53)`。
