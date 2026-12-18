# 构建 46 开发交接

2026-12-18 · 基线为 `v1.0.4-45`（`a6bb1a0`）。构建 46 的源码已在 `main`，正式版仍为 45。当前任务只继续开发与验证，不打发布标签、不签名、不发布 APK。请在云端工作，保留本地电脑空闲。

## 已定的交互

1. **悬浮气泡**　标准模式下，在私聊右上角选「⋯ → 悬浮气泡」。气泡是原会话的快捷入口，展示模型回答。轻点后可输入或主动听写，点发送才提交。沿用历史、Bot、模型、思考等级和排队或插话偏好。切换聊天不改变气泡指向，聊天草稿、附件和引用不能跟着发出。关闭气泡保留任务，锁屏、退出账号或会话失效时移除气泡。
2. **操作手机**　在「设置 → 自动化」独立授权 Bot。原会话按需使用 Hermes 原生 `computer_use`，指定 `device="user"`。按工具请求读取结构、标注图或截图，必要时用本机 OCR。翻页后重新读取，不能复用旧控件。暂停、停止、锁屏或撤权应立即阻止后续动作。

气泡单独可用。不要恢复 BTW 旁路问答、独立模型设置、后台连续观察、拼图轮询或自动附带画面和音频。保留普通聊天里的独立命令。界面交互以[移动规范](mobile-interface.md)为准。

## 云端续开发记录

从 `de4855c` 接手后，标准私聊已支持对服务端提供的 `session` 选项二次确认。请求按原生协议的选项处理，不从命令文字判断工具。群聊、文件修改、简洁模式和旧桌面协议均不新增会话授权入口。审批卡与气泡草稿、队列恢复已补回归测试。

云端验证通过 364 项 JVM 测试和 33 项 Python 测试。已从源码生成 ARM64 调试 APK，核实构建号 46 和内置启动脚本的 `computer_use`。设备测试仅编译通过，云端未连接 Android 设备。以下设备验收仍需完成。

## 接下来按顺序做

1. 先复跑 `GuideVisualDeviceTest.imageAndNumberedViewsRespectTheRequestedDisclosure`。上次失败是全透明测试图被拒绝。用例已改成先验证拒绝，再填充不透明底色测试标号和纯图。修订版已编译，尚未在设备上复跑。不要放宽空画面检查。没有模拟器时先跑可用的测试，并保留设备待验项。
2. 复跑 `SessionApprovalDeviceTest`，再在隔离环境的标准私聊验证拒绝、允许一次、取消二次确认、断线重连和本会话允许。确认同类操作可继续，不同动作或交付方式需按上游规则另行审批。气泡收到请求时保持收拢，不自动弹开，不挤掉回答。群聊和文件修改保持各自的审批边界。
3. 检查气泡发出追问后立即收起、切换 Bot、锁屏、撤权、断线重连和进程重启。重点确认不串会话、不重发、不自动提交恢复的草稿。列表有活跃会话时重新进入应回到顶部，空闲时保留位置，迟到的数据不能打断手动滚动。
4. 用仓库内的构建脚本从干净环境生成调试包。核对 APK 内置启动脚本启用了 `computer_use`。不要沿用旧运行时或绕过 `verifyPrebuiltRuntime`。完成后报告提交、测试及未验证项。若云端使用任务分支，请以 `main` 为合并目标，确认实际合并状态后再报告。

**审批边界**　上游固定版 [Hermes 1.0.4 的会话审批](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/gateway/session_pending_controls.py#L19-L39)没有在审批里带设备或工具调用 ID。[同类操作的授权](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/tools/computer_use/tool.py#L380-L402)按动作和交付方式区分，可能覆盖同一会话的其他设备。需让用户读懂范围。不要按提示文字自动批准、改全局审批或擅自发送 `always`。

## 代码入口

以下 Kotlin 文件均在 `app/src/main/java/app/hermes/android/`。

- 气泡与会话绑定见 `ChatOverflowMenu.kt`、`SessionBubble.kt`、`SessionBubbleHost.kt`、`SessionReplyActivity.kt`。消息进入 `MainActivity.kt` 的普通发送路径。后台队列只推进到已提交的气泡追问，见 `ComposerQueue.kt`、`ComposerQueueControls.kt`。
- 操作授权见 `GuideSetup.kt`、`PhoneAssistService.kt`、`ScreenGuideSession.kt`。原生设备调用经过 `NativeGatewaySocket.kt`、`PhoneBridge.kt` 和 `PhoneComputer*.kt`。本机工具注册见 `gateway/runtime/boot.py`。
- 列表定位见 `ConversationListEntry.kt`、`MessageList.kt` 和 `MessageFeed.kt`。

## 复现与验证

构建依赖见[Android 构建说明](android.md#从源码构建)和[本机模式构建说明](local-gateway.md#从源码构建)。上次使用 JDK 25、Android SDK Platform 37.2、Build Tools 37.0.0、CPython 3.14 和 uv。首次构建需要下载依赖。以下命令在仓库根目录执行。

```sh
python -B -m unittest discover -s gateway/runtime/tests -p 'test_boot.py'
python -B -m unittest discover -s gateway/runtime/tests -p 'test_runtime_payload.py'
./gradlew :app:testDebugUnitTest --tests '*SessionApproval*Test' --tests '*SessionBubble*Test' --tests '*Phone*Test' --tests '*Guide*Test' --tests '*Queue*Test' --tests '*NativeGateway*Test' --tests '*ToolLocationsTest' --tests '*RunningInputTest'
./gradlew :app:assembleDebug
```

有 Android 14 x86_64 专用模拟器时，再执行下列命令。

```sh
./gradlew -PgatewayAbi=x86_64 :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.hermes.android.GuideVisualDeviceTest,app.hermes.android.SessionApprovalDeviceTest,app.hermes.android.GuideSetupDeviceTest,app.hermes.android.ConversationEntryDeviceTest,app.hermes.android.ToolLocationsDeviceTest
```

交接前通过了 57 项定向 JVM 测试、8 项启动配置测试和 3 项运行时检查。Android 14 模拟器验证过会话列表、执行位置标记、授权界面和本机 OCR。另用隔离环境验证过以下场景，临时测试服务及凭据未入库。

- 给 A 打开气泡，切到 B，在其他应用中发消息。回复回到 A，B 仍为当前会话，两处草稿不变。
- A 正在执行时，从气泡追问并关掉气泡。无需返回主界面，队列继续，追问收到原会话的回答。
- 本机和隔离的远端均使用视觉模型操作合成商品页。查看详情、进入规格，读出 125 克、32 元。本机测试由测试程序显式模拟一次会话授权，随后两次点击完成。当时的界面尚未提供该选项，本轮新增的确认流程仍待设备实测。

未做 ARM64 真机验收，未发布构建 46。不要把模拟器记录当成真机结论。
