# 连接 Hermes Agent 1.1.2

本客户端按 [Hermes Agent v1.1.2 正式标签](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.2) 的 [`d8778557d325`](https://github.com/NousResearch/hermes-agent/tree/d8778557d325ba4ad5c7da02ec9717c7e7b72e66) 对齐内置运行时与协议基线。远端 `v1.1.1` 服务器继续受支持，未提高最低远端服务版本。Android 的版本号用来标识本次对照的上游版本。每个站点开放的功能还受登录方式、网关配置、插件和 Bot 权限影响。

## 断线、排队和保存

- 重新连接时按原消息的接收记录核对结果。支持[任务核对](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/gateway/session_detached_workers.py#L282-L307)的服务完成自动检查后，可以手动核对。核对不会重发消息或放弃任务。
- 服务提供剩余时间时，审批和提问按原来的截止时间倒计时。服务重启后只恢复它明确保留的[待回答问题](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/gateway/session_prompt_ledger.py#L254-L271)。回答会作为下一条输入排队，旧审批不会自动授权。
- 回复没有写入历史时，请先复制保存。若已有回复记录，只有任务结束状态未写入，无需重发。停止任务后如提示队列仅临时暂停，请在服务重启前核对待发内容。

## 模型和思考等级

新会话先读取当前 Bot 的默认设置。某个模型能否选择「持久」取决于服务端为它返回的[思考能力](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/inventory.py#L703-L730)。切换 Bot 或模型后，以新选择对应的可用项为准。

任务运行期间，网关可能[暂存下一轮的选择](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/gateway/session_deferred_pick.py#L105-L114)。等待期间仍显示当前设置，任务结束后再核对。看到「待确认」可点提示重新读取，看到「尚未生效」可重新选择。无法读取实际思考等级时显示「未知」。

## 第一次连接

1. 在自己有权使用的 Hermes 网关上确认 Webapp 已启用。可以先在手机浏览器打开站点。App 需要带有效证书的 HTTPS 根地址，例如 `https://hermes.example.com`。非默认端口也要填上。请勿把令牌、用户名、密码或浏览器的临时登录链接填进地址栏。
2. 在「服务器地址」填写同一个站点。点「使用 Nous 登录」后，支持应用内标签页的浏览器会在 Hermes 上方打开授权页，并可沿用该浏览器的登录状态。确认授权后，标签页自动关闭，Hermes 核对账号并进入应用。站点提供原生密码登录时，也可以选择账号密码。仅配置启动链接、会话令牌或通用 OIDC 的站点可能没有适用的手机登录入口。
3. 登录后选择一个有会话权限且已配置模型的 Bot。聊天、群组、项目、移动设备和语音的可用范围可以不同。

关闭未完成授权的标签页会取消本次登录。登录超时或应用进程被回收后，可重新点登录。没有浏览器支持应用内标签页时，Hermes 会打开普通系统浏览器，授权后需要手动返回。无浏览器时可安装或启用支持 Custom Tabs 的浏览器，或使用站点提供的密码登录。

站点管理员可查看上游的[网关 Webapp 说明](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/user-guide/features/web-dashboard.md)与[远程登录配置](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/apps/docs/content/en/user-guide/features/webapp-auth.md)。按上游建议，单独使用密码认证的站点应限制在受信任的局域网或 VPN 内。本客户端仍要求 HTTPS。已有可用地址的用户无需为更新 App 重建站点。

## 旧版服务器

手机和服务器不必同步升级。能用哪些功能取决于站点和当前 Bot。服务器没有提供手机文件访问时，开关不可用，仍可继续聊天。

悬浮气泡使用普通私聊。操作手机还需要服务器支持用户设备上的 [Computer Use](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/tools/user_device/schema.py#L58-L80)，且对应 Bot 已启用这个工具。能共享文件的旧服务器不一定能操作屏幕。

构建 46 在 Android 14 模拟器上分别连接了未打补丁的 [1.0.0](https://github.com/NousResearch/hermes-agent/releases/tag/v1.0.0) 和 [1.0.8](https://github.com/NousResearch/hermes-agent/releases/tag/v1.0.8) 隔离网关。两版都能读取思考等级、发送消息、接收回答、重开会话并从历史读回一问一答。另在模拟器内启动了随应用打包的 1.0.8 并核对聊天记录。测试使用临时身份和模拟模型，未连接生产站点。

另用两版网关的原生接口单独验证了连续调整思考等级。开始时为低档，在回答期间依次选择高档和中档。两次均返回 `deferred`，当前任务保持低档，结束后读回中档。这个测试核对网关行为，手机菜单的可选项仍取决于具体模型。

此前的兼容性测试也在隔离环境中逐一发送消息并重开会话。

- **0.22.7、0.23.6**　能聊天和查看历史。这两版没有提供共享手机文件的接口。
- **1.0.0 至 1.0.4**　以上五版都验证了从手机共享目录读取文件。1.0.4 还验证了搜索、保存和拒绝访问。

测试使用临时身份与本地 HTTPS 入口，未覆盖每种自托管登录配置。手机端无需给服务器打补丁。文件和屏幕操作见[使用说明](android.md#让助手使用手机)。

## 站点排查

| 现象 | 先检查 |
|---|---|
| 无法选择登录方式 | 核对根地址、证书以及站点返回的[可交互登录方式](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/dashboard_auth/routes.py#L291-L306)。 |
| 可以登录，打开会话却失败 | 检查反向代理能否转发 `/api/auth/ws-ticket` 和 `/api/ws` 的 WebSocket 升级，及当前账号对所选 Bot 的访问权限。 |
| 模型列表与预期不同 | 先核对所选 Bot 的模型商和模型权限。客户端优先读取 [`model.options`](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/tui_gateway/methods_complete.py#L333-L358)，必要时按权限使用 [HTTP 目录](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/models.py#L175-L206)。站点未发送[变化通知](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/tui_gateway/contracts/events.py#L974-L975)时，可关闭再打开列表。 |
| 文字可用，语音、日历或位置不可用 | 分别核对 Bot 的[语音配置](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/audio.py#L582-L625)、手机授权与站点所需的[移动连接器](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/plugin-catalog/hermes-mobile-app-connector.yaml)。基础文字聊天无需额外安装移动连接器。 |

## 远端部署核对清单

| 功能 | 如何核实 |
| --- | --- |
| Bot、资料和聊天 | `runtime.describe` 只说明连接初始实例的运行信息。用 `profiles.describe(name)` 核对目标 Bot 的名称和配置，再确认新建及重开的会话都由该 Bot 处理。 |
| 群聊 | 确认 `gateway.ready.payload.session_authority == true`，再检查 `groups.capabilities` 返回的可用功能和当前账号的群组权限。 |

## 在本地验证

按 [构建说明](local-gateway.md#从源码构建) 配好环境后运行 `./gradlew :app:testDebugUnitTest --tests '*ModelCatalogRefreshTest'`。该测试使用本机一次性证书、回环 HTTPS 和模拟的 WebSocket 对端，覆盖模型列表、连接回收、迟到通知和跨 Bot 隔离。设备测试 `ModelCatalogDeviceTest` 覆盖打开、收起、重复打开和更新期间保留搜索条件。测试无需服务器账号和模型密钥。

公开反馈请只附客户端版本、Android 版本、复现步骤及已脱敏的提示。不要附站点地址、授权链接、密钥、聊天原文或个人图片。
