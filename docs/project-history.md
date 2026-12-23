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
