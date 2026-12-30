# 模块边界与增量拆分蓝图（构建 53 之后）

本蓝图规划在构建 53（原 `c7a0971b`，现主线同树 `428fd852`）之后，对两处最大聚合文件做**按职责所有权（ownership-based）**的增量拆分。当前已合入 `main` 的实测行数：

- `app/src/main/java/app/hermes/android/MainActivity.kt`：**14,237 行**（本批自 14,633 行拆出 `ColdStartRestoreCoordinator.kt`，`-396` 行；`67e07233` 此前于 `8e7fc636` 后 `+1` 行至 14,633 行；`8e7fc636` 自 14,743 行拆出 `WorkspacePersistenceCoordinator.kt`，`-111` 行；`a5e22d61` 自 16,713 行拆出 `SessionModels.kt`，`-1,970` 行；`66cb7401` 自 17,288 行拆出 `SessionPersistenceModels.kt`，`-575` 行；此前构建 `53` 后已自 17,243 行拆出 `ColdStartCollisionPolicy.kt`）
- `app/src/main/java/app/hermes/android/ParityWorkspaceRoutes.kt`：**1,628 行**（`ae78034b` 自 2,676 行拆出 `ParityCommandCenter.kt`、`ParityLiveVoiceRoute.kt` 并将 `readDocumentBytesBounded` 迁入 `ParityExternalActions.kt`，`-1,048` 行；`05df8e57` 自 3,547 行拆出 `CoroutineResults.kt`、`ParityLogRouting.kt`、`ParityGatewayRouting.kt` 与 `ParityGitReviewRoute.kt`，`-871` 行；`eaa6f5ab` 自 4,599 行拆出 `ParityOpsRoutes.kt`，`-1,052` 行；此前已自 5,018 行拆出 `ParityRouteCatalog.kt` 与 `ParityExternalActions.kt`）

> **明确不拆 `AppStrings.kt`（5,506 行）。** 它本质是单一枚举 `AppStringKey` 到 9 语文案表的穷举映射，拆分会割裂跨语言审校与线性 `ui_copy_audit.py` 扫描，显著提高漏译与漂移风险，却几乎不降低真实并发冲突。

### 已拆出模块

| 模块文件 | 行数 | 提交与原来源 | 拥有内容与变更边界 |
| --- | ---: | --- | --- |
| `app/src/main/java/app/hermes/android/ColdStartCollisionPolicy.kt` | 160 | 构建 `53` 后；`MainActivity.kt` 末尾冷启动冲突策略扩展与合并函数 | `SessionState.applyMergedDirectorySource`、`SessionState.hasLiveCheckpoint`、`SessionState.hasNonBlankAdmission`、`SessionState.liveReceiptIdentity`、`mergeColdStartCollisionPolicy`（零 Compose 依赖；`hasLiveCheckpoint` 与 `liveReceiptIdentity` 调整为 `internal`） |
| `app/src/main/java/app/hermes/android/SessionPersistenceModels.kt` | 580 | `66cb7401`；`MainActivity.kt`（`17,288 → 16,713`，`-575`） | `KEY_CURRENT`、`KEY_DRAFT`、`SavedSession`、`encodeSavedSession`、`decodeSavedSession`、`PendingDraft`、`encodeDraft`/`decodeDraft`、`encodeDraftTable`/`decodeDraftTable`、草稿槽位增删/检查、`unionSessionLists`、`mergeColdStartupSavedSession`、`persistPlan`、`writeDraftBlocking`、`clearDraftBlocking`（纯数据与序列化/合并函数，零 Compose 依赖） |
| `app/src/main/java/app/hermes/android/ParityRouteCatalog.kt` | 364 | 构建 `53` 后；`ParityWorkspaceRoutes.kt` 顶层路由声明与目录常量 | `ParityRouteGroup`、`ParityRoute`、`ParityRouteCatalogEntry`、`PARITY_ROUTE_CATALOG`（纯声明与目录数据，零行为变更） |
| `app/src/main/java/app/hermes/android/ParityExternalActions.kt` | 141 | 构建 `53` 后；`eaa6f5ab` 迁出 `pollOpsActionUntilComplete`（`127 → 108`）；`ae78034b` 迁入 `readDocumentBytesBounded`（`108 → 141`，`+33`） | `safeLaunchActivityContract`、`isAllowedExternalBrowserUrl`、`launchExternalBrowserUrl`、`openExternalUrlWithCustomTabs`、`buildRedactedLogShareIntent`、`shareRedactedLogText`、`readDocumentBytesBounded`（顶层无状态函数，零行为变更） |
| `app/src/main/java/app/hermes/android/ParityOpsRoutes.kt` | 1,093 | `eaa6f5ab`；`ParityWorkspaceRoutes.kt`（`4,599 → 3,547`，`-1,052`）+ `ParityExternalActions.kt`（`127 → 108`，`-19`） | `MAX_BACKUP_IMPORT_BYTES`、`resolveEnrolledMobileGrantSubject`、`pollOpsActionUntilComplete`、`ParityTerminalRoute`、`ParityVaultAndConfigRoute`、`ParityMobileGrantsRoute`、`ParityThemeGalleryRoute`、`ParitySystemDiagnosticsRoute`（已同步 `docs/feature-audit/facts/` 11 份文件引用） |
| `app/src/main/java/app/hermes/android/CoroutineResults.kt` | 12 | `05df8e57`；`ParityWorkspaceRoutes.kt`（中性非 UI 协变取消工具） | `cancellableRunCatching`（零 UI/Compose 依赖，供路由与语音握手复用） |
| `app/src/main/java/app/hermes/android/ParityLogRouting.kt` | 219 | `05df8e57`；`ParityWorkspaceRoutes.kt` | `filterLogEntriesLocally`、`LogTaskRefTarget`、`resolveLogTaskReference`、`ParityLogsViewerRoute`（已同步 `docs/feature-audit/facts/` 引用） |
| `app/src/main/java/app/hermes/android/ParityGatewayRouting.kt` | 376 | `05df8e57`；`ParityWorkspaceRoutes.kt` | `GatewaySwitchPlan`、`resolveGatewaySwitchTarget`、`resolveActiveGatewayConnectionId`、`resolveGatewaySwitchUnauthNotice`、`resolveGatewayFallbackNotice`、`ParityGatewayConnectionsRoute`（已同步 `docs/feature-audit/facts/` 引用） |
| `app/src/main/java/app/hermes/android/ParityGitReviewRoute.kt` | 302 | `05df8e57`；`ParityWorkspaceRoutes.kt` | `GitReviewInitialWorkspace`、`resolveAuthorizedProjectFolders`、`resolveGitReviewInitialWorkspace`、`ParityGitReviewRoute`（已同步 `docs/feature-audit/facts/` 引用） |
| `app/src/main/java/app/hermes/android/ParityCommandCenter.kt` | 268 | `ae78034b`；`ParityWorkspaceRoutes.kt` | `CommandCenterReadStateStore`、`CommandCenterServerTarget`、`dispatchCommandCenterLoaderRpc`、`syncCommandCenterScheduledRead`、`CommandCenterActionRoute`、`resolveCommandCenterActionTarget`、`loadAndAggregateCommandCenter`（已同步 `docs/feature-audit/facts/` 引用） |
| `app/src/main/java/app/hermes/android/ParityLiveVoiceRoute.kt` | 768 | `ae78034b`；`ParityWorkspaceRoutes.kt` | `buildVoiceConfigPatch`、`PersistedLiveVoicePrefs`、`LiveVoicePrefsStore`、`collectChainedVoiceReplyFromEvents`、`executeChainedVoiceTurn`、`checkLiveVoicePreSendNetwork`、`shouldTearDownLiveVoiceOnStop`、`findActivityOrNull`、`ParityLiveVoiceRoute`（`internal`，已同步 `docs/feature-audit/facts/` 引用） |
| `app/src/main/java/app/hermes/android/SessionModels.kt` | 1,983 | `a5e22d61`；`MainActivity.kt`（`16,713 → 14,743`，`-1,970`） | `SessionState`、`ChatState`、`LiveTurn`、`togglePartDetail`（`internal`）、`applyRunEnded`、`STOPPED_LABEL`、`INTERRUPTED_LABEL`（已同步 `docs/feature-audit/facts/` 8 份文件引用） |
| `app/src/main/java/app/hermes/android/WorkspacePersistenceCoordinator.kt` | 166 | `8e7fc636`；`MainActivity.kt`（`14,743 → 14,632`，`-111`） | `WorkspacePersistenceCoordinator`（`memorySavedSessions`、`persist`、`quarantineForkSession`、`loadDrafts`、`persistDraft`、`clearDraft`、`clearDraftIfText`；零 Compose/`ChatState`/`Activity` 依赖，已同步 `docs/feature-audit/facts/` 2 份文件 5 处引用） |
| `app/src/main/java/app/hermes/android/ColdStartRestoreCoordinator.kt` | 541 | 本批；`MainActivity.kt`（`14,633 → 14,237`，`-396`） | `restoreSucceeded`、`runRestoreAttempts`、`ColdStartRestoreCoordinator`（`restorePending`、`restoreOnce` 含嵌套 `restoreDestination`、`retryHistory`；零 Compose/`Activity`/`ChatState`/`HostedGroups`/`SprintWorkspaceController` 依赖，已同步 `docs/feature-audit/facts/` 3 份文件 15 处 `#retryHistory` 引用） |

## 拆分原则

1. **零机械按行拆分**：每个新文件对应清晰的数据所有权、状态机或页面路由，不新建无语义碎片文件。
2. **小而清晰的 API**：模块对外暴露最小状态读取接口、不可变参数对象与显式动作回调；禁止把整棵 `SessionState` / `Activity` / 大量 `MutableState` 打包透传。
3. **行为与搬迁严格分离**：每次拆分提交只做结构搬迁与接口收口，不混入功能修复、文案修改或并发策略改动。
4. **保持不变量不变**：`SessionState` 实例身份、`authGeneration`、`accessRevision`、`composerSlot`、`enableEdgeToEdge`、Predictive Back、`SelfAppControlGuard`、单一窗口 `GuidanceHost` 及 `PhoneContextPrompt` + `MobileReadingPreset` 预览与首轮发送一致性在每批搬迁后须保持原样。

## `ParityWorkspaceRoutes.kt`（当前 1,628 行，阶段 1/2 已完成）

阶段 1/2 目标模块已全部迁出；剩余薄宿主仅保留 `canReadTaskTemplate`、`importThemePackFromBytes`、`ArtifactOpenAction`、`resolveArtifactOpenAction`、`deriveSessionLiveMetrics`、`createClipboardClip`、`verifyMessagingChannelsWrite`、`countRoutinesInboxUnread`、`combineRoutinesInboxSnapshots`、`buildGatewayRpcCaller`、`buildBillingStepUpCaller`、`ParityKanbanSplitPane`、`ParityAnalyticsSplitPane`、`ParityRoutinesInboxSplitPane`、`ParityRouteHost`、`ParityOriginNoticeScreen` 与 `ParityAccountPlanRoute`。

## `MainActivity.kt`（当前 14,237 行）剩余目标边界

| 目标模块 | 现有位置（以符号定位） | 拥有内容 | 对外最小 API |
| --- | --- | --- | --- |
| `MainActivity.kt`（宿主壳） | `MainActivity`（`onCreate`、`onUserInteraction`、`enableEdgeToEdge` 与 Intent 接收入口） | `ComponentActivity` 生命周期、系统边距、Intent 接收与根组合挂载 | 仅处理系统宿主与入口装配 |
| `WorkspaceTurnCoordinator.kt` | `Root` 内 `lockWorkspace`、`refreshCapabilities`、`commitTurn`、`finishNative`、`connectNative`、`observeDirectorySession`、`sendGroup`、`send`、`stop`、`retryLast` | 登录锁定/切服、能力刷新、回合提交/收尾、原生流观察与发送/停止/重试 | 显式传入 `SessionState`、网关工厂与授权核查接口，按生命周期管理协程 |
| `SessionNavigationCoordinator.kt` | `Root` 内 `newChat`、`openBotDraft`、`draftForGroup`、`selectGroup`、`switchTo`、`selectDirectorySession` | 新建会话、Bot/群组草稿切换、会话选择与权限校验 | 统一会话切换、权限校验与草稿槽隔离 API |
| `ConversationReviewActions.kt` | `Root` 内 `hasPendingReview` 及相关审批/审阅/分支/阅读位置动作闭包 | 待审阅状态汇总、成员审批、分支创建比较、成果详情与定期查询 | 按业务子域分组的动作接口 |
| `RootWorkspaceShell.kt`（瘦身后的 `Root`） | `Root` 内 `GuidanceHost` 挂载与 `WorkspaceShell` 装配 | 侧栏、对话主屏、右抽屉、设置与 `GuidanceHost` 槽位挂载 | 仅做状态订阅与 UI 装配 |

## 增量迁移顺序

1. **阶段 1（纯函数与数据层，零 Compose 风险）**：**已完成** `ColdStartCollisionPolicy.kt`、`SessionPersistenceModels.kt`（`66cb7401`）、`ParityRouteCatalog.kt` 与 `ParityExternalActions.kt`（`141` 行，含 `ae78034b` 迁入的 `readDocumentBytesBounded`）。
2. **阶段 2（独立状态存储与叶子路由）**：**已完成** `ParityOpsRoutes.kt`（`eaa6f5ab`）、`CoroutineResults.kt`、`ParityLogRouting.kt`、`ParityGatewayRouting.kt`、`ParityGitReviewRoute.kt`（`05df8e57`）、`ParityCommandCenter.kt` 与 `ParityLiveVoiceRoute.kt`（`ae78034b`）。
3. **阶段 3（会话核心模型与持久化协调）**：**已完成** `SessionModels.kt`（`a5e22d61`）与 `WorkspacePersistenceCoordinator.kt`（`8e7fc636`）。
4. **阶段 4（导航、恢复与轮次协调器）**：**已拆出** `ColdStartRestoreCoordinator.kt`；继续拆 `SessionNavigationCoordinator.kt`，最后拆 `WorkspaceTurnCoordinator.kt`（严守 `authGeneration` 与 `composerSlot` 竞态隔离）。
5. **阶段 5（`Root` 组合层瘦身）**：抽离 `ConversationReviewActions.kt` 与超长内联面板槽位，使 `MainActivity.kt` 回归薄宿主入口。

## 每阶段验证门禁

- 结构搬迁提交前后核对：`:app:testDebugUnitTest`、`:app:ktlintCheck`（不改只读 `app/ktlint-baseline.sha256`）、`:app:lintDebug` 与 `python scripts/ui_copy_audit.py --check`（`FLAGGED=0`）。
- 涉及导航、草稿、冷启动、轮次或 `ParityRouteHost` 时，补跑对应 API 34 设备测试。
- 同步更新 `docs/feature-audit/facts/*.jsonl` 中发生文件搬迁的 `source` 符号引用（保持原有稳定行为 ID 不变）。
