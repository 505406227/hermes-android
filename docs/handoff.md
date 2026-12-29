# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版本与草稿状态**：
  - GitHub Releases 当前公开 `Latest` 为 **`v1.0.8`（构建 50）**。
  - **构建 `51` 与 `52` 为已撤回草稿**：其中构建 `52` 在冷启动或目录尚未完成核实时调用了会抛出 `BotProfileProblem` 的 `BotProfileStore.profileGrant(...)`，会导致冷启动崩溃；主线提交 `418b32de` 已改用 `avatarGrant(...)` 与 `directoryVerified` 校验，并在撤销 Bot 授权时同步清理缓存预览与历史读态。
  - 当前 `main` 配置（[`app/build.gradle.kts`](../app/build.gradle.kts)）：**`versionCode = 53`、`versionName = "1.1.2"`**，**`minSdk = 34`（Android 14）/ `targetSdk = 36`**，发布构建保持 **`isMinifyEnabled = false`**。内置运行时与协议基线对齐上游 Hermes Agent `v1.1.2` 与官方移动连接器 `2.0.4`，远端 `v1.1.1` 服务器继续兼容。原创部分采用 [MIT 许可证](../LICENSE)。
- **当前 `main` 已实现能力（构建 53 源码）**：
  - **本机与远端对话**：内置 Hermes Agent 运行时并沿用原版 Webapp/Gateway 认证与通信协议；支持多 Bot、私聊与群聊、会话检索、草稿保留、离线缓存预览及冷启动恢复（含 `418b32de` 的崩溃修复）。
  - **授权与设备能力**：独立细粒度授权策略、多日历歧义保护、提醒失败关闭、损坏授权记录隔离、Health Connect 隐私边界与分组 IPC、取消前核查、受理前 RPC 分类及长任务恢复保护。
  - **交互与基础支撑**：纯哑光 `HermesThemePackSpec` 主题体系、窄屏聊天优先双抽屉与宽屏分屏、悬浮气泡、分享默认图片渲染、触控让步及自托管中继多线程 WSGI。
- **主要已知风险**：
  - 构建 `53` 尚未完成全套里程碑回归、同签名升级核验（`50/51/52 → 53`）与真实服务端联调；尤其是已登录构建 `52` 升级至 `53` 后连续两次离线重开及重连零重发的路径仍须在隔离 API 34 模拟器上核实。
  - 跨应用多步长任务仍可能受云端模型延迟预算影响而中途停止；涉及日历写入、提交或支付等敏感步骤仍需严格按授权或确认卡边界拦截核对。
  - 真实外部三方服务（FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/PR、三方消息渠道）与 Android 14/15/16 ARM64 真机硬件行为（GPU 壁纸模糊、全双工语音、Health Connect、SAF、Predictive Back）为独立未覆盖项。
  - `MainActivity.kt` 与 `ParityWorkspaceRoutes.kt` 仍偏大，计划在构建 `53` 稳定后按[模块边界蓝图](architecture/module-boundaries.md)分阶段拆分。

### 分层验证覆盖（构建 53 当前口径）

| 验证层 | 当前状态与已核证据 | 说明 |
| --- | --- | --- |
| 文档审计与文案门禁 | 本机脚本通过 | `matrix_test.py` `23/23` 通过；`matrix_facts.py` 格式校验通过（不代表覆盖率）；`ui_copy_audit.py --check` `5,272` 条 `FLAGGED=0`。 |
| JVM 单元测试与 ktlint | 已核至 `b4cdd815`（候选提交待按需核验） | `b4cdd815`：远端构建机 JVM 单测 **`354` 套件 / `3,190` 项（`0F/0E/0S`，`170.19s`）**、`ktlint 1.5.0` exit `0`。 |
| GitHub Actions CI | 已核至 `6417ce99`（候选提交待按需核验） | `6417ce99`：GitHub Actions CI JVM 单测 **`351` 套件 / `3,168` 项（`0F/0E/0S`）**。同一目标 SHA 已在一侧通过对应硬门禁时，无需在本地与云端重复跑两遍。 |
| API 34 模拟器（L05） | 定向套件已过（`2455a18` / `6417ce99`）；升级链路待验 | 已过：`MobileActionDeviceTest + MobileGrantPolicyDeviceTest`（`28/28`）、`GuideSetupDeviceTest`（`5/5`）、`PhoneControlRow/PhoneControlReturn/GuideVisualDeviceTest`（`7/7`）。仍待在隔离 API 34 模拟器补验 **`50/51/52 → 53`** 覆盖升级（重点核实 **`52`** 已登录态、连续两次离线重开及重连零重发）。 |
| 隔离原版 Hermes 联调（L06 / L07） | 待构建 53 核验 | 需分别覆盖 `v1.1.2` 与远端 `v1.1.1` 双版本协议及自主长任务。 |
| 外部三方服务（L08） | 独立未覆盖 | 真实 FCM、Nous Portal/订阅、远端 GitHub `push`/PR 与三方消息渠道待隔离账号实测。 |
| 物理 ARM64 真机（L09） | 独立未覆盖 | 不作为本地个人 APK 交付的前置阻塞或人工在场门禁；Android 14/15/16 真机硬件能力与日常连续使用路径单独登记未覆盖。 |
| 本地签名、升级与资产校验（L10） | 待审查通过后执行 | 按「验证 → 本地签名 → 同发布签名 `50/51/52 → 53` 升级与资产校验 → 本地个人交付」顺序推进；禁止直接公开发布。发布构建保持 `isMinifyEnabled = false`。 |

> 历史构建 `52`（已撤回草稿）的旧快照记录保留在[覆盖矩阵](feature-coverage.md)与[项目沿革](project-history.md)，仅供追溯，不代表当前构建 `53` 的验收结论。

### 个人日常受限试用评估

- **定位**：评估构建 `53` 是否可进入本地个人日常受限交付与试用；不等同于公开发布 `Latest`，也不将物理 ARM64 真机或 L08 设为前置阻塞。
- **准入标准与交付顺序**：
  1. **验证**：目标提交完成对应硬门禁核验（同一 SHA 已在一侧通过对应硬门禁时，不要求本地与云端重复重跑），并在隔离 API 34 模拟器完成 **`50/51/52 → 53`** 升级路径（重点覆盖 **`52`** 已登录态、连续两次离线重开、草稿与阅读位置保留、重连零重发）以及必要的隔离原版 Hermes `v1.1.2` / `v1.1.1` 协议核验。
  2. **本地签名**：仅在审查确认通过后，使用本地发布签名打包（保持 `isMinifyEnabled = false`）。
  3. **同发布签名升级与资产校验**：用同一发布签名验证 `50/51/52 → 53` 覆盖升级与 `scripts/release_assets.py` 资产校验和完整性。
  4. **本地个人交付**：仅限本地个人交付试用，**禁止公开发布**。
- **当前状态**：**待构建 53 候选完成验证、审查与本地签名校验**。物理 ARM64 真机（L09）与外部三方服务（L08）诚实单列为独立未覆盖项。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一逐项进度台账；[逐功能审计索引](feature-audit/README.md)提供按需查询入口，并区分现行 `facts/` 与历史基线 `runs/`。
- [兼容性与远端部署核对清单](compatibility.md)记录 `v1.1.2` 基线、旧服兼容与排查项；[模块边界蓝图](architecture/module-boundaries.md)记录构建 `53` 稳定后的增量拆分顺序。
- 关键源码：入口与 `SessionState` 在 `MainActivity.kt`；窄屏/宽屏壳在 `WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`；哑光组件在 `designsystem/HermesComponents.kt`；连接在 `NativeGatewaySocket`；本机进程在 `gateway/GatewayService.kt` 与 `RuntimeWorker`；授权在 `MobileGrantPolicyEngine.evaluate`；网络与服务检测在 `NetworkEnvironment`、`ServiceChecks`。
- 主会话与执行代理须先读[核心产品哲学](product-philosophy.md)、[全量能力对齐任务书](desktop-feature-parity.md)与[覆盖矩阵](feature-coverage.md)；独立盲审按任务书第三章隔离。验收与规范见[真实任务验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md)与[技术演进清单](technology-inventory.md)。
- 授权绑定用户、设备、Bot、能力、操作类型、数据范围和有效期；范围内自动执行无需逐次确认，缺权、越界、用户指定确认、系统强制或存在实质性歧义时才请求额外操作，撤权立即生效。
- 主题只用 `HermesThemePackSpec`（无旧主题读取/迁移/回退）；保留其他用户数据与必要迁移。首启与关于页永久保留非官方身份、Nous Research 与 Hermes Agent 贡献者致谢及官方移动应用入口；关于页保留[六段第一人称项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

---

## 下一步

1. **隔离 API 34 升级与协议核验**：在目标提交按需补齐尚未在该 SHA 通过的门禁（避免同一 SHA 在本地与云端重复跑硬门禁）；在隔离 API 34 模拟器验证 **`50/51/52 → 53`** 覆盖升级（重点核实 **`52`** 已登录态、连续两次离线重开及重连零重发），并在隔离原版 Hermes `v1.1.2` 与 `v1.1.1` 上完成双版本协议及自主长任务核验，按[真实任务验收模板](mobile-task-acceptance.md)记录额外交互次数与终态证据。
2. **本地签名、同发布签名升级与本地个人交付**：审查确认通过后，按[Android 构建说明](android.md)在干净目标提交准备本地签名环境（保持 `isMinifyEnabled = false`），运行 `./gradlew :app:assembleRelease` 与 `python -I -B scripts/release_assets.py --out build/release-assets`（`--out` 已在暂存目录完成校验后原子输出；仅在目录经转交或怀疑变动时再运行 `--verify`），完成同发布签名 `50/51/52 → 53` 升级校验后仅作本地个人交付；**禁止公开发布**。
3. **独立未覆盖项后续补验**：物理 ARM64 真机（Android 14/15/16 的硬件 GPU 模糊、全双工语音、Health Connect/SAF 与 Predictive Back）与 L08 外部三方服务（真实 FCM、Nous Portal/订阅、远端 GitHub `push`/PR、三方渠道）单独登记并按条件独立补测，不作为本地个人交付前置门禁。
4. **模块边界增量拆分**：构建 `53` 稳定后，按[模块边界蓝图](architecture/module-boundaries.md)分阶段推进 `MainActivity.kt` 与 `ParityWorkspaceRoutes.kt` 的低风险拆分。
