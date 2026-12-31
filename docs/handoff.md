# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。
打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。
当前状态优先于旧计划与历史验收；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版**：GitHub Releases `Latest` 为 **`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 崩溃已于原 `418b32de`[同树 `0b69cfdd`] 修复）。
- **冻结个人 ARM64 包 `53`**：原始提交 **`c7a0971b`**（未改动），产物
  `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256
  `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。
  签名授权**仅限 `53`**（禁公开发布、严禁重签/重发、暂无新签名授权）。
  试用仅限本机恢复聊天覆盖升级：请避免新填本地密钥，暂勿启用手机操控。
- **历史同树对照**：原包 53=`c7a0971b`（现主线同树 `428fd852`）、冷启动修复 `418b32de`（同树 `0b69cfdd`）、原 `756871f9`（同树 `4bec2bfe`）。
- **当前 `main` 基线**：**`10110f41`**（基于 `351fdd6f` / `c165c2fb` / `be432dd3` / `b4c0656a` / `0ebf92d5`）。
  Wave 9 Batch 8 在 [`app/build.gradle.kts`](../app/build.gradle.kts) 保持 `minSdk = 34` / `targetSdk = 36`、
  `versionName = "1.1.2"`，并将 `versionCode` 递增至 **`54`**（仅源码与调试验证，不动冻结包 `53`、密钥、标签或 Releases）。
  发布构建有意保持 `isMinifyEnabled = false`。内置运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`）；
  原创部分采用 [MIT 许可证](../LICENSE)。
- **长期版本规则**：`versionName` 跟踪最高已验证上游（`1.1.2`）；
  同上游修复保持 `1.1.2` 并单调递增 `versionCode`，标签与文件名保留构建号，不改历史标签。
- **模块拆分规模**：`MainActivity.kt` **14,151** 行（已抽离 `ColdStartRestoreCoordinator.kt`、`SessionNavigationCoordinator.kt` 与共享 `ChatStateColdStartAdapter`）；`ParityWorkspaceRoutes.kt` **1,714** 行。

### 自冻结包 `53` 以来的主要增量

- **Wave 8**：收件箱“直接回复”保稿与失败关闭；多 Bot 后台槽位隔离；极简模式接管横幅；
  生命周期感知一次性提醒与 `PhoneBridge` 四态租约结果；启动链坏键隔离与首启引导衔接。
- **Wave 9 Batch 1–7（至 `0ebf92d5`）**：
  后台接收「启动中 vs 运行中」诚实状态与平实结果文案；39 条 ZH/EN/AR/JA 本地化；
  `PreferenceChanges` 回滚与 `BotAvatarBook` 防护；清理死路径 `clearDraft`；
  仅限 `debug` 的六重门控回环 HTTPS 冷启动探针及按 origin 发现链路传输对齐；
  极简模式较长授权渐进披露与 `LiveStreamingFoldCrashDeviceTest` 独立非内联观测边界；
  `ApprovalReviewContent`、`UiBlocks`、`ApprovalSettings`、`BotManagementScreen` 永久授权范围与撤销边界白话提示；
  `Window.Callback` 公开委托取代 `onUserInteraction()` 假触发（解决冷启动切应用假暂停）；
  单目标嵌套 `AXScrollArea` 滚动、共享 `executeAxScroll` 回执及冷空 AX 树有界只读轮询（客观返回 `view_not_ready`）。
- **Wave 9 Batch 13（`26c17805`–`10110f41`，保持 `versionCode = 54`）**：
  收口像素采集/校验暂停误报、原生 `list_apps` `active` 前台事实（仅在授权与可见事实证明前台时返回）、`Focus` 空占账本清理与非 PII 诊断分类字段、Compose 独立 `Dialog` / `ModalBottomSheet` 失败关闭窗口作用域及 Batch 12 R4 低优先级打磨：
  [`ScreenGuideSession.kt`](../app/src/main/java/app/hermes/android/ScreenGuideSession.kt) 新增 `captureRestrictedReason`（暂停时记 `reason=paused`）、`resolvePixelCaptureFailure`、`ListedAppEntry` 与 `buildListAppsPayload`（不伪造 `running`，未知时省略 `active`），并将全部挂起后 `PixelCapture`/`PixelCheck`/`picture`/`reader.read`/`!live()`/`viewportSafety`/`launchApp` 回执改为 `pausedOr(...)`；
  [`PhoneAssistService.kt`](../app/src/main/java/app/hermes/android/PhoneAssistService.kt) 新增严格只读 `peekAuthorizedForegroundPackage`（不改 `Task.window` 或焦点）、主线程守卫的 `hasFocusedTrackedSelfAppWindow`（`WeakHashMap` + `WeakReference`）与 `isSingleRootSelfAppActivityWindow` / `isSoleFocusedTrackedSelfAppScrollWindow`（替换 `@hide` `UNDEFINED_WINDOW_ID` 为 `UNDEFINED_ACCESSIBILITY_WINDOW_ID = -1`，逐层异常失败关闭并回收 `root`/`parent`/`layers`）；
  [`TouchYieldMonitor.kt`](../app/src/main/java/app/hermes/android/TouchYieldMonitor.kt) 将 `ScreenActionKind.Focus.semanticEchoWindowMs` 归零并在 `finish()` 对 `0L` 窗口使用 `Long.MIN_VALUE` 即时过期（保留 `> 0L` 闭区间与 `matchesSemantic` 排除），扩展 `ScreenActionSnapshot`（`bounds`/`windowId`）及三项无 PII 分类字段（`scrollAxis`、`lastActionRegionRelation`、`sameWindowAsLastAction`）；
  [`SessionControlClient.kt`](../app/src/main/java/app/hermes/android/SessionControlClient.kt) 抽取 `CREDENTIAL_KV_KEY` 并将 `\[REDACTED\]` 分支收敛为线性 `\[REDACTED\][^\s'",;}\]&#)>]*`（吃掉紧邻尾部同时保留 `&mode=fast` 与闭合括号）；
  [`ApprovalReviewContent.kt`](../app/src/main/java/app/hermes/android/ApprovalReviewContent.kt) 与 [`UiBlocks.kt`](../app/src/main/java/app/hermes/android/UiBlocks.kt) 为 `ApprovalSummarySection` 增加 `resetKey = part.requestId`；
  补齐 `PhoneComputerTest`、`SelfAppSemanticYieldTest`、`SessionApprovalTest`、`TouchYieldMonitorTest`、`TouchYieldDiagnosticsSinkTest`、`TouchYieldEventSourceDeviceTest` 与 `TouchYieldRealInteractionDeviceTest#scenario7`（实时验证 `list_apps` `active`/守卫省略与独立 `AlertDialog` 触控、滚轮 `ACTION_SCROLL`、`ACTION_SCROLL_FORWARD` 失败关闭及关闭恢复）。
- **Wave 9 Batch 12（`351fdd6f`，保持 `versionCode = 54`）**：
  按上游 `v1.1.2` `computer_use/tool.py:660` 与 `mcp/policy.py:209,213` 模板本地化审批描述并消除双重否定与内联原文重复，同时修复 URL 凭据正则回溯与 `recheck` 动态默认 Bot 围栏：
  [`ApprovalReviewContent.kt`](../app/src/main/java/app/hermes/android/ApprovalReviewContent.kt) 新增 `ApprovalDescriptionDisplay`、严格 `O(n)` 的 `matchApprovalMcpTemplate`（拒绝同模板与跨模板分隔符伪造及纯空白槽位）与 `formatApprovalDescription`（覆盖全部 19 项 `computer_use` 动作的中英文简短问句，区分 `focus_app`「选定要操作的窗口」与 `bring_to_front`「把应用切到前台」，已知动作不重复接口名，MCP 模板去除「或拒绝拦截」双重否定，输入端单次执行 `sanitizeApprovalFreeText`），并新增 `ApprovalSummarySection` 提供按需展开的「查看原样」/「收起原样」详情（`approval-summary-detail-toggle` / `approval-summary-detail-raw`）；
  [`UiBlocks.kt`](../app/src/main/java/app/hermes/android/UiBlocks.kt) 复用 `ApprovalSummarySection` 并传递 `LocalHermesLocale.current`；
  [`SessionBubbleHost.kt`](../app/src/main/java/app/hermes/android/SessionBubbleHost.kt) 移除气泡外层二次地址脱敏与 `（原文：...）` 内联重复；
  [`SessionControlClient.kt`](../app/src/main/java/app/hermes/android/SessionControlClient.kt) 以严格 `O(n)` 且保持 ASCII `\s` / 用户密码标点语义一致的 `redactUrlCredentialsLinear` 替换 `urlCredentialPattern`（含 `sanitizeBtwResponse`），并收敛 `credentialKvPattern` 为成对引号键名与原子 `\[REDACTED\]` 匹配（避免吃掉外层单引号或产生 `[凭据已隐藏]]`）；
  [`MainActivity.kt`](../app/src/main/java/app/hermes/android/MainActivity.kt) 在 `sameSession()` 与已有聊天 `recheck` 中改用实时 `profiles.directory?.defaultProfile`；
  补齐 [`SessionApprovalTest.kt`](../app/src/test/java/app/hermes/android/SessionApprovalTest.kt)、[`Batch1076ShareIntentIsolationTest.kt`](../app/src/test/java/app/hermes/android/Batch1076ShareIntentIsolationTest.kt) 与 [`SessionApprovalDeviceTest.kt`](../app/src/androidTest/java/app/hermes/android/SessionApprovalDeviceTest.kt) 双语/脱敏/伪造/线性耗时与按需展开测试。
- **Wave 9 Batch 11（`be432dd3`，保持 `versionCode = 54`）**：
  修复无缓存且目录已失败、无在途请求时 `ControlIssue.Unknown` 被误判为加载中而无限闪烁的问题，并修正 `ComposerViewportDeviceTest` 占位测量口径：
  [`ControlAvailability.kt`](../app/src/main/java/app/hermes/android/ControlAvailability.kt) 新增 `ChoiceAvailability`、`resolveChoiceAvailability`、`resolveFirstTurnHydrating` 与 `resolveExistingChatHydrating`；
  [`BotProfileStore.kt`](../app/src/main/java/app/hermes/android/BotProfileStore.kt) 新增 `directoryLoading` 与 `isDirectoryProbing(...)`，并在 `clear()` 置回 `false`；
  [`MainActivity.kt`](../app/src/main/java/app/hermes/android/MainActivity.kt) 在 `!profiles.directoryVerified` 时以 `directoryProbing` 门控 `activeRouteLoading` 并为已有聊天 `recheck` 补充受会话与权限围栏保护的直接 `loadModelCatalog(..., force = true)`；
  [`SessionChoiceBar.kt`](../app/src/main/java/app/hermes/android/SessionChoiceBar.kt) 与 [`FirstTurnChoices.kt`](../app/src/main/java/app/hermes/android/FirstTurnChoices.kt) 为检查中占位新增 `session-model-shimmer` 标签（不把占位当作可选模型），终态 `Unknown` 展示本地化 `MENU_UNKNOWN` / `MENU_PAUSE_UNKNOWN` 与已有刷新重试入口，保持输入与草稿可用且不自动重发；
  [`ComposerViewportDeviceTest.kt`](../app/src/androidTest/java/app/hermes/android/ComposerViewportDeviceTest.kt) 改为检查中量占位、就绪后量真实 `session-model` 并新增 `unknownTerminalFailureShowsRetryControlWithoutShimmerOrAutoResend`；
  [`ControlAvailabilityTest.kt`](../app/src/test/java/app/hermes/android/ControlAvailabilityTest.kt) 新增 `10` 项单测。
- **Wave 9 Batch 10（`b4c0656a`，基于 `2e03b69c`，保持 `versionCode = 54`）**：
  按审批安全边界撤回跨任务隐式自动恢复路径，并修复真实模型 W9 验证中暴露的确认按钮可达性、原因本地化、分享标签与搜索体验问题（完整保留 [`PhoneAssistService.kt`](../app/src/main/java/app/hermes/android/PhoneAssistService.kt)、[`NativePromptActions.kt`](../app/src/main/java/app/hermes/android/NativePromptActions.kt)、[`UiBlocks.kt`](../app/src/main/java/app/hermes/android/UiBlocks.kt) 与 [`SelfAppSemanticYieldTest.kt`](../app/src/test/java/app/hermes/android/SelfAppSemanticYieldTest.kt) 原有自控保护与让手逻辑，无跨任务/跨请求自动恢复）：
  [`ApprovalExpansionConfirmPanel`](../app/src/main/java/app/hermes/android/ApprovalReviewContent.kt) 在受限高度且足以容纳底部按钮与关键目标/影响区（按字号缩放：并排 `>= 92dp + 72dp * scale`，如 `1.0f` 为 `164dp`；堆叠 `>= 112dp + 128dp * scale`，并在 `fontScale >= 1.75f` 或窄屏 `fontScale >= 1.3f` 时提前竖排）时固定底部 `取消` / `本会话允许`（`确认始终允许`）按钮并将标题、影响说明、授权范围、完整操作与事实明细放入单一滚动区，在更矮或超大字号窗口下回退为整卡单向滚动以免压扁内容；[`ApprovalCommandPreview`](../app/src/main/java/app/hermes/android/ApprovalReviewContent.kt) 在确认面板详情卡内关闭内部滚动以减少嵌套滚动；[`ChatPromptDock.kt`](../app/src/main/java/app/hermes/android/ChatPromptDock.kt) 将多请求切换栏移出滚动区并传递实测剩余高度（不向上夹紧超过剩余空间）；[`ChatComposer.kt`](../app/src/main/java/app/hermes/android/ChatComposer.kt) 按暂停横幅与字号实测高度并在键盘紧凑与大字号下预留空间（不向上夹紧超过剩余空间）；
  新增依据上游 `v1.1.2` `approval/provenance.py` 与 `locales/{en,zh}.yaml` 模板的 [`formatApprovalWhyReason`](../app/src/main/java/app/hermes/android/ApprovalReviewContent.kt)（覆盖四类策略层及 `partial` / `near_rule` / `chained`，锚定上游作用域后缀防截断），卡片与 [`SessionBubbleHost.kt`](../app/src/main/java/app/hermes/android/SessionBubbleHost.kt) 优先展示简明中文原因并保留原样详情（卡片提供按字段区分标签的「查看原样」/「收起原样」展开，未知原文与超长占位原样透传，密钥脱敏）；
  [`SharedContentDestination.kt`](../app/src/main/java/app/hermes/android/SharedContentDestination.kt) 唯一会话仅展示 `profile`，同名重复会话才追加短后缀（保留 `searchSubtitle` 原始 ID 搜索匹配）；
  [`ParitySettingsHub.kt`](../app/src/main/java/app/hermes/android/ParitySettingsHub.kt) 为 `bot`/`bots` 对称补齐 `approval` / `approvals` / `审批` / `默认审批` / `人工审批` / `智能审批` 等中英文搜索关键词。
- **Wave 9 Batch 9（`2e03b69c`，保持 `versionCode = 54`）**：
  将滚动进展判定收敛为独立纯函数模块 [`ScrollProgressEvaluator.kt`](../app/src/main/java/app/hermes/android/ScrollProgressEvaluator.kt)（与读屏、输入派发及让手完全隔离）：
  优先复用 [`PhoneAssistService`](../app/src/main/java/app/hermes/android/PhoneAssistService.kt) 只读环形缓冲（容量 `64`，按 `event.eventTime` 记账，无有效值时回退 `now`）捕获的目标窗口与源区域匹配滚动事件事实（`TYPE_VIEW_SCROLLED` 的 `scrollDeltaX/Y`，严格排除 `UNDEFINED = -1`，不改变任何让手或真实用户接管逻辑）；匹配事件有有效主轴增量时直接裁决（横向主导或归零回弹不回退至元素启发式）；
  其次仅以受限于同键精确匹配及排序邻窗（小集合全对贪心，大集合 `O(N log N)`）的轴对齐元素位移判定，彻底移除大面积文字替换启发式（无法确认的同位文字替换在四个方向均返回 `effect=unverifiable` / `verified=false`），促销倒计时、横幅干扰、1:1 正反抵消、反向回弹、视口外延展与非锚定缩放均不误报进展；
  AX 路径精确无变化/重排/微抖动返回 `effect=suspected_noop`（回退滑动路径统一映射为 `effect=unverifiable`），`unverifiableScrollAfterInput` 保持纯事实文案，`executeFallbackSwipeScroll` 传入可视区域 `viewportBox`；
  补齐独立单测 `ScrollProgressEvaluatorTest.kt`（含四方向同位替换正反对照、滚动事件源/窗口/方向/未定义值校验与 250 同名元素耗时实测）。
- **Wave 9 Batch 8（`ae28b962`，`versionCode = 54`）**：
  `versionCode` 由 `53` 递增至 `54`（`versionName = "1.1.2"`）；
  撤回无法严谨归因的 `system_ui` 滚动过渡时间窗口例外（完整恢复 `PhoneAssistService.kt` 让手逻辑，保留真实触碰与非触碰接管）；
  从根因收口 `ScreenGuideSession.scroll()`：`decideNoAxScrollFallback` 在截断 AX 树（`truncated`）、主屏幕或已存在不匹配 AX 滚动容器时拒绝盲滑并返回 `no_scroll_target`（`steps_executed=0`），存在反向滚动能力时返回 `already_at_edge`（`reached_edge=true`、`steps_executed=0`）；
  抽取共享 `executeFallbackSwipeScroll` 在每步及末步后核对会话、授权与前台窗口，窗口或显示变化立即停止后续手势；
  按内置 `v1.1.2` `computer_use` 回执语义对齐滚动结果：`already_at_edge` / `no_scroll_target` 不再误报已接收（注：未改动的上游 `tool.py:1485` 对非 `ok` 通用返回 `escalate` 提示，但 `_step_stops` 与 Android 协议层均会中止批次）；无可见进展返回 `effect=suspected_noop`；已发送输入后发生窗口或目标变化返回 `scroll_outcome_unverifiable` + `effect=unverifiable`（避免 `stale_element` 误导为未发送）；`PhoneComputerProtocol` 在 `suspected_noop` 与 `unverifiable`（含 `ok=true` 无障碍未证实的空白画布滑动，刻意比上游 `_step_stops` 更保守）时均封止后续 `run_steps` 写入，确认进展时放行；
  精简 `ApprovalSettings` 确认按钮文案为 `确认启用`，消除 390dp 中文截断；
  补齐取消动作、先切窗、无关动作、设置与系统弹窗及真实接管反证单测。

### 分层验证覆盖

| 验证层 | 状态 | 关键证据与边界 |
| --- | --- | --- |
| 静态门禁 | 全绿 | `10110f41`：`ui_copy_audit 5618/0`、`matrix_test 23/23 OK`、`matrix_facts 5095/0`；`CR=0`、`git diff --check` 无告警 |
| 主机 Gradle / CI | 全绿 | `10110f41` 专用构建机：全 6 源集 `:app:ktlintCheck`、`:app:reviewKtlintBaseline`、`:app:lintDebug`（`errors=0 warnings=268 hints=30`）、`:app:assembleDebug`、`:app:assembleDebugAndroidTest`、`:app:testDebugUnitTest` **`376` 套件 / `3,476` 项 / `0F/0E/0S`**（`PhoneComputerTest` `40/40`、`SelfAppSemanticYieldTest` `15/15`、`SessionApprovalTest` `13/13`、`TouchYieldMonitorTest` `28/28`、`TouchYieldDiagnosticsSinkTest` `2/2`）；`3da37ceb` Actions CI `52877804718` 为 `376` 套件 / `3,472` 项 / `0F/0E/0S` |
| API 34 隔离实测（`10110f41` / `351fdd6f` / `be432dd3` / `0ebf92d5`） | 全绿 | `10110f41` **`hav-a9b13001` `62/62 PASS`**（8 类：审批披露 `5`、会话审批 `15`、暂停票据 `7`、视口与终态 `5`、路由投递 `18`、让手事件源 `2`、真实交互 `8`[新增 `scenario7` 弹窗失败关闭与 `list_apps` `active` 实测]、菜单搜索 `2`；`351fdd6f` `hav-a9b12002` `61/61`，`be432dd3` `hav-a9b11001` `59/59`，`b4c0656a` `hav-a9b10002` `56/58`）。`0ebf92d5` 4 会话基线 **`283/283 PASS`**（51 类）：`hav-a9b70003` **`19/19`**、`hav-a9b80001` **`40/40`**、`hav-a9b80002` **`90/90`**、`hav-a9b80003` **`134/134`** |
| 合成回环冷启动（`0ebf92d5`） | 通过（非真实网关） | `hav-a9b80004` `cold-start --runs 2 --loopback-gateway` `RC=0`：请求数由 `0bd32e77` 的 `13` 降至 **`9`**（移除冷启动未消费 `/api/analytics/usage ×3` 与重复 `/api/cron/jobs`）；Run 1 `am_start=2255ms` / `gateway_ready=2837.24ms` / `composer_visible=5126.65ms`；Run 2 `am_start=2257ms` / `gateway_ready=2866.57ms` / `composer_visible=5098.09ms`；`POST /api/auth/ws-ticket` 按预期 `405` |
| 原 `v1.1.1-52` 离线升级复现 | 通过（合成离线） | `3b1e039d` 合成调试签名预置离线会话索引与草稿：旧 `52` 离线冷开精确复现 `BotProfileProblem` 崩溃；覆盖安装至 `a0674879`（保留 `firstInstallTime`）后连续 **`×2`** 离线冷开零崩溃，缓存消息与草稿完好。真实远端 HTTPS 登录升级因旧 `52` 无回环传输仍留未验 |
| `53 -> 54` 升级验证 | 全绿（`ae28b962`） | 独立于 `52` 升级路径：`hav-a9b90053` 以 `c7a0971b` (`53`) 的同调试签名调试包覆盖安装至 `ae28b962` (`54`)，`firstInstallTime` 保持 `20:39:02` 不变（`lastUpdateTime` 更新为 `20:40:15`）；`old53` 与 `×2` 连续离线冷开 `54` 均零崩溃、零自动重发，登录态、SQLite 历史、草稿及未确定回执完好（离线冷开观测到 `sourceChannel` 在 `53` 与 `54` 均为 `cli`） |
| 脚本对照（非真模型成绩，`be432dd3`） | 已完成对照 | 隔离原版 `v1.1.2` + 确定性本地 mock（`approvals.mode=manual`，无真实 API 密钥、严格单列不计入真模型成绩）：`focus_app(app="轻聊", raise_window=false)` 返回 `No on-screen window found`；无 `app` 传 `pid=24` 返回 `focus_app requires app`；同会话授予 `focus_app` + 独立 `bring_to_front` 许可并点显式 `Resume` 后，`focus_app(app="轻聊", raise_window=true)` 返回 `ok=true`（`target_selected=true`）且实测拉起 `com.hermeslab.chat` 至前台；紧跟 `capture` 返回 `not_allowed`（`logcat`: `ocr_ok hits=0` → `capture_restricted reason=not_live_or_no_capture`，待 Batch 13 排查）。另观测第 1 轮在 `approvals.mode=manual` 下手工点 `允许一次` 批准 `focus_app`/`bring_to_front` 会触发 `TouchYield` 暂停，导致后续调用如实返回 `paused_by_user` |
| L07 真实模型与端到端 | 部分通过（`b4c0656a` 分桶 2） | `approvals.mode=manual`、纯截图检测（零 `uiautomator dump`）：`w9_54_a5`（配对前）`44.2s` / 9 工具 / 0 审批如实拒绝不幻觉，分享副标题干净；`w9_54_a6`（正常人工 `2.5s` 节奏）总 `543.6s`（已记审批点击等待 `12.98s`、恢复等待 `4.62s`，其余 `526.02s` 为未分解余额[含另一张 `key` 卡片 `300s` 超时]；11 工具、2 次审批点击、1 次显式恢复），确认按钮固定且暂停横幅零重叠，本地化 `触发原因` + `查看原样` 生效，无隐式恢复（核准至显式恢复间如实返回 `paused_by_user`），恢复后第 2 次 `focus_app` 0 审批复用，`key(home)` 与 `drag` 按动作独立审批；`w9_54_b`（同会话新轮次，0 审批/0 恢复）`61.2s` / 5 工具 / `ty=0`，`focus_app` 0 审批跨轮复用（仍受默认 `raise_window=false` 返回 `No on-screen window found`）。 |
| L08 / L09 / 未覆盖 | 未覆盖 | 真实网关冷启动、L08 外部服务（FCM、Nous Portal、三方渠道）、真实闹钟响铃、L09 ARM64 真机 / OPPO 触控回声与功耗、原 `52` 真实远端 HTTPS 登录升级 |
| L10 签名与资产 | 仅冻结包 `53` | `c7a0971b`：`V3` 单签、`178/178` 16 KiB 对齐、`zipalign` RC=0、`80` 锁定源文件通过 |

### 范围、证据与已知问题

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一进度台账，
  [审计索引](feature-audit/README.md)区分现行 `facts/` 与历史 `runs/`。
- 已知待跟进问题：
  1. **Chrome 地址栏 `Focus` 后 `Scroll 4096` 假暂停**（独立浏览器回归，`1044–1156ms` 后触发）；
  2. **Compose 独立 `Dialog` / `ModalBottomSheet` 非触控滚动盲区**（触控仍由 sentinel 即时接管）；
  3. **Chromium WebView 113 内层 CSS `overflow-y: auto` 滚动后 AX 坐标陈旧**（`PhoneAssistService` 多次 `clearCache()`/`refresh()` 仍返回旧坐标，而 `uiautomator dump` 即时读出新位置；待评估平台兼容方案）；
  4. **敏感词整页拦截误伤普通群聊警示句**（含「验证码」的 27 字闲聊配合底部输入框返回 `no_window`，安全策略暂未放宽）；
  5. **桌面手势与真实模型首跳体验**（`focus_app` 默认 `raise_window=false` 时未打开应用返回未找到窗口；主屏幕及无匹配滚动容器已拒绝盲滑返回 `no_scroll_target`，仅反向可滚的非主屏幕返回 `already_at_edge`（`steps_executed=0`、`reached_edge=true`）；`som` OCR 单帧耗时 `8s–26s`）；
  6. **永久授权独立规则管理 UI**（设置搜索 `approval` 已于 Batch 10 修复命中 `bot`/`bots`）。
- 长期红线：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 在 Batch 13（`10110f41`）调试包上重跑 `#1427`/`#1430` 同条件隔离脚本对照，核实紧跟 `focus_app(raise_window=true)` 的 `capture` 实际原因（`reason=paused` 或非暂停根因）及同条件重试结果；再以获准 `Ollama deepseek-v4.1-flash:1214` 无提示实测评估原生 `list_apps` `active` 前台事实。
2. 复用原始日常验收集 `V4-01`（找连续 2 小时空档安排学习 + 提前 15 分钟提醒）与 `V4-02`（只挪可调的冲突日程），在隔离 `LOCAL` 日历与合成数据上错峰实测（独立代理核验并分开报告日历写入与实际提醒送达）。
3. 继续推进 Chromium WebView 113 内层滚动 AX 陈旧排查、`GuideVisualPolicy` 敏感词误伤、`Settings` 未配对副标题错位及 `feature-coverage.md` 其余未验缺口，最终在整合批复核 `52 -> 最终 54` 调试升级路径。
4. 严格遵守签名边界：不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
