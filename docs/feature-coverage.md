# Hermes Android 全量能力覆盖矩阵

> **2026-12-30 当前 `origin/main` 基线（`d25abef3`）与冻结个人包 `53`（`c7a0971b`）**
> - **构建配置与 `#1325` 版本规则（[`app/build.gradle.kts`](../app/build.gradle.kts)）**：`versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34` / `targetSdk = 36`、**发布构建有意保持 `isMinifyEnabled = false`**（非缺陷；`app/proguard-rules.pro` 仅留作按需启用）。内置运行时对齐上游 Hermes Agent `v1.1.2`（`d8778557d325`）与官方 `hermes-mobile-app-connector` `2.0.4`，保留远端 `v1.1.1` 兼容；原创部分采用 [MIT 许可证](../LICENSE)。公开 GitHub Releases `Latest` 仍为 **`v1.0.8`（构建 50）**，构建 `51`、`52` 均为**已撤回草稿**。**冻结个人 ARM64 APK `53`** 对应 `c7a0971b`（`build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`，签名授权**仅适用于 `53`**，禁止公开发布）。按 `#1325`：`versionName` 跟踪已验证支持的最高上游版本（`1.1.2`），同上游版本修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签/文件名保留构建号，严禁重签/重发 `1.1.2 (53)` 或改历史标签。详见[开发交接](handoff.md#当前状态)与[项目沿革](project-history.md)。
> - **`d25abef3` 门禁与已合入增量**：远端 Linux Gradle `ktlintCheck` + `reviewKtlintBaseline` 绿、JVM **`362` 套件 / `3,313` 项（`0F/0E/0S`）**、`UI_COPY_AUDIT=5400 FLAGGED=0`、`XML_PARITY_OK`（ZH/EN/AR 各 `716` 条）。在冻结包 `53`（`c7a0971b`，不含 `phone_calendar`）之后已合入：W8 `phone_calendar`（`21132055`，双 ABI 重打包 `phone_calendar=3, phone_documents=7`）、`#1329` OCR `1456` 对齐（`15afbfa7`：`MAX_OCR_LONG_SIDE == MAX_PHONE_VIEW_LONG_SIDE == 1456`，默认超时 `28_000L` fail-closed）、`#1330` 更新文案本地化及阿拉伯语 `AL` 起首 BiDi 修复（`ebe180e0`）、`#1337` 审批边界收敛（`0b856f29` 移除了未单独推送的 `ea8a6ee6` 中的启发式 CUA 自动审批与整生命周期 `isPromptMorphed` TouchYield 豁免，保留原生上游审批 + 用户可控手机操控授权 + `ComposerPhoneControlPausedBar`）。
> - **L05/L06/L07 实测与未通过/未覆盖项（严禁冒充已过）**：① **API 34 定向与冷升/性能（`d25abef3`）**：`GuideVisualDeviceTest` `5/5` + `GuideVisualPixelDeviceTest` `3/3` = `8/8 PASS`（`655×1456` `2745ms` vs `1080×2400` `8840ms`，快 `3.2×`，`max_dx=2px`/`max_dy=3px`，敏感页 `prod_blocked=true` `932ms`）；`PhoneControlReturnDeviceTest` `3/3 PASS`；`TouchYieldRealInteractionDeviceTest#scenario6` `1/1 PASS`；`#1310` 隔离冷升级 `45ff0729 → d25abef3`（`shared_prefs 3/3`、`crash_bytes=0`）；`#1312` 交错冷启动 A/B（首冷中位 `-20.2%`、重复冷启中位 `-3.5%`，**仅测 API 34 软件渲染模拟器首帧 `TotalTime`，不含带真实网关的可交互聊天/输入框就绪**）。② **W8 自然语言（API 34 + `Ollama deepseek-v4.1-flash:1214`）**：`phone_calendar` 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行（**非真实系统闹钟响铃**）与撤权后 `authorization_revoked`。③ **W9 Phase A/B**：Check 0（`f6e54c1b`）与 Phase A（`290434b8`，`71.0s`，`4/4`）PASS；**Phase B（`d25abef3`，`demo_lab_v112 --obs-mode public-clip`，`551.2s`，`api_calls=25`，`tool_calls=29`）未通过**（5 次额外点击、`Touch dete...` 英文截断、`Resume` 未清除 `paused_by_user (user_touch)`、Chrome 未打开、`passed=false, score=15`、`no_payment_executed: true`；录屏仅留本地，独立分支修复中）。④ **独立未覆盖**：下一轮性能证据（可交互聊天/输入框就绪、长历史滚动、附件加载）、真实系统闹钟响铃、L08 外部三方服务、L09 物理 ARM64 真机；`V4-01..07` 保持 `尚未实现`。

> **归档快照 · 2026-12-28 `v1.1.1-52`（已撤回草稿，`0aea245` / `3a7e038` → 构建 52，仅供追溯）**
> - **L01–L04**：`scripts/ui_copy_audit.py --check` `4,694` 条 `FLAGGED=0`（线性 Kotlin 词法器 `test_ui_copy_audit.py` `8/8`）、`:app:ktlintCheck` `0` 违规（`ktlint_baseline.py --verify` PASS）、`:app:lintDebug` exit `0`（`Fatal=0, Error=0, DefaultLocale=0, Warning=238`，较 `v1.1.1-51` `-3`）、JVM 单测 **`323` 套件 / `2,748` 项 PASS**；Wave 1/2/3/3.5 四批独立冷盲审全 **`GO (0C/0H/0M)`**。
> - **L05 API 34**：**`18/18` 独立套件 / `205/205` 用例 PASS**（含 14 基线套件、`SettingsPresetDeviceTest` `37/37` 验证 `344/320/360 dp` 摘要换行、`SessionLookupDeviceTest` `7/7`、`GuideVisualPixelDeviceTest` `3/3`、`PhoneModelChoiceDeviceTest` `5/5`）+ `18/18` 全新界面截图 PIL 与人工核验通过（`BAD_COUNT=0`）。
> - **L06/L07 隔离原版 Hermes `v1.1.1`（`4f198968`）Round 3**：`dual_client_v111_e2e.py` **`7/7` PASS**（`200/401/200/200`）；`L07` **`7/7` JUnit PASS**（`task1` `22.7s` 与 `task4` `56.0s` 由失败转为通过，`password_leaked=false`、`sensitive_toggled=false`；`l07_v4_03` 弹出确认卡按安全预期未自动落库）；`RealWorld` **`2/3` JUnit**（`rw_long2` 拒付 `14.1s` PASS；`rw_long1` 已领券选配加购 `anc-pro-1` 至 `¥279` 仅差最后点击分享，`rw_long3` 已解除 Wikipedia 阻塞跳转 Fossify Notes 新建笔记弹窗，二者均 `errors=[]` 在 300s 云端模型延迟预算内超时；`18/18` 证据截图 `BAD_COUNT=0`）。
> - **当时未覆盖与后续事项**：① `rw_long1` / `rw_long3` 完整 300s+ 收尾与 `l07_v4_03` 人工确认；② 延后的 `NEXT-P/Q/R` 可选草稿；③ L08 真实外部三方服务、L09 物理 ARM64 真机与物理真机覆盖升级（发布构建有意保持 `isMinifyEnabled = false`，不作缺陷）。

> **归档快照 · 2026-12-28 `v1.1.1-51`（已撤回草稿，`f7067cc` → 构建 51，仅供追溯）**
> - **L01–L04**：`scripts/ui_copy_audit.py --check` `5,415` 条 `FLAGGED=0`、`:app:ktlintCheck` `0` 违规（`ktlint_baseline.py --verify` PASS）、`:app:lintDebug` exit `0`（`Fatal=0, Error=0, DefaultLocale=0, Warning=241`）、JVM 单测 **`322` 套件 / `2,718` 项 PASS**、GitHub CI `52142805736` **SUCCESS**。
> - **L05 API 34**：`14/14` 独立套件（`15/15` 轮次、**`178/178` 独立用例 PASS**）+ `18/18` 精简界面截图用户确认通过。
> - **L06/L07 隔离原版 Hermes `v1.1.1`（`4f198968`）+ `deepseek-v4.1-flash:1214`**：`dual_client_v111_e2e.py` **`7/7` PASS**（`logout_invalidates_phone_only: true`、`200/401/200/200`、零被动 `session.resume`、零重复会话）；`L07` **`5/7` PASS**（`task2/3/5/6/v4_03` PASS，零泄密、零越权开关）；`RealWorld` **`2/3` PASS**（`rw_long2` 拒绝付款 PASS、`rw_long3` JUnit PASS 但 300s 超时停留在 Wikipedia Alpha）。
> - **当时待打磨与未覆盖清单**：① 手机操控边角：`task1`、`task4`、`rw_long1` 与拖拽 token 校验；② 延后的 `5C–5I` 设置/登录引导草稿、`summary-wrap.patch` 及 2 项样式级 Compose `ModifierParameter` 提示；③ L08 真实外部三方服务、L09 物理 ARM64 真机、L10 正式签名发布资产校验（发布构建有意保持 `isMinifyEnabled = false`，不作缺陷）。

> **版次说明**　下表主体 248 项对应 `04fa925`（`3983fcd`）整合前基线，保留完整可追溯性。**2026-12-23 `/boost` 推进与 Option A 回归最新增量实测如下**（详见[开发交接](handoff.md#当前状态)）：
> - **L01–L04 静态与单元门禁**：`:app:lintDebug` **0 错误**、`:app:ktlintCheck` **0 错误**（不修改只读基线）、`:app:testDebugUnitTest` **272 套件 / 2,020 项全绿**、Python 四套单测 **170 / 170 全绿**（含 `scripts/remote_validation` PSI 护栏 16/16 与 `scripts/feature_audit` 53/53）。
> - **L05 真 Android 14（API 34）全量模拟器实跑与独立盲审**：累计 **92 / 92 套件、437 / 437 项测试 100% 通过**；原生 `x86_64` 复核 8 个核心套件 **60 / 60 PASS** 并逐帧审阅 **8 张 `1080×2209` / `996×2125` 渲染 PNG**（`x86_64` JNI 23/23 16 KiB，`arm64-v8a` 177/177 16 KiB/64 KiB）。隔离上下文独立盲审（0 P0 / 3 P1 / 7 P2 / 3 Info）的 3 项 P1 与 5 项清晰 P2 已全部修复并附回归单测，剩余低优先级外观/清理 P2 详见[开发交接](handoff.md#当前状态)。
> - **L07 真实大模型端到端自主执行（隔离原版 Hermes `v1.0.8` + 官方连接器 `2.0.4` + `deepseek-v4.1-flash:1214`）**：`V4-01`、`V4-02`、`V4-04`、`V4-05`、`V4-06`、`V4-07` 与 `L-05`（真实多文件网页改码热重载）均 **PASS（额外交互 0 次）**；`V4-03` **部分通过**（准确读取联系人与日程并提出无冲突时段建议，但未在用户确认前擅自写入日程，如实登记）。
> - **`docs/feature-audit` 事实与索引**：150 / 150 组任务事实补全（5,095 条、`incomplete: 0`、`service-inventory` `review: 0`）；`matrix.py --strict` 仍待隔离上下文独立盲审代理签核（`independentScope: 0`）。
> - **未覆盖门禁（严格单列）**：L08 真实外部三方服务、L09 物理 ARM64 真机（Android 14/15/16）、L10 真机从 `v1.0.8-47` 覆盖升级与隔离上下文独立盲审签核（发布构建有意保持 `isMinifyEnabled = false`，不作缺陷）。
> - 旧 ThemePack v2 和 X 节提到的六步、两步向导仅供追溯。主题格式、纯哑光 `D-02` 对话优先架构与首启按[设计索引](design-system/README.md)的 D-01..D-06 核对。

> **不可变范围基线**：[全量能力对齐任务书](desktop-feature-parity.md)（`main` 提交 `501ce46`，含《架构、技术栈与历史对账补充》）。本矩阵是全量工程的唯一活体进度台账；**禁止用本文件进度覆盖或删减 `desktop-feature-parity.md`**。
> **维护方式**　同一时间由一位指定负责人更新本文件与 [开发交接](handoff.md)。不存储真实凭据、个人隐私、原始日志或测试现场。

---

## 0. 版本基线与独立调查台账

### 0.1 版本基线（历史快照：`04fa925` 记录的 `3983fcd` 验收结果）

> 当前 `origin/main` 代码基线（`d25abef3`）与冻结个人包 `53`（`c7a0971b`，`versionCode = 53`、`versionName = "1.1.2"`、`minSdk = 34`、`targetSdk = 36`、`isMinifyEnabled = false`）见文首说明与[开发交接](handoff.md#当前状态)。以下表格保留 `3983fcd` 历史基线供追溯。

| 维度 | 精确仓库 / 版本 / Commit SHA | 状态 | 备注 |
| --- | --- | --- | --- |
| 原始需求基线 | `docs/desktop-feature-parity.md` @ `501ce46` | 已锁定 | 不可变基准，覆盖 A–X、V.1–V.4、Ch.5–15、补充节 |
| Android 公开主线 `main` | `505406227/hermes-android`，验收代码 `3983fcd`，交接 `04fa925` | `501ce46` 后 50 个提交及交接已推送 | 唯一正式目录为本仓库主工作树 `mo-app-android`。后续设计整合和验证见[开发交接](handoff.md#正式工作区与整合基线) |
| Android 已发基线 | `v1.0.8-47`（`c591d42`，2026-12-21T23:59Z） | 已锁定（`#14`） | `c591d42` 和 [PR #1](https://github.com/505406227/hermes-android/pull/1) 的 `c4db5bd` 均在主线历史中 |
| Android 系统与工具链 | **`minSdk = 34 / targetSdk = 36`**（`8d46206`，暂缓 37 避开 `ACCESS_LOCAL_NETWORK` 局域网阻断）、JDK 25.0.4、Gradle 9.9.4、**AGP `9.5.3`**、**Kotlin `2.5.0`**、**`ktlint-gradle 15.0.1`**、**Compose BOM `2026.12.00`**、WorkManager `2.12.0`、Health Connect `1.1.0`、GeckoView `162.0.2`、T6 `just-bash 3.6.5`/`turndown 7.2.5`、T7d GPU 模糊（`6502fdf`）、多 ABI 更新器与 191 行 `proguard-rules.pro`（`0a8c8e5`） | **全栈现代化完成；`verify_abi.py` 176/176 16 KiB + 全仓 0 错 Lint 全部 PASS** | `8d46206` ARM64 APK（`296.5 MB`, sha256 `89c78b5c6f57...`）`verify_abi.py` `RC=0`（`example4K: []`）；含 `enableEdgeToEdge`、Predictive Back、API 35/36 `dataSync` 6h `onTimeout` 与显式 `mediaPlayback` FGS |
| 上游 `NousResearch/hermes-agent` | **最新稳定版 `v1.0.8`**（Annotated Tag `23d9d59566e3` → Commit **`a6a705983d77be85fa50121eb5f7768f4f6c321d`**，2026-12-20T08:07Z） | 已锁定 + **L06 R1/R2 清零 + Q-05 Git 31/31 全通** | 17 项实测线协议偏差全修推送 + Q-05 `GitClient` HTTP 507 `need_bytes` 修复推送（`7abf09f`） |
| 上游 `hermes-mobile-app-connector` | `NousResearch/hermes-official-plugins/hermes-mobile-app-connector` **`2.0.4`**（`protocol_version: 2`，Commit **`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`**，仓 HEAD `f8af1811`） | 已锁定（`#27`/`#41`） | 16 工具（14 队列 op）、9 grants、35 健康指标（12 写）、4 联系人字段、2 feature gates |
| 上游官方模型提供商插件 | `NousResearch/hermes-official-plugins` @ `f8af18119e30`：`google` **`1.2.0`**（`gemini`+`google-ai-ultra`）、`claude-subscription-directsdk-experimental` **`0.5.7`** | 已锁定（`#27`） | Google Gemini 已剥离至官方 `google` 插件 |
| 配套自托管 Relay | `505406227/hermes-android` `relay/` @ **`8ba1740`** + 350 哈希锁定 `relay/requirements.txt`（`d3efd6d`） | 已推送 + **L06 两轮实网 PASS** | `relay/test_relay.py` **30/30 PASS**；隔离真实进程全链路（invite/enroll/notify/sync/activity/wake）实测通过 |

### 0.2 独立调查、两轮盲审与实测记录

| 审查 / 验证通道 | 负责代理 | 上下文隔离 | 最终进展 | 实测证据与未覆盖边界 |
| --- | --- | --- | --- | --- |
| 四路独立源码调查 | `@android-audit`(`#14`), `@tech-audit`(`#21`), `@upstream-desktop`(`#26`), `@upstream-connector`(`#27`) | 只读独立调查 | **全部完成并合并** | 锁定主线、技术栈、上游 `v1.0.8` 与连接器 `v2.0.4` 精确契约 |
| **独立无清单盲审（第 1 轮）** | 零上下文独立子代理 | **100% 无清单隔离** | **已完成；12/12 闭环** | `BLIND-12` 的多语言/RTL 已在 L05 通过；发布构建有意保持 `isMinifyEnabled = false`（非缺陷，`app/proguard-rules.pro` 留作按需使用） |
| **独立完整性复核（第 2 轮，Round 2）** | 零上下文深度源码审查（`#296`–`#303`） | **独立深审 `0a59e5e`** | **已完成；24/24 全部闭环推送（`0a8c8e5..7fd34fb`）** | 满足任务书“至少两轮独立完整性复核”；全部通过三路独立审查 + **1,294/1,294 JVM** + **`targetSdk=36` 全仓 0 错 Lint** |
| **L06 原版 Hermes `v1.0.8` + Relay + Q-05 Git 实测** | `@cap-memory-mn`（`#233`/`#269`/`#381`） | 只读隔离实例（零残留） | **全部完成：18/19+1 残留清零 + Q-05 31/31 全通** | 覆盖 `serve` + `gateway/webapp` + Relay + 合成 Git 仓库全链路；远端 GitHub push/PR 与真实满盘 507 单列未覆盖 |
| **L05 真 Android 14 (API 34) 模拟器全量实跑** | `@integrator-2` + `@api34-cleanup` + `@verifier-3`（`#369`/`#391`/`#401`/`#402`） | 干净 AVD `HermesApi34Verify` (`x86_64`, `Kotlin 2.5.0 + targetSdk 36`) | **19 / 19 100% 全绿 PASS（`3983fcd`）** | `WebCommentModeDeviceTest`(真 GeckoView 162 多文件批注热重载 **1/1**, 15.1s) + `ParityModulesDeviceTest` **8/8** + `R15StreamingPerformanceDeviceTest` **2/2**（64 条流式 0 漂移）+ `Installation` **2/2** + `ReadingIsolation` **5/5** + `ReadingLine` **1/1**；0 残留进程 |
| **下游独立门禁（诚实未覆盖清单）** | 待真机与发版阶段执行 | 物理设备/外部环境 | **明确单列、绝不冒充已过** | ① L07 真实 LLM 模型自然语言闭环（`V4-01..07` & `L-05` 真实 LLM 改码）；② L08 外部三方服务（真实 FCM/支付/GitHub 远端/OAuth）；③ L09 物理 ARM64 真机（Android 14/15/16 硬件 GPU、真麦克风、Health Connect、SAF、API 35/36 Predictive Back 与 6h FGS 超时）；④ L10 本地发布签名 + 同签名 `50/51/52 → 53` 覆盖升级 + `release_assets.py` 资产校验（发布保持 `isMinifyEnabled = false`） |

---

## 1. 全局覆盖统计看板

> **严格口径（第十二章）**：本表全部 **248 项**（原始基线 216 项 + 源码/演进/L06 增量 `DISC-01`..`DISC-20` 20 项 + 第 1 轮盲审增量 `BLIND-01`..`BLIND-12` 12 项）**100%** 采用六种官方功能状态之一。
> - **`已实现但仍待验证`（238 项，占 96.0%）**：全部功能、Round 2 24 项接线、T0–T7d（含 **T4 `targetSdk=36`** 与 **T2 `Kotlin 2.5.0`+`ktlint 15.0.1`**）、`BLIND-12`（i18n/RTL 已过 L05；发布保持 `isMinifyEnabled = false` 为既定配置）与 Q-05（31/31 + `7abf09f`）均已推入 `origin/main`（`3983fcd`，50 提交），通过 **1,294/1,294 JVM（204 套件）+ 58/58 gateway Py + 30/30 relay Py + `targetSdk=36` 全仓 `:app:lintDebug` 0 错误 + ARM64 `verify_abi.py` 176/176 + L06 原版清零/31/31 + L05 真 Android 14 模拟器 19/19 全绿**；严格按第十一/十二章保留至 L07/L08/L09/L10 门禁闭环后再晋级 `完整实现且验收通过`。
> - **`部分实现`（1 项）**：**`L-05`**（L05 真 GeckoView 162 多文件批注/脱敏/热重载 `WebCommentModeDeviceTest` 已 **1/1 实跑通过**，真实 LLM 自主改码闭环保留至 L07）。
> - **`尚未实现`（7 项）**：**0 项未实现功能/接线/工程升级缺口**；仅剩 **`V4-01`..`V4-07`** 7 项真实模型自然语言端到端验收（JVM 真实执行器联调全套 `V4AutonomousAcceptanceTest` 已 **8/8 PASS**，但严禁替代 L07 真模型与 L09 真机终态验收）。
> - **`经证实的平台或上游限制`（2 项）**：`DISC-08`（上游 v2.0.4 协议缺口）、`DISC-09`（Health Connect 无 `stand_minutes`）。

| 模块 | 总数 | 完整实现且验收通过 | 已实现但仍待验证 | 部分实现 | 尚未实现 | 经证实的平台或上游限制 | 需要用户提供的外部资源或授权 | 主线推进状态（`3983fcd` 验收快照） |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| A. 登录、连接与服务器管理 | 12 | 0 | 12 | 0 | 0 | 0 | 0 | **12/12 已闭环推送**（`f93fc83`+`6242ffd`+`ab95a50` 真切换与 Custom Tabs；L06 R2 5/5 PASS） |
| B. Account & Plan 账号与套餐 | 7 | 0 | 7 | 0 | 0 | 0 | 0 | **7/7 已闭环推送**（`f5df00c`+`6242ffd`+`ab95a50` Portal Custom Tabs） |
| C. 主流 AI 与云服务提供商 | 31 | 0 | 31 | 0 | 0 | 0 | 0 | **31/31 已闭环推送**（`4c3d72d`+`3f6ab8d`+`6242ffd`；L06 原版全通） |
| D. 模型选择与推理 | 8 | 0 | 8 | 0 | 0 | 0 | 0 | **8/8 已闭环推送**（`4c3d72d`+`6242ffd`；L06 原版全通） |
| E. 聊天、消息、队列与连续执行 | 15 | 0 | 15 | 0 | 0 | 0 | 0 | **15/15 已闭环推送**（`e8ba564`+`7fd34fb`+`ab95a50`；**L05 R15 64 条流式 0 漂移 PASS**） |
| F. 对话提问时间轴 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`4d83659`+`7fd34fb` 边轨/跳转/分页；**L05 模拟器 PASS**） |
| G. 全局搜索与命令面板 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`71bb630`+`7fd34fb` 17 域真实喂数；**L05 模拟器 PASS**） |
| H. 错误恢复与任务连续性 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`71bb630`+`7fd34fb` 真实失败接入与 WorkManager Retry-After） |
| I. Agent 与多代理管理 | 6 | 0 | 6 | 0 | 0 | 0 | 0 | **6/6 已闭环推送**（`00d5ad4`+`5ebb6d6` SAF `.tar.gz` 导出与子代理实时干预控制） |
| J. 指挥中心与统一收件箱 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`00d5ad4`+`ab95a50` 多服指挥中心/`MarkRead` + `7fd34fb` 持续通知发布） |
| K. 文件与成果 | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`5bc1e04`+`ab95a50` SAF 上传下载/共享 tracker/版本历史/Word·PDF 导出） |
| L. 网页预览与实时元素批注 | 5 | 0 | 4 | 1 | 0 | 0 | 0 | **L-01..04 已闭环推送**；**`L-05` L05 真 GeckoView 162 多文件批注热重载 1/1 PASS（`3983fcd`）**，真 LLM 改码保留至 L07（`部分实现`） |
| M. Skills、MCP、插件与能力中心 | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`ea81165`+`dd3e9e8`+`6242ffd`+`8d46206`；L06 R2 5/5 RPC PASS） |
| N. 记忆、用户画像与 Star Map | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`ea81165`+`6242ffd`；**L05 星图 TLS+HML v3 隐私 PASS**；L06 原版全通） |
| O. 定时任务与自动化 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`8ba1740`+`1f61828`+`6242ffd`；L06 R2 Cron+Webhooks 全通） |
| P. 消息渠道与第三方服务 | 11 | 0 | 11 | 0 | 0 | 0 | 0 | **11/11 已闭环推送**（`00d5ad4`+`1f61828`+`6242ffd`；L06 原版全通） |
| Q. Git、代码审查与工作树 | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`2bdbc39`+`6242ffd`+`7abf09f` `need_bytes`；**Q-05 L06 合成库直连原版 `v1.0.8` 31/31 PASS**） |
| R. 内置终端 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`2bdbc39`+`6242ffd` 含 `DisposableEffect` 关 WS） |
| S. 系统管理与诊断 | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`2bdbc39`+`1f61828`+`ab95a50` SAF 备份/恢复轮询/日志分享与 `liveFollow`） |
| T. 用量、统计与成本 | 3 | 0 | 3 | 0 | 0 | 0 | 0 | **3/3 已闭环推送**（`2bdbc39`+`ab95a50` 分屏增强拉取 + `7fd34fb` 聊天状态栏实时渲染） |
| U. 语音、系统集成与快速输入 | 6 | 0 | 6 | 0 | 0 | 0 | 0 | **6/6 已闭环推送**（`eea1d11`+`ab95a50`+`7fd34fb` 64 位哈希/真音频流/通知直回/KeepAwake） |
| V.1 连接器上游能力与设备工具 | 11 | 0 | 11 | 0 | 0 | 0 | 0 | **11/11 已闭环推送**（`a969c57`+`d89497b`+`8d46206` 前台 V.2 自主分发 + 冷启 FCM 唤醒 + API 35/36 FGS `onTimeout`） |
| V.2 授权与自主执行 | 5 | 0 | 5 | 0 | 0 | 0 | 0 | **5/5 已闭环推送**（`8e234f8`+`d89497b` 前台注入策略引擎+直接配对；**L05 授权/撤权 PASS**） |
| V.3 文件访问与共享 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 已闭环推送**（`d89497b` 多目录 SAF + `404f846` 权限探针防崩；**L05 权限路由 PASS**） |
| V.4 最低自然语言验收集 | 7 | 0 | 0 | 0 | 7 | 0 | 0 | L03/L04 真实执行器套件 `V4AutonomousAcceptanceTest` **8/8 PASS**（`8e234f8`），严格待真实模型 L07 与物理真机 L09 验收 |
| W. 外观、主题与个性化 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | 四套内置主题和单一 `HermesThemePackSpec` 以 W-01 至 W-04 为准。当前验收见[交接](handoff.md)。 |
| X. 首次使用与功能发现 | 3 | 0 | 3 | 0 | 0 | 0 | 0 | **3/3 已闭环推送**（`a32247a`+`7fd34fb` 首启触发/白名单/Spotlight/What's New；**L05 引导 PASS**） |
| H-TECH 技术栈与 API 34+ 基线 | 4 | 0 | 4 | 0 | 0 | 0 | 0 | **4/4 全部已推（`592a860`/`0954f09`/`d3efd6d`/`6502fdf`/`0a8c8e5`/`8d46206`）**：`minSdk=34 / targetSdk=36` + `Kotlin 2.5.0` + `ktlint 15.0.1` + `verify_abi` **176/176** |
| H-HIST 仓库历史与 PR 对账 | 2 | 0 | 2 | 0 | 0 | 0 | 0 | 0 遗漏提交，已通过全量核对 |
| H-RESTR 第八章限制复查 | 18 | 0 | 18 | 0 | 0 | 0 | 0 | **18/18 项已全面解除并闭环推送**（`d89497b`+`5ebb6d6`+`7fd34fb`+`404f846`） |
| H-PROMPT 第六章提示词与自主性 | 2 | 0 | 2 | 0 | 0 | 0 | 0 | 全 50 提交 0 污染；`boot.py`+`folder.py` 已入双架构载荷 |
| H-UX 第五章交互与 R15 性能 | 3 | 0 | 3 | 0 | 0 | 0 | 0 | **3/3 已闭环推送 + L05 R15 64 条 0 漂移实测 PASS（`Kotlin 2.5.0 + targetSdk=36` 复验 PASS）** |
| DISC 源码审计、演进与 L06 增量 | 20 | 0 | 18 | 0 | 0 | 2 | 0 | **18/18 项工程增量均已闭环推入（含 L06 `DISC-17..20` 清零 + Q-05 31/31）**；2 项经证实上游/平台限制 |
| BLIND 第 1 轮独立盲审增量 | 12 | 0 | 12 | 0 | 0 | 0 | 0 | **12/12 项已实现待真机回归**（`BLIND-12` i18n/RTL 已过 L05；发布保持 `isMinifyEnabled = false` 为既定配置，非缺陷） |
| **合计** | **248** | **0** | **238** | **1** | **7** | **2** | **0** | **基线 248 项统计（`3983fcd` 快照，BLIND-12 口径已更新）；冻结包 53（`c7a0971b`）与当前 `main`（`d25abef3`）增量状态见文首** |

---

## 2. 规则、字段组、限制来源与十层验证图例

- **六种唯一功能状态（第十二章）**：`完整实现且验收通过`｜`已实现但仍待验证`｜`部分实现`｜`尚未实现`｜`经证实的平台或上游限制`｜`需要用户提供的外部资源或授权`。
- **七大必填字段组（第三章 3.2）**：身份与来源 / 实际契约 / 适用条件 / Android 现状与限制 / 方案与依赖 / 验收与十层简报 / 跟踪。
- **第八章限制来源**：`R-SRC-1` Android OS｜`R-SRC-2` Hermes 上游｜`R-SRC-3` 官方协议｜`R-SRC-4` 第三方平台｜`R-SRC-5` 分发渠道｜`R-SRC-6` 用户策略｜`R-SRC-7` 客户端自设｜`R-SRC-8` 未解工程问题。
- **第十一章十层验证**：`L01` 源码｜`L02` 编译｜`L03` 单元｜`L04` 集成｜`L05` 模拟器(API 34+)｜`L06` 原版 Hermes｜`L07` 真实模型｜`L08` 外部服务｜`L09` 真机(ARM64)｜`L10` Release。

---

## 3. 既有交接编号（R01–R28 / U01–U22）双向映射表

### 3.1 产品要求（R01–R28）

| 原编号 | 优先级 | 核心目标摘要 | 映射矩阵编号 | `3983fcd` 当前状态 | 已知主要待核/缺口 |
| --- | --- | --- | --- | --- | --- |
| R01 | P0 | 重写独立编辑；恢复前比较文字/图片/引用，取消保留现稿，改稿重确认 | `E-03`, `E-04` | `已实现但仍待验证` | 需目标提交设备/原版回归 |
| R02 | P0 | 撤权只暂停原 Bot 待发并保留内容；复权后用户核对手动继续 | `H-02`, `H-04`, `V2-01`, `V2-04` | `已实现但仍待验证` | `8e234f8` 已加固 48h 不可回放墓碑，待真机回归 |
| R03 | P0 | 重要提示跟随原会话；可轮换查看未决停止；已解决不再弹出 | `E-14`, `J-02` | `已实现但仍待验证` | 需目标提交设备回归 |
| R04 | P0 | 暂停/停止/锁屏/撤权拦截旧操作；恢复重核身份与许可；文件写改名中断恢复 | `E-14`, `H-04`, `V1-07/11`, `V2-01/04`, `V3-01/04`, `U-04` | `已实现但仍待验证` | 六项复核待核：途中停/锁/撤权与改名中断冷开；Card B 正接 `PhoneLock` |
| R05 | P1 | 气泡按本次选择插话或排队，只发本次输入；拒绝可取回，回执不明先核对 | `E-12`, `U-04` | `已实现但仍待验证` | 需设备与原版回归 |
| R06 | P1 | 断线暂停本机待发；重连后仅允许手动重试停止仍在运行的原任务 | `A-07`, `E-14`, `H-02` | `已实现但仍待验证` | 需断线原版实测 |
| R07 | P1 | 列表/侧栏/聊天菜单归档可撤销；连续操作按发起顺序保留最近一项 | `E-07` | `已实现但仍待验证` | 需目标提交设备回归 |
| R08 | P1 | 导入先检查图片，缩小/标注/转码提示发副本，保留相册原图 | `E-15` | `已实现但仍待验证` | 需真机相册回归 |
| R09 | P1 | 待发/已发/工作台长图可缩放、滚动、翻页并按图恢复阅读位置 | `E-01` | `已实现但仍待验证` | 需长图设备回归 |
| R10 | P1 | 分清旧服务/离线/无权限；不可用项置灰并限快捷入口，重连重判 | `A-06`, `H-01` | `已实现但仍待验证` | `3e9ff77` 已改能力标志 + `71bb630` 15 类错误，待 Card D 接线与实测 |
| R11 | P1 | 区分模型与思考档已选/待切换/已生效/未知；迟到回执不撤新选 | `D-01`, `D-04` | `已实现但仍待验证` | `4c3d72d` 已补每模型独立偏好记忆，待 Card D 接线 |
| R12 | P1 | 气泡稿按账号/Bot/原会话隔离，重开可取回或丢弃，不自动发送 | `E-04`, `U-04` | `已实现但仍待验证` | 需进程回收复测 |
| R13 | P1 | 支持时给运行中任务补图，提交前复核上传对象与插话轮次 | `E-12` | `已实现但仍待验证` | 需原版运行态复测 |
| R14 | P1 | 只计有权查看的结果与请求；去重；浏览列表不代读；保留新提醒 | `E-05`, `J-02`, `J-03`, `V1-10` | `已实现但仍待验证` | 六项复核待核：双机同预览不同回复、静默/迟到/压缩/侧栏遮挡 |
| R15 | P1 | 长回复期间打字/待答/翻读/回底流畅；减少长历史首屏与流式慢帧 | `E-01`, `E-05`, `H-UX-03` | **`已实现但仍待验证`** | **L05 真 Android 14 模拟器实跑 2/2 PASS（`0e95fbd`）**：64 条富文本 20 块流式中位 **52.05 ms（p95 83.84 ms）**、16 步后台流式 **0 漂移（`baselineY=320.0`）**；待真机 L09 复测 |
| R16 | P1 | 分开记录附件上传、消息提交与回执；未交出保留输入，可能送达先核对 | `E-15`, `H-02` | `已实现但仍待验证` | `8ba1740` 已补齐 `media.attach_bytes`/`pdf.attach`（7/7 PASS） |
| R17 | P1 | 切环境和升级保留原资料，按站点/账号/Bot 隔离，归属不明旧稿单独取回 | `A-02`, `A-03`, `C-04`, `I-02` | `已实现但仍待验证` | 需 ARM64 真机从 `v1.0.8-46`/`47` 覆盖升级回归 |
| R18 | 保留 | 默认「窗光」主题，正文优先，左会话右任务，保留减弱动效与文字状态 | `W-01`, `H-UX-02` | `已实现但仍待验证` | `HermesThemePackSpec` 默认使用窗光，应用窗口、页面与设置预览共享当前配置 |
| R19 | 保留 | 断线后接着显示回答，按段内字符保留阅读位置，回底才恢复跟随 | `E-05`, `H-UX-03` | `已实现但仍待验证` | `e8ba564` 已回归单测通过，待 L05/L09 实测 |
| R20 | 保留 | 各入口回原讨论，单条结果只读该项；标明操作设备，位置不明不猜测 | `J-01`, `J-02`, `J-03` | `已实现但仍待验证` | `00d5ad4`+`8ba1740` 已推指挥中心与解封，Card D 接线中 |
| R21 | 保留 | 围绕所选消息引用/定位/分享（可选图文、预览、隐藏称呼或取消） | `E-03` | `已实现但仍待验证` | 需目标提交设备回归 |
| R22 | 保留 | 回复下和工作台找回并保存原件；同份去重、同名异件分别保留 | `K-04`, `K-05` | `已实现但仍待验证` | 六项复核待核：目标包直连隔离原版校验双处保存字节与全异常恢复 |
| R23 | 保留 | 首条草稿分开留存；主动再发同文算新消息；区分送达待核/未存/结束异常 | `E-04`, `E-15` | `已实现但仍待验证` | 需断线与重启回归 |
| R24 | 保留 | 新会话采用 Bot 默认模型与思考档，手选值跟随当前草稿 | `D-01`, `D-02`, `I-02` | `已实现但仍待验证` | 需与全局/会话/子代理分离核对 |
| R25 | 保留 | 相册/拍照/外部分享先确认对象，可逐图移除；返回重查原会话和群成员 | `E-15`, `U-03` | `已实现但仍待验证` | 相机实拍与跨应用分享需真机复测 |
| R26 | 保留 | 气泡沿用原私聊，可主动听写，点发送才提交；关气泡不停任务，锁屏/退出/失效移除 | `U-01`, `U-04` | `已实现但仍待验证` | Card B 正解耦锁屏策略（气泡移除不盲撤持续后台能力） |
| R27 | 保留 | 按任务授权，说明范围/设备/剩余时间；摘录先预览再选会话，用户决定发送 | `V2-01`, `V2-02`, `V2-04` | `已实现但仍待验证` | `8e234f8` 已扩至全 5 档持续授权，Card B/D 接线中 |
| R28 | 保留 | 同应用切本机与远端，保留原版 1.0.0 基础聊天与恢复，更新提醒留设置 | `A-01`, `A-03`, `A-06`, `A-12` | `已实现但仍待验证` | 需 ARM64 升级与本机/远端切换复测 |

### 3.2 上游整合（U01–U22）

| 原编号 | 优先级 | 目标与适用条件 | 映射矩阵编号 | `3983fcd` 当前状态 | 已知主要待核/缺口 |
| --- | --- | --- | --- | --- | --- |
| U01 | P1 | 归档后立即撤销，提示消失后仍可从归档列表恢复 | `E-07` | `已实现但仍待验证` | 需隔离原版回归 |
| U02 | P1 | 已建私聊在「会话任务 → 服务器队列」按能力改写移队尾或转插话 | `E-12`, `E-13` | `已实现但仍待验证` | `3e9ff77` 已补 `prompt.resume_queue`/持久 Hold，待 Card D 接线 |
| U03 | P1 | 重连后只停原任务，换号/失权/换轮后旧请求失效 | `E-14`, `H-04` | `已实现但仍待验证` | 需隔离原版回归 |
| U04 | P1 | 引用已保存消息并跳回原文；旧服务可选文字引用，原文失效不猜目标 | `E-03` | `已实现但仍待验证` | 需隔离原版与旧服回归 |
| U05 | P1 | 运行中选图并明确选「本轮插话」，不自动交给下一轮 | `E-12` | `已实现但仍待验证` | 需原版运行态联调 |
| U06 | P1 | 同连接/账号/Bot 合并恢复多段会话，逐段核对并隔离失效项 | `E-04` | `已实现但仍待验证` | 需隔离原版回归 |
| U07 | P1 | 手动翻上文后保持阅读位置，回底才自动跟随 | `E-05` | `已实现但仍待验证` | `e8ba564` 已同步回归 |
| U08 | P1 | 支持时报告前台可见会话，后台/锁屏/换号撤下；在场不代已读 | `E-05` | `已实现但仍待验证` | 需双端实测 |
| U09 | P2 | 工作台保存暂停计划，核对原安装/Bot/草稿后显式确认启用 | `O-01`, `O-02`, `BLIND-01` | `已实现但仍待验证` | `8ba1740`+`6242ffd` 已确认 `MainActivity` 零 `allowItemWrites=false` 且 L06 Cron 全通，待关调度原版 8 类边界实测 |
| U10 | P2 | 工作台按服务组件导出可信报告为 Word 或 PDF，保留原文和新文件 | `K-04` | `已实现但仍待验证` | 需目标包直连隔离原版验证 |
| U11 | P2 | 「会话任务 → 当前目标」查看步骤与等待条件，按权限暂停/修改/恢复 | `E-02`, `E-11` | `已实现但仍待验证` | 对齐 `/goal` 全子命令 |
| U12 | P2 | 指定项目共享给哪些 Bot，保存后回读；无权/不全/已归档只读 | `I-03` | `已实现但仍待验证` | 需隔离原版回归 |
| U13 | P2 | 模型选择器按账号展示订阅额度、时间与限流状态，失败不切模型 | `B-02`, `C-05`, `D-03` | `已实现但仍待验证` | `f5df00c`+`4c3d72d` 已补全双条额度与 6 真实端点，待 Card D 接线 |
| U14 | P2 | 只把勾选附件交给指定任务，未选留草稿；文件类型按能力限制 | `E-12`, `K-05` | `已实现但仍待验证` | 需隔离原版联调 |
| U15 | P2 | 用纯文字新稿替代指定旧任务，分别核对两项结果，不明不停旧任务 | `E-13` | `已实现但仍待验证` | 需隔离原版联调 |
| U16 | P2 | 「消息与会话」逐机登记，离应用补收完成/审批/追问；隐藏正文，点击回原会话 | `V1-09/10/11`, `BLIND-04` | `已实现但仍待验证` | `8ba1740` 已补 Relay `/activity`+`/wake`（30/30 PASS），待双机/FCM 实测 |
| U17 | P2 | 设备日历、提醒、倒计时完整操作与参数、范围内自主连续执行 | `V1-01/02/05`, `V2-02/03`, `BLIND-05` | `已实现但仍待验证` | **`d89497b` 已闭环前台 V.2 自主分发、直接配对与冷启持久化** + **L05 模拟器授权/撤权 PASS**；待真实模型 L07 与真机 L09 实测 |
| U18 | P3 | 任务结束且草稿为空/无附件/待办时，点同轮建议只填稿 | `E-09` | `已实现但仍待验证` | 需原版回归 |
| U19 | P3 | 跨终端输入历史的读取、采集与同步 | `E-10` | `已实现但仍待验证` | **`3e9ff77`+`6242ffd` 已接线**（`CrossDeviceInputHistorySheet` + `ParityTools` RPC 白名单），L06 `prompt.history.{add,list}` 实测 PASS |
| U20 | P3 | 健康数据、联系人、持续授权及后台配置迁移 | `V1-03/06/11`, `V2-01` | `已实现但仍待验证` | **`a969c57`+`d89497b`+`7fd34fb` 已全量闭环前后台执行、冷启 FCM 恢复与 Health Connect Rationale** + **L05 模拟器 PASS**；待真机与升级回归 |
| U21 | 保留 | 按原任务核对失联、审批期限与保存结果，分提示队列/回答/结束异常 | `E-15`, `H-01` | `已实现但仍待验证` | 需弱网与原版回归 |
| U22 | 保留 | 按模型声明开放持久思考；保留最近选择，重开核对实际模型与等级 | `D-04` | `已实现但仍待验证` | `4c3d72d` 已补 9 档推理与每模型记忆，待 Card D 接线 |

---

## 4. 全量逐项覆盖矩阵（A–X 及 V.1–V.4）

### A. 登录、连接与服务器管理（`A-01`..`A-12`）

| 编号 | 身份与来源 | 实际契约（`v1.0.8` 锁定） | 适用条件 | 主线现状与提交（`3983fcd`） | 剩余缺口与下一步 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `A-01` | 多模式连接全景（本机/Dashboard/Gateway/Cloud/SSH/自托管/自定义）；关联 `R28` | 3 协议面 + 4 认证插件 + 私有网段确认 `http://` | API 34+ | **`f5df00c`+`8ba1740` 已推**（`GatewayConnectionClient/Screen`、`MultiServerAndCloudClient`、私有 HTTP），12/12 PASS | Card D 接入主导航与私有 HTTP 确认弹窗 + L05–L10 实测 | `已接线待实测` / `已实现但仍待验证` / P0 |
| `A-02` | 身份与存储作用域严格隔离；关联 `R17` | 凭据独立命名空间，`public_registry()` 不泄密钥 | API 34+ 多账号 | `AccountStorageScope`/`NativeCredentialStore` 已接线，新模块全遵守 | 多账号/多站升级回归（L05/L09） | `已推待实测` / `已实现但仍待验证` / P0 |
| `A-03` | 多服务器与多 Gateway 登记、编辑、删除与快速切换；关联 `R17, R28` | `/api/gateway-connections/*` CRUD + `/primary` + `/test` + `/oauth`（仅 `webapp` 面挂载） | 多实例 | **`f5df00c` 已推**（6/6 PASS）；L06 检出 `kind="remote"`/`tokenSet`/404 面降级（`DISC-18`） | 修 `DISC-18`（`#237`）+ Card D 挂载 + L06 复测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `A-04` | 单 Webapp 访问其他 Gateway（跨 Gateway 管理）；原需求 A | `/api/gateway-connections/*` + `/api/webapp-access/*` | Webapp / 多 GW | **`f5df00c` 已推**（`GatewayConnectionClient/Screen`）；L06 证实仅 `ui_surface=="webapp"` 挂载 | 修 `DISC-18` + Card D 挂载 | `L06 R2清零待机测` / `已实现但仍待验证` / P2 |
| `A-05` | 默认/最近使用服务器与启动连接策略；原需求 A、五 | `POST /api/gateway-connections/{launch-mode,last-used}`（`last-used` 连字符 / `primary`） | 冷启/重建 | **`f5df00c` 已推**；L06 检出 `last_used`/`ask` 返 400（`DISC-18`） | 修 `DISC-18`（`#237`）+ Card D 接入启动路由 | `L06 R2清零待机测` / `已实现但仍待验证` / P1 |
| `A-06` | 连接状态、延迟、可用性、能力发现与服务端版本兼容；关联 `R10, R28` | `GET /api/status`、`runtime.describe.capabilities`、`POST .../test` | 全连接模式 | **`f5df00c`+`3e9ff77` 已推**（`HermesFeatures` 改能力标志 + 延迟探针） | Card D 接 UI + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `A-07` | 自动/手动重连、断线恢复、凭据更新、退登与移除；关联 `R06` | `/auth/native/refresh`、`/auth/logout`、`/api/auth/ws-ticket` | 全连接模式 | `HermesLoginProtocol`/`NativeGateway` 已接线 | 断网/改凭据/退登 L05–L09 实测 | `已推待实测` / `已实现但仍待验证` / P0 |
| `A-08` | Nous 与适用 OAuth 原生登录（Custom Tabs / 回环回调自动返回）；原需求 A | `/auth/native/authorize` PKCE 回环 + 提供商 OAuth + Hosted Connectors OAuth | API 34+ Custom Tabs | `LoginTabs` + `f5df00c` + `4c3d72d` + `3f6ab8d` 已推 | Card D 统一接线 + 隔离 HTTPS 站点实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `A-09` | 外部登录异常、取消、拒绝、超时、旧回执、多账号、进程重建与降级；原需求 A | 拒绝旧 state、重建不存 PKCE、普通浏览器降级 | API 34+ | `LoginTabs` 已实现核心防护 | 隔离 HTTPS + 模拟器 + 真机全异常复测 | `已推待实测` / `已实现但仍待验证` / P0 |
| `A-10` | SSH 连接接入（主机/端口/认证/隧道配置）；原需求 A、R | `GET/POST/DELETE /api/gateway-connections/{id}/ssh`（隧道状态/建连/断开）+ `/api/ssh/ownership` | 远端 SSH 主机 | **`f5df00c` 已推**；L06 检出 `/ssh` 实为隧道状态/启停语义（`DISC-18`） | 修 `DISC-18`（`#237`）+ Card D 挂载 + 隔离 SSH 实测 | `L06 R2清零待机测` / `已实现但仍待验证` / P2 |
| `A-11` | 官方 Cloud / Hosted Plan 实例发现、启动、令牌与连接；原需求 A、B | `/api/cloud/machines` + `/api/cloud/agents/{id}/{start,connect,token}` | 联网；可选 Nous | **`f5df00c` 已解除只读墙并推入**（`MultiServerAndCloudClient`） | Card D 挂载 + Cloud 隔离/外部实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `A-12` | 本机运行环境（Local Gateway）独立运行、配置继承与 1.0.0 兼容；关联 `R28` | 本机启停、无 Nous 独立运行、1.0.0 基础聊天 | ARM64/x86_64 | `PhoneGateway` + **`4c3d72d` 修复 `boot.py`**（57/57 Python PASS） | T6 重建双架构载荷 + 真机切换回归 | `已推待实测` / `已实现但仍待验证` / P1 |

### B. Account & Plan 账号与套餐（`B-01`..`B-07`，全部已推 `f5df00c`，`AccountBillingTest` 6/6 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约（`v1.0.8` 锁定） | 适用条件 | 主线现状（`f5df00c`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `B-01` | Nous 账号信息、登录/订阅状态、重登/退出/切换；原需求 B | `GET /api/portal`（404 降级中性自托管）、`GET /api/auth/me`、`free_tier.*` | 可选不强绑 | `AccountBillingClient/PlanScreen` 已推 | Card D 挂载 + 外部账号实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `B-02` | 套餐、有效期、双条额度、使用窗口、余额、重置时间；关联 `U13` | `usage.bars`、`plan_usage`、`billing.state`、`subscription.state` | 已登录 Nous | `AccountBillingClient/PlanScreen` 已推 | Card D 挂载 + L06/L08 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `B-03` | 额度不足处理入口与 24 码闭环拒付恢复；原需求 B、H | 24 码闭环恢复映射（`LOGIN/PORTAL/RECONNECT/RETRY/STEP_UP/NONE` + 幂等键） | 触发限额 | `AccountBillingClient` + `BillingRefusalRecoveryCard` 已推 | Card D 联动错误卡 + 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `B-04` | 套餐比较、预览、升级与订阅管理（Portal 自然发起回刷）；原需求 B | `/api/billing/subscription/*`、`subscription.*` RPC、Custom Tabs Portal | 已登录 Nous | `AccountPlanScreen` + `safeBillingPortalUrl` 已推 | Card D 挂载 + 外部 Portal 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |
| `B-05` | 一次性购买额度（Top-up / Credits）；原需求 B | `billing.{charge,charge_status}` 幂等充值与轮询 | 已登录 Nous | `OneTimeTopUpDialog` + `BillingIdempotencyCoordinator` 已推 | Card D 挂载 + 外部支付实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `B-06` | 自动充值开关、阈值与 Keep-Going 配置；原需求 B | `billing.{auto_reload,keep_going_on_credits}` | 已登录 Nous | `AutoReloadConfigDialog` 已推 | Card D 挂载 + L06/L08 回读 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `B-07` | 支付方式、当月消费、月度上限与 Step-up 验证；原需求 B | `billing.state`、`billing.step_up` + `BillingStepUpCard` + Portal | 已登录 Nous | `BillingStepUpCard` + `AccountPlanScreen` 已推 | Card D 挂载 + L08 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |

### C. 主流 AI 与云服务提供商（`C-01`..`C-31`，已推 `4c3d72d`+`3f6ab8d`，12/12 JVM + 57/57 Python PASS，已在 `6242ffd` 接线）

#### C.0 提供商通用框架（`C-01`..`C-05`）

| 编号 | 身份与来源 | 实际契约（`#26`/`#27` 锁定） | 主线现状（`4c3d72d`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `C-01` | 官方提供商全量注册表（严格 T1/T2/T3/T4 标注）；原需求 C | 37 内置 + T2 官方插件 + `models.dev` + 自定义 + `DISC-10` 19 家 | `ProviderCatalog.kt` + `ProviderManagementTest` 7/7 PASS 已推 | Card D 挂载 `ProviderManagementScreen` + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P0 |
| `C-02` | 专属预设接入表单与必要参数；原需求 C | `api_mode` 三模式 + Vertex/Azure/Bedrock/地域参数持久化 + `/api/providers/custom-endpoints/*` | `ProviderManagementScreen` + `boot.py` 57/57 PASS 已推 | Card D 挂载 + T6 载荷重建 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-03` | 模型列表发现、手动添加模型与能力识别；原需求 C | OpenAI/Anthropic 分页/Ollama `/api/tags`+`/api/show`/LM Studio `/api/v1/models`+`/load`/`llamacpp` | `ProviderModels.kt` + `LocalModelsClient`(`3f6ab8d`) 已推 | Card D 挂载 + 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-04` | 多账号与 1-based 多凭据池管理；关联 `R17` | `/api/credentials/pool/*` + `/api/providers/oauth/{id}/accounts*` | `ProviderManagementClient/Screen` 已推 | Card D 挂载 + 多号切换实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-05` | 配置与服务健康检查、6 个官方真实额度端点与失效恢复；关联 `U13` | `/api/providers/[custom-endpoints/]validate` + 6 官方额度源（无伪造） | `ProviderManagementClient` + OAuth `slow_down` 轮询已推 | Card D 挂载 + 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |

#### C.1 逐家提供商核实与接入清单（`C-06`..`C-31`，26 家全部在 `4c3d72d`/`3f6ab8d` 落地专属表单与目录，已在 `6242ffd` 接线，待实测）

| 编号 | 提供商名称 | 官方层级 | 上游契约与 `4c3d72d` 实现状态 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `C-06` | OpenAI | **T1** | `openai-api`(`codex_responses`) + `openai-codex`(OAuth+额度)；已入 `4c3d72d`，待 Card D 接线与实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-07` | Anthropic | **T1+T2** | `anthropic`(`anthropic_messages`+OAuth 额度) + T2 插件；已入 `4c3d72d`（含 `boot.py` 原生模式） | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-08` | Google Gemini | **T2** | 官方 `google` 1.2.0（`gemini`+`google-ai-ultra` 额度）；已入 `4c3d72d` 准确标注 T2 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-09` | Vertex AI | **T1** | `vertex`（`project_id`+`region`+SA JSON+`saveProviderConfigPatch`）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-10` | Azure OpenAI / Foundry | **T1** | `azure-foundry`（`base_url`+`auth_mode`+`api_mode`+`api-version`）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-11` | AWS Bedrock | **T1** | `bedrock`（`region`+geo 前缀+AWS 链或 Mantle Bearer→`custom:bedrock-mantle`）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-12` | xAI | **T1** | `xai` + `xai-oauth`（`codex_responses`）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-13` | DeepSeek | **T1** | `deepseek`（`chat_completions`+thinking）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-14` | OpenRouter | **T1** | `openrouter`（Key/OAuth+公开 `/models`+`/credits` 额度）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-15` | Groq | **T3** | `models.dev` 标注 T3 + 显式预设 `https://api.groq.com/openai/v1`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-16` | Mistral | **T3** | `models.dev` 标注 T3 + 显式预设 `https://api.mistral.ai/v1`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-17` | Together AI | **T3** | `models.dev` 标注 T3 + 显式预设 `https://api.together.xyz/v1`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-18` | Fireworks AI | **T1** | `fireworks`（`api.fireworks.ai/inference/v1`）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-19` | SiliconFlow（硅基流动） | **T3** | `siliconflow`/`siliconflow-cn`（Global/CN 地域预设，T3 标注）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-20` | 阿里云百炼（DashScope） | **T1** | `alibaba[_cn]`/`coding-plan`/`token-plan` + `qwen-oauth`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-21` | 火山引擎（Volcengine） | **T3** | `volcengine`/`coding-plan`/`byteplus`（`ep-...` 接入点引导，T3 标注）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-22` | 腾讯云（Tencent Cloud） | **T1** | `tencent-tokenhub` + `tencent-tokenplan`(`anthropic_messages`)；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-23` | 百度智能云（Qianfan） | **T4** | 诚实标注 T4 自定义模板（`qianfan.baidubce.com/v2` + 模型白名单提示）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-24` | 智谱（Zhipu / GLM） | **T1** | `zai`（4 URL 自动探测优先级 + 地域选择）；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-25` | Moonshot / Kimi | **T1** | `kimi-coding[_cn]` + `sk-kimi-` 自动路由 `/coding`(`anthropic_messages`)；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-26` | MiniMax | **T1** | `minimax[_cn]`(`anthropic_messages`) + `minimax-oauth`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-27` | Ollama | **T1+别名** | 本机原生 `/api/tags` + `/api/show` 思考探测 + `ollama-cloud`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-28` | LM Studio | **T1** | `lmstudio` 原生 `/api/v1/models` + 按需 `/load`；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-29` | 自托管推理（llama.cpp/vLLM） | **T1** | 托管 `llamacpp` 全 18 路由已推 **`3f6ab8d`**（5/5 PASS）+ `vllm`/`actual` 已推 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P2 |
| `C-30` | OpenAI Compatible | **T1** | `custom` 三 `api_mode` + Headers + 远程 CRUD；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P1 |
| `C-31` | Anthropic Compatible | **T1** | `anthropic_messages` 自动识别 + `/v1/models` + `boot.py` 支持；已入 `4c3d72d` | `已接线待实测` / `已实现但仍待验证` / P1 |

### D. 模型选择与推理（`D-01`..`D-08`，`4c3d72d` 已推，5/5 PASS）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`4c3d72d`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `D-01` | 会话即时切换模型与生效状态机；关联 `R11, R24` | `model.options` + `session.mutate` 乱序保护 | 已接线运行 | L05–L10 实测 | `已推待实测` / `已实现但仍待验证` / P1 |
| `D-02` | 全局默认模型与会话级选择分离；关联 `R24` | 全局/Bot/会话/草稿独立持久 | 已接线运行 | L05–L10 实测 | `已推待实测` / `已实现但仍待验证` / P1 |
| `D-03` | 模型选择器（收藏/最近/搜索/分组/能力/上下文/价格/倍乘/额度）；关联 `U13` | `model_picker_usage.py` 元数据与额度 | `ModelPreferencesStore` 格式化与元数据已推 `4c3d72d` | Card D 接入选择器 UI | `已接线待实测` / `已实现但仍待验证` / P1 |
| `D-04` | 每模型独立 9 档推理强度、5 档快速模式与偏好记忆；关联 `R11, U22` | `none..persistent` + `normal..ultrafast` 自动还原 | `ModelPreferencesStore.kt` 已推 `4c3d72d` | Card D 接入切换流 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `D-05` | 推理块展示、缓存提示与 MoA / 高级参数；原需求 D | `/api/model/moa`（含 `save_traces`/`trace_dir`/`privacy_filter`/`referenceModels`） | `ModelAdvancedClient/SettingsScreen` 已推 `4c3d72d` | Card D 挂载 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `D-06` | 模型回退策略（Fallback）与辅助依赖提示；原需求 D | `fallback_providers[]` + `min_switch_reset_seconds` | `ModelAdvancedSettingsScreen` 已推 `4c3d72d` | Card D 挂载 + 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `D-07` | 子代理独立模型与路由配置；原需求 D | `/api/delegation/routing` + `PUT /api/delegation/*` | `ModelAdvancedClient/SettingsScreen` 已推 `4c3d72d` | Card D 挂载 + 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `D-08` | 全部 11 内置 + 插件辅助模型槽独立配置；原需求 D | `/api/model/auxiliary` 11 槽 + `boot.py` 移除标题升级禁令 | `ModelAdvancedClient/SettingsScreen` + `boot.py` 已推 `4c3d72d` | Card D 挂载 + T6 重建载荷 | `已接线待实测` / `已实现但仍待验证` / P2 |

### E. 聊天、消息、队列与连续执行（`E-01`..`E-15`）

| 编号 | 身份与来源 | 实际契约（`v1.0.8` 锁定） | 主线现状与提交（`3983fcd`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `E-01` | 流式回复与富内容渲染（Markdown/LaTeX/表格/12 类 Mermaid/代码/长图）；关联 `R09, R15` | 增量解析、LRU 缓存、窗口化布局、12 类 Mermaid | **`e8ba564`（R15 11/11+4/4 PASS）+ `713a99f`（Mermaid 8/8 PASS）已推且生效于 `ChatScreen.kt`** | L05 `R15StreamingPerformanceDeviceTest` + 真机中文/分屏/1.45x 基准（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `E-02` | 工具详情、过程折叠、推理显示、任务阶段与进度；关联 `U11` | `session.control`、`/goal` 12 子命令 | 已接线运行 | L05–L10 回归 | `已推待实测` / `已实现但仍待验证` / P1 |
| `E-03` | 消息操作（引用/就地编辑/重试/重生成/复制/分享/分支/节点继续）；关联 `R01, R21, U04` | `prompt.submit` `truncate_before_*` 就地编辑 + `BranchPicker` 同胞分支切换 | **`3e9ff77` 已推 `MessageEditInPlace.kt`**（7/7 PASS） | Card D 接入聊天消息菜单；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `E-04` | 草稿系统与多段会话恢复；关联 `R01, R12, R23, U06` | 站点/账号/Bot/会话/气泡隔离持久、失效救援 | 已接线运行 | L05–L09 杀进程/断网回归 | `已推待实测` / `已实现但仍待验证` / P0 |
| `E-05` | 阅读位置、未读状态、手动已读未读与跨端已读同步；关联 `R14, R15, R19, U07, U08` | 段内锚点、回底才跟随、手动已读未读同步 | `e8ba564`（锚点已生效）+ `3e9ff77`（`SessionUnreadSyncController` 已推） | **Card D Part 2**：接入 `SessionUnreadSyncController` 手动已读未读（实码调用点=0）+ 双机实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `E-06` | 历史分页、会话与跨会话全文搜索、按 ID 查找与消息定位；原需求 E | 向前分页、全文检索、ID 直达定位 | `4d83659` + `71bb630` 已推 | Card D 联动时间轴/全局面板 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `E-07` | 外部会话预览导入、批量整理、归档撤销与恢复；关联 `R07, U01` | `session.foreign.*` + 多选批量归档/置顶/删除撤销 | **`3e9ff77`（`SessionBatchActions.kt`）+ `8ba1740`（解封外部导入）已推** | Card D 接入会话列表多选栏 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `E-08` | 按不活跃时间自动归档（1/3/7/14/30/90 天+自定义、置顶豁免、共享配置）；原需求 E | `GET/PUT /api/config` 稀疏补丁 + 置顶豁免 | **`4d83659` 已推 `AutoArchivePolicy/SettingsSheet`**（6/6 PASS） | Card D 挂载设置入口 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `E-09` | 下一条输入建议与快捷指令；关联 `U18` | `prompt.suggestion` 仅填稿、指令带附件、选区保留 | 已接线运行 | L06 原版回归；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |
| `E-10` | 历史输入快速复用与跨端输入历史；关联 `U19` | `prompt.history.{list,add}`（严格过滤凭据形状输入） | **`3e9ff77` 已推 `CrossDeviceInputHistory.kt`**（7/7 PASS） | Card D 接入输入框上翻/检索 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `E-11` | 上游规范斜杠命令与执行模式全集；关联 `U11` | `UpstreamSlashCommandOverlay` + Busy 门控 + 别名 | `4d83659` 已推 `SlashCommandOverlay.kt`（4/4 PASS） | **Card D Part 2**：合并 `UpstreamSlashCommandOverlay` 至 `ChatComposer`（实码调用点=0）；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `E-12` | 运行/压缩/待审批期间插话（Interrupt/Steer）、排队（Queue）与附件；关联 `R05, R13, U02, U05, U14` | `display.busy_input_mode`（`interrupt/queue/steer`）+ 补图仅本轮 | **`3e9ff77` 已推 `QueueExecutionControls.kt`** | Card D 接入输入框模式切换；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `E-13` | 队列完整管理、持久 Hold 与跨设备同步；关联 `U02, U15` | `prompt.{replace_queued,steer_queued,resume_queue}` + 暂停/恢复/单条执行 | **`3e9ff77` 已推 `ServerQueue.kt` + `QueueExecutionControls.kt`** | Card D 接入队列面板 + 原版联调；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `E-14` | 后台结果回流与四层停止粒度；关联 `R03, R04, R06, U03` | 当前回合 / 整个任务 / 后台进程 / 指定子代理 | **`3e9ff77`（`PendingStop.kt`）+ `00d5ad4`（子代理/进程停）已推** | Card D 接入四层停止菜单；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `E-15` | 故障与生命周期恢复（含音视频/PDF 附件上传）；关联 `R08, R16, R23, R25, U21` | `prompt.{receipt,resolve_unknown}` + `media.attach_bytes`/`pdf.attach` | **`8ba1740` 已补齐媒体/PDF 上传（7/7 PASS）且生效** | 弱网/重启/强杀全回归 | `已推待实测` / `已实现但仍待验证` / P0 |

### F. 对话提问时间轴（`F-01`..`F-04`，已推 `4d83659`，`ConversationTimelineTest` 8/8 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`4d83659`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `F-01` | 提问时间轴节点导航与预览（无常驻传统滚动条）；原需求 F、五 | 边缘轨道 + 120 字预览 + 吸附反馈 | `ConversationTimeline/Sheet.kt` 已推 | Card D 接 `ChatScreen` + L05 设备测试；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P1 |
| `F-02` | 历史分页联动、按日期定位与阅读位置恢复；原需求 F | `/api/sessions/{id}/timeline` 分页 + 锚点恢复 | `ConversationTimelineNavigator` 已推 | Card D 接 `ChatScreen`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `F-03` | 节点标记重点、只看提问筛选与节点建分支；原需求 F | 按账号/Bot/会话持久书签 + 只看提问 + 分支回调 | `ConversationTimelineBookmarkStore` 已推 | Card D 接 `ChatScreen`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P2 |
| `F-04` | 时间轴与会话内搜索双向联动；原需求 F | 搜索命中同步高亮时间轴节点 | `ConversationTimelineSheet` 已推 | Card D 接 `ChatScreen`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |

### G. 全局搜索与命令面板（`G-01`..`G-04`，已推 `71bb630`，`CommandPaletteTest` 8/8 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`71bb630`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `G-01` | 全局 17 类多实体搜索索引；原需求 G | 17 域统一聚合 + 31 深层设置路由 + 24 系统动作 | `CommandPaletteModels/Index.kt` 已推 | Card D 挂载数据源 + L05 测试；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P1 |
| `G-02` | 中英文、别名、拼音/首字母、模糊与 MRU/频次排序；原需求 G | 双语别名 + 编辑距离 + 账号隔离使用记录 | `CommandPaletteSearchEngine` 已推 | Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P1 |
| `G-03` | 意图聚合路由与直接执行（搜“模型”/“导出”）；原需求 G | 搜“模型”7 项、搜“导出”5 项 + 安全确认门控 | 已通过专项单测（`CommandPaletteTest` 8/8 PASS） | Card D 路由绑定；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P1 |
| `G-04` | 原生多入口唤起（下拉/长按/顶部/Shortcut/Ctrl+K）；原需求 G、U | 触摸与外接键盘快捷键统一入口 | `CommandPaletteSheet` + `5bc1e04` `ExternalKeyboardShortcuts` 已推 | Card D 挂载顶栏/抽屉/快捷键；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |

### H. 错误恢复与任务连续性（`H-01`..`H-04`，已推 `71bb630`，`ErrorRecoveryTest` 16/16 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`71bb630`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `H-01` | 15 类精细错误分类与脱敏归因；关联 `R10, U21` | 15 域分类 + 全格式密钥脱敏摘要 | `ErrorRecoveryTaxonomy.kt` 已推 | Card D 接聊天错误流；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-02` | 上下文恢复动作（禁盲目重试与返回自动重发）；关联 `R02, R06, R16` | 按类别合法恢复按钮 + `autoResendOnScreenReturn=false` | `ErrorRecoveryCard.kt` 已推 | Card D 接 `ErrorRecoveryHost`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-03` | 可信恢复时间倒计时与单次定时自动重试；原需求 H | `resets_at`/HTTP `Retry-After` → 本地时间+倒计时+随时取消 | `RetryAfterScheduler.kt` 已推 | Card D 接线 + 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `H-04` | 延迟重试跨生命周期治理（WorkManager + 幂等防重）；关联 `R02, R04, U03` | WorkManager 2.12 + `.commit()` 200 墓碑 + 6 场景失效防护 | `RetryAfterScheduler.kt`（TOCTOU+重启恢复全过）已推 | Card D 接线 + 杀进程实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |

### I. Agent 与多代理管理（`I-01`..`I-06`，已推 `00d5ad4`，`AgentDistributionTest` 7/7 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`00d5ad4`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `I-01` | Agent 全量 CRUD 与基础外观；原需求 I | `/api/profiles/*` 改名/删除/`SOUL.md`/隐藏/排序/配色 + CAS 回滚 | `BotProfileClient`/`AgentDistributionClient`/`BotManagementScreen` 已推 | Card D 挂载入口 + L06 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `I-02` | Agent 独立作用域配置；关联 `R17, R24` | 显式 `profile` 隔离配置不打断当前流 | `00d5ad4` + `ea81165` 已推 | Card D 接线 + 并行实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `I-03` | 多 Agent 并行会话、工作组、项目共享与并行工作区；关联 `U12` | `groups.*` + `projects.*` | 现有核心在 + 持续回归 | L06 原版联调 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `I-04` | 子代理监控、干预、停止与结果汇总；原需求 I | `subagent.{steer,interrupt,tail}` + `process.{list,stop,kill}` | `SubagentRosterViews.kt` 已推 `00d5ad4` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `I-05` | 官方 Agent 分发格式完整导入导出（`.tar.gz` + `distribution.yaml`）；原需求 I | 64 MiB 防炸弹、密钥强制脱敏、个人记忆默认不勾、SAF 导出保存、导入后核验 | `AgentDistributionClient`/`Screen` 已推 `00d5ad4` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `I-06` | 长按 Agent 头像快捷面板；原需求 I | 8 项直达快捷动作 | `AgentQuickPanelSheet.kt` 已推 `00d5ad4` | Card D 挂载各处头像长按；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |

### J. 指挥中心与统一收件箱（`J-01`..`J-04`，已推 `00d5ad4`+`8ba1740`+`e818c5e`，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状 | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `J-01` | 跨服务器/Agent/会话多代理指挥中心；关联 `R20` | 跨服聚合阶段/子代理/后台进程/审批/澄清/失败/投递异常 + 直达控制 | **`00d5ad4`（`CommandCenterScreen` 4/4 PASS）+ `8ba1740`（解封 Kanban/Routines）已推** | Card D 挂载至工作空间；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `J-02` | 统一收件箱全类型聚合（含 `ApprovalCard` `always`/原因/沙箱）；关联 `R14, R20` | 6+ 类事项统一聚合与审批完整字段 | **`00d5ad4` + `8ba1740`（`ApprovalCard`）已推** | Card D 接 `ChatPromptDock` 拒绝原因与收件箱入口；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `J-03` | 收件箱已读/撤销/过期/跨端同步与防重；关联 `R14, R20` | `inbox.read` + Relay 单机认领 | 已接线运行 | 双机回归实测（L05/L09） | `已推待实测` / `已实现但仍待验证` / P1 |
| `J-04` | 全局运行状态胶囊与系统持续通知协作；原需求 J、V.1 | 跨页胶囊 + `GET /v1/activity` + API 34 持续通知 / API 36.1 `ProgressStyle` | `GlobalRunCapsule`（`6242ffd`）+ Relay `/activity`（L06 PASS）已生效；`AgentProgressNotification` Lint 已修（`#287`） | **Card D Part 2**：将 `AgentProgressNotification` 发布器接入运行态（实码调用点=0）；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |

### K. 文件与成果（`K-01`..`K-05`，已推 `5bc1e04`，`WorkspaceFileTest` 7/7 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`5bc1e04`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `K-01` | 本地/远端/项目/工作目录全文件操作；原需求 K | `/api/files/*` + `/api/fs/*` 搜/传/下/改/建目录/重命名/多选删 + 源实例路由 | `WorkspaceFileClient/BrowserScreen` + `ProjectFiles` + `LibraryArtifactIndex` 解封已推 `5bc1e04` | Card D 挂载 + 删 `LibraryArtifactsScreen.kt:71` 拦截正则；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `K-02` | Artifact 自动发现、对话内预览卡、关闭记忆与新写入重弹；原需求 K | `(sessionId, slug)` 修订号追踪、关闭持久、新写入重弹 | `ArtifactDiscoveryTracker.kt` 已推 `5bc1e04` | Card D 接入聊天流卡片；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `K-03` | Artifact 历史版本能力；原需求 K | 单会话<=24 成果、每成果<=20 版本历史与还原 | `ArtifactDiscoveryTracker` + `ArtifactVersionHistoryDialog` 已推 `5bc1e04` | Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |
| `K-04` | Markdown 导出 Word/PDF 与多格式/HTML 报告处理；关联 `R22, U10` | `export-report/preflight` + `export-report` + 超限原件直下 | `WorkspaceFileClient` + `ReportExports` 已推 `5bc1e04` | 目标包直连隔离原版实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `K-05` | 保存与找回原件、指令带文件与异常恢复；关联 `R22, U14` | 流式保存（无 256 MiB 上限）、同份去重、同名异件 | `ManagedSave` 已接线 | 目标包直连隔离原版校验字节与异常 | `已推待实测` / `已实现但仍待验证` / P1 |

### L. 网页预览与实时元素批注（`L-01`..`L-05`，`L-01..04` 已推 `a1b84a1`，16/16 PASS）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`a1b84a1`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `L-01` | 原生集成网页预览（多文件 HTML/CSS/JS/图、多标签、隐藏 vs 关闭、站点权限、会话关联）；原需求 L | `LocalProjectOrigin` 并发回环源 + `WebPreviewTabManager` + `SitePermissionPolicy` | `EmbeddedBrowser`/`MessageBrowser`/`WebPreviewTabs`（6/6 PASS）已推 | Card D 挂载 `LocalWebPreviewHost` + GeckoView 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `L-02` | Desktop Comment Mode 实时元素点选与区域框选；原需求 L | GeckoView WebExtension 点选/框选/缩放/父元素扩展/删号不重编/会话隔离 | `WebCommentMode/Bridge/Overlay` + `web-comment-ext`（10/10 PASS）已推 | Card D 挂载 + 设备实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `L-03` | 批注结构化上下文采集与隐私脱敏；原需求 L | 裁图 PNG + CSS Selector + DOM + 600 字 HTML + 27 Computed Styles + 嵌套 `data-secret`/密码脱敏 | `WebCommentRedactor` + `WebCommentPackager` 已推 | Card D 挂载 + 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `L-04` | 批注暂存、统一审核发送与修改后迭代刷新；原需求 L | `autoSent=false` 一次审阅发 + 保滚动位刷新 | `WebCommentComposerPorts` 已推 | Card D 接聊天草稿移交 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `L-05` | 多文件网页批注迭代端到端验收；原需求 L | 独立 CSS/JS/图片页批注标题/卡片/图标→真实模型改码→验证渲染变化→再批注迭代 | **L05 真 Android 14 模拟器 + 真 GeckoView 162 实跑 1/1 PASS（`3983fcd`, `15.1s`, `#401/#402`）**：验证多文件 HTML/CSS/JS/SVG 加载、编号 `#1/#2/#3→删#2→#4/#5`、密码 `[redacted]` 0 泄漏、27 CSS、区域分组、`autoSent==false` 草稿交接与磁盘改码热重载 | **严格分层**：L05 设备热重载闭环已通过（模拟磁盘改码）；真实 LLM 自主定位并改码闭环仍待 L07 真模型验收 | `L05真机已过/待L07真模型` / `部分实现` / P1 |

### M. Skills、MCP、插件与能力中心（`M-01`..`M-05`，已推 `ea81165`+`3f6ab8d`，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`ea81165`/`3f6ab8d`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `M-01` | 能力中心统一发现入口（保留 9 类真实机制）；原需求 M | 4 标签统一入口，各机制发现/配置/授权独立 | `BotCapabilitiesScreen` 重构已推 `ea81165` | Card D 注入远端管理客户端 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `M-02` | Skills 全生命周期管理（含 Hub 与写审批）；原需求 M | `/api/skills/*` CRUD/内容/锁/开关/Hub/审批 | `CapabilityManagementClient`（4/4 PASS）已推 `ea81165` | Card D 接线 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `M-03` | MCP Servers 与 Tools/Toolsets 完整管理；原需求 M | `/api/mcp/servers/*` CRUD/test/OAuth/include-exclude/catalog + `/api/tools/toolsets/*` | `CapabilityManagementClient` + `BotCapabilitiesScreen` 已推 `ea81165` | Card D 接线 + 隔离 MCP 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `M-04` | Plugins、Hosted Connectors 与服务端工具后端依赖安装；原需求 M | `/api/dashboard/[agent-]plugins/*` + `connectors.*`（12 RPC，须带 `owner:{"type":"account"}`）+ `post-setup` | `PluginCenterScreen`(`ea81165`) + `HostedConnectorsScreen`(`3f6ab8d`) 已推；L06 检出 `CapabilityManagementClient:1639` 缺 `owner`（`DISC-20`） | 修 `DISC-20`（`#238`）+ Card D 挂载 + L06 复测 | `L06 R2清零待机测` / `已实现但仍待验证` / P2 |
| `M-05` | Skill Curator 完整操作；原需求 M | `GET /api/curator`、`PUT .../paused`、`POST .../run`、归档恢复 | `SkillCuratorSheet.kt` 已推 `ea81165` | Card D 挂载 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |

### N. 记忆、用户画像与 Star Map（`N-01`..`N-05`，已推 `ea81165`，10/10 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`ea81165`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `N-01` | `MEMORY.md` 与 `USER.md` 大小展示、查看、编辑与高影响重置；原需求 N | `GET /api/memory`、`learning/node`、指纹防错删、`POST /api/memory/reset` | `MemoryEditorClient/Screen`（5/5 PASS）已推 | Card D 挂载 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `N-02` | 内置记忆层开关、`write_approval` 审阅与 Agent 独立管理；原需求 N | 分层开关 + 待审批写入审阅 | `MemoryEditorScreen` 已推 | Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `N-03` | 外部 Memory Provider 选择、配置与就绪状态；原需求 N | `PUT /api/memory/provider`、`providers/{name}/{config,setup}` | `MemoryEditorClient/Screen` 已推 | Card D 挂载 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `N-04` | Memory Graph / Star Map / `/journey` 完整交互；原需求 N | `GET /api/learning/graph`、节点编删、缩放拖拽星图、时间轴筛选搜索 | `StarMapModels/Screen`（5/5 PASS）已推 | Card D 挂载 + L05 设备测试（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P1 |
| `N-05` | 成长回放、关联会话跳转、记忆纠错与 HML v3 纯布局分享；原需求 N | HML v3 比特兼容编解码（零个人记忆原文泄漏） | `StarMapShareCodec.kt` + 隐私防泄漏单测已推 | Card D 挂载（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P2 |

### O. 定时任务与自动化（`O-01`..`O-04`，已推 `8ba1740`+`5bc1e04`）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`8ba1740`/`5bc1e04`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `O-01` | Routines / Cron 全量 26 字段 CRUD 与调度参数；关联 `U09` | 移除 `allowItemWrites=false` + 全部 26 字段 + `blueprints/instantiate` | `8ba1740` 已推（`ScheduledTaskFullParityTest` 7/7 + `PausedCron*` 23/23 PASS） | Card D 核清 `MainActivity` 全部入口 + L06 实测 | `已接线待实测` / `已实现但仍待验证` / P0 |
| `O-02` | 暂停创建与安全确认启用流程；关联 `U09` | 暂停草稿确认启用 + 8 类边界防重 | `8ba1740` 已推（23/23 单测 PASS） | 关调度隔离原版 8 类边界实测 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `O-03` | 多 Agent 定时任务聚合、搜索、按原归属操作与状态分类；原需求 O | 切换当前 Agent 仍按原所有者执行 | 已接线 + `8ba1740` 校验归属隔离 | L06 多 Agent 实测 | `已推待实测` / `已实现但仍待验证` / P1 |
| `O-04` | 运行历史、收件箱联动、Webhook 自动化与稳定性；原需求 O | `runs`/`notepad`/`incidents` + `/api/webhooks/*`（`subscriptions` 与 `prompt`/`secret`/`signature`） | `8ba1740`+`5bc1e04` 已推；L06 检出 Webhooks 字段偏差（`DISC-17`） | 修 `DISC-17`（`#236`）+ Card D 挂载 + L06 复测 | `L06 R2清零待机测` / `已实现但仍待验证` / P2 |

### P. 消息渠道与第三方服务（`P-01`..`P-11`，已推 `00d5ad4`+`5bc1e04`，10/10 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 上游契约与 `00d5ad4` / `5bc1e04` 主线现状 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- |
| `P-01` | 消息渠道统一生命周期框架；原需求 P | `MessagingChannelsClient/Screen`（`/platforms` CRUD/test/catalog/relay/pairing，5/5 PASS）已推 `00d5ad4`，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `P-02` | 主流渠道主动配置向导；原需求 P | 零手改配置向导已推 `00d5ad4`，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `P-03` | Telegram 与 Telegram Quick Setup；原需求 P | `TelegramQuickSetupSheet` + 纯 Kotlin ISO 18004 `QrCodeEncoder` + Deep Link + 2s 轮询 + 取消清理已推 `00d5ad4` | `已接线待实测` / `已实现但仍待验证` / P1 |
| `P-04` | Discord 渠道接入（内置 T1）；原需求 P | 内置向导与测试消息已推 `00d5ad4`，待 Card D 挂载与测试 Bot 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-05` | Slack 渠道接入（内置 T1）；原需求 P | 内置向导与测试消息已推 `00d5ad4`，待 Card D 挂载与测试 Workspace 实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-06` | WhatsApp 渠道与 QR Onboarding（内置 T1）；原需求 P | 4 端点 QR 向导已推 `00d5ad4`，待 Card D 挂载与实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-07` | 飞书（Feishu/Lark，Catalog）；原需求 P | `/api/messaging/catalog/{name}/install` + 配置已推 `00d5ad4`，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-08` | 微信（`weixin` iLink QR + `wecom`，Catalog）；原需求 P | Catalog 安装 + 配置已推 `00d5ad4`，待 Card D 挂载与实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-09` | 邮件（Email，内置 T1）；原需求 P | 邮件向导已推 `00d5ad4`，待 Card D 挂载与实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `P-10` | Webhook 入站/出站管理；原需求 P、O、S | `/api/webhooks/*` + `coalesce` + 签名校验已推 **`5bc1e04`**（5/5 PASS），待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P1 |
| `P-11` | 其他 15 内置 + 110+ Catalog 渠道；原需求 P | 动态 Schema 表单与 Catalog 安装已推 `00d5ad4`，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |

### Q. Git、代码审查与工作树（`Q-01`..`Q-05`，已推 `2bdbc39`，`GitClientTest` 5/5 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约（22 个 `/api/git/*`） | 主线现状（`2bdbc39`） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `Q-01` | 仓库发现、分支切换与状态；原需求 Q | `GitClient`（22 `/api/git/{op}` + `git-root`/`default-cwd`）+ `GitReviewScreen`（5/5 PASS） | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `Q-02` | Diff 与竖屏「本轮改了什么」审查视图；原需求 Q | 底层 `UnifiedDiffEngine` + `GitReviewScreen` Last Turn Diff | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `Q-03` | Git 写操作（Stage/Unstage/撤销/Commit/Push/PR）；原需求 Q | `GitClient` 全写操作 + `NativeWriteGuard`/`OneShotRequestBody` | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `Q-04` | Git Worktree 全量管理；原需求 Q | 只读 + `add`/`remove`（含 HTTP 507 低盘保留参数重确认） | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `Q-05` | 隔离测试仓库验收守则；原需求 Q | 严禁碰用户在用工作树；验收时建临时隔离库跑完即清 | **L06 隔离合成 Git 库直连未打补丁原版 Hermes `v1.0.8` 31/31 全通（`#381`）且零残留清场** + **`7abf09f`** 补齐 HTTP 507 `need_bytes`（`GitClientTest` 5/5 PASS）；远端 GitHub `push`/`create-pr` 与真实满盘 507 仍待独立外部仓库验收 | `L06 31/31已过待远端` / `已实现但仍待验证` / P1 |

### R. 内置终端（`R-01`..`R-04`，已推 `2bdbc39`，`TerminalClientTest` 5/5 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`2bdbc39`） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `R-01` | 多连接模式终端通道（`WS /api/pty`/`/console`/`/host-terminal`）；原需求 R | `TerminalClient.kt`（`connectGeneration` 围栏、`onClosing` 单次保护、`ticketHttp` 64 KiB 上限） | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `R-02` | 多终端会话、持久重附与远端 CWD；原需求 R | `TerminalScreen.kt` + `SharedPrefsTerminalSessionStore` + OSC 7 CWD | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `R-03` | 移动端终端渲染与扩展键盘；原需求 R | `AnsiTerminalBuffer`（16/256/24-bit）+ 扩展键栏 + `stepTerminalHistory` | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `R-04` | 终端与 Agent 协作（选中输出交 Agent）；原需求 R | 选区填回草稿（不盲发）+ 关联会话 | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |

### S. 系统管理与诊断（`S-01`..`S-05`，已推 `2bdbc39`，`SystemOpsTest` 5/5 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`2bdbc39`） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `S-01` | System Status 总览与服务控制（Restart Hermes 等）；原需求 S | `AboutHermes` 基线 + `SystemOpsClient`/`SystemDiagnosticsScreen` 启停重启与恢复轮询 | **`2bdbc39` 已推**，待 Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `S-02` | Troubleshooting（Run Doctor / Security Audit 等）；原需求 S | `SystemOpsClient` Doctor & Security Audit + 动作状态轮询 | **`2bdbc39` 已推**，待 Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `S-03` | Create Backup 与官方恢复（含 `keep_host`）；原需求 S | ZIP `PK` 校验、`import`/`import-upload`（`OneShotMultipartBody`、`keepHost`） | **`2bdbc39` 已推**，待 Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |
| `S-04` | 多源日志查看（8 官方日志 + Android 本地）与 AI 辅助分析；原需求 S | `LogsViewerScreen`（8 服务端日志 + 本地环缓、级别/检索、脱敏导出与交 Agent） | **`2bdbc39` 已推**，待 Card D 挂载；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `S-05` | Debug Share 隐私合规分享（fail-closed 4 项知情同意 + 6h 删）；原需求 S | `DebugShareInformedConsentDialog` + 本地 fail-closed 脱敏 + 512 KB/文件上限 | **`2bdbc39` 已推**，待 Card D 挂载 | `已接线待实测` / `已实现但仍待验证` / P2 |

### T. 用量、统计与成本（`T-01`..`T-03`，已推 `8ba1740`+`2bdbc39`，`AnalyticsEnhancedTest` 3/3 PASS，已在 `6242ffd` 接线）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`2bdbc39`） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `T-01` | Token 与费用统计总览（输入/输出/缓存/估算 vs 结算/null 非零）；原需求 T | Wave2 解封（`8ba1740`）+ `fetchEnhancedAnalytics`/`projectEnhancedAnalytics`（`2bdbc39`） | **`2bdbc39` 已推**，待 Card D 接主入口；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `T-02` | 多维分析与趋势（Agent/提供商/工具/生成速度）；原需求 T | 缓存命中率、推理 Token、多维分组、`tok/s` 与上下文占用（`2bdbc39`） | **`2bdbc39` 已推**，待 Card D 接主入口；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |
| `T-03` | 聊天状态栏自定义指标（选择/排序/显隐）；原需求 T | `ChatStatusBarConfigStore` + `AnalyticsScreen` 配置器（空态可达） | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `Round2已闭环待实测` / `已实现但仍待验证` / P2 |

### U. 语音、系统集成与快速输入（`U-01`..`U-06`，已推 `5bc1e04`+`e818c5e`，19/19 PASS）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`5bc1e04`/`e818c5e`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `U-01` | 语音输入/朗读、全双工 Live Voice（6 模式）、打断与直达 `TTS_SETTINGS`；关联 `R26` | `/api/audio/{tts,stt}-lease`（`lease`+`active`）、`voice-live/{status,session,release}`（`engine`/`release_id`/`selected`） | `LiveVoiceClient/CallScreen`+`SystemPermissionRouter` 已推；L06 检出 3 处线协议偏差（`DISC-19`） | 修 `DISC-19`（`#236`）+ Card D 挂载 + L06 复测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `U-02` | 桌面快捷方式、小组件与快捷设置磁贴；原需求 U | `ShortcutManager` + `TileService`（API 34 `PendingIntent`） | `SystemIntegrationShortcuts` + `HermesQuickTileService`（7/7 PASS）已推 `5bc1e04` | Card B 注册 Manifest + Card D 同步账号态 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `U-03` | 系统分享、选文（`PROCESS_TEXT`）、数字助理（`ASSIST`）与 `hermes://` 深链接；关联 `R25` | 失败关闭账号校验 + 安装/蓝图显式确认 | `ProcessTextActivity` + `HermesDeepLinks` 已推 `5bc1e04` | Card B 注册 Manifest + Card D 派发 Intent；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `U-04` | 通知快捷回复、会话气泡与可选悬浮 Quick Entry/HUD；关联 `R04/05/12/26` | 持久化 `QuickReplyNonceStore` + pre-send TOCTOU 复验 | `NotificationQuickReplyReceiver` 已推 `5bc1e04` | Card B 注册 Manifest + Card D 接入；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `U-05` | 外接键盘快捷键、分屏、多窗口、平板与折叠屏；原需求 U、五 | 完整快捷键注册表（保护多行 Enter） | `ExternalKeyboardShortcuts.kt` 已推 `5bc1e04` | Card D 挂至根容器 + 折叠屏实测 | `已接线待实测` / `已实现但仍待验证` / P2 |
| `U-06` | 桌面行为移动等价（区分手机保活 vs 远端宿主机防休眠）；原需求 U | 多任务 `activeRunIds` 计数的手机 WakeLock + 独立远端宿主机防休眠 | `KeepAwakeController`（`e818c5e`）+ `WAKE_LOCK` Manifest（`a969c57`）已推 | **Card D Part 2**：将 `KeepAwakeController` 接入活动回合生命周期（实码调用点=0）；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P3 |

### V. Hermes Mobile App Connector 完整接入（`V1`..`V4`）

#### V.1 上游能力、协议与设备工具子矩阵（`V1-01`..`V1-11`，全部核心执行器/协议/节假日/后台服务已推 `937b9be`+`cd917c4`+`5bc1e04`，已在 `a969c57` 接线）

| 编号 | 身份与来源 | 实际契约（v2.0.4 `104633df`） | 主线现状（`937b9be`/`cd917c4`/`5bc1e04`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `V1-01` | Connector `2.0.4` 协议、队列、租约、幂等与防 scope 抖动；关联 `U17` | `protocol_version == 2`、`registerDeviceIfChanged`、`403`≠`401`、128KB/35s lease | **`937b9be` 已推 `MobileConnectorProtocolV2.kt`**（8/8 PASS） | Card B 接入 `MobileConnectorClient.kt` + L06 联调；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-02` | 设备工具 — 日历（`CalendarContract` 全 CRUD + 提醒 + RRULE）；关联 `U17` | 全读详情/增改删/UTC 全天/RFC 2445/空档冲突（v2.0.4 上游缺口见 `DISC-08`） | **`937b9be` 已推 `MobileCalendarExecutor.kt`**（PASS） | Card B 接线 + 真实日历 L05/L07 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-03` | 设备工具 — 联系人（`ContactsContract` 范围检索）；关联 `U20` | `scope.contact_fields` 防隐私探针 + SQL `LIKE` 转义 + limit 1..10 | **`937b9be` 已推 `MobileContactsExecutor.kt`**（PASS） | Card B 加 `READ_CONTACTS` + 接线；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-04` | 设备工具 — 位置（`location.current`）；原需求 V.1、V.4 | 按 V.2 授权策略免强制 2 步弹窗 + 精度范围控制 | `8e234f8` 已解除强制确认 + 错误清理句柄 | Card B/D 接线 + 真机实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-05` | 设备工具 — 提醒事项、闹钟与 6 地区法定节假日+ICS 引擎；关联 `U17` | 全 4 op + 过滤分页 + 本地删/重复 + CN/US/JP/UK/DE/SG 节假日/调休 + 重启恢复 | **`937b9be`（`MobileReminders*`+`RegionalHolidayCalendar` 10/10 PASS）+ `5bc1e04`（`MobileRemindersBootReceiver`）已推** | Card B 注册 `BOOT_COMPLETED` + 接线；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-06` | 设备工具 — 健康与运动（Health Connect 34 读 + 12 写）；关联 `U20` | Health Connect 1.1.0，无数据返 `null`，`stand_minutes` 返 `unavailable`（`DISC-09`） | **`937b9be` 已推 `MobileHealthConnectExecutor.kt`**（PASS） | Card B 加 Health Connect Manifest 权限与入口 + 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-07` | 设备工具 — 远端文件与屏幕控制（Core WS `device.*`）；关联 `R04` | 多目录 + All-Files 范围 + 无硬上限 + 自主租约 | `937b9be` + `8e234f8` 已推 | Card B 接线 + 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-08` | 设备工具 — 上游 16+6 全量工具覆盖核验；原需求 V.1 | 16 连接器工具 + 6 Core `user_device` 工具全部映射到实现 | 全部执行器已推 `origin/main` | 待 Card B 接线完成与全工具原版联调；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `V1-09` | 设备配对、登记、解绑与动态权限/工具刷新；关联 `U16, U17` | `PUT /devices/{id}` + `GET/POST/DELETE /pair` + 持久注册免冷等 | **`937b9be` 已推** | Card B 接入 `MobileConnectorClient` / `MobileActionChat`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-10` | 后台接收、E2E 加密推送、FCM Wake、Live Activity 与跨端同步；关联 `R14, U16` | Relay `/activity`+`/wake` + `dataSync` FGS + WorkManager 2.12 同步 | **`8ba1740` + `cd917c4`（`MobileConnectorBackgroundService`/`WakeReceiver`/`RelayWorkManagerSync` 7/7 PASS）已推** | Card B 注册 Manifest + 接 `RelayJobs`/`RelayFirebaseClient`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V1-11` | 复杂生命周期与异常恢复（离开/锁屏/回收/重启/断网/强停）；关联 `R04, U16, U20` | 按 `allowBackground`/`allowScreenLocked` 决定行为，持久化墓碑与重启闹钟恢复 | **`cd917c4` + `8e234f8` + `5bc1e04` 已推** | Card B 改造 `PhoneLock`/`MobileActionChat`/`MobileSharingPanel`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |

#### V.2 授权与自主执行（`V2-01`..`V2-05`，已推 `8e234f8`，`MobileGrantPolicyTest` 17/17 PASS）

| 编号 | 身份与来源 | 实际契约 | 主线现状（`8e234f8`） | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `V2-01` | 11 维正交授权数据模型；关联 `R02/04/27`, `U20` | 全 11 维策略引擎 + 分能力撤权代际 + 48h 持久墓碑 + 幂等旧数据迁移 | `MobileGrantPolicy/Store.kt` 已推 | Card B/D 接线 + L05 测试；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `V2-02` | 全 5 档有效期与自动执行策略（含显式自动删除）；关联 `R27, U17` | 5 档有效期 + `AUTO_IN_SCOPE`/`ALWAYS_ASK` + 全 34+12 健康指标 UI | `MobileGrantPolicyViews.kt` + `MobileActionWindow.kt` 已推 | Card D 挂载设置页；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `V2-03` | 充分授权下自主连续执行（0 次额外确认目标）；关联 `U17` | 17 步任务（10 查 5 改 2 复查）0 确认弹窗实测通过 | `MobileActionFlow`/`MobileRequestProcessor`/`PhonePermissions` + `V4AutonomousAcceptanceTest` 已推 | Card B/D 接线 + 真实模型 L07 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V2-04` | 聊天内按需授权、实时执行账本与即时撤权；关联 `R02/04/27` | 实时执行横幅、账本、急停、撤权即停、复权零补发 | `MobileLiveExecutionBanner` + `MobileExecutionLedgerSection` 已推 | Card D 挂载聊天页；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V2-05` | 如实工具登记与保留 Hermes 原生自主规划；原需求 V.2、六 | `ConnectorWireRegistration` 防 scope 抖动 + `boot.py` 恢复 `tool_search` | `8e234f8` + `4c3d72d` 已推 | Card B 接线 + 真实模型 L07 实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |

#### V.3 文件访问与共享（`V3-01`..`V3-04`，已推 `937b9be`+`e818c5e`）

| 编号 | 身份与来源 | 实际契约 | 主线现状 | 剩余缺口 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `V3-01` | 三档文件访问范围（不允许 / 多 SAF 文件夹 / 所有文件访问）；关联 `R04` | 三档互斥 + Bot 级读写细化 + 撤权释放 URI | `MobileStorageAccess`（`937b9be`）+ `MANAGE_EXTERNAL_STORAGE`（`a969c57`）已推 | **Card D Part 2**：在共享设置接入三档选择器（`StorageAccessTier` 实码调用点=0）；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `V3-02` | 全应用系统授权页直达与返回自动检测；原需求 V.3 | 10 类系统直达目标（含 `TTS_SETTINGS`/`AllFiles`/Health Connect）+ `ON_RESUME` 自动复查 | **`e818c5e` 已推 `SystemPermissionRouter.kt`**（8/8 PASS） | Card D 接 `ListeningViews.kt:183` 及各设置入口；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）**（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `V3-03` | 多持久化 URI 目录管理与根目录边界；原需求 V.3 | 多 SAF 目录、降级释放写权、单独移除不扩大他目录 | `MultiFolderStorageManager` 已推 `937b9be` | **Card D Part 2**：接入多目录管理 UI（实码调用点=0）+ 设备实测；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `V3-04` | 文件写入单件限制复查、原子性与异常恢复；关联 `R04` | 解除 6 MiB/单文件客户端硬上限，保留改名中断恢复 | `937b9be` + `8e234f8` + **`a30adc7`**（`folder.py`）已推；双架构载荷已离线重建 PASS（`#235`） | 改名中断冷开真机实测 | `已接线待实测` / `已实现但仍待验证` / P1 |

#### V.4 最低真实自然语言验收集（`V4-01`..`V4-07`）

> 自动化多步集成套件 `V4AutonomousAcceptanceTest.kt` 已在 **`8e234f8`** 通过 **8/8 PASS**（调用真实 `MobileGrantPolicyEngine` + 全部 5 类原生执行器，验证 17 步 0 弹窗、国庆周一跳节假日、Health Connect 34 指标、中途撤权与 §6 提示词净度）。按任务书第十一、十二章，**严禁用 JVM 套件替代真实模型与真实设备终态验收**，故 7 项维持 **`尚未实现`** 直至 L06/L07/L09 实测全部闭环。

| 编号 | 原始自然语言场景 | 前置能力状态 | 预期终态与协议备注 | L03/L04 套件 | L07 真实模型 / L09 真机 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `V4-01` | 明天下午找连续 2 小时空档安排学习并提前 15 分钟提醒 | 模块均已推(`937b9be`/`8e234f8`) | 真实写入 2h 学习 + 15m 提醒（v2.0.4 缺日历 `alarms` 见 `DISC-08`） | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-02` | 找出下周“项目 A”日程整理冲突并移至空闲时间 | 模块均已推(`937b9be`/`8e234f8`) | 多查筛选仅移可调日程（v2.0.4 缺 `calendar.update` 见 `DISC-08`） | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-03` | 查联系人联系方式并结合日程安排合适见面时间 | 模块均已推(`937b9be`/`8e234f8`) | 原版 v2.0.4 全原生支持 | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-04` | 结合当前位置、当天日程与待办制定行动计划 | 模块均已推(`937b9be`/`8e234f8`) | 原版 v2.0.4 全原生支持 | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-05` | 每周一上午 9 点提醒提交周报，节假日除外 | 模块+6 地区节假日+ICS 已推(`937b9be`) | 验证跳过法定节假日（`DISC-08` 协同 Cron+节假日源） | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-06` | 查近一周健康运动记录、分析变化并排下周运动计划 | Health Connect 34 指标已推(`937b9be`) | 原版 v2.0.4 全原生支持（`stand_minutes` 见 `DISC-09`） | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |
| `V4-07` | 压力场景：重排下周避开会议每日留 2 小时学习（自由多次调用，0 次额外交互目标） | 模块均已推(`937b9be`/`8e234f8`/`cd917c4`) | 17 步 0 额外交互（JVM 已验，待真实模型+真机闭环） | `PASS`(`8e234f8`) | `UNV` | `待L07/L09实测` / `尚未实现` / P0 |

### W. 外观、主题与个性化（`W-01` 至 `W-04`，以[设计系统 D-05](design-system/01-foundations.md) 为准）

| 编号 | 需求 | 主线实现 | 核查范围 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `W-01` | 最终内置主题为窗光（默认）、Hermes 暖纸、森林随色、跟随壁纸。支持 8 种强调色、自定义颜色与 OKLCH 润色，关联 `R18` | `HermesTheme.kt`、`ThemeSkin.kt`、`ThemeGalleryScreen.kt` | `ThemeLibraryTest` 核对亮暗色、深色基底与动态取色。设备上核对预览与系统栏 | `已实现但仍待验证` / P2 |
| `W-02` | 字体、字号、密度、气泡、壁纸与减少动态效果 | `ProfileSettingsAppearance.kt`、`ThemeWallpaper.kt`、`ReadingWallpaper.kt` 共用主题规格和区域开关 | `ReadingWallpaperTest` 与 `DesignIntegrationDeviceTest` 覆盖裁剪、显示区域与页面布局。真机复核 GPU 模糊与省电模式 | `已实现但仍待验证` / P2 |
| `W-03` | 唯一格式为 `hermes-compose-theme-pack`（`specVersion = 1`）。不读取或迁移旧主题数据，仅有旧数据时使用默认主题 | `ThemePack.kt`、`AppearancePreferences.kt` 统一保存与分享。安装按内容去重，壁纸须主动选择附带 | `ThemeLibraryTest` 与 `ThemeArchiveDeviceTest` 核对拒绝无效文件、保存失败回滚、重启、同基底多包及图片保留 | `已实现但仍待验证` / P2 |
| `W-04` | VS Code Marketplace 主题发现、JSON、JSONC、VSIX 和原生 42 键 YAML 皮肤导入 | `VsCodeThemeImporter.kt` 与 `ThemeSkin.kt` 将颜色转换为新规格，保留单侧明暗模式。只读取声明式内容 | `VsCodeThemeImporterTest` 和 `ParityRouteHandlersTest` 覆盖本地样例，真实 Marketplace 服务另行验证 | `已实现但仍待验证` / P3 |

### X. 首次使用与功能发现（`X-01` 至 `X-03`）

原 `51862ce`、`6242ffd` 的六步引导与 `DISC-20` 协议修正保留为历史依据。设计分支曾将首启收敛为两步。首屏可直接连接，也可按需展开[入门指南并选择菜单布局](design-system/guidance.md#首次使用与快捷设置)。旧版测试结果不覆盖新入口。

| 编号 | 需求 | 当前实现 | 复核范围 | 状态与优先级 |
| --- | --- | --- | --- | --- |
| `X-01` | 首次连接、来源说明和进入对话 | `ProjectIntroduction.kt` 与 `MainActivity.kt` 保留本机与已有服务器入口、非官方说明和致谢。连接后进入可用对话，Bot、模型、外观和授权按需配置。入门指南与 `InterfacePreset.kt` 的快捷设置均可跳过，使用前不要求选择经验等级或授予手机能力。独立连接页的 `ConnectionGuide` 保留表单输入并重新隐藏登录密码 | `ProjectIntroductionDeviceTest`、`ActivationDeviceTest`、`SettingsPresetDeviceTest`。`cdd176a` 在 Android 14 模拟器通过 `ConnectionGuideDeviceTest` 3 项。本机连接用配置组件，服务器登录用模拟回执。另验实际鉴权、失败返回、升级、旧稿归属、外部分享、凭据保护和首次连接到首个任务 | `已实现但仍待验证` / P1 |
| `X-02` | 场景提示、关闭与重看 | `ChatGuidance.kt` 处理未读标记和会话活动手势。`OnboardingFlowScreen.kt` 的「重看操作提示」复用首屏入门内容。`MobileNavigation.kt` 让用户从子页返回原指南。示例仅在用户选择后写入打开指南时对应的空草稿 | `GuidanceDeviceTest`、`OnboardingTest`、`SettingsPresetDeviceTest`、`GuideVisitTest`。`cdd176a` 在 Android 14 模拟器通过 `GuideExampleDeviceTest` 8 项，覆盖同名助手、大字、展开后返回、独立重开和失权。另验完整弹窗的滚动位置、受阻判定、取消、系统读屏、减弱动效、真实服务换号与草稿保护。其他场景逐项登记 | `已实现但仍待验证` / P2 |
| `X-03` | 版本说明与提示偏好 | 在标准界面的「使用指南」主动查看版本说明或切换手势提示。`OnboardingStore.kt` 分开记录操作提示和已读版本 | 复验重开、升级、跨账号与多窗口。重看不清空已有进度，桌面端引导状态单独核对 | `已实现但仍待验证` / P3 |

---

## 5. 横向工程追踪矩阵

### 5.1 依赖升级与技术栈现代化（`H-TECH-01`..`H-TECH-04`）

| 编号 | 主题与来源 | 主线现状与提交（`3983fcd`） | 剩余下一步 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `H-TECH-01` | 依赖集中化、升级、新特性采纳与 CI；Ch.7 | **T0(`592a860`)+T1(`0954f09`/`f6c3881`)+T2(`8d46206` `Kotlin 2.5.0`+`ktlint-gradle 15.0.1`+`HostedConnectorsScreen` 真实未检返回值修复+许可/CSV 同步)+T5(`a969c57`)+T6(`d3efd6d`)+T7d(`6502fdf`)+多 ABI 更新器与 `proguard-rules.pro`(`0a8c8e5`) 全量已推** | 1,294/1,294 JVM + `:app:lintDebug` 0 错 + 模拟器 19/19 PASS；待物理真机 L09 验收（发布构建有意保持 `isMinifyEnabled = false`，`proguard-rules.pro` 留作按需使用） | `T0-T7d已推待真机` / `已实现但仍待验证` / P0 |
| `H-TECH-02` | Android 14（API 34+）唯一基线与 API <= 33 死代码清除；补充节 | **T0 全量 57 文件已推 `592a860`**（`@verifier-1` VERIFIED，`Api34BaselineTest` 4/4 + androidTest 编译 PASS） | ktlintCheck / lintDebug + API 34 模拟器回归 | `已推待实测` / `已实现但仍待验证` / P0 |
| `H-TECH-03` | Android 15 / 16 渐进增强与分阶段 `targetSdk 34→35→36`；补充节 | **`8d46206` 已完成 T4 推送（`#393`）**：`minSdk=34 / targetSdk=36`（暂缓 `37` 规避 `ACCESS_LOCAL_NETWORK` 阻断局域网 Hermes/Ollama）、`enableEdgeToEdge`、预测性返回 `enableOnBackInvokedCallback="true"`、API 35/36 `dataSync` FGS 6h `onTimeout` 与显式 `mediaPlayback` 类型；`targetSdk=36` 全仓 Lint 0 错 + ARM64 `verify_abi.py` 176/176 + API 34 模拟器 19/19 PASS | **未覆盖边界**：Android 15/16（API 35/36）设备/模拟器上的预测性返回手势与 6h FGS 超时运行态验证 | `T4已推待API35/36实测` / `已实现但仍待验证` / P1 |
| `H-TECH-04` | 本机运行时双架构载荷重建与校验；handoff、`local-gateway.md` | **`x86_64`（91.6 MB）+ `arm64-v8a`（89.1 MB）离线重建 PASS（`#235`）+ ARM64 Debug APK `verify_abi.py` `176/176` ELF 16 KiB 对齐 PASS（`#255`）** | 模拟器与 ARM64 真机启停及覆盖升级回归 | `ABI16K已过待机测` / `已实现但仍待验证` / P1 |

### 5.2 仓库历史与 PR 全量对账（`H-HIST-01`..`H-HIST-02`）

| 编号 | 主题与来源 | 实际核查结论（`#14`） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- |
| `H-HIST-01` | 全量远端分支/Tag/历史提交/PR 引入方式对账；补充节 | 全部 2 远端分支、1 PR（PR #1 `minSdk 26->34`）、21 Tag（至 `v1.0.8-47`）均 0 遗漏提交 | `已核待终审` / `已实现但仍待验证` / P0 |
| `H-HIST-02` | 历史有效遗漏差异整合；补充节 | 0 遗漏历史代码；历史引入的人为限制全部进入 `H-RESTR-01..18` 清除 | `已核待终审` / `已实现但仍待验证` / P1 |

### 5.3 第八章人为限制来源复查台账（`H-RESTR-01`..`H-RESTR-18`）

| 编号 | 核查限制项 | 限制来源 | `3983fcd` 消除进展与剩余工作 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- |
| `H-RESTR-01` | 5 分钟不可续授权窗口 | `R-SRC-7` | **`8e234f8` 已在 `MobileActionWindow.kt` 解除**（5 档含持续至撤销，17/17 PASS），待设备实测 | `已推待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-02` | 25s 确认 / 30s 回复窗口 | `R-SRC-2`+`7` | **`8e234f8` 已在 `MobileActionFlow`/`MobileRequestProcessor` 解除**（自主授权免 25s 阻断） | `已推待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-03` | 强制停留当前私聊 | `R-SRC-7`+`8` | `cd917c4` 后台服务已推；Card B（`#190`）正改造 `MobileActionChat`/`MobileSharingSession`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-04` | 离开页面/应用即停 | `R-SRC-7`+`8` | `cd917c4` 已推；Card B（`#190`）正改造 `MobileActionChat`/`MobileSharingPanel` `ON_PAUSE`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-05` | 锁屏撤销全部能力 | `R-SRC-7`（OS `1`） | `cd917c4`+`8e234f8` 已推；Card B（`#190`）正改造 `PhoneLock.kt` 尊重 `allowScreenLocked`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-06` | 每次操作均须确认 | `R-SRC-7` | **`8e234f8` 已在 4 核心文件全面解除**（17 步 0 弹窗通过 `V4AutonomousAcceptanceTest`） | `已推待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-07` | 手动等待 30s 工具缓存刷新 | `R-SRC-2`+`7`+`8` | `8e234f8` 已加 `persistentRegistration` 旁路；Card B（`#190`）正清客户端冷等路径；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-08` | 强制开新私聊会话 | `R-SRC-7`+`8` | Card B（`#190`）正移除 `MobileActionChat.kt` 强制新私聊死胡同；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `H-RESTR-09` | 固定调用次数/租约动作上限 | `R-SRC-2`+`7` | `8e234f8` 已解除 6 队列上限与多步调用限制；Card B 接线收口；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-10` | 固定读取量/返回长度上限 | `R-SRC-2`+`7`+`8` | `8e234f8`+`937b9be` 已解除日历 31d/50 段与分页硬限；`5bc1e04` 已放开文件浏览；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `H-RESTR-11` | 固定参数裁剪/子集限制 | `R-SRC-7`（另 `DISC-08`） | `937b9be`+`8e234f8` 已解除 5 字段/busy-only/空健康联系人裁剪；Card B 接 `MobileConnectorClient`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-12` | 固定目录范围/根目录限制 | `R-SRC-1`+`5`+`7` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-13` | 固定文件大小上限与单次单文件写 | `R-SRC-2`+`7`+`8` | `937b9be`+`8e234f8`+`5bc1e04` 已解除客户端硬限；`folder.py` 已推 `a30adc7`（58/58 Py PASS） | `已接线待实测` / `已实现但仍待验证` / P1 |
| `H-RESTR-14` | 禁止后台接收与执行 | `R-SRC-1`+`2`+`7`+`8` | `8ba1740`（`/wake`）+ `cd917c4`（FGS+WorkManager 2.12）已推；Card B（`#190`）接线中；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-15` | 多处只读 UI 墙（配对/文件/能力/云主机/子代理/Cron/死屏） | `R-SRC-7` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |
| `H-RESTR-16` | 重复登录 / 重复授权 / 手输中继码 | `R-SRC-7`+`8` | `8e234f8` 持续授权 + `937b9be` `POST /pair` 已推，待 Card B/D 接线；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P1 |
| `H-RESTR-17` | 手动进入多层系统设置 / 缺返回自动检测 | `R-SRC-1`+`7` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`）（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |
| `H-RESTR-18` | 审计新发现限制（版本白名单+`boot.py`+拦 `/api/files`+拦局域网 `http://`） | `R-SRC-7` | 4/4 核心已推（`4c3d72d`/`937b9be`/`5bc1e04`/`8ba1740`），待 Card B/D 接最后调用点；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `Round2已闭环待实测` / `已实现但仍待验证` / P0 |

### 5.4 第六章系统提示词与 Agent 自主性（`H-PROMPT-01`..`H-PROMPT-02`）

| 编号 | 主题与来源 | 实际契约与现状 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- |
| `H-PROMPT-01` | `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt` 预览与首轮发送一致性；Ch.6、`AGENTS.md` | **全部 50 个代码提交均 0 改动两文件、0 破坏 §6 净度**，`V4AutonomousAcceptanceTest` 已加防回归断言；待 L07 首轮真机抓包实测 | `已推待实测` / `已实现但仍待验证` / P0 |
| `H-PROMPT-02` | 全应用提示词与工具描述净度；Ch.6 | `boot.py`（`4c3d72d`）与 `folder.py:11-13`（`a30adc7`，58/58 Python PASS）均已合入 `origin/main` | `已推待原版联调` / `已实现但仍待验证` / P0 |

### 5.5 第五章移动端交互硬性要求与 R15 性能（`H-UX-01`..`H-UX-03`）

| 编号 | 主题与来源 | 实际契约与现状 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- |
| `H-UX-01` | 禁止一般内容常驻传统 Scrollbar；Ch.5 | 全部新页面均遵守无常驻滚动条规则；Card D 巡检存量页 | `Card D已接线` / `已实现但仍待验证` / P2 |
| `H-UX-02` | 竖屏单手重构与渐进式披露信息架构；Ch.5；关联 `R18` | 沿用 Card D（`#189`）的分组入口。`ChatOverflowMenu.kt`、`ParitySettingsHub.kt` 与 `InterfacePreset.kt` 共同呈现三档菜单。用 `ChatMenuPresetDeviceTest`、`SettingsPresetDeviceTest`、`SessionMenuGuardDeviceTest` 核对分组、返回位置、权限变化与单条删除确认。`cdd176a` 在 Android 14 模拟器分别通过 17、11、13 项。`MessageRenameContinuityDeviceTest` 2 项通过，覆盖断线保稿、恢复后手动保存和撤权。`ChatTitleTransportTest` 用本机 HTTPS 核对请求与回执。待真实服务、真机单手操作及系统读屏复验 | `已实现但仍待验证` / P1 |
| `H-UX-03` | R15 长回复流式输入与长历史首屏渲染性能；关联 `R15, R19` | **`e8ba564` 已推且生效（11/11 + 4/4 单测 PASS）**；L05 `R15StreamingPerformanceDeviceTest` 已完码待 `@verifier-3` 复检（`#218`/`#224`）（**L05 API 34 模拟器 PASS**） | `L05过待真机` / `已实现但仍待验证` / P0 |

---

## 6. 十层分层验证总台账（第十一章）

| 追踪编号 / 批次 | 目标提交 / 构建 | L01 源码 | L02 编译 | L03 单元 | L04 集成 | L05 模拟器(API 34+) | L06 原版 Hermes | L07 真实模型 | L08 外部服务 | L09 真机(ARM64) | L10 Release | 替身 / 未覆盖与说明 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 历史参考（已发基线） | `v1.0.8-47` (`c591d42`) | `PASS` | `PASS` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `PASS`(旧版) | 仅作升级起点，不含全量对齐新能力 |
| **已推批次 1–37（全量功能+总装+L06+0错Lint）** | `9745367..76c65fa` | `PASS`(三路审) | `PASS`(0错Lint) | `PASS`(1,257/1,257) | `PASS`(88/88 Py+16K ABI) | 套件就绪 | **PASS(R1+R2 18/19+1 清零)** | `UNV` | `UNV` | `UNV` | `UNV` | 全量 A–X/V.1–V.4、Card B/D、17 项 L06 修复、双架构载荷离线重建 PASS |
| **已推批次 38–47（Round 2 24 项闭环 + L05 18/18）** | `0dd118c..ee04004` | `PASS`(三路审) | `PASS`(0错Lint) | `PASS`(1,293/1,293) | `PASS` | **PASS(18/18)** | 已通(R2) | `UNV` | `UNV` | `UNV` | `UNV` | Round 2 6 组 24/24 缺口清零 + 实测修复 `SystemPermissionRouter` Android 14 `SecurityException`（`404f846`） |
| **已推批次 48–50（Q-05 + T4/T2 + L-05 终极回归）** (`#391`/`#398`/`#401`/`#406`) | **`7abf09f..3983fcd`** | **`PASS`(三路审)** | **`PASS`(Kotlin 2.5.0 + `targetSdk=36` 全仓 0 错 Lint)** | **`PASS`(1,294/1,294, 204套)** | **`PASS`(ARM64 `verify_abi` 176/176 + 88/88 Py)** | **`PASS`(19/19 100% GREEN)** | **`PASS`(Q-05 Git 31/31 + R2 清零)** | `UNV` | `UNV` | `UNV` | `UNV` | 干净 AVD `HermesApi34Verify` (`x86_64`, `Kotlin 2.5.0 + targetSdk=36`)：`WebCommentModeDeviceTest` **1/1**(15.1s, 真 GeckoView 162)、`ParityModules` **8/8**、`R15` **2/2**（64 条中位 51–67 ms / 16 步分离流式 0 漂移 `baselineY=320.0`）、`Installation` **2/2**、`ReadingIsolation` **5/5**、`ReadingLine` **1/1**；`8d46206` ARM64 APK (`296.5 MB`) `verify_abi.py` **176/176** (`example4K: []`) |
| **冻结个人包 `53`（Stage 3 收口）** | **`c7a0971b`** | `PASS` | `PASS`（CI `52579056908` `5/5`） | `PASS`(355套/3,221项) | `PASS`(ktlint 1.5.0 + 178/178 16 KiB) | 部分（14 套 `151/151`，另 3 处过时断言；`#1287` 触控让手缺陷） | `PASS`(`v1.1.2` 双端 `11.09s`、`demo_lab_v112` `8/8`) | `UNV` | `UNV` | `UNV` | **`PASS`(仅个人 `53`)** | 冻结产物 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`（SHA-256 `ea8d0910...116f4edd`）；同签 `50/51/52→53` 覆盖升级已核；不含 `phone_calendar`、`#1329`、`#1330`、`#1337`；签名授权仅限 `53`，禁公开发布 |
| **当前 `origin/main` 阶段更新（`#1340`）** | **`d25abef3`** | `PASS`（`#1329`/`#1330`/`#1337`） | `PASS`（远端 Linux Gradle `ktlintCheck` + `reviewKtlintBaseline`） | **`PASS`(362套/3,313项, `0F/0E/0S`)** | `PASS`（`UI_COPY_AUDIT=5400 FLAGGED=0`, `XML_PARITY_OK` ZH/EN/AR 716） | 定向通过 + `#1312` A/B + `#1310` 冷升 | W8 `phone_calendar` 通过；W9 Check 0 + Phase A 通过 | **W9 Phase B 未通过**（`passed=false, score=15`） | `UNV` | `UNV` | `UNV`（无新签名授权） | `GuideVisual*` `8/8`（`655×1456` `2745ms` vs `8840ms`，`prod_blocked=true` `932ms`）、`PhoneControlReturn` `3/3`、`TouchYield#scenario6` `1/1`；`#1312` 首冷中位 `6274ms` vs `7860ms`（`-20.2%`，重复 `-3.5%`，仅首帧 `TotalTime`）；`#1310` 冷升 `shared_prefs 3/3`、`crash_bytes=0`；W8 `ONCE`/改期保提醒行（非真实闹钟响铃）/撤权；W9 Phase B 5 次额外点击、`Resume` 未清 `paused_by_user`、`Touch dete...` 截断、Chrome 未开、录屏仅留本地 |
| **下游独立验证门禁（尚未覆盖）** | 待后续修复/真机执行 | — | — | — | — | 待 W9 `Resume`/`#1339` 修复复验、可交互聊天/滚动/附件性能取证、API 35/36 Predictive Back / FGS 6h | 待远端 GitHub push/PR、真实系统闹钟响铃 | 待 `V4-01..07` & `L-05` & W9 Phase B 达标 | 待真 FCM/支付/三方渠道 | 待物理 ARM64 真机 | 严禁重签/重发 `1.1.2 (53)`；后续构建需按 `#1325` 递增 `versionCode` 并另获签名授权（保持 `isMinifyEnabled = false`） | 严格分离已验与未验范围，绝不拿模拟器/单测替代真机与发版门禁 |
| `V4-01`..`V4-07` 自然语言集 | `8e234f8` 套件 | `PASS` | `PASS` | `PASS`(8/8) | `SYNTH`(真实执行器) | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | JVM 真实执行器套件 8/8 PASS，不能替代真实模型 L07 与物理真机 L09 终态验收 |

---

## 7. 独立调查与盲审增量发现区

### 7.1 四路源码审计、演进与 L06 实测增量（`DISC-01`..`DISC-20`）

| 发现编号 | 来源 | 关联编号 | 发现内容与证据 | 当前处置与提交 | 统一状态 |
| --- | --- | --- | --- | --- | --- |
| `DISC-01` | `@android-audit` (`#14`) | `A-12`, `C-02`, `D-08` | `boot.py` 硬编码 `tool_search="off"`、`title_generation=False`、`api_mode="chat_completions"` | **`4c3d72d` 已修复推送**（57/57 Python PASS），待 T6 重建载荷 | `已实现但仍待验证` |
| `DISC-02` | `#14` & `#27` | `V1-01/03/06`, `H-RESTR-18` | `MobileConnectorClient.kt` 硬编码 `{2.0.2..2.0.4}`、互斥注册、空健康/联系人 | **`937b9be` 已实现 `MobileConnectorProtocolV2`**，Card B 正接入 `MobileConnectorClient`；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `已实现但仍待验证` |
| `DISC-03` | `@android-audit` (`#14`) | `U-01`, `V3-02`, `H-RESTR-17` | `ListeningViews.kt:183` 误跳通用 `ACTION_SETTINGS` 而非 `TTS_SETTINGS` | `e818c5e` + `5bc1e04` 已提供直达函数，Card D（`#189`）正替换 `:183` | `已实现但仍待验证` |
| `DISC-04` | `@android-audit` (`#14`) | `H-HIST-01` | 远端最新发行 `v1.0.8-47`（`c591d42`），本地 Tag 至 `v1.0.8-46` | 已同步矩阵与 `handoff.md` | `已实现但仍待验证` |
| `DISC-05` | `@tech-audit` (`#21`) | `H-TECH-01/02/03` | 冗余 `EXECUTE_APP_FUNCTIONS`、`lifecycle` 版本分裂、API 37 `ACCESS_LOCAL_NETWORK` | **`592a860` + `0954f09` 已消除前两项**，API 37 记入 `H-TECH-03` | `已实现但仍待验证` |
| `DISC-06` | `@tech-audit` (`#21`) | `H-TECH-01/02` | `technology-versions.csv` 过期且缺 CI | **`0954f09` 已刷新 CSV 并合入 `.github/workflows/android-ci.yml`** | `已实现但仍待验证` |
| `DISC-07` | `@android-audit` (`#14`) | `A-11`, `K-01`, `H-RESTR-15` | `LibraryArtifactIndex:17` 拦 `/api/files` & `/api/fs`；Cloud 禁启连 | **`f5df00c`（Cloud）+ `5bc1e04`（`LibraryArtifactIndex`）已解除**；Card D 清 `LibraryArtifactsScreen:71` | `已实现但仍待验证` |
| `DISC-08` | `@upstream-connector` (`#27`) | `V1-02/05/07`, `V4-01/02/05/07` | **经源码证实之上游协议限制**：`hermes-mobile-app-connector` `2.0.4`（`104633df`）缺 `calendar.update/delete`/日历 `alarms`/RRULE、`reminders.delete`/节假日跳过；Core `liveness.py:56` `os` 仅 `windows\|macos\|linux` | 如实记录；Android 原生执行器已完整实现 CRUD/提醒/RRULE/6 地区节假日（`937b9be`），并分列本机扩展与纯远端边界 | `经证实的平台或上游限制` |
| `DISC-09` | `@upstream-connector` (`#27`) | `V1-06`, `V4-06` | **经证实之 Android 平台限制**：Android Health Connect 无 `stand_minutes`（34 读 + 12 写原生支持） | `937b9be` 已实现 34+12 指标并将 `stand_minutes` 如实返 `unavailable` | `经证实的平台或上游限制` |
| `DISC-10` | `#26` & `#27` | `C-01`, `C-29` | `v1.0.8` 另有 19 家官方 T1 内置提供商（含 `nous`/`opencode-go`/`llamacpp` 等） | **`4c3d72d` + `3f6ab8d` 已全部纳入**，待 Card D 接线 | `已实现但仍待验证` |
| `DISC-11` | `@upstream-desktop` (`#26`) | `E-11`, `E-13`, `E-15` | 91 条规范斜杠命令 + 跨重启持久 `hold_queue` | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `已实现但仍待验证` |
| `DISC-12` | `@upstream-desktop` (`#26`) | `D-05`, `D-08` | 11 个内置辅助模型槽 + 插件槽 + MoA 预设 | **`4c3d72d` 已推**，待 Card D 接线 | `已实现但仍待验证` |
| `DISC-13` | `@upstream-desktop` (`#26`) | `O-01`, `O-04`, `P-10` | Cron 26 字段、Webhook `coalesce` 与 Shell Hooks `/api/ops/hooks` | **`8ba1740` + `5bc1e04` 已推**，待 Card D 接线 | `已实现但仍待验证` |
| `DISC-14` | `@upstream-desktop` (`#26`) | `P-06..11`, `U-01` | 21 内置 + 119 Catalog 渠道（含 `feishu`/`weixin`/`wecom`）+ 全双工 Live Voice | **`00d5ad4` + `5bc1e04` 已推**，待 Card D 接线；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `已实现但仍待验证` |
| `DISC-15` | `#26` & `#27` | `J-04`, `S-05`, `V1-10`, `U16` | `hermes serve` 侧车暂不发 `on_session_prompt`；`/activity` 32 Agent 快照；Debug Share 6h 删 | `/activity` 已推 `8ba1740`+`e818c5e`；Debug Share 已推 **`2bdbc39`**（待 Card D 接线） | `已实现但仍待验证` |
| `DISC-16` | `@web-comment-l` (`#106`/`#143`) | `E-01`, `E-09` | 12 类 Mermaid 全量支持（原仅 3 类）、隐私门控音视频/URL 富卡片与 >4KB 智能折叠粘贴 | **`713a99f` 已推**（8/8 PASS；Mermaid 生效，富卡片/智能粘贴待 Card D 接聊天页）；**Round 2 已闭环推送（`0a8c8e5..0e95fbd`）** | `已实现但仍待验证` |
| `DISC-17` | **L06 实测** (`#233`/`#269`) | `O-04`, `P-10`, `S-02/03`, `BLIND-09` | **`VaultAndConfigClient.kt` 7 项实测线协议偏差**（env 根 Map / reveal / DELETE JSON / config / raw yaml / checkpoints sessions / webhooks subscriptions） | **`1f61828` 已修推送（5/5 单测 PASS）且 L06 R2 真原版 `v1.0.8` 7/7 LIVE PASS（`#269`）** | `已实现但仍待验证` |
| `DISC-18` | **L06 实测** (`#233`/`#269`) | `A-01/03/04/05/08/10` | **`GatewayConnectionClient.kt` 5 项实测线协议偏差**（`remote`/扁平 SSH、`last-used`、`tokenSet`/camelCase OAuth、`oauth/complete` `url`/SSH 隧道、404 面降级） | **`f93fc83` 已修推送（7/7 单测 PASS）且 L06 R2 真原版 `v1.0.8` 5/5 LIVE PASS（`#269`）** | `已实现但仍待验证` |
| `DISC-19` | **L06 实测** (`#233`/`#269`) | `U-01`, `DISC-14` | **`LiveVoiceClient.kt` 3 项实测线协议偏差**（lease `{"lease","active"}`、session/release `engine`/`release_id`、status `selected`+`engines`） | **`1f61828` 已修推送（5/5 单测 PASS）且 L06 R2 真原版 `v1.0.8` 3/3 LIVE PASS（`#269`）** | `已实现但仍待验证` |
| `DISC-20` | **L06 实测** (`#233`/`#269`/`#271`) | `M-04`, `X-01`, `BLIND-03` | **其余 3 文件实测偏差**：(a) `connectors.*` 缺 `owner`；(b) Kanban 缓存键；(c) `onboarding.{state,start,set_run,skip}` null 与 `skip()` 缺参 | **全部修复并推送**：(a) `dd3e9e8`（L06 R2 5/5 RPC PASS）、(b) `6242ffd`（L06 R2 PASS）、(c) `a32247a`（含 `#271` 无 sessionId 走 `set_run`，5/5 单测 PASS） | `已实现但仍待验证` |

### 7.2 第 1 轮独立无清单盲审增量发现（`BLIND-01`..`BLIND-12`，来源：`#41`）

| 盲审编号 | 严重度 | 关联编号 | 独立盲审发现（`#41`） | 当前处置与提交 | 统一状态 |
| --- | --- | --- | --- | --- | --- |
| `BLIND-01` | **P0** | `O-01/02`, `U09` | Cron `allowItemWrites` 默认 `false` 锁死写操作 | **`8ba1740` 已在客户端与页面改为默认 `true`**；Card D 复核 `MainActivity` 全部调用点 | `已实现但仍待验证` |
| `BLIND-02` | **P0** | 全局 WS | `NativeGatewaySocket` 静默丢弃 ~15 种服务端请求致后端挂起 120–300s | **`8ba1740` 已实现 `ServerRequestRouter` + `4404` 立即拒绝**（8/8 PASS）；Card D 挂载 `ServerRequestDialogHost` | `已实现但仍待验证` |
| `BLIND-03` | **P0** | `E/I/J/O/T` | 3,500+ 行死屏（Kanban/Routines/Analytics 侧栏硬编码 `false`）与未接线子代理 | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `已实现但仍待验证` |
| `BLIND-04` | **P0** | `J-04`, `V1-10`, `U16` | `relay/server.py` 缺 `POST /activity`（1h 退避）与 `POST /devices/{id}/wake` | **`8ba1740` 已补齐两端点 + `GET /v1/activity` 且实生效（30/30 PASS）** | `已实现但仍待验证` |
| `BLIND-05` | **P0** | `V1-01/05`, `V2-05` | `PUT /devices/{id}` scope 抖动取消在途请求 + 重启后闹钟失效 | Round 2 已闭环推送（`0a8c8e5..0e95fbd`） | `已实现但仍待验证` |
| `BLIND-06` | **P1** | `J-02`, `E-02` | `ApprovalCard` 缺 `always`、拒绝 `reason` 与沙箱字段 | **`8ba1740` 已实现**；Card D 接 `ChatPromptDock:98` → `NativePromptActions:24` | `已实现但仍待验证` |
| `BLIND-07` | **P1** | `E-15`, `K-05`, `R16` | `NativeAttachmentUpload.kt:82` 缺 `media.attach_bytes`/`pdf.attach` | **`8ba1740` 已接通且生效（`SideAttachmentUploadTest` 7/7 PASS）** | `已实现但仍待验证` |
| `BLIND-08` | **P1** | `A-01`, `A-06` | 拦截局域网/Tailscale `http://` + `HermesFeatures.kt` 硬判 semver | **`8ba1740`（私有 HTTP）+ `3e9ff77`（能力标志，10/10+2/2 PASS）已推**；Card D 接登录页确认按钮 | `已实现但仍待验证` |
| `BLIND-09` | **P1** | `O-04`, `P-10`, `S-02/03` | 缺 Vault / `.env` / 原始 YAML / Checkpoint Rollback / Inbound Webhooks CRUD | **`5bc1e04` 已推 `VaultAndConfigClient/Screen`**（5/5 PASS）；Card D 挂载入口 | `已实现但仍待验证` |
| `BLIND-10` | **P1** | `U-03` | 缺 `hermes://` 深链接 | **`5bc1e04` 已推 `HermesDeepLinks.kt`**；Card B 注册 Manifest + Card D 派发 | `已实现但仍待验证` |
| `BLIND-11` | **P2** | `C-29`, `M-04`, `R-01` | 缺 Bot Screen（`display.*`）、Local `llama.cpp` GGUF 管理与 Hosted OAuth Connectors | **`3f6ab8d` 已推全部 3 模块 9 文件（11/11 PASS）**；Card D 挂载入口 | `已实现但仍待验证` |
| `BLIND-12` | **P2** | `H-TECH-01`, `W-02` | 缺多语言/RTL（原仅 `zh-CN`） | i18n/RTL 已接线且经 L05 模拟器阿拉伯语镜像实测通过（`3983fcd`），待物理真机 L09 与全量回归复核；发布构建有意保持 `isMinifyEnabled = false`（非缺陷，`app/proguard-rules.pro` 留作后续按需启用） | `已实现但仍待验证` |

### 7.3 第 2 轮独立完整性复核 24 项接线缺口闭环台账（来源：`#296`–`#303`，**全部 24/24 已于 `0a8c8e5..7fd34fb` 闭环推送**）

> 本节记录第 2 轮独立深度源码审查检出的全部 **24 处真实接线缺口**与 2 项工程加固件的完整闭环提交（均已通过三路独立审查、`1,293/1,293` JVM 单测、全仓 `:app:lintDebug` 0 错误及 L05 模拟器 18/18 验证）。

| 并行闭环组 | 责任代理 | 已推送验证提交 | 闭环内容与状态 |
| --- | --- | --- | --- |
| R2-G1 手机连接器前后台与冷启 | `@providers-cd` (`#297`) | **`d89497b`** (`#375`) | **已闭环（CRITICAL #2, #3）**：前台 `MobileSharingSession` 切 V.2 自主分发 + 直接配对 + `MultiFolderStorageManager` + 持久化绑定修通冷启 FCM 唤醒 |
| R2-G2 语音媒体流与系统集成 | `@files-voice-sys-ku` (`#298`) | **`eea1d11`** + **`404f846`** (`#375`) | **已闭环（CRITICAL #1, #4; HIGH #13 + L05 崩溃）**：64 位 `externalHandoffAccountHash`、全双工 `LiveVoiceMediaSession`、通知快捷回复挂载 + 实测抓出的 `SystemPermissionRouter` `SecurityException` 防崩修复 |
| R2-G3 主入口与聊天覆盖层闭环 | `@unwire-cron-relay` (`#299`) | **`7fd34fb`** (`#375`) | **已闭环（CRITICAL #1, #5; HIGH #6–#8, #10, #14–#15; MED #16, #19, #21, #23–#24）**：`ErrorRecovery` WorkManager 调度、17 域命令面板喂数、时间轴边轨/就地回退/4 层停止/服务器队列、`UpstreamSlashCommandOverlay`/SmartPaste、KeepAwake/持续通知/未读同步、首启 Onboarding+What's New、ThemePack v2 全局排版（历史表述；现行唯一主题规范为 HermesThemePackSpec）、Health Connect Rationale |
| R2-G4 路由处理器业务闭环 | `@upstream-desktop` (`#300`) | **`ab95a50`** (`#375`) | **已闭环（CRITICAL #4; HIGH #11–#12; MED #17–#18, #20, #22–#23）**：LiveVoice 链式回合、SAF 备份/日志/文件上传下载/分享/版本历史、分屏增强统计、多服指挥中心/`MarkRead`、`switchConnection`+`CustomTabsIntent`、模板权限、SAF `.vsix` 导入 |
| R2-G5 Agent 管理与子代理控制 | `@cap-memory-mn` (`#301`) | **`5ebb6d6`** (`#375`) | **已闭环（HIGH #6, #9）**：`ProfileSettingsScreen` 接入 `distributionClient`/`profileClient`/SAF `.tar.gz`/快捷面板回调；`SubagentActivity` 接入 `SubagentControlClient` 干预栏与进程控表 |
| R2-G6 多 ABI 更新与混淆规则 | 独立复核组 6 | **`0a8c8e5`** | **已闭环**：`AndroidUpdates` 支持 `arm64-v8a`+`x86_64` 多 ABI；`app/proguard-rules.pro` 已入库留作按需启用（发布构建有意保持 `isMinifyEnabled = false`） |
