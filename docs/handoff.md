# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

**接手顺序**　先读 [AGENTS.md](../AGENTS.md)、[核心产品哲学](product-philosophy.md) 与不可变范围基线 [全量能力对齐任务书](desktop-feature-parity.md)，再查阅唯一活体进度台账 **[全量能力覆盖矩阵](feature-coverage.md)**（本页只维护可快速接手的摘要，不重复复制 248 项矩阵）。验收与兼容细节见 [真实任务验收模板](mobile-task-acceptance.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md) 与 [技术演进清单](technology-inventory.md)。

---

## 1. 当前主线版本与已推送提交（`501ce46..76c65fa`，累计 37 个验证提交）

- **公开主线 `main` = `origin/main` = `76c65fa`**（基于开工基线 `501ce46` 已推送 **37 个独立验证提交**，零密钥、零本机配置；`docs/desktop-feature-parity.md` 原样未动；`C:\Dev\mo-app-android` 与 `build/v47` 严格未动）。
- **远端最新正式发行基线**：[v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z，历史 PR #1 `build/android14` 零遗漏提交）。
- **上游锁定基线**：`NousResearch/hermes-agent` **`v1.0.8`**（`a6a705983d77be85fa50121eb5f7768f4f6c321d`）；`hermes-mobile-app-connector` **`2.0.4`**（`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`，仓 HEAD `f8af1811`）；官方 `google` `1.2.0` / `claude-subscription-directsdk-experimental` `0.5.7`。
- **当前整仓构建、测试与实测水位（`#255`/`#269`/`#279`/`#289`/`#304`/`#307`）**：
  - **编译与单测**：`:app:compileDebugKotlin` **PASS**、`:app:compileDebugAndroidTestKotlin` **PASS**、`:app:testDebugUnitTest` **1,257 / 1,257 PASS（202 套件，0 失败/0 报错/0 跳过）**、`gateway/runtime/tests` **58/58 PASS**、`relay/test_relay.py` **30/30 PASS**。
  - **全仓静态检查与双架构安装包**：**`:app:lintDebug` 全仓 0 错误（`76c65fa`, `#304`/`#306`）**、`:app:ktlintCheck` 改动文件 0 严重违规；双架构载荷（`x86_64` 91.6 MB + `arm64-v8a` 89.1 MB）离线重建 PASS；ARM64 Debug APK（`281.6 MB`）通过 `verify_abi.py` **`176/176` ELF 16 KiB 页对齐 PASS**；x86_64 `:app:assembleDebug`（`305.1 MB`）与 `:app:assembleDebugAndroidTest`（`4.2 MB`）编译 PASS（`#307`）。
  - **L06 隔离未打补丁原版 Hermes `v1.0.8` + Relay 实测（两轮清零）**：R1（`#233`）挖出 17 项实测线协议偏差（`DISC-17..20`）；R2（`#269`）验证 **18/19 一次通过** + 最后 1 项 `OnboardingModels.skip()` 缺参已修并验证推送（`a32247a`），0 残留进程与临时文件。
  - **第 2 轮独立完整性复核（Round 2，`#296`–`#303`）**：已完成对 `0a59e5e` 的深度独立源码审计，**扫出 24 处真实接线缺口**（5 CRITICAL / 10 HIGH / 9 MEDIUM）并全部拆分为 **6 组零冲突并行闭环任务（`#297`–`#302`）**；待本批闭环合入后立即启动干净 API 34 AVD **`HermesApi34Verify`** 实跑 L05 设备测试。

### 已推送 `origin/main` 的 37 个验证提交

- **批次 1–27（`9745367..6b32a4e`）**：全量基线矩阵与交接、T0 API 34+ 清理（`592a860`）、T1 依赖目录化/AGP 9.5.3/Compose 2026.12.00/WorkManager 2.12/Health Connect 1.1/CI（`0954f09`）、T6 `just-bash 3.6.5`/`turndown 7.2.5`/350-hash Relay（`d3efd6d`）、全量 A–X & V.1–V.4 功能切片、R15 性能优化（`e8ba564`）、盲审修复与 Relay `/activity`+`/wake`（`8ba1740`）、`boot.py`（`4c3d72d`）与 `folder.py`（`a30adc7`）。
- **最新总装、协议对齐与零错 Lint 批次 28–37（`6502fdf..76c65fa`，`#289`/`#307`）**：

| # | 提交 | 责任代理 | 核心交付（均经独立 `@verifier-1/2/3` 签发 `VERIFIED`） |
| ---: | --- | --- | --- |
| 28 | `6502fdf` | `@perf-r15` | **T7d Android 14+ GPU `RenderEffect` 壁纸模糊**（`ReadingWallpaperTest` 5/5） |
| 29 | `f6c3881` | `@tech-audit` | **T1 开源许可台账同步**（`THIRD_PARTY_NOTICES.md`、`components.txt`、`ThirdPartyNoticesTest` 2/2） |
| 30 | `dd3e9e8` | `@cap-memory-mn` | **L06 `DISC-20a`**：`CapabilityManagementClient` 全部 5 项 `connectors.*` RPC 对齐 `v1.0.8`（L06 R2 5/5 PASS） |
| 31 | `a32247a` | `@tech-audit` | **L06 `DISC-20c`**：`OnboardingModels` 实网 `null` 解码与 `skip()` 无会话委派（`OnboardingTest` 5/5） |
| 32 | `f93fc83` | `@upstream-desktop` | **L06 `DISC-18`**：`GatewayConnectionClient` 5 项协议修复（L06 R2 5/5 PASS） |
| 33 | `1f61828` | `@files-voice-sys-ku` | **L06 `DISC-17` & `DISC-19`**：`VaultAndConfigClient` 7 项 + `LiveVoiceClient` 3 项协议修复（L06 R2 10/10 PASS） |
| 34 | `a969c57` | `@providers-cd` | **Card B 后台连接器总装 + `AndroidManifest.xml`**：31 项 Health Connect 权限、6 项组件、真实 V.1/V.3 后台执行器、`PhoneLock` 锁屏策略、WorkManager 2.12、FCM Wake（10 文件，9/9 PASS） |
| 35 | `6242ffd` | `@unwire-cron-relay` | **Card D Part 1 主界面与 Ch.5 导航总装 + L06 `DISC-20b`**：31 路由、设置中心、命令面板、3 分屏、52 RPC `ParityTools` 白名单、共享 `MobileGrantStore`、ThemePack v2、RTL、私有 HTTP 确认、Kanban 缓存键（19 文件，10/10 PASS） |
| 36 | `0a59e5e` | `@api34-cleanup` | **L05 Android 14 设备测试套件**：`ParityModulesDeviceTest`（8 项）+ `R15StreamingPerformanceDeviceTest`（64 条消息 1.45x 防漂移，2 项） |
| 37 | `76c65fa` | `@files-voice-sys-ku` / `@providers-cd` | **全仓 `:app:lintDebug` 0 错误收口**：API 36.1 `setRequestPromotedOngoing` 保护 + Health Connect 60 项公开运动常量映射（2 文件，`#304`/`#306`） |

---

## 2. 覆盖矩阵统计摘要（`origin/main` @ `76c65fa` + Round 2 严格口径）

完整 248 项明细、R01–R28 / U01–U22 映射、第八章限制、十层验证与 Round 2 24 项闭环台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **严格六状态统计（248 项 = 原始 216 + 源码/L06 增量 20 + 第 1 轮盲审增量 12）**：
  - `完整实现且验收通过`：**0**（严格等待 Round 2 闭环 + L05 模拟器实跑 + L07–L10 门禁）
  - `已实现但仍待验证`：**145**（已推 `76c65fa`、已接线生效、过 1,257/1,257 JVM + 88/88 Py + 全仓 0 错 Lint + `verify_abi` 176/176 + 对应 L06 R2 实测，且在 Round 2 复核中 **0 接线缺口**）
  - `部分实现`：**91**（严格按 `#303` 不虚报原则——Round 2 独立复核扫出的 **24 处真实接线缺口** + T2/R8 对应条目全部如实保留 `部分实现`，正由 6 组并行闭环）
  - `尚未实现`：**10**（**0 项未推送功能编码缺口**；仅剩 `L-05`、`Q-05`、`V4-01..07` 真实模型/隔离库验收与 `H-TECH-03` T4 `targetSdk 34→35→36`）
  - `经证实的平台或上游限制`：**2**（`DISC-08` 上游 v2.0.4 协议缺口、`DISC-09` Health Connect 无 `stand_minutes`）
  - `需要用户提供的外部资源或授权`：**0**（真实 FCM/外部支付/三方渠道在 L08 单列）

---

## 3. 当前在研 Round 2 闭环冲刺（6 组无冲突并行，`#296`–`#302`）

| 代理 | 任务与文件边界 | 进展 |
| --- | --- | --- |
| `@integrator-2` (`#307`) | **全仓 `:app:lintDebug` 0 错误（`76c65fa`）与 x86_64 调试/测试 APK 已完成**；正待命汇合 Round 2 6 组闭环与文档更新后统一跑测、推送并启动 `HermesApi34Verify` 实跑 L05 | 待命合入 |
| `@providers-cd` (`#297`) | **CRITICAL #2, #3**：前台 `MobileSharingSession` 统一切 V.2 策略引擎与完整执行器 + 直接配对 + 多目录配置；持久化 `ConnectorBackgroundBinding` 元数据修通冷启 FCM 唤醒 | 并行闭环中 |
| `@files-voice-sys-ku` (`#298`) | **CRITICAL #1, #4; HIGH #13**：64 位 `externalHandoffAccountHash`；`LiveVoiceMediaSession` 真 `AudioRecord`/`AudioTrack`/WS 媒体流；通知快捷回复 Action 挂载 | 并行闭环中 |
| `@unwire-cron-relay` (`#299`) | **CRITICAL #1, #5; HIGH #6–#8, #10, #14–#15; MED #16, #19, #21, #23–#24**：`MainActivity`/`ParityRootOverlays`/`ChatScreen`/`ChatComposer`/`Theme`/`NativeProfileRoutes` 全部主入口与聊天闭环 | 并行闭环中 |
| `@upstream-desktop` (`#300`) | **CRITICAL #4; HIGH #11–#12; MED #17–#18, #20, #22–#23**：独占 `ParityWorkspaceRoutes.kt` + `ParityRouteHandlersTest.kt` 8 处真实业务处理器闭环 | 并行闭环中 |
| `@cap-memory-mn` (`#301`) | **HIGH #6, #9**：`ProfileSettingsScreen.kt:422` 传入 `distributionClient`/`profileClient`/SAF/快捷面板；`SubagentActivity.kt` 接 `SubagentControlClient` 干预栏与进程控表 | 并行闭环中 |
| `@tech-audit` (`#302`) | `AndroidUpdates.kt` 多 ABI（`arm64-v8a`+`x86_64`）更新支持 + 完备 `app/proguard-rules.pro`（随后执行 T2 Kotlin `2.5.0` & T4 `targetSdk 36`） | 并行闭环中 |

## 4. 收口顺序

1. 独立审查并分批推送 Round 2 全部 6 组（24 处接线缺口）闭环提交，更新矩阵推进至实测前终态。
2. 重新构建 x86_64 调试与测试包 → 停 Gradle 释放内存 → 启动干净 API 34 AVD **`HermesApi34Verify`** 实跑全套 L05 设备测试（`ParityModulesDeviceTest`、`R15StreamingPerformanceDeviceTest`、`InstallationTest`、`ReadingIsolationDeviceTest`、`ReadingLineDeviceTest`）。
3. 推进 T2（Kotlin `2.5.0`+ktlint `15.0.1`）、T4（`targetSdk 34→35→36`）、Release R8 验证，并按分层验收口径执行 L07 真实模型（`V4-01..07` & `L-05`）、隔离 Git（`Q-05`）、L08 外部服务、L09 ARM64 真机覆盖升级与 L10 Release 签名资产校验。
