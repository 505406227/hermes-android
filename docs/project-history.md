# Hermes Android 的来路与关键取舍

公开主线的根提交 `3494e05`（2026 年 12 月 15 日）已是 1.0.1 构建 24，当时启用 Compose 但不含本机服务器。当前 `origin/main`（`d25abef3`）与冻结个人包 `53`（`c7a0971b`）的分层验收结论以[开发交接](handoff.md#当前状态)和[覆盖矩阵](feature-coverage.md)为准；下文先概括现行决策（H18 `d25abef3`、H17 冻结包 `53`），再保留长期原则（H01–H06）和历史沿革归档表（H07–H16）。

## 当前主线关键决策（H18 · `d25abef3`，2026-12-30）

- **`#1325` 长期版本规则（用户决定）**：`versionName` 跟踪已验证支持的最高上游 Hermes Agent 版本（当前 `1.1.2`）；同一上游版本下的应用修复与优化保持 `versionName = "1.1.2"` 并单调递增 `versionCode`。机器可读标签与文件名保留构建号；严禁重签/重发 `1.1.2 (53)` 或修改历史标签。
- **`#1329` OCR `1456` 分辨率对齐（工程选择，`15afbfa7`）**：`MAX_OCR_LONG_SIDE == MAX_PHONE_VIEW_LONG_SIDE == 1456`，默认超时 `28_000L`（超时或空结果维持严格 fail-closed）。API 34 `GuideVisualDeviceTest`（`5/5`）+ `GuideVisualPixelDeviceTest`（`3/3`）=`8/8 PASS`（`23.521s`）：`24–26px` 混合页 `655×1456` 耗时 `2745ms`（较未缩放 `1080×2400` 的 `8840ms` 快 `3.2×`，`hits=17`, `5/5`, `matched=5`, `max_dx=2px`, `max_dy=3px`），合成敏感页（`验证码 654321`、`支付密码`、`CVV 888`）`prod_blocked=true`（`932ms`）；W9 对话实测 `714×1456` OCR `10364ms` / `10104ms`。
- **`#1330` 更新文案本地化与 BiDi 修复（`ebe180e0`）**：非修订版（`!sameRevision`）与无更新时的当前版本标签在 ZH/EN/AR 全量本地化（`formatDisplayVersion`、`resolveCurrentVersionLabel`、`resolveNewVersionTitle`），修复阿拉伯语 `AL` 起首 BiDi 顺序（`الإصدار v%1$s جاهز · تثبيت`），并移除反向中文测试断言。
- **`#1337` 审批边界收敛（`0b856f29` 替代未单独推送的 `ea8a6ee6`）**：启发式 CUA 自动审批与整生命周期 `isPromptMorphed` TouchYield 豁免在未单独推送的本地合并 `ea8a6ee6` 中引入，随后在修正提交 `0b856f29`（经 `d25abef3` 合入 `origin/main`）明确移除；保留上游原生审批、用户可控的 App 手机操控授权与 `ComposerPhoneControlPausedBar`（不重置历史）。
- **W8 `phone_calendar` 主线合入（`21132055`）**：冻结个人包 `53`（`c7a0971b`）不含该路径；`d25abef3` 已合入并完成双 ABI（`x86_64`/`arm64-v8a`）重打包（`phone_calendar=3, phone_documents=7`），API 34 自然语言（`Ollama deepseek-v4.1-flash:1214`）已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行（**非真实系统闹钟响铃**）与撤权后返回 `authorization_revoked`。
- **其余 `53` 后关键工程里程碑**：
  - **无障碍状态实时刷新（`f6e54c1b`）**：通过监听与服务修订号实时刷新开关状态（W9 Check 0 实机见蓝色 `On`）。
  - **运行进度通知 v2 与渠道设置（`b7536923`、`d148407c`、`ccb27616`）**：接入多会话进度 v2 与每路由 `PendingIntent`，恢复命令面板 `currentTurnRunning` 快照，收敛真实进度语义、ZH/EN/AR 文案及通知渠道设置（`hermes_agent_live_progress`）。
  - **搜索归属持久化加固（`1d6ee223`、`5d37e8b4`）**：`SearchOwnerPointer` 防护 `SharedPreferences` 提交失败，并将已清除归属的清理统一经由该入口。
  - **`boot.py` 崩溃安全恢复（`51d81886`、`d778dda9`）**：为 `OWNERSHIP_FILE` 与 `config.yaml` 引入两阶段崩溃安全恢复，补齐父目录 `fsync` 与 POSIX 临时文件权限/`O_NOFOLLOW` 加固。
  - **facts 对账与 TouchYield 待机隔离（`7d016a61`、`a458d3e7`–`ccc15de1`、`16d86c32`）**：对账已移动或退役的 Kotlin 符号引用；自主操控待机按轮次与 `bridgeId` 跟踪、切桥重绑/释放、暴露错误态 `tree_markdown`，并在暂停期间清理 dead-bridge 轮次与规范文案。
- **验证状态与未通过项（如实口径）**：远端构建机 Linux Gradle `ktlintCheck` + `reviewKtlintBaseline` 绿、JVM **`362` 套件 / `3,313` 项（`0F/0E/0S`）**、`UI_COPY_AUDIT=5400 FLAGGED=0`、`XML_PARITY_OK`（ZH/EN/AR 各 `716` 条）。API 34 上 `PhoneControlReturnDeviceTest` `3/3`、`TouchYieldRealInteractionDeviceTest#scenario6` `1/1`、`#1310` 隔离冷升（`45ff0729 → d25abef3`，`shared_prefs 3/3`、`crash_bytes=0`）、`#1312` 交错冷启动 A/B（首冷中位 `6274.0ms` vs `7860.0ms` `-20.2%`，重复冷启中位 `5142.0ms` vs `5327.0ms` `-3.5%`，**仅测软件渲染模拟器首帧 `TotalTime`；下一轮性能取证覆盖可交互聊天/输入框就绪、长历史滚动与附件加载**）均已记录。W9 Check 0（`f6e54c1b`）与 Phase A（`290434b8`，`71.0s`，`4/4`）PASS，但 **W9 Phase B 未通过**（`demo_lab_v112 --obs-mode public-clip`，`551.2s`，`api_calls=25`，`tool_calls=29`，`5` 次额外点击、`Touch dete...` 英文截断、`Resume` 未清除 `paused_by_user (user_touch)`、Chrome 未打开、`passed=false, score=15`、`no_payment_executed: true`；录屏仅留本地，独立分支修复中）。

## 冻结个人包 `53` 决策快照（H17 · `c7a0971b`，2026-12-29 至 30 日）

- **上游 `v1.1.2` 对齐（用户与工程基线）**：`app/build.gradle.kts` 现为 `versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34`（Android 14）、`targetSdk = 36`；内置运行时对齐上游 Hermes Agent `v1.1.2`（`d8778557d325`），打包 `anthropic` 与官方 `hermes-mobile-app-connector` `2.0.4` 并保留用户配置（`ba49b3bb`、`e25a6df1`），同时继续兼容远端 `v1.1.1` 服务器。
- **发布构建有意保持 `isMinifyEnabled = false`（工程配置）**：当前发布构建不开启 R8 缩减，不视为未完成缺陷；`app/proguard-rules.pro` 保留在库供未来按需启用。
- **MIT 许可证（`2c741c94`）**：仓库原创代码采用 [MIT 许可证](../LICENSE)（Copyright (c) 2026 505406227 and contributors）并随 APK 打包至 `assets/licenses/hermes-android.txt`；上游与第三方组件保留各自原有许可。
- **撤回构建 `51`/`52` 草稿与冷启动崩溃修复（`418b32de`）**：GitHub Releases 公开 `Latest` 仍为 **`v1.0.8`（构建 50）**。构建 `51`、`52` 已撤回；其中 `52` 在冷启动或目录尚未核实时调用了会抛出 `BotProfileProblem` 的 `BotProfileStore.profileGrant(...)`，导致启动崩溃。`418b32de` 改用 `avatarGrant(...)` 与 `directoryVerified` 校验，并在撤销 Bot 授权时同步清除缓存预览与历史读态。
- **D-06 一体化首启入口与持久化队列（`c7a0971b`）**：现行规则唯一权威定义见[首次使用](design-system/plain-language.md#首次使用)。首启整合非官方身份、Nous 致谢、官方应用链接、本机/远端连接与可选系统权限（支持逐项勾选或用户主动「全选」/「清空」，零 Bot 自动授权、安装时基础权限折叠可查、队列进度按安装持久化、部分拒绝或跳过仍可进入对话、每次安装仅提示一次），替代早期两步向导原型。
- **API 34 / 35+ `dataSync` 前台服务超时与重置（`c7a0971b`）**：`MobileConnectorBackgroundService.kt` 严格区分 API 34 单参 `onTimeout(startId)`（仅属 `shortService`，不耗尽 `dataSync` 配额）与 API 35+ 双参 `onTimeout(startId, fgsType)` 24 小时滚动窗口 6 小时上限，并通过 `currentFgsResetEpoch()` 追踪用户回到前台后的配额重置。
- **Stage 3 领域加固（`2455a185`–`c4f09db6`）**：合入多日历歧义消除、提醒失败关闭、损坏授权记录隔离、Health Connect 隐私边界与分组 IPC 及取消前核查、受理前 RPC 分类、自托管中继多线程 WSGI、触控让步、MCP/中继/认证/检索/阅读位置及账单、定时、回滚与 webhook 合同对齐。
- **`phone_calendar` 未进入冻结包 `53` 关键路径**：独立 `phone_calendar` 插件与 `LocalCalendarBridge` 相关提交（`7129a009`、`56dd4112`、`5fccde38`）未合入 `c7a0971b`（不是其祖先提交），冻结包 `53` 不包含该路径；该能力随后在 W8 `21132055` 合入 `origin/main`（见上文 H18）。
- **冻结包 `53` 验证与签名状态（如实口径）**：`c7a0971b` 已形成冻结个人 ARM64 APK `53`（`build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`），当时门禁为 JVM `355` 套件 / `3,221` 项（`0F/0E/0S`）、`ktlint 1.5.0` exit `0`、CI `52579056908` `5/5` 绿、同签 `50/51/52 → 53` 覆盖升级已核。正式发布签名授权**仅适用于构建 `53`**（禁止公开发布、严禁重签/重发）。后续 `d25abef3` 进展与未通过项见上文 H18 与[覆盖矩阵](feature-coverage.md)。

## 长期产品取舍（H01–H06）

- **H01 · 项目缘起**：作者从连接自己的 Hermes 网关起步，后加入本机运行。[首启](design-system/plain-language.md#首次使用)保留独立开发和非官方身份说明、Nous Research 致谢及用户主动打开的官方客户端入口；关于页永久保留六段第一人称[项目缘起](design-system/plain-language.md#项目缘起)与许可原文（`AboutHermes.kt`）。
- **H02 · 看清进度与结果**：按真实执行步骤汇总并允许展开核对；断流或结果不明时先核对原消息回执，不引导盲目重发（见[服务兼容性](compatibility.md)）。
- **H03 · 操作不打断阅读**：左右拇指分别呼出会话栏与任务栏，触控热区 `≥ 48 × 48 dp`；窗光主题采用暖白、深墨与钴蓝，减弱动效时保留手势与明确终态；`f79ec86` 的 `ReadingLine` 按文本块与字符偏移恢复阅读位置。
- **H04 · 保住下一条输入**：慢响应不能覆盖新草稿；运行中输入默认排队（`BotProfilePreferences.kt` 的 `RunningInput.Queue`），附件与插话均须独立满足条件并核验回执。
- **H05 · 分清身份与目标**：沿用原版 Webapp 认证与 Gateway 协议，分开判断部署位置、传输方式和登录身份；切换账号或 Bot 后须重新核对授权与操作对象。
- **H06 · 头像与任务状态分开**：动态头像随工作状态切换并在减弱动效时暂停，任务运行状态另用文字与状态点独立表达。

## 历史沿革归档（H07–H16，构建 33–52）

以下归档保留历次里程碑的决策动因、关键提交、替代关系与验证快照；其中构建 `51` 与 `52` 为已撤回草稿，不代表当前构建 `53` 验收结论。

| 编号与时期 | 类别与里程碑 | 核心取舍与替代关系 | 关键提交与当时验证快照 |
| --- | --- | --- | --- |
| **H07** · 12-16 至 18（构建 33–46） | 架构整合 | 构建 34 合并网关与客户端为单应用（保留独立进程）；构建 44 起更新检查提醒独立于默认关闭的「自动更新」下载开关；悬浮气泡绑定原私聊且开关不授予读屏权限或停止任务 | `9b60ead`、`292290a`、`11e7482`、`de4855c` |
| **H08** · 12-20 至 22（构建 46–47） | 基线与授权模型 | 构建 46 将 `minSdk` 从 26 提至 34 并清理旧系统兼容分支；对齐上游 `v1.0.8`；只维护公开 `main` 并补全任务书对账；引入 `MobileGrantPolicyEngine`，替代旧限时逐次确认窗口，提示词仅描述客观事实 | `c4db5bd`、`50ea1bc`、`592a860`、`f30192f`、`501ce46`、`75f581a`、`7e35b14`、`8e234f8` |
| **H09** · 12-22 至 23（Option A） | 视觉与导航基线 | 替代 `0da167f` 期底部玻璃栏与 `GlassTrack`/`glassSurface`，回归 `50ad32f` 纯哑光 M3 Expressive 与窄屏聊天优先双抽屉（恢复 `D-02`）；维持 `D-01`、`D-03`–`D-05`（唯一 `HermesThemePackSpec`）及后续更新的 `D-06` | `0da167f`、`50ad32f` |
| **H10** · 12-24（构建 49） | 交互精简与自主操控 | 收敛双行输入栏、就地变形审批/澄清与去卡片化错误提示（替代叠加弹窗与重外框），迁待装 APK 至 `files-path` 并接 `dataSync` FGS + `PackageInstaller.Session`；开放授权内自主操控并设权限控制器/安装器/输入法及 14 处 `SelfAppControlGuard` 硬防护 | JVM `274` 套件 / `2,032` 项、Lint/ktlint 0 错、API 34 `120/120` 与 `40/40`、41 屏核验与两轮盲审 `GO` |
| **H11** · 12-25（构建 50，现公开 `Latest`） | 设置 IA 与硬防护 | 置顶服务器 Hero 卡 + 4 组扁平卡片 + 6 数据驱动子页（替代手风琴），「密钥」正名为「高级环境配置」；单开关操控默认 `allowSystemUiControl = false` 并将 `SelfAppControlGuard` 扩至 17 处敏感页；空输入内联建议占位与原地改名 | JVM `275` 套件 / `2,037` 项、Lint/ktlint 0 错、Py `71/30/53/16`、API 34 `57/57`、74 PNG 与 Round 2 盲审 `GO` |
| **H12** · 12-26 | 极简悬浮气泡 V3 | 替代旧常驻状态文字/底栏/跳转 Sheet 方案：去冗余 chrome、顶底 `14dp` 隐形边缘拖拽、底露半行渐隐、轻点展开紧凑输入胶囊；满足净化/完整未溢出/具明确目标且非遮挡的普通单次审批与单选澄清气泡内直点 | 保留 `FLAG_SECURE`、`filterTouchesWhenObscured`、部分遮挡防劫持与锁屏/登出/撤权销毁 |
| **H13** · 12-26 | 上游 `v1.1.1` 对齐 | 增可选 `loginId` 与退出时限时调用 `POST /auth/native/logout`；设备桥接对 `< v1.1.1` 返回升级提示（保留 `PlainDesktop`）；审批对齐 `runs_on`/`boundary`/`effect`/`jobs` 语义；同步 `gpt-live-1.2` 与移除废弃技能源 | 为后续 `v1.1.2`（H17）奠定协议基础，远端 `v1.1.1` 至今仍保留兼容 |
| **H14** · 12-26 | 三档菜单布局 | 引入简洁（默认）/进阶/完整三档标准界面菜单与设置布局（独立于极简私聊模式与权限）；修复从子页返回丢失指南展开态、断线改名保稿及搜索旧编号目标核对 | `cdd176a`（API 34 模拟器菜单/设置/守卫/改名复测通过） |
| **H15** · 12-27 至 28（构建 51，已撤回草稿） | 分享渲染与文案门禁 | 接入 AndroidSVG / 离线 CSP WebView HTML 光栅化 / LaTeX 默认「图片」渲染（`db375af`）；全应用去冗余并引入永久 `scripts/ui_copy_audit.py`（`f7067cc`，5,415 条 `FLAGGED=0`） | `f7067cc`、`db375af`；原版 `v1.1.1` 双端 `7/7`、`L07` `5/7`、`RealWorld` `2/3`（草稿已撤回） |
| **H16** · 12-28（构建 52，已撤回草稿） | 像素操控与选择器 | 线性 Kotlin 文案词法器（`1a13a8b`）；元素级 `boxDigests()` 与重读不重放（`a0482fa`）；生产 `PhoneModelPicker` 与群聊/本机草稿导航修复（`c8b248a`、`0aea245`） | `1a13a8b`、`a0482fa`、`c8b248a`、`0aea245`、`3a7e038`；JVM `323/2,748`、API 34 `18/18`（`205/205`）、`L07` `7/7`、`RealWorld` `2/3`（因冷启动 `BotProfileProblem` 崩溃已撤回，由 H17 `418b32de` 修复） |

> 注：历史构建 `50`–`52` 期间发布构建均有意保持 `isMinifyEnabled = false`；旧快照中将 R8 未开启列入待验缺口的表述已于构建 `53` 口径更正。
