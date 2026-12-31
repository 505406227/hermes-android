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
  当前 `main` 唯一现行应用基线为第 16i 批 **`7554779f`**（基于 `53c3137a` / `44a493f4` / `8792f25b` / `6daf7eb5`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（累计要点，明细可查 Git）**：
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
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`111` 项**（`110` 通过 / `1` 跳过），Python 3.12 日历单测 **`9/9`**，CI 摘要单测 **`6/6`**；`ui_copy_audit 5667/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`DIFF_LINES_OVER_140=0`、`diff --check` 干净；第 16i 批九份补丁全部冷盲审 `GO (0C/0H/0M)` |
| 主机构建与 CI | 通过 | 第 16i 批（`7554779f`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`292` 告警）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`387` 套件 / `3,703` 项 / `0F/0E/0S`** 全过（唯一改动：`NativeTurnTest.kt` 三处 `observeStatus` 提前 `attachNative` 消除调度器竞态；`app-debug.apk` `432,688,187` B `c2096ff258ea6b64a0eebe0a5da300e4785b46d2ce20b1962b95bb7333faa05a`、`androidTest` `20,900,057` B `0e9cb5e234078ce4f3c9c460b2de463dbccd2ac0c19fe6b12b97e64dcd29bd84`） |
| API 34 隔离回归 | 通过（16i `66/66`） | 第 16i 批 5 类 **`66/66 PASS`**（`a9b16901`、`complete=true`、`80.596s`：`TaskControlDeviceTest` **`15/15`**、`PrivatePromptReminderDeviceTest` **`8/8`**、`WorkspaceNavigationDeviceTest` **`17/17`**、`ResultNoticeDeviceTest` **`6/6`**、`MobileActionDeviceTest` **`20/20`**，远端已清理）；此前第 16h 批 `a9b16801` **`55/55 PASS`**、第 16g 批 `a9b16001` **`49/49 PASS`** |
| Android `tar` 与覆盖升级 | `52 -> 54` 与 `53 -> 54` 均通过 | Android 14 `/system/bin/tar -xzf -` 合成归档验证通过；早期 `53 -> 54`（`a9b16b53`）与 `52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` → `68dc4aa4` `v1.1.2-54`，飞行模式）均通过（旧 `52` 复现崩溃，升级后冷开 `×2` 零崩溃/零重发、草稿与 SQLite 完好；真实远端 HTTPS 登录 `52` 升级仍未覆盖） |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方、二步允许不隐式恢复；零人工触控完成桌面搜索零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts`）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..05` 与 `V4-07` 均 `0` 额外交互通过 | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，`40s`/`readback=false`）、`V4-05`（每周一 09:00 跳节假日，`21.53s`/创 Hermes 定时任务 `d726fdd1cb91`，因本地提醒无重复规则；含 1 次中间 JSON 自恢复重试，`readback=false`）、`V4-07`（16h 包，避开 6 场会议排 5 个 2 小时学习时段，`79.65s`/`OVERLAPS=0`/`readback=YES`）；现场已全清（`CALENDARS=No result found.`、`EVENTS=No result found.`、冻结 `53` 未动、`SCANNED=3434 REAL_KEY_HITS=0`） |
| 真模型手机操控实测 | 待新批复验 | 早期 `88ff5aec` 暴露审批自触与桌面搜索误暂停；第 16b/16f 批已完成零位移收敛与暂停持久化加固，待新批真模型复验 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 真实进程重启/断网恢复/大历史流式/附件与切号防重发、新批真模型手机操控复验、`V4-06`（Health Connect）合成实测、模拟器输入阶段调试包 ANR 复核及四模拟 App 录屏现场 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **已预审 `GO` 可排第 16j 批**：`plaincopy`（`BD1AF594`：`GO 0/0/1/3`）→ `plainfollow`（`CAB1CDA1`：`GO 0/0/0/4`）。
  2. **待审新收件与退修**：触控栈 `touchbatch` → `touchdeadline` → `touchdeadline-format` → `touchfinish`（`6EAE8E18`）、周提醒栈 `weekretire` → `bootcount` → `weekrestore2` → `reminderfailure` → `weekcancel4`（`CEA85F4C`）、草稿与收件箱栈 `drafttable2`..`draftguard3`（`F4155CD6`）→ `routine4`（`3E98E9EE`）、`archdoc2`（`FC690709`），以及 `cloud3` 返修件（`NO-GO 0/0/2/6`）。
  3. **既有低危与环境缺口**：`V4-05` 逐词输入期间模拟器高 CPU（`74%` `system_server` + `74%` 调试包）触发一次 `ChatComposer` 重组 ANR（重开已保留草稿，待真机/发布包复核）；`plaincopy`/`plainfollow` 仍留 `GUIDE_TLS` 单因文案与部分多语残留；Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 冷盲审已交付的触控栈（`touchfinish`）、周提醒栈（`weekcancel4`）、草稿收件箱栈（`draftguard3` + `routine4`）与 `archdoc2`，叠加已 `GO` 的 `plaincopy` → `plainfollow` 推进第 16j 批并整合返修的云端补丁。
2. 完成 `V4-06`（Health Connect）、同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发及按拍摄脚本录制四模拟 App 主片。
3. 持续跟进调试包 `ChatComposer` 高负载输入响应复核；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
