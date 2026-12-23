# 共享控件与领域反查

本页记录 `13598e2f…` 的分工依据，仅作整合对照。[复跑说明](verification.md)中的最终活跃树检查必须重新执行。

## 分工

以下是证据工作量。入口、共享组件与循环或条件存在多对多关系，三列不能合计为功能数量。按 `assignments.csv` 的分工列领取，混合分工若跨下列组则由公共层协调。路径候选可能落入使用方以外的组，按代码路径重新交叉核对。

| 任务组 | 入口锚点 | 共享组件使用 | 数据与条件 |
| --- | ---: | ---: | ---: |
| AC UX OP GW | 831 | 201 | 548 |
| RD CH VO | 777 | 212 | 212 |
| AG TK PJ | 684 | 226 | 288 |
| MD CP | 658 | 232 | 348 |
| AU DV | 512 | 149 | 198 |
| PH OS | 448 | 107 | 235 |
| FL WB LK | 282 | 68 | 55 |
| 跨域或待指派 | 266 | 140 | 70 |

另有 899 条异步作用、636 条行为、8,637 条分支和 2,348 条选项等补充证据，不能从按钮表直接推断。服务侧应交给逆向核查者独立复查。静态证据中有 1,801 条 Android 侧服务记录、315 条 SDK 或清单记录、52 条连接器、22 条中继、26 条运行时、4,418 条锁定上游、10,808 条目录或资源及 552 条构建或说明。核对实际执行范围、版本、依赖条件和生效路径后再判断哪些有产品作用。

共享控件使用中有 190 处能看见组件内动作、在调用位置却没有直接展开相应物理操作。优先反查 `LinkRow`、`HermesBannerActionChip`、同名局部 `action`（各 8 处）、`AssistantFencedCode`（5 处）、`ApprovalCard` 和 `rememberNotificationRequest`（各 4 处）。查 `consumers.csv` 的“组件内另需核实的入口”，再回读条件、循环来源、分派及数据的实际去向。

## 公共行为边界

- `common-menu` 按实际调用记录关闭与长按定位。菜单项的执行由命令所属业务核验。
- `common-copy` 与 `common-reader-*` 记录私聊和群聊的双击、读屏打开、正文滚动与选区、复制、编辑草稿、保存文件及阅读副作用。群中逐字显示未结束时，阅读器已持有完整回答，行内复制仍要求显示完成。核对最终产品是否保留该差异。重写按钮只打开编辑。提交、回退、撤销、冲突与恢复另查 CH06。
- 私聊焦点上的 `client.activity` 与可见行的标记分别核对。后者可能有已登记的 `/v1/read` 或本机来源的 `/v1/result`。锁屏或失焦停止前台作用，读取消息不答复审批。自托管中继的注册、投递、周期调度与注销另查 OS08。
- `common-refresh` 记录有在途读取时的两种手动操作和数据与存储的本机重查。其余刷新须按下面的实际调用分派。这里的 60 条公共记录仍待独立复核和执行断言。

## 刷新调用点

`RefreshableContent.refresh` 收到下拉或读屏「刷新」时，若请求已发或回调为空，直接拒绝。否则标记本次请求，仅在调用方没有报告刷新中时执行回调。读取结束约 160 毫秒后复位。未传 `onRefresh` 的 50 个资料布局实例默认 `null`，没有这两种入口。其余 27 处明示参数中仍有条件开关。用 `refresh.csv` 的证据键核对两种触发、参数、服务候选和实际回调。明示参数多于可用入口不代表漏做。

| 所属 | 调用位置 | 应追踪的业务分支 |
| --- | --- | --- |
| AG02 | BotManagementScreen | revision 更新后实际加载的 Bot 与权限 |
| TK02 | GlobalBotApprovalScreen | busy 与 refreshing 二次拦截、审批范围 |
| DV05 | BotScreenView | refreshStatus 读取状态和异常恢复 |
| OP08 | DataAndStorage | 本机计数及撤权，见公共事实 |
| AU07 | HostedConnectorsScreen | refreshOverview 与已选连接器 refreshTools(force) |
| MD07 | LocalModelsScreen | refreshAll 与轮询、鉴权终止 |
| AU05 | MessagingChannelsScreen | revision 触发重读及失效 |
| MD05 | ModelAdvancedSettingsScreen | refreshTick 和本机参数偏好重读 |
| AG01 | ProfileSettingsBot | 审批重读、档案 reload、错误 notice |
| AC06 | ProfileSettingsScreen | 云端入口可见且展开时才传回调 |
| MD01 | ProviderManagementScreen | refreshTick、配置范围及凭据状态 |
| TK08 | ParityWorkspaceRoutes 的 AnalyticsScreen | 按天数强制准备、refreshNonce 触发重读 |
| TK08 | ProfileSettingsScreen 的 AnalyticsScreen | 按已核目录与天数调用 usage.prepare |
| CP01 CP04 | BotProfileCapabilities | 技能页远程、仅本机、目录强制刷新、MCP 修订和其余 onRefresh 各自的分支 |
| AG01 | BotProfilePicker | retryChat 批次和 onRetry，传入刷新中始终为假 |
| RD01 | ChatScreen | 末尾、异常、分支预览及特定预览调用 onRetryHistory，其余有更早内容时 loadMore |
| TK03 | CommandCenterScreen | refreshCommandCenter 的各服和任务状态 |
| DV01 | GitReviewScreen | 当前工作目录、权限和版本 |
| OP07 | LogsViewerScreen | fetchFilteredLogs 的筛选及非静默错误 |
| FL05 RD01 | Root 的成果库 | refreshLibraryArtifacts 与 directoryPolling.pull 两个动作 |
| PJ01 | MobileProjectsScreen | 主页 catalog.refresh |
| PJ01 | ProjectDetails | 详情 catalog.refresh，另核空状态门控 |
| PJ02 | ProjectFilePane | revision 和当前目录、文本读取 |
| AU01 | ScheduledTasksScreen | 未编辑、可离开和所有者有效时才刷新 |
| TK04 | SubagentThreadReader | 完整线程、尾部或两者，核对目标代理 |
| OP04 | SystemDiagnosticsScreen | 诊断 refresh 的执行位置与能力限定 |
| FL03 | WorkspaceFileBrowserScreen | loadDir 当前路径及无 listing 的起始路径 |

每一项都要区分自动读取和用户明确重试，逐项追到本机、服务端及第三方的最终作用。回调体、字段赋值或按钮语义本身不足以给出联网结论。
