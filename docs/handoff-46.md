# 构建 46 开发交接（历史记录）

> 以下为 2026-12-18 的开发快照。构建 46 后续已升级到 [Hermes 1.0.8](compatibility.md)。安装方式和当前行为见[使用说明](android.md)。

2026-12-18 · 基线为 `v1.0.4-45`（`a6bb1a0`）。构建 46 的源码已在 `main`，正式版仍为 45。当前任务只继续开发与验证，不打发布标签、不签名、不发布 APK。请在云端工作，保留本地电脑空闲。

## 已定的交互

1. **悬浮气泡**　标准模式下，在私聊右上角选「⋯ → 悬浮气泡」。气泡是原会话的快捷入口，展示模型回答。轻点后可输入或主动听写，点发送才提交。沿用历史、Bot、模型、思考等级和排队或插话偏好。切换聊天不改变气泡指向，聊天草稿、附件和引用不能跟着发出。关闭气泡保留任务，锁屏、退出账号或会话失效时移除气泡。
2. **操作手机**　在「设置 → 自动化」独立授权 Bot。原会话按需使用 Hermes 原生 `computer_use`，指定 `device="user"`。按工具请求读取结构、标注图或截图，必要时用本机 OCR。翻页后重新读取，不能复用旧控件。暂停、停止、锁屏或撤权应立即阻止后续动作。

气泡单独可用。不要恢复 BTW 旁路问答、独立模型设置、后台连续观察、拼图轮询或自动附带画面和音频。保留普通聊天里的独立命令。界面交互以[移动规范](mobile-interface.md)为准。

## 云端续开发记录

从 `de4855c` 接手后，标准私聊已支持对服务端提供的 `session` 选项二次确认。请求按原生协议的选项处理，不从命令文字判断工具。群聊、文件修改、简洁模式和旧桌面协议均不新增会话授权入口。审批卡与气泡草稿、队列恢复已补回归测试。

- **构建和单测**　从源码生成 ARM64 和 x86_64 调试 APK，核实构建号 46 和内置启动脚本的 `computer_use`。366 项 JVM 测试和 33 项 Python 测试通过。`NativeTurnTest` 用模拟网关检查了审批提交的原会话、执行轮次和请求 ID，重复点击只发一次，重连后旧确认失效。
- **Android 14 模拟器**　云端没有 KVM，使用 AOSP x86_64 软件模拟。14 项定向设备测试首次运行通过 13 项。透明画面拒绝、标号图和纯图的披露范围、会话审批二次确认与断线取消、应用授权和撤权、会话列表定位、工具执行位置均通过。
- **本机 OCR**　`GuideVisualDeviceTest.canvasLabelReturnsAUniqueTargetInOriginalPixels` 在冷启动时超过 12 秒，单独复跑仍然超时。用临时诊断程序测量同一张合成图，首次识别总耗时 15.8–16.7 秒，识别到「规格」，定位宽度为 119 像素。同一进程已加载模型时，原测试通过。保留现有超时和画面保护规则。
- **悬浮气泡**　在专用模拟器用临时测试程序创建两个合成会话。A 打开气泡，切到 B，收到审批后仍显示原回答。连点两次发送并立即关闭气泡，模拟发送函数只收到一次 A 的追问，两边草稿保持不变。撤权、变更目标 Bot 或息屏后气泡移除。此项使用模拟回调，未连接生产服务。

## 接下来按顺序做

1. 优先在支持硬件加速的 Android 14 模拟器和 ARM64 真机复跑上述 OCR 冷启动用例，记录首次识别耗时。在设备上复核空画面保护。
2. 在隔离的原生 Hermes 实例与标准私聊中联调「拒绝」「允许一次」「本会话允许」和取消。确认同类操作可继续，不同动作或交付方式需按上游规则另行审批。群聊和文件修改保持各自的审批边界。
3. 用合成会话验证进程被系统回收、断线重连和锁屏解锁后，已提交追问没有重复发送，未提交草稿没有自动发出。确认锁屏、撤权后旧的手机工具请求无法继续操作。
4. 后续修改仍需用仓库脚本干净构建并检查 APK 内的启动脚本。不要绕过 `verifyPrebuiltRuntime`。合并目标为 `main`，完成后核对远端提交。暂不发布。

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
./gradlew :app:testDebugUnitTest --tests '*SessionApproval*Test' --tests '*SessionBubble*Test' --tests '*Phone*Test' --tests '*Guide*Test' --tests '*Queue*Test' --tests '*NativeTurnTest' --tests '*NativeGateway*Test' --tests '*ToolLocationsTest' --tests '*RunningInputTest'
./gradlew :app:assembleDebug
```

有 Android 14 x86_64 专用模拟器时，再执行下列命令。

```sh
./gradlew -PgatewayAbi=x86_64 :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=app.hermes.android.GuideVisualDeviceTest,app.hermes.android.SessionApprovalDeviceTest,app.hermes.android.GuideSetupDeviceTest,app.hermes.android.ConversationEntryDeviceTest,app.hermes.android.ToolLocationsDeviceTest
```

交接前通过了 57 项定向 JVM 测试、8 项启动配置测试和 3 项运行时检查。Android 14 模拟器验证过会话列表、执行位置标记、授权界面和本机 OCR。另用隔离环境验证过以下场景，临时测试服务及凭据未入库。

- 给 A 打开气泡，切到 B，在其他应用中发消息。回复回到 A，B 仍为当前会话，两处草稿不变。
- A 正在执行时，从气泡追问并关掉气泡。无需返回主界面，队列继续，追问收到原会话的回答。
- 本机和隔离的远端均使用视觉模型操作合成商品页。查看详情、进入规格，读出 125 克、32 元。本机测试由测试程序显式模拟一次会话授权，随后两次点击完成。当时的界面尚未提供该选项，本轮新增的确认流程已做模拟器界面测试，仍待与真实工具联调。

未做 ARM64 真机验收，未发布构建 46。不要把模拟器记录当成真机结论。
