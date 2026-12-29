# 自托管手机通知中继

只需要应用在线时的提醒，可以跳过部署。想在离开应用后补收提醒，需要管理员接好官方连接器和独立的 HTTPS 中继，再为每台手机登记。默认由 Android 定期补收，Firebase 唤醒可选。

## 在手机上登记

1. 用目标账号登录，进入「设置 → 消息与会话」，允许 Android 通知，打开「任务完成时提醒」或需要的待处理提醒。
2. 在「离开应用后的提醒」选择 Bot，点「核对中继并登记」。先看清 Bot 和 HTTPS 地址，再请管理员核对「安装摘要」和「范围摘要」，为本机[生成一次性登记码](#为手机发码)。只向可信管理员提供摘要，只在本机输入登记码。
3. 看到「已登记」后，和管理员一起[验证一条新回复](#验证一条新回复)。服务器显示已配对只表示能读到配置，不能说明这台手机已登记或后台已上报。

手机对官方连接器的配对只做 `GET /pair` 核对，不写入或删除配对，也不需要安装密钥、预览密钥或手机工具授权。详见[服务器配对和手机提醒的区别](../docs/mobile-actions-and-push.md)。

## 安装

管理员先在自己控制的隔离实例上用合成账号试验。不要把生产连接器改指测试服务。本中继接收官方移动连接器的 `POST /notify`、`POST /activity`（Live Activity 快照 v1，上限 32 KiB）、`GET /v1/activity`、`POST /v1/activity` 及 `POST /devices/{device_id}/wake`（静默 FCM `hermes_wake=1` 数据唤醒）。仍不提供正文预览或服务器配对管理。不要替换依赖这些功能的已有中继。

### 启动中继

1. 准备 Python 3.11 或以上版本和专用服务账号。进入本目录，在各终端把 `DB` 设为同一 SQLite 文件的绝对路径，所在的本地持久目录仅允许服务账号读写。未启用 Firebase 时无需第三方 Python 包。

   ```sh
   umask 077
   python server.py --db "$DB" serve --port 8719
   ```

2. 用两端都信任的 HTTPS 反向代理将专用域名或独立前缀转发到 `http://127.0.0.1:8719/`。代理剥掉外部前缀，仅放行 `POST /notify`、`POST /activity`、`POST /devices/{device_id}/wake`、`GET /v1/activity` 以及 `POST /v1/<op>`（`<op>` 仅限 `relay/server.py` 中 `OPS` 集合：`enroll`、`sync`、`bind`、`claim`、`posted`、`read`、`local`、`result`、`retire`、`firebase`、`activity`）。保留 Authorization、Content-Type 和原始 JSON 错误响应；请求体上限为 16 KiB，`POST /activity` 为 32 KiB。服务端已内置多线程并发上限与单连接 socket 超时，反向代理仍须强制限制速率、并发和总超时，关闭请求体与请求头日志。不要对外开放回环端口。只运行一个中继进程，共享磁盘、独立副本或回滚数据库会破坏去重保证。

### 配置官方插件

在运行目标 Bot 的 Hermes 配置下执行 `hermes plugins list`。手机登记支持 [Hermes Mobile Connector 2.0.3](https://github.com/NousResearch/hermes-official-plugins/tree/b9edfe2e231aa896917703dc7c968cf51a7ac322/hermes-mobile-app-connector) 和 [2.0.4](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector)。

- 缺少插件时，按[官方目录安装方式](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/README.md#L3-L19)运行 `hermes plugins install hermes-mobile-app-connector`，核对目录版本和依赖后按提示启用。
- 已安装但未启用时，用 `hermes plugins enable hermes-mobile-app-connector`。目录版本可能变化，请核对实际加载的版本。无需修改 Hermes 源码。

**请给实际处理对话的进程提供两项配置。** 在单一账号、单一 Bot 的隔离进程中，两版插件的回复回调都已用以下环境变量验证。Dashboard 和网关分开运行时，分别核对配对查询和后台发送能读到同一组值。只在管理员终端临时设置不会改变已启动的服务。

| 进程配置 | 应提供的值 |
| --- | --- |
| `HERMES_MOBILE_PUSH_RELAY_URL` | 中继的 HTTPS 根地址，可带代理前缀，末尾不加 `/notify`。不含账号、密码、查询参数或片段。 |
| `HERMES_MOBILE_PUSH_INSTALL_KEY` | 本安装独有的高熵随机密钥，32 至 256 个英文字母、数字、下划线或短横线。由管理员通过受控配置提供。 |

每个账号和 Bot 组合使用独立的安装密钥。公开信封不能区分共用密钥的来源。多账号或多 Bot 请隔离进程或使用各自的 Hermes 配置作用域，不要在共享进程设置全局安装密钥。变更后按部署方式让对应服务重新加载配置。

若已有 `platforms.push.relay_url` 和 `platforms.push.install_key`，确认它们与后台使用的是同一中继和安装。官方连接器[逐项解析配置](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/push/pairing.py#L327-L345)，优先使用调用方传入的平台字段，再查当前作用域的密钥或环境，最后查插件已有配对。[配对查询](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/push/pairing.py#L430-L442)可带平台字段，[后台发送](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/push/adapter.py#L1986-L1994)未指定目标时会自行解析。使用已有配置也应验证实际轮次，勿为排障重置配对。

### 为手机发码

在中继终端核对接收者、目标 Bot 和中继地址。安装摘要应与该安装密钥的 SHA-256 一致。将手机显示并核实过的两个 64 位小写十六进制摘要分别填入 `INSTALL_DIGEST` 和 `SCOPE_DIGEST`，使用运行中中继的同一数据库。

```sh
python server.py --db "$DB" invite --install "$INSTALL_DIGEST" --scope "$SCOPE_DIGEST"
```

每台手机单独发码，通过私密渠道交给接收者，须在 10 分钟内使用。新设备只收登记并启用相应提醒后产生的事件。遇到 `owner_conflict` 先核对账号和 Bot，勿更换数据库绕过绑定。命令中不要填原始密钥。切勿公开密钥、登记码、完整诊断、数据库或服务账号配置。

## 验证一条新回复

在测试账号独占的安静时段开启「任务完成时提醒」，让所有设备离开目标会话。登记后、回复后、手机同步后和阅读后，在中继终端分别运行同一条命令。

```sh
python server.py --db "$DB" summary
```

| 检查点 | 看什么 |
| --- | --- |
| 本机登记 | `active` 随有效登记增加。`wake_enabled` 只统计其中带 Firebase 安装标识的登记。 |
| 后台上报 | 通过正常聊天入口完成一次非静默、未中断的测试私聊，检查 `events` 是否增加。直接请求 `/notify` 无法验证插件回调。 |
| 投递与显示 | 等系统补收，或回到登记页点「立即核对」。`granted` 表示已分配投递权，`posted` 表示中继已收到应用的提交回执。另查实际系统通知栏。 |
| 已读同步 | 让新回复出现在有焦点的会话可视区，等同步后查 `acknowledged` 和另一端通知是否收起。仅打开会话可能已收起本机通知，不能据此认定跨端已读。 |

这些数字汇总同一库的有效登记和未过期事件。并发流量或记录过期时，不能把差值归给单条消息。只记录必要的计数变化，勿复制原始数据库或日志。

若 `events` 没增加，先查实际处理轮次的进程是否加载了目标插件、是否仍由旧推送插件发送、安装与地址是否一致，以及 HTTPS 证书链。再查静默、平台过滤和活跃设备抑制条件。HTTP 成功也可能表示已过滤或已去重。若已有事件，检查手机网络、账号与 Bot 权限、提醒开关、系统通知权限和「上次核对」时间。多端测试见[隔离联验](../docs/relay-verification.md)。

## 可选的 Firebase 唤醒

Android 的系统任务（WorkManager 15 分钟 `PeriodicWorkRequest`，即 `RelaySyncWorker`）仅在有网络时补收**通知**，间隔至少约 15 分钟，省电模式下可能更久；连接器工具唤醒没有 15 分钟定期兜底。要更及时唤醒已退出进程的客户端，可以为本应用单独准备有权操作的 Google 项目。只把[Firebase Android 公开选项](https://firebase.google.com/docs/projects/multiprojects)写入服务账号可读的独立文件，字段为 `project`（项目 ID）、`application`（Firebase Android app ID）、`key`（限制到该 Android 应用的客户端 API key）和 `package`（本版允许 `app.hermes.android`、`app.hermes.android.debug` 或 `app.hermes.android.preview`）。仅信任自己管理的项目，切勿复用 Hermes 官方客户端凭据。

仅在中继服务器按 [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/auth-server) 配置 Application Default Credentials 并启用 Cloud Messaging API，限定发送权限。服务账号密钥不在上述文件，也不下发手机。服务端需在单独的虚拟环境中按哈希校验安装 `requirements.txt`（已锁定 `google-auth[requests]` 及其完整传递依赖的 SHA-256 摘要）。把 `CLIENT_OPTIONS` 设为上述公开选项文件的路径，停止原中继进程后用同一数据库启动。

```sh
python -m pip install --require-hashes -r requirements.txt
python server.py --db "$DB" serve --port 8719 --firebase "$CLIENT_OPTIONS"
```

手机需要可用的 Google Play 服务和网络。在登记页点「检查可选的 Firebase 唤醒」，核对项目再选「启用唤醒」，按[官方 Android 注册流程](https://firebase.google.com/docs/cloud-messaging/android/get-started)登记 Firebase Installation ID。同一应用实例只用一个项目。中继下发两类静默数据唤醒，均不提供通知正文或跳转目标：

- `{"hermes_sync": "1"}`：仅触发通知同步（`RelaySyncWorker`），Android 再向中继和原 Dashboard 核对，永不自动执行审批、发送或工具。
- `{"hermes_wake": "1", "device_id": "<id>"}`：`deliver()` 优先于 `hermes_sync` 投递；Android 校验静默数据与发送方项目后触发 `MobileConnectorWakeWorker`（或轻推已在运行的接收器/前台服务）。执行前重新核对身份（`device_id` 与可选 `profile`）、登记有效且未暂停、会话代次、`allowBackground`，锁屏时另查 `allowScreenLocked`（当前仅 `CALENDAR`、`REMINDERS`、`CONTACTS`、`HEALTH` 支持锁屏继续；`LOCATION`、`FILES`、`DEVICE_EXECUTION`、`NOTIFICATIONS` 不支持）、租约与过期时间（`35s`）及撤销墓碑，仅执行明确授权的 `mobile_*` 请求。

WorkManager 15 分钟定期补收仅覆盖通知同步，不兜底连接器唤醒。Android 15+（`targetSdk 35/36`）对 `dataSync` 前台服务施加滚动 **24 小时内最多 6 小时**的运行上限；`onTimeout` 会先立即停止服务以避免系统异常，再通过 `ConnectorFgsQuotaStore`（`ConnectorFgsQuotaState`）将 24 小时冷却期状态持久化到 `SharedPreferences`，并转交 `MobileConnectorWakeWorker` / 通知同步兜底（不自动重发结果不明的在途请求）。冷却状态在滚动窗口到期后自动清除，或在用户回到应用前台时由 `MobileConnectorBackgroundRegistry.onUserEnteredForeground()` 提前清除。

真实送达需在获授权的项目和匹配包名的设备上单独验证。让应用进程自然退出后产生测试事件，分别核对云端受理、手机唤醒、同步和通知栏。模拟回执、登记成功或手动触发系统任务都不能证明云端送达。系统可能延迟或合并唤醒，省电、断网和强行停止应用会影响投递。短时请求可能在补收前过期。

## 停用和回退

若要**只停 Firebase**，手机点「仅保留定期补收」并联网核对。管理员确认 `wake_enabled` 随之下降、`active` 保持后，若其他设备都不再需要唤醒，可用同一库去掉 `--firebase` 重启。若先停服务端唤醒，已带安装标识的手机收到中继的 `409 firebase_unavailable` 后会关闭该登记的唤醒，下一次同步再补送回执和核对事件。此时可点「立即核对」。

若要**解绑一台手机**，点「停用并解绑本机」，本机恢复在线提醒。离线时先停用，联网后重试远端解绑。手机遗失或已卸载时，管理员可用此前保留的 32 位设备编号执行下方命令。核对 `active` 的变化，其他手机仍可接收。已停用登记不会被迟到的续期请求恢复，未续期的登记 30 天后失效。

```sh
python server.py --db "$DB" retire --device "$DEVICE_ID"
```

**结束隔离试用**时，先解绑本次测试设备，确认撤销已同步。恢复本次改动的连接器配置和进程环境，按部署方式重载对应服务。仅当插件是本次专用且不再被使用时才运行 `hermes plugins disable hermes-mobile-app-connector`。停止测试中继和临时入口，不删除其他设备的原生配对，不回滚旧数据库。

## 隐私和投递边界

- 只接收带有会话 ID、事件摘要和受保护信封的 `reply`、`delivery`、`turn_error`、`approval`、`clarify`、`input`。丢弃正文、密封预览、标题、客户端来源和电脑活跃状态。缺少可核对会话的事件会被过滤。
- 结果有效 24 小时，待处理通知最长 30 分钟，`device_wakes` 有效 **5 分钟**（`300s`），`activities` TTL 由调用方在 **`1s–24h`**（`86400s`）内指定。`activities` 仅保存 `source`、`profile_key`、`seq`、`updated`、`expires`、`ttl_seconds` 和白名单投影的 `snapshot`（`agents` 最多 32 项，每项仅 `session_key`、`started_at`、`tool_calls`、`attention`、`status` 及可选 `profile_key`）。`device_wakes` 保存 `target_device_id` 并在 `retire`（或设备过期、撤销、清除 `fid`）时删除；连接器传入的 `device_id` 若不等于 `devices.device`，会在同一 `install` 内最多向 **16** 台已启用唤醒的有效设备扇出。数据库保留有效期内的匿名会话编号、类别和时间，以及作用域摘要、设备登记、已撤销标识和不可回放的摘要记录。应按敏感信息管理数据库和备份。已撤销设备清除 FID。注意 `Ledger.clean()` 不清理 `seen`、`local_claims`、`local_results` 与 `wake_floor`。中继不向外部上传个人账号、服务器凭据或会话内容。
- 升级时先备份专用 SQLite 库并停止旧进程，再用当前版本启动同一路径。手机需要 `/v1/bind` 和 `/v1/result` 两个受设备凭据保护的接口。旧版本不支持这两项时，登记后可能无法投递，请先升级服务。保留原版 `/notify` 路径和安装密钥。
- 同一密封请求重放不会重复入队。手机把当前授权范围、会话和原消息行或请求编号一起计算成摘要，使用 `/v1/bind` 固定对应关系。确认被替换或已处理的请求不能借用同会话另一个待办。群聊和本机确认的私聊失败通过 `/v1/result` 协调领取、发布与已读，只上传结果摘要和领取凭据，不上传房间、内容或人员。
- 新版手机向 `/v1/sync` 传入 `associations: true` 时，只有 `reply` 和 `delivery` 额外返回本安装范围内的事件分组摘要 `alias` 和已有物理行绑定摘要 `binding`。未绑定时后者为空。旧客户端沿用原响应。旧中继明确拒绝这个字段时，手机改用原只读同步，只从最近一秒内的候选行匹配。为处理延迟合批请先升级中继。
- 手机对刚入队的结果等候两秒并重新取齐已授权的分页。首次绑定时，`/v1/bind` 还会核对 `through` 记录的同会话、同类结果最后序号。如果读取原端消息期间有新结果入队，服务返回 409 和 `result_changed`，保留未读并等待重新同步。已经支持分组但缺少这项核对的试用中继需要同步升级。
- 原版公开信封没有轮次和请求编号。手机从中继接收时刻向前查五分钟，最多核对 48 条有明确归属的回复，按入队顺序和原始行时间分配。判断同文只在本次同步的手机内存中完成，不向中继上传正文或正文摘要。已有绑定不转移。缺行或顺序冲突时不能据此判为已读。回放断档、通知延迟或多个候选时，仍可能漏报或无法精确归因。不要根据通知自动处理审批或输入。
- 后登记的设备只领取和确认打开结果通知后产生的消息。同一授权会话的更早回复可用于核对排队顺序，仍由原先登记的设备处理。同一预览出现数次但可核对的回复较少时，手机会核实原始消息总数和分页完整性，缺少依据会暂缓。同文、格式变化或同一次回复被重新封装时，多份通知信封可能无法逐份区分。已读依据始终是具体消息。
- 中继用数据库事务确定唯一投递者。手机先保存尝试号，若领取后在提交系统前退出，同一设备可凭原尝试号继续。提交系统时退出则检查仍在通知栏中的实际标记。无法区分系统未发出和用户已清除时不重发，可能少一条提醒。投递者丢失时不会把结果未知的通知转给另一台设备。系统提交和用户已读分别核对。

## 隔离验证

从仓库根目录运行 `python -B -m unittest discover -s relay -v`。使用临时 SQLite、回环 HTTP、合成标识和模拟 FCM 结果，无需第三方账户。分别复验两台 Android 14 及以上设备、进程退出、网络恢复、关闭系统通知、交叉登录、单机解绑和回执丢失。测试时区分主动划走、系统清理进程和强行停止应用。强行停止、缺少 Google Play 服务、网络中断或系统节电策略均可能阻止及时唤醒。
