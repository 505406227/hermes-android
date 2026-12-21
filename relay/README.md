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
- 同一密封请求重放不会重复入队。再次密封时，待处理事件按连接器的事件摘要去重，同内容答复另核对会话消息数和最近活动时间。原版没有向中继披露轮次编号。相同内容且元数据完全相同的两轮可能合并。群聊只用本机已收到的结果编号摘要协调，不上传房间、聊天内容或群成员。
- 中继先用数据库事务确定唯一投递者，再允许它在手机本地发布系统通知。进程在获准后、发通知前退出，或此时系统撤销通知权限，可能少一条提醒。中继不会把结果未知的投递交给第二台设备。系统提交回执与阅读回执相互独立，阅读只认可此前拿到的事件，不会批准任何请求。未登记的手机和其他应用无法共享这份去重记录。

## 隔离验证

从仓库根目录运行 `python -B -m unittest discover -s relay -v`。使用临时 SQLite、回环 HTTP、合成标识和模拟 FCM 结果，无需第三方账户。分别复验两台 Android 14 及以上设备、进程退出、网络恢复、关闭系统通知、交叉登录、单机解绑和回执丢失。测试时区分主动划走、系统清理进程和强行停止应用。强行停止、缺少 Google Play 服务、网络中断或系统节电策略均可能阻止及时唤醒。
