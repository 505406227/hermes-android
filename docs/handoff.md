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
  当前 `main` 已验收应用基线为第 16b 批（叠加于 `2aa8cfb7` / `8428602b`；此前 `88ff5aec` / `1ff365dc` 的 Actions CI `52911106662` 已核 `3483/3483`；
  构建配置见 [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）；
  含 `gateway/runtime/rootfs.py` 可复现外层 gzip 头（`23c8b67f`，`mtime=0`、空文件名、OS 字节 `0xff`，流式 `compresslevel=5` 与 tar 元数据/权限保持）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **近期用户可见变化与构建改进**：
  1. **第 16b 批触控零位移收敛、明确继续栏下置、工具状态拆分与预览缓存往返一致**：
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
  2. **第 16a 批修复与日常设备回归（`bfe0e205` / `2aa8cfb7`）**：
     `MemoryEditorScreen.kt` 新增 `isUncertainMemoryResetError` 并更新 `executeSingleUseMemoryReset`，
     将发前 `AuthRefreshBackoffApiException` 与 `ServiceReadDeferred` 明确区分（不报“可能已部分删除”、退避期不触发回读、改用“当前暂缓操作”提示），
     同时完整保留真实发出 `503`/断线的结果未知核对与回读路径，各路径均不自动重发；
     `NativeToolOutcome.kt` 仅对 `computer_use` 契约识别 `ok == false && (code || message)`（含 `verdict == false` 与历史回放），
     与 `guardrail_refusal == true` 一并把 `declined == true` 视作非失败，并保持 `write_file`/`patch` 落盘证据优先于 `is_error`、
     移除全局 `isError`/`meta.isError` 判断以免误伤交付发现；
     `MobileCalendarExecutor.kt` 抽出 `mapAvailability`、`decodeCalendarInstanceRow` 与 `decodeCalendarEventRow` 并补 `Proxy` `Cursor` 单测（覆盖 `NULL → "unspecified"`、`0/1/2`、已删与已拒）；
     新增 `NotificationQuickReplyDeviceTest`（4 项经真实 `Notification.Action`/`RemoteInput` → `PendingIntent.send()` → 系统分发与通知轮询实测）并在 `DailyContinuityAndRetryDeviceTest` 增补合并大历史/多附件草稿/换网/冷开及 `429 Retry-After` 离线重开不自动重发 2 项测试。
     **触控让手代码本批未改动**（按评审结论已完全撤回整段审批等待 `standby` 豁免稿，保留真实会话结束后的正常 `standby`）。
  2. **第 15 批日历与节假日（`88ff5aec`）及构建可复现减负（`23c8b67f`）**：
     `eventStatus` SQL `NULL → "unspecified"`；`LocalCalendarBridge` 与 `phone_calendar/events.py` 共用允许参数并统一 UTC 归一化；
     新增 `planned_alert_times`、`removed_alert_times` 与 `delivery_status`；修正 2027 年节假日 9 处（中国大陆 7、新加坡 2）并修复 `isWorkingDay` 委托；
     `gateway/runtime/rootfs.py` 外层改为显式 `gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=0, fileobj=raw)` 包裹流式 `tarfile`（`w|`、`GNU_FORMAT`）；
     同 ABI debug 包 `354,484,811 → 430,239,283` B 已核为增量 zipflinger 空隙（`+77,496,166` B，`comp_sum -1,741,692` B，`runtime.tgz -1,745,208` B，条目数不变仍为 `714`）。
- **模块与保护材料**：主界面与路由持续收敛（`MainActivity.kt` 仍为大文件）。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时单测 `106` 项（`105` 通过 / `1` 跳过，含 `test_rootfs` 异时同摘要、单字节改内容改摘要与 `main()` 校验）、`ui_copy_audit 5615/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净 |
| 主机构建与 CI | 通过 | 第 16b 批全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`268` 告警、`30` 提示）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`376` 套件 / `3,489` 项 / `0F/0E/0S`** 全过（`1ff365dc` CI `52911106662` 已核 `3483/3483`） |
| API 34 隔离回归 | 通过 | 第 16b 批 5 类受影响测试 **`33/33 PASS`**（`a9b16b05` `24/24`：`PhoneControlPauseTicketDeviceTest`、`TouchYieldEventSourceDeviceTest`、`DailyContinuityAndRetryDeviceTest`、`NotificationQuickReplyDeviceTest`；`a9b16b06` `9/9`：`TouchYieldRealInteractionDeviceTest`，远端已清理）；第 16a 批 6 类 **`37/37 PASS`**（`a9b16003`）；`88ff5aec` 20 类 **`107/107 PASS`** |
| 无模型触控实测（`emulator-5554`） | 通过 | 第 16b 批（`scripted-p3-diag`、`TouchYieldDiagnosticsSink`、零 `uiautomator dump`）：点审批卡 `Allow for session` 即时 `user_touch` 暂停且 `Phone control paused` 固定于审批卡下方拇指区（`p3r3_16_check1_paused_bar.png`），二步允许**不隐式恢复**（`p3_key_s1_r2` 仍返 `paused_by_user (user_touch)`），点 `Resume` 后正常解除；桌面待批期间外触立即暂停且零写操作；零人工触控 `SEARCH` 完成 `key(home) -> capture(主屏幕, search=14) -> click(14)` 并打开搜索界面（`p3r3_26_3a_verify.png`），**零 `paused_by_user (user_interaction)`**、`HermesTouchYield` 与 `TouchYieldSentinel` 日志为空（搜索浮层后续 `p3_capture_s4_r39` 如实返回 `no_window`）。现场已清理，冻结 `53` 未动 |
| Android `tar` 兼容与升级 | 通过（待终核） | 真实 Android 14 `/system/bin/tar -xzf -` 解压 `rootfs.write_runtime_archive` 合成归档校验文件、硬链接、符号链接、权限与 `mtime=0` 通过；历史合成 `52 -> a0674879` 与 `53 -> ae28b962 (54)` 离线冷开 `×2` 零崩溃，最终 `54` 整合批待复核 `52 -> 最终 54` |
| 临近时刻日历提醒 4 层对照（非真模型成绩） | 对照 A 通过 / B 待跑 | 预装 `com.google.android.calendar` 无账号初始化后，`LOCAL` 日历（`_id=1`）+ 合成提醒通过第 1–4 层（`EVENT_REMINDER`、`calendar_alerts`、`REMINDERS` 重要性 4 通知与声音记录；UI 仍受 Google 登录墙门控）；改期/取消对照 B 待下一批独立完成 |
| 真模型日历实测（`Ollama deepseek-v4.1-flash:1214`） | 通过（写库层） | `88ff5aec` 自然 `V4-01`/`V4-02` 均 `0` 额外交互、`readback=YES`；`V4-01` 建 `_id=29`（`UTC`、`unspecified`、`scheduled_in_calendar_db`），`V4-02` 仅改 `_id=26`（保留 `10m` 提醒并返 `removed_alert_times`）；两例 `window_start`/`window_end` 参数错误 **`5 → 0`**（`V4-01` 仅余 1 次并行缺 `action` 与 1 次无关目录探测）。矩阵维持 `部分实现` |
| 真模型手机操控实测（`Ollama deepseek-v4.1-flash:1214`） | 发现体验缺陷 | `88ff5aec` 配原版 `v1.1.2` + `connector 2.0.4`（手动审批、零预置授权）：任务 1 经 5 张纯英文审批卡（`focus`/`key`/`scroll`/`drag`/`click`），**`5/5` 在点击 Hermes 自身审批卡时触发自触暂停**（`paused_by_user (user_touch)`，含 `1.09s` 确认→恢复测试仍命中），达 6 分钟续跑上限停于主屏（未改便签，共 `32` tc、`7` 次暂停报错）；任务 2 同会话复用已获授权（`key`/`scroll`/`click` **`0` 审批卡**），随后在**零人工触控**下因点开桌面搜索栏误触发 `paused_by_user (user_interaction)` 停止（未开橙子闪购，`8` tc、`1` 次暂停报错）。现场已清理，冻结 `53` 未动 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、已初始化系统日历的通知/响铃送达、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、独立 `ModalBottomSheet` 滚动设备测试 |

### 已知问题与长期红线

- **已知待处理（第 16c 批及下一轮）**：
  1. **日历改期/取消对照 B 与持续性长任务**：补无账号初始化后 `LOCAL` 日历的 Hermes 改期/取消逐事件逐时刻 4 层核验；推进同 `54` 真实进程重启/断网重开/大历史流式/附件/切号防重发及早期 `52 -> 54`、`53 -> 54` 升级预演。
  2. **真模型与端到端复验**：独立推进脱离触控的 `V4-03..07` 合成实测与新批真模型手机操控复验（第 16b 批已完成桌面零位移收敛与审批/继续分离，原版 `v1.1.2` `tool_describe(["computer_use"])` 双清单差异确属上游限制，不改上游）。
  3. **测试与观测缺口**：`NotificationQuickReplyDeviceTest` 中 `DashboardSessions` 仍缺无侵入的测试注入缝、`ACTION_SEND` 首帧 `selected_image_null`、`p3_capture_s4_r39` 搜索浮层 `no_window`、冷启动应用调 `focus_app` 返无窗口、`run_steps` 第 1 步曾报 `RuntimeError`。
  4. **文案与页面细节**：已开本机日历旁未配对提示、思考档位 `中等 → 默认` 漂移、系统英文下聊天外框与证书错误中文残留（含已连时 `Gateway stopped` 指示）。
  5. **历史遗留**：Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤、日常验收集 `V4-03..V4-07` 与真机闭环、`UiBlocks.kt`/`ApprovalReviewContent.kt` 双入口及 `ColdStartRestoreCoordinator.kt` 残留线性扫描。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 并行推进：已初始化 `LOCAL` 日历的 Hermes 改期/取消对照 B；同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发与早期 `52 -> 54`、`53 -> 54` 升级预演；脱离触控的 `V4-03..07` 合成真模型实测。
2. 推进第 16c 批修复（思考档位漂移、未配对横幅、全量英文外框、`Gateway stopped` 指示、`ACTION_SEND` 首帧、`ModalBottomSheet` 测试、WebView 113）及整合批 `52 -> 最终 54` 复核。
3. 不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
