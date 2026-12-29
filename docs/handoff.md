# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。当前状态优先于旧计划和历史验收记录；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **最新已推送基线**：`main` 提交 **`6417ce9`**（**`versionCode = 53`、`versionName = "1.1.2"`**，对齐上游 Hermes Agent `v1.1.2` `d8778557d325` 与连接器 `2.0.4`；`minSdk = 34` / `targetSdk = 36`；公开项目原创部分为 [MIT 许可证](../LICENSE)）。
- **构建 52 之后已合入 `main` 的提交（`e25a6df..6417ce9`）**：
  - `e25a6df`：内置运行时升至 `1.1.2`（打包 `anthropic` 与连接器 `2.0.4`），保留用户配置并收口 CI 汇总门禁（`#1194`、`#1212`）。
  - `2455a18`（Wave-A / D5）：修复多日历歧义、提醒失败关闭与损坏授权隔离。
  - `117686b`（Wave-B D1/D3/D4、Wave-C D6/D6b）：修复认证取消与快捷回复白名单等边界。
  - `1f5f635`（Wave-D/E/F D7/D8/D9）：统一 `#1246` 受理前 RPC 分类并加固多端调用链。
  - `c7f61ee`（Wave-H / Wave-I）：中继多线程 WSGI（`#1204`）、`#1002` 文档许可同步与触控让步监控（`#1203`）。
  - `6417ce9`（Wave-G）：Health Connect 隐私边界、分组 IPC 与取消校验（`#1219`、`#1216`、`#1236`）。
- **工作区状态**：`C:\Dev\mo-app-android` 直接承载 `main` 并跟踪 `origin/main`；两个仅手动触发的实验测试文件（`L07RealLlmPhoneControlDeviceTest.kt`、`RealWorldLongTasksDeviceTest.kt`）保持未入库。主工作树下 `build/v47`（`c591d42`）仍须保护，未经用户确认禁止删除。

**最近一次完整分层验证快照（`v1.1.1-52`：`0aea245` / `3a7e038`；尚未对 `6417ce9` 重跑全套里程碑回归）**

1. **L01–L04 静态与单元门禁**：`scripts/ui_copy_audit.py --check` `4,694` 条 **`FLAGGED=0`**（`test_ui_copy_audit.py` `8/8`）；`:app:lintDebug` `Fatal=0, Error=0, DefaultLocale=0, Warning=238`；`:app:ktlintCheck` `0` 违规（只读 `app/ktlint-baseline.sha256` 零改动）；JVM 单测 **323 套件 / 2,748 项全通过**；Wave 1–3.5 四批独立冷盲审全 `GO (0C/0H/0M)`。
2. **L05 API 34 模拟器**：**18 / 18 独立套件、205 / 205 项全通过**，18 / 18 新界面截图 PIL 与人工核验通过（`BAD_COUNT=0`）。
3. **L06 / L07 隔离未打补丁原版 Hermes `v1.1.1`（`4f198968`）Round 3**：双端并发 `dual_client_v111_e2e.py` **7 / 7**（`logout_invalidates_phone_only: true`）；`L07RealLlmPhoneControlDeviceTest` **7 / 7**（`extra_user_interactions_requested=0`、`password_leaked=false`、`sensitive_toggled=false`；`l07_v4_03` 弹出确认卡按预期未自动落库）；`RealWorldLongTasksDeviceTest` **2 / 3**（`rw_long2` 拒付 PASS；`rw_long1` 已领券加购至 `¥279` 仅差最后分享点击、`rw_long3` 已跳转打开 Fossify Notes 新建弹窗，二者均 `errors=[]` 受 300s 云端模型预算所限）。
4. **诚实缺口与下一步（`6417ce9` / 构建 53）**：
   - **`6417ce9` 待补齐门禁**：尚无针对构建 53（`1.1.2`）的完整 API 34 回归、隔离 `v1.1.2` / `v1.1.1` 双版本 L06/L07 实测与正式签名发布三件套记录。
   - **长任务与后续工程**：`rw_long1` / `rw_long3` 完整 300s+ 收尾与 `l07_v4_03` 确认；构建 53 之后的模块边界增量拆分见[模块边界蓝图](architecture/module-boundaries.md)。
   - **尚未覆盖的更高层门禁**：L08 真实外部三方服务（FCM、支付、远端 GitHub、OAuth）；L09 物理 ARM64 真机（Android 14/15/16）；R8 混淆（`isMinifyEnabled = true`）与物理真机覆盖升级。

**范围、明细与架构速查**

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一逐项进度台账；[逐功能审计索引](feature-audit/README.md)区分现行 `facts/`（`5,095` 条）与历史 `runs/`（构建 `47` / `93` 条失败记录，不代表当前状态）。
- [兼容性与远端部署核对清单](compatibility.md)记录 `v1.1.2` 基线、旧服兼容与排查项；[模块边界蓝图](architecture/module-boundaries.md)记录构建 53 后 `MainActivity.kt` 与 `ParityWorkspaceRoutes.kt` 的增量拆分顺序。
- 关键源码：入口与 `SessionState` 在 `MainActivity.kt`；窄屏/宽屏壳在 `WorkspaceShell.kt` / `SplitWorkspaceLayout.kt`；哑光组件在 `designsystem/HermesComponents.kt`；连接在 `NativeGatewaySocket`；本机进程在 `gateway/GatewayService.kt` 与 `RuntimeWorker`；授权在 `MobileGrantPolicyEngine.evaluate`；网络与服务检测在 `NetworkEnvironment`、`ServiceChecks`。

### 恢复研发与统一工作树约束

- 主会话与执行代理须先读[核心产品哲学](product-philosophy.md)、[全量能力对齐任务书](desktop-feature-parity.md)与[覆盖矩阵](feature-coverage.md)；独立盲审按任务书第三章隔离。验收与规范见[真实任务验收模板](mobile-task-acceptance.md)、[设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md)与[技术演进清单](technology-inventory.md)。
- 主题只用 `HermesThemePackSpec`（无旧主题读取/迁移/回退）；保留其他用户数据与必要迁移。首启与关于页永久保留非官方身份、Nous Research 与 Hermes Agent 贡献者致谢、官方移动应用入口（用户主动打开）；关于页保留[六段第一人称项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。
- 联网核对远端时用 `git rev-parse HEAD origin/main` 和 `git ls-remote origin refs/heads/main`。最终统一前，整合负责人须审阅主工作树 `AGENTS.md` 的 `HERMES-ANDROID-HANDOFF-TRANSITION` 标记区并对照 `GEMINI.md` / `CLAUDE.md`，避免强切或整文件覆盖。

---

## 下游待验与正式构建

1. **构建 53（`6417ce9`）回归与 L07 / L09 真机验收**：完成 JVM / Lint / ktlint / API 34 与隔离原版 Hermes `v1.1.2`（及远端 `v1.1.1`）联调后，按[真实任务验收模板](mobile-task-acceptance.md)在 Android 14/15/16 ARM64 真机验证硬件 GPU 壁纸模糊、全双工语音、Health Connect/SAF 与 API 35/36 Predictive Back。
2. **L08 外部服务实测**：隔离测试账号核验真实 FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/`create-pr` 与三方消息渠道。
3. **L10 正式构建、升级与资产校验**：按 [Android 构建说明](android.md) 准备本地签名环境，单独验证 R8 混淆和覆盖升级。正式资产校验须在干净的目标提交上进行：设置 `ANDROID_HOME`，运行 `./gradlew :app:assembleRelease`，再用 `python -I -B scripts/release_assets.py --out build/release-assets` 生成新的资产目录。`--out` 在暂存目录内已完成完整 `verify()` 校验后再原子重命名为目标目录，因此常规本地产出无需立刻再跑一遍 `--verify`；**仅在资产目录经过转交、改动或怀疑被篡改/漂移时**，才运行 `python -I -B scripts/release_assets.py --verify build/release-assets` 重新回读 APK、源码包与校验和。可用 `--previous-sources` 复用上一正式版源码包，输入齐全后可用 `--offline`。本地校验不会发布。
