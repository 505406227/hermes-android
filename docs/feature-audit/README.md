# 逐功能审计索引

本目录保存[用户任务与业务边界](../feature-coverage.md#用户任务与业务边界)到源码、网络依赖、引导文案与历史执行记录的明细。业务进度统一维护在[覆盖矩阵](../feature-coverage.md)。

[复跑、导出与独立验收](verification.md) · [共享控件与分工建议](dispatch.md)

## 目录结构（按需读取）

不要整目录加载。日常排查只需打开本页和目标领域的单个 `facts/<域>.jsonl`。

| 路径 | 定位 | 说明 |
| --- | --- | --- |
| `facts/*.jsonl` | 现行事实基线 | 按领域拆分的动作级记录，含源码符号、网络依赖、降级/恢复路径、引导与 `gap` 备注。 |
| `runs/*.jsonl` | 历史执行记录（只读保留） | 仅保存 `04fa925` / 构建 `47` 整合期的历史批次结果，**不代表当前候选构建**。 |
| `README.md`、`verification.md`、`dispatch.md` | 索引与规则 | 说明目录结构、校验命令、字段约定与独立复核顺序。 |

## 未决缺口与校验脚本

- **未决缺口**：仍在核查或待补证据的条目会在对应 `facts/*.jsonl` 中保留 `gap` 字段；数量和列表随数据动态变化，请通过下方校验脚本查询，不在本页手工抄录。
- **格式与缺口检查**：

```shell
python -B -X utf8 scripts/feature_audit/matrix_facts.py
python -B -X utf8 scripts/feature_audit/matrix_facts.py --missing
```

- **自测**：

```shell
python -B -X utf8 scripts/feature_audit/matrix_test.py -v
```

## 外部引用（调整路径前请先核对）

- `scripts/feature_audit/matrix_facts.py` 直接读取 `facts/*.jsonl` 与 `runs/*.jsonl`；请勿移动或删除这两类文件。
- `docs/network/availability.md` 引用 `facts/network-core.jsonl` 与 `runs/network-core.jsonl`。
- `docs/network/model-availability.md` 引用 `facts/models.jsonl` 与 `runs/models.jsonl`。
- `docs/handoff.md`、`docs/design-system/README.md` 引用本索引页 `docs/feature-audit/README.md`。

## 维护要点

- 每行一个 UTF-8 JSON 对象，使用以现有任务号开头的稳定动作 ID（如 `OP11.version.copy`）；文件搬迁或改名时保留 ID，仅更新 `source` 符号与承接说明。
- 严禁写入账号、地址实参、密钥、真实对话、诊断日志、个人绝对路径或设备标识。
- 字段定义、独立复核和执行记录规范见[复跑、导出与独立验收](verification.md)。
