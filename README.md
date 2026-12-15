# Hermes Android

> **个人自用 · AI 辅助创作 · 非官方 Android 客户端**
>
> 这是我为自己使用 [Hermes Agent](https://github.com/NousResearch/hermes-agent) 制作的 Android 客户端。AI 参与了设计和开发。这份源码公开供学习、研究和个人使用。
>
> 本项目由个人独立维护，与 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 团队没有隶属关系，未获其官方背书。客户端问题请在[本仓库反馈](https://github.com/505406227/hermes-android/issues)。
>
> **上游与素材来源**　Hermes Agent 由 Nous Research 开发。启动图标采用 [Hermes Agent 桌面版图稿](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。部分界面图标改自 [Google Material Icons](https://github.com/google/material-design-icons/tree/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/src) 和 [Tabler Icons](https://github.com/tabler/tabler-icons/blob/e38c1c2c9bce814509e68e0da4c02e1438d9231c/icons/outline/steering-wheel.svg)。具体来源、改动与许可见[第三方声明](./THIRD_PARTY_NOTICES.md)。

[下载最新版 APK 和源码](https://github.com/505406227/hermes-android/releases/latest) · [首次连接](#首次连接) · [从源码构建](#从源码构建) · [动态头像](./docs/avatars.md)

在手机上与自己的 Hermes Bot 对话，查看会话状态、切换模型、发送照片和文件。站点支持时，还能使用群聊、项目、语音、事件时间线和产出物。界面以中文为主。

## 安装

1. 使用 **Android 8.0 或以上**的设备，前往[发布页](https://github.com/505406227/hermes-android/releases/latest)，下载文件名以 `.apk` 结尾的安装包。源码 ZIP 用于阅读与自行构建。
2. 可将文件的 SHA-256 与该版本的 `SHA256SUMS.txt` 比对。Windows PowerShell 使用 `Get-FileHash .\Hermes-Android-1.0.4-30.apk`，Linux 使用 `sha256sum -c SHA256SUMS.txt --ignore-missing`。
3. 安装后从桌面打开 **Hermes Android**。更新时请保留原应用及本机数据，在「关于 Hermes → 查看更新」手动打开发布页。遇到签名冲突，先核对安装来源。卸载或清除数据会移除本机草稿、头像等内容。

公开版应用 ID 为 `app.hermes.android`。签名证书的 SHA-256 指纹如下，可用 Android SDK 的 `apksigner verify --print-certs` 检查。证书指纹用于识别签名，APK 文件摘要随版本变化。

```text
7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80
```

## 首次连接

准备自己的 Hermes 网关 Webapp **HTTPS 根地址**和有访问权限的账号。在客户端输入地址，按站点提供的方式选择 Nous 授权或账号密码登录，再选择已有的 Bot 开始会话。没有可用 Bot 或推理服务时，先在自己的站点完成配置。客户端不包含服务器、模型、示例账号、服务商密钥或站点补丁。

Android 1.0.4 对照 [Hermes Agent v1.0.4](https://github.com/NousResearch/hermes-agent/tree/3158e0779add50282a6fa69e16e4eb2a26a9a623)。打开模型列表时先显示当前 Bot 的缓存，再读取站点目录。站点支持变化通知时，打开的列表会跟进更新。功能范围取决于网关配置和账号权限。详见[连接方式、兼容范围和排查步骤](./docs/compatibility.md)以及[界面与交互规范](./docs/mobile-interface.md)。

| 功能 | 在自己的站点核对 |
|---|---|
| Bot、资料和聊天 | `runtime.describe` 描述连接初始实例，`profiles.describe(name)` 描述目标 Bot。确认会话按所选 Bot 路由。 |
| 群聊 | `gateway.ready.payload.session_authority == true`，并且 `groups.capabilities` 及当前账号权限允许对应群操作。 |

打开「设置 → Bot 资料 → 头像设置」可从系统图库选择静态图片、GIF、动态 WebP 或多图轮播。默认仅工作时播放。未设置时优先使用可读取的站点头像或轻量默认图标，状态点和文字独立显示。详见[头像设置](./docs/avatars.md)。

## 数据与权限

- 基础文字聊天无需照片、录音、日历、定位或无障碍权限。使用相应功能时再决定是否授权。手动读屏与跨应用填入分别由用户控制，请只处理获准共享的内容。
- 登录信息交给所选站点或登录服务。发送的文字、附件、引用和启用的提示词会提交给当前站点。设备信息、语音、位置和屏幕文字的共享以实际操作和设置为准。
- 设备上可能保留登录凭据、草稿、消息预览、待发内容、附件及偏好。自行设置的 Bot 头像只保存在应用私有目录，按站点、账号和 Bot 分开，不随主题和个人配置导出。
- 「关于 Hermes」中的项目主页、Nous Research 官网、更新与反馈入口由浏览器打开。应用不会自动提交诊断摘要。在公开 Issue 中请删去站点地址、令牌、账号、会话内容和私人图片。

## 从源码构建

本地验证环境使用 JDK 25、Android SDK Platform 37.2 和 Build Tools 37.0.0。工程使用 Gradle Wrapper 9.9.2，最低 Android API 26。通过 `ANDROID_HOME` 指定 SDK，或在本机的 `local.properties` 填写 `sdk.dir`。首次运行需要下载 Gradle 和 Maven 依赖。依赖已缓存时可加 `--offline`。

```shell
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:ktlintCheck
./gradlew -PenablePreview=true :app:assemblePreview
```

Windows PowerShell 将 `./gradlew` 换成 `.\gradlew.bat`。Unix 解压后若未保留执行位，可用 `sh gradlew`。在专用测试模拟器上可运行 `./gradlew :app:connectedDebugAndroidTest`，设备测试会临时生成测试图片。构建无需额外美术资源、私人仓库或作者的发布签名。

| 类型 | 应用 ID | 在 `app/build/outputs/apk/` 下的文件 |
|---|---|---|
| 调试 | `app.hermes.android.debug` | `debug/app-debug.apk` |
| 本地预览 | `app.hermes.android.preview` | `preview/app-preview.apk` |
| 发布 | `app.hermes.android` | `release/app-release.apk` |

调试与预览使用本机调试证书，预览关闭可调试标志。上述安装的本地数据和权限彼此独立。登录同一账号后，服务器上的会话仍然共享。

自行构建发布包时，在本地构建环境中提供 `KEYSTORE_FILE`、`KEYSTORE_PASS` 和 `KEYSTORE_ALIAS`，运行 `./gradlew :app:assembleRelease`。密钥与密钥库使用同一口令。请勿将密钥和口令写入源码、命令行参数或公开构建日志。不同签名的同包名应用无法直接覆盖安装。日常自编译建议使用调试或预览变体。

## 许可说明

本项目原创部分尚未指定开源许可证。第三方代码、图标及数据的许可适用于相应组件，见[第三方声明](./THIRD_PARTY_NOTICES.md)。
