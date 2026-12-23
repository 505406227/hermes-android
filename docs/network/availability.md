# 服务可用性接入约定

先显示当前用户有权读取的缓存或首次使用界面。定位某个动作时，要同时标出谁在执行、涉及哪个实例和对象，以及哪些依赖可选。应用没有一个能代表全部服务的「在线」开关。

## 页面与动作

`Api.services` 属于当前实例和登录代次。换号、登出、实例关闭后，旧对象退役。界面随当前账号重新取值，异步任务在发送前捕获该对象，完成时仍写回同一对象。不要把它放进跨账号单例。未创建 Api 的首次启动页或公开链接区，在共同上层调用 `rememberPublicServices()`，随上层销毁即清空。独立宿主可创建 `ServiceAvailability()` 并在结束时调用 `retire()`。

```kotlin
val owner = api.services
val target = owner.rest("/api/profiles")
val observed = rememberServiceState(owner, target)
val decision = owner.decision(listOf(target), hasCache = authorizedRows.isNotEmpty())
if (decision.useCache) ShowRows(authorizedRows)
if (observed.issue == ServiceIssue.AUTHENTICATION) ShowSignIn()
if (observed.status == ServiceStatus.UNAVAILABLE &&
    owner.shouldCheck(target, manual = true)
) {
    RetryButton { refreshDirectoryAfterCheckingPermission() }
}
```

示例中的页面控件和业务读取由调用方提供。状态只为展示和只读检查提供建议。权限、账号绑定、在途标记和写操作保护仍由真实业务校验。任何缓存均须先通过当前身份和授权检查。动态路由、会话或文件必须使用与请求相同的编码路径和 Bot 范围。`required` 只列操作必需的目标，`optional` 列增强能力。每个需要实时变化的目标都用 `rememberServiceState` 或 `observe` 订阅。纯本地动作的依赖集合为空。

| 需要判断的事实 | 观察目标 | 不能据此推断 |
| --- | --- | --- |
| 手机是否有默认路由 | `rememberDeviceNetwork()` 返回 `kind`、`validated`、`metered`、`captive`、`blocked` | 某个外部域名必然能访问，远程 Hermes 能访问模型 |
| 手机访问所选 Hermes | `owner.rest("/api/profiles")` 或 `owner.rest(encodedPath, method, profile)` | 其他端点、其他 Bot 或模型可推理 |
| 网关连接或单个 RPC | `owner.socket(profile)`、`owner.rpc("model.options", profile)` 或带会话参数的 `rpc` | 名录、模型缓存可读即代表提供商可达 |
| 本机模型调用与远端模型调用 | `owner.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of(providerId, modelId), profile)` | 手机直接访问同一家服务的结果 |
| 手机直接向第三方请求 | `ServiceTarget.phone(service, action, ServiceScope.of(objectId))` | 任一 Hermes 实例访问相同服务的结果 |
| 已保存服务器匿名状态 | `ServiceTarget.health(server)` | 已登录、已取得授权或某个 WebSocket 已就绪 |

本机实例的 HTTP、RPC 与音频套接字走 `LOOPBACK`。它的外部请求走 `LOCAL_HERMES`。远程实例对应 `GATEWAY` 和 `REMOTE_HERMES`。若用户把远程 Hermes 经隧道映射到本机，手机到隧道入口仍是 `LOOPBACK`，下游仍属 `REMOTE_HERMES`。没有可用公网时仍可尝试局域网和回环。无默认网络时暂停需要该路由的自动读取，回环读取继续。系统只限制本应用时，反馈 `APP_RESTRICTED`，不能说整台手机离线，也不能阻断用户主动打开外部处理程序。手机失去网络时，应分别呈现手机与网关之间的连接状态、远端下游的最近有效证据。没有证据时保持 `UNKNOWN`。如果手里只有模型列表、静态候选、旧数据、浏览器跳转结果或笼统错误，不能上报模型可达或不可达。

## 真实请求与退化

统一 HTTP 层只记录实际响应及传输错误，不解析业务正文。双向套接字在收到合法 `gateway.ready` 后才记为就绪。已通过路由校验的 RPC 回执也只代表该 RPC。若页面能区分更具体的对象，给 Hermes 的 Request 加 `tag(ServiceTarget::class.java, owner.rest(path, method, profile, subject))`，同一对象用相同的 `subject` 订阅。仅使用非敏感对象 ID 创建进程内不透明的 `ServiceScope`。不要传令牌、密码、地址全文、用户文本、任意查询或日志。

专用手机客户端可用 `client.observing(owner, target)` 包装只访问该目标的客户端。先按业务规则限制重定向、检查同意状态和权限，复用已有请求。使用业务专用的结果投影时，按下例标记该层的证据。

```kotlin
val owner = api.services
val target = owner.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of(providerId, modelId), profile)
val attempt = owner.begin(target)
// 只在原有操作已授权、确实执行且响应已通过业务校验后，选择符合事实的一项。
when {
    confirmedInference -> attempt.success()
    explicitProviderRateLimit -> attempt.failure(ServiceIssue.RATE_LIMITED, verifiedRetryAfterMs)
    explicitProviderTimeout -> attempt.failure(ServiceIssue.TIMEOUT)
}
```

未确认提供商实际执行时不写回。不要把手机端超时、用户停止、业务参数校验失败或权限检查拦截记为提供商故障。同一操作的迟到回调、已撤权 Bot 和已失效的网络代次会丢弃。不要依赖状态推断用户是否在等待，使用实际请求的在途标记。

- `AVAILABLE` 表示指定动作近期成功。`PARTIAL` 可用于保留可用结果，明确缺少的增强项。
- `UNKNOWN` 保留显式入口，允许用户主动尝试。`UNAVAILABLE` 依据具体原因提示登录、权限、网络、服务故障或等待限流解除。
- 没有统一隐藏策略。恢复时仅重新评估可见且授权的安全读取。消息发送、安装、审批、付款、权限申请、重扫与其他副作用必须由用户或原有明确授权业务发起。即使 GET 也要核实实际语义。
- 内存最多保留 256 个目标，通常 60 秒后回到未知。失败逐步退避约 3 至 60 秒。HTTP 429 和 503 解析 Retry-After 的秒数或标准日期，最长约一天。状态过期只刷新界面，不发请求。

## 读取、轮询与重试

| 调用方 | 约定 |
| --- | --- |
| 页面缺数据 | 在权限通过后用 `mayRead(target)` 或 `requireRead(target)`。后者抛出带原因和下次尝试时间的 `ServiceReadDeferred`。已有可用性证据不等于页面有数据。 |
| 用户主动重试 | 仅供用户刚点按的操作传 `manual = true`。可以跳过临时连接错误等待，不能跳过 429、服务器明确要求的等待、认证或权限边界。切网和暂停后返回也不能抹去服务端等待。 |
| 探测可见项目 | 用 `shouldCheck` 跳过有效期内已成功的探测。由业务层决定数据时效。 |
| 可见、已授权的定时读取 | 传 `pollWorkspaceReads` 的 `targets` 或调用 `awaitRead`。只列实际必需项。多个独立对象分开读取。网关读取按是否需要重新建连选择 `gatewayReads(profile)`，再加实际的 RPC。不要把写操作或会授予设备租约的领取请求放进轮询帮助函数。 |
| 具有相同实参和授权的读取 | `ServiceChecks` 按 owner、目标及 `epochFor(target)` 复用在途请求。最后一个读者离开即取消。跨窗口共享只读原始响应时各自校验授权、解析并应用。手动写入前用于确认权限的读取仍走独立校验。 |
| 工作进程 | 在合法的任务生命周期内使用 `DeviceNetwork.duringWork(context)`，常驻服务开始时 `watch`，结束时释放。不要为了检查网络新建后台任务。 |
| 文件和会话 | 请求体中的对象用 `Request.Builder.forServiceObject` 绑定。读取文件时仅取约定的路径和会话标识，立即转为内存键。文件 A 的状态不得代表文件 B。 |
| 第三方读取和套接字 | `client.observing(owner, target).newCall(request).consumeRead { ... }` 处理有大小限制的响应并支持取消。终端、屏幕和语音使用 `openObservedSocket` 观察实际打开、异常断开和拒绝握手。网关还要等待协议就绪。 |

```kotlin
val services = api.services
val target = services.rest("/api/profiles")
val route = services.epochFor(target)
services.requireRead(target, manual = userTappedRetry)
val rows = readAuthorizedDirectory()
if (api.services === services && services.epochFor(target) == route && stillAuthorized()) {
    showDirectory(rows)
}
```

上例只说明边界。实际目录读取已由 `BotProfileStore` 与 `NativeGateway` 处理。应复用它们。当前目录和 Bot 详情、计划列表、群成员、并行会话以及账号摘要各自判断读取条件。项目更新的版本指针、发布元数据和各个包分开。主题市场查询和具体版本的 VSIX 下载也分开。媒体预览先查当前账号对该提供商的许可，再查缓存和在途请求。撤回许可后拒收迟到结果。外部播放器、系统选择器、Gecko 页面、模型中继等需要各自的证据。消息中继的注册和单个事件操作相互独立。预留的 `RelayLiveActivityClient` 没有生产调用，不发探测，也不计作已验证功能。

## 会话和任务的只读边界

- 目录读取先核对账号代次，读取 `/api/profiles` 后立即收窄旧授权，再读 `/api/profiles/active`。两个读取各自受退避约束。仅在原实例、原账号、原 Bot 的连续授权仍有效时使用结果。某个详情暂时不可读时，不用它清空整个目录。目录本身返回 401 或 403 才会撤下全部旧路由。
- 计划预热走 `api.scheduledTasks(profile, automaticReads = true)`。先读列表，再按最近计划读取详情和运行历史。实际发出的每次 GET 都按编码后的路径和 Bot 单独检查，包含历史读取前的所有权核对。详情限流不代表历史不可用。认证失败仍交给上层。
- 读取并行方案、独立评审或预热历史使用 `readParallelComparison`。只用已确认的任务归属和分支起点，按原会话标识和 Bot 调 `GET /api/sessions/{id}/messages`，关闭内联图片并核对每页身份、顺序和偏移量。遇到一个会话的限流时，其他会话仍可刷新。已附着且执行状态可信的连接能提供运行中证据。没有连接时不推定任务完成。
- 尚未确认复制前缀的分支，保留原创建回执。用户主动进入该分支后，由 `ParallelStore.confirmForkSnapshot` 校验身份、物理行号、复制前缀和已有摘要。比较界面不能靠重新创建分支或猜测行号补齐。只有用户主动创建、进入和操作分支的流程才使用相应的原生挂载能力。
- 固定上游 v1.0.8 的[会话挂载](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/gateway/session_controls.py#L840-L955)可能更新策略、订阅和打开状态。[终端协议](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/tui_gateway/methods_session.py#L940-L968)还会复用或建立运行环境。禁止把 `session.resume` 当作自动检查。替代的[消息分页](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/sessions.py#L1060-L1126)可由服务器维护显示索引，手机不借此挂载、标已读、发消息、提交审批或启动任务。

### 群聊变更

列表、单个房间、日志和解散核对分别使用 `ServiceAvailability.groupTarget(method, profile, params)`。房间以当前实例、登录、Bot 和房间标识区分。`groups.state` 的 `include_disbanded` 查询有独立状态。`RoomReadAccess.beforeOpen` 排除没有可读目标的连接，`restrict` 在实际读取前后核对授权及网络代次。不要用它替代写操作中的前置核对。

`collectRoomRefreshes` 立即通知已打开的群聊，约 100 毫秒内连续抵达的房间变更合并去重。无目标或超过 512 个待刷新标识时另行刷新列表。保留已收到的独立房间刷新，不因另一个房间同时改变而取消前一项。切换账号、Bot 或丢失原授权时丢弃旧结果。

### 外链与音视频

打开面板只解析消息中的链接。读取外部资源前检查本次同意或已有站点许可。预览的内存条目属于当前账号、站点、对象、许可版本和连续有效的 Bot 授权。`RichMediaEmbeds.kt` 中的客户端在撤权时通过 `clearGrantCache` 清理对应预览和服务记录。新授权即使名称相同，也不能复用旧内容。单次操作的界面状态同时绑定当前会话。

只有主动播放才会打开 `TranscriptStream`。通过已授权的 HTTPS 客户端读取媒体范围并核对响应偏移。解码器获取本地数据源，不直接接收带有签名的地址。切网、撤权或关闭后停止旧流。新的播放由用户发起。媒体读取与预览、打开外部页面分开判定。

### 专用连接和后台通知

| 场景 | 证据与恢复规则 |
| --- | --- |
| 终端 | 按模式、标签和 Bot 区分连接。原终端标识存在且未主动关闭时，才允许在退避后重新附着。关闭宿主机进程是独立写操作。不得重发命令或批准。 |
| 桌面 | `display.observe` 票据、画面连接、RFB 握手、有效帧和控制租约逐项确认。获得画面不授权输入。 |
| 实时语音 | 手机直连引擎由 `liveVoiceService` 区分，网关转写与朗读由 `VoiceStreamPath` 分开。通话授权、音频流和生成对话的结果各自核对。不能以收到 SDP 应答证明当前通话页已有可用的 WebRTC 媒体传输。 |
| 已登记的通知 | 登记版本先同步，再按原事件和尝试核对回执。核查来源只读原会话、待办或授权群聊。领取、发布、已读和解绑均按实际协议回执判断，不能当作启动检查。 |

## 手机连接器交付

一次设备任务只产生一份结果。已完成或待核对的任务不能仅凭新租约再次执行。发送前在原有本机回执存储中登记请求标识和带密钥的摘要。结果正文、位置、联系人、授权决定和租约均不在回执中落盘。并发任务可以分别结算。

1. 初次提交只有一次 POST。冲突、存储繁忙或传输中断时只允许读取原请求。确认需要匹配 Bot、设备、请求、操作、参数、起止时间、状态及完整结果。明确拒绝、认证错误和限流不会触发第二次投递。
2. 只有完成操作的原前台任务在原授权内可选择交付原结果。第一次核对需明确读到原请求仍在执行且结果为 null。人离开、应用暂停、锁屏、撤权、网络换代、租约被拒或超过任务时限后不可交付。有效期不超过领取前开始计算的 30 秒和服务端请求期限两者中的较短者。后台收不到交互许可。
3. 选择「仅核对」只再读一次。选择「发送原结果」须再次校验原绑定、权限、Bot 和记录，仍未收到时才按原租约交付原内容一次。若已经入账则不再投递。设备操作不会重做。[上游结果事务](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/device/bridge.py#L462-L504)与[后续通知](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/device/continuation.py#L39-L125)分开处理，可能触发后续通知，交付前要告知。
4. 无法确认、取消或过期后，无正文可再发送。通过「核对共享结果」读取原服务器记录，逐笔比对本地已有请求和结果摘要。失败记录保留，其他已匹配记录可以独立结算。恢复网络不发起交付，也不重做设备操作。

## 更新与限流

版本指针与元数据可按已公开的发布规则互补。仅在取得有效发布指针时，才允许从该版本的公开文件核对校验和与长度。遵循 [GitHub 的 REST API 限流说明](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api)，元数据端点明确配额耗尽的 403 与 429 按响应头等待。普通权限拒绝仍作拒绝处理。安装包按版本和文件分别退避，校验与用户确认安装可在离线时继续。

「自动下载更新」只控制非计费网络的自动下载。关闭后仍向 GitHub 检查新版本。安装由用户确认。更新面板使用 `updates.services.watchNetwork(context)` 一次订阅版本与下载共用的网络状态。实际客户端接入系统回调，设备界面测试注入与下载判断相同的网络状态流。模拟网络、合成安装包和签名结果不能替代真实网络及系统安装验收。

动作级依据见[网络审计记录](../feature-audit/facts/network-core.jsonl)，执行条件和断言边界见[验证记录](../feature-audit/runs/network-core.jsonl)。同一测试可能只验证底层协议或一项权限判断，不能推算页面或整条操作已通过。

## 允许的主动检查

启动时复用已有前台目录读取及当前已选服务器的匿名 `GET /api/status`。其他保存地址在打开服务器列表或明确请求后按需检查。单个宿主沿用 `ServerDiscoveryReads` 的缓存和在途保护。跨窗口同一 owner、目标与网络代次合并在途读取，两个匿名检查共享并行上限。无消费者时取消，不后台轮询。

首次引导及关于共用 `OfficialMobileLink`。实际显示、可用处理程序和宿主的 `STARTED` 状态共同决定读者生命周期。仅在用户点按时打开浏览器或商店，返回后保留原步骤。

```kotlin
val reads = remember(links.services) {
    OfficialPlayReads { manual -> OfficialHermesPlay.check(links.services, manual) }
}
val play = rememberOfficialPlayState(links.services, visible && canOpen, reads)
// 仅在用户点按「重试」时调用 reads.retry()
```

官方项目为 [Hermes Agent](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile)，开发者为 Nous Research Inc.。唯一运行时目标由 `OfficialHermesPlay` 定义。仅在页面可见、宿主已启动且系统确认有可用公网时自动尝试一次独立 HTTPS HEAD。无 Cookie、凭据、设备标识和自动重定向。超时 3 秒，不下载页面正文。仅在目标、TLS、响应码及商店特征一致时确认网页可达。拦截页、未知响应和跳转不能当作成功。405 和 501 可能只代表不支持 HEAD，标记未知并保留主动打开。此结果无法判断 Play 商店是否安装、地区是否可下载或用户是否已访问。离线仍保留来源、致谢和「复制官方应用链接」。首启页的「在这台手机上运行」和「连接已有服务器」始终可进入对应表单。系统仅限制本应用联网时，不自动检查，不据此拦截用户选择的外部处理程序。

自动检查与显式重试共用目标、在途读取和退避。滚出可见范围、离开页面、宿主停止或网络代次改变时，释放相应读者。最后一个读者离开时取消请求。切回页面不会重放显式重试。仅在有用户操作时才能打开外部应用。
