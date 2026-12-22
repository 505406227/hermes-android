# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

**接手顺序**　先读 [AGENTS.md](../AGENTS.md)、[核心产品哲学](product-philosophy.md) 与不可变范围基线 [全量能力对齐任务书](desktop-feature-parity.md)，再查阅唯一活体进度台账 **[全量能力覆盖矩阵](feature-coverage.md)**（本页只维护可快速接手的摘要，不重复复制 248 项矩阵）。验收与兼容细节见 [真实任务验收模板](mobile-task-acceptance.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md) 与 [技术演进清单](technology-inventory.md)。

---

## 1. 当前主线版本与已推送提交（`501ce46..73868f5`）

- **公开主线 `main` = `origin/main` = `73868f5`**（基于开工基线 `501ce46` 已推送 **26 个独立验证提交**，零密钥、零本机配置；`docs/desktop-feature-parity.md` 原样未动；`C:\Dev\mo-app-android` 与 `build/v47` 严格未动）。
- **远端最新正式发行基线**：[v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z，历史 PR #1 `build/android14` 零遗漏提交）。
- **上游锁定基线**：`NousResearch/hermes-agent` **`v1.0.8`**（`a6a705983d77be85fa50121eb5f7768f4f6c321d`）；`hermes-mobile-app-connector` **`2.0.4`**（`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`，仓 HEAD `f8af1811`）；官方 `google` `1.2.0` / `claude-subscription-directsdk-experimental` `0.5.7`。
- **当前整仓构建、测试与实测水位（`#220`/`#233`/`#235`）**：
  - 主线已推编译与单测：`:app:compileDebugKotlin`（733 文件）**PASS**、`:app:compileDebugAndroidTestKotlin` **PASS**、`:app:testDebugUnitTest` **1,228 / 1,228 PASS（198/198 套 100.0% GREEN）**、`gateway/runtime/tests` **58/58 PASS**、`relay/test_relay.py` **30/30 PASS**。
  - 双架构离线载荷（`#235`）：`x86_64`（91.6 MB）+ `arm64-v8a`（89.1 MB）从 `HEAD` 离线重建完成，`:app:phoneShell` / `:app:verifyPrebuiltRuntime` / `:app:embedRuntime` **PASS**；干净 API 34 AVD **`HermesApi34Verify`** 已就绪。
  - **L06 隔离未打补丁原版 Hermes `v1.0.8` + Relay 实测第 1 轮（`#233` 完成）**：C/D/M/N/Cron/Messaging/Git/FS/Ops/Analytics/Audio读/LocalModels/WS SessionAuthority/Relay 实测全通；检出 **17 项实测线协议偏差**（入矩阵 `DISC-17..20`，零残留进程与临时文件），正并行修复。

### 已推送 `origin/main` 的 26 个验证提交

| # | 提交 | 责任代理 | 核心交付（均经独立 `@verifier-1/2/3` 审查通过） |
| ---: | --- | --- | --- |
| 1 | `9745367` | `@matrix-keeper` | 全量覆盖矩阵与交接基线 |
| 2 | `592a860` | `@api34-cleanup` | **T0 API 34+ 基线清理**（57 文件，`Api34BaselineTest` 4/4） |
| 3 | `0954f09` | `@tech-audit` | **T1 依赖目录化、AGP 9.5.3 / Compose 2026.12.00 / WorkManager 2.12 / Health Connect 1.1 / CI**（5 文件） |
| 4 | `4d83659` | `@android-audit` | Sections F & E：提问时间轴、自动归档、上游斜杠目录（8 文件，18/18） |
| 5 | `f5df00c` | `@upstream-desktop` | Sections A & B：多 Gateway/SSH/Cloud + Nous 账号/套餐/24 码账单恢复（7 文件，12/12） |
| 6 | `bcc5763` | `@upstream-desktop` | `BLIND-12` Android 14 `LocaleManager` i18n/RTL（9 语种、99 键 `zh/en/ar`，10 文件，7/7） |
| 7 | `51862ce` | `@tech-audit` | Sections W & X：ThemePack v2 / 14 主题 / OKLCH / VS Code `.vsix` / 6 步 Onboarding（11 文件，17/17） |
| 8 | `a1b84a1` | `@web-comment-l` | Section L：GeckoView 多文件/多标签网页预览 + Live Element Comment Mode（10 文件，16/16） |
| 9 | `713a99f` | `@web-comment-l` | `DISC-16` 12 类 Mermaid、隐私门控富媒体/URL 卡片与智能粘贴（4 文件，8/8） |
| 10 | `4c3d72d` | `@providers-cd` | Sections C & D：T1–T4 提供商目录与 CRUD、`boot.py` 解封、11 辅助槽/子代理/MoA（13 文件，12/12 + 57/57 Py） |
| 11 | `ea81165` | `@cap-memory-mn` | Sections M & N：远端 Skills/MCP/Plugins/Curator CRUD、`MEMORY.md`/`USER.md` 编辑器、HML v3 Star Map（13 文件，14/14） |
| 12 | `8ba1740` | `@unwire-cron-relay` | **盲审核心修复**：Relay `/activity`+`/wake`、WS 反向请求 `4404`、Cron 去写总闸与 26 字段、ApprovalCard、媒体/PDF、Wave2 解封、私有 HTTP（31 文件，53/53 + 30/30 Py） |
| 13 | `3f6ab8d` | `@api34-cleanup` | `BLIND-11` 本地 `llama.cpp` GGUF 管理、RFB 3.8 Bot Screen、Hosted OAuth Connectors（9 文件，11/11） |
| 14 | `e818c5e` | `@cmd-palette-g` | `SystemPermissionRouter`、`AgentProgressNotification`（含 API 36）、`KeepAwakeController`（4 文件，8/8） |
| 15 | `e8ba564` | `@perf-r15` | **R15 流式 Markdown、增量 Prose、窗口化布局与 `ChatScreen` 18 行钩子**（9 文件，15/15） |
| 16 | `00d5ad4` | `@channels-agents-ip` | Sections I / J / P：Agent 分发导入导出与头像快面板、指挥中心与胶囊、消息渠道与 Telegram/WhatsApp QR（14 文件，16/16） |
| 17 | `71bb630` | `@cmd-palette-g` | Sections G & H：17 域双语命令面板 + 15 类错误恢复与 WorkManager Retry-After 调度器（8 文件，24/24） |
| 18 | `3e9ff77` | `@android-audit` | Card A：能力标志化 `HermesFeatures`、`U19` 跨端输入历史、就地编辑/分支切换、批量操作与已读同步、4 层停止（8 文件，19/19） |
| 19 | `937b9be` | `@upstream-connector` | Sections V.1 & V.3：v2.0.4 线协议、日历/提醒/联系人/Health Connect 34+12/多目录存储执行器、6 地区节假日与 ICS 引擎（15 文件，全 7 套 PASS） |
| 20 | `d3efd6d` | `@upstream-connector` | T6 依赖锁定刷新：`just-bash 3.6.5`、`turndown 7.2.5`、350-hash `relay/requirements.txt`（7 文件，Node 9/9 + pip 干跑 PASS） |
| 21 | `8e234f8` | `@connector-v2` | Section V.2 正交持续自主授权、Ch.8 核心限制移除 + Section V.4 7 场景自主验收套件（9 文件，17/17 + 8/8） |
| 22 | `cd917c4` | `@providers-cd` | Card B 后台连接器 `dataSync` 前台服务、FCM Wake 接收器、WorkManager 2.12 同步引擎（4 文件，7/7） |
| 23 | `5bc1e04` | `@files-voice-sys-ku` | Sections K / U / Vault：工作区文件与成果版本追踪、全双工 Live Voice、快捷方式/磁贴/`PROCESS_TEXT`/深链/通知直回/重启闹钟、Vault/`.env`/YAML/Rollback/Webhooks（21 文件，23/23） |
| 24 | `a30adc7` | `@connector-v2` | `gateway/runtime/phone_documents/folder.py` 工具说明与 V.2 持续范围授权客观对齐（3 文件，58/58 Py PASS） |
| 25 | `2bdbc39` | `@devops-qrs` | Sections Q / R / S / T：Git/审查/Worktree、WS 终端、系统管理/日志/Debug Share、增强用量与自定义状态栏（13 文件，18/18 JVM PASS） |
| 26 | `73868f5` | `@matrix-keeper` | 全量覆盖矩阵与交接刷新至 `2bdbc39`（25 批 100% 绿盘） |

---

## 2. 覆盖矩阵统计摘要（`origin/main` @ `73868f5` + L06 第 1 轮）

完整 248 项明细、R01–R28 / U01–U22 映射、第八章限制与十层验证台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **严格六状态统计（248 项 = 原始 216 + 源码/L06 增量 20 + 盲审增量 12）**：
  - `完整实现且验收通过`：**0**（等待 Card B/D 主入口接线 + L06 复测 + L05–L10 实测闭环）
  - `已实现但仍待验证`：**29**（已合入主线且生效，含 T0 `592a860`、R15 `e8ba564`、Relay `/activity`+`/wake` `8ba1740`、媒体/PDF `8ba1740`、`boot.py` `4c3d72d`、`folder.py` `a30adc7`、Ch.8 3 项核心限制 `8e234f8` 等）
  - `部分实现`：**207**（**A–X 与 V.1–V.3 全部功能切片代码与单测均已推入 `origin/main`**；含待 Card B/D 接线及待修 `#233` L06 检出的 4 组 17 项线协议偏差 `DISC-17..20`）
  - `尚未实现`：**10**（**0 项未推送编码缺口**；仅剩 `L-05`、`Q-05`、`V4-01..07` 与 `H-TECH-03` T4 `targetSdk 34→35→36`）
  - `经证实的平台或上游限制`：**2**（`DISC-08` 上游 v2.0.4 协议缺口、`DISC-09` Health Connect 无 `stand_minutes`）
  - `需要用户提供的外部资源或授权`：**0**（真实 FCM/外部支付/三方渠道在 L08 单列）

---

## 3. 当前在研终局冲刺与文件所有权

| 代理 | 任务 | 独占文件边界 / 当前进展 |
| --- | --- | --- |
| `@unwire-cron-relay` | **Card D Part 1 + L06 `DISC-20b`（`#189`/`#234`/`#235`/`#240`）** | 15 文件初稿正修 `@verifier-1` 6 项深审缺陷（`NativeWorkspaceAccess` RPC 白名单、共享 `MobileGrantStore`、真动作、防泄漏）、`#235` 签名与 `Wave2WorkspaceController:342` 缓存键 |
| `@providers-cd` | **Card B 接线 + `AndroidManifest.xml`（`#190`/`#231`/`#241`）** | **已获 `@verifier-2` `CODE-CLEAN` 且编译错误清零（10 文件）**，待统一 Gradle 单测与推送 |
| `@files-voice-sys-ku` | **L06 线协议修复 `DISC-17` & `DISC-19`（`#236`）** | 仅 `VaultAndConfigClient.kt`（7 项）+ `LiveVoiceClient.kt`（3 项）+ 单测 |
| `@upstream-desktop` | **L06 线协议修复 `DISC-18`（`#237`）** | 仅 `GatewayConnectionClient.kt`（5 项）+ `GatewayConnectionTest.kt` |
| `@cap-memory-mn` | **L06 线协议修复 `DISC-20a`（`#238`）** | 仅 `CapabilityManagementClient.kt:1639`（`owner`）+ 单测（并待 L06 第 2 轮复测） |
| `@tech-audit` | T1 开源许可（`#219` `CODE-CLEAN`）+ **L06 `DISC-20c`（`#239`）** | `OnboardingModels.kt:534`（`onboarding.state` null 安全）+ `OnboardingTest.kt` |
| `@perf-r15` | T7d Android 14+ GPU 模糊现代化（`#214`/`#235`） | **`CODE-CLEAN` + 编译 0 错误**，待统一 Gradle 单测与推送 |
| `@api34-cleanup` | **L05 API 34 设备测试套件（`#228`）** | **已获 `@verifier-3` `CODE-CLEAN`**（2 文件 10 测试），待跑 `HermesApi34Verify` |
| `@integrator` | 唯一 Git / Gradle / ADB 执行者 | 已离线重建双架构载荷并建好 API 34 AVD `HermesApi34Verify`；待上述修复收口后统一单测、`ktlintCheck`、`lintDebug`、`verify_abi.py` 与 L05 跑机 |
| `@verifier-1/2/3` | 独立代码审查与验证签收 | 严格只读 |
| `@matrix-keeper` | 矩阵与交接维护 | 独占 `docs/feature-coverage.md`、`docs/handoff.md` |

## 4. 收口顺序（接线与 L06 修复完结后）

1. 合入 Card B、Card D、L06 17 项线协议修复（`DISC-17..20`）、T7d GPU 模糊、T1 许可与 L05 设备测试，清空全部 `:app:ktlintCheck` 与 `:app:lintDebug`。
2. 复跑 L06 隔离未打补丁原版 Hermes `v1.0.8` 确认 `DISC-17..20` 17 项全清零，并运行 `verify_abi.py` 校验 ARM64 APK 16 KiB 对齐。
3. 执行技术栈 Phase 2（T2 Kotlin `2.5.0`+ktlint `15.0.1`、T4 `targetSdk 34→35→36`）。
4. 组织 **第 2 轮独立完整性复核**，在干净 API 34 AVD **`HermesApi34Verify`** 运行 L05 完整设备测试（含 `ParityModulesDeviceTest` 与 `R15StreamingPerformanceDeviceTest`），再按分层报告推进真实模型 L07（`V4-01..07` & `L-05`）、外部服务 L08、ARM64 真机覆盖升级 L09 与 Release L10。
