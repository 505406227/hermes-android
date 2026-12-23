# 逐功能复跑和验收

每项行为只有一个稳定 ID。[实施记录](README.md)由业务负责人维护。一个动作可以关联多个入口，每个入口也可由不同对象或条件产生不同动作。先查业务目标、实际副作用、执行方、权限和恢复，再判断两个入口能否共用 ID。新代码若移动文件、修改布局或删除旧实现，保留原业务 ID，更新源码符号、入口和承接理由。

## 从项目根运行

在当前 `main` 工作树运行。统一后只有 `C:\Dev\mo-app-android`。日常维护事实和自测只使用 Python 标准库。

```powershell
python -B -X utf8 scripts/feature_audit/matrix_facts.py --missing
python -B -X utf8 scripts/feature_audit/matrix_test.py -v
```

对照期只读现有索引。必须先依据[入口索引](../network/ui-inventory.md)和[服务索引](../network/service-dependencies.md)生成相同代码指纹的数据。对照工作树的 Android 指纹为 `13598e2fc2506bc332462dc3c587a89907658e94ae4e680f7777868e5b23a3db`。对应入口在 `build/feature-audit/`，服务在其 `service-upstream/`。原主线为 `04fa925e`，入口历史由 `ui-main.keys.jsonl` 提供。不要用活动树覆写 `ui-integration.keys.jsonl`。

```powershell
python -B -X utf8 scripts/feature_audit/matrix.py --baseline
```

正式复验由验收协调者在生产代码稳定时统一运行，复用已就绪的本机依赖、锁定上游和连接器。以下重建新的 `ui-final/`、`service-final/` 和 `matrix-final/`，不会自行构建或下载。验收两种构建时同时指定这两个版本实际对应的合并清单及报告。若上游仓库或连接器不在默认位置，按服务索引另传 `--upstream`、`--connector`。首次诊断可省略尚未生成的构建输入，并在交付前补齐。核对 `service-manifest.jsonl` 中的版本、文件、依赖与 SDK 来源。

```powershell
python -B -X utf8 scripts/feature_audit/matrix.py --refresh `
  --merged-debug app/build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml `
  --debug-report app/build/outputs/logs/manifest-merger-debug-report.txt `
  --merged-release app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml `
  --release-report app/build/outputs/logs/manifest-merger-release-report.txt
python -B -X utf8 scripts/feature_audit/matrix.py
python -B -X utf8 scripts/feature_audit/matrix.py --strict
```

第二条只重算报告，适合只改审核记录时使用。每条都要核对退出码。若代码、运行时、清单、上游或依赖发生变化，先重建相应证据。活动树开始和结束均核对 Android 生产文件指纹。严禁跨版本拼接排查结果。缺少历史快照时仍可生成当前工作清单，但不能重新宣布历史闭环。

## 领取一组工作

使用 `build/feature-audit/matrix/` 或 `matrix-final/` 下可离线筛选的 UTF-8 CSV。分工建议只用于认领任务。类名、路径和候选服务均不能证明实际行为。共享页面与跨域调用在分工之间对账，同一证据键只由一位复核人最终定性。

```powershell
$dir = 'build/feature-audit/matrix'
Import-Csv "$dir/assignments.csv" | Where-Object { $_.分工 -match '(^| )TK( |$)' }
Import-Csv "$dir/pending.csv" | Where-Object { $_.位置 -like 'SubagentRosterViews.kt:*' }
Import-Csv "$dir/refresh.csv" | Where-Object { $_.实参 }
Import-Csv "$dir/questions.csv" | Where-Object { $_.引用缺口 -or $_.未决字段 }
```

| 视图 | 核对方法 |
| --- | --- |
| `tasks`、`assignments`、`pending` | 用 150 个任务的业务目标检查覆盖。按域、文件和来源分工，查看证据键、责任建议、待办与指纹。只有实际用户操作和独立后台作用进入功能清单。 |
| `files`、`entries`、`history` | 从页面、控件、动作和权限条件核对每个入口。比较原版、整合对照与当前源码。相近标签或同一 ID 仍要核实承接对象和副作用。 |
| `consumers`、`consumer-services`、`refresh` | 查共享组件的每个调用位置、转发、默认参数、循环列表和条件。对照物理动作与实际回调。不能把同一模板中其他调用方的动作当成本处可用。 |
| `state-links`、`supplement`、`effects`、`dispatch` | 逐条追踪赋值、守卫、异步副作用、组件引用、命令模板、注册接收、平台生命周期、接口分派。符号重名、局部别名、跨对象读写和无法解析的键必须回读源码。 |
| `leads`、`services`、`catalog` | 每个候选服务取可追的一条路径。其他分支另核。按服务证据查原始 `service-calls` 与 `service-edges` 中的处理器、符号、源和锁定版本。区分打包、安装、注册、授权、执行。动态模型、技能和插件目录逐个保留证据。 |
| `features`、`requirements`、`questions` | 同 ID 的网络、可用性和引导明细。前者列出实际内容和交互决策，后两者检查服务明确绑定、资料缺失、失效引用、未决事实与复核。 |
| `runs`、`acceptance`、`summary.json` | 比较每项实际执行记录和独立验收结论。当前指纹、用例、构建和模式均须对应，不能把通过若干单测当作已经整项验收。 |

`anchors` 用当前 `ui-…`、`consumer-…`、`iteration-…` 或补充证据键。`previous`、`integration` 只写对应历史入口原始键。填写 `change` 说明承接、拆分或退役原因。`source` 中属性与方法同名时使用 `MessageReadState.kt#read()` 限定函数。仍有重载时保留歧义，人工核对后再增加明确的调用证据。`evidence` 使用 `net-…` 服务调用键。`services` 列出具体依赖，含隐式的系统提供方。`policies` 可多选 `normal`、`suppress`、`retain`、`alternate`、`cache`、`offline`、`lazy`、`demand`、`partial`、`refresh`、`retry`。用 `strategy` 细写适用条件。纯本地闭环未指定策略时归入 `offline`，联网动作未编码时归入 `uncoded`，不能据此宣布策略齐备。

## 独立反查顺序

以下文件都为 `docs/feature-audit/<目录>/<复核人>.jsonl`，每行一个 JSON 对象，实际值取所核对的版本。每项必须由未参与该项实现或首轮调查的人员回读源码和运行证据。脚本拒绝明显的同名自验，身份与职责边界需由验收协调者确认。不得把生成工具的候选批量标为通过。

1. `reviews` 按 `questions.csv` 或 `features.csv` 的 `fingerprint`（复核指纹）填写 `id reviewer fingerprint origin entry network guidance note`。四个判断依次表示业务归属、入口及实际功能、网络、引导。各用 `accept`、`fix` 或 `unknown`，`note` 给出反查依据和边界。先处理失效的旧记录。文件内容、入口记录、服务证据及行为决策变化会使对应指纹失效。
2. `decisions` 处理未能直接对应功能的每条证据。按 `pending.csv` 记录 `key fingerprint reviewer category ids reason`，`ids` 为行为 ID 数组。对应、重复、断点、替代分别用 `linked duplicate unwired superseded`，必须引用行为。其余可用 `support unused retired catalog build reference`，说明为何只是条件、未接线、已淘汰、动态目录、构建或引用。仍有有效需求的断点使用 `unwired`，不得以 `unused` 排除。历史证据键在此处带 `previous/` 或 `integration/` 前缀。
3. `validations` 使用 `acceptance.csv` 中的验收指纹，填写 `id reviewer fingerprint verdict cases note`。`cases` 为逐项通过的真实用例名数组，`verdict` 取上述三个判断值之一。至少检查该动作的触发、正常与退路、网络适应、引导、辅助操作和业务结果。说明真实、模拟、自动化分别覆盖了什么。缺少必要的场景或环境时用 `unknown`。无当前逐项断言、存在失败或未测记录、功能资料不完整均不能通过。
4. 重新生成后，按 `summary.json` 的 `sourceDigest` 和 `independent.snapshot` 写 `checks`。每行含 `reviewer digest snapshot lane scope conclusion gaps`。分别核对「功能与矩阵」「入口与功能」「外部调用与服务」「服务与策略」「策略与验证」。`lane` 精确使用引号内名称，`scope` 列反向核查范围，`conclusion` 取上述判断值，`gaps` 记录实际发现数量、修复证据及剩余项。有未决时不得接受。复查后再跑严格模式。

任何未认领的有效入口、未知依赖、无证据的本地判定、未接线的能力、未确认的退役项都应先补查。未形成经独立核定的功能全集时，分母和覆盖率保持 `null`。调查完成度、断言通过数、独立验收数分开报告。按策略计数可重叠。`inventoryServiceKeys` 是静态索引服务键数，`declaredServiceTerms` 是声明用语数，`reviewedLinkedServiceKeys` 与 `reviewedLinkedEndpoints` 只统计已复核的明确关联。动态系统提供方、同服务多别名及服务端间接资源还需用独立对账核实，不把任一原始计数冒充实际依赖总数。

项目只保留本目录的必要事实、断言与复核结果和可复跑脚本。中间表由验收协调者在交叉核对完成后从 `build/feature-audit/` 回收。保留已确认结论，不能为复跑再造历史开发现场或额外分支。
