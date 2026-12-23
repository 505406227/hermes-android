# 01 · Hermes Android 设计基础规范（Foundations, Tokens & Icons）

> **单一事实源**：本规范由 Hermes 移动端视觉与交互基线系统抽取，并与 `hermes-android` 生产代码库（Android 14+ / API 34+、Jetpack Compose、Material 3 Expressive，参见 [`docs/handoff.md`](../handoff.md) 与 [`docs/mobile-interface.md`](../mobile-interface.md)）对齐。
>
> **配套机读令牌与 Kotlin 实现**：
> - W3C Design Tokens：[hermes-tokens.json](./hermes-tokens.json)
> - 色彩体系：[HermesColors.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesColors.kt)
> - 排版体系：[HermesTypography.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesTypography.kt)
> - 间距与响应度量：[HermesDimens.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesDimens.kt)
> - 图标注册表：[HermesIconRegistry.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt)
> - 主题入口：[HermesTheme.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt)

---

## 1. 平台与架构原则

1. **Android 14+ 原生约束**：`minSdk = 34`，全量采用 Jetpack Compose Material 3 Expressive（`MaterialExpressiveTheme`、`MotionScheme.expressive()`）、系统壁纸动态取色（`dynamicLightColorScheme` / `dynamicDarkColorScheme`）、Edge-to-Edge 透明系统栏与预测性返回。
2. **色调层级优先（Tonal Elevation First）**：卡片、输入框、代码块、抽屉与分组设置项优先通过 M3 5 级表面色阶（`surfaceContainerLowest` → `surfaceContainerHighest`）建立层次，克制使用 1dp 硬边框或高强度投影。
3. **零漂移 Token 链路**：所有十六进制色值、RGBA 遮罩、字号、行高、圆角、触控尺寸及图标映射均与 [`hermes-tokens.json`](./hermes-tokens.json) 保持一致，页面与组件严禁写死散落常量，一律经 `HermesDesign.*` 读取。
4. **无障碍底线**：所有前景/背景文本对满足 WCAG 2.1 AA（`≥ 4.5:1`），正文对比度达 AAA（`15.14:1–16.16:1`）；所有可交互热区 `≥ 48dp × 48dp`；支持系统 `fontScale` `1.0×–1.6×` 与减少动态效果零动画降级。
5. **已拍板产品基线（D-05 / D-06）**：
   - **单一全新主题包规范（D-05）**：采用单一全新 `HermesThemePackSpec`（`format = "hermes-compose-theme-pack"`、`specVersion = 1`），彻底替换旧主题包格式，**不保留旧格式兼容层**；导入旧版或未知主题包直接给出中文不支持提示。
   - **现行 D-06**　以[首次使用](plain-language.md#首次使用)与[按需提示](guidance.md)为准。连接后进入有权限的对话，Bot 和外观按需选择，首启不捆绑设备授权。下条两步向导仅供追溯，D-05 的单一主题格式约束独立有效。
   - **2 步首次向导（D-06）**：首次启动向导收敛为 **2 步**（`1/2` 本机或远端连接与模型配置 → `2/2` 默认 Bot 与外观并直接「开始使用」），不在引导流程内设置设备能力权限步骤；设备能力遵守当前账号的授权范围、有效期、系统权限与前台条件。

---

## 2. 色彩系统（Color System）

### 2.1 四套主题包架构

| 主题包 | `HermesThemePack` | JSON 键名 | 定位与说明 |
|---|---|---|---|
| **窗光（默认）** | `HermesThemePack.Window` | `window` | 新装默认主色板，钴蓝、暖白与柔和青灰表面，对应生产 `IndigoColors.kt` |
| **Hermes 暖纸** | `HermesThemePack.Paper` | `paper` | 长文精读米白底与陶土橙强调色，对应生产 `WarmPaper*ColorScheme` |
| **森林随色** | `HermesThemePack.Forest` | `forest` | 清润青绿静态主题包（`#1F6A5C` / `#85D6C3`），可直接作为独立主题选用 |
| **跟随壁纸** | `HermesThemePack.Dynamic` | `dynamic` | Android 14+ 运行时调用系统动态取色；离线预览与 JVM 单测自动兜底至 `Forest` |

### 2.2 浅色模式全量 M3 令牌对照表（Light）

| M3 / Compose 角色 | CSS 变量 | Window（窗光） | Paper（暖纸） | Forest / Dynamic 兜底 |
|---|---|---|---|---|
| `surface` / `background` | `--m3-surface` | `#F9F9F6` | `#FBF8F3` | `#F7FBF9` |
| `surfaceContainerLowest` | `--m3-surface-lowest` | `#FFFFFF` | `#FFFDF9` | `#FFFFFF` |
| `surfaceContainerLow` | `--m3-surface-low` | `#F2F4F8` | `#F6F1E9` | `#EFF5F2` |
| `surfaceContainer` | `--m3-surface-container` | `#EEF0F6` | `#F0EAE0` | `#E9F0EC` |
| `surfaceContainerHigh` | `--m3-surface-high` | `#E7EAF3` | `#EAE3D7` | `#E1E9E5` |
| `surfaceContainerHighest` | `--m3-surface-highest` | `#E0E4EE` | `#E3DBCE` | `#D7E2DD` |
| `onSurface` / `onBackground` | `--m3-on-surface` | `#171E35` | `#1F1B16` | `#14201D` |
| `onSurfaceVariant` | `--m3-on-surface-var` | `#485268` | `#645D54` | `#485953` |
| `outline` | `--m3-outline` | `#737B92` | `#82796E` | `#6C7E77` |
| `outlineVariant` | `--m3-outline-var` | `#CFD4DF` | `#DDD5C9` | `#C8D6D0` |
| `primary` | `--m3-primary` | `#2947B6` | `#C04D26` | `#1F6A5C` |
| `onPrimary` | `--m3-on-primary` | `#FFFFFF` | `#FFFFFF` | `#FFFFFF` |
| `primaryContainer` | `--m3-primary-container` | `#DFE7FF` | `#FDE2D5` | `#C8EEE4` |
| `onPrimaryContainer` | `--m3-on-primary-container` | `#152C70` | `#3B1406` | `#032E26` |
| `secondary`（Companion） | — | `#4C5877` | `#6F5B4E` | `#4A635C` |
| `secondaryContainer` | `--m3-secondary-container` | `#E4E9F7` | `#F3E2D6` | `#DCEAE4` |
| `onSecondaryContainer` | `--m3-on-secondary-container` | `#212D4A` | `#271911` | `#142A24` |
| `tertiary` | `--m3-tertiary` | `#974021` | `#974021` | `#974021` |
| `tertiaryContainer` | `--m3-tertiary-container` | `#FFE2B1` | `#FFE2B1` | `#FFE2B1` |
| `onTertiaryContainer` | `--m3-on-tertiary-container` | `#522309` | `#522309` | `#522309` |
| `error` | `--m3-error` | `#BA1A1A` | `#BA1A1A` | `#BA1A1A` |
| `errorContainer` | `--m3-error-container` | `#FFDAD6` | `#FFDAD6` | `#FFDAD6` |
| `onErrorContainer` | `--m3-on-error-container` | `#410002` | `#410002` | `#410002` |
| `scrim` | `--m3-scrim` | `rgba(16,19,28,0.34)` | `rgba(16,19,28,0.34)` | `rgba(16,19,28,0.34)` |

### 2.3 深色模式全量 M3 令牌对照表（Dark · Standard Base）

| M3 / Compose 角色 | CSS 变量 | Window Dark | Paper Dark | Forest / Dynamic Dark |
|---|---|---|---|---|
| `surface` / `background` | `--m3-surface` | `#101524` | `#141210` | `#0F1513` |
| `surfaceContainerLowest` | `--m3-surface-lowest` | `#0B0F1B` | `#0E0C0A` | `#0A0F0D` |
| `surfaceContainerLow` | `--m3-surface-low` | `#171E31` | `#1C1916` | `#161E1B` |
| `surfaceContainer` | `--m3-surface-container` | `#1C2439` | `#221F1B` | `#1C2622` |
| `surfaceContainerHigh` | `--m3-surface-high` | `#262E43` | `#2C2824` | `#24302B` |
| `surfaceContainerHighest` | `--m3-surface-highest` | `#303952` | `#36312C` | `#2E3C36` |
| `onSurface` / `onBackground` | `--m3-on-surface` | `#E5EAFA` | `#EFEBE4` | `#E1ECE8` |
| `onSurfaceVariant` | `--m3-on-surface-var` | `#B9C2D8` | `#BEB6AA` | `#ADC0B9` |
| `outline` | `--m3-outline` | `#8D96AD` | `#8D96AD` | `#8D96AD` |
| `outlineVariant` | `--m3-outline-var` | `rgba(229,234,250,0.12)` | `rgba(239,235,228,0.12)` | `rgba(225,236,232,0.12)` |
| `primary` | `--m3-primary` | `#B1C4FF` | `#F59670` | `#85D6C3` |
| `onPrimary` | `--m3-on-primary` | `#092873` | `#4E1C07` | `#00382E` |
| `primaryContainer` | `--m3-primary-container` | `#283F90` | `#5E2814` | `#154C40` |
| `onPrimaryContainer` | `--m3-on-primary-container` | `#E2EAFF` | `#FDE2D5` | `#C8EEE4` |
| `secondary`（Companion） | — | `#C2CBE6` | `#DEC2B1` | `#B2CCC3` |
| `secondaryContainer` | `--m3-secondary-container` | `#34415F` | `#3D3129` | `#273C36` |
| `onSecondaryContainer` | `--m3-on-secondary-container` | `#E2E9FC` | `#F0DFD5` | `#D3E9E2` |
| `tertiary` | `--m3-tertiary` | `#FFB694` | `#FFB694` | `#FFB694` |
| `tertiaryContainer` | `--m3-tertiary-container` | `#6C2D12` | `#6C2D12` | `#6C2D12` |
| `onTertiaryContainer` | `--m3-on-tertiary-container` | `#FFDBCB` | `#FFDBCB` | `#FFDBCB` |
| `error` | `--m3-error` | `#FFB4AB` | `#FFB4AB` | `#FFB4AB` |
| `errorContainer` | `--m3-error-container` | `#93000A` | `#93000A` | `#93000A` |
| `onErrorContainer` | `--m3-on-error-container` | `#FFDAD6` | `#FFDAD6` | `#FFDAD6` |
| `scrim` | `--m3-scrim` | `rgba(4,6,12,0.58)` | `rgba(4,6,12,0.58)` | `rgba(4,6,12,0.58)` |

> 深色模式使用 `HermesColors.kt` 的 `outlineVariant` 透明轮廓，需在标准、纯黑与暖黑背景分别检查低对比边界。

### 2.4 深色底色基底（`HermesDarkBase`）

通过 `ColorScheme.withDarkBase(darkBase)` 在任意深色主题包上叠加 6 阶表面覆写：

| 表面层级 | `Standard`（窗光深色） | `PureBlack`（夜幕纯黑 AMOLED） | `WarmBlack`（暖黑暗夜） |
|---|---|---|---|
| `surface` / `background` | `#101524` | `#000000` | `#0D0B09` |
| `surfaceContainerLowest` | `#0B0F1B` | `#000000` | `#080605` |
| `surfaceContainerLow` | `#171E31` | `#0A0A0D` | `#161310` |
| `surfaceContainer` | `#1C2439` | `#121318` | `#1E1A16` |
| `surfaceContainerHigh` | `#262E43` | `#1C1D24` | `#28231E` |
| `surfaceContainerHighest` | `#303952` | `#262730` | `#322C26` |

### 2.5 扩展语义状态色（`HermesSemanticColors`）

| 语义域 | Kotlin 字段 | 浅色值（Light） | 深色值（Dark） | 应用场景 |
|---|---|---|---|---|
| **成功** | `success` / `successContainer` / `onSuccessContainer` | `#1F7A54` / `#D4F1E3` / `#063824` | `#78DFA9` / `#114C33` / `#C6F7DD` | 连接正常、已复制、批量成功项、配额健康 |
| **告警** | `warning` / `warningContainer` / `onWarningContainer` | `#8C5800` / `#FFE9C2` / `#362100` | `#FFD58C` / `#4F3500` / `#FFE6BA` | 审批边框、等待处理、配额告警 |
| **危险** | `danger` / `dangerContainer` / `onDangerContainer` | `#BA1A1A` / `#FFDAD6` / `#410002` | `#FFB4AB` / `#93000A` / `#FFDAD6` | 错误横幅、删除/退出、超额限制 |
| **离线** | `offline`（`HermesStatusColors`） | 底 `#E7EAF3` / 文 `#171E35` / 点 `#737B92` | 底 `#262E43` / 文 `#E5EAFA` / 点 `#8D96AD` | 离线横幅与离线圆点 |
| **弱网** | `weakNetwork`（`HermesStatusColors`） | 映射 `warningContainer` / `onWarningContainer` | 同左（深色告警阶） | 弱网重连提示 |
| **权限缺失** | `permissionRequired` + `permissionRowSurface` | 告警容器 + 行底 `rgba(255,255,255,0.56)` | 告警容器 + 行底 `rgba(0,0,0,0.24)` | 权限引导与撤权提示 |
| **鉴权失效** | `authExpired`（`HermesStatusColors`） | 映射 `dangerContainer` / `onDangerContainer` | 同左（深色错误阶） | 凭据过期需重新登录横幅 |
| **批量部分成功** | `partialSuccess`（`HermesStatusColors`） | 告警容器 + 逐项成功绿/失败红 | 同左 | 仅重试失败项卡片 |
| **用户打断** | `userInterrupted`（`HermesStatusColors`） | 底 `surfaceContainer` / 文 `onSurfaceVariant` | 同左 | 停止生成后的静默脚注标签 |
| **代码语法高亮** | `codeSyntax.*` | `kw=primary`、`str=ok`、`num=tertiary`、`com=outline(斜体)`、`ann=warn`、`type=tertiary`、`ln=outline@72%` | 跟随深色主题自动切换，容器 `surfaceContainer`，顶栏 `surfaceContainerHigh` | `HermesBoundedCodeBlock` 单遍词法高亮 |
| **思考与步骤** | `thinkingPillContainer` / `thinkingContainer` / `onThinking` | 胶囊 `surfaceContainer` / 展开卡 `surfaceContainerLow` / 文 `onSurfaceVariant` | 跟随深色表面阶梯 | 思考过程 / 执行步骤展开卡 |
| **引导锚点卡** | `coachCardContainer` / `coachCardBorder` / `spotlightRing` | 不透明实底 `surfaceContainerLowest`、边框 `mix(primary 34%, outlineVar)`、光环 `primary` | 不透明实底 `surfaceContainerHigh`、边框 `mix(primary 42%, outline)`、光环 `primary` | `HermesCoachMarkCard` + `HermesSpotlightOverlay` |
| **遮罩与吐司** | `scrim` / `spotlightScrim` / `mediaOverlayScrim` / `toastContainer` / `dismissTargetHot` | 抽屉 `rgba(16,19,28,0.34)`、聚光灯 `rgba(11,15,28,0.44)`、九宫格 `+N` `rgba(12,16,28,0.62)`、吐司 `rgba(24,27,36,0.94)`、删除热区 `#DC2626` | 抽屉 `rgba(4,6,12,0.58)`、吐司 `rgba(36,43,62,0.96)`（文 `#F3F6FF`）、其余同左 | 模态层、引导镂空、图片角标、系统提示、气泡拖删 |

### 2.6 Light / Dark 对比度审计实测（WCAG 2.1）

所有数值均通过程序化 sRGB 相对亮度公式对 [`hermes-tokens.json`](./hermes-tokens.json) 逐对计算，**4 主题 × 2 模式 × 9 核心配对共 72 组全部 ≥ 4.5:1（100% 通过 WCAG AA）**：

| 颜色对（前景 / 背景） | Window Light | Window Dark | Paper Light | Paper Dark | Forest/Dynamic Light | Forest/Dynamic Dark | 结论 |
|---|---:|---:|---:|---:|---:|---:|---|
| `onSurface` / `surface` | **15.63:1** | **15.14:1** | **16.16:1** | **15.73:1** | **16.04:1** | **15.27:1** | AAA |
| `onSurfaceVariant` / `surface` | **7.42:1** | **10.19:1** | **6.13:1** | **9.31:1** | **7.11:1** | **9.69:1** | AA–AAA |
| `onPrimary` / `primary` | **7.86:1** | **7.81:1** | **4.85:1** | **6.35:1** | **6.41:1** | **7.73:1** | AA–AAA |
| `primary` / `surface` | **7.45:1** | **10.57:1** | **4.58:1** | **8.44:1** | **6.15:1** | **10.91:1** | AA–AAA |
| `onPrimaryContainer` / `primaryContainer` | **10.46:1** | **7.92:1** | **13.20:1** | **9.51:1** | **11.81:1** | **7.85:1** | AAA |
| `onSecondaryContainer` / `secondaryContainer` | **11.24:1** | **8.37:1** | **13.51:1** | **9.71:1** | **12.21:1** | **9.25:1** | AAA |
| `onWarningContainer` / `warningContainer` | **12.87:1** | **9.38:1** | **12.87:1** | **9.38:1** | **12.87:1** | **9.38:1** | AAA |
| `onSuccessContainer` / `successContainer` | **10.94:1** | **8.43:1** | **10.94:1** | **8.43:1** | **10.94:1** | **8.43:1** | AAA |
| `onErrorContainer` / `errorContainer` | **13.26:1** | **7.24:1** | **13.26:1** | **7.24:1** | **13.26:1** | **7.24:1** | AAA |

> **动态取色对比度护栏**：`HermesThemePack.Dynamic` 启用系统壁纸色时，`resolveHermesSemanticColors(..., harmonizeWithPrimary = true)` 会把成功/告警色向 `colorScheme.primary` 做 12% 柔和调和，并通过 `ensureMinimumContrast(..., minContrast = 4.5)` 二分收敛，避免低对比壁纸色导致横幅不可读。

### 2.7 全新单一主题包规范（`HermesThemePackSpec` · 已拍板 D-05）

本设计系统采用全新单一的声明式主题包格式 `HermesThemePackSpec`（定义于 [HermesTheme.kt](../../app/src/main/java/app/hermes/android/designsystem/HermesTheme.kt) 及 [hermes-tokens.json](./hermes-tokens.json) `$extensions.hermes.themePackSpec`），**彻底替代旧格式，严禁编写旧格式兼容解码垫片**：

| 字段 | 类型 / 取值域 | 默认值 | 说明 |
|---|---|---|---|
| `format` | 固定常量 `"hermes-compose-theme-pack"` | `"hermes-compose-theme-pack"` | 格式标识符；其余字符串一律拒绝 |
| `specVersion` | 固定常量 `1` | `1` | 新规格单一版本号 |
| `themePack` | `Window` / `Paper` / `Forest` / `Dynamic` | `Window` | 4 套官方主题包 |
| `themeMode` | `System` / `Light` / `Dark` | `System` | 明暗模式 |
| `darkBase` | `Standard` / `PureBlack` / `WarmBlack` | `Standard` | 深色模式 6 阶底色基底 |
| `fontFamilyMode` | `SystemSans` / `NotoSerif` / `Monospace` | `SystemSans` | 系统无衬线、阅读衬线与等宽字体 |
| `readingSize` | `Small` / `Compact` / `Standard` / `Roomy` / `Large` | `Standard` | 5 档消息字号缩放（`0.86×–1.26×`） |
| `density` | `Compact` / `Standard` / `Roomy` | `Standard` | 3 档布局密度 |
| `bubbleShapeStyle` | `Rounded` / `Square` / `Tail` | `Rounded` | 3 档聊天气泡圆角形态 |
| `botBubbleEnabled` | `Boolean` | `false` | Bot 回复是否包裹气泡 |
| `wallpaperKind` | `Plain` / `Mist` / `Photo` | `Plain` | 壁纸底纹类型 |
| `wallpaperAreas` | `HermesWallpaperAreasState`（`chat`/`messages`/`workbench`/`settings`，至少开启 1 项） | `chat=true, messages=true` | 4 区域壁纸隔离开关 |
| `wallpaperDimPercent` / `wallpaperBlur` / `wallpaperOpacityPercent` / `wallpaperZoomPercent` / `wallpaperFocusLeftPercent` / `wallpaperFocusTopPercent` | `0..100` / `0..4` / `3..20` / `100..250` / `0..100` / `0..100` | `40 / 0 / 12 / 100 / 50 / 50` | 壁纸压暗、模糊与裁剪参数 |
| `wallpaperSha256` | `String?`（仅 `Photo` 时为 64 位小写 hex） | `null` | 纯本地脱敏摘要，不写入文件路径或 URI |
| `reduceMotion` | `Boolean` | `false` | 应用级减少动态效果覆盖 |
| `name` / `source` / `skinEtag` | 可选名称、来源、可选来源标识 | `null / builtin / null` | 非空字符串各限 128 字符 |
| `accent` / `tintBackground` | `AccentSelection` / `Boolean` | `ThemeDefault / true` | 自选强调色与背景着色 |
| `customLight` / `customDark` | `ThemeColorTokens?` | `null / null` | 导入色板，JSON 字段为 `lightColors` / `darkColors`，单侧色板保留明暗模式 |
| `installedKey` | 本机安装标识 | `null` | 仅本机保存，内置主题不带此字段，分享不导出 |

[ThemePack.kt](../../app/src/main/java/app/hermes/android/ThemePack.kt) 负责文件读写。`themePack`、`themeMode`、`darkBase`、`density`、`bubbleShapeStyle`、`wallpaperKind` 写入各自的 `tokenKey`。`fontFamilyMode` 与 `readingSize` 使用枚举名，`wallpaperAreas` 为四个布尔字段。完整枚举见机读令牌。省略照片分享时使用纯色、移除摘要并标记 `photoOmitted`，不得发送本机图片路径。

> **不支持格式处理**：当导入旧版或未知格式主题包时，`HermesThemePackSpec.validateFormat(...)` 返回 `false`，UI 直接展示简明中文提示：`「不支持该旧版或未知主题包格式，请使用新版 Hermes 主题包。」`

---

## 3. 排版系统（Typography & CJK/Latin Rules）

### 3.1 字体族与平台渲染

| 角色 | Android 14 / Compose 映射 | 参考字体栈 | 说明 |
|---|---|---|---|
| **系统无衬线** | `FontFamily.SansSerif` | `"Roboto", "Noto Sans SC", sans-serif` | 默认主界面与消息字体，中英基线自然对齐 |
| **阅读衬线** | `FontFamily.Serif` | `"Noto Serif SC", "Source Han Serif SC", serif` | 外观设置可选（`HermesFontFamilyMode.NotoSerif`） |
| **等宽代码** | `FontFamily.Monospace` | `ui-monospace, "JetBrains Mono", Consolas, monospace` | 代码块、行号、行内代码、扩展名徽章 |

- 所有样式统一设置 `LineHeightStyle(alignment = Center, trim = None)` 与 `PlatformTextStyle(includeFontPadding = false)`，避免中文上下偏心或被容器裁切。

### 3.2 完整字阶与行高表

| 令牌名 | Compose 访问路径 | 字号 | 字重 | 行高（比值） | `tnum` | 使用位置 |
|---|---|---:|---|---:|:---:|---|
| `displaySmall` | `typography.displaySmall` | `32sp` | 400 | `40sp` (`1.25×`) | — | 引导品牌展示 |
| `headlineSmall` | `typography.headlineSmall` / `textStyles.emptyStageTitle` | `22sp` | 600 | `28.6sp` (`1.30×`) | — | 空态欢迎语、2 步首次向导标题（`1/2`、`2/2`） |
| `titleLarge` | `typography.titleLarge` / `textStyles.drawerTitle` | `20sp` | 600 | `25sp` (`1.25×`) | — | 抽屉主标题（「历史」「当前会话」） |
| `titleMedium` | `typography.titleMedium` / `textStyles.topBarTitle` | `16sp` | 600 | `20sp` (`1.25×`) | — | 顶栏标题（字距 `0.1sp`） |
| `titleSmall` | `typography.titleSmall` / `textStyles.rowTitle` | `14.5sp` | 500–600 | `20sp` (`1.38×`) | — | 设置列表标题、引导卡标题 (`14.5sp` Bold) |
| `bodyLarge` | `typography.bodyLarge` / `textStyles.messageBody` | `15sp` | 400 | `24.9sp` (`1.66×`) | — | **中英混排消息正文**（随 5 档字号缩放） |
| `bodyMedium` | `typography.bodyMedium` / `textStyles.messageBodyCompact` | `13.5sp` | 400 | `20.3sp` (`1.50×`) | — | 悬浮气泡正文、横幅标题（SemiBold） |
| `bodySmall` | `typography.bodySmall` / `textStyles.coachBody` | `12.5sp` | 400 | `18.8sp` (`1.50×`) | — | 思考过程、工具步骤、引导卡描述 |
| `labelLarge` | `typography.labelLarge` / `textStyles.buttonLabel` | `13.5sp` | 600 | `18sp` (`1.33×`) | — | 主按钮、分段标签 |
| `labelMedium` | `typography.labelMedium` / `textStyles.chipLabel` | `12sp` | 600 | `16sp` (`1.33×`) | — | 筛选胶囊、分组小标题、副标题 |
| `labelSmall` | `typography.labelSmall` / `textStyles.badgeTabular` | `11sp` | 600 | `14.3sp` (`1.30×`) | **强制** | 未读角标、状态徽章、配额胶囊 |
| `codeBlock` | `textStyles.codeBlock` | `11.8sp` | 400 | `18.2sp` (`1.54×`) | — | 代码块正文（单行不换行、容器内横向滚动） |
| `codeLineNumber` | `textStyles.codeLineNumber` | `10.5sp` | 400 | `16.2sp` (`1.54×`) | **强制** | 代码块左侧行号列（36dp 右对齐） |
| `inlineCode` | `textStyles.inlineCode` | `13sp` | 400 | `18.8sp` (`1.45×`) | — | 行内代码（允许任意字符处折行） |
| `tableCell` | `textStyles.tableCell` / `tableNumericCell` | `12.2sp` | 400 / 600 | `17.3sp` (`1.42×`) | 数值列强制 | 宽表单元格与右对齐数值列 |
| `kpiValue` | `textStyles.kpiValue` | `19sp` | 700 | `23.8sp` (`1.25×`) | **强制** | 用量统计 KPI 大数字 |

### 3.3 `tabular-nums` 与 CJK + Latin 混排硬性规范

1. **强制启用 `fontFeatureSettings = "tnum"`**：所有实时变化或需纵向对齐的数字——长任务耗时计时器、Token/费用计数、未读数角标、进度百分比、代码行号、宽表数值列、语音录音计时器——必须使用 `style.tabular()` 或内置等宽数字样式，禁止数字跳动。
2. **中英混排与超长串折行**：
   - 正文行高固定 `1.66×`，给中文方块字与拉丁上下伸部留足垂直呼吸空间；
   - 普通段落按词折行并开启严格中文避头尾（Compose `LineBreak.Paragraph`）；
   - 长 URL、SHA 哈希、超长标识符、行内代码允许任意字符处断行，绝不撑破 360dp 屏幕；
   - 超长文件名采用中部省略策略（保留扩展名如 `.xlsx`、`.tar.gz`）。

### 3.4 双维字号缩放（App 5 档 × Android 14 系统 `fontScale` 4 档）

| 应用内消息字号（`HermesReadingSize`） | 系数 | 基础消息字号（1.0× 系统） | 1.45× 系统下实际字号 |
|---|---:|---:|---:|
| `Small`（小） | `0.86` | `12.9sp` | `18.7sp` |
| `Compact`（稍小） | `0.93` | `14.0sp` | `20.3sp` |
| `Standard`（标准 · 默认） | `1.00` | `15.0sp` | `21.8sp` |
| `Roomy`（稍大） | `1.12` | `16.8sp` | `24.4sp` |
| `Large`（大） | `1.26` | `18.9sp` | `27.4sp` |

**Android 14 系统 `fontScale` 阻尼曲线（`HermesFontScaleCurve`）**：

| 系统 `fontScale` | 正文缩放（`body`） | 大标题阻尼（`headScale`） | 紧凑控件阻尼（`ctrlScale`） | 布局行为触发 |
|---:|---:|---:|---:|---|
| `1.00×` | `1.00×` | `1.00×` | `1.00×` | 标准固定高度 |
| `1.15×` | `1.15×` | `1.12×` | `1.10×` | 激活 `isFontScaled`：按钮/芯片/输入框改为 `heightIn(min=...)` 自适应高度，杜绝裁剪 |
| `1.30×` | `1.30×` | `1.22×` | `1.20×` | 激活 `isLargeFont`：动作行允许 `FlowRow` 换行，副标题升至最多 2 行 |
| `1.45×` | `1.45×` | `1.30×` | `1.28×` | 极大幅度放大：代码块顶栏/横幅动作栏弹性换行，引导卡高度二次重算并允许内部滚动 |

---

## 4. 空间网格、尺寸与响应窗口（Spacing, Sizing & Window Profiles）

### 4.1 4dp 基础网格与 3 档布局密度

基础阶梯：`xxs = 2dp`（分组卡片缝隙） / `xs = 4dp` / `tight = 6dp` / `sm = 8dp` / `md = 12dp` / `lg = 16dp` / `xl = 20dp` / `xxl = 24dp` / `xxxl = 32dp`。

| 密度档位（`HermesDensity`） | 消息间距 `messageGap` | 消息流内边距 `feedPad` | 气泡内边距 `bubblePad` | 设置行内边距 `rowPad` |
|---|---:|---:|---:|---:|
| `Compact`（紧凑） | `9dp` | `12dp × 14dp` | `8dp × 13dp` | `9dp × 14dp` |
| `Standard`（标准 · 默认） | `14dp` | `16dp × 18dp` | `11dp × 16dp` | `12dp × 16dp` |
| `Roomy`（宽松） | `20dp` | `20dp × 20dp` | `14dp × 18dp` | `15dp × 18dp` |

### 4.2 48dp 最小触控热区与核心组件尺寸（`HermesSizes`）

| 令牌 | 数值 | 规则与说明 |
|---|---:|---|
| `minTouchTarget` | **`48dp`** | 硬性无障碍热区下限（与 `HermesDesignSystem.HandTarget` 对齐）；即使视觉图标为 17dp/20dp，点击热区仍须补足 `48dp` |
| `topBarHeight` / `topBarCompactHeight` | `56dp` / `40dp` | 标准顶栏 56dp；短高横屏/分屏自动压缩至 40dp |
| `iconButtonVisual` / `iconButtonCompact` | `44dp` / `36dp` | 顶栏图标按钮视觉圆径（Compose 层外扩至 48dp 热区） |
| `listRowMinHeight` | `56dp` | 设置行与会话列表行最小高度 |
| `searchBarHeight` | `44dp` | 搜索胶囊高度（缩放时转为 `heightIn(min=42dp * ctrlScale)`） |
| `buttonHeight` / `buttonSmallHeight` | `40dp` / `32dp` | 胶囊主按钮与次按钮视觉高度（触控热区不小于 48dp 间距） |
| `switchWidth` × `switchHeight` | `52dp × 32dp` | Material 3 标准开关尺寸 |
| `drawerWidthFraction` / `drawerLandscapeMaxWidth` | `86%` / `340dp` | 竖屏占视口 86%，横屏上限 340dp，避免遮满屏幕 |
| `coachCardWidth` / `coachClearance` | `316dp` / `12dp` | 锚点引导卡最大宽度与距高亮目标安全间距 |
| `bubbleEdgeMargin` | `10dp` | 悬浮气泡距屏幕四边最小留白，宽高上限实时取可用视口 `2/3` |
| `bubbleStandbyEdgeWidth` × `Height` | `18dp × 56dp` | 悬浮气泡自动待机贴边收纳手柄 |
| `bubbleDismissTarget` / `Compact` | `56dp` / `46dp` | 拖拽中才出现的底部磁吸移除圆环 |
| `stickyTableFirstColMax` | `122dp` | 宽表左侧冻结首列最大宽度 |

### 4.3 真机窗口分级（`HermesWindowClass`）

| 窗口级别 | 典型视口 | 安全顶部 / 导航条 | 横屏挖孔留白（左/右） | IME 预估高度 | 关键布局适应 |
|---|---|---|---|---:|---|
| `Narrow360` | `360 × 780dp` | `34dp / 24dp` | `0 / 0` | `214dp` | 顶栏侧区缩至 `44dp`，消息流水平边距缩至 `14dp`，输入框边距 `10dp` |
| `Standard390` | `390 × 844dp` | `34dp / 24dp` | `0 / 0` | `214dp` | 基准设计视口，气泡上限 `256 × 510dp` |
| `Large430` | `430 × 932dp` | `34dp / 24dp` | `0 / 0` | `214dp` | 宽裕阅读宽度，保持单列聚焦与自然 Peek 轨道 |
| `Landscape` | `780 × 360dp` / `844 × 390dp` | `22dp / 14dp` | `28dp / 12dp` | `132dp` | 顶栏标题+副标题同行、抽屉限宽 `340dp`、弹窗限宽 `480dp`、IME 打开时折叠次级条保证输入栏 100% 可见 |
| `SplitScreen` | `360 × 420dp` | `24dp / 16dp` | `0 / 0` | `140dp` | 触发 `isShortHeight`：待处理请求区限高 `50%`，顶部手柄取代挖孔 |

---

## 5. 圆角、阴影与遮罩（Radii, Elevation & Scrims）

### 5.1 圆角体系（`HermesRadii` & `HermesShapes`）

| 令牌 | 圆角值 | 使用场景 |
|---|---:|---|
| `xs` | `4dp` | 底部手柄、带尾气泡尖角 |
| `segmentedInner` | `6dp` | 分组列表相邻行内侧角、圆角用户气泡尾角 |
| `sm` | `8dp` | M3 `extraSmall`、骨架屏占位条、扩展名小标签 |
| `md` | `12dp` | M3 `small`、微方气泡、部分成功子项行、权限行 |
| `codeBlock` | `14dp` | 代码块、宽表容器、文件附件芯片、长标题查看框 |
| `card` | `16dp` | M3 `medium`、状态横幅、思考卡、引导锚点卡、并发任务卡 |
| `cardLarge` | `18dp` | 内联恢复卡片、短屏紧凑输入栏 |
| `emptyCard` | `20dp` | 空态卡片、自适应换行的系统吐司 |
| `segmentedOuter` | `22dp` | 分组列表首尾角、审批/澄清待处理卡、默认聊天气泡 |
| `bubble` | `24dp` | M3 `large`、悬浮气泡浮窗 |
| `composer` | `26dp` | M3 `largeIncreased`、主聊天输入框容器 |
| `sheet` / `drawer` / `dialog` | `28dp` | M3 `extraLarge`、左右抽屉、底部 Sheet、居中对话框 |
| `pill` | `999dp` | 胶囊按钮、筛选芯片、分段控制器、开关、搜索栏、圆形头像 |

- **气泡形状 3 档**：`Rounded`（用户 `22/22/6/22dp`，Bot `22dp`）、`Square`（双方 `12dp`）、`Tail`（用户 `20/20/4/20dp`，Bot `20/20/20/4dp`）。

### 5.2 海拔阴影与不透明度规范

| 级别 | Compose `dp` | 投影参考 | 典型承载层 |
|---|---:|---|---|
| `level0` | `0dp` | `none` | 绝大多数卡片与列表（仅用 `surfaceContainer*` 分层） |
| `level1` | `1dp` | `0 1px 3px rgba(0,0,0,0.08)` | 分段控件激活滑块 |
| `level2` | `3dp` | `0 4px 14px rgba(0,0,0,0.08)` | 待处理审批/澄清卡、回到底部 FAB |
| `level3` | `6dp` | `0 6px 18px rgba(0,0,0,0.14)` | 表情反应弹层、斜杠命令与附件浮层 |
| `level4` | `10dp` | `0 10px 28px rgba(14,18,32,0.18)` | 悬浮气泡常驻态、底部弹窗 |
| `level5` | `12dp` | `0 14px 32px rgba(8,12,24,0.22)`（深色 `0.72`） | 左右抽屉、锚点引导卡 |
| `level6` | `16dp`–`18dp` | `0 18px 44px rgba(0,0,0,0.24)` | 居中对话框、拖拽中悬浮气泡 |

**核心不透明度令牌**：控件标准禁用 `0.38`（按钮禁用参考 `0.42`）、受限/离线门控 `0.46`、发送受阻 `0.58`、只读输入栏 / 气泡渐暗待机 / 代码行号 `0.72`、气泡贴边收纳 `0.78`、浅色模态遮罩 `0.34`、深色模态遮罩 `0.58`、引导聚光灯镂空遮罩 `0.44`、九宫格 `+N` 遮罩 `0.62`。

---

## 6. 全量图标审计与统一注册表（Icon Audit & Registry）

### 6.1 统一绘制与交互着色规范

1. **画布与安全框**：全部矢量图标严格基于 `24dp × 24dp`（`viewportWidth="24" viewportHeight="24"`），路径几何中心位于 `[2.0, 22.0]`，含描边外沿严格落在 `[0.5, 23.5]` 内，0 裁切。
2. **描边与填充**：线框图统一 `strokeLineCap="round"`、`strokeLineJoin="round"`，线宽集中在 `1.7–1.85`（`ic_group_follow` 为 `2.0`）；纯实心图标严禁同时加描边（例如 `StarFill` 仅填色不描边）。
3. **三档视觉尺寸**：`Standard = 20dp`（顶栏/抽屉/主操作）、`Medium = 17dp`（列表/设置/胶囊/工具栏）、`Small = 14dp`（气泡微图标/折叠箭头/停止方块）。严禁零散自定义非标尺寸。
4. **着色与状态规则**：所有 XML 路径色统一 `#FF000000` 并由 Compose `Icon(..., tint = ...)` 动态着语义色；选中态强制切换 `colorScheme.primary`；禁用态按 `alpha = 0.38f` 衰减。
5. **交互禁令**：
   - `HermesIcon.Close`（`ic_session_search_clear`）**禁止**用于左/右抽屉常驻关闭按钮或悬浮气泡常驻关闭按钮；
   - `HermesIcon.Keyboard`（`ic_keyboard`）**禁止**出现在主聊天输入框中，仅限悬浮气泡展开后底部语音/键盘切换使用。

### 6.2 59 枚核心复用图标（1:1 映射 `app/src/main/res/drawable/ic_*.xml`）

| # | Key | `HermesIcon` 枚举 | 仓库 XML 文件 | 风格 | 线宽 | 默认尺寸 | 默认着色角色 | 典型使用位置 |
|---:|---|---|---|---|---:|---:|---|---|
| 01 | `menu` | `Menu` | `ic_sidebar.xml` | Outlined | `1.7` | `20dp` | `OnSurface` | 顶栏左侧抽屉入口 |
| 02 | `plus` | `Plus` | `ic_add.xml` | Filled | — | `20dp` | `OnSurface` | 顶栏新建会话、左栏新建、输入栏 `+` |
| 03 | `more` | `More` | `ic_more_horiz.xml` | Filled | — | `20dp` | `OnSurface` | 顶栏更多菜单、列表行更多操作 |
| 04 | `back` | `Back` | `ic_arrow_back.xml` | Outlined | `1.8` | `20dp` | `OnSurface` | 子页/外部分享/新建群聊/登录返回 |
| 05 | `arrowDown` | `ArrowDown` | `ic_arrow_down.xml` | Outlined | `1.8` | `17dp` | `OnSurface` | 聊天流居中「回到底部」悬浮按钮 |
| 06 | `search` | `Search` | `ic_session_search.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 左栏/分享/模型/技能搜索 |
| 07 | `close` | `Close` | `ic_session_search_clear.xml` | Outlined | `1.8` | `20dp` | `OnSurfaceVariant` | 搜索清除、内联重写取消、拖删热区 `×` |
| 08 | `mic` | `Mic` | `ic_mic.xml` | Outlined | `1.8` | `17dp` | `OnSurfaceVariant` | 输入栏语音、悬浮气泡按住说话 |
| 09 | `send` | `Send` | `ic_send.xml` | Filled | — | `17dp` | `OnPrimary` | 输入栏发送、内联重写发送、气泡发送 |
| 10 | `stop` | `Stop` | `ic_stop.xml` | Filled | — | `14dp` | `OnPrimary` | 运行中唯一停止按钮、TTS 停止 |
| 11 | `settings` | `Settings` | `ic_settings.xml` | Filled | — | `17dp` | `OnSurfaceVariant` | 左栏底部设置入口 |
| 12 | `clock` | `Clock` | `ic_schedule.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 定时任务（左栏/右栏） |
| 13 | `folder` | `Folder` | `ic_attach_file.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 共享文件夹、产物库入口 |
| 14 | `archive` | `Archive` | `ic_archive.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 已归档会话、左滑归档 |
| 15 | `copy` | `Copy` | `ic_reply_copy.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 消息复制、代码块复制、群聊复制 |
| 16 | `check` | `Check` | `ic_check.xml` | Outlined | `1.85` | `17dp` | `Primary` | 选中态、已复制、清单勾选、未读拖消 |
| 17 | `speaker` | `Speaker` | `ic_speaker.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 朗读回复（TTS） |
| 18 | `branch` | `Branch` | `ic_branch.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 创建分支、分支管理与对比 |
| 19 | `chev` | `ChevronRight` | `ic_chevron_right.xml` | Filled | — | `14dp` | `OnSurfaceVariant` | 列表右箭头、折叠收起态 |
| 20 | `chevDown` | `ChevronDown` | `ic_chevron_down.xml` | Outlined | `1.85` | `14dp` | `OnSurfaceVariant` | 服务器下拉、分组/思考展开态 |
| 21 | `shield` | `Shield` | `ic_shield.xml` | Outlined | `1.85` | `17dp` | `Warning` | 审批卡片、手机操控权限 |
| 22 | `help` | `Help` | `ic_setting_help.xml` | Outlined | `1.7` | `17dp` | `Primary` | 澄清提问卡片、帮助 |
| 23 | `spark` | `Spark` | `ic_sparkle.xml` | Outlined | `1.85` | `17dp` | `Primary` | 思考过程、悬浮气泡、精选标记 |
| 24 | `group` | `Group` | `ic_group.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 群聊列表与群成员 |
| 25 | `groupFollow` | `GroupFollow` | `ic_group_follow.xml` | Outlined | `2.0` | `17dp` | `OnSurfaceVariant` | 引用追问 / 群聊继续讨论 |
| 26 | `server` | `Server` | `ic_server.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 服务器与账号、本机网关 |
| 27 | `cloud` | `Cloud` | `ic_cloud.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | Hermes Cloud 云端实例 |
| 28 | `bot` | `Bot` | `ic_robot.xml` | Mixed | `1.8` | `17dp` | `OnSurfaceVariant` | 当前 Bot、管理全部 Bot |
| 29 | `tool` | `Tool` | `ic_tool.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | Bot 能力、工具执行步骤 |
| 30 | `palette` | `Palette` | `ic_palette.xml` | Mixed | `1.75` | `17dp` | `OnSurfaceVariant` | 外观与主题 |
| 31 | `chat` | `Chat` | `ic_session_bubble.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 会话与语音、私聊入口 |
| 32 | `comment` | `Comment` | `ic_comment.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 旁白 / 决定记录 / 笔记 |
| 33 | `prompt` | `Prompt` | `ic_template.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 系统提示词与手机阅读说明 |
| 34 | `phone` | `Phone` | `ic_phone_fill.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 手机操控、本机填入 |
| 35 | `pointer` | `Pointer` | `ic_pointer.xml` | Outlined | `1.8` | `17dp` | `OnSurfaceVariant` | 手机操控动作项 |
| 36 | `chart` | `Chart` | `ic_analytics.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 用量统计、上下文用量 |
| 37 | `storage` | `Storage` | `ic_memory.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 数据与存储、Bot 长期记忆 |
| 38 | `info` | `Info` | `ic_info.xml` | Mixed | `1.75` | `17dp` | `OnSurfaceVariant` | 关于 Hermes、版本与诊断 |
| 39 | `mode` | `Mode` | `ic_panels_horizontal.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 使用模式（标准/极简） |
| 40 | `logout` | `Logout` | `ic_logout.xml` | Outlined | `1.75` | `17dp` | `Danger` | 退出登录 |
| 41 | `star` | `Star` | `ic_star.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 模型未收藏空心星标 |
| 42 | `pin` | `Pin` | `ic_pin.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 置顶会话 |
| 43 | `trash` | `Trash` | `ic_delete.xml` | Outlined | `1.75` | `17dp` | `Danger` | 删除会话、清空缓存、解散群聊 |
| 44 | `edit` | `Edit` | `ic_edit.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 内联编辑并重发、重命名、编辑队列项 |
| 45 | `share` | `Share` | `ic_share.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 分享消息轮次、分享产物 |
| 46 | `image` | `Image` | `ic_attach_photo.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 相册图片附件 |
| 47 | `camera` | `Camera` | `ic_attach_camera.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 拍照附件 |
| 48 | `file` | `File` | `ic_attach_document.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 文档/文件附件 |
| 49 | `refresh` | `Refresh` | `ic_refresh.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 重新生成、失败重发、刷新云端发现 |
| 50 | `play` | `Play` | `ic_play.xml` | Outlined | `1.75` | `17dp` | `Primary` | 播放朗读、立即运行定时任务 |
| 51 | `skills` | `Skills` | `ic_skills.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 技能列表 |
| 52 | `mcp` | `Mcp` | `ic_mcp.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | MCP 服务连接 |
| 53 | `workgroup` | `Workgroup` | `ic_workgroup.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 项目工作组 |
| 54 | `browser` | `Browser` | `ic_browser.xml` | Outlined | `1.75` | `17dp` | `OnSurfaceVariant` | 内置浏览器 / Nous 授权 |
| 55 | `bolt` | `Bolt` | `ic_bolt.xml` | Outlined | `1.85` | `17dp` | `Warning` | 极速模式 / 快捷动作 |
| 56 | `download` | `Download` | `ic_download.xml` | Outlined | `1.85` | `17dp` | `OnSurfaceVariant` | 导出设置 / 保存文件 |
| 57 | `calendar` | `Calendar` | `ic_reply_calendar.xml` | Outlined | `1.8` | `17dp` | `OnSurfaceVariant` | 共享信息（日历/日程/位置） |
| 58 | `location` | `Location` | `ic_attach_location.xml` | Outlined | `1.7` | `17dp` | `OnSurfaceVariant` | 位置信息 |
| 59 | `terminal` | `Terminal` | `ic_terminal.xml` | Outlined | `1.8` | `17dp` | `OnSurfaceVariant` | 命令预览块 |

### 6.3 5 枚补充矢量图标（`app/src/main/res/drawable/ic_*.xml`）

全部提供合法 Android `<vector>` `<path>` 语法（无非标准 Web 矢量标签），已正式落盘至 `app/src/main/res/drawable/`：

| # | Key | `HermesIcon` 枚举 | 补充 XML 文件 | 风格 | 线宽 | 默认尺寸 | 安全边界校验 | 说明 |
|---:|---|---|---|---|---:|---:|---|---|
| 60 | `starFill` | `StarFill` | [ic_star_fill.xml](../../app/src/main/res/drawable/ic_star_fill.xml) | Filled | — | `17dp` | `[2.70, 21.30] × [3.00, 20.70]` | 复用 `ic_star.xml` 路径，纯填充无描边 |
| 61 | `kbd` | `Keyboard` | [ic_keyboard.xml](../../app/src/main/res/drawable/ic_keyboard.xml) | Mixed | `1.75` | `17dp` | `[2.12, 21.88] × [5.12, 18.88]` | 仅用于悬浮气泡展开底部切换键盘 |
| 62 | `pause` | `Pause` | [ic_pause.xml](../../app/src/main/res/drawable/ic_pause.xml) | Filled | — | `17dp` | `[6.50, 17.50] × [5.00, 19.00]` | 暂停 TTS 朗读与音频播放 |
| 63 | `lock` | `Lock` | [ic_lock.xml](../../app/src/main/res/drawable/ic_lock.xml) | Outlined | `1.75` | `17dp` | `[4.12, 19.88] × [3.12, 21.38]` | Telegram 只读栏与凭据锁定态 |
| 64 | `eye` | `Eye` | [ic_eye.xml](../../app/src/main/res/drawable/ic_eye.xml) | Outlined | `1.75` | `17dp` | `[2.12, 21.88] × [5.62, 18.38]` | 查看详情与凭据明文预览 |

### 6.4 生产仓库其余 15 枚专有图标纳入统一注册表

`app/src/main/res/drawable/` 包含 75 枚业务图标和上述 5 枚补充图标，共 80 枚。除上表 59 + 5 枚外，其余 16 枚生产业务专有图标（`ic_account`, `ic_brain`, `ic_columns`, `ic_fullscreen`, `ic_hermes_foreground`, `ic_inbox`, `ic_listening`, `ic_panels_vertical`, `ic_paperclip`, `ic_phone_assist_page`, `ic_reply_copied`, `ic_review`, `ic_source`, `ic_steering_wheel`, `ic_translate`, `ic_unstar`）均已纳入 [`HermesIconRegistry.kt`](../../app/src/main/java/app/hermes/android/designsystem/HermesIconRegistry.kt) 统一管理，供看板、收件箱、翻译、分屏、朗读服务、启动图标前景等生产模块使用，禁止在迁移设计系统时误删。回形针 `ic_paperclip` 表示将原件作为附件加入所选草稿。文件类型仍沿用文件图标。

---

## 7. Compose 接入范式

```kotlin
val themeSpec =
    HermesThemePackSpec(
        themePack = HermesThemePack.Window,
        themeMode = HermesThemeMode.System,
        darkBase = HermesDarkBase.Standard,
        fontFamilyMode = HermesFontFamilyMode.SystemSans,
        readingSize = HermesReadingSize.Standard,
        density = HermesDensity.Standard,
        bubbleShapeStyle = HermesBubbleShapeStyle.Rounded,
        reduceMotion = userPrefReduceMotion,
    )

HermesTheme(spec = themeSpec) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val textStyles = HermesDesign.textStyles
    val dimens = HermesDesign.dimens
    val profile = HermesDesign.windowProfile

    HermesIconGlyph(
        icon = HermesIcon.Spark,
        contentDescription = "思考过程",
        tint = colors.primary,
    )
}
```
