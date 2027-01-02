# Hermes Android 唯一主规格与全量覆盖矩阵

> **单一来源**：合并原全量任务书（`docs/desktop-feature-parity.md` @ `46c991a`）、原用户任务目录（`docs/product-capabilities.md` @ `bfde05ed`/`9fd1445`）与覆盖矩阵。 构建号与 `minSdk`/`targetSdk` 以 [`app/build.gradle.kts`](../app/build.gradle.kts) 为准，实时基线与分层结果见[开发交接](handoff.md#当前状态)，公开版本见[发行说明](../RELEASE_NOTES.md)。
> **边界**：发布构建保持 `isMinifyEnabled = false`。禁止用上方摘要或陈旧快照覆盖下方范围、盲审隔离规则或任务目录。 原静态看板、固定 32 角色派工表、全员通读/穷举登记条文及旧构建 `47` 实盘计数已退役，详见 Git 历史。

## 核心规则与盲审隔离

### 独立功能盲审隔离规则

- **零上下文隔离**：分派独立功能盲审时，**禁止**向盲审代理提供本文件带答案的总表、既有清单、差异结论、交接或对话记录；仅提供原始产品目标、官方（最新稳定版 Desktop/Dashboard/Gateway/Connector）与 Android 源码位置及工作边界，先独立产出清单，再由另一代理合并查漏。
- **七组必填字段**：`身份与来源`（唯一编号/模块/官方依据/源码位置）、`实际契约`（方法/参数/默认/分页/更新删除取消/错误/事件）、`适用条件`（OS/连接/版本/账号/授权/前后台）、`Android 现状`（入口/调用链/缺参/限制及来源）、`方案`（原生等价/替代路径）、`验收`（真实任务/终态/边界/分层记录）、`跟踪`（状态/缺口/下一步/复验条件）。

### 范围、交互、提示词与验证口径

- **防遗漏**：功能范围取官方最新稳定版、A–X、移动端连接器与独立调查发现的并集；优先级只定顺序，禁自定 MVP。查询≠增删改执行，手动≠自主连续调用，模拟/替身≠真实环境验收；浏览器 OAuth 补齐原生发起、回调与恢复；未完项保留编号、缺口与复验条件。
- **移动端体验与信息架构**：竖屏触摸单手优先，禁以常驻传统 Scrollbar 引导一般内容浏览；保留草稿、附件、阅读位置，慢响应不覆新状态。顶层分为：**会话**（最近/工作组/项目/归档）、**收件箱**（审批/澄清/结果/异常）、**工作空间**（任务/指挥中心/成果库/文件/自动化）、**设置**（账号套餐/连接服务器/Agent/模型/记忆/能力中心/消息渠道/外观交互/语音通知/高级[Git·Worktree·终端·Webhooks·诊断日志备份]）。
- **客观系统提示词**：仅注入真实客观 `<device>` XML（如 `<platform>`/`<locale>`/`<timezone>`），禁在提示词或工具描述中写工具偏好、固定步骤、先查/先问/主动回读或次数限制。核对 `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt` 预览与首轮发送一致。
- **限制来源复查（八类）**：① Android 强制、② 上游真实限制、③ 官方协议、④ 三方平台、⑤ 分发渠道、⑥ 用户策略、⑦ 客户端自引入、⑧ 工程未解。前六类须写版本、证据与替代路径；后两类须消除或改为可配置。重点核查 5 分钟授权、25 秒窗口、强制停留/新会话、锁屏全撤、固定次数/大小、禁后台、只读配对与手动进设置。
- **十层验证与六态（入口调查与实现验收分开）**：`L01` 源码｜`L02` 编译｜`L03` 单元｜`L04` 集成｜`L05` 模拟器(API 34+)｜`L06` 原版 Hermes｜`L07` 真实模型｜`L08` 外部服务｜`L09` 真机(ARM64)｜`L10` Release；各层不可替代。功能状态仅允许六种：`完整实现且验收通过`、`已实现但仍待验证`、`部分实现`、`尚未实现`、`经证实的平台或上游限制`、`需要用户提供的外部资源或授权`（禁“基础具备/预留接口/典型通过”充完成）。
- **任务表与网络审计**：下表 `入口` 为 `可达`/`条件`/`待核`/`断点`；`执行位置` 含 `手机`/`系统`/`实例`/`机内`/`外部`/`中继`。按独立动作键记账（多对多关联分支/端点/测试，追到调用者与实际读写，离线首显与异常分支单列，区分证据版本与设备权限）；明细统一维护于 `docs/feature-audit/facts/*.jsonl`。
- **署名、隐私与发布边界**：非官方声明、Nous Research/Hermes Agent 致谢、用户主动外链、六段缘起与许可不得删除（细则见 `docs/design-system/plain-language.md` 与 `THIRD_PARTY_NOTICES.md`）。独立完整改动验证后小步直推 `main`，临时产物用完即清，正式发布须完成目标提交全链路校验并获新明确授权。

### 架构、技术栈与历史对账补充

- **系统基线**：Android 14（API 34）为最低版本并须持续覆盖；停止 Android 13 及以下兼容开发/测试，按设备能力接入 15/16+ 新特性。保留有效用户数据迁移与原版 Hermes 必需协议兼容。
- **原生与演进**：沿用原版协议与配置，不修改生产 Hermes 或打补丁；实验用隔离实例与合成数据。按依赖变更、维护周期或实际收益推进技术升级（见 `docs/technology-evolution.md` / `docs/technology-inventory.md`），替换实现须迁完调用方并清旧路径。
- **历史对账**：核查公开仓库全部分支、提交与 PR（含未合并/关闭）的实际差异与现码状态，关联矩阵编号整合复验，已淘汰者记明依据；全历史对账未完前继续推进，完成后转增量，不改写正式历史。

---

## 用户任务与业务边界

<!-- TASK_CATALOG_START -->

### 连接、身份、首次使用与套餐（A、B、X）

接入 Dashboard/Webapp、Gateway、Nous 官方账号、官方 Cloud/Hosted Plan、SSH、自托管、本机运行环境及自定义地址。分离六类身份（Nous 账号、模型提供商、Dashboard、实例、SSH、手机设备配对），防跨账号/服务器/会话串用。多服务器登记/编辑/切换/独立配置、多 Gateway 管理、能力发现、版本与协议兼容、自动/手动重连、退出与移除。Nous 及适用 OAuth 优先 Android Custom Tabs/官方 SDK 自动回调，保持视觉连续并恢复原操作，支持取消/重授权/多账号。Account & Plan：Free 与付费套餐比较/升级/订阅管理、一次性购额度、自动充值开关与阈值、支付方式、当月消费、默认/当前月度支出上限、重置时间与消耗记录，按真实接口/Portal 发起并同步，区分订阅/托管实例/模型额度。Onboarding 与功能发现覆盖首次连接、托管/自托管、提供商、首个 Agent、必要权限、基础偏好、首次聊天与新版介绍，采用可跳过/可重看的 Coach Marks、Spotlight、Tooltips、Guided Tour 与渐进披露。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| AC01 | 条件 | 手机、实例、外部 | 首启或切换服务器时选本机、远端，输入地址，发现登录方式，取消或重试 | `ConnectionHeader`、`NousLoginScreen` → `HermesLoginProtocol.fetchAuthProviders`。按站点提供的方式走浏览器回调或密码登录。核对取消、回到应用、站点不支持和会话失效。 | `NousBrowserLoginTest`、`LoginTabsDeviceTest` |
| AC02 | 可达 | 手机、实例 | 服务器列表新增、改名、长按管理、登录次要服务器、切换、退出或移除 | `ServerSwitcher`、`ServerManagement` → `DashboardSessions`。`Wave2WorkspaceController` 刷新各自健康状态与云主机。切换、忘记凭据、移除站点与退出当前账户的范围各异。 | `SavedServerSwitchTest`、`ServerDiscoveryReadsTest` |
| AC03 | 条件 | 手机、机内、外部 | 在手机启动 Hermes，配置模型服务、发现模型、账号登录、重新连接、停机或移除配置 | `PhoneGatewaySheet`、`PhoneAccountLogin` → `PhoneGateway` → 独立进程 `gateway/GatewayService`、`RuntimeWorker`、`ProviderVault`。更换或停止会中断任务。清除所选服务配置与密钥保留会话。区分运行 Hermes 的设备与实际推理地点。构建开关 `-PenableStandaloneRuntime=true` 下另提供默认关闭的用户显式 opt-in 双 UID 独立运行时入口（`StandaloneRuntimeEntrySheet` → `StandaloneRuntimeSessionHost`），独立空间绝不自动迁移个人资料；默认单包 `:hermes` 不受影响。 | `EmbeddedGatewayDeviceTest`、`PhoneAccountDeviceTest`、`StandaloneRuntimeSessionHostTest`、`StandaloneRuntimeProductionEntryDeviceTest`、`StandaloneRuntimeDisabledTest` |
| AC04 | 条件 | 手机、实例 | 工具目录 `GatewayConnections` 管理地址、测试、主服务器、最近使用和启动策略 | `cc7e3969` 已补齐 `GatewayStartupPolicySnapshot`、`normalizeGatewayStartupOriginKey`（trim 前控制字符/格式拦截）、`saveLaunchPolicy`/`launchPolicy`（`Locale.ROOT`）、仅候选 `hasCredentials` 探测、`resolveStartupServer` 接入 `DashboardSessions` 冷启 `init`（受 `!site.isCleartextHttp` 限制、保留手机模式、零会话中切换）、`when (conn.kind)` 优先、`mirrorLaunchPolicy` 活跃会话校验、预调用 `nextRegistryEpoch()`、空注册表守卫及 `LaunchPolicyCard` `formatLaunchTargetPreview`。真实多服务器冷启仍待实测。 | `GatewayConnectionTest` |
| AC05 | 条件 | 手机、实例、外部 | 同页配置、移除 SSH 隧道，发起或解除 Gateway OAuth | `GatewayConnectionScreen`/`ParityGatewayRouting` 已接入 `getOAuthStatus`、`completeOAuth`（回调 URL 遮罩、禁复制/剪切及 trim 前 ISO 控制字符拦截，`aac4b99a`）、`getSshTunnelStatus` 与 `disconnectSshTunnel`；`SwitchViaSshTunnel` 先更新隧道状态并明确本地直连与隧道连接区别。真实远端 Gateway OAuth 回调与 SSH 主机仍待实测。 | `GatewayConnectionTest`、`ParityRouteHandlersTest` |
| AC06 | 条件 | 手机、实例、外部 | 设置查看云主机，工具目录刷新、唤醒、连接云端 Agent | `CloudMachinesPanel`、`MultiServerAndCloudClient`。现码 `ParityGatewayRouting.connectCloudAgent` 已校验 `dashboardUrl`（`parseDashboardServer`）、核对列表与切换票据、写入服务器并调用 `dashboard.switchTo`（含取消/未授权/错误分支）。真实云实例连接仍待外部实测。 | `ServerDiscoveryProtocolTest`、`GatewayConnectionTest` |
| AC07 | 条件 | 手机、实例、外部 | 工具目录 `AccountPlan` 查身份、免费额度、订阅、消耗、限额与恢复时间，打开官方 Portal | `AccountPlanScreen` → `AccountBillingClient`。现码 `ParityWorkspaceRoutes` 已将 `signInNous`/`reconnectNous` 路由至 `Providers("nous")`，`AccountPlanScreen` 以 `billingRefreshFailed`/`subscriptionRefreshFailed` 与 `lastError` 保留旧值并区分刷新失败与零余额。真实 Nous 账号与 Portal 仍待外部实测。 | `AccountBillingTest` |
| AC08 | 条件 | 手机、实例、外部 | 预览变更套餐、升级或计划变更、恢复订阅、单次充值、设置自动充值与额度续用 | `ParityAccountPlanRoute` → `previewSubscriptionChange`、`upgradeSubscription`、`startTopUpCharge`、`pollChargeStatus` 等。核对额外验证、幂等、拒绝及外部支付回执。免费入口调用 `provisionFreeTier`，`submitFreeTierChallenge` 等只有客户端方法证据。 | `AccountBillingTest` |
| AC09 | 条件 | 手机、实例 | 首次向导、跳过、重看、场景提示与版本介绍 | `ProjectWelcome`、`FirstLaunchSetupDialog`、`OnboardingFlowScreen`、`OnboardingStore`、`OnboardingRpcClient`、`FeatureDiscoveryOverlay`、`ChatGuidance`。按 `#1976` 复核现码：旧 `ce93afc8` 三项断点（向导假改名、授权统一跳 `MobileGrants`、本机连接跳 `AccountPlan`）均已随向导重构清除——当前无向导改名输入（`onManageBot` 进真实 `ProfileSettingsBot`），系统权限直调 runtime/`SystemPermissionRouter`/Health Connect（仅 Bot 授权入口去 `MobileGrants`），本机选择调 `dashboard.showPhone()` / `dashboard::chooseAnother`（无处跳 `AccountPlan`）。待外部/真机验：真实 Gateway `onboarding.state`、Bot 新建/改名与真机权限弹窗（注：`OnboardingFlowScreen.kt:160-161` 两行硬编码中文为低优先润色）。 | `OnboardingTest`、`DesignIntegrationDeviceTest` |

### 模型、提供商与推理（C、D、T）

提供商逐项核实（禁以通用 URL 表单替代专属接入，不凭名称宣称官方支持）：OpenAI、Anthropic、Google Gemini、Vertex AI、Azure OpenAI、AWS Bedrock、xAI、DeepSeek、OpenRouter、Groq、Mistral、Together AI、Fireworks AI、SiliconFlow、阿里云百炼、火山引擎、腾讯云、百度智能云、智谱、Moonshot/Kimi、MiniMax、Ollama、LM Studio、自托管推理、OpenAI Compatible、Anthropic Compatible；每家按实际支持预设地址、认证/OAuth/SDK、区域/项目 ID/部署名/API Version/API Mode、多账号多凭据、模型发现/手动添加、能力识别、诊断与失效恢复。模型与推理：会话即时切换与实际生效状态、全局默认与会话分离、收藏/最近/搜索/分组/能力标签/上下文窗口/价格与额度；每模型独立推理强度、快速模式、偏好记忆、推理块、缓存影响、回退策略与主模型更换后的辅助依赖提示；子代理可继承或独立配置模型/提供商/凭据/推理/并发/超时；逐项覆盖标题生成、压缩、输入建议、图像理解等辅助任务独立配置（保留原生任务规划）。用量统计与成本：核实 Token 总量/输入/输出/缓存/缓存命中率、费用估算与实际费用、模型调用数、会话数、工具与 Skills 频率、模型/Agent/提供商分布、时间范围/趋势、上下文占用、生成速度与额度关联；区分估算与结算，缺失数据不得伪造为零；支持聊天状态栏指标选择/排序/显隐。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| MD01 | 条件 | 手机、实例、外部 | 工具目录 `Providers` 选服务与区域，校验凭据，保存、验证、激活或删除端点 | `ProviderCatalog`、`CatalogSetupDialog`、`CustomEndpointEditorDialog` → `ProviderManagementClient`。按当前档案区分 API Key、兼容接口、Azure 部署与版本、Vertex 项目与地区、Bedrock 区域等。预设目录、可用账户、实际模型列表和真实推理分开查。 | `ProviderManagementTest` |
| MD02 | 条件 | 手机、系统、实例、外部 | 同页授权、设备码或浏览器返回、提交授权码、取消轮询、切换或移除账户与密钥池条目 | `OAuthSessionDialog`、`pollOAuthSession`、`listOAuthAccounts`、`addCredentialPoolEntry`、`removeCredentialPoolEntry`。核对失效、撤销、凭据轮换与更换档案后的作用范围。 | `ProviderManagementTest` |
| MD03 | 条件 | 手机、实例 | 创建或编辑 Bot 默认模型，在首轮和已有会话选择提供商、模型、推理强度与审批 | `BotCreationModel`、`ProfileSettingsEditor`、`FirstTurnChoices`、`SessionChoiceBar`、`SessionChoiceReviews`。按目录、权限、运行状态和可选强度显示，核对提交回执及回读。按 `#1976` 复核现码：`ModelCatalogPickerSheet` 通过 `quotaWatch?.library` 自动绑定 `library?.favorites` 与 `library?.let { it::toggle }`，`BotCreationModel` 与 `ProfileSettingsEditor` 均已传入 `quotaWatch`（注：`ModelAdvancedSettingsScreen` 未传 `quotaWatch`）。真实目录与收藏回读仍待实测。 | `FirstTurnReasoningTest`、`SessionChoiceDeviceTest`、`ModelCatalogDeviceTest` |
| MD04 | 条件 | 手机、实例、外部 | 选择时搜索、刷新目录、查询服务商额度和上下文用量 | `ModelCatalogWatch`、`PickerQuotaButton`、`ProviderQuota`、`ContextBreakdown`。区分令牌窗口、推理计费、供应商限额与 Nous 余额。检查部分不可用、过期读及用户主动刷新。 | `ModelCatalogRefreshTest`、`PickerQuotaRefreshTest`、`ProviderQuotaTest` |
| MD05 | 条件 | 手机、实例 | 工具目录 `ModelAdvanced` 查看主模型，配置回退顺序、重置间隔及每模型快速和推理偏好 | `ModelAdvancedSettingsScreen` → `saveFallbackConfig` 与账户内 `ModelPreferencesStore`。按 `#1976` 复核现码：`SessionModelPreferences` 已分别调用 `defaults.restoreForModel` 与 `overrides.restoreForModel`（清除旧“未见生产调用”备注）。切回模型时的真实请求参数与回读仍待实测。 | `ModelAdvancedTest` |
| MD06 | 可达 | 手机、实例 | 同页按辅助任务设置模型、全局参数与重置，指定委派后端、模型映射、档案路由及 MoA 预设 | `ModelAdvancedClient.setAuxiliaryModel`、`saveAuxiliaryGlobalConfig`、`saveDelegationModelMap`、`saveDelegationProfileRoutes`、`saveMoaConfig`。观察实际标题、压缩、辅助任务与子代理路由，配置保存和本轮生效各验。 | `ModelAdvancedTest` |
| MD07 | 条件 | 手机、实例、外部 | 工具目录 `LocalModels` 查硬件与目录，安装运行时、搜索仓库、下载或侧载，暂停恢复、激活卸载、启停或删除 | `LocalModelsScreen` → `LocalModelsClient`，按连接 origin 访问模型管理端点和作业。区分被管理主机与手机本地 Hermes，核实能力、存储、模型文件与真实推理。 | `LocalModelsTest` |

### Bot、群聊、并行工作与项目（I、J、K）

Agent 创建/编辑/删除/重命名/头像/配色/人格/记忆/模型/技能/工具/插件/配置/隐藏/排序，独立作用域且可不打断当前聊天配置其他 Agent；长按头像快捷面板展示模型/状态/任务并直达新建/切换/任务/记忆/能力/统计/导入导出/更多设置。多 Agent 并行会话、快速切换、工作组、并行工作区、独立复核、子代理状态与干预停止，以及项目关联隔离。官方 Agent 分发格式须与桌面、CLI、聊天命令互通，覆盖 Persona/Skills/Memory/Cron/Plugins/Settings/外观/主题/布局；支持完整/选择性导出、导入预览、依赖检查、冲突处理、跨实例迁移、复制、模板、分享与导入后运行检查；剔除密钥，个人记忆/用户画像及其他个人数据由用户明确选择（断点见 `AG05`）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| AG01 | 可达 | 手机、实例 | 消息页新建 Bot，设置标识、称呼、职责和模型，确认后打开对话 | `BotCreateScreen` → `BotCreation`、`BotProfileStore`。核实重名、部分创建、创建成功但名单未刷新、模型待确认。新私聊经 `openBotDraft` 核验登录、授权代次及 `canStartChat`。 | `BotProfileFreshnessTest`、`BotProfileDraftDeviceTest` |
| AG02 | 可达 | 手机、实例 | 设置管理其他 Bot，编辑称呼、描述、自动生成描述、SOUL、模型，隐藏、排序、配色、改名、删除 | `BotManagementScreen`、`AgentLifecycleEditorScreen` → `BotProfileClient`、`AgentDistributionClient`。称呼与档案标识分别保存，UI 元数据有修订号。核对默认档案保护、未保存编辑、当前对话及授权失效。 | `BotProfileDraftDeviceTest`、`AgentDistributionTest` |
| AG03 | 条件 | 手机、实例 | 长按聊天头像或管理列表的 Bot，查状态、新聊、打开模型、任务、记忆、能力、统计、分发或设置 | `AgentQuickPanelSheet`、`resolveBotManagementCallbacks`、`agentPanelActions`、`agentPanelModel` 将 `owner: TaskOwner` 显式传入各目标动作并按 `belongsToAgent(owner)` 筛选状态（含 `OFFLINE`/`WAITING_ATTENTION`/`WORKING`/`HIDDEN`/`IDLE`）。选 B 管理时保持 A 正在聊天仍须持续回归。 | `AgentAndSubagentWiringTest`、`ParityWiringTest` |
| AG04 | 条件 | 手机、系统、实例 | 选单个 Bot 的静态头像、GIF、动态 WebP 或轮播，配置播放条件与恢复默认 | `ProfileSettingsAvatar`、`BotAvatarBook`、`AvatarSettings`。区分服务端头像、本地素材与显示偏好。验证更换、移除、播放阶段和跨账户隔离。 | `AvatarSettingsTest`、`AvatarDeviceTest` |
| AG05 | 条件 | 手机、系统、实例 | 管理 Bot 导出选定档案或分发包，检查内容、保存归档，按目标名导入并校验 | `AgentDistributionScreen` → `downloadProfileArchive`/`exportDistributionBundle`/`importAndVerifyProfile`。官方分发包须与桌面、CLI、聊天命令互通，覆盖 Persona/Skills/Memory/Cron/Plugins/Settings/外观/主题/布局，剔除密钥，个人记忆/画像/个人数据均须显式选入，含跨实例迁移依赖检查与冲突处理。按 `#1976` 复核现码：`BotArchiveImport` 已通过 `ReviewedAgentArchive.prepare` 两次调用 `inspectTarGzForImport` 执行预检与清洗后复核（清除旧“未见生产调用”备注）；跨桌面/CLI/聊天命令互通与导入后实际推理仍待外部实测。 | `AgentDistributionTest` |
| AG06 | 条件 | 手机、实例 | 新建群、复用群模板，从私聊邀请成员或接受工作组提案，准备分工、材料和首条消息 | `NewGroupScreen`、`HostedGroupInvite`、`WorkgroupMaterials`、`WorkgroupDraftStore` → `HostedGroups.deliver`。区分本地筹备、服务端建群、消息确认。可复用角色配置与本次项目材料分开。失败重开核对已创建房间和待发送意图。 | `GroupMessageDeliveryTest`、`WorkgroupReplyRecoveryDeviceTest` |
| AG07 | 条件 | 手机、实例 | 群内 @ 成员、引用跟进、查看发言者、分工、接力、工具与结果，长按附件，继续讨论 | `BotMentionOverlay`、`HostedGroupTimeline`、`GroupFollowUp`、`GroupActionCards`、`continueGroupDiscussionRoom`。按房间、事件、线程和成员权限取数，核对中断重放、重复投递与来源跳转。 | `GroupRepliesTest`、`GroupReplyDeviceTest` |
| AG08 | 条件 | 手机、实例 | 群成员和群管理修改成员、目标、共享笔记、路由方式、负责人，改名、停群、解散，关联或撤销其他服务器成员 | `HostedGroupMembersSheet`、`HostedGroupContextSheet`、`HostedGroupManageDialog` → `HostedGroupProtocol`。按群主与服务器声明能力开放，跨服另验对端登录、配对及撤回。外部更新后防止旧草稿覆盖成员或上下文。 | `GroupMessageDeliveryTest`、`GroupResultNoticeTest` |
| AG09 | 条件 | 手机、实例 | 从历史消息创建分支、切换分支、比较原回答与多个方案、重试某一路、回到来源 | `MessageBranchAction`、`ParallelDirectFork`、`BranchSwitcher`、`HermesWorkspace.Plans` → `ParallelStore`、`ParallelBranches`。保留来源会话、行号和分叉快照，分支成功与问题已发送分别核实。 | `RewindCandidatesTest`、`RewindReplyTest`、`ReplyContinuityDeviceTest` |
| AG10 | 条件 | 手机、实例 | 让两个 Bot 对同一材料独立评审，再对照结论 | 现码 `ConversationTools.onReview` → `groupWorkgroup.openIndependentReview(task)` → `RootGroupWorkgroupOverlays` → `IndependentReviewDialog` 已打通双 Bot 独立评审发起、执行与对照流程（`reserveReview`/`startNative`/`onReturn`/`onOpenReviewer`）。待真实多 Bot 服务与归档端到端复验。 | 补验从材料选择到两个独立目标和结果归档 |
| PJ01 | 可达 | 手机、实例 | 项目入口切换归属、搜索、从目录建项目、修改资料或目录、归档与恢复 | `MobileProjectsScreen` → `ProjectEditor`、`ProjectChange`。区分发现的目录和已保存项目。写后重新核对目标和版本，未确认状态允许重新检查。 | `ProjectSharingTest` |
| PJ02 | 条件 | 手机、实例 | 在项目中开私聊、整理已有会话归属、查看目录及文件、变更项目共享成员 | `ProjectOrganizer`、`ProjectSessionCreation`、`ProjectFilePane`、`ProjectSharingSection`。整理限制同一 Bot 私聊，共享保存替换完整名单，目录可见范围随之变化。首发失败保留原稿。 | `ProjectSharingTest`、`WorkspaceFileTest` |
| PJ03 | 可达 | 手机、实例 | 在阶段群记录决定、行动与验收条件，从多个阶段生成交接单并加入下次会议材料 | `ProjectDecisionEditor`、`WorkgroupDraftStore` → `ProjectHandoffPicker`、`WorkgroupMaterials`。核对原事件、来源文件、访问权与再次验证结果。交接先进入会议草稿。 | `WorkgroupReplyRecoveryTest`，补验跨阶段交接 |

### 对话、输入、排队与恢复（E、H）

流式回复、Markdown、复杂表格、数学公式、代码块/高亮/复制、文件引用、富媒体、多附件组合、工具详情/折叠/推理/任务阶段进度。引用/编辑/重试/重新生成/复制/分享/分支/历史节点继续、独立草稿/隐藏会话草稿/失效会话草稿救援、阅读位置与手动已读未读、跨设备同步；历史分页、跨会话全文与 ID 搜索、外部会话导入、批量整理、归档撤销与恢复；可选自动归档（1/3/7/14/30/90 天及已有自定义值，置顶豁免、共享配置）。下一条输入建议、历史输入复用、快捷指令带附件、可操作引用与保留选区；逐一核对 Interrupt/Queue/Steer、`/btw`、`/background`、`/goal`、`/loop`、`/moa`、`/retry`、`/stop`、`/discard`。运行/压缩/待审批期间插话与附件、队列编辑/删除/暂停/恢复/单条执行/顺序合并、不同作者与模式隔离、后台回流与跨设备队列同步；区分停止当前回合/整个任务/后台进程/子代理。Gateway 重启/进程回收/未确认发送/图片恢复/丢失回合处置与防重复提交，禁固定次数或短时窗口压缩能力。错误恢复区分模型/提供商/Endpoint/认证/账号/支付/额度/限流/网络/流连接/Gateway/本地运行时/磁盘/工具/权限错误，提供针对性原地重试/换模型/重登/额度/日志/草稿恢复与核对部分副作用，避免确定无效重试与返页自动重发；有可信 `Retry-After` 时显示本地时间、剩余时间与倒计时，可选恢复后单次重试并随时取消，明确跨会话/重启/撤权/换号行为。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| CH01 | 待核 | 手机、实例 | 新建、切换或续接私聊，编辑文字、引用和附件，恢复未发内容 | `ChatState`、`SessionState.bindDraft`、`ComposerDraftStore`、`PendingDraft`、`LegacyDraftRecovery`。本机草稿槽与服务器会话按创建键衔接。核对隐藏、只读、会话失效、离线、进程回收与旧草稿救回。另验收起键盘后快速输入的字符顺序、非英文组合及选区。 | `ComposerEditingDeviceTest`、`EditorIsolationTest`、`InputReentryDeviceTest`、`RecoveryBoundaryTest` |
| CH02 | 条件 | 手机、实例、外部 | 发送首条与后续消息，观察流式分段、工具、进度、推理、图片和最终回答 | `ChatComposer` → `startNative`、`NativeGateway`、`NativeTurn` → `MessageFeed`、`OrderedAssistantParts`、`finalOutputAction`。`PhoneContextPrompt` 与 `MobileReadingPreset` 核对原生新会话首次发送和预览，另验已创建会话、另一端先发、取消首发及纯文本连接。核对上传和创建回执、重连续读、重复事件、部分结果及未确认发送，不能因历史重载把同一回复再追加一次。 | `NativeTurnTest`、`LiveTurnMergeTest`、`ReplyContinuityDeviceTest` |
| CH03 | 待核 | 手机、实例、外部 | 使用输入建议、历史输入、长文粘贴和媒体预览 | `ComposerHistory`、`HistoryPreview`、`CrossDeviceInputHistorySheet`、`ComposerSmartPaste`、`DraftDocumentPreview`。默认不记输入历史。主动开启后只在普通文字提问被接收时另存，跨端同步另选。一次读取不自动重试。Ctrl + ↑ 或 ↓ 预览，Ctrl + → 追加。长文可转为附件、查看或还原。外链媒体另取同意。核实跨端权限、断网重开、本机存储、取消和撤权。 | `ComposerHistoryTest`、`ComposerHistoryDeviceTest`、`ComposerPasteDeviceTest`、`PromptSuggestionTest`、`ExtendedMermaidAndMediaTest` |
| CH04 | 条件 | 手机、系统 | 保存任务模板、选目标 Bot、补材料和附件后放进草稿 | 工具目录 `TaskTemplates` → `TaskTemplateDialog`。读取时按授权筛选，先经 `attachments.importUri` 暂存文件、校验 `stillAllowed()`，再通过 `routing.place(destination, draft, staged.toList())` → `placePrivateDraft` 写入目标草稿，失败时在 `finally` 清理暂存文件。须在只读、存储失败和跨 Bot 下持续验收。 | `SideDraftSafetyTest`，补验模板落入指定草稿 |
| CH05 | 可达 | 手机、实例 | 选文引用、引用原消息、返回原文，跨会话选摘录 | `MessageReplyViews`、`ReferencePicker`、`SessionReferences`。结构化引用依赖会话及服务能力，原文上限和纯文字转入有别。移除或替换时保留原草稿与附件，发出前重新看来源和目的地授权。 | `MessageReplyTest`、`ConversationAccessTest` |
| CH06 | 条件 | 手机、实例 | 编辑已发提问、从历史重来、撤销一轮、重试或改为分支 | `InlineRewrite`、`InlineEdit`、`RewindReply`、`SprintWorkspaceController.undoLastTurn`、`startFork`。区分原会话截断与新分支，核对历史指纹、物理会话、目标行、任务代次和历史刷新。 | `RewindReplyTest`、`RewindCandidatesTest`、`TargetedReplacementTest` |
| CH07 | 条件 | 手机、实例 | 回复进行中排队、插话、补图、长按拖动重排、编辑、删除、暂停、恢复或单条运行 | `RunningInput`、`ImageSteerDialog`、`QueueDeckGesture`、`ComposerQueueControls`、`QueueAndStop`。本机有引用、附件、暂停或插话待确认时，普通文本路径会改为排队或另选补图。手动运行非队首会先移动条目。核对来源、顺序、保留附件及运行后剩余项。 | `SteerImageHistoryTest`、`LegacySteerSearchDeviceTest`、`SideDraftSafetyTest` |
| CH08 | 待核 | 手机、实例 | 查看服务器待发、改正文或改为插话，恢复、取消或处理状态不明条目 | `QueueWorkspace` → `ServerQueueDialog`，另有 `QueueExecutionController`。先读服务器快照与 epoch，保留编辑回执。现码复核（Wave 29）：`RunningInput`（手机本地排队/插话偏好）与 `BusyInputMode`（远端 `display.busy_input_mode` 镜像）职责分层且文案明确区分，未见代码冲突；仍保留 `待核` 等真实实例实测各自对新输入的影响。 | `ServerQueueTest`、`NativeCommandReceiptTest` |
| CH09 | 待核 | 手机、实例 | 输入斜杠选择命令、直接键入并发送，使用别名或参数 | 菜单和键入共用 `SlashCommandSpec`、`ComposerCommand` 和目标权限检查。`/title` 编辑标题，`/timestamps` 控制消息时间，`/history` 进入时间线，`/handoff` 读取可用接收渠道并在确认后请求交接。`/rewind` 选择历史提问，`/retry` 按真实回执区分只查询和再次执行。核对费用、影响范围、附件、引用和过期确认。 | `SlashAvailabilityTest`、`ComposerCommandTest`、`ControlAvailabilityTest`、`ComposerEditingDeviceTest` |
| CH10 | 条件 | 手机、实例 | 用 `/btw` 旁问、`/bg` 后台执行，查看记录与回执，给支持的指令加附件 | `NativeComposerActions`、`SideAttachmentDialog`、`SideAttachmentUpload`、`SideTaskHistoryPanel`。按服务能力、运行状态和待答问题决定可用性。核对部分上传、指令拒绝、后台结果、目录历史和原稿恢复。 | `SideAttachmentUploadTest`、`SideTaskReceiptTest`、`SideDraftSafetyTest` |
| CH11 | 条件 | 手机、实例 | 通过 `/goal`、`/loop`、`/plan`、`/refine`、`/moa` 发起工作，核对生成内容、编辑或暂停继续目标 | `WorkflowReviewPanel` → `WorkflowDispatch`、`GoalControlDialog`。核对目标版本、已有工作流、队列和重放状态。MoA 可看多模型进度、参考输出和汇总。指令预填、提交、二次确认与正式执行分开看。 | `WorkflowReviewTest`、`GoalControlTest`、`CardAChatFeaturesTest` |
| CH12 | 条件 | 手机、实例 | 停止当前轮、整个目标、指定后台进程或指定子代理 | `PendingStop`、`buildGranularStopTargets`、`FourTierStopSheet`。现码 `TaskStop` 仅在 `owner.canRequestStop(live)` 为真时置 `turnRunning = true`，无可用目标时不生成空步骤当前轮选项，`FourTierStopSheet` 展示空状态并可关闭。仍需持续复验终态、未发队列与其他任务隔离。另见 TK03。 | `PendingStopTest`、`StopReviewDeviceTest` |
| CH13 | 待核 | 手机、系统、实例 | 网络、模型、凭据、配额、工具或存储失败后原地恢复，选择一次性定时重试或取消 | `ErrorRecoveryTaxonomy`、`ErrorRecoveryCard`、`RetryAfterScheduler`。`onRetryLastError` 有原生恢复动作时重试，否则读历史，`onInspectPartialResults` 也读历史。现码复核（Wave 29）：`ScheduledRecoveryHost` 已挂载于已登录根壳，WorkManager + 持久化防重 + 崩溃 tombstone + 重启 `INVALIDATE_ON_RESTART` 已接线（无代码断链）；仍保留 `待核` 等进程回收、换服、撤权、新输入、已有副作用与幂等实测。 | `ErrorRecoveryTest`、`NativeReconnectBudgetTest` |

### 浏览历史、搜索、阅读与分享（E、F、G）

提问时间轴：每条用户提问对应导航节点，按需展开、预览、滑动定位、跳到历史继续向前分页、按日期定位、恢复阅读位置，支持重点书签、只看提问、从节点建分支（`F-03`/`RD06`）与联动搜索，无常驻传统滚动条。全局搜索与命令面板：搜会话/消息/Agent/工作组/项目/成果/文件/Skills/工具/插件/设置/模型/提供商/系统操作/快捷命令/定时任务/当前动作，支持中英文、别名、拼音首字母、模糊搜索及分账号最近与使用记录，提供下拉/长按/快捷方式等原生入口；搜“模型”直达 7 目标（当前模型/默认模型/提供商/子代理/辅助模型/用量/余额），搜“导出”直达 5 目标（会话/Agent/记忆/主题/备份）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| RD01 | 可达 | 手机、实例 | 从消息、抽屉、历史或归档筛选私聊、群聊、项目和外部渠道，打开未读或回到上次位置 | `MobileHome`、`SessionSidebar`、`SessionDirectory`、`SessionHistoryLoader`、`ChatReadingPosition`。优先用当前可见的缓存，外部和未知来源检查只读状态，保留向前加载和返回来源。 | `ConversationEntryDeviceTest`、`ConversationBackDeviceTest`、`ReadingIsolationDeviceTest` |
| RD02 | 可达 | 手机、实例 | 在消息行侧滑或长按，置顶、标记已读未读、停止、改名、归档、恢复、删除，清理空会话 | `MessageList`、`SessionSidebar`、`ChatOverflowMenu`、`ArchiveUndoBar`、`SessionMaintenanceDialogs`。抽屉长按置顶与消息行菜单分验。清理空会话须先重查活动、草稿和待批状态，撤销只针对支持的操作。 | `ArchiveChangesTest`、`EmptySessionsCleanupDeviceTest` |
| RD03 | 条件 | 手机、实例 | 会话层 `SessionBatch` 批量归档、置顶、标记、删除或撤销，工具目录 `AutoArchive` 设置不活跃天数 | `SessionBatchController`、`SessionUnreadSyncController`、`AutoArchivePolicy`。预设 1、3、7、14、30、90 天及自定义。现码 `SessionBatchScreen`/`SessionBatchActions` 已按条目自身 `sessionProfile()` 与 `resolveSidebarPhysicalSessionId` 解析归属、保留可空 `unread`，并在 `review()` 拉取新鲜 `BatchSnapshot`。跨档案、撤销已读、置顶豁免与不可撤销删除仍待持续实测。 | `AutoArchivePolicyTest`、`ParityWiringTest` |
| RD04 | 可达 | 手机、实例 | 消息页全文搜、按会话标识或关键词找记录、在当前私聊或群聊定位命中行 | `MessageSearchScreen` → `LocalSessionSearch`、`RemoteSessionSearchHit`，会话内 `TranscriptTool.Search` → `TranscriptSearch`。分别核对本地索引、授权后远程查询、更早历史、定位和返回。撤权、重写及删除后清理对应索引。 | `LegacySteerSearchDeviceTest`、`ConversationAccessTest` |
| RD05 | 条件 | 手机、实例 | 工具目录 `ForeignSessionImport` 按来源列出、预览并导入外部会话 | `ForeignSessionImportInlinePanel` → `Wave2WorkspaceController.loadForeignSessions`、`previewForeignSession`、`importForeignSession`。成功打开新会话。与直接查看外部渠道只读记录分别验收。 | `ParityRouteHandlersTest` |
| RD06 | 条件 | 手机、实例 | 沿问题时间轴预览、拖动、选日期、加书签、只看提问、联动搜索、分支并返回 | `ConversationTimelineEdgeRail`、`ConversationTimelineSheet` → `ConversationTimelineNavigator`。现码 `ChatScreen` 已传入 `session.activeQuestion(nodes)`，`TimelineReading` 已接入 `client.fetchIndex`、`loadAllProgressively` 与 `mergeTimelineWithServerIndex`。超长历史、滚到中段、切会话与返回原锚点仍待真机复验。 | `ConversationTimelineTest`、`ReadingLineDeviceTest` |
| RD07 | 条件 | 手机、实例 | 在命令面板跨域搜索设置、服务商、模型、Bot、会话、消息、项目、文件、能力、任务和快捷动作 | `CommandPaletteIndex` → `dispatchParityCommandPaletteTarget`。跨语言别名/拼音首字母/模糊搜与分账号最近使用记录；搜“模型”定位 7 目标（当前模型/默认模型/提供商/子代理/辅助模型/用量/余额），搜“导出”直达 5 目标（会话/Agent/记忆/主题/备份）。按 `#1976` 复核现码：`RootTransferAndPaletteHost.openPaletteRecord` 已分派 `PaletteProof.Message`（直跳 `openLocalEntryAt`）、`Project`（`openPaletteProjectIfAllowed` → `requestProject`/`openProjects`）、`Group`、`Artifact`、`Tracked`（`WorkspaceFiles` + `RouteFocus.File`）与 `Schedule`，且 `OpenSkill`/`OpenTool`/`OpenPlugin`/`OpenProvider` 均传类型化 `RouteFocus`（清除旧备注）；真机交互与权限变化拒绝仍待复验。 | `CommandPaletteTest`、`ParityWiringTest` |
| RD08 | 可达 | 手机、实例、外部 | 阅读 Markdown、代码、表格、数学、图表、SVG、媒体与分段工具过程，选文复制、评价和折叠 | `AssistantMessageBody`、`AssistantCodeFence`、`AssistantTableView`、`LatexMathRenderer`、`MermaidDiagramRenderer`、`MessageReactionBar`、`TranscriptDisplayMode`。核对全部展开、部分详细、全部折叠，长块缩放、代码复制和流式追加时的位置稳定性。 | `StreamingMarkdownTest`、`ExtendedMermaidAndMediaTest`、`R15StreamingPerformanceDeviceTest` |
| RD09 | 可达 | 手机、系统、实例 | 选择私聊或群聊片段，挑图片、预览、复制、分享或保存文本、Markdown 和 PNG 长图 | `TranscriptTool.Share` → `TranscriptSelection`、`TranscriptPreview`、`TranscriptExportActions`。未选图片与其他附件仅列文件名。核对长图分页、会话变化、缺失原图及分享前重新授权。 | `ReportExportDeviceTest`，另验会话选段与长图 |
| RD10 | 条件 | 手机、实例 | 查看进度和历史工具详情，退回原会话。用新消息替代指定在途任务，核对两项结果 | `CollapsedProcess`、`ProcessTicker`、`ReplacementPanel`、`TargetedReplacement`、`ReadingLine`。服务器先保存新消息，再尝试停止原任务。确认前复查原任务、会话和草稿。未确定结果可重新核对，收起只清本机记录，其他排队项保留原顺序。 | `ProcessSummaryTest`、`TargetedReplacementTest`、`ReadingLineDeviceTest` |

### 审批、运行、收件与统计（I、J、T）

指挥中心跨服务器/Agent/会话汇总阶段、进度、子代理数、后台任务、审批、澄清、完成/失败/中断/定时及工具结果，支持直达来源、继续、修改、停止与成果查看。统一收件箱聚合 Approvals/Clarifications/Task Results/Scheduled Results/Failures/Delivery Errors，处理已读、撤销、过期、跨端同步与重复投递。轻量全局运行状态胶囊展示活跃与待确认数并可展开定位，协作系统持续通知与实时进度。统计与状态栏指标口径见“模型、提供商与推理”。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| TK01 | 条件 | 手机、实例 | 从消息待办、会话过程或通知定位审批与澄清，检查命令、访问范围、补丁、风险后答复 | `InboxTarget`、`EditApprovalPreview`、`ClarificationCard` → `answerNativeApproval`、`answerNativeClarification`。按服务器提供的决定、理由、是否允许永久授权及跳过选项处理。绑定请求 ID、会话、代次、截止时间。核对草稿、超时、撤回、他端已处理和回执丢失。 | `SessionApprovalDeviceTest`、`PromptNoticeDeviceTest`、`PromptActionReceiptTest` |
| TK02 | 条件 | 手机、实例 | 设置默认审批、单个 Bot 跟随或例外、批量应用，查看群成员可管理范围 | `GlobalBotApprovalScreen`、`MemberApprovalSheet`、`BotApprovalBatch` → `approvals.mode`。人工、智能、跳过常规审批对应独立配置。写后回读，变更前核对目标列表与权限。手机系统授权、数据范围和单次审批另管。 | `SessionApprovalTest`、`SessionApprovalDeviceTest` |
| TK03 | 条件 | 手机、实例 | 在聊天运行提示或工具目录 `CommandCenter` 跨服筛选、看进度、跳来源、处理、继续、修改、停止和找成果 | `CommandCenterAggregator`、`resolveCommandCenterActionTarget`。现码 `ParityCommandCenter` 返回 `StopPrimaryTurn(action.item)`，`TaskBoardView` 与 `TargetStopSheet` 保留完整条目身份（不再固定当前会话停止面板），`TaskSnapshot` 已移除硬编码流式标记与 12 项上限。跨服 A 会话停止 B 任务的真实回执仍待持续复验。 | `CommandCenterTest`、`ParityRouteHandlersTest` |
| TK04 | 条件 | 手机、实例 | 展开委派批次、看子代理履历或完整线程、跳协作者、定向补充、中止，列出和结束后台进程 | `NativeSubagents`、`SubagentHistoryPane`、`SubagentThreadReader`、`SubagentControlClient`。区分主会话、真实子会话和进程 ID。指挥中心同服和跨服控制分支保留目标，跨服经 `withSavedPeerApi`。 | `AgentActivityTest`、`AgentAndSubagentWiringTest`、`DelegationNoticeBlockTest` |
| TK05 | 条件 | 手机、实例 | 在聊天响应服务器发起的交互请求，取消或完成一次请求 | `ServerRequestRouter` → `ServerRequestDialogHost`。含 sudo、机密输入、密钥库解锁或保存登录与验证码、连接决定、设置引导、主题选择、导览、提示及实时语音授权。核对失焦、无界面、取消、断开、过期和换档案，避免把机密写入记录。 | `ServerRequestHandlersTest` |
| TK06 | 可达 | 手机、系统、实例 | 从结果入口或通知查看私聊、群聊、定时任务结果，回到原消息并标已读 | `ResultInboxStore`、`visibleResultEntries`、`ActionInboxDialog`、`ResultBody`。按来源和账户重新检查访问，过滤撤权结果，实际可见后再读。结果弹窗的 `items` 为空，独立走 `onResult`。待批入口见 TK01，例行结果见 AU04。 | `ResultNoticeDeviceTest`、`ResultStorageTest`、`GroupResultNoticeTest` |
| TK07 | 条件 | 手机、实例 | 工具目录或分屏 `Kanban` 切看板、查详情、建改任务、移列、指派、评论、停止执行、引用到草稿 | `KanbanBoardScreen` → `Wave2WorkspaceController`、`KanbanClient`。按看板与任务定位，核对负责人权限、并发冲突和停止的运行 ID。`activeWorkers`、`loadRun` 方法未见直接生产调用，需另核详细工作进程和单次执行记录。 | `AgentAndSubagentWiringTest`、`ParityModulesDeviceTest` |
| TK08 | 条件 | 手机、实例 | 工具目录或分屏 `Analytics` 按周期查模型、Bot、工具、技能、Token、缓存、成本与趋势，设置聊天指标显隐和顺序 | `AnalyticsReads`、`AnalyticsScreen`、`ChatStatusBarConfigStore`。状态栏支持模型、上下文、速度、费用、缓存、推理、输入输出与当前档案。`9635fa24` 已在 `SessionContextSummary` 接入 `liveMetrics: SessionLiveMetrics? = null`、`AnalyticsAndPreviewClient`（`optNonNegLong` 防溢出、`tokens_per_s`、`settled_cost_usd` 落 `actualCostUsd`、`cost_usd` 移至 `estimatedCostUsd` 末级回退）、`SessionControlClient`（`stats?.let(::parseSessionLiveMetrics)`，禁跨源混算）与 `ChatSplitWorkspaceHost`（`resolveActiveChatLiveMetrics`）。真实实例统计及返回聊天后的刷新仍待实测。 | `AnalyticsEnhancedTest`、`UsageSettingsDeviceTest` |

### 定时任务、自动化和消息渠道（O、P）

Routines/Cron 全生命周期：创建/编辑/删除/暂停/恢复/立即执行/历史/结果/错误/失败重试/错过补跑及宽限时间/重复规则/时区/条件/投递/完整调度参数；多 Agent 聚合搜索与按归属执行（切当前 Agent 不误操作），覆盖重启/时区变更/重复触发/投递失败与 Webhook。消息渠道逐项标明上游支持、外部条件与可行路径；候选至少含 Telegram、Discord、Slack、WhatsApp、飞书、微信相关渠道、邮件、Webhook；支持创建、凭据/OAuth/扫码/Bot 创建、允许名单、群组、投递、启停、状态、重连、测试消息、必要重启与移除并验真实收发；对齐 Telegram Quick Setup 扫码与允许名单流程，主流服务提供主动引导。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| AU01 | 可达 | 手机、实例 | 工作台、分屏或 Bot 快捷入口查看单个或多个 Bot 的计划、时间线、运行历史、失败和完整结果 | `HermesWorkspace.Schedule` → `ScheduledTasksScreen`、`ScheduledTimeline`。长按计划管理。按原任务所属档案获取 `ScheduledTaskClient`，核实任务同名、过期、执行失败及投递失败，返回来源会话。 | `ScheduleNavigationTest`、`ScheduledTaskFullParityTest` |
| AU02 | 条件 | 手机、实例 | 新建、按蓝图实例化、改计划或先保存暂停草稿，再核对并启用 | `ScheduledTaskEditor`、`CronSchedulePickers`、`ScheduledDraftStore`、`PausedCronActivation`。核对一次、每日、每周、原计划保留、时区、重复、补跑宽限、执行模型与技能、脚本、监控条件、上下文、工作目录、工具集、绑定会话、正常与失败投递。部分参数依赖服务器及计划类型，逐项用返回值复查。 | `PausedCronActivationTest`、`PausedCronDeviceTest`、`ScheduledTaskFullParityTest` |
| AU03 | 条件 | 手机、实例 | 暂停、恢复、立即执行、取消本次运行、删除任务，排查逾期与投递错误 | `ScheduledTaskDetail` → `TaskAction`、`cancelRun`、`deleteJob`。停用任务立即执行可能同时启用。核对错误恢复、补跑去重、暂停期间切 Bot、长期运行与闹钟时区变化。手机提醒另见 PH07。 | `ScheduledTaskFullParityTest`、`PausedCronTest` |
| AU04 | 可达 | 手机、系统、实例 | 工具目录或分屏 `RoutinesInbox` 汇总例行结果，筛选、打开全文、标已读、复制分享、回复继续 | `RoutinesInboxScreen`、`RoutinesInboxClient` → `markRoutineRead`、`openWorkspaceSession`。按档案和原会话检查正文拒绝、空内容与重复确认。继续时解锁允许的例行来源并放入回复草稿。 | `ParityRouteHandlersTest`、`ParityModulesDeviceTest` |
| AU05 | 条件 | 手机、实例、外部 | 工具目录 `MessagingChannels` 查渠道和目录，安装、修改环境参数、启停、测试、配对、撤销或解绑 | `MessagingChannelsScreen` → `MessagingChannelsClient`，按服务器真实平台目录、字段和当前档案开放。区分平台账号绑定、允许用户、Relay 链接与手机通知。`b5419d4f` 已接入 `pollRelayLinkState` 轮询（`404`/`410`/`401`/`403`/不可重试错误及未知状态 fail-closed 停轮询，瞬时错误走 `Retry-After` 退避与 `ServiceIssue` 中文化，安全 HTTPS `dmLink` 与手动取消等待），并用 `key(client, profile)` + `saveScopeKey` 完整隔离跨服/跨账户/跨会话状态。真实中继收发、目标核对与 Compose 轮询 UI 仍待实测。 | `MessagingChannelsTest`、`MessagingChannelsScreenDiffTest` |
| AU06 | 条件 | 手机、系统、实例、外部 | 工具目录 `TelegramQuickSetup` 或渠道页配置 Telegram、WhatsApp | `TelegramQuickSetupSheet`、`WhatsAppQuickSetupSheet` → 各自的发起、扫码或外部链接、轮询、应用、取消。核对 Telegram 允许名单、配对过期、返回与真实消息回执。 | `MessagingChannelsTest` |
| AU07 | 条件 | 手机、系统、实例、外部 | 工具目录 `HostedConnectors` 浏览服务、授权账号、查工具、改策略、处理操作请求、改名和移除连接 | `HostedConnectorsClient` 经 Gateway RPC。现码 `ParityWorkspaceRoutes` 将 `onOpenAuthUrl` 接入 `openExternalUrlChecked` → `openExternalUrlWithCustomTabs`，按真实启动结果返回 `Boolean`（无效地址或启动失败返 `false`）。取消、回跳后账号状态与外部连接器实机联测仍待验。 | `HostedConnectorsTest` |

### 附件、文件与成果（K、U、V.3）

本地/远端/项目/工作目录文件浏览/搜索/上传/下载/预览/分享/引用/多选/编辑，保留原会话/Agent/服务器/路径关联从正确源实例读取。Artifact 自动发现、对话内预览入口/更新状态/来源、可移除与持久记忆关闭、新写入重提、成果库保留撤销及可行历史版本；Markdown 导 Word/PDF，处理图片/文档/代码/大文件/HTML 报告/多文件依赖及超限原件获取路径。V.3 文件访问区分 SAF、系统文件选择器、MediaStore、应用专属/共享目录、持久化 URI、特殊文件访问权限及分发渠道要求，核实根目录限制来源，合法路径主动直达系统授权页并返回自动复查。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| FL01 | 可达 | 手机、系统 | 输入区选照片、打开相机或多文档、长按拖动选择最近图片、预览或移除 | `AttachmentLaunchers`、`AttachmentIntake`、`RecentPhotoGesture`、`ComposerPhotoDrag` → `ComposerAttachmentStore`。选择器返回时核对原会话与权限。拖入草稿区与拖入消息区分别走追加和发送路径。图片选择器当前单次 10 张，附件编码上限为 6 MiB 减 4096 字节，原图读入与重编码另限。均为当前客户端参数。 | `AttachmentOwnerTest`、`PhotoIntakeDeviceTest` |
| FL02 | 条件 | 手机、系统、实例 | 发出附件、查看已发图片、放大平移、长按保留、找回历史图片与文件 | `NativeAttachmentUpload`、`NativeUploadState`、`UserMessagePhotoGrid`、`SentPhotoStore`、`NativeImageHistory`、`PhotoReader`。区分本机预览、服务器接收、原图与已丢失文件，核对群附件和命令附件各自回执。 | `SelectedImagesTest`、`PhotoReadingTest`、`SideAttachmentUploadTest` |
| FL03 | 可达 | 手机、系统、实例 | 在 Bot 工作区或实例文件中找文件、查看和编辑正文，上传、保存原件和引用 | 两处独立显示 Bot、主机与完整路径。工作区可改名、导出报告和把文件引用追加到当前对话草稿。实例文件可新建目录、上传、跨目录多选并逐项删除文件或空文件夹。完整 UTF-8 正文限 8 MiB，确认覆盖后按原来源回读。上传限 100 MiB，原件按空间分块保存。v1.0.8 不支持原子版本条件写入，仍需核对并发修改和断线结果。 | `WorkspaceFileTest`、`WorkspaceFileOperationsTest`、`WorkspaceFileControllerTest`、`WorkspaceFilesDeviceTest` |
| FL04 | 可达 | 手机、实例 | 查看本次对话的文件、图片和链接，隐藏或恢复提醒，核对版本变化 | `ConversationDiscoveries` 与 `ArtifactDiscoveryTracker` 按账号、实例、Bot 和实际历史会话区分已加载的完整回复与已确认工具回执。只保留最近 40 个会话、每会话 24 项、每项 20 条版本记录。打开文件会核对当前来源。版本记录不能还原旧原件。旧记录缺少可确认的归属时不跨会话展示。 | `ArtifactBoundaryTest`、`WorkspaceFileControllerTest`、`ParityRouteHandlersTest` |
| FL05 | 可达 | 手机、系统、实例 | 在资料中查找成果、预览、保留、移除和撤销，分享、加入对话草稿或回到来源 | 回复文件卡与成果详情共用 `LibraryArtifactPreviewSheet`。核实原始消息和内容版本后，符合条件的正文可进入文件编辑。分清本机保留、自动提取、工作组附件与实例回执。移出成果不删除源文件。转交由用户选择目标，不覆盖已有草稿，不直接发送。 | `LibraryInteractionsTest`、`LibraryArtifactsDeviceTest`、`WorkspaceFilesDeviceTest` |
| FL06 | 条件 | 手机、系统、实例 | 从回复或成果保存服务器原件、图片、Office 和其他大文件到下载目录或指定位置 | `ServerDeliveryClient`、`ManagedSave`、`VerifiedDelivery` 与 `DocumentSaveJournal` 核对来源、授权、空间、写入和回读。中断后先核对目标，不自动重做。保存成功后可交系统应用打开。消息内的生成文件保留宿主锁根检查，SSH 工作区与实例宿主不同的情况仍待核实。不能将实例目录视为 Bot 文件授权。 | `ServerDeliveryTest`、`DownloadDeliveryDeviceTest`、`VerifiedDeliveryTest`、`PhoneSaveReviewDeviceTest` |
| FL07 | 条件 | 手机、系统、实例 | 预览并导出 Markdown、Word 或 PDF 报告，另存表格 CSV | 区分手机本地文档转换、成果原件与工作区报告。仅用当前已核实的完整 Markdown 正文，先检查各格式可用性，再按选择生成并核对回执。原版 SSH 工作区不支持报告导出。Word 依赖服务端文档组件，PDF 还需 LibreOffice。结果未确认时先核对原目录。 | `ReportExportsTest`、`ReportExportDeviceTest`、`WorkspaceFileOperationsTest`、`PhoneDocumentsTest` |

### 网页、富媒体与批注（L）

原生集成网页预览，支持本地/远端 HTML、多文件项目（CSS/JS/图片/允许依赖）、前进/后退/刷新/多标签、保留状态、隐藏与关闭、站点权限及原会话关联。对齐 Desktop Comment Mode：点击/长按选元素、手势框选、缩放、调整范围、增改删文字批注、多编号标记共存（删后保其余编号）、切会话隔离；采集局部截图、CSS Selector、DOM 结构、HTML Markup、布局相关 Computed Styles、位置与页面上下文，遵循官方对敏感字段、隐藏凭据与资源边界的处理。保存批注不发消息，统一汇总到输入框检查后一次发送，Agent 修改后重载刷新；验收须使用含独立 CSS/脚本/图片的真实多资源页面分别批注迭代（单纯截图涂鸦不能覆盖元素批注）。`L-05` 严格分层：仅注入模拟器过（`WebCommentModeDeviceTest` 注入宿主与端口，非真机）；`WB02`/`WB04` 生产入口已接线（`ParityRouteOverlayHost` 尚未挂载 `LocalWebDraft`），待真实入口设备运行、L07 真模型改码与 L09 真机。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| WB01 | 条件 | 手机、外部 | 从聊天查看 HTML、SVG、动图、代码源和链接，放大、暂停播放、前进后退与刷新 | `MessageDocuments`、`DocumentCard`、`WebsitePreview`、`BrowserDialog` → `EmbeddedBrowser`。核对外部站点授权、脚本和资源边界、播放与输入焦点、离开和崩溃恢复。外部媒体卡片同意与网页站点授权分开验证。 | `BrowserDeviceTest`、`DocumentPlaybackTest`、`BrowserPreviewTest` |
| WB02 | 条件 | 手机、实例、外部 | 从成果或项目打开含脚本、样式和图片的多文件网页，操作多个标签、隐藏与关闭 | `MessageBrowser`（`DocumentCard`/`WebsitePreview`/`BrowserDialog`）、`WorkspaceFilesRoute`（机内 `openLocalProject` 含根目录内符号链接拦截，远端 `openInlineHtml`）与 `ParityCommandPaletteSync`（`LocalWebPreviewHost`）已接入多标签 `WebPreviewWorkspaceDialog`，移交批注时退出批注模式并隐藏面板（`7d6b29cc`），且 `ParityRouteOverlayHost` 外层已挂载 `LocalWebDraft`（`2bf8d657`）。真实多资源 WebView 迭代与 `L07`/`L09` 仍待验。普通嵌入预览见 WB01。 | `WebPreviewTabsTest`、`WebCommentModeDeviceTest` 直接创建预览宿主 |
| WB03 | 条件 | 手机、外部 | 在展开网页上点击、长按选元素，框选调范围，取局部图、选择器、DOM、样式，编辑或删除多条批注 | `CommentModeOverlayHost`、`WebCommentBridge`、`WebCommentSessionStore` 按标签隔离，敏感字段脱敏、编号不因删除重排。`2bf8d657` 已补齐 `resolvePreviewCommentScope`（`provenance == null` 或不完整预览隔离至 `fallbackStore` + `instanceNonce`）、`hasCompletePreviewScope`（`serverId.trimEnd('/').isNotBlank()`）、`BrowserFrame` 仅在 `submitRecipient != null` 时开放 `composerPorts`，以及 `WorkspaceFilesRoute` 的 fail-closed `matchesWorkspacePreviewProvenance`。真机跨 Bot/同地址不同会话隔离仍待验。 | `WebCommentModeTest`、`WebCommentModeDeviceTest` |
| WB04 | 条件 | 手机、实例、外部 | 汇总批注到原会话草稿，用户检查后发送，Agent 改动后保留位置重新加载再批注 | 现码 `WebDraftDelivery` 通过 `LocalWebDraft` + `WebCommentComposerPorts` 暂存局部截图并移交草稿，`ConversationDiscoveries.notifyAgentUpdatedArtifact` 通知刷新；多标签入口已由 `WB02` 接入并在移交时收起面板，`ParityRouteOverlayHost` 已挂载 `LocalWebDraft`（`2bf8d657`）。真实入口 `L05`、`L07` 改码与 `L09` 真机仍待验。 | `WebCommentModeDeviceTest`，补验从实际成果入口到真实修改 |

### 技能、工具与记忆（M、N）

能力中心统一发现，但保留 Skills、MCP、Tools、Toolsets、Plugins、Connectors、手机能力、外部服务、自动化各自真实发现/配置/授权/注册/执行机制与 Hermes 独立选工具能力；覆盖浏览/搜索/分类/详情/安装/升级/启停/配置/卸载/依赖/权限/错误恢复/作用域（Agent 与应用级）/后端依赖安装/缺配置引导；含 Skill Curator 状态、上次执行、立即执行、暂停/恢复与归档结果。记忆与图谱：MEMORY.md/USER.md/内置记忆层及开关/外部 Provider 就绪状态、大小、查看/编辑/重置；对齐 Memory Graph、Star Map、Journey 及 `/journey`、`/learning`、`/memory-graph`，每 Agent 独立图谱支持节点关系/缩放拖拽/详情/学习与使用记录/时间轴/筛选搜索/成长回放/关联会话；区分分享布局与分享个人记忆（不默认发送原始记忆）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| CP01 | 可达 | 手机、机内、实例 | Bot 资料核对技能、MCP、记忆摘要与实际可用性，按当前档案启停技能 | `BotProfileCapabilities`、`CapabilityReads`、`MobileCapabilitiesClient`、`CapabilityManagementClient`。本机 `PhoneSkillImport`、`PhoneSkillStore` 与远端目录分别验收。检查本机导入或移除、远程只读、不支持以及重载后的真实注册。 | `BotCapabilitiesScreenTest`、`PhoneSkillStoreTest` |
| CP02 | 条件 | 手机、实例、外部 | 工具目录 `SkillCurator` 搜索官方与其他来源、预览扫描、安装卸载、创建、修改、锁定、启停技能 | `SkillHubBrowseSheet`、`SkillEditorSheet`、`RemoteSkillsManagementSection` → `CapabilityManagementClient`。`6b628168` 已接入 `updateSkillsHub`（诚实异步 PID 回执，禁自动重试）与 `reloadSkills`（检查 `supportsGatewayRpc`、同步置位防双击、`SkillHubMutationGate.sheetBusy` 互斥、`saveSkillWithBestEffortReload` 经 `capabilityActionNotice` 规范化错误且不重发 `POST /api/skills`）。真实市场更新与热重载端到端仍待外部实测。 | `CapabilityManagementTest` |
| CP03 | 条件 | 手机、实例 | 查策展状态、立即执行、暂停恢复、查归档、还原技能，配置写入审批 | `SkillCuratorSheet`、`SkillWriteApprovalDialog`、`MemoryEditorScreen`。上游 Hermes `v1.1.2` 对 `/skills pending|approve|reject|diff` 与 `/curator list-archived|restore` 仅提供斜杠命令（无专用 REST/RPC）。`6b628168` 已改为类型化 `SlashDraftOutcome`（即使 `page.profile == null` 也无条件核验 `editorOwnerProfile == boundProfile`，接线 `BotProfileCapabilities` 并透传精确失败原因），分离 `archivedError`、失败保持弹窗不关闭、中性「草稿」按钮文案与 `copyTextChecked` 诚实反馈（绝不宣称已执行）。真实对话发送与审批闭环仍待实测。 | `CapabilityManagementTest`、`ParityWiringTest` |
| CP04 | 条件 | 手机、机内、实例、外部 | 在 Bot 能力中添加、测试、启停、删除 MCP 服务，目录安装、OAuth、按工具筛选 | `RemoteMcpManagementSection`、`RemoteMcpDetailDialog`。另有 `PhoneMcpPage` → `PhoneMcp` 本机路径。核对端点、凭据、OAuth 取消与超时、工具白名单及重连注册。 | `BotCapabilitiesScreenTest`、`CapabilityManagementTest` |
| CP05 | 条件 | 手机、实例、外部 | 工具目录 `Plugins` 查工具集与依赖，选择提供商、模型、终端后端，保存变量与执行安装步骤 | `ToolsetsPane`、`ToolsetConfigSheet` → `toggleToolset`、`saveToolsetEnv`、`runToolsetPostSetup`、`selectTerminalBackend`。服务端后端与手机内嵌终端作用范围不同。缺配置、依赖失败和可实际执行都要核实。 | `CapabilityManagementTest`、`ToolLocationsDeviceTest` |
| CP06 | 条件 | 手机、实例、外部 | 同页浏览插件目录、安装、启停、单项或全部更新、设置自动更新与可见性、重扫及移除 | `PluginsHubPane` → `getPluginsHub`、`rescanDashboardPlugins`、`installAgentPlugin` 等。`ConnectorsPane` 另查外部服务、账号与工具，托管接入见 AU07。`savePluginProviders` 未见页面调用。 | `CapabilityManagementTest`、`HostedConnectorsTest` |
| CP07 | 条件 | 手机、实例、外部 | 工具目录 `MemoryEditor` 查记忆预算和条目，编辑、删除、重置 MEMORY 或 USER，选择并配置外部提供商 | `MemoryEditorScreen` → `MemoryEditorClient`。内置记忆、用户画像、外部服务配置和当前档案分开。重置时核对单项与全部范围。待审记忆命令与 CP03 一样由根层转入草稿。 | `MemoryEditorTest` |
| CP08 | 条件 | 手机、系统、实例 | 工具目录 `StarMap` 或 `/journey` 看记忆与技能图，缩放、拖动、筛选、回放、改节点、跳原会话、分享布局 | `StarMapScreen`、`StarMapNodeInspectorSheet`、`StarMapShareCodec`。正文原始导出有独立确认。核对布局内容与个人数据边界、按 Bot 隔离、修改后重新加载和来源权限。 | `StarMapTest`、`ParityModulesDeviceTest` |

### 手机配对、授权与执行（V、U）

官方 `hermes-mobile-app-connector 2.0.4`（`104633df`，16 工具/9 grants）：独立锁定源码、工具、参数、返回、权限、队列与事件；覆盖日历/联系人/位置/提醒/健康/文件等 Android 原生等价能力；设备注册/配对/查询/更新/解绑、账号/Bot 绑定、动态权限与工具刷新、后台推送/持续通知/实时进度/跨端已读；区分离开/锁屏/进程回收/重启/断网/强停。V.2 授权与自主执行：能力级授权与任务级调用分离，覆盖系统权限/配对/账号/Bot/设备/能力/数据范围/操作类型（读·创·改·删·发·执行）/每次确认/有效期（拒绝/仅本次/任务期/限时/持续至撤销）/后台授权；充分授权下连续调用无多余逐次确认，撤权立即停止且恢复后不自动补发续做；复用原生规划，禁竞争规划器。`PH04`/`DISC-08` 三路径边界：本机执行器 `MobileCalendarExecutor` 含改/删/提醒/RRULE/6 地区节假日；官方连接器 `2.0.4` 缺日历改/删/提醒/重复与节假日跳过（Core `liveness.py:56` `os` 仅 `windows|macos|linux`）；本机插件 `phone_calendar`（个人包 `53` 不含）API 34 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行≠真实系统闹钟响铃、撤权 `authorization_revoked`。详见[项目沿革](project-history.md)与[网络与服务契约](network/service-operations.md)。V.4 最低自然语言验收集（禁写入提示词或硬编码流程）：① 明天下午找连续 2h 空档安排学习并提前 15 分钟提醒；② 下周项目 A 日程查冲突并移至空闲时间；③ 查联系人联系方式并结合日程约见面；④ 结合当前位置/当天日程/待办制定行动计划；⑤ 每周一 9 点提醒提交周报且跳过节假日；⑥ 查看最近一周健康运动记录并安排下周运动计划；⑦ 压力场景重新规划下周/避开会议/每日留 2h 学习（示例按需查 10 次/改 5 次/复查 2 次，非固定上限）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| PH01 | 条件 | 手机、实例 | 设置的自动化、手机共享或工具目录 `MobileGrants` 探测、配对本机、核对注册、重配、撤销及查看旧共享 | `MobileSharingPanel` → `MobileSharingSession`、`MobileDeviceBinding`、`MobileConnectorClient`。按协议版本决定只读或可执行，配对绑定实例、账户、设备、Bot。区分设备注册成功、授权已同步和 Agent 已能发现工具。 | `MobileConnectorClientTest`、`MobileConnectorProtocolV2Test` |
| PH02 | 条件 | 手机、系统、实例 | 给 Bot 配置能力、操作类型、数据范围、逐次确认或自动执行、锁屏及后台、拒绝或有效期 | `MobileGrantEditorDialog` → `MobileGrantStore`、`MobileGrantPolicyEngine`。授权可仅本次、任务期间、自定义限时、持续至撤销。现码 `ParityOpsRoutes.refreshLocalTargets()` 已填充 `availableCalendars` 与 `availableFolderRoots` 并传入 `MobileGrantPolicyOverview`。实际选择指定日历或文件夹仍待设备复验。 | `MobileGrantPolicyTest`、`ParityModulesDeviceTest` |
| PH03 | 条件 | 手机、系统、实例 | 接收请求、核对范围、逐次确认或自动执行，查看账本、停止和撤权 | `claimV2` → `MobileBackgroundRequestDispatcher.executeWithDecision` → `dispatchToExecutor` → `completeV2`。`MobileReceiptLog`、`MobileExecutionCoordinator` 跟踪重复请求、运行与拒绝。验证结果提交超时、部分写入、停用、恢复权限不续做。旧临时窗口仍有独立实现，不得把它的时长推广到所有授权。 | `MobileActionFlowTest`、`MobileActionDeviceTest`、`StoppedPhoneWorkTest` |
| PH04 | 条件 | 手机、系统、实例 | 让 Agent 查日历忙闲或详情、建日程、处理提醒和冲突。手动选空档或打开系统日历 | 三路径须明确区分：① Android 本机执行器 `MobileCalendarExecutor`（`operationMapping` 含查/创/改/删/提醒/RRULE/6 地区节假日，配对控制面板 `MobileActionControls`）；② 官方连接器 `2.0.4`（`104633df`）缺日历改/删/提醒/重复与节假日跳过（见 `DISC-08`）；③ 内嵌本机插件 `phone_calendar`（个人构建 `53` 不含；API 34 已验 `ONCE` 读取、改期保留 `CalendarContract.Reminders` 行≠真实系统闹钟响铃、撤权返 `authorization_revoked`）。详见[项目沿革](project-history.md)与[网络与服务契约](network/service-operations.md)。 | `MobileCalendarExecutorTest`、`CalendarMessageDeviceTest` |
| PH05 | 条件 | 手机、系统、实例 | 让 Agent 按授权字段查联系人、按精度获取当前位置，或单独把位置加入上下文 | `contacts.search` → `MobileContactsExecutor`，字段可含电话、邮件、生日、地址。`location.current` → `LocalMobileLocationSource`，按系统许可和授予精度取交集。现码 `MobileGrantPermissionRequests.evaluateContactsPermissions` 已发出 `RequestRuntimePermissions(READ_CONTACTS)` 并接入运行时授权启动器，`FirstLaunchPermissionsCatalog` 亦已纳入 `READ_CONTACTS`。真机授权/拒绝边界仍待复验。 | `MobileContactsExecutorTest`、`LocationDialDeviceTest` |
| PH06 | 条件 | 手机、系统、实例 | 让 Agent 查看健康与活动汇总、记录获准指标 | `MobileHealthConnectExecutor` → `AndroidHealthConnectBackend`。按指标分读写、校验可用性、授权、时间窗口与分桶。`stand_minutes` 从 Android 许可集合排除。概览与独立授权编辑器均已接入 `PermissionController.createRequestPermissionResultContract()` 并含系统设置回退（`MobileGrantPermissionRequests`、`MobileGrantPolicyViews`）。仍需在支持的真机覆盖授权、拒绝和部分缺失。 | `MobileHealthConnectExecutorTest` |
| PH07 | 条件 | 手机、系统、实例 | 管理提醒清单、重复事项、按地区跳过节假日。创建或取消本机提醒和倒计时 | `MobileRemindersExecutor` 与 `FileMobileRemindersStore` 管理清单、筛选分页、创建、改动、完成与下一次重复。`alarms.*`、`timers.start` 另经 `AndroidMobileAlarmRequestHandler` 和 `AlarmManager` 配合应用通知，支持查看、取消、重启重排。核对精确闹钟、通知、原账户、错过与到期。清单删除及节假日规则有 `DISC-08` 边界，服务器 Cron 另见 AU02。 | `MobileRemindersExecutorTest`、`RegionalHolidayCalendarTest`、`MobileReminderHistoryTest` |
| PH08 | 条件 | 手机、系统 | 在共享页添加多个 SAF 文件夹、改只读、逐个撤销，跳到所有文件权限并返回检测 | `MultiFolderStorageManager`、`MobileSharingPanel`、`SystemPermissionRouter`。`ConnectorWireRegistration.fromActiveGrants` 按连接器 `2.0.4` 协议刻意不包含 `FILES`/`NOTIFICATIONS`/`DEVICE_EXECUTION`；`eebb172b`（Wave 29 `V3-01`）已闭环保存 `ALL_FILES` 不抹除已持久化 SAF 授权（`AllFilesMultiSyncRollback` 支持部分失败回滚与只读降级、`DENY`/`DENIED` 仍彻底撤权）、`MobileDataScope.matchFiles` / `PhonePermissions` / `isStillValid()`（保留显式 `ALLOW_ONCE`）与 `ON_RESUME` 系统授权 fail-closed、`detectStorageDistributionChannel` 异常 fail-closed（Play/受限渠道隐藏启用入口）及 10 语 `grants_files_all_detail_granted` 文案修正。真机系统授权状态、Play/侧载渠道与实际读写路径仍待复验。 | `MobileStorageAccessTest`、`Batch1024FolderUnificationTest`、`PhoneFolderTest`、`MobileGrantPolicyTest` |
| PH09 | 条件 | 手机、系统、实例 | 在自动化中给 Bot 选手机工作目录，允许受限文件操作、检查改动、保存、改名与恢复 | `PhoneFolderPanel` → `PhoneBridge`、`PhoneShell`、`PhoneFolders`、`PhonePermissions`。现码 `PhoneGrantLifecycleHost` 已在生产绑定 `PhonePermissions.bindSubjectPolicy`；`FILES` 撤权/拒绝/过期/收窄通过两遍 `collectAndFenceRevocation` 立即关闭待处理提示并取消全部活动租约（含 `ONCE` 与空根目录 fail-closed），`MobileExecutionCoordinator` 在 `finally` 中触发通知（`5b99d50a`）。与 `PH08` 联动的保存/改名中断仍待真机实测。 | `PhoneBridgeTest`、`PhoneFolderTest`、`PhoneSaveReviewDeviceTest`、`PhoneRenameAttemptTest` |
| PH10 | 条件 | 手机、系统 | 手动提取前台应用页面，选摘录、摘要、翻译或待办，预览后交给指定私聊。许可手动填字 | `ProfileSettingsAssistance` → `PhoneAssistService`、`PhoneAssistPreview`、`MobilePageDestination`。范围含选中应用、允许读取页数和填字。API 34 KVM 独立跨进程/跨 UID 合成编辑器已验 `ACTION_SET_TEXT`、`Private`/`TooLong` 拒填及 `beginInput` 前与同步异步撤权 `4/4`（`ReplyFillLiveServiceDeviceTest`）；第三方 WebView/定制输入法怪癖、锁屏与读屏发现仍待真机补验。 | `GuideSettingsPolicyTest`、`GuideServiceTest`、`ReplyFillLiveServiceDeviceTest` |
| PH11 | 条件 | 手机、系统、实例 | 指定 Bot 操作前台应用，选择可见范围、可操作范围、填字与启动应用，中途停止 | `GuideSetup`、`GuideGrant`、`PhoneComputerProtocol`、`ScreenGuideReader`。可检查窗口、节点和图像，按授权点击、滚动与输入，另核视觉识别和目标失效。当前引导说明锁屏停止，发送和付款由用户完成。此路径与连接器后台授权分开。`2026-12-30` 增量（原 `d25abef3`）：OCR 分辨率对齐（原 `15afbfa7`）将 `MAX_OCR_LONG_SIDE` 与 `MAX_PHONE_VIEW_LONG_SIDE` 统一为 `1456`（默认超时 `28_000L` fail-closed）；审批边界收敛（原 `0b856f29`）移除了未单独推送本地合并 `cc15cd17` 中的启发式 CUA 自动审批与整生命周期 `isPromptMorphed` 豁免，保留原生上游审批、用户可控授权与 `ComposerPhoneControlPausedBar`。W9 Phase B（`demo_lab_v112 --obs-mode public-clip`）尚未通过（详证见[开发交接](handoff.md#当前状态)）；后续 `1ec9e1d9` 已合入 `main`，待重跑复验。；aee0e389 | `GuideSetupDeviceTest`、`GuideVisualDeviceTest`、`PhoneComputerTest` |
| PH12 | 条件 | 手机、系统、实例 | 离开私聊或锁屏后按授权继续接收，前台恢复、设备被唤醒、撤权或明确停止 | `MobileActionChat`、`shouldHandoffToBackgroundService`、`MobileConnectorBackgroundService`、`MobileConnectorWakeReceiver`。按允许的前后台和锁屏状态决定接管，服务占用时前台暂停轮询。核对绑定恢复、手机离线、系统强停、超时、撤权立即停止与不重复执行。 | `MobileConnectorBackgroundTest`、`StoppedPhoneWorkTest` |

### 语音输入、朗读与通话（U）

对齐 Voice、Quick Entry、HUD：语音输入、实时识别、发送、朗读/自动朗读、音色/语速/提供商、连续语音与打断（试听示例按所选音色语言解析）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| VO01 | 条件 | 手机、系统、外部 | 在私聊语音按钮用系统识别，取消、追加文字或按选项识别后发送 | `rememberVoiceInput`、`rememberSystemDictation` → `VoiceDraftTarget`。系统识别服务可能联网。开始与回填要查当前账号、Bot、会话、可写性、发送开关和录音期间的变化。 | `SystemSpeechTest`，补系统识别返回 |
| VO02 | 条件 | 手机、系统、实例、外部 | 切 Hermes 转写，录音、看文字预览、结束、取消、停顿自动结束，失败重试或丢弃 | `ChatComposer`、`VoiceDictationRecorder` → `Wave2WorkspaceController` → `VoiceAudioClient.transcribeAudioFile` 或 `LiveVoiceDictation`、`NativeVoiceStreams`。实时模式录音时即上传，整段模式结束后才传。现码 `VoiceRecordingCapsule` 已通过 `Wave2WorkspaceController.updateVoiceSlideToCancel` 接入 `64.dp` 上滑取消手势（单次 `TextHandleMove` 触觉反馈、释放取消、保留显式取消/结束按钮；文件录音与实时流式均在激活期间暂停静音自动结束并在 `finish()`/`stopAndTranscribe()` 中取消清理，非有限/过期目标 fail-closed，`69a998b3`/`a775c00e`）。真机麦克风、手势与断流及 Compose UI 手势测试仍待补验。 | `LiveVoiceTest`，补真机录音手势和断流 |
| VO03 | 可达 | 手机、系统、实例 | 设置语音的全局或单 Bot 例外，试听、选语种音色语速、恢复跟随，设转写、自动发送和朗读条件 | `ProfileVoiceSettings`、`VoiceChoiceDialog`、`ListeningVoiceSettings`、`AccountVoices`。朗读分系统离线、系统可联网和服务端，另查跳过代码、流式朗读、关闭或仅耳机或全部设备自动播放。切账号、释放联网许可、引擎与语言不支持分别验。 | `SystemSpeechTest` |
| VO04 | 条件 | 手机、系统、实例、外部 | 消息、结果或待听列表朗读、入队、暂停、继续、移除，通知或媒体控制暂停停止 | `ListeningQueue`、`ListeningService`、`ForegroundVoiceReplies`。手动播放、试听和当前私聊新回复自动播放各有来源限制。区分本地 TTS、可联网系统音色、Hermes 合成文件与流式音频。离线、耳机拔出、音频焦点、来源被删、换号和录音抢占时查队列及外放。 | `SystemSpeechTest`，补真实引擎和通知操作 |
| VO05 | 条件 | 手机、系统、实例、外部 | 工具目录 `LiveVoice` 或快捷入口开通话，查看字幕、切麦克风和扬声器、打断后续听、挂断 | `ParityLiveVoiceRoute` → `LiveVoiceClient`、`LiveVoiceMediaSession`。可选自动、直接音频会话、链式转写 → Hermes 对话 → 朗读，自动模式按错误条件回退。配置 STT、TTS、Gemini 型号、ElevenLabs 音色与跳系统设置，核对不同连接的许可、发声中断、会话标识、退出释放和服务计费边界。 | `LiveVoiceTest`、`ParityRouteHandlersTest` |

### Android 入口、消息通知与窗口（E、J、U、X）

桌面快捷方式、小组件、磁贴、系统分享、选中文本菜单、默认数字助理、通知快捷回复、会话气泡（默认关，读屏另授）、合法可选悬浮输入、全局快速输入/快速选 Agent、深链接、外接键盘、分屏/平板/折叠屏，统一会话/草稿/附件/目标 Agent 选择；桌面托盘/防宿主机休眠提供移动等价方案并区分手机与远端宿主机。（`SessionBubbleHost` 已于 Wave 24 `W24-DEBT` 收敛脱敏哨兵字面量依赖；`GuideNotice` 换语刷新与 `lastRenderedLocale`/`hide()` 状态清理已于 `9e983c63` 修复。）

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| OS01 | 条件 | 手机、系统 | 从其他应用分享文字、HTML、网址、单份 PDF、单图或多图，检查预览、搜索目标、选新聊或现有会话、取消 | `MainActivity` → `SharedContentIntent` → `SharedContentInbox`、`SharedContentDestination`。多项分享仅注册图片。核对登录前挂起、临时 URI、处理副本与原件、私聊和群聊容量、选中目标权限、转入草稿后清除待领标记与重复 Intent。 | `PhotoIntakeTest`、`LibraryArtifactsDeviceTest` |
| OS02 | 条件 | 手机、系统 | 用 Android 选中文字处理或助理入口，选 Agent、快捷指令、自定义要求、修改文本，必要时回填原应用 | `ProcessTextActivity` 处理 `PROCESS_TEXT`、`ASSIST`。可写来源允许回填，交给 Agent 经过带账号摘要的 `ExternalHandoffRequest`。按钮「发送到 Agent」实际走草稿，须另验落点。注册入口无法证明已成为系统默认助理。 | `SystemIntegrationTest`、`SystemIntegrationExtrasTest` |
| OS03 | 条件 | 手机、实例 | 用 `hermes://launch` 打开指定 Bot、会话、新聊、语音、指挥中心或文件并预填问题，或接收 OS02 交接 | `receiveParityIntent` → `extractParityInboundAction` → `executeConfirmedParityInboundAction`。校验链接参数、授权名单，`openBotDraft` 检查登录、代次和开聊权限，`openWorkspaceSession` 核对可见性。现码 `RootInboundNavigationEffects` 与 `InboundDelivery` 已在 `openSession(..., draft = prompt)` / `placePrivateDraft` 内原子校验目标行、档案、过期、拒绝、归属与可编辑性。无权与并发深链仍待持续复验。 | `SystemIntegrationTest`、`ConversationAccessTest`，补拒绝与并发深链 |
| OS04 | 条件 | 手机、系统、实例 | 外链安装插件、技能、实例化蓝图、完成连接器授权，或从系统打开健康权限说明 | `HermesDeepLinks`、`ParityRootOverlays` 识别 `plugin`、`skill`、`blueprint`、`connections`，授权返回转托管连接器，健康说明转手机授权。现码 `RootInboundNavigationEffects` 已向目标页传递类型化上下文：`RouteFocus.InstallPlugin(link)`、`RouteFocus.InstallSkill(link)` 与 `HermesWorkspace.Schedule(blueprint = ...)`。仍待端到端安装与取消复验。 | `SystemIntegrationExtrasTest`、`ParityWiringTest` |
| OS05 | 条件 | 手机、系统 | 长按桌面图标新聊、语音或进入指定 Bot，点击系统快捷设置磁贴 | `SystemIntegrationShortcuts` 发布授权 Bot 候选前四个，语音到实时通话。`HermesQuickTileService` 依据签入与活跃数显示状态。现码已新增 `QuickTilePreferencesActivity`（`ACTION_QS_TILE_PREFERENCES`、`HermesThemePackSpec`、fail-closed 组件校验、10 语文案）接入 `HermesQuickTilePrefs.setMode` 与 `TileService.requestListeningState` 覆盖全部 4 种模式；`InboundDelivery` 与 `RootInboundNavigationEffects` 将 `LAST_CHAT` 解析至当前有效对话或最近授权未归档私聊（跳过归档/外部/未知/别名阻断/撤权会话，零历史安全回退，`8f900c88`/`d66a6aef`/`13b1cc7e`）。真机快捷设置磁贴长按/点击行为仍待实测。 | `SystemIntegrationExtrasTest` |
| OS06 | 条件 | 手机、系统 | 桌面部件缩放、看待处理或未读、进入消息、新聊和指定对话 | `WorkspaceWidgetProvider`、`WorkspaceWidgetBridge` 按可见 Bot、简洁模式、审批、等待输入、失败或结果筛选，点击令牌绑定账号与目标。核对换号、权限未恢复、无可见行和移除部件。 | `WorkspaceWidgetTest` |
| OS07 | 条件 | 手机、系统、实例 | 设置结果与待处理提醒，收到本机通知、点回任务或在通知直接回复 | `PromptNotifications`、`ResultReminderService`、`RelayNotifications` → `NotificationQuickReplyReceiver`。仅符合条件的原事件提供回复，`RemoteInput` 发送前复查单次凭据和当前所有者。通知授权、陈旧目标、重复点击、失败与待发送状态分别验，勿把答复和普通跳转合并。 | `GroupResultNoticeTest`、`SystemIntegrationExtrasTest`、`RelayDeviceTest` |
| OS08 | 条件 | 手机、系统、实例、中继、外部 | 为当前 Bot 核对并登记自托管中继、立即核对、管理可选 Firebase 唤醒、定期补收、停用解绑或重试 | `RelaySettings`、`PushRelayCoordinator`、`RelayFirebaseClient`、`RelayWorkManagerSync`，外部中继见 `relay/server.py` 与 `ledger.py`。登记、投递唤醒、拉取、核对原会话、展示和确认分开。核对无 Firebase、进程被回收、重送、重复通知、本机禁用但远端解绑未成功。 | `PushRelayProtocolTest`、`PushRelayStoreTest`、`RelayDeviceTest`、`relay/test_relay.py` |
| OS09 | 条件 | 手机、系统、实例 | 在系统通知查看运行、工具与待确认状态，点回处理，检查设备保活 | `ParityRootOverlays` 已将 `AgentProgressProjector`、`AgentProgressNotificationPublisher` 与按路由 `AgentProgressJumpIntent` 接入运行态（`66fdc946`、`bcaf70da`、`e1d53806`：`stopIntent = null`，真实进度语义、ZH/EN/AR 文案，渠道 `hermes_agent_live_progress` 由 `ResultReminderSettings.LiveProgressNotificationSettings` 管理）；Android 16 的 `ProgressStyle` 与 API 34 路径分测。`0e0be4d1` 已为 `KeepAwakeController` 补齐按账号持久 `KeepAwakePolicyStore`（损坏/未知 JSON fail-closed 为 `OFF`）、`KeepAwakeRuntimeEffects`（前台门控 `KeepScreenAwakeEffect`、电量/省电广播、`isActive` 循环租约复查防时钟回拨、退出调 `onRevokedOrSignOut`）、`ResultReminderSettings`/`KeepAwakeSettings` 10 语 34 键设置入口与 `ParitySettingsHub` 搜索，并如实展示远端协议不支持宿主机防休眠（无假开关、无死 RPC）。真机 WakeLock/亮屏/省电切换仍待实测。 | `AgentProgressNotificationTest`、`AgentProgressNotificationDeviceTest`、`SystemIntegrationExtrasTest` |
| OS10 | 条件 | 手机、系统、实例 | 聊天中启用悬浮会话，跨应用查看回答、展开、回复、处理恢复草稿或回原对话、拖动关闭 | `SessionBubbleHost`、`GuideBubble`、`SessionReplyActivity`。借已启用的无障碍服务或系统悬浮窗授权显示。核对锁屏、撤权、切会话、后台中止、排队与插话，避免泄露私有推理和工具过程。 | `SessionBubbleTest` |
| OS11 | 条件 | 手机、系统、实例 | 系统多窗口、旋转和改尺寸，聊天内另开分屏，选择任务、子代理、日程、例行结果、成果库或统计 | `MainActivity` 支持调整窗口，采用 `singleTask`。应用内 `SplitWorkspaceLayout` 要求标准模式、宽至少 360dp 且存在可用面板。`availableSplitPanes` 过滤权限与来源。检查 600、840dp 附近布局、拖动、双击复位、键盘收放、未存日程、权限改变时回退、深链复用窗口。 | `MobileNavigationTest`、`ScheduleNavigationTest`、`ParityModulesDeviceTest` |
| OS12 | 条件 | 手机、实例 | 外接键盘切 Bot、新建、查找、侧栏、设置、命令面板、工作文件、语音、快捷键帮助、Esc 退出或停止 | `ExternalKeyboardShortcuts` → `handleParityExternalShortcut`。Ctrl 或 Meta 组合、数字键和 Esc 按焦点与弹层检查。现码 Ctrl/Meta+Enter 在聚焦输入框内由 `ChatComposer` 直接处理（根层有意返 `false`），Alt+Up/Down 经 `ParityRootOverlays` → `ExternalKeyboardShortcuts` → `RootHomeNavigationOwner.consumeAdjacentConversation` 派发。实体键盘焦点与系统快捷键冲突仍待真机复验。 | `SystemIntegrationExtrasTest`、`ParityWiringTest` |

### 开发、终端和 Bot 桌面（Q、R）

Git 与代码审查：仓库发现/搜索根目录与排除项/分支切换/工作区状态/未提交与已暂存差异/Last Turn Diff/文件与逐行 Diff/统计/暂存·取消暂存·撤销/生成提交信息/Commit/Push/PR；Worktree 查询/创建/切换/管理，明确服务器/仓库/工作树/分支范围；竖屏突出“本轮改了什么”，隔离仓库验收不毁在用树。内置终端：覆盖 SSH/Dashboard/Webapp/托管等模式差异与权限，多终端/切换/关闭/持久化/断线恢复/字符渲染/滚动/选区/复制粘贴/控制键/移动扩展键盘/字体主题/历史/远端工作目录/选中输出交 Agent 与关联会话。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| DV01 | 条件 | 手机、实例 | 工具目录 `GitReview` 选仓库，查看本轮、未提交、分支变更，按来源筛选、展开差异 | `GitReviewScreen` → `GitClient`。现码已新增线程安全、LRU-32、单调 `turnStartedAt`、按 `(ownerKey, normalizedRepoPath, sessionKey/sessionId)` 严格隔离的 `GitTurnBaselineStore`，经 `TurnDispatchController`/`RootTurnOrchestratorFactory` 调用 `SprintWorkspaceController.captureGitTurnBaselineAsync`（`Dispatchers.Main.immediate`/`IO`、`mayRead` 与权限/会话/`finished`/`Part.Tool` 守卫）异步采集回合前基线并接入 `ParityGitReviewRoute` → `GitReviewController` `baselineProvider`，打通 `GitLastTurnState.CLIENT_BASELINE` 与 `artifactTracker` 相对路径归因（缺基线回退 `SERVER_BASELINE`/`UNAVAILABLE`，`3c5f927e`）。真实 Hermes 主机仓库归因与极快工具竞争边界仍待实测。 | `GitClientTest`，补真实主机入口实测 |
| DV02 | 条件 | 手机、实例、外部 | 暂存、取消暂存、撤销单文件或全部、写提交说明、提交并选推送、单独推送、创建或打开 PR | `GitClient` 的 `stage`、`unstage`、`revert`、`commit`、`push`、`createPr` 对所选实例的仓库执行，可能影响远端托管。核对确认范围、未跟踪文件、分支、认证、部分成功及刷新。现码 `GitReviewController` 已调用 `generateDraftCommitMessage` 与 `listPrs`（仅 `getGitHubPrPreview` 未见 `GitClient` 外生产调用）。阅读链接自动加载预览另见 LK01。 | `GitClientTest` |
| DV03 | 条件 | 手机、实例 | 同页切分支、切工作树、从分支或基点添加工作树，处理低磁盘提示、移除与强制移除 | `listBranches`、`listWorktrees`、`addWorktree`、`removeWorktree`。查当前路径、占用及脏文件，成功后按原仓库回读。多处写入路径只监听成功，须验证失败可见且不误操作。 | `GitClientTest` |
| DV04 | 条件 | 手机、实例 | 工具目录 `Terminal` 新开或恢复标签，切换、重连、关闭，执行命令、确认或取消、查历史、清屏、改外观、复制或选段交给 Agent | `TerminalScreen` → `TerminalClient`。默认宿主终端标签初建不立即连接，另有档案 PTY 与结构化控制台。分测软键扩展、Ctrl、上下历史和信号。终端执行与仅将选区写成草稿分开，断线后不能重放已执行命令。 | `TerminalClientTest` |
| DV05 | 条件 | 手机、实例 | 工具目录 `BotScreen` 在网关主机安装、启动、查快照、接实时画面、缩放平移、接管、处理切换请求、交还、断开或停机 | `BotScreenView` → `BotScreenClient`。RFB 帧有实际显示路径，持控制权且已连接时可发指针点击、Esc、Tab、Enter、退格。核对同意或拒绝、租约过期、强制停止、重连与退出释放。不要由底层按键方法推定已有完整键盘。 | `BotScreenTest` |

### 配置、诊断、恢复与客户端维护（S、X）

System Status（服务器/连接/推理就绪/Messaging/版本/活跃会话/活动/服务/Agent/Webhook）与 Restart Hermes/重连；Troubleshooting（Run Doctor、Security Audit、Debug Share 知情脱敏同意/保留策略、Create Backup 区分产品备份与开发临时备份、配置与提供商诊断）。Logs 区分 Agent/Errors/Gateway/Desktop/Android 本地与远端，含 ALL/INFO/WARNING/ERROR/分类筛选/实时/搜索/复制/分享/导出/定位最新/关联失败任务。版本更新与安装包校验（`OP12`）详见[Android 说明](android.md#核对安装包)。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| OP01 | 条件 | 手机、实例 | 工具目录 `VaultAndConfig` 选密钥库来源，锁定解锁、增改删凭据，查看变量、确认显示、隐藏、修改与删除 | `VaultAndConfigScreen` → `VaultAndConfigClient` → `ParityOpsRoutes`。`73a1e640` 已补齐分节加载/失败态（绝不把读取失败伪装为锁定/空列表/空 YAML/0 B）、刷新失败保留全部已知旧值、客户端与路由全面 fail-closed 校验（含缺 `ok` 的 `error` 拦截、空 2xx 回执 `maybeAccepted = true`、错误/警告脱敏）、`launchGuardedMutation` 同步互斥 + `finally` 防 `CancellationException` 卡死 + `targetToken`/`targetKey` 跨目标隔离，以及编辑器弹窗与脏 YAML 编辑保护。真实实例 vault 协议联调（上游 `v1.1.2` `vault.*` 字段待另核）与 Compose 交互仍待实测。 | `VaultAndConfigTest` |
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
| OP12 | 条件 | 手机、系统、外部 | 检查新版本、开关自动更新、查看版本与下载、重试、确认计费网络或安装、去系统授权 | `AndroidUpdates.isUpdateEligible` 限正式包、受支持 ABI 与指定仓库；经 `RelayWorkManagerSync` 与 GitHub 元数据/发布文件核对摘要、包名、构建号（`versionCode`）、版本、签名后交系统安装；自动下载限非计费网；Debug 不证正式升级。`versionName` 随已验最高上游版本，同上游修复递增 `versionCode`；更新文案三语本地化（`formatDisplayVersion`/`resolveCurrentVersionLabel`/`resolveNewVersionTitle`）。核对步骤见[Android 说明](android.md#核对安装包)。 | `AppUpdatesTest`、`AppUpdateStoreTest`、`AppUpdateUiTest` |

### 使用模式、阅读上下文与个性化（E、U、W、X）

按设计系统 D-05 仅内置窗光（默认）、Hermes 暖纸、森林随色、跟随壁纸四套主题；设置/图库/收藏/持久化/分享统一用 `HermesThemePackSpec`（`hermes-compose-theme-pack`，`specVersion = 1`），不读取或迁移旧主题数据（仅旧数据时按首启加载默认主题），拒绝不合规主题包，VS Code/原生 YAML 皮肤仅导颜色与明暗模式；同时覆盖字号密度、气泡、头像、配色、图标、动效、状态栏/导航栏与简洁/高级预设。默认 `values/` 与 9 个可选语言目录 `app/src/main/res/values*/strings.xml` 同源对齐（完整键集合与 `FLAGGED=0` 以 `scripts/ui_copy_audit.py --check` 为准，不在此处维护易变总数），运行期渲染与边界复验见 `UX11`。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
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
| UX11 | 断点 | 手机、系统 | 工具目录 `LanguageSettings` 选择跟随系统或中、英、日、韩、德、法、西、巴西葡萄牙语、阿拉伯语，打开系统应用语言 | `LanguageSettingsSheet` → `AppLocaleManager`、`ProvideHermesLocaleLayoutDirection`。静态资源已齐备（9 个可选语言目录与默认 `values/` 零缺键、零多余键，含 `W24-TERMUX-RC` 移除全局停机后的 `termux_launch_*`、`process_text_ask_hermes` 与 Wave 25 `standalone_runtime_*`；资源完整性以 `scripts/ui_copy_audit.py --check` 动态核验 `FLAGGED=0`，`ba856555` 与 Wave 25 已复核）；`AndroidManifest.xml` 已配 `supportsRtl="true"` 与 `localeConfig`。运行期三项接线已在 Wave 24 补齐：`ProcessTextActivity` `android:label` 改为 `@string/process_text_ask_hermes`、`WorkspaceWidgetProvider` 在 Manifest 注册 `ACTION_LOCALE_CHANGED`（`exported="false"`）并在 `onReceive` 安全刷新小组件、`Api.kt` OkHttp 拦截器接入 `AppLocaleManager.acceptLanguageHeader()`（保留调用方显式 `Accept-Language`，不影响 `standaloneWebSocketTransport` 与 `HermesNativeAuth`）。实际视觉边界仍须独验（资源与接线齐备≠真机显示已验）：跨语界面与系统无障碍设置页/读屏实显、全应用 RTL 镜像视觉与真机阿语 6 态复数实显。 | `AppLocaleTest`、`PhoneSetupLocaleTest`、`WorkspaceWidgetTest`、`Ux11RuntimeLocaleTest`、`Ux11RuntimeLocaleDeviceTest`、`PhoneAssistAndWidgetLocaleDeviceTest`、`MobileGrantPolicyLocaleDeviceTest`、`SessionSidebarLocaleDeviceTest`、`DesignIntegrationDeviceTest` |

### 手机上的 Hermes 运行时和工具桥（A、C、K、V）

机内隔离 Hermes 进程、本机 `phone_documents`/`phone_calendar`/`phone_weekly_reminder` 插件与离线浏览器 Worker（`just-bash`）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| GW01 | 条件 | 手机、机内、外部 | 沿 AC03 启动本机实例、重新绑定、认证、切模型或停机，观察失败后能否恢复原会话 | `PhoneBinding` 通过 Binder 与 `GatewayService` 交互，`RuntimeWorker` 启动 `boot.py` 和 `cli.py`，`TicketExchange` 区分连接凭据。`ModelRelay` 处理模型列表、对话和公开页面转发，`phone_accounts.py` 处理设备码和模型目录。手机进程、回环连接、Provider 访问和本机 UI 各自可独立失败。 | `EmbeddedGatewayDeviceTest`、`ModelRelayTest`、`test_boot.py`、`test_phone_accounts.py` |
| GW02 | 条件 | 手机、系统、机内 | 让本机 Agent 在指定手机目录列项、读写或执行受限命令 | `phone_documents/__init__.py` 注册 `phone_folder`，由 `folder.py` 执行，与 PH09 的目录授权、手机端 `PhoneShell`、`PhoneTree` 和 `worker.js` 联动。选目录、确认单次写入、撤销与回执不明分开检查。受限命令无任意主机和网络访问能力，区别 DV04。 | `test_folder.py`、`PhoneFolderTest` |
| GW03 | 条件 | 手机、机内、外部 | 让本机 Agent 打开公开网页或读取订阅 | `phone_feed` 通过 `feeds.py`、`ModelRelay`、`PublicLinks` 读取公开 HTTPS 页面、RSS、Atom、JSON Feed。有截断、失败和不可信内容标记。不支持登录、Cookie、脚本执行。网页预览、页面批注和搜索分开验。 | `test_feeds.py`、`ModelRelayTest` |
| GW04 | 条件 | 手机、机内 | 让本机 Agent 读取随消息提供的 Office 附件或生成并读回文档、表格与演示 | `phone_office` → `phone_documents/__init__.py`、`attachments.py`、`office.py`。按附件或文档标识访问，支持 docx、xlsx、pptx。生成、回读、交付给聊天和保存到手机分别核对，区别 FL07 的客户端导出。 | `test_attachments.py`、`test_office.py`、`test_tool_registration.py` |

### 阅读时自动触发或跨端返回的结果（E、K、M、Q）

消息内 PR/Linear 自动预览、服务生成图片分块读取/另存及工具执行设备位置标注（`ToolLocations` 区分手机与远端）。

| 编号 | 入口 | 执行位置 | 从哪里做什么 | 边界与关联 | 复验入口 |
| --- | --- | --- | --- | --- | --- |
| LK01 | 条件 | 手机、实例、外部 | 阅读含 GitHub PR 或 Linear 工单的回答，查看状态、差异摘要、详情或打开浏览器 | `AssistantMessageBody` 限制单条消息内的不同引用，`AssistantRichProse` 通过 `LaunchedEffect` 自动查缺失项，`Wave2WorkspaceController.requestExternalPreview` 检查档案、代次和缓存，调用 `AnalyticsAndPreviewClient`。页面出现即可发生请求，打开外部站点另计。区分在途、已失败、无权限与可重试状态。 | `AnalyticsEnhancedTest`，补断网后重进 |
| LK02 | 条件 | 手机、系统、实例 | 查看、转发或分块另存服务生成图片 | `ServerDeliveryClient` → `readGeneratedImage`。数据格式、预览或附件限制、服务端 25 MiB 边界和租约检查不同。区分生成服务、读取图像、已缓存预览及另存，超限不得破坏原消息。 | `GeneratedImageStreamTest`、`VerifiedDeliveryTest` |
| LK03 | 条件 | 手机、实例 | 在实时过程及重载历史里核对工具究竟在哪台设备执行 | `ToolLocations` 的 `ToolRoute` 识别终端、读写文件、补丁、搜索文件、计算机使用，`phoneToolExecution` 按账号、Bot、会话、调用和轮次凭据追踪手机回执。插件同名参数、用户设备与已证实的这台手机分开表示。 | `ToolLocationsTest`、`ToolLocationsDeviceTest` |

<!-- TASK_CATALOG_END -->

---

## 追踪编号索引（A–X / V / H / DISC / BLIND / R–U）

> 细粒度源码、网络依赖、引导与历史执行记录见 `docs/feature-audit/{facts,runs}/*.jsonl`；以下索引双向保留 248 项矩阵编号、50 项历史交接编号（R/U）及 54 对 `DISC ↔ A–X/V`（A–X 40、V 14）、22 对 `BLIND ↔ A–X/V`（A–X 18、V 4）关联。

### 248 项功能与增量编号

| 编号 | 目标与关联 | 统一状态 | 缺口与验收边界 |
| --- | --- | --- | --- |
| `A-01` | 多模式连接全景（本机/Dashboard/Gateway/Cloud/SSH/自托管/自定义）；关联 `R28` | 已实现但仍待验证 | Card D 接入主导航与私有 HTTP 确认弹窗 + L05–L10 实测 |
| `A-02` | 身份与存储作用域严格隔离；关联 `R17` | 已实现但仍待验证 | 多账号/多站升级回归（L05/L09） |
| `A-03` | 多服务器与多 Gateway 登记、编辑、删除与快速切换；关联 `R17, R28` | 已实现但仍待验证 | `DISC-18` 已由 `13a42b6` 修复并通过 L06 R2 实测（5/5 LIVE PASS） |
| `A-04` | 单 Webapp 访问其他 Gateway（跨 Gateway 管理）；原需求 A | 已实现但仍待验证 | `DISC-18` 已由 `13a42b6` 修复并通过 L06 R2 实测（5/5 LIVE PASS）；待多 GW 实机复测 |
| `A-05` | 默认/最近使用服务器与启动连接策略；原需求 A、五 | 已实现但仍待验证 | `DISC-18` 已由 `13a42b6` 修复并通过 L06 R2 实测（5/5 LIVE PASS）；待启动策略实机复测 |
| `A-06` | 连接状态、延迟、可用性、能力发现与服务端版本兼容；关联 `R10, R28` | 已实现但仍待验证 | Card D 接 UI + L06 实测 |
| `A-07` | 自动/手动重连、断线恢复、凭据更新、退登与移除；关联 `R06` | 已实现但仍待验证 | 断网/改凭据/退登 L05–L09 实测 |
| `A-08` | Nous 与适用 OAuth 原生登录（Custom Tabs / 回环回调自动返回）；原需求 A | 已实现但仍待验证 | Card D 统一接线 + 隔离 HTTPS 站点实测 |
| `A-09` | 外部登录异常、取消、拒绝、超时、旧回执、多账号、进程重建与降级；原需求 A | 已实现但仍待验证 | 隔离 HTTPS + 模拟器 + 真机全异常复测 |
| `A-10` | SSH 连接接入（主机/端口/认证/隧道配置）；原需求 A、R | 已实现但仍待验证 | `DISC-18` 已由 `13a42b6` 修复并通过 L06 R2 实测（5/5 LIVE PASS）；待隔离 SSH 主机实测 |
| `A-11` | 官方 Cloud / Hosted Plan 实例发现、启动、令牌与连接；原需求 A、B | 已实现但仍待验证 | Card D 挂载 + Cloud 隔离/外部实测 |
| `A-12` | 本机运行环境（Local Gateway）独立运行、配置继承与 1.0.0 兼容；关联 `R28` | 已实现但仍待验证 | T6 重建双架构载荷 + 真机切换回归 |
| `B-01` | Nous 账号信息、登录/订阅状态、重登/退出/切换；原需求 B | 已实现但仍待验证 | Card D 挂载 + 外部账号实测 |
| `B-02` | 套餐、有效期、双条额度、使用窗口、余额、重置时间；关联 `U13` | 已实现但仍待验证 | Card D 挂载 + L06/L08 实测 |
| `B-03` | 额度不足处理入口与 24 码闭环拒付恢复；原需求 B、H | 已实现但仍待验证 | Card D 联动错误卡 + 实测 |
| `B-04` | 套餐比较、预览、升级与订阅管理（Portal 自然发起回刷）；原需求 B | 已实现但仍待验证 | Card D 挂载 + 外部 Portal 实测 |
| `B-05` | 一次性购买额度（Top-up / Credits）；原需求 B | 已实现但仍待验证 | Card D 挂载 + 外部支付实测 |
| `B-06` | 自动充值开关、阈值与 Keep-Going 配置；原需求 B | 已实现但仍待验证 | Card D 挂载 + L06/L08 回读 |
| `B-07` | 支付方式、当月消费、月度上限与 Step-up 验证；原需求 B | 已实现但仍待验证 | Card D 挂载 + L08 实测 |
| `C-01` | 官方提供商全量注册表（严格 T1/T2/T3/T4 标注）；原需求 C | 已实现但仍待验证 | Card D 挂载 `ProviderManagementScreen` + L06 实测 |
| `C-02` | 专属预设接入表单与必要参数；原需求 C | 已实现但仍待验证 | Card D 挂载 + T6 载荷重建 |
| `C-03` | 模型列表发现、手动添加模型与能力识别；原需求 C | 已实现但仍待验证 | Card D 挂载 + 实测 |
| `C-04` | 多账号与 1-based 多凭据池管理；关联 `R17` | 已实现但仍待验证 | Card D 挂载 + 多号切换实测 |
| `C-05` | 配置与服务健康检查、6 个官方真实额度端点与失效恢复；关联 `U13` | 已实现但仍待验证 | Card D 挂载 + 实测 |
| `C-06` | OpenAI（T1） | 已实现但仍待验证 | `openai-api`(`codex_responses`) + `openai-codex`(OAuth+额度)；已入 `574ecb9`，待 Card D 接线与实测 |
| `C-07` | Anthropic（T1+T2） | 已实现但仍待验证 | `anthropic`(`anthropic_messages`+OAuth 额度) + T2 插件；已入 `574ecb9`（含 `boot.py` 原生模式） |
| `C-08` | Google Gemini（T2） | 已实现但仍待验证 | 官方 `google` 1.2.0（`gemini`+`google-ai-ultra` 额度）；已入 `574ecb9` 准确标注 T2 |
| `C-09` | Vertex AI（T1） | 已实现但仍待验证 | `vertex`（`project_id`+`region`+SA JSON+`saveProviderConfigPatch`）；已入 `574ecb9` |
| `C-10` | Azure OpenAI / Foundry（T1） | 已实现但仍待验证 | `azure-foundry`（`base_url`+`auth_mode`+`api_mode`+`api-version`）；已入 `574ecb9` |
| `C-11` | AWS Bedrock（T1） | 已实现但仍待验证 | `bedrock`（`region`+geo 前缀+AWS 链或 Mantle Bearer→`custom:bedrock-mantle`）；已入 `574ecb9` |
| `C-12` | xAI（T1） | 已实现但仍待验证 | `xai` + `xai-oauth`（`codex_responses`）；已入 `574ecb9` |
| `C-13` | DeepSeek（T1） | 已实现但仍待验证 | `deepseek`（`chat_completions`+thinking）；已入 `574ecb9` |
| `C-14` | OpenRouter（T1） | 已实现但仍待验证 | `openrouter`（Key/OAuth+公开 `/models`+`/credits` 额度）；已入 `574ecb9` |
| `C-15` | Groq（T3） | 已实现但仍待验证 | `models.dev` 标注 T3 + 显式预设 `https://api.groq.com/openai/v1`；已入 `574ecb9` |
| `C-16` | Mistral（T3） | 已实现但仍待验证 | `models.dev` 标注 T3 + 显式预设 `https://api.mistral.ai/v1`；已入 `574ecb9` |
| `C-17` | Together AI（T3） | 已实现但仍待验证 | `models.dev` 标注 T3 + 显式预设 `https://api.together.xyz/v1`；已入 `574ecb9` |
| `C-18` | Fireworks AI（T1） | 已实现但仍待验证 | `fireworks`（`api.fireworks.ai/inference/v1`）；已入 `574ecb9` |
| `C-19` | SiliconFlow（硅基流动）（T3） | 已实现但仍待验证 | `siliconflow`/`siliconflow-cn`（Global/CN 地域预设，T3 标注）；已入 `574ecb9` |
| `C-20` | 阿里云百炼（DashScope）（T1） | 已实现但仍待验证 | `alibaba[_cn]`/`coding-plan`/`token-plan` + `qwen-oauth`；已入 `574ecb9` |
| `C-21` | 火山引擎（Volcengine）（T3） | 已实现但仍待验证 | `volcengine`/`coding-plan`/`byteplus`（`ep-...` 接入点引导，T3 标注）；已入 `574ecb9` |
| `C-22` | 腾讯云（Tencent Cloud）（T1） | 已实现但仍待验证 | `tencent-tokenhub` + `tencent-tokenplan`(`anthropic_messages`)；已入 `574ecb9` |
| `C-23` | 百度智能云（Qianfan）（T4） | 已实现但仍待验证 | 诚实标注 T4 自定义模板（`qianfan.baidubce.com/v2` + 模型白名单提示）；已入 `574ecb9` |
| `C-24` | 智谱（Zhipu / GLM）（T1） | 已实现但仍待验证 | `zai`（4 URL 自动探测优先级 + 地域选择）；已入 `574ecb9` |
| `C-25` | Moonshot / Kimi（T1） | 已实现但仍待验证 | `kimi-coding[_cn]` + `sk-kimi-` 自动路由 `/coding`(`anthropic_messages`)；已入 `574ecb9` |
| `C-26` | MiniMax（T1） | 已实现但仍待验证 | `minimax[_cn]`(`anthropic_messages`) + `minimax-oauth`；已入 `574ecb9` |
| `C-27` | Ollama（T1+别名） | 已实现但仍待验证 | 本机原生 `/api/tags` + `/api/show` 思考探测 + `ollama-cloud`；已入 `574ecb9` |
| `C-28` | LM Studio（T1） | 已实现但仍待验证 | `lmstudio` 原生 `/api/v1/models` + 按需 `/load`；已入 `574ecb9` |
| `C-29` | 自托管推理（llama.cpp/vLLM）（T1） | 已实现但仍待验证 | 托管 `llamacpp` 全 18 路由已推 `78183b1`（5/5 PASS）+ `vllm`/`actual` 已推 `574ecb9` |
| `C-30` | OpenAI Compatible（T1） | 已实现但仍待验证 | `custom` 三 `api_mode` + Headers + 远程 CRUD；已入 `574ecb9` |
| `C-31` | Anthropic Compatible（T1） | 已实现但仍待验证 | `anthropic_messages` 自动识别 + `/v1/models` + `boot.py` 支持；已入 `574ecb9` |
| `D-01` | 会话即时切换模型与生效状态机；关联 `R11, R24` | 已实现但仍待验证 | L05–L10 实测 |
| `D-02` | 全局默认模型与会话级选择分离；关联 `R24` | 已实现但仍待验证 | L05–L10 实测 |
| `D-03` | 模型选择器（收藏/最近/搜索/分组/能力/上下文/价格/倍乘/额度）；关联 `U13` | 已实现但仍待验证 | Card D 接入选择器 UI |
| `D-04` | 每模型独立 9 档推理强度、5 档快速模式与偏好记忆；关联 `R11, U22` | 已实现但仍待验证 | Card D 接入切换流 |
| `D-05` | 推理块展示、缓存提示与 MoA / 高级参数；原需求 D | 已实现但仍待验证 | Card D 挂载 + L06 实测 |
| `D-06` | 模型回退策略（Fallback）与辅助依赖提示；原需求 D | 已实现但仍待验证 | Card D 挂载 + 实测 |
| `D-07` | 子代理独立模型与路由配置；原需求 D | 已实现但仍待验证 | Card D 挂载 + 实测 |
| `D-08` | 全部 11 内置 + 插件辅助模型槽独立配置；原需求 D | 已实现但仍待验证 | Card D 挂载 + T6 重建载荷 |
| `E-01` | 流式回复与富内容渲染（Markdown/LaTeX/表格/12 类 Mermaid/代码/长图）；关联 `R09, R15` | 已实现但仍待验证 | L05 `R15StreamingPerformanceDeviceTest` + 真机中文/分屏/1.45x 基准（API 34 模拟器过） |
| `E-02` | 工具详情、过程折叠、推理显示、任务阶段与进度；关联 `U11` | 已实现但仍待验证 | L05–L10 回归 |
| `E-03` | 消息操作（引用/就地编辑/重试/重生成/复制/分享/分支/节点继续）；关联 `R01, R21, U04` | 已实现但仍待验证 | Card D 接入聊天消息菜单 |
| `E-04` | 草稿系统与多段会话恢复；关联 `R01, R12, R23, U06` | 已实现但仍待验证 | L05–L09 杀进程/断网回归 |
| `E-05` | 阅读位置、未读状态、手动已读未读与跨端已读同步；关联 `R14, R15, R19, U07, U08` | 已实现但仍待验证 | `SessionBatchController` 已接入 `SessionBatchActions`/`SessionBatchScreen`（现码无 `SessionUnreadSyncController`）；待跨端已读同步与双机实测（API 34 模拟器过） |
| `E-06` | 历史分页、会话与跨会话全文搜索、按 ID 查找与消息定位；原需求 E | 已实现但仍待验证 | Card D 联动时间轴/全局面板 |
| `E-07` | 外部会话预览导入、批量整理、归档撤销与恢复；关联 `R07, U01` | 已实现但仍待验证 | Card D 接入会话列表多选栏 |
| `E-08` | 按不活跃时间自动归档（1/3/7/14/30/90 天+自定义、置顶豁免、共享配置）；原需求 E | 已实现但仍待验证 | Card D 挂载设置入口 |
| `E-09` | 下一条输入建议与快捷指令；关联 `U18` | 已实现但仍待验证 | L06 原版回归 |
| `E-10` | 历史输入快速复用与跨端输入历史；关联 `U19` | 已实现但仍待验证 | Card D 接入输入框上翻/检索 |
| `E-11` | 上游规范斜杠命令与执行模式全集；关联 `U11` | 已实现但仍待验证 | 已更名 `SlashCommandOverlay` 并接入 `ChatComposer`（原“实码调用点=0”备注已过期）；待分层实测 |
| `E-12` | 运行/压缩/待审批期间插话（Interrupt/Steer）、排队（Queue）与附件；关联 `R05, R13, U02, U05, U14` | 已实现但仍待验证 | Card D 接入输入框模式切换 |
| `E-13` | 队列完整管理、持久 Hold 与跨设备同步；关联 `U02, U15` | 已实现但仍待验证 | Card D 接入队列面板 + 原版联调 |
| `E-14` | 后台结果回流与四层停止粒度；关联 `R03, R04, R06, U03` | 已实现但仍待验证 | Card D 接入四层停止菜单 |
| `E-15` | 故障与生命周期恢复（含音视频/PDF 附件上传）；关联 `R08, R16, R23, R25, U21` | 已实现但仍待验证 | 弱网/重启/强杀全回归 |
| `F-01` | 提问时间轴节点导航与预览（无常驻传统滚动条）；原需求 F、五 | 已实现但仍待验证 | Card D 接 `ChatScreen` + L05 设备测试（API 34 模拟器过） |
| `F-02` | 历史分页联动、按日期定位与阅读位置恢复；原需求 F | 已实现但仍待验证 | Card D 接 `ChatScreen` |
| `F-03` | 节点标记重点、只看提问筛选与节点建分支；原需求 F | 已实现但仍待验证 | Card D 接 `ChatScreen`（API 34 模拟器过） |
| `F-04` | 时间轴与会话内搜索双向联动；原需求 F | 已实现但仍待验证 | Card D 接 `ChatScreen` |
| `G-01` | 全局 17 类多实体搜索索引；原需求 G | 已实现但仍待验证 | Card D 挂载数据源 + L05 测试（API 34 模拟器过） |
| `G-02` | 中英文、别名、拼音/首字母、模糊与 MRU/频次排序；原需求 G | 已实现但仍待验证 | Card D 挂载（API 34 模拟器过） |
| `G-03` | 意图聚合路由与直接执行（搜“模型”/“导出”）；原需求 G | 已实现但仍待验证 | Card D 路由绑定（API 34 模拟器过） |
| `G-04` | 原生多入口唤起（下拉/长按/顶部/Shortcut/Ctrl+K）；原需求 G、U | 已实现但仍待验证 | Card D 挂载顶栏/抽屉/快捷键 |
| `H-01` | 15 类精细错误分类与脱敏归因；关联 `R10, U21` | 已实现但仍待验证 | `ErrorRecoveryTaxonomy.kt` 已推 |
| `H-02` | 上下文恢复动作（禁盲目重试与返回自动重发）；关联 `R02, R06, R16` | 已实现但仍待验证 | `ErrorRecoveryCard.kt` 已推 |
| `H-03` | 可信恢复时间倒计时与单次定时自动重试；原需求 H | 已实现但仍待验证 | `RetryAfterScheduler.kt` 已推 |
| `H-04` | 延迟重试跨生命周期治理（WorkManager + 幂等防重）；关联 `R02, R04, U03` | 已实现但仍待验证 | `RetryAfterScheduler.kt`（TOCTOU+重启恢复全过）已推 |
| `I-01` | Agent 全量 CRUD 与基础外观；原需求 I | 已实现但仍待验证 | Card D 挂载入口 + L06 实测 |
| `I-02` | Agent 独立作用域配置；关联 `R17, R24` | 已实现但仍待验证 | Card D 接线 + 并行实测 |
| `I-03` | 多 Agent 并行会话、工作组、项目共享与并行工作区；关联 `U12` | 已实现但仍待验证 | L06 原版联调 |
| `I-04` | 子代理监控、干预、停止与结果汇总；原需求 I | 已实现但仍待验证 | 已接线，待分层实测 |
| `I-05` | 官方 Agent 分发格式完整导入导出（`.tar.gz` + `distribution.yaml`）；原需求 I | 已实现但仍待验证 | 已接线，待分层实测 |
| `I-06` | 长按 Agent 头像快捷面板；原需求 I | 已实现但仍待验证 | Card D 挂载各处头像长按 |
| `J-01` | 跨服务器/Agent/会话多代理指挥中心；关联 `R20` | 已实现但仍待验证 | Card D 挂载至工作空间 |
| `J-02` | 统一收件箱全类型聚合（含 `ApprovalCard` `always`/原因/沙箱）；关联 `R14, R20` | 已实现但仍待验证 | Card D 接 `ChatPromptDock` 拒绝原因与收件箱入口 |
| `J-03` | 收件箱已读/撤销/过期/跨端同步与防重；关联 `R14, R20` | 已实现但仍待验证 | 双机回归实测（L05/L09） |
| `J-04` | 全局运行状态胶囊与系统持续通知协作；原需求 J、V.1 | 已实现但仍待验证 | 待物理 API 34/36 真机验证与通知直停动作补齐 |
| `K-01` | 本地/远端/项目/工作目录全文件操作；原需求 K | 已实现但仍待验证 | Card D 挂载 + 删 `LibraryArtifactsScreen.kt:71` 拦截正则 |
| `K-02` | Artifact 自动发现、对话内预览卡、关闭记忆与新写入重弹；原需求 K | 已实现但仍待验证 | Card D 接入聊天流卡片 |
| `K-03` | Artifact 历史版本能力；原需求 K | 已实现但仍待验证 | Card D 挂载 |
| `K-04` | Markdown 导出 Word/PDF 与多格式/HTML 报告处理；关联 `R22, U10` | 已实现但仍待验证 | 目标包直连隔离原版实测 |
| `K-05` | 保存与找回原件、指令带文件与异常恢复；关联 `R22, U14` | 已实现但仍待验证 | 目标包直连隔离原版校验字节与异常 |
| `L-01` | 原生集成网页预览（多文件 HTML/CSS/JS/图、多标签、隐藏 vs 关闭、站点权限、会话关联）；原需求 L | 已实现但仍待验证 | Card D 挂载 `LocalWebPreviewHost` + GeckoView 实测 |
| `L-02` | Desktop Comment Mode 实时元素点选与区域框选；原需求 L | 已实现但仍待验证 | Card D 挂载 + 设备实测 |
| `L-03` | 批注结构化上下文采集与隐私脱敏；原需求 L | 已实现但仍待验证 | Card D 挂载 + 实测 |
| `L-04` | 批注暂存、统一审核发送与修改后迭代刷新；原需求 L | 已实现但仍待验证 | Card D 接聊天草稿移交 |
| `L-05` | 多文件网页批注迭代端到端验收；原需求 L | 部分实现 | 注入模拟器过（非真机，`ba90b1b`）；`WB02`/`WB03`/`WB04` 生产入口与 `ParityRouteOverlayHost` `LocalWebDraft` 已接线（`2bf8d657`）；待真实入口设备运行、L07 真模型与 L09 真机 |
| `M-01` | 能力中心统一发现入口（保留 9 类真实机制）；原需求 M | 已实现但仍待验证 | Card D 注入远端管理客户端 |
| `M-02` | Skills 全生命周期管理（含 Hub 与写审批）；原需求 M | 已实现但仍待验证 | Card D 接线 + L06 实测 |
| `M-03` | MCP Servers 与 Tools/Toolsets 完整管理；原需求 M | 已实现但仍待验证 | Card D 接线 + 隔离 MCP 实测 |
| `M-04` | Plugins、Hosted Connectors 与服务端工具后端依赖安装；原需求 M | 已实现但仍待验证 | `DISC-20`(a) 已由 `bda77a3` 修复并通过 L06 R2 实测（5/5 RPC PASS）；待外部连接器实机复测 |
| `M-05` | Skill Curator 完整操作；原需求 M | 已实现但仍待验证 | Card D 挂载 + L06 实测 |
| `N-01` | `MEMORY.md` 与 `USER.md` 大小展示、查看、编辑与高影响重置；原需求 N | 已实现但仍待验证 | Card D 挂载 + L06 实测 |
| `N-02` | 内置记忆层开关、`write_approval` 审阅与 Agent 独立管理；原需求 N | 已实现但仍待验证 | Card D 挂载 |
| `N-03` | 外部 Memory Provider 选择、配置与就绪状态；原需求 N | 已实现但仍待验证 | Card D 挂载 + L06 实测 |
| `N-04` | Memory Graph / Star Map / `/journey` 完整交互；原需求 N | 已实现但仍待验证 | Card D 挂载 + L05 设备测试（API 34 模拟器过） |
| `N-05` | 成长回放、关联会话跳转、记忆纠错与 HML v3 纯布局分享；原需求 N | 已实现但仍待验证 | Card D 挂载（API 34 模拟器过） |
| `O-01` | Routines / Cron 全量 26 字段 CRUD 与调度参数；关联 `U09` | 已实现但仍待验证 | Card D 核清 `MainActivity` 全部入口 + L06 实测 |
| `O-02` | 暂停创建与安全确认启用流程；关联 `U09` | 已实现但仍待验证 | 关调度隔离原版 8 类边界实测 |
| `O-03` | 多 Agent 定时任务聚合、搜索、按原归属操作与状态分类；原需求 O | 已实现但仍待验证 | L06 多 Agent 实测 |
| `O-04` | 运行历史、收件箱联动、Webhook 自动化与稳定性；原需求 O | 已实现但仍待验证 | `DISC-17` 已由 `1b529c3` 修复并通过 L06 R2 实测（7/7 LIVE PASS）；待真实回调复测 |
| `P-01` | 消息渠道统一生命周期框架；原需求 P | 已实现但仍待验证 | `MessagingChannelsClient/Screen`（`/platforms` CRUD/test/catalog/relay/pairing，5/5 PASS）已推 `933ce63`，待 Card D 挂载 |
| `P-02` | 主流渠道主动配置向导；原需求 P | 已实现但仍待验证 | 零手改配置向导已推 `933ce63`，待 Card D 挂载 |
| `P-03` | Telegram 与 Telegram Quick Setup；原需求 P | 已实现但仍待验证 | `TelegramQuickSetupSheet` + 纯 Kotlin ISO 18004 `QrCodeEncoder` + Deep Link + 2s 轮询 + 取消清理已推 `933ce63` |
| `P-04` | Discord 渠道接入（内置 T1）；原需求 P | 已实现但仍待验证 | 内置向导与测试消息已推 `933ce63`，待 Card D 挂载与测试 Bot 实测 |
| `P-05` | Slack 渠道接入（内置 T1）；原需求 P | 已实现但仍待验证 | 内置向导与测试消息已推 `933ce63`，待 Card D 挂载与测试 Workspace 实测 |
| `P-06` | WhatsApp 渠道与 QR Onboarding（内置 T1）；原需求 P | 已实现但仍待验证 | 4 端点 QR 向导已推 `933ce63`，待 Card D 挂载与实测 |
| `P-07` | 飞书（Feishu/Lark，Catalog）；原需求 P | 已实现但仍待验证 | `/api/messaging/catalog/{name}/install` + 配置已推 `933ce63`，待 Card D 挂载 |
| `P-08` | 微信（`weixin` iLink QR + `wecom`，Catalog）；原需求 P | 已实现但仍待验证 | Catalog 安装 + 配置已推 `933ce63`，待 Card D 挂载与实测 |
| `P-09` | 邮件（Email，内置 T1）；原需求 P | 已实现但仍待验证 | 邮件向导已推 `933ce63`，待 Card D 挂载与实测 |
| `P-10` | Webhook 入站/出站管理；原需求 P、O、S | 已实现但仍待验证 | `/api/webhooks/*` + `coalesce` + 签名校验已推 `3e3949b`（5/5 PASS），待 Card D 挂载 |
| `P-11` | 其他 15 内置 + 110+ Catalog 渠道；原需求 P | 已实现但仍待验证 | 动态 Schema 表单与 Catalog 安装已推 `933ce63`，待 Card D 挂载 |
| `Q-01` | 仓库发现、分支切换与状态；原需求 Q | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `Q-02` | Diff 与竖屏「本轮改了什么」审查视图；原需求 Q | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `Q-03` | Git 写操作（Stage/Unstage/撤销/Commit/Push/PR）；原需求 Q | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `Q-04` | Git Worktree 全量管理；原需求 Q | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `Q-05` | 隔离测试仓库验收守则；原需求 Q | 已实现但仍待验证 | L06 隔离合成 Git 库直连未打补丁原版 Hermes `v1.0.8` 31/31 全通且零残留清场 + `a4b2d12` 补齐 HTTP 507 `need_bytes`（`GitClientTest` 5/5 PASS）；远端 GitHub `push`/`create-pr` 与真实满盘 507 仍待独立外部仓库验收 |
| `R-01` | 多连接模式终端通道（`WS /api/pty`/`/console`/`/host-terminal`）；原需求 R | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `R-02` | 多终端会话、持久重附与远端 CWD；原需求 R | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `R-03` | 移动端终端渲染与扩展键盘；原需求 R | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `R-04` | 终端与 Agent 协作（选中输出交 Agent）；原需求 R | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `S-01` | System Status 总览与服务控制（Restart Hermes 等）；原需求 S | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `S-02` | Troubleshooting（Run Doctor / Security Audit 等）；原需求 S | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `S-03` | Create Backup 与官方恢复（含 `keep_host`）；原需求 S | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `S-04` | 多源日志查看（8 官方日志 + Android 本地）与 AI 辅助分析；原需求 S | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `S-05` | Debug Share 隐私合规分享（fail-closed 4 项知情同意 + 6h 删）；原需求 S | 已实现但仍待验证 | `1598432` 已推，待 Card D 挂载 |
| `T-01` | Token 与费用统计总览（输入/输出/缓存/估算 vs 结算/null 非零）；原需求 T | 已实现但仍待验证 | `1598432` 已推，待 Card D 接主入口 |
| `T-02` | 多维分析与趋势（Agent/提供商/工具/生成速度）；原需求 T | 已实现但仍待验证 | `1598432` 已推，待 Card D 接主入口 |
| `T-03` | 聊天状态栏自定义指标（选择/排序/显隐）；原需求 T | 已实现但仍待验证 | 已接线，待分层实测 |
| `U-01` | 语音输入/朗读、全双工 Live Voice（6 模式）、打断与直达 `TTS_SETTINGS`；关联 `R26` | 已实现但仍待验证 | `DISC-19` 已由 `1b529c3` 修复并通过 L06 R2 实测（3/3 LIVE PASS） |
| `U-02` | 桌面快捷方式、小组件与快捷设置磁贴；原需求 U | 已实现但仍待验证 | Card B 注册 Manifest + Card D 同步账号态 |
| `U-03` | 系统分享、选文（`PROCESS_TEXT`）、数字助理（`ASSIST`）与 `hermes://` 深链接；关联 `R25` | 已实现但仍待验证 | Card B 注册 Manifest + Card D 派发 Intent |
| `U-04` | 通知快捷回复、会话气泡与可选悬浮 Quick Entry/HUD；关联 `R04/05/12/26` | 已实现但仍待验证 | Card B 注册 Manifest + Card D 接入 |
| `U-05` | 外接键盘快捷键、分屏、多窗口、平板与折叠屏；原需求 U、五 | 已实现但仍待验证 | Card D 挂至根容器 + 折叠屏实测 |
| `U-06` | 桌面行为移动等价（区分手机保活 vs 远端宿主机防休眠）；原需求 U | 已实现但仍待验证 | Card D Part 2：将 `KeepAwakeController` 接入活动回合生命周期（实码调用点=0） |
| `V1-01` | Connector `2.0.4` 协议、队列、租约、幂等与防 scope 抖动；关联 `U17` | 已实现但仍待验证 | Card B 接入 `MobileConnectorClient.kt` + L06 联调 |
| `V1-02` | 设备工具 — 日历（`CalendarContract` 全 CRUD + 提醒 + RRULE）；关联 `U17` | 已实现但仍待验证 | Card B 接线 + 真实日历 L05/L07 实测 |
| `V1-03` | 设备工具 — 联系人（`ContactsContract` 范围检索）；关联 `U20` | 已实现但仍待验证 | Card B 加 `READ_CONTACTS` + 接线 |
| `V1-04` | 设备工具 — 位置（`location.current`）；原需求 V.1、V.4 | 已实现但仍待验证 | Card B/D 接线 + 真机实测 |
| `V1-05` | 设备工具 — 提醒事项、闹钟与 6 地区法定节假日+ICS 引擎；关联 `U17` | 已实现但仍待验证 | Card B 注册 `BOOT_COMPLETED` + 接线 |
| `V1-06` | 设备工具 — 健康与运动（Health Connect 34 读 + 12 写）；关联 `U20` | 已实现但仍待验证 | Card B 加 Health Connect Manifest 权限与入口 + 实测 |
| `V1-07` | 设备工具 — 远端文件与屏幕控制（Core WS `device.*`）；关联 `R04` | 已实现但仍待验证 | Card B 接线 + 实测 |
| `V1-08` | 设备工具 — 上游 16+6 全量工具覆盖核验；原需求 V.1 | 已实现但仍待验证 | 待 Card B 接线完成与全工具原版联调 |
| `V1-09` | 设备配对、登记、解绑与动态权限/工具刷新；关联 `U16, U17` | 已实现但仍待验证 | Card B 接入 `MobileConnectorClient` / `MobileActionChat` |
| `V1-10` | 后台接收、E2E 加密推送、FCM Wake、Live Activity 与跨端同步；关联 `R14, U16` | 已实现但仍待验证 | Card B 注册 Manifest + 接 `RelayJobs`/`RelayFirebaseClient` |
| `V1-11` | 复杂生命周期与异常恢复（离开/锁屏/回收/重启/断网/强停）；关联 `R04, U16, U20` | 已实现但仍待验证 | Card B 改造 `PhoneLock`/`MobileActionChat`/`MobileSharingPanel` |
| `V2-01` | 11 维正交授权数据模型；关联 `R02/04/27`, `U20` | 已实现但仍待验证 | Card B/D 接线 + L05 测试（API 34 模拟器过） |
| `V2-02` | 全 5 档有效期与自动执行策略（含显式自动删除）；关联 `R27, U17` | 已实现但仍待验证 | Card D 挂载设置页（API 34 模拟器过） |
| `V2-03` | 充分授权下自主连续执行（0 次额外确认目标）；关联 `U17` | 已实现但仍待验证 | Card B/D 接线 + 真实模型 L07 实测 |
| `V2-04` | 聊天内按需授权、实时执行账本与即时撤权；关联 `R02/04/27` | 已实现但仍待验证 | Card D 挂载聊天页 |
| `V2-05` | 如实工具登记与保留 Hermes 原生自主规划；原需求 V.2、六 | 已实现但仍待验证 | Card B 接线 + 真实模型 L07 实测 |
| `V3-01` | 三档文件访问范围（不允许 / 多 SAF 文件夹 / 所有文件访问）；关联 `R04` | 已实现但仍待验证 | `eebb172b`（Wave 29）已闭环保 SAF 的 `ALL_FILES` 保存/同步与部分失败回滚、`MANAGE_EXTERNAL_STORAGE` 全链路 fail-closed（保留显式 `ALLOW_ONCE`、`ON_RESUME` 复查）、分发渠道异常 fail-closed 与 10 语 `grants_files_all_detail_granted` 文案；待真机授权与渠道 UI 实测 |
| `V3-02` | 全应用系统授权页直达与返回自动检测；原需求 V.3 | 已实现但仍待验证 | Card D 接 `ListeningViews.kt:183` 及各设置入口（API 34 模拟器过） |
| `V3-03` | 多持久化 URI 目录管理与根目录边界；原需求 V.3 | 已实现但仍待验证 | `MultiFolderStorageManager` 已接入 `MobileSharingPanel` 等多处生产入口（原“实码调用点=0”备注已过期）；待设备实测 |
| `V3-04` | 文件写入单件限制复查、原子性与异常恢复；关联 `R04` | 已实现但仍待验证 | 改名中断冷开真机实测 |
| `V4-01` | 明天下午找连续 2 小时空档安排学习并提前 15 分钟提醒 | 部分实现 | 模拟器 L07 写入已验（无回读）；待闹钟实发 / 连接器 `2.0.4` 限制 / L09 真机 |
| `V4-02` | 找出下周“项目 A”日程整理冲突并移至空闲时间 | 部分实现 | 模拟器 L07 写入已验（有回读）；待闹钟实发 / 连接器 `2.0.4` 限制 / L09 真机 |
| `V4-03` | 查联系人联系方式并结合日程安排合适见面时间 | 部分实现 | 模拟器 L07 已验（`DS1214`，0 额外交互）；待 L09 真机 |
| `V4-04` | 结合当前位置、当天日程与待办制定行动计划 | 部分实现 | 模拟器 L07 已验（`DS1214`，0 额外交互）；待 L09 真机 |
| `V4-05` | 每周一上午 9 点提醒提交周报，节假日除外 | 部分实现 | 模拟器「此手机」实发/跳过/冷开/自然语言取消已验；待 Cron 触发与 L09 真机 |
| `V4-06` | 查近一周健康运动记录、分析变化并排下周运动计划 | 部分实现 | 模拟器 L07 复验已过（`DS1214`，缺静息能量返 `null`）；待 L09 真机 |
| `V4-07` | 压力场景：重排下周避开会议每日留 2 小时学习（自由多次调用，0 次额外交互目标） | 部分实现 | 模拟器 L07 写入已验（`DS1214`，0 额外交互）；待 L09 真机 |
| `W-01` | 最终内置主题为窗光（默认）、Hermes 暖纸、森林随色、跟随壁纸。支持 8 种强调色、自定义颜色与 OKLCH 润色，关联 `R18` | 已实现但仍待验证 | `ThemeLibraryTest` 核对亮暗色、深色基底与动态取色。设备上核对预览与系统栏 |
| `W-02` | 字体、字号、密度、气泡、壁纸与减少动态效果 | 已实现但仍待验证 | `ReadingWallpaperTest` 与 `DesignIntegrationDeviceTest` 覆盖裁剪、显示区域与页面布局。真机复核 GPU 模糊与省电模式 |
| `W-03` | 唯一格式为 `hermes-compose-theme-pack`（`specVersion = 1`）。不读取或迁移旧主题数据，仅有旧数据时使用默认主题 | 已实现但仍待验证 | `ThemeLibraryTest` 与 `ThemeArchiveDeviceTest` 核对拒绝无效文件、保存失败回滚、重启、同基底多包及图片保留 |
| `W-04` | VS Code Marketplace 主题发现、JSON、JSONC、VSIX 和原生 42 键 YAML 皮肤导入 | 已实现但仍待验证 | `VsCodeThemeImporterTest` 和 `ParityRouteHandlersTest` 覆盖本地样例，真实 Marketplace 服务另行验证 |
| `X-01` | 首次连接、来源说明和进入对话 | 已实现但仍待验证 | `ProjectIntroductionDeviceTest`、`ActivationDeviceTest`、`SettingsPresetDeviceTest`。原 `cdd176a` 在 Android 14 模拟器通过 `ConnectionGuideDeviceTest` 3 项。本机连接用配置组件，服务器登录用模拟回执。另验实际鉴权、失败返回、升级、旧稿归属、外部分享、凭据保护和首次连接到首个任务 |
| `X-02` | 场景提示、关闭与重看 | 已实现但仍待验证 | `GuidanceDeviceTest`、`OnboardingTest`、`SettingsPresetDeviceTest`、`GuideVisitTest`。`cdd176a` 在 Android 14 模拟器通过 `GuideExampleDeviceTest` 8 项，覆盖同名助手、大字、展开后返回、独立重开和失权。另验完整弹窗的滚动位置、受阻判定、取消、系统读屏、减弱动效、真实服务换号与草稿保护。其他场景逐项登记 |
| `X-03` | 版本说明与提示偏好 | 已实现但仍待验证 | 复验重开、升级、跨账号与多窗口。重看不清空已有进度，桌面端引导状态单独核对 |
| `H-TECH-01` | 依赖集中化、升级、新特性采纳与 CI；Ch.7 | 已实现但仍待验证 | 依赖升级与 CI 已合入，实时结果见 handoff；发布保持 `isMinifyEnabled = false`，待 L09 |
| `H-TECH-02` | Android 14（API 34+）唯一基线与 API <= 33 死代码清除；补充节 | 已实现但仍待验证 | ktlintCheck / lintDebug + API 34 模拟器回归 |
| `H-TECH-03` | Android 15 / 16 渐进增强与分阶段 `targetSdk 34→35→36`；补充节 | 已实现但仍待验证 | 未覆盖边界：Android 15/16（API 35/36）设备/模拟器上的预测性返回手势与 6h FGS 超时运行态验证 |
| `H-TECH-04` | 本机运行时双架构载荷重建与校验；handoff、`local-gateway.md` | 已实现但仍待验证 | 模拟器与 ARM64 真机启停及覆盖升级回归 |
| `H-TECH-05` | AVF 硬件隔离运行时可行性评估（RT-R4-AVF，`#1951`/`#1952`）；关联 `AC03`, `GW01`, `H-TECH-04` | 经证实的平台或上游限制 | **实验性 / 不阻塞当前发布**。源码与 `AndroidManifest.xml` 均 0 处 AVF 依赖，标准构建（`minSdk 34`/`targetSdk 36`）维持 `:hermes` + PRoot，**不得宣称 AVF 隔离**。依据 [framework-virtualization README](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/libs/framework-virtualization/README.md)，`VirtualMachineManager` 与 `FEATURE_VIRTUALIZATION_FRAMEWORK` 为 `@SystemApi`，`MANAGE_VIRTUAL_MACHINE`（`signature|privileged|development`，API 35+ 扩至预装）与 `USE_CUSTOM_VIRTUAL_MACHINE`（`signature|development`）受限；叠加 pKVM/非保护 VM 硬件与 `com.android.virt` APEX 差异，消费级 Android 14–16 普通第三方 APK 不可用。未验证运行态探测；仅未来特权/开发态构建获准时做只读能力查询（`hasSystemFeature` + `getCapabilities()`），无授权不启 VM |
| `H-HIST-01` | 全量远端分支/Tag/历史提交/PR 引入方式对账；补充节 | 已实现但仍待验证 | 全部 2 远端分支、1 PR（PR #1 `minSdk 26->34`）、21 Tag（至 `v1.0.8-47`）均 0 遗漏提交 |
| `H-HIST-02` | 历史有效遗漏差异整合；补充节 | 已实现但仍待验证 | 0 遗漏历史代码；历史引入的人为限制全部进入 `H-RESTR-01..18` 清除 |
| `H-RESTR-01` | 5 分钟不可续授权窗口（来源 `R-SRC-7`） | 已实现但仍待验证 | `a511010` 已在 `MobileActionWindow.kt` 解除（5 档含持续至撤销，17/17 PASS），待设备实测 |
| `H-RESTR-02` | 25s 确认 / 30s 回复窗口（来源 `R-SRC-2`+`7`） | 已实现但仍待验证 | `a511010` 已在 `MobileActionFlow`/`MobileRequestProcessor` 解除（自主授权免 25s 阻断） |
| `H-RESTR-03` | 强制停留当前私聊（来源 `R-SRC-7`+`8`） | 已实现但仍待验证 | `95a603b` 后台服务已推；Card B 正改造 `MobileActionChat`/`MobileSharingSession` |
| `H-RESTR-04` | 离开页面/应用即停（来源 `R-SRC-7`+`8`） | 已实现但仍待验证 | `95a603b` 已推；Card B 正改造 `MobileActionChat`/`MobileSharingPanel` `ON_PAUSE` |
| `H-RESTR-05` | 锁屏撤销全部能力（来源 `R-SRC-7`（OS `1`）） | 已实现但仍待验证 | `95a603b`+`a511010` 已推；Card B 正改造 `PhoneLock.kt` 尊重 `allowScreenLocked` |
| `H-RESTR-06` | 每次操作均须确认（来源 `R-SRC-7`） | 已实现但仍待验证 | `a511010` 已在 4 核心文件全面解除（17 步 0 弹窗通过 `V4AutonomousAcceptanceTest`） |
| `H-RESTR-07` | 手动等待 30s 工具缓存刷新（来源 `R-SRC-2`+`7`+`8`） | 已实现但仍待验证 | `a511010` 已加 `persistentRegistration` 旁路；Card B 正清客户端冷等路径 |
| `H-RESTR-08` | 强制开新私聊会话（来源 `R-SRC-7`+`8`） | 已实现但仍待验证 | Card B 正移除 `MobileActionChat.kt` 强制新私聊死胡同 |
| `H-RESTR-09` | 固定调用次数/租约动作上限（来源 `R-SRC-2`+`7`） | 已实现但仍待验证 | `a511010` 已解除 6 队列上限与多步调用限制；Card B 接线收口 |
| `H-RESTR-10` | 固定读取量/返回长度上限（来源 `R-SRC-2`+`7`+`8`） | 已实现但仍待验证 | `a511010`+`97e086a` 已解除日历 31d/50 段与分页硬限；`3e3949b` 已放开文件浏览 |
| `H-RESTR-11` | 固定参数裁剪/子集限制（来源 `R-SRC-7`（另 `DISC-08`）） | 已实现但仍待验证 | `97e086a`+`a511010` 已解除 5 字段/busy-only/空健康联系人裁剪；Card B 接 `MobileConnectorClient` |
| `H-RESTR-12` | 固定目录范围/根目录限制（来源 `R-SRC-1`+`5`+`7`） | 已实现但仍待验证 | 已解除限制并接线，待分层实测 |
| `H-RESTR-13` | 固定文件大小上限与单次单文件写（来源 `R-SRC-2`+`7`+`8`） | 已实现但仍待验证 | `97e086a`+`a511010`+`3e3949b` 已解除客户端硬限；`folder.py` 已推 `bd86ddf`（58/58 Py PASS） |
| `H-RESTR-14` | 禁止后台接收与执行（来源 `R-SRC-1`+`2`+`7`+`8`） | 已实现但仍待验证 | `38d66ac`（`/wake`）+ `95a603b`（FGS+WorkManager 2.12）已推；Card B 接线中 |
| `H-RESTR-15` | 多处只读 UI 墙（配对/文件/能力/云主机/子代理/Cron/死屏）（来源 `R-SRC-7`） | 已实现但仍待验证 | 已解除限制并接线，待分层实测 |
| `H-RESTR-16` | 重复登录 / 重复授权 / 手输中继码（来源 `R-SRC-7`+`8`） | 已实现但仍待验证 | `a511010` 持续授权 + `97e086a` `POST /pair` 已推，待 Card B/D 接线 |
| `H-RESTR-17` | 手动进入多层系统设置 / 缺返回自动检测（来源 `R-SRC-1`+`7`） | 已实现但仍待验证 | 已接入直达系统授权页与返回自动复查（API 34 模拟器过），待 L09 真机 |
| `H-RESTR-18` | 审计新发现限制（版本白名单+`boot.py`+拦 `/api/files`+拦局域网 `http://`）（来源 `R-SRC-7`） | 已实现但仍待验证 | 4/4 核心已推（`574ecb9`/`97e086a`/`3e3949b`/`38d66ac`），待 Card B/D 接最后调用点 |
| `H-PROMPT-01` | `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt` 预览与首轮发送一致性；Ch.6、`AGENTS.md` | 已实现但仍待验证 | 全部 50 个代码提交均 0 改动两文件、0 破坏 §6 净度，`V4AutonomousAcceptanceTest` 已加防回归断言；待 L07 首轮真机抓包实测 |
| `H-PROMPT-02` | 全应用提示词与工具描述净度；Ch.6 | 已实现但仍待验证 | `boot.py`（`574ecb9`）与 `folder.py:11-13`（`bd86ddf`，58/58 Python PASS）均已合入 `origin/main` |
| `H-UX-01` | 禁止一般内容常驻传统 Scrollbar；Ch.5 | 已实现但仍待验证 | 全部新页面均遵守无常驻滚动条规则；Card D 巡检存量页 |
| `H-UX-02` | 竖屏单手重构与渐进式披露信息架构；Ch.5；关联 `R18` | 已实现但仍待验证 | 沿用 Card D 的分组入口。`ChatOverflowMenu.kt`、`ParitySettingsHub.kt` 与 `InterfacePreset.kt` 共同呈现三档菜单。用 `ChatMenuPresetDeviceTest`、`SettingsPresetDeviceTest`、`SessionMenuGuardDeviceTest` 核对分组、返回位置、权限变化与单条删除确认。`cdd176a` 在 Android 14 模拟器分别通过 17、11、13 项。`MessageRenameContinuityDeviceTest` 2 项通过，覆盖断线保稿、恢复后手动保存和撤权。`ChatTitleTransportTest` 用本机 HTTPS 核对请求与回执。待真实服务、真机单手操作及系统读屏复验 |
| `H-UX-03` | R15 长回复流式输入与长历史首屏渲染性能；关联 `R15, R19` | 已实现但仍待验证 | 原 `e8ba564` 已推且生效（11/11 + 4/4 单测 PASS）；L05 `R15StreamingPerformanceDeviceTest` 已在 `3983fcd` 通过复验（API 34 模拟器过） |
| `DISC-01` | 关联 `A-12`, `C-02`, `D-08` — `boot.py` 硬编码 `tool_search="off"`、`title_generation=False`、`api_mode="chat_completions"` | 已实现但仍待验证 | 原 `4c3d72d` 已修复推送（57/57 Python PASS），双架构载荷已重建 |
| `DISC-02` | 关联 `V1-01/03/06`, `H-RESTR-18` — `MobileConnectorClient.kt` 硬编码 `{2.0.2..2.0.4}`、互斥注册、空健康/联系人 | 已实现但仍待验证 | `97e086a` 已实现 `MobileConnectorProtocolV2` |
| `DISC-03` | 关联 `U-01`, `V3-02`, `H-RESTR-17` — `ListeningViews.kt:183` 误跳通用 `ACTION_SETTINGS` 而非 `TTS_SETTINGS` | 已实现但仍待验证 | `ff4c045` + `3e3949b` 已提供直达函数接线 |
| `DISC-04` | 关联 `H-HIST-01` — 远端最新发行 `v1.0.8-47`（`c591d42`），本地 Tag 至 `v1.0.8-46` | 已实现但仍待验证 | 已同步矩阵与 `handoff.md` |
| `DISC-05` | 关联 `H-TECH-01/02/03` — 冗余 `EXECUTE_APP_FUNCTIONS`、`lifecycle` 版本分裂、API 37 `ACCESS_LOCAL_NETWORK` | 已实现但仍待验证 | `d004317` + `593b04c` 已消除前两项，API 37 记入 `H-TECH-03` |
| `DISC-06` | 关联 `H-TECH-01/02` — `technology-versions.csv` 过期且缺 CI | 已实现但仍待验证 | `593b04c` 已刷新 CSV 并合入 `.github/workflows/android-ci.yml` |
| `DISC-07` | 关联 `A-11`, `K-01`, `H-RESTR-15` — `LibraryArtifactIndex:17` 拦 `/api/files` & `/api/fs`；Cloud 禁启连 | 已实现但仍待验证 | `241fdf4`（Cloud）+ `3e3949b`（`LibraryArtifactIndex`）已解除；`LibraryArtifactsScreen` 路由已闭环接线 |
| `DISC-08` | 关联 `V1-02/05/07`, `V4-01/02/05/07` — 经源码证实之上游协议限制：`hermes-mobile-app-connector` `2.0.4`（`104633df`）缺 `calendar.update/delete`/日历 `alarms`/RRULE、`reminders.delete`/节假日跳过；Core `liveness.py:56` `os` 仅 `windows｜macos｜linux` | 经证实的平台或上游限制 | 官方连接器 `2.0.4` 缺日历改/删/提醒/重复与节假日跳过；本机 `phone_calendar` 为独立插件路径（个人包 `53` 不含） |
| `DISC-09` | 关联 `V1-06`, `V4-06` — 经证实之 Android 平台限制：Android Health Connect 无 `stand_minutes`（34 读 + 12 写原生支持） | 经证实的平台或上游限制 | `97e086a` 已实现 34+12 指标并将 `stand_minutes` 如实返 `unavailable` |
| `DISC-10` | 关联 `C-01`, `C-29` — `v1.0.8` 另有 19 家官方 T1 内置提供商（含 `nous`/`opencode-go`/`llamacpp` 等） | 已实现但仍待验证 | `574ecb9` + `78183b1` 已全部纳入 |
| `DISC-11` | 关联 `E-11`, `E-13`, `E-15` — 91 条规范斜杠命令 + 跨重启持久 `hold_queue` | 已实现但仍待验证 | 已处理，待分层实测 |
| `DISC-12` | 关联 `D-05`, `D-08` — 11 个内置辅助模型槽 + 插件槽 + MoA 预设 | 已实现但仍待验证 | `574ecb9` 已推 |
| `DISC-13` | 关联 `O-01`, `O-04`, `P-10` — Cron 26 字段、Webhook `coalesce` 与 Shell Hooks `/api/ops/hooks` | 已实现但仍待验证 | `38d66ac` + `3e3949b` 已推 |
| `DISC-14` | 关联 `P-06..11`, `U-01` — 21 内置 + 119 Catalog 渠道（含 `feishu`/`weixin`/`wecom`）+ 全双工 Live Voice | 已实现但仍待验证 | `933ce63` + `3e3949b` 已推 |
| `DISC-15` | 关联 `J-04`, `S-05`, `V1-10`, `U16` — `hermes serve` 侧车暂不发 `on_session_prompt`；`/activity` 32 Agent 快照；Debug Share 6h 删 | 已实现但仍待验证 | `/activity` 已推 `38d66ac`+`ff4c045`；Debug Share 已推 `1598432`；`AgentProgressNotification` 运行态接线已由 `66fdc946`/`bcaf70da`/`e1d53806` 合入 |
| `DISC-16` | 关联 `E-01`, `E-09` — 12 类 Mermaid 全量支持（原仅 3 类）、隐私门控音视频/URL 富卡片与 >4KB 智能折叠粘贴 | 已实现但仍待验证 | 原 `713a99f` 已推（8/8 PASS） |
| `DISC-17` | 关联 `O-04`, `P-10`, `S-02/03`, `BLIND-09` — `VaultAndConfigClient.kt` 7 项实测线协议偏差（env 根 Map / reveal / DELETE JSON / config / raw yaml / checkpoints sessions / webhooks subscriptions） | 已实现但仍待验证 | `1f61828` 已修推送（5/5 单测 PASS）且 L06 R2 真原版 `v1.0.8` 7/7 LIVE PASS |
| `DISC-18` | 关联 `A-01/03/04/05/08/10` — `GatewayConnectionClient.kt` 5 项实测线协议偏差（`remote`/扁平 SSH、`last-used`、`tokenSet`/camelCase OAuth、`oauth/complete` `url`/SSH 隧道、404 面降级） | 已实现但仍待验证 | `f93fc83` 已修推送（7/7 单测 PASS）且 L06 R2 真原版 `v1.0.8` 5/5 LIVE PASS |
| `DISC-19` | 关联 `U-01`, `DISC-14` — `LiveVoiceClient.kt` 3 项实测线协议偏差（lease `{"lease","active"}`、session/release `engine`/`release_id`、status `selected`+`engines`） | 已实现但仍待验证 | `1f61828` 已修推送（5/5 单测 PASS）且 L06 R2 真原版 `v1.0.8` 3/3 LIVE PASS |
| `DISC-20` | 关联 `M-04`, `X-01`, `BLIND-03` — 其余 3 文件实测偏差：(a) `connectors.*` 缺 `owner`；(b) Kanban 缓存键；(c) `onboarding.{state,start,set_run,skip}` null 与 `skip` 缺参 | 已实现但仍待验证 | 全部修复并推送：(a) `dd3e9e8`（L06 R2 5/5 RPC PASS）、(b) `6242ffd`（L06 R2 PASS）、(c) `a32247a`（无 sessionId 走 `set_run`，5/5 单测 PASS） |
| `BLIND-01` | 关联 `O-01/02`, `U09` — Cron `allowItemWrites` 默认 `false` 锁死写操作 | 已实现但仍待验证 | `38d66ac` 已在客户端与页面改为默认 `true`；Card D 复核 `MainActivity` 全部调用点 |
| `BLIND-02` | 关联 `GLOBAL_WS`（全局 WebSocket） — `NativeGatewaySocket` 静默丢弃 ~15 种服务端请求致后端挂起 120–300s | 已实现但仍待验证 | `38d66ac` 已实现 `ServerRequestRouter` + `4404` 立即拒绝（8/8 PASS）；Card D 挂载 `ServerRequestDialogHost` |
| `BLIND-03` | 关联 `E/I/J/O/T` — 3,500+ 行死屏（Kanban/Routines/Analytics 侧栏硬编码 `false`）与未接线子代理 | 已实现但仍待验证 | 已接线，待分层实测 |
| `BLIND-04` | 关联 `J-04`, `V1-10`, `U16` — `relay/server.py` 缺 `POST /activity`（1h 退避）与 `POST /devices/{id}/wake` | 已实现但仍待验证 | `38d66ac` 已补齐两端点 + `GET /v1/activity` 且实生效（30/30 PASS） |
| `BLIND-05` | 关联 `V1-01/05`, `V2-05` — `PUT /devices/{id}` scope 抖动取消在途请求 + 重启后闹钟失效 | 已实现但仍待验证 | 已接入防抖与重启调度（`bcc843d..efc6f93`），待 L05/L06/L09 实测 |
| `BLIND-06` | 关联 `J-02`, `E-02` — `ApprovalCard` 缺 `always`、拒绝 `reason` 与沙箱字段 | 已实现但仍待验证 | `38d66ac` 已实现；Card D 接 `ChatPromptDock:98` → `NativePromptActions:24` |
| `BLIND-07` | 关联 `E-15`, `K-05`, `R16` — `NativeAttachmentUpload.kt:82` 缺 `media.attach_bytes`/`pdf.attach` | 已实现但仍待验证 | `38d66ac` 已接通且生效（`SideAttachmentUploadTest` 7/7 PASS） |
| `BLIND-08` | 关联 `A-01`, `A-06` — 拦截局域网/Tailscale `http://` + `HermesFeatures.kt` 硬判 semver | 已实现但仍待验证 | `38d66ac`（私有 HTTP）+ `b8c728b`（能力标志，10/10+2/2 PASS）已推；Card D 接登录页确认按钮 |
| `BLIND-09` | 关联 `O-04`, `P-10`, `S-02/03` — 缺 Vault / `.env` / 原始 YAML / Checkpoint Rollback / Inbound Webhooks CRUD | 已实现但仍待验证 | `3e3949b` 已推 `VaultAndConfigClient/Screen`（5/5 PASS）；Card D 挂载入口 |
| `BLIND-10` | 关联 `U-03` — 缺 `hermes://` 深链接 | 已实现但仍待验证 | `3e3949b` 已推 `HermesDeepLinks.kt`；Card B 注册 Manifest + Card D 派发 |
| `BLIND-11` | 关联 `C-29`, `M-04`, `R-01` — 缺 Bot Screen（`display.*`）、Local `llama.cpp` GGUF 管理与 Hosted OAuth Connectors | 已实现但仍待验证 | `78183b1` 已推全部 3 模块 9 文件（11/11 PASS）；Card D 挂载入口 |
| `BLIND-12` | 关联 `H-TECH-01`, `W-02` — 缺多语言/RTL（原仅 `zh-CN`） | 已实现但仍待验证 | i18n/RTL 已接线且经 L05 模拟器阿拉伯语镜像实测通过（`3983fcd`），待物理真机 L09 与全量回归复核；发布构建有意保持 `isMinifyEnabled = false`（非缺陷，`app/proguard-rules.pro` 留作后续按需启用） |

### 50 项既有交接编号（R01–R28 / U01–U22）

| 编号 | 事项 | 关联编号 | 状态 |
| --- | --- | --- | --- |
| `R01` | 重写独立编辑；恢复前比较文字/图片/引用，取消保留现稿，改稿重确认 | `E-03`, `E-04` | 已实现但仍待验证 |
| `R02` | 撤权只暂停原 Bot 待发并保留内容；复权后用户核对手动继续 | `H-02`, `H-04`, `V2-01`, `V2-04` | 已实现但仍待验证 |
| `R03` | 重要提示跟随原会话；可轮换查看未决停止；已解决不再弹出 | `E-14`, `J-02` | 已实现但仍待验证 |
| `R04` | 暂停/停止/锁屏/撤权拦截旧操作；恢复重核身份与许可；文件写改名中断恢复 | `E-14`, `H-04`, `V1-07/11`, `V2-01/04`, `V3-01/04`, `U-04` | 已实现但仍待验证 |
| `R05` | 气泡按本次选择插话或排队，只发本次输入；拒绝可取回，回执不明先核对 | `E-12`, `U-04` | 已实现但仍待验证 |
| `R06` | 断线暂停本机待发；重连后仅允许手动重试停止仍在运行的原任务 | `A-07`, `E-14`, `H-02` | 已实现但仍待验证 |
| `R07` | 列表/侧栏/聊天菜单归档可撤销；连续操作按发起顺序保留最近一项 | `E-07` | 已实现但仍待验证 |
| `R08` | 导入先检查图片，缩小/标注/转码提示发副本，保留相册原图 | `E-15` | 已实现但仍待验证 |
| `R09` | 待发/已发/工作台长图可缩放、滚动、翻页并按图恢复阅读位置 | `E-01` | 已实现但仍待验证 |
| `R10` | 分清旧服务/离线/无权限；不可用项置灰并限快捷入口，重连重判 | `A-06`, `H-01` | 已实现但仍待验证 |
| `R11` | 区分模型与思考档已选/待切换/已生效/未知；迟到回执不撤新选 | `D-01`, `D-04` | 已实现但仍待验证 |
| `R12` | 气泡稿按账号/Bot/原会话隔离，重开可取回或丢弃，不自动发送 | `E-04`, `U-04` | 已实现但仍待验证 |
| `R13` | 支持时给运行中任务补图，提交前复核上传对象与插话轮次 | `E-12` | 已实现但仍待验证 |
| `R14` | 只计有权查看的结果与请求；去重；浏览列表不代读；保留新提醒 | `E-05`, `J-02`, `J-03`, `V1-10` | 已实现但仍待验证 |
| `R15` | 长回复期间打字/待答/翻读/回底流畅；减少长历史首屏与流式慢帧 | `E-01`, `E-05`, `H-UX-03` | 已实现但仍待验证 |
| `R16` | 分开记录附件上传、消息提交与回执；未交出保留输入，可能送达先核对 | `E-15`, `H-02` | 已实现但仍待验证 |
| `R17` | 切环境和升级保留原资料，按站点/账号/Bot 隔离，归属不明旧稿单独取回 | `A-02`, `A-03`, `C-04`, `I-02` | 已实现但仍待验证 |
| `R18` | 默认「窗光」主题，正文优先，左会话右任务，保留减弱动效与文字状态 | `W-01`, `H-UX-02` | 已实现但仍待验证 |
| `R19` | 断线后接着显示回答，按段内字符保留阅读位置，回底才恢复跟随 | `E-05`, `H-UX-03` | 已实现但仍待验证 |
| `R20` | 各入口回原讨论，单条结果只读该项；标明操作设备，位置不明不猜测 | `J-01`, `J-02`, `J-03` | 已实现但仍待验证 |
| `R21` | 围绕所选消息引用/定位/分享（可选图文、预览、隐藏称呼或取消） | `E-03` | 已实现但仍待验证 |
| `R22` | 回复下和工作台找回并保存原件；同份去重、同名异件分别保留 | `K-04`, `K-05` | 已实现但仍待验证 |
| `R23` | 首条草稿分开留存；主动再发同文算新消息；区分送达待核/未存/结束异常 | `E-04`, `E-15` | 已实现但仍待验证 |
| `R24` | 新会话采用 Bot 默认模型与思考档，手选值跟随当前草稿 | `D-01`, `D-02`, `I-02` | 已实现但仍待验证 |
| `R25` | 相册/拍照/外部分享先确认对象，可逐图移除；返回重查原会话和群成员 | `E-15`, `U-03` | 已实现但仍待验证 |
| `R26` | 气泡沿用原私聊，可主动听写，点发送才提交；关气泡不停任务，锁屏/退出/失效移除 | `U-01`, `U-04` | 已实现但仍待验证 |
| `R27` | 按任务授权，说明范围/设备/剩余时间；摘录先预览再选会话，用户决定发送 | `V2-01`, `V2-02`, `V2-04` | 已实现但仍待验证 |
| `R28` | 同应用切本机与远端，保留原版 1.0.0 基础聊天与恢复，更新提醒留设置 | `A-01`, `A-03`, `A-06`, `A-12` | 已实现但仍待验证 |
| `U01` | 归档后立即撤销，提示消失后仍可从归档列表恢复 | `E-07` | 已实现但仍待验证 |
| `U02` | 已建私聊在「会话任务 → 服务器队列」按能力改写移队尾或转插话 | `E-12`, `E-13` | 已实现但仍待验证 |
| `U03` | 重连后只停原任务，换号/失权/换轮后旧请求失效 | `E-14`, `H-04` | 已实现但仍待验证 |
| `U04` | 引用已保存消息并跳回原文；旧服务可选文字引用，原文失效不猜目标 | `E-03` | 已实现但仍待验证 |
| `U05` | 运行中选图并明确选「本轮插话」，不自动交给下一轮 | `E-12` | 已实现但仍待验证 |
| `U06` | 同连接/账号/Bot 合并恢复多段会话，逐段核对并隔离失效项 | `E-04` | 已实现但仍待验证 |
| `U07` | 手动翻上文后保持阅读位置，回底才自动跟随 | `E-05` | 已实现但仍待验证 |
| `U08` | 支持时报告前台可见会话，后台/锁屏/换号撤下；在场不代已读 | `E-05` | 已实现但仍待验证 |
| `U09` | 工作台保存暂停计划，核对原安装/Bot/草稿后显式确认启用 | `O-01`, `O-02`, `BLIND-01` | 已实现但仍待验证 |
| `U10` | 工作台按服务组件导出可信报告为 Word 或 PDF，保留原文和新文件 | `K-04` | 已实现但仍待验证 |
| `U11` | 「会话任务 → 当前目标」查看步骤与等待条件，按权限暂停/修改/恢复 | `E-02`, `E-11` | 已实现但仍待验证 |
| `U12` | 指定项目共享给哪些 Bot，保存后回读；无权/不全/已归档只读 | `I-03` | 已实现但仍待验证 |
| `U13` | 模型选择器按账号展示订阅额度、时间与限流状态，失败不切模型 | `B-02`, `C-05`, `D-03` | 已实现但仍待验证 |
| `U14` | 只把勾选附件交给指定任务，未选留草稿；文件类型按能力限制 | `E-12`, `K-05` | 已实现但仍待验证 |
| `U15` | 用纯文字新稿替代指定旧任务，分别核对两项结果，不明不停旧任务 | `E-13` | 已实现但仍待验证 |
| `U16` | 「消息与会话」逐机登记，离应用补收完成/审批/追问；隐藏正文，点击回原会话 | `V1-09/10/11`, `BLIND-04` | 已实现但仍待验证 |
| `U17` | 设备日历、提醒、倒计时完整操作与参数、范围内自主连续执行 | `V1-01/02/05`, `V2-02/03`, `BLIND-05`, `V1-09` | 已实现但仍待验证 |
| `U18` | 任务结束且草稿为空/无附件/待办时，点同轮建议只填稿 | `E-09` | 已实现但仍待验证 |
| `U19` | 跨终端输入历史的读取、采集与同步 | `E-10` | 已实现但仍待验证 |
| `U20` | 健康数据、联系人、持续授权及后台配置迁移 | `V1-03/06/11`, `V2-01` | 已实现但仍待验证 |
| `U21` | 按原任务核对失联、审批期限与保存结果，分提示队列/回答/结束异常 | `E-15`, `H-01` | 已实现但仍待验证 |
| `U22` | 按模型声明开放持久思考；保留最近选择，重开核对实际模型与等级 | `D-04` | 已实现但仍待验证 |

### Round 2 六组接线闭环（24/24）

| 组 | 提交 | 闭环范围 |
| --- | --- | --- |
| R2-G1 手机连接器前后台与冷启 | `b3e7396` | 已闭环（CRITICAL #2, #3）：前台 `MobileSharingSession` 切 V.2 自主分发 + 直接配对 + `MultiFolderStorageManager` + 持久化绑定修通冷启 FCM 唤醒 |
| R2-G2 语音媒体流与系统集成 | `1ded399` + `57e8fbf` | 已闭环（CRITICAL #1, #4; HIGH #13 + L05 崩溃）：64 位 `externalHandoffAccountHash`、全双工 `LiveVoiceMediaSession`、通知快捷回复挂载 + 实测抓出的 `SystemPermissionRouter` `SecurityException` 防崩修复 |
| R2-G3 主入口与聊天覆盖层闭环 | `10c1cc3` | 已闭环（CRITICAL #1, #5; HIGH #6–#8, #10, #14–#15; MED #16, #19, #21, #23–#24）：`ErrorRecovery` WorkManager 调度、17 域命令面板喂数、时间轴边轨/就地回退/4 层停止/服务器队列、`UpstreamSlashCommandOverlay`/SmartPaste、KeepAwake/持续通知/未读同步、首启 Onboarding+What's New、ThemePack v2 全局排版（历史表述；现行唯一主题规范为 HermesThemePackSpec）、Health Connect Rationale |
| R2-G4 路由处理器业务闭环 | `4e52304` | 已闭环（CRITICAL #4; HIGH #11–#12; MED #17–#18, #20, #22–#23）：LiveVoice 链式回合、SAF 备份/日志/文件上传下载/分享/版本历史、分屏增强统计、多服指挥中心/`MarkRead`、`switchConnection`+`CustomTabsIntent`、模板权限、SAF `.vsix` 导入 |
| R2-G5 Agent 管理与子代理控制 | `3b29bcd` | 已闭环（HIGH #6, #9）：`ProfileSettingsScreen` 接入 `distributionClient`/`profileClient`/SAF `.tar.gz`/快捷面板回调；`SubagentActivity` 接入 `SubagentControlClient` 干预栏与进程控表 |
| R2-G6 多 ABI 更新与混淆规则 | `bcc843d` | 已闭环：`AndroidUpdates` 支持 `arm64-v8a`+`x86_64` 多 ABI；`app/proguard-rules.pro` 已入库留作按需启用（发布构建有意保持 `isMinifyEnabled = false`） |
