# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

**接手顺序**　先读 [AGENTS.md](../AGENTS.md)、[核心产品哲学](product-philosophy.md) 与不可变范围基线 [全量能力对齐任务书](desktop-feature-parity.md)，再查阅唯一活体进度台账 **[全量能力覆盖矩阵](feature-coverage.md)**（本页只维护可快速接手的摘要，不重复复制 243 项矩阵）。验收与兼容细节见 [真实任务验收模板](mobile-task-acceptance.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md) 与 [技术演进清单](technology-inventory.md)。

---

## 1. 已锁定代码与上游版本基线

| 项目 | 锁定版本 / 事实依据 |
| --- | --- |
| 公开主线 `main` | `505406227/hermes-android` `main` = `origin/main` = `501ce46`（256 线性提交，0 合并提交） |
| 远端最新正式发行 | [v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z，为 `main` 祖先；本地 Tag 至 `v1.0.8-46`） |
| 历史与 PR 对账 | 远端仅 2 分支（`main`、`build/android14` `c4db5bd`）、1 个已合 PR（PR #1 `minSdk 26->34`）、21 Tag；**0 遗漏提交或功能**（`#14`） |
| 上游 `hermes-agent` | **最新稳定版 `v1.0.8`**（Commit **`a6a705983d77be85fa50121eb5f7768f4f6c321d`**，2026-12-20T08:07Z；272 RPC / 48 路由 / 91 斜杠命令 / 37 内置提供商，`#26`） |
| 上游 `hermes-mobile-app-connector` | `NousResearch/hermes-official-plugins` **`2.0.4`**（`protocol_version: 2`，Commit **`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`**；仓 HEAD `f8af1811`；16 工具 / 9 grants / 35 健康指标 / 4 联系人字段，`#27`/`#41`） |
| 上游官方模型插件 | `google` **`1.2.0`**（`gemini` + `google-ai-ultra`，已剥离 core）、`claude-subscription-directsdk-experimental` **`0.5.7`**（`f8af18119e30`，`#27`） |
| Android 最低基线 | **Android 14（API 34+）** 唯一基线（永久清除 API <= 33 兼容分支与测试；按设备演进 API 15/16，暂缓 `targetSdk 37` 直至实现 `ACCESS_LOCAL_NETWORK`） |
| 活跃工作树与保护区 | 活跃工作树：`C:\Dev\mo-app-android-main`（基于 `main` `501ce46` + gitignored `local.properties`）。**严禁改动** `C:\Dev\mo-app-android`（`design/frontend` `f30192f`）与 `C:\Dev\mo-app-android\build\v47`（`c591d42`） |
| 本机资源与设备 | C 盘剩余 **305.14 GB**；i7-14650HX / 15.73 GB RAM（Gradle 与模拟器由 `@integrator` 串行）；JDK 25.0.4、Gradle 9.9.4；`MoSdk` 具备 API 34 x86_64 镜像与 emulator 37.1.11.0；当前 0 台 ADB 设备、0 个用户 AVD；预构建载荷 `2c5fa94` 只读复用 |

---

## 2. 矩阵进度、五源审计结论与关键阻塞/限制

完整 243 项逐条状态、源码契约、R01–R28 / U01–U22 映射、第八章限制定位、盲审增量及十层验证台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **五源独立调查全部完成并合并**：四路源码审计（`#14` `@android-audit`、`#21` `@tech-audit`、`#26` `@upstream-desktop`、`#27` `@upstream-connector`）+ **第 1 轮 100% 零上下文独立盲审**（`#41`）。
- **全量状态分布（243 项 = 原始 216 + 源码审计增量 15 + 盲审增量 12，严格六选一；未验通代码绝不提前升格）**：`完整实现且验收通过` **0** / `已实现但仍待验证` **18** / `部分实现` **94** / `尚未实现` **129** / `经证实的平台或上游限制` **2** / `需要用户提供的外部资源或授权` **0**。
- **第 1 轮盲审检出的 5 项 P0 级隐蔽缺陷（均已派发修复中）**：
  1. `BLIND-01`：Cron `allowItemWrites` 在 `ScheduledTaskClient`/`ScheduledTasksScreen`/`Api` 与 `MainActivity` 5 处默认 `false`，运行时锁死全部写操作（`@unwire-cron-relay` + Card D）。
  2. `BLIND-02`：`NativeGatewaySocket.kt:330,910-927` 声明 `server_requests: true` 却静默丢弃 ~15 种服务端请求，致后端挂起 120–300s（`@unwire-cron-relay` 修复中）。
  3. `BLIND-03`：`KanbanBoardScreen`(1,521L)、`RoutinesInboxScreen`(1,249L)、`AnalyticsScreen` 侧栏等 3,500+ 行已写页面被硬编码 `false` 锁死（`@unwire-cron-relay` 解封中）。
  4. `BLIND-04`：`relay/server.py` 缺 `POST /activity`（致上游 1h 退避）与 `POST /devices/{id}/wake`（`@unwire-cron-relay` 修复中）。
  5. `BLIND-05`：上游 `bridge.db` 对 `PUT /devices/{id}` 的任何 `scope`/`features` 改动立即取消全部在途请求（已通知 `@connector-v2`/`@upstream-connector` 避免轮次内抖动）；`MobileReminders` 重启失效（`@files-voice-sys-ku` 补 `BOOT_COMPLETED` 重排）。
- **经源码证实的两项平台/上游限制**：`DISC-08`（`hermes-mobile-app-connector` `2.0.4` 缺 `calendar.update/delete`/日历 `alarms`/RRULE、`reminders.delete`/节假日参数；Core `UserDeviceDescriptor.os` 仅 `windows|macos|linux`）；`DISC-09`（Android Health Connect 支持 34/35 健康指标，无 `stand_minutes`）。
- **第六章提示词审计（`#14`）**：`PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt` 静态 **PASS**（预览 == 首轮实发，零指令泄漏）；`boot.py:78` 误禁 `tool_search` 正由 `@providers-cd` 清除，V.2 落地时同步更新 `folder.py:13` 客观描述。

---

## 3. 分层验证现状

- **Android JVM 基线（`#24`）**：`:app:testDebugUnitTest` **PASS**（256s，含 `@api34-cleanup` Batch 1 43 文件），**149 套 / 914 项通过、0 失败、0 跳过**。
- **Python 运行时与中继基线（`#30`）**：`gateway/runtime/tests` **54/54 PASS**、`relay/test_relay.py` **26/26 PASS**（`-B` 零 `.pyc`）。
- **验证队列（`@integrator` 串行 + `@verifier-1`/`@verifier-2`/`@verifier-3` 三路独立审查）**：
  - **独立代码复审 CLEAN（6 片，仅待 `@integrator` 跑通 Gradle 测试签发 `VERIFIED`）**：`@android-audit`（`#44`/`#73` F+E）、`@upstream-desktop`（`#48`/`#76` A+B）、`@tech-audit`（`#47`/`#77` W+X）、`@web-comment-l`（`#46`/`#78` L）、`@cmd-palette-g`（`#54`/`#82` G+H）、`@connector-v2`（`#52`/`#85` V.2）。
  - **完码/修完待复审（4 片）**：`@api34-cleanup`（`#29` T0 58 文件 + `#87` LocalModels/BotScreen/HostedConnectors 9 文件）、`@tech-audit`（`#39` T1 5 文件）、`@perf-r15`（`#45`/`#62` R15 9 文件）、`@upstream-connector`（`#69`/`#89` V.1+V.3 13 文件）；`gateway/runtime/tests` 随 `@providers-cd` 升至 **57/57 PASS**（`#68`）。
  - **审查整改 / 编码中（6 轨）**：`@providers-cd`（`#81`）、`@devops-qrs`（`#90`）、`@channels-agents-ip`（`#83`）、`@cap-memory-mn`（`#86`）、`@unwire-cron-relay`（`#42`）、`@files-voice-sys-ku`（`#43`）。
- **待开展高层验证**：API 34+ 模拟器回归、隔离原版 Hermes 联调、真实模型自然语言验收（`V4-01`..`V4-07`，0 次额外交互目标）、外部服务（Nous/Cloud/渠道/FCM）、六项复核（`R04`/`R14`/`U16`/`R22`/`U09`/`R15`）、ARM64 真机覆盖升级及 Release 签名校验。

---

## 4. 在研并行轨道与文件所有权

> 所有 Git 提交/推送与 Gradle/ADB/模拟器调度由 `@integrator` 独占，每片须先经 `@verifier-1` 或 `@verifier-2` 签发 `VERIFIED`。

| 代理 | 状态 | 负责范围（矩阵编号） | 独占写入边界（`C:\Dev\mo-app-android-main`） |
| --- | --- | --- | --- |
| `@api34-cleanup` | **完码验证中(`#29`)** | `H-TECH-02` / `DISC-05`（T0） | 58 文件 API < 34 清理（含 `AndroidManifest.xml`、`PhoneLock.kt`、`MainActivity.kt` 3 处） |
| `@tech-audit` | **T1(`#39`)+W/X(`#47`) 均完码待验** | `H-TECH-01` + `W-01..04`、`X-01..03` | T1 5 文件 + W/X 11 新文件（`ThemePresetsV2*`/`OklchTinting`/`VsCodeThemeImporter*`/`ThemeGalleryScreen`/`Onboarding*`/`FeatureDiscoveryOverlay`） |
| `@android-audit` | **完码待验(`#44`)** | `F-01..04`、`E-08`、`E-11` | `ConversationTimeline*`、`AutoArchive*`、`SlashCommandOverlay.kt`、`SlashAvailabilityTest.kt`（8 文件） |
| `@perf-r15` | **完码待验(`#45`)** | `H-UX-03` / `E-01` / `E-05` / `R15` | 7 渲染/分页/锚点文件 + 已批 `ChatScreen.kt` 18 行钩子 + `R15PerformanceAndReadingTest.kt`（9 文件） |
| `@web-comment-l` | **完码待验(`#46`)** | `L-01..05` | `EmbeddedBrowser.kt`、`MessageBrowser.kt`、`WebComment*`、`WebPreviewTabs*`、`assets/web-comment-ext/*`（10 文件） |
| `@connector-v2` | 编码中 | `V2-01..05`、`H-RESTR-01/02/06/11` | `MobileGrantPolicy*`/`MobileGrantStore`、`MobileActionWindow`/`MobileActionFlow`/`MobileRequestProcessor`/`PhonePermissions` |
| `@cmd-palette-g` | 编码中 | `G-01..04`、`H-01..04` | `CommandPalette*`、`ErrorRecovery*`、`RetryAfterScheduler.kt` + 单测 |
| `@upstream-desktop` | 编码中 | `A-01/03..06/10/11`、`B-01..07` | `MultiServerAndCloudClient.kt`、`GatewayConnection*`、`AccountBilling*`、`AccountPlanScreen.kt` |
| `@upstream-connector` | 编码中 | `V1-01..03/05..07/09`、`V3-01/03/04` | `MobileConnectorProtocolV2*`、`MobileCalendarExecutor*`、`MobileReminders*`、`MobileContactsExecutor*`、`MobileHealthConnectExecutor*`、`MobileStorageAccess*` |
| `@providers-cd` | 编码中 | `C-01..31`、`D-01..08`、`DISC-01/10/12` | `ServiceChoice.kt`、`gateway/Provider*.kt`、`boot.py`/`test_boot.py`、`ProviderCatalog/Management*`、`ModelPreferencesStore`/`ModelAdvanced*` |
| `@cap-memory-mn` | 编码中 | `M-01..05`、`N-01..05` | `MobileCapabilitiesClient.kt`、`BotCapabilitiesScreen.kt`、`CapabilityManagement*`/`SkillCuratorSheet`/`PluginCenterScreen`/`MemoryEditor*`/`StarMap*` |
| `@devops-qrs` | 编码中 | `Q-01..05`、`R-01..04`、`S-01..05`、`T-01..03` | `AnalyticsAndPreviewClient/Screen.kt`、`Git*`/`Terminal*`/`SystemOps*`/`SystemDiagnosticsScreen`/`LogsViewerScreen` |
| `@channels-agents-ip` | 编码中 | `I-01..06`、`J-01..04`、`P-01..11` | `BotProfileClient/ManagementScreen.kt`、`SubagentRosterViews.kt`、`AgentDistribution*`/`AgentQuickPanelSheet`/`CommandCenter*`/`GlobalRunCapsule`/`MessagingChannels*`/`TelegramQuickSetupSheet` |
| `@unwire-cron-relay` | 编码中(`#42`) | `BLIND-01..04/06..08`、`O-01/02/04` | `relay/{server,ledger,test_relay}.py`、`NativeGatewaySocket.kt`、`ServerRequest*`、`ScheduledTask*`、`Api.kt`、`UiBlocks.kt`、`NativeAttachmentUpload.kt`、`Wave2WorkspaceController.kt`、`DashboardServerStore.kt` |
| `@files-voice-sys-ku` | 编码中(`#43`) | `K-01..04`、`U-01..05`、`BLIND-05/09/10` | `ProjectFiles.kt`、`LibraryArtifactIndex.kt`、`WorkspaceFile*`、`ArtifactDiscoveryTracker`、`LiveVoice*`、`SystemIntegrationShortcuts`/`HermesQuickTileService`/`ProcessTextActivity`/`HermesDeepLinks`/`NotificationQuickReplyReceiver`/`ExternalKeyboardShortcuts`/`MobileRemindersBootReceiver`、`VaultAndConfig*` |
| `@matrix-keeper` | 持续维护 | 全量矩阵与交接 | 独占 `docs/feature-coverage.md`、`docs/handoff.md` |
| `@verifier-1` / `@verifier-2` | 独立审查 | 全切片只读验证 | 审查签发 `VERIFIED` 给 `@integrator` |

---

## 5. 剩余待派发非重叠任务卡（Card A / B / D / E）

1. **Card A — Section E 剩余核心能力 + `HermesFeatures.kt` 能力标志化**（`E-03/05/07/10/12/13/14`, `U19`, `BLIND-08`, `DISC-11`）：`prompt.history.{list,add}` 跨端输入历史、消息就地编辑、手动已读未读、会话批量多选整理、`display.busy_input_mode` + `prompt.resume_queue` 持久队列恢复、4 层停止粒度，以及把 `HermesFeatures.kt` 从原始版本号判断改为真实服务端能力标志探测。
2. **Card B — 连接器后台执行服务 + 剩余 Ch.8 生命周期墙 + T5 WorkManager 2.12.0 迁移 + 全应用 `SystemPermissionRouter`**（`V1-10/11`, `V3-02`, `U-06`, `DISC-03`, `H-RESTR-03/04/05/07/08/14/17`）：待 `#29` 合入后重构 `PhoneLock.kt`、`MobileActionChat.kt`、`MobileSharingPanel.kt`、`MobileSharingSession.kt`、`RelayJobs.kt`、`AndroidUpdates.kt`、`ListeningViews.kt:183`，落地按授权持续后台服务、消除离开即停/锁屏全撤/30s 冷等与强制新会话、完成 WorkManager 2.12.0 迁移、统一全应用系统授权直达与 `onResume` 自动检测及宿主机防休眠区分控制。
3. **Card D — 主入口接线与渐进式导航集成冲刺**（`H-UX-01/02`, `BLIND-01` 剩余 5 处）：在 `#29`/`#39` 与已验模块合入后，由单一负责人集中更新 `MainActivity.kt`（清 5 处 `allowItemWrites=false`）、`AndroidManifest.xml` 与 Ch.5 信息架构树，保证所有新能力真实可达、无孤立代码。
4. **Card E — 技术栈 Phase 2 + 发布硬化**（T2 Kotlin `2.5.0`/ktlint `15.0.1`、T4 `targetSdk 34→35→36`、T6 `phone-shell`/`relay` 锁定与 `boot.py` 双架构载荷重建、`BLIND-12` Release R8/Minify 与 i18n 规划）+ 第 2 轮独立完整性复核 + 真机/原版/真实模型十层验收。
