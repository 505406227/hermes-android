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
  - **高优先级阻断项（`#1287` / `#1288`）**：API 34 实测（`TouchYieldRealInteractionDeviceTest`）证实「人一碰就让手」存在真实缺陷（Agent 手势执行期内用户触碰 0/4 暂停且 Android 14 返回 `onCompleted()` 而非 `onCancelled()`、`150ms` `ACTION_OUTSIDE` 与 `550ms` 语义回声窗口导致紧随手势结束的用户触碰被吞噬、`addView` 期间系统日志出现 `wait for adding window timeout`）；已撤回构建 `53` 手机操控场景的个人可用结论，待独立分支诊断修复并复验前暂勿启用手机操控。
  - 跨应用多步长任务仍可能受云端模型延迟预算影响而中途停止；涉及日历写入、提交或支付等敏感步骤仍需严格按授权或确认卡边界拦截核对。
  - 真实外部三方服务（FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/PR、三方消息渠道）与 Android 14/15/16 ARM64 真机硬件行为（GPU 壁纸模糊、全双工语音、Health Connect、SAF、Predictive Back）为独立未覆盖项。
  - `MainActivity.kt` 与 `ParityWorkspaceRoutes.kt` 仍偏大，计划在后续迭代按[模块边界蓝图](architecture/module-boundaries.md)分阶段拆分。

### 分层验证覆盖（构建 53 当前口径）

| 验证层 | 当前状态与已核证据 | 说明 |
| --- | --- | --- |
| 文档审计与文案门禁 | 本机脚本通过（`c7a0971b`） | `matrix_test.py` `23/23` 通过；`matrix_facts.py` 格式校验通过（不代表覆盖率）；`ui_copy_audit.py --check` `5,323` 条 `FLAGGED=0`。 |
| JVM 单元测试与 ktlint | 已核（`c7a0971b`） | 远端构建机 JVM 单测 **`355` 套件 / `3,221` 项（`0F/0E/0S`，`173.22s`）**、`ktlint 1.5.0` exit `0`。 |
| GitHub Actions CI | 已核（`c7a0971b`，run `52579056908`） | `5/5` 活动任务全绿（含 ARM64 APK 构建、16 KiB ELF、Lint Debug）。 |
| API 34 模拟器（L05） | 自动化 `180/183` + 同签升级已核；触控让手发现缺陷 | 14 套全绿 `151/151`，另 3 处过时/滚动测试断言待独立线对齐（独立新测试源复验 `5/5` 通过）；**`TouchYieldRealInteractionDeviceTest` 发现 `#1287` 真实缺陷（手机操控阻断中）**。同调试签 `52→53` 证本机错误记录与草稿保留（`orig52` 密码框转储暴露问题已列入 53 后加固）。 |
| 隔离原版 Hermes 联调（L06 / L07） | `v1.1.2` 双端已核（`c7a0971b`） | 原版 `v1.1.2` + connector `2.0.4` + `Ollama deepseek-v4.1-flash:1214` 双端 E2E 通过（`11.09s`）；`demo_lab_v112` `8/8 OK`；`L07RealLlmPhoneControlDeviceTest` 与 W9 实录仍待补验。 |
| 外部三方服务（L08） | 独立未覆盖 | 真实 FCM、Nous Portal/订阅、远端 GitHub `push`/PR 与三方消息渠道待隔离账号实测。 |
| 物理 ARM64 真机（L09） | 独立未覆盖 | x86_64 模拟器 `ndk_translation` 无法执行 `EM_AARCH64` 的 `libtalloc.so`；已登录远端 HTTPS 升级与物理真机能力仍单独登记未覆盖。 |
| 本地签名、升级与资产校验（L10） | **构建 `53` 已完成并获 Astra `#1288` 核收** | `c7a0971b` 干净构建本机个人 ARM64 包（`build/release-assets-53/`，V3 单签证书与 `52` 一致，`178/178` 16 KiB，`zipalign` RC=0，`80` 锁定源文件校验通过）；同发布签名原地覆盖 `52→53`（2×离线 `COLD`）、`50→53`（离线 `COLD`）、`51→53`（离线 `COLD`）均证安装/配置保留与零自动外发。仅本机个人保留，禁止公开发布，暂无后续提交签名授权。 |

> 历史构建 `52`（已撤回草稿）的旧快照记录保留在[覆盖矩阵](feature-coverage.md)与[项目沿革](project-history.md)，仅供追溯，不代表当前构建 `53` 的验收结论。

### 个人日常受限试用评估

- **定位**：评估构建 `53` 是否可进入本地个人日常受限交付与试用；不等同于公开发布 `Latest`，也不将物理 ARM64 真机或 L08 设为前置阻塞。
- **当前状态（`#1288` 核收口径）**：
  - **聊天恢复覆盖包**：**已通过本地签名、资产校验及同发布签名 `50/51/52 → 53` 覆盖升级核收**（`build/release-assets-53/`，仅限本机个人恢复聊天的覆盖升级；正式签名仅证三版安装/配置保留与模拟器离线启动，调试签名证本机错误记录与草稿保留，不得写成已登录远端或真机完整通过；禁止公开发布）。
  - **手机操控功能**：**阻断（暂勿启用）**。`#1287` 已证实触碰让手缺陷，待独立分支定位、修复并完成独立复验（含异源输入对照）前，撤回对该场景的个人可用结论。
  - **后续并行线（基于 `c7a0971b` 之后推进，暂无后续签名授权）**：`#1270`/`#1287` 触碰让手诊断与修复、`#1284` 本机日历独立授权与打包注册、`#1281` 首启通知允许分支、`#1276` 文案/大字号/密码框脱敏与无障碍加固、Stream C 过时测试断言对齐及本批文档整合。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一逐项进度台账；[逐功能审计索引](feature-audit/README.md)提供按需查询入口，并区分现行 `facts/` 与历史基线 `runs/`。
- [兼容性与远端部署核对清单](compatibility.md)记录 `v1.1.2` 基线、旧服兼容与排查项；[模块边界蓝图](architecture/module-boundaries.md)记录构建 `53` 稳定后的增量拆分顺序。
- 关键源码：入口与 `SessionState` 在 `MainActivity.kt`；窄屏/宽屏壳在 `WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`；哑光组件在 `designsystem/HermesComponents.kt`；连接在 `NativeGatewaySocket`；本机进程在 `gateway/GatewayService.kt` 与 `RuntimeWorker`；授权在 `MobileGrantPolicyEngine.evaluate`；网络与服务检测在 `NetworkEnvironment`、`ServiceChecks`。
- 主会话与执行代理须先读[核心产品哲学](product-philosophy.md)、[全量能力对齐任务书](desktop-feature-parity.md)与[覆盖矩阵](feature-coverage.md)；独立盲审按任务书第三章隔离。验收与规范见[真实任务验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md)与[技术演进清单](technology-inventory.md)。
- 授权绑定用户、设备、Bot、能力、操作类型、数据范围和有效期；范围内自动执行无需逐次确认，缺权、越界、用户指定确认、系统强制或存在实质性歧义时才请求额外操作，撤权立即生效。
- 主题只用 `HermesThemePackSpec`（无旧主题读取/迁移/回退）；保留其他用户数据与必要迁移。首启与关于页永久保留非官方身份、Nous Research 与 Hermes Agent 贡献者致谢及官方移动应用入口；关于页保留[六段第一人称项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

---

## 下一步

1. **优先修复并独立复验 `#1287` 触碰让手阻断项**：基于 `2c882a1a` Probe A2+B 诊断结果，在独立分支修复手势执行期让手失效、手势后压制盲区及 `addView` 系统超时；按 `#1289` 正式回归口径完成断言（用户操作落下、后续动作被拦、纯 Agent 不自停、暂停与撤窗分开测、异源输入对照）。
2. **合入已过审 53 后分支并远端验证**：按序整合 `Phase4-Docs-1231`、Track 4（`#1276` 体验与密码框脱敏/无障碍加固）+ Stream C（过时测试断言对齐）、Track 3（`#1281` 首启通知允许分支）与 Track 2（`#1284` 本机日历独立授权与打包注册，含双 ABI 运行时重建与 `ruamel.yaml` 全量 `test_boot.py`）。
3. **独立未覆盖项后续补验**：物理 ARM64 真机（Android 14/15/16 的硬件 GPU 模糊、全双工语音、Health Connect/SAF 与 Predictive Back）、已登录远端 HTTPS 升级与 L08 外部三方服务单独登记并按条件独立补测。
4. **后续签名与模块边界增量拆分**：在获得新的明确签名授权前不对任何后续提交执行正式签名；并按[模块边界蓝图](architecture/module-boundaries.md)分阶段推进 `MainActivity.kt` 与 `ParityWorkspaceRoutes.kt` 的低风险拆分。
