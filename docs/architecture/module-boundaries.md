# 模块边界与增量拆分蓝图（构建 53 之后）

本蓝图对应 `#1230`，规划在构建 53（`6417ce9`）稳定之后，对两处最大聚合文件做**按职责所有权（ownership-based）**的增量拆分：

- `app/src/main/java/app/hermes/android/MainActivity.kt`：**17,084 行**（自 17,243 行已拆出 `ColdStartCollisionPolicy.kt`）
- `app/src/main/java/app/hermes/android/ParityWorkspaceRoutes.kt`：**4,534 行**（自 5,018 行已拆出 `ParityRouteCatalog.kt` 与 `ParityExternalActions.kt`）

> **明确不拆 `AppStrings.kt`（5,413 行）。** 它本质是单一枚举 `AppStringKey` 到 9 语文案表的穷举映射，拆分会割裂跨语言审校与线性 `ui_copy_audit.py` 扫描，显著提高漏译与漂移风险，却几乎不降低真实并发冲突。

### 已拆出模块

| 模块文件 | 行数 | 原来源 | 拥有内容与变更边界 |
| --- | ---: | --- | --- |
| `app/src/main/java/app/hermes/android/ColdStartCollisionPolicy.kt` | 160 | `MainActivity.kt`（原 L17086–L17243） | `SessionState.applyMergedDirectorySource`、`SessionState.hasLiveCheckpoint`、`SessionState.hasNonBlankAdmission`、`SessionState.liveReceiptIdentity`、`mergeColdStartCollisionPolicy`（零 Compose 依赖，原样搬迁；因 `MainActivity.kt` 仍跨文件调用，`SessionState.hasLiveCheckpoint` 与 `SessionState.liveReceiptIdentity` 调整为 `internal`） |
| `app/src/main/java/app/hermes/android/ParityRouteCatalog.kt` | 364 | `ParityWorkspaceRoutes.kt`（原 L77–L438） | `ParityRouteGroup`、`ParityRoute`、`ParityRouteCatalogEntry`、`PARITY_ROUTE_CATALOG`（纯声明与目录数据，零行为变更） |
| `app/src/main/java/app/hermes/android/ParityExternalActions.kt` | 127 | `ParityWorkspaceRoutes.kt`（原 L444–L559） | `safeLaunchActivityContract`、`isAllowedExternalBrowserUrl`、`launchExternalBrowserUrl`、`openExternalUrlWithCustomTabs`、`buildRedactedLogShareIntent`、`shareRedactedLogText`、`pollOpsActionUntilComplete`（顶层无状态函数，零行为变更；受限文档读取仍在原文件待后续拆分） |

## 拆分原则

1. **零机械按行拆分**：每个新文件必须对应一个清晰的数据所有权、状态机或页面路由，不新建 `MainActivityPart2.kt`、`RootHelpers.kt` 一类无语义碎片文件。
2. **小而清晰的 API**：模块对外暴露最小状态读取接口、不可变参数对象与显式动作回调；禁止把整棵 `SessionState` / `Activity` / 大量 `MutableState` 打包透传。
3. **行为与搬迁严格分离**：每次拆分提交只做结构搬迁与接口收口，不混入功能修复、文案修改或并发策略改动，便于逐批独立审查与安全回退。
4. **保持不变量不变**：`SessionState` 实例身份、`authGeneration`、`accessRevision`、`composerSlot`、`enableEdgeToEdge`、Predictive Back、`SelfAppControlGuard`、单一窗口 `GuidanceHost` 以及 `PhoneContextPrompt` + `MobileReadingPreset` 预览与首轮发送一致性在每一批搬迁后均须保持原样。

## `ParityWorkspaceRoutes.kt`（当前 4,534 行）目标边界

按现有顶层定义分组，优先拆分低耦合的纯函数与叶子路由（下列行号基线为构建 53 的 4,840 行）：

| 目标模块 | 现有位置（`ParityWorkspaceRoutes.kt`） | 拥有内容 | 对外最小 API |
| --- | --- | --- | --- |
| `ParityExternalActions.kt` | **已拆出外链/日志/轮询部分**（127 行）；待拆 L1202–L1232 受限文档读取 | 外链白名单与 Custom Tabs 启动、脱敏日志分享、轮询辅助、受限文档读取 | 顶层无状态函数（输入 URL/文本/Uri，返回结果或 `Boolean`） |
| `ParityLogRouting.kt` | L559–L633、L4714–L4840 | 日志本地过滤、日志关联任务定位、`ParityLogsViewerRoute` | 过滤/解析函数 + 单一路由 Composable |
| `ParityGatewayRouting.kt` | L634–L692、L2603–L2892 | 网关切换计划、活动连接解析、`ParityGatewayConnectionsRoute` | `GatewaySwitchPlan`、`resolveGatewaySwitchTarget`、路由 Composable |
| `ParityCommandCenter.kt` | L866–L1201、L1479–L1525 | `CommandCenterReadStateStore`、目标与动作路由、收件箱未读与分屏面板 | `CommandCenterReadStateStore`、`CommandCenterActionRoute`、分屏 Composable |
| `ParityLiveVoiceRoute.kt` | L796–L865、L2893–L3460 | 语音配置补丁、`LiveVoicePrefsStore`、发送前联网与停机判断、语音页面 | `LiveVoicePrefsStore`、检查函数、路由 Composable |
| `ParityGitReviewRoute.kt` | L3461–L3755 | 授权项目目录解析、Git 评审初始工作区、评审路由 | `resolveGitReviewInitialWorkspace`、路由 Composable |
| `ParityOpsRoutes.kt` | L3756–L4713 | `ParityTerminalRoute`、`ParityVaultAndConfigRoute`、`ParityMobileGrantsRoute`、`ParityThemeGalleryRoute`、`ParitySystemDiagnosticsRoute`（若单一路由超过 ~400 行再独立成文件，如诊断与密钥配置） | 各叶子路由 Composable，接收对应 client/store 与导航回调 |
| `ParityRouteCatalog.kt` | **已拆出**（364 行，原 L77–L438） | `ParityRouteGroup`、`ParityRoute`、`ParityRouteCatalogEntry`、`PARITY_ROUTE_CATALOG` | 纯声明与目录数据 |
| `ParityWorkspaceRoutes.kt`（保留薄宿主） | L1256–L1478、L1526–L2602 | RPC/Billing 构造辅助、`ParityRouteHost` 分发与看板/用量分屏入口、账户套餐页 | 仅负责路由注册与依赖注入分发 |

## `MainActivity.kt`（当前 17,084 行）目标边界

按现有分节与职责逐步剥离，保留 `MainActivity` 与薄 `Root` 编排层（下列行号基线为构建 53 的 17,102 行）：

| 目标模块 | 现有位置（`MainActivity.kt`） | 拥有内容 | 对外最小 API |
| --- | --- | --- | --- |
| `SessionPersistenceModels.kt` | L95–L798 | `KEY_*`、`SavedSession`、`PendingDraft`、编解码、列表并集、冷启动合并与草稿表读写 | 纯数据结构与序列化/合并函数（零 Compose 依赖） |
| `SessionModels.kt` | L803–L2623 | `SessionState`、`ChatState`、`LiveTurn`、`togglePartDetail`、`applyRunEnded` | 维持原有 `class` 与 `internal` 契约，后续按需拆出 `LiveTurn` |
| `MainActivity.kt`（宿主壳） | L2628–L3083 | `ComponentActivity` 生命周期、`enableEdgeToEdge`、Intent 接收入口与根组合挂载 | 仅处理系统宿主与入口装配 |
| `WorkspacePersistenceCoordinator.kt` | L3654–L3799 | `memorySavedSessions`、`persist`、`quarantineForkSession`、`loadDrafts`/`persistDraft`/`clearDraft*` | 持有 `prefs` 与目标回调的窄协调器 |
| `WorkspaceTurnCoordinator.kt` | L3800–L7113 | 登录锁定/切服、`refreshCapabilities`、会话驱逐、`commitTurn`、`finishNative`、`connectNative`、`observeDirectorySession`、`send`/`sendGroup`/`stop`/`retryLast` | 显式传入 `SessionState`、网关工厂与授权核查接口，按生命周期作用域管理协程（先拆纯判断函数，再拆协程动作） |
| `SessionNavigationCoordinator.kt` | L7114–L7606 | `newChat`、`openBotDraft`、`draftForGroup`、`selectGroup`、工作组会议、`switchTo`、`selectDirectorySession`、搜索命中打开 | 统一会话切换、权限校验与草稿槽隔离 API |
| `ColdStartRestoreCoordinator.kt` | L7607–L8049 | `restorePending`、`restoreOnce`、`retryHistory` | 可单独做单测的恢复状态机 |
| `ConversationReviewActions.kt` | L8560–L10479 | 阅读位置/模型重检/成果详情/成员审批/分支创建与比较/定期查询与 `hasPendingReview` | 按业务子域分组的动作接口（禁止把 `Root` 局部变量全部塞进构造器） |
| `RootWorkspaceShell.kt`（瘦身后的 `Root`） | L10481–L16944 | `WorkspaceShell`、侧栏、对话主屏、右抽屉、设置与 `GuidanceHost` 槽位挂载 | 仅做状态订阅与 UI 装配，将长内联 lambda 抽到对应子面板或控制器 |
| `ColdStartCollisionPolicy.kt` | **已拆出**（160 行，原 L17086–L17243） | `applyMergedDirectorySource`、`hasLiveCheckpoint`、`hasNonBlankAdmission`、`liveReceiptIdentity`、`mergeColdStartCollisionPolicy` | 纯扩展与策略函数（零 UI 依赖） |

## 增量迁移顺序

按「风险由低到高、收益可独立验证」分 5 个阶段推进，每阶段独立提交并通过单元与静态门禁：

1. **阶段 1（纯函数与数据层，零 Compose 风险）**：**已完成** `ColdStartCollisionPolicy.kt`、`ParityRouteCatalog.kt`、`ParityExternalActions.kt`（外链/日志/轮询部分）；**待拆** `SessionPersistenceModels.kt` 与 `ParityExternalActions.kt` 受限文档读取。
2. **阶段 2（独立状态存储与叶子路由）**：拆出 `ParityLogRouting.kt`、`ParityGatewayRouting.kt`、`ParityCommandCenter.kt`、`ParityLiveVoiceRoute.kt`、`ParityGitReviewRoute.kt`、`ParityOpsRoutes.kt`，使 `ParityWorkspaceRoutes.kt` 收敛为薄路由宿主。
3. **阶段 3（会话核心模型与持久化协调）**：拆出 `SessionModels.kt`（保持 `internal`/public 签名不变）与 `WorkspacePersistenceCoordinator.kt`。
4. **阶段 4（导航、恢复与轮次协调器）**：先拆 `ColdStartRestoreCoordinator.kt` 与 `SessionNavigationCoordinator.kt`，最后拆 `WorkspaceTurnCoordinator.kt`（严守 `authGeneration` 与 `composerSlot` 竞态隔离）。
5. **阶段 5（`Root` 组合层瘦身）**：抽离 `ConversationReviewActions.kt` 与超长内联面板槽位，使 `MainActivity.kt` 回归薄宿主入口。

## 每阶段验证门禁

- 结构搬迁提交前后分别核对：`:app:testDebugUnitTest`、`:app:ktlintCheck`（不改只读 `app/ktlint-baseline.sha256`）、`:app:lintDebug` 与 `python scripts/ui_copy_audit.py --check`（`FLAGGED=0`）。
- 涉及导航、草稿、冷启动、轮次或 `ParityRouteHost` 时，补跑对应 API 34 设备测试（如会话切换、搜索、设置与冷启动恢复套件）。
- 同步更新 `docs/feature-audit/facts/*.jsonl` 中发生文件搬迁的 `source` 符号引用（保持原有稳定行为 ID 不变）。
