# Hermes Android 开发交接

先保护用户内容、发送对象和授权，再解决卡顿、跳屏和重复操作。
打开未读、接着聊天、查看任务和取回文件后，用户应能回到刚才读的那句话。

首次接手按 [AGENTS.md](../AGENTS.md#只读接手) 了解[当前状态](#当前状态)和[项目沿革](project-history.md)。
当前状态优先于旧计划与历史验收；逐项进度只维护在[覆盖矩阵](feature-coverage.md)。

## 正式工作区与整合基线

### 当前状态

- **版本与发布边界**：公开版 `Latest` 为 **`v1.0.8-50`**（`51`、`52` 为已撤回草稿，原 `52` 冷启动崩溃已修复）。
  冻结个人 ARM64 包 **`53`** 对应原提交 **`c7a0971b`**（同树 `428fd852`，文件
  `build/release-assets-53/Hermes-Android-1.1.2-53-arm64.apk`，SHA-256
  `ea8d0910a360fbfd5367219bc23687bae5acda2d6a2dad796ed45d39116f4edd`）；签名授权**仅限 `53`**，
  严禁公开发布、重签或重发，试用仅限本机恢复聊天覆盖升级。
  当前 `main` 已验收应用基线为 **`88ff5aec`**（含第 15 批日历与节假日修正；文档提交 `1ff365dc` 的 Actions CI `52911106662` 已核 `3483/3483`；
  构建配置见 [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）；
  随后独立补齐 `gateway/runtime/rootfs.py` 可复现外层 gzip 头（`mtime=0`、空文件名、OS 字节 `0xff`，流式 `compresslevel=5` 与 tar 元数据/权限保持）。
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **近期用户可见变化与构建改进**：
  1. **第 15 批日历与节假日**（`88ff5aec`）：`eventStatus` SQL `NULL` 映射为 `"unspecified"`；
     `LocalCalendarBridge` 与 `phone_calendar/events.py` 共用各动作允许参数并明确 `start`/`end` 与 `window_start`/`window_end` 分工、
     报错不回显任意键值；统一 UTC 归一化（`Z`/`+00:00`/`-00:00` → `"UTC"`）；
     新增 `planned_alert_times`、`removed_alert_times` 与 `delivery_status`（`scheduled_in_calendar_db` / `removed_from_calendar_db` / `no_reminders_scheduled`），
     保留兼容字段与重启幂等回执；修正 2027 年节假日 9 处（中国大陆 7、新加坡 2），已核年度之外按国务院令 795 号第二条保留固定公历法定日；
     修复 `DefaultRegionalHolidayCalendar.isWorkingDay` 周末覆盖委托；清理相关 ktlint 格式问题（`app/ktlint-baseline.sha256` 未动）。
  2. **构建可复现减负**：`gateway/runtime/rootfs.py` 改为显式 `gzip.GzipFile(filename="", mode="wb", compresslevel=5, mtime=0, fileobj=raw)` 包裹流式 `tarfile`（`w|`、`GNU_FORMAT`），
     消除仅因打包时刻不同导致的 `runtime.sha256` 抖动与无谓 guest 目录解压。
     同 ABI debug 包 `354,484,811 → 430,239,283` B（`+75,754,472` B）已核为增量 zipflinger 空隙增至 `99,603,472` B（`+77,496,166` B，含单处新 `77,500,315` B 空隙），`comp_sum -1,741,692` B（`runtime.tgz -1,745,208` B），条目数不变仍为 `714`。
- **模块与保护材料**：主界面与路由持续收敛（`MainActivity.kt` 仍为大文件）。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | 运行时单测 `106` 项（`105` 通过 / `1` 跳过，含 `test_rootfs` 异时同摘要、单字节改内容改摘要与 `main()` 校验）、`ui_copy_audit 5615/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、`diff --check` 干净 |
| 主机构建与 CI | 通过 | `88ff5aec` 全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`268` 告警、`30` 提示）与单测 **`376` 套件 / `3,483` 项 / `0F/0E/0S`** 全过；`1ff365dc` CI `52911106662` 已核 `3483/3483` |
| API 34 隔离回归 | 通过 | `88ff5aec` 20 类日常/合体回归 **`107/107 PASS`**（`a9b15001` `58/58` + `a9b15002` `49/49`，覆盖通知进度、草稿连续性、附件/图片恢复、缓存、路由、分屏、长任务、冷启升级、流式崩溃/性能、内存详情、群聊、状态角标与重命名竞态，远端已清理）；此前 `0daba5b0` 8 类交互/审批回归 **`64/64 PASS`** |
| Android `tar` 兼容与升级 | 通过（待终核） | 真实 Android 14 `/system/bin/tar -xzf -` 解压 `rootfs.write_runtime_archive` 合成归档校验文件、硬链接、符号链接、权限与 `mtime=0` 通过；历史合成 `52 -> a0674879` 与 `53 -> ae28b962 (54)` 离线冷开 `×2` 零崩溃，最终 `54` 整合批待复核 `52 -> 最终 54` |
| 临近时刻日历提醒 4 层对照（非真模型成绩） | 部分通过 | `88ff5aec` 隔离 `LOCAL` 日历、真时钟无伪造：第 1 层 `AlarmManager` 调度/触发/取消/改期全部符合（基线 `06:14Z` 触发；删 `_id=21` 零新增唤醒 `37→37`；改期 `_id=20` 替换原闹钟并在 `06:16:56Z` 触发 `37→39`）；第 2 层 `calendar_alerts` 为空，第 3/4 层无通知与声音（模拟器预装 `com.google.android.calendar` 未初始化） |
| 真模型日历实测（`Ollama deepseek-v4.1-flash:1214`） | 通过（写库层） | `88ff5aec` 自然 `V4-01`/`V4-02` 均 `0` 额外交互、`readback=YES`；`V4-01` 建 `_id=29`（`UTC`、`unspecified`、`scheduled_in_calendar_db`），`V4-02` 仅改 `_id=26`（保留 `10m` 提醒并返 `removed_alert_times`）；两例 `window_start`/`window_end` 参数错误 **`5 → 0`**（`V4-01` 仅余 1 次并行缺 `action` 与 1 次无关目录探测）。矩阵维持 `部分实现` |
| 真模型手机操控实测（`Ollama deepseek-v4.1-flash:1214`） | 发现体验缺陷 | `88ff5aec` 配原版 `v1.1.2` + `connector 2.0.4`（手动审批、零预置授权）：任务 1 经 5 张纯英文审批卡（`focus`/`key`/`scroll`/`drag`/`click`），**`5/5` 在点击 Hermes 自身审批卡时触发自触暂停**（`paused_by_user (user_touch)`，含 `1.09s` 确认→恢复测试仍命中），达 6 分钟续跑上限停于主屏（未改便签，共 `32` tc、`7` 次暂停报错）；任务 2 同会话复用已获授权（`key`/`scroll`/`click` **`0` 审批卡**），随后在**零人工触控**下因点开桌面搜索栏误触发 `paused_by_user (user_interaction)` 停止（未开橙子闪购，`8` tc、`1` 次暂停报错）。现场已清理，冻结 `53` 未动 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、已初始化系统日历的通知/响铃送达、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、独立 `ModalBottomSheet` 滚动设备测试 |

### 已知问题与长期红线

- **已知待处理（第 16 批优先级）**：
  1. **自触与误判暂停**：`TouchYieldSentinelOverlay`（`TouchYieldMonitor.kt:828-920`，`FLAG_WATCH_OUTSIDE_TOUCH`）会在用户点击 Hermes 自身审批卡/确认框时误触发 `user_touch` 暂停（5/5 复现）；模型点击 Pixel Launcher 搜索栏（零人工触控）也会误触发 `user_interaction` 暂停。需在不削弱用户让手安全的前提下修复。
  2. **记忆重置发前错误分类**：`executeSingleUseMemoryReset`（`MemoryEditorScreen.kt:132-145`）未排除 `AuthRefreshBackoffApiException` 与 `ServiceReadDeferred`，发前续期 `503`（`maybeAccepted=false`）会误报“可能已部分删除”；修复时须保留真实发出 `503`/断线结果未知的核对路径，两种路径均不自动重发。
  3. **测试与观测缺口**：缺 `NotificationQuickReplyReceiver` API 34 设备测试、合并“大历史+多附件+流式+后台+换网+重开”与发中 `429 Retry-After` 断线重开测试；`c20.png` `执行过程 · 9 步` 曾漏标 `有步骤失败` 且步数高于原始 tool calls；`tool_describe(["computer_use"])` 误报不可用；`focus_app` 对冷启动应用报无窗口；`run_steps` 第 1 步曾报 `RuntimeError`。
  4. **文案与页面细节**：已开本机日历旁未配对提示、思考档位 `默认 → 中等 → 默认` 漂移、系统英文下聊天外框与证书错误中文残留（含已连时 `Gateway stopped` 指示）。
  5. **历史遗留**：Chrome 地址栏聚焦 `Scroll 4096` 假暂停、WebView 113 内层滚动 AX 陈旧、敏感词整页拦截误伤、日常验收集 `V4-03..V4-07` 与真机闭环、`UiBlocks.kt`/`ApprovalReviewContent.kt` 双入口及 `ColdStartRestoreCoordinator.kt` 残留线性扫描。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 第 16 批优先修复记忆重置发前退避/暂缓分类（保留真实发出 `503`/断线核对路径）、`TouchYieldSentinelOverlay` 自触审批卡与桌面搜索栏误判暂停、思考档位漂移、未配对横幅及 `执行过程` 失败角标口径。
2. 补齐 `NotificationQuickReplyReceiver` API 34 设备测试、综合流式/附件/换网/重开测试、发中 `429 Retry-After` 断线重开测试与 `ModalBottomSheet` 测试，并推进全量英文外框、WebView 113、`V4-03..V4-07` 与整合批 `52 -> 最终 54` 复核。
3. 不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
