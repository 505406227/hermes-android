# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。
打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。
当前状态优先于旧计划与历史验收；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **公开版**：GitHub Releases `Latest` 为 **`v1.0.8-50`**；构建 `51`、`52` 为已撤回草稿（`52` 崩溃已于原 `418b32de`[同树 `0b69cfdd`] 修复）。
- **冻结个人 ARM64 包 `53`**：原始提交 **`c7a0971b`**（未改动），产物
  `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256
  `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`。
  签名授权**仅限 `53`**（禁公开发布、严禁重签/重发、暂无新签名授权）。
  试用仅限本机恢复聊天覆盖升级：请避免新填本地密钥，暂勿启用手机操控。
- **历史同树对照**：原包 53=`c7a0971b`（现主线同树 `428fd852`）、冷启动修复 `418b32de`（同树 `0b69cfdd`）、原 `756871f9`（同树 `4bec2bfe`）。
- **当前 `main`**：**`0bd32e77`**（`0bd32e7722df5bae44c1ce9b2a31bc6347e53ce6`）。
  作者/提交者署名校正已于 `5aba4d12`（`f777aace`）完成。
  [`app/build.gradle.kts`](../app/build.gradle.kts) 配置为 `minSdk = 34` / `targetSdk = 36`、
  `versionCode = 53`、`versionName = "1.1.2"`，发布构建有意保持 `isMinifyEnabled = false`。
  内置运行时对齐 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`）；
  原创部分采用 [MIT 许可证](../LICENSE)。
- **长期版本规则**：`versionName` 跟踪最高已验证上游（`1.1.2`）；
  同上游修复保持 `1.1.2` 并单调递增 `versionCode`，标签与文件名保留构建号，不改历史标签。
- **模块拆分规模**：`MainActivity.kt` **14,119** 行（已抽离 `ColdStartRestoreCoordinator.kt`，
  参数由 `37` 收敛至 `10`，并抽离 `SessionNavigationCoordinator.kt` 与共享
  `ChatStateColdStartAdapter`）；`ParityWorkspaceRoutes.kt` **1,714** 行。

### 自冻结包 `53` 以来的主要增量

- **Wave 8**：收件箱“直接回复”保稿与失败关闭；多 Bot 后台槽位隔离；极简模式接管横幅；
  生命周期感知一次性提醒与 `PhoneBridge` 四态租约结果；启动链坏键隔离与首启引导衔接。
- **Wave 9（Batch 1–3，`461afe9b` / `7a5aff00` / `0bd32e77`）**：
  后台接收「启动中 vs 运行中」诚实状态与平实结果文案；
  新增 39 条 ZH/EN/AR/JA 本地化 `AppStringKey`（含 `MobileLiveExecutionBanner`）；
  `PreferenceChanges` Float/Set 回滚与 `BotAvatarBook` 防护；
  `SessionNavigationCoordinator` 抽离、`ColdStartRestoreCoordinator` 收敛与 `ChatStateColdStartAdapter` 共享；
  清理死路径 `clearDraft`；
  仅限 `debug` 的六重门控回环 HTTPS 冷启动探针（测试迁入 `testDebug`，中性逐目标健康探测传输）；
  极简模式较长授权渐进披露（`更多授权选项` → `本会话允许` / `始终允许`，均需二次确认且切换/失权重置）；
  `AssistantTableView` 移除 `IntrinsicSize.Min`/`fillMaxHeight` 及 `AnalyticsAndPreviewClient` 用量在途去重。

### 分层验证覆盖（`0bd32e77`）

| 验证层 | 状态 | 关键证据与边界 |
| --- | --- | --- |
| 静态门禁 | 全绿 | `ui_copy_audit 5597/0`、`matrix_test 23/23 OK`、`matrix_facts 5095/0`；`test_lab.py 50/50 OK`（Win OpenSSL 3.5.6 与 Linux OpenSSL 3.0.13 核于 `7a5aff00`，`0bd32e77` 未改） |
| 专用主机 Gradle | 全绿 | `:app:ktlintCheck`（Main/Debug/Release/Test/TestDebug/AndroidTest 全 6 源集）、`:app:assembleDebug`、`:app:assembleDebugAndroidTest`、`:app:testDebugUnitTest` **`372` 套件 / `3,417` 项 / `0F/0E/0S`** |
| API 34 会话 1（L05） | 全绿 | `hav-a9b3c001`（`23.589s`）**`14/14 PASS`**：`StartupBadPrefRecoveryDeviceTest 6/6`、`ApprovalProgressiveDisclosureDeviceTest 5/5`、`ChatScrollFrameBreakdownDeviceTest 3/3`；前序 `461afe9b` 已验 `25/25 PASS`（含极简接管 `4/4`、定时收件箱 `3/3`、首启通知 `12/12`） |
| API 34 会话 2（合成探针） | 通过（非真实网关） | 与会话 1 并发执行 `hav-a9b3c002`：回环 HTTPS 模拟冷启动 `RC=0`（明细见下；与真实网关严格区分） |
| L06 / L07 隔离 Hermes | 历史部分通过 | `756871f9` W9 Phase B：`focus_app("Chrome", raise_window=true)` 通过，`USER_INTERACTION_HITS=0`、`CODE_4403_HITS=0`；因 `ProjectWelcome` 通知勾选未弹系统框致第 3 次审批超时，待新版本复跑 |
| L08 / L09 / 真实场景 | 未覆盖 | 真实网关冷启动、L08 外部服务（FCM、Nous Portal、三方渠道）、真实闹钟响铃、L09 ARM64 真机、原 `52` 已登录远端 HTTPS 升级 |
| L10 签名与资产 | 仅冻结包 `53` | `c7a0971b`：`V3` 单签、`178/178` 16 KiB 对齐、`zipalign` RC=0、`80` 锁定源文件通过 |

- **成对 `HermesScrollBreakdown`（`7a5aff00` → `0bd32e77`）**：
  样本 `buildRichHistory(64)`（64 条交替消息 / 32 轮问答）；因 `frames=16`，`p95 == max`：
  - `baseline_full_64`（`scrollDeltaPx=23130`）：`16/16` 超帧，
    `total p50/max 181.95/400.14 → 183.41/482.51 ms`，
    `commandIssue p95(=max) 20.16 → 11.55 ms`，`swapBuffers p95(=max) 31.42 → 41.89 ms`，
    `unknownDelay p50/max 160.03/358.50 → 161.50/441.33 ms`，`GC 1/17 → 1/21 ms`（`blocking 0`）。
  - `no_tables_64`（`scrollDeltaPx=23130`）：`16/16` 超帧，
    `total p50/max 58.66/166.79 → 66.83/144.48 ms`，
    `commandIssue p95(=max) 2.69 → 2.52 ms`，
    `unknownDelay p50/max 49.31/147.25 → 38.54/136.79 ms`。
  - `short_16_baseline`（`scrollDeltaPx=9228`）：`overDeadline 16/79 → 16/78`，
    `total p50/p95/max 33.42/81.84/407.43 → 28.28/101.01/433.44 ms`，
    `commandIssue p95 12.72 → 9.65 ms`，`GC 0`。
- **合成回环 HTTPS 冷启动探针（`hav-a9b3c002`，非真实网关）**：
  `cold-start --runs 2 --loopback-gateway` `RC=0`。
  Run 1：`am_start=3019ms`、`gateway_ready_ms=3665.12ms`、`composer_visible_ms=6230.92ms`；
  Run 2：`am_start=2741ms`、`gateway_ready_ms=3407.61ms`、`composer_visible_ms=5849.86ms`。
  `POST /api/auth/ws-ticket` 按预期返回 `405`；每轮 13 次请求，含
  `/api/analytics/usage ×3`（`30/7/90` 冷启动预取）与 `/api/cron/jobs ×2`（`404` 后约 `3.05s` 重试）。
  前序独立 `7a5aff00` 离线冷启动 `RC=0`、回环约 `2.8s`。

### 范围、证据与长期原则

- [全量任务书](desktop-feature-parity.md)划定范围，[覆盖矩阵](feature-coverage.md)是唯一进度台账，
  [审计索引](feature-audit/README.md)区分现行 `facts/` 与历史 `runs/`。
  仅按负责域查阅 `feature-coverage.md` 对应章节与 `docs/feature-audit/facts/<domain>.jsonl`（36 份）：
  - 对话与导航：`composer`、`navigation`、`routing`、`origins`、`targets`、`common-copy`、`common-menu`、
    `common-refresh`、`guidance`、`activation`、`prompt-library`、`workspace-widget`
  - 阅读、模型与消息：`reader`、`common-reader-actions`、`common-reader-export`、`common-reader-open`、
    `common-reader-receipts`、`common-reader-state`、`models`、`ongoing-and-bubbles`、
    `result-notifications`、`scheduled-tasks`
  - Agent、文件与代码：`agent-delivery`、`agent-exchange`、`files`、`git-writes`、`network-core`、
    `runtime`、`remaining-27-tasks`
  - 授权与设备能力：`approval-policy`、`grant-controls`、`phone-calendar`、`phone-reminders`、
    `device-contacts-location`、`device-health`、`device-storage`
- 规范：[产品哲学](product-philosophy.md)、[验收模板](mobile-task-acceptance.md)、
  [设计索引](design-system/README.md)、[移动界面](mobile-interface.md)、[兼容性](compatibility.md)、
  [模块边界](architecture/module-boundaries.md)、[技术演进](technology-inventory.md)。
- 长期红线：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. **收敛冷启动与轮询请求**：移除未被消费的聊天冷启动用量预取（`/api/analytics/usage`）；
   将单飞等待方的权限与代次语义对齐 `SharedReads`；在 `pollWorkspaceReads` 中对 `403/404/405` 增加退避；
   为回环 HTTPS 探针补充无敏感信息的查询参数与分段耗时日志。
2. **定位 64 条长历史 `unknownDelay` 主瓶颈**：拆测 `SelectionContainer`、`GPU_DURATION`、
   重组次数与持续滚动样本数，拿到实测依据后再决定后续优化方向。
3. **完成 W9 Phase B 复跑**：核对全新安装 `ProjectWelcome` 通知授权引导、补充单调时钟分段耗时并拉取最终评分。
4. **持续跟踪跨域缺口与签名纪律**：跟进真实网关冷启动、真实闹钟响铃、L08、L09 ARM64 真机
   与原 `52` 已登录远端 HTTPS 升级；严格遵守不重签、不重发 `1.1.2 (53)` 的签名边界。
