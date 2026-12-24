# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录。

## 正式工作区与整合基线

### 当前状态

**`v1.0.8-49`（构建 49）全量界面精修、应用内更新升级与手机自主操控闭环完成（2026-12-24）。** 在 `v1.0.8-48`（`085d21b`）纯哑光 Material 3 Expressive 与窄屏 `D-02` 对话优先基线上，完成两轮独立审计（Round 1 视觉/工程审查与 Round 2 隔离盲审均 **GO：0 BLOCKER / 0 HIGH / 0 MEDIUM**），所有更改围绕「让用户快速判断、零冗余信息、授权内自主执行、严守防自提权边界」落地。

- **本版核心变更（`v1.0.8-49`）**：
  - **应用内更新升级**：已下载安装包迁至应用私有文件目录（`files-path` 并自动迁移旧缓存），新增 `AppUpdateDownloadService`（`dataSync` 前台下载通知与 Android 15/16 `onTimeout` 暂停钩子）、`PackageInstaller.Session` 安装与未知来源授权后自动续装、后台 BAL 安装确认通知兜底，并清理「自动下载更新」冗余元说明（保留 H07 自动检查提醒、自动下载默认关闭）。
  - **聊天、输入栏、双抽屉、引导与设置精修**：默认双行紧凑输入栏（消除第三行空隙，提供 3 套布局变体）、桌面端对齐统一内联队列与失联轮次原地丢弃、输入栏上方单行 `/goal` 状态条、就地输入栏变形审批/澄清面板（含 `收起` 回到草稿）、去卡片化错误/回退轻提示（未发出内容放回输入框草稿、不自动重发）；普通聊天与只读外部渠道统一消息操作栏（移除「填入其他应用」、分支收入 `···`、MoA 参考草稿默认折叠置于正文上方）；右侧时间线滑轨空闲自动隐藏且不拦截点击、顶栏原地向下展开统一搜索（含「全部 / 仅看提问 / 重点标记」）；左抽屉移除「历史」标题直接切换服务器、恢复抽屉内「项目」分段、「运行中」改用品牌蓝、`[全部]` 就地变形未读红球与贝塞尔水滴拉断消除；右抽屉放宽单手斜滑手势、默认展开 4 色上下文卡（点击直达用量分析）与就地两段红字「确定压缩？」、承接 `/btw` 与后台任务卡；首次配置统一「本地 / 服务器」哑光分组卡与底部吸底主按钮；设置页精简分组、清理静态免责墙（完整保留关于页六段第一人称缘起、Nous Research 致谢、官方移动客户端入口与第三方许可）。
  - **APK Shell 自主执行与自然语言屏幕操控 + 防自提权护栏**：在 `MainActivity` 接线 `PhonePermissions.bindSubjectPolicy` 使已授权 `FILES + EXECUTE` 零弹窗运行，未授权回退提供 3 档选择（`允许一次` / `本会话允许` / `持续允许`，按工具类严格限权，读文件不越权扩至执行/删除），撤权或移除目录即时吊销在途租约与旧目录主体；开放 `DEVICE_EXECUTION`（屏幕与界面操控）持久化授权与 `PhoneAssistService.syncAutonomousGuideGrant` 自动注册、`DURING_TASK` `(taskId, sessionId)` 绑定、可选自控本应用/系统界面开关及分屏活跃窗口支持；强制执行硬安全底线（永久封禁权限控制器/系统安装器/输入法、`SelfAppControlGuard.ProtectScreen()` 覆盖全部 14 处授权/审批/配对界面、`handOver` 拦截配对/共享/恢复/拒绝/启用/跳过文案、密码框 `root.sensitive()` 保护、用户手动停止锁存跨切换保留且按账号登出清除）；重写 `#27` 手机能力与权限页（删除顶部免责墙、隐藏未实现「通知与投递」、底部红字两段式「撤销全部授权」）。
- **工作区状态**：`C:\Dev\mo-app-android` 承载 `main` 并与 `origin/main` 同步；`build/v47`（`c591d42`）、`build/preserved-originals` 与 `build/v49_preview/` 均保持完整受保护，未经用户确认禁止删除。远程 CentOS Stream 10 主机本次未联网调度，API 34 模拟器回归均在本机隔离模拟器执行。

**本轮分层验证证据（严格区分各层边界，不跨层冒充）**

1. **静态分析、格式与构建门禁（L01–L02）**：
   - **Android Lint（`:app:lintDebug`）**：**0 错误**；**ktlint（`:app:ktlintCheck`）**：**0 错误**（只读 `app/ktlint-baseline.sha256` 字节零改动；已统一 `MainActivity.kt`、`QueueCards.kt`、`AnalyticsEnhancedTest.kt` 为 LF 行尾）。
   - **签名与 ABI / 16 KiB 页对齐**：`v1.0.8-49` ARM64 Release APK 启用 V2 + V3 签名（RSA 4096 证书 SHA-256 与 `v1.0.8-48` 一致），通过 `zipalign -c -P 16 4`、`gateway/runtime/verify_abi.py`（100% ARM64 ELF 16 KiB / 64 KiB 页对齐与 WebRTC 许可核对）及 `scripts/release_assets.py --verify`。
2. **自动化单元测试（L03–L04）**：
   - **JVM 单元测试（`:app:testDebugUnitTest`）**：**274 个套件 / 2,032 项测试全部通过（0 失败 / 0 报错 / 0 跳过）**（含新增 `PhoneAutonomyGrantTest`、`UiRegressionFixesTest` 与更新的 `MobileGrantPolicyTest`、`AnalyticsEnhancedTest`、`SessionApprovalTest` 等）。
   - **Python 套件（`uv run`）**：`gateway/runtime/tests` **71 项**（常规离线 70 通过 / 1 跳过 `HERMES_SOURCE`）、`relay/test_relay.py` **30 / 30**、`scripts/feature_audit` **53 / 53**（`v1.0.8-48` 基线另已验证 `scripts/remote_validation/test_lab.py` **16 / 16**）。
3. **L05 Android 14（API 34）模拟器回归、视觉走查与覆盖升级验证**：
   - **全屏视觉与功能回归**：在 API 34 `emulator-5554` 实跑 **120 / 120** UI/功能设备测试（含 `AppUpdateUiTest`、`OptionADesignVisualDeviceTest`、`GuidanceDeviceTest`、`ProjectIntroductionDeviceTest`、`ActivationDeviceTest`、`ReaderDeliveryDeviceTest`、`SessionChoiceDeviceTest`、`ParityModulesDeviceTest`、`ComposerViewportDeviceTest`、`TaskControlDeviceTest`、`SessionApprovalDeviceTest`）并逐帧人工审核 **41 / 41** 高清渲染 PNG（`build/v49_preview/index.html`）；Round 2 复测手机授权、更新与核心路由 **40 / 40 PASS**（`MobileGrantPolicyDeviceTest` 9/9、`ParityModulesDeviceTest` 11/11、`AppUpdateUiTest` 8/8、`SessionApprovalDeviceTest` 7/7、`GuideSetupDeviceTest` 5/5）。
   - **签名覆盖安装验证**：在 API 34 `emulator-5554` 以同发布密钥签名的 `x86_64` Release APK 验证 `adb install -r` 覆盖升级至 `versionCode = 49` 并冷启 `app.hermes.android/.MainActivity`（零崩溃）。模拟器实测不能替代 L09 物理 ARM64 真机验证。
4. **继承基线与未覆盖范围（明确单列，不跨层冒充）**：
   - **L07 真实大模型与 `docs/feature-audit`**：继承 `v1.0.8-48` 的隔离原版 Hermes `v1.0.8` + 连接器 `2.0.4` + 云端模型自然语言验收记录（`V4-01/02/04/05/06/07` 与 `L-05` 通过、`V4-03` 仅提议未写库）及 `matrix_facts.py --missing` 0 缺口；`matrix.py --strict` 仍待隔离代理完成全仓最终签核。
   - **L08 真实外部三方服务（未覆盖）**：真实 FCM 推送、外部支付/订阅 Portal、真实远端 GitHub `push`/`create-pr`、三方 OAuth/消息渠道与真实满盘 507。
   - **L09 物理 ARM64 真机（Android 14 / 15 / 16，未覆盖）**：硬件 GPU 壁纸模糊、真实麦克风/扬声器全双工 WebRTC 通话、真实 Health Connect / SAF / 重启闹钟、API 35/36 Predictive Back、6h `dataSync` FGS 实际超时与真机 `v1.0.8-48` → `v1.0.8-49` 覆盖升级。
   - **R8 混淆（未覆盖）**：`isMinifyEnabled = true` 的独立 Release 验证仍待后续推进。

**工作区与后续接手约束**

[hermes-android](https://github.com/505406227/hermes-android) 的 `main` 是唯一长期主线。最终目标是由 Git 主工作树直接承载 `main`。普通接手默认只读公开文件，遵守 [AGENTS.md](../AGENTS.md#只读接手)。主工作树下 `build/v47`（`c591d42`）仍须保护，未经用户确认禁止删除。

**范围和明细**　[全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一逐项进度台账。整合前的 248 项、150 组[用户任务](product-capabilities.md)和[逐动作记录](feature-audit/README.md)粒度不同，不能互相换算。

**架构速查**　在[应用源码](../app/src/main/java/app/hermes/android/)中，Compose 入口与 `SessionState` 见 `MainActivity.kt`，窄屏对话优先外壳与宽屏分栏见 `WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`，哑光设计系统组件见 `designsystem/HermesComponents.kt`。连接看 `NativeGatewaySocket`，本机独立进程看 `gateway/GatewayService.kt` 和 `RuntimeWorker`，手机授权查 `MobileGrantPolicyEngine.evaluate`，设备网络与具体服务分看 `NetworkEnvironment`、`ServiceChecks`。

### 明确恢复研发后再执行

主会话和执行代理先通读[核心产品哲学](product-philosophy.md)与不可变范围基线[全量能力对齐任务书](desktop-feature-parity.md)，再按[全量能力覆盖矩阵](feature-coverage.md)追溯原始范围。独立盲审按任务书第三章隔离。结合当前调用方逐个核实入口、动作、网络、引导与验收结果，不能用历史矩阵项数或源码命中数推算功能总量。验收与兼容细节见[真实任务验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md)与[技术演进清单](technology-inventory.md)。

并行任务按[工作区维护](../AGENTS.md#工作区维护)分工。获准联网核对远端时，用 `git rev-parse HEAD origin/main` 和 `git ls-remote origin refs/heads/main` 区分本地与真实远端。历史构建、验证和发布命令仅供对应任务获准后使用。

最终统一前，整合负责人须审阅主工作树 `AGENTS.md` 的 `HERMES-ANDROID-HANDOFF-TRANSITION` 标记区，逐一对照两树的 `GEMINI.md` 和 `CLAUDE.md`。核实哪些仅是本轮引导差异，避免本地修改或未跟踪文件阻挡 `git switch`。保留其他改动，禁止整文件还原、覆盖或强切。确认整合、必要验收、远端内容与资源归属后，再按授权处理过渡文件和工作树。

### 范围依据

- [全量能力对齐任务书](desktop-feature-parity.md) 保留原稿十五章和主线追加的架构、技术栈及历史对账要求，主题按设计决策 D-05 执行。[Antigravity / Neon 并行协作说明](antigravity-neon-swarm.md) 收录适用的分工、资源和交接约定。
- [PR #1](https://github.com/505406227/hermes-android/pull/1) 的 `c4db5bd` 已直接进入主线。`app/build.gradle.kts` 保持 `minSdk = 34`。`592a860` 移除了旧系统不可达的本机运行提示和兼容分支。保留 Android 14 验证和原版服务兼容。

### 恢复后逐项核对

- 对照 `R18`、`W-01..04`、`X-01..03`，在实际页面检查主题、图标、深浅色、屏宽、字号和无障碍。设置、图库、收藏、存储与分享只用 `HermesThemePackSpec`。旧主题不读取、不迁移、不回退。只有旧主题数据时使用默认「窗光」，无效导入不得改变当前设置。保留其他用户数据与必要迁移。
- 连续走完「对话发起任务 → 右抽屉当前会话或左抽屉动态查看进度 → 资料/产出取回文件 → 返回原会话」，再核对左抽屉服务器与账号切换、设置页管理、后台重开与断网恢复。检查草稿、阅读位置、操作对象及回执。逐动作区分应用限网、整机离线、本机服务、远端实例和外部服务异常，复核前后台退避与发送前授权。恢复网络或权限不得自动重发。
- 依照[使用帮助与按需提示](design-system/guidance.md)核对首次使用和熟练使用。日常操作保持简洁，受阻时给出就近可行的下一步。首启和关于页永久保留非官方身份、Nous Research 与 Hermes Agent 贡献者致谢、官方移动客户端推荐和入口。关于页保留[六段第一人称项目缘起](design-system/plain-language.md#项目缘起)及无隶属关系、未获背书的说明。对照上游复核官方链接和落地页，检查安装包内许可和[第三方版权](../THIRD_PARTY_NOTICES.md)。

---

## 1. 整合前的验收记录（`501ce46..3983fcd`，交接提交 `04fa925`）

- **代码与文档**　`501ce46` 之后的 50 个提交截至 `3983fcd`。`04fa925` 汇总当时的覆盖矩阵和验收结果。
- **正式发行基线**　[v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z）。[技术盘点](technology-inventory.md)采用较早的 `38a532a`，正式标签指向其后代 `c591d42`。
- **上游锁定基线**：`NousResearch/hermes-agent` **`v1.0.8`**（`a6a705983d77be85fa50121eb5f7768f4f6c321d`）；`hermes-mobile-app-connector` **`2.0.4`**（`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`，仓 HEAD `f8af1811`）；官方 `google` `1.2.0` / `claude-subscription-directsdk-experimental` `0.5.7`。
- **最新技术栈基线（`8d46206`）**：**`minSdk = 34 / targetSdk = 36`**（暂缓 `37` 以规避 `ACCESS_LOCAL_NETWORK` 强制门禁阻断局域网 Hermes/Ollama）、AGP `9.5.3`、**Kotlin `2.5.0`**、**`ktlint-gradle 15.0.1`**、Compose BOM `2026.12.00`、WorkManager `2.12.0`、Health Connect `1.1.0`、GeckoView `162.0.2`、`just-bash 3.6.5`/`turndown 7.2.5`。

### 该版本的分层验证结果

1. **构建、静态检查与 ABI 校验（`Kotlin 2.5.0 + targetSdk = 36`，`8d46206`/`3983fcd`）**：
   - `:app:compileDebugKotlin` / `:app:compileDebugUnitTestKotlin` / `:app:compileDebugAndroidTestKotlin`：**PASS（0 错误）**
   - `:app:lintDebug`（`targetSdk = 36`）：**全仓 0 错误（BUILD SUCCESSFUL）**
   - 双架构运行载荷离线重建 PASS；`8d46206` ARM64 Debug APK（`296.5 MB`, sha256 `89c78b5c6f57...`）通过 **`verify_abi.py` 176 / 176 ELF 16 KiB 页对齐（`example4K: []`, `RC=0`）**；x86_64 调试包与测试包编译 PASS。
2. **自动化单元测试（`8d46206`）**：
   - JVM 单元测试：**1,294 / 1,294 PASS（204 个套件，0 失败 / 0 报错 / 0 跳过）**
   - Python 后端测试：`gateway/runtime/tests` **58 / 58 PASS**、`relay/test_relay.py` **30 / 30 PASS**（合计 **88 / 88 PASS**）。
3. **L06 隔离未打补丁原版 Hermes `v1.0.8` + Relay + Q-05 Git 实测（`#233`/`#269`/`#381`）**：
   - 覆盖 `serve` + `gateway/webapp` 双面与隔离 `relay/server.py`：R1 挖出 17 项线协议偏差（`DISC-17..20`）→ R2 实测 **18 / 19 一次通过** + 最后 1 处 `OnboardingModels.skip()` 缺参修复验证推送（`a32247a`）。
   - **Q-05 隔离合成 Git 仓库直连原版 `v1.0.8` 全流程实测**：**31 / 31 PASS**（全套 Git/Review/Worktree CRUD）+ `7abf09f` 补齐 HTTP 507 `need_bytes`；零残留进程与临时目录。
4. **L05 真 Android 14（API 34）模拟器实跑（`HermesApi34Verify`，`x86_64`，`Kotlin 2.5.0 + targetSdk = 36`，`3983fcd`，`#401`/`#402`）**：
   - **6 大设备测试套件 19 / 19（100% 全绿 PASS）**，模拟器干净退出（0 残留进程）：
     - `WebCommentModeDeviceTest`（**NEW `L-05` 真 GeckoView 162**）：**1 / 1 PASS（15.1s）** — 多文件 `index.html`/`styles.css`/`app.js`/`icon.svg`、`LocalProjectOrigin`、`content.js` 桥接、`#1/#2/#3→删#2→#4`（`<input type="password">` `[redacted]` 0 泄漏）、27 CSS、区域分组、`autoSent == false` 草稿交接、磁盘改码热重载（`L05_V2_ALL_LOADED`）与 `#5` 再批注全通过。
     - `ParityModulesDeviceTest`：**8 / 8 PASS（14.7s）**（含实测抓出并修通的 `404f846` `SystemPermissionRouter` Android 14 `SecurityException` 修复）。
     - `R15StreamingPerformanceDeviceTest`：**2 / 2 PASS（14.2s）**（64 条富文本消息 20 块流式中位 **51–67 ms**；16 步后台流式追加中位 **46.04 ms**，**阅读锚点零漂移 `baselineY = 320.0`**）。
     - `InstallationTest` **2 / 2**、`ReadingIsolationDeviceTest` **5 / 5**、`ReadingLineDeviceTest` **1 / 1**。
5. **未覆盖下游范围（明确单列、不冒充已验）**：
   - **L07 真实 LLM 模型端到端验收**：`V4-01..07` 自然语言自主执行（JVM 真实执行器联调全套已 8/8 PASS，但不可替代真模型）与 `L-05` 真实 LLM 自主定位改码循环（L05 测试模拟磁盘改码）。
   - **L08 外部三方服务**：真实 FCM 推送、外部支付/Portal、真实远端 GitHub `push`/`create-pr`、三方 OAuth/消息渠道与真实满盘 507。
   - **L09 物理 ARM64 真机（Android 14 / 15 / 16）**：硬件 GPU 壁纸模糊、真实麦克风/扬声器全双工语音、真实 Health Connect / SAF / 重启闹钟、Android 15/16 预测性返回手势与 6h `dataSync` FGS 超时运行态。
   - **L10 正式签名 Release 与覆盖升级**：开启 `isMinifyEnabled = true`（191 行 `app/proguard-rules.pro` 已就绪于 `0a8c8e5`）、签名包构建、从 `v1.0.8-47` 覆盖升级与发布资产校验。

### 第 48–50 项提交（`7abf09f..3983fcd`）

| # | 提交 | 责任代理 | 核心交付（均经独立审查签发 `VERIFIED`） |
| ---: | --- | --- | --- |
| 48 | `7abf09f` | `@cap-memory-mn` | **Q-05**：`GitClient.kt` HTTP 507 `need_bytes` 上游对齐 + 回归单测（隔离原版 `v1.0.8` 31/31 PASS，`#392`） |
| 49 | `8d46206` | `@tech-audit` | **T4 + T2**：`minSdk=34 / targetSdk=36`（`enableEdgeToEdge`/Predictive Back/API 35·36 FGS）+ `Kotlin 2.5.0` + `ktlint-gradle 15.0.1` + 许可/台账同步（13 文件，`#393`） |
| 50 | `3983fcd` | `@api34-cleanup` | **L-05 设备测试**：`WebCommentModeDeviceTest.kt` 真 GeckoView 162 多文件网页批注与热重载（1/1 PASS，模拟器 **19/19 全绿**，`#402`） |

---

## 2. 覆盖矩阵统计摘要（`04fa925` 记录的 `3983fcd` 结果）

完整 **248 项**明细、R01–R28 / U01–U22 双向映射、第八章限制、两轮盲审与十层验证台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **严格六状态统计（248 项 = 原始 216 + 源码/L06 增量 20 + 第 1 轮盲审增量 12）**：
  - `完整实现且验收通过`：**0**（严格等待 L07 真模型、L08 外部服务、L09 物理 ARM64 真机与 L10 正式发版门禁）
  - `已实现但仍待验证`：**237**（占 **95.6%**；涵盖全量 A–X 功能、V.1–V.3 连接器、18/18 第八章限制解除、4/4 技术栈 T0–T7d 含 `targetSdk=36` 与 `Kotlin 2.5.0`、Q-05 31/31、全部 17 项 L06 协议清零与 24 项 Round 2 闭环）
  - `部分实现`：**2**（仅 **`L-05`** [L05 真 GeckoView 162 多文件热重载 1/1 PASS，真 LLM 改码待 L07] 与 **`BLIND-12`** [i18n/RTL 过 L05 + 191 行 `proguard-rules.pro` 已入库，正式 Release `isMinifyEnabled=true` 待 L10]）
  - `尚未实现`：**7**（**0 项未完成功能/接线/升级代码缺口**；仅剩 **`V4-01`..`V4-07`** 真实模型自然语言端到端验收）
  - `经证实的平台或上游限制`：**2**（`DISC-08` 上游 v2.0.4 协议缺口、`DISC-09` Health Connect 无 `stand_minutes`）
  - `需要用户提供的外部资源或授权`：**0**（真实 FCM/外部支付/三方渠道在 L08 单列）

---

## 3. 仍需单独验证的真机、外部服务与正式构建

1. **L07 真实模型与 L09 物理 ARM64 真机验收**：安装 `targetSdk = 36` ARM64 构建至 Android 14/15/16 真机，按 [真实任务验收模板](mobile-task-acceptance.md) 跑通 `V4-01..07` 自然语言场景、`L-05` 真实 LLM 改码热重载、硬件 GPU 壁纸模糊、真实全双工语音、Health Connect/SAF 与 API 35/36 Predictive Back。
2. **L08 外部服务实测**：隔离测试账号核验真实 FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/`create-pr` 与三方消息渠道。
3. **L10 正式构建与升级**　按 [Android 构建说明](android.md) 准备本地签名环境，单独验证 R8 混淆和从 `v1.0.8-47` 覆盖升级。正式资产校验须在干净的目标提交上进行。设置 `ANDROID_HOME`，运行 `./gradlew :app:assembleRelease`，再用 `python -I -B scripts/release_assets.py --out build/release-assets` 创建新的资产目录，运行 `python -I -B scripts/release_assets.py --verify build/release-assets` 回读 APK、源码包与校验和。可用 `--previous-sources` 指定上一正式版源码包，按当前组件锁复用，输入齐全后可用 `--offline`。本地校验不会发布。
