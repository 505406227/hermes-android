# 模块边界与增量拆分蓝图

按问题查找 [应用源码](../../app/src/main/java/app/hermes/android/)、[单元测试](../../app/src/test/java/app/hermes/android/)和[设备测试](../../app/src/androidTest/java/app/hermes/android/)。表中省略 `.kt`。

## 已拆出模块

| 问题 | 先看哪里 | 相关测试 |
| --- | --- | --- |
| 切换 Bot 或群组后草稿错位 | `SessionNavigationCoordinator` 选择目标并恢复阅读位置。`DirectorySessionRouter` 区分会话别名、分支、归档和可写范围 | `SessionNavigationCoordinatorTest`、`SessionIdentityIsolationTest`、`WorkspaceNavigationDeviceTest` |
| 重开后会话或草稿丢失 | `ColdStartRestoreCoordinator.restoreOnce` 通过 `ChatStateColdStartAdapter` 恢复工作区。`restorePending` 处理未结束的发送，`ColdStartCollisionPolicy` 处理记录冲突 | `ColdStartUpgradeDeviceTest`、`StartupBadPrefRecoveryDeviceTest` |
| 保存失败或记录互相覆盖 | `WorkspacePersistenceCoordinator` 写入索引和发送草稿，`SessionPersistenceModels` 负责编解码与合并。`ComposerDraftStore` 保存编辑框和待发队列 | `WorkspacePersistenceAndRollbackTest`、`RecoveryBoundaryTest`、`WorkspaceDraftDeviceTest` |
| 旧历史覆盖新消息，或任务状态异常 | `SessionHistoryLoader` 加载历史，`SessionObservationCoordinator` 核对活动和回执。`SessionModels` 维护 `ChatState`、`SessionState`、`LiveTurn` 和回合结束处理 | `PassiveObservationContractTest`、`NativeTurnTest` |
| 重新登录后会话仍不可读 | `SessionOrganization` 的 `PersonalSessionAccess.awaitingRecovery` 判断待核范围。手动复核时，`SessionAccessRecheck` 中的 `recheckConversations` 调用 `SessionHistoryLoader.restoreChecked`，再回调 `verifiedPhysical` 逐个确认物理会话 | `SessionAccessRecheckTest` |
| 修改会话模型或回退后重发 | `SprintWorkspaceController` 持有 `SessionWriteCoordinator`，后者按账号、Bot 和物理会话串行处理写入及恢复 | `RewindAuthorityTest`、`RewindReplyTest` |
| 管理页面缺少入口或跳转错误 | `ParityRouteCatalog` 定义入口，`ParityExternalActions` 处理外部跳转。从 `ParityRouteHost` 追踪页面分发 | `ParityWiringTest`、`ParityRouteHandlersTest`、`ParityModulesDeviceTest` |

连接和日志看 `ParityGatewayRouting`、`ParityLogRouting`，Git 审查和指挥中心看 `ParityGitReviewRoute`、`ParityCommandCenter`，语音和运维看 `ParityLiveVoiceRoute`、`ParityOpsRoutes`。

## 仍在宿主的职责

- `MainActivity.kt` 处理生命周期、系统边距和 Intent。`Root` 已把会话选择交给导航协调器，仍负责服务器切换、能力刷新、消息收发、停止与重试、部分审批及分支操作，并装配 `GuidanceHost` 和 `WorkspaceShell`。追踪一轮对话可从 `send`、`connectNative`、`finishNative` 入手。
- `ParityWorkspaceRoutes.kt` 保留 `ParityRouteHost`、分栏页面、账号与套餐、定时任务收件箱的衔接逻辑。

## 拆分原则

以能独立修改和验证的职责为界。用最小读取接口、不可变参数和动作回调，禁止把 `Activity`、整个 `SessionState` 或大量 `MutableState` 打包透传。结构迁移和行为修复分开提交。Android XML 资源（`values/` 英文默认、`values-b+zh+Hans/` 简体中文、`values-en/`、`values-ar/`、`values-{ja,ko,de,fr,es,pt-rBR}/`）是应用翻译的唯一来源；业务只传文案 ID 和参数，后台通知等非界面场景通过 `forHermesLocale` 按指定语言解析资源。改文案时用 `AppLocaleTest` 和 `scripts/ui_copy_audit.py --check` 核对 XML 资源与跨语言回退。

### 共享状态

- 异步结果返回时仍要核对 `SessionState` 实例、登录代次 `authGeneration` 和授权版本 `accessRevision`。切换账号、服务器或撤权后，旧请求不能覆盖新状态。
- `CoroutineResults` 中的 `cancellableRunCatching` 向上抛出 `CancellationException`，其余异常才返回失败结果。
- `composerSlot` 标识草稿归属。同一编辑器可有多份回执，`SavedSessionIndex` 按提交和受理记录区分，不能只保留最新一份。
- 读取权限暂时无法核实时，先隐藏对应内容并保留本地资料。单独恢复读取权限时，旧队列保持暂停。`NativeTurn` 恢复时核对回执和事件。结果不明的消息不得自动重发，已停止的任务不得自动续做。
- 窗口装配保留 `enableEdgeToEdge`、预测性返回、单一 `GuidanceHost` 和 `SelfAppControlGuard`。改消息排版、输入、设备信息或手机动作时，核对 `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt`，用 `MobileReadingGuideTest` 验证预览和首轮发送一致。

## 增量迁移顺序

后续先从 `Root` 分离回合编排，再迁出审批、分支动作和内联面板，最终让 `Root` 只订阅状态、装配界面。每次先确认谁写入状态、谁处理取消和迟到的结果，再迁移全部调用方并移除旧实现。

同步更新[事实记录](../feature-audit/README.md)中的源码引用，保留行为编号。运行 `python -B -X utf8 scripts/feature_audit/matrix_facts.py` 检查记录。

## 每阶段验证门禁

- 结构调整前后核对 `:app:testDebugUnitTest`、`:app:ktlintCheck`、`:app:reviewKtlintBaseline`、`:app:lintDebug` 和 `python -B scripts/ui_copy_audit.py --check`。文案检查应为 `FLAGGED=0`，保持 `app/ktlint-baseline.sha256` 只读。
- 涉及导航、草稿、冷启动、回合或路由时，在 Android 14（API 34）复测受影响的入口和恢复路径。例如带草稿切换 Bot，离线重开后再联网，核对接收方、文字、附件、阅读位置和实际发送次数。
- 按[真实任务验收模板](../mobile-task-acceptance.md)从用户的一句话核对到设备终态，记录回读和用户额外操作。目标明确且授权充分时以零次为目标。[覆盖矩阵](../feature-coverage.md)分层记录验证结果和缺口，原始范围和发布要求见其[核心规则与盲审隔离](../feature-coverage.md#核心规则与盲审隔离)与[协作约定](../../AGENTS.md)。
