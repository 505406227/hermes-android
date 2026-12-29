# Hermes Android

在手机上直接运行 Hermes Agent，或连接自己的服务器，在一个应用里完成对话、查文件、记日程与经授权的手机协助。

**[下载最新正式版 v1.0.8（构建 50）](https://github.com/505406227/hermes-android/releases/latest)** · [核对安装包](docs/android.md#核对安装包) · [安装说明](docs/local-gateway.md)

适用于 **Android 14（API 34）及以上**的 ARM64 手机。请在发布页的 **Assets** 中选择以 `-arm64.apk` 结尾的安装包。升级时直接覆盖安装以保留原有数据，请勿先卸载。

> 已安装构建 `51` 或 `52` 的用户无法保留数据降级回构建 `50`；请勿先卸载，构建 `50` 也不是构建 `51` 或 `52` 的修复包。

## 主要能力

以下列出项目当前能力；各已发布版本包含的内容请查看对应[发布说明](https://github.com/505406227/hermes-android/releases)。

- **本机运行**　内置 [Hermes Agent](https://github.com/NousResearch/hermes-agent)，登录模型账号或填写 API 密钥即可使用。会话留在手机上，推理由所选服务完成。当前主线代码已对齐 [Hermes Agent 1.1.2](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.2)。
- **连接远端**　使用自己的 Hermes Webapp 地址登录，支持远端 `v1.1.1` 及其他受支持站点，详见[兼容性与核对清单](docs/compatibility.md)。
- **聊天与文件**　切换模型，预览网页和图表，把日程加入日历，保存 Word、Excel 和 PowerPoint 文件。私聊中有来源记录的文件可保存到「下载/Hermes」，取回远端文件需要原会话访问权限。
- **提醒**　离开应用后的远程提醒需自行配置[通知中继](relay/README.md)和兼容的服务器连接器，可选用 Firebase 加快唤醒。
- **气泡与手机操作**　在标准私聊里点「⋯ → [悬浮气泡](docs/android.md#让助手使用手机)」，切到其他应用后仍可继续原会话。涉及读取其他应用、屏幕内容或写入本机数据的操作，均按你为对应 Bot 授予的权限范围单独授权执行。

应用更新提醒位于设置中，可在「关于 Hermes → 应用更新」开启自动下载更新。

## 说明与致谢

> 这是独立开发的非官方 [Hermes Agent](https://github.com/NousResearch/hermes-agent) 客户端，由 AI 辅助开发。
> 感谢 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 贡献者。本项目与 Nous Research 及 Hermes Agent 团队无隶属关系，未获官方背书。
> 官方移动应用：[在 Google Play 查看官方应用 ↗](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile)。
> 应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他组件与素材见[第三方声明](THIRD_PARTY_NOTICES.md)。

[兼容性与核对清单](docs/compatibility.md#远端部署核对清单) · [头像设置](docs/avatars.md) · [数据与权限](docs/android.md#数据与权限) · [从源码构建](docs/local-gateway.md#从源码构建) · [开发交接](docs/handoff.md) · [反馈问题](https://github.com/505406227/hermes-android/issues)

本项目的原创部分采用 [MIT 许可证](LICENSE)。
