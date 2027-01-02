# 参与贡献

这是个人自用项目，按需维护，不提供技术支持。欢迎分享你遇到的问题，也欢迎直接提交改动。我会按自己的使用需要决定是否合入，无法保证回复时间。

## 遇到了问题

在 [Issues](https://github.com/505406227/hermes-android/issues) 里说清楚你做了什么、原本希望看到什么、实际发生了什么。比如：

> 在远端聊天里选了一张照片，写了三行字，没点发送。打开飞行模式，关掉应用再打开，文字还在，照片不见了。

请附上手机型号、Android 版本、应用构建号，以及你用的是本机还是远端。能打开应用的话，构建号可以在「关于 Hermes」里找到。

这里的内容会公开。请用虚构的聊天内容复现，发截图前遮住账号和服务器地址。不要上传密钥、登录凭据、原始日志或聊天记录。

## 想改代码或文档

改错字、补说明、修一个让你困扰的小问题，都可以直接向 `main` 提交 Pull Request。大改动建议先开个 Issue 聊聊你想解决的问题，免得花了时间却合不进来。

- **改代码**　按[构建说明](docs/android.md#从源码构建)安装调试版。它和正式版可以共存，无需卸载你日常使用的应用。
- **改界面**　有条件的话，附一张改动前后的截图，说明在哪款设备、哪种语言下看过。
- **改文档**　照着新说明走一遍，检查链接和按钮名称。

提交时写清改了什么、怎么验证的，还有哪些情况没试过。没有真机也可以贡献，注明使用了模拟器即可。请把本机配置、签名文件和构建产物留在自己的电脑上。

## 复现 GitHub Actions 的构建

从 [Android CI](https://github.com/505406227/hermes-android/actions/workflows/android-ci.yml) 选一次成功的完整运行，在 `ARM64 Debug · 复现构建` 摘要里复制完整提交号。仅改文档或审计脚本的运行会跳过构建与全量 Lint，不会生成该摘要。旧运行没有摘要时，在对应提交页复制。核对拉取请求时，以实际检出的提交为准。

按[构建说明](docs/android.md#从源码构建)准备环境。以下命令在 Linux 的仓库根目录执行。请使用干净的检出目录，先把 `REV` 的值换成刚才的提交号。

```sh
REV=替换为完整提交号
git checkout --detach "$REV"
git rev-parse HEAD
./gradlew :app:testDebugUnitTest --rerun :app:compileDebugAndroidTestKotlin \
  :app:assembleDebug -PgatewayAbi=arm64-v8a \
  --no-daemon --build-cache --profile --console=plain
python gateway/runtime/verify_abi.py app/build/outputs/apk/debug/app-debug.apk
```

对应的命令和工具版本见该提交的 [工作流](.github/workflows/android-ci.yml)。这里生成的是本机调试签名的 APK。即使源码相同，签名和构建环境也会影响文件摘要。设备测试在这一步只编译，不执行。

## 核对正式版 APK 对应的提交

以[构建 50](https://github.com/505406227/hermes-android/releases/tag/v1.0.8-50) 为例。把同一发布页的 ARM64 APK、`-sources.zip` 和 `SHA256SUMS.txt` 单独放在仓库外的一个空目录里。`-sources.zip` 收录第三方源码和运行时构建文件，完整应用源码从 Git 标签取得。

在干净的仓库中执行以下命令。换版本时，同步替换标签和下载目录。需要设置 `ANDROID_HOME` 并安装该版本的 Android SDK Build Tools，无需签名密钥。

```sh
git checkout --detach v1.0.8-50
git rev-parse HEAD
python -B scripts/release_assets.py --verify /path/to/downloads
```

脚本会核对两个文件的摘要、APK 签名证书、包名、版本、ARM64 运行时和源码压缩包，还会比较 APK 内 `META-INF/version-control-info.textproto` 的 `revision` 与当前提交号。任何一项不符，先别安装。

这些检查可以确认发布者签署的 APK 标注了哪个提交、随附文件是否匹配。它们不能独立证明每个字节都由该源码生成。

## 发布新版本

签名和公开发布都须获得明确授权。候选提交尚未冻结前，不得签名、发布或消耗正式发版验收。

1. **冻结候选提交并完成精确提交验收。** 先确定最终候选提交并记录完整提交号；版本名跟随已验证的 Hermes Agent 版本，每个新安装包递增构建号。候选提交一旦改动，必须在新提交号上重新验收。每次正式发版前，在该精确提交上手动触发 [Android 14+ CI](.github/workflows/android-ci.yml)（`workflow_dispatch`，`run_emulator_api34=true`；日常 push 和 PR 不会运行模拟器），并逐项确认：
   - 所有必需 CI 任务通过，包括 ARM64 单元测试、ARM64 Debug APK 构建及 ABI / 16 KiB 对齐 / WebRTC 校验、ktlint 与基线检查、Debug Lint（以及适用的 Python 与文案检查）。
   - 下载该次运行上传的 `android-ci-api34-reports` 原始 JUnit XML 报告，确认全部 6 项 Android 14（API 34）模拟器场景（覆盖安装与冷启动、登录与连接、消息发送与接收、草稿恢复、审批与通知、断线重连）与保留的 `InstallationTest` 基线均在各自阶段目录内通过，且 `0 missing / 0 duplicate / 0 unexpected / 0 wrong-phase / 0 skipped / 0 failed`。
   - CI 的 `emulator-api34` 阶段 1→2 属于**同源码覆盖升级演练（`N-1 → N`，由当前 `app/build.gradle.kts` 动态推导）**，仅验证同签名覆盖安装、`firstInstallTime` 不变、数据保留与新 PID 冷启动，**不代表历史构建 52/53**。正式发版前须单独保留真实历史构建 52 的升级验证结果。
   - 该次 GitHub Actions 运行的 `head SHA` 与待发布提交号严格一致。
2. **在获授权的签名环境中构建并核对正式包。** 按[构建说明](docs/android.md#从源码构建)在同一提交上构建签名版正式 APK。`scripts/release_assets.py` 目前仅校验**单个 ARM64 APK** 的资产目录（`<stem>-arm64.apk`、`<stem>-sources.zip` 和 `SHA256SUMS.txt`）；单包发布时用 `--out` 生成并用 `--verify` 在同一提交上复核。若一次发布包含多个 APK，须逐包单独核验签名证书、包名、版本、ABI 与提交号，并把全部发布文件纳入 `SHA256SUMS.txt`。
3. **获准公开发布后，按模板填写并发布。** 为该提交打标签，在 GitHub Release 附上实际发布的全部 APK、源码压缩包和校验清单。使用[发布说明模板](docs/release-notes-template.md)在 GitHub Release 正文填写实测信息，**不要在验收后向发布分支追加提交**，否则发布提交号会偏离已验证的 Actions `head SHA`。发布说明须先列出用户关心的更新内容、升级方法与已知限制，并附上：
   - 指向该精确提交通过验收的 GitHub Actions CI 运行直链。
   - 每个实际公开发布的签名正式 APK 的文件名与 SHA-256 校验值（与 `SHA256SUMS.txt` 一致）。
   - 发布后核对下载链接与 Latest。
4. 如果发现严重问题，暂停分发受影响的版本，注明影响和处理办法。修复后发布新构建，保留旧标签和历史记录。个人测试包不列入公开下载。
