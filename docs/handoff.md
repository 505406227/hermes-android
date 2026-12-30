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
- **当前 `main` 基线**：**`0ebf92d5`**（Actions CI `52808704700` 全绿，`3,452/3,452` 单测无失败）。
  Wave 9 Batch 8 在 [`app/build.gradle.kts`](../app/build.gradle.kts) 保持 `minSdk = 34` / `targetSdk = 36`、
  `versionName = "1.1.2"`，并将 `versionCode` 递增至 **`54`**（仅源码与调试验证，不动冻结包 `53`、密钥、标签或 Releases）。
  发布构建有意保持 `isMinifyEnabled = false`。内置运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`）；
  原创部分采用 [MIT 许可证](../LICENSE)。
- **长期版本规则**：`versionName` 跟踪最高已验证上游（`1.1.2`）；
  同上游修复保持 `1.1.2` 并单调递增 `versionCode`，标签与文件名保留构建号，不改历史标签。
- **模块拆分规模**：`MainActivity.kt` **14,119** 行（已抽离 `ColdStartRestoreCoordinator.kt`、`SessionNavigationCoordinator.kt` 与共享 `ChatStateColdStartAdapter`）；`ParityWorkspaceRoutes.kt` **1,714** 行。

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
- **Wave 9 Batch 10（基于 `2e03b69c`，保持 `versionCode = 54`）**：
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
| 静态门禁 | 全绿 | `0ebf92d5`：`ui_copy_audit 5603/0`、`matrix_test 23/23 OK`、`matrix_facts 5095/0`；`CR=0` |
| 主机 Gradle / CI | 全绿 | `0ebf92d5` Actions CI `52808704700` 与专用构建机：全 6 源集 `:app:ktlintCheck`、`:app:reviewKtlintBaseline`、`:app:lintDebug`（`errors=0 warnings=268 hints=30`）、`:app:assembleDebug`、`:app:assembleDebugAndroidTest`、`:app:testDebugUnitTest` **`375` 套件 / `3,452` 项 / `0F/0E/0S`** |
| API 34 隔离实测（`0ebf92d5`） | 全绿 | 4 个独立会话合计 **`283/283 PASS`**（51 类）：`hav-a9b70003` **`19/19`**（审批披露 `5`、让手事件源 `2`、暂停票据 `5`、真实交互 `7`）；`hav-a9b80001` **`40/40`**（11 类日常连续性/草稿/附件/快回/分栏）；`hav-a9b80002` **`90/90`**（15 类长历史/流式/折叠/唤醒/密钥库/通知/极简接管/手机权限）；`hav-a9b80003` **`134/134`**（21 类激活/编辑器/下载/路由/中继/审批/定时/日历/文档/启动缓存） |
| 合成回环冷启动（`0ebf92d5`） | 通过（非真实网关） | `hav-a9b80004` `cold-start --runs 2 --loopback-gateway` `RC=0`：请求数由 `0bd32e77` 的 `13` 降至 **`9`**（移除冷启动未消费 `/api/analytics/usage ×3` 与重复 `/api/cron/jobs`）；Run 1 `am_start=2255ms` / `gateway_ready=2837.24ms` / `composer_visible=5126.65ms`；Run 2 `am_start=2257ms` / `gateway_ready=2866.57ms` / `composer_visible=5098.09ms`；`POST /api/auth/ws-ticket` 按预期 `405` |
| 原 `v1.1.1-52` 离线升级复现 | 通过（合成离线） | `3b1e039d` 合成调试签名预置离线会话索引与草稿：旧 `52` 离线冷开精确复现 `BotProfileProblem` 崩溃；覆盖安装至 `a0674879`（保留 `firstInstallTime`）后连续 **`×2`** 离线冷开零崩溃，缓存消息与草稿完好。真实远端 HTTPS 登录升级因旧 `52` 无回环传输仍留未验 |
| `53 -> 54` 升级验证 | 全绿（`ae28b962`） | 独立于 `52` 升级路径：`hav-a9b90053` 以 `c7a0971b` (`53`) 的同调试签名调试包覆盖安装至 `ae28b962` (`54`)，`firstInstallTime` 保持 `20:39:02` 不变（`lastUpdateTime` 更新为 `20:40:15`）；`old53` 与 `×2` 连续离线冷开 `54` 均零崩溃、零自动重发，登录态、SQLite 历史、草稿及未确定回执完好（离线冷开观测到 `sourceChannel` 在 `53` 与 `54` 均为 `cli`） |
| L07 真实模型与端到端 | 部分进展 | `0ebf92d5` 短探针 A 冷启 Chrome/轻聊/橙子闪购零假暂停且真触摸即时暂停；真实模型默认 `manual` 审批卡片、用户主动切至 `跳过常规审批`（`approvals.mode="off"`）与现有 `本会话允许` 会话授权复用（session grants）三类分开记账（关闭常规审批不计入默认自主完成）。因旧版桌面 `scroll("up")` 盲滑拉出 `NotificationShade` 导致打断，待 `54` 修复后完整复跑四应用比价与同会话复用 |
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

1. 完成 Wave 9 Batch 10（撤回跨任务隐式恢复、有依据的中文 `触发原因` 与原样详情、确认面板按钮常显与暂停横幅同屏可达、分享标签精简及审批搜索词）冷盲审、专用构建机全量校验与隔离 API 34 回归（含「无关审批卡不能恢复暂停操控」独立反证）。
2. 在 `54` 上完整复跑四应用真实模型主片（首用与同会话复用分开记录，输出干净演示片段与独立评分）。
3. 推进 Chrome 地址栏 `Focus -> Scroll 4096` 独立浏览器回归、WebView 内层滚动 AX 陈旧排查及跨平台/真实设备缺口跟踪。
4. 严格遵守签名边界：不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
