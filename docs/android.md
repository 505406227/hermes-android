# Hermes Android

## 安装和更新

[下载正式版](https://github.com/505406227/hermes-android/releases/latest)

一个 APK 包含本机、远端和浏览器。ARM64 手机可安装，远端需要 Android 8.0 及以上，本机需要 Android 10 及以上。[第一次使用](local-gateway.md)

升级时直接覆盖安装。请勿先卸载，以免丢失本机会话和设置。

从构建 41 开始，首次安装或从更早版本升级都默认手动检查。

- 打开「关于 Hermes → 应用更新」，点「检查更新」。发现新版本后，可以选择下载。下载完成后，点「立即安装」并按系统提示确认。
- 需要自动更新时，打开同一处的开关。回到前台、恢复联网和每小时都会检查，后台检查可能因省电而推迟。只在不计费网络自动下载，安装前仍会询问你。
- 关闭开关会停止自动检查和自动下载，保留已有进度。你点过下载的任务会继续。
- 更新失败时，点「导出诊断日志」，也可以从「关于 Hermes → 诊断与反馈」保存。日志从构建 41 开始记录，包含更新阶段和失败原因，不含聊天内容、网址或密钥。只保存到你选择的位置。

## 核对安装包

每个版本都附带 `SHA256SUMS.txt`。下载 APK 后，对照文件中的摘要。

- Windows PowerShell 用 `Get-FileHash .\Hermes-Android-1.0.4-41-arm64.apk`。
- Linux 用 `sha256sum -c SHA256SUMS.txt --ignore-missing`。

公开版应用 ID 为 `app.hermes.android`。签名证书的 SHA-256 指纹如下，可用 Android SDK 的 `apksigner verify --print-certs` 检查。证书指纹用于识别签名，APK 文件摘要随版本变化。

```text
7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80
```

## 数据与权限

- 基础文字聊天无需照片、录音、日历、定位或无障碍权限。使用相应功能时再决定是否授权。手动读屏与跨应用填入分别由用户控制，请只处理获准共享的内容。
- 远端登录信息交给所选站点或登录服务。使用远端时，发送的文字、附件、引用和启用的提示词会提交给当前站点。本机模式将消息与上下文发给你选择的模型服务，会话记录保存在手机中。内置浏览器在你打开网站后连接相应网站。设备信息、语音、位置和屏幕文字的共享以实际操作和设置为准。
- 本机模式可添加工具服务和导入文字技能。使用前请核对来源。读取订阅会访问订阅地址。调用外部工具时，对方会收到该次调用的参数。
- 本机账号在服务商的授权页登录。Hermes 将授权信息保存在应用私有目录。移除账号会清除本机授权，服务商侧的授权可在对应账号里撤销。
- 回复里的独立网页可以在手机上保存进度。同一页面再次打开时可以读取自己的存档。生成的网页无法直接请求外部资源，打开链接会进入独立的浏览器页面。
- 设备上可能保留登录凭据、草稿、消息预览、待发内容、附件及偏好。自行设置的 Bot 头像只保存在应用私有目录，按站点、账号和 Bot 分开，不随主题和个人配置导出。
- 应用从 GitHub 检查和下载更新，不附带模型密钥、服务器登录信息或聊天内容。安装前会核对文件摘要、包名、构建号与签名。
- 「关于 Hermes」中的项目主页、Nous Research 官网和反馈入口由浏览器打开。应用不会自动提交诊断摘要。在公开 Issue 中请删去站点地址、令牌、账号、会话内容和私人图片。

## 从源码构建

本地验证环境使用 JDK 25、Android SDK Platform 37.2 和 Build Tools 37.0.0。工程使用 Gradle Wrapper 9.9.2，最低 Android API 26。通过 `ANDROID_HOME` 指定 SDK，或在本机的 `local.properties` 填写 `sdk.dir`。另需 Git、CPython 3.14 和 uv。首次构建会下载 Gradle、Maven 依赖和[内置运行环境](local-gateway.md#从源码构建)。全部缓存后可加 `--offline`。

```shell
./gradlew :app:assembleDebug
./gradlew -PenablePreview=true :app:assemblePreview
```

Windows PowerShell 将 `./gradlew` 换成 `.\gradlew.bat`。Unix 解压后若未保留执行位，可用 `sh gradlew`。在专用测试模拟器上可运行 `./gradlew :app:connectedDebugAndroidTest`，设备测试会临时生成测试图片。构建无需额外美术资源、私人仓库或作者的发布签名。

| 类型 | 应用 ID | 在 `app/build/outputs/apk/` 下的文件 |
|---|---|---|
| 调试 | `app.hermes.android.debug` | `debug/app-debug.apk` |
| 本地预览 | `app.hermes.android.preview` | `preview/app-preview.apk` |
| 发布 | `app.hermes.android` | `release/app-release.apk` |

表里的本地预览只供开发用。调试与本地预览使用本机调试证书，预览关闭可调试标志。上述安装的本地数据和权限彼此独立。登录同一账号后，服务器上的会话仍然共享。

自行构建发布包时，在本地构建环境中提供 `KEYSTORE_FILE`、`KEYSTORE_PASS` 和 `KEYSTORE_ALIAS`，运行 `./gradlew :app:assembleRelease`。密钥与密钥库使用同一口令。请勿将密钥和口令写入源码、命令行参数或公开构建日志。不同签名的同包名应用无法直接覆盖安装。日常自编译建议使用调试或预览变体。
