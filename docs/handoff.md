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
  当前 `main` 已验收应用基线为第 16e 批 **`68dc4aa4`**（叠加于 `58a664be` / `19dac6c8` / `fd8b8be7` / `1a926710` / `91025f00` / `38441ffe`；
  此前 `1ff365dc` Actions CI `52911106662` 已核 `3483/3483`，`91025f00` CI `52955560703` 已核 `3489/3489`，
  `1a926710` CI `52962405931` 已核 `3491/3491`，`19dac6c8` CI `52965847547` 已核汇总门禁绿且 `3506/3506`；
  构建配置见 [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）；
  含 `gateway/runtime/rootfs.py` 可复现外层 gzip 头（`23c8b67f`，`mtime=0`、空文件名、OS 字节 `0xff`，流式 `compresslevel=5` 与 tar 元数据/权限保持）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **近期用户可见变化与构建改进**：
  1. **第 16e 批五项独立修复整合（`68dc4aa4`：`approval`/`setup`/`context`/`quickguard`/`relay`）**：
     `NativePromptActions.kt` 分开发前可见性与发后原卡归属，并新增私有 `PromptAbortedBeforeSend` 区分发前离页中止与网络失败
     （发前离页不再误写“决定未确认”，由 `ApprovalDecisionTest.visibilityLossInsideBeforeSendDoesNotShowUnconfirmedFeedback` 覆盖）；
     `MobileConnectorClient.kt`/`MobileConnectorProtocolV2.kt`/`MobileSharingPanel.kt` 修复连接器 setup `429`/`503` 后跨页及手动刷新忽略
     `Retry-After` 并收紧 `503` 退避须为正数延迟；`ContextBreakdown.kt`/`SessionChoiceBar.kt`/`SessionChoices.kt`/`ChatSidePanel.kt`/
     `ChatParameterStrip.kt`/`SessionToolsSheet.kt` 拆分未知用量、真实零与估算并修复读屏与未确认态（`SessionContextUsageTest` 新增覆盖，
     `SessionChoiceDeviceTest` 整类 `19/19` 复绿）；`NotificationQuickReplyReceiver.kt`/`ResultInbox.kt`/`ResultReminderService.kt`/
     `PushRelayStore.kt`/`RelayNotifications.kt` 防止划掉通知、进会话已读、撤权或被更晚发布取代后的延迟回复随意重发通知
     （`NotificationQuickReplyDeviceTest` 串行整类 `14/14` 通过，末次检查与系统 `notify` 仍非原子）。
  2. **第 16d 批六项独立修复整合（`19dac6c8`：`receipt`/`weekly`/`quick`/`literal`/`durable`/`cancel`）**：
     `DetachedPrompt.kt` 新增单次读取内 `ReplayOwner` 核对不透明 `profile_id`（不入检查点、不反推 Bot 名、重放与回执冲突保持原稿与待核入口）；
     `MobileActionFlow.kt` 抽出 `resolveAlarmMinute` 修复周重复闹钟秋季夏令时回拨重排到过去的缺陷（同文件 `resolveLocalAlarmWithAmbiguity` 兄弟问题已单列待跟进）；
     `NotificationQuickReplyReceiver.kt`/`ResultReminderService.kt`/`ResultInbox.kt` 用发布摘要 `Intent.setIdentifier` 与 `ResultInboxStore` 锁内核对归属，
     防止迟到回复覆盖同会话后续或重发通知；`Api.kt`/`SessionPersistenceModels.kt` 新增 `messageBodyField` 保留字面量 `"null"` 正文并区分缺失与 JSON 空值；
     `QuickReplyNonceStore` 改为 `Consumed`/`Invalid`/`StorageFailure` 三态并经 `commitRevocation` 最多重试本地写一次（两次失败绝不发出并引导回原会话）；
     `MobileReminders.kt`/`MobileActionControls.kt` 支持已到点但未消费的提醒（24 小时窗口内）在列表与取消入口保持可见与可撤销，
     重复组取消仅移除后续触发、保留已投递记录，隐藏态不泄标题（`schedule()` 上限计数待单列复核）。
  2. **第 16c 批思考档位双口径对齐、英文/阿文外框本地化、连接指示与截图重试加固（`1a926710`）**：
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
  3. **第 16b 批触控零位移收敛、明确继续栏下置、工具状态拆分与预览缓存往返一致（`38441ffe`）**：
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
  4. **第 16a 批修复与日常设备回归（`bfe0e205` / `2aa8cfb7`）**：
     `MemoryEditorScreen.kt` 新增 `isUncertainMemoryResetError` 并更新 `executeSingleUseMemoryReset`，
     将发前 `AuthRefreshBackoffApiException` 与 `ServiceReadDeferred` 明确区分（不报“可能已部分删除”、退避期不触发回读、改用“当前暂缓操作”提示），
     同时完整保留真实发出 `503`/断线的结果未知核对与回读路径，各路径均不自动重发；
     `NativeToolOutcome.kt` 仅对 `computer_use` 契约识别 `ok == false && (code || message)`（含 `verdict == false` 与历史回放），
     与 `guardrail_refusal == true` 一并把 `declined == true` 视作非失败，并保持 `write_file`/`patch` 落盘证据优先于 `is_error`、
     移除全局 `isError`/`meta.isError` 判断以免误伤交付发现；
     `MobileCalendarExecutor.kt` 抽出 `mapAvailability`、`decodeCalendarInstanceRow` 与 `decodeCalendarEventRow` 并补 `Proxy` `Cursor` 单测（覆盖 `NULL → "unspecified"`、`0/1/2`、已删与已拒）；
     新增 `NotificationQuickReplyDeviceTest`（4 项经真实 `Notification.Action`/`RemoteInput` → `PendingIntent.send()` → 系统分发与通知轮询实测）并在 `DailyContinuityAndRetryDeviceTest` 增补合并大历史/多附件草稿/换网/冷开及 `429 Retry-After` 离线重开不自动重发 2 项测试。
     **触控让手代码本批未改动**（按评审结论已完全撤回整段审批等待 `standby` 豁免稿，保留真实会话结束后的正常 `standby`）。
  5. **第 15 批日历与节假日（`88ff5aec`）及构建可复现减负（`23c8b67f`）**：
     `eventStatus` SQL `NULL → "unspecified"`；`LocalCalendarBridge` 与 `phone_calendar/events.py` 共用允许参数并统一 UTC 归一化；
     新增 `planned_alert_times`、`removed_alert_times` 与 `delivery_status`；修正 2027 年节假日 9 处（中国大陆 7、新加坡 2）并修复 `isWorkingDay` 委托；
     `gateway/runtime/rootfs.py` 外层改为显式 `gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=0, fileobj=raw)` 包裹流式 `tarfile`（`w|`、`GNU_FORMAT`）；
     同 ABI debug 包 `354,484,811 → 430,239,283` B 已核为增量 zipflinger 空隙（`+77,496,166` B，`comp_sum -1,741,692` B，`runtime.tgz -1,745,208` B，条目数不变仍为 `714`）。
- **模块与保护材料**：主界面与路由持续收敛（`MainActivity.kt` 仍为大文件）。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时单测 `106` 项（`105` 通过 / `1` 跳过）、`ui_copy_audit 5624/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净；第 16e 批独立冷盲审两份（Part A R2 **`GO (0C/0H/0M/1L)`**、Part B **`GO (0C/0H/0M/2L)`**）；此前第 16d 批（`0C/0H/2M/6L` 与 **`GO (0C/0H/1M/3L)`**）及第 16c 批 R5 **`GO (0C/0H/0M/1L)`** |
| 主机构建与 CI | 通过 | 第 16e 批（`68dc4aa4`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`266` 告警、`30` 提示）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`377` 套件 / `3,516` 项 / `0F/0E/0S`** 全过（`app-debug.apk` `430,239,283` B `a7feb70ea4168a3cf310035c625a0ba4e8c0dac3d7938b7927d94dc22f0721ed`、`androidTest` `20,822,765` B `6f1bbe8cb88813842cf83d191b8262b697ed3bfbdbff1f86e0e2f4fd20251af4`）。此前 `19dac6c8` 为 `376/3,506`（CI `52965847547` 绿），`1a926710` 为 `376/3,491`（CI `52962405931` 绿），`91025f00` CI `52955560703` 为 `3489/3489` |
| API 34 隔离回归 | 通过（16e `65/65`） | 第 16e 批 5 类 **`65/65 PASS`**（`a9b16e01`、`complete=true`、`94.934s`：`NotificationQuickReplyDeviceTest` **`14/14`**、`SessionChoiceDeviceTest` **`19/19`**、`PhoneControlPauseTicketDeviceTest` **`7/7`**、`MobileActionDeviceTest` **`19/19`**、`ResultNoticeDeviceTest` **`6/6`**，远端已清理）。此前第 16d 批 **`49/49 PASS`**（`a9b16d01`）、第 16c 批 **`37/39 PASS`**（`a9b16c01`）、第 16b 批 **`33/33 PASS`**、第 16a 批 **`37/37 PASS`**、`88ff5aec` **`107/107 PASS`** |
| 无模型触控实测（`emulator-5554`） | 通过 | 第 16b 批（`scripted-p3-diag`、`TouchYieldDiagnosticsSink`、零 `uiautomator dump`）：点审批卡 `Allow for session` 即时 `user_touch` 暂停且 `Phone control paused` 固定于审批卡下方拇指区（`p3r3_16_check1_paused_bar.png`），二步允许**不隐式恢复**（`p3_key_s1_r2` 仍返 `paused_by_user (user_touch)`），点 `Resume` 后正常解除；桌面待批期间外触立即暂停且零写操作；零人工触控 `SEARCH` 完成 `key(home) -> capture(主屏幕, search=14) -> click(14)` 并打开搜索界面（`p3r3_26_3a_verify.png`），**零 `paused_by_user (user_interaction)`**、`HermesTouchYield` 与 `TouchYieldSentinel` 日志为空（搜索浮层后续 `p3_capture_s4_r39` 如实返回 `no_window`）。现场已清理，冻结 `53` 未动 |
| Android `tar` 兼容与升级 | `52 -> 54` 与 `53 -> 54` 均通过 | 真实 Android 14 `/system/bin/tar -xzf -` 解压 `rootfs.write_runtime_archive` 合成归档校验文件、硬链接、符号链接、权限与 `mtime=0` 通过；早期 **`53 -> 54`（`a9b16b53`，`c7a0971b -> 38441ffe`）** 离线冷开 `×2` 通过；**`52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` + `v1.1.1 x86_64` 运行时 → `68dc4aa4` `v1.1.2-54`，飞行模式）**：旧 `52` 复现原 `BotProfileProblem` 崩溃（`alive=false`、`crash_bytes=2540`、`fatal=true`），覆盖升级后 `firstInstallTime`（`13:06:50`）保留，离线冷开 `×2` 均 `alive=true`、`crash_bytes=0`、`fatal=bpp=bps=resend=false`、`total_ms=1977/1887`，草稿/会话标题/历史消息与 SQLite `3` 条命中完好，`REMAIN_UNITS=0 REMAIN_LAB=0 CHECKOUT_EXISTS=0 BUNDLE_EXISTS=0`（远端及本机 `v52` 临时物已清；真实远端 HTTPS 登录 `52` 升级仍属未覆盖） |
| 临近时刻日历提醒 4 层对照（非真模型成绩） | 对照 A/B 完成（含 `calendar_alerts` 观测） | 对照 A：无账号初始化 `com.google.android.calendar` 后，`LOCAL` 日历（`_id=1`）+ 合成提醒通过第 1–4 层。对照 B（`probe2_control_b_1451.json`，真实本机 Hermes `deepseek-v4.1-flash:1214` 仅用 `phone_calendar`，`6` 步 / `30s` 删除 `35 CtrlB_Cancel`、将 `36 CtrlB_Move` 改期至 `11:53:00Z–12:08:00Z` 保留 `1m` 提醒并保持 `34 CtrlB_Keep` 不变，`11:47:57Z` 切后台）：CP1（`11:50:25Z`）`EVENT_REMINDER` 唤醒 `71 -> 72`、`34` 触发 `REMINDERS` 重要性 `4` / `timely_event` / `mSoundNotificationKey` 匹配，`35` 与 `36` 旧时刻均为 `0`；CP2（`11:52:25Z`）`36` 新时刻仅触发 `1` 次（`when=1798717920575`、`mSoundNotificationKey` 匹配），`34` 无重复、`35` 为 `0`。如实记录观测差异：`content://com.android.calendar/calendar_alerts` 全程保持单行（`event_id=34, state=0`），预装 `com.google.android.calendar` 经自有 `CpEventKey` 直接投递通知而未回写 `state=1` 或插入 `36` 行。现场已清理（`CALENDARS=No result found.`、冻结 `53` 未动、`SCANNED=1640 REAL_KEY_HITS=0`） |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..04` 均 `0` 额外交互通过 | `88ff5aec` 自然 `V4-01`/`V4-02` 均 `0` 额外交互、`readback=YES`；`V4-01` 建 `_id=29`（`UTC`、`unspecified`、`scheduled_in_calendar_db`），`V4-02` 仅改 `_id=26`（保留 `10m` 提醒并返 `removed_alert_times`）。第 16c 批隔离网关 + 合成数据完成 `V4-03`（联系人+日历：`56s`、`8` 步、`readback=YES`，新建 `_id=38` `"Meeting with Alex Lin"` `2027-01-01T02:00:00Z–02:30:00Z`，与 `SprintSync` 无重叠、含邮箱与电话；设备时区 `GMT` 而模型按 `UTC+08:00` 排期）与 `V4-04`（定位+日历+提醒：提醒与定位页自主授权，实测 Android 14+ 精确闹钟系统跳转返回自动刷新为 `已授予`；`40s` 依次调 `mobile_devices`/`mobile_location`/`mobile_calendar_events`/`mobile_reminders_list`/`mobile_request_result`/`mobile_reminder_create` 创建高优先级 `"Prep for Alex Lin meeting (10:00)"` `7727036f-a231-49d9-b5e2-f68f4ebb3733` 到期 `2027-01-01T01:30:00Z`，`readback_after_create=false` 仅信创建回执；模拟器定位返缓存坐标 `39.23726, -123.15003` 而非注入点，且输入法吞尾字母 `prepar`；实测发现位置授权页残留提醒提示文案 `MobileGrantPermissionRequests.kt:1711`）。现场已全量清理（`CONTACTS=No result found.`、`CALENDARS=No result found.`、冻结 `53` 未动、`SCANNED=2368 REAL_KEY_HITS=0`）。矩阵维持 `部分实现` |
| 真模型手机操控实测（`Ollama deepseek-v4.1-flash:1214`） | 发现体验缺陷 | `88ff5aec` 配原版 `v1.1.2` + `connector 2.0.4`（手动审批、零预置授权）：任务 1 经 5 张纯英文审批卡（`focus`/`key`/`scroll`/`drag`/`click`），**`5/5` 在点击 Hermes 自身审批卡时触发自触暂停**（`paused_by_user (user_touch)`，含 `1.09s` 确认→恢复测试仍命中），达 6 分钟续跑上限停于主屏（未改便签，共 `32` tc、`7` 次暂停报错）；任务 2 同会话复用已获授权（`key`/`scroll`/`click` **`0` 审批卡**），随后在**零人工触控**下因点开桌面搜索栏误触发 `paused_by_user (user_interaction)` 停止（未开橙子闪购，`8` tc、`1` 次暂停报错）。现场已清理，冻结 `53` 未动 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 真实进程重启/断网恢复/大历史流式/附件与切号防重发、新批真模型手机操控复验及 `V4-05..07` 合成实测 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **既有非阻塞跟进**：`MobileGrantPermissionRequests.kt:1711`（位置授权页复用 `lastNotice` 导致残留提醒系统跳转提示，待按能力页隔离或重置）；`MobileSharingPanel.kt:1225-1246`（撤回/清理分支对 `429`/`503+Retry-After` 的提示统一）；`MobileActionFlow.kt:528-543`（兄弟夏令时回拨）与 `MobileReminders.kt:398`（`schedule()` 上限计数）已交协作方续排包覆盖；补齐 `ToolLocations.kt` 阿文 `ToolDevice` 标签、英文证书错误与侧栏/读屏残留文案及 `UiBlocks.kt` 多语化。
  2. **并行整合与持续性长任务**：独立合入 Python `assetcheck` 校验减负；按序审查整合下一批就绪补丁（启动优先 `boot`/`observe`、`clarify`、`mic`、`contextmetrics`、`steer`、`voice` 及续排/让位/备份/规则包）；跑通 `52 -> 54`（`3b1e039d` 配 `v1.1.1` 运行时）升级预演；推进同 `54` 真实进程重启/断网重开/大历史流式/附件/切号防重发与线级防重发核验。
  3. **真模型与端到端复验**：独立推进脱离触控的 `V4-05..07` 合成实测与新批真模型手机操控复验（第 16b 批已完成桌面零位移收敛与审批/继续分离，原版 `v1.1.2` `tool_describe(["computer_use"])` 双清单差异确属上游限制，不改上游）。
  4. **测试与观测缺口**：`NotificationQuickReplyDeviceTest` 中 `DashboardSessions` 仍缺无侵入测试注入缝、`p3_capture_s4_r39` 搜索浮层 `no_window`、冷启动应用调 `focus_app` 返无窗口、`run_steps` 第 1 步曾报 `RuntimeError`。
  5. **历史遗留**：Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤、日常验收集 `V4-03..V4-07` 与真机闭环、`UiBlocks.kt`/`ApprovalReviewContent.kt` 双入口及 `ColdStartRestoreCoordinator.kt` 残留线性扫描。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 完成 `52 -> 54`（`3b1e039d` 配 `v1.1.1` 运行时）升级预演并独立合入 `assetcheck`。
2. 按序审查整合第 16f 批（`boot`/`observe`/`clarify`/`mic`/`contextmetrics`/`steer`/`voice`）与后续独立包（`expire`/`once`/`onceui`、`yieldlock`/`yielddevice`、`promptowner`/`backup`/`rrule`），并跟进 `MobileGrantPermissionRequests.kt:1711`、英文证书/侧栏残留文案、阿文 `ToolDevice` 标签与 WebView 113 刷新问题。
3. 推进 `V4-05..07` 合成实测、同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发及新批真模型手机操控复验；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
