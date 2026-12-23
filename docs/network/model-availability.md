# 模型、服务商与主机文件

模型目录用于选择。应用仅将有明确来源的推理结果作为该模型近期可用的证据。已存密钥、账号转接成功、目录存在、文件已下载和模型已加载分别说明各自的状态。

逐项入口、网络、恢复与引导记录见 [MD01–MD07](../feature-audit/facts/models.jsonl)。[单元测试记录](../feature-audit/runs/models.jsonl) 按构建指纹区分。模拟器记录另由设备验收者维护。测试替身只证明相应路径的客户端行为。

## 谁在连接

| 操作 | 请求由谁发起 | 能确认什么 |
| --- | --- | --- |
| 在对话或命令面板找模型 | 手机筛选当前授权内的完整目录 | 搜索、收藏、提供商筛选可在缓存内完成。不能由此判断可发送 |
| 查看供应商或 OAuth 登录状态 | 手机访问当前 Hermes 实例，实例按已选操作连接供应商 | 账号、目录或授权状态。拒绝、等待、限流、过期和未确认分开显示 |
| 检查自定义地址 | 确认费用后，实例向所选地址查询目录并可能发出一次测试推理 | 收到可识别目录和传输检查结果。没有实际有效回复时推理仍未确认 |
| 通过手机中继对话 | 已有网关工作进程按本次真实消息转发 | 本次供应商和模型收到有效回复，或发生明确失败。未能归属时保持未知 |
| 查看推荐及查询仓库 | 手机请求实例。实例按需查询 GitHub 或 Hugging Face | 列出主机提供的目录。结果可来自旧缓存 |
| 读取模型文件或启动服务 | 当前实例管理所在主机的 GGUF 文件和引擎 | 文件和服务为主机共享。某个 Bot 的默认模型仅对相应配置生效 |

设备能访问某个域名不能代表远程实例也能访问。手机断网仍可使用获准的本机回环路径。设备联网、系统限制、当前实例授权、接口冷却、外站可达性和模型回复分别处理。更换账号、实例、Bot、会话权限或工作进程后，旧结果不能授权新操作。

### 账号、Bot 权限与离线编辑

[模型工作区](../../app/src/main/java/app/hermes/android/ModelWorkspaceAccess.kt)分别检查实例、账号、登录代次、Bot 授权代次、当前模型目录权限和设备网络。目录请求失败时，先核对未失效的授权。超时或失联不产生权限拒绝。

| 条件 | 本机偏好与页面 | 实例与模型操作 |
| --- | --- | --- |
| 首次打开，权限未知 | 不读取偏好，不展示旧账号或同名 Bot 的数据。保留返回和「核对 Bot 权限」 | 只在用户要求核对时请求名单，不借用旧目录授权 |
| 同一授权，目录暂时失联 | 保留正在编辑的内容。本机偏好仍可编辑、保存和确认清除 | 暂停实例查询和写入。按同一登录、Bot 与会话权限展示先前已读的模型目录，可搜索，不能切换 |
| 离线重开 | 本机登录槽与 Bot 的私有目录回执匹配，才可读取本账号该 Bot 的本机偏好。只含旧名称的目录不能授权 | 上次进程内的模型目录不跨冷启动复用。手机回环和远程实例分别检查 |
| 服务器明确拒绝或所有者更换 | 关闭原编辑器，原授权对象不再读取或改写偏好。原先已保存的个人偏好不因失联而删除 | 取消原授权下的确认，不把返回值用于新账号、Bot 或实例 |
| 授权恢复 | 同一授权保留草稿，用户重新决定是否保存 | 可主动刷新或查询结果。不会重发消息、保存配置、开始授权、验证密钥、迁移文件或继续删除 |

对话、模型服务商、模型与路由、实例模型共用权限判断。点击「核对 Bot 权限」只会读取当前实例的名单和活动档案。模型选择器随后可以重新读取该会话的可用能力。设备联网和服务器确实授权必须分别判断。模型目录或模型列表只能证明列举结果，不能代替推理回执。

[权限单元测试](../../app/src/test/java/app/hermes/android/ModelWorkspaceAccessTest.kt)直接调用正式控制器，覆盖同名档案、账号隔离、拒绝响应和登录变化。[设备用例](../../app/src/androidTest/java/app/hermes/android/ModelWorkspaceDeviceTest.kt)复用正式页面的授权绑定，用隔离的偏好和目录回执模拟失联与恢复。测试使用受控响应，实际网络和远端权限仍需单独验收。还需独立验证只有旧目录且缺少私有回执、本机登录槽轮换，以及上层路由在原 Bot 消失时不会误读其他 Bot。

### 自定义地址和费用

上游 [config_env.py](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/config_env.py#L1095-L1142) 先取模型目录，再尝试对应协议的推理路由。部分传输错误只会给出不确定结论，响应仍可能带有 `ok=true`。

Android 只有 [自定义端点编辑器](../../app/src/main/java/app/hermes/android/ProviderManagementScreen.kt) 的 `sendTest` 在确认后调用 `validateCustomEndpoint`。说明显示来源、所选模型、协议、是否使用这次输入的密钥、可能发送的测试内容和费用。测试失败且结果不明时先核对用量。输入、保存、打开页面、恢复网络和后台刷新不调用此接口。

### 对话、默认模型和速度

- 命令面板在完整可见目录中异步匹配模型 ID、名称和供应商。等待时保留结果区域。结果到达前不显示临时的零条计数，旧查询的触摸不能提交。用户确认后再核对原会话身份与模型。命令面板的「当前对话」不能更改 Bot 默认值。
- 未发送的首轮选择留在原草稿。已建立会话的更改通过原会话控制接口读回。已知提供商别名可规范化，无法消除的同名冲突需重新选择。回到某个模型时只恢复该模型仍支持的偏好。开启极速时说明额外费用，恢复普通速度时直接核对并应用。
- [RelayMonitor](../../app/src/main/java/app/hermes/android/RelayMonitor.kt) 只通过同应用、当前实例已有的 Binder 连接取两次匿名状态，不启动工作进程，不增加模型请求或后台轮询。观测失败不影响发送时序和结果。
- 首次读取得到序号，结束时要求原工作进程代次、原授权、原网络代次及明确归属的本次请求。并发归属不明、未受理、重连、无完整输出、异常退出或过期均不能产生正面证据。样本不包含消息、密钥、Bot 名称或模型原文。
- [RelayReply](../../app/src/main/java/app/hermes/android/gateway/RelayReply.kt) 分别识别 Chat Completions、Messages、Responses 的完成条件。中继尽量少读，超出观察上限时保留原始业务字节，放弃推断。近期结果最长保留 60 秒，扣除观测耗时，限流遵守原服务的等待时间。

## 主机文件可能移动

以下行为按项目锁定的 [Hermes Agent v1.0.8](https://github.com/NousResearch/hermes-agent/tree/a6a705983d77be85fa50121eb5f7768f4f6c321d) 源码核对，提交 `a6a705983d77be85fa50121eb5f7768f4f6c321d`。未对其他版本作等同行为承诺。

1. [GET /api/local-models/status](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/local_models.py#L548-L568) 调用 [adopt_legacy_models](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/bootstrap.py#L97-L135)。它检查此主机上有身份的命名配置，将旧 `profiles/<name>/models/*.gguf` 和 `models/assets/*.gguf` 改名移入主机共享模型及配套目录。已有同名目标会跳过，跨文件系统失败不会改为复制，空旧目录可能被移除。这项行为可以涉及其他 Bot 的文件。
2. Android 未在打开应用、进入模型管理、切换分区、重建页面、写入完成、任务轮询或网络恢复时发出该状态请求。[ModelHost](../../app/src/main/java/app/hermes/android/LocalModelsScreen.kt) 只在本次确认后消费一次读取意图。取消、断网和撤权使待确认意图失效。只读缓存仅限同一授权的当前页面。过期数据不能用于改动。
3. 删除分两次确认。先选择「读取并核对」，再核对目录、唯一 ID 和大小等主机给出的信息。匹配后才允许另行确认「永久删除」。第二次取消不会删除文件，已同意的服务器读取可能已完成迁移。上游 [删除接口](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/local_models.py#L812-L829) 以 ID 定位，不提供原子内容版本比较。同名同大小的替换仍需由主机侧协调，不能声称核验了内容。
4. [LocalModelsClient](../../app/src/main/java/app/hermes/android/LocalModelsClient.kt) 将状态读取与变更请求限制为单次网络分发。即使 `503` 带有 `Retry-After: 0`，客户端也不重发该动作。回执不明确时由用户重新核对，保留尚未确认的状态。

### 应用、Hermes 网关与模型服务是三种生命周期

- Android 启动和 [本机网关启动脚本](../../gateway/runtime/boot.py) 不直接调用文件迁移。网关执行 `gateway run -q`。这一步和启动托管的 llama.cpp 服务不同。
- 网关在[首次挂载管理接口](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/gateway/run_api.py#L151-L197)时进入 [HTTP 生命周期](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_server_app.py#L147-L161)。此时上游会按配置尝试启动托管服务。`local_runtime.enabled` [默认为关闭](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/config_defaults.py#L2642-L2650)。若主机已经启用自动启动且没有现役 supervisor，[引擎启动](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/bootstrap.py#L418-L435)会先尝试移动旧文件，随后才判断是否有可用模型。解析托管 llama.cpp 地址时，上游也可能[按需启动](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/endpoint.py#L104-L158)。这些是上游自身的动作，客户端不会擅自清除主机的既有配置。
- 明确启动、安装并启用或切换到实例模型可能启用自动启动。引擎更新、模型下载完成、恢复下载、导入和删除均可能[重载运行中的共享服务](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/bootstrap.py#L193-L214)。相关确认面板说明影响范围。暂停、从内存卸载及停止服务不以此理由增加读取确认。
- 重新核对上游版本时，同时检查状态、启动和重载三条调用链。验收使用内存中的模拟文件记录。禁止为了验证迁移而对用户文件或生产服务试运行。

## 下载任务与外部资源

| 主机资源 | 触发与恢复 |
| --- | --- |
| [推荐目录](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/catalog.py#L348-L445) | 主机可后台更新 GitHub raw 目录。更新间隔为 6 小时，失败保留原内容。手机只在用户查看推荐时请求主机 |
| [仓库搜索与文件](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/local_runtime/hf_browse.py#L72-L157) | 用户提交后主机搜索 GGUF，文件列表另由用户选择仓库后读取。主机可使用 300 秒缓存。先展示 20 条，可主动扩大到 50 条并说明上限 |
| 主机引擎与模型 | [版本锁定清单](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/pm/lock.json) 指明 GitHub Release 等资源。模型及配套文件按主机计划从 Hugging Face 和分发节点获取。下载和设为默认分开确认 |
| [任务进度](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/local_models.py#L1006-L1027) | 仅在前台有运行任务时跟踪。失败退避并尊重等待期。列表截断时只查原 job_id。重连可恢复进度读取，不恢复暂停的下载，不补发写入 |

分片不完整、顺序错误、基础名不一致时不启动下载。浏览仓库的回执须对应所选文件。目录系列与主机选择的具体版本是两个身份。[ModelDownloadEvidence](../../app/src/main/java/app/hermes/android/ModelDownloadEvidence.kt) 要求同次回执、作业、完整字节数和另行获准读取的实际文件相符。即使全部满足，也只说明该次下载已核对。

## 保留用户原始设置

- [配置读取与保存](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/config_env.py#L83-L96) 区分生效配置和 `include_defaults=false` 的原始设置。[写入时](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/config_env.py#L192-L283)服务端将指定字段合入当前配置。嵌套对象与数组有不同语义，只改阈值、重试或隐私开关时不传同层的列表、密钥或默认展开值。
- 备用模型的顺序调整必须随原对象保留变量引用。无法安全保留字面凭据、未知遮蔽或来源的数据只读。[专用子代理路由接口](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/delegation.py#L184-L205) 通过 `original_name` 和自己认可的预览标记引用原路由已存凭据。此规则不能用于通用配置，也不能将凭据转移给另一服务商。
- [辅助模型选择](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/models.py#L431-L455) 可能触发实例端价格检查。空任务具有全体作用范围，单项编辑必须指定任务。价格警告需要用户确认。重置、单项成功和待确认状态分开校验。
- [多模型协作](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/web_routers/models.py#L311-L417) 的规范化读取可能携带[默认示例](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/hermes_cli/inventory.py#L973-L1001)。只把原始配置中真实存在的预设当作用户选择。命名和扁平对象都核对引用模型、汇总模型及原始字段。无法无损表示时暂停修改。
- 预设与记录隐私独立保存和核对。仅修改隐私过滤时不发送 `save_traces`、`trace_dir` 或 `presets`。回执成功但读回不符时保留草稿。后续核对不得自动重复前一次操作。
