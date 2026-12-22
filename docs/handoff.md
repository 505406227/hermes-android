# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

**接手顺序**　先读 [AGENTS.md](../AGENTS.md)、[核心产品哲学](product-philosophy.md) 与不可变范围基线 [全量能力对齐任务书](desktop-feature-parity.md)，再查阅唯一活体进度台账 **[全量能力覆盖矩阵](feature-coverage.md)**（本页只维护可快速接手的摘要，不重复复制 248 项矩阵）。验收与兼容细节见 [真实任务验收模板](mobile-task-acceptance.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md) 与 [技术演进清单](technology-inventory.md)。

---

## 1. 当前主线版本与已验证水位（`501ce46..0e95fbd`，累计 46 个验证提交）

- **公开主线 `main` = `origin/main` = `0e95fbd`**（基于开工基线 `501ce46` 已推送 **46 个独立验证提交**，工作区 100% 干净，零密钥、零本机配置；`docs/desktop-feature-parity.md` 原样未动；`C:\Dev\mo-app-android` 与 `build\v47` 严格未动；C 盘剩余 `288 GB`）。
- **远端最新正式发行基线**：[v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z，历史 PR #1 `build/android14` 零遗漏提交）。
- **上游锁定基线**：`NousResearch/hermes-agent` **`v1.0.8`**（`a6a705983d77be85fa50121eb5f7768f4f6c321d`）；`hermes-mobile-app-connector` **`2.0.4`**（`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`，仓 HEAD `f8af1811`）；官方 `google` `1.2.0` / `claude-subscription-directsdk-experimental` `0.5.7`。
- **分层验证结论（严守环境隔离口径，`#255`/`#269`/`#369`/`#375`）**：
  - **构建与静态检查（`0e95fbd`）**：`:app:compileDebugKotlin` / `:app:compileDebugUnitTestKotlin` / `:app:compileDebugAndroidTestKotlin` **PASS**；**`:app:lintDebug` 全仓 0 错误**；`:app:ktlintCheck` 改动文件 0 严重违规；双架构运行载荷离线重建 PASS；x86_64 `:app:assembleDebug`（`327.7 MB`）+ `androidTest`（`5.8 MB`）PASS；ARM64 `verify_abi.py` **`176/176` ELF 16 KiB 页对齐 PASS**（待 T2/T4 后对最终 `HEAD` 复跑）。
  - **JVM 单元测试与 Python 后端测试（`404f846`）**：**1,293 / 1,293 JVM PASS（204 套件，0 失败/0 报错/0 跳过）**、`gateway/runtime/tests` **58/58 PASS**、`relay/test_relay.py` **30/30 PASS**。
  - **L06 原版 Hermes `v1.0.8` + Relay 实测（两轮清零，`#233`/`#269`）**：覆盖未打补丁 `serve` + `gateway/webapp` 双面与隔离 Relay，17 项实测线协议偏差（`DISC-17..20`）全部修完推送，0 残留进程/临时目录。
  - **L05 真 Android 14（API 34）模拟器实跑（`HermesApi34Verify`，`x86_64`，`0e95fbd`，`#369`/`#370`）**：**18 / 18 100% 全绿 PASS**（0 残留进程）：
    - `ParityModulesDeviceTest` **8/8 PASS（15.4s）**（实测抓出并修通真实 Android 14 崩溃 `404f846`：`SystemPermissionRouter.kt` `SecurityException`）
    - `R15StreamingPerformanceDeviceTest` **2/2 PASS（12.8s）**：64 条富文本消息 20 块流式追加中位 **52.05 ms（p95 83.84 ms，最大 100.62 ms）**；16 步后台流式追加中位 **48.72 ms**，**阅读位置零漂移（`baselineY = 320.0`，≤ 2px）**
    - `InstallationTest` **2/2**、`ReadingIsolationDeviceTest` **5/5**、`ReadingLineDeviceTest` **1/1**
  - **未覆盖下游范围（诚实单列）**：物理 ARM64 Android 14+ 真机实测（硬件 GPU、真实麦克风/Health Connect/SAF/FCM）、真实模型 L07 端到端验收（`V4-01..07` & `L-05`）、外部三方服务 L08 与正式签名 Release + R8 混淆/升级包验证（L10）。

### 最新已推送批次 38–46（Round 2 24 项全闭环 + L05 实测修复，`0dd118c..0e95fbd`）

| # | 提交 | 责任代理 | 核心交付（均经独立 `@verifier-1/2/3` 签发 `VERIFIED`） |
| ---: | --- | --- | --- |
| 38 | `0dd118c` | `@matrix-keeper` | 覆盖矩阵与交接刷新至 37 提交 + Round 2 复核台账 |
| 39 | `0a8c8e5` | `@tech-audit` | 多 ABI（`arm64-v8a`+`x86_64`）应用内更新支持 + 完备 `app/proguard-rules.pro` |
| 40 | `d89497b` | `@providers-cd` | Round 2 #2/#3：前台 V.2 自主分发、直接配对、多目录 SAF 与持久化冷启 FCM 唤醒恢复 |
| 41 | `eea1d11` | `@files-voice-sys-ku` | Round 2 #1/#4/#13：全双工 `LiveVoiceMediaSession`、64 位交接哈希与通知快捷回复 Action |
| 42 | `5ebb6d6` | `@cap-memory-mn` | Round 2 #6/#9：Agent SAF `.tar.gz` 档案导出与子代理/后台进程实时干预控制 |
| 43 | `ab95a50` | `@upstream-desktop` | Round 2 #4/#11/#12/#17/#18/#20/#22/#23：工作区路由 8 处真实业务处理器（SAF 备份/日志/文件、多服指挥中心、Custom Tabs、`.vsix`） |
| 44 | `7fd34fb` | `@unwire-cron-relay` | Round 2 #1/#5–#8/#10/#14–#16/#19/#21/#23–#24：错误恢复 WorkManager 调度、17 域命令面板喂数、时间轴/回退/4 层停止、ThemePack v2 排版与首启引导 |
| 45 | `404f846` | `@files-voice-sys-ku` | **L05 真模拟器抓出的真实崩溃修复**：`SystemPermissionRouter.kt` 8 类 Android 14 特殊权限 `SecurityException` 安全降级（`SystemIntegrationTest` 9/9） |
| 46 | `0e95fbd` | `@api34-cleanup` | **L05 18/18 全绿收口**：`R15StreamingPerformanceDeviceTest` 稳定匀速下拉锚点定位 |

---

## 2. 覆盖矩阵统计摘要（`origin/main` @ `0e95fbd`）

完整 248 项明细、R01–R28 / U01–U22 映射、第八章限制、十层验证与 Round 2 闭环台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **严格六状态统计（248 项 = 原始 216 + 源码/L06 增量 20 + 第 1 轮盲审增量 12）**：
  - `完整实现且验收通过`：**0**（严格等待 L07 真模型、L09 ARM64 真机与 L10 正式发版门禁）
  - `已实现但仍待验证`：**234**（占 **94.4%**；全部 24 项 Round 2 接线缺口已闭环推送，1,293/1,293 JVM + 88/88 Py + 全仓 0 错 Lint + L06 R2 清零 + L05 模拟器 18/18 PASS）
  - `部分实现`：**2**（仅剩 **`H-TECH-01`** T2 Kotlin `2.5.0`+ktlint `15.0.1` 执行中 `#372` 与 **`BLIND-12`** 待开启 Release R8 验证）
  - `尚未实现`：**10**（`H-TECH-03` T4 `#372` 执行中、`Q-05` 隔离 Git 实测 `#373` 执行中、`L-05` GeckoView 162 设备测试 `#374` 编写中 + 真模型 L07、`V4-01..07` 真模型/真机自然语言终态验收）
  - `经证实的平台或上游限制`：**2**（`DISC-08` 上游 v2.0.4 协议缺口、`DISC-09` Health Connect 无 `stand_minutes`）
  - `需要用户提供的外部资源或授权`：**0**（真实 FCM/外部支付/三方渠道在 L08 单列）

---

## 3. 当前在研终局 3 项并行冲刺（零文件冲突，`#372`–`#374`）

| 代理 | 任务与目标 | 进展 |
| --- | --- | --- |
| `@tech-audit` (`#372`) | **T4（`H-TECH-03`：`targetSdk 34→36` + `enableEdgeToEdge` + Predictive Back）+ T2（`H-TECH-01`：`Kotlin 2.5.0` + `ktlint-gradle 15.0.1` + 许可/清单同步）** | 进行中 |
| `@cap-memory-mn` (`#373`) | **Q-05**：在临时隔离合成 Git 仓库直连未打补丁原版 Hermes `v1.0.8` 端到端实测 `GitClient.kt` 全流程（status/branches/worktree/diff/stage/commit/revert），验完清零临时目录与进程 | 进行中 |
| `@api34-cleanup` (`#374`) | **L-05**：新增 `WebCommentModeDeviceTest.kt` 在 Android 14 模拟器真实 GeckoView 162 验证多文件 HTML/CSS/JS/SVG 批注 `#1`–`#4`、密码脱敏、不自动发消息草稿交接与磁盘修改热重载 | 进行中 |
| `@integrator-2` (`#375`) | 46 提交推送完毕、工作区干净、0 残留进程；待命合入上述 3 项、重跑最终 ARM64 APK + `verify_abi.py` 与模拟器全量回归 | 待命 |
