# 自托管手机通知中继

按需部署。客户端不要求公共中继或 Firebase 项目，默认只使用本机在线提醒。管理者需要控制独立中继、HTTPS 入口和所接入的测试安装。先在隔离环境试用，使用合成账号。不要把生产连接器改指测试服务。

中继只接收 [Hermes Mobile Connector 2.0.3](https://github.com/NousResearch/hermes-official-plugins/tree/b9edfe2e231aa896917703dc7c968cf51a7ac322/hermes-mobile-app-connector) 和 [2.0.4](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector) 的 `POST /notify`。不提供 Live Activity、设备工具唤醒、正文预览和服务器配对管理。不要替换依赖这些功能的已有中继。私聊推送依赖连接器实际产生通知，原版不为静默任务或原生消息平台的所有会话发推送。

## 安装

1. 准备 Python 3.11 或以上版本和专用服务账号。进入本目录，选择只允许服务账号读写的本地持久目录保存 SQLite。中继与手机通过两套不同的凭据通信。首次启动和无 Google 模式无需第三方 Python 包。

   ```sh
   umask 077
   python server.py --db /srv/hermes-push/ledger.sqlite serve --port 8719
   ```

2. 用受信任的 HTTPS 反向代理将专用域名或独立前缀转发到 `http://127.0.0.1:8719/`。代理剥掉外部前缀，只允许 POST 到 `/notify` 和 `/v1/` 下的手机接口。保留 Authorization 和 Content-Type，限制正文为 16 KiB，限制速率、并发和超时，关闭请求体与请求头日志。不要对外开放回环端口。小型单用户服务只需一个进程，共享磁盘、独立副本或回滚数据库会破坏去重保证。
3. 在隔离实例按[连接器配置说明](https://github.com/NousResearch/hermes-official-plugins/blob/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector/README.md#L65-L87)配置目标 Bot 的 `platforms.push.relay_url` 与 `platforms.push.install_key`。每个 Bot 和登录主体组合使用独立的安装密钥，至少 32 位高熵 URL 安全字符。不要给多 Bot 复用全局环境密钥。原版公开信封隐藏了 Bot 资料，共享密钥时无法安全地区分来源。连接器自己维护预览密钥，手机和中继均不需要它。
4. 在手机为目标 Bot 提前打开需要的完成或待处理通知，核对连接器版本、HTTPS 主机、安装摘要和本账号的范围摘要。手机只读 `GET /pair`。管理者应独立核对安装摘要和接收者身份，针对每台手机分别生成一次性登记码。新设备只收登记后的事件。

   ```sh
   python server.py --db /srv/hermes-push/ledger.sqlite invite --install "$INSTALL_DIGEST" --scope "$SCOPE_DIGEST"
   ```

   这里的两个值均为手机显示的 64 位十六进制摘要，不能输入原始安装密钥。登记码有效 10 分钟，只能用于一台设备。通过可信私密渠道交给接收者，手机输入后确认。不要将密钥、登记码、完整诊断、数据库或服务账号配置提交版本库。

5. 解绑时使用本机的解除登记操作。手机遗失时，管理员可用登记详情中的 32 位设备编号单独停用该设备。无需删除服务器配对，也不影响其他手机。

   ```sh
   python server.py --db /srv/hermes-push/ledger.sqlite retire --device "$DEVICE_ID"
   ```

   离线时本机先停用，并保留远端撤销待办。停用标识不会因迟到的续期请求复活。即使手机卸载或本机密钥丢失，管理员仍可撤销。30 天未续期会失效。

## 可选的 Firebase 唤醒

Android 的系统任务在有网络时补收，间隔至少约 15 分钟，省电模式下可能更久。要更及时唤醒已退出进程的客户端，可以为本应用单独准备有权操作的 Google 项目。只把[Firebase Android 公开选项](https://firebase.google.com/docs/projects/multiprojects)写入服务账号可读的独立文件，字段为 `project`（项目 ID）、`application`（Firebase Android app ID）、`key`（限制到该 Android 应用的客户端 API key）和 `package`（本版为 `app.hermes.android`，调试版带 `.debug`）。仅信任自己管理的项目，切勿复用 Hermes 官方客户端凭据。

仅在中继服务器按 [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/auth-server) 配置 Application Default Credentials 并启用 Cloud Messaging API，限定发送权限。服务账号密钥不在上述文件，也不下发手机。服务端需在单独的虚拟环境中安装带 requests 的 google-auth。

```sh
python -m pip install "google-auth[requests]>=2.29,<3"
python server.py --db /srv/hermes-push/ledger.sqlite serve --firebase /srv/hermes-push/client-options.json
```

手机单独确认启用对应项目，按[官方 Android 注册流程](https://firebase.google.com/docs/cloud-messaging/android/get-started)登记 Firebase Installation ID。中继只发 `hermes_sync=1` 数据唤醒，不提供通知正文或跳转目标。系统可能延迟或合并唤醒，FCM 受理不代表已通知用户。Android 再向中继和原 Dashboard 核对，不自动执行审批、发送或工具。

## 隐私和投递边界

- 只接收带有会话 ID、事件摘要和受保护信封的 `reply`、`delivery`、`turn_error`、`approval`、`clarify`、`input`。丢弃正文、密封预览、标题、客户端来源和电脑活跃状态。缺少可核对会话的事件会被过滤。
- 结果有效 24 小时，待处理通知最长 30 分钟。数据库保留有效期内的匿名会话编号、类别和时间，以及作用域摘要、设备登记、已撤销标识和不可回放的摘要记录。应按敏感信息管理数据库和备份。已撤销设备清除 FID。中继不向外部上传个人账号、服务器凭据或会话内容。
- 升级时先备份专用 SQLite 库并停止旧进程，再用当前版本启动同一路径。手机需要 `/v1/bind` 和 `/v1/result` 两个受设备凭据保护的接口。旧版本不支持这两项时，登记后可能无法投递，请先升级服务。保留原版 `/notify` 路径和安装密钥。
- 同一密封请求重放不会重复入队。手机把当前授权范围、会话和原消息行或请求编号一起计算成摘要，使用 `/v1/bind` 固定对应关系。确认被替换或已处理的请求不能借用同会话另一个待办。群聊和本机确认的私聊失败通过 `/v1/result` 协调领取、发布与已读，只上传结果摘要和领取凭据，不上传房间、内容或人员。
- 新版手机向 `/v1/sync` 传入 `associations: true` 时，只有 `reply` 和 `delivery` 额外返回本安装范围内的事件分组摘要 `alias` 和已有物理行绑定摘要 `binding`。未绑定时后者为空。旧客户端沿用原响应。旧中继明确拒绝这个字段时，手机改用原只读同步，只从最近一秒内的候选行匹配。为处理延迟合批请先升级中继。
- 手机对刚入队的结果等候两秒并重新取齐已授权的分页。首次绑定时，`/v1/bind` 还会核对 `through` 记录的同会话、同类结果最后序号。如果读取原端消息期间有新结果入队，服务返回 409 和 `result_changed`，保留未读并等待重新同步。已经支持分组但缺少这项核对的试用中继需要同步升级。
- 原版公开信封没有轮次和请求编号。手机从中继接收时刻向前查五分钟，最多核对 48 条有明确归属的回复，按入队顺序和原始行时间分配。判断同文只在本次同步的手机内存中完成，不向中继上传正文或正文摘要。已有绑定不转移。缺行或顺序冲突时不能据此判为已读。回放断档、通知延迟或多个候选时，仍可能漏报或无法精确归因。不要根据通知自动处理审批或输入。
- 后登记的设备只领取和确认打开结果通知后产生的消息。同一授权会话的更早回复可用于核对排队顺序，仍由原先登记的设备处理。同一预览出现数次但可核对的回复较少时，手机会核实原始消息总数和分页完整性，缺少依据会暂缓。同文、格式变化或同一次回复被重新封装时，多份通知信封可能无法逐份区分。已读依据始终是具体消息。
- 中继用数据库事务确定唯一投递者。手机先保存尝试号，若领取后在提交系统前退出，同一设备可凭原尝试号继续。提交系统时退出则检查仍在通知栏中的实际标记。无法区分系统未发出和用户已清除时不重发，可能少一条提醒。投递者丢失时不会把结果未知的通知转给另一台设备。系统提交和用户已读分别核对。

## 隔离验证

从仓库根目录运行 `python -B -m unittest discover -s relay -v`。使用临时 SQLite、回环 HTTP、合成标识和模拟 FCM 结果，无需第三方账户。分别复验两台 Android 14 及以上设备、进程退出、网络恢复、关闭系统通知、交叉登录、单机解绑和回执丢失。测试时区分主动划走、系统清理进程和强行停止应用。强行停止、缺少 Google Play 服务、网络中断或系统节电策略均可能阻止及时唤醒。
