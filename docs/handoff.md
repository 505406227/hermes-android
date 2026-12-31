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
  当前 `main` 唯一现行应用基线为第 16k 批 **`5c8d5e9b`**（基于 `d878a0c6` / `10fbccfc` / `7554779f`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（累计要点，明细可查 Git）**：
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
  - **构建与校验减负**：外层 `runtime.tgz` 可复现 gzip 头；流式校验兼容 Python 3.12 与 3.13/3.14；CI 摘要脚本已校准动作统计与耗时表；远端 prebuilt `x86_64` 运行时已随 `events.py` 更新。
- **模块与保护材料**：`MainActivity.kt` 仍为大文件，持续按独立补丁收敛。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`111` 项**（`110` 通过 / `1` 跳过），Python 3.12 日历单测 **`9/9`**，CI 摘要单测 **`6/6`**；`ui_copy_audit 5789/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`DIFF_LINES_OVER_140=0`、`diff --check` 干净；第 16k 批两份补丁全部冷盲审 `GO (0C/0H/0M)` |
| 主机构建与 CI | 通过 | 第 16k 批（`5c8d5e9b`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`292` 告警〔262 Warning + 30 Hint〕）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`389` 套件 / `3,728` 项 / `0F/0E/0S`** 全过（`app-debug.apk` `432,688,187` B `18550155e48ee5e155fe97af74940c9dc1fcf099fb15bf28fb7263bce6715b6f`、`androidTest` `20,935,525` B `88ff81f26989e9a67df25279d0995b7913f0b4f20db1bf1ae9a365ee441b6543`） |
| API 34 隔离回归 | 通过（16k `20/20`） | 第 16k 批 3 类 **`20/20 PASS`**（`a9b16b01`、`complete=true`、`48.154s`：`ToolLocationsDeviceTest` **`5/5`**、`ComposerViewportDeviceTest` **`6/6`** 含 `onlyStackableLocalCardsObserveDraftEditsAndCollapseOnTyping`、`ComposerEditingDeviceTest` **`9/9`**，远端已清理）；此前第 16j 批 `a9b16a01` **`54/54 PASS`**、第 16i 批 `a9b16902` **`15/15 PASS`** 与 `a9b16901` **`66/66 PASS`** |
| 同版 `54` 连续性 | 文本与 HTTP 通过 | 第 16i 批（`7554779f`）隔离模拟器单次 `seedLoopbackAccount` → 26 行 `1,534` 字草稿 → `force-stop` → 离线重开（零崩溃、会话/回复/完整草稿保留）→ 恢复 `19127` 重连 `GET 200` 且 `WRITES=0`（无自动重发，现场已清）；附件、切号与原生 WS 待单独补验 |
| Android `tar` 与覆盖升级 | `52 -> 54` 与 `53 -> 54` 均通过 | Android 14 `/system/bin/tar -xzf -` 合成归档验证通过；早期 `53 -> 54`（`a9b16b53`）与 `52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` → `68dc4aa4` `v1.1.2-54`，飞行模式）均通过（旧 `52` 复现崩溃，升级后冷开 `×2` 零崩溃/零重发、草稿与 SQLite 完好；真实远端 HTTPS 登录 `52` 升级仍未覆盖） |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方、二步允许不隐式恢复；零人工触控完成桌面搜索零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts`）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..04`/`07` 写入通过；`V4-05` 已建 Cron、`V4-06` 日程写入通过但健康总量暂缓 | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，`40s`/`readback=false`）、`V4-05`（零追问创建 Hermes 定时任务 `d726fdd1cb91`，`21.53s`/`readback=false`，实际节假日触发跳过与通知实发待验；`2.0.4` `mobile_reminder_create` 无重复、`mobile_alarm_create` 有 `time+weekdays` 无节假日参数，Android `MobileActionFlow` 已有周重复跳假日；含 1 次中间 JSON 自恢复重试）、`V4-06`（`7554779f`，`342.89s`/`27` 工具/0 额外交互，`readback=YES`，新建 7 个下周运动日程，因无身高时 AOSP 14 Health Connect 默认 BMR 返 `32.4M kcal`，健康总量暂缓待防污染补修复验）、`V4-07`（16h 包，避开 6 场会议排 5 个 2 小时学习时段，`79.65s`/`OVERLAPS=0`/`readback=YES`）；现场已全清（`CALENDARS=No result found.`、`EVENTS=No result found.`、冻结 `53` 未动、`SCANNED=3951 REAL_KEY_HITS=0`） |
| 真模型手机操控实测 | 待新批复验 | 早期 `88ff5aec` 暴露审批自触与桌面搜索误暂停；第 16b/16f/16j 批已完成零位移收敛、暂停持久化与单次超时原子锁加固，待新批真模型复验 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 附件/切号/原生 WS 连续性、`V4-05` 实际节假日触发跳过与通知实发、`V4-06` 健康聚合防污染复验及四模拟 App 录屏现场 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **已到整合包待冷盲审**：`cloud16k.patch`（`72EC4D0B`）、`draft16k.patch`（`BC2D0495`）、`weeklytool.patch`（`ACEA5519`，需双架构预制运行时同步重建并与周提醒底层修订一并合入）。
  2. **退修待返件**：健康两件栈 `healthsource`（`44DFB1D5`）与 `healthsum`（`E64328C6`，冷盲审 `NO-GO 0/2/4/3`）及周提醒底层七件栈（`weekpersist2` / `weeklyresult`，`NO-GO 0/0/3/4`）均已退修。
  3. **既有低危与环境缺口**：API 34 模拟器 Health Connect（模块 `340818080`）授全后缺 `mindful_minutes` / `wrist_temperature`（显 `已授 21/23 读 + 4/5 写`，卡片角标仍显 `去授权`），无身高记录时 AOSP 14 `DeriveBasalCaloriesBurnedHelper` 按 `Integer.MAX_VALUE` ms 算出约 `32.4M kcal`；`V4-05` 逐词输入期间模拟器高 CPU 曾触发调试包 `ChatComposer` 重组 ANR（重开已保留草稿，待真机/发布包复核）；Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 完成 `cloud16k`、`draft16k` 与 `weeklytool` 独立冷盲审，通过即按序合入并补跑对应设备测试与双架构运行时重建。
2. 跟进健康聚合防污染补修与周提醒底层 M2 界面修订，收齐后在原生配对模拟器实测 `V4-05`（中国节假日周一 09:00 与当周实发）及复验 `V4-06`。
3. 补验同 `54` 附件/双 Bot 切号/原生 WS 连续性及按拍摄脚本录制四模拟 App 主片；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
