# 隔离的 Android 仪器验证

正式源码始终位于 `C:\Dev\mo-app-android` 的 `main`。下列脚本只处理已核验的 x86_64 调试 APK 和离线模拟器。一次验证由一名负责人调度，指定用途、预计结束时间、临时会话与回收人。其他开发者向该负责人提交测试需求。

## 安排主机

先只读核对内存余量、活动换页、CPU 空闲率、磁盘空间与队列，以及已有服务、容器、AVD 和端口。不得读取无关业务数据。负载异常时等现有业务恢复。脚本的资源检查不能代替对业务状态的判断。

- 使用已授权的 Linux 主机，在受信任的 SSH 配置中指定别名和本机密钥。先独立核验主机身份。不要把地址、私钥、口令或个人配置写入仓库或验证记录。
- 需要 systemd、cgroup v2、KVM、Linux PSI（`psi=1`，`/proc/pressure/{cpu,memory,io}` 与 cgroup v2 `*.pressure`）、Python 3.11+、`ip`、`ss`、`ps`、`cmp` 和 `vmstat`。预装只读 `/opt/android-sdk`，含平台工具、模拟器及 Android 14 Google APIs x86_64 镜像。本机需要 Python 3.11+、OpenSSH 与 Android Build Tools。
- SSH 账号须获准管理本项目的临时 systemd 单元。项目任务在独立低权限动态用户下执行，仅有回环网络、专属 ADB 和私有可写目录。无需调整 SDK、路由、防火墙、证书或主机服务。
- 首次只启动一台。为既有业务预留至少 12 GiB 可用内存，按波动增加。脚本起步检查更保守。先用低 CPU 配额，结合实际等待、吞吐和业务状态调整。配额是上限，单个等待指标不能说明磁盘是否饱和。
- 发现争用时先停本项目的重任务。不要重启共享 ADB、执行全局 Gradle 停止命令或清理他人的目录。工具会在换页、内存或持续负载触发保护时尝试停止本次模拟器。需要确认主机稳定后再继续。测试过程中另行观察主机已有服务的健康状态。

## 构建回执与双包验证

独立构建机上的常规调试构建统一走仓库入口脚本，自动复用 Gradle 缓存、只刷新产出报告与双包，并在清理前调用 `scripts/feature_audit/handoff_baseline.py collect-build-receipt --exec` 产出同次 `hermes-build-receipt-v2`（宿主 Python 版本由 `.python-version` 约定，`lab.py` 工具环境另计）。禁止在构建后用事后 HEAD 补盖回执。

```bash
# 在已同步干净提交的独立构建机仓库根目录执行：
ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk \
GRADLE_USER_HOME="$HERMES_GRADLE_HOME" PYTHONNOUSERSITE=1 \
"$HERMES_BUILD_PYTHON" scripts/remote_validation/build_with_receipt.py \
  --python "$HERMES_BUILD_PYTHON"
```

成功输出会直接打印 `RECEIPT_PATH`（默认 `build/receipts/<sha8>-v2.json`）、`COMMIT_SHA`、`SOURCE_DIGEST`、`JUNIT`、`LINT`、`ROOT_LAST_INSN_OFFSET`、`APP_APK_SHA256` 和 `TEST_APK_SHA256`。拉回该 JSON 与双包后，按回执中的字段传入下列环境变量即可（不要依赖手工抄写或翻查协作板）。若构建或任一产物缺失，脚本直接非零退出且不写回执。

被测应用与测试包须来自同一回执、同一调试签名。禁止使用正式构建、正式签名密钥、真实账户、用户会话或未筛查的安装包。脚本只上传所选调试 APK 与必需的验证脚本。

在仓库根目录使用 PowerShell。预先将主机别名、Build Tools 路径以及上述回执中的 `source_digest`、`apks.app_sha256`、`apks.test_sha256` 放入当前进程的环境变量。两个端口仅用于独立命名空间，按已核验的空闲端口替换。记下本次随机会话号，后续命令沿用它。

```powershell
$script = 'scripts/remote_validation/lab.py'
$id = [guid]::NewGuid().ToString('N').Substring(0, 8)
Write-Output $id
$lab = @('--host', $env:HERMES_LAB_SSH, '--session', $id, '--port', '5582', '--adb', '5072')
$app = 'app/build/outputs/apk/debug/app-debug.apk'
$tests = 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'

python -B $script @lab init
python -B $script @lab start --cpu 200
python -B $script @lab status
python -B $script @lab install --tools $env:ANDROID_BUILD_TOOLS --source $env:HERMES_SOURCE_SHA256 --sha256 $env:HERMES_APP_SHA256 $env:HERMES_TEST_SHA256 $app $tests
python -B $script @lab test --width 390 --night no --font-scale 1 --timeout 720 ProjectIntroductionDeviceTest
```

逐条确认退出码。必要时可在 `$lab` 增加 `--identity` 和仅在本机使用的 SSH 密钥路径变量。客户端要求已知主机身份，禁止代理转发及端口转发。仅复用与上次同签、整包摘要一致的调试基包。分块重组出错会重试整包。安装前后核对整包摘要，记录设备内实际版本。升级测试须保持签名一致，并用同一组合成用户数据检查草稿、附件、归属和授权变化。

每个测试组列出明确的类或 `类名#方法名`。仅选择可离线运行且不需要额外授权参数的测试。按类运行时，还应与该次源码定义的方法清单逐项对账。记录来源、应用与测试包摘要、版本、设备、显示设置、时长、实际方法、通过数、失败数、跳过数和中断原因。核对预期名单与返回名单，遇到缺项、超时、未配对记录或异常退出时单独调查。同批重复的方法不会计为通过。复跑不抵消此前失败。新版本必须重新验证。合成模型、模拟网络故障、模拟器离线行为和真实外部服务分别报告。完全隔离的命名空间无法验收外网可达性。

## 中断后继续

先复核原有业务、内存和磁盘，再确认原会话号、端口及目录归属。会话仍在运行时用 `status` 核实设备。只有会话已经结束、专属缓存仍在、主机支持 systemd 的 ID 映射目录时，才沿用原参数执行 `python -B $script @lab resume`。命令核对所有权和标记，仅恢复隔离会话。遇到目录不符、任务未停或端口占用就停止，不能用 `init` 覆盖。

确认负载平稳后再执行 `start`。默认软件渲染器为 `swiftshader`。仅在 SDK 支持且需要更换渲染器时，显式选择 `start --cpu 200 --gpu swangle`，在测试结果中记录选择。工具不会自动重试。重启后重新核对已安装双包的摘要和合成状态。中断的测试需单独重跑。

## 回收

若启动卡住、设备重启或 ADB 无响应，沿用本次会话和端口执行 `python -B $script @lab stop`。命令核对会话标记、专属服务、隔离网络和本次启动身份。低权限进程再核对同一实例，通过 Linux 进程文件描述符（pidfd）停止本次模拟器的监护进程，由 systemd 收回该服务组。它不等待 Android 启动，不影响其他会话，也不清空测试数据。

主机需支持 pidfd，并允许专属用户读取本单元的 systemd 属性。若身份缺失、启动实例改变或无法安全停止，暂停调度，核对原会话的状态和归属。不要按名称强停、重建会话或执行 `clean`。

```powershell
python -B $script @lab status
python -B $script @lab stop
python -B $script @lab clean
python -B scripts/remote_validation/test_lab.py
```

仅在确认该会话不再承载其他任务、必要验收记录已回传时执行 `clean`。它校验动态用户、会话标记、路径与端口，然后移除该用户的临时内容。模拟器运行上限为 2 小时，会话上限为 6 小时。提前停止测试并清理。到期只会停止服务，缓存不会自动删除。异常中断或会话已超时，先重新核实归属和占用，不要按名称批量删除。

最后复核既有服务、CPU、内存、活动换页、磁盘余量与本组资源是否已释放。仅保留必要的脱敏结论，及时删除已分析的安装包、截图、录屏、日志和合成数据。
