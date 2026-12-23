# 应用与服务的网络边界

[逐项源证据及复跑入口](service-dependencies.md)记录每个静态调用位置、路由、适用条件、服务标识、执行面、处理策略和未验证原因。这里解释跨文件的数据流以及需要人工确认的边界。表中的处理方式是验收要求。实际通过项另按功能记录测试环境和结果。

## 判断规则

- `phone` 是 Android 进程，`android-or-handler` 是系统或用户选定的外部应用。`selected-hermes` 代表当前选择的 Hermes，可能是手机内置实例或远端服务器。`remote-hermes` 仅指远端。`packaged-hermes` 是锁版运行时的参考实现，已连接的其他服务器可以有不同版本、能力和配置。`push-relay` 与 `build-host` 也有各自的网络环境。
- 同一域名的不同服务、账户、授权、资源和请求方法可以有不同结果。`ServiceTarget` 的实际范围应保持进程内隔离，禁止记录用户提供的完整地址、参数、令牌、消息或个人资料。`service_id` 是审计分类，多数协议与 `ServiceId` 同名。目录、声明与系统交接的分类无需一一变成应用探针。
- 先依据当前权限读取本地内容、草稿和阅读位置。`NetworkEnvironment` 是设备信号。`ServiceAvailability` 以具体目标的真实观测为准。DNS、连接失败、超时、认证、授权、限流和服务异常各自处理。远端 Hermes 的工具或模型报错不能改变手机直接访问该服务的状态。反之亦然。
- 可见的只读内容可以复用在途结果和有期限的缓存。路由变更、账号切换、权限撤销或新的响应使旧结果失效。只读操作也可能创建票据、触发扫描或暴露数据，应遵守 `effect` 和调用条件。状态恢复只更新可读信息，不自动登录、充值、提交、批准、安装、上传、执行命令或续发消息。
- `ServiceChecks.status` 复用用户所选服务器的 `probeServerHealth`。公开网页检查见[首用与关于](service-attribution.md)。这两者都不能推断其他服务正常。`hermes-android.invalid` 是处理特定合成 DNS 回答的哨兵，`on-device.hermes.invalid` 是本机虚拟源，均不属于互联网连通性测试目标。

## 手机上发起的请求和系统交接

| 源码位置与调用 | 实际依赖 | 可用边界和处理 |
| --- | --- | --- |
| `Api`、`HermesNativeAuth`、`HermesLoginProtocol` | 选定远端的 `/api/status`、`/api/auth/providers`、`/auth/native/authorize`、`/auth/password-login`、`/auth/native/token`、`/auth/native/refresh`、`/api/auth/me` | 传输、认证、浏览器交接分别观察。超时保留输入意图。账号失效时只要求该授权重新确认 |
| `PhoneGateway → GatewayService → RuntimeWorker` | 模拟 HTTPS 来源映射到应用私有的 `127.0.0.1`。Binder 用 `PhoneProtocol` 区分设置、启动、转换、授权、HTTP 与 socket | 进程启动、运行时包、权限、实例归属和 grant 分别核验。断网可以继续本机处理，不能由回环成功推断模型在线。`ToolHosts.refresh` 还会解析选定工具和账号主机 |
| `NativeGateway → NativeGatewaySocket` | 选定 Hermes 的 `/api/auth/ws-ticket`、`/api/ws`、同一连接的 RPC、事件和反向请求 | 会话、档案与授权绑定。断流保留已接收内容，区分回放、等待、执行中与完成。只读对账后再由用户决定下一步 |
| `BotScreenClient.openStream`、`TerminalClient.connectTab/closeTab` | 受限于当前 origin 的 `observe.path` 或 `/api/display/ws`。终端有 `/api/host-terminal`、`/api/pty`、`/api/console` | 动态授权路径和固定路由单列。连接中断不能自动重发键鼠、终端输入、安装或关闭命令 |
| `ProviderModels.list/request` | 按所选配置请求 `/models` 或 `/v1/models`。Anthropic 官方入口带 `limit=1000` | 配置模板与已保存凭据都不授权轮询。保留上次选择并允许显式刷新。`ollamaTagsRequest`、`ollamaShowRequest`、`lmStudioModelsRequest`、`lmStudioLoadRequest` 仅查到请求构造器 |
| `RuntimeWorker → ModelRelay.serve` | 本地 `POST /v1/chat/completions` 转发到提供商 base 加 `/chat/completions`。`GET /v1/models` 复用上面的发现请求 | 区分回环授权与外部推理。展示已保存模型时不能宣称可推理。请求中断禁止重新生成 |
| `phone_accounts.inventory`、`AccountProvider` | Nous、OpenAI Codex、MiniMax、xAI 的设备码登录、浏览器允许域名和运行时推理地址分别列在 `account.*`。`curated_models_for_provider → provider_model_ids` 可经配置的 relay、在线 fetcher、插件或缓存，再用 `static_catalog` | 登录、发现和推理单独判断。静态候选离线仍可显示。忘记账号或超时后不得自动推进授权 |
| `phone_documents/feeds.py → POST /phone/feed → PublicLinks.read` | 用户明确选择的公开源和逐跳地址，先检查 DNS 与目标限制 | 重试时重新校验，失败保留原地址和已有结果。不得批量探测订阅 |
| `LiveVoiceClient`、`NativeVoiceSocket` | 先向 Hermes 取得语音会话或租约。非 chained 且有 URL 时直连 grant 指定的音频 WebSocket。另有 `/api/audio/transcribe-stream`、`/api/audio/speak-stream` | Gemini、Grok、GPT、ElevenLabs 的直连 URL 取自真实 grant。录音权限、设备采集、租约和远端状态分开。断流停止采集与播放，重新开始需要新确认 |
| `RichMediaEmbeds` | 已授权后访问 YouTube、Vimeo、Spotify、publish.twitter.com 的 oEmbed，或 Google Maps、Apple Maps、OpenStreetMap 的受限链接。`setDataSource` 与 `setVideoURI` 可处理本地或合规远程资源 | 按账号和用户意图先判断隐私模式，再用缓存或按需加载。默认提取器限制已知提供方。通用 OpenGraph 构造器不能算任意网页预取。失败保留原链接和文字 |
| `EmbeddedBrowser`、`WebCommentBridge` | Gecko 外页、跳转、页面脚本和子资源由网页决定。另有受控本地预览源与 `about:license`。`web-comment-ext/content.js` 的原生消息交给应用 | 页面与本地批注独立。加载失败仍保留文档入口。网页 URL 及子资源不加入通用启动检查 |
| `PhoneShell`、`gateway/phone-shell/worker.js` | WebView 本地 worker，设置阻止网络加载，worker 与宿主通过消息通信 | 本地脚本执行依赖运行时和允许能力。外部操作需追踪宿主真实出口 |
| `ClientRelease`、`AppUpdates`、`AndroidUpdates` | GitHub releases/latest HEAD，GitHub API 最新版或 tag，`SHA256SUMS.txt`，APK HEAD 和范围 GET。只接受源码允许的 GitHub 资产主机与跳转 | 元数据、校验文件、资产、安装器分开。保留当前版本。中断后校验部分文件，遵守既有下载授权。不能因联网恢复自动安装 |
| `VsCodeThemeImporter` | Visual Studio Marketplace 查询与返回的 VSIX 资产地址。文件选择、解析与保存是另一条链路 | 获取失败保留当前主题与可用本地导入。不得引入已淘汰的主题格式或凭据 |
| `RelayFirebaseClient`、`RelayMessagingService` | 用户开启后使用 Firebase Installations 与 Play services 消息注册。`relay/server.py` 的 FCM 服务端请求走 `fcm.googleapis.com/v1/projects/{project}/messages:send` | 本机注册、转发服务、Hermes 消息状态三者独立。只读刷新可用时保留。解除授权或更换账户立即停止后续动作 |
| 文档选择器、`PhoneFolder`、`PhoneStagingFile`、分享 Intent | `ContentResolver` 打开用户选定的内容提供方，可能依赖云端。MediaStore、CalendarContract、ContactsContract、Health Connect 有各自的本地访问授权 | 未下载资源可提示本地副本或重新选择。写入失败先确认文件和授权，禁止重复提交。系统分享成功只说明完成交接 |
| `PhoneContextLocation`、`GuideSetup`、`ListeningService`、`SystemSpeech` | 位置缓存和 GPS 与网络定位、Geocoder 分开。系统语音识别依赖选定引擎，TTS 需检查声音是否要求网络 | 优先符合用户设置和权限的本地能力。无法解析城市、语音失败或撤权时保留文字输入与已有内容，不能自动补录 |

## 由选定 Hermes 发起的后续操作

每个已绑定的 `hermes.rest.*`、`hermes.rpc.*`、`hermes.ws.*` 与 relay 操作都有独立证据行。下表解释容易被误归到手机网络的下游调用。主机可以是内置实例。其他远端版本应依据实际能力和响应判断。

| 链路 | 下游证据与边界 | 失败与恢复 |
| --- | --- | --- |
| 会话、历史、项目、文件、日志、备份、记忆、配置 | `Api`、`SessionControlClient`、`ServerDeliveryClient`、`SystemOpsClient` 的服务端文件和记录要求能到达选定实例。可见缓存和本地日志另算。终端后端可以位于其他机器 | 显示最后获准的数据和来源，保留草稿与阅读位置。`POST /api/fs/rename` 的 501 可表示文件系统不支持原子重命名 |
| 发送、后台任务、多 Agent、工作组、审批、定时任务 | `prompt.*`、`groups.*`、`subagent.*`、`approval.*`、`clarify.*` 与 `/api/cron/*` 控制宿主执行。模型、工具、频道或子 Agent 的真实后续调用依配置而定 | 断连不等同于服务器已停止。根据 receipt、历史、队列和事件只读核实。发送、触发、取消、授权及重试必须保留原意图与权限 |
| 模型配置和发现 | `ProviderCatalog`、`ProviderRegionVariant`、`LocalServiceTemplate` 分别有 33、24、24 条。上游 `models_catalog_static.py`、`codex_models.py` 与插件分别展开 501 个供应商和静态模型组合、58 条插件候选。另有 14 个内置目录 fetcher、74 条配置或覆盖声明。`model_catalog.py`、`agent/models_dev.py` 含 Nous、GitHub 和 models.dev 元数据源 | 可配置主机、区域与 SDK 运行参数在使用时解析。静态名称不是线上型号全集。模型列表、额度、授权、可用上下文和真实推理分别判断 |
| 本地模型下载与运行 | `LocalModelsClient → /api/local-models/* → hermes_cli/web_routers/local_models.py`。`hf_browse` 使用 Hugging Face。锁版 `catalog.json` 记录 24 个模型、辅助文件和变体来源 | 本地硬件、磁盘、已下载权重、运行时安装与仓库访问分开。暂停、恢复、导入和启用分别确认。`boot.py` 设置 `HF_HUB_OFFLINE`，该变量不证明自定义 HTTP 客户端均禁止联网 |
| 技能 | `CapabilityManagementClient → /api/skills/hub/* → web_routers/skills.py → tools/skills_hub_search.py`。来源包括 Nous 索引、GitHub 与 raw、ClawHub、skills.sh、LobeHub、browse.sh、本地可选技能和用户源 | 可用来源继续显示。不可用来源单列失败和手动刷新。扫描、安装、更新、卸载与实际执行均为不同操作 |
| 插件市场、渠道和提供方 | `/api/dashboard/agent-plugins/*` 与 `plugins_cmd_install` 用锁定仓库或用户指定来源。3,240 个市场仓库项按来源和 pin 分别记录，GitHub 3,236 项、GitLab 4 项。另有 2 个移除标记。`plugin.yaml` 中有 37 个模型提供方、21 个平台、32 个后端声明 | 目录项、下载、允许安装、注册、启用、权限和运行状态分别确认。目录中 2,922 个文档、2,644 个截图、1,080 个图片、5 个主页、7 个二进制记录是元数据。Android 的当前目录解析不据此自动下载 |
| MCP | `BotCapabilitiesScreen → getMcpCatalog/installMcpCatalogEntry → web_routers/mcp.py`。锁版 GET 返回两个空列表，POST 安装固定 410。配置服务器仍有 `/api/mcp/servers`、测试、授权及工具发现。实际执行可为本地命令或宿主访问远程服务 | 用实际主机返回的能力决定目录。保留手动新增。410 不能把全部 MCP 服务或整机标记为离线 |
| 外部预览与 Git 评审 | `/api/git/github-pr → github_pr_preview.py` 可以用 GitHub REST 或 gh。`/api/linear/issue → linear_issue_preview.py` 可以用 Linear GraphQL 或授权连接器。Git 工作树和 diff 也可能只是宿主本地操作 | 预览失败保留文字与链接。GitHub 网页、API、用户配置的 Git 远端权限分开。禁止自动重复 push、建立 PR 或回滚 |
| 账号、额度、云实例与网关连接 | `billing.*`、`subscription.*`、`free_tier.*`、`/api/portal`、`/api/cloud/*`、`/api/gateway-connections/*` 各自经过当前 Hermes。门户、指定远端、SSH 和 OAuth 需要宿主或浏览器执行后续步骤 | 401、403、429、过期和暂时错误分别处理。允许读回已有订单或连接状态。不得自动充值、订阅、铸造凭据或重新登录 |
| 消息渠道和托管连接器 | `MessagingChannelsClient`、`HostedConnectorsClient` 经配置的 Hermes 平台、连接器服务、登录浏览器或外部 App。Telegram 与 WhatsApp 配对有独立会话 | 配对查询 410 可能表示已过期。由用户开启新流程。保持其余平台、现有账号和离线帮助可用 |
| 手机动作 | `/api/plugins/hermes-mobile-app-connector/*` 映射到锁定连接器。16 个工具中 2 个为设备或结果查询，14 个请求 Android 动作。Android 另声明 `calendar.list`、`calendar.update`、`calendar.delete`、`reminders.delete`，未见同版插件对应请求。`device.*` 反向 RPC 与后台同步入口分开 | 用户授权、系统权限、绑定、待处理请求和已提交结果逐项核验。工具声明不构成设备授权。执行过程中断先确认结果，不能重复创建、删除或修改 |
| relay 通知与后台唤醒 | 服务端连接器可发 `/devices/{id}/wake`、`/notify`、`/activity`。手机侧 `PushRelayProtocol` 走 `/v1/*` 的登记、同步、确认、读取与撤销。`RelayJobs`、`RelayWorkManagerSync`、`MobileConnectorBackgroundService`、通知回复及一次性授权的重试各自有触发入口 | 避免全局网络恢复器接管既有任务。仅处理仍有效且用户明确授权的任务。恢复网络不能自动补发聊天或重新执行敏感动作 |
| 诊断分享 | `ParityWorkspaceRoutes → SystemOpsClient.shareDebugReport → POST /api/ops/debug-share` 先校验同意。`hermes_cli/debug.py → diagnostics_upload.py` 向配置的门户请求 `/api/diagnostics/upload-url` 后使用返回的地址上传 | 保留本地日志与诊断。`diagnostics.share_nous` 构造器与 `paste.rs`、`dpaste.com` 常量不能当作当前客户端的独立活动上传出口。失败后需要重新确认 |

## 隐式依赖与未查明边界

- `service_sdk.py` 从 AGP 合并报告只保留公开依赖坐标，按精确版本读取已缓存的 AAR。它读取 Java 类常量池中的具体方法引用和一组已核实的组件符号。原生代码、反射、运行时加载的代码和外部系统服务不能靠这些符号穷尽。`service-calls` 中 `file` 为逻辑 JAR 路径，`owner` 是类名，方法引用的 `column` 为常量池索引。
- `EmojiCompatInitializer` 可通过系统字体提供者获取 emoji。`MlKitInitProvider` 与 ML Kit 的 DataTransport、CCT 引用仍在。随包 OCR、本地字体和这些 SDK 的后台能力分别判断。Firebase 自动初始化提供者已由应用清单移除，不能据此声称所有 Google SDK 都没有流量。
- `FirebaseInstallationServiceClient` 引用 `firebaseinstallations.googleapis.com`。`GmsRpc` 依赖 Play services。`TopicSubscriptionClient` 和 `ImageDownload` 是 SDK 具备的能力，当前 relay 发送数据唤醒消息，不据此推定主题订阅或图片下载已经发生。Gecko 的代理、媒体、故障报告以及 Media3 的网络组件也需以实际行为为准。
- `service_build.py` 记录 Python OCI 层、Termux 源、运行时源码、Node worker 模块、relay 部署依赖和上游 uv 锁。Gradle 仓库与构建依赖只属于构建主机。锁文件中的包不等于所有 ABI 都已安装的模块。安装状态、私有服务、用户自定义脚本、未来插件和真实远端版本只能在获准环境逐项查证。
