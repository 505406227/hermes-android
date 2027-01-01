# Hermes Android 开发交接

[协作约定](../AGENTS.md#隔离盲审与只读接手) · [项目沿革](project-history.md) · [产品原则](product-philosophy.md) · [覆盖矩阵与任务书](feature-coverage.md)

## 正式工作区与整合基线

### 当前状态

<!-- AUTO_HANDOFF_BASELINE_START -->
**自动基线（取自 Git 对象 `62ff859d`）：`1.1.2`（`versionCode=54`，`minSdk=34`，`targetSdk=36`，内置 Hermes `v1.1.2` / 连接器 `2.0.4`）。** 以下由 `scripts/feature_audit/handoff_baseline.py` 确定性生成，勿手工改写；非同提交完整 SHA 的报告不得互相复用。

| 层次 / 来源 | 当前目标核验结果 |
| --- | --- |
| JVM 单元测试 | 通过：416 套 / 4,111 项，失败 0、错误 0、跳过 0（`62ff859d` / remote-api34-kvm-host） |
| Lint 静态检查 | 通过：0 错、259 警告、30 提示（`62ff859d` / remote-api34-kvm-host） |
| Android 14 (API 34) 模拟器 | `hav-62ff859d`（Android 14 (API 34) / `62ff859d`）2 类 17/17 通过，25.273s |
| GitHub Actions CI | [Android 14+ CI `62ff859d` run 53118132450](https://github.com/505406227/hermes-android/actions/runs/53118132450)：`completed / success` |
| `feature-audit` 静态事实（格式检查） | 150 任务 / 5,095 条事实 / 缺字段 0 / 缺口备注 460 / 孤立记录 0（不推断运行覆盖） |
| `feature-audit` 执行记录（严格按 64 位源码指纹） | 待验：当前源码指纹 `783c78e32713` 无匹配执行记录（0 条）；历史留存 2,165 条（1,068 唯一动作 / 4,873 关联，含无指纹 1 条：pass 2,063 / fail 93 / untested 5 / na 4（可用性：available 3, partial 18）） |
<!-- AUTO_HANDOFF_BASELINE_END -->

**手工决策、当前阻断与发布边界（脚本不覆盖此区；版本、依赖与自动报告仅由上方生成）：**

- **发布与包边界**：主工作树 `mo-app-android` 的 `main` 跟踪公开仓库 `origin/main`；公开 Latest 为 `v1.0.8-50`，`51`/`52` 已撤回为草稿，后续版本按[发布流程](../CONTRIBUTING.md#发布新版本)处理。构建 `53`（原 `c7a0971b` / 同树 `428fd852`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`）为仅限本机恢复聊天的个人 ARM64 包，未公开发布，当次签名授权只覆盖 `53`。保留两份未入库的设备测试草稿。
- **非自动采集的关键实测指向**：
  - `47b184e3`（v2 回执落地前记录，不予事后补盖）：独立构建机 `412` 套 / `4,062` 项 JVM、`Lint 0/257/30`、API 34 模拟器 `a9b16f0a` `65/65` 通过。
  - `52→54` 样本 A 有索引（`orig52 3b1e039d` → `47b184e3`）：原 52 离线复现 `BotProfileProblem`；54 离线冷开零崩溃，恢复 `cached-loopback-reply` 及精确 317 字四行草稿，**离线切至 Settings 再返回仍完整保留**，二次冷开零崩溃，双 Bot 原生 WS 重连零自动重发。
  - 真实调试包 ↔ 原版 `v1.1.2` 连接器 `2.0.4`（`cc2c7036`）：参数越界与不支持动作仅发 1 次 `device.authorize`（`4403`/`invalid_or_unavailable`）、零 `declined` 误报，关总开关即撤路由；冲突日程首轮单次检查（0 次额外交互、`26.1s`、创建后回读，裁片见 `docs/media/calendar-conflict.mp4`）。

### 已知问题与长期红线

- **W9 与暂停态**：`9f328788` 完整 208 字悬浮气泡实录在 `149.1s` 命中 `Click → 226ms → 垂直 Scroll 4096` 暂停，保持真人接管优先（工具不可恢复）；待核 `SessionBubbleHost` 与 `touchYield.isPaused` 一致性。
- **其他阻断/欠账**：手动审批切后台卡片可见性、Chrome 地址栏误停、WebView 113 滚动滞后、敏感词误拦、搜索浮层 `no_window`；非周提醒存活跳过 `scheduled()`；`SessionBubbleHost.isConcreteApprovalTarget` 依赖脱敏字面量；`MainActivity.kt` 待按职责拆分；`DISC-08` 官方连接器 `2.0.4` 缺日历修改/删除/提醒/重复与节假日跳过。
- **未验范围**：真实网关冷开、已登录公网远端 52 升级、FCM、支付与第三方渠道、Cron/系统闹钟触发、Android 15/16 预测性返回与前台服务时限、交互性能、外部服务、ARM64 真机升级、厂商触控与功耗。
- **红线**：作用域授权撤权即停；主题仅用 `HermesThemePackSpec`；保留非官方声明、Nous Research 致谢、官方入口、[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 已在回复更多操作恢复手动填入回复（`PH10`），待完成自有隔离编辑器上的真实无障碍服务跨应用 `ACTION_SET_TEXT`、撤权/切账号/锁屏与读屏发现验证；通过前不在系统无障碍说明中宣称可用。
2. 持续收敛 `MainActivity.kt` 根函数字节码余量（优先抽出审批、分支与内联面板，并将单控制器端口方法收回所属所有者），避免新增回调继续写入根函数。
3. 继续推进 Android XML 翻译唯一源迁移与后台文案解耦（迁出剩余分散 Kotlin 文案表、完成英文默认单源派生），并在独立模拟机补验系统无障碍跨语显示、后台切语言后桌面小组件更新与阿语数量变化。
4. 持续追踪真实端到端复合场景（图片先受理再丢回执与撤权隔离）、W9 暂停仲裁、`SessionBubbleHost` 暂停态与官方连接器协议缺口。
