# 连接 Hermes Agent 1.0.4

本客户端按 [Hermes Agent v1.0.4 正式标签](https://github.com/NousResearch/hermes-agent/releases/tag/v1.0.4) 的 [`3158e0779add`](https://github.com/NousResearch/hermes-agent/tree/3158e0779add50282a6fa69e16e4eb2a26a9a623) 核对。Android 的版本号用来标识本次对照的上游版本。每个站点开放的功能还受登录方式、网关配置、插件和 Bot 权限影响。

## 第一次连接

1. 在自己有权使用的 Hermes 网关上确认 Webapp 已启用。可以先在手机浏览器打开站点。App 需要带有效证书的 HTTPS 根地址，例如 `https://hermes.example.com`。非默认端口也要填上。请勿把令牌、用户名、密码或浏览器的临时登录链接填进地址栏。
2. 在「服务器地址」填写同一个站点。服务端提供 Nous 登录时，在系统浏览器完成授权并回到客户端。站点提供原生密码登录时，也可以选择账号密码。仅配置启动链接、会话令牌或通用 OIDC 的站点可能没有适用的手机登录入口。
3. 登录后选择一个有会话权限且已配置模型的 Bot。聊天、群组、项目、移动设备和语音的可用范围可以不同。

站点管理员可查看上游的[网关 Webapp 说明](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/docs/content/en/user-guide/features/web-dashboard.md)与[远程登录配置](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/docs/content/en/user-guide/features/webapp-auth.md)。按上游建议，单独使用密码认证的站点应限制在受信任的局域网或 VPN 内。本客户端仍要求 HTTPS。已有可用地址的用户无需为更新 App 重建站点。

## 这次更新的行为

- **模型选择**　打开列表先显示当前 Bot 已读取的模型，同时向站点重读。普通打开沿用站点自身的模型商缓存。站点发出 `model_catalog.changed` 时，可见的列表再读取一次。关闭后停止监听。界面不会因目录变化自动更换会话模型或提交草稿。
- **首轮会话**　选择模型会更新本地草稿，发送时再按当前 Bot 和可用模型校验。已有会话的模型切换以服务端回执为准。
- **语音**　输入框使用听写流程。实时转写的中途文字仅供查看，最终结果用于草稿。语音合成支持带可选错误说明的回退消息，已经开始播音时不会因一条回退消息重新朗读整段。
- **日历和位置**　站点启用移动连接器后，在共享页按次确认。连接空闲过久时，下一次领取会建立新连接。已发送的领取请求不会因丢失响应自动重发。结果回执不明时，先查询原请求，避免重复读取手机数据。
- **关于**　从「关于 Hermes」可打开项目主页、Nous Research 官网、发布页和问题反馈。浏览器只在点按相应链接时打开。

## 站点排查

| 现象 | 先检查 |
|---|---|
| 无法选择登录方式 | 核对根地址、证书以及站点返回的[可交互登录方式](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/hermes_cli/dashboard_auth/routes.py#L283-L299)。 |
| 可以登录，打开会话却失败 | 检查反向代理能否转发 `/api/auth/ws-ticket` 和 `/api/ws` 的 WebSocket 升级，及当前账号对所选 Bot 的访问权限。 |
| 模型列表与预期不同 | 先核对所选 Bot 的模型商和模型权限。客户端优先读取 [`model.options`](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/tui_gateway/methods_complete.py#L320-L334)，必要时按权限使用 [HTTP 目录](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/hermes_cli/web_routers/models.py#L175-L206)。站点未发送[变化通知](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/tui_gateway/contracts/events.py#L960-L961)时，可关闭再打开列表。 |
| 文字可用，语音或设备能力不可用 | 分别核对 Bot 的[语音配置](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/hermes_cli/web_routers/audio.py#L582-L625)、手机授权与站点所需的[移动连接器](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/plugin-catalog/hermes-mobile-app-connector.yaml)。基础文字聊天无需额外安装移动连接器。 |

## 在本地验证

按 [README](https://github.com/505406227/hermes-android#从源码构建) 配好环境后运行 `./gradlew :app:testDebugUnitTest --tests '*ModelCatalogRefreshTest'`。该测试使用本机一次性证书、回环 HTTPS 和模拟的 WebSocket 对端，覆盖模型列表、连接回收、迟到通知和跨 Bot 隔离。设备测试 `ModelCatalogDeviceTest` 覆盖打开、收起、重复打开和更新期间保留搜索条件。测试无需服务器账号和模型密钥。

公开反馈请只附客户端版本、Android 版本、复现步骤及已脱敏的提示。不要附站点地址、授权链接、密钥、聊天原文或个人图片。
