# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录。

## 正式工作区与整合基线

### 当前状态

**本轮 `/boost` 推进与 Option A 视觉对齐收口完成（2026-12-23）。** 依照用户最新明确指令（2026-12-23 20:22 / 20:26），前端已严格回归 `design/frontend`（`50ad32f`）的纯哑光 Material 3 Expressive 层级与 `D-02` 对话优先架构，零玻璃材质、窄屏零底部导航栏，并以“一切面向用户对 Agent 人机协作快速下判断，不被无效信息淹没”为最高视觉与交互准则逐屏核验。

- **远程 CentOS Stream 10 主机**：已在 `scripts/remote_validation/` 完整接入 Linux PSI（`/proc/pressure/{cpu,memory,io}` 与 cgroup v2 `*.pressure`）护栏与观测记录（离线 16/16 单测通过）；本次本地验证期间远程主机因网络路由不可达，未执行远程联机任务，完整 Android 14（API 34）模拟器验收改由本机 WHPX 加速隔离模拟器执行。
- **工作区状态**：`C:\Dev\mo-app-android` 已统一承载 `main` 并与 `origin/main` 同步；`build/v47` 工作树（`c591d42`）与 `build/preserved-originals` 仍受保护，未经用户确认禁止删除。原 `C:\Dev\mo-app-android-main` 工作树处于干净的游离 HEAD，待本轮收尾确认后按规回收。

**本轮分层验证证据（严格区分各层边界，不跨层冒充）**

1. **静态分析、格式与构建门禁（L01–L02）**：
   - **Android Lint（`:app:lintDebug`，`-Xmx4g`）**：**0 错误**（已修复 8c4 遗留的 `BotManagementScreen.kt` `SuspiciousIndentation` 与 `NetworkEnvironment.kt` `StateFlowValueCalledInComposition`；`gradle.properties` 堆内存已调优至 `-Xmx4g -XX:MaxMetaspaceSize=1g`）。
   - **ktlint（`:app:ktlintCheck`，与 GitHub CI 完全一致）**：**0 错误**（仅格式化与修正改动/非基线文件，历史基线文件与只读 `app/ktlint-baseline.sha256` 保持字节不变；`ChatSidePanel.kt` 已随本次复核修正脱离基线且零告警）。
   - **ABI 与 16 KiB 页对齐**：`x86_64` Debug APK 通过 `gateway/runtime/verify_abi.py`（`RC=0`；`android-x64` JNI 23/23 全满足 16 KiB 对齐与 WebRTC M150 声明；`runtime.tgz` 内上游 Linux `x86_64` Python guest 96/96 与 wheels 58/58 为 4 KiB 对齐）；`arm64-v8a` Release APK 177/177 全满足 16 KiB / 64 KiB 对齐（`example4K: []`，最终提交上重新构建并以 `verify_abi.py` 与 `release_assets.py --verify` 复核）。
2. **自动化单元测试（L03–L04）**：
   - **JVM 单元测试（`:app:testDebugUnitTest`）**：**272 个套件 / 2,020 项测试全部通过（0 失败 / 0 报错 / 0 跳过）**（含新增的 `LiveVoiceHandshakeTest` [直连 WebSocket `session.closed`/`error` 收尾、`applyAnswer` 失败释放句柄、`checkLiveVoicePreSendNetwork` 回环豁免、`shouldTearDownLiveVoiceOnStop` 与 `setMuted` 并发收敛]、`MobileGrantPolicyTest` [收窄授权立即取消非自主在途句柄且放宽保留已确认句柄]、`CapabilityOwnershipTest`、`ScheduledTaskRecoveryTest` 覆盖）。
   - **Python 全套单测**：**170 / 170 通过（0 失败）** — `gateway/runtime/tests` 71 项（在注入 Hermes `v1.0.8` 源码时 71/71 无跳过，`uv run` 离线常规跑 70 通过 / 1 跳过 `test_bundled_parser`）、`relay/test_relay.py` **30 / 30**、`scripts/remote_validation/test_lab.py` **16 / 16**（含 PSI 护栏测试）、`scripts/feature_audit` **53 / 53**（`matrix_test` 23 + `service_test` 21 + `ui_test` 9）。
3. **L05 Android 14（API 34）全量模拟器实跑与 Option A 视觉核验**：
   - 在本机 WHPX 加速干净 Android 14（API 34，`x86_64`）模拟器上逐套实跑 **全部 92 个 `androidTest` 套件共 437 项测试**：初跑 78/92 通过，定位并修复全部 14 套中的真实缺陷与 Option A 对齐项后重跑全绿，累计 **92 / 92 套件、437 / 437 项测试全部 PASS（0 失败）**（含真 GeckoView 162 `WebCommentModeDeviceTest` 1/1 & `BrowserDeviceTest` 5/5、`EmbeddedGatewayDeviceTest`、`GptLiveWebRtcDeviceTest` 4/4、`R15StreamingPerformanceDeviceTest` 2/2、`MobileActionDeviceTest` 8/8、`BatchReviewDeviceTest` 8/8、`ComposerViewportDeviceTest` 4/4、`ProjectIntroductionDeviceTest` 22/22、`ThemeArchiveDeviceTest` 8/8、`WorkspaceNavigationDeviceTest` 12/12、`OptionADesignVisualDeviceTest` 7/7）。
   - 原生 `x86_64` API 34（`1080×2400` 420dpi）复核轮实跑 8 个核心 `androidTest` 套件 **60 / 60 全部 PASS（0 失败）**：`OptionADesignVisualDeviceTest` 7/7、`WorkspaceNavigationDeviceTest` 12/12、`GptLiveWebRtcDeviceTest` 4/4、`MobileActionDeviceTest` 8/8、`ProjectIntroductionDeviceTest` 22/22、`ComposerViewportDeviceTest` 4/4、`WebCommentModeDeviceTest` 1/1、`R15StreamingPerformanceDeviceTest` 2/2；并逐帧目视审阅全部 **8 张原生 `x86_64` 渲染 PNG（`1080×2209` / `996×2125`）**，确认零玻璃材质、窄屏零底部导航栏、左右抽屉零 `×`、四色上下文与 `/compact`、审批卡与 Window / Paper / Forest 深浅色对比清晰。模拟器实测不能替代 L09 物理 ARM64 真机验证。
   - **隔离上下文独立盲审与修复（`fe66d96d`，0 P0 / 3 P1 / 7 P2 / 3 Info）**：已修复全部 **3 项 P1**（① `ParityLiveVoiceRoute` 增补 `ON_STOP` 后台/锁屏自动收尾；② `LiveVoiceMediaSession` `start`/`openAndStartGptLive` 改为 `CoroutineStart.LAZY` 先登记 `activeJob` 再启动，消除 `audioRouter.acquire()` 竞态；③ `MobileExecutionCoordinator.updateGrant()` 对收窄的非自主在途句柄改为 `coversRequestAt()` 立即取消）与 **5 项清晰 P2**（`refresh()` 网络/归属/序号护栏、`ContextWrapper` `findActivityOrNull()`、`setMuted` 收敛到最新 `mutedFlag`、`LocalMinimalMode` 关闭 `foldedHeader`、`ProfileSettingsPromptPreview` 改用 `LocalHermesSemanticColors.current.warning`），其余低优先级外观/清理 P2（360dp×2.0× 左抽屉极窄字号密度、`underNavigation`/`AppIcons` 历史兼容层清理、`TIMED_CUSTOM` 到期后通知最多 30s 刷新延迟、`ProjectLinks` `blocked && NONE` 提示文案、`HermesPageTopBar` `24dp` 图标、`TopBar` 搜索入口与 `docs/antigravity-neon-swarm.md` 本机路径示例）继续诚实登记待后续迭代。
4. **L07 真实云端大模型端到端自主执行验收（隔离原版 Hermes `v1.0.8` + 官方连接器 `2.0.4` + `deepseek-v4.1-flash:1214`）**：
   - 严格遵守 `docs/mobile-task-acceptance.md` 与 `AGENTS.md`（未修改原版 Hermes、零输出 token 截断、系统提示词仅含客观 `<device>` XML 事实、零硬编码步骤/回读/调用次数指令）：
     - **`V4-01`（PASS，额外交互 0 次）**：8 次工具调用（23.1s），准确新建 14:30–16:30 学习日程与 14:15 提醒，零冲突，自主回读核对。
     - **`V4-02`（PASS，额外交互 0 次）**：6 次工具调用（20.3s），走 Android `calendar.update` 扩展（`DISC-08`），保留固定会议、重排 2 项可移动任务、零冲突，自主回读核对。
     - **`V4-03`（部分通过：仅提议未写库，额外交互 0 次）**：5 次工具调用（12.7s），准确读取联系人与 12 月 24 日日程并给出无冲突时段建议，但模型选择等用户确认后再写日程，如实登记不冒充已写入。
     - **`V4-04`（PASS，额外交互 0 次）**：5 次工具调用（16.3s），综合日历/定位/提醒产出按时间排序的可执行行动清单。
     - **`V4-05`（PASS，额外交互 0 次）**：9 次工具调用（26.3s），建立每周一 09:00 闹钟、自主回读核对，并明确告知系统闹钟无法自动跳过法定节假日。
     - **`V4-06`（PASS，额外交互 0 次）**：14 次工具调用（38.3s），结合 7 天 Health Connect 数据创建 7 条避开固定会议的训练日程。
     - **`V4-07`（PASS，额外交互 0 次）**：11 次工具调用（28.9s），5 天压力测试精确满足每日 120 分钟学习、零冲突、固定会议不移动并自主回读。
     - **`L-05`（PASS，额外交互 0 次）**：8 次工具调用（4 `read_file` + 4 `patch`，11.7s），真实修改多文件 HTML/CSS/SVG/JS 网页项目并通过全部 5 项断言。
   - 测试结束后已彻底清理隔离临时目录，零密钥落盘或入库。
5. **`docs/feature-audit` 事实与索引对账**：
   - 已补齐全部 6 项未完记录及缺失的 27 组任务事实（`docs/feature-audit/facts/remaining-27-tasks.jsonl`），`matrix_facts.py --missing` 返回 **`taskIndex: 150, records: 5095, incomplete: 0, runsWithoutFact: []`**。
   - 已在 `service_http.py` / `service_android.py` 补全 WebRTC WebSocket 与定位系统设置跳转绑定，`matrix.py --refresh` 零报错重建 `ui-final`/`service-final`/`matrix-final`（`review: 0`）。
   - `matrix.py --strict` **诚实返回非零（`EXIT 1`）**：因独立盲审签核目录（`reviews`/`decisions`/`validations`/`checks`）及当前版本锚点与运行记录必须由隔离上下文独立审查代理完成，本轮不自审伪造签核。
6. **仍未覆盖范围（明确单列）**：
   - **L08 真实外部三方服务**：真实 FCM 推送、外部支付/订阅 Portal、真实远端 GitHub `push`/`create-pr`、三方 OAuth/消息渠道与真实满盘 507。
   - **L09 物理 ARM64 真机（Android 14 / 15 / 16）**：硬件 GPU 壁纸模糊、真实麦克风/扬声器全双工 WebRTC 通话、真实 Health Connect/SAF/重启闹钟、API 35/36 Predictive Back 与 6h `dataSync` FGS 运行态。
   - **L10 覆盖升级实机验证与 R8 混淆**：本地已完成签名包与资产校验（`versionCode = 48`），但真机从 `v1.0.8-47` 覆盖升级及开启 `isMinifyEnabled = true` 的独立验证仍待后续专门推进。
   - **独立盲审签核**：需隔离上下文独立代理基于最终提交完成 `docs/feature-audit` 独立复核并推动 `matrix.py --strict` 闭环。

**本轮重点功能与边界收口**

- **Option A（`design/frontend` `50ad32f` 严格回归）**：彻底删除 `GlassTrack.kt` 及全部 `glassSurface`/`HomeNavigationBar`/`foldedAccent` 调用；还原纯哑光 `HermesSegmentedControl`（支持点击、1:1 外部拖动与 LTR/RTL 水平滑动切换，深浅色对比度清晰）；`HermesButton` / `HermesFilterChip` 采用 48dp 触控热区包裹 40dp/32dp 克制视觉体；恢复窄屏 `D-02` 对话优先单栏根布局（无底部 Tab 栏），左历史抽屉（无 `×` 关闭键、含服务器切换、搜索、`私聊/群聊/项目` 分段、Bot 边沿露头轨、132dp 滑出归档/删除、`>=52dp` 绿色勾选未读徽章、四项工作台快链与含 `UpdateDot` 的底栏）与右当前会话抽屉（纯左滑手势、四色上下文占比与 `/compact`）。
- **边界缺陷修复**：修复 WebRTC 实时语音媒体会话接线、直连 WebSocket `session.closed`/`error` 收尾与 `onEnded` 句柄释放、本机回环串联模式网络策略豁免、`LocalActivityResultRegistryOwner` 防崩及麦克风设置直跳；修复技能/插件/MCP 预发送网络策略与 429/epoch 门控；修复定时任务 `jitter_seconds`（0..3600）与 `paused_reason` 排除 PUT；补齐左抽屉「历史」标题、底部工作台快链落位、无项目入口隐藏「项目」分段与会话长按上下文菜单（置顶/重命名/归档/删除），补齐右抽屉 `drawerWidth` 宽度、壁纸、「当前会话」标题与 4 色图例+百分比；以及 API 34 全量压测抓出的 9 项真实问题（永久授权横幅撤权即时关闭、缺 `LocalActivityResultRegistryOwner` 防崩、批量删除权限漂移锁存、Android 14 非线性字号缩放下输入栏参数行堆叠、`ConnectionHeader` 大字号宽度测量、搜索结果置顶防输入法遮挡、定时收件箱详情状态标签语义合并、操作面板键盘 Escape 关闭）。
- **H07 更新检查已定案**：自动检查新版本并及时提醒用户，「自动下载更新」默认关闭且独立可控。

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
