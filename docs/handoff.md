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
  当前 `main` 唯一现行应用基线为第 16p 批 **`5edf879d`**（基于 `c426dc37` / `b641ed76` / `dd001e2d` / `b12af27a`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（累计要点，明细可查 Git）**：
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
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`125` 项**（`124` 通过 / `1` 跳过），Python 3.12 日历单测 **`9/9`**，CI 摘要单测 **`6/6`**；`ui_copy_audit 5870/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`DIFF_LINES_OVER_140=0`、`diff --check` 干净；第 16p 批两份补丁（`panelpending`、`weekbridge`）均已独立冷盲审 `GO (0C/0H/0M)` |
| 开发机构建与测试 | 通过 | 第 16p 批（`5edf879d`）`verifyPrebuiltRuntime`（`x86_64`）、全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（XML **`0` 错、`287` 项：`257` Warning + `30` Hint**）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`408` 套件 / `4,028` 项 / `0F/0E/0S`** 全过（`MobilePanelPendingTest 3/0`、`ColdReminderRosterTest 5/0`、`PhoneReminderLoginTest 4/0`；`app-debug.apk` `430,254,109` B `4a725f0da4be0702682f08cf1fa8edf96c5c864966f382e0e410a90c737dda46`、`androidTest` `21,034,449` B `fe1c9811636bc45e2d37c7e1e030bc8c207f2615a550c53d1a9fb2d9de40c01f`） |
| GitHub Actions | `ffc4b45d` 已绿（`b1ae09da` 运行中，16p 待推） | 最新已完成 run 为 `ffc4b45d` 的 `53009307835`：`success`（前批 `4c78b89f` `53001738713` 亦 `success`；API 34 按配置跳过）；`b1ae09da` run `53012133257` 运行中，第 16p 批推送后的 CI run 尚未运行，不预标通过 |
| API 34 隔离回归 | 通过（16p `73/73`） | 第 16p 批 **`a9b16001`**（`5edf879d`，`complete=true`，`108.585s`）**`73/73 PASS`**（`MobileAction 21/21` 含 `weeklyReminderAndTakeoverReadTheCurrentAndroidLocale`、`MinimalModeTakeover 4/4`、`PhoneControlPauseTicket 12/12`、`StartupBadPrefRecovery 16/16`、`RoutinesInbox 5/5`、`ResultNotice 6/6`、`PrivatePromptReminder 8/8`、`OfflineDraftContinuity 1/1`，远端 `REMAIN_UNITS=0 REMAIN_LAB=0`）；前批 16o `a9b16f01` 亦 `56/56` |
| 同版 `54` 连续性 | 文本、HTTP、双 Bot 与原生 WS 通过 | 第 16k 批（`5c8d5e9b`）隔离模拟器 `cont54_ws`：真实原生 WS（`ws-ticket 200` + `/api/ws 101` 初连 `×6` / 重连 `×2`），`Default` 25 行草稿 A（`835` 字）+ 逐字节奏输入（`RHYTHM_OK`、`ANR=0`），`Alt Bot` 25 行草稿 B（`701` 字），断回环 + `force-stop` → 离线重开（`0` 崩溃/ANR、双回复与双草稿完好）→ 重连 `6` 个 `GET 200` 且 HTTP/WS 零写入零重发（仅只读 `runtime.describe`/`profiles.list`/`projects.list`，现场已清）；照片附件连续性待单独补验 |
| Android `tar` 与覆盖升级 | `52 -> 54` 与 `53 -> 54` 均通过 | Android 14 `/system/bin/tar -xzf -` 合成归档验证通过；早期 `53 -> 54`（`a9b16b53`）与 `52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` → `68dc4aa4` `v1.1.2-54`，飞行模式）均通过（旧 `52` 复现崩溃，升级后冷开 `×2` 零崩溃/零重发、草稿与 SQLite 完好；真实远端 HTTPS 登录 `52` 升级仍未覆盖） |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方、二步允许不隐式恢复；零人工触控完成桌面搜索零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts`）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..04`/`06`/`07` 写入/复验通过；`V4-05` 已建 Cron | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，`40s`/`readback=false`）、`V4-05`（零追问创建 Hermes 定时任务 `d726fdd1cb91`，`21.53s`/`readback=false`，实际节假日触发跳过与通知实发待验；`2.0.4` `mobile_reminder_create` 无重复、`mobile_alarm_create` 有 `time+weekdays` 无节假日参数，Android `MobileActionFlow` 已有周重复跳假日）、`V4-06`（第 16l 批 `b12af27a` 干净复验通过：`44.01s`/`17` 工具/0 额外交互，`readback=YES`，新建 7 个下周运动日程 `_id=57..63`，缺失指标返 `null` 非 `0`，体重精准 `72.1..72.6` kg；定向追问 `23s` 确认 `resting_energy` 全周 `null` / `total: null` 彻底阻断 AOSP 14 `32.4M kcal` 误算，膳食 `15,110 kcal`、饮水 `14,100 ml`、蛋白 `0 g` 如实标注无宏量字段）、`V4-07`（16h 包，避开 6 场会议排 5 个 2 小时学习时段，`79.65s`/`OVERLAPS=0`/`readback=YES`）；现场已全清（`REVERSE_LIST=''`、`CALENDARS=No result found.`、`EVENTS=No result found.`、`PM_CLEAR=Success`、冻结 `53` 未动、`SCANNED=2891 REAL_KEY_HITS=0`） |
| 真模型手机操控实测 | 待新批复验 | 早期 `88ff5aec` 暴露审批自触与桌面搜索误暂停；第 16b/16f/16j 批已完成零位移收敛、暂停持久化与单次超时原子锁加固，待新批真模型复验 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 照片附件连续性、`V4-05`「此手机」实际节假日触发跳过/通知实发与进程回收冷开（`am kill`）及四模拟 App 录屏现场 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **「此手机」`V4-05` 实发与冷进程收尾进行中**：第 16p 批（`5edf879d`）已修复 `GuideNotice.kt` `buildList` 遮蔽，并在 `emulator-5554`（`Asia/Shanghai` `2027-01-01` 元旦）一次创建三条提醒成功（`17.3s`、0 额外交互：`WeeklyReport` `2027-01-04 09:00`、`NormalFriFire` `2027-01-01 02:14`、`SkipFriHoliday` `2027-01-08 02:14`）；到点投递、元旦跳过实证、`am kill` 冷进程提醒与现场清理收尾中。
  2. **既有低危与环境缺口**：`phonefire` 中危注记（活进程非周项跳过 `scheduled()`）留作后续加固；API 34 模拟器 Health Connect（模块 `340818080`）经第 16l 批已正确识别并显示 `可用项已授权`、`Partly unavailable` 及卡片角标 `部分不可用`；无身高记录时 AOSP 14 `DeriveBasalCaloriesBurnedHelper` 仍按 `Integer.MAX_VALUE` ms 算出约 `32.4M kcal`（客户端证明守卫已实测拦截返 `null`）；`V4-05` 逐词输入期间模拟器高 CPU 曾触发调试包 `ChatComposer` 重组 ANR（第 16k 批逐字 `RHYTHM_OK` 零 ANR，待真机/发布包复核）；Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 完成第 16p 批「此手机」`V4-05` 到点投递、元旦跳过实证、`am kill` 冷进程提醒与时区/现场清理。
2. 补验同 `54` 照片附件连续性。
3. 按拍摄脚本录制四模拟 App 主片（`screenrecord` 显式 `--time-limit` + `real_take.py`）；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
