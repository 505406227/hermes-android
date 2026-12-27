# Hermes Android 的来路与关键取舍

公开主线的根提交 `3494e05`（2026 年 12 月 15 日）已是 1.0.1 构建 24。`app/build.gradle.kts` 已启用 Compose，应用当时不含服务器。可用 `git show 3494e05 -- README.md` 复查该快照，无法据此推定项目最初的开发时间。下文区分产品要求与具体版本的做法，验收结论以[开发交接](handoff.md)为准。

## 产品取舍与依据

**H01 · 项目缘起**　作者从连接自己的 Hermes 网关开始，后来加入本机运行。[首启](design-system/plain-language.md#首次使用)简明说明独立开发和非官方身份，致谢 Nous Research 与贡献者，提供由用户主动打开的官方客户端入口。[项目缘起](design-system/plain-language.md#项目缘起)的六段第一人称全文和许可原文长期保留在关于页，见 `AboutHermes.kt` 的 `ProjectStory` 和许可区。

**H02 · 看清进度与结果**　[聊天与工作台](mobile-interface.md#聊天与工作台)要求保留已读原文，补齐缺段并去重。[组件规范](design-system/02-components-and-states.md)第 3.2.1 节将真实执行步骤汇总，展开可看每步状态。断流时即使服务已受理，结果也可能尚未核实。按[服务兼容性](compatibility.md)的「断线、排队和保存」核对原消息回执，不引导重发。

**H03 · 操作不打断阅读**　[移动界面规范](mobile-interface.md#先看完整操作)要求从打开未读、查看任务和文件直到返回原句都能连续操作。[左右拇指](mobile-interface.md#两根拇指操作与组内一致性)分别拉出会话栏和任务栏，复制、发送等触控区至少 48 × 48 dp。折叠不跳屏，复制有反馈，检查列表首尾、拖动中点及反向取消。[窗光](mobile-interface.md#一套视觉语言)用暖白、深墨、钴蓝，暗色用深靛与浅蓝。页头[折面](mobile-interface.md#折面与切换)的配色参考德劳内《城市之窗》和康定斯基《印象 III（音乐会）》，避免覆盖正文、照片和代码。减弱动效时保留手势和明确终态。长段落换行后，单靠滚动距离容易读错行，`f79ec86` 的 `ReadingLine` 用文本块、字符和行内位置找回原句。

**H04 · 保住下一条输入**　仅在授权内预热历史（`MainActivity.kt` 的 `transcripts.prefetch`），慢响应不能覆盖新草稿。[附件须独立核实](design-system/plain-language.md#实施核对)，写入结果不明时先查回执，不盲目重试。`e19dafc` 与当前源码的运行中输入均默认排队，见 [BotProfilePreferences.kt 第 61 行](../app/src/main/java/app/hermes/android/BotProfilePreferences.kt#L61) 的 `RunningInput.Queue`。按 `RunningInput.kt` 的 `delivery` 与 `runningAction`，即使已选插话，也须当前轮支持、输入有文字且不带附件、引用或回复对象，队列未暂停且没有正在提交的插话。符合条件的图片可另选本轮补图或排队。

**H05 · 分清身份与目标**　沿用原版 Webapp 认证和 Gateway 协议。按[连接说明](compatibility.md#第一次连接)与[协作约定](../AGENTS.md)分开判断部署、传输和登录身份。登录 Nous 无法证明已接入托管实例。切换账号或 Bot 后，仍须按原实例、账号、Bot 和会话核对授权与操作对象。

**H06 · 头像与任务状态分开**　`3494e05` 的[头像说明](avatars.md#工作和空闲)记录了站点头像、通用图标、自选静态图片、GIF、动态 WebP 和轮播。默认工作时播放，减弱动效时暂停，工作状态另用文字和状态点说明。

## H07 · 12 月 16 至 18 日，一个应用容纳本机和远端

构建 33 的预览版要分别安装网关和客户端。构建 34 合为一个应用，网关保留独立进程。对比 `9b60ead` 和 `292290a` 的 `docs/local-gateway.md` 与 `settings.gradle.kts`。本机运行指 Hermes 进程在手机上，模型请求仍可能发给外部服务。

`11e7482` 记录构建 41 的更新方案。按[安装和更新](android.md#安装和更新)记载，构建 44 起检查和提醒独立于「自动更新」开关。开关默认关闭，只控制不计费网络下的自动下载，安装仍须用户确认。用户已于 2026 年 12 月 23 日明确：应用应自动检查是否有更新并及时提醒用户，是否允许自动下载更新（“自动更新”）保持为默认关闭的独立可控开关；当前运行表现仍按目标构建另验。`de4855c` 的 `docs/handoff-46.md` 和 `SessionBubble.kt` 明确气泡绑定原一对一会话。打开气泡不授予读屏或操作权限，关闭气泡也不停止原任务。

## H08 · 12 月 20 至 22 日，统一主线和授权边界

12 月 19 日的 `c4db5bd` 将构建 46 的最低系统从 API 26 提到 34。`50ea1bc` 对齐 Hermes Agent 1.0.8。`592a860` 清理旧系统兼容分支，仍须保留原版服务的必要兼容。`f30192f` 的 `AGENTS.md` 明确只维护公开 `main`，同期交接记录 R01 至 R28 和 U01 至 U22。`501ce46` 为[全量任务书](desktop-feature-parity.md)追加架构和历史对账要求，原有未完成项、桌面端实际能力和移动端需求一并追踪，优先级只决定顺序。

早期手机协助需要留在限时的一对一会话里逐次确认，见 `75f581a` 的 `MobileActionWindow.kt`。为支持授权内连续操作，`7e35b14` 将能力、授权与模型决策分开，`8e234f8` 引入 `MobileGrantPolicyEngine`。[产品哲学](product-philosophy.md)要求系统提示词只陈述设备和环境事实，执行层检查权限。目标明确、授权充分时力求零次额外操作。回读与设备终态按[真实任务模板](mobile-task-acceptance.md)记录。

## H09 · 12 月 22 至 23 日，重新组织日常入口与回归纯哑光设计基线

`0da167f` 合并主线 `04fa925` 与设计分支 `50ad32f` 时，曾一度带入旧版玻璃栏（`GlassTrack`、`glassSurface`）与窄屏 4 栏底部玻璃导航。2026 年 12 月 23 日用户在设计走查后明确拍板 **Option A（严格对齐 `design/frontend` `50ad32f`）** 与第一设计准则：**一切面向用户与 Agent 的人机协作快速判断，若用户无法快速下判断而被无效信息淹没即属设计失败**。

据此落实以下替代与统一（替代 `0da167f` 期的底部玻璃栏与玻璃材质）：
- **零玻璃材质与纯哑光 M3 Expressive 层次**：彻底移除 `GlassTrack.kt` 与 `Modifier.glassSurface`、`foldedAccent`；`HermesSegmentedControl` 恢复为 `surfaceContainer` 哑光底轨 + `surface` 1dp 微抬升激活态；按钮与筛选芯片遵循 `01-foundations.md`（视觉高 40dp / 32dp，外层保留 48dp 无障碍触控热区）；`foldedHeader` 仅限窗光（Window）主题顶栏 `≤10%` 极淡点缀并在极简或减弱动效下关闭。
- **恢复 `D-02` 窄屏聊天优先根布局**：窄屏（`<600dp`）取消底部 Tab 栏，启动直达聊天；左抽屉「历史」（86% 宽 / 横屏上限 340dp、右侧 28dp 圆角、零 `×` 关闭按钮）承接服务器下拉、统一搜索、私聊/群聊/项目分段（极简模式隐藏）、Bot Edge-Peek 筛选、132dp 左滑归档/删除、可拖消绿勾未读角标、全局工作台快捷入口（动态/资料/定时/看板）与底部默认 Bot/设置栏；右抽屉「当前会话」（无顶栏入口、无 `×` 关闭按钮、纯左滑手势，极简模式隐藏）承接 4 色上下文拆解 + `/compact`、子任务、产出与定时任务；中宽屏（`>=600dp`）以纯哑光导航轨与 `SplitWorkspaceLayout` 自适应展开。
- **保留既定边界**：D-01（非服务端动作在审批卡与工具步骤展示克制 `DeviceBadge`，悬浮气泡正文无后缀）、D-03（`2/3` 边界气泡 + `FLAG_SECURE` 前台 `SessionReplyActivity`）、D-04（`极简` 命名）、D-05（唯一 `HermesThemePackSpec`，无旧主题迁移）、D-06（首启不捆绑设备授权与[按需引导](design-system/guidance.md)）及全部 `C-18` 模块、`R01–R28`、`U01–U22` 保持完整。

网络问题依[协作约定](../AGENTS.md)按动作判断。外部服务失败时保留可用的本机功能和草稿，恢复连接或授权不能自动补发或续做。各项分层验收证据（JVM 单测、API 34 模拟器、隔离原版 Hermes + 真实大模型 L07、静态与签名发布校验）见[开发交接](handoff.md)与[覆盖矩阵](feature-coverage.md)。

## H10 · 12 月 24 日，精简协作界面、升级应用内更新并贯通手机自主操控（构建 49）

2026 年 12 月 24 日在 41 屏 API 34 视觉走查与两轮独立盲审后，对高频交互、应用内更新与手机自主能力做以下用户拍板与工程替代：

- **输入栏、搜索与双抽屉交互收敛（用户决策）**：以无空隙双行输入栏替代旧三行大块输入栏；以就地输入栏变形审批/澄清与去卡片化错误/回退轻提示（未确认文案退回输入框草稿、绝不自动重发）替代叠加底部弹窗、`ServerQueueHeldRow` 外框、`ErrorRecoveryCard` 及 H22 嵌套确认弹窗；移除消息「填入其他应用」与零调用的 `GlobalRunCapsule`，将 MoA 参考草稿默认折叠置于回复上方；以空闲自动隐藏的纯滚动时间线滑轨和顶栏原地向下展开搜索替代底部搜索弹窗与点击滑轨弹窗；左抽屉去除「历史」标题、恢复抽屉内「项目」分段并以 `[全部]` 就地变形未读红球 + 贝塞尔水滴拉断替代旧角标；右抽屉默认展开 4 色上下文卡与两段红字原地压缩、承接 `/btw` 与后台任务；引导页改称「本地 / 服务器」并采用底部吸底主按钮，移除「先写问题」与冗余说明墙。
- **应用内更新持久化与会话安装（工程选择）**：将待安装 APK 迁出易被清理的缓存目录至 `files-path`（兼容旧缓存迁移），接入 `AppUpdateDownloadService`（`dataSync` 前台服务与 Android 15/16 `onTimeout` 暂停钩子）、`PackageInstaller.Session` 安装、未知来源授权返回自动续装与后台 BAL 安装确认通知兜底。
- **APK Shell 与自然语言手机/本应用操控（产品哲学落地）**：替代过去无策略接线导致每次仅能点「允许一次」以及硬编码封禁本应用与系统界面的旧限制。`PhonePermissions` 绑定当前账号/Bot 持久化授权策略，未授权回退提供三档授权并按工具类严格限权；开放 `DEVICE_EXECUTION`（屏幕与界面操控）持久化授权与自动同步注册、`DURING_TASK` 会话/任务作用域，并以硬安全底线（永久拦截权限控制器/安装器/输入法、`SelfAppControlGuard` 保护全部 14 处授权与审批界面、`handOver` 敏感文案拦截及 `root.sensitive()` 密码框保护）防止自提权；重写 `#27` 手机能力页，去除免责长文与未实现的「通知与投递」占位。

上述改动已通过 274 套件 / 2,032 项 JVM 单元测试、Android Lint 0 错误、ktlint 0 错误、120/120 与 40/40 API 34 模拟器回归、41 屏渲染核验及两轮独立盲审 **GO**；物理 ARM64 真机、外部三方服务与 R8 混淆仍在[开发交接](handoff.md#当前状态)中单列待验。

## H11 · 12 月 25 日，设置首页 IA 重整、内联单开关与防自提权硬底线（构建 50）

2026 年 12 月 25 日围绕「1 秒扫视即懂、零折叠漂移、高危设置硬防护、高频聊天零遮挡」完成以下用户拍板与工程替代（替代构建 49 的内联手风琴、右上角搜索图标及多开关操控授权入口）：

- **设置首页 IA 重整（用户决策）**：采用置顶服务器 Hero 卡直达统一 `servers`、4 组全扁平卡片与 6 个通用数据驱动 `SettingsSubgroupPage`（零 `∨` 手风琴、零手写 `*_hub` 页面），消除「密钥」术语撞车（`VaultAndConfig` 改称「高级环境配置」，UI 文案零「密钥」），竖屏搜索移至底栏拇指区胶囊（宽屏左栏顶部，极矮横屏 inline 顶栏），补齐本地页索引与口语搜索词，保持 `UsageMode.Minimal` 4 行不变与关于页全部永久署名。
- **零额外弹窗「允许操控手机」与硬安全封禁（安全与产品决策）**：以单一原地开关替代分散授权入口；收紧 `buildUnifiedPhoneControlGrant` 使 `allowSystemUiControl = false`，无条件硬封禁系统设置、SystemUI、VPN 对话框、`android`、安装器、权限控制器与默认输入法；`SelfAppControlGuard.ProtectScreen()` 扩覆盖至设置首页及全部 17 处高敏感组件（含远程模式 `RelaySettings`），普通外观/语音/聊天/工作台页仍允许授权内辅助操作；授权执行记录保留全部未终态条目并按 `+50` 分页，多 Bot 用量汇总以 `Semaphore(4)` 取代隐式 `.take(8)` 截断。
- **高频对话体验与冷启加载（用户决策与工程选择）**：空输入 `session.suggestion` 采用 0dp 额外行高四态内联占位（失焦右侧直发 `↑` 并播报「发送建议内容」，聚焦后尾部出现紧致热区「填入」并切回麦克风）；顶栏支持点击标题原地变形改名（绑定稳定 `renameSessionKey`、`rememberUpdatedState` 与 `48.dp` 确认/取消按钮）；引入冷启窗体主题、`LastKnownModelSnapshotStore` 与纯哑光 `HermesShimmer` 实现乐观缓存与无闪烁加载。

上述改动已通过 275 套件 / 2,037 项 JVM 单测、Lint 0 错、ktlint 0 错、Python 全套件（`71` / `30` / `53` / `16`）、57/57 API 34 设备测试、74/74 PNG 独立高清视觉审阅与 Round 2 隔离盲审 **GO**；物理 ARM64 真机、外部三方服务与 R8 混淆仍在[开发交接](handoff.md#当前状态)中单列待验。

## H12 · 12 月 26 日，极简悬浮气泡 V3 定稿（用户决策）

2026 年 12 月 26 日在高保真交互预览 V1→V3 三轮走查后，用户拍板极简悬浮气泡 V3（替代旧 `D-03` 中「顶部常驻状态标签 + 底部常驻回复条 + 大按钮再弹 Sheet 处理审批」的方案）：

- **零解释性冗余 chrome**：去除顶部「思考中 / 处理中 / 回复中 / 待审批 / 待确认」文字标注、小圆点、分割线、常驻「回复…」底栏与右侧滚动条；纯思考态仅留三个哑光呼吸点 `···`。
- **顶底双隐形边缘可拖 + 底露半行渐隐**：上下两条 `14dp` 隐形边缘均支持拖动吸边、双击/甩边折叠贴边与拖底关闭；长文溢出时底部自然露半行并叠加 `28dp` 内缩 `1dp` 哑光渐隐（不遮盖圆角发丝描边）引导下滑，滑到底部自动隐藏。
- **轻点正文展开极简输入栏**：默认阅读态零打扰，轻点中间正文（与滑动手势分离）在底部展开单个 `[回复…  🎤/↑]` 胶囊；空输入显示麦克风（直接启动语音听写，不自动发送，缺权限则平滑落入 `SessionReplyActivity`），非空原地切换为发送图标；`TYPE_ACCESSIBILITY_OVERLAY` 因系统限制仍由 `SessionReplyActivity` 承接全部内联输入。
- **审批与待确认气泡内直点**：含具体目标字段（`command`/`path`/`sanitizedHost`）、已净化（先统一换行/空格分隔并去除 BiDi/控制符/不可见格式符再脱敏）、完整未溢出且未处紧视口/部分遮挡的普通单次审批直接在气泡底部并排渲染 `[拒绝]` / `[允许]`（代码 diff、预览不完整、无具体目标或摘要溢出均安全路由至 `[查看修改]` / `[查看详情]` 打开原会话），无重复/空标签的单选非批量待确认直接渲染选项胶囊，全部继续走 `answerNativeApproval` / `answerNativeClarificationWithDrafts` 单飞授权链，并完整保留 `FLAG_SECURE`、`filterTouchesWhenObscured`、累加式 `FLAG_WINDOW_IS_PARTIALLY_OBSCURED` 防劫持、`covers()` 防自点与锁屏/切账号/撤权即刻销毁。

## H13 · 12 月 26 日，升级上游 `v1.1.1` 并执行选项 1 旧端一刀切（用户决策）

2026 年 12 月 26 日上游 `NousResearch/hermes-agent` 发布 `v1.1.1` 后，用户拍板采用方案 A（全面对齐 `v1.1.1`）与选项 1 兼容边界（不做多版本历史迁移债，轻量尽力读取）：

- **认证与撤销（`#175946`）**：`NativeCredentials` 与 Keystore 增可选 `loginId`（缺失默认 `null`，无旧迁移债）；从 `/auth/native/token` 与 `/auth/native/refresh` 响应头捕获 `X-Hermes-Login-Id`（优先级：`X-Hermes-Login-Id` 单值头 > 响应体 `login_id` > `fallbackLoginId`）；仅在用户主动退出/移除站点时于 `Dispatchers.IO` 限 3 秒尽力调用 `POST /auth/native/logout`，绝不阻塞离线本地清除。
- **设备桥接与 `< v1.1.1` 升级提示**：对齐 `device_bridge_allowlist`、`on_profiles`、`connection_id`（含 `mode: "off"` 断开报文）；移除设备桥接的 `onlyProfile` 与 `refreshLegacyPhoneAccess()`/`invalidateLegacyPhoneAccess()`，低于 `v1.1.1`（缺少 `allowlist`/`profiles`/`connections`）的远端服务返回 `GuideRouteStatus.UpgradeRequired` 并提示先执行 `hermes update`；**保留 `NativeChatContract.PlainDesktop`**（`v1.1.1` 独立 `hermes dashboard` 仍在用）及定时任务界面 `onlyProfile` 筛选。
- **审批、实时语音与技能对齐**：完整审查页与悬浮气泡均渲染 `runs_on`、`boundary`（含 `host_access`、`source` 与路径预览）、`why`、`rule_proposal`、`effect`（含 `对象/账号/是否可撤销：未知` 显式标注）、`jobs` 与 `jobsUnavailable` 提示（气泡端对 `edit`/`editUnavailable`、`host_access`、`scope=host`/`device`/`unknown`、`listed` 路径超 2 项或单项超 60 字、`availability=unavailable`/`unknown`、`network=unrestricted`/`unknown`、`effect`、`jobs`/`jobsUnavailable` 及超长截断占位字段统一路由至完整会话 `[查看详情]`/`[查看修改]`）；`approval.respond` 区分双契约 `include` 语义（`deny` 与无 `jobs` 卡片可省略 `include`；`PlainDesktop` 允许 `[]` 保留 0 项；`SessionAuthority` 要求非空 `include` 才可放行带 `jobs` 卡片、拒绝 `[]`；客户端两套契约对非拒绝的带 `jobs` 卡片均禁止省略 `include`，畸形或不完整的 `jobs` 经 `jobsUnavailable` 强制仅允许拒绝）并收敛仅限 `PlainDesktop` 的 `approval.save_rule`（8 态，协议层已就绪、待界面入口接入）；实时语音同步 `gpt-live-1.2` 模型序常量与 `auto_candidates` 解析（含 `gpt-live`/`grok-live`/`gemini-live`，排除 opt-in 的 `elevenlabs-live`）；移除已废弃技能源 `skills-sh`/`skills.sh`/`clawhub` 并对 `SkillRevoked` HTTP `409` 给出脱敏提示。

## H14 · 12 月 26 日，按使用习惯安排会话菜单和设置

用户希望初次打开就能学会聊天，也能快速选择常用入口。延续 H11 的设置分组和独立授权，调整会话右上角与设置首页的展开程度。首屏保留两个连接入口、来源说明和致谢，入门指南可跳过，也可在标准界面的「使用指南」重看。

工程上采用[简洁、进阶、完整三档菜单布局](design-system/guidance.md#首次使用与快捷设置)，默认简洁。选择保存在本机，适用于所有账号的标准界面。改布局只调整入口位置，已有的极简私聊模式、模型、通知和权限各自独立。会话归档紧邻聊天偏好，系统提示词归入「AI 助手」。

验收分别核对菜单和设置路径、窗口尺寸变化、关闭与返回、账户切换和删除确认。合成会话用于复核目标变化和重复点击，真实服务、真机读屏及升级行为独立登记在[覆盖矩阵](feature-coverage.md)。

模拟器复核时，从主题或助手管理返回会丢失指南的展开状态。`cdd176a` 让同一次访问沿用原状态，另开指南时重新核对当前对话。独立连接页也能查看指南，切换菜单布局保留常规设置的阅读位置。改名时短暂断线可保留输入，恢复后由用户手动保存。搜索只命中旧编号或权限变化时，需重新核对改名和删除的对象。Android 14 模拟器复测通过，完整覆盖范围见[覆盖矩阵](feature-coverage.md)。

## H15 · 12 月 27 至 28 日，分享默认图片渲染、全应用去冗余与 `v1.1.1-51` 发布节奏

用户在预览分享截图后指出 SVG/HTML 代码回退问题并要求默认落在渲染好的「图片」页；随后在全套界面截图审查中指出欢迎页、连接页和设置页重新塞入了大量无效元信息（免责声明墙、入门教程、静态功能清单副标题）。据此落实两项产品决定与一轮工程收口：

- **分享预览默认「图片」渲染**：接入 AndroidSVG 矢量图渲染、离线 CSP 沙盒 WebView HTML 光栅化与 LaTeX 数学公式渲染（`db375af`），默认直接打开渲染后的图片页。
- **全应用去冗余与永久文案检查门禁**：保留非官方身份声明、Nous 致谢、官方移动客户端入口、六段第一人称缘起及隐私/安全披露，精简欢迎页与连接页说明墙、设置项静态介绍副标题与冗余提示语，并新增 `scripts/ui_copy_audit.py` 自动扫描（`f7067cc`，5,415 条 `FLAGGED=0`）。18 张全新 API 34 截图经用户人工确认通过。
- **先推基线、按里程碑发版（用户决策）**：实测对齐未打补丁原版 Hermes `v1.1.1`（`4f198968`）双端并发 `7/7` 全通（手机退出仅失效手机端 `200/401/200/200`）、`L07` `5/7`、`RealWorld` `2/3`（零泄密、零越权付款）。用户拍板先推送 `v1.1.1-51`（`versionCode = 51`），通过协作板与 Astra 协调正式签名打包；`5C–5I`、2 项样式级 Lint 提示及 `task1`/`task4`/`rw_long1` 手机操控边角保留在下一轮打磨积攒至里程碑后再发新版。

## H16 · 12 月 28 日，里程碑打磨 `v1.1.1-52`：像素级手机操控、线性文案门禁、模型选择器与非历史会话修复

继 `v1.1.1-51`（`1f8607e`）正式签名发布后，分四批（Wave 1–3.5）持续打磨并结合 Astra 协作审查完成里程碑 `v1.1.1-52`（`versionCode = 52`）：

- **Wave 1（`1a13a8b`）**：将 `scripts/ui_copy_audit.py` 重写为单遍线性 Kotlin 词法扫描（`8/8` 单测、`4,694` 条 `FLAGGED=0`），修复搜索分支隔离并合入 9 语一致、目录短片段匹配、SVG 分享还原与 `summary-wrap` 换行。
- **Wave 2（`a0482fa`）**：根治 `task1`/`task4`/`rw_long3` 三处真机操控根因——新增元素级 `Bitmap.boxDigests()` 消除流式文本与倒计时同瓦片误判、`GuideTargetRead.sameSafePlainButton()` 与 SOM `NeedsReverify` 单次重读不重放、可点击标题上限放宽至 `240` 字并统一 `fullLabelDigest`、补齐 `#408` 双端拖拽证明与下单拦截词库、精细区分提醒讨论与真实验证码输入框。
- **Wave 3（`c8b248a`）与 Wave 3.5（`0aea245`）**：合入生产 `PhoneModelPicker`（`NEXT-O`，保留 18 屏去冗余并冻结输入法前高度）；合入 `NEXT-S` 恢复群聊与纯本机草稿导航并加固 `composerSlot`/可见性边界；合入 `#838`/`#844`/`#845` 提升 `GuideTargetRead` 作用域、先消歧再校验长文本摘要、拒绝刷新后自身文本变空的摘要跳过，并新增 `GuideVisualPixelDeviceTest`。测试修复 `3a7e038` 对齐 Compose 2026 离树 `OnClick` 约定。
- **验证成果**：四批独立冷盲审全部 `GO (0C/0H/0M)`；Lint 保持 `0F/0E/0DL` 且警告降至 `238`（较 `v1.1.1-51` `-3`）；JVM `323/323`（`2,748/2,748`）；API 34 模拟器 `18/18` 套件（`205/205` 项）全过与 `18/18` 新截图核验通过；隔离原版 `v1.1.1` Round 3 双端 `7/7`、`L07` 由 `5/7` 升至 **`7/7`**（`task1` 与 `task4` 均转绿，零泄密、零越权开关）；`RealWorld` `2/3`（`rw_long1` 已领券选配加购至 `¥279` 仅差最后分享点击、`rw_long3` 已跳转打开 Fossify Notes 新建笔记弹窗，二者均 `errors=[]` 受云端模型 300s 延迟预算所限）。L08/L09/R8 `isMinifyEnabled = true`/物理覆盖升级仍诚实单列未覆盖；Astra `NEXT-P/Q/R` 留待下一轮。
