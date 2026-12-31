# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。
打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。
当前状态优先于旧计划与历史验收；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **版本与发布边界**：公开版 `Latest` 为 **`v1.0.8-50`**（`51`、`52` 为已撤回草稿，原 `52` 冷启动崩溃已修复）。
  冻结个人 ARM64 包 **`53`** 对应原提交 **`c7a0971b`**（同树 `428fd852`，文件
  `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256
  `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`）；签名授权**仅限 `53`**，
  严禁公开发布、重签或重发，试用仅限本机恢复聊天覆盖升级。
  当前 `main` 已验收应用基线为第 16c 批 **`1a926710`**（叠加于 `91025f00` / `38441ffe` / `2aa8cfb7`；
  此前 `88ff5aec` / `1ff365dc` 的 Actions CI `52911106662` 已核 `3483/3483`，`91025f00` CI `52955560703` 已核 `3489/3489`；
  构建配置见 [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）；
  含 `gateway/runtime/rootfs.py` 可复现外层 gzip 头（`23c8b67f`，`mtime=0`、空文件名、OS 字节 `0xff`，流式 `compresslevel=5` 与 tar 元数据/权限保持）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **近期用户可见变化与构建改进**：
  1. **第 16c 批思考档位双口径对齐、英文/阿文外框本地化、连接指示与截图重试加固（`1a926710`）**：
     `SprintWorkspaceController.kt` 抽出 `reasoningEffortSignal()`（顶层 `reasoning_effort` 优先于嵌套 `info.reasoning_effort`）、
     `resolveAttachedReasoningEffort`、`resolvePassiveReasoningEffort` 与 `resolveSeededReasoningEffort`：
     服务端明确返回空串或空值表示沿用提供方默认（不以同模型旧值覆盖），`"none"` 保持显式关闭，切模型/提供方不带入旧档，
     `readPassive` 的 `canSwitchReasoning`/`reasoningIssue` 与延迟回读同步收口，`seedSessionParametersFromAttachment`
     仅在 `SessionAuthority` 且已核 `firstTurn` 归属时预填、不覆盖限制态且在探测前保持 `canSwitchReasoning = false`（不自动改配置）；
     `ParityOpsRoutes.kt` 在已开本机日历时从顶部未配对提示移除“日历、”并降为中性色调；
     `Wave2MultiHostAuthContracts.kt`/`MultiServerAndCloudClient.kt`/`ServerSwitcher.kt`/`AppStrings.kt` 与三语 `strings_parity.xml`
     新增 `webappConnected` 与 `SITE_CONNECTED_GATEWAY_OFF`（排除 `degraded`/`error`/显式 `stopped`，不掩盖断开或降级）；
     `GuideVisualImage.kt` 与 `ScreenGuideSession.kt` 新增 `SelectedImageResult`（按错误码有限重试一次并记录具体原因，
     超时及非瞬时异常不重试，重试后复查 `live()`/`canCapture`/`sameWindow` 与 `hasVisibleEditable`）；
     `ChatComposer.kt`、`SessionChoiceBar.kt`、`ProcessSummary.kt`、`ProcessTicker.kt`、`TranscriptDisplayTitle.kt`、`ToolLocations.kt`、
     `MobileHome.kt` 补齐 EN/AR/ZH_CN 聊天外框文案（`DeviceBadge` 遵循显式 `locale` 并将 `SYSTEM` 按中文处理，
     `UiBlocks.kt` 暂锁中文对齐）；新增 `ModalBottomSheetScrollDeviceTest.kt` 覆盖 `1.0f`/`1.75f` 滚至末项与关闭路径。
  2. **第 16b 批触控零位移收敛、明确继续栏下置、工具状态拆分与预览缓存往返一致（`38441ffe`）**：
     `TouchYieldMonitor.kt` 与 `PhoneAssistService.kt` 严格收窄 `shouldIgnorePostClickZeroDeltaScroll`
     （仅限 `sentinelAttached`、非本应用包名、`dx==0 && dy==0`、上一已结算 `Click` 且同包、`0..900ms`、
     有效相同 `windowId` 且有效区域相交），配套 `ScreenActionLedger` `lastActionSettled`/`lastActionCanceled`/`resetSettledAction()`
     与 `TouchYieldSentinelOverlay.dispatchingOutsideTouchDepth` 安全释放；
     **不引入任何隐式审批自动恢复**，继续保持外部触控即时同步暂停，并把 `ComposerPhoneControlPausedBar`
     在审批/提问形态下固定到卡片下方拇指区（`ChatComposer.kt`，跳过只读与录音态避免裁剪，`PhoneControlPauseTicketDeviceTest` 已断言 `bar.top >= prompt.bottom`）；
     `NativeToolOutcome.kt` 拆分 `Completed`/`Failed`/`Declined`/`Paused`，在实时、扁平历史、`orderedAssistantParts`、
     `NativeRunningTools`、`UiBlocks`（含展开输出与读屏）、`TemporaryTaskReview`、交付与文件校验及 `SessionArtifactReconciler` 同步
     （`declined` 中性显示“已拒绝”且非失败，`paused_by_user` 警示“已暂停”），
     并在 `TranscriptPreviewStorage.kt` 保存 `mo_tool_status` 与 `is_error`（不存额外正文，仅 `fromPreview = true` 信任，兼容旧预览缓存）。
  3. **第 16a 批修复与日常设备回归（`bfe0e205` / `2aa8cfb7`）**：
     `MemoryEditorScreen.kt` 新增 `isUncertainMemoryResetError` 并更新 `executeSingleUseMemoryReset`，
     将发前 `AuthRefreshBackoffApiException` 与 `ServiceReadDeferred` 明确区分（不报“可能已部分删除”、退避期不触发回读、改用“当前暂缓操作”提示），
     同时完整保留真实发出 `503`/断线的结果未知核对与回读路径，各路径均不自动重发；
     `NativeToolOutcome.kt` 仅对 `computer_use` 契约识别 `ok == false && (code || message)`（含 `verdict == false` 与历史回放），
     与 `guardrail_refusal == true` 一并把 `declined == true` 视作非失败，并保持 `write_file`/`patch` 落盘证据优先于 `is_error`、
     移除全局 `isError`/`meta.isError` 判断以免误伤交付发现；
     `MobileCalendarExecutor.kt` 抽出 `mapAvailability`、`decodeCalendarInstanceRow` 与 `decodeCalendarEventRow` 并补 `Proxy` `Cursor` 单测（覆盖 `NULL → "unspecified"`、`0/1/2`、已删与已拒）；
     新增 `NotificationQuickReplyDeviceTest`（4 项经真实 `Notification.Action`/`RemoteInput` → `PendingIntent.send()` → 系统分发与通知轮询实测）并在 `DailyContinuityAndRetryDeviceTest` 增补合并大历史/多附件草稿/换网/冷开及 `429 Retry-After` 离线重开不自动重发 2 项测试。
     **触控让手代码本批未改动**（按评审结论已完全撤回整段审批等待 `standby` 豁免稿，保留真实会话结束后的正常 `standby`）。
  4. **第 15 批日历与节假日（`88ff5aec`）及构建可复现减负（`23c8b67f`）**：
     `eventStatus` SQL `NULL → "unspecified"`；`LocalCalendarBridge` 与 `phone_calendar/events.py` 共用允许参数并统一 UTC 归一化；
     新增 `planned_alert_times`、`removed_alert_times` 与 `delivery_status`；修正 2027 年节假日 9 处（中国大陆 7、新加坡 2）并修复 `isWorkingDay` 委托；
     `gateway/runtime/rootfs.py` 外层改为显式 `gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=0, fileobj=raw)` 包裹流式 `tarfile`（`w|`、`GNU_FORMAT`）；
     同 ABI debug 包 `354,484,811 → 430,239,283` B 已核为增量 zipflinger 空隙（`+77,496,166` B，`comp_sum -1,741,692` B，`runtime.tgz -1,745,208` B，条目数不变仍为 `714`）。
- **模块与保护材料**：主界面与路由持续收敛（`MainActivity.kt` 仍为大文件）。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时单测 `106` 项（`105` 通过 / `1` 跳过，含 `test_rootfs` 异时同摘要、单字节改内容改摘要与 `main()` 校验）、`ui_copy_audit 5619/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净；独立冷盲审 R5 **`GO (0C/0H/0M/1L)`**（非阻塞待补：阿文 `ToolDevice` 标签） |
| 主机构建与 CI | 通过 | 第 16c 批（`1a926710`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`268` 告警、`30` 提示）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`376` 套件 / `3,491` 项 / `0F/0E/0S`** 全过（此前 `1ff365dc` CI `52911106662` 为 `3483/3483`，`91025f00` CI `52955560703` 为 `3489/3489`） |
| API 34 隔离回归 | 部分通过（2 项既有失配） | 第 16c 批 6 类 **`37/39 PASS`**（`a9b16c01`：`ModalBottomSheetScrollDeviceTest` `1/1`、`ComposerViewportDeviceTest` `5/5`、`TranscriptVisualRenderDeviceTest` `9/9`、`V50ComposerSuggestionAndTopBarRenameDeviceTest` `2/2`、`GuideVisualDeviceTest` `5/5`、`SessionChoiceDeviceTest` `15/17`，远端已清理）；2 项失败经核实为既有无关失配（`SessionChoiceDeviceTest.kt:376` 期望 `— / 100` 而 `ContextBreakdown.kt:73` 在 `!usageKnown` 绘骨架；`:594` 期望“待核对”而 `SessionChoiceBar.kt:222` 为“未确认”）。此前第 16b 批 **`33/33 PASS`**、第 16a 批 **`37/37 PASS`**、`88ff5aec` **`107/107 PASS`** |
| 无模型触控实测（`emulator-5554`） | 通过 | 第 16b 批（`scripted-p3-diag`、`TouchYieldDiagnosticsSink`、零 `uiautomator dump`）：点审批卡 `Allow for session` 即时 `user_touch` 暂停且 `Phone control paused` 固定于审批卡下方拇指区（`p3r3_16_check1_paused_bar.png`），二步允许**不隐式恢复**（`p3_key_s1_r2` 仍返 `paused_by_user (user_touch)`），点 `Resume` 后正常解除；桌面待批期间外触立即暂停且零写操作；零人工触控 `SEARCH` 完成 `key(home) -> capture(主屏幕, search=14) -> click(14)` 并打开搜索界面（`p3r3_26_3a_verify.png`），**零 `paused_by_user (user_interaction)`**、`HermesTouchYield` 与 `TouchYieldSentinel` 日志为空（搜索浮层后续 `p3_capture_s4_r39` 如实返回 `no_window`）。现场已清理，冻结 `53` 未动 |
| Android `tar` 兼容与升级 | `53 -> 54` 通过 / `52 -> 54` 待跑 | 真实 Android 14 `/system/bin/tar -xzf -` 解压 `rootfs.write_runtime_archive` 合成归档校验文件、硬链接、符号链接、权限与 `mtime=0` 通过；早期 **`53 -> 54`（`a9b16b53`，`c7a0971b -> 38441ffe`）** 离线冷开 `×2` 通过（`firstInstallTime` 保留、草稿/未知文本/SQLite 行完好、零崩溃与零重发标记、远端已清理）；`52 -> 54`（`3b1e039d`，需构建 `v1.1.1` 运行时）与最终整合批待复核 |
| 临近时刻日历提醒 4 层对照（非真模型成绩） | 对照 A/B 完成（含 `calendar_alerts` 观测） | 对照 A：无账号初始化 `com.google.android.calendar` 后，`LOCAL` 日历（`_id=1`）+ 合成提醒通过第 1–4 层。对照 B（`probe2_control_b_1451.json`，真实本机 Hermes `deepseek-v4.1-flash:1214` 仅用 `phone_calendar`，`6` 步 / `30s` 删除 `35 CtrlB_Cancel`、将 `36 CtrlB_Move` 改期至 `11:53:00Z–12:08:00Z` 保留 `1m` 提醒并保持 `34 CtrlB_Keep` 不变，`11:47:57Z` 切后台）：CP1（`11:50:25Z`）`EVENT_REMINDER` 唤醒 `71 -> 72`、`34` 触发 `REMINDERS` 重要性 `4` / `timely_event` / `mSoundNotificationKey` 匹配，`35` 与 `36` 旧时刻均为 `0`；CP2（`11:52:25Z`）`36` 新时刻仅触发 `1` 次（`when=1798717920575`、`mSoundNotificationKey` 匹配），`34` 无重复、`35` 为 `0`。如实记录观测差异：`content://com.android.calendar/calendar_alerts` 全程保持单行（`event_id=34, state=0`），预装 `com.google.android.calendar` 经自有 `CpEventKey` 直接投递通知而未回写 `state=1` 或插入 `36` 行。现场已清理（`CALENDARS=No result found.`、冻结 `53` 未动、`SCANNED=1640 REAL_KEY_HITS=0`） |
| 真模型日历实测（`Ollama deepseek-v4.1-flash:1214`） | 通过（写库层） | `88ff5aec` 自然 `V4-01`/`V4-02` 均 `0` 额外交互、`readback=YES`；`V4-01` 建 `_id=29`（`UTC`、`unspecified`、`scheduled_in_calendar_db`），`V4-02` 仅改 `_id=26`（保留 `10m` 提醒并返 `removed_alert_times`）；两例 `window_start`/`window_end` 参数错误 **`5 → 0`**（`V4-01` 仅余 1 次并行缺 `action` 与 1 次无关目录探测）。矩阵维持 `部分实现` |
| 真模型手机操控实测（`Ollama deepseek-v4.1-flash:1214`） | 发现体验缺陷 | `88ff5aec` 配原版 `v1.1.2` + `connector 2.0.4`（手动审批、零预置授权）：任务 1 经 5 张纯英文审批卡（`focus`/`key`/`scroll`/`drag`/`click`），**`5/5` 在点击 Hermes 自身审批卡时触发自触暂停**（`paused_by_user (user_touch)`，含 `1.09s` 确认→恢复测试仍命中），达 6 分钟续跑上限停于主屏（未改便签，共 `32` tc、`7` 次暂停报错）；任务 2 同会话复用已获授权（`key`/`scroll`/`click` **`0` 审批卡**），随后在**零人工触控**下因点开桌面搜索栏误触发 `paused_by_user (user_interaction)` 停止（未开橙子闪购，`8` tc、`1` 次暂停报错）。现场已清理，冻结 `53` 未动 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 真实进程重启/断网恢复/大历史流式/附件与切号防重发、新批真模型手机操控复验及 `V4-03..07` 合成实测 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **既有测试失配与非阻塞改进**：核对并统一 `SessionChoiceDeviceTest.kt:376`（`— / 100` 对 `ContextBreakdown.kt:73` 骨架屏）与 `:594`（“待核对”对 `SessionChoiceBar.kt:222` “未确认”）；补齐 `ToolLocations.kt` 阿文 `ToolDevice` 标签与 `UiBlocks.kt` 全量多语化。
  2. **并行整合与持续性长任务**：审查整合独立补丁（回执归属、周提醒回拨、持久恢复、通知快回）；跑通 `52 -> 54`（`3b1e039d` 配 `v1.1.1` 运行时）升级预演；推进同 `54` 真实进程重启/断网重开/大历史流式/附件/切号防重发与线级防重发核验。
  3. **真模型与端到端复验**：独立推进脱离触控的 `V4-03..07` 合成实测与新批真模型手机操控复验（第 16b 批已完成桌面零位移收敛与审批/继续分离，原版 `v1.1.2` `tool_describe(["computer_use"])` 双清单差异确属上游限制，不改上游）。
  4. **测试与观测缺口**：`NotificationQuickReplyDeviceTest` 中 `DashboardSessions` 仍缺无侵入测试注入缝、`p3_capture_s4_r39` 搜索浮层 `no_window`、冷启动应用调 `focus_app` 返无窗口、`run_steps` 第 1 步曾报 `RuntimeError`。
  5. **历史遗留**：Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤、日常验收集 `V4-03..V4-07` 与真机闭环、`UiBlocks.kt`/`ApprovalReviewContent.kt` 双入口及 `ColdStartRestoreCoordinator.kt` 残留线性扫描。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 审查、验收并整合就绪的独立补丁（优先回执归属与周提醒回拨，其后持久恢复与通知快回），并执行 `52 -> 54`（`3b1e039d` 配 `v1.1.1` 运行时）升级预演。
2. 并行推进同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发、脱离触控的 `V4-03..07` 合成真模型实测与新批真模型手机操控复验。
3. 清理 `SessionChoiceDeviceTest` 既有 2 项失配、阿文 `ToolDevice` 标签与 WebView 113 刷新问题；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
