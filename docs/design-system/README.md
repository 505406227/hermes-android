# Hermes Android Jetpack Compose Design System

> **定位**：Hermes Android（Android 14 / API 34+ · Jetpack Compose BOM · Material 3 Expressive）的官方设计系统规范、W3C 机读令牌、已落盘 Compose 代码包、生产冲突审计与 JVM 单元测试基线。
>
> **Phase A 正式落盘状态**：基础设计系统代码包（8 份 Kotlin 源码）、5 份补充矢量图标 XML、全量统一图标注册表、W3C DTCG 机读令牌、5 份工程规范文档及 JVM 单元测试已全部正式落盘至本仓库，全部 6 项产品权衡决策（`D-01`–`D-06`）已锁定（**6 Locked · 0 Pending**）。

---

## 1. 双基线架构原则（Dual-Baseline Mandate）

| 基线维度 | 单一事实源 | 核心约束 |
|---|---|---|
| **视觉与交互基线** | 移动端交互设计基线（已同步收敛 2 步 Setup Wizard 与 `极简` 模式文案） | Material 3 Expressive 色调层级、4 套主题包（窗光 / 暖纸 / 森林 / 动态取色）、零可见滚动条 + 15%–30% 自然 Peek、零 `×` 手势原生左右抽屉、原地重写、无标题审批卡、12 种弹性界面状态、9 类极端内容渲染、2 步首次配置 + 3 步引导走查 + 8 项渐进提示与 2/3 视口边界悬浮气泡 |
| **功能完整与安全基线** | `hermes-android` 生产代码库（[`AGENTS.md`](../../AGENTS.md) · [`docs/handoff.md`](../handoff.md) `R01–R28` & `U01–U22` · [`docs/mobile-interface.md`](../mobile-interface.md)） | 保留全部账号/Bot 隔离、本机网关与原版 `1.0.0–1.0.8` 兼容、前景逐次设备授权、SAF 文件夹、`FLAG_SECURE` 鉴权与气泡输入、[`PhoneContextPrompt.kt`](../../app/src/main/java/app/hermes/android/PhoneContextPrompt.kt) + [`MobileReadingPreset.kt`](../../app/src/main/java/app/hermes/android/MobileReadingPreset.kt) 预览一致性、GeckoView 内置预览及全部 13 个生产子模块 |
| **冲突治理与决策状态** | [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md) | 遇冲突显式记录并给出工程解——**绝不静默删减生产功能与安全护栏，也绝不随意退回旧版视觉样式**；全部 **6 / 6 项产品权衡决策（`D-01`–`D-06`）均已正式拍板 (Locked · 0 待确认)** |

---

## 2. Phase A 落盘资产与质量保障（Phase A Landed Status）

Phase A 采用严格增量落盘策略（不修改既有生产页面代码），在本仓库中建立完整、可编译、可测试的设计系统基线：

| 审计维度 | 状态 | 落盘范围与约束 |
|---|---|---|
| **W3C DTCG 机读令牌** | **已落盘** | [`hermes-tokens.json`](./hermes-tokens.json)：`683` 枚 W3C `$value` 叶子令牌，覆盖 4 套主题包 × Light/Dark + 3 档深色基底、字体/间距/圆角/海拔/透明度与核心图标元数据，内置 `$extensions.hermes.themePackSpec`（`D-05`）与 `setupWizard.totalSteps = 2`（`D-06`） |
| **WCAG 2.1 对比度护栏** | **已校验** | `72/72` 核心文本/容器色彩对全部 `≥ 4.5:1`（正文对比度 `15.14:1–16.16:1` AAA）；动态取色内置 `ensureMinimumContrast(..., 4.5)` 二分护栏，由 [`HermesDesignSystemTest.kt`](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) 持续回归 |
| **全量统一图标注册表与补充 XML** | **已落盘** | [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt) 统一注册全部生产与核心图标（覆盖 64 枚核心图标 + 全部生产专有 `ic_*.xml` 图标），5 枚补充 `24dp × 24dp` Android VectorDrawable XML 已落盘至 [`app/src/main/res/drawable/`](../../app/src/main/res/drawable/) |
| **Jetpack Compose 设计系统代码包** | **已落盘** | `8` 份 `.kt` 文件位于 [`app/src/main/java/app/hermes/android/designsystem/`](../../app/src/main/java/app/hermes/android/designsystem/)，统一 `package app.hermes.android.designsystem`，包含 `HermesThemePackSpec`（`D-05`）、2 步 `HermesSetupWizardStep`（`D-06`）与 `HermesUsageMode`（`极简` · `D-04`） |
| **全部 6 项已拍板决策同步** | **已锁定** | `D-01`–`D-06` **6/6 已拍板 · 0 待确认**，全设计系统文档、W3C JSON、Kotlin 实现与 JVM 单测 100% 一致 |
| **产品冲突审计引用实证** | **已落盘** | `18` 项双向冲突（`C-01`–`C-18`：`10 P0 / 7 P1 / 1 P2`）覆盖 9 大领域，并逐一映射至本仓库实存模块与 `R01–R28` / `U01–U22` 需求编号 |
| **JVM 单元测试回归** | **已落盘** | [`HermesDesignSystemTest.kt`](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) 覆盖 4 主题包 × 明暗 × 3 深色基底、WCAG 对比度、`D-04`/`D-05`/`D-06` 锁定行为、全量图标唯一性、5 类窗口形态与悬浮气泡 `2/3` 上限、中间省略文件名、单遍代码高亮、9 层预测返回与引导卡避让定位 |

---

## 3. 完整交付物清单（Repository File Inventory）

### 3.1 设计规范文档与机读令牌（`docs/design-system/` · 6 份）

| 文件路径 | 定位与覆盖范围 |
|---|---|
| [`README.md`](./README.md) | 本文件：设计系统总索引、Phase A 落盘状态、仓库文件清单、分阶段落地路线图与已拍板决策总表 |
| [`hermes-tokens.json`](./hermes-tokens.json) | W3C Design Tokens (DTCG) 机读令牌：`color`（4 主题 × 明暗 + 3 深色基底 + 语义态）、`typography`（字族/字阶/App 5 档/系统 `1.0×–1.45×` 阻尼曲线）、`spacing`、`sizing`、`radius`、`elevation`、`opacity`、`icon` 元数据及 `$extensions.hermes`（`themePackSpec`、`setupWizard`） |
| [`01-foundations.md`](./01-foundations.md) | 色彩体系与 72 组 WCAG 2.1 对比度矩阵、全新单一 `HermesThemePackSpec`（`D-05`）、CJK+Latin 排版与 `tabular-nums`、4dp 网格 / 48dp 触控热区 / 5 类窗口形态、圆角/海拔/遮罩、全量图标审计 |
| [`02-components-and-states.md`](./02-components-and-states.md) | 7 大组件域 / 35 个核心组件、全量 16 态交互矩阵、导航与零 `×` 双抽屉、聊天与原地重写/无标题审批、全部 12 种弹性界面状态、全部 9 类极端内容渲染、10 态悬浮气泡、2 步 Setup Wizard（`D-06`）+ 3 步引导走查 + 8 项渐进提示、`极简` 模式（`D-04`）与单一主题包格式（`D-05`） |
| [`03-motion-gestures-responsive.md`](./03-motion-gestures-responsive.md) | M3 Expressive 时长/缓动/弹簧表、减弱动效回退、打字机节律、悬浮气泡 `5s/10s/18s` 自动待机状态机、Android 14 9 层预测返回退栈优先级（含 2 步 Setup `Step 2 -> Step 1 -> Chat`）、隐式滚动与 Peek 十条宪章、未读拖拽/行滑/气泡手势/阅读锚点、`360/390/430dp`/横屏/分屏与 Edge-to-Edge Insets 矩阵 |
| [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md) | 18 项双向冲突深度审计（`C-01`–`C-18`：`10 P0 / 7 P1 / 1 P2`）、13 个生产子模块的逐模块设计系统接入蓝图、全部 6 项产品权衡已拍板决议（`D-01`–`D-06` · `6 Locked / 0 Pending`） |

### 3.2 Jetpack Compose 代码包与图标资源（`app/src/main/`）

| 文件路径 | 核心导出符号 |
|---|---|
| [`HermesColors.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesColors.kt) | `Window*`/`Paper*`/`Forest*`/`Dynamic*FallbackColorScheme`, `HermesDarkBase`, `ColorScheme.withDarkBase()`, `HermesStatusColors`, `HermesCodeSyntaxColors`, `HermesSemanticColors`, `LocalHermesSemanticColors`, `resolveHermesSemanticColors()`, `relativeLuminance()`, `contrastRatio()`, `ensureMinimumContrast()` |
| [`HermesTypography.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTypography.kt) | `HermesReadingSize`, `HermesFontFamilyMode`, `HermesFontScaleCurve`, `HermesLineHeightStyle`, `HermesPlatformTextStyle`, `TextStyle.tabular()`, `HermesTypography`, `hermesTypography()`, `HermesTextStyles`, `hermesTextStyles()`, `LocalHermesTextStyles` |
| [`HermesDimens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesDimens.kt) | `HermesDensity`, `HermesBubbleShapeStyle`, `HermesWindowClass`, `HermesSpacing`, `HermesSizes`, `HermesRadii`, `HermesElevation`, `HermesShapes`, `HermesResponsiveMetrics`, `HermesWindowProfile`, `HermesDimens`, `resolveHermesWindowProfile()`, `rememberHermesWindowProfile()`, `LocalHermesDimens`, `LocalHermesWindowProfile` |
| [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt) | `HermesIcon`（全量统一强类型图标枚举）, `HermesIconStyle`, `HermesIconSize`, `HermesIconTintRole`, `HermesIconOrigin`, `HermesIconRules`, `HermesIconGlyph()` |
| [`HermesTheme.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt) | `HermesThemePack`, `HermesThemeMode`, `HermesWallpaperKind`, `HermesThemePackSpec`（`FORMAT_ID = "hermes-compose-theme-pack"`, `SPEC_VERSION = 1`, `validateFormat()`, `UNSUPPORTED_FORMAT_MESSAGE`）, `HermesWindowAppearance`, `resolveHermesColorScheme()`, `HermesTheme(...)` & `HermesTheme(spec: HermesThemePackSpec, ...)`, `object HermesDesign` |
| [`HermesMotionTokens.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesMotionTokens.kt) | `LocalHermesReducedMotion`, `rememberHermesReducedMotion()`, `object HermesMotionTokens`（`Durations`, `Displacements`, `Easings`, `Springs`, `BubbleTimers`, `TypewriterCadence`, `SpotlightMotion`, `ShimmerMotion`, `PredictiveBackMotion`, `*Spec()`, `tweenOrSnap()`, `springOrSnap()`）, `Modifier.hermesEnter`, `Modifier.hermesChevron`, `rememberHermesMotionArmed()`, `rememberHermesSwitchFade()` |
| [`HermesGestures.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesGestures.kt) | `HermesBackLayer`, `resolveTopBackLayer()`, `HermesPredictiveBackConfig`, `HermesPredictiveBackHandler`, `Modifier.hermesPredictiveBackSurface`, `HermesPeekPolicy`, `HermesVoiceHoldConfig`, `Modifier.hermesVoiceHoldToTalk`, `HermesUnreadDragConfig`, `Modifier.hermesUnreadDragToRead`, `HermesDrawerSwipeConfig`, `Modifier.hermesEdgeSwipeDrawer`, `HermesRowSwipeConfig`, `Modifier.hermesSessionRowSwipe`, `HermesBubbleGestureConfig`, `HermesReadingAnchorConfig`, `HermesResponsiveLayoutPolicy`, `HermesSafeAreaSurface`, `Modifier.hermesAdaptiveSafeAreaPadding` |
| [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt) | `HermesComponentState`, `HermesStateTone`, `HermesBannerAction`, `HermesPartialBatchItem`, `HermesReactionWhitelist`, `HermesWallpaperAreasState`, `HermesUsageMode`（`标准`/`极简`）, `HermesSetupWizardStep`（2 步收敛枚举）, `HermesOnboardingTipId`, `HermesIconTouchButton`, `HermesTopBar`, `HermesSegmentedControl`, `HermesStateBanner`, `HermesSkeletonShimmer`, `HermesEmptyState`, `HermesPartialBatchCard`, `HermesLongRunningHeader`, `HermesStoppedReplyFooter`, `HermesPeekHorizontalRow`, `HermesMiddleEllipsisText`, `HermesBoundedCodeBlock`, `HermesWideTableContainer`, `HermesSpotlightOverlay`, `HermesCoachMarkCard`, `HermesBubbleState`, `HermesBubbleBoundsSpec` |
| 5 份补充矢量 XML | [`ic_star_fill.xml`](../../app/src/main/res/drawable/ic_star_fill.xml), [`ic_keyboard.xml`](../../app/src/main/res/drawable/ic_keyboard.xml), [`ic_pause.xml`](../../app/src/main/res/drawable/ic_pause.xml), [`ic_lock.xml`](../../app/src/main/res/drawable/ic_lock.xml), [`ic_eye.xml`](../../app/src/main/res/drawable/ic_eye.xml) |

### 3.3 JVM 单元测试（`app/src/test/`）

| 文件路径 | 覆盖内容 |
|---|---|
| [`HermesDesignSystemTest.kt`](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) | 4 主题包 × Light/Dark × 3 深色基底与 WCAG 对比度校验、`D-04`/`D-05`/`D-06` 锁定断言、`HermesIcon` 枚举完整性、响应式窗口与悬浮气泡边界、中间省略文件名、单遍代码高亮、9 层预测返回顺序及引导卡视口放置算法 |

---

## 4. 生产代码库分阶段落地路线图（Adoption Roadmap）

遵循 [`AGENTS.md`](../../AGENTS.md) 规范（仅支持 Android 14 / API 34+；替换实现时迁移全部调用方并移除旧实现，保留必要业务数据迁移与原版 `1.0.0–1.0.8` 兼容；小步提交并逐阶段验证）：

### Phase A · 基础代码包落盘与编译基线验证（已完成）
1. 全部 6 项决策（[`D-01`–`D-06`](#5-已拍板产品权衡总表locked-product-decisions--6-locked--0-pending)）正式锁定。
2. 8 份 Compose 设计系统源码已落盘至 `app/src/main/java/app/hermes/android/designsystem/`，5 份补充矢量 XML 已落盘至 `app/src/main/res/drawable/`。
3. `HermesIconRegistry.kt` 已纳入全部生产仓库既有 `ic_*.xml` 图标，形成统一强类型图标注册表。
4. 设计规范文档与 `hermes-tokens.json` 已脱敏落盘至 `docs/design-system/`，配套 JVM 单元测试落盘至 `app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt`，经 Gradle 编译与全量单测验证通过。

### Phase B · 主题、令牌、图标与全新 `HermesThemePackSpec` 替换（`D-04` / `D-05` 已拍板）
1. 用 `HermesTheme` / `HermesColors` / `HermesTypography` / `HermesDimens` 替换旧 `Theme.kt`、`IndigoColors.kt` 与 `HermesDesignSystem.kt` 散落常量，迁移全部调用方并清理旧 `Palette` / `AppIcons.kt`（保留 `ActionGlyph.kt` 领域徽章）。
2. 按已拍板 **`D-05`** 升级 `AppearancePreferences.kt` 与 `ThemePack.kt`：全面采用单一全新格式 **`HermesThemePackSpec`**（`FORMAT_ID = "hermes-compose-theme-pack"`、`SPEC_VERSION = 1`），**完全替换旧格式、不保留任何旧版双格式兼容层**；导入旧版或未知主题包时经 `validateFormat()` 拒绝并展示 `UNSUPPORTED_FORMAT_MESSAGE`（`C-04`）。
3. 按已拍板 **`D-04`** 保持 `UsageMode.Minimal` 中文名称为 `极简`，并将 `foldedHeader` 约束为 `≤10%` 极淡点缀（减弱动效/极简模式自动关闭，`C-05`）。
4. 核对 `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt`：沿用原单 Bot 真相源与预览一致性硬性约束，仅升级编辑器与预览卡视觉层（`C-15`）。

### Phase C · 导航壳层、聊天核心、12 种弹性态与 9 类极端内容（`D-02` 已拍板）
1. 按已拍板 **`D-02`** 在 Compact (`<600dp`) 采用聊天优先根导航壳层（左栏内置全局未读拖拽清零、更新红点与工作台入口，`C-01`），并将 `TopBar.kt` 分屏按钮阈值提升至 `>= 600dp`（Compact 手机端采用零按钮、零 `×` 手势原生 `ChatSidePanel.kt`，平板/折叠屏自动激活 `SplitWorkspaceLayout.kt`，见 `C-02`）。
2. 在 `ChatScreen.kt`、`ChatComposer.kt`、`InlineRewrite.kt`、`ChatPromptDock.kt`、`AssistantCodeFence.kt`、`AssistantTableView.kt` 接入 `HermesTopBar`、`HermesStateBanner`、`HermesPartialBatchCard`、`HermesBoundedCodeBlock`、`HermesWideTableContainer`、`HermesPeekHorizontalRow` 与 `HermesGestures`（9 层 `HermesPredictiveBackHandler`、`hermesUnreadDragToRead`、`hermesEdgeSwipeDrawer`）。
3. 严格保留 `DraftReplacement` (`R01`)、`TargetedReplacement` (`U15`)、`ImageSteerDialog` (`R13`/`U05`)、`ServerQueueDialog` (`U02`)、`EditApprovalPreview`、`ClarificationConflict`、`ManagedSave` (`R22`) 与 `ReportExports` (`U10`) 全部安全协议（`C-07`–`C-11`）。

### Phase D · 混合悬浮气泡、2 步首次配置引导、13 个生产模块与真机验收（`D-01` / `D-03` / `D-06` 已拍板）
1. 按已拍板 **`D-01` & `D-03`** 实装悬浮气泡与设备标签（`C-12`/`C-13`）：视觉与定时采用 `HermesBubbleBoundsSpec`（`2/3` 上限、零头像/零常驻 `×`、拖底磁吸删除、`5s/10s/18s` 贴边待机），输入/审批/隔离草稿保留在前台 `SessionReplyActivity` (`FLAG_SECURE`) 与 `BubbleDraftStore` (`R05`/`R12`/`R26`)；移除全局 `stripDeviceSuffix()`，仅在审批卡与工具步骤对非服务端设备渲染克制 `DeviceBadge`，气泡正文保持纯净无后缀。
2. 按已拍板 **`D-06`** 实装 **2 步 Setup Wizard**（`HermesSetupWizardStep`）：Step 1 托管真实 `PhoneGatewaySheet` / `PhoneAccountLogin` / `NousLoginScreen` + `LegacyDataClaimScreen` (`R17`)；Step 2 配置已鉴权默认 Bot 与外观后直接点 `开始使用` 进入 3 步 Walkthrough 与 8 项渐进提示（彻底移除 Step 3 权限页，设备能力保留在设置与任务前景按需授权，并按 `HermesFeatures` 对 `1.0.0` 网关做能力门控，见 `C-14`/`C-17`）。
3. 依照 [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md) `C-18` 蓝图，将 `HermesTheme` 与 `HermesIconGlyph` 统一覆盖至 Kanban、定时任务与暂停计划 (`U09`)、Routines/Action/Result Inbox (`R14`)、Push Relay (`U16`)、Prompt Blocks/Library、GeckoView Browser、ListeningService TTS、主屏小组件与设置内更新 (`R28`)。
4. 在 Android 14+ 模拟器与 ARM64 真机上完成 360dp / 390dp / 430dp × `1.0×–1.45×` 字号 × 横屏/分屏 × 覆盖升级全量回归。

---

## 5. 已拍板产品权衡总表（Locked Product Decisions · 6 Locked · 0 Pending）

全部 **6 / 6 项** 权衡决策均已正式拍板（**6 已拍板 · 0 待确认**）。完整背景与代码行号实证见 [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md#3-product-decisions-tracker-6-locked--0-pending)：

| 决策 ID | 状态 | 涉及冲突 | 冲突焦点 | 已拍板正式结论 |
|---|---|---|---|---|
| **D-01** | **已拍板 (Locked)** | `C-13` | 设备标签（`R20`/`R27` vs 全局剥离 `· 这台手机`） | 移除全局 `stripDeviceSuffix()`；在审批卡与工具步骤对非服务端设备渲染克制描边 `DeviceBadge`，悬浮气泡正文保持纯净无后缀 |
| **D-02** | **已拍板 (Locked)** | `C-01` | 手机端根导航壳层（抽屉优先直进聊天 vs 生产 3-Tab 底部导航） | Compact (`<600dp`) 采用抽屉优先直进聊天，左栏内置全局未读拖拽清零、更新红点与工作台入口，保留 `>=600dp` 自适应分屏与深链恢复 |
| **D-03** | **已拍板 (Locked)** | `C-12` | 悬浮气泡交互深度（浮层内直点审批/听写 vs `FLAG_SECURE` 前台承载 `R26`） | 采纳 `2/3` 边界、零头像/零 `×`、拖底删除与自动贴边待机；审批确认与 IME/听写保留在前台 `SessionReplyActivity`（气泡内轻点提示条直达） |
| **D-04** | **已拍板 (Locked)** | `C-05` | 极简模式中文命名（`极简` vs `精简`）与 `foldedHeader`/`GlassTrack` | 文案全线统一为线上已发布的 **`极简`**（`HermesUsageMode.Minimal`）；`foldedHeader` 保留为 `≤10%` 极淡点缀并在减弱动效/极简模式下关闭 |
| **D-05** | **已拍板 (Locked)** | `C-04` | `ThemePack.kt` 主题包归档格式 | **拒绝 v1/v2 双格式兼容**；全面替换为单一全新设计系统格式 `HermesThemePackSpec`（`FORMAT_ID = "hermes-compose-theme-pack"`、`SPEC_VERSION = 1`，零旧版兼容层；旧版导入展示简明中文不支持提示） |
| **D-06** | **已拍板 (Locked)** | `C-14`, `C-17` | 首次引导 Setup Wizard 步数与 Step 3 权限开关 | **收敛为 2 步 Setup Wizard**：Step 1 本机/远端连接与模型配置 → Step 2 默认 Bot 与外观 → 直接「开始使用」；彻底移除 Step 3 权限开关，设备能力仅在设置与前景任务中按需授权 |
