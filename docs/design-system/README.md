# Hermes Android Jetpack Compose Design System

> **使用范围**　本文索引 Android 14 及以上的 Compose 组件、设计令牌和原始决策。`50ad32f` 记录初版。核对当前实现时，首启与帮助看[首启文案](plain-language.md)和[按需提示](guidance.md)，授权看[产品规则](../product-philosophy.md)，验证范围看[覆盖矩阵](../feature-coverage.md)。
>
> **变更说明**　遵循 2026-12-23 Option A 产品与设计拍板：全应用严格对齐 `design/frontend`（`50ad32f`）纯哑光 Material 3 Expressive 层次（零 `GlassTrack`、零 `glassSurface`、按钮/芯片视觉高 40dp/32dp 匹配 48dp 触控热区），窄屏（`<600dp`）恢复 `D-02` 聊天优先单栏主屏（无底部 Tab 栏），左抽屉「历史」承接服务器切换、统一搜索、私聊/群聊/项目分段、Bot Edge-Peek 筛选、132dp 左滑归档/删除、可拖消绿勾未读角标、全局工作台快捷入口（动态/资料/定时/看板）与底部 Bot/设置栏，右抽屉「当前会话」以纯左滑手势承接 4 色上下文拆解 + `/compact`、子任务、产出与定时任务；中宽屏（`>=600dp`）以纯哑光导航轨与 `SplitWorkspaceLayout` 自适应展开。每项操作仍需按实际入口、授权、服务范围和异常恢复分别验证。

---

## 1. 双基线架构原则（Dual-Baseline Mandate）

| 基线维度 | 单一事实源 | 核心约束 |
|---|---|---|
| **视觉与交互** | [基础规范](01-foundations.md)与[按需提示](guidance.md) | 窗光、Hermes 暖纸、森林随色和跟随壁纸共用 `HermesThemePackSpec`。保留极简模式、减弱动效、手势与可访问替代操作。首次使用不捆绑设备授权。 |
| **功能与授权** | [协作约定](../../AGENTS.md)、[产品规则](../product-philosophy.md)、[R01–R28 与 U01–U22](../feature-coverage.md) | 隔离实例、账号、设备和 Bot。屏幕协助的前台授权与连接器按能力配置的期限、确认和后台策略分开。保留系统权限、真实认证、必要的原版协议兼容、凭据保护和[手机阅读说明](../../app/src/main/java/app/hermes/android/PhoneContextPrompt.kt)预览一致性。 |
| **决策沿革** | [冲突审计](04-conflict-audit-and-resolutions.md) | `D-01` 至 `D-06` 记录原始权衡。`C-14` 和 `C-17` 标明本轮替换的入口与复核范围。 |

---

## 2. Phase A 落盘资产与质量保障（Phase A Landed Status）

初版设计包保留在 `50ad32f`。初版的数量和检查结果仅对应当时版本。当前页面从 [Theme.kt](../../app/src/main/java/app/hermes/android/Theme.kt) 调用 `HermesTheme`，图标与主题规格见下表。

| 审计维度 | 状态 | 落盘范围与约束 |
|---|---|---|
| **机读令牌** | 已入库 | [hermes-tokens.json](hermes-tokens.json) 记录四套主题、深色基底、排版、尺寸、图标和 `$extensions.hermes` 下的 `themePackSpec` 与 `guidance`。 |
| **WCAG 2.1 对比度护栏** | **已校验** | `72/72` 核心文本/容器色彩对全部 `≥ 4.5:1`（正文对比度 `15.14:1–16.16:1` AAA）；动态取色内置 `ensureMinimumContrast(..., 4.5)` 二分护栏，由 [`HermesDesignSystemTest.kt`](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) 持续回归 |
| **全量统一图标注册表与补充 XML** | **已落盘** | [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt) 统一注册全部生产与核心图标（覆盖 64 枚核心图标 + 全部生产专有 `ic_*.xml` 图标），5 枚补充 `24dp × 24dp` Android VectorDrawable XML 已落盘至 [`app/src/main/res/drawable/`](../../app/src/main/res/drawable/) |
| **Compose 设计系统** | 源码 | [designsystem](../../app/src/main/java/app/hermes/android/designsystem/) 提供主题和通用组件。首次连接与使用帮助由应用页面承接。 |
| **设计决策** | 按入口核对 | 历史决策见第 5 节，功能验证单列。 |
| **产品冲突审计引用实证** | **已落盘** | `18` 项双向冲突（`C-01`–`C-18`：`10 P0 / 7 P1 / 1 P2`）覆盖 9 大领域，并逐一映射至本仓库实存模块与 `R01–R28` / `U01–U22` 需求编号 |
| **JVM 测试** | 可复跑 | [设计系统测试](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) 和 [引导测试](../../app/src/test/java/app/hermes/android/OnboardingTest.kt) 分别检查设计组件与帮助行为。 |

---

## 3. 完整交付物清单（Repository File Inventory）

### 3.1 设计规范文档与机读令牌

| 文件路径 | 定位与覆盖范围 |
|---|---|
| [`README.md`](./README.md) | 本文件：设计系统总索引、Phase A 落盘状态、仓库文件清单、分阶段落地路线图与已拍板决策总表 |
| [`hermes-tokens.json`](hermes-tokens.json) | 主题、字体、尺寸、动效、图标与按需提示的机读基线 |
| [`01-foundations.md`](./01-foundations.md) | 色彩体系与 72 组 WCAG 2.1 对比度矩阵、全新单一 `HermesThemePackSpec`（`D-05`）、CJK+Latin 排版与 `tabular-nums`、4dp 网格 / 48dp 触控热区 / 5 类窗口形态、圆角/海拔/遮罩、全量图标审计 |
| [`02-components-and-states.md`](02-components-and-states.md) | 控件、状态、极端内容和气泡规格。旧引导层次已由 [guidance.md](guidance.md) 更新。 |
| [`03-motion-gestures-responsive.md`](03-motion-gestures-responsive.md) | 动效、减弱动效、返回、手势与多窗口。旧向导的返回顺序只对应原型。 |
| [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md) | 18 项双向冲突深度审计（`C-01`–`C-18`：`10 P0 / 7 P1 / 1 P2`）、13 个生产子模块的逐模块设计系统接入蓝图、初版六项决议（`6 Locked / 0 Pending`）。`D-02` 已按 Option A 恢复聊天优先单栏主屏，`D-06` 入口见第 5 节 |
| [`plain-language.md`](plain-language.md) | 首次使用、关于页与操作文案 |
| [`guidance.md`](guidance.md) | 使用帮助、按需提示、桌面端请求和复验入口 |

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
| [`HermesComponents.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesComponents.kt) | `HermesUsageMode`、`HermesIconTouchButton`、`HermesTopBar`、`HermesSegmentedControl`、`HermesStateBanner`、`HermesEmptyState`、`HermesPartialBatchCard`、`HermesBoundedCodeBlock`、`HermesWideTableContainer`、`HermesBubbleBoundsSpec` |
| 5 份补充矢量 XML | [`ic_star_fill.xml`](../../app/src/main/res/drawable/ic_star_fill.xml), [`ic_keyboard.xml`](../../app/src/main/res/drawable/ic_keyboard.xml), [`ic_pause.xml`](../../app/src/main/res/drawable/ic_pause.xml), [`ic_lock.xml`](../../app/src/main/res/drawable/ic_lock.xml), [`ic_eye.xml`](../../app/src/main/res/drawable/ic_eye.xml) |

### 3.3 JVM 单元测试（`app/src/test/`）

| 文件路径 | 覆盖内容 |
|---|---|
| [`HermesDesignSystemTest.kt`](../../app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt) | 主题对比度、格式拒绝、图标、窗口与气泡边界、文件名、代码高亮、返回顺序和避让位置 |

---

## 4. 生产代码库分阶段落地路线图（Adoption Roadmap）

以下记录原有分工和集成检查点。当前入口与行为按第 1 节逐项复核，审计说明预定路径为 `docs/feature-audit/README.md`。

### Phase A · 基础代码包落盘与编译基线验证（已完成）
1. 记录 `D-01` 至 `D-06` 的原始设计取舍。
2. 8 份 Compose 设计系统源码已落盘至 `app/src/main/java/app/hermes/android/designsystem/`，5 份补充矢量 XML 已落盘至 `app/src/main/res/drawable/`。
3. `HermesIconRegistry.kt` 已纳入全部生产仓库既有 `ic_*.xml` 图标，形成统一强类型图标注册表。
4. 设计规范文档与 `hermes-tokens.json` 已脱敏落盘至 `docs/design-system/`，配套 JVM 单元测试落盘至 `app/src/test/java/app/hermes/android/designsystem/HermesDesignSystemTest.kt`，经 Gradle 编译与全量单测验证通过。

### Phase B · 主题、令牌、图标与全新 `HermesThemePackSpec` 替换（`D-04` / `D-05` 已拍板）
1. 用 `HermesTheme` / `HermesColors` / `HermesTypography` / `HermesDimens` 替换旧 `Theme.kt`、`IndigoColors.kt` 与 `HermesDesignSystem.kt` 散落常量，迁移全部调用方并清理旧 `Palette` / `AppIcons.kt`（保留 `ActionGlyph.kt` 领域徽章）。
2. 按已拍板 **`D-05`** 升级 `AppearancePreferences.kt` 与 `ThemePack.kt`：全面采用单一全新格式 **`HermesThemePackSpec`**（`FORMAT_ID = "hermes-compose-theme-pack"`、`SPEC_VERSION = 1`），**完全替换旧格式、不保留任何旧版双格式兼容层**；导入旧版或未知主题包时经 `validateFormat()` 拒绝并展示 `UNSUPPORTED_FORMAT_MESSAGE`（`C-04`）。
3. 按已拍板 **`D-04`** 保持 `UsageMode.Minimal` 中文名称为 `极简`，并将 `foldedHeader` 约束为 `≤10%` 极淡点缀（减弱动效/极简模式自动关闭，`C-05`）。
4. 核对 `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt`：沿用原单 Bot 真相源与预览一致性硬性约束，仅升级编辑器与预览卡视觉层（`C-15`）。

### Phase C · 导航壳层、聊天核心、12 种弹性态与 9 类极端内容（`D-02` 已恢复，见第 5 节）
1. 按已拍板并恢复的 `D-02`（Option A）检查窄屏（`<600dp`）聊天优先单栏主屏（零底部 Tab 栏）、左抽屉「历史」（服务器下拉、搜索、私聊/群聊/项目分段、Bot 筛选、底部工作台快捷栏、默认 Bot 与设置）、纯左滑右抽屉「当前会话」（4 色上下文与 `/compact`、子任务、产出与定时任务），以及中宽屏（`>=600dp`）纯哑光导航轨与分栏布局，保留未读、更新和任务入口。
2. 在 `ChatScreen.kt`、`ChatComposer.kt`、`InlineRewrite.kt`、`ChatPromptDock.kt`、`AssistantCodeFence.kt`、`AssistantTableView.kt` 接入 `HermesTopBar`、`HermesStateBanner`、`HermesPartialBatchCard`、`HermesBoundedCodeBlock`、`HermesWideTableContainer`、`HermesPeekHorizontalRow` 与 `HermesGestures`（9 层 `HermesPredictiveBackHandler`、`hermesUnreadDragToRead`、`hermesEdgeSwipeDrawer`）。
3. 严格保留 `DraftReplacement` (`R01`)、`TargetedReplacement` (`U15`)、`ImageSteerDialog` (`R13`/`U05`)、`ServerQueueDialog` (`U02`)、`EditApprovalPreview`、`ClarificationConflict`、`ManagedSave` (`R22`) 与 `ReportExports` (`U10`) 全部安全协议（`C-07`–`C-11`）。

### Phase D · 悬浮气泡、首次使用、模块接入与真机验收
1. 按已拍板 **`D-01` & `D-03`** 实装悬浮气泡与设备标签（`C-12`/`C-13`）：视觉与定时采用 `HermesBubbleBoundsSpec`（`2/3` 上限、零头像/零常驻 `×`、拖底磁吸删除、`5s/10s/18s` 贴边待机），输入/审批/隔离草稿保留在前台 `SessionReplyActivity` (`FLAG_SECURE`) 与 `BubbleDraftStore` (`R05`/`R12`/`R26`)；移除全局 `stripDeviceSuffix()`，仅在审批卡与工具步骤对非服务端设备渲染克制 `DeviceBadge`，气泡正文保持纯净无后缀。
2. `D-06` 现行唯一权威定义见[首次使用](plain-language.md#首次使用)（按需帮助见[按需引导](guidance.md)）。源码入口为 [ProjectIntroduction.kt](../../app/src/main/java/app/hermes/android/ProjectIntroduction.kt)，应用内复查入口在[使用帮助](../../app/src/main/java/app/hermes/android/OnboardingFlowScreen.kt)。
3. 依照 [`04-conflict-audit-and-resolutions.md`](./04-conflict-audit-and-resolutions.md) `C-18` 蓝图，将 `HermesTheme` 与 `HermesIconGlyph` 统一覆盖至 Kanban、定时任务与暂停计划 (`U09`)、Routines/Action/Result Inbox (`R14`)、Push Relay (`U16`)、Prompt Blocks/Library、GeckoView Browser、ListeningService TTS、主屏小组件与设置内更新 (`R28`)。
4. 在 Android 14+ 模拟器与 ARM64 真机上完成 360dp / 390dp / 430dp × `1.0×–1.45×` 字号 × 横屏/分屏 × 覆盖升级全量回归。

---

## 5. 原始设计决策与当前适用范围

[冲突审计](04-conflict-audit-and-resolutions.md)记录初版设计决策与整合时的调整。设置入口「使用指南」（`ParitySettingsHub.kt`）与页面标题「使用帮助」（`ParityWorkspaceRoutes.kt`）指向同一 `OnboardingReplay`，用词待统一。

| 决策 ID | 当前适用情况 | 涉及冲突 | 冲突焦点 | 决策及演进 |
|---|---|---|---|---|
| **D-01** | **已拍板 (Locked)** | `C-13` | 设备标签（`R20`/`R27` vs 全局剥离 `· 这台手机`） | 移除全局 `stripDeviceSuffix()`；在审批卡与工具步骤对非服务端设备渲染克制描边 `DeviceBadge`，悬浮气泡正文保持纯净无后缀 |
| **D-02** | **已拍板并恢复 (Locked)** | `C-01` | 聊天优先与全局导航 | 2026-12-23 Option A 明确拍板恢复 `design/frontend`（`50ad32f`）窄屏聊天优先单栏根布局（无底部玻璃 Tab 栏）：左抽屉「历史」承载服务器下拉、搜索、私聊/群聊/项目、Bot Edge-Peek 筛选、全局工作台入口（动态/资料/定时/看板）与底部默认 Bot/设置；右抽屉「当前会话」纯左滑（无顶栏入口、无 `×` 按钮）承载 4 色上下文拆解 + `/compact`、子任务、产出与定时任务；中宽屏（`>=600dp`）自适应显示纯哑光导航轨与 `SplitWorkspaceLayout`。 |
| **D-03** | **已拍板 (Locked)** | `C-12` | 悬浮气泡交互深度（浮层内直点审批/听写 vs `FLAG_SECURE` 前台承载 `R26`） | 采纳 `2/3` 边界、零头像/零 `×`、拖底删除与自动贴边待机；审批确认与 IME/听写保留在前台 `SessionReplyActivity`（气泡内轻点提示条直达） |
| **D-04** | **已拍板 (Locked)** | `C-05` | 极简模式中文命名（`极简` vs `精简`）与 `foldedHeader`/零玻璃材质 | 文案全线统一为线上已发布的 **`极简`**（`HermesUsageMode.Minimal`）；彻底移除 `GlassTrack` 与 `glassSurface`；`foldedHeader` 仅限 Window 主题顶栏 `≤10%` 极淡点缀并在减弱动效/极简模式下关闭 |
| **D-05** | **已拍板 (Locked)** | `C-04` | `ThemePack.kt` 主题包归档格式 | **拒绝 v1/v2 双格式兼容**；全面替换为单一全新设计系统格式 `HermesThemePackSpec`（`FORMAT_ID = "hermes-compose-theme-pack"`、`SPEC_VERSION = 1`，零旧版兼容层；旧版导入展示简明中文不支持提示） |
| **D-06** | **现行定义见[首次使用](plain-language.md#首次使用)** | `C-14`、`C-17` | 首次使用与可选系统权限 | 单一权威定义已收口至[首次使用](plain-language.md#首次使用)；早期三步→两步配置向导原型已归档替代。 |
