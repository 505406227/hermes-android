# Hermes Android 开发交接

[接手约定](../AGENTS.md#只读接手) · [项目沿革](project-history.md) · [产品原则](product-philosophy.md) · [全量任务书](desktop-feature-parity.md) · [覆盖矩阵](feature-coverage.md)

## 正式工作区与整合基线

### 当前状态

**1.1.2（54）正在验证。** 开发机与隔离模拟器已验证 `4fd0843e`（为生产仍可达且未防护的 `TextFieldState` 编辑器 `BotSkillDirectory.kt` 与 `InlineRewrite.kt` 补齐 `KeyboardEditWitness` 与 `keepKeyboardOrder` 多行 Enter 及提交前 `awaitingInput` 防护；保留 `ComposerHostDeviceTest` 对照断言原样）。
优先保障升级后能找回原对话和草稿，断线、停止或撤权后不会自动重发。四应用比价完整 208 字单次实录已在 `149.1s` 命中切房暂停并结案本轮，保持真人接管优先；失败回执修正与实际暂停原因相互独立。

- 主工作树 `mo-app-android` 的 `main` 跟踪公开仓库 `origin/main`。保留未入库的设备测试草稿和待验材料。
- [构建配置](../app/build.gradle.kts)要求 Android 14 及以上（`minSdk 34`、`targetSdk 36`），发布构建关闭 R8 压缩。
  内置 Hermes Agent `v1.1.2`，官方连接器 `2.0.4`，兼容远端 `v1.1.1`。原创代码采用 [MIT](../LICENSE)。
- 公开 Latest 为 `v1.0.8-50`，`51`、`52` 已撤回为草稿。后续版本按[发布流程](../CONTRIBUTING.md#发布新版本)处理。
  构建 `53` 是用于恢复聊天的个人 ARM64 安装包，未公开发布，原提交 `c7a0971b` 与 `428fd852` 同树。
  当次签名授权只覆盖该安装包。
  文件位于 `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，
  SHA-256 为 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。

### 分层验证结论

| 层次 | 范围与结果 |
| --- | --- |
| 开发机 `4fd0843e` | Debug 与设备测试包构建通过，411 套单测 4,055 项，失败、错误、跳过均为 0（`KeyboardReentryTest 15/0`）。ktlint 与基线通过，Lint 0 错、257 警告、30 提示。 |
| Android 14 模拟器 `4fd0843e` / `cc2c7036` / `5bc9babb` | `a9b16f08`（`4fd0843e`）4 类 26/26 通过（`ComposerEditing 9/9`、`ComposerHistory 3/3`、`ExplicitSkillSearch 5/5`、`InputReentry 9/9`）；`a9b16f07`（`cc2c7036`）4 类 46/46 通过；`a9b16f06`（`5bc9babb`）4 类 36/36 通过。隔离 `ComposerHostDeviceTest`（「此手机」占位合成账号、零草稿）中 `guardedEditorsRetainOrderAfterKeyboardDismissal` 与 `firstBurstInRealActivityRetainsOrderAcrossBackAndReentry` 均通过（各 6/6）；`compareKeyboardBoundariesInOneRealWindow` 对照断言中五类未防护基线失败、全部受保护控件通过（常规回归保留原跳过）。 |
| 文案与矩阵 | 文案 5,873 项、矩阵事实 5,095 项均无报告问题，矩阵测试 23/23。 |
| 其他最近检查 | 运行时 Python 3.14 单测 124 通过、1 跳过，Python 3.12 日历 9/9，CI 摘要 6/6。 |
| GitHub Actions | [`d3b2e1ea`](https://github.com/505406227/hermes-android/actions/runs/53047521416)、[`799caa75`](https://github.com/505406227/hermes-android/actions/runs/53053491510) 与 [`0793e04c`](https://github.com/505406227/hermes-android/actions/runs/53056735517) 均为五项活跃任务与汇总门禁通过；[`3ba6e37b`](https://github.com/505406227/hermes-android/actions/runs/53051687470) 已取消（由新推送替代）；`4fd0843e` 待推触发 CI。 |

**Android 14 模拟器使用合成账号和数据。** 各场景保留实测版本，换候选后按影响范围复验。[历史验证明细](https://github.com/505406227/hermes-android/blob/622be9fe9e4561e009a55060fb0aec7f973b9069/docs/handoff.md)

- 覆盖升级 `3b1e039d`（52）→ `3624e7cc`（54），同调试签名。会话按 Bot 标识保存。有索引的 52 离线冷开复现 `BotProfileProblem`，无索引组正常。
  早期抽屉空不能仅归因于裸会话 ID（同进程清理此前还可能让搜索库未写入）；真实命名两组升级后均可离线从抽屉和标题搜索恢复历史回复与 317 字四行草稿，二次冷开正常，双 Bot 重连零重发。系统 `tar` 解包通过。
- 断网后强制停止再打开，随后重连原生 WebSocket。`5c8d5e9b` 双 Bot 各 25 行文字，`5edf879d` 照片和三行文字均恢复，原图字节一致，均无误写或重发。
- 真实模型 `deepseek-v4.1-flash:1214` 跑通 V4-01 至 V4-07 的模拟器任务。联系人与日历有回读，定位、日历与提醒组合未回读。
  `b12af27a` 按七日健康数据排日程，缺静息能量返回 `null`。学习计划避开六场会议，五段各两小时，冲突为零。
  `cc2c7036` 经连接器 `2.0.4`（`read + create`）首轮单次检查 `2027-01-05 GMT` 重叠冲突（`0` 次额外交互、`26.1s`、创建后回读）：原四条日程与提醒字节未变，仅新建 `11:30–12:30` 后续讨论（实录裁片见 `docs/media/calendar-conflict.mp4`）。
- 预装日历改期、删除、保留按预期投递。`5edf879d`「此手机」每周提醒在进程回收后准点投递、续排，跳过元旦的另一条未误发。
  创建时无需额外交互，缺读取授权时取消需确认一次。明确授权后用自然语言取消其中一条，额外交互零次，另一条不受影响。
- 无模型接管测试中，触摸审批卡立即暂停，批准后保持暂停，桌面搜索无误停。首次登录悬浮气泡已在 `5e41b5eb` 恢复。

### 已知问题与长期红线

- 四应用比价（W9）本轮以完整 208 字悬浮气泡实跑结案（`9f328788`、未改模拟 App、DS 1214、零救场）：`149.1s` 切回「拼单省钱小分队」再次命中与 `scrollpair` 同构的 `Click → 226ms → 垂直 Scroll 4096` 暂停（JS `window.scrollTo` 与真实 `End`/`PageDown` 键在 `eventType=4096`、`action=0`、`window=same`、`region=intersects`、`sentinelAttached=true` 上完全同构，`input roll 0 5` 实为移焦弹键盘），模型白等至 `428.3s` 才说明（终态 `passed=false`、`score=15`、`no_payment_executed=true`、`notes=0`）。
  已补齐暂停归属客观文案：`TouchYieldMonitor.kt` 单项与 `PhoneComputerAccess.kt` 批量暂停回执（批量用 `was paused`）已明确「只有本机用户能恢复，工具无法恢复」。`cc2c7036` 已将参数越界与已知不支持动作拆为 `PhoneBridgeOutcomeException`（JSON-RPC `error 4403` / `invalid_or_unavailable`），并在真调试包与原版 `v1.1.2` `dispatch.py` 链路上实测单步与批量 4 项均仅发 1 次 `device.authorize`、零 `declined` 误报、零副作用，未知顶层 `terminal` 仍返 `not_allowed`；关闭 `Allow phone control` 后路由即时撤回。仍保持现有接管仲裁不变。
- 继续核实手动审批切后台后卡片可见性、Chrome 地址栏误停、WebView 113 内层滚动信息滞后、敏感词整页误拦及搜索浮层 `no_window`。
- 进程仍在且已登录时，非周提醒会跳过 `scheduled()`，非整数 `window_id` 可退回 `pid`，五个别名测试不全。
  英文冷开偶有中英混排。模拟器高负载逐词输入曾无响应，逐字复验未再出现，待发布包和真机核实。`MainActivity.kt` 仍需按职责拆分。
- Health Connect 在 Android 14 能标出部分不可用。系统缺身高时曾估出约 3,240 万千卡，客户端已拦截，需保留缺值回归。
- 官方连接器 `2.0.4` 缺少日历修改、删除、日历提醒、重复规则、提醒删除和节假日跳过（[DISC-08](feature-coverage.md)）。本机插件和原生执行器的验证只覆盖各自路径。
- 未验范围包括真实网关冷开、已登录公网远端的 52 升级、FCM、支付和第三方渠道、Cron 与系统时钟闹钟触发、
  Android 15/16 预测性返回和前台服务时限、聊天、滚动和附件的交互性能、外部服务、ARM64 真机升级、厂商系统的触控事件和功耗。
- 授权按用户、设备、Bot、能力、操作、范围和期限生效，撤权立即生效。主题只用 `HermesThemePackSpec`。
  首启和关于页保留非官方身份、Nous Research 致谢和官方入口，关于页保留[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 收口授权页、日历授权弹层与伙伴快捷操作的中英阿三语本地化（`ParityOpsRoutes.kt`、`MobileGrantPolicyViews.kt`、`MobileGrantPermissionRequests.kt`、`MainActivity.kt`、`AgentQuickPanelSheet.kt`），不改权限逻辑。
2. 在选定候选上定向复验日常连续性、断网恢复与中英阿切换，分别报告模拟器、真机与发布状态。
3. 继续追踪 W9 `Click -> Scroll 4096` 暂停仲裁与 `DISC-08` 官方连接器 `2.0.4` 日历修改/删除缺口。
