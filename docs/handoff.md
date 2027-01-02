# Hermes Android 开发交接

[协作约定](../AGENTS.md#隔离盲审与只读接手) · [项目沿革](project-history.md) · [产品原则](product-philosophy.md) · [覆盖矩阵与任务书](feature-coverage.md)

## 正式工作区与整合基线

### 当前状态

<!-- AUTO_HANDOFF_BASELINE_START -->
**自动基线（取自 Git 对象 `0461b7dc`）：`1.1.2`（`versionCode=54`，`minSdk=34`，`targetSdk=36`，内置 Hermes `v1.1.2` / 连接器 `2.0.4`）。** 以下由 `scripts/feature_audit/handoff_baseline.py` 确定性生成，勿手工改写；非同提交完整 SHA 的报告不得互相复用。

| 层次 / 来源 | 当前目标核验结果 |
| --- | --- |
| JVM 单元测试 | 通过：459 套 / 4,568 项，失败 0、错误 0、跳过 0（`0461b7dc` / remote-api34-kvm-host） |
| Lint 静态检查 | 通过：0 错、373 警告、30 提示（`0461b7dc` / remote-api34-kvm-host） |
| Android 14 (API 34) 模拟器 | `hav-0461b7dc`（Android 14 (API 34) / `0461b7dc`）6 类 43/43 通过，160.067s |
| GitHub Actions CI | [Android 14+ CI `0461b7dc` run 53299983070](https://github.com/505406227/hermes-android/actions/runs/53299983070)：`completed / success` |
| `feature-audit` 静态事实（格式检查） | 150 任务 / 5,095 条事实 / 缺字段 0 / 缺口备注 460 / 孤立记录 0（不推断运行覆盖） |
| `feature-audit` 执行记录（严格按 64 位源码指纹） | 待验：当前源码指纹 `72c2afa26d1a` 无匹配执行记录（0 条）；历史留存 2,165 条（1,068 唯一动作 / 4,873 关联，含无指纹 1 条：pass 2,063 / fail 93 / untested 5 / na 4（可用性：available 3, partial 18）） |
<!-- AUTO_HANDOFF_BASELINE_END -->

**手工决策、当前阻断与发布边界（脚本不覆盖此区；版本、依赖与自动报告仅由上方生成）：**

- **发布与包边界**：主工作树 `mo-app-android` 的 `main` 跟踪公开仓库 `origin/main`；公开 Latest 为 `v1.0.8-50`，`51`/`52` 已撤回为草稿，后续版本按[发布流程](../CONTRIBUTING.md#发布新版本)处理。构建 `53`（原 `c7a0971b` / 同树 `428fd852`，SHA-256 `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`）为仅限本机恢复聊天的个人 ARM64 包，未公开发布，当次签名授权只覆盖 `53`。保留两份未入库的设备测试草稿。
- **非自动采集的关键实测指向**：
  - `47b184e3`（v2 回执落地前记录，不予事后补盖）：独立构建机 `412` 套 / `4,062` 项 JVM、`Lint 0/257/30`、API 34 模拟器 `a9b16f0a` `65/65` 通过。
  - `52→54` 样本 A 有索引（`orig52 3b1e039d` → `47b184e3`）：原 52 离线复现 `BotProfileProblem`；54 离线冷开零崩溃，恢复 `cached-loopback-reply` 及精确 317 字四行草稿，**离线切至 Settings 再返回仍完整保留**，二次冷开零崩溃，双 Bot 原生 WS 重连零自动重发。
  - 真实调试包 ↔ 原版 `v1.1.2` 连接器 `2.0.4`（`cc2c7036`）：参数越界与不支持动作仅发 1 次 `device.authorize`（`4403`/`invalid_or_unavailable`）、零 `declined` 误报，关总开关即撤路由；冲突日程首轮单次检查（0 次额外交互、`26.1s`、创建后回读，裁片见 `docs/media/calendar-conflict.mp4`）。
  - Wave 18–20：`c4f8b50a`（后台审批提醒在气泡/重建间保留）、`10a08949`（前台 `Restricted`/`Unavailable` 聚焦拒绝分类）、`0461b7dc`（`PromptNoticeQueue` 首帧保真与真实跨进程 `image.attach_bytes` 丢回执测试 `1/1 + 1/1`，并入上方 `0461b7dc` 自动基线：JVM `4,568/4,568`、Lint `0/373/30`、核心 6 类 `43/43`、CI `53299983070` 全绿，ARM64 Debug APK `325,806,471` B / `178` ELF 全 `16 KiB+` 对齐）。
  - Wave 21（`e55fdea5`，随 `a18fb6f4` / `895a604d` 合入 `main`，公开 CI `53308115483` 全绿）：递归 `Root*.kt` 门禁（live Kotlin PSI，`39` 文件 / `18,997` 行 / `107` `@Composable` / `0` 违规，`test_check_root_size.py` `27/27`）与 API 34 三阶段 6 场景 + `InstallationTest` 工作流整合（`ci_run_api34_acceptance.py` / `ci_verify_api34_acceptance.py`）；独立构建回执 `e55fdea5-wave21.json`（JVM `460` 套 / `4,576/4,576`、Lint `0/373/29`、`ktlintCheck` + baseline 通过）、Part A API 34 KVM `45/45`（含 `RootSaveableIsolationDeviceTest 2/2`）、Part B 同源 `53 -> 54` 覆盖升级三阶段验收 `9/9`（`28.02s`，`0/0/0`）。
  - Wave 22（`2ac16273`，合入本地 Agent 环境首批三线：`R1` `993e7cc3`、`R2 Slice 1` `1fe917a8`、`R3` `98105af9`；公开 CI `53316314901` `completed / success`）：
    - **R1 内置 PRoot 加固（`993e7cc3`）**：APK 构建期不可变清单 `assets/runtime-manifest.sha256`（`15,967` 条目，`verify_abi.py` 强制校验）、先暂存解压校验再原子切换与 `#1959` 重入恢复（不先删旧版、不执行未验副本）、`cacheDir/gt` -> `:/tmp` 绑定挂载、单遍 `walkFileTree` + 缓存清单 + hex 查表；回执 `993e7cc3-r1.json`（`461` 套 / `4,591/4,591`、Lint `0/374/29`、ktlint 通过）、API 34 KVM `RuntimeProotHardeningDeviceTest 1/1` + `EmbeddedGatewayDeviceTest 3/3`（`88.564s`）。
    - **R2 Slice 1 独立 Runtime 双 UID 首轮（`1fe917a8`）**：`-PenableStandaloneRuntime=true` 条件启用 `:runtime-contract` + `:runtime`（无 `sharedUserId`、签名权限 + 互验钉扎 + 持久化撤销/代次 + `connect()/close()` 竞态修复，默认单包零影响：`14s` 单包回归通过）；API 34 KVM 实证独立 Linux UID（`10193 != 10192`），`StandaloneRuntimeDualUidDeviceTest 4/4`（`0.258s`）。
    - **R3 伴生 Termux 接入（`98105af9`）**：不放宽全局 `DashboardServerStore` 回环明文拒绝；`deviceId`/`targetOrigin` 授权绑定、独立作用域原生认证与 `DashboardSessions` 连接/断开（不关用户自管服务）、去单例隔离探测、代次守卫、`10` 语 `41` 键 UI；回执 `98105af9-r3.json`（`462` 套 / `4,589/4,589`、Lint `0/373/29`、ktlint + live-PSI `39/19,013/107/0/0/0` 通过；`LocalAgentEnvironmentAndTermuxPolicyTest 4/4`、`TermuxCompanionIntegrationTest 9/9`）。
    - **联合回执（`2ac16273-wave22.json`）**：默认单包 `463` 套 / `4,604/4,604`、Lint `0/374/29`；opt-in `162` 任务 `2m53s`；API 34 KVM `8/8`（`87.7s`）。
  - Wave 23（`R2 Slice 2` `11ce2f08`，按 `#1961` 流水并行调度并闭环 `#1962` 源集隔离阻断）：
    - **源集隔离（`#1962`）**：`LoopbackNativeGatewayHost.kt` 移出 `runtime/src/main` 至 `runtime/src/syntheticFixture/kotlin`（仅当同时显式传 `-PenableStandaloneRuntime=true -PenableStandaloneRuntimeSyntheticFixture=true` 时接入 `debug` 源集且再受 `BuildConfig.DEBUG` 守卫）；`release`（`src/release/kotlin`）与默认 `debug`（`src/debugDisabled/kotlin`）统一 fail-closed 返回 `null`（`gateway_engine_unconfigured`）。`CR-R2-SLICE2-RELEASE` 复审 `GO (0B/0H/0M/2L)`；无签名 `runtime-release-unsigned.apk`（`2,413,266` B，即便带 fixture 开关）与默认 `runtime-debug.apk`（`2,908,349` B）DEX/字节码扫描均 `0` 合成命中且 `create()` 返回 `aconst_null; areturn`。
    - **双 UID 合成对端证据边界**：`StandaloneRuntimeDualUidDeviceTest` `7/7`（`1.644s`，`RT_UID=appId=10192 != APP_UID=appId=10193`，复用生产 `PhoneGatewayBinding`/`PhoneAccess`/`Api`/`NativeGateway`，覆盖 `TX_REVOKE_GRANT` 活 WS 断连 + HTTP `401` 与 `TX_STOP` 在途回合取消/禁续做）**仅记 IPC / 撤权 / 停止证据，不代表 `:runtime` 内已接入真实 Hermes 引擎**。
    - **首轮流水调度实测（`#1961`）**：Stage A（受影响范围 + 冻结 3 包 SHA-256，`68s`）→ Stage B（冻结包 KVM 双 UID，`39s`）与 Stage C（release/默认排除 + 单包冒烟，`46s`）并行重叠 `39s`；规则已同步至 `AGENTS.md`；公开 CI `53319920644`（`fc4d6ac3`）`completed / success`（`15:48:13Z`–`16:08:15Z`）。
  - Wave 24（合入 `W24-UX11`、`W24-DEBT`、`W24-TERMUX-RC` 与 `R2 Slice 3` 真实引擎，按 `#1961` / `#1967` 流水并行调度闭环；`ba856555` 公开 CI `53329440814` `completed / success` `17:07:06Z`–`17:24:50Z`）：
    - **W24-UX11（`CR-W24-UX11 GO 0B/0H/0M/4L`）**：`process_text_ask_hermes` 10 语本地化、`WorkspaceWidgetProvider` 监听 `ACTION_LOCALE_CHANGED`、`Api.kt` 接入 `AppLocaleManager.acceptLanguageHeader()`（保留显式 `Accept-Language`）；`Ux11RuntimeLocaleTest` 与 `Ux11RuntimeLocaleDeviceTest 4/4` 通过；真机跨语界面、RTL 镜像与读屏实显仍待验。
    - **W24-DEBT（`CR-W24-DEBT2 GO 0B/0H/0M/1L`）**：`SessionBubbleHost` 通过 `RedactedText` 与单遍前缀无关标记解除脱敏字面量耦合；`DeliveryEvidence`/`ReturnedDrafts` 细分 `UpdateFailed` 观测；补齐 `CR19R [L]#3` `classifyInactiveWindowRejection`（粘性 `Restricted`）与 `CR20R [L]#2` `NativeTurnStreamDirectTest`。
    - **W24-TERMUX-RC（`#1967` P1-1 闭环，`CR-W24-TERMUX-RC2 GO 0B/0H/0M/2L`）**：新增默认关闭的显式 opt-in `RUN_COMMAND` 启动管理（仅保留 `START_GATEWAY` 与 `CHECK_STATUS`，彻底移除无法校验端口/归属的全局 `STOP_GATEWAY`）；本地断开/停用绝不触发 `RUN_COMMAND` 或停机；10 语文案明确仅已派发后台执行、连通性需另验；`ui_copy_audit.py --check` `24853 / FLAGGED=0`、定向 `4` 类 `28/28` 与 API 34 KVM `TermuxRunCommandDeviceTest 3/3`（`0.031s`）通过；真实已装 Termux 应用与 `allow-external-apps=true` 仍未验。
    - **W24-R2S3（`#1967` P1-2 与 `TX_STOP` 代次闭环，`CR-W24-R2S3-3R GO 0B/0H/0M/5L`）**：抽出纯 JVM `:runtime-engine`，在独立 UID `:runtime` 内接入真实 PRoot + Hermes `v1.1.2`（`ProotRuntimeGatewayBackend` 前置帧级 RFC 6455 `LoopbackTicketGatekeeper`，`ProviderVault`/`ModelRelay`/工具宿主仍留 `:app`）；`runtime/build.gradle.kts` 排除未使用的 `PhoneShell`/`WebRTC` 声明文件（`:app` 完整保留）。`TX_REVOKE_GRANT` 先立即切断被撤权客户端再通过原生 `prompt.cancel`/`session.interrupt`/`session.resume(omit_messages=true)` 真正停止 A 的在途回合（`3s` 共享预算、随机 RPC id 前缀），授权 B 的 WS 保持在线并在同一 Hermes 实例完成真实回合；`TX_STOP` 通过 `advanceMinGenerationAbove` 严格越过所有已授权代次。无签名 release `E1`/`E2` 扫描均 `0` 合成/`WebRTC`/`PhoneShell` 命中（含 `assets/notices/`）；默认单包冒烟 `3` 类 `23/23`、API 34 KVM `StandaloneRuntimeRealEngineDeviceTest 2/2`（`40.82s`，`RT_UID=appId=10192 != APP_UID=appId=10193`，清理 `0/0/0`）通过；**生产用户显式 opt-in 入口（`R2 Slice 4`）已于 Wave 25 闭环合入**。
  - Wave 25（合入 `W25-POLISH`、`R2 Slice 4` 用户显式 opt-in 入口与 `#1970` 独审三项闭环，按 `#1961` / `#1969` / `#1970` 流水并行调度闭环；`c304e0f9` 公开 CI `53336380430` `completed / success`，`18:04:44Z`–`18:25:52Z`，`21m08s`）：
    - **W25-POLISH（`ab978c74`，`CR-W25-POLISH GO 0B/0H/0M/2L`）**：`CompanionTermuxEntrySheet` 中 `Dispatched` 提示条视觉色调由 `Success` 改为 `Neutral`（`TermuxRunCommandLauncherTest` `6/6` 通过）；`LoopbackTicketGatekeeper` 修复 `readWsFrameHeader` 终止与 EOF 区分，并让 `extractAdmissionIds` 覆盖 `prompts` 与 `snapshot.prompts`。
    - **W25-R2S4 与 `#1970` 独审三项闭环（`9c364d8f` + `f30b8ec1` + `56ddf189` + `55d5f0a2`，`CR-W25-R2S4R GO 0B/0H/0M/3L`、`CR-W25-1970R GO 0B/0H/0M/1L`）**：通过 `-PenableStandaloneRuntime=true` 条件接入默认关闭的用户显式 opt-in 双 UID 独立运行时入口（复用 `ProviderVault`/`ModelRelay`/`PhoneAccess`/`Api`/`NativeGateway`/`DashboardSessions.enterPhone`），默认单包走 `standaloneRuntimeDisabled` 源集，零 `:runtime-contract` 耦合且无独立入口 UI（`S1` `3` 类 `22/22` 通过）。
      - **`#1970` ① 竞态与定向清理**：`StandaloneRuntimeEntrySheet` 启动前捕获 `account`/`currentAccountGeneration()`/`currentOptInGeneration()`；停用再重开拒收旧结果（`REASON_STALE_SESSION`）；`DashboardSessions.enterPhone` 全程核验代次与授权并无条件收起 `phoneSheet`；失败/切换仅调 `stopSessionForAccess`（他会话活跃或停机中不发 `TX_STOP`）。
      - **`#1970` ② 持久化身份空间**：`StandaloneRuntimeService` 持久化 `KEY_HOME_SALT`（含损坏/脏写 fail-closed 锁存）并按签名摘要与 `(userId, deviceId, botScope)` 确定性派生 `gatewayHome`，`ProotRuntimeGatewayBackend`/`ProotGatewayRunner` 严格校验并挂载 `hermes-home-<home>`（默认嵌入式 `hermes-home` 不变）。
      - **`#1970` ③ 未连接发现、跨进程直读与直白文案**：未连接登录页（`MainActivity.Login`，`Root` 维持 `283/283`）与本机服务配置页（`local-save-open-standalone`，仅保存不启动嵌入式 `:hermes`）均可发现并配置 API Key；`readProvidersFresh` 只读解析 `shared_prefs/gateway.xml`（`ProviderVault.readReadOnly`，不触缓存、不建随机 `home`）；10 语主文案改为「独立存储，已有聊天和资料保留在原处」，UID/relay 移至技术说明（`ui_copy_audit.py --check` `25153 / FLAGGED=0`）。
      - **验证**：`55d5f0a2` Stage 1（`3m05s`）`:runtime-engine` `4/4`、`:runtime-contract` `11/11`、`:app` 定向 `6` 类 `47/47`（含 `StandaloneRuntimeSessionHostTest` `6/6`、`PhoneReminderLoginTest` `9/9`）、`ktlintCheck` + baseline 全过；Stage 2 并行重叠 `47s`：API 34 KVM 冻结包双 UID `StandaloneRuntimeProductionEntryDeviceTest`（含同身份重启 `homeA2 == homeA1` 与草稿保留、异身份 `homeB != homeA1` 隔离）+ `StandaloneRuntimeRealEngineDeviceTest` `3/3`（`99.903s`，`RT_UID=10192 != APP_UID=10193`，清理 `0/0/0`），无签名 `:runtime:assembleRelease`（`S2`，`101,756,798` B）零合成/WebRTC/PhoneShell 命中（含 `assets/notices/`）、含 `ProotRuntimeGatewayBackend` 与 3 运行时资产 + 4 `.so` 库。
    - **`#1969` 覆盖矩阵去易变计数**：移除 `docs/feature-coverage.md` 第 274 行摘要中的易变 `2,063` 键总数及 `UX11` 硬编码总数，改为指向 `scripts/ui_copy_audit.py --check` 动态核验（不改动上方自动基线区独立的 `2,063` 条历史 `pass` 事实）。
  - Wave 26（合入 `#1972`/`#1973` `:runtime` 强杀恢复与设备身份隔离测试、`AC05`、`WB02`、`PH08`/`PH09` 及覆盖矩阵 18 行核销，按 `#1961` / `#1967` / `#1973` 流水并行验证）：
    - **W26-RT-CRASH & `#1973`（`d2826f1a` → `cb8bff77`，`CR-W26-RT GO 0B/0H/0M/1L`、`CR-W26-1973 GO 0B/0H/0M/4L`）**：修复 `CR-W25-1970R 1L`（`StandalonePhoneBinding.stopBridgeBlocking` 捕获 `JSONException`、`stopSessionForAccess` 排队执行前复核 `activeSession == null && inFlightStopCount == 0`）。`StandaloneRuntimeProductionEntryDeviceTest` 新增仅强杀 `:runtime` OS 进程（`am force-stop`，`:app` 保持存活，**不宣称模拟主 `:app` 进程死亡**）的端到端断言：用生产 `ComposerDraftStore` + `localSessionSlot("default", sessionIdA, false)` 同步落盘未发草稿并在新 PID（`rtPid2 != rtPid1`）重启后经同进程 `SharedPreferencesImpl` 回读草稿与历史、`gatewayHome` 不变、在途回合中止且零自动续做/零自动重拉，并与**另一设备身份**（`deviceIdB`，用户仍为 `standalone-local`，**不宣称真实换账号**）严格隔离。
    - **W26-AC05（`710de28a`，`CR-W26-ACR GO 0B/0H/0M/2L`）**：`GatewayConnectionScreen`/`ParityGatewayRouting` 接入 `getOAuthStatus`、`completeOAuth`（回调 URL 遮罩、禁复制/剪切及 `aac4b99a` 补 `.trim()` 前 ISO 控制字符拦截）、`getSshTunnelStatus` 与 `disconnectSshTunnel`，明确本地直连与 SSH 隧道连接状态。
    - **W26-WB02（`7d6b29cc`，`CR-W26-WBR2 GO 0B/0H/0M/0L`）**：`MessageBrowser`、`WorkspaceFilesRoute`（机内 `openLocalProject` 含根目录内符号链接拦截与取消安全卸载，远端 `openInlineHtml`）与 `ParityCommandPaletteSync`（`LocalWebPreviewHost`）接入多标签 `WebPreviewWorkspaceDialog`，移交批注时退出批注模式并隐藏面板（`ParityRouteOverlayHost` 尚未挂载 `LocalWebDraft`）。
    - **W26-PH08-PH09（`5b99d50a`，`CR-W26-PHR2 GO 0B/0H/0M/1L`）**：`PhonePermissions` 对 `FILES` 撤权/拒绝/过期/收窄执行两遍 `collectAndFenceRevocation` 立即关闭待处理提示并取消全部活动租约（含 `ONCE` 与空根目录 fail-closed），`MobileExecutionCoordinator` 改为 `finally` 通知；`PhoneFolder.resolveEffectiveFilesBridgeScope` 显式区分 `SPECIFIC_FOLDERS` 与 `ALL_FILES`（按系统 `MANAGE_EXTERNAL_STORAGE` fail-closed，含 `storedAllFilesFallback` 来源与编辑守卫）；`aac4b99a` 同步修复 `beginAccess` 使用 `safeFolderRootUri`。
    - **覆盖矩阵核销**：[覆盖矩阵](feature-coverage.md) 完成 18 行核销（`AC05`/`WB02`/`PH08`/`PH09` 与 14 行现码已闭环旧断点转 `条件`，`L-05` 同步更新）；未保留断点仅剩 `VO02`、`OS05`、`DV01`（另有 5 行受保留）。
    - **验证明细**：`5b09690b` Stage 1（`18:35:36Z`–`18:36:44Z`，`1m08s`）`:runtime-engine` `4/4`、`:runtime-contract` `11/11`、`:app` 定向 `11` 类 `103/103`、`ktlintCheck` + baseline 全过、`AUDIT_RT_DEBUG=PASS`；Stage 2 并行重叠 `24s`（`18:37:06Z`–`18:37:30Z`）：`S1` 默认单包 `6` 类 `57/57`、`S2` 无签名 release `101,756,798` B `AUDIT_S2=PASS`、`StandaloneRuntimeRealEngineDeviceTest` `2/2`；`cb8bff77` 受影响范围 Stage 1（`18:44:57Z`–`18:45:18Z`，`20s`）及 API 34 KVM `StandaloneRuntimeProductionEntryDeviceTest` `2/2`（`18:46:08Z`–`18:48:32Z`，`114.685s`，`RT_UID=10192 != APP_UID=10193`，清理 `0/0/0`）。

### 已知问题与长期红线

- **已核查非缺陷项（`#1927`）**：`SessionBubbleHost` 与 `touchYield.isPaused` 共用主线程写入源（无障碍重连需手动重开气泡属体验项）；非周提醒 `MobileReminders:947/986` 经 `deliveryAccess` 复核令牌与权限，未见绕过。
- **W9 与暂停态**：`9f328788` 完整 208 字悬浮气泡实录在 `149.1s` 命中 `Click → 226ms → 垂直 Scroll 4096` 暂停，保持真人接管优先（工具不可恢复）。
- **其他阻断/欠账**：Chrome 地址栏误停、WebView 113 滚动滞后、敏感词误拦、搜索浮层 `no_window`；`CR23` 非阻断项（`M1` 立即调用 lambda / `runCatching` 与 `L1`–`L5`）；`DISC-08` 官方连接器 `2.0.4` 缺日历修改/删除/提醒/重复与节假日跳过；`UX11` 真机跨语界面、RTL 镜像与读屏实显仍待独验（静态资源与运行期三项接线已合入，详见 [覆盖矩阵 `UX11`](feature-coverage.md)）。
- **未验范围**：真实网关冷开、已登录公网远端历史 `52` 升级（区别于 CI 同源 `(N-1)→N` 演练）、FCM、支付与第三方渠道、Cron/系统闹钟触发、Android 15/16 预测性返回与前台服务时限、交互性能、外部服务、ARM64 真机升级、厂商触控与功耗。
- **红线**：作用域授权撤权即停；主题仅用 `HermesThemePackSpec`；保留非官方声明、Nous Research 致谢、官方入口、[项目缘起](design-system/plain-language.md#项目缘起)、许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. `PH10` 已在 API 34 KVM 独立跨进程/跨 UID 合成编辑器（纯 Java `LaunchReadinessSyntheticTargetActivity`）通过真实无障碍服务 `ACTION_SET_TEXT`、`Private`/`TooLong` 拒填及 `beginInput` 前与同步异步撤权 `4/4`（`hav-0fceced7` `30/30`）；待在真机补验第三方 WebView/定制输入法怪癖、锁屏与读屏发现，通过前不在系统无障碍说明中宣称可用。
2. 追踪 Wave 21 合入 `main` 后的公开 CI 结果；递归 `Root*.kt` 门禁（实测 `39` 个 `Root*.kt` / `18,997` 行 / `107` `@Composable` / `0` 记忆化可变状态；`MainActivity.kt` `Root` 保持达标）与 API 34 6 场景 + `InstallationTest` 工作流已合入，后续按候选冻结流程手动触发正式 `workflow_dispatch`（非冻结候选不触发、不签名不发布）。
3. 推进本地 Agent 环境（`#1951`/`#1952`/`#1956`/`#1958`/`#1959`）：
   - **R4（已合入文档）**：AVF 实验评估 `H-TECH-05`（`经证实的平台或上游限制`）已写入 [覆盖矩阵](feature-coverage.md) 与 [跨栈能力](technology-capabilities.md)；不阻塞发版，标准构建维持 `:hermes` + PRoot，不宣称 AVF 隔离。
   - **R1（已验证合入）**：构建期不可变清单、暂存校验后原子切换、重入恢复、`:/tmp` 与 `/etc/hosts` 分离已在 `993e7cc3` 闭环并通过 API 34 KVM（仍按同 UID 便利模式说明，不宣称 OS 权限隔离）。
   - **R2（Slice 1–4 已验证合入）**：Slice 1（`1fe917a8`）完成真双 UID 契约；Slice 2（`11ce2f08`）完成合成夹具源集隔离；Slice 3（`R2-SLICE3` + `#1967` P1-2）已通过纯 JVM `:runtime-engine` 在独立 UID `:runtime` 内跑通真实 PRoot + Hermes `v1.1.2`、帧级撤权停在途回合（不中断 B）、`TX_STOP` 越过全部已授权代次及 release 零泄漏审计；Slice 4（`9c364d8f`）已接入默认关闭的用户显式 opt-in 独立进程入口（双 UID 独立空间、不自动迁移个人资料，默认单包零 `:runtime-contract` 耦合，`StandaloneRuntimeProductionEntryDeviceTest` + `StandaloneRuntimeRealEngineDeviceTest` `3/3` 通过）。
   - **R3（已验证合入，真机自管 Termux 待验）**：`98105af9` 与 `W24-TERMUX-RC`（`#1967` P1-1 移除全局 `STOP_GATEWAY`）已接入独立作用域原生认证、不关服务的断开/停用路径及默认关闭的显式确认启动/状态检查（仅报已派发，连通另验）；真实自管 Termux 应用（含 `allow-external-apps=true`）实机联测仍未验证。
4. 补验 `UX11` 真机显示边界（`ProcessTextActivity` 本地化、`WorkspaceWidgetProvider` `ACTION_LOCALE_CHANGED` 与 `acceptLanguageHeader` 生产请求接线已合入，详见 [覆盖矩阵 `UX11`](feature-coverage.md)）：跨语界面与系统无障碍实显、全应用 RTL 镜像视觉与真机阿语复数实显。
5. 收口剩余代码、协议与发布边界：`VO02`/`OS05`/`DV01` 三个未保留断点、`CR23` 非阻断项（`M1`/`L1`–`L5`）、`W24-R2S3` / `W25-R2S4` / `W26` 低风险项（含 `CR-W26-ACR` 2L、`CR-W26-PHR2` 1L、`CR-W26-1973` 4L、`ParityRouteOverlayHost` 未挂载 `LocalWebDraft`）、未验环境缺口（主 `:app` 进程死亡、真实跨账号切换、真实自管 Termux 应用）、W9 暂停仲裁、`DISC-08` 官方连接器 `2.0.4` 日历缺口、已登录公网远端历史 `52` 升级核验（区别于 CI 同源 `(N-1)→N` 演练），以及正式发布授权边界。
