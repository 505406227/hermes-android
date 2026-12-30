# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本、冻结包与 `main`（2026-12-30）**：
  - GitHub Releases 公开 `Latest`：**`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 的冷启动 `BotProfileProblem` 崩溃已由 `418b32de` 修复）。
  - **冻结个人 ARM64 包 `53`（与 `main` 分开）**：提交 **`c7a0971b`**，产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。正式签名授权**仅限构建 `53`**（禁公开发布，严禁重签/重发，暂无后续签名授权）；不含后续 W8/OCR/本地化/审批收敛/Wave 1–5 改动。
  - **当前 `main`**：已验证并推送至 **`c4ca105e`**（含 `c255e078` 及其后的 Wave 5 全部 5 条线）。模块拆分进展：`ParityWorkspaceRoutes.kt` `3,547→1,628`（Stage 1+2 完成：`CoroutineResults.kt`、`ParityLogRouting.kt`、`ParityGatewayRouting.kt`、`ParityGitReviewRoute.kt`、`ParityCommandCenter.kt`、`ParityLiveVoiceRoute.kt`、`readDocumentBytesBounded` 迁入 `ParityExternalActions.kt`）；`MainActivity.kt` `16,713→14,632`（Stage 3 完成：`SessionModels.kt`、`WorkspacePersistenceCoordinator.kt`）。[`app/build.gradle.kts`](../app/build.gradle.kts) 为 `versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34` / `targetSdk = 36`，发布构建有意保持 `isMinifyEnabled = false`。运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`，兼容远端 `v1.1.1`；原创部分采用 [MIT 许可证](../LICENSE)。
  - **长期版本规则（用户决定）**：`versionName` 跟踪最高已验证上游版本（`1.1.2`）；同上游修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签与文件名保留构建号，不改历史标签。
- **`c4ca105e` 已合入核心增量（在前序 `d25abef3` 基础上）**：
  - **触控让步与 `v1.1.2` 聚焦协议对齐（`0b40203e`、`4b1c9695`）**：自身应用仅在哨兵挂载时豁免程序化 `Scroll` 语义事件（不压制 `TextChange` 或降级态滚动，不削弱目标应用与 `ACTION_OUTSIDE`）；对齐 `focus_app(..., raise_window=true)`、无 session `bring_to_front` 与最多 2 次 `list_windows`。
  - **暂停横幅大字体两行化修复（`e635177c`）**：`ComposerPhoneControlPausedBar` 在 `fontScale >= 1.35f` 时改为上文下操作按钮两行布局，`1.0x/1.3x/1.5x` × 中英文 × `UserTouch/Manual` 全 12 组合均零截断、零重叠、热区 `>= 40.dp`。
  - **长历史滚动 Phase 1 优化（`edb94ebd`）**：`AnchoredReading` 剥离每像素载荷、停掉 `onUserScroll` 每像素全树扫描、`ChatReadingLayout` 增量 `marksDirty`（含嵌套 `ReadingSection` 偏移标脏）、移出根组合 `isScrollInProgress`、隔离 `showJump` 与 `TranscriptEdgeRailHost`。
  - **存储损坏与凭据恢复加固（`58648515`）**：`LocalSessionSearchStorage` 改用显式非删除 `DatabaseErrorHandler`（不静默删库、不动 sibling DB 或 owner 指针）；`LocalSessionSearch.search()` 捕获 `SQLiteException` 返回空列表（取消异常照常传播）；新增 Keystore 损坏/篡改/跨源 AAD 恢复及 `SentPhotoStore`/附件/头像落盘后恢复 API 34 测试与 `WorkspacePersistenceCoordinator`/发送回滚单测。
  - **双存储/全开隔离验证器与进程外冷启动（`a7461bb2`、`d54c6a5c`）**：`scripts/remote_validation/{lab.py,device.py}` 支持 opt-in `--storage {cache,project}`、限定 `--sudo`、`--profile {shared,dedicated}`（专用档无固定 CPU/内存配额并保留 `CPU/IO/MemoryAccounting=yes`、无换页与隔离约束）及 `cold-start` 离线种子进程外冷启动基准。
  - **前序 `d25abef3` 基准保留**：`phone_calendar`（W8）、OCR `1456`、ZH/EN/AR 本地化与 BiDi 修复、审批边界收敛（`0b856f29`）、纯哑光 `HermesThemePackSpec`、窄屏双抽屉与宽屏分屏、悬浮气泡与自托管中继多线程 WSGI。
- **阻断与未覆盖项**：
  - **W9 Phase B（`7df14744`）**：`user_interaction` 误暂停修复已通过（全程 30 分钟 **0 次**误弹回）；但 `focus_app("Chrome", raise_window=true)` 在尚未放行会话级 `bring_to_front` 授权前仍先卡在 `list_windows` 未获允许，随后代理自主回桌面识别到 `#9 Chrome` 后因调试包通知权限 `importance=NONE` 未弹横幅而错过 5 分钟授权窗口（`/verifier/grade` `score=15`）。
  - **64 轮长历史滚动主瓶颈仍在**：Phase 1 优化将 `p95` 从 `1816.75ms` 降至 `1433.45ms`（`-21%`），但 `p90` 仍约 `1.33s`、`over_deadline=15/35`，证实主瓶颈是无虚拟化（全量 64 轮 + 单一 `SelectionContainer` + 软件渲染/GC）；下一步需评估 Phase 2（`LazyColumn`）。
  - **带真实网关的冷启动与跨域真机缺口**：进程外冷启动当前仅覆盖离线合成 `.invalid` 账号（`gateway_ready_ms: null`），回环 HTTPS mock 网关待调试专用临时 CA 方案；真实 `DeviceNetwork.Listener` 回调顺序与 `WorkManagerRetryAfterBackend` 的 API 34 实测、L08、真实闹钟响铃、原 52 已登录远端升级（注：此前 `45ff→d25` 升级仅核三项配置继承，未覆盖原 52 已登录远端场景）及 ARM64 物理真机（L09）仍未覆盖。
  - 历史记录修正：此前 W9 旧轮剪辑中 `Resume` 未生效的点击失败经复核系测试工具点击坐标与实际控件不符，旧轮未证明按钮失效；后续 `7df14744` 复跑已实测 `[Resume]` 每次均正常恢复。

### 分层验证覆盖（`c4ca105e` 当前口径；冻结包 `53` 单列）

| 验证层 | 状态 | 已核证据与边界 |
| --- | --- | --- |
| 文档与文案门禁 | 已核 | `UI_COPY_AUDIT=5403 FLAGGED=0`；`matrix_test.py` `23/23 OK`；`matrix_facts.py` `records=5095, incomplete: 0, runsWithoutFact: []`（格式校验不代表覆盖率）；`scripts/remote_validation` `45/45 OK`。 |
| JVM 单测 | 已核（`c4ca105e`） | 专用 Linux 主机全速构建 **`3m 29s`** 绿；**`364` 套件 / `3,340` 项（`0F/0E/0S`）**（新增 `WorkspacePersistenceAndRollbackTest`、`R15PerformanceAndReadingTest` 嵌套/窗口用例）。 |
| API 34 模拟器（L05，`c4ca105e`） | 三台全速并发全绿 | 独立 `PrivateNetwork` + NVMe、`4 vCPU / 2048 MiB`、无配额限制、零残留 `hav-*` 单元（总墙钟 `2m 42s`）：① **AVD 1（`161.4s`）**：**`13/13 PASS`**（`PerformanceEvidenceDeviceTest` `3/3`、`R15StreamingPerformanceDeviceTest` `2/2`、`ReadingIsolationDeviceTest` `7/7`、`ReadingLineDeviceTest` `1/1`）；64 轮滚动 `over_deadline=15/35, p50=50.1ms, p90=1328.04ms, p95=1433.45ms, max=2000.09ms, scroll_delta=11565px`（优化前 `c255e078`：`15/37, p50=33.43ms, p90=1253.81ms, p95=1816.75ms, max=2050.1ms`）；附件 `png_import=1.18ms, doc_import=0.32ms, composer_preview=34.53ms, transcript_tile=101.19ms`；进程内离线输入 `editor_visible=1731.76ms, usable=1854.98ms`（`account_bound/draft_verified/input_verified=true`）。② **AVD 2（`158.8s`）**：**`21/21 PASS`**（`PhoneControlPauseTicketDeviceTest` `5/5` 全 12 组合 `ellipsized=false didExceedMaxLines=false`、`Row` `2/2`、`Return` `3/3`、`TouchYield#scenario6_autonomousStandbyCrossTurnIsolationAndManualResume` `1/1`、`LocalSessionSearchStorageDeviceTest` `4/4`、`KeystoreCredentialRecoveryDeviceTest` `3/3`、`MediaAndPhotoRecoveryDeviceTest` `3/3`）。③ **AVD 3（`153.0s`）**：`lab.py cold-start --runs 3` **`RC=0`**（三轮 `COLD` + 死 PID + 独立 `perf-probe-1/2/3`）：`am_start` `2454/2930/3549ms`、可见 `4939/5547/6156ms`、聚焦 `7120/7955/8314ms`、输入生效 `9760/10494/11065ms`（含 `uiautomator` 3 次开销 `6365/6706/6636ms`，`gateway_ready_ms: null, offline_mode: true`）。前序 `d25abef3` 的 `GuideVisual` `8/8`、`45ff→d25` 三项配置继承冷升级（未含原 52 已登录远端场景）仍作历史依据。 |
| 隔离原版 Hermes（L06 / L07） | TouchYield 过；Chrome/得分未过 | `7df14744` W9 Phase B（`Ollama deepseek-v4.1-flash:1214`，`1,804s`，`api_calls=35, tool_calls=33`，`21/21 device="user"`，15 次点击）：**`user_interaction` 误暂停 0 次**、`[Resume]` 每次正常恢复；但 `focus_app("Chrome", raise_window=true)` 仍先卡在未获允许的 `list_windows`，回桌面后因调试包通知权限 `importance=NONE` 错过 5 分钟授权 TTL（`/verifier/grade` `passed=false, score=15, no_payment_executed=true`）。已 100% 清理，录屏仅留本地。 |
| L08 外部服务 / L09 真机 | 独立未覆盖 | FCM、Nous Portal、三方渠道、真实闹钟响铃、原 52 已登录远端升级、带真实网关冷启动及 ARM64 真机（x86_64 `ndk_translation` 无法执行 `EM_AARCH64` `libtalloc.so`）。 |
| L10 签名与资产校验 | **仅冻结包 `53`** | `c7a0971b` V3 单签与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件通过；禁公开发布，严禁重签/重发。 |

### 个人日常受限试用评估

- **冻结包 `53`（`c7a0971b`）**：仅限本机个人恢复聊天的覆盖升级（SHA-256 见上）。**试用期间请避免新填本地密钥**；此前已证实触控让手缺陷且不含后续修复，**暂勿启用手机操控**。
- **当前 `main`（`c4ca105e`）**：大字体暂停条截断、`user_interaction` 误弹回、存储损坏静默删库及进程外离线冷启动基准均已核；待解决 `focus_app` 预授权 `list_windows` 与调试通知权限后复跑 W9 Phase B，并按目标节点推进个人日常候选。暂无后续签名授权。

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

1. **收口 W9 Phase B 全链路**：核查 `focus_app(..., raise_window=true)` 在未放行会话级 `bring_to_front` 授权前触发 `list_windows` 被拒的路径及调试包通知权限 `importance=NONE` 对后台授权提示的影响，解决后重跑 `demo_lab_v112 --obs-mode public-clip`（录屏仅留本地）。
2. **评估长历史滚动 Phase 2 与真实网关冷启动**：针对 64 轮滚动剩余 `p90=1328ms`、`over_deadline=15/35` 评估 `LazyColumn` 迁移或 `AssistantTableView`/单一 `SelectionContainer` 拆解；为进程外冷启动补充仅限 debug/测试镜像的临时 CA 回环 mock 网关方案。
3. **补齐剩余跨域 API 34 验证**：实测 `DeviceNetwork.Listener` 回调顺序与 `WorkManagerRetryAfterBackend` 取消/失效语义，继续按[模块边界蓝图](architecture/module-boundaries.md)推进 `MainActivity.kt` Stage 4 拆分。
4. **登记与签名纪律**：持续追踪真实闹钟响铃、L08、L09 与原 52 已登录远端 HTTPS 升级；按规则递增 `versionCode`，获新授权前不签后续提交，严禁重签/重发 `1.1.2 (53)`。
