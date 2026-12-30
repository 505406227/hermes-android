# Hermes Android 用户任务与业务边界

本页回答三件事。用户想完成什么，哪一份数据会被谁改变，现有客户端能走到哪一步。按任务编号跟踪新版入口，编号不随页面改名或合并而变。后续将入口与验收证据逐项关联到编号，保留一个按钮承载的所有动作。入口描述记录调查时的实现，允许重新设计。

调查以公开主线 `04fa925e` 为业务基线，复核整合 `50ad32f` 的工作树，Android 14 起。协议、版本及逐项进度继续维护在[全量覆盖矩阵](feature-coverage.md)，原始范围见[全量能力对齐任务书](desktop-feature-parity.md)。矩阵 A–X 与本页按组关联。正文引用的测试是复验入口，历史基线观察与 `2026-12-30`（`d25abef3`）阶段增量单列在文末。历史版本、合成数据和服务端单独通过的结果各有自己的边界。

## 阅读方法与归属

- 代码符号均可在[应用源码](../app/src/main/java/app/hermes/android/)搜索。同名文件省略 `.kt`。末列列出代表性[单元测试](../app/src/test/java/app/hermes/android/)或[设备测试](../app/src/androidTest/java/app/hermes/android/)，保留类名。「可达」表示有生产调用链，「条件」表示依赖权限、数据或服务，「待核」表示关键行为仍缺运行证据，「断点」表示至少一个动作在调用链中丢失、错绑或未接入。状态以该行最需核查的差异为准，不表示整组验收结果。
- **执行位置**　「手机」含本地界面、存储与系统桥，「系统」指另交 Android 或已安装服务，「实例」指选中的 Hermes，远端连接在远端执行，手机连接经本机实例执行，须逐分支查服务是否可用。「机内」专指本机 Hermes 进程，「外部」含模型供应商、网站、云服务或其他第三方，「中继」指另行部署的提醒服务。表中列出可能参与本组的执行方，分支是否实际发出请求要另验。
- **实例与身份**　部署在手机、远端自托管或云端。连接地址、传输、Dashboard 身份、Nous 套餐、模型凭据、Bot 档案和手机配对分别生效。切换服务器或账户后重新审查授权，旧请求、旧通知、未发送内容不得归入新账户。
- **对象与操作**　对话以账户、服务器、Bot 和会话标识定位，群聊另带房间，项目另有关联范围。新会话在取得服务端标识前使用本地草稿槽。命令、文件、定时任务、结果和审批还要保留各自原始所有者与版本。查看、选为当前、把内容加入草稿、发出请求、完成执行和收到回执要分别验收。
- **状态与恢复**　检查首次空状态、缓存先显、在途请求复用、离线重开、慢响应、未确认发送、进程重建、切换身份、权限被拒或撤销。保留草稿、附件和阅读锚点。恢复授权不得补发旧动作。高影响操作需要展示目标、范围和后果，并取得覆盖本次操作的授权。
- **入口盘点**　`MobileNavigation` 有 9 个 `HomePage` 和 3 个 `HomeTab`，`HermesWorkspace` 有 4 类工作区。`ParityWorkspaceRoutes` 的 31 种 `ParityRoute` 均有目录项和分派分支，`ParityRootOverlays` 另有 9 种 `ParityChatOverlay`。下文称 `ParitySettingsHubScreen` 中的目录为「工具目录」，代码名精确指向目录项。Manifest、通知、部件、外部链接和后台服务另查。数量仅用来查漏，不能证明点击后的业务效果。

## 连接、身份、首次使用与套餐（A、B、X）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| AC01 | 条件 | 手机、实例、外部 | 首启或切换服务器时选本机、远端，输入地址，发现登录方式，取消或重试 | `ConnectionHeader`、`NousLoginScreen` → `HermesLoginProtocol.fetchAuthProviders`。按站点提供的方式走浏览器回调或密码登录。核对取消、回到应用、站点不支持和会话失效。 | `NousBrowserLoginTest`、`LoginTabsDeviceTest` |
| AC02 | 可达 | 手机、实例 | 服务器列表新增、改名、长按管理、登录次要服务器、切换、退出或移除 | `ServerSwitcher`、`ServerManagement` → `DashboardSessions`。`Wave2WorkspaceController` 刷新各自健康状态与云主机。切换、忘记凭据、移除站点与退出当前账户的范围各异。 | `SavedServerSwitchTest`、`ServerDiscoveryReadsTest` |
| AC03 | 条件 | 手机、机内、外部 | 在手机启动 Hermes，配置模型服务、发现模型、账号登录、重新连接、停机或移除配置 | `PhoneGatewaySheet`、`PhoneAccountLogin` → `PhoneGateway` → 独立进程 `gateway/GatewayService`、`RuntimeWorker`、`ProviderVault`。更换或停止会中断任务。清除所选服务配置与密钥保留会话。区分运行 Hermes 的设备与实际推理地点。 | `EmbeddedGatewayDeviceTest`、`PhoneAccountDeviceTest` |
| AC04 | 待核 | 手机、实例 | 工具目录 `GatewayConnections` 管理地址、测试、主服务器、最近使用和启动策略 | `GatewayConnectionScreen` → `ParityGatewayConnectionsRoute` → `GatewayConnectionClient`。远程切换分支登记地址并调用 `DashboardSessions.switchTo`，失效时需完成该站登录。**待核** 注册表策略是否真的影响 Android 冷启动，`resolveStartupTarget` 未见生产调用。 | `GatewayConnectionTest` |
| AC05 | 断点 | 手机、实例、外部 | 同页配置、移除 SSH 隧道，发起或解除 Gateway OAuth | `saveSshConfig`、`connectSshTunnel`、`startOAuth`、`revokeOAuth`。**断点** SSH 成功分支只改当前连接标签与提示，未见转接当前聊天通道。OAuth 打开外部授权页，`completeOAuth`、`getOAuthStatus` 未见客户端调用，需核实服务回调及重新进入的状态。 | `GatewayConnectionTest`、`ParityRouteHandlersTest` |
| AC06 | 断点 | 手机、实例、外部 | 设置查看云主机，工具目录刷新、唤醒、连接云端 Agent | `CloudMachinesPanel`、`MultiServerAndCloudClient`。**断点** `HostedCloudSection` 发起连接，`connectCloudAgent` 的成功返回值未用于切换当前实例。分别验证账号、云实例、最终聊天服务器。 | `ServerDiscoveryProtocolTest`、`GatewayConnectionTest` |
| AC07 | 断点 | 手机、实例、外部 | 工具目录 `AccountPlan` 查身份、免费额度、订阅、消耗、限额与恢复时间，打开官方 Portal | `AccountPlanScreen` → `AccountBillingClient`。身份、订阅、用量、免费状态分别请求。**断点** 本页登录动作交给切换服务器，重新连接只重查概览。失败时需辨别默认空对象与有效余额。 | `AccountBillingTest` |
| AC08 | 条件 | 手机、实例、外部 | 预览变更套餐、升级或计划变更、恢复订阅、单次充值、设置自动充值与额度续用 | `ParityAccountPlanRoute` → `previewSubscriptionChange`、`upgradeSubscription`、`startTopUpCharge`、`pollChargeStatus` 等。核对额外验证、幂等、拒绝及外部支付回执。免费入口调用 `provisionFreeTier`，`submitFreeTierChallenge` 等只有客户端方法证据。 | `AccountBillingTest` |
| AC09 | 断点 | 手机、实例 | 首次向导、跳过、重看、场景提示与版本介绍 | `OnboardingReplay`、`OnboardingStore`、`OnboardingRpcClient`、`FeatureDiscoveryOverlay`、`ChatGuidance`。登录后双页设置分连接与模型、Bot 与外观，另查 `InteractiveChatTour` 与 `ProgressiveChatTips`。**断点** 向导改名只更新引导记录，各种授权项同去 `MobileGrants`，本机连接按钮去 `AccountPlan`。创建 Bot 和申请具体权限须另验。 | `OnboardingTest`、`DesignIntegrationDeviceTest` |

## 模型、提供商与推理（C、D、T）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| MD01 | 条件 | 手机、实例、外部 | 工具目录 `Providers` 选服务与区域，校验凭据，保存、验证、激活或删除端点 | `ProviderCatalog`、`CatalogSetupDialog`、`CustomEndpointEditorDialog` → `ProviderManagementClient`。按当前档案区分 API Key、兼容接口、Azure 部署与版本、Vertex 项目与地区、Bedrock 区域等。预设目录、可用账户、实际模型列表和真实推理分开查。 | `ProviderManagementTest` |
| MD02 | 条件 | 手机、系统、实例、外部 | 同页授权、设备码或浏览器返回、提交授权码、取消轮询、切换或移除账户与密钥池条目 | `OAuthSessionDialog`、`pollOAuthSession`、`listOAuthAccounts`、`addCredentialPoolEntry`、`removeCredentialPoolEntry`。核对失效、撤销、凭据轮换与更换档案后的作用范围。 | `ProviderManagementTest` |
| MD03 | 断点 | 手机、实例 | 创建或编辑 Bot 默认模型，在首轮和已有会话选择提供商、模型、推理强度与审批 | `BotCreationModel`、`ProfileSettingsEditor`、`FirstTurnChoices`、`SessionChoiceBar`、`SessionChoiceReviews`。按目录、权限、运行状态和可选强度显示，核对提交回执及回读。**断点** `ModelCatalogPickerSheet` 有收藏回调，创建与编辑调用方未传入，不能据此认定收藏可用。 | `FirstTurnReasoningTest`、`SessionChoiceDeviceTest`、`ModelCatalogDeviceTest` |
| MD04 | 条件 | 手机、实例、外部 | 选择时搜索、刷新目录、查询服务商额度和上下文用量 | `ModelCatalogWatch`、`PickerQuotaButton`、`ProviderQuota`、`ContextBreakdown`。区分令牌窗口、推理计费、供应商限额与 Nous 余额。检查部分不可用、过期读及用户主动刷新。 | `ModelCatalogRefreshTest`、`PickerQuotaRefreshTest`、`ProviderQuotaTest` |
| MD05 | 断点 | 手机、实例 | 工具目录 `ModelAdvanced` 查看主模型，配置回退顺序、重置间隔及每模型快速和推理偏好 | `ModelAdvancedSettingsScreen` → `saveFallbackConfig` 与账户内 `ModelPreferencesStore`。**断点** 偏好可写、列出和清除，`restoreForModel` 未见生产调用。切回模型时需核实请求参数。 | `ModelAdvancedTest` |
| MD06 | 可达 | 手机、实例 | 同页按辅助任务设置模型、全局参数与重置，指定委派后端、模型映射、档案路由及 MoA 预设 | `ModelAdvancedClient.setAuxiliaryModel`、`saveAuxiliaryGlobalConfig`、`saveDelegationModelMap`、`saveDelegationProfileRoutes`、`saveMoaConfig`。观察实际标题、压缩、辅助任务与子代理路由，配置保存和本轮生效各验。 | `ModelAdvancedTest` |
| MD07 | 条件 | 手机、实例、外部 | 工具目录 `LocalModels` 查硬件与目录，安装运行时、搜索仓库、下载或侧载，暂停恢复、激活卸载、启停或删除 | `LocalModelsScreen` → `LocalModelsClient`，按连接 origin 访问模型管理端点和作业。区分被管理主机与手机本地 Hermes，核实能力、存储、模型文件与真实推理。 | `LocalModelsTest` |

## Bot、群聊、并行工作与项目（I、J、K）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| AG01 | 可达 | 手机、实例 | 消息页新建 Bot，设置标识、称呼、职责和模型，确认后打开对话 | `BotCreateScreen` → `BotCreation`、`BotProfileStore`。核实重名、部分创建、创建成功但名单未刷新、模型待确认。新私聊经 `openBotDraft` 核验登录、授权代次及 `canStartChat`。 | `BotProfileFreshnessTest`、`BotProfileDraftDeviceTest` |
| AG02 | 可达 | 手机、实例 | 设置管理其他 Bot，编辑称呼、描述、自动生成描述、SOUL、模型，隐藏、排序、配色、改名、删除 | `BotManagementScreen`、`AgentLifecycleEditorScreen` → `BotProfileClient`、`AgentDistributionClient`。称呼与档案标识分别保存，UI 元数据有修订号。核对默认档案保护、未保存编辑、当前对话及授权失效。 | `BotProfileDraftDeviceTest`、`AgentDistributionTest` |
| AG03 | 断点 | 手机、实例 | 长按聊天头像或管理列表的 Bot，查状态、新聊、打开模型、任务、记忆、能力、统计、分发或设置 | `AgentQuickPanelSheet`、`resolveBotManagementCallbacks`。**断点** 管理页状态只取隐藏或空闲，聊天页只看当前回复。`MainActivity` 的模型、记忆、插件、统计快捷回调忽略所选档案，工具页使用当前 `parityBot`。选 B 管理时保持 A 正在聊天是必要复验场景。 | `AgentAndSubagentWiringTest`、`ParityWiringTest` |
| AG04 | 条件 | 手机、系统、实例 | 选单个 Bot 的静态头像、GIF、动态 WebP 或轮播，配置播放条件与恢复默认 | `ProfileSettingsAvatar`、`BotAvatarBook`、`AvatarSettings`。区分服务端头像、本地素材与显示偏好。验证更换、移除、播放阶段和跨账户隔离。 | `AvatarSettingsTest`、`AvatarDeviceTest` |
| AG05 | 断点 | 手机、系统、实例 | 管理 Bot 导出选定档案或分发包，检查内容、保存归档，按目标名导入并校验 | `AgentDistributionScreen` → `downloadProfileArchive`、`exportDistributionBundle`、`importAndVerifyProfile`。过滤密钥，个人记忆与画像须明确选择。导入表单接受服务端归档路径及可选 YAML 预检。**断点** 本地文件导入、强制归档预检及实际推理未由此路径证明，`inspectTarGzForImport` 未见生产调用。 | `AgentDistributionTest` |
| AG06 | 条件 | 手机、实例 | 新建群、复用群模板，从私聊邀请成员或接受工作组提案，准备分工、材料和首条消息 | `NewGroupScreen`、`HostedGroupInvite`、`WorkgroupMaterials`、`WorkgroupDraftStore` → `HostedGroups.deliver`。区分本地筹备、服务端建群、消息确认。可复用角色配置与本次项目材料分开。失败重开核对已创建房间和待发送意图。 | `GroupMessageDeliveryTest`、`WorkgroupReplyRecoveryDeviceTest` |
| AG07 | 条件 | 手机、实例 | 群内 @ 成员、引用跟进、查看发言者、分工、接力、工具与结果，长按附件，继续讨论 | `BotMentionOverlay`、`HostedGroupTimeline`、`GroupFollowUp`、`GroupActionCards`、`continueGroupDiscussionRoom`。按房间、事件、线程和成员权限取数，核对中断重放、重复投递与来源跳转。 | `GroupRepliesTest`、`GroupReplyDeviceTest` |
| AG08 | 条件 | 手机、实例 | 群成员和群管理修改成员、目标、共享笔记、路由方式、负责人，改名、停群、解散，关联或撤销其他服务器成员 | `HostedGroupMembersSheet`、`HostedGroupContextSheet`、`HostedGroupManageDialog` → `HostedGroupProtocol`。按群主与服务器声明能力开放，跨服另验对端登录、配对及撤回。外部更新后防止旧草稿覆盖成员或上下文。 | `GroupMessageDeliveryTest`、`GroupResultNoticeTest` |
| AG09 | 条件 | 手机、实例 | 从历史消息创建分支、切换分支、比较原回答与多个方案、重试某一路、回到来源 | `MessageBranchAction`、`ParallelDirectFork`、`BranchSwitcher`、`HermesWorkspace.Plans` → `ParallelStore`、`ParallelBranches`。保留来源会话、行号和分叉快照，分支成功与问题已发送分别核实。 | `RewindCandidatesTest`、`RewindReplyTest`、`ReplyContinuityDeviceTest` |
| AG10 | 断点 | 手机、实例 | 让两个 Bot 对同一材料独立评审，再对照结论 | **断点** 两版生产源码中 `IndependentReviewDialog` 均只见声明。`prepareReviewSession`、`WorkgroupDraftStore.reviews` 与比较读取逻辑存在，未找到从可用入口发起该流程的调用。分支对比不能证明独立评审。 | 补验从材料选择到两个独立目标和结果归档 |
| PJ01 | 可达 | 手机、实例 | 项目入口切换归属、搜索、从目录建项目、修改资料或目录、归档与恢复 | `MobileProjectsScreen` → `ProjectEditor`、`ProjectChange`。区分发现的目录和已保存项目。写后重新核对目标和版本，未确认状态允许重新检查。 | `ProjectSharingTest` |
| PJ02 | 条件 | 手机、实例 | 在项目中开私聊、整理已有会话归属、查看目录及文件、变更项目共享成员 | `ProjectOrganizer`、`ProjectSessionCreation`、`ProjectFilePane`、`ProjectSharingSection`。整理限制同一 Bot 私聊，共享保存替换完整名单，目录可见范围随之变化。首发失败保留原稿。 | `ProjectSharingTest`、`WorkspaceFileTest` |
| PJ03 | 可达 | 手机、实例 | 在阶段群记录决定、行动与验收条件，从多个阶段生成交接单并加入下次会议材料 | `ProjectDecisionEditor`、`WorkgroupDraftStore` → `ProjectHandoffPicker`、`WorkgroupMaterials`。核对原事件、来源文件、访问权与再次验证结果。交接先进入会议草稿。 | `WorkgroupReplyRecoveryTest`，补验跨阶段交接 |

## 对话、输入、排队与恢复（E、H）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| CH01 | 待核 | 手机、实例 | 新建、切换或续接私聊，编辑文字、引用和附件，恢复未发内容 | `ChatState`、`SessionState.bindDraft`、`ComposerDraftStore`、`PendingDraft`、`LegacyDraftRecovery`。本机草稿槽与服务器会话按创建键衔接。核对隐藏、只读、会话失效、离线、进程回收与旧草稿救回。另验收起键盘后快速输入的字符顺序、非英文组合及选区。 | `ComposerEditingDeviceTest`、`EditorIsolationTest`、`InputReentryDeviceTest`、`RecoveryBoundaryTest` |
| CH02 | 条件 | 手机、实例、外部 | 发送首条与后续消息，观察流式分段、工具、进度、推理、图片和最终回答 | `ChatComposer` → `startNative`、`NativeGateway`、`NativeTurn` → `MessageFeed`、`OrderedAssistantParts`、`finalOutputAction`。`PhoneContextPrompt` 与 `MobileReadingPreset` 核对原生新会话首次发送和预览，另验已创建会话、另一端先发、取消首发及纯文本连接。核对上传和创建回执、重连续读、重复事件、部分结果及未确认发送，不能因历史重载把同一回复再追加一次。 | `NativeTurnTest`、`LiveTurnMergeTest`、`ReplyContinuityDeviceTest` |
| CH03 | 待核 | 手机、实例、外部 | 使用输入建议、历史输入、长文粘贴和媒体预览 | `ComposerHistory`、`HistoryPreview`、`CrossDeviceInputHistorySheet`、`ComposerSmartPaste`、`DraftDocumentPreview`。默认不记输入历史。主动开启后只在普通文字提问被接收时另存，跨端同步另选。一次读取不自动重试。Ctrl + ↑ 或 ↓ 预览，Ctrl + → 追加。长文可转为附件、查看或还原。外链媒体另取同意。核实跨端权限、断网重开、本机存储、取消和撤权。 | `ComposerHistoryTest`、`ComposerHistoryDeviceTest`、`ComposerPasteDeviceTest`、`PromptSuggestionTest`、`ExtendedMermaidAndMediaTest` |
| CH04 | 断点 | 手机、系统 | 保存任务模板、选目标 Bot、补材料和附件后放进草稿 | 工具目录 `TaskTemplates` → `TaskTemplateDialog`。读取时按授权筛选，先暂存所选文件。**断点** `onPlace` 忽略目标和附件，只调 `onInsertDraft` 后固定返回成功。`MainActivity` 仅对 `canEditTarget(state.current)` 为真时追加文字。须在只读、存储失败和跨 Bot 下验明内容、文件、清理与可恢复性。 | `SideDraftSafetyTest`，补验模板落入指定草稿 |
| CH05 | 可达 | 手机、实例 | 选文引用、引用原消息、返回原文，跨会话选摘录 | `MessageReplyViews`、`ReferencePicker`、`SessionReferences`。结构化引用依赖会话及服务能力，原文上限和纯文字转入有别。移除或替换时保留原草稿与附件，发出前重新看来源和目的地授权。 | `MessageReplyTest`、`ConversationAccessTest` |
| CH06 | 条件 | 手机、实例 | 编辑已发提问、从历史重来、撤销一轮、重试或改为分支 | `InlineRewrite`、`InlineEdit`、`RewindReply`、`SprintWorkspaceController.undoLastTurn`、`startFork`。区分原会话截断与新分支，核对历史指纹、物理会话、目标行、任务代次和历史刷新。 | `RewindReplyTest`、`RewindCandidatesTest`、`TargetedReplacementTest` |
| CH07 | 条件 | 手机、实例 | 回复进行中排队、插话、补图、长按拖动重排、编辑、删除、暂停、恢复或单条运行 | `RunningInput`、`ImageSteerDialog`、`QueueDeckGesture`、`ComposerQueueControls`、`QueueAndStop`。本机有引用、附件、暂停或插话待确认时，普通文本路径会改为排队或另选补图。手动运行非队首会先移动条目。核对来源、顺序、保留附件及运行后剩余项。 | `SteerImageHistoryTest`、`LegacySteerSearchDeviceTest`、`SideDraftSafetyTest` |
| CH08 | 待核 | 手机、实例 | 查看服务器待发、改正文或改为插话，恢复、取消或处理状态不明条目 | `QueueWorkspace` → `ServerQueueDialog`，另有 `QueueExecutionController`。先读服务器快照与 epoch，保留编辑回执。**待核** 设置的 `RunningInput` 有排队和插话两项，队列页 `BusyInputMode` 含打断、排队、引导三项，两种偏好分存，须实测各自对新输入的影响。 | `ServerQueueTest`、`NativeCommandReceiptTest` |
| CH09 | 待核 | 手机、实例 | 输入斜杠选择命令、直接键入并发送，使用别名或参数 | 菜单和键入共用 `SlashCommandSpec`、`ComposerCommand` 和目标权限检查。`/title` 编辑标题，`/timestamps` 控制消息时间，`/history` 进入时间线，`/handoff` 读取可用接收渠道并在确认后请求交接。`/rewind` 选择历史提问，`/retry` 按真实回执区分只查询和再次执行。核对费用、影响范围、附件、引用和过期确认。 | `SlashAvailabilityTest`、`ComposerCommandTest`、`ControlAvailabilityTest`、`ComposerEditingDeviceTest` |
| CH10 | 条件 | 手机、实例 | 用 `/btw` 旁问、`/bg` 后台执行，查看记录与回执，给支持的指令加附件 | `NativeComposerActions`、`SideAttachmentDialog`、`SideAttachmentUpload`、`SideTaskHistoryPanel`。按服务能力、运行状态和待答问题决定可用性。核对部分上传、指令拒绝、后台结果、目录历史和原稿恢复。 | `SideAttachmentUploadTest`、`SideTaskReceiptTest`、`SideDraftSafetyTest` |
| CH11 | 条件 | 手机、实例 | 通过 `/goal`、`/loop`、`/plan`、`/refine`、`/moa` 发起工作，核对生成内容、编辑或暂停继续目标 | `WorkflowReviewPanel` → `WorkflowDispatch`、`GoalControlDialog`。核对目标版本、已有工作流、队列和重放状态。MoA 可看多模型进度、参考输出和汇总。指令预填、提交、二次确认与正式执行分开看。 | `WorkflowReviewTest`、`GoalControlTest`、`CardAChatFeaturesTest` |
| CH12 | 断点 | 手机、实例 | 停止当前轮、整个目标、指定后台进程或指定子代理 | `PendingStop`、`buildGranularStopTargets`、`FourTierStopSheet`。当前轮绑定运行代次，目标停止还涉及目标暂停。**断点** 无可用目标时仍可生成空步骤的当前轮选项，确认后显示已请求，实际回调要求 `current.live` 存在。需核实终态、未发队列和其他任务不受影响。另见 TK03。 | `PendingStopTest`、`StopReviewDeviceTest` |
| CH13 | 待核 | 手机、系统、实例 | 网络、模型、凭据、配额、工具或存储失败后原地恢复，选择一次性定时重试或取消 | `ErrorRecoveryTaxonomy`、`ErrorRecoveryCard`、`RetryAfterScheduler`。`onRetryLastError` 有原生恢复动作时重试，否则读历史，`onInspectPartialResults` 也读历史。**待核** 后台唤醒代理随会话层卸载，进程被收回后要验恢复、换服、撤权、新输入、已有副作用与幂等。 | `ErrorRecoveryTest`、`NativeReconnectBudgetTest` |

## 浏览历史、搜索、阅读与分享（E、F、G）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| RD01 | 可达 | 手机、实例 | 从消息、抽屉、历史或归档筛选私聊、群聊、项目和外部渠道，打开未读或回到上次位置 | `MobileHome`、`SessionSidebar`、`SessionDirectory`、`SessionHistoryLoader`、`ChatReadingPosition`。优先用当前可见的缓存，外部和未知来源检查只读状态，保留向前加载和返回来源。 | `ConversationEntryDeviceTest`、`ConversationBackDeviceTest`、`ReadingIsolationDeviceTest` |
| RD02 | 可达 | 手机、实例 | 在消息行侧滑或长按，置顶、标记已读未读、停止、改名、归档、恢复、删除，清理空会话 | `MessageList`、`SessionSidebar`、`ChatOverflowMenu`、`ArchiveUndoBar`、`SessionMaintenanceDialogs`。抽屉长按置顶与消息行菜单分验。清理空会话须先重查活动、草稿和待批状态，撤销只针对支持的操作。 | `ArchiveChangesTest`、`EmptySessionsCleanupDeviceTest` |
| RD03 | 断点 | 手机、实例 | 会话层 `SessionBatch` 批量归档、置顶、标记、删除或撤销，工具目录 `AutoArchive` 设置不活跃天数 | `SessionBatchController`、`SessionUnreadSyncController`、`AutoArchivePolicy`。预设 1、3、7、14、30、90 天及自定义。**断点** 批量快照把目录项的档案写为 `activeProfile` 且 `serverUnread = false`。跨档案、撤销已读与置顶豁免需逐项验证，删除不可撤销。 | `AutoArchivePolicyTest`、`ParityWiringTest` |
| RD04 | 可达 | 手机、实例 | 消息页全文搜、按会话标识或关键词找记录、在当前私聊或群聊定位命中行 | `MessageSearchScreen` → `LocalSessionSearch`、`RemoteSessionSearchHit`，会话内 `TranscriptTool.Search` → `TranscriptSearch`。分别核对本地索引、授权后远程查询、更早历史、定位和返回。撤权、重写及删除后清理对应索引。 | `LegacySteerSearchDeviceTest`、`ConversationAccessTest` |
| RD05 | 条件 | 手机、实例 | 工具目录 `ForeignSessionImport` 按来源列出、预览并导入外部会话 | `ForeignSessionImportInlinePanel` → `Wave2WorkspaceController.loadForeignSessions`、`previewForeignSession`、`importForeignSession`。成功打开新会话。与直接查看外部渠道只读记录分别验收。 | `ParityRouteHandlersTest` |
| RD06 | 断点 | 手机、实例 | 沿问题时间轴预览、拖动、选日期、加书签、只看提问、联动搜索、分支并返回 | `ConversationTimelineEdgeRail`、`ConversationTimelineSheet` → `ConversationTimelineNavigator`。**断点** 边轨活动索引取最后一项，浮层节点由已载入历史生成。`fetchIndex` 和 `mergeTimelineWithServerIndex` 未见生产调用。检查超长历史、滚到中段、切会话和返回原锚点。 | `ConversationTimelineTest`、`ReadingLineDeviceTest` |
| RD07 | 断点 | 手机、实例 | 在命令面板跨域搜索设置、服务商、模型、Bot、会话、消息、项目、文件、能力、任务和快捷动作 | `CommandPaletteIndex` → `dispatchParityCommandPaletteTarget`。**断点** 消息命中只开会话，项目和工作组都转指挥中心，技能、模型、任务和成果多只开所属栏目，快捷命令写入草稿。核对目标 ID、命中行和返回来源。 | `CommandPaletteTest`、`ParityWiringTest` |
| RD08 | 可达 | 手机、实例、外部 | 阅读 Markdown、代码、表格、数学、图表、SVG、媒体与分段工具过程，选文复制、评价和折叠 | `AssistantMessageBody`、`AssistantCodeFence`、`AssistantTableView`、`LatexMathRenderer`、`MermaidDiagramRenderer`、`MessageReactionBar`、`TranscriptDisplayMode`。核对全部展开、部分详细、全部折叠，长块缩放、代码复制和流式追加时的位置稳定性。 | `StreamingMarkdownTest`、`ExtendedMermaidAndMediaTest`、`R15StreamingPerformanceDeviceTest` |
| RD09 | 可达 | 手机、系统、实例 | 选择私聊或群聊片段，挑图片、预览、复制、分享或保存文本、Markdown 和 PNG 长图 | `TranscriptTool.Share` → `TranscriptSelection`、`TranscriptPreview`、`TranscriptExportActions`。未选图片与其他附件仅列文件名。核对长图分页、会话变化、缺失原图及分享前重新授权。 | `ReportExportDeviceTest`，另验会话选段与长图 |
| RD10 | 条件 | 手机、实例 | 查看进度和历史工具详情，退回原会话。用新消息替代指定在途任务，核对两项结果 | `CollapsedProcess`、`ProcessTicker`、`ReplacementPanel`、`TargetedReplacement`、`ReadingLine`。服务器先保存新消息，再尝试停止原任务。确认前复查原任务、会话和草稿。未确定结果可重新核对，收起只清本机记录，其他排队项保留原顺序。 | `ProcessSummaryTest`、`TargetedReplacementTest`、`ReadingLineDeviceTest` |

## 审批、运行、收件与统计（I、J、T）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| TK01 | 条件 | 手机、实例 | 从消息待办、会话过程或通知定位审批与澄清，检查命令、访问范围、补丁、风险后答复 | `InboxTarget`、`EditApprovalPreview`、`ClarificationCard` → `answerNativeApproval`、`answerNativeClarification`。按服务器提供的决定、理由、是否允许永久授权及跳过选项处理。绑定请求 ID、会话、代次、截止时间。核对草稿、超时、撤回、他端已处理和回执丢失。 | `SessionApprovalDeviceTest`、`PromptNoticeDeviceTest`、`PromptActionReceiptTest` |
| TK02 | 条件 | 手机、实例 | 设置默认审批、单个 Bot 跟随或例外、批量应用，查看群成员可管理范围 | `GlobalBotApprovalScreen`、`MemberApprovalSheet`、`BotApprovalBatch` → `approvals.mode`。人工、智能、跳过常规审批对应独立配置。写后回读，变更前核对目标列表与权限。手机系统授权、数据范围和单次审批另管。 | `SessionApprovalTest`、`SessionApprovalDeviceTest` |
| TK03 | 断点 | 手机、实例 | 在聊天运行提示或工具目录 `CommandCenter` 跨服筛选、看进度、跳来源、处理、继续、修改、停止和找成果 | `CommandCenterAggregator`、`resolveCommandCenterActionTarget`。**断点** 胶囊把当前与至多 12 个目录运行项标为流式，完整页另取远端数据且只抽取至多 4 个其他服务器。跨服跳转只切站，成果按钮开工作区文件。非子代理或进程的同服停止丢失条目 ID，胶囊也只打开当前会话的停止面板。必须在 A 会话中选 B 任务核对停止目标和实际回执。 | `CommandCenterTest`、`ParityRouteHandlersTest` |
| TK04 | 条件 | 手机、实例 | 展开委派批次、看子代理履历或完整线程、跳协作者、定向补充、中止，列出和结束后台进程 | `NativeSubagents`、`SubagentHistoryPane`、`SubagentThreadReader`、`SubagentControlClient`。区分主会话、真实子会话和进程 ID。指挥中心同服和跨服控制分支保留目标，跨服经 `withSavedPeerApi`。 | `AgentActivityTest`、`AgentAndSubagentWiringTest`、`DelegationNoticeBlockTest` |
| TK05 | 条件 | 手机、实例 | 在聊天响应服务器发起的交互请求，取消或完成一次请求 | `ServerRequestRouter` → `ServerRequestDialogHost`。含 sudo、机密输入、密钥库解锁或保存登录与验证码、连接决定、设置引导、主题选择、导览、提示及实时语音授权。核对失焦、无界面、取消、断开、过期和换档案，避免把机密写入记录。 | `ServerRequestHandlersTest` |
| TK06 | 可达 | 手机、系统、实例 | 从结果入口或通知查看私聊、群聊、定时任务结果，回到原消息并标已读 | `ResultInboxStore`、`visibleResultEntries`、`ActionInboxDialog`、`ResultBody`。按来源和账户重新检查访问，过滤撤权结果，实际可见后再读。结果弹窗的 `items` 为空，独立走 `onResult`。待批入口见 TK01，例行结果见 AU04。 | `ResultNoticeDeviceTest`、`ResultStorageTest`、`GroupResultNoticeTest` |
| TK07 | 条件 | 手机、实例 | 工具目录或分屏 `Kanban` 切看板、查详情、建改任务、移列、指派、评论、停止执行、引用到草稿 | `KanbanBoardScreen` → `Wave2WorkspaceController`、`KanbanClient`。按看板与任务定位，核对负责人权限、并发冲突和停止的运行 ID。`activeWorkers`、`loadRun` 方法未见直接生产调用，需另核详细工作进程和单次执行记录。 | `AgentAndSubagentWiringTest`、`ParityModulesDeviceTest` |
| TK08 | 待核 | 手机、实例 | 工具目录或分屏 `Analytics` 按周期查模型、Bot、工具、技能、Token、缓存、成本与趋势，设置聊天指标显隐和顺序 | `AnalyticsReads`、`AnalyticsScreen`、`ChatStatusBarConfigStore`。状态栏支持模型、上下文、速度、费用、缓存、推理、输入输出与当前档案。**待核** `parseSessionLiveMetrics` 未见生产调用，逐项核对数据来源、缺失值、估算与结算及返回聊天后的更新。 | `AnalyticsEnhancedTest`、`UsageSettingsDeviceTest` |

## 定时任务、自动化和消息渠道（O、P）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| AU01 | 可达 | 手机、实例 | 工作台、分屏或 Bot 快捷入口查看单个或多个 Bot 的计划、时间线、运行历史、失败和完整结果 | `HermesWorkspace.Schedule` → `ScheduledTasksScreen`、`ScheduledTimeline`。长按计划管理。按原任务所属档案获取 `ScheduledTaskClient`，核实任务同名、过期、执行失败及投递失败，返回来源会话。 | `ScheduleNavigationTest`、`ScheduledTaskFullParityTest` |
| AU02 | 条件 | 手机、实例 | 新建、按蓝图实例化、改计划或先保存暂停草稿，再核对并启用 | `ScheduledTaskEditor`、`CronSchedulePickers`、`ScheduledDraftStore`、`PausedCronActivation`。核对一次、每日、每周、原计划保留、时区、重复、补跑宽限、执行模型与技能、脚本、监控条件、上下文、工作目录、工具集、绑定会话、正常与失败投递。部分参数依赖服务器及计划类型，逐项用返回值复查。 | `PausedCronActivationTest`、`PausedCronDeviceTest`、`ScheduledTaskFullParityTest` |
| AU03 | 条件 | 手机、实例 | 暂停、恢复、立即执行、取消本次运行、删除任务，排查逾期与投递错误 | `ScheduledTaskDetail` → `TaskAction`、`cancelRun`、`deleteJob`。停用任务立即执行可能同时启用。核对错误恢复、补跑去重、暂停期间切 Bot、长期运行与闹钟时区变化。手机提醒另见 PH07。 | `ScheduledTaskFullParityTest`、`PausedCronTest` |
| AU04 | 可达 | 手机、系统、实例 | 工具目录或分屏 `RoutinesInbox` 汇总例行结果，筛选、打开全文、标已读、复制分享、回复继续 | `RoutinesInboxScreen`、`RoutinesInboxClient` → `markRoutineRead`、`openWorkspaceSession`。按档案和原会话检查正文拒绝、空内容与重复确认。继续时解锁允许的例行来源并放入回复草稿。 | `ParityRouteHandlersTest`、`ParityModulesDeviceTest` |
| AU05 | 待核 | 手机、实例、外部 | 工具目录 `MessagingChannels` 查渠道和目录，安装、修改环境参数、启停、测试、配对、撤销或解绑 | `MessagingChannelsScreen` → `MessagingChannelsClient`，按服务器真实平台目录、字段和当前档案开放。区分平台账号绑定、允许用户、Relay 链接与手机通知。**待核** `pollRelayLinkState` 未见生产调用，测试成功后还要核对真实收发和目标。 | `MessagingChannelsTest` |
| AU06 | 条件 | 手机、系统、实例、外部 | 工具目录 `TelegramQuickSetup` 或渠道页配置 Telegram、WhatsApp | `TelegramQuickSetupSheet`、`WhatsAppQuickSetupSheet` → 各自的发起、扫码或外部链接、轮询、应用、取消。核对 Telegram 允许名单、配对过期、返回与真实消息回执。 | `MessagingChannelsTest` |
| AU07 | 断点 | 手机、系统、实例、外部 | 工具目录 `HostedConnectors` 浏览服务、授权账号、查工具、改策略、处理操作请求、改名和移除连接 | `HostedConnectorsClient` 经 Gateway RPC。核对策略修订号、外部授权回跳、操作唤醒、确认与拒绝。**断点** 路由的 `onOpenAuthUrl` 调用外部浏览器后固定返回 true，需核验无法打开、取消和回跳后账号状态。 | `HostedConnectorsTest` |

## 附件、文件与成果（K、U、V.3）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| FL01 | 可达 | 手机、系统 | 输入区选照片、打开相机或多文档、长按拖动选择最近图片、预览或移除 | `AttachmentLaunchers`、`AttachmentIntake`、`RecentPhotoGesture`、`ComposerPhotoDrag` → `ComposerAttachmentStore`。选择器返回时核对原会话与权限。拖入草稿区与拖入消息区分别走追加和发送路径。图片选择器当前单次 10 张，附件编码上限为 6 MiB 减 4096 字节，原图读入与重编码另限。均为当前客户端参数。 | `AttachmentOwnerTest`、`PhotoIntakeDeviceTest` |
| FL02 | 条件 | 手机、系统、实例 | 发出附件、查看已发图片、放大平移、长按保留、找回历史图片与文件 | `NativeAttachmentUpload`、`NativeUploadState`、`UserMessagePhotoGrid`、`SentPhotoStore`、`NativeImageHistory`、`PhotoReader`。区分本机预览、服务器接收、原图与已丢失文件，核对群附件和命令附件各自回执。 | `SelectedImagesTest`、`PhotoReadingTest`、`SideAttachmentUploadTest` |
| FL03 | 可达 | 手机、系统、实例 | 在 Bot 工作区或实例文件中找文件、查看和编辑正文，上传、保存原件和引用 | 两处独立显示 Bot、主机与完整路径。工作区可改名、导出报告和把文件引用追加到当前对话草稿。实例文件可新建目录、上传、跨目录多选并逐项删除文件或空文件夹。完整 UTF-8 正文限 8 MiB，确认覆盖后按原来源回读。上传限 100 MiB，原件按空间分块保存。v1.0.8 不支持原子版本条件写入，仍需核对并发修改和断线结果。 | `WorkspaceFileTest`、`WorkspaceFileOperationsTest`、`WorkspaceFileControllerTest`、`WorkspaceFilesDeviceTest` |
| FL04 | 可达 | 手机、实例 | 查看本次对话的文件、图片和链接，隐藏或恢复提醒，核对版本变化 | `ConversationDiscoveries` 与 `ArtifactDiscoveryTracker` 按账号、实例、Bot 和实际历史会话区分已加载的完整回复与已确认工具回执。只保留最近 40 个会话、每会话 24 项、每项 20 条版本记录。打开文件会核对当前来源。版本记录不能还原旧原件。旧记录缺少可确认的归属时不跨会话展示。 | `ArtifactBoundaryTest`、`WorkspaceFileControllerTest`、`ParityRouteHandlersTest` |
| FL05 | 可达 | 手机、系统、实例 | 在资料中查找成果、预览、保留、移除和撤销，分享、加入对话草稿或回到来源 | 回复文件卡与成果详情共用 `LibraryArtifactPreviewSheet`。核实原始消息和内容版本后，符合条件的正文可进入文件编辑。分清本机保留、自动提取、工作组附件与实例回执。移出成果不删除源文件。转交由用户选择目标，不覆盖已有草稿，不直接发送。 | `LibraryInteractionsTest`、`LibraryArtifactsDeviceTest`、`WorkspaceFilesDeviceTest` |
| FL06 | 条件 | 手机、系统、实例 | 从回复或成果保存服务器原件、图片、Office 和其他大文件到下载目录或指定位置 | `ServerDeliveryClient`、`ManagedSave`、`VerifiedDelivery` 与 `DocumentSaveJournal` 核对来源、授权、空间、写入和回读。中断后先核对目标，不自动重做。保存成功后可交系统应用打开。消息内的生成文件保留宿主锁根检查，SSH 工作区与实例宿主不同的情况仍待核实。不能将实例目录视为 Bot 文件授权。 | `ServerDeliveryTest`、`DownloadDeliveryDeviceTest`、`VerifiedDeliveryTest`、`PhoneSaveReviewDeviceTest` |
| FL07 | 条件 | 手机、系统、实例 | 预览并导出 Markdown、Word 或 PDF 报告，另存表格 CSV | 区分手机本地文档转换、成果原件与工作区报告。仅用当前已核实的完整 Markdown 正文，先检查各格式可用性，再按选择生成并核对回执。原版 SSH 工作区不支持报告导出。Word 依赖服务端文档组件，PDF 还需 LibreOffice。结果未确认时先核对原目录。 | `ReportExportsTest`、`ReportExportDeviceTest`、`WorkspaceFileOperationsTest`、`PhoneDocumentsTest` |

## 网页、富媒体与批注（L）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| WB01 | 条件 | 手机、外部 | 从聊天查看 HTML、SVG、动图、代码源和链接，放大、暂停播放、前进后退与刷新 | `MessageDocuments`、`DocumentCard`、`WebsitePreview`、`BrowserDialog` → `EmbeddedBrowser`。核对外部站点授权、脚本和资源边界、播放与输入焦点、离开和崩溃恢复。外部媒体卡片同意与网页站点授权分开验证。 | `BrowserDeviceTest`、`DocumentPlaybackTest`、`BrowserPreviewTest` |
| WB02 | 断点 | 手机、实例、外部 | 从成果或项目打开含脚本、样式和图片的多文件网页，操作多个标签、隐藏与关闭 | **断点** `WebPreviewHostController` 可挂载 `LocalProjectOrigin`，`WebPreviewWorkspaceDialog` 在 `panelVisible` 为 false 时退出。未见生产入口首次调用 `openLocalProject`、`openInlineHtml` 或打开首个远程标签。普通内嵌预览另走 WB01。 | `WebPreviewTabsTest`、`WebCommentModeDeviceTest` 直接创建预览宿主 |
| WB03 | 待核 | 手机、外部 | 在展开网页上点击、长按选元素，框选调范围，取局部图、选择器、DOM、样式，编辑或删除多条批注 | `CommentModeOverlayHost`、`WebCommentBridge`、`WebCommentSessionStore` 按标签隔离，敏感字段脱敏、编号不因删除重排。**待核** 普通预览无当前标签来源时会使用回退标识，跨 Bot 和同地址不同会话均要查隔离。 | `WebCommentModeTest`、`WebCommentModeDeviceTest` |
| WB04 | 断点 | 手机、实例、外部 | 汇总批注到原会话草稿，用户检查后发送，Agent 改动后保留位置重新加载再批注 | **断点** `rememberParityRootState` 创建无 `composerPorts` 的宿主，`handoffCommentsToComposer` 在无端口时返回空。`onHandoffAccepted` 只追加提示文本。未见生产代码调用 `notifyAgentUpdatedArtifact`。设备测试直接注入端口并通知文件变更，未覆盖真实聊天交接。 | `WebCommentModeDeviceTest`，补验从实际成果入口到真实修改 |

## 技能、工具与记忆（M、N）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| CP01 | 可达 | 手机、机内、实例 | Bot 资料核对技能、MCP、记忆摘要与实际可用性，按当前档案启停技能 | `BotProfileCapabilities`、`CapabilityReads`、`MobileCapabilitiesClient`、`CapabilityManagementClient`。本机 `PhoneSkillImport`、`PhoneSkillStore` 与远端目录分别验收。检查本机导入或移除、远程只读、不支持以及重载后的真实注册。 | `BotCapabilitiesScreenTest`、`PhoneSkillStoreTest` |
| CP02 | 断点 | 手机、实例、外部 | 工具目录 `SkillCurator` 搜索官方与其他来源、预览扫描、安装卸载、创建、修改、锁定、启停技能 | `SkillHubBrowseSheet`、`SkillEditorSheet` → `CapabilityManagementClient`。**断点** `updateSkillsHub`、`reloadSkills` 未见页面调用，安装后更新和重新发现须另验。 | `CapabilityManagementTest` |
| CP03 | 断点 | 手机、实例 | 查策展状态、立即执行、暂停恢复、查归档、还原技能，配置写入审批 | `SkillCuratorSheet`、`SkillWriteApprovalDialog`。运行和暂停直接调用服务。归档查询、还原、待审、准许或拒绝部分经 `onSendSlashCommand`。**断点** 根回调只尝试追加到当前可写草稿，不能显示为已经执行。 | `CapabilityManagementTest`、`ParityWiringTest` |
| CP04 | 条件 | 手机、机内、实例、外部 | 在 Bot 能力中添加、测试、启停、删除 MCP 服务，目录安装、OAuth、按工具筛选 | `RemoteMcpManagementSection`、`RemoteMcpDetailDialog`。另有 `PhoneMcpPage` → `PhoneMcp` 本机路径。核对端点、凭据、OAuth 取消与超时、工具白名单及重连注册。 | `BotCapabilitiesScreenTest`、`CapabilityManagementTest` |
| CP05 | 条件 | 手机、实例、外部 | 工具目录 `Plugins` 查工具集与依赖，选择提供商、模型、终端后端，保存变量与执行安装步骤 | `ToolsetsPane`、`ToolsetConfigSheet` → `toggleToolset`、`saveToolsetEnv`、`runToolsetPostSetup`、`selectTerminalBackend`。服务端后端与手机内嵌终端作用范围不同。缺配置、依赖失败和可实际执行都要核实。 | `CapabilityManagementTest`、`ToolLocationsDeviceTest` |
| CP06 | 条件 | 手机、实例、外部 | 同页浏览插件目录、安装、启停、单项或全部更新、设置自动更新与可见性、重扫及移除 | `PluginsHubPane` → `getPluginsHub`、`rescanDashboardPlugins`、`installAgentPlugin` 等。`ConnectorsPane` 另查外部服务、账号与工具，托管接入见 AU07。`savePluginProviders` 未见页面调用。 | `CapabilityManagementTest`、`HostedConnectorsTest` |
| CP07 | 条件 | 手机、实例、外部 | 工具目录 `MemoryEditor` 查记忆预算和条目，编辑、删除、重置 MEMORY 或 USER，选择并配置外部提供商 | `MemoryEditorScreen` → `MemoryEditorClient`。内置记忆、用户画像、外部服务配置和当前档案分开。重置时核对单项与全部范围。待审记忆命令与 CP03 一样由根层转入草稿。 | `MemoryEditorTest` |
| CP08 | 条件 | 手机、系统、实例 | 工具目录 `StarMap` 或 `/journey` 看记忆与技能图，缩放、拖动、筛选、回放、改节点、跳原会话、分享布局 | `StarMapScreen`、`StarMapNodeInspectorSheet`、`StarMapShareCodec`。正文原始导出有独立确认。核对布局内容与个人数据边界、按 Bot 隔离、修改后重新加载和来源权限。 | `StarMapTest`、`ParityModulesDeviceTest` |

## 手机配对、授权与执行（V、U）

按[手机任务验收模板](mobile-task-acceptance.md)逐条覆盖 `V4-01..07`。从用户原话到真实设备终态记录所用工具、实际范围、用户额外交互次数与原因、是否回读、失败后的后续动作。授权充分且目标明确时以零次额外交互为目标。`V4AutonomousAcceptanceTest` 使用内存日历、联系人、健康等替身，不能证明模型自主调用或实际设备状态。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| PH01 | 条件 | 手机、实例 | 设置的自动化、手机共享或工具目录 `MobileGrants` 探测、配对本机、核对注册、重配、撤销及查看旧共享 | `MobileSharingPanel` → `MobileSharingSession`、`MobileDeviceBinding`、`MobileConnectorClient`。按协议版本决定只读或可执行，配对绑定实例、账户、设备、Bot。区分设备注册成功、授权已同步和 Agent 已能发现工具。 | `MobileConnectorClientTest`、`MobileConnectorProtocolV2Test` |
| PH02 | 断点 | 手机、系统、实例 | 给 Bot 配置能力、操作类型、数据范围、逐次确认或自动执行、锁屏及后台、拒绝或有效期 | `MobileGrantEditorDialog` → `MobileGrantStore`、`MobileGrantPolicyEngine`。授权可仅本次、任务期间、自定义限时、持续至撤销。**断点** `ParityMobileGrantsRoute` 未向 `MobileGrantPolicyOverview` 提供日历及目录候选，两个列表默认为空。实际选择指定日历或文件夹须从编辑入口验证。 | `MobileGrantPolicyTest`、`ParityModulesDeviceTest` |
| PH03 | 条件 | 手机、系统、实例 | 接收请求、核对范围、逐次确认或自动执行，查看账本、停止和撤权 | `claimV2` → `MobileBackgroundRequestDispatcher.executeWithDecision` → `dispatchToExecutor` → `completeV2`。`MobileReceiptLog`、`MobileExecutionCoordinator` 跟踪重复请求、运行与拒绝。验证结果提交超时、部分写入、停用、恢复权限不续做。旧临时窗口仍有独立实现，不得把它的时长推广到所有授权。 | `MobileActionFlowTest`、`MobileActionDeviceTest`、`StoppedPhoneWorkTest` |
| PH04 | 条件 | 手机、系统、实例 | 让 Agent 查日历忙闲或详情、建日程、处理提醒和冲突。手动选空档或打开系统日历 | `MobileCalendarExecutor`、`MobileActionControls`、`CalendarAvailabilityDialog`、`ReplyCalendarCard`。区分只读、直接可写与转系统编辑。`operationMapping` 包含日历查询、创建、更新和删除。据矩阵 `DISC-08`，锁定连接器 2.0.4 未公开全部更新、删除、提醒及重复参数。本机执行器能力和远程可调用性分别核实。**`2026-12-30` 增量（`d25abef3`）**：W8 `phone_calendar`（`21132055`，冻结包 `53` 不含）已合入并完成双 ABI 重打包（`phone_calendar=3, phone_documents=7`），API 34 + `Ollama deepseek-v4.1-flash:1214` 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行（非真实系统闹钟响铃）及撤权返回 `authorization_revoked`。 | `MobileCalendarExecutorTest`、`CalendarMessageDeviceTest` |
| PH05 | 断点 | 手机、系统、实例 | 让 Agent 按授权字段查联系人、按精度获取当前位置，或单独把位置加入上下文 | `contacts.search` → `MobileContactsExecutor`，字段可含电话、邮件、生日、地址。`location.current` → `LocalMobileLocationSource`，按系统许可和授予精度取交集。**断点** 通讯录只有 `READ_CONTACTS` 检查，未发现实际运行时请求入口。位置工具、手动位置分享和上下文设置分开。 | `MobileContactsExecutorTest`、`LocationDialDeviceTest` |
| PH06 | 断点 | 手机、系统、实例 | 让 Agent 查看健康与活动汇总、记录获准指标 | `MobileHealthConnectExecutor` → `AndroidHealthConnectBackend`。按指标分读写、校验可用性、授权、时间窗口与分桶。`stand_minutes` 从 Android 许可集合排除。**断点** `ParityRootOverlays` 监听健康权限，未见从编辑器实际申请所选指标的调用。需在支持的设备覆盖授权、拒绝和部分缺失。 | `MobileHealthConnectExecutorTest` |
| PH07 | 条件 | 手机、系统、实例 | 管理提醒清单、重复事项、按地区跳过节假日。创建或取消本机提醒和倒计时 | `MobileRemindersExecutor` 与 `FileMobileRemindersStore` 管理清单、筛选分页、创建、改动、完成与下一次重复。`alarms.*`、`timers.start` 另经 `AndroidMobileAlarmRequestHandler` 和 `AlarmManager` 配合应用通知，支持查看、取消、重启重排。核对精确闹钟、通知、原账户、错过与到期。清单删除及节假日规则有 `DISC-08` 边界，服务器 Cron 另见 AU02。 | `MobileRemindersExecutorTest`、`RegionalHolidayCalendarTest`、`MobileReminderHistoryTest` |
| PH08 | 断点 | 手机、系统 | 在共享页添加多个 SAF 文件夹、改只读、逐个撤销，跳到所有文件权限并返回检测 | `MultiFolderStorageManager`、`MobileSharingPanel`、`SystemPermissionRouter`。授权界面有拒绝、指定和所有文件三档。**断点** `ConnectorWireRegistration.fromActiveGrants` 对文件、通知和设备执行不产生此协议的工具授权。多目录、所有文件的系统状态与实际执行路径须分别核查，不能按开关推断可读写。 | `MobileStorageAccessTest` |
| PH09 | 断点 | 手机、系统、实例 | 在自动化中给 Bot 选手机工作目录，允许受限文件操作、检查改动、保存、改名与恢复 | `PhoneFolderPanel` → `PhoneBridge`、`PhoneShell`、`PhoneFolders`、`PhonePermissions`，按设备桥声明和选中档案控制。**断点** `bindPolicyProvider`、`attachRevocationObserver` 未见生产调用，`beginAccess`、`beginSave` 无策略上下文时会进入单次询问。与 PH08 的范围、自动许可与撤销联动须专项验证。 | `PhoneBridgeTest`、`PhoneFolderTest`、`PhoneSaveReviewDeviceTest`、`PhoneRenameAttemptTest` |
| PH10 | 条件 | 手机、系统 | 手动提取前台应用页面，选摘录、摘要、翻译或待办，预览后交给指定私聊。许可手动填字 | `ProfileSettingsAssistance` → `PhoneAssistService`、`PhoneAssistPreview`、`MobilePageDestination`。范围含选中应用、允许读取页数和填字。需检查无障碍权限、锁屏、敏感页面、取消、会话归属及仅写草稿。 | `GuideSettingsPolicyTest`、`GuideServiceTest` |
| PH11 | 条件 | 手机、系统、实例 | 指定 Bot 操作前台应用，选择可见范围、可操作范围、填字与启动应用，中途停止 | `GuideSetup`、`GuideGrant`、`PhoneComputerProtocol`、`ScreenGuideReader`。可检查窗口、节点和图像，按授权点击、滚动与输入，另核视觉识别和目标失效。当前引导说明锁屏停止，发送和付款由用户完成。此路径与连接器后台授权分开。**`2026-12-30` 增量（`d25abef3`）**：`#1329`（`15afbfa7`）将 `MAX_OCR_LONG_SIDE` 与 `MAX_PHONE_VIEW_LONG_SIDE` 对齐为 `1456`（默认超时 `28_000L` fail-closed）；`#1337`（`0b856f29`）移除了未单独推送的 `ea8a6ee6` 中的启发式 CUA 自动审批与整生命周期 `isPromptMorphed` 豁免，保留原生上游审批、用户可控授权与 `ComposerPhoneControlPausedBar`。W9 Phase B（`demo_lab_v112 --obs-mode public-clip`）尚未通过（5 次额外点击、`Resume` 未清 `paused_by_user (user_touch)`、`Touch dete...` 英文截断、Chrome 未开、`passed=false, score=15`、`no_payment_executed: true`）。 | `GuideSetupDeviceTest`、`GuideVisualDeviceTest`、`PhoneComputerTest` |
| PH12 | 条件 | 手机、系统、实例 | 离开私聊或锁屏后按授权继续接收，前台恢复、设备被唤醒、撤权或明确停止 | `MobileActionChat`、`shouldHandoffToBackgroundService`、`MobileConnectorBackgroundService`、`MobileConnectorWakeReceiver`。按允许的前后台和锁屏状态决定接管，服务占用时前台暂停轮询。核对绑定恢复、手机离线、系统强停、超时、撤权立即停止与不重复执行。 | `MobileConnectorBackgroundTest`、`StoppedPhoneWorkTest` |

## 语音输入、朗读与通话（U）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| VO01 | 条件 | 手机、系统、外部 | 在私聊语音按钮用系统识别，取消、追加文字或按选项识别后发送 | `rememberVoiceInput`、`rememberSystemDictation` → `VoiceDraftTarget`。系统识别服务可能联网。开始与回填要查当前账号、Bot、会话、可写性、发送开关和录音期间的变化。 | `SystemSpeechTest`，补系统识别返回 |
| VO02 | 断点 | 手机、系统、实例、外部 | 切 Hermes 转写，录音、看文字预览、结束、取消、停顿自动结束，失败重试或丢弃 | `ChatComposer`、`VoiceDictationRecorder` → `Wave2WorkspaceController` → `VoiceAudioClient.transcribeAudioFile` 或 `LiveVoiceDictation`、`NativeVoiceStreams`。实时模式录音时即上传，整段模式结束后才传。复验麦克风拒绝、退后台和暂存音频清理。**断点** 有滑动取消状态，`updateSlideToCancel` 未见生产调用，现有取消按钮单独保留。 | `LiveVoiceTest`，补录音手势和断流 |
| VO03 | 可达 | 手机、系统、实例 | 设置语音的全局或单 Bot 例外，试听、选语种音色语速、恢复跟随，设转写、自动发送和朗读条件 | `ProfileVoiceSettings`、`VoiceChoiceDialog`、`ListeningVoiceSettings`、`AccountVoices`。朗读分系统离线、系统可联网和服务端，另查跳过代码、流式朗读、关闭或仅耳机或全部设备自动播放。切账号、释放联网许可、引擎与语言不支持分别验。 | `SystemSpeechTest` |
| VO04 | 条件 | 手机、系统、实例、外部 | 消息、结果或待听列表朗读、入队、暂停、继续、移除，通知或媒体控制暂停停止 | `ListeningQueue`、`ListeningService`、`ForegroundVoiceReplies`。手动播放、试听和当前私聊新回复自动播放各有来源限制。区分本地 TTS、可联网系统音色、Hermes 合成文件与流式音频。离线、耳机拔出、音频焦点、来源被删、换号和录音抢占时查队列及外放。 | `SystemSpeechTest`，补真实引擎和通知操作 |
| VO05 | 条件 | 手机、系统、实例、外部 | 工具目录 `LiveVoice` 或快捷入口开通话，查看字幕、切麦克风和扬声器、打断后续听、挂断 | `ParityLiveVoiceRoute` → `LiveVoiceClient`、`LiveVoiceMediaSession`。可选自动、直接音频会话、链式转写 → Hermes 对话 → 朗读，自动模式按错误条件回退。配置 STT、TTS、Gemini 型号、ElevenLabs 音色与跳系统设置，核对不同连接的许可、发声中断、会话标识、退出释放和服务计费边界。 | `LiveVoiceTest`、`ParityRouteHandlersTest` |

## Android 入口、消息通知与窗口（E、J、U、X）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| OS01 | 条件 | 手机、系统 | 从其他应用分享文字、HTML、网址、单份 PDF、单图或多图，检查预览、搜索目标、选新聊或现有会话、取消 | `MainActivity` → `SharedContentIntent` → `SharedContentInbox`、`SharedContentDestination`。多项分享仅注册图片。核对登录前挂起、临时 URI、处理副本与原件、私聊和群聊容量、选中目标权限、转入草稿后清除待领标记与重复 Intent。 | `PhotoIntakeTest`、`LibraryArtifactsDeviceTest` |
| OS02 | 条件 | 手机、系统 | 用 Android 选中文字处理或助理入口，选 Agent、快捷指令、自定义要求、修改文本，必要时回填原应用 | `ProcessTextActivity` 处理 `PROCESS_TEXT`、`ASSIST`。可写来源允许回填，交给 Agent 经过带账号摘要的 `ExternalHandoffRequest`。按钮「发送到 Agent」实际走草稿，须另验落点。注册入口无法证明已成为系统默认助理。 | `SystemIntegrationTest`、`SystemIntegrationExtrasTest` |
| OS03 | 断点 | 手机、实例 | 用 `hermes://launch` 打开指定 Bot、会话、新聊、语音、指挥中心或文件并预填问题，或接收 OS02 交接 | `receiveParityIntent` → `extractParityInboundAction` → `executeConfirmedParityInboundAction`。校验链接参数、授权名单，`openBotDraft` 检查登录、代次和开聊权限，`openWorkspaceSession` 核对可见性。**断点** 选择目标和 `onInsertDraft` 分开，后者看当前可编辑目标，无法确认已选中请求目标。无权、异步切换失败或旧会话仍可写时存在误填风险。须复验原草稿不变、提示失败或重新选择，未观察到自动发出。 | `SystemIntegrationTest`、`ConversationAccessTest`，补拒绝与并发深链 |
| OS04 | 断点 | 手机、系统、实例 | 外链安装插件、技能、实例化蓝图、完成连接器授权，或从系统打开健康权限说明 | `HermesDeepLinks`、`ParityRootOverlays` 识别 `plugin`、`skill`、`blueprint`、`connections`，授权返回转托管连接器，健康说明转手机授权。**断点** 前三者经确认只开对应管理页，未把插件名、技能名或蓝图名交给目标操作。应保留上下文并核对目标，避免误报已安装或启用。 | `SystemIntegrationExtrasTest`、`ParityWiringTest` |
| OS05 | 断点 | 手机、系统 | 长按桌面图标新聊、语音或进入指定 Bot，点击系统快捷设置磁贴 | `SystemIntegrationShortcuts` 发布授权 Bot 候选前四个，语音到实时通话。`HermesQuickTileService` 依据签入与活跃数显示状态。**断点** 默认新聊，`HermesQuickTilePrefs.setMode` 未见调用，语音和任务台有分支，`LAST_CHAT` 分支仅 `Unit`。需区分模式是否可选和实际跳转。 | `SystemIntegrationExtrasTest` |
| OS06 | 条件 | 手机、系统 | 桌面部件缩放、看待处理或未读、进入消息、新聊和指定对话 | `WorkspaceWidgetProvider`、`WorkspaceWidgetBridge` 按可见 Bot、简洁模式、审批、等待输入、失败或结果筛选，点击令牌绑定账号与目标。核对换号、权限未恢复、无可见行和移除部件。 | `WorkspaceWidgetTest` |
| OS07 | 条件 | 手机、系统、实例 | 设置结果与待处理提醒，收到本机通知、点回任务或在通知直接回复 | `PromptNotifications`、`ResultReminderService`、`RelayNotifications` → `NotificationQuickReplyReceiver`。仅符合条件的原事件提供回复，`RemoteInput` 发送前复查单次凭据和当前所有者。通知授权、陈旧目标、重复点击、失败与待发送状态分别验，勿把答复和普通跳转合并。 | `GroupResultNoticeTest`、`SystemIntegrationExtrasTest`、`RelayDeviceTest` |
| OS08 | 条件 | 手机、系统、实例、中继、外部 | 为当前 Bot 核对并登记自托管中继、立即核对、管理可选 Firebase 唤醒、定期补收、停用解绑或重试 | `RelaySettings`、`PushRelayCoordinator`、`RelayFirebaseClient`、`RelayWorkManagerSync`，外部中继见 `relay/server.py` 与 `ledger.py`。登记、投递唤醒、拉取、核对原会话、展示和确认分开。核对无 Firebase、进程被回收、重送、重复通知、本机禁用但远端解绑未成功。 | `PushRelayProtocolTest`、`PushRelayStoreTest`、`RelayDeviceTest`、`relay/test_relay.py` |
| OS09 | 断点 | 手机、系统、实例 | 在系统通知查看运行、工具与待确认状态，点回处理，检查设备保活 | `ParityRootOverlays` 已将 `AgentProgressProjector`、`AgentProgressNotificationPublisher` 与按路由 `AgentProgressJumpIntent` 接入运行态（`b7536923`、`d148407c`、`ccb27616`：`stopIntent = null`，真实进度语义、ZH/EN/AR 文案，渠道 `hermes_agent_live_progress` 由 `ResultReminderSettings.LiveProgressNotificationSettings` 管理）；Android 16 的 `ProgressStyle` 与 API 34 路径分测。**断点** `KeepAwakeController` 收到运行始末，但默认 `OFF`，未见策略设置入口，远端保活传输默认空。 | `AgentProgressNotificationTest`、`AgentProgressNotificationDeviceTest`、`SystemIntegrationExtrasTest` |
| OS10 | 条件 | 手机、系统、实例 | 聊天中启用悬浮会话，跨应用查看回答、展开、回复、处理恢复草稿或回原对话、拖动关闭 | `SessionBubbleHost`、`GuideBubble`、`SessionReplyActivity`。借已启用的无障碍服务或系统悬浮窗授权显示。核对锁屏、撤权、切会话、后台中止、排队与插话，避免泄露私有推理和工具过程。 | `SessionBubbleTest` |
| OS11 | 条件 | 手机、系统、实例 | 系统多窗口、旋转和改尺寸，聊天内另开分屏，选择任务、子代理、日程、例行结果、成果库或统计 | `MainActivity` 支持调整窗口，采用 `singleTask`。应用内 `SplitWorkspaceLayout` 要求标准模式、宽至少 360dp 且存在可用面板。`availableSplitPanes` 过滤权限与来源。检查 600、840dp 附近布局、拖动、双击复位、键盘收放、未存日程、权限改变时回退、深链复用窗口。 | `MobileNavigationTest`、`ScheduleNavigationTest`、`ParityModulesDeviceTest` |
| OS12 | 断点 | 手机、实例 | 外接键盘切 Bot、新建、查找、侧栏、设置、命令面板、工作文件、语音、快捷键帮助、Esc 退出或停止 | `ExternalKeyboardShortcuts` → `handleParityExternalShortcut`。Ctrl 或 Meta 组合、数字键和 Esc 按焦点与弹层检查。**断点** 目录还列组合回车发送及 Alt 上下切会话，根分派返回 false，须另验输入框、焦点和系统处理后是否达成。 | `SystemIntegrationExtrasTest`、`ParityWiringTest` |

## 开发、终端和 Bot 桌面（Q、R）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| DV01 | 断点 | 手机、实例 | 工具目录 `GitReview` 选仓库，查看本轮、未提交、分支变更，按来源筛选、展开差异 | `GitReviewScreen` → `GitClient`。**断点** `ParityWorkspaceRoutes` 读取默认目录、状态、`reviewFiles`，默认本轮页却读取未填充的 `lastTurnClassified`。`discoveredRepos` 也未填充，仓库数下限显示 1。区分无变更、数据未到、错误与缺少快照，复验不同仓库与会话归因。 | `GitClientTest`，补真实入口数据 |
| DV02 | 条件 | 手机、实例、外部 | 暂存、取消暂存、撤销单文件或全部、写提交说明、提交并选推送、单独推送、创建或打开 PR | `GitClient` 的 `stage`、`unstage`、`revert`、`commit`、`push`、`createPr` 对所选实例的仓库执行，可能影响远端托管。核对确认范围、未跟踪文件、分支、认证、部分成功及刷新。`generateDraftCommitMessage`、`listPrs`、`getGitHubPrPreview` 等方法未见生产调用。阅读链接自动加载预览另见 LK01。 | `GitClientTest` |
| DV03 | 条件 | 手机、实例 | 同页切分支、切工作树、从分支或基点添加工作树，处理低磁盘提示、移除与强制移除 | `listBranches`、`listWorktrees`、`addWorktree`、`removeWorktree`。查当前路径、占用及脏文件，成功后按原仓库回读。多处写入路径只监听成功，须验证失败可见且不误操作。 | `GitClientTest` |
| DV04 | 条件 | 手机、实例 | 工具目录 `Terminal` 新开或恢复标签，切换、重连、关闭，执行命令、确认或取消、查历史、清屏、改外观、复制或选段交给 Agent | `TerminalScreen` → `TerminalClient`。默认宿主终端标签初建不立即连接，另有档案 PTY 与结构化控制台。分测软键扩展、Ctrl、上下历史和信号。终端执行与仅将选区写成草稿分开，断线后不能重放已执行命令。 | `TerminalClientTest` |
| DV05 | 条件 | 手机、实例 | 工具目录 `BotScreen` 在网关主机安装、启动、查快照、接实时画面、缩放平移、接管、处理切换请求、交还、断开或停机 | `BotScreenView` → `BotScreenClient`。RFB 帧有实际显示路径，持控制权且已连接时可发指针点击、Esc、Tab、Enter、退格。核对同意或拒绝、租约过期、强制停止、重连与退出释放。不要由底层按键方法推定已有完整键盘。 | `BotScreenTest` |

## 配置、诊断、恢复与客户端维护（S、X）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| OP01 | 断点 | 手机、实例 | 工具目录 `VaultAndConfig` 选密钥库来源，锁定解锁、增改删凭据，查看变量、确认显示、隐藏、修改与删除 | `VaultAndConfigScreen` → `VaultAndConfigClient`。作用于目标 Hermes 的凭据库和环境变量，区别手机模型服务密钥。核对无权限、锁定、回到后台与敏感内容遮挡。**断点** 读取异常会回退锁定或空列表，多项更新只处理成功，需明确失败和原值。 | `VaultAndConfigTest` |
| OP02 | 条件 | 手机、实例 | 同页编辑原始 YAML、校验、重置、保存，查回滚快照差异、恢复、清理旧快照 | `getRawYamlConfig`、`saveRawYamlConfig` 传原哈希，按只读与校验限制。清理入口保留 5 项。`getStructuredConfig`、`updateStructuredConfig` 未见生产调用。验并发修改、读取失败伪空、恢复与重载。 | `VaultAndConfigTest` |
| OP03 | 条件 | 手机、实例、外部 | 设置 Webhook 总开关、新建路由、编辑、启停与删除 | `listWebhooks`、`upsertWebhookRoute`、`setWebhookRouteEnabled`。登记是 Hermes 配置写入，后续外部事件由实例接收。分查密钥、目标、合并规则、禁用状态和撤销后事件。 | `VaultAndConfigTest` |
| OP04 | 条件 | 手机、实例 | 工具目录 `SystemDiagnostics` 核对主机、健康、资源、网关状态，启动、停止、选择是否中断、重启 | `SystemDiagnosticsScreen` → `SystemOpsClient`。核对实例和档案范围、权限、操作确认、断连后回读。与 AC03 的本机运行时进程管理区分。 | `SystemOpsTest` |
| OP05 | 条件 | 手机、实例、外部 | 运行 Doctor 或安全审计，查看中间状态和最终报告，选择是否外发诊断 | `runDoctor`、`runSecurityAudit` 返回任务后轮询。`DebugShareInformedConsentDialog` 逐项确认脱敏、体积、接收方和保留期后调用 `shareDebugReport`，另有复制结果链接。披露文字和实际外发、访问限制、到期行为须分别核实。 | `SystemOpsTest`，外部投递未测 |
| OP06 | 条件 | 手机、系统、实例 | 创建服务器备份、选择例行任务暂停状态、下载归档。选本机压缩包、决定主机信息保留、导入并查看结果 | `createBackup` → 轮询 → `downloadBackup`，反向 `importBackupUpload` → 轮询。核对实例、已写文件、中断、导入影响、文件选择器取消以及超时后查原任务。 | `SystemOpsTest` |
| OP07 | 条件 | 手机、系统、实例 | 工具目录 `LogsViewer` 或系统诊断选择日志文件、级别、组件、搜索、跟随，复制分享导出，定位失败任务或请 AI 分析 | `LogsViewerScreen` → `fetchLogs`，跟随为轮询。`resolveLogTaskReference` 按信息回原会话、例行收件箱或生成分析提示，`onAnalyzeWithAi` 只写草稿。核验脱敏后的实际输出、来源切换、授权失效及轮询停止。 | `SystemOpsTest`、`ParityRouteHandlersTest` |
| OP08 | 可达 | 手机 | 设置「数据与存储」分类统计、复算与确认清理离线内容和临时文件 | `DataAndStorage`、`OfflinePart`、`TemporaryFiles`。分会话预览、已发图关联、搜索索引、工作台预览，以及语音、未完成导入或导出。核对当前账号和快照版本，保护使用中临时文件、未同步内容、已保留成果、草稿及原图。 | `SettingsRecoveryTest` |
| OP09 | 可达 | 手机、系统 | 同页导出个人配置、选择配置文件、预览差异、应用或取消 | `PersonalSettings`、`PersonalSettingsStore`。模板原文、`HermesThemePackSpec`、运行中输入策略、执行详情及可携带语音选项，壁纸原图另管。校验格式和作用账号，失败保留原设置，勿带入网络授权或旧主题。 | `SettingsRecoveryTest`、`ThemeLibraryTest` |
| OP10 | 条件 | 手机 | 在身份待确认时合并旧版非主题会话数据，稍后处理、失败重试、恢复草稿 | `LegacyDataClaimScreen`、`LocalDataMigration`、`LocalDataMerge`、`LegacyDraftRecovery`。按服务器、认证来源和账号确认旧数据归属。保护会话、附件、草稿和冲突副本，待认领期间保留原件。 | `SettingsRecoveryTest` |
| OP11 | 可达 | 手机、系统、外部 | 登录页或设置进入关于、隐私与数据、开源许可、素材、项目与反馈，复制诊断摘要、导出客户端日志 | `AboutHermes`、`UpdateJournal`。许可正文从安装包读取，外部链接由浏览器处理，可用性与反馈入口取决于仓库配置。用户选择导出位置，区别 OP05 的服务器外发和 OP07 的日志。 | `AboutHermesTest`、`ThirdPartyNoticesTest`、`UpdateJournalTest` |
| OP12 | 条件 | 手机、系统、外部 | 检查新版本、开关自动更新、查看版本与下载、重试、确认计费网络或安装、去系统授权 | `AndroidUpdates.isUpdateEligible` 限正式包、受支持 ABI 与指定仓库。`AppUpdates`、`AppUpdateSheet`、`RelayWorkManagerSync` → GitHub 元数据及发布文件 → 核对摘要、包名、版本、签名 → 系统安装。自动下载要求非计费网络，系统授权与安装另验。Debug 不能证明正式升级。**`2026-12-30` 增量（`d25abef3`）**：按 `#1325` 规则，`versionName` 跟踪已验证支持的最高上游 Hermes Agent 版本（当前 `1.1.2`），同上游修复/优化保持 `1.1.2` 并单调递增 `versionCode`，机器可读标签/文件名保留构建号，严禁重签/重发 `1.1.2 (53)`；`#1330`（`ebe180e0`）完成非修订版与无更新当前版本标签的 ZH/EN/AR 本地化（`formatDisplayVersion`、`resolveCurrentVersionLabel`、`resolveNewVersionTitle`）及阿拉伯语 BiDi 修正。 | `AppUpdatesTest`、`AppUpdateStoreTest`、`AppUpdateUiTest` |

## 使用模式、阅读上下文与个性化（E、U、W、X）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| UX01 | 可达 | 手机 | 设置切换标准或极简模式，进入消息、聊天、工作台和设置，系统返回、手势、关闭弹层再回原处 | `initialHomePage`、`MobileNavigation`、`HiddenDestination`。已进工作区时极简模式默认聊天，标准模式无指定目标时窄窗聊天、较宽窗口消息。首启登录、外部请求和恢复中的会话另外核对。切换只改变可见入口，不丢草稿、队列和其他 Bot 数据。 | `UsageSettingsDeviceTest`、`ConversationBackDeviceTest`、`ConversationEntryDeviceTest` |
| UX02 | 可达 | 手机、系统、实例 | 消息与会话设置调整回复期间的新消息、任务通知与待办提醒。会话工具调整执行详情 | `RunningInput` 有排队和插话，实际插话还要满足能力、附件、队列等条件。`ResultReminderSettings`、`PromptReminderSettings` 与系统渠道均须允许。`TranscriptDisplayMode` 可全部展开、部分详细或全部折叠，复验单段手工显隐与全局偏好的优先级。 | `SettingsFeedbackTest`、`PromptNoticeDeviceTest`、`ProcessSummaryTest` |
| UX03 | 条件 | 手机、系统、实例 | 设置当前 Bot 的系统提示词，修改首轮或每轮内容、时间时区、设备状态、位置精度与复用，验证实际发送内容 | `ProfileSettingsPrompts`、`ProfileSettingsLocation`、`ProfileSettingsCustomPrompts` → `PhonePrompts`。沿用旧文字须确认当前 Bot，位置需重新授权。预览与新私聊发送分别追 `ProfileSettingsPromptPreview` 和 `MainActivity` → `preparePhonePrompt`，核对首次、普通轮、权限撤销和位置过期。 | `MobileReadingGuideTest`、`SettingsRecoveryDeviceTest` |
| UX04 | 条件 | 手机、实例 | 逐项启停和编辑手机阅读说明，恢复预设，检查首轮中的标签 | `ReadingPresetEditor`、`MobileReadingPreset` 的 `ReadingPart` 包括文字和表格、网页和图表、互动卡片、图片音视频文件、客户端与设备。`PhoneContextDevice` 取快照，`PhoneContextPrompt.previewPhonePrompt` 组装。默认说明只陈述设备和渲染事实，改显示或能力时一并核对预览和首轮原文。 | `MobileReadingGuideTest`、`ReadingDependenciesTest` |
| UX05 | 可达 | 手机、系统 | 建提示词区块、分组、编辑、排序、复制、启停、删除、按条件或变量生成，存入本机库、从库应用或导入导出 | `PromptBlocksScreen`、`PromptBlockEditor`、`PromptLibraryScreen`、`evaluateBlocks`。区分首轮和每轮，按电量、充电、省电、网络等条件判定，变量另含时间、语言、设备、显示与位置。可选替换组，库中同名另存，删除库条目保留已应用项。 | `MobileReadingGuideTest`，补条件组合与库冲突 |
| UX06 | 条件 | 手机、系统、实例 | 在回答里使用选项卡、提示块、图表及日历卡 | `AssistantMessageBody` → `AssistantCardView`、`ChoicesCard`。可发送且未运行时选项经 `CardActions` 直接交 `onSend`，当前组件标记已选。核对只读、连点、离线失败后重入和重组，区别仅展示的提示块、草稿操作与 PH04 系统日历操作。 | `CardAChatFeaturesTest`，补真实卡片发送 |
| UX07 | 条件 | 手机、实例 | 阅读中切后台、锁屏、切换会话或操作输入，核对提醒是否继续 | `ReadingPresence` → `MobileReader` → `NativeGatewaySocket`。仅可见、符合条件、有真实标识的前台私聊报告阅读状态、空闲时间与提醒能力，离开或锁屏撤回。群聊、外部来源、预览失效均有过滤。阅读状态与已读回执、审批答复分开。 | `MobilePresenceTest` |
| UX08 | 可达 | 手机、系统 | 设置外观预览、改主题色、明暗与深色底色、内容密度、字体、字号、气泡形状、助手气泡、减少动态效果，收藏、撤销或恢复默认 | `ProfileSettingsAppearance`、`AppearancePreferences`、`ThemeReadingControls`。唯一正式模型 `HermesThemePackSpec`，内置窗光、Hermes 暖纸、森林随色、跟随壁纸。`Dynamic` 取系统壁纸配色。只接受 `hermes-compose-theme-pack` 第 1 版，旧主题及其兼容与迁移移除，非主题业务数据单独保护。 | `HermesDesignSystemTest`、`ThemeLibraryTest`、`DesignIntegrationDeviceTest` |
| UX09 | 可达 | 手机、系统 | 编辑壁纸，选纯色、晨雾或本机图片，按聊天、消息、工作台、设置分区，调不透明度、深色压暗、模糊、缩放与焦点 | `WallpaperEditor`、`WallpaperImages`、`ReadingWallpaper`。核对换图、无访问权、裁切、不同区域、撤销及进程恢复。经 `ThemeTransferMenu` 导出包时单独选择是否附图，须明示裁剪框外内容也可能随包导出。 | `ReadingWallpaperTest`、`ThemeArchiveDeviceTest` |
| UX10 | 条件 | 手机、系统、外部 | 工具目录 `ThemeGallery` 选、安装、移除主题，改强调色或背景润色，复制配置，导入文件、粘贴 JSON、搜索和下载 VS Code 主题 | `ThemeGalleryScreen`、`importThemePackFromBytes`、`ThemeImportDialog`、`VsCodeThemeImporter`。本机包预览和配置快照校验、粘贴解析、Marketplace 下载为不同入口。第三方配色和支持的 YAML 仅作输入转到唯一规格。复制配置与完整带图归档分测。`applySyncedSkin` 未见生产调用，不能宣称自动同步。 | `VsCodeThemeImporterTest`、`ThemeArchiveDeviceTest` |
| UX11 | 断点 | 手机、系统 | 工具目录 `LanguageSettings` 选择跟随系统或中、英、日、韩、德、法、西、巴西葡萄牙语、阿拉伯语，打开系统应用语言 | `LanguageSettingsSheet` → `AppLocaleManager`、`ProvideHermesLocaleLayoutDirection`。**断点** 可选语言数大于实际翻译覆盖，资源中仅另见 `values-en` 和 `values-ar`（`d25abef3` 上 ZH/EN/AR 均已对齐 `716` 条，`XML_PARITY_OK`；`#1330` 完成更新非修订版与当前版本标签本地化及阿拉伯语 `AL` 起首 BiDi 修复 `الإصدار v%1$s جاهز · تثبيت`），其余所列语言仍缺资源且仍有内联中文。`acceptLanguageHeader` 未见调用。分验语言选择、系统往返、RTL、阅读语种、请求头与可见文案。 | `AppLocaleTest`、`DesignIntegrationDeviceTest` |

## 手机上的 Hermes 运行时和工具桥（A、C、K、V）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| GW01 | 条件 | 手机、机内、外部 | 沿 AC03 启动本机实例、重新绑定、认证、切模型或停机，观察失败后能否恢复原会话 | `PhoneBinding` 通过 Binder 与 `GatewayService` 交互，`RuntimeWorker` 启动 `boot.py` 和 `cli.py`，`TicketExchange` 区分连接凭据。`ModelRelay` 处理模型列表、对话和公开页面转发，`phone_accounts.py` 处理设备码和模型目录。手机进程、回环连接、Provider 访问和本机 UI 各自可独立失败。 | `EmbeddedGatewayDeviceTest`、`ModelRelayTest`、`test_boot.py`、`test_phone_accounts.py` |
| GW02 | 条件 | 手机、系统、机内 | 让本机 Agent 在指定手机目录列项、读写或执行受限命令 | `phone_documents/__init__.py` 注册 `phone_folder`，由 `folder.py` 执行，与 PH09 的目录授权、手机端 `PhoneShell`、`PhoneTree` 和 `worker.js` 联动。选目录、确认单次写入、撤销与回执不明分开检查。受限命令无任意主机和网络访问能力，区别 DV04。 | `test_folder.py`、`PhoneFolderTest` |
| GW03 | 条件 | 手机、机内、外部 | 让本机 Agent 打开公开网页或读取订阅 | `phone_feed` 通过 `feeds.py`、`ModelRelay`、`PublicLinks` 读取公开 HTTPS 页面、RSS、Atom、JSON Feed。有截断、失败和不可信内容标记。不支持登录、Cookie、脚本执行。网页预览、页面批注和搜索分开验。 | `test_feeds.py`、`ModelRelayTest` |
| GW04 | 条件 | 手机、机内 | 让本机 Agent 读取随消息提供的 Office 附件或生成并读回文档、表格与演示 | `phone_office` → `phone_documents/__init__.py`、`attachments.py`、`office.py`。按附件或文档标识访问，支持 docx、xlsx、pptx。生成、回读、交付给聊天和保存到手机分别核对，区别 FL07 的客户端导出。 | `test_attachments.py`、`test_office.py`、`test_tool_registration.py` |

## 阅读时自动触发或跨端返回的结果（E、K、M、Q）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 调用、归属和当前边界 | 复验入口 |
|---|---|---|---|---|---|
| LK01 | 条件 | 手机、实例、外部 | 阅读含 GitHub PR 或 Linear 工单的回答，查看状态、差异摘要、详情或打开浏览器 | `AssistantMessageBody` 限制单条消息内的不同引用，`AssistantRichProse` 通过 `LaunchedEffect` 自动查缺失项，`Wave2WorkspaceController.requestExternalPreview` 检查档案、代次和缓存，调用 `AnalyticsAndPreviewClient`。页面出现即可发生请求，打开外部站点另计。区分在途、已失败、无权限与可重试状态。 | `AnalyticsEnhancedTest`，补断网后重进 |
| LK02 | 条件 | 手机、系统、实例 | 查看、转发或分块另存服务生成图片 | `ServerDeliveryClient` → `readGeneratedImage`。数据格式、预览或附件限制、服务端 25 MiB 边界和租约检查不同。区分生成服务、读取图像、已缓存预览及另存，超限不得破坏原消息。 | `GeneratedImageStreamTest`、`VerifiedDeliveryTest` |
| LK03 | 条件 | 手机、实例 | 在实时过程及重载历史里核对工具究竟在哪台设备执行 | `ToolLocations` 的 `ToolRoute` 识别终端、读写文件、补丁、搜索文件、计算机使用，`phoneToolExecution` 按账号、Bot、会话、调用和轮次凭据追踪手机回执。插件同名参数、用户设备与已证实的这台手机分开表示。 | `ToolLocationsTest`、`ToolLocationsDeviceTest` |

## 网络自适应逐项核查的边界

上表是业务索引。每组包括多种动作和执行分支，编号数量、文件数、匹配行数和接口数都不能用作实际功能总数。所有纯本地功能也进入逐项矩阵，逐项说明离线可用条件和证据。

### 源码与触发面

下列数量来自上述整合工作树的源目录实盘，包含已新增且尚未暂存的源码，排除构建输出。改动后重算。`git ls-tree -r --name-only 04fa925e -- app/src/main` 可对照主线，工作树用 `rg --files app/src/main` 加扩展名和目录分组。单独列出变体、构建时嵌入源码和附属服务。

- **应用**　`settings.gradle.kts` 仅注册 `:app`。主线原件有 736 份生产 Kotlin，整合树 `app/src/main` 有 873 个文件，分成 745 份 Kotlin、107 份资源、20 份 assets 和主 Manifest。包根 725 份 Kotlin 中 297 份出现 `@Composable`，其余 428 份仍含导航、事件、系统与业务调用。`designsystem` 8 份中 6 份出现该标记，`gateway` 12 份均为逻辑代码。共用组件、图标、默认参数、辅助功能动作和调用点都要展开。
- **资源和变体**　`res` 含 87 个 drawable、8 个 XML 配置、10 个 values 资源、部件布局与图标各 1 个。`assets` 含许可 18 份及网页扩展脚本和声明。`debug`、`preview` 各有一个资源文件，`release` 另有资源与 Manifest。核对 `app/build.gradle.kts` 的 ABI、包名、运行时生成源和发布开关。单元测试及设备测试单独映射，不作为用户入口。
- **系统入口**　主 Manifest 声明 51 个权限节点，生产组件有 5 个 Activity、1 个别名、8 个服务、5 个接收器、1 个文件 Provider。另一个 Provider 节点要求移除 Firebase 初始化器。`release` 再声明 1 项权限、更新服务与 APK Provider。合并依赖后的 Manifest 需按变体复查。另查动态接收器、Activity 返回结果、应用链接、通知操作、锁屏、磁贴、部件、权限返回、服务断连、进程重建及重启。
- **后台触发**　`RelaySyncWorker`、`AppUpdateCheckWorker`、`AppUpdateFetchWorker`、`MobileConnectorWakeWorker`、`RetryAfterCoroutineWorker` 分开核对。一并查 `RelaySyncJob`、`AppUpdateService`、前台服务、广播、闹钟、Firebase、定时器、订阅、焦点和生命周期。区分声明、实际调度、可恢复执行和仅用于清退旧任务的路径。
- **手机与宿主桥接**　`gateway/runtime/runtime_payload.py` 的 `mobile_files` 装入 8 份 Python 和 1 份插件 YAML，包括 `boot.py`、`cli.py`、`phone_accounts.py` 和 `phone_documents`。另有 `gateway/phone-shell/worker.js` 与 `PhoneShell` 的 WebMessagePort，`web-comment-ext/content.js` 与 `WebCommentBridge` 的 GeckoView 通信。`embedRuntime` 还引入四个原生库、运行时归档及外部依赖。制备、校验、测试和发布脚本没有应用入口，另记构建依赖，不计为运行时联网。上游 Hermes、SDK、系统服务和浏览器内资源请求须保留边界证据。
- **端点和归属**　从 `Api`、`NativeGateway`、`NativeGatewaySocket`、各专用 Client、WebSocket、HTTP、浏览器、Binder、文件与内容提供器、密钥库、数据库及外部 Intent 反查所有调用。`relay/server.py`、`relay/ledger.py` 是另行部署的服务，`verify_connector.py` 是探针。须区分手机直连第三方、所选 Hermes 代连第三方、本机 Hermes 回环、远端自托管、云端和推送中继。`localhost` 或使用缓存都不能单独证明端到端离线可用。

### 建账规则

1. 每个具体动作给独立键，回挂本页编号，记录入口符号及位置、承载对象、动作或事件、目标、选择值和身份条件。点按、长按、滑动、拖动、双击、键盘、无障碍、菜单、返回、链接参数、系统回调、自动刷新和后台任务逐个编号。同一按钮切换不同动作时拆行，开与关、每个枚举值、接受与拒绝、首次与重试、取消与撤销也拆行。动态列表用实际命令、能力名、供应商或选项键展开，不能用一条「全部支持」代替。用户创建的无限对象保留实例键维度，记录取样范围。
2. 动作、条件分支、传输端点及测试采用多对多关联。一条动作可有本地缓存、手机本机实例、远端实例、第三方、系统或混合路径。同一接口由多个入口使用时保留每一个动作。回调从组件参数追到调用者、状态所有者、权限检查、实际读写与结果呈现。检查空实现、参数丢弃、只读缓存、仅测试调用和仅协议有定义。反向从每个端点、原生桥、存储写入和系统事件查回触发者，无触发者单列原因。
3. 每个分支记录执行方、数据去向、前置权限、网络探测和状态来源、离线首显、刷新条件、并发去重、超时、错误界面、取消与恢复、回执和幂等依据。联网分支逐验无网、弱网、高延时、断流、切网、计费网络、仅局域网、后台受限、登录失效和恢复。纯本地动作记录无请求证据，检查关网后仍可用且不等待网络。系统选图器、文件源、识别和合成语音等可能转交联网服务，单列系统侧依赖。
4. 对照源码清单逐文件登记「包含动作、只承载数据或调用、被动资源、外部依赖、仅测试或待归属」并给证据。核对遗漏触发器、孤立端点、无结果分支、未验条件及未覆盖源码。粗检整合快照中 `onClick` 赋值 1,799 处、`pointerInput` 调用 34 处、`rememberLauncherForActivityResult` 43 处，`newCall` 或 `newWebSocket` 67 处。这些文本匹配混有转发和默认值，也会遗漏尾随 lambda、间接调用及 SDK 内部访问，只作差异排查线索。
5. 每项保存证据版本、验证方式、设备和权限范围，分开记录源码可达、组件、合成数据、隔离服务、真实第三方、真机及正式升级。对账时逐项查缺少调用、缺少执行位置、缺少离线行为或缺少证据的记录。按对象和页面汇总仅供导航。

## 本轮运行观察（历史基线：`1.0.8-debug（47）`）

- **历史基线**为整合中的 `1.0.8-debug（47）`，Android 14 / API 34、x86_64 隔离模拟器。390dp 浅色冷启首先到本机模型服务，未填密钥时启动不可用，切远端后地址未填时继续不可用。320dp、字体 1.6 倍、深色下本机标题末字单独换行，模型尾部不可见，固定关于区遮到启动按钮下沿，可滚动。运行中切换浅深后状态栏图标仍保留旧颜色，冷启可恢复。
- 运行验证代理报告，同版本合成本机配置首次启动失败，保留配置重试后进入双页设置，选森林深色，再走三步会话提示，实际进入空会话与侧栏。`EmbeddedGatewayDeviceTest` 使用锁定的真实引擎和合成模型，已验证发出消息与读取结果。该结果不覆盖真实模型、真实用户数据、外部站点、ARM 真机或正式升级。
- 已观察到部分组件与设备用例通过，涉及配色、主题包、RTL、命令面板、授权编辑、审批、会话进入与返回、输入区域和阅读隔离。组件直接注入状态不能替代从真实入口到结果的验收。运行总进度由[开发交接](handoff.md)汇总。文中静态断点保留调查时条件，后续修复须补新入口和复验证据。

### `2026-12-30` 阶段增量（`d25abef3`；冻结个人包 `53` = `c7a0971b`）

- 门禁：远端 Linux Gradle `ktlintCheck` + `reviewKtlintBaseline` 绿、`362` 套件 / `3,313` 项（`0F/0E/0S`）、`UI_COPY_AUDIT=5400 FLAGGED=0`、`XML_PARITY_OK`（ZH/EN/AR 各 `716` 条）。
- API 34 定向与升级/性能：`GuideVisual*` `8/8 PASS`（`655×1456` `2745ms` vs `1080×2400` `8840ms`，`max_dx=2px`/`max_dy=3px`，敏感页 `prod_blocked=true` `932ms`）、`PhoneControlReturnDeviceTest` `3/3 PASS`、`TouchYieldRealInteractionDeviceTest#scenario6` `1/1 PASS`；`#1310` 隔离冷升（`45ff0729 → d25abef3`，`shared_prefs 3/3`、`crash_bytes=0`）；`#1312` 交错冷启动 A/B 首冷中位 `6274.0ms` vs `7860.0ms`（`-20.2%`）、重复冷启中位 `5142.0ms` vs `5327.0ms`（`-3.5%`），**仅测 API 34 软件渲染模拟器首帧 `TotalTime`，下一轮性能取证覆盖可交互聊天/输入框就绪、长历史滚动与附件加载**。
- 真实模型与边界：W8 `phone_calendar` 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行（非真实系统闹钟响铃）与撤权返回 `authorization_revoked`；W9 Check 0 与 Phase A PASS，**Phase B 未通过**（`passed=false, score=15`，5 次额外点击、`Resume` 未清 `paused_by_user (user_touch)`、`Touch dete...` 英文截断、Chrome 未开、`no_payment_executed: true`，录屏仅留本地，独立分支修复中）。冻结包 `53`（`c7a0971b`）SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`，签名授权仅限 `53`，禁止公开发布。
