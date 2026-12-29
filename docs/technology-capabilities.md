# 跨栈能力与复查

与[技术演进清单](technology-inventory.md)同一基线，详见[版本明细](technology-versions.csv)。表中涉及新增权限和外部服务的任务须遵守用户选择。仅在相应版本实际完成验证时更新结果。

## 本机、浏览器与独立服务

| 基线及来源 | 变化、成本和处理 | 实际验证与剩余工作 |
| --- | --- | --- |
| [Hermes Agent v1.1.2](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.2)，固定提交 d8778557 | 官方稳定标签和安装戳一致。[pyproject](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/pyproject.toml)内部项目版本仍为 1.0.6。版本判断使用固定提交与安装戳。[prepare.py](../gateway/runtime/prepare.py)选择网关、模型注册、适配器、平台、`hermes_sdk` 与技能代码，启用 mcp、documents 和 anthropic。 | 每次换版复查导出目录、注册插件、模型清单、参数、事件、撤权和移除接口。隔离旧版和新版本分别验启动、原任务、历史、账号、工具和文件。 |
| [手机连接器 2.0.4](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/plugin-catalog/hermes-mobile-app-connector.yaml)，[插件源码](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector) | 以稳定宿主目录指定的版本为依据。Android 对 2.0.2、2.0.3、2.0.4 分别设定能力范围。[独立验证](../relay/verify_connector.py)支持后两者。插件要求 cryptography 50.x，内置运行时上游锁 50.0.2（独立中继 `relay/requirements.txt` 单独锁定 51.0.1）。 | P1 对照 16 个设备工具、路由、权限和队列重新检测能力。主线增加新版本时逐项判断，避免仅靠版本字符串永久隐藏功能。不得向内置运行时强推不满足约束的 51.x。验证多步任务、重复投递、撤权和后台恢复。 |
| [模型账号](../gateway/runtime/phone_accounts.py)和网关 | 当前账号接入名单限于 Nous、Codex、MiniMax、Grok，模型名过滤和最多 600 个条目属于客户端实现。上游锁 OpenAI 2.54.0，PyPI 3.74.1。上游 Anthropic、Google、云端身份、语音和音视频适配器分成多个可选依赖组。 | 对每个服务记录原生注册表、可选包、认证、设备码、PKCE、续期、动态模型、图像、音频、实时和工具能力。分别核对软件包是否装入、服务是否支持、账号是否有权和实际调用。分页与增量更新替换截断。SDK 大版本需对照接口和上游锁联验。 |
| [CPython](https://www.python.org/downloads/) 内置 3.14.11，构建宿主观察到 3.14.5 | 3.14 稳定补丁 3.14.11，另有 3.15.3。当前构建要求 3.14，上游声明低于 3.15。优先在 3.14.11 验证宿主。Android 内置运行时由[双架构 OCI 摘要](../gateway/runtime/sources.json)锁定。 | 待宿主和兼容 wheel 开放 3.15 时再评估，检查 rootfs 中硬编码目录、ELF 依赖、压缩体积、离线启动和原生模块导入。 |
| [上游 uv.lock](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/uv.lock) 336 份记录 | Linux 目标导出 97 份（在 `quickjs-ng 0.18.0.2` 基础上新增 `anthropic 0.125.0`、`docstring-parser 0.18.0`），含 mcp 2.3.0、httpx2 2.18.1、starlette 1.10.0 和五个文档直引包。[rootfs](../gateway/runtime/rootfs.py)排除 pillow-heif，实际同锁运行时双架构各有 96 份元数据。PyPI 中 25 个 wheel 有其他稳定版本。 | 保持官方冻结锁、二进制包和摘要。重点审查 croniter 6→8 的重复时间，WebSockets 15→17、FastAPI、Starlette、SSE 与 MCP 2.4 的断线和取消，pypdf 6→7 的文档解析，HTTPX、OpenAI 的流和工具回执。逐项差异待核，不能据版本号假设兼容。复查 HEIF 的原生解码与文档插图。 |
| [本机插件](../gateway/runtime/phone_documents/plugin.yaml) 1.0.0 | phone_folder、phone_feed、phone_office 随项目构建。RSS 依赖固定上游技能。 | 替换工具后重新生成两 ABI 归档，校验预构建包拒绝过期版本。用真实文件核对 Office、订阅源与目录授权，回读结果。 |
| [Termux](https://github.com/termux/termux-packages/tree/master/packages/libtalloc) 和 [Debian 组件](../gateway/runtime/component-sources.json) | PRoot 5.1.107.105、libandroid-shmem 0.7 与当前配方一致。libtalloc 2.5.0 → 2.6.0。当前已实现旧文件同摘要镜像恢复。源清单含 glibc 2.41、OpenSSL 3.5.10、SQLite 3.46.1、时区 2026f 等 13 组 Debian 源包。 | P1 比较两 ABI 导出符号、SONAME、依赖、许可证和 [prepare.py](../gateway/runtime/prepare.py) 中的文件名映射。更换 OCI 时按 Debian 对应发行分支逐一复查补丁，避免孤立替换系统库。核对 16 KiB 页、离线恢复和组件源码可取得性。 |
| [浏览器 Worker](../gateway/phone-shell/prepare.py) | just-bash [3.6.5](https://registry.npmjs.org/just-bash/3.6.5)，依赖声明仍为 diff 8.x，当前 8.0.4。diff 9.0.0 跨主版本。sprintf-js 1.1.3 已对齐。[turndown 7.2.5](https://github.com/mixmark-io/turndown/releases/tag/v7.2.5)优化输出拼接。 | P1 检查浏览器导出、五处导入和 alias、cut、rg 自有补丁。原版已覆盖的适配随调用方一并移除。同步 PhoneBridge.kt 中的版本、SHA-512 和通知。验证中文、二进制、网页转文、撤权和网络隔离。无需安装 Node.js。 |
| [独立中继](../relay/README.md) | Python 3.11+ 及 SQLite，FCM HTTP v1 依赖可选 google-auth 与 Requests。部署示例的 google-auth[requests] 仍是范围，最新观察 2.63.7。 | P1 为部署提供经过验证的精确锁与哈希，覆盖 Python 版本、反向代理、数据库和重启。分别核对中继受理、手机到达、跨端已读和清除。外部 FCM 需用户授权项目。 |
| 构建环境 Git for Windows 2.54.0.windows.1 → [2.56.1.windows.2](https://github.com/git-for-windows/git/releases)，uv 0.11.21 → [0.14.0](https://github.com/astral-sh/uv/releases/tag/0.14.0) | uv 0.12 有兼容调整，0.13 默认 Python 3.15 并调整缓存，0.14 改用内容寻址。保留显式解释器和禁用自动下载参数。 | 在隔离环境验 Git 固定提交、导出、冷缓存、离线、双 ABI 所选 wheel 和哈希。记录精确宿主组合，不改用户共享工具。 |

## 定期重查以往做不到的任务

| 用户任务 | 现在可试的路径 | 成本、回归和下一次复查 |
| --- | --- | --- |
| 直接登录后回到原任务 | [AndroidX Browser 1.10.0](https://developer.android.com/jetpack/androidx/releases/browser) 已提供 Custom Tabs。当前 [Hermes 原生流程](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/hermes_cli/dashboard_auth/routes.py)使用 HTTP 回环。[Auth Tab](https://developer.chrome.com/docs/android/custom-tabs/guide-auth-tab)接收自定义协议或已验证 HTTPS 回调。 | 服务新增相应回调时再比较 Auth Tab。使用已有浏览器会话，验登录、取消、过期、无提供者和进程回收。Credential Manager 1.6.0 需服务支持对应凭据。 |
| 选择多个目录或主动允许所有文件 | 已有单目录 SAF 与 MediaStore。[SAF](https://developer.android.com/training/data-storage/shared/documents-files)逐目录保留用户选定的访问权，按 Bot、能力和操作校验。系统级授权优先直达 [ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION](https://developer.android.com/reference/android/provider/Settings#ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)，返回自动查 [isExternalStorageManager](https://developer.android.com/training/data-storage/manage-all-files)。 | P1 实现拒绝、多目录、所有文件三种策略。逐项处理用户移除一项授权、系统不允许的目录、失效 URI 和只读提供方。分别验证拒绝、写入、中断、撤权和重开。 |
| 系统权限直达并立即更新 | 对照 [Settings](https://developer.android.com/reference/android/provider/Settings)逐个检查通知、闹钟、悬浮窗、应用安装和无障碍。系统对具体设置项支持不一，先尝试可用的精确 Intent，返回重查实际权限。 | 每次平台或厂商变化复测直达、拒绝、缺少处理程序和返回。不自动恢复旧操作。仅确认无直达方式后提供手动指引。 |
| 进程回收后收到短时任务 | 当前 JobScheduler 定期和加急补收，比较 [WorkManager 2.12.0](https://developer.android.com/jetpack/androidx/releases/work) 的唯一任务、退避和持久恢复。使用 [FCM](https://firebase.google.com/docs/cloud-messaging/android/receive)触发同步，长任务评估持续通知和可停止控件。 | 定期任务不足以保证短窗口。验证离开、回收、强停、断网、重启、低电、无 Google 服务以及多设备。迁移前对比时延、耗电和重复执行，消除重复调度。 |
| 健康变化与日程联动 | [Health Connect 1.1.0](https://developer.android.com/jetpack/androidx/releases/health-connect) 结合 Android 14+ 系统模块。按类型读步数、训练和其他获批记录。[后台读取](https://developer.android.com/health-and-fitness/health-connect/read-data)独立检测功能和权限。 | 用合成数据验多来源去重、跨时区、缺测、撤权、分页和日历写入。历史访问范围和后台权限单独记录，系统模块升级后复评。 |

每次复查新增一条可追踪结论，记录日期、基线、旧限制及依据、新增能力、受影响任务、可删除实现、引入成本、已通过的路径、未覆盖项、下一步和复查条件。原有路径保留独立证据。以[真实任务验收](mobile-task-acceptance.md)汇报结果。
