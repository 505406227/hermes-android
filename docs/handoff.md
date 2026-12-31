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
  当前 `main` 唯一现行应用基线为第 16s 批 **`239299d3`**（基于 `3624e7cc` / `5e41b5eb` / `5edf879d` / `c426dc37` / `b641ed76` / `dd001e2d` / `b12af27a`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（累计要点，明细可查 Git）**：
  - **第 16s 批纯文字追加与模板写失败回滚及 `keptDraft` 保护（`textappend2`）**：
    `ComposerDraftStore.save` 与 `SessionState.saveComposer` 将 `editingAttachments` 更名为具名参数 `rollbackOnFailure`；纯文字 `appendToDraft` 与 `addPreparedDraft` 接入 `AliasMoveEditor.publish()` 事务回滚，避免 `commit(false)` 后由错误提示 `apply()` 将失败文本静默刷盘并在重开重试时重复；图片上传保留稿（`queue.steering?.keptDraft == true`）期间拒绝追加且交接后仍可编辑，不改既有排队、撤销与转移策略。
  - **第 16r 批按名窗口统一判定与近似名防误选（`legacyfocus2`）**：
    `ScreenGuideSession.kt` 统一按名选窗、观察与输入分发的 `resolveNamedWindow` 判定；只要存在可读精确同名对象（含只读或歧义多目标），绝不退回近似名前台窗口（如 `Notes` 与 `Notes Plus`），如实返回既有 `no_window`；完整保留明确前台/指定 `window_id`、无精确项原生子串、省略名称、5 个桌面别名及 `capture_after`（含 `appLabel` 未截断对比）。
  - **第 16q 批 `raise_window` 去空白与同名歧义拒选、中性暂停文案及首登气泡修复（`launchready`、`yieldwords`、`SessionBubbleHost`）**：
    `focus_app(raise_window=true)` 两端去空白（含 `\u0085`）并按可读同名全集拒选歧义目标（不落回其他可操作同名）；
    将 `USER_INTERACTION` 中/阿语义暂停文案改为「检测到页面操作」/「تم رصد تفاعل على الشاشة」（EN/JA 保持中性，不改触控让手、按键、恢复与协议）；
    `SessionBubbleHost.kt` `rememberBubbleAction` 经 `bubbleTargetRememberKey` 纳入 `session.botProfile`，修复首次登录零草稿空会话（`editor-0`）在绑定 `default` 后乃至再点「新对话」仍永久隐藏「悬浮气泡」的缺陷（保留 `FLAG_SECURE` 与换 Bot/换号隔离）。
  - **第 16p 批语言列表遮蔽修复与损坏回执管理加固（`weekbridge`、`panelpending`）**：
    修复 `GuideNotice.kt` `LocaleList.toNonEmptyLocales()` 内 `buildList` 接收者遮蔽导致 `get(i)` 在任意非空系统语言下抛出越界的问题（明确 `this@toNonEmptyLocales[i]`，一并修复「此手机」`phone_weekly_reminder`、接管通知动作与 `PhoneAssistOverlay` 初始化），并新增设备用例 `weeklyReminderAndTakeoverReadTheCurrentAndroidLocale`；
    管理页遇错型 `pending` 记录时保留原记录与未定副作用，暂停、本机整主体撤权及服务端确认失败后重试仍可用，禁止重发/重配或抹除坏记录并即时取消迟到弹窗。
  - **第 16o 批营养空值、健康后台开关与聊天回执核对（`nutrition`、`bghealth`、`receipthome`）**：
    8 个营养指标批量复用原始授权明细读取，缺字段如实返回 `null` 并保留显式 `0`（来源仅留选中指标）；
    健康授权页区分系统后台读取能力与权限、混合切只读不复活隐藏勾选；
    聊天中即使临时交接入口已消失仍可手动核对当前 Bot 单条回执（仅 GET 查询、零重放、需自行核对后确认关闭）；清理 `ParityOpsRoutes.kt` 第 `66`/`473` 行未使用 `val resources`。
  - **第 16n 批冷进程本机提醒登录代次绑定（`phonefire`）**：
    `PhoneReminderLogin` 将已排本机提醒绑定至核准登录代次，正常进程回收（`am kill`）后仅在系统到点、同 `BOOT_COUNT`、同令牌、原作用域及 Bot、授权与取消清单全部核实时投递原生通知并续排下周（零启动模型或他任务、零补发）；旧失效动作不能碰新登录，切远端/换号/撤权均拦截。
  - **第 16m 批五条主线整合（`share16m`、`healthwords`、`importreview3`、`importstream`、`coldroster`）**：
    分享与草稿双侧失败补偿并迁移其余 4 处 `WorkgroupDraftStore` 至 `commitOrRestore`（三语 `ShareText` 含 BiDi）；
    首启与权限页绝不把不可用或未核实的 Health Connect 项充当已授（三语含阿语 BiDi）；
    备份导入恢复新增线程安全 `NativeWriteGuard`（叶锁 `DeliveryRevocations` 与锁外主线程复核）、`onPollImportTask` 错误透传与有界流读取 `readDocumentBytesBounded`（含小堆关流回归，修复 `ParityOpsRoutes.kt` 13 处 `LocalResources.current` Lint 报错）；
    `MobileReminderRoster` 重启严格本机归属仅用于定位取消清单（绝不据此投递，恢复未来排程、已过周项待本人登录续排零补发）；
    补齐 `Wave4CCoordinatorEdgeTest` 无附件反例与 `WorkspacePersistenceAndRollbackTest` 同键覆盖失败及换键不损原槽断言。
  - **第 16l 批五条主线整合（`cloud16lf`、`share16l`、`draft16l`、`weekly16l`、`health16m`）**：
    云端 `404/405/501` 含等待保留并可回退设备列表、显式 `accountId` 冷却隔离与 `unknown_account` 区分；
    工作群与系统分享保存拒写/切账号隔离及显式加入草稿；草稿恢复隔离损坏 `heldEdit` 活检查点、防跨键覆盖、
    `AliasMoveEditor` + `ChatPreferences.publish` 拒写回滚与最近照片缺文件重选；
    「此手机」独立插件 `phone_weekly_reminder` 与多账号 `ReminderExitReviews`（跨站匿名只读提示、锁屏/旧点击零写入、仅核实清除）；
    健康汇总无底层记录/错周期/非法热量与 AOSP 14 无身高默认 BMR 证明守卫、手腕部位过滤及四项 Health Connect 特性探针（`Partly unavailable` / `可用项已授权`）。
  - **过程卡片单步统计与输入排队卡片减负**：`stepdetail` 在折叠过程摘要中区分单步真实失败尝试与整体结果（不把暂停计失败、不编造无来源计数）；
    `composerwork` 收窄排队卡片对草稿编辑折叠信号的无效订阅（仅 4 张及以上本地可堆叠卡片订阅，减少打字时队列重组）。
  - **三语平实文案、读屏与触控命令超时原子化**：`plaincopy`/`plainfollow`/`linkcopy` 统一中英阿工具标签、读屏说明、登录失败与统计文案
    （保留真实名称与外来文本原样，公开链接 TLS 失败同时提示核对日期时间或换网络重试）；`touchbatch`/`touchdeadline`/`touchfinish` 与
    `touchdeadline-format` 将单次 `computer_use` `timeout_s` 贯穿排队到交付与结果编码，原子锁防抢跑并区分发输入前失败与已提交未知；
    `archdoc2` 精简架构边界导航图。
  - **审批等待、中断回执与前台接管提醒**：`approvalwait4` 将 `5001` 失败后的排空从回执检查和稳定性计数隔离；`interrupted5` 与
    `interruptednotice` 统一合法回执内层错误与空正文双诊断（不冒充可复制正文，后续同结果可补真正文）；`handoffwake`、`handoffnotice`、
    `handoffui`、`wakefix2` 与 `handoffretryui2` 贯通后台唤醒、提醒队列、界面提示及重试退避订阅（旧点击在接管/切后台/失效时丢弃）。
  - **冷启动损坏隔离、被动观察与澄清安全**：`boot2` 将损坏名单与真实拒权分流（不抹除损坏围栏、统一 `taskAccess.sessionHidden` /
    `awaitingRecovery` 与 `sid`/`confirmedSid`/`historySid` 别名映射）；`observe2` 用单调 `directoryEpoch` 防陈旧 full 目录竞态并解耦直匹配
    `completed`；`coldscan` 以身份集合与合并扫描减少冷启动全表重复遍历；`clarify2` 用 `PromptVisit` 单调锁存杜绝离页往返自动续发；
    `promptowner` 仅拒明确身份冲突且保留原生缺可选字段可用。
  - **周提醒保留、夏令时与授权/共享安全**：`expire3` 在读列表与同 `BOOT_COUNT` 更新（`MY_PACKAGE_REPLACED`）遇瞬时
    `Blocked`/`Unverified`/`Inactive` 时保留原持有人 `missed` 周组且不冷建 `DashboardSessions`；`once`/`onceui` 修复秋季回拨单次提醒并钉住确认时区；
    备份回执校验、`BYDAY` 跨端规范化、回执核对解耦、撤销双结果与位置授权页提示隔离持续生效。
  - **构建与校验减负**：外层 `runtime.tgz` 可复现 gzip 头；流式校验兼容 Python 3.12 与 3.13/3.14；CI 摘要脚本已校准动作统计与耗时表；远端 `x86_64` 与 Windows 本机 `arm64-v8a` 预制运行时已同步刷新并通过 `runtime_payload.py`（`boot.py`、`phone_calendar`、`phone_weekly_reminder`）。
- **模块与保护材料**：`MainActivity.kt` 仍为大文件，持续按独立补丁收敛。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`125` 项**（`124` 通过 / `1` 跳过），Python 3.12 日历单测 **`9/9`**，CI 摘要单测 **`6/6`**；`ui_copy_audit 5870/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`DIFF_LINES_OVER_140=0`、`diff --check` 干净；第 16s 批 `textappend2`（`C19C0BFC`）、第 16r 批 `legacyfocus2` 与第 16q 批三项改动均已独立冷盲审 `GO (0C/0H/0M)` |
| 开发机构建与测试 | 通过 | 第 16s 批（`239299d3`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（XML **`0` 错、`287` 项：`257` Warning + `30` Hint**）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`409` 套件 / `4,036` 项 / `0F/0E/0S`** 全过（`DeliveryPersistenceTest 37/0`；`app-debug.apk` `430,254,109` B `9a19425ba40a14618753908305580402fafd97c03d5cace2a1b0431e1d0dcf30`、`androidTest` `21,034,449` B `fe1c9811636bc45e2d37c7e1e030bc8c207f2615a550c53d1a9fb2d9de40c01f`） |
| GitHub Actions | **`773e61d6` 已绿 / `239299d3` 待推** | 第 16r 批 `773e61d6` 的 `53035099759` 全绿（全部 5 个活跃任务与 `CI Summary Gate` 均 `success`）；再前完整绿 run 为 `943b5d6f` 的 `53023801789`（`5/5` 任务 `success`，`408` 套 / `4,028/4,028` 无跳过）；本轮推送第 16s 批代码提交 `239299d3` 将正常触发 CI |
| API 34 隔离回归 | 通过（16s `111/111`） | 第 16s 批 **`a9b16f03`**（`239299d3`，`complete=true`，`236.13s`，`MISSING=[]`、`UNEXPECTED=[]`）**`15` 类 / `111/111 PASS`**（`ComposerEditing 9/9`、`ComposerPaste 1/1`、`DailyContinuityAndRetry 11/11`、`MinimalModeTakeover 4/4`、`MobileAction 21/21`、`OfflineDraftContinuity 1/1`、`PhoneControlPauseTicket 12/12`、`PrivatePromptReminder 8/8`、`ReplyContinuity 1/1`、`ResultNotice 6/6`、`RoutinesInbox 5/5`、`SplitContinuity 4/4`、`StartupBadPrefRecovery 16/16`、`TouchYieldRealInteraction 9/9`、`WorkspaceDraft 3/3`；远端 `REMAIN_UNITS=0 REMAIN_LAB=0`）；前批 16r `a9b16f02` 亦 `82/82` |
| 同版 `54` 连续性 | 文本、照片附件、双 Bot 与原生 WS 通过 | 第 16k 批（`5c8d5e9b`）隔离模拟器 `cont54_ws`：真实原生 WS（`ws-ticket 200` + `/api/ws 101`），双 Bot 各 25 行草稿离线 `force-stop` 重开与重连零写入零重发（`RHYTHM_OK`、`ANR=0`）。**第 16p 批（`5edf879d`）合成回环照片附件连续性通过**（`cont54_photo_result.json`）：在 `sess-coldstart-loopback` 经 Android 14 系统选图附入 `1000` B 合成图（`1000000334.png`）与 3 行草稿（`PhotoDraft-Line1..3`），断回环 + `force-stop`（`PID=''`）离线冷重开 `0` 崩溃/ANR、照片预览与 3 行草稿完好；重连并刷新后 `INIT_WS_101=2` / `REC_WS_101=2`、`5` 个 `GET 200`、非 GET 仅 `2` 次 `POST /api/auth/ws-ticket 200`、WS RPC 仅只读 `runtime.describe`/`profiles.list`，零写入零自动重发，`files/composer-attachments/blobs/54c9cf9d-0967-4bc1-add4-7e65c447e192` SHA-256 与原图逐字节一致（`639715e855c7d3f04023e29d7c4ae696f0d865c9654d43f081e7e42e1265579c`），现场已全清 |
| Android `tar` 与覆盖升级 | `52 -> 54` 成对离线抽屉、标题搜索与联网 WS 刷新全过 | Android 14 `/system/bin/tar -xzf -` 合成归档通过；**按真实生产 `profileSessionKey` 命名完成 `52 -> 54` 成对样本复验**（`upgrade52_to_54_paired_result.json`：未改 `orig52-x86_64.apk` `3b1e039d` `52` → 同调试签 `05125816...` 副本 `16r` `3624e7cc` `54`，远端临时 `Upgrade52PairedSeedDeviceTest` 编译后即删；确认前批 `16q` 离线抽屉空系 `ColdStartSeedHelperTest.kt:536` 误用裸 `sessionId` 所致）：① 样本 A（`writeIndex=true`）：`orig52` 离线冷开崩溃（`crash=2523`，`BotProfileProblem` 于 `BotProfileStore.kt:419`）；覆盖升至 `54`（`firstInstallTime` 保留）后离线 `crash=0`、抽屉直显会话，离线标题搜索命中 `"Synthetic Loopback"` 点开即恢复 `cached-loopback-reply` 与精确 `317` 字 `4` 行草稿，二次冷开 `crash=0`，联网重连 `WS_101=2`、`Default`/`Alt Bot` 双会话可见、`BAD_HTTP=[]`、`BAD_WS=[]`、零自动重发；② 样本 B（`writeIndex=false`，缺 `mo_sessions_v2` 异步回收对照）：`orig52` 与 `54` 离线均 `crash=0` 且抽屉直显会话，离线标题搜索命中并恢复 `cached-loopback-reply` 与精确 `317` 字 `4` 行草稿，二次冷开正常补写 `mo_sessions_v2`（`len=211`），联网重连 `WS_101=2`、零异常写入与自动重发；两样本全程 `sessions`/`directory_preview` 行与 `mo.bot-profiles` `directory` 均完好未抹，临时重签包/钥已清，`REAL_KEY_HITS=0`，冻结 `53` 未动。前批 `16q` `upgrade52_to_54_offline_reconnect_result.json` 保留为历史记录；仍待真实公网/远端已登录 `52` 升级 |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方、二步允许不隐式恢复；零人工触控完成桌面搜索零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts`）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..07` 模拟器 L07 全过（`V4-05`「此手机」实发/元旦跳过/冷进程/自然语言取消通过） | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，`40s`/`readback=false`）、`V4-05`（已建 Cron `d726fdd1cb91` 待触发；第 16p 批 `5edf879d`「此手机」`Asia/Shanghai` `2027-01-01` 元旦：创建 `0` 额外交互/`17.3s` 建 3 条，`WeeklyReport` `1/4 09:00`、`NormalFriFire` `1/1 02:14`、`SkipFriHoliday` 跳至 `1/8 02:14`；Home + `am kill` 后 `pid` 为空，`02:14:00.888` 冷进程 `10070` 零服务零模型准点投递 `NormalFriFire` 并续排 `1/8`、`SkipFriHoliday` 未误发；冷重开保草稿，带 UUID 取消因当时未授 `read` 额外弹出 `1` 次「查看应用提醒」确认，批准「仅允许本次」后 `6.1s` 归零；另在 `GMT` 显式授 `read/create/delete/update` 与允许重复提醒补跑同会话纯自然语言取消：Turn 1 创建 `WeeklyAlpha`/`WeeklyBeta` `6.1s`/`0` 额外交互，Turn 2 零 UUID/零工具提示取消 `WeeklyAlpha` 保留 `WeeklyBeta` `11.3s`/`0` 额外交互且原 `Alarm{9375e2e}` 未动；现场与时区已恢复 `GMT`）、`V4-06`（第 16l 批 `b12af27a` 干净复验通过：`44.01s`/`17` 工具/0 额外交互，`readback=YES`，7 日程 `_id=57..63`，`resting_energy` 全周 `null` 阻断 `32.4M kcal` 误算）、`V4-07`（避开 6 场会议排 5 个 2 小时学习时段，`79.65s`/`OVERLAPS=0`/`readback=YES`） |
| 真模型手机操控实测 | 首登气泡已修通；群聊点击切房后现 `user_interaction` 暂停（仅作交互诊断） | 第 16q 批 `5e41b5eb` 实证：① 首次登录 `editor-0` 菜单「显示全部操作」已恢复显示「悬浮气泡」（`w9_16q_editor0_bubble_menu.png`）；② 群聊起点实录（`w9_16q_bubble_result.json`，`public-clip`，`1080x2400`，`508` 帧，`107.52s`，`4,236,679` B，`approvals.mode=off` + `Allow phone control=On`，发送后零触控，`score=15`/`passed=false`，现场已全清 `REAL_KEY_HITS=0`）：保持 `GuideBubble`（`ty=2032`）与 `SessionReplyActivity` `FLAG_SECURE` 原样（录屏仅遮蔽气泡矩形、群聊与商城画面完整），发送后 `0.8s` 返回 `轻聊群`；模型自主 `capture(som)`、向上滚动（`f50` 确认页面上移）、越界 `scroll(amount=15)` 被拒、点击切换至 `数码折腾群`（`f90` 确认房间已切，`click` 返 `Action accepted by Android.`），紧接着下一次 `capture` 触发 `paused_by_user (user_interaction)`（未抓原始事件前不单定性为与冷开同一滚动；且因 `adb input text` 在第二个逗号截断英文提示为 `123` 字符，本条仅作交互诊断，不计作完整提示的任务结果）。前批 16p `5edf879d` Take 1–3 及 `HermesTouchYield` / `HermesLaunchScroll` 诊断确认同一 Ready 窗约 `931ms` 后产生无动作来源的垂直正向滚动，故不按延迟或包名盲目放行（保持真人接管优先） |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、公网/真实远端已登录 `52` 升级、`V4-05` Cron 与系统时钟闹钟触发，以及可验证正向区分后的 W9 四模拟 App 合格录屏 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **页面加载/切房后触发 `user_interaction` 暂停（W9 Take 3 与 16q 群聊诊断）**：Take 3 已抓获 `AppLaunch` 后无来源垂直 `TYPE_VIEW_SCROLLED`（`sentinelAttached=true`、零触控），与真人外接键盘/滚轮事件相同，故仅凭延迟或包名不做放行；16q 群聊 `click` 切房后亦见 `user_interaction` 暂停（待单抓原始事件类别核实）；后续仅在具备可验证正向区分与对照证据时再调整，并另优化 `manual` 模式下切离 Hermes 后审批卡不可见体验。
  2. **既有低危与环境缺口**：`phonefire` 中危注记（活进程非周项跳过 `scheduled()`）留作后续加固；`legacyfocus2` 两项非阻塞低危注记（非整数 `window_id` 退回 `pid`、单测未全覆盖 5 个别名等）可按需补齐；API 34 模拟器 Health Connect（模块 `340818080`）经第 16l 批已正确识别并显示 `可用项已授权`、`Partly unavailable` 及卡片角标 `部分不可用`；无身高记录时 AOSP 14 `DeriveBasalCaloriesBurnedHelper` 仍按 `Integer.MAX_VALUE` ms 算出约 `32.4M kcal`（客户端证明守卫已实测拦截返 `null`）；英文系统语言冷启动下部分外框仍偶见中英混排（如 `New Chat`/`Save draft` 与 `私聊`/`添加附件` 并存）；`V4-05` 逐词输入期间模拟器高 CPU 曾触发调试包 `ChatComposer` 重组 ANR（第 16k 批逐字 `RHYTHM_OK` 零 ANR，待真机/发布包复核）；Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 整合已双审通过的第 16t 批（任务看板引用修订件 `boardquote2` `65E321E6` + 种子命名对齐件 `seedprofile` `172561D7`，共 9 文件零重叠）；在全新无中断无障碍绑定的会话中重抓群聊点击切房的原始 `HermesTouchYield` 事件，并修复提示注入脚本防逗号截断后推进 W9 四模拟 App 合格主片（保持 `FLAG_SECURE` 与真人接管优先）。
2. 不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
