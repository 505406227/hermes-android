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
  当前 `main` 唯一现行应用基线为第 16h 批 **`44a493f4`**（基于 `8792f25b` / `6daf7eb5` / `91c9ceb3` / `44648eab`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（累计要点，明细可查 Git）**：
  - **冷启动损坏隔离、被动观察与澄清安全**：`boot2` 将损坏名单与真实拒权分流（不抹除损坏围栏、统一 `taskAccess.sessionHidden` /
    `awaitingRecovery` 与 `sid`/`confirmedSid`/`historySid` 别名映射）；`observe2` 用单调 `directoryEpoch` 防陈旧 full 目录竞态并解耦直匹配
    `completed`；`coldscan` 以身份集合与合并扫描减少冷启动全表重复遍历；`clarify2` 用 `PromptVisit` 单调锁存杜绝离页往返自动续发；
    `promptowner` 仅拒明确身份冲突且保留原生缺可选字段可用。
  - **周提醒保留、夏令时与授权/共享安全**：`expire3` 在读列表与同 `BOOT_COUNT` 更新（`MY_PACKAGE_REPLACED`）遇瞬时
    `Blocked`/`Unverified`/`Inactive` 时保留原持有人 `missed` 周组且不冷建 `DashboardSessions`；`once`/`onceui` 修复秋季回拨单次提醒并钉住确认时区；
    备份回执校验、`BYDAY` 跨端规范化、回执核对解耦、撤销双结果与位置授权页提示隔离持续生效。
  - **构建与校验减负**：外层 `runtime.tgz` 可复现 gzip 头；流式校验兼容 Python 3.12 与 3.13/3.14；远端 prebuilt `x86_64` 运行时已随 `events.py` 更新。
- **模块与保护材料**：`MainActivity.kt` 仍为大文件，持续按独立补丁收敛。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`111` 项**（`110` 通过 / `1` 跳过），Python 3.12 日历单测 **`9/9`**；`ui_copy_audit 5660/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净；第 16h 批九份补丁全部冷盲审 `GO (0C/0H/0M)` |
| 主机构建与 CI | 通过 | 第 16h 批（`44a493f4`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`262` 告警、`30` 提示）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`384` 套件 / `3,626` 项 / `0F/0E/0S`** 全过（`app-debug.apk` `432,688,187` B `a9f829f46cb94abcde50207c01419faf1dbfbf1d02895ffc21f47439d53ce9a2`、`androidTest` `20,877,145` B `74d3b7c9c27de6abcb7fbd219411db3be4186797550879fc1549716ad82f6f8b`） |
| API 34 隔离回归 | 通过（16h `55/55`） | 第 16h 批 4 类 **`55/55 PASS`**（`a9b16801`、`complete=true`、`55.693s`：`StartupBadPrefRecoveryDeviceTest` **`10/10`**、`MobileActionDeviceTest` **`20/20`**、`SessionChoiceDeviceTest` **`19/19`**、`ResultNoticeDeviceTest` **`6/6`**，远端已清理）；此前第 16g 批 `a9b16001` **`49/49 PASS`**、第 16f 批 `a9b16f01` **`77/77 PASS`** |
| Android `tar` 与覆盖升级 | `52 -> 54` 与 `53 -> 54` 均通过 | Android 14 `/system/bin/tar -xzf -` 合成归档验证通过；早期 `53 -> 54`（`a9b16b53`）与 `52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` → `68dc4aa4` `v1.1.2-54`，飞行模式）均通过（旧 `52` 复现崩溃，升级后冷开 `×2` 零崩溃/零重发、草稿与 SQLite 完好；真实远端 HTTPS 登录 `52` 升级仍未覆盖） |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方、二步允许不隐式恢复；零人工触控完成桌面搜索零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts`）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..04` 均 `0` 额外交互通过 | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，精确闹钟跳转自动刷新为 `已授予`；`40s` 建提醒 `7727036f-a231-49d9-b5e2-f68f4ebb3733`，`readback_after_create=false`）；现场已全清（`CONTACTS=No result found.`、`CALENDARS=No result found.`、冻结 `53` 未动、`SCANNED=2368 REAL_KEY_HITS=0`） |
| 真模型手机操控实测 | 待新批复验 | 早期 `88ff5aec` 暴露审批自触与桌面搜索误暂停；第 16b/16f 批已完成零位移收敛与暂停持久化加固，待新批真模型复验 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 真实进程重启/断网恢复/大历史流式/附件与切号防重发、新批真模型手机操控复验、`V4-05..07` 合成实测及四模拟 App 录屏现场 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **已预审 `GO` 可排第 16i 批**：`approvalwait4`（`C008DEF2`）、`bootcount`（`686FCC27`）、`weekrestore2`（`833B4275`）、`drafttable2`/`draftqueue2`/`draftlive2`、待处理提醒栈 5/6。
  2. **退修或待审**：`draft4`（`700E0D11`：`NO-GO 0/0/3/2`）、`routine3`（`B62885E61D41B6EC`：`NO-GO 0/1/0/3`）、`weekretire`（`009B1306`：`NO-GO 0/0/2/2`）、`reminderfailure`/`interrupted5`/`interruptednotice`、`wakefix2`、`cloudrefresh2`/`cloudactions2`。
  3. **既有低危与环境缺口**：`ToolLocations.kt` 阿文 `ToolDevice` 标签与英文证书/侧栏/读屏残留文案、`UiBlocks.kt` 多语化、Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 在本机模拟器用第 16h 批 APK 完成 `V4-05`（每周一 09:00 跳节假日）与 `V4-07`（下周排课/学习避开会议）真模型实测并全量清理。
2. 审查最新收件单，并整合第 16i 批（以 `approvalwait4` 起步，叠加复审 `GO` 的中断、周提醒与草稿栈）。
3. 推进 `V4-06`（Health Connect）、同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发及按拍摄脚本录制四模拟 App 主片；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
