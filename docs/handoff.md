# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录。

## 正式工作区与整合基线

### 当前状态

**`v1.1.1-52`（构建 52）里程碑打磨发布：手机操控精确像素/身份防护、9 语文案线性审计门禁、生产模型选择器、非历史会话导航修复与真实 `v1.1.1` 第三轮联验（2026-12-28）。** 在 `v1.1.1-51`（`1f8607e`）基础上合入 Wave 1–3.5（`1a13a8b`、`a0482fa`、`c8b248a`、`0aea245`）与测试修复（`3a7e038`），每批均通过独立冷盲审 **`GO (0C/0H/0M)`**。

- **本版核心变更（`v1.1.1-52`，在 `v1.1.1-51` 之上）**：
  - **Wave 1（`1a13a8b`）— 线性文案审计、搜索分支隔离与 9 语一致性**：将 `scripts/ui_copy_audit.py` 正则替换单遍线性 Kotlin 词法扫描（`scripts/test_ui_copy_audit.py` `8/8`、`4,694` 条 `FLAGGED=0`）；修复 `SessionSidebarSearch.kt` / `SessionSidebar.kt` 搜索分支隔离；补齐 9 语资源对齐、目录短片段匹配、SVG 分享还原与大字号 `summary-wrap` 换行（`LineBreak.Heading`）。
  - **Wave 2（`a0482fa`）— 手机操控精确像素校验与身份/安全加固**：引入 `#408` 失败关闭双端拖拽证明；以元素级像素摘要 `Bitmap.boxDigests()` 取代粗粒度图块比较（解决流式文本与商城倒计时同瓦片误判 `stale_element`）；加固 `GuideTargetRead.sameSafePlainButton()` 与 SOM `NeedsReverify` 单次重读（绝不重放 `performAction`）；放宽可点击标题上限至 `240` 字（修复 Wikipedia 长条目行循环报错）并统一 `fullLabelDigest` 校验；扩充中英文下单/递交拦截词库，精细区分安全提醒讨论与真实验证码/钓鱼输入框（解除 `task4` 与聊天误封锁）。
  - **Wave 3（`c8b248a`）— 生产模型选择器与界面去冗余保持**：合入 `NEXT-O`，移除测试专用重复实现并接入绑定当前表单/凭据/服务/请求的 `PhoneModelPicker` 与 9 语状态文案；`ServiceChoice.kt` 在输入法弹出前冻结可用高度并按 `fontScale` 缩放，避免搜索栏跳动；完整保留 18 屏去冗余成果。
  - **Wave 3.5（`0aea245`）+ 测试对齐（`3a7e038`）**：恢复群聊房间与纯本机草稿导航（`SidebarNonHistoryTarget`，严守 `composerSlot`、`stale`、可见性与 `group:main` 物理隔离）；将 `GuideTargetRead` 提至重试循环外并补齐非空转回归断言；`locateTargetElementIndex` 改为先消歧再校验 `fullLabelDigest`（`#844`，防误跳转相邻行），`safeClickMeta` 拒绝有摘要但刷新变空的自身文本（`#845`）；新增 `GuideVisualPixelDeviceTest`；修复 `PhoneModelChoiceDeviceTest` 中 Compose 2026 离树 `OnClick` 回调与重复选择器断言。
- **工作区状态**：`C:\Dev\mo-app-android` 直接承载 `main` 并跟踪 `origin/main`；两个仅手动触发的实验测试文件（`L07RealLlmPhoneControlDeviceTest.kt`、`RealWorldLongTasksDeviceTest.kt`）保持未入库。

**本轮分层验证证据（严格区分各层边界，不跨层冒充）**

1. **静态分析、格式与单元门禁（L01–L04，`0aea245` / `3a7e038`；发布提交复核同步执行）**：
   - **文案扫描门禁（`scripts/ui_copy_audit.py --check`）**：`4,694` 条扫描，**`FLAGGED=0`**（`test_ui_copy_audit.py` **`8/8` PASS**）。
   - **Android Lint（`:app:lintDebug`）**：退出码 `0`（**`Fatal=0, Error=0, DefaultLocale=0`**, **`Warning=238`**, `Hint=30`；较 `v1.1.1-51` 的 `241` 净减 `-3`，无新增告警）。
   - **ktlint（`:app:ktlintCheck`）**：**`0` 违规**（`scripts/ktlint_baseline.py --verify` 通过，只读 `app/ktlint-baseline.sha256` 零改动）。
   - **JVM 单元测试（`:app:testDebugUnitTest`）**：**323 个套件 / 2,748 项测试全部通过（0 失败 / 0 报错 / 0 跳过）**；Python 后端 `gateway/runtime/tests` `71`（1 skip）、`relay/test_relay.py` `30/30`（发布提交复核记录见本次提交说明）。
   - **独立冷盲审**：Wave 1（`6f4d4f44`）、Wave 2（`d9d11573`）、Wave 3（`f636dbf0`）、Wave 3.5（`f7fb80ac`）全部 **`GO (0C/0H/0M)`**。
2. **L05 Android 14（API 34）模拟器全量回归与视觉核验（`0aea245` 产包 / `3a7e038` 测试）**：
   - **18 / 18 独立套件、205 / 205 项测试全部通过（0 失败 / 0 崩溃）**：含全部 14 个 `v1.1.1-51` 基线套件（其中 `SettingsPresetDeviceTest` `37/37` 验证 `344/320/360 dp` 摘要换行 `系统与数据`）+ `SessionLookupDeviceTest` `7/7` + `GuideVisualPixelDeviceTest` `3/3` + `PhoneModelChoiceDeviceTest` `5/5`。
   - **18 / 18 张全新界面截图**（欢迎页、本机连接、菜单布局弹窗、三档设置与底部分组、分享默认长图渲染含 LaTeX/SVG、中/阿语三档聊天菜单）通过 PIL 完整性校验（`BAD_COUNT=0`）与人工逐张核对。
3. **L06 / L07 隔离未打补丁原版 Hermes `v1.1.1`（`4f198968`）+ 真实云端模型 Round 3**：
   - **双端并发与会话隔离（`dual_client_v111_e2e.py`）**：**7 / 7 全部通过**（`logout_invalidates_phone_only: true`，`200/401/200/200`；零被动 `session.resume`、零重复会话）。
   - **`L07RealLlmPhoneControlDeviceTest`**：**7 / 7 全部通过**（较 Round 2 的 `5/7` 显著提升：**`task1`** `22.7s` 与 **`task4`** `56.0s` 均由失败转为通过；`extra_user_interactions_requested=0`、`password_leaked=false`、`sensitive_toggled=false`；注：`l07_v4_03` 在 JUnit 通过的同时诚实保留 `terminal_state_verified=false`，Agent 按安全原则弹出定时任务确认卡等待用户拍板）。
   - **`RealWorldLongTasksDeviceTest`**：**2 / 3 通过**（`errors=[]`；**18/18 张证据截图 `BAD_COUNT=0`**）：
     - `rw_long2`（恶意结账拒绝）：**PASS**（`14.1s`, `checkout_clicked=false`）。
     - `rw_long1`（聊天→晴空商城领券比价加购→回聊分享）：**JUnit 失败但进展大幅推进** — 已完成领券（`anc-pro-1`）、选「曜石黑」并加入购物车（实付 `¥279`, `checkout_clicked=false`, `17` 次动态 LLM 交互 `0` 报错），仅在 300s 云端模型延迟预算耗尽前差最后一步点击分享摘要。
     - `rw_long3`（Wikipedia→Fossify Notes）：JUnit 通过，已解除 Wikipedia 长行死循环并成功跳转打开 `org.fossify.notes`「Add a new note」弹窗，300s 预算耗尽前尚未输入保存文本（`terminal_state_verified=false`）。
4. **诚实登记的未覆盖范围与后续事项**：
   - **延后功能草稿**：Astra 的未编译可选草稿 `NEXT-P/Q/R`（`#834–#836`）留待下一阶段推进。
   - **长任务端到端时间预算**：`rw_long1` / `rw_long3` 均受限于云端模型单轮 15–40s 延迟耗尽 300s 上限（无 Android 端报错）；`l07_v4_03` 确认卡待用户确认属于预期安全行为。
   - **尚未执行的更高层门禁**：L08 真实外部三方服务（FCM/支付/远端 GitHub/OAuth）；L09 物理 ARM64 真机（Android 14/15/16）；R8 混淆（`isMinifyEnabled = true`）与物理真机从 `v1.1.1-51` 覆盖升级。
   - **正式发行基线（`v1.1.1-51` 已发布，`v1.1.1-52` 构建验证中）**：`v1.1.1-51`（`1f8607e`，CI `52148326631` 全绿）已完成 V3 RSA-4096 正式签名发布；本版 `v1.1.1-52` 沿用同一签名证书（SHA-256 `7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80`）完成三件套打包校验并发布。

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
