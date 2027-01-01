# Hermes Android 开发交接

[协作约定](../AGENTS.md#隔离盲审与只读接手) · [项目沿革](project-history.md) · [产品原则](product-philosophy.md) · [覆盖矩阵与任务书](feature-coverage.md)

## 正式工作区与整合基线

### 当前状态

<!-- AUTO_HANDOFF_BASELINE_START -->
**自动基线（取自 Git 对象 `47b184e3`）：`1.1.2`（`versionCode=54`，`minSdk=34`，`targetSdk=36`，内置 Hermes `v1.1.2` / 连接器 `2.0.4`）。** 以下由 `scripts/feature_audit/handoff_baseline.py` 确定性生成，勿手工改写；非同提交完整 SHA 的报告不得互相复用。

| 层次 / 来源 | 当前目标核验结果 |
| --- | --- |
| JVM 单元测试 | 待验：未提供 v2 构建回执（需由构建端绑定干净完整 SHA、源码指纹、双包摘要与同次产出清单） |
| Lint 静态检查 | 待验：未提供 v2 构建回执（需由构建端绑定干净完整 SHA、源码指纹、双包摘要与同次产出清单） |
| Android 14 (API 34) 模拟器 | 待验：未提供匹配目标完整 SHA 的设备报告 |
| GitHub Actions CI | [Android 14+ CI `47b184e3` run 53072542892](https://github.com/505406227/hermes-android/actions/runs/53072542892)：`completed / cancelled`（已取消） |
| `feature-audit` 静态事实（格式检查） | 150 任务 / 5,095 条事实 / 缺字段 0 / 缺口备注 460 / 孤立记录 0（不推断运行覆盖） |
| `feature-audit` 执行记录（严格按 64 位源码指纹） | 待验：未指定目标 64 位源码指纹（不以历史构建号或时间戳模糊匹配）；历史留存 2,165 条（1,068 唯一动作 / 4,873 关联，含无指纹 1 条：pass 2,063 / fail 93 / untested 5 / na 4（可用性：available 3, partial 18）） |
<!-- AUTO_HANDOFF_BASELINE_END -->

**手工决策、当前阻断与发布边界（脚本不覆盖此区；版本、依赖与自动报告仅由上方生成）：**

- **发布与包边界**：主工作树 `mo-app-android` 的 `main` 跟踪公开仓库 `origin/main`；公开 Latest 为 `v1.0.8-50`，`51`/`52` 已撤回为草稿，后续版本按[发布流程](../CONTRIBUTING.md#发布新版本)处理。构建 `53`（原 `c7a0971b` / 同树 `428fd852`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`）为仅限本机恢复聊天的个人 ARM64 包，未公开发布，当次签名授权只覆盖 `53`。保留两份未入库的设备测试草稿。
- **非自动采集的关键实测指向**：
  - `47b184e3`（v2 回执落地前记录，不予事后补盖）：独立构建机 `412` 套 / `4,062` 项 JVM、`Lint 0/257/30`、API 34 模拟器 `a9b16f0a` `65/65` 通过；自下次代码构建起统一产出 `hermes-build-receipt-v2`。
  - `52→54` 样本 A 有索引（`orig52 3b1e039d` → `47b184e3`）：原 52 离线复现 `BotProfileProblem`；54 离线冷开零崩溃，恢复 `cached-loopback-reply` 及精确 317 字四行草稿，**离线切至 Settings 再返回仍完整保留**，二次冷开零崩溃，双 Bot 原生 WS 重连零自动重发。
  - 真实调试包 ↔ 原版 `v1.1.2` 连接器 `2.0.4`（`cc2c7036`）：参数越界与不支持动作仅发 1 次 `device.authorize`（`4403`/`invalid_or_unavailable`）、零 `declined` 误报，关总开关即撤路由；冲突日程首轮单次检查（0 次额外交互、`26.1s`、创建后回读，裁片见 `docs/media/calendar-conflict.mp4`）。

### 已知问题与长期红线

- **W9 与暂停态**：`9f328788` 完整 208 字悬浮气泡实录在 `149.1s` 命中 `Click → 226ms → 垂直 Scroll 4096` 暂停，保持真人接管优先（工具不可恢复）；待核 `SessionBubbleHost` 与 `touchYield.isPaused` 一致性。
- **其他阻断/欠账**：手动审批切后台卡片可见性、Chrome 地址栏误停、WebView 113 滚动滞后、敏感词误拦、搜索浮层 `no_window`；非周提醒存活跳过 `scheduled()`；`GuideNotice` 状态未变跳过换语刷新；`SessionBubbleHost.isConcreteApprovalTarget` 依赖脱敏字面量；`MainActivity.kt` 待按职责拆分；`DISC-08` 官方连接器 `2.0.4` 缺日历修改/删除/提醒/重复与节假日跳过。
- **未验范围**：真实网关冷开、已登录公网远端 52 升级、FCM、支付与第三方渠道、Cron/系统闹钟触发、Android 15/16 预测性返回与前台服务时限、交互性能、外部服务、ARM64 真机升级、厂商触控与功耗。
- **红线**：作用域授权撤权即停；主题仅用 `HermesThemePackSpec`；保留非官方声明、Nous Research 致谢、官方入口、[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 完成真实端到端复合场景（图片先受理再丢回执、`upload/submit/accepted` 分开计数、仅上传未受理对照、同会话 ID 双 Bot、真实服务端撤权、强停重开与显式停止隔离）。
2. 推进构建宿主 `.python-version` = `3.14.11` 隔离锁版、`MainActivity.kt` 回合编排首片拆分（`TurnExecutionCoordinator`）与复合 `SessionContinuityFuzzTest`。
3. 推进 Android XML 翻译唯一源迁移（`values/` 改 EN、`values-b+zh+Hans/` 存 ZH、构建期 `values-en/`、`Context.forHermesLocale` 单语言钉死与 `GuideNotice` 换语刷新）。
4. 持续追踪 W9 `Click → Scroll 4096` 暂停仲裁、`SessionBubbleHost` 暂停态与 `DISC-08` 协议缺口。
