# Hermes Android 动效、手势逻辑与响应式布局规范（Jetpack Compose · Android 14+）

> **基线来源**：视觉与交互遵循 Hermes 移动端交互设计基线与隐式滚动规范，功能与安全机制对齐 `hermes-android` 生产代码库（`HermesMotion.kt`、`SlidingMotion.kt`、`FoldMotion.kt`、`SplitWorkspaceLayout.kt`、`ChatReadingPosition.kt`、`ReadingLine.kt`、`QueueDeckGesture.kt`、`RecentPhotoGesture.kt`、`UnreadBadge.kt`、`SessionBubbleHost.kt`、`GuideBubble.kt`、`ChatSidePanel.kt`、`MessageList.kt`、`InlineRewrite.kt`、`MainActivity.kt`、[`docs/handoff.md`](../handoff.md) `R15`/`R18`/`R19`/`U07`）。
>
> **最低平台与框架**：Android 14（API 34+）、Jetpack Compose、Material 3 Expressive（`MotionScheme.expressive()`）、`androidx.activity:activity-compose`。
>
> **对应代码资产**：
> - [`HermesMotionTokens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesMotionTokens.kt)
> - [`HermesGestures.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesGestures.kt)

---

## 1. 交互动效系统（Interaction Motion System）

### 1.1 动效设计原则

1. **物理因果与空间连续性**：所有入场、退场与展开必须沿来源方向运动（左抽屉从左侧 `translateX(-100% -> 0)`，右抽屉从右侧 `translateX(100% -> 0)`，悬浮气泡从贴边侧展开/回缩，底栏面板自下而上 `translateY(100% -> 0)`）。
2. **绝不干扰阅读位置**：消息入场 `Modifier.hermesEnter` 仅操作 `graphicsLayer`（`alpha` + `translationY`），不修改布局高度，确保 `ChatReadingPosition` / `ReadingLine` 锚点零抖动（R15 / R19）。
3. **仅在结算阶段补间**：手势拖动过程中（右抽屉 `ChatPanelMotion`、未读角标拖拽、分段透镜 `SlidingMotion`、悬浮气泡拖拽、系统预测返回）采用 **1:1 同步跟随指针**，禁止在拖动期间叠加缓动补间；仅在松手或程序触发时进入弹簧/缓动结算。
4. **减弱动效零妥协（R18）**：所有动效均受 `rememberHermesReducedMotion()` 统一管控；开启系统关闭动画或应用内「减少动态效果」时，有限时长动画降级为 `snap()`，无限循环动画降级为清晰静态表达。

---

### 1.2 时长令牌表（Durations · `HermesMotionTokens.Durations`）

| 分类 | Kotlin 令牌 | 数值（ms） | 使用场景与基线出处 |
| --- | --- | ---: | --- |
| **瞬时** | `InstantMs` | `0` | 减弱动效 `snap()` 回退 |
| **微反馈** | `MicroPressMs` | `100` | 状态按钮按下缩放 `scale(0.98)` |
| **微反馈** | `IconPressMs` | `120` | 顶栏图标按钮按下 `scale(0.92)`、气泡语音按钮按压缩放 `scale(0.97)` |
| **微反馈** | `UnreadGhostMs` | `120` | 未读浮标跨越 `52dp` 阈值切换勾号与颜色/缩放 |
| **状态切换** | `StateHoverMs` | `140` | 分段标签切换、行背景高亮、滑动行底槽淡入 |
| **遮罩** | `ModalScrimFadeMs` | `140` | 弹窗与底部面板遮罩淡入 |
| **遮罩/轻反馈** | `AvatarFadeMs` | `160` | 头像淡入（`HermesMotion.AVATAR_FADE_MS`） |
| **遮罩/轻反馈** | `DrawerScrimFadeMs` | `160` | 左右抽屉遮罩淡入 |
| **遮罩/轻反馈** | `ToastFadeMs` | `160` | 系统轻提示出现与上浮 `12dp -> 0` |
| **遮罩/轻反馈** | `DismissZoneMs` | `160` | 悬浮气泡底部磁吸关闭靶出现/热区变红放大 |
| **遮罩/轻反馈** | `SplitDotMorphMs` | `160` | 分屏副窗底部页码指示点宽 `5dp <-> 14dp`（`SplitWorkspaceLayout.kt`） |
| **遮罩/轻反馈** | `TableEdgeFadeMs` | `160` | 宽表格右侧 `24dp` 边缘渐隐遮罩淡出 |
| **顶栏/滑行** | `TopBarScrollMs` | `180` | 顶栏滚动抬升着色 |
| **顶栏/滑行** | `RowSwipeSettleMs` | `180` | 左栏会话行右滑展开 `132dp` / 复位 |
| **顶栏/滑行** | `CoachDimFadeMs` | `180` | 引导暗幕透明度过渡 |
| **顶栏/滑行** | `PredictiveBackResetMs` | `180` | 预测返回取消后页面与圆角弹性回位 |
| **面板/抽屉** | `RevealMs` | `200` | 轻量揭示、展开容器入场（`HermesMotion.REVEAL_MS`） |
| **面板/抽屉** | `DrawerSlideMs` | `200` | 左/右抽屉滑入 |
| **面板/抽屉** | `BottomSheetEnterMs` | `200` | 底部面板自底滑入 |
| **面板/抽屉** | `CoachCardEnterMs` | `200` | 引导卡片上浮 `6dp -> 0`、步骤点宽度 `6dp <-> 16dp` |
| **面板/抽屉** | `SplitPaneSwapMs` | `200` | 分屏 6 副面板水平轮换（`SPLIT_PAGE_ANIM_MS`） |
| **气泡形变** | `BubbleRadiusMorphMs` | `220` | 气泡圆角与贴边回缩 |
| **气泡形变** | `EnterMs` | `240` | 新消息首次入场淡入上浮 `10dp`（`HermesMotion.ENTER_MS`） |
| **气泡形变** | `BubbleMorphMs` | `240` | 气泡宽高/位置形变与贴边展开 |
| **标签** | `TabPositionMs` | `245` | 顶部分段标签位置平滑补间（`FoldMotion.rememberTabPosition`） |
| **右栏动态结算** | `PanelSettleBaseMs + TravelMs` | `100..230` | `ChatPanelMotion.settle` 动态时长：`round(100 + 130 * distance / widthPx)` |
| **衰减/进度** | `BubbleDimFadeMs` | `350` | 气泡自动待机前最后 `1.5s` 透明度渐暗 `1.0 -> 0.72` |
| **衰减/进度** | `UploadProgressMs` | `350` | 弱网上传进度条宽度补间 |
| **系统返回脉冲** | `PredictiveBackFlashMs` | `400` | 程序触发系统返回时的边缘返回药丸快闪（`420ms` 清理） |
| **折光顶栏** | `FoldHeaderEnterMs` | `530` | 窗光折面顶栏首次进入展平（`FoldMotion.foldedHeader`） |
| **环境循环** | `BubbleWaveBarMs` | `550` | 气泡按住说话 3 柱实时声波 |
| **环境循环** | `ComposerWaveBarMs` | `800` | 聊天输入栏 5 柱语音录音声波 |
| **环境循环** | `BubbleWorkingPulseMs` | `1000` | 气泡执行态圆点呼吸 `scale(1 <-> 0.62), alpha(0.95 <-> 0.35)` |
| **环境循环** | `LiveDotPulseMs` | `1100` | 运行态状态点呼吸 `scale(1 <-> 0.7), alpha(1 <-> 0.35)` |
| **环境循环** | `BubbleThinkingDotMs` | `1100` | 气泡思考态三点错相弹跳（`0 / 160 / 320ms` 延迟） |
| **环境循环** | `PreviewDotBounceMs` | `1200` | 外观预览三点错相弹跳（`0 / 180 / 360ms` 延迟） |
| **定位高亮** | `JumpHighlightMs` | `1400` | 引用跳转/搜索命中消息外圈脉冲高亮（`1500ms` 清除） |
| **骨架屏** | `ShimmerSweepMs` | `1450` | 骨架屏流光扫过周期 |
| **引导聚焦** | `SpotlightPulseMs` | `1900` | 引导聚光环外晕脉冲周期 |
| **头像动效** | `AvatarClipPulseMs` / `RippleMs` / `ScanMs` | `2000 / 2200 / 2400` | Bot 头像脉冲 / 涟漪 / 扫描循环及浮动 `2200ms` |
| **折光漂移** | `FoldHeaderDriftMs` | `4300` | 折光顶栏缓慢光影往复漂移（`FoldMotion.foldedHeader`） |

---

### 1.3 缓动曲线与 M3 Expressive 弹簧物理（Easings & Springs）

#### 缓动曲线表（`HermesMotionTokens.Easings`）

| 令牌 | 贝塞尔控制点 | 语义与适用组件 |
| --- | --- | --- |
| `Standard` | `CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)` | M3 标准/强调减速主曲线：抽屉滑入、底栏面板、左栏行右滑、引导卡入场、气泡位置/回缩、预测返回回位 |
| `StandardDecelerate` | `CubicBezierEasing(0.0f, 0.0f, 0.0f, 1.0f)` | 仅入场减速：顶部横幅、悬浮卡片出现 |
| `StandardAccelerate` | `CubicBezierEasing(0.3f, 0.0f, 1.0f, 1.0f)` | 仅离场加速：弹层与 Toast 收起 |
| `EmphasizedDecelerate` | `CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)` | 大尺寸容器展开（全屏页、模态对话框） |
| `EmphasizedAccelerate` | `CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)` | 大尺寸容器退场 |
| `BubbleOvershoot` | `CubicBezierEasing(0.2f, 0.9f, 0.25f, 1.0f)` | 悬浮气泡从贴边句柄展开与审批卡弹出（轻微弹性冲量） |
| `FastOutSlowIn` | `FastOutSlowInEasing` (`0.4, 0.0, 0.2, 1.0`) | 标签切换 `rememberTabPosition`、右栏动态结算 `ChatPanelMotion`、折光漂移 |
| `Linear` | `LinearEasing` | 线性倒计时进度条、音频波形采样 |

#### M3 Expressive 弹簧表（`HermesMotionTokens.Springs` + `MotionScheme.expressive()`）

| 弹簧令牌 | 阻尼比 `dampingRatio` | 刚度 `stiffness` | 过冲特性 | 适用场景 |
| --- | ---: | ---: | --- | --- |
| `spatialFast()` | `0.72f` | `700f` | 轻快有弹性 | 折叠箭头 `hermesChevron`（`0° <-> 90°`）、状态胶囊、`<= 200ms` 揭示 |
| `spatialDefault()` | `0.78f` | `380f` | 平衡弹性 | 消息入场 `hermesEnter`、卡片展开、抽屉与浮层位移动效 |
| `spatialSlow()` | `0.80f` | `200f` | 柔和沉稳 | 大范围布局切换、悬浮气泡跨态形变 |
| `effectsFast()` | `1.00f` | `1200f` | **临界阻尼零过冲** | 切换会话淡入 `rememberHermesSwitchFade`、图标着色、透明度切换 |
| `effectsDefault()` | `1.00f` | `600f` | **临界阻尼零过冲** | 表面色调、暗幕遮罩透明度 |
| `effectsSlow()` | `1.00f` | `300f` | **临界阻尼零过冲** | 自动待机渐暗、浅深主题过渡 |
| `slidingLens()` | `0.85f` | `515f` | 微弹跟手 | 分段控件玻璃透镜 `SlidingMotion`（`visibilityThreshold = 0.002f`，速度限幅 `[-6, 6]` 格/秒，外部同步超时 `290ms`） |

> Compose 优先通过 `MaterialTheme.motionScheme`（在 `HermesTheme` 中挂载 `MotionScheme.expressive()`）读取 `fastSpatialSpec()` / `defaultSpatialSpec()` / `slowSpatialSpec()` / `fastEffectsSpec()` / `defaultEffectsSpec()` / `slowEffectsSpec()`；在非 Compose 或自定义物理微调场景下使用 `HermesMotionTokens.Springs.*` 精确数值。

---

### 1.4 减弱动效回退体系（Reduced Motion · R18）

`rememberHermesReducedMotion()` 同时汇聚三个独立来源，任意一个为真即进入零动画模式：

1. **应用内设置**：`LocalHermesReducedMotion.current`（来自外观设置「减少动态效果」，`AppearancePreferences.reduceMotion`）。
2. **Android 系统全局设置**：实时监听 `Settings.Global.ANIMATOR_DURATION_SCALE`（当值 `== 0f` 时生效，通过 `ContentObserver` 响应运行时切换）。
3. **Compose 协程动画缩放**：`coroutineContext[MotionDurationScale]?.scaleFactor == 0f`（覆盖 Compose UI 测试与无障碍覆盖场景）。

| 动效类别 | 正常模式 | Reduced Motion 回退行为 |
| --- | --- | --- |
| 有限补间 / 弹簧（入场、抽屉、弹窗、箭头、切换淡入） | `spatial*Spec()` / `effects*Spec()` / `tween(...)` | 统一返回 `snap()`；`Animatable` 直接 `snapTo(1f)`，零位移动画 |
| 骨架屏 Shimmer (`1450ms`) | 线性渐变往复扫光 | 静止纯色块 `surfaceContainer`，不执行无限循环 |
| 引导聚光环 (`1900ms`) | `3dp -> 7dp` 外晕呼吸 | 静态 `2dp` `primary` 边框 + 固定 `3dp` 外晕，引导卡零上浮直接出现 |
| 悬浮气泡状态形变 & 呼吸点 | `240ms` 形变、贴边回缩、圆点弹跳 | 尺寸/位置瞬间到位；等待圆点保持静态 `alpha = 0.65f` |
| 折光顶栏 (`FoldMotion`) & 头像动效 | `4300ms` 光影漂移 / 头像脉冲扫描涟漪 | 固定静态折面位置（`driftX = 0.5f`），头像零位移动画 |
| 预测返回手势 (`PredictiveBack`) | 拖动时目标容器缩放到 `0.945` + 偏移 `12dp` + 圆角 `18dp` | 不缩放/不变形页面，仅显示边缘返回指示并在达到提交距离时立即逐层回退 |
| 滚动定位（引用跳转/回底） | 平滑滚动 | `scrollTo` 立即定位 |

---

### 1.5 打字机流式输出节律（Typewriter Streaming Cadence）

| 通道 | 刷新间隔 | 常规步进 | 积压加速阈值与步进 | 有效速率 | 起播前摇 | 滚动跟随策略 |
| --- | ---: | ---: | --- | --- | --- | --- |
| **主会话聊天** | `24 ms` | `2` 字符/帧 | 剩余 `> 80` 字符时 `4` 字符/帧 | `~83–167` 字/秒 | 无工具 `160 ms`；有工具 `460 ms` 更新步骤、`920 ms` 开写 | 仅当 `!scrollToBottomVisible`（距底 `<= 24dp`）自动贴底；用户上翻后严格锁定阅读位置（R15 / U07） |
| **悬浮气泡** | `28 ms` | `1` 字符/帧 | 积压 `> 120` 字符时 `2` 字符/帧 | `~36–71` 字/秒 | 默认思考态停留 `450 ms`（`instantArrive` 时跳过）；执行态停留 `950 ms`（多步骤 `900 / 1800 / 2700 ms`） | 首字立即渲染防空白；气泡宽度随字符数单调增宽并严格限幅 `<= 2/3` 宿主宽度；气泡内正文距底 `> 24dp` 时暂停自动滚底 |

> **真实 SSE 接入建议**：真实服务端流式输出时，利用本地缓冲队列按上述 `24ms` / `28ms` 帧预算批量消费新增字符，既消除 Markdown 单字高频重组引起的慢帧（R15），又保证弱网突发包平滑展开。

---

### 1.6 悬浮气泡自动待机与状态机（Auto-Standby Countdown）

```mermaid
stateDiagram-v2
    [*] --> Standby: 初始贴边细柄 18x56dp
    Standby --> Actions: 轻点贴边柄 (8s 计时)
    Standby --> Thinking: 收到新任务 (450ms)
    Standby --> Working: 工具执行开始 (950ms)
    Standby --> Approval: 权限审批 (48s)
    Standby --> Clarify: 问题确认 (55s)

    Thinking --> Streaming: 首字到达
    Working --> Streaming: 动作完成
    Streaming --> Reading: 输出结束 (启动 5s/10s/18s 计时)

    Reading --> Actions: 轻点正文 (8s 计时)
    Reading --> Dimming: 剩余 <= 1500ms (opacity 0.72)
    Dimming --> Standby: 计时归零 (贴边回缩 220ms)
    Reading --> Reading: 滚动正文 (+10s, 上限 30s)
    Reading --> Standby: 向停靠边轻甩 (vx > 450dp/s & dx > 30dp)

    Actions --> Reading: 轻点正文/宿主空白/8s 到期(有正文)
    Actions --> Standby: 8s 到期(无正文) / 向停靠边轻甩
    Actions --> Keyboard: 点键盘按钮 (暂停计时)
    Actions --> Working: 按住说话松开发送 (>=350ms)

    Keyboard --> Reading: 收起输入法/点空白 (保留草稿)
    Keyboard --> Clarify: 取消补充回答 (恢复倒计时)
    Keyboard --> Working: 发送消息

    Approval --> Clarify: 允许且队列有后续项 (1/2 -> 2/2)
    Approval --> Working: 允许且为末项 / 拒绝(清空后续依赖)
    Approval --> Standby: 48s 超时 (Toast 请求已超时收起)

    Clarify --> Working: 选择选项 / 自由文本提交
    Clarify --> Keyboard: 点键盘补充回答
    Clarify --> Standby: 55s 超时

    Standby --> Dismissed: 拖入底部磁吸靶
    Reading --> Dismissed: 拖入底部磁吸靶
    Actions --> Dismissed: 拖入底部磁吸靶
    Working --> Dismissed: 拖入底部磁吸靶 (后台任务不中断)
```

#### 自动待机精确参数表（`HermesMotionTokens.BubbleTimers`）

| 场景 / 规则 | 精确阈值与数值 | 说明 |
| --- | --- | --- |
| 短回复自动待机 | 字数 `<= 30` -> **`5,000 ms` (`5s`)** | 快速确认类短句尽快让出宿主画面 |
| 中等回复自动待机 | 字数 `31..120` -> **`10,000 ms` (`10s`)** | 常见摘要回答停留时长 |
| 长回复自动待机 | 字数 `> 120` -> **`18,000 ms` (`18s`)** | 多段长文给予充分阅读窗口 |
| 展开操作底栏待机 | `actions` 态 -> **`8,000 ms` (`8s`)** | 到期若有正文先回落 `reading` 并重计 `5/10/18s`；无正文直接缩回 `standby` |
| 渐暗预警期 | 即将回缩 `standby` 前最后 **`1,500 ms` (`1.5s`)** | 透明度在 `350ms` 内降至 `0.72f`（`dimming`），提示即将贴边 |
| 滚动顺延规则 | 每次滚动顺延 **`+10,000 ms` (`+10s`)** | 防抖 `400 ms`；保底 `10s`（`reading`）/ `8s`（`actions`）；封顶 **`30,000 ms` (`30s`)** |
| 倒计时步进 | `100 ms` tick | 驱动渐暗切换与工作台遥测 |
| 审批 / 确认超时 | 审批 **`48s`** / 确认 **`55s`**（`1,000 ms` tick） | 归零清空队列并缩回 `standby`，弹系统提示 `"请求已超时收起"` |

---

### 1.7 骨架屏、引导聚光环与预测返回微动效

#### 骨架屏流光（`HermesMotionTokens.ShimmerMotion`）
- 渐变三段色：`surfaceContainer (25%) -> surfaceContainerHigh (50%) -> surfaceContainer (75%)`。
- 背景尺寸 `200% × 100%`，水平位移 `200% -> -200%`，周期 `1450 ms`，`FastOutSlowIn` 无限循环。
- 减弱动效态直接渲染纯色 `surfaceContainer`，零闪烁。

#### 引导聚光环与锚定卡片（`HermesMotionTokens.SpotlightMotion`）
- **多孔暗幕**：单一全屏 Path 采用 `PathFillType.EvenOdd`，主目标孔圆角 `14.dp`（实操引导外扩 `5.dp`，渐进轻提示外扩 `4.dp`），附加可交互区域（如底栏输入框、已弹起 IME）同步挖孔，遮罩底色 `rgba(11, 15, 28, 0.44)`。
- **脉冲聚光环**：`2.dp` `primary` 描边，外晕半径 `3.dp <-> 7.dp`、透明度 `24% <-> 10%`，周期 `1900 ms`（`RepeatMode.Reverse`）。
- **锚定卡片**：实色不透明底面（浅色 `surfaceContainerLowest`，深色 `surfaceContainerHigh`），最大宽 `min(316.dp, W - 24.dp)`，与聚光环净距 `12.dp`，入场 `200 ms` `Standard` 上浮 `6.dp -> 0`（透明度始终 `1f` 杜绝半透明字叠字）。步骤指示点 `6.dp -> 16.dp`（`200 ms`）。当目标位于抽屉内时，追踪循环最多运行 `280 ms` 直到连续两帧坐标稳定。

#### Android 14 预测返回视觉变换（`HermesMotionTokens.PredictiveBackMotion`）
- 边缘触发带 `20.dp`（排除顶部 `26.dp` 与底部 `20.dp`），启动滑距 `10.dp` 且满足向内位移 `> 6.dp`、`|dy| <= |dx| * 1.15`。
- 进度 `p = (inwardDp / 96f).coerceIn(0f, 1f)`，提交门槛 `52.dp`（`p >= 0.5417`），提交防抖 `180 ms`：
  - **目标预览层**（优先级：`Sheet/Dialog` > `Left/Right Drawer` > `Screen`）：
    - `scale = 1f - 0.055f * p`（`1.000 -> 0.945`）
    - `translationX = sideSign * 12.dp * p`
    - `cornerRadius = 18.dp * p`
  - **边缘返回药丸**（`44.dp` 圆形，距边 `6.dp`，Y 轴夹紧 `[48.dp, height - 48.dp]`）：
    - `alpha = (0.25f + 0.90f * p).coerceAtMost(1f)`
    - `shiftX = sideSign * 14.dp * p`
    - `scale = 0.76f + 0.28f * p`
    - 跨过 `52.dp` 进入 `armed` 态切换 `primaryContainer` + `primary` 描边。
  - 取消时 `180 ms` `Standard` 回位；程序调用返回触发 `400 ms` 快闪。

---

## 2. 手势逻辑矩阵（Gesture Logic Matrix）

### 2.1 手势总览速查表

| 手势对象 | 触发手势 | 核心数值阈值 | 取消/冲突仲裁 | 无障碍（TalkBack）替代 |
| --- | --- | --- | --- | --- |
| **左抽屉「历史」** | 顶栏左上角按钮 / 主内容区右滑 | `dx > 54dp` 且 `\|dx\| > \|dy\| * 1.4`；宽 `86%`（横屏 `<= 340dp`） | 零可见 `×`；左滑 / 点暗幕 / 系统返回关闭；遇水平滚动条/输入控件让权 | 顶栏按钮 + `paneTitle("历史")` + `dismiss` |
| **右抽屉「当前会话」** | 主内容区左滑（无顶栏入口） | `dx < -54dp` 且 `\|dx\| > \|dy\| * 1.4`；实时跟手结算速度 `>= 400dp/s` 或位移 `>= 50%` 宽 | 零可见 `×`；极简模式禁用；展开时先收起 IME 并清焦点；`16dp` 物理边缘防撞系统返回 | `CustomAccessibilityAction("查看会话活动与产出")` + `dismiss` |
| **Android 14 预测返回** | 左右物理边缘 `20dp` 内向内拖 | `slop = 10dp`，提交 `52dp`，最大预览 `96dp`，防抖 `180ms` | 9 层严格优先级栈；在未读角标、悬浮气泡、滑块上不劫持 | 系统返回键 / 手势全链路一致 |
| **未读角标拖曳标已读** | 任意方向拖出未读徽章 | 欧氏距离 `>= 52dp`；热区 `48×48dp`；原位透明度 `0.2f` | 跨阈震动 `LongPress` 并变形 `30dp` 勾号；`< 52dp` 弹回；按按下瞬间快照清零防误读新消息（R14） | `stateDescription` + `CustomAccessibilityAction("标为已读"/"全部标为已读")` |
| **会话行侧滑与长按** | 右滑露操作 / 长按菜单 | 右滑 `54dp` 展 `132dp`（归档/删除）；实装阈值 `min(w*0.35, 46dp)`；长按 `450ms`（移动 `>10dp` 取消） | 左滑优先收起已展开行，再左滑才关抽屉；置顶会话禁删；归档弹可撤销 Snackbar（R07/U01） | 长按菜单与行内更多按钮双入口 |
| **消息长按与内联操作** | 长按消息正文 / 点击编辑 | `combinedClickable(onLongClick)` / `450ms`；引用回跳 `1400ms` 脉冲 | 触发 `PressedActionMenu`：复制、引用追问、锚定分支、原地编辑重发（无编辑弹窗）、按轮分享、6 表情单选、朗读 | 语义长按动作与底部快捷操作栏 |
| **悬浮气泡拖拽/甩边/关闭** | 拖动本体 / 甩向停靠边 / 拖至底靶 | `slop = 8dp`；正文纵滚让权比 `1.15`；甩边 `\|vx\| > 450dp/s` 且 `\|dx\| > 30dp`；磁吸靶底带 `130dp` 半径 `58dp` | 关闭靶仅拖动中显现；热区放手仅关气泡不中断任务（R26）；松手自动吸左/右缘并夹紧 `10dp` 边距 | 宿主顶栏「重新开启悬浮气泡」+ `contentDescription` |
| **悬浮气泡按住说话** | 长按底部麦克风胶囊 | 上滑取消 `> 42dp`（静默无 Toast）；过短 `< 350ms`（弹 `"语音过短"`） | 按下暂停待机/审批计时；成功发送静默零 Toast；取消/失败后恢复原计时器 | 旁置 `44×42dp` 键盘按钮支持无语音文字输入 |
| **队列堆叠与照片拖选** | 队列头纵拖 / 照片长按拖选 | 队列头在 `longPressTimeout` 内纵移超 `touchSlop` 调整 `Stack/Peek/List`；照片右上 `48dp` 长按连续范围勾选，底 `1/8` 区域悬停 `220ms` 自动滚屏 | 队列长按卡片进入 `reorderable` 拖拽重排；仅真实 `UP` 提交外部落点 | 队列展开按钮与常规点选复选框 |

---

### 2.2 左 / 右边缘滑动抽屉规范（Zero `×` Button Charter）

1. **硬性零关闭按钮约束**：左抽屉（「历史」）与右抽屉（「当前会话」）头部严禁放置任何 `×` 关闭图标按钮。关闭路径统一为三项：向抽屉来源侧滑动、点击暗幕遮罩（`scrim`）、或触发系统返回。
2. **左抽屉宽度与圆角**：竖屏 `86%` 屏宽，横屏夹紧为 `min(86%, 340.dp)`，右侧圆角 `28.dp`；左边缘在横屏时追加 `cutoutLeft` 安全内边距。
3. **右抽屉纯手势入口与 `ChatPanelMotion` 物理**：
   - 顶栏不设右抽屉图标按钮，用户从对话内容区向左滑动即可拉出（极简模式关闭）。
   - Compose 实装（对齐 `ChatSidePanel.kt`）：`panelWidth = minOf(420.dp, maxWidth - 32.dp)`（横屏按 `min(86%, 340.dp)` 与单手可读性协调），拖动期间直接修改 `revealed = (revealed - dx).coerceIn(0f, widthPx)`（1:1 零延迟），暗幕透明度 `0.32f * revealed / widthPx`。
   - 松手结算判定：`abs(velocityPx) >= 400.dp.toPx()` 时按速度方向决定开关，否则按 `revealed >= widthPx * 0.5f`；结算补间时长 `round(100 + 130 * abs(target - revealed) / widthPx)` ms（`FastOutSlowInEasing`）。
   - 展开瞬间自动隐藏软键盘并清除输入焦点；手势关闭监听挂在固定视口层而非移动中的抽屉表面，防止坐标系抖动。
4. **手势冲突防线**：
   - `SplitWorkspaceLayout` 副窗水平切页在左右物理边缘各设 **`16.dp` 护栏**（`SPLIT_EDGE_GUARD_DP = 16f`），避免与 Android 14 / ColorOS 边缘返回手势碰撞。
   - 聊天区水平抽屉手势对所有水平滚动子容器（代码块、宽表格、横向 Peek 胶囊栏）及输入控件主动让权。

---

### 2.3 Android 14 预测返回 9 层退栈优先级（Predictive Back Unwind Stack）

严格按从高到低的 9 层优先级单步退栈，确保任何界面、弹窗、引导或嵌套抽屉都不会陷入返回死循环（对应 `HermesBackLayer` 与 `resolveTopBackLayer()`）：

```mermaid
flowchart TD
    B[触发系统返回 / 边缘预测返回] --> L1{1. Modal / BottomSheet / Dialog 打开?}
    L1 -- 是 --> A1[关闭当前弹窗或面板]
    L1 -- 否 --> L2{2. 软键盘 IME 已弹出?}
    L2 -- 是 --> A2[收起 IME; 若在气泡键盘态则保留草稿回退]
    L2 -- 否 --> L3{3. 浮层 Popover / Slash / 附件 / 录音 / 分享多选?}
    L3 -- 是 --> A3[重置瞬态聊天浮层并保留滚动位置]
    L3 -- 否 --> L4{4. 会话内搜索栏打开?}
    L4 -- 是 --> A4[关闭搜索并清除高亮]
    L4 -- 否 --> L5{5. 引导 Coach Mark / Walkthrough 激活?}
    L5 -- 是 --> A5[跳过/关闭引导层; 左抽屉内不越权拦截]
    L5 -- 否 --> L6{6. 原地编辑 Inline Rewrite 激活?}
    L6 -- 是 --> A6[取消编辑并恢复原会话视图]
    L6 -- 否 --> L7{7. 左/右抽屉打开?}
    L7 -- 是 --> A7[左: 服务器菜单→侧滑行→搜索词→子视图→关抽屉<br/>右: 二级面板→关抽屉]
    L7 -- 否 --> L8{8. 二级页面 / 分屏 / 两步向导?}
    L8 -- 是 --> A8[两步配置向导 Step 2→Step 1→chat、登录 Step 2→Step 1→chat;<br/>设置子页→设置首页; 分屏内导航→关分屏; 退回 historyStack 或 chat]
    L8 -- 否 --> L9[9. 对话首页根层: 提示已在首页或交由系统退出桌面]
```

> **Compose 实现要点**：使用 `androidx.activity.compose.PredictiveBackHandler` 封装为 `HermesPredictiveBackHandler`。同一时刻仅最高优先级层处于激活消费状态；`progress.collect { state.update(it) }` 实时驱动 `Modifier.hermesPredictiveBackSurface(state)` 的 `scale/translationX/cornerRadius`；若用户在松手前撤回手势，`collect` 抛出 `CancellationException`，在 `catch` 中仅重置预览态而不触发退栈。另按已拍板决策 `D-06`，首次配置向导收敛为 **2 步**（Step 1：本机/远端连接与模型；Step 2：默认 Bot 与外观 → 开始使用；无 Step 3 权限页），系统返回逐层退栈路径为 `Step 2 -> Step 1 -> Chat`。

---

### 2.4 隐式滚动提示与自然探出十条宪章（Implicit Scroll Affordance & Peek Charter）

| 序号 | 宪章规则 | 硬性工程标准 |
| ---: | --- | --- |
| **1** | **零可见滚动条** | 所有横/纵向滚动容器不绘制可见滚动条轨与滑块（Compose 默认无常驻滚动条，严禁自绘常驻滑条）。 |
| **2** | **保留原生惯性与边界反馈** | 完整保留原生触摸 Fling 惯性与 `OverscrollEffect`，禁止为隐藏滚动条而关闭滚动弹性。 |
| **3** | **自然探出 15%–30%** | 横向内容超宽时，依靠容器边界自然裁切下一枚完整元素，使其露出 **15%–30%** 宽度；纵向列表由底边自然截断下一卡片或正文行。 |
| **4** | **禁止均分压缩** | 严禁为了在屏幕内硬塞整数个卡片而缩小字号、压窄元素宽度或强行等分多列。 |
| **5** | **禁止伪造不完整感** | 严禁使用伪省略号（`...`）、压扁卡片或截断元素内部文字来假装“还有更多”；被边界裁切的探出项自身必须保持 **100% 完整固有尺寸与内部结构**。 |
| **6** | **禁止冗余滑动提示控件** | 严禁添加左右翻页箭头、`"左滑查看更多"` / `"滑动查看更多"` 引导文案、或无意义的横向滚动进度条。 |
| **7** | **末项 100% 完整可达** | 所有横向滚动条配置尾部留白 `contentPadding = PaddingValues(end = 16.dp)`；纵向列表底部留足 `20dp–28dp + safeBottom`，确保滚到底时末项不被圆角、底栏或手势导航条遮挡。 |
| **8** | **跨屏宽自适应保持探出** | 横向卡片使用内容自适应宽（`wrapContentWidth`）或视口比例限幅公式（相册缩略图 `clamp(88dp, 27.5%, 116dp)`、主题预设卡 `clamp(96dp, 27.5%, 124dp)`），保证 `360dp / 390dp / 430dp / 横屏` 探出意图均成立。 |
| **9** | **不满一屏绝不强截** | 内容总宽未超出视口（如 3 项分段控件或少量芯片）时完整居中/平铺展示，严禁人为制造残缺裁切。 |
| **10** | **宽表格边界渐隐与代码块容器隔离** | 宽表格（`HermesWideTableContainer`）固定首列（`maxWidth = 122.dp`，水平滚动后投射 `4.dp` 右侧微阴影），右侧叠加 `24.dp` 渐变淡出蒙层（`Transparent -> surfaceContainerLow`），滚至最右端时 `160ms` 淡出至 `alpha = 0`；超长代码块仅在自身容器内横向滚动，严禁撑破外层消息流宽度。 |

#### 重点 Peek 容器映射表

| 区域 | 容器定位 | 方向 | 探出与尺寸契约 |
| --- | --- | --- | --- |
| 新会话快捷词 | 空态快捷词行 | 横向 Peek | 不换行、内容固有宽、`paddingHorizontal = 16.dp`，第 2/3 条自然探出 `18%–28%` |
| 附件相册条 | 相册快选轨 | 横向 Peek | 卡片宽 `clamp(88dp, 27.5%, 116dp)`，`gap = 10.dp`，3 张完整 + 第 4 张探出 `~22%` |
| 草稿附件条 | 输入栏附件轨 | 横向 Peek | 固有宽缩略图/文件卡片，`paddingEnd = 16.dp`，超 3 项探出 `~20%` |
| 外观主题预设 | 主题预设横排 | 横向 Peek | 卡片宽 `clamp(96dp, 27.5%, 124dp)`，`gap = 10.dp`，全出血滚动 + 尾留白 `16.dp` |
| 模型排序/服务商/Bot 筛选 | 筛选胶囊条 | 横向 Peek | 字体放大 `>= 1.15x` 时仍保单行不折行，排序条间距扩展 `8dp -> 14dp` |
| 宽 Markdown 表格 | `HermesWideTableContainer` | 横向 Peek + 渐隐 | 首列粘性 `<= 122.dp` + 右侧 `24.dp` 渐变渐隐（末列附加 `18.dp` 右内边距） |
| 对话 / 设置 / 抽屉 / 气泡正文 | 主消息流与列表 | 纵向 Peek | 零滚动条 + 自然内容高度 + 底部安全留白 |

---

### 2.5 未读角标拖拽标已读（Unread Badge Drag-to-Mark-Read）

对齐 `UnreadBadge.kt`：
- **触摸热区与视觉**：最小可点击容器 `48.dp × 48.dp`（`HandTarget`），常规数字徽章 `minWidth = 21.dp`、`minHeight = 21.dp`（超过 99 显示 `99+`），红点模式 `12.dp`。
- **跟手浮标**：触发 `touchSlop` 后在未裁剪的 `Popup(focusable = false, clippingEnabled = false)` 中随指针 1:1 移动，原位置徽章降透明度至 `0.2f`（或隐藏）。
- **提交阈值与震动**：欧氏拖拽距离 `hypot(dx, dy) >= 52.dp` 时进入 `armed` 态：
  - 首次跨越阈值触发一次 `HapticFeedbackType.LongPress`；
  - 外观变形为 `30.dp` 圆形完成态（`primary` / `ok` 底色、`1.5.dp` `surface` 描边、内置 `18.dp` `ic_check` 图标、`scale = 1.14`）。
- **松手结算**：
  - 距离 `< 52.dp` 或被系统打断：归位 `Offset.Zero`，保持未读；
  - 距离 `>= 52.dp` 松手：仅清除**按下瞬间捕获的 `UnreadSnapshot`**（避免拖拽期间新到的消息被误标已读，满足 R14），并弹轻提示 `"已标为已读"`。

---

### 2.6 会话行滑动操作与消息长按交互

#### 会话行侧滑与长按（`MessageList.kt`）
- **左抽屉右滑**：向右滑动 `dx > 54.dp`（`|dx| > |dy| * 1.4`）前景平移 `132.dp`（`180ms Standard`），露出左侧「归档」与「删除」胶囊；向左滑动时，若已有展开行则优先收起该行，二次左滑才关闭左抽屉。
- **Compose `MessageList` 连续跟手**：按方向仲裁后实时驱动 `offset`，松手阈值 `min(revealWidth * 0.35f, 46.dp)`。
- **保护与撤销**：已置顶或存在未决审批的会话禁止直接删除（提示 `"请先取消置顶"`）；归档后立即展示底部可撤销条（`ArchiveUndoBar`，R07 / U01），连续归档按发起顺序保留最近可撤销项，撤销条消失后仍可在「已归档」恢复。
- **长按菜单**：按住 `450 ms`（位移 `> 10.dp` 取消）弹出上下文动作菜单（置顶/取消置顶、标为已读/未读、重命名、归档会话、删除会话）。

#### 消息长按与直接操作（`InlineRewrite.kt` + `MessageList.kt`）
- **长按上下文菜单**：`combinedClickable(onLongClick = ...)` 弹出锚定操作菜单，包含：复制、引用追问（跳回原消息并播放 `1400ms` 脉冲高亮，U04）、从此处新建锚定分支、编辑并重发、按轮分享（R21）、6 表情单选回应（`👍 ❤️ 🎉 🤔 👀 👎`）、语音朗读。
- **原地编辑并重发（Inline Rewrite，R01）**：点击用户消息编辑后，直接隐藏该轮及后续消息并将底栏输入区原地切换为编辑态（独立缓冲区，隔离原草稿与待发队列），**严禁弹出文本编辑对话框**；仅在点击发送时弹出二次确认框说明将移除的后续轮次，确认后截断重发，取消则保留编辑草稿。

---

### 2.7 悬浮气泡手势与按住说话规范（`SessionBubbleHost.kt`）

1. **拖拽与正文纵滚仲裁**：
   - 触摸滑距 `8.dp`；当手指落在可纵向滚动的正文区内且 `|dy| > |dx| * 1.15` 时，立即让权给正文滚动并同时顺延待机计时 `+10s`；否则捕获指针进入拖拽态，暂停待机计时并关闭位移动画。
   - 拖动中实时将气泡限制在宿主可见边界内（`x ∈ [0, hostW - bubbleW]`，`y ∈ [10.dp, hostH - min(bubbleH, 80.dp)]`）；松手停靠边距为水平 `10.dp`、垂直 `12.dp`（窄窗/环境适配保底 `8.dp`）。
2. **高速甩边回缩（Flick-to-Tuck）**：
   - 在 `reading` 或 `actions` 态下，向当前停靠边甩出且满足 **`|vx| > 450 dp/s`**（`0.45 px/ms`）且 **`|dx| > 30.dp`**，立即跳过倒计时缩回 `18.dp × 56.dp` 贴边细柄（`220ms`）。
   - 非甩边松手则按中线吸附最近左右侧（`centerX < hostW / 2 ? Left : Right`）并重启待机计时。
3. **底部磁吸关闭靶（Drag-to-Dismiss）**：
   - 尺寸 `56.dp × 56.dp`（短高屏 `<= 450dp` 缩为 `46.dp`），距底 `24.dp`（短高屏 `10.dp`）。
   - **平时彻底隐藏**（`alpha = 0, scale = 0.7`），仅在气泡开始拖拽后渐显（`160ms`）。
   - 热区判定：指针进入宿主底部 `130.dp` 区域，且「指针到靶心距离 `<= 58.dp`」或「气泡底边中点到靶心距离 `<= 58.dp`」-> 靶标放大 `1.15×` 并转危险红。松手即关闭悬浮气泡（R26：绝不终止后台会话任务）。
4. **轻点展开/收起**：轻点贴边柄或正文切换 `actions`（披露 `键盘 + 按住说话` 底栏，`8s` 计时）；轻点宿主空白处折叠 `actions` 或收起键盘（保留未发草稿）；轻点琥珀色审批/确认顶栏直达原会话。
5. **按住说话（Hold-to-Talk）**：
   - 按下麦克风胶囊立即开始录音（外圈 `3.dp` `primary` 亮环 + `550ms` 三柱声波，暂停待机/审批倒计时）。
   - **上滑取消**：纵向向上位移 **`startY - currentY > 42.dp`** 时胶囊切换红色「松开取消」；松手后**静默取消（零 Toast）**并恢复原计时器。
   - **过短拦截**：未上滑取消但按住时长 **`< 350 ms`** 时，弹出系统提示 **`"语音过短"`** 且不提交。
   - **正常发送**：按住 `>= 350 ms` 且未取消，松手进入确认/提交流程（生产落盘遵循 **D-03 / R26** 前台 `SessionReplyActivity` 显式发送确认）；异常时弹 `"未识别语音"` / `"发送失败"`。

---

### 2.8 阅读位置稳定性机制（Reading-Position Stability · R15 / R19 / U07）

对齐 `ChatReadingPosition.kt` 与 `ReadingLine.kt`：

1. **底部跟随临界点**：距底 `<= 24.dp` 视为“在底部”（自动跟随新流式输出）；一旦用户手动上翻令距底 `> 24.dp`，立即解除跟随、显示回底按钮并锁定阅读锚点，直至用户滚回底部才恢复自动跟随（U07）。
2. **四级精确锚点恢复**：
   - **行级身份匹配（`ReadingRow`）**：按 `serverId` -> `admissionId` -> `timestamp` -> `localRef` 匹配消息行，兼容流式落库 ID 升级。
   - **分节键匹配（`ReadingSection`）**：按 `body:<ordinal>:<前 64 字符>` 精确匹配，Markdown 拆分重排时自动回退到最长公共前缀或最邻近序号。
   - **段内字符行定位（`ReadingLine`）**：`ReadingTextSection` 对有序 `ReadingTextLeaf` 执行 **O(log N) 二分查找**，捕获 `(blockStartOffset, utf16LineStartChar, lineTop, lineHeight)`，恢复时按行高比例插值计算新位置，在字号 `1.0x <-> 1.45x`、横竖屏切换和流式长文重排后仍精准停在刚才读的那一行（R15 / R19）。
   - **冷启与离线持久化（`ChatReadingPositionStore`）**：按 `(accountKey, profile, stableSessionId)` 写入 `SharedPreferences`，LRU 上限 **`80`** 个会话，每会话最多 **`6`** 个紧凑锚点（part 截断至 `128` 字符），离线重开/刷新无损复原。
3. **触发保存与恢复矩阵**：

| 触发事件 | 锚点策略 | 保证结果 |
| --- | --- | --- |
| 流式输出追加 | 仅 `atBottom` 滚底；上翻后按 `ReadingLine` 锁位 | 零跳屏、零抢滚动权 |
| 设置页开关切换 / 子页返回 | 保持 `LazyListState` 索引与偏移 | 切开关不弹回顶部 |
| IME 软键盘弹起 / 收起 | 布局变动前捕获锚点，变动后恢复 | 阅读句与输入框同步可见 |
| 屏幕宽度 / 横竖屏 / 分屏 / 系统字号变化 | 变更前捕获、重排后双阶段恢复 | `320dp–430dp` & `1.45×` 零偏移（R15） |
| 离线重开 / 断线重连恢复 | 读取 `ChatReadingPositionStore` 持久化锚点 | 回到离线前所读句子，慢响应不覆盖（R19） |

---

## 3. 响应式布局与真实手机环境规则（Responsive Layout & Real-Phone Environment）

### 3.1 窗口宽度分级与精确断点（Width Classes & Breakpoints）

| 窗口级别 (`HermesWindowClass` / `WindowWidthTier`) | 宽度范围（dp） | 代表视口 | 顶栏与内边距规范 | 抽屉 / 分屏策略 |
| --- | --- | --- | --- | --- |
| **`Narrow360`** (`COMPACT`) | `<= 375dp`（含 `320dp` 极端窄屏） | `360×780` | 顶栏侧区 `>= 44dp`，图标按钮 `40dp`（触控区 `>= 48dp` 外扩），正文边距 `14dp`，输入栏 `10dp`，设置页 `12dp`，向导 `14dp` | 抽屉 `86%`；Compact 下默认单栏聊天优先 |
| **`Standard390`** (`COMPACT`) | `376dp..411dp` | `390×844` | 顶栏侧区 `88dp`，顶栏 `56dp`，图标按钮 `44dp`（触控区 `48dp`），正文边距 `18dp`，输入栏 `12dp` | 抽屉 `86%`；手势拉出右抽屉 |
| **`Large430`** (`COMPACT`) | `412dp..599dp` | `430×932` | 沿用标准间距，Peek 卡片宽度封顶 `116dp`（相册）/ `124dp`（主题）保持第 4 项 `15%–30%` 探出 | 抽屉 `86%`（封顶 `370dp`） |
| **`Medium`** (`SplitWorkspaceLayout`) | `600dp..839dp` | 折叠屏/横屏手机 | 左主聊 + 右副窗双栏，最小单栏宽 `>= 280dp`，`16dp` 竖向分隔条（拖动调比 `30%..64%`，双击复原 `40%`） | 横屏抽屉封顶 `min(86%, 340dp)`，弹窗封顶 `480dp` |
| **`Expanded`** (`SplitWorkspaceLayout`) | `>= 840dp` | 横屏大屏/平板 | 左主聊 + 右副窗双栏，横向避让挖孔 `displayCutout.only(Horizontal)` | 同 `Medium`，更充裕正文阅读宽 |
| **`Landscape`**（短高形态） | 高 `<= 450dp`（策略宽限 `< 500dp`） | `780×360` / `844×390` / `932×430` | 顶栏单行水平排布（标题与副状态并排 `gap = 10dp`），安全顶高 `22dp`，手势条 `14dp` | 左侧挖孔 `28dp` / 右侧 `12dp`；抽屉限宽 `340dp`；气泡限 `<= 2/3` 实时视口 |
| **`SplitScreen`**（短高窄窗） | `360×420`（`heightDp <= 450dp`） | `360×420` | 复用 `Narrow360` 水平紧缩 + 短高垂直压缩；顶部状态栏居中变为 `36×4dp` 窗口抓手条 | IME 打开时自动折叠次级条，保持输入框 100% 可见 |

---

### 3.2 系统字号缩放规则（System Font Scaling · `1.0×` – `1.45×`）

| 系统字号倍率 `fontScale` | 正文倍率 | 标题阻尼倍率 `headScale` | 控件阻尼倍率 `ctrlScale` | 生效重排级别 |
| ---: | ---: | ---: | ---: | --- |
| **`1.00×`** | `1.00×` | `1.00×` | `1.00×` | 默认基线（应用内字号档 `0.86 / 0.93 / 1.00 / 1.12 / 1.26×`，乘数叠加） |
| **`1.15×`** | `1.15×` | `1.12×` | `1.10×` | `isFontScaled`：解除顶栏/按钮/输入框/胶囊/菜单项固定高度，改为 `heightIn(min = ...)` 自适应增高 |
| **`1.30×`** | `1.30×` | `1.22×` | `1.20×` | `isLargeFont`（触发阈值 `>= 1.28×`）：按钮组启用 `FlowRow` 折行，列表副标题允许 2 行，右值限宽 `44%` |
| **`1.45×`** | `1.45×` | `1.30×` | `1.28×` | 极端大字无障碍态：全卡片与向导按钮按 `minWidth = 110dp` 自动换行；极端内容头栏允许换行；R15 在 `320dp + 1.45×` 下验证零溢流 |

#### 字号放大硬性布局法则
1. **绝不写死可放大文字的容器高度**：所有包含文字的 `Button`、`TopAppBar`、`TextField`、菜单项与状态条必须用 `heightIn(min = ...)` 替代固定 `height(...)`，行高保持 `1.22–1.50` 防止 CJK 上下裁切。
2. **操作按钮折行 vs Peek 胶囊栏绝不折行**：
   - 审批按钮组、错误重试条、引导底栏、代码块头部栏在 `>= 1.30×` 时使用 `FlowRow` 自然折行；
   - **所有横向 Peek 轨道**（快捷词、参数胶囊、Bot 筛选、模型排序、相册缩略图、主题预设）严禁折成多行，必须维持单行横向滚动与 `15%–30%` 探出（模型排序条在缩放态扩大间距 `8dp -> 14dp` 与内边距 `12dp -> 15dp` 避免拥挤）。
3. **最小触控热区守恒**：常规交互控件始终维持 `>= 48.dp × 48.dp` 触控热区（视觉胶囊可小至 `28–36dp`，外层通过 Compose `minimumInteractiveComponentSize()` 补足热区）；仅在短高屏 + IME 极端挤压下允许次级工具图标视觉紧缩至 `30–32dp`。
4. **引导 Coach Mark 动态高度两阶段重算**：
   - 第一阶段通过 Compose `SubcomposeLayout` / `onSizeChanged` 按当前 `fontScale` 与视口宽测量真实折行高度 `cardH`；
   - 若 `max(spaceBelow, spaceAbove) < cardH`，切换紧凑内边距（`9dp × 13dp`）并重测；
   - 优先摆放在剩余空间充足的一侧并保持 `12.dp` 聚光环净距；若在 `>= 1.30×` 或短高屏中仍超高，为卡片赋予 `maxHeight = 可用净带高度` 并开启卡片内部无滚动条纵滚；
   - 在横屏下若卡片与聚光环产生 `> 4.dp` 重叠，优先水平挪移至聚光环左侧或右侧（`12.dp` 间距，隐藏上下箭头）；
   - 每次窗口尺寸、方向、`fontScale` 或 IME 状态变化后立即重算并贴合。

---

### 3.3 横屏与分屏短高视口预算（Landscape & Split-Screen · `heightDp <= 450dp` / `< 500dp`）

| 布局项 | 竖屏 `390×844` | 分屏 `360×420` | 横屏 `844×390` / `780×360` | 短高 + IME 弹出（`heightDp < 500dp`） |
| --- | ---: | ---: | ---: | --- |
| **状态栏高** | `34 dp` | `24 dp`（窗口抓手） | `22 dp`（左侧挖孔 `28dp` / 右 `12dp`） | 同左 |
| **手势导航条高** | `24 dp` | `16 dp` | `14 dp`（药丸宽 `148dp`） | 由 IME 替代（`0 dp`） |
| **软键盘估算高** | `214 dp` | `140 dp` | `132 dp` | 占位底部，压紧上层视口 |
| **顶栏高** | `56 dp` | `40–44 dp` | `40–44 dp`（标题+副状态单行横排） | **`36 dp`**（图标 `32dp`） |
| **待处理请求区上限** | 自然高（IME 开限 `36%`） | **`<= 50%`**（卡片 `6×10dp`） | **`<= 50%`**（按钮高 `30dp`） | **自动折叠隐藏**（保输入区 100% 可见） |
| **次级辅助条** | 正常显示 | 紧凑显示（胶囊高 `24dp`） | 紧凑显示 | **全部收起**（请求区、队列栈、参数胶囊、状态条、群成员栏）；`SplitWorkspaceLayout` 副窗折叠为 **`44dp` 摘要条** |
| **输入框上限** | `84–112 dp` | `<= 38 dp`（`min 20dp`） | `<= 38 dp`（`min 20dp`） | **`22–34 dp`**（发送/工具钮 `30dp`），100% 完整悬浮于 IME 正上方 |
| **底部弹窗 / 对话框** | `maxHeight = 82%` | `maxHeight = 88–90%` | `maxWidth <= min(W - cutout - 24, 480dp)` | `maxHeight = 92–94%`（紧贴 IME 顶部） |
| **悬浮气泡边界** | `<= 2/3 W × 2/3 H`（`256×510dp`） | `<= 2/3 W × 2/3 H`（`240×280dp`） | `<= 2/3 W × 2/3 H`（宽上限 `264dp`） | 同步夹紧至 IME 上方可用高度的 `<= 2/3`，水平边距恒守 `10dp` |

---

### 3.4 Android 14 Edge-to-Edge Insets 分层优先级（API 34+）

#### Activity 窗口底座配置（对齐 `MainActivity.kt`）
- 调用 `WindowCompat.setDecorFitsSystemWindows(window, false)`（或 `enableEdgeToEdge()`）。
- `window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES`。
- 通过 `WindowInsetsControllerCompat` 按当前浅/深外观同步 `isAppearanceLightStatusBars` 与 `isAppearanceLightNavigationBars`。
- **防双倍底部留白铁律**：对同时关心导航栏和软键盘的底部容器，统一使用 `WindowInsets.navigationBars.union(WindowInsets.ime)`（或仅在未消费 `navigationBars` 时串联 `.navigationBarsPadding().imePadding()`），杜绝 IME 弹出时底部多出一条 `24dp` 空白缝。

#### 六大界面 Insets 分层优先级矩阵

| 界面 / 层级 | `statusBarsPadding()` | `displayCutoutPadding()` | `navigationBarsPadding()` | `imePadding()` | 特殊说明 |
| --- | --- | --- | --- | --- | --- |
| **1. 私聊页 (`Chat`)** | 仅加在 `TopBar`（壁纸/折光背景可延展至状态栏下） | 根容器施加 `only(Horizontal)` 避让横屏挖孔 | 仅加在 `Composer` 底部（与 `ime` 取并集） | 加在 `Composer` 外壳，短高屏同时触发次级条折叠 | 消息流底部仅留内容呼吸 `24–28dp`，不重复加导航栏高度 |
| **2. 群聊页 (`Group`)** | 仅加在 `TopBar` | 根容器施加 `only(Horizontal)` | 加在群输入栏底部（与 `ime` 取并集） | 加在群输入栏外壳，短高 + IME 隐藏成员栏与上下文条 | 与私聊保持完全一致的底部基准线 |
| **3. 底部面板与图库 (`Sheets / Gallery`)** | 暗幕全屏铺底不加；全屏图库顶栏加 `statusBarsPadding()` | 横屏面板限宽并避让左右挖孔；图库加全向 `displayCutoutPadding()` | 面板内容底加 `navigationBarsPadding()`（图库缩略图条额外留 `18dp`） | 面板内有输入框时与 `navigationBars` 取并集上推 | 暗幕 `scrim` 延伸至导航条背后，交互按钮绝不落入系统手势条 |
| **4. 首次配置向导与登录 (`Setup 2-Step / Login`)** | 顶部 2 步进度栏加 `statusBarsPadding()` | 内容滚动区与底栏加 `only(Horizontal)` | 固定底部 CTA 栏（Step 1 继续 / Step 2 开始使用）加 `navigationBarsPadding()` | 与底部 CTA 取并集，IME 打开时自动收紧底栏上下内边距至 `6–8dp` | 无 Step 3 权限页（D-06）；焦点输入框自动滚入可见区防遮挡 |
| **5. 系统提示与撤销条 (`Toasts / ArchiveUndoBar`)** | 不适用 | 最大宽扣除 `cutoutLeft + cutoutRight + 24dp` | 无 IME 时距底 `navBar + 18dp`（向导页抬升至 `navBar + 78dp`） | IME 打开时抬升至 `ime + 12dp` | 仅操作按钮响应点击，绝不阻挡底层滑动 |
| **6. 悬浮气泡 (`Floating Bubble`)** | `WindowMetrics.windowInsets.getInsetsIgnoringVisibility(systemBars or displayCutout)` | 同步避让横屏前摄挖孔 + 保持 `10dp` 边距 | 拖拽与磁吸关闭靶避让手势条（`bottom >= nav + 10..24dp`） | 键盘态自动上移并重新按 IME 上方净高计算 `<= 2/3` 边界 | 系统悬浮窗遵循 `GuideVisualWindow.kt` 物理安全区 |

---

## 4. Jetpack Compose 集成示例

```kotlin
// 1. 统一应用动效与减弱动效回退
val reducedMotion = rememberHermesReducedMotion()
val drawerAnimSpec = HermesMotionTokens.tweenOrSnap<Float>(
    durationMillis = HermesMotionTokens.Durations.DrawerSlideMs,
    easing = HermesMotionTokens.Easings.Standard,
)

// 2. 挂载 Android 14 九层优先级预测返回
val backState = rememberHermesPredictiveBackState()
HermesPredictiveBackHandler(
    entries = listOf(
        HermesBackLayerRegistration(HermesBackLayer.ModalOrSheet, modalOpen) { closeModal(); true },
        HermesBackLayerRegistration(HermesBackLayer.Ime, imeVisible) { hideIme(); true },
        HermesBackLayerRegistration(HermesBackLayer.FloatingPopover, popoverOpen) { closePopover(); true },
        HermesBackLayerRegistration(HermesBackLayer.InChatSearch, searchOpen) { closeSearch(); true },
        HermesBackLayerRegistration(HermesBackLayer.OnboardingCoachMark, coachVisible) { skipCoach(); true },
        HermesBackLayerRegistration(HermesBackLayer.InlineRewrite, rewriteActive) { cancelRewrite(); true },
        HermesBackLayerRegistration(HermesBackLayer.OpenDrawer, drawerOpen) { closeDrawer(); true },
        HermesBackLayerRegistration(HermesBackLayer.Subpage, onSubpage) { popSubpage(); true },
    ),
    state = backState,
    onRootBack = { showRootToast("已在对话首页") },
)

// 3. 在聊天页组合边缘抽屉手势、预测返回变形与 Edge-to-Edge 安全区
Box(
    modifier = Modifier
        .fillMaxSize()
        .hermesPredictiveBackSurface(backState)
        .hermesAdaptiveSafeAreaPadding(HermesSafeAreaSurface.ChatRoot)
        .hermesEdgeSwipeDrawer(
            openLeftEnabled = true,
            openRightEnabled = !minimalMode,
            onOpenLeft = { openLeftDrawer() },
            onOpenRight = { openRightDrawer() },
        ),
)
```
