# Android 远程提醒隔离联验

适用本应用、Hermes 1.0.8 和移动连接器 2.0.3 / 2.0.4。只使用独立测试实例、合成账号、临时目录和两台 Android 14 及以上测试设备。不要使用生产安装、真实消息或他人的 Firebase 项目。全程不需修改 Hermes 源码、恢复真实用户资料、启动计划任务或授予手机执行权限。

## 先做无账号验证

从公开仓库根目录执行下列命令。中继使用 Python 标准库。第二项另需当前 Python 环境有 cryptography，并传入从下方官方仓库固定提交下载的原版 ZIP。不同版本可能使用相同的推送保护模块，因此脚本同时核对 ZIP 的提交号、清单和推送保护模块的 SHA-256，输出 `connector` 和 `commit`。仅在临时目录生成合成密钥。只访问随机端口的回环地址，脚本结束时自动停止服务、清理目录。

```sh
python -B -m unittest discover -s relay -v
python -B relay/verify_connector.py "$CONNECTOR_ZIP"
```

- 连接器来源见 [2.0.3 固定提交](https://github.com/NousResearch/hermes-official-plugins/tree/b9edfe2e231aa896917703dc7c968cf51a7ac322/hermes-mobile-app-connector) 和 [2.0.4 固定提交](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector)。使用 GitHub 源码 ZIP，避免另存文本改变换行。预期列出六类事件，`wire` 为 `loopback`，重复投递与发现私密字段均为 false。覆盖原版 `protect` 至中继 HTTP 的互通，未启动真实网关、Android 或 FCM。
- JVM 运行 `PushRelayProtocolTest`、`PushRelayStoreTest`、`MobilePushCheckTest`、`PromptNoticeQueueTest`、`ResultNoticeTest` 和 `ConversationAccessTest`。分别核对证书校验、错误安装号、错误账号范围、重复字段、过期事件、旧回执、撤权和存储失败。对照正常构建流程使用本仓的运行时校验。
- JVM 的 `RelaySubjectsTest` 与 `RelayResultOrderTest` 另查压缩续聊混页、跨页候选、同文多轮、延迟合批、重封、物理行缺失和旧中继回退。`RelayRequestLookupTest` 和 `RelayGroupLookupTest` 分别查待办身份与群组来源。
- 在干净模拟器运行 `RelayDeviceTest`、`PrivatePromptReminderDeviceTest`。核对合并后的清单禁用自动注册和数据收集、一次性登记码、Android Keystore、匿名点击和不显示正文的通知。默认无需云端凭据或系统通知权限。要验证真实通知栏，请在已经允许调试包发通知的隔离模拟器运行下列命令。用例只投递两个本机合成提醒，重开本机存储，检查进入时只撤回较早的一条，另一条仍可见，最后清理这两条。这一步没有启动真实网关，也没有杀死应用进程。

```sh
adb -s "$SERIAL" shell am instrument -w -e class app.hermes.android.RelayDeviceTest -e relayNotifications true app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

## 将独立中继接入隔离实例

1. 根据[部署说明](../relay/README.md)准备本机服务专用目录，将 `DB` 指向这个目录中新建的数据库路径。先不配置 Firebase。在一个终端从仓库根目录启动服务并保留此窗口。使用另一个终端运行后续命令。

   ```sh
   python relay/server.py --db "$DB" serve --port 8719
   ```

   仅回环 HTTP。测试 HTTPS 前端须将通知与手机路径原样转给此服务，证书必须由测试设备信任。不要放宽发布版证书策略或把凭据放进 URL。将环境变量中的 DB 设为两个终端内相同的绝对路径。PowerShell 中可用 `$DB`、`$INSTALL`、`$SCOPE` 普通变量。使用已有测试环境的专用 TLS 入口，不要覆盖已有中继。

2. 按[官方插件配置步骤](../relay/README.md#配置官方插件)为两个测试 Bot 分别启用隔离的连接器配置，每个 Bot 使用独立安装密钥。用独立进程测试时，让实际处理轮次的进程同时读到 `HERMES_MOBILE_PUSH_RELAY_URL` 和 `HERMES_MOBILE_PUSH_INSTALL_KEY`。若另有 `platforms.push.relay_url` 与 `platforms.push.install_key`，逐项核对它们与后台解析的目标一致。不要让多 Bot 共用全局密钥，诊断时只记录是否匹配。

   预期服务端 `/api/auth/me`、`/api/profiles`、`/api/profiles/active` 可核实当前范围。连接器 `setup` 应返回协议 2、就绪状态、受支持的版本和正确的 Bot 清单，`GET /pair?profile=…` 返回安装摘要和 HTTPS 地址。不要调用配对写入或删除。配对查询和后台发送可能在不同进程中运行，需分别验收。

3. 测试手机 A、B 在同一 HTTPS 地址用同一合成账号登录。进入「设置 → 消息与会话」，先允许系统通知并打开完成与待处理提醒。展开「离开应用后的提醒」，选择同一个 Bot，点「核对中继并登记」。将界面上核实过的安装摘要和范围摘要作为 INSTALL、SCOPE，分别运行一次以下命令。每个新码仅在对应手机上输入一次，不写进日志。

   ```sh
   python relay/server.py --db "$DB" invite --install "$INSTALL" --scope "$SCOPE"
   python relay/server.py --db "$DB" summary
   ```

   首台完成后 `active` 应为 1，第二台为 2。未配置 FCM 时 `wake_enabled` 为 0。打开另一 Bot 不能复用登记码、已投递链接或原提醒，另配这一 Bot 时使用自己的安装及范围摘要。只把每项计数差记录到报告，勿贴完整摘要、标识、命令正文或通知转储。

4. 先按[一条新回复的检查步骤](../relay/README.md#验证一条新回复)核对完整链路。两台手机离开目标会话，另一个测试客户端通过正常聊天入口提交一次非静默私聊，提交后离开该会话。安静时段内对比回复前后的 `summary`，确认 `events` 随完成回复增加。再核对手机同步、领取、系统提交、通知栏和已读。手工请求 `/notify`、用合成参数直接调用插件回调和运行真实轮次要分开记录。前两项都不足以证明实际处理轮次的服务已接通。

## 两台手机和进程退出

| 场景 | 操作 | 可观察结果 |
| --- | --- | --- |
| 先测默认设置 | 第一次打开应用，保持未登记；在前台或后台收到一条合成结果 | 没有新增中继任务或 Firebase 注册。在线提醒遵守原开关 |
| 同一事件并发 | 两台手机都在后台，隔离网关结束一个允许推送的私聊回合；两台同时同步 | `summary` 中 events、granted、posted 各新增 1，只有一台有通用通知，不能含账号、Bot 或正文。重复同步不增加授权数 |
| 离线和禁用 | A 断网或关闭系统通知，B 在线。先解决同会话的第一条审批，再产生第二条，最后让 A 恢复同步 | 仅当前有效编号能发布，waiting 不能复活旧请求。A 不重发 B 已投递的事件。关闭再开启不重放关闭期间的事件 |
| 已读与新到达 | A 进入原会话后产生新结果，先保持屏幕停在早先消息，再滚动至新答复或审批卡，B 分别同步 | 仅进入会话不全量清除。可见且有焦点后读掉对应条目，B 撤下通知。重封同一答案、再追加无关历史，也不重发已读条目 |
| 在旧位置重开 | A 先收到同会话和其他会话的提醒，再进入原会话并恢复早先阅读位置。进入期间再发新回复 | A 收起入场前的原会话提醒，保留其他会话提醒。新到回复不能被旧快照清掉。B 同步前后检查，尚未实际看到且原端未明确标记已读的条目不会因入场变为已读 |
| 续聊与延迟 | 在隔离实例压缩续聊，使历史页同时有父段旧回复和子段新回复。让两次回复相隔约五秒并暂缓上报，随后按原顺序同秒送达 | 只核准目标物理段的回复。两个不同事件绑定不同原始行，任一行缺失时不凭冲突核销。再令另一会话的测试历史响应损坏，不影响正常会话与群组核查 |
| 同预览与跨秒 | 两个答复只在长正文末尾或 Markdown 链接目标上有区别。先读第一条，再产生第二条。另一次在两次相隔一秒的上报之间开始同步，或在取历史行期间插入新结果 | 已读不会扩展到稍后新写入的原始行。新鲜队列合批重读，原始行不足时保持未确认。读取期间队列变化应拒绝过时的首次绑定，下一轮重新核对 |
| 真实可见性 | 保持聊天在底部，打开侧栏遮住正文再等到新回复，检查另一端状态。随后关掉侧栏，正文进入可视区。另在原端存一条整行静默标记 | 侧栏遮住的正文不产生跨端已读。关闭后核对可见原始行编号。原版写入的整行静默标记、隐藏行、失败提示不会占用成功回复，正文中仅提到 NO_REPLY 仍可正常提醒 |
| 同文两轮 | 让两台手机离线，产生两轮内容相同但原消息行不同的答复，再同时同步 | 两个真实行可各自领取一次，同一行不能领取两次 |
| 追问与输入 | 另一台原版客户端保持待回答，测试手机退出进程后同步。再关闭原请求、撤销权限或提供断档回放 | 只查询当前请求和可核准的追问，不能仅凭 waiting 发出旧问题提醒。后台没有 session.resume、代答、ack 或输入。中继无提示正文或私密字段 |
| 群聊与失败 | A 退出进程后产生新的群成员发言及失败事件。B 正常在线。测试 A 定期补查，另在受权私聊中模拟已知任务失败 | 原群事件在两机最多一个通知，离线补查只保存元数据。明确收到的私聊失败仍能协调投递。群聊没有独立远程唤醒来源 |
| 失权与恢复 | 在手机确认登记或打开通知期间撤销 Bot、再恢复同名 Bot，或切换账号 | 旧操作、旧按钮和旧链接均失效。原设备退出登记，不能替同名 Bot 继续核对；另一台登录不受影响 |
| 解绑与故障 | A 离线解绑，再上线。重试解绑或用临时数据库中的 `retire --device` 停用 B | 解绑后立即清除本机提醒。联网后中继 active 下降，未解绑设备仍能接收。服务端迟到的更新不能复活旧登记 |
| 中断回执 | 模拟丢失领取回执、获准后进程终止、系统提交回执丢失、错误设备或尝试号、通知被拒和旧 FID 响应 | 已领取尚未提交时仅同一设备和尝试号可恢复。已提交或无法核实系统结果时不再发第二次。分别记录获准、手机提交、用户实际看到和点击 |

排查无 Google 的退出进程场景时，先把测试应用切到后台，在独立模拟器使用 Android 调试工具。下例针对调试包，正式包去掉 `.debug`。检查进程确已退出后才生成新事件。不要使用「强行停止」，该操作会禁止系统重新调度应用。应用内服务或可见窗口可能使 `am kill` 无效。

```sh
adb -s "$SERIAL" shell am kill app.hermes.android.debug
adb -s "$SERIAL" shell pidof app.hermes.android.debug
adb -s "$SERIAL" shell cmd jobscheduler get-job-state app.hermes.android.debug 710284
adb -s "$SERIAL" shell cmd jobscheduler run -f app.hermes.android.debug 710284
```

强制触发只能证明系统启动补收任务后的行为。再单独重复一次，不执行最后一行，让系统根据网络和电量自然调度，记录时间。常规补收使用 [JobScheduler 的最短周期](https://developer.android.com/reference/android/app/job/JobInfo#getMinPeriodMillis())，即时核对任务号为 710285。短时请求可能先过期。

## 另验 Firebase 和收尾

真实 FCM 另需授权的本应用专用项目和有 Google Play 服务的独立测试手机。按[部署说明](../relay/README.md)配置，手机单独核对项目并选择启用。只在两端都已获授权时，用隔离连接器产生事件。手机进程退出时不要手工触发系统任务，分别记录 FCM 是否受理、手机是否被唤醒、是否获得投递权、系统通知和点击结果。SDK [注册回调](https://firebase.google.com/docs/cloud-messaging/android/get-started)与远程送达是不同证据。未提供实际项目时写明未实测，不能把模拟回执当作云端送达。

按[停用和回退](../relay/README.md#停用和回退)先在测试手机切换为「仅保留定期补收」。若曾启用 FCM，联网核实 `wake_enabled` 随之下降而 `active` 保持，再测一次普通补收。随后逐项解绑，确认本次专用库的两项登记计数归零。遗失测试设备时可在中继终端另行执行 `python relay/server.py --db "$DB" retire --device "$DEVICE_ID"`。恢复隔离服务先前的配置，在运行 `serve` 的终端用 Ctrl+C 结束该服务。只关闭本次的测试实例与临时入口，按隔离环境约定处置本轮临时凭据和存储。不要删除其他设备的服务器配对。
