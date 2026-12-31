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
  当前 `main` 基线为 **`88ff5aec`**（包含第 15 批日历与节假日修正 `9c5f8977`、`b10b5a03`、`129a0921`、`c5a682e7`、`88ff5aec`；
  构建配置见 [`app/build.gradle.kts`](../app/build.gradle.kts)：`minSdk = 34`、`targetSdk = 36`、
  `versionName = "1.1.2"`、`versionCode = 54`，发布构建有意保持 `isMinifyEnabled = false`）；
  内置运行时对齐上游 Hermes Agent `v1.1.2` 与官方连接器 `2.0.4`（兼容远端 `v1.1.1`），原创部分采用 [MIT 许可证](../LICENSE)。
- **近期用户可见变化**：
  1. **第 15 批日历与节假日**：`eventStatus` 为 SQL `NULL` 时明确返回 `"unspecified"`（不再误映射为 `STATUS_TENTATIVE`）；
     `LocalCalendarBridge` 与 `phone_calendar/events.py` 共用各动作允许参数并明确 `start`/`end` 与 `window_start`/`window_end` 分工、
     报错列出该动作支持参数且不回显任意键值；统一 UTC 归一化（`Z`/`+00:00`/`-00:00` → `"UTC"`，保留非整点偏移与具名时区）；
     新增 `planned_alert_times`、`removed_alert_times` 与 `delivery_status`（区分 `scheduled_in_calendar_db`、
     `removed_from_calendar_db` 与 `no_reminders_scheduled`），保留兼容字段与重启后幂等回执一致且不宣称系统闹钟已静默或通知已送达；
     修正 2027 年节假日 9 处日期偏差（中国大陆 7 处、新加坡 2 处：加入 10/28、移除 10/29），
     已核年度（`2025..2027`）之外按国务院令 795 号第二条保留固定公历法定日（`1/1`、2025 年起 `5/1–2` / 此前 `5/1`、`10/1–3`），
     不擅自延伸或猜测补班；移除无消费者的覆盖断言函数；修复 `DefaultRegionalHolidayCalendar.isWorkingDay` 未委托 `evaluateDay` 致周末覆盖失效的问题；
     并清理 `ReplyCalendarAction.kt` 与 `RegionalHolidayCalendar.kt` 的 ktlint 格式问题（`app/ktlint-baseline.sha256` 未动）。
  2. **第 14 批及此前基线**（`d5ae430c`）：应用启动后有界可取消目标窗口就绪等待与原子发前检查、
     审批卡/编辑预览/底栏/倒计时/多请求切换与气泡跟随 App 内语言、原生 `list_apps` 前台事实、独立 `AlertDialog` 滚动失败关闭等。
- **模块与保护材料**：主界面与路由持续收敛（`MainActivity.kt` 仍为大文件）。不改动冻结包 `53`、签名密钥、远端标签、Releases、
  未入库本地设备测试草稿及既有保留材料。

### 分层验证结论

| 验证层 | 状态 | 当前结论与边界 |
| --- | --- | --- |
| 静态门禁 | 通过 | `88ff5aec`：Python `47/47`、`ui_copy_audit 5615/0`、`matrix_test 23/23`、`matrix_facts 5095/0 (incomplete=0)`、`CR=0`、新代码无超 140 字符行、`diff --check` 干净 |
| 主机构建与 CI | 通过 | `88ff5aec` 全 6 源集 `ktlintCheck`、`reviewKtlintBaseline`、`lintDebug`（`0` 错、`268` 告警、`30` 提示）与单测 **`376` 套件 / `3,483` 项 / `0F/0E/0S`** 全过（`d5ae430c` Actions CI `52904121296` 已核 `3479/3479`） |
| API 34 隔离回归 | 部分通过 | `0daba5b0` `hav-a9b14005` **`64/64 PASS`**（8 类：审批披露 `5`、会话审批 `16`、暂停票据 `7`、视口与终态 `5`、路由投递 `18`、让手事件源 `2`、真实交互 `9`[含专用零数据合成探针]、菜单搜索 `2`）。基于 `88ff5aec` 的 20 类日常/合体补充回归即将并行启动（覆盖跨站/Bot 切换、草稿、通知、流式、断线重连、429 与冷启动升级） |
| 升级与冷启动（历史合成验证） | 通过 | 合成 `52 -> a0674879` 离线冷开 `×2` 零崩溃；`53 -> ae28b962 (54)` 同调试签离线冷开 `×2` 零崩溃；最终 `54` 上的 `52 -> 最终 54` 复核留待整合批 |
| 隔离脚本对照（非真模型成绩） | 通过 | `1781f6b0` 隔离原版 `v1.1.2` + 本地 mock（无真实密钥，单列）：英文审批卡全链路无中文混入；冷启动 `轻聊` 零触控诚实返回 `timeout_outcome_unknown` 且紧跟 `capture` 成功；热启动 `ok=true`、`target_selected=true`；冷启中途触控 `4.38s` 即以 `paused_by_user (user_touch)` 中止 |
| 真模型实测（`Ollama deepseek-v4.1-flash:1214`） | 待重测 | 历史基线：`10110f41` 隔离 `LOCAL` 日历 `V4-01`/`V4-02` 本机写库通过（`25.1s`/`27.9s`、0 额外交互，但闹钟响铃与通知送达未验）；`10110f41` 手机操控 `w9_b13_ds` 为旧版待确认基线。将在 `88ff5aec` 新包重测 `#1437` 临近时刻提醒送达对照、`#1438` 自然 `V4-01`/`V4-02` 与 `#1435` 自然多审批 + 新任务 |
| 未覆盖范围 | 未覆盖 | 真实网关冷启动、FCM 与第三方渠道、临近时刻真实闹钟响铃与通知送达、官方连接器 `2.0.4` 日历提醒/修改路径、ARM64 真机与厂商触控回声/功耗、`52` 真实远端 HTTPS 登录升级、独立 `ModalBottomSheet` 滚动设备测试 |

### 已知问题与长期红线

- **已知待处理**：
  1. **日常合体审计新确认缺口**：`executeSingleUseMemoryReset`（`MemoryEditorScreen.kt:132-145`）尚未排除 `AuthRefreshBackoffApiException` 与 `ServiceReadDeferred`，发前续期 `503`（`maybeAccepted = false`）会误报“可能已部分删除”并触发回读；`NotificationQuickReplyReceiver` 仅有 JVM 单测而无 API 34 设备测试；尚缺一条合并“大历史+多附件+流式+切后台+网络切换+重开”以及发中 `429 Retry-After` 断线重开的综合设备测试；`UiBlocks.kt`/`ApprovalReviewContent.kt` 双入口与 `ColdStartRestoreCoordinator.kt` 残留线性扫描待按收益排入第 16 批（`NativeAttachmentUpload` 回退分配已修复）。
  2. 聊天外框文案与连接页证书错误提示在跟随系统英文下仍显示中文（审批卡本身已统一）；
  3. 软件渲染模拟器上 `轻聊` 冷启动常超过当前 `5s` 就绪等待上限（返回诚实不确定结果，不盲目扩大全部动作等待）；
  4. 已开本机日历旁未配对提示、发送前后思考档位与`执行过程`步数口径异常（将在本轮 `V4-01`/`V4-02` 同路径核实）；
  5. Chrome 地址栏聚焦后 `Scroll 4096` 假暂停、WebView 113 内层滚动后 AX 坐标陈旧、敏感词整页拦截误伤、日常验收集 `V4-03..V4-07` 与真机闭环。
- **长期红线**：授权绑定用户、设备、Bot、能力、操作、范围与有效期，撤权即时生效；主题只用 `HermesThemePackSpec`；
  首启与关于页保留非官方身份、Nous Research 致谢与官方入口，关于页永久保留[项目缘起](design-system/plain-language.md#项目缘起)、
  许可原文与[第三方声明](../THIRD_PARTY_NOTICES.md)。

## 下一步

1. 在 **`88ff5aec`** 最终第 15 批包上三路并行验证：远端 API 34 启动 2 组共 20 类日常/合体设备回归；本机模拟器依次完成 `#1437` 临近时刻隔离 `LOCAL` 日历提醒送达对照、`#1438` 自然 `V4-01`/`V4-02` 复验及 `#1435` 自然多审批与授权内新任务。
2. 第 16 批修复 `MemoryEditorScreen.kt:132-145` 续期退避误报并补单测、补齐 `NotificationQuickReplyReceiver` API 34 设备测试及综合流式/网络/重开测试；继续推进 `ModalBottomSheet` 测试、WebView 113 内层滚动、敏感词误伤、全量国际化遗留项及整合批 `52 -> 最终 54` 升级复核。
3. 不重签、不重发 `1.1.2 (53)`，不触碰远端标签与 Releases。
