# Hermes Android Jetpack Compose 组件架构与状态矩阵规范（02）

> **基线来源**：视觉与交互遵循 Hermes 移动端交互设计基线（导航壳层、聊天与输入、群聊/分享/登录、设置与设备能力、悬浮气泡、四层引导及 12 态弹性/9 类极端内容模块）；功能完整性与安全边界对齐 `hermes-android` 生产代码库（Android 14 / API 34+，Material 3 Expressive，Jetpack Compose，参见 [`docs/handoff.md`](../handoff.md) 与 [`docs/mobile-interface.md`](../mobile-interface.md)）。
> **对应 Kotlin 实现**：[`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt)（包名 `app.hermes.android.designsystem`）。

---

## 1. 全局设计契约与组件分类总览

### 1.1 全局硬性约束（全组件继承）

| 约束项 | 数值 / 规则 | Compose 实现要点 |
|---|---|---|
| **最小触控热区** | `>= 48dp × 48dp`（视觉图标可紧凑为 `36dp–44dp`，但外层点击热区必须补齐 `HandTarget = 48.dp`） | `Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)` 或外层 `Box(Modifier.size(48.dp))` |
| **隐式滚动与 Peek** | 手机端零可见滚动条；横向轨道由容器边界自然裁切下一项完整卡片露出 **15%–30%**，尾部留 `16dp` 保证末项完整可达；禁止均分压缩、禁止左右箭头、禁止「左滑查看更多」 | `LazyRow` / `horizontalScroll` 禁绘滚动条；卡片采用固定最小宽或 `clamp` 比例宽，`contentPadding = PaddingValues(horizontal = 16.dp)` |
| **数字排版** | 所有计数、倒计时、时间、百分比、token、速率、行号、尺寸强制等宽数字 | `fontFeatureSettings = "tnum"`（对应 `HermesDesign.typography` / `.tabular()`） |
| **系统字号缩放** | 支持 `1.0x / 1.15x / 1.30x / 1.45x`；高度使用 `heightIn(min = ...)` 而非硬编码 `height(...)`；`>= 1.30x` 允许操作行 `FlowRow` 折行与副标题 2 行截断 | 严禁写死固定像素高度裁剪大字号文本 |
| **文案与视觉红线** | 1. **执行设备标注（D-01 已拍板）**：移除全局 `stripDeviceSuffix()`，非服务端设备动作在审批卡与展开执行步骤中以克制描边胶囊 `DeviceBadge` 标注（`这台手机`/`用户设备`/`含手机操作`），被动悬浮气泡正文保持零后缀纯净；2. 悬浮气泡严禁 Bot 头像/名称、`已完成 N 步`、常驻 `×` 与成功 Toast（生产落地按 **D-03 已拍板** 采用混合原生前台 `SessionReplyActivity`）；3. 抽屉零 `×` 关闭按钮（Compact 手机端按 **D-02 已拍板** 采用聊天优先根壳）；4. 斜杠面板零 `/shell`；5. 审批/澄清就地折叠居中分隔线，严禁伪造用户消息气泡；6. 统一术语：`Bot / 历史 / 当前会话 / 会话 / 轮 / 编辑并重发 / 重新生成 / 重发 / 服务商 / 思考深度 / 悬浮气泡 / 手机操控 / 共享信息 / 共享文件夹 / 已保留 / tok/s / 极简模式（D-04 已拍板）` | 所有状态与文案收口至不可变 UI Model 与常量字典 |
| **权限与离线不变式** | 撤权立即停止受限操作并取消待处理手机审批；恢复权限、恢复联网或重新登录后**绝不自动补发或续做**；离线与切页必须完整保留草稿、附件、待发队列与阅读位置 | 权限状态变化由单一领域层驱动，UI 仅渲染当前状态并要求用户显式确认 |

### 1.2 组件分类体系（7 大域 · 35 核心组件）

| 域 | 核心组件 | Compose 公开符号 / 生产映射 |
|---|---|---|
| **A. 导航与壳层** | 顶栏、分段控制器、左抽屉（历史）、右抽屉（当前会话）、滑动会话行、可拖拽未读角标 | `HermesTopBar`、`HermesSegmentedControl`（映射 `TopBar.kt`、`HermesPageTopBar.kt`、`SessionSidebar.kt`、`ChatSidePanel.kt`） |
| **B. 聊天与输入** | 用户/Bot 消息块、失败重发行、内联重写输入栏、主输入栏、待发队列栈、审批/澄清停靠区、斜杠命令浮层、`@` 点名浮层、6 表情回应栏 | 映射 `ChatComposer.kt`、`InlineRewrite.kt`、`ChatPromptDock.kt`、`ConversationNotice.kt` |
| **C. 弹性界面状态（12 态）** | 顶部状态横幅、骨架屏闪烁占位、空态卡片、部分成功分项重试卡、长时运行实时计时头、主动中断底部恢复条 | `HermesStateBanner`、`HermesStateTone`、`HermesSkeletonShimmer`、`HermesEmptyState`、`HermesPartialBatchCard`、`HermesLongRunningHeader`、`HermesStoppedReplyFooter` |
| **D. 极端内容渲染（9 类）** | 完整标题查看弹窗、中间省略文件名、受限代码块、固定首列超宽表格、多图网格与缩放画廊、有界附件 Peek 轨道、28 并行子任务面板、38 模型目录选择器、中英混排断行正文 | `HermesPeekHorizontalRow`、`HermesMiddleEllipsisText`、`HermesBoundedCodeBlock`、`HermesWideTableContainer`、`HermesPhotoGrid`、`HermesAttachmentPeekRail`、`HermesParallelTasksPanel`（映射 `ModelCatalogPickerSheet.kt`） |
| **E. 悬浮气泡** | 贴边手柄、思考三点、单行动作态、逐字打字机正文、轻点操作底栏、原地键盘输入、顺序审批/澄清卡、拖拽底栏磁吸关闭靶 | `HermesBubbleBoundsSpec`、`HermesBubbleState`（映射 `SessionBubble.kt`、`SessionBubbleHost.kt`） |
| **F. 四层新用户引导** | 2 步配置向导（D-06 已拍板）、3 步实操引导、多孔 `EvenOdd` 聚光灯遮罩、双趟测量锚定提示卡、8 项渐进式轻提示、设置引导中心 | `HermesUsageMode`、`HermesSetupWizardStep`、`HermesSpotlightOverlay`、`HermesCoachMarkCard`、`HermesOnboardingTipId`（映射 `PhoneGatewaySheet.kt`） |
| **G. 设置与设备能力** | 双热区分裂开关行、总控开关横幅、4 区域独立壁纸隔离层、滚动位置保持列表 | 映射 `HermesSurface.kt`、`HermesDesignSystem.kt`、`ControlAvailability.kt` |

---

## 2. 全量 16 态交互与视觉状态矩阵

所有交互与容器组件必须对下表 16 种状态具备确定性视觉、触控与无障碍行为，严禁出现未定义悬空态或静默无响应态：

| # | 状态枚举 (`HermesComponentState`) | 视觉表现（Token 角色） | 交互行为与触控规则 | 典型触发组件 |
|---|---|---|---|---|
| 1 | `Default` | 常规色调层级表面（`surface` / `surfaceContainerLow` / `surfaceContainer`），文字 `onSurface` / `onSurfaceVariant` | 完整可点击、可滑动、可长按；热区 `>= 48dp` | 全部常态组件 |
| 2 | `Pressed` | 轻缩放 `scale = 0.96f–0.985f`（图标 `0.92f`）、透明度 `0.82f` 或背景抬升一级至 `surfaceContainerHigh`（`ReducedMotion` 下 `snap()` 无动画） | 指针按下即时反馈；拖拽启动后让位给手势状态 | `HermesButton`、`HermesIconButton`、`HermesListRow`、卡片、气泡 |
| 3 | `Focused` | 输入框描边切为 `1.5dp primary`、底色切为 `surface`；键盘/无障碍焦点保留可见轮廓 | 输入聚焦自动收起队列展开与附件面板；支持外接键盘导航 | 输入框、搜索栏、重写输入栏、向导表单 |
| 4 | `Selected` | 导航项/分段标签用 `secondaryContainer + onSecondaryContainer`；芯片/模型行/选项/单选卡用 `primaryContainer + onPrimaryContainer + SemiBold`；强选态配 `1.5dp primary` 描边 | `Role.Tab` / `Role.RadioButton` 语义 `selected = true`；重复点击筛选芯片可取消 | `HermesSegmentedControl`、左抽屉选中行、澄清选项、模型行、回应胶囊 |
| 5 | `Disabled` | 整体透明度 `0.38f–0.46f`，关闭缩放按压反馈，文字/图标降饱和；受限设置区块 `alpha = 0.46f` | `enabled = false` 不触发动作；若为能力受限项需给出 `ControlIssue` 原因提示（如「模型不支持」） | 无思考模型按钮、禁用斜杠命令、关闭手机操控后的子项 |
| 6 | `Loading` | 线性微光骨架条 `surfaceContainer -> surfaceContainerHigh -> surfaceContainer`（`1450ms` 循环，`ReducedMotion` 静态单色）+ 顶部中性横幅脉冲点 | 保持壳层可导航；必须提供「查看缓存」与「取消」逃生出口，不阻塞返回 | 会话加载、左右抽屉同步、模型目录拉取、提交中按钮 |
| 7 | `Error` | 容器 `errorContainer` + 文字 `onErrorContainer` + 操作按钮 `surfaceContainerLowest` 底 `error` 强调字 | 完整保留本机缓存与用户输入；提供「重试 / 重发 / 编辑 / 移除」显式恢复，严禁丢失草稿 | `ErrorRetryRow`、历史/预览/模型加载失败卡、上传/导出失败 |
| 8 | `Offline` | 顶部中性横幅 `surfaceContainerHigh` + 边框 `outlineVariant` + 「仅本地缓存」胶囊；服务器状态点灰化 `outline` | 允许查看缓存、编辑草稿、查阅本地设置；发送与云端探活门控，暂停待发队列；联网后弹出 `Ok` 横幅但**不自动续发** | `HermesStateBanner(Neutral)`、离线输入门控、服务器切换器 |
| 9 | `WeakNetwork` | 顶部 `warnContainer` 横幅（「延迟较高 · 约 1.8s」）；输入栏上方进度条显示 `% + KB/s` 与「取消上传」；已发消息附「送达待核」胶囊 + 「核对结果」卡 | 禁止盲目重复发送；引导先点击「核对结果」确认远端回执，再决定是否重发 | `HermesStateBanner(Warn)`、慢上传条、送达待核卡 |
| 10 | `NoPermission` | 顶部 `warnContainer` 权限横幅列明缺失项与「去开启」；对话内受限能力以虚线描边 `1dp dashed outline` 灰胶囊 `alpha = 0.72f` 呈现；只读群聊展示锁图标横幅 | 撤权瞬间取消未完成手机审批并阻断执行；开启权限后展示 `Ok` 横幅但明确「旧操作不会自动续做」 | `手机操控` / `共享信息` 开关、受限能力胶囊、只读群聊 |
| 11 | `AuthExpired` | 顶部 `errorContainer` 横幅「登录授权已过期」+ 「重新登录」主按钮；发送按钮门控降透明 `0.58f` | 阻断发送与同步，但 **100% 保留草稿与全部附件**；重新登录表单/弹层通过后回到原会话，由用户手动发送 | `HermesStateBanner(Error)`、重新登录 BottomSheet |
| 12 | `PartialSuccess` | 汇总卡片带 `ok/total` 计数胶囊 + 分项状态列表（成功绿点 `ok` / 失败红点 `error` + 红框描边 / 重试中脉冲蓝点 `primary`） | 仅对失败项显示单项「重试」与汇总「仅重试失败项（N）」，**绝不重复上传/触发已成功项**；提供「忽略失败项继续」 | `HermesPartialBatchCard`（多附件上传、多 Bot 群聊响应） |
| 13 | `LongRunning` | 顶部 `primaryContainer` 实时横幅 + 脉冲蓝点 + 等宽实时计时胶囊（`M 分 SS 秒`）+ 步骤进度 + 「转悬浮气泡 / 查看进度」；输入栏上方提供「排队 / 插话」速切条 | **严禁劫持消息流滚动位置**，允许自由上翻阅读；随时可一键转悬浮气泡或在输入栏排队/插话 | `HermesLongRunningHeader`、运行中发送模式条、悬浮气泡 |
| 14 | `UserInterrupted` | 紧贴截断正文底部的「已停止生成」胶囊（`surfaceContainerHigh`）+ 「继续 / 重新生成」按钮；若涉及本机操作则附 `warnContainer` 卡片「本机手机操作已停止」+「核对远端状态」 | 完整保留已生成的半截正文；若存在待发队列则自动暂停队列并标「已暂停」供用户核对后手动「继续」 | `HermesStoppedReplyFooter`、停止提示、暂停队列卡 |
| 15 | `Empty` | 居中圆角卡 `20dp`（`surfaceContainerLow`）含 `46dp` 主色图标圆底、标题 `15sp SemiBold`、说明 `12.5sp`（宽限 `260dp`）及主/次操作按钮；新会话空态含品牌徽章 + 标题 + 横向 Peek 快捷词 | 始终给出明确下一步单一主 CTA（如「发起新对话」「导入文件」「新建群聊」），不留白屏死胡同 | `HermesEmptyState`、新会话空态、统计空态、抽屉空搜索 |
| 16 | `ReadOnly` | 输入栏收敛为单行胶囊 `opacity = 0.72f`，左锁图标 + 禁用文本域占位 `Telegram · 只读`（或渠道名）；隐藏编辑/回应/分支/重生成按钮；右抽屉压缩按钮禁用 | 允许复制、朗读、分享、搜索与查看历史；拦截删除、归档、重写、压缩与发送并提示只读 | 外部同步渠道会话、只读群聊、已归档只读预览 |

---

## 3. 组件分组详细规格

### 3.1 导航与壳层（Navigation & Chrome）

#### 3.1.1 `HermesTopBar`（私聊 / 群聊 / 子页顶栏）
- **结构解剖（Anatomy）**：
  - 高度：`minHeight = 56.dp`（横屏或分屏短高 `heightDp <= 450dp` 收敛至 `44.dp–48.dp`；`fontScale >= 1.15x` 允许高度自适应增长防裁剪）。
  - 水平内边距：`8.dp`（`360dp` 窄屏 `6.dp`），严格套用 `WindowInsets.displayCutout.only(Horizontal)`。
  - **三栏对称网格**：
    - `leadingSlot`（`minWidth = 48.dp`，对称态 `88.dp` / `96.dp`）：菜单键（私聊/群聊）或返回键（子页），可选 `7.dp` 未读定时收件箱角标点。
    - `centerSlot`（`Modifier.weight(1f)`，水平居中）：
      - 主标题：`16sp SemiBold`，`maxLines = 1`，`TextOverflow.Ellipsis`。当字符数 `> 20` 或实际测量发生视觉截断时自动启用 **Tap-to-Peek**：点击主标题弹出 `FullTitlePeekDialog`（展示完整可滚动标题、总字符数 `tabular-nums`、「复制标题」与「关闭」）。
      - 副标题行：`11.5sp onSurfaceVariant`，依次展示 `16dp` 迷你 Bot 头像（运行中带轻微浮动）、Bot 名称（可省略）、以及状态指示（`6dp` 脉冲点 + 状态文，如 `运行中` 为 `primary`，等待审批/澄清统一显示 `等你处理` + `warning` 琥珀色，绝不截断状态文）。横屏模式下中心区切换为横向 `Row(gap = 10.dp)` 节省垂直高度。
    - `trailingSlot`（右对齐，与左侧对称）：
      - **新建会话 `+` 按钮**：**空白新会话（`isFreshNewChat == true`）时隐藏 `+` 按钮**，避免无意义重复点按；已有内容会话与群聊显示 `+`。
      - **更多 `⋮` 按钮**：打开当前会话/群聊操作菜单。
      - **零右抽屉入口按钮**：顶栏绝不放置右抽屉开关按钮。
- **滚动状态**：`scrolled == true` 时底色平滑过渡 `surface -> surfaceContainerLow`（`180ms`），底边追加 `0.5dp–1dp outlineVariant` 发丝分隔线。

#### 3.1.2 `HermesSegmentedControl`（胶囊分段控制器）
- **视觉规格**：外轨 `CircleShape`（`fontScale >= 1.15x` 改 `22.dp` 圆角防止折行裁切），背景 `surfaceContainer`，内边距 `4.dp`，项间距 `3.dp`；选项最小高 `36.dp`（大号 `44.dp`，外层触控热区补齐 `>= 48.dp`）。
- **选中态**：滑动胶囊底色 `surface` + 轻阴影 `1.dp`，文字 `onSurface SemiBold`；未选透明底 `onSurfaceVariant`。
- **大字号退让**：`fontScale >= 1.15x` 时允许按钮内文案自然断行，禁用态整体 `0.42f`。

#### 3.1.3 左抽屉 `历史`（Left Drawer）
- **几何与手势（零 `×` 关闭按钮）**：
  - 宽度：竖屏 `86%` 屏宽，横屏上限 `min(86%, 340.dp)`；右侧圆角 `topEnd = 28.dp, bottomEnd = 28.dp`；阴影 `12dp`。
  - **绝对禁止常驻 `×` 关闭按钮**：仅通过向左滑动、点击右侧遮罩（`scrim`）或系统返回（Android 14 Predictive Back）收起；左抽屉子视图（定时任务 / 产物 / 已归档 / 项目详情）左上角显示返回箭头回到主列表。
- **Slot 结构（自上而下）**：
  1. `DrawerHeader`：标题固定 `历史`（`20sp SemiBold`）+ 下方服务器状态胶囊（`8dp` 在线绿点/离线灰点 + 服务器名 + 展开下拉菜单快速切换/管理服务器）+ 右侧「新建会话 `+`」按钮（`48dp` 热区）。
  2. `UnifiedSearchPill`：`44dp` 高全圆角搜索栏（`surfaceContainer`），中文输入法 `composition` 期间防抖不中断输入；输入非空时实时跨全部域（私聊、已归档、群聊、项目、产物、定时任务）统一检索并分组呈现，带清除按钮。
  3. `CategoryTabs`：3 项分段标签「私聊 / 群聊 / 项目」（极简模式下隐藏，仅留私聊；Compact 手机端按 **D-02 已拍板** 由左抽屉统一承载全局未读拖拽、产物、定时任务与设置入口）。
  4. `BotFilterPeekRail`：横向 Peek 轨道（`gap = 11.dp`，左右 `16.dp` 留白），依次为 `全部`、各 Bot 名称、`其他渠道`，超出时自然露出下一枚胶囊 15%–30%。
  5. `SessionList`（纵向零滚动条列表，底留 `24.dp`）：
     - **滑动行（Swipe Row）**：每行最小高 `54.dp`，圆角 `20.dp`。向右滑出 `132.dp` 露出底层「归档」（`secondaryContainer`）与「删除」（`errorContainer`）动作；外部只读渠道会话与已归档行禁止行内滑动。
     - **删除安全守卫**：点击删除前校验守卫顺序：`外部同步会话不可删除 -> 请先取消置顶 -> 请先停止回复 -> 请先处理待审批项`；满足条件后弹出「删除这条会话？」确认框；归档操作附带「撤销」Snackbar/Toast。
     - **长按菜单**：长按 `450ms`（位移容差 `10.dp`）或点击行尾 `⋮` 弹出操作表（置顶/取消置顶、标为已读/未读、重命名、归档、删除）。
     - **可拖拽未读角标（Draggable Unread Badge）**：`minWidth = 22.dp, height = 22.dp`，`primary` 底 `onPrimary` 等宽数字。按住拖拽时在根浮层（`zIndex` 高于抽屉，不被列表裁切）生成悬浮影子胶囊，原位降至 `0.2f`；拖拽欧氏距离 `>= 52.dp` 时变绿（`ok` 色）并切为 `✓` 图标，松手即清零未读并提示「已标为已读」；未达阈值弹性回弹。
  6. `DrawerFooter`：`surfaceContainerLow` 底栏 + 顶发丝线，左侧显示默认 Bot 头像/名称（点击切默认 Bot，超过 6 个 Bot 自动注入搜索栏），右侧「设置」图标按钮（`48dp`）。

#### 3.1.4 右抽屉 `当前会话`（Right Drawer）
- **入口与手势约束**：
  - **纯边缘左滑打开**（或点击消息流内子代理摘要条跳转）；**顶栏零图标按钮，抽屉头零 `×` 关闭按钮**。
  - 宽度竖屏 `86%`、横屏上限 `340.dp`；左侧圆角 `topStart = 28.dp, bottomStart = 28.dp`；背景使用独立壁纸隔离面 `workbench`。
  - 向右滑动、点击左侧遮罩或系统返回关闭；若位于二级子页（子代理 / 产物 / 定时任务）则先返回概览页。
- **内容结构**：
  1. 标题固定 `当前会话` + 当前会话/群聊名称单行省略副标。
  2. **活动与产出卡片**（`22.dp` 圆角 `surfaceContainerLow`）：`子代理`（带运行数/待确认数）、`产物`（按当前会话/关联项目过滤，支持展开预览/复制/保留/插入草稿，空态提供「查看全部产物」）、`定时任务`（极简模式隐藏，支持开关与「立即运行」，反馈统一「已运行定时任务「X」」）。
  3. **上下文明细卡**：已用百分比 + `used / max`（`tabular-nums`）、4 色单条堆叠进度条（系统 `primary` / 历史 `ok` / 工具 `tertiary` / 文件 `outline`）、2×2 分项 Token 网格、缓存命中率与输出速率（单位固定 `tok/s`）、底部「压缩上下文 (/compact)」Tonal 按钮（只读会话禁用）。

---

### 3.2 聊天与输入（Chat & Input）

#### 3.2.1 `MessageBubble`（消息流单元）
- **用户消息（右对齐，`maxWidth = 86%`）**：
  - 底色 `primaryContainer`，文字 `onPrimaryContainer`，圆角随外观设置切换（圆角 `22/22/6/22dp`、微方 `12dp`、带尾 `20/20/4/20dp`）。
  - **插话态（`interject = true`）**：右上小圆角 `4dp` + `1dp primary@32%` 描边 + 顶右 `插话` 实心主色小胶囊。
  - **引用头（`replyTo`）**：左侧 `2.5dp primary` 竖条 + 半透明底，最多 2 行截断，点击平滑滚动并脉冲高亮原消息（`1.4s`）。
  - **行下操作条**：首轮消息可选显示「首轮手机上下文」胶囊（点击核对实际发送的 XML，极简模式隐藏）；`复制`（切换 `✓ 已复制`）与 `编辑`（运行中/只读/极简/分享多选/语音中/插话消息隐藏）。
- **Bot 回复块（左对齐，默认无气泡铺面；开启「Bot 回复使用气泡」后包裹 `surfaceContainerLow` 圆角卡）**：
  - **思考过程**：折叠胶囊 `思考过程`，展开呈 `16dp` 卡片（`surfaceContainerLow`）。
  - **执行步骤**：折叠胶囊 `已执行 N 步`（涉及非服务端设备动作时按 **D-01 已拍板** 使用克制 `DeviceBadge` 描边胶囊标注），展开逐条列出状态点（完成 `ok` / 进行中 `primary pulse` / 已停止或取消 `outline`）与步骤文案。
  - **正文 Markdown**：支持标题、列表、引用、行内代码、交互式待办复选清单（直接可勾选）、受限代码块、超宽表格。
  - **内联 TTS 朗读条**：激活朗读时就地插入 `primaryContainer` 播放条（播放/暂停圆钮、`正在朗读 · 跳过代码`、段落进度 `p/total 段 · M:SS`、倍速胶囊 `1x/1.25x/...`、停止键）。
  - **分支栏**：仅末条可见消息且分支数 `> 1` 时显示 `分支 i/N · 切换 · 管理`（极简/只读隐藏）。
  - **消息操作条**：`复制 / 朗读 / 引用追问 / 分支 / 重新生成（仅最后一条已完成 Bot 回复显示）/ 分享`。
- **居中结果分隔线（`ResolutionDivider`）**：左右 `1dp outlineVariant` 细线 + 居中胶囊（`surfaceContainerLow`），用于记录 `已允许一次 / 已拒绝 / 本会话已允许 / 审批已失效 / 已回答：{summary} / 已跳过确认 / 确认已失效 / 已停止生成` —— **严禁伪造用户气泡**。

#### 3.2.2 `ErrorRetryRow`（错误重试行）
- **布局**：`18dp` 圆角 `errorContainer` 卡片，左信息图标 + 错误说明（严格对齐 `ConversationNotice.kt` 的 `failureSurfaceNotice()` / `conversationFailure()` 中文文案），右侧/折行提供高对比白底红字 `重发` 按钮（扩展失败态可含 `编辑` / `移除`）。
- **约束**：只读、运行中或内联重写态隐藏重试按钮；`fontScale >= 1.30x` 时自动 `FlowRow` 折行，零截断。

#### 3.2.3 `InlineRewriteComposer`（内联编辑并重发）
- **空间连续性**：点击用户消息下「编辑」后**绝不弹出编辑模态框**；直接隐藏该轮及后续消息（仅保留该轮之前上下文；编辑第 1 轮时主区显示轻提示 `第 1 轮`），底部输入栏原地切换为重写模式。
- **结构**：
  1. 顶部引用横幅（`primaryContainer`，`16dp` 圆角）：`正在编辑第 {n} 轮 · {原消息首行截断}`；若有原引用则附 `原消息引用 · {摘要}`。
  2. 独立附件草稿条（与主草稿、队列完全隔离，对齐 `InlineRewrite.kt`）。
  3. 单行扩展输入胶囊（`26dp` 圆角，`1.5dp primary` 描边，`surfaceContainerLow`）：左侧 `×` 取消按钮（`48dp` 热区，恢复后续原消息）、中间多行 `BasicTextField`（最多 5 行）、右侧主色发送 FAB。
- **二次确认弹窗**：点击发送弹出确认对话框——标题固定 `回退并重新发送？`，正文按后续轮数切换 `将从服务器移除本轮消息，再发送修改后的内容。` 或 `将从服务器移除本轮和后续 {m} 轮消息，再发送修改后的内容。`，双按钮 `继续编辑` / `回退并发送`。

#### 3.2.4 `ChatComposer`（主输入栏与待发队列栈）
- **硬性禁令**：输入栏**绝不出现 `⌨` 键盘切换图标**；仅保留左侧附件 `+`、快捷指令 `/`（极简模式隐藏）与右侧主动作钮。
- **右侧主动作状态机（单一事实源）**：
  1. **运行中 & 无草稿/附件**：**仅显示单个 `Stop` 停止按钮**（`errorContainer + onErrorContainer` 圆形按钮）。
  2. **运行中 & 有草稿/附件**：显示 `Stop` + `Send` 双按钮。提交时按 `runningInput` 设置分流：
     - 纯图片附件且无文本：弹出确认表 `把图片发给哪一轮？`（`排队` vs `本轮插话`）。
     - `steer`（立即插话）且无待审批/未暂停/无附件/无引用：直接插入带 `插话` 胶囊的用户消息，不中断流式生成并转向输出。
     - 其余情况：压入待发队列并提示「已加入待发队列」。
  3. **空闲 & 有草稿/附件**：显示 `Send` 发送按钮（`primary`）。
  4. **空闲 & 无草稿 & 队列已暂停**：显示垃圾桶「清空待发消息」图标（点击确认 `清空本机待发消息？`）+ `Mic` 语音按钮。
  5. **空闲 & 无草稿**：显示 `Mic` 语音按钮（点击进入实时语音录制胶囊：取消 `×` + 5 柱声波 + `M:SS` 等宽计时 + 实时转写预览 + 完成/自动发送按钮；识别中切转写胶囊；失败切 `errorContainer` 横幅「放弃 / 重试」）。
- **待发队列栈（Queue Stack）**：
  - `<= 3` 条全展示；`> 3` 条默认展示前 2 条 + 底部探出折叠条（预览第 3 条摘要 + `+N` 主色计数胶囊），点击可展开/收起。
  - 停止生成时若队列非空，自动置为 `paused`（首卡展示琥珀色 `已暂停` 徽标 + `继续` 按钮，Toast 提示 `已停止生成，待发消息已暂停`）。
  - 运行中且满足插话条件时，单条队列卡直接提供 `插话` 胶囊按钮；点击卡片可编辑/上移/下移/删除。
- **参数胶囊条（横向 Peek，极简模式隐藏）**：`模型短名 [⚡]`、`思考 · {档位}`（不支持思考时置灰 `无思考`；点击弹出竖向 `FloatingChoice` 浮层）、`上下文占用 %`（`>= 75%` 琥珀色 `warnContainer`，`>= 90%` 红色 `errorContainer`）。
- **IME 紧凑态（Compact Mode）**：当软键盘弹出且同时存在 `PromptDock` 或待发队列（或可用高度 `< 220dp`）时，输入栏自动折叠为单行全圆角胶囊，左侧按钮切为琥珀色盾牌/问号（查看待处理请求）或收件箱（查看待发队列），确保输入框 100% 可见。

#### 3.2.5 `PromptDock`（多请求审批与澄清停靠区）
- **定位与高度**：独立挂载于消息流之外、输入栏之上，不干扰消息选中与阅读锚点；最大高度 `48%`（IME 展开时 `36%`，短高屏 `42%`），内部零滚动条纵向滚动。
- **多请求切换条**：当同时存在 `> 1` 条未决请求时，顶部显示 `warnContainer` 胶囊 `请求 {i} / {n}` + `切换` 按钮；顶栏副标同步切换 `等你处理`。
- **审批卡片（无标题设计 / Titleless Approval Card）**：
  - `22dp` 圆角 `surfaceContainerLow` + `1.5dp warn` 描边。
  - **省略冗余「需要审批」大标题**，直接首行呈现等宽命令/操作块（终端图标 + 操作描述；非服务端设备动作按 **D-01 已拍板** 附克制 `DeviceBadge` 描边胶囊）-> 可选摘要 -> 元信息行（左侧风险类别 + 右侧 `还剩 {s} 秒` 实时倒计时，归零自动失效并写居中 `审批已失效` 分隔线）。
  - 操作行：等宽双按钮 `拒绝`（Tonal）与 `允许一次`（Filled）；下方文本链接 `本会话允许同类操作…`（极简模式隐藏，点击触发二次确认 `本会话自动允许同类操作？` -> `取消 / 本会话允许`）。
- **澄清卡片（草稿预选式 / Draft-Select Clarification Card）**：
  - 头部：`问题 {i} / {n}`（单题为 `需要确认`）+ 可选 `· 可多选` + 右侧 `还剩 {s} 秒` 实时倒计时。
  - 问题正文 `14.5sp SemiBold` + 流式多选/单选胶囊选项（选中态 `primaryContainer + 1dp primary` 描边 + `✓`，**点选仅更新本地草稿，绝不直接发送**）+ 可选 `输入其他回答` 文本输入框。
  - 底栏：左 `跳过`（Soft），右按分页显示 `上一题` / `下一题` / `确认并继续`（至少有一项答案才启用）。提交或跳过后就地折叠为居中分隔线 `已回答：{summary}` / `已跳过确认`。

#### 3.2.6 `SlashOverlay`（斜杠命令面板）与 `/btw` 隔离
- **触发**：点击 `/` 按钮或输入栏以 `/` 开头时浮于输入栏上方（最大高 `250dp`，IME 态 `204dp`）。
- **12 项白名单命令（严禁列出 `/shell`）**：
  - 分类横向 Peek：`全部 / 会话 / 模型 / 控制`。
  - 命令清单：`/btw`、`/compact`、`/model`、`/new`、`/stop`、`/rewind`、`/undo`、`/clear`、`/branch`、`/share`、`/search`、`/export`。
  - 按当前会话状态动态计算禁用项并右侧显示原因（如运行中禁用 `/compact /rewind /undo`，空闲禁用 `/stop`，只读禁用写入类）。
- **硬性拦截**：手动输入 `/shell` 提交时提示 `此处无法使用 /shell`；输入 `!cmd` 提交时提示 `这里无法直接运行命令`。
- **`/btw` 旁白隔离**：输入 `/btw ` 后输入栏上方出现 `旁白 · /btw` 横幅；结果渲染在消息流底部独立虚线描边卡片（可单条关闭），**不进入会话消息流，不参与分享勾选、导出与回退**。

#### 3.2.7 `MentionOverlay`（群聊 `@` 点名浮层）
- **触发规则**：群聊草稿匹配 `(?:^|\s)@([^\s@]*)$` 时（遵循 IME 组合态防抖）在输入栏上方展开横向 Peek 成员胶囊条，不区分大小写同时匹配 Bot `name` 与 `id`。
- **成员状态条（条件显示）**：仅当至少 1 位成员处于 `working` 或 `approval` 时显示顶部成员状态条；点击待审批成员胶囊就地展开该成员审批卡；点名处于待审批状态的成员时提示「{Bot} 正在等待审批，请先处理待审批项」并阻止重复触发。

#### 3.2.8 `ReactionBar`（6 表情单选回应栏）
- **白名单（固定 6 枚）**：`👍`、`❤️`、`🎉`、`🤔`、`👀`、`👎`。
- **单选规则**：每条消息每位用户仅可激活 1 枚表情；点选新表情自动切换并扣减旧表情计数，再次点击当前已选表情取消。
- **数量显示**：仅展示 `count > 0` 的表情胶囊；**`count == 1` 时隐藏数字 `1`**，`count > 1` 显示等宽数字；右侧紧跟 `28dp` 虚线圆钮 `+` 点击原地展开横向 6 表情气泡选择器。极简模式、只读、分享选择、内联重写与生成中隐藏。

---

### 3.3 弹性界面状态组件（Resilience UI States · 全部 12 态）

#### 3.3.1 6 个标准弹性组件解剖

| 组件 | 视觉规格 | 关键交互契约 |
|---|---|---|
| **`HermesStateBanner`** | 圆角 `16dp`，内边距 `10dp 12dp`，5 语义色阶 `Neutral / Warn / Error / Ok / Live`；左侧 `18dp` 图标或脉冲点 + 标题 `13.5sp SemiBold` + 可选胶囊徽章（`tabular-nums`）+ 说明 `12sp` + `FlowRow` 折行操作钮（`minHeight = 30dp`，触控热区补齐 `48dp`） | 挂载于顶栏下方的克制槽位（私聊/群聊/设置页顶部），绝不遮挡顶栏返回与输入区 |
| **`HermesSkeletonShimmer`** | 4 种变体：`ChatFeed`（右气泡骨架 + 左多行骨架）、`LeftDrawer`（筛选胶囊条 + 列表头像双行骨架）、`RightDrawer`（任务卡 + 上下文条骨架）、`ModelPicker`（4 行模型骨架）；渐变扫光 `1450ms`，`ReducedMotion` 下静态 `surfaceContainer` | 顶部必配中性加载横幅，提供「查看缓存」与「取消」逃生动作 |
| **`HermesEmptyState`** | `20dp` 圆角 `surfaceContainerLow` 卡片，`padding = 26dp 16dp`；`46dp` 圆形图标底（`surfaceContainer + primary`）+ 标题 `15sp SemiBold` + 说明 `12.5sp`（`widthIn(max = 260dp)`）+ 居中操作组 | 覆盖首次使用、空历史、空搜索、空群聊、空项目文件、空统计 |
| **`HermesPartialBatchCard`** | `18dp` 圆角卡（全完成后自动转 `okContainer`）；头部标题 + `ok/total` 计数胶囊；列表项圆角 `12dp`，失败项 `1dp error` 描边 + 错误原因红字 + 单项 `重试` 按钮；底栏 `仅重试失败项（N）` + `忽略失败项继续` | 已成功项状态锁定为 `已上传 / 已完成`，点击批量重试仅触发 `status == Failed` 子项，避免幂等重复 |
| **`HermesLongRunningHeader`** | `Live` 色阶横幅（`primaryContainer`），脉冲蓝点 + `任务持续运行中` + 实时等宽计时胶囊（`M 分 SS 秒` / `H 小时 MM 分 SS 秒`）+ `步骤 i/N · M 个子任务进行中 · 可自由上翻阅读` + `转悬浮气泡` & `查看进度`；配套输入栏上方 `运行中发送方式` 胶囊切换（`排队 / 插话`） | 绝不自动拉回底部打断上翻阅读；每秒仅局部更新计时文本节点 |
| **`HermesStoppedReplyFooter`** | `已停止生成` 胶囊（`surfaceContainerHigh`）+ 右侧 `继续`（Primary）与 `重新生成`（Tonal）按钮；若中断涉及手机端动作，下方紧跟 `warnContainer` 卡片「本机手机操作已停止」+ `核对远端状态`（核对完成后切换 `okContainer`「远端任务已确认停止」） | 保留已生成半截正文与原步骤记录；同步暂停待发队列等待人工确认 |

#### 3.3.2 12 种业务异常/边界状态全量映射表

| # | 状态 ID | 挂载槽位 | 核心组件组合 | 门控与恢复规则 |
|---|---|---|---|---|
| 1 | `first_use` | 全屏 / 空新会话 | `SetupWizard` -> 空态快捷词 | 无营销页；支持右上单键跳过且不覆盖已有配置 |
| 2 | `empty_data` | 左抽屉 / 统计 / 项目 | `HermesEmptyState` | 每个空域提供 1 个明确创建/导入 CTA |
| 3 | `loading` | 聊天 / 抽屉 / 模型表 | `HermesSkeletonShimmer` + 中性横幅 | 允许取消与立即切回本地缓存 |
| 4 | `load_failed` | 聊天顶 / 聊天底 / 模型表 | `Error` 内联恢复卡 + 缓存保留 | 保留本地缓存与当前所选模型，绝不静默切模型 |
| 5 | `offline` | 顶栏下 / 队列 / 模型表 | `HermesStateBanner(Neutral)` + 暂停队列 | 保留草稿与阅读位置；联网后提示但不自动续发 |
| 6 | `weak_network` | 顶栏下 / 输入栏上 / 消息底 | `HermesStateBanner(Warn)` + 慢上传条 + `送达待核` 卡 | 禁止盲目重发；先「核对结果」再决策 |
| 7 | `no_permission` | 顶栏下 / 消息底 / 群聊顶 | `HermesStateBanner(Warn)` + 权限行 + 虚线灰胶囊 | 撤权立停；复权后明确旧动作不自动续做 |
| 8 | `auth_expired` | 顶栏下 / 输入栏门控 | `HermesStateBanner(Error)` + `ReauthBottomSheet` | 阻断发送，100% 保留草稿与附件，重登后手动发送 |
| 9 | `action_failed` | 消息底 / 输入栏上 | `ErrorRetryRow` + 上传失败条 + 导出失败卡 | 独立「重发 / 编辑 / 移除」与「重试 / 移除」 |
| 10 | `partial_success` | 私聊底 / 群聊底 | `HermesPartialBatchCard` | 仅重试失败附件或超时 Bot，成功项零重复 |
| 11 | `long_running` | 顶栏下 / 输入栏上 | `HermesLongRunningHeader` + 排队/插话速切 | 实时计时、自由上翻、一键转悬浮气泡 |
| 12 | `user_interrupted` | 截断正文底 / 队列 | `HermesStoppedReplyFooter` + 暂停队列 | 保留已生成正文，支持继续/重生成与远端核对 |

---

### 3.4 极端内容渲染组件（Extreme Content Renderers · 全部 9 类）

1. **超长标题（`FullTitlePeek`）**：
   - 顶栏、左抽屉置顶行、群聊头与弹窗标题统一配置 `Modifier.weight(1f)` + `maxLines = 1` + `TextOverflow.Ellipsis`；徽标、开关、星标与图标按钮固定固有宽度绝不被挤压。
   - 聊天/群聊顶栏标题超长截断时，点击弹出 `FullTitlePeekDialog`（展示完整折行标题、总字数及一键复制）。
2. **`HermesMiddleEllipsisFilename`（中间省略文件名）**：
   - **算法契约**：CJK/全角字符按 `1.75` 权重计宽、ASCII 按 `1.0` 计宽；先识别复合扩展名表（`.tar.gz`、`.tar.bz2`、`.tar.xz`、`.tar.zst`、`.log.gz`、`.sql.gz`、`.apk.idsig`、`.min.js`、`.min.css`、`.d.ts`），其次匹配单扩展名 `\.[a-zA-Z0-9]{1,8}`；主干按 **60% 头部 + `…` + 40% 尾部** 分配预算，**100% 保留扩展名**。
   - **卡片形态**：左侧 `minWidth = 32dp, height = 22dp` 等宽大写扩展名徽标（按类型着色：`sheet -> ok`、`pdf -> error`、`doc -> primary`、`slide -> tertiary`、`archive -> warn`、`media -> secondary`、`log -> surfaceHigh`）+ 中部中间省略文件名 + 文件大小胶囊（`tabular-nums`）；草稿态宽限 `min(226dp, 76% 屏宽)`，附移除钮；点击弹窗可查看并复制完整文件名。
3. **`HermesBoundedCodeBlock`（受限代码块）**：
   - **容器隔离横向滚动**：外框 `14dp` 圆角 `surfaceContainer` + `1dp outlineVariant`，宽度严格约束 `fillMaxWidth()`，绝不撑宽外层消息流；内部 `horizontalScroll`（隐藏滚动条）允许 150+ 字符长行自由横滑。
   - **折叠规则**：行数 `> 18` 行默认折叠，内容区 `heightIn(max = min(316.dp, 42% 屏高))`，底部叠加 `52dp` 渐变遮罩与 `36dp` 全宽展开脚钮 `展开全部（共 N 行）` / `收起代码`。
   - **头部与高亮**：头部显示语言标签 + `N 行` 等宽徽章 + 折叠钮 + 复制钮（点击切 `okContainer` `✓ 已复制`）；左侧 `36dp` 右对齐等宽行号（不可选中）；**单趟正则分词高亮**（注释、字符串、注解、关键字、类型、数字），避免多趟替换破坏 Span 结构。
4. **`HermesWideTableContainer`（固定首列超宽表格）**：
   - **触发条件**：列数 `> 4` 自动升级为超宽表格容器（`<= 4` 列使用常规自适应表）。
   - **固定首列 + 边缘渐隐**：第 1 列锁定在左侧（`maxWidth = 122dp`，超长省略，右边框 `1dp outlineVariant`），横向滚动 `scrollX > 4dp` 时首列右侧浮现轻投影提示层级；容器右侧叠加 `24dp` 渐变遮罩，滚至最右时平滑淡出至 `0`；尾列保留 `18dp` 右内边距保证末列完整可见；**零可见滚动条**。
   - **数值列对齐**：单列超过 60% 单元格匹配数值/货币/单位格式时自动右对齐并启用 `tabular-nums`。
5. **`HermesPhotoGrid`（多图网格 + 缩放画廊）**：
   - **网格规则**：`<= 4` 张采用 2 列（`maxWidth = 244dp`）；`> 4` 张采用 3 列（`maxWidth = 264dp`），最多展示 6 格，剩余数量在末格叠加深色半透明蒙层 `+{N}`（`18sp Bold` 等宽数字）。
   - **极端比例裁切**：每格固定 `1:1` 正方形 `ContentScale.Crop`，左下角叠加半透明比例角标（如 `21:9`、`9:21`、`4:3`、`1:1`），消除全景图与超长截屏撑破消息流的问题。
   - **画廊弹窗**：点击任意图打开画廊，支持 `1x -> 1.5x -> 2.2x` 三档缩放（放大后支持二维平移查看长图细节）、左右滑动/上下张按钮切换、底部 `52dp` 方形缩略图横向 Peek 轨道。
6. **`HermesAttachmentPeekRail`（有界附件轨道 + 全部附件表）**：
   - **高度有界**：无论选择 4 个还是 14 个附件，输入栏与已发消息区均保持单行横向 Peek 轨道（`gap = 8dp`，右侧留白 `16dp` 保证末项完整），**绝不纵向无限换行挤占聊天视口**。
   - **查看全部入口**：`items.size > 3` 时顶部显示 `已选 N 个附件` + 主色胶囊 `查看全部 N 个附件`，点击打开 BottomSheet，内置分类横向 Peek 筛选（`全部 / 文档与表格 / 图片与音频 / 压缩与日志`）与单项预览/移除。
7. **`HermesParallelTasksPanel`（数十并行子任务面板）**：
   - 聊天底部以单行摘要条呈现（如 `28 个子任务 · 9 运行中 · 2 待确认`），点击直接打开右抽屉子代理视图。
   - 右抽屉顶部展示状态横向 Peek 筛选芯片（`全部 / 运行中 / 待确认 / 失败 / 已完成`，带等宽计数）；任务默认按优先级排序：**待确认（琥珀边框，内联「允许继续 / 跳过」）> 运行中（脉冲蓝点）> 失败（红边框，内联「重试」）> 已完成**；点击卡片头部原地展开步骤清单。
8. **`HermesModelCatalogPicker`（大量 Bot 与模型选择器）**：
   - 顶部实时搜索栏（IME 组合态安全，同步匹配模型名、ID 与服务商）+ 服务商横向 Peek 筛选轨（`全部 38 / Anthropic 6 / OpenAI 7 ...`）+ 排序筛选轨（`收藏 / 按服务商 / 收藏优先 / 按名称 / 按上下文`）。
   - 每行保留右侧独立 `48dp × 48dp` 收藏星标热区（点击仅切换收藏，绝不误触切换模型）；副标题行展示上下文窗口（`200K / 1.0M`）、思考支持与语义配额胶囊（`ok` 绿 / `warn` 琥珀 / `limit` 红）；支持顶部 `极速` 开关与 `恢复跟随 Bot`；当 Bot 数量 `> 6` 时，默认 Bot 选择弹窗自动注入顶部实时搜索框。
9. **中英混排 / 长 URL / 超长标识符正文规范**：
   - 正文行高 `1.66x`，按词折行 + 严格中文标点避头尾。
   - 超长 `https://...` 链接与行内代码 `snake_case` 标识符启用任意断点换行，确保 `360dp` 屏宽 + `1.45x` 字号下横向零溢出。

---

### 3.5 悬浮气泡（`SessionBubble` / Floating Bubble）

#### 3.5.1 绝对视觉减法红线
悬浮气泡承载单手跨应用轻量协作，严禁混入重型聊天界面元素：
- **零 Bot 头像、零 Bot 名称**（如 `MO`）
- **零 `· 这台手机` 设备后缀**（被动悬浮气泡正文保持纯净，**D-01 已拍板**）
- **零 `已完成 N 步` 等步骤汇总前缀、零多行步骤历史**
- **零常驻关闭 `×` 按钮**（仅拖拽期间于宿主视口底部浮现磁吸关闭靶）
- **零发送成功提示 Toast**（发送成功静默，仅异常/失败弹系统 Toast：`语音过短` / `未识别语音` / `发送失败` / `请输入内容` / `请求已超时收起`）

#### 3.5.2 视口边界与几何契约（`HermesBubbleBoundsSpec`）
- **动态 `2/3` 上限**：最大宽 `maxWidth = floor(viewportWidth * 2 / 3)`（常规上限 `264dp`，下限 `140dp`）；最大高 `maxHeight = floor(viewportHeight * 2 / 3)`（下限 `110dp`）；正文滚动区最大高为 `maxHeight - footerHeight`（含操作/键盘底栏时减 `60dp`，纯阅读减 `12dp`）。
- **边缘边距**：非待机态距离屏幕左右边固定 `10dp`，距顶部/底部安全区 `12dp`；贴边待机态为 `18dp × 56dp` 贴边细手柄（紧贴 `left = 0` 或 `right = 0`，内嵌 `4dp × 24dp` 主色竖条，不透明度 `0.78f`，仅内侧圆角 `14dp`）。
- **单调宽度增长曲线**：
  - `Standby` -> `18dp`
  - `Thinking` -> `min(68dp, maxW)`（3 点波浪脉冲）
  - `Working` -> `clamp(actionLen * 15 + 44, 128dp, min(232dp, maxW))`（仅 `7dp` 脉冲蓝点 + 单行当前动作名省略）
  - `Approval / Clarify` -> `min(246dp, maxW)`
  - `Streaming / Reading` -> `clamp(44 + textLen * 13, 108dp, maxW)`
  - `Actions / Keyboard` -> `clamp(168 + min(81, textLen * 2), min(226dp, maxW), maxW)`

#### 3.5.3 10 态完整状态机与计时策略

| 状态 (`HermesBubbleState`) | 展示内容 | 进入 / 退出与计时规则 |
|---|---|---|
| `Standby` | `18dp × 56dp` 贴边细手柄 | 轻点进入 `Actions`（`8s` 倒计时）；有新回复或审批自动展开 |
| `Thinking` | 3 枚 `6dp` 主色跳动圆点 | 回复抵达前过渡态（`450ms`），自动切入 `Streaming` |
| `Working` | 单行：`7dp` 脉冲蓝点 + 当前动作名（单行省略） | 动作推进时就地替换动作名，完成后切入 `Streaming` |
| `Streaming` | 纯正文逐字打字机输出（`28ms/帧`，每次 1 字，积压 `> 120` 字切 2 字），零滚动条 | 自动贴底滚动；若用户向上滑动离开底部 `> 24dp` 则暂停自动滚底，尊重阅读；流式结束切 `Reading` |
| `Reading` | 纯正文（可纵向滚动） | **自适应待机倒计时**：`<= 30 字 -> 5s`、`31–120 字 -> 10s`、`> 120 字 -> 18s`；正文发生滚动自动延长 **`+10s`**（上限 `30s`，防抖 `400ms`）；最后 **`1.5s` 变暗（`alpha = 0.72f`）** 后自动缩回 `Standby` 贴边手柄；轻点正文切 `Actions` |
| `Actions` | 正文（无正文时顶部 `14dp` 轻抓条）+ 底栏（`44dp × 42dp` 键盘钮 + 弹性 `按住说话` 主色胶囊） | `8s` 无操作自动回落 `Reading`（有文）或 `Standby`（无文）；轻点宿主空白处或正文立即收起底栏；点击键盘切 `Keyboard`；**按住说话**：声波动画 + 主色高亮，**上滑 `> 42dp` 切红底「松开取消」静默取消**，松手时长 **`< 350ms` 弹系统 Toast `语音过短`**，成功静默发送 |
| `Keyboard` | 压缩正文（`maxH <= 210dp`）+ 底栏原地多行输入（`36dp–84dp` 自适应）+ `40dp` 发送圆钮 | 软键盘弹起时原地抬升于 IME 之上；失焦/点外部/返回退出并**完整保留草稿**（对齐 `SessionBubble.kt` 的 `BubbleDraftStore`） |
| `Approval` | 琥珀顶条（盾牌 + `需要审批` + 队列徽标 `1/2` + 秒级倒计时）+ 描述正文 + `拒绝 / 允许` 双按钮 | 点击琥珀顶条跳回原会话；**拒绝顺序审批 `1/2` 时立即取消队列中剩余关联请求**（如 `2/2` 澄清）；超时自动收起至 `Standby` 并 Toast `请求已超时收起` |
| `Clarify` | 琥珀顶条（问号 + `需要确认` + 进度 + 倒计时）+ 问题 + 纵向选项按钮列表 + 可选键盘/按住说话补充底栏 | 点选选项推进下一项或触发执行；允许切键盘/语音补充自由文本回答 |
| `Dismissed` | 气泡隐藏（宿主顶栏可选「重新开启悬浮气泡」） | 仅拖拽气泡靠近底中 `56dp` 磁吸关闭靶（指针或底边距圆心 `<= 58dp` 且处于底部 `130dp` 区域内靶心变红 `#DC2626` 放大 `1.15x`）松手关闭；锁屏或退出登录由 `SessionBubbleHost` 自动销毁 |

- **拖拽与甩边手势**：全状态（除 `Keyboard`）支持拖拽移动；高正文内纵向滑动（`|dy| > |dx| * 1.15`）优先让位给正文滚动；松手横向速度 `vx > 0.45 px/ms` 且位移 `> 30dp` 向同侧边缘甩出立即缩回 `Standby`；其余情况按中线自动吸左或吸右。
- **生产混合原生安全边界（D-03 已拍板）**：生产落盘时 `GuideBubble` 严格采用本节 `2/3` 边界、零头像/零名称/零 `×`、拖底关闭、正文打字机与 `5s/10s/18s` 贴边待机，并仅展示脱敏状态阶段；审批/澄清与键盘/语音显式发送经气泡「有待确认请求 · 点开处理」提示胶囊切入前台 `SessionReplyActivity`（`FLAG_SECURE`，满足 `R26`）。

---

### 3.6 四层新用户引导（Four-Layer Onboarding）

| 层级 | 组件 | 核心视觉与行为契约 |
|---|---|---|
| **Layer 1 · 首次配置向导（2 步 · D-06 已拍板）** | `SetupWizard` | 2 步纯功能配置（零营销轮播、零前置设备权限开关页），顶部 2 段 `4dp` 进度条（`1/2`、`2/2`）+ **唯一右上角 `跳过` 文本钮**（非破坏性跳过：不覆写已有服务器设置，弹出带「恢复」操作 Toast）：<br>• **Step 1（`ConnectionAndModel`）**：`本机`（`用账号登录`：ChatGPT/Codex、Nous Portal、MiniMax 国际版、Grok；或 `API 密钥`：Ollama/DeepSeek/OpenAI/Gemini/Claude/OpenRouter/自定义，校验 URL 与模型 ID）vs `远端`（严格 HTTPS 校验，禁止 `localhost`/回环/凭证，支持 Nous 与账号密码），底部「启动并继续 / 下一步」。对齐 `PhoneGatewaySheet.kt`。<br>• **Step 2（`BotAndAppearance`）**：默认 Bot 横向 Peek 卡片（`148dp` 宽）+ 外观 3 段（跟随系统/浅色/深色）+ 使用模式（标准/极简，**D-04 已拍板**），底部 `上一步` + **`开始使用`**（完成后直接进入新会话并激活 Layer 2）。<br>• **权限策略**：原第 3 步设备权限开关已彻底移除；`手机操控`、`共享信息` 与 `共享文件夹` 统一保留在「设置 → 本机与操控」并按单次任务前台按需申请。 |
| **Layer 2 · 3 步实操引导** | `InteractiveWalkthrough` | 绑定真实操作自动推进，不截断正常功能：<br>• `1/3` 高亮快捷词 + 多孔同时挖空主输入栏与 IME，发出首条消息自动进入下一步。<br>• `2/3` 高亮左上角菜单按钮打开「历史」，抽屉展开后切换抽屉内提示（无遮罩暗幕）高亮搜索栏，返回对话自动进入下一步。<br>• `3/3` 标准模式高亮参数胶囊并多孔挖空 `+` 附件钮（极简模式直接高亮 `+`），打开模型/附件面板或点「完成」结束。 |
| **Layer 3 · 聚光灯与锚定提示卡** | `HermesSpotlightOverlay` + `HermesCoachMarkCard` | • **多孔 `EvenOdd` 聚光灯**：使用 `PathFillType.EvenOdd` 绘制 `rgba(11,15,28,0.44)` 暗幕与多个 `14dp` 圆角挖空（主目标 + 辅助交互区 + IME），确保用户可直接操作高亮控件；主目标周围绘制 `2dp primary` 脉冲光环（`1900ms`，`ReducedMotion` 关闭动画）。<br>• **双趟测量放置（Two-Pass Placement）**：首趟测量真实卡片高度（含 `1.45x` 字体缩放与换行），第二趟以 **`12dp` 净空** 优先置下方、空间不足自动翻转至上方；上下均不足则启用 `compact` 紧凑内边距；横屏重叠时自动水平移至光环左/右侧并隐藏小三角；目标滚出可视区时自动隐藏叠加层；跟随抽屉滑入与列表滚动实时 `LayoutCoordinates` 重算。<br>• **不透明卡片质感**：浅色 `surfaceContainerLowest`、深色 `surfaceContainerHigh`（完全不透明，高对比度描边与投影），绝不半透明糊底。 |
| **Layer 4 · 8 项渐进式轻提示 & 引导中心** | `ProgressiveTips` + Settings `新用户引导` Hub | • **8 项场景触发器**：`tip_approval`（首次待审批/澄清）、`tip_inline_rewrite`（首次内联编辑）、`tip_running_queue`（首次待发队列）、`tip_slash_btw`（首次 `/` 面板）、`tip_right_drawer`（首次子代理进度条）、`tip_unread_drag`（左抽屉首次见未读角标）、`tip_group_mention`（首次进群聊）、`tip_bubble_gestures`（首次开悬浮气泡）。<br>• **智能静默抑止**：当存在活跃异常状态（12 态）、极端内容压测态、软键盘展开（`imeOpen`）或短高视口（`heightDp <= 450dp`）时**自动静默不打扰**（设置页主动重看与 3 步实操不受此限）。<br>• **直接交互即学会**：用户直接按下高亮目标控件时，立刻标记该提示为 `learned` 并无感收起卡片，绝不吞掉用户的第一次点击。<br>• **设置引导中心**：汇总 3 项进度胶囊、全局轻提示开关、重跑首次配置 / 恢复或重看 3 步实操 / 重置全部提示、以及 8 项提示状态列表（`未触发 / 已学会 / 已跳过`），点任一项可直达演示场景重看。 |

---

### 3.7 设置与设备能力（Settings & Device Capabilities）

#### 3.7.1 统一双开关：`手机操控` 与 `共享信息`
- **设置主页「本机与操控」分组**：
  1. **`手机操控`（双热区分裂行 / Two-Target Split Row）**：整行点击进入「手机操控」子页；右侧以 `1dp × 24dp outlineVariant` 竖线分隔独立 `Switch`（`52dp × 32dp`，外补 `48dp` 触控热区），点击开关直接启停总权限且不误跳子页。
     - **撤权即时效应**：关闭瞬间调用 `revokePhoneControl()`，立即取消待处理手机审批并提示 `已关闭手机操控，待执行操作已取消`；重新开启仅提示 `已开启手机操控`，**绝不自动恢复旧审批或续做任务**。
     - **子页联动**：顶部 `28dp` 圆角 `MasterSwitchBanner`（开 `primaryContainer` / 关 `surfaceContainer`）；关闭时下方「作用范围」「可执行操作」「已授权应用」区块统一进入 `Disabled` 态（`alpha = 0.46f`，禁止点击）。
  2. **`共享信息`（按任务授权入口）**：路由至 `MobileSharingPanel.kt`（日历、位置与提醒前景按需授权），关闭位置授权后立即从 `PhoneContextPrompt` 预览与实际首轮/每轮发送内容中移除 `<location>` XML（严格履行 [`AGENTS.md`](../../AGENTS.md) 设置预览与实际发送字节级一致原则）。
  3. **`共享文件夹`**：使用 Android SAF 授权当前 Bot 的目录 URI，提供只读 / 读写切换与「选择文件夹」按钮。

#### 3.7.2 开关切换滚动位置保持（Scroll-Position Preservation）
- **列表状态稳定**：设置主页维护独立 `LazyListState`，进入子页前记录滚动索引与偏移，返回主页精确恢复。
- **就地切换零跳顶**：切换任意开关、分段控件、主题预设或字体档位时仅更新状态流，**绝不重建 `LazyListState` 或重置滚动位置**；背景压暗滑块拖动期间仅更新透明度状态值（`graphicsLayer { alpha }`），避免全页重组掉帧。

#### 3.7.3 4 区域壁纸隔离与全新单一主题包格式（D-05 已拍板）
- **单一主题包格式（零旧格式兼容层）**：外观与主题的「保存为我的主题 / 导入导出」严格采用 [`HermesTheme.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt) 定义的全新单一 `HermesThemePackSpec`（`FORMAT_ID = "hermes-compose-theme-pack"`、`SPEC_VERSION = 1`、`HermesWallpaperKind`、`HermesWallpaperAreasState`），直接替代旧版格式，**不维护 v1/v2 双版本兼容层**；导入不匹配或旧格式文件时经 `validateFormat()` 校验并展示 `UNSUPPORTED_FORMAT_MESSAGE` 简明中文提示，绝不静默降级或覆盖当前外观。
- **4 个独立隔离域**：`会话页 (chat)`、`历史列表 (messages)`、`当前会话 (workbench)`、`设置页 (settings)`（默认仅开启 `会话页` + `历史列表`）。
- **实现规则**：
  - 壁纸选择「无壁纸」时隐藏区域芯片与压暗滑块；选择「柔雾纹理 / 晨曦照片」时展示 4 枚区域芯片与 `0%–100%` 压暗滑块（壁纸有效不透明度公式：`alpha = 1f - dimFraction * 0.65f`）。
  - **保底约束**：尝试关闭最后一个已启用区域时拦截并提示 `至少保留 1 个显示区域`。
  - **区域隔离渲染**：每个作用域顶层使用独立隔离容器，未勾选区域强制不绘制壁纸层，保证设置页、右抽屉或消息流按需保持纯净 M3 色调表面。
