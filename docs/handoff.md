# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

**接手顺序**　先读 [AGENTS.md](../AGENTS.md)、[核心产品哲学](product-philosophy.md) 与不可变范围基线 [全量能力对齐任务书](desktop-feature-parity.md)，再查阅唯一活体进度台账 **[全量能力覆盖矩阵](feature-coverage.md)**（本页只维护可快速接手的摘要，不重复复制 248 项矩阵）。验收与兼容细节见 [真实任务验收模板](mobile-task-acceptance.md)、[移动界面](mobile-interface.md)、[服务兼容性](compatibility.md) 与 [技术演进清单](technology-inventory.md)。

---

## 1. 当前主线版本与分层验收结论（`501ce46..3983fcd`，50 个已验收代码提交 + 本终版交接）

- **公开主线 `main` = `origin/main` = `3983fcd`**（基于开工基线 `501ce46` 已推送 **50 个独立验证提交**，零密钥、零本机配置；`docs/desktop-feature-parity.md` 原样未动；`C:\Dev\mo-app-android` 与 `build\v47` 严格未动）。
- **远端最新正式发行基线**：[v1.0.8-47](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-47)（`c591d42`，2026-12-21T23:59Z，历史 PR #1 `build/android14` 零遗漏提交）。
- **上游锁定基线**：`NousResearch/hermes-agent` **`v1.0.8`**（`a6a705983d77be85fa50121eb5f7768f4f6c321d`）；`hermes-mobile-app-connector` **`2.0.4`**（`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`，仓 HEAD `f8af1811`）；官方 `google` `1.2.0` / `claude-subscription-directsdk-experimental` `0.5.7`。
- **最新技术栈基线（`8d46206`）**：**`minSdk = 34 / targetSdk = 36`**（暂缓 `37` 以规避 `ACCESS_LOCAL_NETWORK` 强制门禁阻断局域网 Hermes/Ollama）、AGP `9.5.3`、**Kotlin `2.5.0`**、**`ktlint-gradle 15.0.1`**、Compose BOM `2026.12.00`、WorkManager `2.12.0`、Health Connect `1.1.0`、GeckoView `162.0.2`、`just-bash 3.6.5`/`turndown 7.2.5`。

### 分层验证总成绩（严守构建 / 模拟器 / 服务端 / 真机 / 正式发布分离原则）

1. **构建、静态检查与 ABI 校验（`Kotlin 2.5.0 + targetSdk = 36`，`8d46206`/`3983fcd`）**：
   - `:app:compileDebugKotlin` / `:app:compileDebugUnitTestKotlin` / `:app:compileDebugAndroidTestKotlin`：**PASS（0 错误）**
   - `:app:lintDebug`（`targetSdk = 36`）：**全仓 0 错误（BUILD SUCCESSFUL）**
   - 双架构运行载荷离线重建 PASS；`8d46206` ARM64 Debug APK（`296.5 MB`, sha256 `89c78b5c6f57...`）通过 **`verify_abi.py` 176 / 176 ELF 16 KiB 页对齐（`example4K: []`, `RC=0`）**；x86_64 调试包与测试包编译 PASS。
2. **自动化单元测试（`8d46206`）**：
   - JVM 单元测试：**1,294 / 1,294 PASS（204 个套件，0 失败 / 0 报错 / 0 跳过）**
   - Python 后端测试：`gateway/runtime/tests` **58 / 58 PASS**、`relay/test_relay.py` **30 / 30 PASS**（合计 **88 / 88 PASS**）。
3. **L06 隔离未打补丁原版 Hermes `v1.0.8` + Relay + Q-05 Git 实测（`#233`/`#269`/`#381`）**：
   - 覆盖 `serve` + `gateway/webapp` 双面与隔离 `relay/server.py`：R1 挖出 17 项线协议偏差（`DISC-17..20`）→ R2 实测 **18 / 19 一次通过** + 最后 1 处 `OnboardingModels.skip()` 缺参修复验证推送（`a32247a`）。
   - **Q-05 隔离合成 Git 仓库直连原版 `v1.0.8` 全流程实测**：**31 / 31 PASS**（全套 Git/Review/Worktree CRUD）+ `7abf09f` 补齐 HTTP 507 `need_bytes`；零残留进程与临时目录。
4. **L05 真 Android 14（API 34）模拟器实跑（`HermesApi34Verify`，`x86_64`，`Kotlin 2.5.0 + targetSdk = 36`，`3983fcd`，`#401`/`#402`）**：
   - **6 大设备测试套件 19 / 19（100% 全绿 PASS）**，模拟器干净退出（0 残留进程）：
     - `WebCommentModeDeviceTest`（**NEW `L-05` 真 GeckoView 162**）：**1 / 1 PASS（15.1s）** — 多文件 `index.html`/`styles.css`/`app.js`/`icon.svg`、`LocalProjectOrigin`、`content.js` 桥接、`#1/#2/#3→删#2→#4`（`<input type="password">` `[redacted]` 0 泄漏）、27 CSS、区域分组、`autoSent == false` 草稿交接、磁盘改码热重载（`L05_V2_ALL_LOADED`）与 `#5` 再批注全通过。
     - `ParityModulesDeviceTest`：**8 / 8 PASS（14.7s）**（含实测抓出并修通的 `404f846` `SystemPermissionRouter` Android 14 `SecurityException` 修复）。
     - `R15StreamingPerformanceDeviceTest`：**2 / 2 PASS（14.2s）**（64 条富文本消息 20 块流式中位 **51–67 ms**；16 步后台流式追加中位 **46.04 ms**，**阅读锚点零漂移 `baselineY = 320.0`**）。
     - `InstallationTest` **2 / 2**、`ReadingIsolationDeviceTest` **5 / 5**、`ReadingLineDeviceTest` **1 / 1**。
5. **未覆盖下游范围（明确单列、不冒充已验）**：
   - **L07 真实 LLM 模型端到端验收**：`V4-01..07` 自然语言自主执行（JVM 真实执行器联调全套已 8/8 PASS，但不可替代真模型）与 `L-05` 真实 LLM 自主定位改码循环（L05 测试模拟磁盘改码）。
   - **L08 外部三方服务**：真实 FCM 推送、外部支付/Portal、真实远端 GitHub `push`/`create-pr`、三方 OAuth/消息渠道与真实满盘 507。
   - **L09 物理 ARM64 真机（Android 14 / 15 / 16）**：硬件 GPU 壁纸模糊、真实麦克风/扬声器全双工语音、真实 Health Connect / SAF / 重启闹钟、Android 15/16 预测性返回手势与 6h `dataSync` FGS 超时运行态。
   - **L10 正式签名 Release 与覆盖升级**：开启 `isMinifyEnabled = true`（191 行 `app/proguard-rules.pro` 已就绪于 `0a8c8e5`）、签名包构建、从 `v1.0.8-47` 覆盖升级与发布资产校验。

### 最终收官批次 48–50（`7abf09f..3983fcd`）

| # | 提交 | 责任代理 | 核心交付（均经独立审查签发 `VERIFIED`） |
| ---: | --- | --- | --- |
| 48 | `7abf09f` | `@cap-memory-mn` | **Q-05**：`GitClient.kt` HTTP 507 `need_bytes` 上游对齐 + 回归单测（隔离原版 `v1.0.8` 31/31 PASS，`#392`） |
| 49 | `8d46206` | `@tech-audit` | **T4 + T2**：`minSdk=34 / targetSdk=36`（`enableEdgeToEdge`/Predictive Back/API 35·36 FGS）+ `Kotlin 2.5.0` + `ktlint-gradle 15.0.1` + 许可/台账同步（13 文件，`#393`） |
| 50 | `3983fcd` | `@api34-cleanup` | **L-05 设备测试**：`WebCommentModeDeviceTest.kt` 真 GeckoView 162 多文件网页批注与热重载（1/1 PASS，模拟器 **19/19 全绿**，`#402`） |

---

## 2. 覆盖矩阵终局统计摘要（`origin/main` @ `3983fcd`）

完整 **248 项**明细、R01–R28 / U01–U22 双向映射、第八章限制、两轮盲审与十层验证台账见 **[docs/feature-coverage.md](feature-coverage.md)**。

- **严格六状态统计（248 项 = 原始 216 + 源码/L06 增量 20 + 第 1 轮盲审增量 12）**：
  - `完整实现且验收通过`：**0**（严格等待 L07 真模型、L08 外部服务、L09 物理 ARM64 真机与 L10 正式发版门禁）
  - `已实现但仍待验证`：**237**（占 **95.6%**；涵盖全量 A–X 功能、V.1–V.3 连接器、18/18 第八章限制解除、4/4 技术栈 T0–T7d 含 `targetSdk=36` 与 `Kotlin 2.5.0`、Q-05 31/31、全部 17 项 L06 协议清零与 24 项 Round 2 闭环）
  - `部分实现`：**2**（仅 **`L-05`** [L05 真 GeckoView 162 多文件热重载 1/1 PASS，真 LLM 改码待 L07] 与 **`BLIND-12`** [i18n/RTL 过 L05 + 191 行 `proguard-rules.pro` 已入库，正式 Release `isMinifyEnabled=true` 待 L10]）
  - `尚未实现`：**7**（**0 项未完成功能/接线/升级代码缺口**；仅剩 **`V4-01`..`V4-07`** 真实模型自然语言端到端验收）
  - `经证实的平台或上游限制`：**2**（`DISC-08` 上游 v2.0.4 协议缺口、`DISC-09` Health Connect 无 `stand_minutes`）
  - `需要用户提供的外部资源或授权`：**0**（真实 FCM/外部支付/三方渠道在 L08 单列）

---

## 3. 下一阶段接手路径（真机与发版）

1. **L07 真实模型与 L09 物理 ARM64 真机验收**：安装 `targetSdk = 36` ARM64 构建至 Android 14/15/16 真机，按 [真实任务验收模板](mobile-task-acceptance.md) 跑通 `V4-01..07` 自然语言场景、`L-05` 真实 LLM 改码热重载、硬件 GPU 壁纸模糊、真实全双工语音、Health Connect/SAF 与 API 35/36 Predictive Back。
2. **L08 外部服务实测**：隔离测试账号核验真实 FCM 唤醒、Nous Portal/订阅、远端 GitHub `push`/`create-pr` 与三方消息渠道。
3. **L10 正式签名发版**：在 `app/build.gradle.kts` 开启 `isMinifyEnabled = true` 验证 `app/proguard-rules.pro` 191 行规则无 R8 混淆崩溃，完成签名 APK、从 `v1.0.8-47` 覆盖升级回归与 GitHub Release 资产校验。
