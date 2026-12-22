# Hermes Android 全量能力覆盖矩阵

> **不可变范围基线**：[全量能力对齐任务书](desktop-feature-parity.md)（`main` 提交 `501ce46`，含《架构、技术栈与历史对账补充》）。本矩阵是全量工程的唯一活体进度台账；**禁止用本文件进度覆盖或删减 `desktop-feature-parity.md`**。
> **文档维护责任**：`@matrix-keeper` 独占维护本文件与 [开发交接](handoff.md)；不在此处存储真实凭据、个人隐私、原始日志或测试现场。

---

## 0. 版本基线与独立调查台账

### 0.1 已锁定版本基线（四路源码审计 + 第 1 轮独立盲审全部完成）

| 维度 | 精确仓库 / 版本 / Commit SHA | 状态 | 备注 |
| --- | --- | --- | --- |
| 原始需求基线 | `docs/desktop-feature-parity.md` @ `501ce46` | 已锁定 | 不可变基准，覆盖 A–X、V.1–V.4、Ch.5–15、补充节 |
| Android 公开主线 `main` | `505406227/hermes-android` `main` = `origin/main` @ `501ce46` | 已锁定（`#14`） | 256 条线性提交、0 合并提交；活跃工作树 `C:\Dev\mo-app-android-main` |
| Android 远端已发基线 | `v1.0.8-47`（`c591d42`，2026-12-21T23:59Z）；本地 Tag 至 `v1.0.8-46`（`1404bb9`） | 已锁定（`#14`） | `c591d42` 为 `main` 祖先；历史 PR #1（`build/android14` `c4db5bd`）0 遗漏提交 |
| Android 系统与工具链 | **API 34+ 唯一基线**；JDK 25.0.4、Gradle 9.9.4、AGP `9.5.1→9.5.3`(T1)、Kotlin `2.4.21`、Compose BOM `2026.11.01→2026.12.00`(T1)、GeckoView `162.0.2` | 已锁定（`#15`/`#21`/`#39`） | C 盘剩余 305.14 GB；预构建载荷 `2c5fa94` 只读复用 |
| 上游 `NousResearch/hermes-agent` | **最新稳定版 `v1.0.8`**（Annotated Tag `23d9d59566e3` → Commit **`a6a705983d77be85fa50121eb5f7768f4f6c321d`**，2026-12-20T08:07Z） | 已锁定（`#26`/`#27`） | Core `1.0.6`、OpenRPC `1.3.2`（272 RPC / 21 server-req / 82 events）、48 FastAPI 路由、91 斜杠命令、37 内置提供商插件；`canary`/`main`(`b1645bc`) 为非稳定版 |
| 上游 `hermes-mobile-app-connector` | `NousResearch/hermes-official-plugins/hermes-mobile-app-connector` **`2.0.4`**（`protocol_version: 2`，Commit **`104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060`**，2026-12-19；仓 HEAD `f8af1811`） | 已锁定（`#27`/`#41`） | 16 工具（14 队列 op）、9 grants、35 健康指标（12 写）、4 联系人字段、2 feature gates |
| 上游官方模型提供商插件 | `NousResearch/hermes-official-plugins` @ `f8af18119e30`：`google` **`1.2.0`**（`gemini`+`google-ai-ultra`）、`claude-subscription-directsdk-experimental` **`0.5.7`** | 已锁定（`#27`） | Google Gemini 已从 core 剥离至官方 `google` 插件 |
| 配套自托管 Relay | `505406227/hermes-android` `relay/` @ `501ce46`（Python 3.11+ / SQLite / 可选 `google-auth` FCM v1） | 已锁定（`#27`/`#30`/`#41`） | 基线 `relay/test_relay.py` **26/26 PASS**；盲审检出缺失 `/activity` 与 `/devices/{id}/wake`（`BLIND-04`，修复中） |

### 0.2 独立调查与盲审进度

| 审查通道 | 负责代理 | 上下文隔离 | 进展 | 合并记录 / 备注 |
| --- | --- | --- | --- | --- |
| Android 主线、Ch.8 限制、Ch.6 提示词与历史 PR 对账 | `@android-audit` | 只读独立调查 | **已完成并合并（`#14`）** | 覆盖 A–X、R/U、13 组限制精确文件行号、PR #1 零遗漏 |
| 依赖现代化与 API 34+ 死代码审计 | `@tech-audit` | 只读独立调查 | **已完成并合并（`#21`）** | 覆盖 2026-12-22 最新稳定版对照、API 34–37 路线、T0–T7 任务卡 |
| 上游 Desktop / Webapp / Gateway / CLI 源码调查 | `@upstream-desktop` | 只读独立调查 | **已完成并合并（`#26`）** | 锁定 `v1.0.8` (`a6a70598`) 全量 REST/WS/RPC/Comment Mode/Star Map/渠道/主题契约 |
| 上游 Mobile App Connector & 26 提供商注册表调查 | `@upstream-connector` | 只读独立调查 | **已完成并合并（`#27`）** | 锁定 `2.0.4` (`104633df`) 16 工具/HTTP/推送契约、25/25 提供商 T1–T4 与 6 个真实额度端点 |
| **独立无清单盲审（第 1 轮）** | 全新零上下文子代理（`@coordinator` `#41` 转发） | **100% 无清单隔离** | **已完成并合并（`#41`）** | 独立检出 12 项关键增量缺口与线上开关缺陷（`BLIND-01`..`BLIND-12`，含 Cron 写总闸关闭、WS 反向请求静默丢弃、3,500+ 行写死 `false` 死屏、Relay 404 退避等） |
| 独立代码审查与第 2 轮完整性复核 | `@verifier-1`、`@verifier-2` + 终审盲复核 | 实现与验收分离 | **持续运行中** | 每片代码合入前独立审查，全量接线收口后执行第 2 轮独立完整性复核 |

---

## 1. 全局覆盖统计看板

> **严格口径（第十二章）**：本表全部 **243 项**（原始基线 216 项 + 四路源码审计增量 `DISC-01`..`DISC-15` 15 项 + 第 1 轮独立盲审增量 `BLIND-01`..`BLIND-12` 12 项）**100%** 采用六种官方功能状态之一。尚未通过 `@verifier` + `@integrator` 编译单测签收的在途代码**绝不提前升格**状态；当前 `完整实现且验收通过 = 0`。

| 模块 | 总数 | 完整实现且验收通过 | 已实现但仍待验证 | 部分实现 | 尚未实现 | 经证实的平台或上游限制 | 需要用户提供的外部资源或授权 | 调查进度 / 实施状态 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| A. 登录、连接与服务器管理 | 12 | 0 | 4 | 5 | 3 | 0 | 0 | 五源全核；**实现中(`@upstream-desktop`)** |
| B. Account & Plan 账号与套餐 | 7 | 0 | 0 | 2 | 5 | 0 | 0 | 五源全核；**实现中(`@upstream-desktop`)** |
| C. 主流 AI 与云服务提供商 | 31 | 0 | 0 | 14 | 17 | 0 | 0 | 五源全核；**实现中(`@providers-cd` 复核修复中)** |
| D. 模型选择与推理 | 8 | 0 | 2 | 3 | 3 | 0 | 0 | 五源全核；**实现中(`@providers-cd`)** |
| E. 聊天、消息、队列与连续执行 | 15 | 0 | 4 | 9 | 2 | 0 | 0 | 五源全核；E-01(`#45`)/E-08,11(`#44`) 完码待验；E-03/07/10/13/14 待认领 |
| F. 对话提问时间轴 | 4 | 0 | 0 | 0 | 4 | 0 | 0 | 五源全核；**完码待验(`@android-audit` `#44`)** |
| G. 全局搜索与命令面板 | 4 | 0 | 0 | 1 | 3 | 0 | 0 | 五源全核；**实现中(`@cmd-palette-g`)** |
| H. 错误恢复与任务连续性 | 4 | 0 | 0 | 2 | 2 | 0 | 0 | 五源全核；**实现中(`@cmd-palette-g`)** |
| I. Agent 与多代理管理 | 6 | 0 | 0 | 4 | 2 | 0 | 0 | 五源全核；**实现中(`@channels-agents-ip`)** |
| J. 指挥中心与统一收件箱 | 4 | 0 | 1 | 2 | 1 | 0 | 0 | 五源全核；**实现中(`@channels-agents-ip` + `@unwire-cron-relay`)** |
| K. 文件与成果 | 5 | 0 | 1 | 3 | 1 | 0 | 0 | 五源全核；**实现中(`@files-voice-sys-ku` `#43`)** |
| L. 网页预览与实时元素批注 | 5 | 0 | 0 | 1 | 4 | 0 | 0 | 五源全核；**L-01..04 完码待验(`@web-comment-l` `#46`)** |
| M. Skills、MCP、插件与能力中心 | 5 | 0 | 0 | 3 | 2 | 0 | 0 | 五源全核；**实现中(`@cap-memory-mn`)** |
| N. 记忆、用户画像与 Star Map | 5 | 0 | 0 | 2 | 3 | 0 | 0 | 五源全核；**实现中(`@cap-memory-mn`)** |
| O. 定时任务与自动化 | 4 | 0 | 1 | 3 | 0 | 0 | 0 | 五源全核（盲审发现写总闸关闭 `BLIND-01`）；**修复中(`@unwire-cron-relay`)** |
| P. 消息渠道与第三方服务 | 11 | 0 | 0 | 0 | 11 | 0 | 0 | 五源全核；**实现中(`@channels-agents-ip` + `@files-voice-sys-ku`)** |
| Q. Git、代码审查与工作树 | 5 | 0 | 0 | 2 | 3 | 0 | 0 | 五源全核；**实现中(`@devops-qrs`)** |
| R. 内置终端 | 4 | 0 | 0 | 0 | 4 | 0 | 0 | 五源全核；**实现中(`@devops-qrs`)** |
| S. 系统管理与诊断 | 5 | 0 | 0 | 1 | 4 | 0 | 0 | 五源全核；**实现中(`@devops-qrs`)** |
| T. 用量、统计与成本 | 3 | 0 | 0 | 2 | 1 | 0 | 0 | 五源全核；**实现中(`@devops-qrs` + `@unwire-cron-relay`)** |
| U. 语音、系统集成与快速输入 | 6 | 0 | 0 | 5 | 1 | 0 | 0 | 五源全核；**实现中(`@files-voice-sys-ku` `#43`)** |
| V.1 连接器上游能力与设备工具 | 11 | 0 | 0 | 8 | 3 | 0 | 0 | 五源全核；执行器实现中(`@upstream-connector`)，后台/生命周期待认领 |
| V.2 授权与自主执行 | 5 | 0 | 0 | 4 | 1 | 0 | 0 | 五源全核；**实现中(`@connector-v2`)** |
| V.3 文件访问与共享 | 4 | 0 | 0 | 3 | 1 | 0 | 0 | 五源全核；存储实现中(`@upstream-connector`)，全应用权限路由待认领 |
| V.4 最低自然语言验收集 | 7 | 0 | 0 | 0 | 7 | 0 | 0 | 五源全核（含 `DISC-08` 协议界定），待接线后真实模型验收 |
| W. 外观、主题与个性化 | 4 | 0 | 0 | 3 | 1 | 0 | 0 | 五源全核；**完码待验(`@tech-audit` `#47`)** |
| X. 首次使用与功能发现 | 3 | 0 | 0 | 1 | 2 | 0 | 0 | 五源全核；**完码待验(`@tech-audit` `#47`)** |
| H-TECH 技术栈与 API 34+ 基线 | 4 | 0 | 0 | 3 | 1 | 0 | 0 | 五源全核；**T0(`#29`)+T1(`#39`) 完码待验**，T2/T4/T5/T6 排队 |
| H-HIST 仓库历史与 PR 对账 | 2 | 0 | 2 | 0 | 0 | 0 | 0 | 五源全核（0 遗漏提交，待终审签收） |
| H-RESTR 第八章限制复查 | 18 | 0 | 0 | 3 | 15 | 0 | 0 | 五源全核；核心限制消除中，剩余 6 项生命周期墙归后台服务卡 |
| H-PROMPT 第六章提示词与自主性 | 2 | 0 | 2 | 0 | 0 | 0 | 0 | 静态 PASS；`boot.py` 修复中，待原版抓包实测 |
| H-UX 第五章交互与 R15 性能 | 3 | 0 | 0 | 3 | 0 | 0 | 0 | 五源全核；**R15 完码待验(`@perf-r15` `#45`)** |
| DISC 四路源码审计新增发现 | 15 | 0 | 1 | 2 | 10 | 2 | 0 | `#14`/`#21`/`#26`/`#27` 15 项（含 2 项经证实的上游/平台限制） |
| BLIND 第 1 轮独立盲审增量 | 12 | 0 | 0 | 0 | 12 | 0 | 0 | `#41` 独立盲审 12 项（9 项已派发修复中，3 项待下一批派发） |
| **合计** | **243** | **0** | **18** | **94** | **129** | **2** | **0** | **五源全核；6 片独立代码复审 CLEAN 待跑测 + 8 轨收口 + 剩余 2 块核心补齐** |

### 1.1 双向覆盖核对检查点

- **原始需求 → 矩阵**：`desktop-feature-parity.md` A–X 全 24 组 + V.1–V.4 + Ch.5–8/补充节 → **216 项** + 四路审计 **`DISC-01`..`DISC-15`**（15 项）+ 第 1 轮无清单盲审 **`BLIND-01`..`BLIND-12`**（12 项）= **243 项**（100% 唯一编号，100% 采用六种官方状态）。
- **既有交接 → 矩阵**：全部 **R01–R28**（28 项）与 **U01–U22**（22 项）在第 3 节双向映射，全部保留原验收缺口。
- **矩阵 → 实现（当前 6 片独立复审 CLEAN + 6 片完码待复审 + 4 轨修复/编码中）**：
  - **独立代码复审 CLEAN，待 `@integrator` 跑测签发 `VERIFIED`（6 片）**：
    1. `@android-audit`（`#44`/`#73` → `@verifier-2` `#91` CLEAN）：Section F 提问时间轴 + Section E 自动归档与显式斜杠命令（8 文件）
    2. `@upstream-desktop`（`#48`/`#76` → `@verifier-2` `#91` CLEAN）：Sections A（Multi-GW/SSH/Cloud）+ B（Account & Plan / 24 码账单恢复）（7 文件）
    3. `@tech-audit`（`#47`/`#77` → `@verifier-2` `#91` CLEAN）：Sections W（14 主题/OKLCH/ThemePack v2/VS Code `.vsix`）+ X（Onboarding/Discovery）（11 文件）
    4. `@web-comment-l`（`#46`/`#78` → `@verifier-2` `#91` CLEAN）：Section L 网页预览多文件/多标签 + GeckoView WebExtension 实时批注（10 文件）
    5. `@cmd-palette-g`（`#54`/`#82` → `@verifier-3` `#84` CLEAN）：Section G 全局命令面板 + Section H 15 类错误恢复与 Retry-After 调度器（8 文件）
    6. `@connector-v2`（`#52`/`#85` → `@verifier-3` `#88` CLEAN）：Section V.2 正交持续自主授权 + Ch.8 核心限制消除（8 文件）
  - **完码/修完待复审（6 片）**：`@api34-cleanup`（`#29` T0 58 文件 + `#87` LocalModels/BotScreen/HostedConnectors 9 文件）、`@tech-audit`（`#39` T1 依赖+CI 5 文件）、`@perf-r15`（`#45`/`#62` R15 性能 9 文件）、`@upstream-connector`（`#69`/`#89` V.1+V.3 13 文件）。
  - **审查整改 / 编码中（6 轨）**：`@providers-cd`（C+D+`boot.py` 57/57 Python PASS，按 `#81` 整改中）、`@devops-qrs`（Q+R+S+T，按 `#90` 整改中）、`@channels-agents-ip`（I+J+P，按 `#83` 整改中）、`@cap-memory-mn`（M+N，按 `#86` 整改中）、`@unwire-cron-relay`（`#42` Relay `/activity`&`/wake` + WS 反向请求 + Cron 写总闸与 26 字段 + `ApprovalCard` + 媒体/PDF + 死屏解封 + LAN `http://`）、`@files-voice-sys-ku`（`#43` Section K + Section U Live Voice/系统集成/重启闹钟 + Vault/`.env`/YAML/Rollback/Webhooks）。
  - **尚待派发的 2 块独立非重叠核心缺口 + 统一接线/技术栈 Phase 2**：
    - **Card A（Section E 剩余 + `HermesFeatures.kt`）**：`E-10`/`U19` `prompt.history.{list,add}` 跨端输入历史、`E-03` 消息就地编辑、`E-05` 手动已读未读、`E-07` 会话批量整理、`E-12`/`E-13` `display.busy_input_mode` + `prompt.resume_queue` 持久队列恢复、`E-14` 四层停止粒度、`BLIND-08` `HermesFeatures.kt` 由版本号硬判改真实能力标志探测。
    - **Card B（Connector 后台执行服务 + 剩余 Ch.8 生命周期墙 + T5 WorkManager 迁移 + 全应用 `SystemPermissionRouter`）**：待 `#29` 合入后重构 `PhoneLock.kt`、`MobileActionChat.kt`、`MobileSharingPanel.kt`、`MobileSharingSession.kt`、`RelayJobs.kt`、`AndroidUpdates.kt`、`ListeningViews.kt:183`（`DISC-03`），落地按授权后台连接器服务、WorkManager 2.12.0 迁移、统一全应用系统授权直达与 `onResume` 自动检测（`V3-02`）、宿主机防休眠区分控制（`U-06`），消除离开即停/锁屏全撤/30s 冷等与强制新会话指引。
    - **Card D（主入口接线与渐进式导航集成冲刺）**：在 `#29` + `#39` 与已验切片提交后，由单一负责人更新 `MainActivity.kt`（含清除 5 处 `allowItemWrites = false` 总闸 `BLIND-01`）、`AndroidManifest.xml` 与 Ch.5 渐进式导航树，确保所有新模块真实可达。
    - **Card E（技术栈 Phase 2 + 发布硬化）**：T2（Kotlin `2.5.0` + ktlint `15.0.1`）、T4（`targetSdk 34→35→36`）、T6（`phone-shell`/`relay` 锁定与 `boot.py` 双架构载荷重建）、`BLIND-12` Release R8/Minify 评估与 i18n 规划 + 第 2 轮独立完整性复核与十层验收。

---

## 2. 规则、字段组、限制来源与十层验证图例

- **六种唯一功能状态（第十二章）**：`完整实现且验收通过`｜`已实现但仍待验证`｜`部分实现`｜`尚未实现`｜`经证实的平台或上游限制`｜`需要用户提供的外部资源或授权`。严禁使用非正式状态词；未通过编译+单测+独立审查的在途代码不得升格为 `已实现但仍待验证`。
- **七大必填字段组（第三章 3.2）**：身份与来源 / 实际契约 / 适用条件 / Android 现状与限制 / 方案与依赖 / 验收与十层简报 / 跟踪。
- **第八章限制来源**：`R-SRC-1` Android OS｜`R-SRC-2` Hermes 上游｜`R-SRC-3` 官方协议｜`R-SRC-4` 第三方平台｜`R-SRC-5` 分发渠道｜`R-SRC-6` 用户策略｜`R-SRC-7` 客户端自设（须消除或可配）｜`R-SRC-8` 未解工程问题（须消除）。
- **第十一章十层验证**：`L01` 源码｜`L02` 编译｜`L03` 单元｜`L04` 集成｜`L05` 模拟器(API 34+)｜`L06` 原版 Hermes｜`L07` 真实模型｜`L08` 外部服务｜`L09` 真机(ARM64)｜`L10` Release。记号：`PASS` / `FAIL` / `UNV` / `N/A` / `SYNTH`。

---

## 3. 既有交接编号（R01–R28 / U01–U22）双向映射表

### 3.1 产品要求（R01–R28）

| 原编号 | 优先级 | 核心目标摘要 | 映射矩阵编号 | `501ce46` 基线状态 | 已知主要待核/缺口 |
| --- | --- | --- | --- | --- | --- |
| R01 | P0 | 重写独立编辑；恢复前比较文字/图片/引用，取消保留现稿，改稿重确认 | `E-03`, `E-04` | `已实现但仍待验证` | 需目标提交设备/原版回归 |
| R02 | P0 | 撤权只暂停原 Bot 待发并保留内容；复权后用户核对手动继续 | `H-02`, `H-04`, `V2-01`, `V2-04` | `已实现但仍待验证` | 需随 `@connector-v2` 验证复权零自动补发 |
| R03 | P0 | 重要提示跟随原会话；可轮换查看未决停止；已解决不再弹出 | `E-14`, `J-02` | `已实现但仍待验证` | 需目标提交设备回归 |
| R04 | P0 | 暂停/停止/锁屏/撤权拦截旧操作；恢复重核身份与许可；文件写改名中断恢复 | `E-14`, `H-04`, `V1-07`, `V1-11`, `V2-01`, `V2-04`, `V3-01`, `V3-04`, `U-04` | `已实现但仍待验证` | 六项复核待核：途中停/锁/撤权与改名中断冷开；6 MiB/单件限归 `H-RESTR-13` |
| R05 | P1 | 气泡按本次选择插话或排队，只发本次输入；拒绝可取回，回执不明先核对 | `E-12`, `U-04` | `已实现但仍待验证` | 需设备与原版回归 |
| R06 | P1 | 断线暂停本机待发；重连后仅允许手动重试停止仍在运行的原任务 | `A-07`, `E-14`, `H-02` | `已实现但仍待验证` | 需断线原版实测 |
| R07 | P1 | 列表/侧栏/聊天菜单归档可撤销；连续操作按发起顺序保留最近一项 | `E-07` | `已实现但仍待验证` | 需目标提交设备回归 |
| R08 | P1 | 导入先检查图片，缩小/标注/转码提示发副本，保留相册原图 | `E-15` | `已实现但仍待验证` | 需真机相册回归 |
| R09 | P1 | 待发/已发/工作台长图可缩放、滚动、翻页并按图恢复阅读位置 | `E-01` | `已实现但仍待验证` | 需长图设备回归 |
| R10 | P1 | 分清旧服务/离线/无权限；不可用项置灰并限快捷入口，重连重判 | `A-06`, `H-01` | `已实现但仍待验证` | 随 `@cmd-palette-g` 扩展 8 层 28+ 失败码体系；`HermesFeatures.kt` 待改能力标志（`BLIND-08`） |
| R11 | P1 | 区分模型与思考档已选/待切换/已生效/未知；迟到回执不撤新选 | `D-01`, `D-04` | `已实现但仍待验证` | 随 `@providers-cd` 补齐每模型独立偏好记忆 |
| R12 | P1 | 气泡稿按账号/Bot/原会话隔离，重开可取回或丢弃，不自动发送 | `E-04`, `U-04` | `已实现但仍待验证` | 需进程回收复测 |
| R13 | P1 | 支持时给运行中任务补图，提交前复核上传对象与插话轮次 | `E-12` | `已实现但仍待验证` | 需原版运行态复测 |
| R14 | P1 | 只计有权查看的结果与请求；去重；浏览列表不代读；保留新提醒 | `E-05`, `J-02`, `J-03`, `V1-10` | `已实现但仍待验证` | 六项复核待核：双机同预览不同回复、静默/迟到/压缩/侧栏遮挡与 48 条候选上限 |
| R15 | P1 | 长回复期间打字/待答/翻读/回底流畅；减少长历史首屏与流式慢帧 | `E-01`, `E-05`, `H-UX-03` | **`部分实现`** | `@perf-r15` 已完码（`#45`，9 文件含 8 组单测）待 `@verifier-1` + `@integrator` 验通及中文/分屏/大字整包实测 |
| R16 | P1 | 分开记录附件上传、消息提交与回执；未交出保留输入，可能送达先核对 | `E-15`, `H-02` | `已实现但仍待验证` | 盲审发现 `NativeAttachmentUpload.kt:82` 缺 `media.attach_bytes`/`pdf.attach`（`BLIND-07`，修复中） |
| R17 | P1 | 切环境和升级保留原资料，按站点/账号/Bot 隔离，归属不明旧稿单独取回 | `A-02`, `A-03`, `C-04`, `I-02` | `已实现但仍待验证` | 需 ARM64 真机从 `v1.0.8-46`/`47` 覆盖升级回归 |
| R18 | 保留 | 默认「窗光」主题，正文优先，左会话右任务，保留减弱动效与文字状态 | `W-01`, `H-UX-02` | `已实现但仍待验证` | 随 `@tech-audit` `#47` 14 主题/ThemePack v2 兼容回归 |
| R19 | 保留 | 断线后接着显示回答，按段内字符保留阅读位置，回底才恢复跟随 | `E-05`, `H-UX-03` | `已实现但仍待验证` | 随 `@perf-r15` `#45` 同步不变量单测与设备回归 |
| R20 | 保留 | 各入口回原讨论，单条结果只读该项；标明操作设备，位置不明不猜测 | `J-01`, `J-02`, `J-03` | `已实现但仍待验证` | 随 `@channels-agents-ip` 与 `@unwire-cron-relay` 解封死屏对齐 |
| R21 | 保留 | 围绕所选消息引用/定位/分享（可选图文、预览、隐藏称呼或取消） | `E-03` | `已实现但仍待验证` | 需目标提交设备回归 |
| R22 | 保留 | 回复下和工作台找回并保存原件；同份去重、同名异件分别保留 | `K-04`, `K-05` | `已实现但仍待验证` | 六项复核待核：目标包直连隔离原版校验双处保存字节与全异常恢复 |
| R23 | 保留 | 首条草稿分开留存；主动再发同文算新消息；区分送达待核/未存/结束异常 | `E-04`, `E-15` | `已实现但仍待验证` | 需断线与重启回归 |
| R24 | 保留 | 新会话采用 Bot 默认模型与思考档，手选值跟随当前草稿 | `D-01`, `D-02`, `I-02` | `已实现但仍待验证` | 需与全局/会话/子代理分离核对 |
| R25 | 保留 | 相册/拍照/外部分享先确认对象，可逐图移除；返回重查原会话和群成员 | `E-15`, `U-03` | `已实现但仍待验证` | 相机实拍与跨应用分享需真机复测 |
| R26 | 保留 | 气泡沿用原私聊，可主动听写，点发送才提交；关气泡不停任务，锁屏/退出/失效移除 | `U-01`, `U-04` | `已实现但仍待验证` | 与 `H-RESTR-05` 锁屏策略解耦（气泡移除不盲撤后台持续能力） |
| R27 | 保留 | 按任务授权，说明范围/设备/剩余时间；摘录先预览再选会话，用户决定发送 | `V2-01`, `V2-02`, `V2-04` | `已实现但仍待验证` | 随 `@connector-v2` 扩展至全 5 档持续授权 |
| R28 | 保留 | 同应用切本机与远端，保留原版 1.0.0 基础聊天与恢复，更新提醒留设置 | `A-01`, `A-03`, `A-06`, `A-12` | `已实现但仍待验证` | 需 ARM64 升级与本机/远端切换复测 |

### 3.2 上游整合（U01–U22）

| 原编号 | 优先级 | 目标与适用条件 | 映射矩阵编号 | `501ce46` 基线状态 | 已知主要待核/缺口 |
| --- | --- | --- | --- | --- | --- |
| U01 | P1 | 归档后立即撤销，提示消失后仍可从归档列表恢复 | `E-07` | `已实现但仍待验证` | 需隔离原版回归 |
| U02 | P1 | 已建私聊在「会话任务 → 服务器队列」按能力改写移队尾或转插话 | `E-12`, `E-13` | `已实现但仍待验证` | 补齐 `prompt.resume_queue` 与持久暂停队列（Card A） |
| U03 | P1 | 重连后只停原任务，换号/失权/换轮后旧请求失效 | `E-14`, `H-04` | `已实现但仍待验证` | 需隔离原版回归 |
| U04 | P1 | 引用已保存消息并跳回原文；旧服务可选文字引用，原文失效不猜目标 | `E-03` | `已实现但仍待验证` | 需隔离原版与旧服回归 |
| U05 | P1 | 运行中选图并明确选「本轮插话」，不自动交给下一轮 | `E-12` | `已实现但仍待验证` | 需原版运行态联调 |
| U06 | P1 | 同连接/账号/Bot 合并恢复多段会话，逐段核对并隔离失效项 | `E-04` | `已实现但仍待验证` | 需隔离原版回归 |
| U07 | P1 | 手动翻上文后保持阅读位置，回底才自动跟随 | `E-05` | `已实现但仍待验证` | 随 `@perf-r15` `#45` 同步回归 |
| U08 | P1 | 支持时报告前台可见会话，后台/锁屏/换号撤下；在场不代已读 | `E-05` | `已实现但仍待验证` | 需双端实测 |
| U09 | P2 | 工作台保存暂停计划，核对原安装/Bot/草稿后显式确认启用 | `O-01`, `O-02`, `BLIND-01` | **`部分实现`** | 盲审发现 `allowItemWrites=false` 阻断 Cron 写操作（`BLIND-01`），`@unwire-cron-relay` 修复中；另需关调度原版 8 类边界实测 |
| U10 | P2 | 工作台按服务组件导出可信报告为 Word 或 PDF，保留原文和新文件 | `K-04` | `已实现但仍待验证` | 需目标包直连隔离原版验证 |
| U11 | P2 | 「会话任务 → 当前目标」查看步骤与等待条件，按权限暂停/修改/恢复 | `E-02`, `E-11` | `已实现但仍待验证` | 对齐 `/goal` 全 12 子命令 |
| U12 | P2 | 指定项目共享给哪些 Bot，保存后回读；无权/不全/已归档只读 | `I-03` | `已实现但仍待验证` | 对齐 v1.0.8 `projects.*` 全 14 RPC |
| U13 | P2 | 模型选择器按账号展示订阅额度、时间与限流状态，失败不切模型 | `B-02`, `C-05`, `D-03` | `已实现但仍待验证` | 6 个官方额度端点已锁定（`#27`）；完整 Account & Plan 见 Section B |
| U14 | P2 | 只把勾选附件交给指定任务，未选留草稿；文件类型按能力限制 | `E-12`, `K-05` | `已实现但仍待验证` | 需隔离原版联调 |
| U15 | P2 | 用纯文字新稿替代指定旧任务，分别核对两项结果，不明不停旧任务 | `E-13` | `已实现但仍待验证` | 对齐 `prompt.replace_queued` |
| U16 | P2 | 「消息与会话」逐机登记，离应用补收完成/审批/追问；隐藏正文，点击回原会话 | `V1-09`, `V1-10`, `V1-11`, `BLIND-04` | `已实现但仍待验证` | 六项复核待核；盲审发现 `relay/server.py` 缺 `/activity` & `/wake`（`BLIND-04`，`@unwire-cron-relay` 修复中） |
| U17 | P2 | 设备日历、提醒、倒计时完整操作与参数、范围内自主连续执行 | `V1-01`, `V1-02`, `V1-05`, `V2-02`, `V2-03`, `BLIND-05` | **`部分实现`** | `@connector-v2` + `@upstream-connector` 实现中；含 `DISC-08` 上游协议界定与 `BLIND-05` 防 scope 抖动/重启闹钟恢复 |
| U18 | P3 | 任务结束且草稿为空/无附件/待办时，点同轮建议只填稿 | `E-09` | `已实现但仍待验证` | 对齐 `prompt.suggestion` 事件回归 |
| U19 | P3 | 跨终端输入历史的读取、采集与同步 | `E-10` | **`尚未实现`** | 上游 RPC 已锁定为 `prompt.history.list` / `prompt.history.add`（归 Card A） |
| U20 | P3 | 健康数据、联系人、持续授权及后台配置迁移 | `V1-03`, `V1-06`, `V1-11`, `V2-01` | **`尚未实现`** | T1 已引入 Health Connect 1.1.0；`@connector-v2` + `@upstream-connector` 实现中，后台迁移归 Card B |
| U21 | 保留 | 按原任务核对失联、审批期限与保存结果，分提示队列/回答/结束异常 | `E-15`, `H-01` | `已实现但仍待验证` | 需弱网与原版回归 |
| U22 | 保留 | 按模型声明开放持久思考；保留最近选择，重开核对实际模型与等级 | `D-04` | `已实现但仍待验证` | 随 `@providers-cd` 补齐 9 档推理与每模型记忆 |

---

## 4. 全量逐项覆盖矩阵（A–X 及 V.1–V.4）

### A. 登录、连接与服务器管理（`A-01`..`A-12`）

| 编号 | 身份与来源（名称/入口/来源/关联） | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状与限制（`#14`/`#41`） | 方案与依赖 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 负责人 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `A-01` | 多模式连接全景（本机、Dashboard/Webapp、Gateway、Cloud/Hosted、SSH、自托管、自定义地址）；原需求 A；关联 `R28` | Dashboard FastAPI（48 路由 + WS）、Canonical Local Gateway `hermes-gateway-v1`、Gateway HTTP `/v1/*`；4 认证插件 | API 34+；离线/联网/SSH/托管 | 缺 SSH、Hosted Cloud 启连与多 Gateway；`DashboardServerStore.kt:56` 阻断局域网/Tailscale `http://`（`BLIND-08`） | `@upstream-desktop` 实现 Cloud/Multi-GW/SSH；`@unwire-cron-relay` 解封私有网段 `http://` | 逐模式真实建连、切回与恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中`<br>`部分实现`<br>`@upstream-desktop` / P0 |
| `A-02` | 身份与存储作用域严格隔离（Nous/提供商/Dashboard/实例/SSH/手机配对）；原需求 A；关联 `R17` | 各类凭据独立命名空间；`public_registry()` 永不外泄密钥/Headers | API 34+；多账号/多站点 | `AccountStorageScope.kt`、`AccountLibrary.kt`、`NativeCredentialStore.kt` 已实现站点/账号/Bot 隔离 | 扩展至 SSH 密钥、Cloud 实例与多凭据池 | 多号多站并行切换零串读串写 + 升级迁移；L01:`PASS` L02-10:`UNV` | `五源全核`<br>`已实现但仍待验证`<br>待验收 / P0 |
| `A-03` | 多服务器与多 Gateway 登记、编辑、删除与快速切换；原需求 A；关联 `R17, R28` | `GET/POST /api/gateway-connections`、`DELETE .../{id}`、`POST .../{id}/{primary,test}`、`GET/POST/DELETE .../{id}/oauth` | API 34+；多实例 | `DashboardServerStore.kt` 缺官方 `/api/gateway-connections` CRUD 与多 Gateway 管理 | **`@upstream-desktop` 正在实现** `GatewayConnectionClient/Screen.kt` | 多 Gateway CRUD + 切换保留草稿与阅读位；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中`<br>`部分实现`<br>`@upstream-desktop` / P1 |
| `A-04` | 单 Webapp 访问其他 Gateway（跨 Gateway 发现与代理切换）；原需求 A | `/api/gateway-connections/*` + `/api/webapp-access/{status,start,stop,restart}` + `/api/webapp/{window-ticket,socket-ticket}` | Webapp / 多 Gateway | `501ce46` 完全缺失 | **`@upstream-desktop` 正在实现** 跨 Gateway 管理与切换 | 单登录切换操作多个后端 Gateway；L01:进行中 L02-10:`UNV` | `五源全核/实现中`<br>`尚未实现`<br>`@upstream-desktop` / P2 |
| `A-05` | 默认/最近使用服务器与启动连接策略（含恢复上次聊天开关）；原需求 A、五 | `POST /api/gateway-connections/{launch-mode,last-used}` + 本地启动策略偏好 | API 34+；冷启/重建 | `501ce46` 缺启动默认服务器策略配置项 | **`@upstream-desktop` 正在实现** 启动策略与最近使用同步 | 冷启命中策略且不闪跳、不覆盖新操作；L01:进行中 L02-10:`UNV` | `五源全核/实现中`<br>`尚未实现`<br>`@upstream-desktop` / P1 |
| `A-06` | 连接状态、延迟、可用性、能力发现与服务端版本兼容性；原需求 A；关联 `R10, R28` | `GET /api/status`、`/api/health`、`runtime.describe`、`client.hello`、`POST .../test` | 全部连接模式 | `HermesFeatures.kt` 按原始 semver patch 门控而非能力标志（`BLIND-08`）；缺显式 RTT 延迟 | `@upstream-desktop` 补探测；Card A 重构 `HermesFeatures.kt` | 离线/旧服/无权分明，重连自动重判；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中`<br>`部分实现`<br>`@upstream-desktop` + Card A / P1 |
| `A-07` | 自动/手动重连、断线恢复、凭据更新、退出登录与移除连接；原需求 A；关联 `R06` | `/auth/native/refresh`、`POST /auth/logout`、`POST /api/auth/ws-ticket`（30s 单次）、退避重连 | 全连接模式 | `HermesLoginProtocol.kt` + `NativeGateway.kt` + `ServerManagement.kt` 已接通 | 复核慢响应不覆新态与移除解绑提醒 | 断网/改凭据/退登后状态准确零残留；L01:`PASS` L02-10:`UNV` | `五源全核`<br>`已实现但仍待验证`<br>待验收 / P0 |
| `A-08` | Nous 与适用 OAuth 原生登录（Custom Tabs / 回环回调自动返回）；原需求 A | `/auth/native/authorize`（RFC 8252 回环，600s pending / 120s code）；`nous` + `self_hosted` OIDC + 提供商 OAuth | API 34+；Custom Tabs 1.10.0 | `LoginTabs.kt` 覆盖远端登录与 4 个本机设备码提供商；保留 `startActivityForResult` 直至上游支持 Auth Tab | 随 `@providers-cd` 扩展更多 OAuth 提供商走统一 Custom Tabs | 发起→授权→自动返回→换票→恢复原操作闭环；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中`<br>`部分实现`<br>`@providers-cd` 协管 / P0 |
| `A-09` | 外部登录异常、取消、拒绝、超时、旧回执、多账号、进程重建与降级；原需求 A | 取消/拒绝不污染原态、旧 state 拒绝、重建不存 PKCE、无 Custom Tabs 降级 | API 34+；Chrome 113+ 转发差异 | `LoginTabs.kt` 已实现核心防护；隔离 HTTPS 与真机待实测 | 纳入统一设备回归验证 | 隔离 HTTPS + 模拟器 + 真机覆盖全部异常分支；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核`<br>`已实现但仍待验证`<br>待设备验收 / P0 |
| `A-10` | SSH 连接接入（密钥/认证/通道、权限与终端/Gateway 协作）；原需求 A、R | `GET/POST/DELETE /api/gateway-connections/{id}/ssh`、`GET /api/ssh/ownership`、SSH 隧道配置 | API 34+；远端 SSH 主机 | `501ce46` 完全缺失 | **`@upstream-desktop` 正在实现** SSH 主机/隧道配置与管理 | 隔离 SSH 主机建连、断线重连与密钥管理；L01:进行中 L02-10:`UNV` | `五源全核/实现中`<br>`尚未实现`<br>`@upstream-desktop` / P2 |
| `A-11` | 官方 Cloud / Hosted Plan 实例发现、状态与连接管理；原需求 A、B | `GET /api/cloud/machines`、`POST .../refresh`、`GET /api/cloud/agents`、`POST /api/cloud/agents/{id}/{start,connect,token}`（`cloud_agents:manage`） | 联网；可选 Nous 账号 | `MultiServerAndCloudClient.kt:362-386` 仅只读并显式禁止 `/start`/`/token`/`/connect`（`DISC-07`） | **`@upstream-desktop` 正在解除只读墙**并接通全部 Cloud 启连接口 | 隔离/真实 Cloud 实例发现→启动→连接→异常恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中`<br>`部分实现`<br>`@upstream-desktop` / P1 |
| `A-12` | 本机运行环境（Local Gateway）独立运行、配置继承与原版 1.0.0 兼容；原需求 A；关联 `R28` | 本机启动/停止、继承原版配置（已删 12 轮上限）、无 Nous 独立运行、1.0.0 基础聊天 | API 34+ ARM64/x86_64；离线可用 | `PhoneGateway.kt` + `boot.py` 已接通；`@providers-cd` 正在修复 `boot.py` 误禁 `tool_search` 与单一 `api_mode`（`DISC-01`） | 修复 `boot.py` 后重建双架构载荷并实测 | 本机冷启、发送、切远端再切回、1.0.0 回归；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核`<br>`已实现但仍待验证`<br>`@providers-cd` 协管 / P1 |

### B. Account & Plan 账号与套餐（`B-01`..`B-07`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `B-01` | Nous 账号信息、登录/订阅状态、跨设备一致性、重登/退出/切换；原需求 B | `GET /api/portal`、`GET /api/auth/me`、scopes `inference:invoke`/`billing:manage`/`cloud_agents:manage`、`free_tier.*` | 可选；不强绑本机/自托管 | 仅读 `/api/auth/me` | **`@upstream-desktop` 正在实现** `AccountBillingClient/PlanScreen.kt` | 登录→资料→重登→切换→退出，不破坏未绑定路径；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `B-02` | Free/付费套餐、有效期、订阅/充值额度、余额、重置时间、消耗记录与限制；原需求 B；关联 `U13` | `usage.bars`（双条美元 `plan_bar`+`topup_bar`）+ `plan_usage.kind === 'usage_window'` + `billing.state` + `subscription.state` | 已登录 Nous 或具额度接口实例 | 仅模型选择器简略窗口 | **`@upstream-desktop` 正在实现** 双条美元 + 使用窗口总览 | 核对隔离/真实接口返回全部数值与重置倒计时；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `B-03` | 额度不足处理入口与上下文引导；原需求 B、H | 闭环 24 码拒付恢复映射（`login\|portal\|reconnect\|retry\|step_up\|none`），可重试错误复用 `idempotency_key` | 聊天/任务触发限额 | 缺失 | **`@upstream-desktop` 正在实现** 24 码精确恢复路由 + 联动 `H-01/02` | 触发各拒付码→命中准确恢复动作→返回刷态；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `B-04` | 套餐查看、比较、升级与订阅管理；原需求 B | `GET/POST/PUT/DELETE /api/billing/subscription/*`、`subscription.*` RPC、Portal 回调同步 | 已登录 Nous；外部 Portal | 缺失 | **`@upstream-desktop` 正在实现** 预览/变更 + Custom Tabs Portal 同步 | 发起/取消/失败/成功回刷验证；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `B-05` | 一次性购买额度（Top-up / Credits）；原需求 B | `POST /api/billing/charge`（幂等 `amount_usd`，202 `{chargeId}`）、`GET .../charge/{id}`、`billing.{charge,charge_status}` | 已登录 Nous | 缺失 | **`@upstream-desktop` 正在实现** 幂等充值 + 轮询 + Portal 回退 | 隔离 Mock + 外部支付单列资源验收；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `B-06` | 自动充值开关与触发阈值配置；原需求 B | `PATCH /api/billing/auto-top-up`、`PATCH /api/billing/keep-going-on-credits`、`billing.{auto_reload,keep_going_on_credits}` | 已登录 Nous | 缺失 | **`@upstream-desktop` 正在实现** 原生开关阈值表单 + 风险明示 | 开关/改阈值后服务端回读一致；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `B-07` | 支付方式、当月消费、月度支出上限、Step-up 验证及进度；原需求 B | `GET /api/billing/state`、`billing.step_up`、Portal 支付与上限管理 | 已登录 Nous | 缺失 | **`@upstream-desktop` 正在实现** 消费进度、Step-up 与 Portal 回刷 | 查看消费、触发 Step-up/上限管理回刷；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### C. 主流 AI 与云服务提供商（`C-01`..`C-31`）

#### C.0 提供商通用框架（`C-01`..`C-05`）

| 编号 | 身份与来源 | 实际契约（`#26`/`#27` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `C-01` | 官方提供商全量注册表（T1 内置 37 / T2 官方插件 / T3 `models.dev` / T4 自定义）；原需求 C | 解析梯 + 额外 19 家官方 T1 见 `DISC-10` | 全模式 | 本机 4 OAuth + 6 模板；远程未暴露 | **`@providers-cd` 正在实现** `ProviderCatalog.kt`（严格 T1–T4 标注） | 注册表与 `v1.0.8` 逐项一致；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `C-02` | 专属预设接入表单与必要参数引导；原需求 C | `/api/providers/custom-endpoints/*`、`api_mode: chat_completions\|anthropic_messages\|codex_responses`、Region/Project/Deployment/API Version | 本机与远端 | `boot.py:41,100` 强制 `chat_completions`（`DISC-01`） | **`@providers-cd` 正在修复** `boot.py` + `ProviderManagementScreen.kt` | 每家主流接入仅填必填项直通；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `C-03` | 模型列表发现、手动添加模型与能力识别；原需求 C | OpenAI `/models`、Anthropic `/v1/models` 分页、Ollama `/api/tags`+`/api/show`、LM Studio `/api/v1/models`+`/load`、`llamacpp` `/api/local-models/*` | 本机与远端 | 仅 `ProviderModels.kt:39` 特判 Anthropic Header | **`@providers-cd` 正在实现** 多协议发现 + 手动增补 | 自动发现、手动加模型、能力识别准确；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `C-04` | 多账号与多凭据池管理；原需求 C；关联 `R17` | `/api/credentials/pool/*`、`/api/providers/oauth/{id}/accounts[/{entry_id}]` | 本机与远端 | `ProviderVault.kt` 缺同提供商多账号池与远程管理 | **`@providers-cd` 正在实现** 多凭据池与 OAuth 多账号切换 | 同提供商多凭据共存、切换与隔离；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `C-05` | 配置与服务健康检查、额度用量读取、默认模型、诊断与失效恢复；原需求 C；关联 `U13` | `POST /api/providers/[custom-endpoints/]validate`；**上游仅 6 家有真实额度端点**（`nous`/`openai-codex`/`anthropic` OAuth/`openrouter`/`opencode-go`/`google-ai-ultra`） | 联网/LAN/本地 | 仅模型选择器读部分额度；无提供商卡片诊断与失效就地恢复 | **`@providers-cd` 正在实现** 连通校验、真实 6 源额度与失效恢复 | 错 Key/过期 OAuth/断网精准诊断并修复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |

#### C.1 逐家提供商核实与接入清单（`C-06`..`C-31`，26 家候选全部源码核实，均由 `@providers-cd` 实施中）

| 编号 | 提供商名称 | 官方层级（`#27`） | 上游精确契约（ID / 认证 / Endpoint / `api_mode` / 发现 / 额度） | Android 现状 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `C-06` | OpenAI | **T1** | `openai-api`（**强制 `codex_responses`**，`service_tier`）+ `openai-codex`（OAuth，**有额度** `/usage`）；旧别名 `openai` 映至 `openrouter` | 本机有 OAuth+模板，错用 `chat_completions`，缺远程管理 | `五源全核/实现中` / `部分实现` / P1 |
| `C-07` | Anthropic | **T1 + T2** | `anthropic`（API Key 或 `sk-ant-oat01` OAuth，`anthropic_messages`，`/v1/models` 分页；OAuth **有额度** `/api/oauth/usage`）+ T2 插件 `claude-subscription-directsdk-experimental` 0.5.7 | 仅 `/v1` 模板，`boot.py` 锁 `chat_completions` | `五源全核/实现中` / `部分实现` / P1 |
| `C-08` | Google Gemini | **T2**（官方 `google` 1.2.0） | 已剥离 core：`gemini`（Key，`generativelanguage.googleapis.com/v1beta`，`thinking_config`）+ `google-ai-ultra`（OAuth，**有额度** `getUsagePerUserQuota`） | 仅 `/v1beta/openai` 模板 | `五源全核/实现中` / `部分实现` / P1 |
| `C-09` | Vertex AI | **T1** | `vertex`（OAuth2 SA JSON/ADC，动态 `aiplatform.googleapis.com` 需 `project_id`+`region`，`chat_completions`，静态列表） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-10` | Azure OpenAI / Foundry | **T1** | `azure-foundry`（`api_key` 或 `entra_id`，必填 `base_url`，自动识别 3 种 `api_mode`，可选 `api-version`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-11` | AWS Bedrock | **T1** | `bedrock`（`aws_sdk` 链或 `AWS_BEARER_TOKEN_BEDROCK`→`custom:bedrock-mantle`，`region`+geo 前缀，`bedrock_converse`/`anthropic_messages`/`codex_responses`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-12` | xAI | **T1** | `xai`（Key，`api.x.ai/v1`）+ `xai-oauth`（设备码，`cli-chat-proxy.grok.com/v1`）；均 `codex_responses` | 有 `xai-oauth`，缺 Key 预设与 `codex_responses` | `五源全核/实现中` / `部分实现` / P2 |
| `C-13` | DeepSeek | **T1** | `deepseek`（Key，`api.deepseek.com/v1`，`chat_completions`，`thinking` 开关） | 有模板，缺远程管理与推理标签 | `五源全核/实现中` / `部分实现` / P1 |
| `C-14` | OpenRouter | **T1** | `openrouter`（`sk-or-` Key 或 PKCE OAuth，`openrouter.ai/api/v1`，公开 `/models`，**有额度** `/credits`+`/key`） | 有模板，缺 OAuth 与额度端点 | `五源全核/实现中` / `部分实现` / P1 |
| `C-15` | Groq | **T3**（`models.dev`+catalog） | `groq`（`models.dev` `api` 为空，需显式预设 `https://api.groq.com/openai/v1` + `GROQ_API_KEY`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-16` | Mistral | **T3**（`models.dev`） | `mistral`（非内置 LLM 插件，`models.dev` `api` 为空，需 `https://api.mistral.ai/v1`；STT/TTS 内置） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-17` | Together AI | **T3**（`models.dev`+catalog） | `togetherai`（非内置插件，`models.dev` `api` 为空，需 `https://api.together.xyz/v1`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-18` | Fireworks AI | **T1** | `fireworks`（Key，`https://api.fireworks.ai/inference/v1`，`chat_completions`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-19` | SiliconFlow（硅基流动） | **T3**（`models.dev`） | `siliconflow` / `siliconflow-cn`（Global/CN URL，`chat_completions`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-20` | 阿里云百炼（DashScope） | **T1** | `alibaba[_cn]`/`alibaba-coding-plan[_cn]`/`alibaba-token-plan[_cn]` + `qwen-oauth`（多地域与套餐 URL，`chat_completions`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-21` | 火山引擎（Volcengine） | **T3**（`models.dev`） | `volcengine`/`volcengine-coding-plan`/`byteplus`（`ark.cn-beijing.volces.com/api/v3` 等，支持 `ep-...` 接入点） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-22` | 腾讯云（Tencent Cloud） | **T1** | `tencent-tokenhub`（`chat_completions`，默认 `reasoning_effort=high`，无健康检查）+ `tencent-tokenplan`（`anthropic_messages`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-23` | 百度智能云（Qianfan） | **T4**（仅自定义） | 不在核心/插件/`models.dev`；`custom:<name>` 配置 `https://qianfan.baidubce.com/v2` + 建议模型白名单 | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-24` | 智谱（Zhipu / GLM） | **T1** | `zai`（按 4 URL 优先级自动探测 Coding/普通 × Global/CN，`chat_completions`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-25` | Moonshot / Kimi | **T1** | `kimi-coding[_cn]`；**`sk-kimi-` 自动路由 `api.kimi.com/coding` 强制 `anthropic_messages`**，`Accept-Encoding: gzip` | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-26` | MiniMax | **T1** | `minimax[_cn]`（Global/CN **`anthropic_messages`**）+ `minimax-oauth` | 有 `minimax-oauth`，缺 Key 地域预设与 `anthropic_messages` | `五源全核/实现中` / `部分实现` / P2 |
| `C-27` | Ollama | **T1(Cloud)+本机别名** | 本机 `ollama`（`/api/tags` + `/api/show` 探测 `thinking`）；Cloud `ollama-cloud`（`ollama.com/v1`） | 有本机模板，缺 `/api/tags` 原生发现与 Cloud 区分 | `五源全核/实现中` / `部分实现` / P1 |
| `C-28` | LM Studio | **T1** | `lmstudio`（`http://127.0.0.1:1234/v1`，原生 `GET /api/v1/models` + 按需 `POST /api/v1/models/load`） | 缺失 | `五源全核/实现中` / `尚未实现` / P2 |
| `C-29` | 自托管推理（llama.cpp/vLLM/Actual） | **T1** | 托管 `llamacpp`（18 个 `/api/local-models/*` 路由，另见 `BLIND-11`）、`actual`、`vllm`/`local`（TLS/CA/context_length） | 仅通用 URL 且锁 `chat_completions` | `五源全核/实现中` / `尚未实现` / P2 |
| `C-30` | OpenAI Compatible | **T1** | `custom`/`custom:<slug>`/`providers.<name>`（`chat_completions\|codex_responses`、`extra_headers`、`models`） | 缺自定义 Headers、`codex_responses` 与远程 CRUD | `五源全核/实现中` / `部分实现` / P1 |
| `C-31` | Anthropic Compatible | **T1** | `custom`/`providers.<name>`（`anthropic_messages`，`/anthropic` 自动识别，`/v1/models` 探测） | `boot.py` 强制 `chat_completions`，缺专属表单 | `五源全核/实现中` / `尚未实现` / P1 |

### D. 模型选择与推理（`D-01`..`D-08`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `D-01` | 会话即时切换模型与生效状态机；原需求 D；关联 `R11, R24` | `GET /api/model/{info,options,recommended-default}`、`POST /api/model/set`、`session.mutate(model\|reasoning)` | 全模式 | 已接通 | 与新偏好存储回归 | 快速连切+慢回执不回滚；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |
| `D-02` | 全局默认模型与会话级选择分离；原需求 D；关联 `R24` | `/model --global` vs `--session`、`BotProfilePreferences` 独立持久 | 全模式 | 已实现分离 | 回归改全局默认不覆盖进行中会话 | 新会话继承默认，旧会话保留手选；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |
| `D-03` | 模型选择器（收藏/最近/搜索/分组/能力/上下文/价格/额度限流）；原需求 D；关联 `U13` | `model.options(picker_usage=true)`、`models.dev` 元数据、`usage_multipliers` | API 34+ Bottom Sheet | 缺最近使用、上下文窗口、价格与倍乘系数标签 | **`@providers-cd` 正在实现** | 搜/藏/按能力筛选并核对真实额度价格；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `D-04` | 每模型独立推理强度、快速模式与偏好记忆；原需求 D；关联 `R11, U22` | 9 档推理（`none..persistent`）+ 5 档快速（`normal..ultrafast`）按模型记忆恢复 | 支持推理/快速模型 | 缺按模型记忆映射表与全 9/5 档 | **`@providers-cd` 正在实现** `ModelPreferencesStore.kt` | A→B→A 切回自动还原各自推理与快速档；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `D-05` | 推理块展示、缓存命中/失效影响提示与高级推理参数；原需求 D | `/reasoning [level\|show\|hide\|full\|clamp]`、MoA（`/api/model/moa`）、`extra_body` | 支持对应参数服务 | 缺缓存影响提示与 MoA / 高级参数配置 | **`@providers-cd` 正在实现** | 参数送达服务端并生效；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `D-06` | 模型回退策略（Fallback）与辅助依赖提示；原需求 D | `fallback_providers[]` + `fallback.min_switch_reset_seconds` | 支持 Fallback 服务 | 缺失 | **`@providers-cd` 正在实现** `ModelAdvancedClient/SettingsScreen.kt` | 主模型失败验证真实回退与依赖提示；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `D-07` | 子代理独立模型与路由配置；原需求 D | `/api/delegation/routing`、`PUT /api/delegation/{backend,backends/model_map,backends/profile_routes}` | 支持子代理服务 | 缺失 | **`@providers-cd` 正在实现** | 配置子代理独立模型并核实运行时真实路由；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `D-08` | 全部 11 内置辅助槽 + 插件辅助槽独立模型与参数；原需求 D | `GET /api/model/auxiliary` 11 槽（`DISC-12`）+ `transient_retries`/`free_only` | 全支持服务端 | 缺失且 `boot.py:76` 禁标题升级 | **`@providers-cd` 正在实现** 并修 `boot.py` | 分别配置验证各辅助槽路由正确；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### E. 聊天、消息、队列与连续执行（`E-01`..`E-15`）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状与进展 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `E-01` | 流式回复与富内容渲染；原需求 E；关联 `R09, R15` | `session.transcript`、Markdown/LaTeX/表格/代码/长图 | API 34+；窄屏/大字/分屏 | **`@perf-r15` 已完码（`#45`，9 文件+8 组单测）** 待 `@verifier-1` + `@integrator` 验通 | 增量解析/缓存/窗口化加载 + T1 Compose 1.13.1 | 真实长回复+公式+表格+多图流式输入零卡顿；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P0 |
| `E-02` | 工具详情、过程折叠、推理显示、任务阶段与进度；原需求 E；关联 `U11` | `session.control`、`/goal` 12 子命令、多步过程折叠与详情 | 全模式 | `CollapsedProcess`/`TranscriptToolDialog`/`GoalControlDialog` 已接通 | 核对新增阶段/进度事件并回归 | 多步工具过程流畅折叠、详情不截断；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |
| `E-03` | 消息操作（引用/就地编辑/重试/重生成/复制/图文分享/分支/历史节点继续）；原需求 E；关联 `R01, R21, U04` | `session.mutate(rename\|branch\|rewind\|reset)`、`/retry`、`/undo`、`/rewind`、`/branch`、`/save <json\|md\|html> [redact]` | 全模式 | 缺消息就地编辑（edit-in-place）与 `/save` 导出 | **待派发 Card A** | 逐动作实测编辑/分支/重生成/跳回/导出分享；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P1 |
| `E-04` | 草稿系统与多段会话恢复；原需求 E；关联 `R01, R12, R23, U06` | 站点/账号/Bot/会话/气泡隔离持久、失效救援、多段合并恢复 | API 34+；离线/强杀 | `ComposerDraftStore`/`WorkgroupDraftStore` 已接线 | 回归隐藏会话草稿与失效救援 | 强杀/断网/会话删除后草稿零丢失；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P0 |
| `E-05` | 阅读位置、未读状态、手动已读未读与跨端已读同步；原需求 E；关联 `R14, R15, R19, U07, U08` | 段内字符锚点、回底才跟随、手动标已读/未读、在场不代已读、跨端同步 | 全模式；双端同步 | `@perf-r15` `#45` 已优化锚点；缺显式手动标已读/未读 | **待派发 Card A** 补手动已读/未读 + 双机实测 | 上翻/加字/横竖屏/杀进程/双端同步准确；L01:`PARTIAL` L02-10:`UNV` | `五源全核/部分完码` / `部分实现` / P0 |
| `E-06` | 历史分页、会话与跨会话全文搜索、按 ID 查找与消息定位；原需求 E | 向前分页、跨会话全文检索、按 Session/Message ID 精准直达 | 长会话/多会话 | 缺按 ID 精确直达与跨服务端远端全文检索核对 | 联动 `@cmd-palette-g` + `@android-audit` 时间轴 | 搜词或输 ID 精准定位并可继续向前分页；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `E-07` | 外部会话预览导入（Claude/Codex）、批量整理、归档撤销与恢复；原需求 E；关联 `R07, U01` | `session.foreign.{list,preview,import}`、`session.mutate(archive)`、多选批量整理 | 支持接口实例 | `ForeignSessionImportInlinePanel` 之前被门控（`@unwire-cron-relay` 解封中）；缺会话多选批量整理 | `@unwire-cron-relay` 解封 + **Card A** 补多选批量整理 | 外部导入、批量整理、连续归档撤销与恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P2 |
| `E-08` | 按不活跃时间自动归档（1/3/7/14/30/90 天及自定义、置顶豁免、共享配置）；原需求 E | `sessions.auto_archive`/`auto_archive_days` 预设 `[1,3,7,14,30,90]` + 自定义整数 + 置顶豁免 | 共享配置体系 | **`@android-audit` 已完码（`#44`）** `AutoArchivePolicy/SettingsSheet/Test.kt`，待 `@integrator` 跑测 | 跑测审查后随 Card D 接线 | 设定/改/保留自定义值并核对置顶豁免；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P2 |
| `E-09` | 下一条输入建议与快捷指令；原需求 E；关联 `U18` | `prompt.suggestion`、斜杠补全、指令带附件、选区保留 | 全模式 | 已接线 | 回归指令带附件与选区保留 | 选建议仅填稿、带附件执行指令选区不丢；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P2 |
| `E-10` | 历史输入快速复用与跨端输入历史；原需求 E；关联 `U19` | RPC `prompt.history.list` / `prompt.history.add`（自动过滤凭据形状输入） | 全模式；跨端同步 | `501ce46` 完全缺失 | **待派发 Card A**：`CrossDeviceInputHistory.kt` | 手机与桌面输入历史双向复用、凭据零采集；L01-10:`UNV` | `五源全核/待认领` / `尚未实现` / P2 |
| `E-11` | 上游 91 条规范斜杠命令与执行模式全集；原需求 E；关联 `U11` | `COMMAND_REGISTRY` 91 命令、3 派发类（`DISC-11`） | Gateway/CLI/Agent | **`@android-audit` 已完码（`#44`）** 更新 `SlashCommandOverlay.kt` + `SlashAvailabilityTest.kt`，待验 | 核对 91 命令分派规则与逐条原版实测 | 逐关键命令隔离原版实测生效；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P1 |
| `E-12` | 运行/压缩/待审批期间插话（Interrupt/Steer）、排队（Queue）与附件携带；原需求 E；关联 `R05, R13, U02, U05, U14` | `display.busy_input_mode: interrupt\|queue\|steer`、`session.{interrupt,steer,redirect}`、补图仅本轮 | 运行/压缩/待审批态 | `redirectRunningSession` 之前未接线（`BLIND-03`）；缺 `busy_input_mode` 切换 | **待派发 Card A** 补全三模式切换与三态联调 | 三态下实测 Interrupt/Steer/Queue + 补图隔离；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P1 |
| `E-13` | 队列完整管理、持久 Hold 与跨设备同步；原需求 E；关联 `U02, U15` | `prompt.{cancel,replace_queued,steer_queued,resume_queue,recheck_detached_hold}`、`hold_queue` 跨重启保持 | 多端/多任务队列 | 缺暂停/恢复（`prompt.resume_queue`）、单条执行与重排完整控制 | **待派发 Card A** 升级 `ServerQueue.kt` | 多条入队→编辑→排序→暂停→恢复→双端同步；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P1 |
| `E-14` | 后台结果回流与四层停止粒度；原需求 E；关联 `R03, R04, R06, U03` | 当前回合（`session.interrupt`）/ 整个任务 / 后台进程（`process.stop/kill`）/ 子代理（`subagent.interrupt`） | 长任务/子代理/后台 | `PendingStop.kt` 未区分 4 层停止粒度 | **待派发 Card A** + 联动 `@channels-agents-ip` | 分别验证 4 层停止互不误伤；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P1 |
| `E-15` | 故障与生命周期恢复；原需求 E；关联 `R08, R16, R23, R25, U21` | `prompt.{receipt,resolve_unknown}`、`/discard`、严格同文同附件才复用 `submission_id`；媒体/PDF 走 `media.attach_bytes`/`pdf.attach`（`BLIND-07`） | 弱网/杀进程/重启 | 核心已接通；`@unwire-cron-relay` 正补齐 `media.attach_bytes` & `pdf.attach` | 重启/强杀/弱网多格式附件全回归 | 模拟重启/强杀/断网零重复提交、零丢图丢稿；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核/补强中` / `已实现但仍待验证` / P0 |

### F. 对话提问时间轴（`F-01`..`F-04`）

| 编号 | 身份与来源 | 实际契约（`#26` 对齐） | 适用条件 | Android 现状与进展 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `F-01` | 提问时间轴节点导航与预览（禁常驻传统滚动条）；原需求 F、五 | 提取用户提问节点（过滤 `PROCESS_NOTIFICATION_RE`）、120 字预览、单手滑动吸附 | 长会话；竖屏单手 | **`@android-audit` 已完码（`#44`）** `ConversationTimeline/Sheet/Test.kt` | 待 `@integrator` 跑测 + `@verifier-1` 审查 + Card D 接 `ChatScreen` | 百条对话单手预览秒跳；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P1 |
| `F-02` | 历史分页联动、按日期定位与阅读位置恢复；原需求 F | `__earlier-history__` 哨兵向前分页、按日期跳转、恢复阅读锚点 | 分页长历史 | **`@android-audit` 已完码（`#44`）** | 同上 | 跳早期历史→继续向前分页→返回原读位；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P1 |
| `F-03` | 节点标记重点、只看提问筛选与节点建分支；原需求 F | 按会话/账号/Bot 持久化星标、只看提问筛选、节点直建分支 | 全会话 | **`@android-audit` 已完码（`#44`）** | 同上 | 标重点持久、筛选准确、节点分支成功；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P2 |
| `F-04` | 时间轴与会话内搜索双向联动；原需求 F | 搜索命中同步高亮时间轴节点，点节点精确定位 | 全会话 | **`@android-audit` 已完码（`#44`）** | 同上 | 搜关键词→高亮节点→点击命中；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P2 |

### G. 全局搜索与命令面板（`G-01`..`G-04`）

| 编号 | 身份与来源 | 实际契约 | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `G-01` | 全局 17 类多实体搜索索引；原需求 G | 会话/消息/Agent/工作组/项目/成果/文件/Skills/工具/插件/设置/模型/提供商/系统操作/快捷命令/定时任务/当前动作 | 全应用 | 仅搜会话/消息/Bot | **`@cmd-palette-g` 正在实现** `CommandPaletteModels/Index/Sheet.kt` | 全 17 类实体可检带来源标签；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `G-02` | 中英文、别名、模糊搜索与 MRU/常用排序；原需求 G | 双语别名、模糊评分、最近/常用排序持久 | API 34+ | 缺失 | **`@cmd-palette-g` 正在实现** | 中/英/别名/模糊命中排序准确；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `G-03` | 意图聚合路由与直接执行（搜“模型”/搜“导出”）；原需求 G | “模型”命中 7 项；“导出”命中 5 项；深层设置直达与安全直执 | 全应用 | 缺失 | **`@cmd-palette-g` 正在实现** + 单元测试验证 | 实测搜“模型”“导出”覆盖全部预期项；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `G-04` | 原生多入口唤起（下拉/长按/搜索/Shortcut/Ctrl+K）；原需求 G、U | 统一面板入口复用同一控制器 | 触摸 + 外接键盘 | 缺失 | `@cmd-palette-g` 暴露入口 + `@files-voice-sys-ku`/Card D 挂载 4+ 入口 | 4+ 入口顺滑唤起关闭；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |

### H. 错误恢复与任务连续性（`H-01`..`H-04`）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `H-01` | 精细错误分类与归因；原需求 H；关联 `R10, U21` | 上游 8 层 + 28+ `failure_reason` + 本地/工具/权限 = 15 类全覆盖 | 全链路 | 仅基础 `SessionFeedback.kt` | **`@cmd-palette-g` 正在实现** `ErrorRecoveryTaxonomy.kt` | 逐类触发/注入验证准确归因；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `H-02` | 上下文恢复动作（禁盲目重试与返回页自动重发）；原需求 H；关联 `R02, R06, R16` | 按类别绑定合法恢复按钮，复用 24 码账单恢复映射，仅同文同附件复用 `submission_id` | 全链路 | 缺上下文一键恢复动作 | **`@cmd-palette-g` 正在实现** `ErrorRecoveryCard.kt` | 认证错不给盲重试、返回页零自动重发；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `H-03` | 可信恢复时间倒计时与单次定时自动重试；原需求 H | `resets_at` → 本地 `HH:MM` + 剩余时间 + 倒计时（防 >32-bit 溢出）+ 随时取消 | 限流/配额恢复 | 缺失 | **`@cmd-palette-g` 正在实现** `RetryAfterScheduler.kt` | 到期重试一次或提前取消；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `H-04` | 延迟重试跨生命周期治理（WorkManager + 幂等防重）；原需求 H；关联 `R02, R04, U03` | 跨会话/重启/撤权/换号/新输入立即作废 + 已发生副作用核对 | 前后台/重启 | 缺失 | **`@cmd-palette-g` 正在实现**（联动 T1 WorkManager 2.12.0） | 撤权/换号/新输入/重启安全作废零重发；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |

### I. Agent 与多代理管理（`I-01`..`I-06`）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `I-01` | Agent 全量 CRUD 与基础外观；原需求 I | `/api/profiles`、`PATCH/DELETE /api/profiles/{name}`、`/soul`、`/{description,model}`、`/describe-auto` | 本机与远端多 Agent | 缺删除/重命名/隐藏/排序/配色与 `SOUL.md` 编辑 | **`@channels-agents-ip` 正在实现** | 创建→改名配色→排序隐藏→删除全闭环；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `I-02` | Agent 独立作用域配置；原需求 I；关联 `R17, R24` | 显式 `profile` 隔离修改记忆/模型/技能/工具/插件/配置，不中断当前聊天 | 多 Agent 实例 | 部分能力页只读且缺独立作用域链路 | `@channels-agents-ip` + `@cap-memory-mn` | A 流式回答时配置 B，A 零中断；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `I-03` | 多 Agent 并行会话、工作组、项目共享与并行工作区；原需求 I；关联 `U12` | `groups.*`（22 RPC）、`projects.*`（14 RPC） | 多 Agent 协作 | 核心在，待对齐 v1.0.8 新 RPC | 补齐跨 Agent 项目与群聊回归 | 多 Agent 并行流式执行、快切与工作组协作；L01:`PARTIAL` L02-10:`UNV` | `五源全核` / `部分实现` / P1 |
| `I-04` | 子代理监控、干预、停止与结果汇总；原需求 I | `subagent.{list,roster,tail,steer,interrupt}`、`process.{list,stop,kill}`、`session.transcript(subagent_id)` | 支持子代理服务 | `SubagentRosterViews.kt` 严格只读（`BLIND-03`/`H-RESTR-15`） | **`@channels-agents-ip` 正在解除只读墙** 补齐 steer/interrupt/stop | 真实多子代理任务→看状态→定向干预/停止；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `I-05` | 官方 Agent 分发格式完整导入导出；原需求 I | `.tar.gz`（`/export`, `/import`, `desktop-overlay`, 强制脱敏）+ `distribution.yaml`（`env_requires`，默认不含个人记忆）+ `/api/ops/transfer/profiles/*` | 跨实例与 Desktop/CLI 互通 | 缺失 | **`@channels-agents-ip` 正在实现** `AgentDistributionClient.kt` | Android↔Desktop/CLI 双向导入导出实测运行；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `I-06` | 长按 Agent 头像快捷面板；原需求 I | 展示当前模型/状态/任务 + 8 项直达动作 | 列表/气泡/侧栏头像 | 缺失 | **`@channels-agents-ip` 正在实现** `AgentQuickPanelSheet.kt` | 各入口长按头像直达 8 项快捷操作；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### J. 指挥中心与统一收件箱（`J-01`..`J-04`）

| 编号 | 身份与来源 | 实际契约（`#26`/`#27` 锁定） | 适用条件 | Android 现状（`#14`/`#41`） | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `J-01` | 跨服务器/Agent/会话多代理指挥中心；原需求 J；关联 `R20` | 聚合 `subagent.*`/`process.*`/`approval.*`/`clarify.*`/`inbox.*`/`kanban.run` 与 Relay `/activity` | 多服务器/多 Agent | `KanbanBoardScreen`(1,521L) 与 `RoutinesInboxScreen`(1,249L) 被硬编码 `false` 锁死（`BLIND-03`）；缺跨服聚合 | `@channels-agents-ip` 建 `CommandCenterScreen` + `@unwire-cron-relay` 解封死屏 | 单视图定位、继续、修改与停止跨服任务；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `J-02` | 统一收件箱全类型聚合；原需求 J；关联 `R14, R20` | Approvals（含 `always`/拒绝原因/沙箱字段 `BLIND-06`）/ Clarifications / Task Results / Scheduled Results / Failures / Delivery Errors | 全模式 | `ApprovalCard` 缺 `always`/reason/sandbox；缺独立 Failures & Delivery Errors | `@channels-agents-ip` 整合收件箱 + `@unwire-cron-relay` 补全 `ApprovalCard` | 6 类事项全部触发并可直达处理；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `J-03` | 收件箱已读/撤销/过期/跨端同步与防重；原需求 J；关联 `R14, R20` | `inbox.read` 共享水位 + Relay 账本单机认领与已读广播 | 多设备/中继 | 已接线；`R14` 双机边界待复核 | 双机回归实测 | 桌面处理或过期后手机自动收敛；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |
| `J-04` | 全局运行状态胶囊与系统持续通知协作；原需求 J、V.1 | 跨页胶囊展示活跃与待确认数；联动 `POST {relay}/activity`（`BLIND-04`）与系统持续通知 | 前台 + 后台 | 缺失；`relay/server.py` 缺 `/activity` | `@channels-agents-ip` 建 `GlobalRunCapsule` + `@unwire-cron-relay` 补 Relay `/activity` + T4 Live Updates | 任一页面可见实时胶囊，展开定位任务；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |

### K. 文件与成果（`K-01`..`K-05`）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `K-01` | 本地/远端/项目/工作目录全文件操作；原需求 K | `/api/files/*`（list/read/download/stream/ticket/upload/mkdir/delete）+ `/api/fs/*`（list/read-text/write-text/rename/stat/download） | 本机/远端/项目 | `ProjectFiles.kt` 严格只读；`LibraryArtifactIndex.kt:17` 拦截 `/api/files` & `/api/fs`（`DISC-07`） | **`@files-voice-sys-ku`（`#43`）实现中** `WorkspaceFileClient/BrowserScreen.kt` | 跨多服务器读写传下编辑均命中正确源实例；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `K-02` | Artifact 自动发现、对话内预览卡片、关闭记忆与新写入重弹；原需求 K | `(sessionId, slug)` 修订号追踪、关闭记忆持久、新写入重弹 | 全模式 | 缺对话内自动发现卡关闭记忆与重弹 | **`@files-voice-sys-ku`（`#43`）实现中** `ArtifactDiscoveryTracker.kt` | 写文件→自动出卡→关闭不弹→再改写重弹；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `K-03` | Artifact 历史版本能力；原需求 K | 单会话<=24 成果、每成果<=20 版本对比与还原 | 支持版本工作区 | 缺失 | **`@files-voice-sys-ku`（`#43`）实现中** 版本注册表 | 查看多轮修改历史并对比/还原任一版本；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `K-04` | Markdown 导出 Word/PDF 与多格式/HTML 报告处理；原需求 K；关联 `R22, U10` | `GET /api/fs/export-report/preflight`、`POST /api/fs/export-report`、多文件 HTML 报告与超限原件直下 | 隔离原版导出组件/本机工具 | 已有基础导出；`8 MiB` 源限制需留原件路径 | 补全 preflight + 目标包直连隔离原版实测 | 直连隔离原版实测导出 Word/PDF 与多文件报告；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `K-05` | 保存与找回原件、指令带文件与异常恢复；原需求 K；关联 `R22, U14` | 流式保存（无 256 MiB 上限）、同份去重、同名异件保留、撤权/空间不足/强停恢复 | API 34+；SAF/共享存储 | `ManagedSave.kt` 已接线；`R22` 待直连原版校验 | 纳入设备/原版验证计划 | 对比双处保存文件字节一致与全异常恢复；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |

### L. 网页预览与实时元素批注（`L-01`..`L-05`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 精确规范） | 适用条件 | Android 现状与进展 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `L-01` | 原生集成网页预览（多文件 HTML/CSS/JS/图、多标签、隐藏 vs 关闭、站点权限、会话关联）；原需求 L | 多文件安全源、前进/后退/保位刷新、多标签、隐藏 vs 关闭、站点权限、会话归属 | API 34+；GeckoView 162.0.2 | **`@web-comment-l` 已完码（`#46`，10 文件含 WebExtension 与 2 组单测）** 待 `@verifier-1` + `@integrator` 验通 | 审查跑测后随 Card D 接入 `MainActivity`/`ChatScreen` | 多文件站点打开、多标签、隐藏恢复与关闭；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P1 |
| `L-02` | 对齐 Desktop Comment Mode 元素点选与区域框选；原需求 L | `pick-element` & `pick-area`、蓝框 + 编号标记、删号**绝不重编**（#1,#3→#4）、按会话隔离 | 内置网页预览 | **`@web-comment-l` 已完码（`#46`）** `WebCommentMode/Bridge/Overlay.kt` + `content.js` | 同上 | 点选/框选/缩放/删 #2 留 #1,#3 及切会话隔离；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P1 |
| `L-03` | 批注结构化上下文采集与隐私脱敏；原需求 L | 裁图 PNG、CSS Selector、DOM、600 字 HTML、27 项 Computed Styles、区域分组、密码/令牌脱敏 | 内置网页预览 | **`@web-comment-l` 已完码（`#46`）** `WebCommentRedactor` + `WebCommentPackager` | 同上 | 载荷含全部 8 项且敏感输入零泄漏；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P1 |
| `L-04` | 批注暂存、统一审核发送与修改后迭代刷新；原需求 L | 保存绝不自动发送（`autoSent=false`）；一次审阅发送；修改后刷新保位 | 与输入框/Artifact 联动 | **`@web-comment-l` 已完码（`#46`）** `WebCommentComposerPorts` | 同上 | 保存多条不误发→审阅后一次发→改后刷新保位；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P1 |
| `L-05` | 多文件网页批注迭代端到端验收；原需求 L | 独立 CSS/JS/图片页批注标题/卡片/图标→真实模型改码→验证渲染变化→再批注迭代 | 真实模型 + 隔离工作区 + 设备 | 待接线后端到端实测 | 待 Card D 接线后跑两轮真实模型验收 | 两轮真实渲染变更证据（非截图涂鸦）；L01-10:`UNV` | `五源全核/待验收` / `尚未实现` / P1 |

### M. Skills、MCP、插件与能力中心（`M-01`..`M-05`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `M-01` | 能力中心统一发现入口（保留 9 类真实机制）；原需求 M | 聚合 9 类能力，各自保留真实发现/配置/授权/注册/执行 | 全模式 | `BotCapabilitiesScreen.kt` 仅 3 类只读 | **`@cap-memory-mn` 正在重构** | 9 类能力均有真实入口与状态；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `M-02` | Skills 全生命周期管理；原需求 M | `/api/skills` CRUD、`/content`、`/{lock,toggle}`、`skills.{manage,reload}`、`/skills pending\|approve\|reject` | 本机与远端 | 远端严格只读；本机限 <=128KB | **`@cap-memory-mn` 正在解除只读墙** | 安装启用新 Skill→对话真实调用→停用卸载；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `M-03` | MCP Servers 与 Tools/Toolsets 完整管理；原需求 M | `/api/mcp/servers/*` CRUD/test/auth/OAuth/catalog/install + `/api/tools/toolsets/*` + `post-setup` | 本机与远端 | 远端严格只读，缺 Toolsets & Catalog | **`@cap-memory-mn` 正在实现** `CapabilityManagementClient.kt` | 接入隔离 MCP→发现工具→对话调用→移除；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `M-04` | Plugins、Connectors 与服务端工具后端依赖安装；原需求 M | `/api/dashboard/plugins/*`、`/api/dashboard/agent-plugins/*`、`plugin-rpc-v1`、`post-setup` | 支持插件实例 | 缺失 | **`@cap-memory-mn` 正在实现** `PluginCenterScreen.kt` | 安装配置插件与缺失依赖后验证真实调用；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `M-05` | Skill Curator 完整操作；原需求 M | `GET /api/curator`、`PUT .../paused`、`POST .../run`、`/curator pin\|unpin\|restore\|list-archived` | 支持 Curator 实例 | 缺失 | **`@cap-memory-mn` 正在实现** `SkillCuratorSheet.kt` | 立即执行、查看归档结果、暂停再恢复；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### N. 记忆、用户画像与 Star Map（`N-01`..`N-05`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `N-01` | `MEMORY.md` 与 `USER.md` 大小展示、查看、编辑与重置；原需求 N | `GET /api/memory`（2200/1375 限）、读写、`POST /api/memory/reset`（高影响确认） | 本机与远端 | 仅只读字节数 | **`@cap-memory-mn` 正在实现** `MemoryEditorClient/Screen.kt` | 查看编辑保存回读生效、重置授权清空；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `N-02` | 内置记忆层开关、`write_approval` 审阅与 Agent 独立管理；原需求 N | `memory_enabled`/`user_profile_enabled`/`write_approval`（`/memory pending\|approve\|reject`） | 多 Agent 实例 | 仅只读名称 | **`@cap-memory-mn` 正在实现** | 开关各层与审阅写入回读一致；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `N-03` | 外部 Memory Provider 选择、配置与就绪状态；原需求 N | `PUT /api/memory/provider`、`GET/PUT .../providers/{name}/config`、`POST .../setup` | 支持外部记忆 | 仅只读列表 | **`@cap-memory-mn` 正在实现** | 配置并验证就绪态与失败诊断；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `N-04` | Memory Graph / Star Map / `/journey` 完整交互；原需求 N | `GET /api/learning/graph`、`GET/PUT/DELETE /api/learning/node`、`learning.*` RPC | 支持图谱服务 | 缺失 | **`@cap-memory-mn` 正在实现** `StarMapModels/Screen.kt` | 流畅缩放拖拽、看节点学习记录、按 Agent 隔离；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `N-05` | 成长回放、关联会话跳转、记忆纠错与 HML v3 纯布局分享；原需求 N | HML v3（DEFLATE+checksum+base64url，仅布局元数据，**严禁含个人记忆原文**） | 支持图谱服务 | 缺失 | **`@cap-memory-mn` 正在实现** `StarMapShareCodec.kt` + 隐私防泄漏单测 | 成长回放、跳会话、纠错生效、HML v3 零原文泄漏；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### O. 定时任务与自动化（`O-01`..`O-04`）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状与盲审缺陷（`#41`） | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `O-01` | Routines / Cron 全量 26 字段 CRUD 与调度参数；原需求 O；关联 `U09` | `/api/cron/jobs/*` + `blueprints/instantiate` + 全 26 字段（`jitter_seconds`/`script`/`no_agent`/`monitor_script`/`monitor_url`/`context_from`/`failure_deliver`/`wrap_response` 等，`DISC-13`） | 支持 Cron 服务端 | **盲审严重缺陷（`BLIND-01`）**：`allowItemWrites` 默认 `false` 阻断全部写操作，且缺多项 26 字段 | **`@unwire-cron-relay`（`#42`）修复中**（移除写总闸 + 补全 26 字段；`MainActivity.kt` 5 处总闸随 Card D 清除） | 全字段 CRUD + 立即执行 + 暂停恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/修复中` / `部分实现` / P0 |
| `O-02` | 暂停创建与安全确认启用流程；原需求 O；关联 `U09` | `GET/POST /api/cron/jobs/paused/{draft_id}` + `cron.manage` | 隔离关调度原版 | 受 `BLIND-01` 写总闸影响，且 8 类边界待隔离关调度原版实测 | `@unwire-cron-relay` 解除写总闸 + 隔离关调度原版 8 类边界实测 | 8 类边界全通且不自动补偿误启用；L01:`PARTIAL` L02-10:`UNV` | `五源全核/修复中` / `部分实现` / P1 |
| `O-03` | 多 Agent 定时任务聚合、搜索、按原归属操作与状态分类；原需求 O | 跨 Agent 聚合、切当前 Agent 仍按原所有者执行 | 多 Agent 实例 | 已有 multi-bot 总览；`@unwire-cron-relay` 同步校验跨 Bot 归属隔离 | 增跨 Agent 归属边界单测与回归 | 切到 B 时操作 A 的任务确由 A 执行；L01:`PASS` L03:`PASS` L05-10:`UNV` | `五源全核` / `已实现但仍待验证` / P1 |
| `O-04` | 运行历史、收件箱联动、Webhook 自动化、Shell Hooks 与稳定性；原需求 O | `GET /api/cron/jobs/{id}/runs`、`/api/webhooks/*`（`coalesce`）、`/api/ops/hooks` | 长期运行服务端 | `RoutinesInboxScreen` 被写死 `false`（`BLIND-03`）；缺 Webhooks & Shell Hooks CRUD | `@unwire-cron-relay` 解封收件箱与 `notepad`/`incidents` + `@files-voice-sys-ku` 补 Webhooks CRUD | 重启/改时区/投递失败与 Webhook 触发实测；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |

### P. 消息渠道与第三方服务（`P-01`..`P-11`，`@channels-agents-ip` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定：21 内置 + 119 Catalog 渠道） | 适用条件 | Android 现状 | 方案与负责人 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `P-01` | 消息渠道统一生命周期框架；原需求 P | `/api/messaging/platforms[/signature]`、`PUT .../{id}`、`POST .../{id}/test`、`/catalog/{name}/install`、`/relay/*`、`/api/pairing/*` | 支持消息网关 | 缺失 | `@channels-agents-ip`：`MessagingChannelsClient/Screen.kt` | `五源全核/实现中` / `尚未实现` / P1 |
| `P-02` | 主流渠道主动配置向导；原需求 P | 分步向导、扫码/OAuth 回填、必要重启提示 | 全主流渠道 | 缺失 | `@channels-agents-ip`：零手改配置向导 | `五源全核/实现中` / `尚未实现` / P1 |
| `P-03` | Telegram 与 Telegram Quick Setup；原需求 P | `/api/messaging/telegram/onboarding/{start,{id},apply}` + QR & Deep Link | Telegram Bot | 缺失 | `@channels-agents-ip`：`TelegramQuickSetupSheet.kt` | `五源全核/实现中` / `尚未实现` / P1 |
| `P-04` | Discord 渠道接入（内置 T1）；原需求 P | 内置 `discord` + 白名单 + 测试 | Discord Bot | 缺失 | `@channels-agents-ip` 专属向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-05` | Slack 渠道接入（内置 T1）；原需求 P | 内置 `slack`（App/Bot Token、Socket Mode/Events）+ 测试 | Slack App | 缺失 | `@channels-agents-ip` 专属向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-06` | WhatsApp 渠道与 QR Onboarding（内置 T1）；原需求 P | 内置 `whatsapp`/`whatsapp_cloud` + `/api/messaging/whatsapp/onboarding/*` | WhatsApp 账号 | 缺失 | `@channels-agents-ip` 原生 QR 向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-07` | 飞书（Feishu/Lark，Catalog）；原需求 P | `plugin-catalog/` `feishu`/`feishu-card2` 一键安装 + 配置 | 飞书开放平台应用 | 缺失 | `@channels-agents-ip` Catalog 安装 + 向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-08` | 微信（`weixin` iLink QR + `wecom` 企微，Catalog）；原需求 P | `plugin-catalog/` 原生支持 `weixin`（腾讯 iLink Bot + QR）与 `wecom` | 微信/企微账号 | 缺失 | `@channels-agents-ip` Catalog 安装 + QR 向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-09` | 邮件（Email，内置 T1）；原需求 P | 内置 `email`（SMTP/IMAP/TLS）+ 测试收发 | 邮件凭据 | 缺失 | `@channels-agents-ip` 专属邮件向导 | `五源全核/实现中` / `尚未实现` / P2 |
| `P-10` | Webhook 入站/出站管理；原需求 P、O、S | `/api/webhooks/*` + 入站 `coalesce` 聚合与签名校验 | 支持 Webhook 服务 | 缺失 | `@files-voice-sys-ku`（`#43`）+ `@channels-agents-ip` | `五源全核/实现中` / `尚未实现` / P1 |
| `P-11` | 其他 15 内置 + 110+ Catalog 渠道（Matrix/Signal/Teams/DingTalk/QQBot 等）；原需求 P | 统一 `/api/messaging/platforms` & `/catalog/{name}/install` 动态表单（`DISC-14`） | 视服务端安装 | 缺失 | `@channels-agents-ip` 动态 Schema 覆盖全量平台 | `五源全核/实现中` / `尚未实现` / P2 |

### Q. Git、代码审查与工作树（`Q-01`..`Q-05`，`@devops-qrs` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` 22 个 `/api/git/*` 端点） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `Q-01` | 仓库发现、分支切换与状态；原需求 Q | `GET /api/git/{status,gh-auth,github-pr,branches,base-branches}`、`POST .../branch/switch` | Git 工作区 | 仅 PR 链接卡片 | `@devops-qrs`：`GitClient/ReviewScreen.kt` | 隔离库扫描/切分支/状态同步；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `Q-02` | Diff 与竖屏「本轮改了什么」审查视图；原需求 Q | `GET /api/git/{file-diff,review/list,review/diff,review/commit-context,review/rev-parse,review/ship-info}`、`rollback.*` | 竖屏审查 | 仅底层 `UnifiedDiffEngine.kt` | `@devops-qrs` 竖屏 Last Turn Diff 视图 | 准确区分用户已有改动与 Agent 本轮变更；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `Q-03` | Git 写操作（Stage/Unstage/撤销/AI 提交信息/Commit/Push/PR）；原需求 Q | `POST /api/git/review/{pr-list,stage,unstage,revert,commit,push,create-pr}` | 具写权且显式确认 | 缺失 | `@devops-qrs` 高影响确认 + 全写操作 | 隔离库全写操作闭环验收；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `Q-04` | Git Worktree 全量管理；原需求 Q | `GET /api/git/worktrees`、`POST /api/git/worktree/{add,remove}`、`session.worktrees` | Worktree 仓库 | 仅只读列表 | `@devops-qrs` 创建/切换/删除 | 隔离库实测创建/切换/清理；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `Q-05` | 隔离测试仓库验收守则；原需求 Q | 严禁碰用户在用工作树，测试完即清临时库 | 验收红线 | 尚无夹具 | `@devops-qrs` 单测 + 临时 bare remote/clone | 验收后临时库零残留；L01-10:`UNV` | `五源全核/待验收` / `尚未实现` / P1 |

### R. 内置终端（`R-01`..`R-04`，`@devops-qrs` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `R-01` | 多连接模式终端通道；原需求 R | `WS /api/pty`、`WS /api/console`、`WS /api/host-terminal`、`shell.exec`、`terminal.{resize,read,close}` | 支持终端模式 | 缺失 | `@devops-qrs`：`TerminalClient.kt` | 分模式真实命令执行与权限校验；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `R-02` | 多终端会话、持久重附与远端 CWD；原需求 R | 多标签 CRUD、断线重附、CWD 显示 | 移动弱网/切后台 | 缺失 | `@devops-qrs`：`TerminalScreen.kt` | 切后台/断网重连进程与缓冲恢复；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `R-03` | 移动端终端渲染与扩展键盘；原需求 R | ANSI 彩色渲染、滚动、选区复制粘贴、Ctrl/Esc/Tab/方向键/管道/斜杠扩展栏、字号/主题/历史 | 触摸 + 外接键盘 | 缺失 | `@devops-qrs` 扩展键栏与 ANSI 渲染 | 彩色输出、选区复制与扩展键实测；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `R-04` | 终端与 Agent 协作；原需求 R | 选中输出一键交给 Agent（带 CWD/命令上下文填回草稿不盲发）+ 关联会话 | 终端 + 聊天联动 | 缺失 | `@devops-qrs` 选区移交钩子 | 选中报错→交 Agent 定位闭环；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### S. 系统管理与诊断（`S-01`..`S-05`，`@devops-qrs` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `S-01` | System Status 总览与服务控制；原需求 S | `/api/{status,health,host/identity,system/stats,ssh/ownership}`、`POST /api/gateway/{start,stop,restart,drain}`、`/api/hermes/update*` | 具管理权实例 | 仅 `AboutHermes.kt` 简略状态 | `@devops-qrs`：`SystemOpsClient/DiagnosticsScreen.kt` | 隔离实例 Restart Hermes→恢复就绪；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `S-02` | Troubleshooting（Run Doctor、Security Audit 等）；原需求 S | `POST /api/ops/{doctor,security-audit,prompt-size,dump,config-migrate}` | 具管理权实例 | 缺失 | `@devops-qrs` 诊断分级报告与修复入口 | 隔离原版实跑 Doctor & Security Audit；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `S-03` | Create Backup 与官方恢复；原需求 S | `POST /api/ops/backup`、`GET .../download`、`POST /api/ops/{import,import-upload}`、`/api/ops/checkpoints`（与 `@files-voice-sys-ku` Rollback 联动） | 具管理权实例 | 仅本地缓存清理 | `@devops-qrs` 产品备份管理与覆盖恢复确认 | 隔离实例备份→改配置→恢复验证还原；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |
| `S-04` | 多源日志查看与 AI 辅助分析；原需求 S、handoff | `GET /api/logs` **8 个官方日志** + Android 本地日志；级别/组件/搜索/跳最新/脱敏/选中 AI 分析 | 本地 + 远端 | 缺失 | `@devops-qrs`：`LogsViewerScreen.kt` | 实时流、分级过滤、跳最新、脱敏导出与 AI 分析；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `S-05` | Debug Share 隐私合规分享；原需求 S | `POST /api/ops/debug-share` + `diagnostics.share_nous`：fail-closed 脱敏 + 512 KB/文件 → `paste.rs`/`dpaste.com` **6 小时自动删除**（`DISC-15`） | 支持 Debug Share 服务 | 缺失 | `@devops-qrs` 强制知情同意弹窗 | 合成日志完成预览授权、链接复制与失败重试；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### T. 用量、统计与成本（`T-01`..`T-03`，`@devops-qrs` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状（`#14`/`#41`） | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `T-01` | Token 与费用统计总览；原需求 T | `/api/analytics/{usage,models}`（输入/输出/缓存/推理、估算 vs 结算严格区分、缺失标“暂无”禁伪造 `0`） | 支持统计数据源 | `analyticsAvailable = false` 锁死侧栏/分屏（`BLIND-03`），缺缓存命中率与估算/结算区分 | `@devops-qrs` 升级 + `@unwire-cron-relay` 解封入口 | 对照隔离原版逐字段核对零伪造；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `T-02` | 多维分析与趋势；原需求 T | 调用/会话/工具 Skills 频次、模型-Agent-提供商分布、时间范围、趋势、上下文占用、生成速度、`insights.get` | 全支持数据源 | 缺提供商/Agent 分布与生成速度 | `@devops-qrs` 升级多维图表与趋势 | 切周期与维度数据一致且无常驻滚动条；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `T-03` | 聊天状态栏自定义指标；原需求 T | 指标勾选、拖拽排序、显隐持久化 | 聊天紧凑状态栏 | 缺失 | `@devops-qrs` 实现自定义指标与紧凑渲染 | 配置后聊天页实时生效且重启保留；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P2 |

### U. 语音、系统集成与快速输入（`U-01`..`U-06`，`@files-voice-sys-ku` 实现中）

| 编号 | 身份与来源 | 实际契约（`#26` `v1.0.8` 锁定） | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `U-01` | 语音输入/朗读、全双工 Live Voice、多提供商与打断；原需求 U；关联 `R26` | `/api/audio/{voice-config,transcribe,speak,elevenlabs/voices}` + **全双工 Live Voice**（`/api/audio/voice-live/*`，6 模式）+ 打断 + 直达 `TTS_SETTINGS`（`DISC-03`） | API 34+；麦克风与音频焦点 | 缺全双工 Live Voice 与打断；`ListeningViews.kt:183` 误跳通用设置 | **`@files-voice-sys-ku`（`#43`）实现中** `LiveVoiceClient/CallScreen.kt`；`ListeningViews.kt:183` 归 Card C 修复 | 真实录音、朗读、连续多轮打断与撤权恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `U-02` | 桌面快捷方式、小组件与快捷设置磁贴；原需求 U | 动态 `ShortcutManager` Shortcuts、小组件、`TileService` | API 34+ Launcher/SystemUI | 仅有 1 个小组件，缺 Shortcuts 与 Tile | **`@files-voice-sys-ku`（`#43`）实现中** `SystemIntegrationShortcuts` + `HermesQuickTileService` | 快捷方式/小组件/下拉磁贴均直达目标；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `U-03` | 系统分享、选文菜单（`PROCESS_TEXT`）、默认数字助理（`ASSIST`）与 `hermes://` 深链接；原需求 U；关联 `R25` | `SEND`/`SEND_MULTIPLE`、`PROCESS_TEXT`、`ASSIST`、`hermes://`（`BLIND-10`）→ 统一选目标 Agent/会话与确认 | API 34+ 跨应用协作 | 仅支持 `SEND`/`SEND_MULTIPLE` | **`@files-voice-sys-ku`（`#43`）实现中** `ProcessTextActivity` + `HermesDeepLinks` | 他应用选文/分享/深链直交指定 Agent 且草稿不丢；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `U-04` | 通知快捷回复、会话气泡与可选悬浮 Quick Entry/HUD；原需求 U；关联 `R04, R05, R12, R26` | `RemoteInput` 通知直回、Bubbles、可选悬浮 Quick Entry/HUD（权限直达 + 返回自动复查） | API 34+；通知/悬浮权限 | 已有气泡与悬浮窗，缺通知 `RemoteInput` | **`@files-voice-sys-ku`（`#43`）实现中** `NotificationQuickReplyReceiver` | 通知直回、气泡多轮与悬浮输入均隔离草稿；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |
| `U-05` | 外接键盘快捷键、分屏、多窗口、平板与折叠屏；原需求 U、五 | 完整快捷键映射、Material3 Adaptive 多栏、分屏 IME 锚点稳定 | API 34+ 多种屏形 | 缺外接键盘快捷键与完整多栏自适应 | **`@files-voice-sys-ku`（`#43`）实现中** `ExternalKeyboardShortcuts.kt` + T7d 自适应 | 折叠屏/平板/分屏打字与外接键盘全通；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P2 |
| `U-06` | 桌面行为的移动等价方案（托盘/窗口/保持宿主机唤醒）；原需求 U | 托盘→持续通知/Tile，区分手机常亮与远端宿主机 `keep-awake-controller`/`power-save` | 手机 vs 远端宿主机 | 缺失 | 纳入 Card C / 接线冲刺独立区分手机与宿主机防休眠 | 远端宿主机唤醒与手机电源策略完全隔离；L01-10:`UNV` | `五源全核/待认领` / `尚未实现` / P3 |

### V. Hermes Mobile App Connector 完整接入（`V1`..`V4`）

#### V.1 上游能力、协议与设备工具子矩阵（`V1-01`..`V1-11`）

| 编号 | 身份与来源 | 实际契约（`#27` v2.0.4 `104633df` 锁定） | 适用条件 | Android 现状与限制 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `V1-01` | Connector `2.0.4` HTTP 协议、队列、租约、幂等与防 scope 抖动；原需求 V.1；关联 `U17` | `GET /setup`、`PUT /devices/{id}`（**注意 `BLIND-05`**：改动 `scope`/`features` 会立即取消全部在途请求，轮次内禁无谓重注！）、`POST .../pending`（<=4/35s lease/32 队限/300s TTL）、`POST .../results/{id}`（<=128KB，同 lease 幂等 200，过期 409）、`403`≠`401` | 原版连接器 `2.0.4` | 硬编码 `{2.0.2..2.0.4}` 与互斥注册（`DISC-02`） | **`@upstream-connector`（`#33`）实现中** `MobileConnectorProtocolV2.kt`（按 `protocol_version == 2` + 去重防抖动） | 与未打补丁隔离原版连接器全协议联调；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-02` | 设备工具 — 日历（`calendar.events`/`create` + 本地扩展 CRUD）；原需求 V.1、V.4；关联 `U17` | 上游 v2.0.4 仅含 `calendar.events`/`create`；**已证实上游缺口**（`DISC-08`）：无 `update/delete`/alarms/recurrence/location/attendees | `READ/WRITE_CALENDAR` | 旧版仅 `busy_only` + 5 字段单条创建 | **`@upstream-connector`（`#33`）实现中** `MobileCalendarExecutor.kt`（完整 `CalendarContract` 读详情+增改删+提醒+RRULE） | 实测完整日历读写删改提醒；v2.0.4 缺口见 `DISC-08`；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-03` | 设备工具 — 联系人（`contacts.search`）；原需求 V.1、V.4；关联 `U20` | `query` 1..200、`limit` 1..10 def 5、`fields` ⊆ `[phone,email,birthday,address]` | `READ_CONTACTS` | `contact_fields` 硬编码空，缺权限与实现 | **`@upstream-connector`（`#33`）实现中** `MobileContactsExecutor.kt` | 支撑 `V4-03` 严格按 `scope.contact_fields` 返回；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P0 |
| `V1-04` | 设备工具 — 位置（`location.current`）；原需求 V.1、V.4 | 返回坐标、`timestamp`、`accuracy`（前台位置） | `COARSE/FINE/BACKGROUND_LOCATION` | 强制 2 步手动选精度+确认 | 随 `@connector-v2` 支持用户自选默认精度与范围内自动读取 | 支撑 `V4-04` 位置+日历+待办协作；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-05` | 设备工具 — 提醒事项与闹钟倒计时；原需求 V.1、V.4；关联 `U17` | 4 提醒 op（`list` 过滤分页/`create`/`complete`/`update`，需广告 `features:["reminders.update","reminders.query"]`）+ 4 闹钟 op；另须解决重启后闹钟失效（`BLIND-05`） | 精确闹钟 + App 提醒库 + `BOOT_COMPLETED` | 仅本地单次闹钟，无 `reminders.*` 4 op，重启后闹钟失效 | `@upstream-connector` 建 `MobileRemindersStore/Executor.kt`（含删/重复/节假日评估）+ `@files-voice-sys-ku` 建 `MobileRemindersBootReceiver.kt` | 支撑 `V4-04`/`V4-05` 与重启后闹钟恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-06` | 设备工具 — 健康与运动（`health.summary`/`log`）；原需求 V.1、V.4；关联 `U20` | 35 读指标（Android Health Connect 原生支持 **34 项**，`stand_minutes` 为平台限制 `DISC-09`）+ 12 写指标精确单位，无数据返 `null` 禁返 `0` | API 34+ Health Connect（T1 引入 `1.1.0`） | `health_metrics` 硬编码空，无接入 | **`@upstream-connector`（`#33`）实现中** `MobileHealthConnectExecutor.kt` | 支撑 `V4-06` 读 7 天健康数据→分析→排下周计划；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P0 |
| `V1-07` | 设备工具 — 远端文件与屏幕控制（Core WS `device.*`）；原需求 V.1、V.3；关联 `R04` | 走 Core `tools/user_device/` WS JSON-RPC（`terminal`/`read_file`/`write_file`/`patch`/`search_files`/`computer_use`；`os` 枚举仅 `windows\|macos\|linux` `DISC-08`） | V.3 三档文件范围 + Bot 授权 | `PhoneFolder` 限单目录/6 MiB/1 文件 | `@upstream-connector` `MobileStorageAccess.kt` + `@connector-v2` 放开授权 | 多目录增删改查、越界拒绝与撤权阻断；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-08` | 设备工具 — 上游全量工具穷举核验；原需求 V.1 | `#27` + `#41` 双源穷举 Connector v2.0.4 全 16 工具与 Core `user_device` 6 工具，无遗漏 | 原版 v2.0.4 + v1.0.8 | 全部 16+6 工具已分别映射至 `V1-01..07`/`V1-09` | 待全部执行器接线后整体验通 | 全 16+6 工具逐项端到端验收；L01:`PASS`(双源穷举) L02-10:`UNV` | `五源全核/待接线验收` / `尚未实现` / P1 |
| `V1-09` | 设备配对、登记、解绑与动态权限/工具刷新；原需求 V.1、八；关联 `U16, U17` | `PUT /devices/{id}`（空 grants 解绑）+ `GET/POST/DELETE /pair`（`reconcile_running_gateway` 无需重启）+ `GET /sessions/silent`；核心 `check_fn` 缓存 ~30s | 原版连接器 + 中继 | 仅只读核对 `GET /pair` 与手动等 30s 开新私聊 | `@upstream-connector` 补写配对 + **Card B** 消除冷等与强开新会话 | 配对→改权→生效→解绑清空旧请求；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V1-10` | 后台接收、E2E 加密推送、唤醒、Live Activity 与跨端同步；原需求 V.1；关联 `R14, U16` | Relay `/notify`（AES-256-GCM）、`/devices/{id}/wake`（`BLIND-04`）、`/activity`（`BLIND-04`）、跨端已读 | 后台/锁屏/多设备；FCM 需外部项目 | `relay/server.py` 缺 `/activity`&`/wake`；缺连接器后台服务；`RelayJobs` 用受限 JobScheduler | `@unwire-cron-relay` 补 Relay 端点 + **Card B** 迁移 WorkManager 2.12.0 & 建连接器后台服务 | 双机实测结果/审批/追问/定时投递与跨端已读；L01:`PARTIAL` L02-10:`UNV` | `五源全核/部分修复中` / `部分实现` / P0 |
| `V1-11` | 复杂生命周期与异常恢复（离开/锁屏/回收/重启/断网/强停）；原需求 V.1；关联 `R04, U16, U20` | 区分 6 类系统生命周期状态、跨会话长任务、后台配置迁移、幂等防重 | API 34+ 真实系统调度 | `ON_PAUSE -> stop()`、`PhoneLock` 锁屏全撤、缺后台配置迁移 | **待派发 Card B**（待 `#29` 合入后重构 6 文件） | 分别模拟 6 类事件核对授权、续做与幂等；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P0 |

#### V.2 授权与自主执行（`V2-01`..`V2-05`，`@connector-v2` 实现中）

| 编号 | 身份与来源 | 实际契约 | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `V2-01` | 11 维正交授权数据模型；原需求 V.2；关联 `R02, R04, R27, U20` | `(server/account, device, bot, capability, op[6], dataScope, confirmMode, duration[5], allowBg, allowLocked)` | API 34+ 多账号/多 Bot | 旧版仅 5 分钟临时窗 | **`@connector-v2` 正在实现** `MobileGrantPolicy/Store.kt` | 11 维组合单测零越权零误拦；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P0 |
| `V2-02` | 全 5 档有效期与自动执行策略（含显式自动删除）；原需求 V.2；关联 `R27, U17` | 拒绝 / 仅本次 / 任务期间 / 限时自定义 / 持续至撤销；自选 `ALWAYS_ASK` / `AUTO_IN_SCOPE` | 用户显式配置 | 5 分钟硬上限 + 逐次确认 | **`@connector-v2` 正在实现** `MobileGrantPolicyViews.kt` + 重构 `MobileActionWindow.kt` | 授权“持续+日历读写删自动”跨多轮零弹窗；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V2-03` | 充分授权下自主连续执行（0 次额外确认目标）；原需求 V.2；关联 `U17` | 授权内无限次连续查/改/删/验；仅缺权/越界/OS 强制/歧义/用户选确认时中断 | 充分授权任务 | 旧版每操作均弹窗 | **`@connector-v2` 正在重构** `MobileActionFlow`/`MobileRequestProcessor`/`PhonePermissions` | 实测 `V4-07` 额外交互目标 **0 次**；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V2-04` | 聊天内按需授权、实时执行账本与即时撤权；原需求 V.2；关联 `R02, R04, R27` | 按需授权卡、实时进度/已完成账本、急停/拒绝/撤权即停、复权零自动补发 | 聊天内 + 设置总控 | 缺实时执行账本与集中权限总控 | **`@connector-v2` 正在实现** 即时撤权与复权零回放测试 | 中途撤权即阻断，复权零旧动作补发；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V2-05` | 如实工具登记与保留 Hermes 原生自主规划；原需求 V.2、六 | 如实发送全部 `grants`/`scope`/`features`（防活动轮次内 scope 抖动 `BLIND-05`）；`boot.py` 恢复 `tool_search` | 原版 Hermes | 互斥裁剪登记 + `boot.py` 关 `tool_search` | `@upstream-connector` + `@providers-cd` + `@connector-v2` 协同 | 真实模型自主多步规划与部分失败恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |

#### V.3 文件访问与共享（`V3-01`..`V3-04`）

| 编号 | 身份与来源 | 实际契约 | 适用条件 | Android 现状 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `V3-01` | 三档文件访问范围（不允许 / 多 SAF 文件夹 / 所有文件访问）；原需求 V.3；关联 `R04` | 三档互斥切换、Bot 级读写细化、撤权立即失效 | API 34+ SAF/All-Files | 仅单 SAF 目录/Bot | **`@upstream-connector`（`#33`）实现中** `MobileStorageAccess.kt` | 逐档验证拒绝/单目录/多目录/全文件及撤权；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P0 |
| `V3-02` | 全应用系统授权页直达与返回自动检测；原需求 V.3、`product-philosophy.md` | 直达精确系统授权子页 + `onResume` 自动核验真实系统态，修复 `ListeningViews.kt:183`（`DISC-03`） | API 34+ | 多处缺返回自动复查，`ListeningViews:183` 跳通用设置 | **待派发 Card C**：`SystemPermissionRouter.kt` 覆盖全应用 | 同意/拒绝/取消/撤权/重建返回自动刷新真态；L01:`PARTIAL` L02-10:`UNV` | `五源全核/待认领` / `部分实现` / P0 |
| `V3-03` | 多持久化 URI 目录管理与根目录边界；原需求 V.3 | 添加多 SAF 目录、单独移除不扩大他目录、记录 SAF 根限制与 All-Files 替代 | API 34+ | 限单文件夹 | **`@upstream-connector`（`#33`）实现中** | 3 目录删中间 1 个→余 2 正常、被删拒绝；L01:进行中 L02-10:`UNV` | `五源全核/实现中` / `尚未实现` / P1 |
| `V3-04` | 文件写入单件限制复查、原子性与异常恢复；原需求 V.3、八；关联 `R04` | 解除 6 MiB / 1 文件/审批 / 200KB 硬限；改名中断冷开核对原件/备份/编号件 | 授权目录写操作 | 多处硬上限 | **`@upstream-connector`（`#33`）实现中** + 中断恢复测试 | 大文件/批量写入与强杀改名中断冷开恢复；L01:`PARTIAL` L02-10:`UNV` | `五源全核/实现中` / `部分实现` / P1 |

#### V.4 最低真实自然语言验收集（`V4-01`..`V4-07`）

> 全部 7 项当前为 **`尚未实现`**（待接线后在隔离原版 Hermes + 真实模型 + API 34+ 设备上端到端取证；严禁写入提示词）。`V4-01`/`V4-02`/`V4-05`/`V4-07` 须按 `DISC-08` 分列本机/扩展与纯远端 v2.0.4 边界。

| 编号 | 原始自然语言场景 | 涉及能力与前置依赖 | 预期设备终态与协议备注 | 额外交互目标 | 十层验证现状 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `V4-01` | “帮我看看明天下午有没有空，找一个连续两小时的空档，安排一次学习，并提前十五分钟提醒我。” | `V1-02`, `V1-05`, `V2-01..05` | 找真实 2h 空档写入日程 + 提前 15m 提醒（v2.0.4 缺日历 `alarms` 字段见 `DISC-08`，可协同 `alarms/reminders` 或本地扩展） | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-02` | “把我下周所有与项目 A 有关的日程找出来，整理一下时间冲突，把能够调整的安排挪到空闲时间。” | `V1-02`, `V2-01..05` | 多次查筛选“项目 A”、解冲突仅移可调日程（v2.0.4 缺 `calendar.update/delete` 见 `DISC-08`） | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-03` | “帮我查看手机里某位联系人的联系方式，再结合我的日程安排一个合适的见面时间。” | `V1-03` + `V1-02`, `V2-01..05` | 原版 v2.0.4 `contacts.search` + `calendar.events` + `calendar.create` 全原生支持 | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-04` | “结合我现在的位置、当天安排和需要完成的事项，帮我制定接下来的行动计划。” | `V1-04` + `V1-02` + `V1-05`, `V2-01..05` | 原版 v2.0.4 `location.current` + `calendar.events` + `reminders.list` 全原生支持 | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-05` | “以后每周一上午九点提醒我提交周报，节假日除外。” | `V1-05` + `O-01`, `V2-01..05` | 核实重复规则、地域节假日数据源、Android 提醒与 Hermes Cron 协同，实测跳过法定节假日（`DISC-08`） | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-06` | “查看我最近一周的健康和运动记录，分析活动变化，并给我安排下周的运动计划。” | `V1-06` + `V1-02`, `V2-01..05` | 原版 v2.0.4 `health.summary`（Health Connect 34 指标）+ `calendar.create` 全原生支持 | 0 次 | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |
| `V4-07` | 压力场景：重新规划下周、避开会议、每日留两小时学习（自由次数如 10 查 5 改 2 复查，无固定目标/上限） | `V1-02`, `V1-05`, `V2-01..05`, `H-RESTR-*` | 多轮自主查改验与终态一致，零人为次数/窗口打断（分列本机扩展与纯远端 v2.0.4 边界） | **0 次** | L01-10:`UNV` | `五源全核` / `尚未实现` / P0 |

### W. 外观、主题与个性化（`W-01`..`W-04`，`@tech-audit` `#47` 完码待验）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状与进展 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `W-01` | 14 套内置双色主题、8 色板+自定义色与 OKLCH 着色；原需求 W；关联 `R18` | 窗光/森林 + 11 上游预设 + Classic、OKLCH `retintTheme()`、WCAG >=4.5:1 对比度 | API 34+ | **`@tech-audit` 已完码（`#47`）** `OklchTinting.kt` + `ThemePresetsV2.kt` + `ThemeGalleryScreen.kt` + 单测 | 待 `@verifier-2` + `@integrator` 验通后随 Card D 接线 | 切主题与 OKLCH 实时预览、对比度与重启持久；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P2 |
| `W-02` | 精细个性化（字体/字号/密度/气泡形状/壁纸/布局预设）；原需求 W | 全项实时预览与大字不破版 | API 34+ | **`@tech-audit` 已完码（`#47`）** 气泡/密度/布局/字体预设；硬件模糊归 T7d | 同上 | 逐项调节校验大字/窄屏不破版；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P2 |
| `W-03` | ThemePack v2 单一格式 + 42 键 Canonical YAML Skin 与旧数据一次性迁移；原需求 W | 拒 v1 包、防 zip-slip、42 键 YAML Skin + 32 KiB CSS 上限 + `skin_etag` 去重 | API 34+ 升级迁移 | **`@tech-audit` 已完码（`#47`）** + `migrateLegacyAppearanceToV2()`（旧 `ThemePack.kt` 清理待接线收口） | 同上 | 导入导出闭环 + 老数据无损迁移；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P2 |
| `W-04` | VS Code Marketplace 主题发现与 `.vsix` 纯 ZIP 安全导入；原需求 W | `extensionquery` API、纯 ZIP 读 `.vsix`（<=40/16/64/64 bounds、零 JS 执行、防 zip-slip/循环）+ 粘贴原始 JSON | 联网 + 本地缓存 | **`@tech-audit` 已完码（`#47`）** `VsCodeThemeImporter.kt` + `VsCodeThemeImporterTest.kt` | 同上 | 搜索导入真实外部主题验证明暗可读性；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P3 |

### X. 首次使用与功能发现（`X-01`..`X-03`，`@tech-audit` `#47` 完码待验）

| 编号 | 身份与来源 | 实际契约（`#26` 锁定） | 适用条件 | Android 现状与进展 | 方案与负责人 | 验收与十层简报 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `X-01` | 6 步渐进式首次启动 Onboarding；原需求 X | `onboarding.{state,start,set_run,skip}` + 单调 `localRevision` 防慢响应覆盖 | 新安装/清数据首启 | **`@tech-audit` 已完码（`#47`）** `OnboardingModels/Store/FlowScreen/Test.kt` | 待 `@verifier-2` + `@integrator` 验通后随 Card D 接线 | 全新安装顺畅开聊，支持跳过与回看；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `部分实现` / P1 |
| `X-02` | 场景化 Feature Discovery（Coach Marks / Spotlight / Tooltips / Guided Tour）；原需求 X | 10 处场景触发提示、不与 Onboarding 冲突、遵守 `LocalReduceMotion`、可重看 | 全应用渐进披露 | **`@tech-audit` 已完码（`#47`）** `FeatureDiscoveryOverlay.kt` | 同上 | 首进场景弹出、跳过不扰、重置可重看；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P2 |
| `X-03` | 新版本介绍（What's New）与引导状态管理；原需求 X | 仅覆盖升级触发一次、可重看 | 覆盖升级用户 | **`@tech-audit` 已完码（`#47`）** `WhatsNewSheet` | 同上 | 跨版本升级弹出一次、关闭不重弹；L01:完码待审 L02-10:`UNV` | `五源全核/完码待验` / `尚未实现` / P3 |

---

## 5. 横向工程追踪矩阵（技术栈 / 历史对账 / 限制复查 / 提示词 / 体验性能）

### 5.1 依赖升级与技术栈现代化（`H-TECH-01`..`H-TECH-04`）

| 编号 | 主题与来源 | 实际契约与范围 | 当前现状（`#21`/`#29`/`#39`） | 下一步与验收 | 跟踪（调查进度 / 统一状态 / 负责人 / 优先级） |
| --- | --- | --- | --- | --- | --- |
| `H-TECH-01` | 依赖目录集中化、升级、采纳新特性与 CI；Ch.7 | T1（AGP `9.5.3`、Compose BOM `2026.12.00`、core-ktx `1.20.0`、activity-compose `1.13.1`、lifecycle `2.11.1`、FCM `26.0.3`、Tasks `18.4.1`、org.json `20261213`、WorkManager `2.12.0`、Health Connect `1.1.0`、ProfileInstaller `1.4.1`、`android-ci.yml`）；后续 T2（Kotlin `2.5.0`+ktlint `15.0.1`）、T5–T7 | **T1 5 文件已完码（`#39`）**，待 `@verifier-1` 审查与 `@integrator` 在线跑测；T2/T5/T6/T7 待后续 | T1 验通提交后继续 T2（Kotlin 2.5.0）、T5（WorkManager 迁移）、T6、T7 | `五源全核/T1完码待验`<br>`部分实现`<br>`@tech-audit` / P0 |
| `H-TECH-02` | Android 14（API 34+）基线统一与 API <= 33 死代码清除；补充节、`AGENTS.md` | 58 文件全量清理（含 6 删文件、Manifest 3 项、`PhoneGatewaySheet:100`、`InstallationTest:65-66`、`Api34BaselineTest`）；保留 `#21` 全部 MUST-KEEP | **T0 全量 58 文件已完码（`#29`）**；`@integrator` 正在执行全套验证（`#30`），`@verifier-1` 审查中 | 验通即小步提交推送 `main`，并解锁 Card B 与 Card D | `五源全核/T0验证中`<br>`部分实现`<br>`@api34-cleanup` / P0 |
| `H-TECH-03` | Android 15 / 16 渐进式原生能力引入与分阶段 `targetSdk 34→35→36`；补充节 | T4：`enableEdgeToEdge()`、Predictive Back、API 36 `Notification.ProgressStyle` Live Updates；暂缓 `targetSdk 37` 直至 `ACCESS_LOCAL_NETWORK` | 仍为 `targetSdk=34`，归 Card E | 分别在 API 34 基线与 API 35/36 验证两条路径 | `五源全核/待排期`<br>`尚未实现`<br>Card E（T4） / P1 |
| `H-TECH-04` | 本机运行时载荷重建与校验；handoff、`local-gateway.md` | 同步 `boot.py`/`folder.py` 改动重建 x86_64 & ARM64 载荷，验证 `verify_abi.py` 16 KiB 对齐与 54/54 Python 测试 | 基线 Python **54/54 PASS** + Relay **26/26 PASS**（`#30`）；改 `boot.py` 后须重建载荷 | Card E（T6）重建双架构载荷并跑通 ABI 与全测试 | `五源全核/基线通过`<br>`部分实现`<br>Card E（T6） / P1 |

### 5.2 仓库历史与 PR 全量对账（`H-HIST-01`..`H-HIST-02`）

| 编号 | 主题与来源 | 实际核查结论（`#14` 源码对账） | 验收与跟踪 |
| --- | --- | --- | --- |
| `H-HIST-01` | 全量远端分支/Tag/历史提交/PR 引入方式对账；补充节 | `main` = `origin/main` = `501ce46`（256 线性提交，0 merge）；远端 2 分支、1 PR（PR #1 `minSdk 26->34`）、21 Tag（至 `v1.0.8-47` `c591d42`）；**0 遗漏/未移植代码** | `五源全核` / `已实现但仍待验证` / P0 |
| `H-HIST-02` | 历史有效遗漏差异整合；补充节 | 确认 0 遗漏历史代码需补移植；历史引入的人为限制（`75f581a`/`f1f3e49`/`e55a32d`）全部归入 `H-RESTR-01..18` 正式清除 | `五源全核` / `已实现但仍待验证` / P1 |

### 5.3 第八章人为限制来源复查台账（`H-RESTR-01`..`H-RESTR-18`）

| 编号 | 核查限制项 | 精确代码定位（`501ce46`） | 限制来源 | 消除 / 可配置方案与当前状态 | 关联条目 | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- | --- | --- | --- |
| `H-RESTR-01` | 5 分钟不可续授权窗口 | `MobileActionWindow.kt:34-47` | `R-SRC-7` | **`@connector-v2` 消除中**→全 5 档有效期 | `U17`, `V2-02`, `V4-07` | `五源全核/修复中` / `部分实现` / P0 |
| `H-RESTR-02` | 25s 确认 / 30s 回复窗口 | `MobileActionFlow.kt:248`、`MobileRequestProcessor.kt:12-13` | `R-SRC-2`（35s lease）+ `R-SRC-7` | **`@connector-v2` 消除中**（范围内自动执行不再受 25s 弹窗阻断） | `V1-01`, `V2-03` | `五源全核/修复中` / `部分实现` / P0 |
| `H-RESTR-03` | 强制停留当前私聊 | `MobileActionChat.kt:88`、`MobileSharingSession.kt:161` | `R-SRC-7` + `R-SRC-8` | **待派发 Card B**：跨会话/后台持久连接器工作器 | `V1-11`, `V2-03` | `五源全核/待认领` / `尚未实现` / P0 |
| `H-RESTR-04` | 离开页面/应用即停 | `MobileActionChat.kt:107-111,204-212,234-236`、`MobileSharingPanel.kt:193-200` | `R-SRC-7` + `R-SRC-8` | **待派发 Card B**：区分正常离开 vs 显式停止/撤权 | `V1-11`, `R04` | `五源全核/待认领` / `尚未实现` / P0 |
| `H-RESTR-05` | 锁屏撤销全部能力 | `PhoneLock.kt:11-39` 接入 5 处调用点 | `R-SRC-7`（OS 仅限前台 UI/传感器 `R-SRC-1`） | **待派发 Card B**（待 `#29` 合入）：尊重 `allowScreenLocked` | `V1-11`, `V2-01`, `R04`, `R26` | `五源全核/待认领` / `尚未实现` / P0 |
| `H-RESTR-06` | 每次操作均须确认 | `MobileActionFlow:275`、`MobileRequestProcessor:58`、`MobileLocation:133,152`、`PhoneBridge:50`、`PhonePermissions:57-85`、`MobileActionControls:82` | `R-SRC-7` | **`@connector-v2` 消除中**→按能力与操作自选 `AUTO_IN_SCOPE` / `ALWAYS_ASK` | `U17`, `V2-02`, `V2-03`, `V4-07` | `五源全核/修复中` / `部分实现` / P0 |
| `H-RESTR-07` | 手动等待 30s 工具缓存刷新 | `MobileActionWindow.kt:6-31` | `R-SRC-2`（~30s 缓存）+ `R-SRC-7`/`8` | 持久设备注册 + **Card B** 消除客户端阻塞 | `V1-09` | `五源全核/待认领` / `尚未实现` / P0 |
| `H-RESTR-08` | 强制开新私聊会话 | `MobileActionChat.kt:71-79,156-160` | `R-SRC-7` + `R-SRC-8` | **待派发 Card B**：热同步工具可用性 | `V1-09`, `E-04` | `五源全核/待认领` / `尚未实现` / P1 |
| `H-RESTR-09` | 固定调用次数/租约动作上限 | `MobileConnectorClient:145`（上游单次 claim 4，应循环拉取）、`PhoneComputerProtocol:87,117-128`、`PhoneShell`、`PhonePermissions`、`PhoneAssist` | `R-SRC-2` + `R-SRC-7` | 连续拉取 + 解除客户端单租约/队列硬上限 | `A-12`, `V1-01`, `V2-03`, `V4-07` | `五源全核/修复中` / `尚未实现` / P0 |
| `H-RESTR-10` | 固定读取量/返回长度上限 | `MobileRequestProcessor:80-134`、`PhoneFolder:239,256`、`folder/attachments/feeds.py`、`MobileCapabilitiesClient:18` | `R-SRC-2`（128KB 回包）+ `R-SRC-7`/`8` | 改标准分页/游标并在协议界内高效分页 | `V1-01..07`, `K-01` | `五源全核/修复中` / `尚未实现` / P1 |
| `H-RESTR-11` | 固定参数裁剪/子集限制 | `MobileRequestProcessor:80-134`、`MobileActionFlow:108-156`、`MobileConnectorClient:106-108` | `R-SRC-7`（另见 `DISC-08` 上游缺口） | **`@upstream-connector` + `@connector-v2` 消除中** | `V1-02..07`, `U17` | `五源全核/修复中` / `尚未实现` / P0 |
| `H-RESTR-12` | 固定目录范围/根目录限制 | `PhoneFolder.kt:20`、缺 `MANAGE_EXTERNAL_STORAGE` | `R-SRC-1`/`5` + `R-SRC-7` | **`@upstream-connector` 消除中**（`MobileStorageAccess.kt`） | `V3-01..03` | `五源全核/修复中` / `尚未实现` / P0 |
| `H-RESTR-13` | 固定文件大小上限与单次单文件写 | `PhoneFolder:20,286`、`folder/office/attachments/feeds.py`、`ServerDeliveryClient:316`、`ComposerAttachment:7-8`、`PhoneSkillStore` | `R-SRC-2` + `R-SRC-7`/`8` | `@upstream-connector` + `@files-voice-sys-ku` 解除客户端自设硬限 | `K-04`, `K-05`, `V3-04`, `R04`, `R22` | `五源全核/修复中` / `尚未实现` / P1 |
| `H-RESTR-14` | 禁止后台接收与执行 | 无连接器后台服务、`RelayJobs.kt` 15m+ JobScheduler、`relay/ledger.py` 48 候选 | `R-SRC-1` + `R-SRC-2` + `R-SRC-7`/`8` | `@unwire-cron-relay` 补 `/wake` + **Card B** 建后台服务与 WorkManager 2.12.0 | `V1-10`, `V1-11`, `U16` | `五源全核/部分修复中` / `尚未实现` / P0 |
| `H-RESTR-15` | 多处只读 UI 墙（配对/文件/能力/云主机/子代理/Cron 写总闸/死屏） | 见 `#14` + `#41`（含 `allowItemWrites=false` 与 3,500+ 行 `= false` 死屏） | `R-SRC-7` | **全部拆墙中**（`@upstream-desktop`/`@upstream-connector`/`@cap-memory-mn`/`@channels-agents-ip`/`@files-voice-sys-ku`/`@unwire-cron-relay`） | `A-11`, `I-04`, `K-01`, `M-02..03`, `N-01..03`, `O-01`, `V1-09`, `BLIND-01/03` | `五源全核/全面拆墙中` / `尚未实现` / P0 |
| `H-RESTR-16` | 重复登录 / 重复授权 / 手输中继码 | 5 分钟窗反复重授、`RelaySettings:282-298` 手输一次性码 | `R-SRC-7` + `R-SRC-8` | `@connector-v2` 消除重复授权 + `@upstream-connector` `POST /pair` | `A-08`, `V2-02`, `V1-09` | `五源全核/修复中` / `尚未实现` / P1 |
| `H-RESTR-17` | 手动进入多层系统设置 / 缺返回自动检测 | `ListeningViews:183` 跳通用 `ACTION_SETTINGS`；缺 All-Files 直达；多处缺返回自动复查 | `R-SRC-1` + `R-SRC-7` | **待派发 Card C**：`SystemPermissionRouter.kt` 统一精确子页 + `onResume` 自动检测 | `V3-02`, `U-01`, `U-04`, `DISC-03` | `五源全核/待认领` / `尚未实现` / P0 |
| `H-RESTR-18` | 审计新发现限制（版本白名单 + `boot.py` + 拦 `/api/files` + 拦局域网 `http://`） | `MobileConnectorClient:21`、`boot.py:41,78,100`、`LibraryArtifactIndex:17`、`DashboardServerStore:56` | `R-SRC-7` | 全部 4 处均已在修复中（`@providers-cd`/`@upstream-connector`/`@files-voice-sys-ku`/`@unwire-cron-relay`） | `DISC-01/02/07`, `BLIND-08` | `五源全核/修复中` / `尚未实现` / P0 |

### 5.4 第六章系统提示词与 Agent 自主性（`H-PROMPT-01`..`H-PROMPT-02`）

| 编号 | 主题与来源 | 实际契约与现状（`#14` 核实） | 跟踪（调查进度 / 统一状态 / 优先级） |
| --- | --- | --- | --- |
| `H-PROMPT-01` | `PhoneContextPrompt.kt` 与 `MobileReadingPreset.kt` 预览与首轮发送一致性；Ch.6、`AGENTS.md` | **静态审查 PASS**：共用 `preparePhonePrompt() -> previewPhonePrompt()`，零偏离；待原版抓包实测 | `五源全核/待原版联调` / `已实现但仍待验证` / P0 |
| `H-PROMPT-02` | 全应用提示词、工具描述与附加上下文净度；Ch.6、`product-philosophy.md` | **静态审查 PASS**；`@providers-cd` 正修复 `boot.py:78` `tool_search`；V.2 落地时同步更新 `folder.py:13` 客观描述 | `五源全核/待原版联调` / `已实现但仍待验证` / P0 |

### 5.5 第五章移动端交互硬性要求与 R15 性能（`H-UX-01`..`H-UX-03`）

| 编号 | 主题与来源 | 实际契约与现状 | 跟踪（调查进度 / 统一状态 / 负责人 / 优先级） |
| --- | --- | --- | --- |
| `H-UX-01` | 禁止一般内容常驻传统 Scrollbar；Ch.5 | 新模块均遵守无常驻滚动条规则；Card D 接线阶段巡检存量页 | `五源全核/待存量巡检` / `部分实现` / Card D / P2 |
| `H-UX-02` | 竖屏单手重构与渐进式披露信息架构；Ch.5；关联 `R18` | 各功能模块正完码/编码中；**Card D 接线冲刺**按 Ch.5 参考架构统一挂载 | `五源全核/待接线集成` / `部分实现` / Card D / P1 |
| `H-UX-03` | R15 长回复流式输入与长历史首屏渲染性能；Ch.5、handoff；关联 `R15, R19` | **`@perf-r15` 已完码（`#45`，9 文件含 8 组单测与 `ChatScreen.kt` 18 行钩子）**，待 `@verifier-1` 审查、`@integrator` 跑测与中文/分屏/大字整包实测 | `五源全核/完码待验` / `部分实现` / `@perf-r15` / P0 |

---

## 6. 十层分层验证总台账（第十一章）

| 追踪编号 / 批次 | 目标提交 / 构建 | L01 源码 | L02 编译 | L03 单元 | L04 集成 | L05 模拟器(API 34+) | L06 原版 Hermes | L07 真实模型 | L08 外部服务 | L09 真机(ARM64) | L10 Release | 替身 / 未覆盖与说明 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 历史参考（旧候选） | `5e7cf25` (Build 47 cand) | `PASS`(部分) | `PASS` | `PASS`(874) | `SYNTH` | `SYNTH`(单项) | `SYNTH`(部分) | `UNV` | `UNV` | `UNV` | `UNV` | 历史线索，不代替后续提交验收 |
| 远端已发基线 | `v1.0.8-47` (`c591d42`) | `PASS` | `PASS`(远端) | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `PASS`(旧版) | 仅作升级起点 |
| Android 基线 + T0 Batch 1 | `501ce46` + B1 (`#24`) | `PASS` | `PASS`(256s) | `PASS`(149套/914项) | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | 0 失败 0 跳过；含 Batch 1 43 文件 |
| Python 运行时与中继基线 | `501ce46` (`#30`) | `PASS` | `N/A` | `PASS`(54+26项) | `PASS`(中继) | `N/A` | `SYNTH`(本机源) | `N/A` | `N/A` | `N/A` | `N/A` | `gateway/runtime/tests` 54/54 + `relay/test_relay.py` 26/26（`-B`） |
| 批次 1：`H-TECH-02` (T0 58 文件) | `@api34-cleanup` (`#29`) | 完码待审 | 跑测中(`#30`) | 跑测中(`#30`) | `UNV` | `UNV` | `N/A` | `N/A` | `N/A` | `UNV` | `UNV` | `@verifier-1` + `@integrator` 验证中 |
| 批次 2：`H-TECH-01` (T1 5 文件 + CI) | `@tech-audit` (`#39`) | 完码待审 | 排队中 | 排队中 | `UNV` | `UNV` | `N/A` | `N/A` | `N/A` | `UNV` | `UNV` | 需在线同步 AGP 9.5.3 与新依赖 |
| 批次 3：`F-01..04`, `E-08/11` (8 文件) | `@android-audit` (`#44`) | 完码待审 | 排队中 | 排队中 | `UNV` | `UNV` | `UNV` | `N/A` | `N/A` | `UNV` | `UNV` | 提问时间轴 + 自动归档 + 显式斜杠命令 |
| 批次 4：`H-UX-03` / `R15` (9 文件) | `@perf-r15` (`#45`) | 完码待审 | 排队中 | 排队中 | `UNV` | `UNV` | `UNV` | `N/A` | `N/A` | `UNV` | `UNV` | 含 8 组性能/锚点单测，待整包设备实测 |
| 批次 5：`L-01..04` (10 文件) | `@web-comment-l` (`#46`) | 完码待审 | 排队中 | 排队中 | `UNV` | `UNV` | `UNV` | `UNV` | `N/A` | `UNV` | `UNV` | GeckoView WebExtension 批注 + 2 组单测 |
| 批次 6：`W-01..04`, `X-01..03` (11 文件) | `@tech-audit` (`#47`) | 完码待审 | 排队中 | 排队中 | `UNV` | `UNV` | `UNV` | `N/A` | `UNV` | `UNV` | `UNV` | 14 主题/OKLCH/VS Code `.vsix`/Onboarding + 3 组单测 |
| 10 轨活跃编码中 | `#18`–`#43` | 编码中 | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | 逐片交 `@verifier-1`/`@verifier-2` + `@integrator` 串行验证提交 |
| `V4-01`..`V4-07` 自然语言集 | 待接线后端到端验收 | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | `UNV` | 必须真实模型自主多步调用 + 0 次额外交互取证 |

---

## 7. 独立调查与盲审增量发现区

### 7.1 四路源码审计增量发现（`DISC-01`..`DISC-15`）

| 发现编号 | 发现来源 | 所属模块与关联编号 | 发现内容与源码/协议证据 | 处置结论与派发 | 统一状态 |
| --- | --- | --- | --- | --- | --- |
| `DISC-01` | `@android-audit` (`#14`) | C / D / H-PROMPT (`A-12`, `C-02`, `D-08`, `H-RESTR-18`) | `gateway/runtime/boot.py:41,76-87,100` 硬编码 `tools.tool_search.enabled="off"`、`title_generation.model_upgrade_enabled=False`、收窄 `platform_toolsets.cli` 并强制 `api_mode="chat_completions"` | `@providers-cd`（`#34`）清除并补 `test_boot.py` 回归 | `尚未实现` |
| `DISC-02` | `@android-audit` (`#14`) & `@upstream-connector` (`#27`) | V.1 / H-RESTR (`V1-01/03/06`, `H-RESTR-09/11/18`) | `MobileConnectorClient.kt:21,78,90-116,145` 硬编码仅允 `{"2.0.2","2.0.3","2.0.4"}`、禁组合注册 `write` 与 `location`/`calendar.read`、硬编码健康/联系人为空 | `@upstream-connector`（`#33`）在 `MobileConnectorProtocolV2.kt` 彻底解除 | `尚未实现` |
| `DISC-03` | `@android-audit` (`#14`) | U / V.3 / H-RESTR (`U-01`, `V3-02`, `H-RESTR-17`) | `ListeningViews.kt:183` 跳转 TTS 设置使用通用 `Settings.ACTION_SETTINGS` 而非 `com.android.settings.TTS_SETTINGS` | `@files-voice-sys-ku` 建 TTS 直达辅助 + **Card C** 修复 `ListeningViews.kt:183` | `尚未实现` |
| `DISC-04` | `@android-audit` (`#14`) | 版本与历史 (`H-HIST-01`) | 远端已发 `v1.0.8-47`（`c591d42`，为 `main` 祖先），本地 Tag 仅至 `v1.0.8-46` | 已同步矩阵与 `handoff.md` | `已实现但仍待验证` |
| `DISC-05` | `@tech-audit` (`#21`) | H-TECH (`H-TECH-01/02/03`) | (1) `AndroidManifest.xml:18` 冗余 `EXECUTE_APP_FUNCTIONS`；(2) `lifecycle` 编译 `2.10.0`/运行 `2.11.0` 分裂；(3) `targetSdk 37` 强制 `ACCESS_LOCAL_NETWORK` | (1) `#29` 已删待验；(2) `#39` 已统一 `2.11.1` 待验；(3) 记入 `H-TECH-03` 暂缓 37 | `部分实现` |
| `DISC-06` | `@tech-audit` (`#21`) | H-TECH (`H-TECH-01/02`) | `docs/technology-versions.csv` 过期且 `main` 缺少 `.github/workflows/` CI | `#39` 已更新 CSV 并新增 `android-ci.yml`，待验证 | `尚未实现` |
| `DISC-07` | `@android-audit` (`#14`) | A / K / H-RESTR (`A-11`, `K-01`, `H-RESTR-15/18`) | `LibraryArtifactIndex.kt:17` 拦截 `/api/files` & `/api/fs`；`MultiServerAndCloudClient.kt:362-386` 禁 Cloud `/start`/`/token`/`/connect` | `@upstream-desktop` 解 Cloud + `@files-voice-sys-ku` 解 `LibraryArtifactIndex.kt:17` | `部分实现` |
| `DISC-08` | `@upstream-connector` (`#27`) | V.1 / V.4 (`V1-02/05/07`, `V4-01/02/05/07`) | **经源码证实之上游协议限制**：`hermes-mobile-app-connector` `2.0.4`（`104633df`）缺 `calendar.update/delete`/日历 `alarms`/RRULE、`reminders.delete`/节假日跳过参数；Core `liveness.py:56` `UserDeviceDescriptor.os` 仅允许 `windows\|macos\|linux` | 如实标为上游限制；Android 执行器仍完整实现全部 CRUD/提醒/RRULE/节假日评估，并协同 Hermes Cron 与本机/远端分列验收 | `经证实的平台或上游限制` |
| `DISC-09` | `@upstream-connector` (`#27`) | V.1 (`V1-06`, `V4-06`) | **经证实之 Android 平台限制**：35 项 `HEALTH_METRICS` 中 `stand_minutes` 在 Android Health Connect 无对应类型；其余 34 读 + 12 写原生支持 | `MobileHealthConnectExecutor` 支持 34 读 + 12 写，`stand_minutes` 如实返 `unavailable` | `经证实的平台或上游限制` |
| `DISC-10` | `@upstream-desktop` (`#26`) & `@upstream-connector` (`#27`) | C (`C-01`, `C-29`) | `v1.0.8` 另有 **19 家官方 T1 内置提供商**（含 `nous`/`opencode-go`[含额度]/`ai-gateway`/`huggingface`/`nvidia`/`deepinfra`/`llamacpp` 等） | `@providers-cd` 纳入 `ProviderCatalog.kt` 全量官方元数据 | `尚未实现` |
| `DISC-11` | `@upstream-desktop` (`#26`) | E (`E-11`, `E-13`, `E-15`) | `hermes_cli/commands.py` 共 **91 条规范斜杠命令**（3 派发类）+ 跨重启持久 `hold_queue`（`prompt.{resume_queue,replace_queued,steer_queued,resolve_unknown}`） | `#44` 已扩展 `SlashCommandOverlay.kt`；`prompt.resume_queue` 归 Card A | `尚未实现` |
| `DISC-12` | `@upstream-desktop` (`#26`) | D (`D-05`, `D-08`) | `v1.0.8` 共 **11 个内置辅助模型槽** + 插件自注册槽 + MoA 预设 | `@providers-cd`（`#34`）完整纳入 `ModelAdvancedSettingsScreen.kt` | `尚未实现` |
| `DISC-13` | `@upstream-desktop` (`#26`) | O / P (`O-01`, `O-04`, `P-10`) | Cron **26 个完整字段**（含 `jitter_seconds`/`monitor_script`/`monitor_url`/`failure_deliver`/`context_from`/`wrap_response`）、Webhook `coalesce` 与 Shell Hooks `/api/ops/hooks` | `@unwire-cron-relay`（`#42`）补全 26 字段；`@files-voice-sys-ku`（`#43`）补 Webhooks | `尚未实现` |
| `DISC-14` | `@upstream-desktop` (`#26`) | P / U (`P-06/07/08/11`, `U-01`) | 21 内置 + 119 Catalog 渠道（含 `feishu`/`weixin` iLink QR/`wecom`/`dingtalk`）+ WhatsApp QR；全双工 Live Voice（6 模式）+ 唤醒词 `wake.*` | `@channels-agents-ip` 建渠道；`@files-voice-sys-ku` 建全双工 Live Voice | `尚未实现` |
| `DISC-15` | `@upstream-desktop` (`#26`) & `@upstream-connector` (`#27`) | J / S / V.1 (`J-04`, `S-05`, `V1-10`, `U16`) | `hermes serve` 侧车暂不发 `on_session_prompt`；`POST {relay}/activity` 32 Agent 快照；Debug Share 为 fail-closed 512KB → `paste.rs`/`dpaste.com` **6h 自动删** | Debug Share 交 `@devops-qrs`；`/activity` 交 `@unwire-cron-relay` + `@channels-agents-ip` | `尚未实现` |

### 7.2 第 1 轮独立无清单盲审增量发现（`BLIND-01`..`BLIND-12`，来源：`#41` 100% 零上下文盲审）

> 以下 12 项为全新无上下文盲审在 `v1.0.8` (`a6a70598`) + `connector` `2.0.4` (`f8af1811`) + `main` (`501ce46`) 上独立检出的重大缺陷与功能遗漏，单独归因追踪。

| 盲审编号 | 严重度 | 所属模块与关联 | 独立盲审发现与精确证据（`#41`） | 处置与责任人 | 统一状态 |
| --- | --- | --- | --- | --- | --- |
| `BLIND-01` | **P0 致命** | O (`O-01`, `O-02`, `U09`, `H-RESTR-15`) | **Cron 生产写总闸锁死**：`allowItemWrites` 默认为 `false`（`ScheduledTaskClient.kt:100`、`ScheduledTasksScreen.kt:249`、`Api.kt:103` 及 `MainActivity.kt` 全部 5 处调用点），导致运行时编辑/删除/暂停/恢复/触发/取消全被静默禁用 | **`@unwire-cron-relay`（`#42`）修复中**；`MainActivity.kt` 5 处调用点随 Card D 清除 | `尚未实现` |
| `BLIND-02` | **P0 致命** | A / E / S / X（全局 WS 协议） | **WS 反向请求静默丢弃导致后端卡死 120–300 秒**：`NativeGatewaySocket.kt:330,910-927` 声明 `server_requests: true` 却静默丢弃约 15 种服务端主动请求（`sudo`/`secret`/`vault.*`/`connection.request`/`setup_beat`/`theme.pick`/`tour`/`tip.show`/`terminal.read`/`preview.*`/`window.read`/`display.install.sudo`/`voice.live.grant`） | **`@unwire-cron-relay`（`#42`）修复中**（路由交互式弹窗 + 任何不支持方法立回 JSON-RPC `4404` 绝不静默丢弃） | `尚未实现` |
| `BLIND-03` | **P0 重大** | E / I / J / O / T (`E-07/12`, `I-04`, `J-01`, `O-04`, `T-01`) | **3,500+ 行已写成但被硬编码锁死的死屏与未接线调用**：`KanbanBoardScreen.kt`(1,521L, `kanbanAvailable=false`)、`RoutinesInboxScreen.kt`(1,249L, `routinesInboxSupported=false`)、`AnalyticsScreen.kt` 侧栏/分屏(`analyticsAvailable=false`)、`ForeignSessionImportInlinePanel`、`TaskTemplateDialog.kt`、`subagent.steer/interrupt/tail`、`redirectRunningSession`、`handoff.state/fail` | **`@unwire-cron-relay`（`#42`）** 替换 `Wave2WorkspaceController.kt` 硬编码 `false` 为真实能力判断 + `@channels-agents-ip` 接通子代理控制 | `尚未实现` |
| `BLIND-04` | **P0 重大** | J / V.1 (`J-04`, `V1-10`, `U16`) | **Relay 缺 2 个上游端点触发 404/1 小时退避**：`relay/server.py` 缺失 `POST /activity`（导致上游连接器 404 退避 1 小时）与 `POST /devices/{device_id}/wake`（导致 `mobile_*` 工具请求无法后台静默唤醒手机） | **`@unwire-cron-relay`（`#42`）修复中**（补齐两端点 + `GET /v1/activity` + `relay/test_relay.py` 单测） | `尚未实现` |
| `BLIND-05` | **P0 重大** | V.1 / V.2 (`V1-01`, `V1-05`, `V2-05`, `U17`) | **连接器 Scope 抖动误取消 + 重启闹钟失效**：(1) 上游 `bridge.db` 在任意 `PUT /devices/{id}` 改动 `scope`/`features` 时立刻取消全部在途与缓存请求，活动轮次内必须杜绝无谓重注；(2) `MobileReminders` 本地闹钟在重启后（`BOOT_COUNT`）全部失效且无 `BOOT_COMPLETED` 重排器 | (1) 已通知 `@connector-v2` & `@upstream-connector` 实现防抖与仅变更写入；(2) `@files-voice-sys-ku`（`#43`）实现 `MobileRemindersBootReceiver.kt` | `尚未实现` |
| `BLIND-06` | **P1 重要** | J / E (`J-02`, `E-02`) | **`ApprovalCard`（`UiBlocks.kt:1100-1155`）交互残缺**：缺少 `allow_permanent == true` 时的 `"always"` 按钮、缺少可选拒绝 `reason` 输入框、未展示上游沙箱字段（`kind`/`path`/`access`/`host`/`risk`/`tool_name`） | **`@unwire-cron-relay`（`#42`）修复中** | `尚未实现` |
| `BLIND-07` | **P1 重要** | E / K (`E-15`, `K-05`, `R16`) | **音视频与 PDF 附件上传协议缺失**：`NativeAttachmentUpload.kt:82` 从未调用 `media.attach_bytes` 或 `pdf.attach` | **`@unwire-cron-relay`（`#42`）修复中** | `尚未实现` |
| `BLIND-08` | **P1 重要** | A (`A-01`, `A-06`, `H-RESTR-18`) | **局域网/Tailscale `http://` 被硬拦截 + 版本号硬判能力**：(1) `DashboardServerStore.kt:56` 阻止直连私有网段/Tailscale `http://` 服务器；(2) `HermesFeatures.kt` 按原始 semver patch 门控而非能力标志 | (1) `@unwire-cron-relay`（`#42`）放开显式确认的私有网段/Tailscale `http://`；(2) `HermesFeatures.kt` 能力标志迁移归 **Card A** | `尚未实现` |
| `BLIND-09` | **P1 重要** | M / O / S (`S-02/03`, `O-04`, `P-10`) | **缺失 Vault / `.env` / 原始 YAML 配置 / Checkpoint Rollback / Inbound Webhooks CRUD**：上游 `vault.*`、`/api/env`、`/api/config[/raw]`、`rollback.*`、`/api/ops/checkpoints` 与 `/api/webhooks*` 均未实现 | **`@files-voice-sys-ku`（`#43`）实现中** `VaultAndConfigClient/Screen.kt` | `尚未实现` |
| `BLIND-10` | **P1 重要** | U (`U-03`) | **缺失 `hermes://` 深链接协议**：未处理 `hermes://launch`、`plugin/install`、`skill/install`、`blueprint/<name>`、`connections/done` | **`@files-voice-sys-ku`（`#43`）实现中** `HermesDeepLinks.kt` + Card D Manifest 接线 | `尚未实现` |
| `BLIND-11` | **P2 扩展** | C / M / R / S (`C-29`, `M-04`, `R-01`, `S-01`) | **缺失 Bot Screen（`display.*` / `WS /api/display/ws`）、本地 `llama.cpp` GGUF 管理器（`/api/local-models/*` 18 路由）与 Hosted OAuth Connectors（`connectors.*`）** | **`@api34-cleanup` 已完码（`#87`，9 新文件）**：`LocalModels*`、`BotScreen*`、`HostedConnectors*`，待 `@verifier-3` 与 `@integrator` 验通 | `尚未实现` |
| `BLIND-12` | **P2 工程** | H-TECH / W (`H-TECH-01`, `W-02`) | **国际化缺失 + Release 未开启 R8 压缩混淆**：(1) UI 文案硬编码 `zh-CN` 缺乏多语言资源体系；(2) Release 构建 `isMinifyEnabled = false` | 纳入 **Card E** 评估 Release R8/ProGuard 规则验证与后续 i18n 资源抽离方案 | `尚未实现` |
