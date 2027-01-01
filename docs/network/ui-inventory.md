# 从 Android 源码核对用户入口

本工具给[用户任务与业务边界](../feature-coverage.md#用户任务与业务边界)、逐项网络依赖、文案与引导审计提供源码证据。清单行代表一个可定位的触发点、状态或选项。统计正式功能时，应由独立复核员逐一确认用户任务、执行位置、后果和可达性。请把没有网络调用的操作、只有条件满足才出现的入口、失去接线的需求一并保留在调查范围内。

## 重跑与保留阶段基点

在仓库根目录执行。需要 Python 3.11+、可运行 Java 源文件的项目 JDK、Git 支持 `cat-file --batch -Z`。工具从 `gradle/libs.versions.toml` 读取 Kotlin 版本并使用 Gradle 缓存中的编译器及 POM 依赖。也可指定已有的 `HERMES_AUDIT_CLASSPATH`。解析不启动 APK、不下载依赖、不读签名配置。JVM 默认单核、最大堆 320 MiB。

```powershell
$dir = 'build/feature-audit'
python -B -X utf8 scripts/feature_audit/ui_test.py -v
python -B -X utf8 scripts/feature_audit/ui_inventory.py --revision 04fa925e
python -B -X utf8 scripts/feature_audit/ui_check.py --folder "$dir/original" --keys "$dir/ui-main.keys.jsonl"
python -B -X utf8 scripts/feature_audit/ui_inventory.py
python -B -X utf8 scripts/feature_audit/ui_check.py --unbound-review docs/network/ui-unbound.jsonl --variants docs/network/ui-variants.jsonl --keys "$dir/ui-integration.keys.jsonl" --compare "$dir/ui-main.keys.jsonl" --delta "$dir/ui-main-to-integration.delta.jsonl"
```

逐条检查退出码。首次整合的 `ui-integration.keys.jsonl` 由本轮验收协调者持有。保留到新界面逐项比对结束，切勿用新界面覆盖该文件。若该阶段后来已有独立提交，可通过 `--revision <完整提交> --output build/feature-audit/integration` 重建。没有对应提交时，只能从当时源文件重建同一指纹。

后续每轮使用独立输出位置，先对原主线，再对整合中间版本。更新人工记录前先保留其旧来源与认定，按当前源码复核新入口。下列命令只做结构及差异检查。首次整合人工表只用于对应版本的 `--unbound-review` 和 `--variants`。

```powershell
python -B -X utf8 scripts/feature_audit/ui_inventory.py --output "$dir/final"
python -B -X utf8 scripts/feature_audit/ui_check.py --folder "$dir/final" --keys "$dir/ui-final.keys.jsonl" --compare "$dir/ui-main.keys.jsonl" --delta "$dir/ui-main-to-final.delta.jsonl"
python -B -X utf8 scripts/feature_audit/ui_check.py --folder "$dir/final" --compare "$dir/ui-integration.keys.jsonl" --delta "$dir/ui-integration-to-final.delta.jsonl"
```

`--revision` 直接读 Git 对象。省略时包含整合中的变动和未跟踪源码，扫描期间检测到文件改变会报错。输出位于忽略的 `build/`，包括可再生成的 `ui-cache`，由主代理在服务、引导、前后版本和独立验收均使用完后回收。不要把扫描全文、运行日志或现场数据提交到仓库。

## 数据边界与版本

所有 `ui-*.jsonl` 都用 UTF-8 无 BOM，每行一个 JSON 对象。`file` 从仓库根算起，路径分隔符为 `/`。`line`、`end` 为一基行号，含结束行。`startOffset`、`endOffset` 以 LF 归一化文本中的 Unicode 码点计，从零开始，结束位置不包含在内。摘要会压缩空白并在 170 个字符处截断。审核条件、错误处理和回调时始终回读源码范围。

- 同一提交可能对应多份未提交源码。先比 `ui-manifest.jsonl` 的 `revision`、`sourceDigest`、`idVersion`。内容指纹按 `file` 升序，以 UTF-8 依次累加 `file + "\0" + sha256 + "\n"` 后做一次 SHA-256。`sha256` 来自去 BOM、统一换行的文件内容。仅用同一内容指纹的 UI 与服务索引交叉联结。
- Kotlin PSI 遍历 `app/src` 所有生产变体的 Kotlin 文件，包括单独的 debug、release 入口。排除测试源集。解析 XML、扩展 manifest 和现有 JavaScript 事件、命令。新增 Java、AIDL、HTML 页面触发显式报错，需扩展提取器。生成代码、第三方库内部、WebView 运行时 DOM、服务端生成选项、动态反射与来源不明的 OEM 入口另行登记。
- Kotlin 分析复原声明、位置参数、命名参数、尾随 lambda、直接参数引用、嵌套调用和写操作。`resolution` 体现词法解析层级。重载保留多个 `matches`，不能自动选第一个。泛型、类型别名、组合状态记忆、嵌套对象接收者与运行时函数传递仍需人工确认。`ui_check.py` 验证表间引用、计数、唯一键和已识别控件的去向，无法由此证明所有实际业务、网络与引导需求都已验收。

## 消费顺序

|表名（省略 `ui-` 与 `.jsonl`）|关联字段与核对动作|
|---|---|
|`files`、`declarations`、`calls`|`s-` 标识声明，`c-` 标识调用或函数引用。`owner` 含包和嵌套声明，`declaration` 指向确切签名。`calls.parent` 是词法父调用。`matches` 连到目标声明，再查该声明中的下一层调用。服务审计表的 `call_id` 与 `declaration` 在相同指纹下联结。|
|`pages`、`page-links`、`unbound`|`pages` 收录全部 Composable，含基础组件、效果与预览。`page-links.page` 指向被调用声明，`declaration` 指向调用方。沿反向关系回到实际路由、窗口与入口，检查 `parameters`、`conditions` 和分支。仅作为函数引用传递的入口也要找最终执行点。|
|`controls`、`actions`、`templates`、`exclusions`|物理触发点用 `(call,event)` 标识。`controls.ids` 对应展开后的 `actions.id`，`trace[0]` 是物理控件。相同模板可在多个页面实例化，不能按包装函数名或回调去重。`exclusions` 含空参数、显示件和静态无法识别的重载，须核对父行、默认值与无障碍操作。|
|`bindings`、`flow`、`routes`|`trace` 与 `callbackPath` 按位置组成 `(call,event)`，查 `bindings.handler` 的完整范围、调用和赋值。`flow.next` 保留分叉、传给操作的回调和遗漏的形参。`routes` 单列每个 `when` 分支，含 `else`。必须按实际参数和 guard 选分支，并追踪后续状态驱动的弹层或副作用。|
|`options`、`behaviors`、`effects`|枚举声明、目录记录、工厂、滚动、选择、分页、AndroidView、键盘与设备事件分别留证。`effects` 还包括生命周期、回调覆盖和异步收集。界面跳转和隐式网络请求应从效果反查。|
|`copies`、`resources`、`hints`|`copyRefs` 指同声明、控件范围内的语句，按 `call` 查可见文案和语义。`resources` 列本地化变体。`hints` 记录提示、错误、标题等初始化和赋值。按声明、处理器范围、写入字段和展示位置查明因果，邻近文案只作为线索。|
|`components`、`views`、`extensions`|逐个核对 Manifest 的活动、服务、广播、提供器、动作和 MIME 等数据约束，再与最终合并清单、代码分派和实际启动行为对照。XML 控件、通知 PendingIntent、磁贴、桌面快捷方式、扩展命令、硬件按键单独追踪。|

### 识别一个实际动作

1. 从 `actions.id` 开始。`file/line/owner/control/event` 描述入口，`page/pageOwner` 是候选所属页面。`parent` 指向附近的 UI 调用，不能单独证明页面可达。`target` 是处理器摘要，`targets` 与 `calls` 包含嵌套表达式。对 `aliases` 回读局部变量初始化。操作关闭弹窗后又执行任务时，两条回调都要核实。
2. 查看 `semantics` 中的 `enabled`、`readOnly`、`role`、`contentDescription`，对照 `conditions`、`variables`、`labelStates`、`resources`、`review`。`labelSource` 区分资源、枚举、表达式和无可证标签。系统返回、活动结果和触摸手势可能本来就不显示文字。`rowLabel` 是邻行候选，补核读屏焦点和父控件命名。
3. 按 `option`、`options`、目录实参和状态分别展开真实差异。`ChatComposer.kt:764` 的 `ui-bed69f7a8be95798-1` 是停止，同一位置还有清空、发送、排队、立即插话、带附件排队、补图选择等分支。两个选项显示“排队”仍要分开验证。开关两个方向、父行与子控件、快捷键与触屏、长按与轻点都须保留入口关系，只有确认业务目标、权限与结果相同才能共同指向一项业务。
4. `catalog` 是数据记录到公共渲染器的线索。逐项从记录、过滤、渲染、选中追到分派。`runtime-list` 应按可执行操作和有业务差别的类型展开，为真实动态实例关联稳定业务键和权限范围。禁止保存用户姓名、令牌和真实消息。静态记录不足时，用隔离实例或合成状态补证。不可达、默认空回调、显式 `null`、条件禁用、隐藏、废弃各自记录原因。`empty` 可能只是附加回调为空，须先看内层操作。
5. 获取网络与引导结论前，继续追到实际数据源、副作用和外部交接。区分手机网络、远端实例网络、设备 API 与第三方资源。即使点击只写一个状态，也要核实该状态是否触发读取或同步。纯本地动作保留源码和验证结果。运行失败、未测、模拟与真实测试分开登记。

## 初次整合现场与人工复核

两版 `revision` 同为 `04fa925eeb706b026de03f02f270f4762ae4d28f`。

|范围|原主线 Git 对象|初次整合现场|
|---|---:|---:|
|源码指纹|`b4ef4e149d56ee84189df31fa8a4d013bc08602b4ae2518ace2a2bbfdf052a0e`|`13598e2fc2506bc332462dc3c587a89907658e94ae4e680f7777868e5b23a3db`|
|源文件|844|858|
|Composable 声明|900|943|
|调用和函数引用|129680|130747|
|物理事件|1949|1974|
|实例行|4080|4152|
|目录及系统入口行|297|306|
|全部入口证据|4377|4458|
|带复核提示的行|1625|1693|

初次整合现场中 26 个直接传空回调的显示件在 `controls.exclusions` 可核查。4458 条证据无 ID 碰撞。全部业务认定仍需联结完整业务清单、服务和独立验收记录。1693 是有显式疑点的行数，不能拿其余行当作自动通过。

[36 条未直接解析入口的判定](ui-unbound.jsonl)按声明 ID 逐条给出符号、调用证据和建议。5 项间接调用已找回对应 `callers`。13 项建议统一实现，11 项为复用基础件。7 项建议把能力接入正式流程，具体呈现由新界面决定。

|未接入口|需要保留或验证的结果|
|---|---|
|`CalendarAvailabilityDialog.kt:55`|手动选日历、忙闲和草稿，拒权后不读取|
|`CommandPaletteSheet.kt:279 CommandPaletteTriggerBar`|触屏也能发现并打开现有命令面板|
|`designsystem/HermesGestures.kt:276 hermesVoiceHoldToTalk`|按住说话、取消与原录音权限、发送偏好一致|
|`GroupLocationTile.kt:34 GroupLocationDialog`|群聊位置精度、预览、撤权和加入指定草稿|
|`IndependentReviewDialog.kt:38`|相同材料分送两位审阅者，对照并回原讨论|
|`KeepAwakeController.kt:611 KeepScreenAwakeEffect`|运行标记实际写入前台视图，停止或销毁恢复|
|`MessageEditInPlace.kt:390 BranchPickerBar`|会话内切换前后分支，与完整分支列表同一权限|

[人工补录示例和实际证据](ui-variants.jsonl)覆盖使用模式别名、可操作范围、四种磁贴模式、侧栏辅助关闭和气泡关闭动作。每行有稳定人工 `id`、当前 `anchors`、`option`、`label`、`condition`、`target`、`evidence`，可选 `previous` 对应原主线。可按同一格式追加。运行 `--variants` 时同时校验当前和上版引用。它既可将一个模板拆成多个动作，也可记录同一物理操作的多个证据来源。不要直接把 11 条补录加到 4458 行上。

## 从旧入口复验到新流程

`ui_check.py` 比较紧凑索引中的摘要。未变、同 ID 变化、旧侧独有、新侧独有分别为 3209、74、1094、1175。ID 不依赖行号，仍然会受声明签名、调用次序、组件路径和实际选项变动影响。单纯文案更改可能保留 ID，发生业务变化时也可能沿用相同回调名。必须另外核实业务实现及运行结果。

对每个旧侧独有项，`delta.candidates` 组合比较原始 `owner`、`event`、`label`、`target` 和 `option`，不要求包装控件同名。`local-label-handler` 同时满足同源、同标签、同处理器摘要及选项，`label-handler` 允许移动页面，`local-label` 或 `local-handler` 仅供检索。所有候选均保留，含已存在的目标控件。698 条单一候选、323 条多个候选、73 条无候选，程序不会自动确认等效。

例如 `ui-002f1f27044c3a03-1` 到 `ui-ac03145775c08307-1` 均指向“向密钥池添加 API 密钥”的 `addingPoolEntry = true`。继续核对弹窗目的、凭据归属、保存 API、权限、取消及失败状态才能确认业务存续。无候选的 73 条中有 49 条位于旧主题页、外观页、壁纸或主题传输。应逐项区分明确淘汰的旧格式、预设与仍需通过 `HermesThemePackSpec` 实现的阅读、颜色、壁纸和动效需求。

正式底册要为每项建立稳定业务 ID，记录原主线、整合现场、最终版各自的证据 ID 和版本指纹。分别标明保留、重新承载、合并、拆分、明确淘汰或尚未接入的理由及复核者。无候选时从旧动作的读写对象、调用链、实际路由和自动化断言反查新实现。反向再查新侧每个入口的功能归属。逐条复验可达性、权限、原数据、成功、错误和恢复，维护独立的网络矩阵与引导决策。
