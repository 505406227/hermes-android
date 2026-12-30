# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本、冻结包与当前主线基线（2026-12-30）**：
  - GitHub Releases 当前公开 `Latest` 仍为 **`v1.0.8`（构建 50）**；**构建 `51` 与 `52` 为已撤回草稿**（其中构建 `52` 的冷启动 `BotProfileProblem` 崩溃已由 `418b32de` 修复）。
  - **冻结的个人 ARM64 APK `53`**：对应提交 **`c7a0971b`**，产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。正式发布签名授权**仅适用于构建 `53`**（仅本机个人保留，禁止公开发布，暂无后续提交签名授权）。
  - **当前 `origin/main` 代码基线**：**`d25abef3`**（在 `#1337` 修正提交 `0b856f29` 合并之后），[`app/build.gradle.kts`](../app/build.gradle.kts) 为 **`versionCode = 53`、`versionName = "1.1.2"`**、**`minSdk = 34`（Android 14）/ `targetSdk = 36`**，发布构建有意保持 **`isMinifyEnabled = false`**。内置运行时基线对齐上游 Hermes Agent `v1.1.2` 与官方移动连接器 `2.0.4`，远端 `v1.1.1` 服务器继续兼容。原创部分采用 [MIT 许可证](../LICENSE)。
  - **`#1325` 长期版本规则（用户决定）**：`versionName` 跟踪已验证支持的最高上游 Hermes Agent 版本（当前 `1.1.2`）；同一上游版本下的应用修复与优化保持 `versionName = "1.1.2"` 并单调递增 `versionCode`。机器可读标签与文件名保留构建号；严禁重签/重发 `1.1.2 (53)` 或修改历史标签。
- **当前 `main`（`d25abef3`）已实现与新合入能力**：
  - **本机与远端对话**：内置 Hermes Agent 运行时并沿用原版 Webapp/Gateway 认证与通信协议；支持多 Bot、私聊与群聊、会话检索、草稿保留、离线缓存预览及冷启动恢复（含 `418b32de` 的崩溃修复）。
  - **授权与设备能力**：独立细粒度授权策略、多日历歧义保护、提醒失败关闭、损坏授权记录隔离、Health Connect 隐私边界与分组 IPC、取消前核查、受理前 RPC 分类及长任务恢复保护；**W8 `phone_calendar`（`21132055`）已合入 `d25abef3`**（冻结包 `53` / `c7a0971b` 不含该路径），双 ABI 运行时已重打包（`phone_calendar=3, phone_documents=7`）。
  - **`#1329` OCR `1456` 对齐（`15afbfa7`）**：`MAX_OCR_LONG_SIDE == MAX_PHONE_VIEW_LONG_SIDE == 1456`，默认超时 `28_000L`（超时/空结果维持严格 fail-closed）。
  - **`#1330` 更新文案本地化（`ebe180e0`）**：非修订版（`!sameRevision`）与无更新时的当前版本标签完成 ZH/EN/AR 本地化（`formatDisplayVersion`、`resolveCurrentVersionLabel`、`resolveNewVersionTitle`），修复阿拉伯语 `AL` 起首 BiDi 顺序（`الإصدار v%1$s جاهز · تثبيت`），并移除反向中文测试断言。
  - **`#1337` 审批边界收敛（`0b856f29`）**：未单独推送的本地合并 `ea8a6ee6` 曾引入启发式 CUA 自动审批与整生命周期 `isPromptMorphed` TouchYield 豁免；`0b856f29`（经 `d25abef3` 合入 `origin/main`）已明确移除两者，保留上游原生审批、用户可控的 App 手机操控授权与 `ComposerPhoneControlPausedBar`（不重置历史）。
  - **交互与基础支撑**：纯哑光 `HermesThemePackSpec` 主题体系、窄屏聊天优先双抽屉与宽屏分屏、悬浮气泡、分享默认图片渲染、触控让步及自托管中继多线程 WSGI。
- **主要已知风险与未通过项**：
  - **W9 Phase B 真实手机操控端到端尚未通过（`d25abef3`）**：`demo_lab_v112 --obs-mode public-clip`（`seed=1690910996`、`attempt_index=1`、`reset_count=0`、原生上游审批、`Ollama deepseek-v4.1-flash:1214`、`551.2s`、`api_calls=25`、`tool_calls=29`）记录 **5 次额外点击**（`focus_app` 及其二次确认、`bring_to_front` 及其二次确认、`ComposerPhoneControlPausedBar` 的 `Resume`）；实机可见暂停横幅（英文截断为 `Touch dete...`），但**点击 `Resume` 未能清除 `paused_by_user (user_touch)`**，Chrome 未能打开，`/verifier/grade` 为 **`passed=false, score=15`**（`no_payment_executed: true`）。录屏片段严格保留本地，未上传。独立修复分支正在处理 `Resume` 与 `#1339` 作用域绑定及截断问题。
  - **冻结构建 `53`（`c7a0971b`）手机操控仍按阻断口径提示**：该冻结包不含 W8、`#1329`、`#1330` 与 `#1337` 后续改动，且此前 `#1287` 已证实触控让手缺陷；在独立修复合入并完成复验前，暂勿启用冻结包 `53` 的手机操控。
  - **性能测量边界**：`#1312` 交错冷启动 A/B 仅覆盖 API 34 软件渲染模拟器的首帧 `TotalTime`，不代表带真实网关的可交互聊天/输入框就绪耗时。下一轮性能取证需覆盖可交互聊天/输入框就绪、长历史滚动与附件加载（待后续分配负责人执行）。
  - 真实外部三方服务（FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/PR、三方消息渠道）、真实系统闹钟响铃及 Android 14/15/16 ARM64 真机硬件行为（GPU 壁纸模糊、全双工语音、Health Connect、SAF、Predictive Back）为独立未覆盖项。
  - `MainActivity.kt`、`ParityWorkspaceRoutes.kt` 与 `SessionPersistenceModels.kt` 仍偏大，并行拆分分支与后续迭代按[模块边界蓝图](architecture/module-boundaries.md)分阶段拆分。

### 分层验证覆盖（`d25abef3` 当前口径；冻结包 `53` 单列）

| 验证层 | 当前状态与已核证据 | 说明 |
| --- | --- | --- |
| 文档审计与文案门禁 | 本机脚本通过（`d25abef3`） | `UI_COPY_AUDIT=5400 FLAGGED=0`、`XML_PARITY_OK`（ZH/EN/AR 各 `716` 条）；`matrix_test.py` `23/23` 通过；`matrix_facts.py` `incomplete: 0`、`runsWithoutFact: []`（格式校验不代表覆盖率）。 |
| JVM 单元测试与 ktlint | 已核（`d25abef3`） | 远端构建机 Linux Gradle `ktlintCheck` + `reviewKtlintBaseline` 绿；**`362` 套件 / `3,313` 项（`0F/0E/0S`）**。 |
| GitHub Actions CI | 冻结包 `53` 已核（`c7a0971b`） | run `52579056908` `5/5` 活动任务全绿（含 ARM64 APK 构建、16 KiB ELF、Lint Debug）；`d25abef3` 未单列新 CI run。 |
| API 34 模拟器（L05，`d25abef3`） | 定向设备测试、`#1312` A/B 与 `#1310` 升级通过；W9 Phase B 未通过 | ① `GuideVisualDeviceTest` `5/5` + `GuideVisualPixelDeviceTest` `3/3` = **`8/8 PASS`**（`23.521s`）：`24–26px` 混合 Canvas/价格/运费页，未缩放 `1080×2400` `8840ms`（`hits=17`, `5/5`）vs 生产 `655×1456` **`2745ms`**（快 **3.2×**，`hits=17`, `5/5`, `matched=5`, `max_dx=2px`, `max_dy=3px`）；`24–26px` 合成敏感页（`验证码 654321`、`支付密码`、`CVV 888`）`base_blocked=true`（`1349ms`）、`prod_blocked=true`（`932ms`）。② `PhoneControlReturnDeviceTest` **`3/3 PASS`**（`23.857s`）。③ `TouchYieldRealInteractionDeviceTest#scenario6_autonomousStandbyCrossTurnIsolationAndManualResume` **`1/1 PASS`**（`15.043s`）。④ **`#1312` 静默交错冷启动 A/B**（`45ff0729` vs `d25abef3`，5 对 `A,B/B,A/...`，`emulator-5554`，`am start -W -S` `TotalTime`）：A 首冷中位 `7860.0ms`（均值 `7030.6ms`，`[7860, 8280, 5171, 8330, 5512]`）、重复冷启中位 `5327.0ms`（均值 `5619.4ms`，`[7597, 4599, 5327, 5843, 4731]`）；B 首冷中位 **`6274.0ms`**（均值 `6065.6ms`，`[7142, 5803, 6274, 4693, 6416]`，**-20.2%**）、重复冷启中位 **`5142.0ms`**（均值 `5310.6ms`，`[4995, 5504, 4981, 5931, 5142]`，**-3.5%**）；**仅测软件渲染模拟器首帧 `TotalTime`，不含带真实网关的可交互聊天/输入框就绪**。⑤ **`#1310` 隔离冷升级**（`45ff0729 → d25abef3`，`app.hermes.android.debug` 原地 `install -r`，无 `pm clear`，`app.hermes.android (53)` 未触碰）：`COLD ok`（`7185ms` → `7867ms`），`shared_prefs` `3/3` 保留（`gateway.xml`、`hermes_app_locale.xml`、`hermes_quick_tile_v1.xml`），`topResumedActivity` 活跃，`crash_bytes=0`。 |
| 隔离原版 Hermes 联调（L06 / L07） | W8 通过；W9 Check 0 + Phase A 通过；**W9 Phase B 未通过** | ① **W8 真实自然语言（API 34 + `Ollama deepseek-v4.1-flash:1214`）**：`phone_calendar` 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行（**非真实系统闹钟响铃**）与撤权后 `authorization_revoked`；双 ABI `x86_64`/`arm64-v8a` 已重打包（`phone_calendar=3, phone_documents=7`）。② **W9 Check 0**（`f6e54c1b` 实时蓝色开关 `On`）与 **Phase A** 四阶段诊断（`290434b8`，`71.0s`，`4/4` `computer_use(device="user")`）**PASS**。③ **W9 Phase B**（`d25abef3`，`demo_lab_v112 --obs-mode public-clip`，`seed=1690910996`，`attempt_index=1`，`reset_count=0`，原生审批，`Ollama deepseek-v4.1-flash:1214`，`551.2s`，`api_calls=25`，`tool_calls=29`）：**未通过**（5 次额外点击、`Touch dete...` 英文截断、`Resume` 未清除 `paused_by_user (user_touch)`、Chrome 未打开、`passed=false, score=15`、`no_payment_executed: true`）；对话中实测 `714×1456` OCR `10364ms` / `10104ms`。录屏仅保留本地。④ 冻结包 `53`（`c7a0971b`）前序 `v1.1.2` + connector `2.0.4` 双端 E2E（`11.09s`）与 `demo_lab_v112` `8/8 OK` 保留作 `53` 历史依据。 |
| 外部三方服务（L08） | 独立未覆盖 | 真实 FCM、Nous Portal/订阅、远端 GitHub `push`/PR 与三方消息渠道待隔离账号实测。 |
| 物理 ARM64 真机（L09） | 独立未覆盖 | x86_64 模拟器 `ndk_translation` 无法执行 `EM_AARCH64` 的 `libtalloc.so`；已登录远端 HTTPS 升级、真实系统闹钟响铃与物理真机能力仍单独登记未覆盖。 |
| 本地签名、升级与资产校验（L10） | **仅冻结包 `53` 已完成（`c7a0971b`）** | `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`（SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`，V3 单签证书与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件校验通过）；同签名原地覆盖 `52→53`（2×离线 `COLD`）、`50→53`（离线 `COLD`）、`51→53`（离线 `COLD`）已核。**签名授权仅适用于 `53`**，禁止公开发布；严禁重签/重发 `1.1.2 (53)` 或改历史标签。 |

> 历史构建 `52`（已撤回草稿）与冻结包 `53`（`c7a0971b`）的旧快照记录保留在[覆盖矩阵](feature-coverage.md)与[项目沿革](project-history.md)，仅供追溯，不代表当前 `origin/main`（`d25abef3`）的全部验收结论。

### 个人日常受限试用评估

- **定位**：评估冻结包 `53` 与当前主线 `d25abef3` 的实际边界；不等同于公开发布 `Latest`，也不将物理 ARM64 真机或 L08 设为前置阻塞。
- **当前状态**：
  - **冻结个人 ARM64 包 `53`（`c7a0971b`）**：仅限本机个人恢复聊天的覆盖升级（SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`；正式签名仅证三版安装/配置保留与模拟器离线启动，禁止公开发布，不得重签/重发）。冻结包内手机操控仍保持阻断提示（暂勿启用）。
  - **当前主线 `d25abef3` 手机操控**：W9 Check 0 与 Phase A 已过，但 **W9 Phase B 未通过**（`passed=false, score=15`，5 次额外点击、`Resume` 未清除 `paused_by_user (user_touch)`、`Touch dete...` 英文截断、Chrome 未打开）；独立修复分支正处理 `Resume` 与 `#1339` 作用域绑定及截断。
  - **并行线（基于 `d25abef3`，暂无后续提交签名授权）**：独立修复分支（`Resume` + `#1339`）、`SessionPersistenceModels.kt` 拆分线、`ParityOpsRoutes.kt` 拆分线，以及本 `#1340` 文档阶段更新。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一逐项进度台账；[逐功能审计索引](feature-audit/README.md)提供按需查询入口，并区分现行 `facts/` 与历史基线 `runs/`。按域检索 `docs/feature-audit/facts/<domain>.jsonl`（36 份）：
  - 对话与导航：`composer`、`navigation`、`routing`、`origins`、`targets`、`common-copy`、`common-menu`、`common-refresh`、`guidance`、`activation`、`prompt-library`、`workspace-widget`
  - 阅读、模型与消息：`reader`、`common-reader-actions`、`common-reader-export`、`common-reader-open`、`common-reader-receipts`、`common-reader-state`、`models`、`ongoing-and-bubbles`、`result-notifications`、`scheduled-tasks`
  - Agent、文件与代码：`agent-delivery`、`agent-exchange`、`files`、`git-writes`、`network-core`、`runtime`、`remaining-27-tasks`
  - 授权与设备能力：`approval-policy`、`grant-controls`、`phone-calendar`、`phone-reminders`、`device-contacts-location`、`device-health`、`device-storage`
- [兼容性与远端部署核对清单](compatibility.md)记录 `v1.1.2` 基线、旧服兼容与排查项；[模块边界蓝图](architecture/module-boundaries.md)记录当前 `53` 后正在推进的增量拆分顺序（含 `SessionPersistenceModels.kt`、`ParityOpsRoutes.kt` 等并行线）。
- 关键源码：入口与 `SessionState` 在 `MainActivity.kt`；窄屏/宽屏壳在 `WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`；哑光组件在 `designsystem/HermesComponents.kt`；连接在 `NativeGatewaySocket`；本机进程在 `gateway/GatewayService.kt` 与 `RuntimeWorker`；授权在 `MobileGrantPolicyEngine.evaluate`；网络与服务检测在 `NetworkEnvironment`、`ServiceChecks`。
- 主会话与执行代理须先读[核心产品哲学](product-philosophy.md)、[全量能力对齐任务书](desktop-feature-parity.md)与[覆盖矩阵](feature-coverage.md)；独立盲审按任务书第三章隔离。验收与规范见[真实任务验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md)与[技术演进清单](technology-inventory.md)。
- 授权绑定用户、设备、Bot、能力、操作类型、数据范围和有效期；范围内自动执行无需逐次确认，缺权、越界、用户指定确认、系统强制或存在实质性歧义时才请求额外操作，撤权立即生效。
- 主题只用 `HermesThemePackSpec`（无旧主题读取/迁移/回退）；保留其他用户数据与必要迁移。首启与关于页永久保留非官方身份、Nous Research 与 Hermes Agent 贡献者致谢及官方移动应用入口；关于页保留[六段第一人称项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

---

## 下一步

1. **修复并独立复验 W9 Phase B 阻断项（`Resume` 与 `#1339`）**：在独立修复分支修复点击 `ComposerPhoneControlPausedBar` 的 `Resume` 未清除 `paused_by_user (user_touch)`、`#1339` 作用域绑定及英文横幅 `Touch dete...` 截断问题；完成单测与 API 34 设备复验，并在 `demo_lab_v112 --obs-mode public-clip` 重跑 W9 Phase B（目标减少额外点击、核实 Chrome 正常拉起与 `/verifier/grade` 达标，录屏仅留本地）。
2. **整合并行拆分与 `#1340` 文档阶段更新**：按文件边界合入 `SessionPersistenceModels.kt` 拆分线、`ParityOpsRoutes.kt` 拆分线（各自同步对应 `docs/feature-audit/facts/`）与本批 `#1340` 文档更新。
3. **补齐下一轮性能取证（待后续分配负责人）**：`#1312` 仅覆盖 API 34 软件渲染模拟器首帧冷启动 `TotalTime`；下一轮需补充带真实网关的可交互聊天/输入框就绪耗时、长历史滚动帧表现与附件加载耗时。
4. **独立未覆盖项持续登记与签名纪律**：真实系统闹钟响铃、L08 外部三方服务、L09 物理 ARM64 真机（硬件 GPU 模糊、全双工语音、Health Connect/SAF、Predictive Back）与已登录远端 HTTPS 升级单独登记并按条件补测；遵守 `#1325` 版本号递增规则，在获新的明确签名授权前不对后续提交执行正式签名，严禁重签/重发 `1.1.2 (53)`。
