# 逐功能审计

本目录是[产品任务](../product-capabilities.md)到网络、引导与验收证据的明细。业务进度仍以[覆盖矩阵](../feature-coverage.md)为准。调查、独立复核和设备验证分别记账。一个入口可能有多种作用，一个服务也能支持很多动作。

[复跑、导出与独立验收](verification.md) · [共享控件与分工建议](dispatch.md)

## 实施人员先做什么

1. 从真实界面、系统回调、接收事件或后台调度一路查到结果。给**每个独立动作**写一条 `facts/<负责人>.jsonl`。只写自己负责的文件。UTF-8，每行一个 JSON 对象。沿用下例的字段，缺证据时可省略相应字段并写 `gap`。这种记录会进入待查表。
2. 用现有任务号加英文点分键，例 `OP11.version.copy`。页面改名、代码移动或行号变化沿用 ID。开和关、选择值、成功与失败后的**不同动作**、同一按钮不同分支、手势与辅助操作分别列明。重复入口逐一登记，只有业务目标、条件、对象和结果等价且经复核时才共用功能 ID。不同执行路径的网络依赖若不同，分别记账。后台自发动作也要有条目。
3. 列出实际调用链。权限、作用范围、缓存、失效、断网、恢复及执行位置落到当前动作。操作只写状态时还要查后续读取、刷新与异步副作用。若选择文件后交系统供应商，该供应商可能联网。若有多个服务，分别写清其作用。`net=none` 必须有本地闭环依据。
4. 对照真实文案和语义，交代是否需要额外提示及其原因。写明无提示的原因也可。无法确认的内容不要编造。`check` 是待验断言，实际结果另存，不能混用。运行 `python -B -X utf8 scripts/feature_audit/matrix_facts.py` 检查格式。
5. 只留去标识化结论、用例名、构建标识、环境与未验证理由。不能写账号、地址实参、密钥、真实对话、诊断日志、个人路径和设备标识。审计只读所选源码与离线索引，不向外部服务发请求。

### 实施记录示例

下例说明写法，实际条目只在业务负责人文件中登记一次。

```json
{"id":"OP11.version.copy","name":"复制版本号","entry":"关于 / 点按版本","source":["AboutHermes.kt#AboutHermes","AboutHermes.kt#versionInfo","AboutHermes.kt#copyForUser"],"path":"读取已安装包名称与构建号，点按后将显示版本写入手机剪贴板。失败时 Toast 提示。","condition":"关于页已取得安装包信息","net":"none","services":[],"place":"手机","normal":"复制当前版本和构建号","degrade":"离线仍可复制","recover":"复制失败后允许再次点按","help":"direct","text":"复制版本","why":"复制图标和读屏动作标签明确指出版本，无需教学。","check":"断网点击版本，核对剪贴板，模拟写入失败后检查提示。"}
```

| 字段 | 写法 |
| --- | --- |
| `id`、`name`、`entry` | 稳定 ID、用户目的、页面和触发动作。入口也可以是后台事件。ID 首段使用现有任务号。可选 `goal` 细写目的。 |
| `source`、`path` | 前者是按执行顺序排列的 `文件名#符号` 数组。遇到重名使用从仓根开始的正斜杠路径和限定名。Kotlin 同名重载按实际参数核对同一源码版本的 `ui-declarations.jsonl`，在符号后加 `@声明ID`，如 `ScheduledTaskClient.kt#ScheduledTaskClient.create@s-32efe98657c2f3a7`。ID 与文件、声明不符时须重新核对。后者说明实参、状态写入、回调、校验和最终副作用。只写文件名或页面名不足以完成调查。 |
| `condition`、`place` | 触发条件、身份与权限范围，实际执行者和数据去向。可选 `knowledge` 记录需要预先了解什么。 |
| `net`、`services` | 依赖程度用 `required` 必需、`optional` 可选、`enhance` 增强、`none` 无、`unknown` 未查明。服务为数组，逐条写实际服务键、域名或动态端点及方法。无网络写空数组。 |
| `normal`、`degrade`、`recover` | 正常结果、服务不可用时的界面行为、恢复方式。区分已有与待实现，缺口写 `gap`。严禁把系统拉起外部应用当作服务可达。 |
| `help` | 按动作选 `direct` 自解释、`setup` 首用、`context` 情境恢复、`gesture` 受阻手势、`permission` 权限、`confirm` 确认、`background` 后台。详见[引导规则](../design-system/guidance.md)。 |
| `text`、`why` | 实际看到或读屏听到的文案，以及为何需要或无需引导。无文案要写清实际反馈。动态内容只记可复核的模板，勿放真实值。 |
| `check`、`gap` | 验证步骤、成功判据。未接入、歧义、失效、遗漏断言和未解决问题写入 `gap`。 |
| 可选 `anchors`、`previous`、`integration` | 当前、原主线与整合对照的证据键数组，当前候选可从导出的入口表查找。未知时不填。更换入口要补 `change` 描述承接、拆分或退役依据。 |
| 可选 `first`、`progressive`、`context`、`idle`、`trigger`、`form`、`end`、`repeat`、`error`、`adapt`、`access` | 按序明确首次、渐进、情境、停留判断，触发、形式、停止、重复、异常、网络变化、无障碍处理。与规则不同或有特殊行为时逐项填写。 |
| 可选 `strategy`、`proof` | 具体网络策略、证据补充。可加入防重复、缓存范围和只读刷新条件。 |

### 执行记录

另写 `runs/<负责人>.jsonl`。一行一个实际执行过的用例，用 `ids` 列出有**直接断言**的功能。保留 `digest` 对应所测构建的生产源码 SHA-256 指纹，只有当时未记摘要时才省略。未绑定指纹的记录保留为历史证据，不能计为当前版本通过。`layer` 允许 `source`、`compile`、`unit`、`integration`、`emulator`、`hermes`、`model`、`external`、`device`、`release`。`mode` 用 `static`、`simulated`、`automated`、`real`，用 `environment` 补充模拟故障、测试替身或真实服务范围。`result` 用 `pass`、`fail`、`untested` 或 `na`。每条都需记录场景、观察和边界。不能将一项组件断言扩展为整个任务已通过。

```json
{"ids":["OP11.version.copy"],"layer":"emulator","mode":"simulated","build":"仅为格式示例","environment":"API 34 模拟器，模拟离线","case":"复制版本号","result":"untested","observed":"未运行。本例说明输入格式。","limit":"不覆盖多窗口"}
```
