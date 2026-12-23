# 网络依赖逆向核查

本清单回答“这条链路由谁发起，能到哪里，何时才可能发生”。逐功能矩阵还需从页面、授权、状态变化和真实执行方向确认。一个按钮可以触发多个服务，一个服务也能支撑多个操作。统计服务、代码位置、候选路径和验收通过的功能时应分别计数。

[实现与降级对照](service-operations.md) · [首用、关于和署名](service-attribution.md) · [审计入口](../../scripts/feature_audit/service_inventory.py) · [交叉检查](../../scripts/feature_audit/service_check.py)

## 可重跑输入

从正式项目根目录使用 CPython 3.14、项目 JDK、Git 和项目 Gradle 依赖缓存。Kotlin PSI 复用 `ui_source.py` 确定的编译器和语法缓存。以下命令只在本地 `build/` 下生成临时证据。依赖和公开锁版源码首次准备时需要网络。

```powershell
python -B -m pip install --target build/feature-audit/service-lib --disable-pip-version-check --no-input --no-cache-dir --no-compile --only-binary=:all: PyYAML==6.0.3 tree-sitter==0.25.2 tree-sitter-javascript==0.25.0
python -B -c "import sys,pathlib; sys.path.insert(0,'gateway/runtime'); import prepare; p=pathlib.Path('build/hermes-cache'); p.mkdir(parents=True,exist_ok=True); prepare.upstream(p,False)"
python -B scripts/feature_audit/service_connector.py --fetch
python -B relay/verify_connector.py build/feature-audit/service-connector.zip
```

- 已有包含固定提交的上游 Git 对象库时可跳过第二条命令，给 `service_connector.py` 与 `service_inventory.py` 都传 `--upstream <对象库路径>`。只读 `ls-tree` 与 `cat-file --batch -Z`，不导入上游 Python，不读取工作副本、用户主目录中的 Hermes 配置或服务凭据。
- `gateway/runtime/runtime_payload.py` 指向 Hermes v1.0.8 的 `a6a705983d77be85fa50121eb5f7768f4f6c321d`。`service_sources.py` 按 `prepare.export_hermes` 的 `SOURCE_DIRS`、顶层 Python、指定技能和配置选取 6,978 项固定来源。应用侧另按 `runtime_payload.mobile_files()` 读入 9 个目标及文件权限对应的源文件。独立解析手机 Shell worker、relay 和构建脚本。
- 连接器来源取自该提交的 `plugin-catalog/hermes-mobile-app-connector.yaml`。`--fetch` 只获取 [官方公开仓库的指定提交](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector) ZIP，已有文件则仅校验。版本 2.0.4，提交 `104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`。清单和 `push/privacy.py` 分别用 `relay/verify_connector.py` 中的固定 SHA-256 校验。本次重获的 ZIP 为 13,337,090 字节，SHA-256 为 e1e55cd1c2bfabceb099964a6b36bee3e572ee946bff19ed027e55f9999e1fa4。该传输哈希仅供本次核对，GitHub 重新打包后可能变化。
- 只有单独执行 `relay/verify_connector.py` 才运行通过校验的连接器隐私模块。它使用合成凭据与回环服务器。常规静态脚本不运行连接器，也不探测用户服务。

## 运行与拒绝错配

```powershell
python -B scripts/feature_audit/service_test.py
python -B scripts/feature_audit/ui_inventory.py --output build/feature-audit/ui-current
python -B scripts/feature_audit/service_inventory.py
python -B scripts/feature_audit/service_check.py --ui build/feature-audit/ui-current
```

如需取证 AGP 合并清单和第三方 AAR，在对应变体已产生清单后给审计命令附加下列参数。release 对应 `--merged-release` 与 `--release-report`，路径按实际变体输出选择。清单与报告须来自同一构建。缺少构建输入时只可报告源码层面的结果。

```powershell
python -B scripts/feature_audit/service_inventory.py --merged-debug app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml --debug-report app/build/outputs/logs/manifest-merger-debug-report.txt
python -B scripts/feature_audit/service_check.py --ui build/feature-audit/ui-current
```

- 默认结果目录为 `build/feature-audit/service-current/`。可用 `--output` 修改，交叉检查传入相应的 `--inventory`。静态检查可单独执行 `python -B scripts/feature_audit/service_check.py`。主动读写项目源码期间如遇指纹变化，应等待源文件稳定并重新运行。
- `--baseline` 只供整合期间复核已生成的 Android 证据。若资源变化，仅接受与已记录 SHA-256 完全相同的 Git blob。该模式不用于最终源码验收，也不复制旧源码。最终需在统一的 `main` 工作目录重跑默认模式。
- `service-review.jsonl` 非空、输入漂移、部分语法未解析、接口缺少对应处理器或 UI 指纹不一致均需调查。空复核队列只表明已定义检查项通过。未声明的 SDK 内部行为、插件启用条件和真实网络情况仍需独立验证。
- 交叉读取前须比较 `service-manifest.sourceDigest` 和 `ui-manifest.sourceDigest`，再逐文件核对 SHA-256。`revision` 只标识基础提交。`inputDigest` 另覆盖所选运行时、构建元数据及可选 SDK 输入。Android 文件按仓根正斜杠相对路径排序，对路径、NUL、规范化源码哈希和换行逐项做 SHA-256。交叉表不能跨版本复用。
- 审计证据与缓存均可重建。不提交 JSONL、连接器 ZIP、AGP 原始报告、AAR、第三方源码、私人路径、URL 实参或用户数据。复核完成后由本轮责任人回收临时结果与审计依赖，保留项目仍依赖的共享缓存。

## 交叉表接口

所有输出使用 UTF-8、每行一个 JSON 对象。表名加 `service-` 前缀和 `.jsonl` 后缀。

| 表名 | 读取方式 |
| --- | --- |
| `manifest` | 版本、源码摘要、各表数量、分类、固定上游和连接器版本、可选 SDK 取证范围 |
| `files` | `file` 是唯一键。记录 `sha256`、来源与部分输入的 AST 调用总数、访问数量或打包目的位置 |
| `calls` | `id` 是证据键。`file`、`line`、`owner`、`target`、`via`、`condition` 定位调用。`service_id`、`operation`、`endpoint`、`transport`、`executor`、`downstream` 区分服务和执行位置。`effect`、`requirement`、`policy` 描述操作与处理要求 |
| `edges` | `protocol-match` 从应用或连接器调用 ID 到候选处理器 ID。`handler` 从处理器 ID 到 Python 符号。`symbol` 连接可静态绑定的符号或注册入口与下游符号。`source` 从 Python 符号到证据 ID。`connector-operation` 从连接器工具 ID 到 Android 动作证据 ID |
| `catalog` | 按 `service_id` 汇总证据数、不同端点数、执行面、处理策略和作用。一个域名可能承载多个授权或业务目标，一个动态服务族也可能对应多个实际域名 |
| `policies` | 按 `policy` 关联预期策略。仍需对照应用实现和验收记录 |
| `review` | 新增或未识别的服务绑定。条目保留源码位置和待查原因 |
| `ui-links` | 使用 `--ui` 且有完整动作表时生成。`action` 关联 `ui-actions.id`。`seeds` 与 `candidates[].path` 为 UI 调用 ID，`candidates[].evidence` 为服务证据 ID |

直接查找优先用 `service-calls.call_id → ui-calls.id`。`declaration → ui-declarations.id` 提供归属，一项声明可包含多条路径。没有 `call_id` 的资源、事件、权限规则和外部输入需按来源与用途单独核对。`ui-links` 结合对应回调的 `trace`、`callbackPath`、`ui-bindings.handler.calls`、动作与别名里的 `calls`，只沿单一词法候选继续，跳过进入其他可组合页面的推测。`review-candidates` 表示有待复核的代码路径。`no-static-join` 需要沿异步状态、委托接口、平台回调和动态路由继续追踪，不能据此推导“无网络”。同样不能把路径候选当成一次真实请求。

`evidence_class` 分离 `reference`、`install-source`、`inbound`、`signal`、`local-leg`、`handoff`、`delegate`、`conditional`、`transport-site` 和 `build-only`。每行的 `qualification` 说明限制。所有静态记录的 `verification` 为 `static`，`runtime_evidence` 为 `not-executed`，`availability` 为 `unknown` 或 `not-applicable`。`handlers` 表示方法和路由匹配，`binding_limits`、`conditional_errors` 记录固定空值、永久错误或条件性错误。处理器所在版本、权限、服务启动状态和实际响应另行确认。

## 首轮静态复核记录

基于整合时的 `04fa925e` 工作副本，分开保留统计口径。下列数字便于检查工具是否漏读或混入版本。后续主线变化请重新生成。

| 输入 | 检查结果 | 解释 |
| --- | --- | --- |
| 冻结的 Android 源码摘要 `13598e2fc2506bc332462dc3c587a89907658e94ae4e680f7777868e5b23a3db` | 858 个语法输入、130,747 个 UI 调用、1,127 个具有服务证据的调用 ID | 已对账 58 个 `newCall` 与 8 个 `newWebSocket`。4,458 条动作候选中 476 条存在直接或词法连接，3,982 条缺少静态连接，均需后续正向调查 |
| 首用与网络机制加入后的源码摘要 `39885c0b68dabb88d0e0bbc7c9e0f839bb49d5bb65875d2431925d219e0b61ca` | 867 个语法输入、655 处可比较的协议绑定、479 个标准化键 | 含 375 处 REST、260 处 RPC、10 处 WS、10 处 relay。122 处有多个候选处理器，按宿主、会话与授权区分。首轮冻结时共 654 处，两个摘要不能混连 |
| Python 和移动打包输入 | 3,505 个 AST 覆盖 434,753 个调用节点，包含构建工具、连接器和 relay | 调用节点计数包含本地辅助调用。静态执行边界只覆盖可识别的网络、委托、注册、SDK 与子进程 |
| debug 合并与 Android 库 | 121 个合并来源、21,484 个类、41 个受查方法引用、13 处特定 SDK 符号 | 27 个原生库条目只做存在性计数。类常量池引用不能证明请求已发生，未据此推断 release 行为 |
| 官方移动连接器 | 48 个选中输入、9 条 OpenAPI 路由、16 个工具、14 个手机操作 | ZIP 公开重获成功。独立合成回环检查覆盖 reply、approval、clarify、turn_error、delivery、input，未发现重复投递或隐私字段。未连接生产账号或 FCM |
| 审计脚本 | `service_test.py` 的 12 个离线夹具通过，两个版本的静态完整性检查均通过 | 覆盖同名处理器、失效路由、数据键、回环、静态可用性、目录固定版本、回调路径和错误连接。未代替业务、联网或设备验收 |

以上未计算功能覆盖率。完整分母依赖独立核查后的逐项功能表，运行结果须记录实际设备、网络、模拟故障、自动化或未验证原因。
