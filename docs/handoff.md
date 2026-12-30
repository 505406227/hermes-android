# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本、冻结包与 `main`（2026-12-30）**：
  - GitHub Releases 公开 `Latest`：**`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 的冷启动 `BotProfileProblem` 崩溃已由 `418b32de` 修复）。
  - **冻结个人 ARM64 包 `53`（与 `main` 分开）**：提交 **`c7a0971b`**，产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。正式签名授权**仅限构建 `53`**（禁公开发布，严禁重签/重发，暂无后续签名授权）；不含后续 W8/OCR/本地化/审批收敛改动。
  - **当前 `main`**：已验证基线 **`d25abef3`**（含审批边界修正 `0b856f29`）；其后已合入 `SessionPersistenceModels.kt` 拆分（`04ffc409`）、`ParityOpsRoutes.kt` 拆分（`880e24bd`）、暂停横幅修复（`04975389`）及文档清理（`a9e900a2`）。[`app/build.gradle.kts`](../app/build.gradle.kts) 为 `versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34` / `targetSdk = 36`，发布构建有意保持 `isMinifyEnabled = false`。运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`，兼容远端 `v1.1.1`；原创部分采用 [MIT 许可证](../LICENSE)。
  - **长期版本规则（用户决定）**：`versionName` 跟踪最高已验证上游版本（`1.1.2`）；同上游修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签与文件名保留构建号，不改历史标签。
- **`d25abef3` 已合入增量**：
  - 本机/远端对话、多 Bot、群聊、检索、草稿与冷启动恢复（`418b32de`）；独立细粒度授权策略、多日历歧义保护、提醒失败关闭、损坏授权隔离、Health Connect 隐私边界与长任务恢复；**W8 `phone_calendar`（`21132055`）**与双 ABI 重打包（`phone_calendar=3, phone_documents=7`）。
  - **OCR `1456` 对齐（`15afbfa7`）**：`MAX_OCR_LONG_SIDE == MAX_PHONE_VIEW_LONG_SIDE == 1456`，默认超时 `28_000L`（fail-closed）。
  - **更新文案本地化与 BiDi 修复（`ebe180e0`）**：非修订版与当前版本标签 ZH/EN/AR 本地化，修复阿拉伯语 `AL` 起首 BiDi（`الإصدار v%1$s جاهز · تثبيت`）。
  - **审批边界收敛（`0b856f29`）**：移除未单独推送 `ea8a6ee6` 中的启发式 CUA 自动审批与 `isPromptMorphed` TouchYield 豁免，保留原生审批、用户可控手机操控授权与 `ComposerPhoneControlPausedBar`。
  - 纯哑光 `HermesThemePackSpec`、窄屏双抽屉与宽屏分屏、悬浮气泡、分享默认图片渲染、触控让步及自托管中继多线程 WSGI。
- **阻断与未覆盖项**：
  - **W9 Phase B（`d25abef3`）未通过**，详证见下表；修复 **`04975389`（作用域绑定、双行布局、恢复前外部触控过滤）已合入 `main`，待重跑复验**。
  - 性能测量仅覆盖 API 34 软件渲染模拟器首帧 `TotalTime`，缺带真实网关的可交互聊天/输入框就绪、长历史滚动与附件加载取证。
  - 真实三方服务（L08）、真实系统闹钟响铃、已登录远端 HTTPS 升级与 ARM64 物理真机（L09）独立未覆盖。
  - `MainActivity.kt`（`16,713` 行）与 `ParityWorkspaceRoutes.kt`（`3,547` 行）继续按[模块边界蓝图](architecture/module-boundaries.md)增量拆分。

### 分层验证覆盖（`d25abef3` 当前口径；冻结包 `53` 单列）

| 验证层 | 状态 | 已核证据与边界 |
| --- | --- | --- |
| 文档与文案门禁 | 已核 | `UI_COPY_AUDIT=5400 FLAGGED=0`、`XML_PARITY_OK`（ZH/EN/AR 各 `716`）；`matrix_test.py` `23/23`；`matrix_facts.py` `incomplete: 0`、`runsWithoutFact: []`（格式校验不代表覆盖率）。 |
| JVM 与 ktlint | 已核（`d25abef3`） | Linux Gradle `ktlintCheck` + `reviewKtlintBaseline` 绿；**`362` 套件 / `3,313` 项（`0F/0E/0S`）**。 |
| GitHub Actions CI | 已核（`d25abef3`） | run **`52686830997`**：**5 项活动任务全绿**，手动设备任务未选中。冻结包 `53`（`c7a0971b`）run `52579056908` `5/5` 绿。 |
| API 34 模拟器（L05，`d25abef3`） | 定向/升级/冷启动过；W9 Phase B 未过 | `GuideVisualDeviceTest` `5/5` + `GuideVisualPixelDeviceTest` `3/3` = **`8/8 PASS`**（`23.521s`，`24–26px` 混合页 `655×1456` `2745ms` vs `1080×2400` `8840ms`，快 `3.2×`，`hits=17`, `matched=5`, `max_dx=2px`/`max_dy=3px`；敏感页 `base_blocked=true` `1349ms`、`prod_blocked=true` `932ms`）。`PhoneControlReturnDeviceTest` **`3/3 PASS`**（`23.857s`）。`TouchYieldRealInteractionDeviceTest#scenario6` **`1/1 PASS`**（`15.043s`）。交错冷启动 A/B（`45ff0729` vs `d25abef3`，5 对 `TotalTime`）：首冷中位 `6274.0ms` vs `7860.0ms`（`-20.2%`）、重复 `5142.0ms` vs `5327.0ms`（`-3.5%`），仅首帧。隔离冷升级（`45ff0729→d25abef3`，`install -r`，`53` 未触碰）：`COLD ok`（`7185→7867ms`），`shared_prefs 3/3` 保留，`crash_bytes=0`。 |
| 隔离原版 Hermes（L06 / L07） | W8/Check 0/Phase A 过；**Phase B 未过** | W8（API 34 + `Ollama deepseek-v4.1-flash:1214`）：`phone_calendar` `ONCE` 读取、改期保 `CalendarContract.Reminders` 行（非真实闹钟响铃）及撤权 `authorization_revoked`。W9 Check 0（`f6e54c1b`）与 Phase A（`290434b8`，`71.0s`，`4/4`）**PASS**。W9 Phase B（`d25abef3`，`demo_lab_v112 --obs-mode public-clip`，`seed=1690910996`，`attempt_index=1`，`reset_count=0`，`551.2s`，`api_calls=25`，`tool_calls=29`，录屏仅留本地）：**未通过**（5 次额外点击：`focus_app`/`bring_to_front` 及其二次确认与 `Resume`；`Touch dete...` 截断；`Resume` 未清 `paused_by_user (user_touch)`；Chrome 未开；`passed=false, score=15`，`no_payment_executed: true`；对话 OCR `10364ms`/`10104ms`）。冻结包 `53` 前序 `v1.1.2` + connector `2.0.4` 双端 `11.09s` 与 `demo_lab_v112` `8/8` 仅作 `53` 历史依据。 |
| L08 外部服务 / L09 真机 | 独立未覆盖 | FCM、Nous Portal、远端 GitHub `push`/PR、三方渠道、真实闹钟响铃及 ARM64 真机（x86_64 `ndk_translation` 无法执行 `EM_AARCH64` `libtalloc.so`）。 |
| L10 签名与资产校验 | **仅冻结包 `53`** | `c7a0971b` V3 单签与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件通过；同签 `50/51/52→53` 离线 `COLD` 升级已核。禁公开发布，严禁重签/重发。 |

### 个人日常受限试用评估

- **冻结包 `53`（`c7a0971b`）**：仅限本机个人恢复聊天的覆盖升级（SHA-256 见上）。**试用期间请避免新填本地密钥**；此前已证实触控让手缺陷且不含后续修复，**暂勿启用手机操控**。
- **当前 `main`**：`04975389` 已合入，待 W9 Phase B 复验后方可更新结论；暂无后续签名授权。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一进度台账，[审计索引](feature-audit/README.md)区分现行 `facts/` 与历史 `runs/`。**仅按负责域查阅 `feature-coverage.md` 对应章节与 `docs/feature-audit/facts/<domain>.jsonl`（36 份），勿预先通读整份覆盖矩阵**：
  - 对话与导航：`composer`、`navigation`、`routing`、`origins`、`targets`、`common-copy`、`common-menu`、`common-refresh`、`guidance`、`activation`、`prompt-library`、`workspace-widget`
  - 阅读、模型与消息：`reader`、`common-reader-actions`、`common-reader-export`、`common-reader-open`、`common-reader-receipts`、`common-reader-state`、`models`、`ongoing-and-bubbles`、`result-notifications`、`scheduled-tasks`
  - Agent、文件与代码：`agent-delivery`、`agent-exchange`、`files`、`git-writes`、`network-core`、`runtime`、`remaining-27-tasks`
  - 授权与设备能力：`approval-policy`、`grant-controls`、`phone-calendar`、`phone-reminders`、`device-contacts-location`、`device-health`、`device-storage`
- 规范：[产品哲学](product-philosophy.md)、[验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[兼容性](compatibility.md)、[模块边界](architecture/module-boundaries.md)、[技术演进](technology-inventory.md)。独立盲审按任务书第三章隔离。
- 关键源码：`MainActivity.kt`、`SessionPersistenceModels.kt`、`WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`、`designsystem/HermesComponents.kt`、`NativeGatewaySocket`、`gateway/GatewayService.kt` / `RuntimeWorker`、`MobileGrantPolicyEngine.evaluate`、`NetworkEnvironment` / `ServiceChecks`、`ParityOpsRoutes.kt`。
- 授权绑定用户、设备、Bot、能力、操作类型、数据范围和有效期；范围内自动执行，撤权立即生效。主题只用 `HermesThemePackSpec`；首启与关于页保留非官方身份、Nous Research 致谢及官方应用入口，关于页保留[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. **复验 W9 Phase B（`04975389` 合入后）**：完成单测、API 34 验证，重跑 `demo_lab_v112 --obs-mode public-clip`（确认横幅不截断、`Resume` 恢复、Chrome 正常打开、额外点击收敛与 `/verifier/grade` 达标；录屏仅留本地）。
2. **续拆大模块**：推进 `readDocumentBytesBounded` 归属整理及剩余叶子路由与协调器拆分，同步 `docs/feature-audit/facts/`。
3. **补齐性能取证**：带真实网关的可交互聊天/输入框就绪、长历史滚动帧表现与附件加载耗时。
4. **登记与签名纪律**：持续追踪真实闹钟响铃、L08、L09 与已登录远端 HTTPS 升级；按规则递增 `versionCode`，获新授权前不签后续提交，严禁重签/重发 `1.1.2 (53)`。
