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
  当前 `main` 唯一现行应用基线为第 16f 批 **`6daf7eb5`**（含 Python 3.12 兼容修 `91c9ceb3` 与流式校验减负 `44648eab`；
  [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **当前基线关键用户可见变化（第 16a–16f 批及 `assetcheck` 累计要点，明细可查 Git）**：
  - **授权、触控暂停与麦克风**：用户触控让位、停止与撤权在服务重建、迁移与同步监听期间保持持久隔离
    （`GuidePauseStore` 持久化先于状态广播），审批卡与继续栏分离且无隐式恢复；首启、设置、听写与语音通话统一麦克风授权，
    拒绝、设置返回与跨会话旧回调均不自动录音，Compose 文案改用配置感知的 `stringResource`；
    `receipt`/`weekly`/`literal`/`durable`/`cancel`、`approval`/`setup`/`context`/`quickguard`/`relay` 等已闭环。
  - **语音、追加指令与上下文指标**：语音取票前后同验网络代次与退避（可空 `family.services?.invoke()` 安全守卫）；
    消息追加与图片指令回执同验 Bot 来源；独立上下文刷新不再被被动读吞掉，空 `provider` 保守不沿用旧摘要，未知/零/估算分离显示。
  - **构建与校验减负**：外层 `runtime.tgz` 可复现 gzip 头（`mtime=0`、空文件名、OS `0xff`）；
    `scripts/release_assets.py` 在 `verify_abi.py --check-payload` 内流式复用单次解压并保留全量预读摘要校验，
    同时兼容 Python 3.12（远端主机）与 3.13/3.14（`stream=True` 与 `bufsize=256 * 1024`）。
- **模块与保护材料**：`MainActivity.kt` 仍为大文件，持续按独立补丁收敛。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时 Python 3.14 单测 **`109` 项**（`108` 通过 / `1` 跳过）；`ui_copy_audit 5662/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净；第 16f 批六份补丁全部冷盲审 `GO (0C/0H/0M)` |
| 主机构建与 CI | 通过 | 第 16f 批（`6daf7eb5`）全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`263` 告警、`30` 提示）、`assembleDebug`/`assembleDebugAndroidTest` 与单测 **`381` 套件 / `3,547` 项 / `0F/0E/0S`** 全过（`app-debug.apk` `430,239,283` B `6ea1cd83dfb0ec4b6a87006a976b78a15073648ae2dd0b832537b12749ca00f7`、`androidTest` `20,852,229` B `250ce86945042f55c8c1ac638bfab7429c25e458a3def854df24196fd7df3861`）。此前 `19dac6c8` CI `52965847547` 绿（`3,506` 项） |
| API 34 隔离回归 | 通过（16f `77/77`） | 第 16f 批 5 类 **`77/77 PASS`**（`a9b16f01`、`complete=true`、`136.177s`：`PhoneControlPauseTicketDeviceTest` **`11/11`**、`SessionChoiceDeviceTest` **`19/19`**、`ProjectIntroductionDeviceTest` **`22/22`**、`MobileActionDeviceTest` **`19/19`**、`ResultNoticeDeviceTest` **`6/6`**，远端已清理）；此前第 16e 批 `a9b16e01` **`65/65 PASS`**（含 `NotificationQuickReplyDeviceTest` 串行整类 `14/14`） |
| Android `tar` 与覆盖升级 | `52 -> 54` 与 `53 -> 54` 均通过 | Android 14 `/system/bin/tar -xzf -` 合成归档验证通过；早期 `53 -> 54`（`a9b16b53`）与 **`52 -> 54`（`a9b16e52`，`3b1e039d` `v1.1.1-52` → `68dc4aa4` `v1.1.2-54`，飞行模式）** 均通过：旧 `52` 复现原 `BotProfileProblem` 崩溃（`alive=false`、`crash_bytes=2540`），升级后 `firstInstallTime` 保留，离线冷开 `×2` 均 `alive=true`、`crash_bytes=0`、`fatal=bpp=bps=resend=false`，草稿与 SQLite `3` 条命中完好，远端与本机临时物已清（真实远端 HTTPS 登录 `52` 升级仍属未覆盖） |
| 无模型触控实测 | 通过 | 第 16b 批 `emulator-5554` 零 `uiautomator dump` 实测：点审批卡即时 `user_touch` 暂停且继续栏固定在卡片下方拇指区、二步允许不隐式恢复；零人工触控完成桌面搜索 `key(home)->capture->click` 零误暂停（搜索浮层 `no_window`） |
| 临近时刻日历提醒对照 | 对照 A/B 完成 | 真实本机 Hermes `deepseek-v4.1-flash:1214` 仅用 `phone_calendar` 删 `35`、改 `36`、保 `34`，后台 CP1/CP2 均按新时刻触发 `1` 次（预装日历直投 `CpEventKey`，未回写 `calendar_alerts` 行）；现场已清 |
| 真模型日历与多能力实测（`Ollama deepseek-v4.1-flash:1214`） | `V4-01..04` 均 `0` 额外交互通过 | `V4-01`/`V4-02`（`readback=YES`）、`V4-03`（联系人+日历，`56s`/`8` 步/`readback=YES`）、`V4-04`（定位+日历+提醒，实测精确闹钟系统跳转返回自动刷新为 `已授予`；`40s` 建高优提醒 `7727036f-a231-49d9-b5e2-f68f4ebb3733` 到期 `2027-01-01T01:30:00Z`，`readback_after_create=false` 仅信创建回执；模拟器返缓存坐标 `39.23726,-123.15003` 且输入法吞尾字母 `prepar`）。现场已全清（`CONTACTS=No result found.`、`CALENDARS=No result found.`、冻结 `53` 未动、`SCANNED=2368 REAL_KEY_HITS=0`） |
| 真模型手机操控实测 | 待新批复验 | 早期 `88ff5aec` 暴露审批自触与桌面搜索误暂停；第 16b/16f 批已完成零位移收敛、审批/继续分离与暂停持久化加固，待新批真模型复验 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、同 `54` 真实进程重启/断网恢复/大历史流式/附件与切号防重发、新批真模型手机操控复验及 `V4-05..07` 合成实测 |

### 已知问题与长期红线

- **已知待处理（后续批次）**：
  1. **已预审 `GO` 待合入第 16g 批**：`backup`（含格式补丁）、`rrule`、`receiptverify`（补 M1 非网络报错）、`revoketext`、`permissionhint`（修 `MobileGrantPermissionRequests.kt:1732` 位置授权页残留提醒提示），以及启动/澄清组 `boot2 -> observe2 -> clarify2 -> promptowner`。
  2. **待修订或待重审**：`expire3`（修 `MY_PACKAGE_REPLACED` 同代次更新删除已保留 `missed` 周组及冷建 `DashboardSessions`）、`approvalwait2`、`interrupted2`、`routine` 及草稿四件修订版；可选 `coldscan`。
  3. **既有低危与环境缺口**：`MobileSharingPanel.kt:1225-1246`（撤回/清理分支 429/503 提示统一，随 `revoketext` 收口）、`ToolLocations.kt` 阿文 `ToolDevice` 标签与英文证书/侧栏/读屏残留文案、`UiBlocks.kt` 多语化、Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤与 `p3_capture_s4_r39` 搜索浮层 `no_window`。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 整合第 16g 批（`backup`+格式、`rrule`、`receiptverify`+M1、`revoketext`、`permissionhint` 及已过审 `boot2`/`observe2`/`clarify2`/`promptowner`），跑通远端完整 Gradle、Python 3.14 运行时单测与 API 34 回归。
2. 复审并跟进 `approvalwait2`、`interrupted2`、`routine`、`expire3` 及修订后草稿四件。
3. 推进 `V4-05..07` 合成实测、同 `54` 真实进程重启/断网恢复/大历史流式/附件/切号防重发及新批真模型手机操控复验；不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
