# Hermes Android

在手机上运行 Hermes Agent，或连接自己的服务器。

> 这是独立开发的非官方 [Hermes Agent](https://github.com/NousResearch/hermes-agent) 客户端，由 AI 辅助开发。
> 本项目与 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 团队无隶属关系，未获官方背书。
> 官方移动应用：[在 Google Play 查看官方应用 ↗](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile)（由用户主动打开）。
> 应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他组件与素材见[第三方声明](THIRD_PARTY_NOTICES.md)。

**[下载最新正式版](https://github.com/505406227/hermes-android/releases/latest)** · [核对安装包](docs/android.md#核对安装包) · [安装说明](docs/local-gateway.md)

适用于 Android 14 及以上的 ARM64 手机。请在发布页的 **Assets** 中选择以 `-arm64.apk` 结尾的安装包。升级时直接覆盖安装以保留原有数据，请勿先卸载。Android 13 及更早版本可继续使用[构建 45](https://github.com/505406227/hermes-android/releases/tag/v1.0.4-45)。

## 直接提一个问题

打开对话后，可以直接说：

- 「群里那副耳机，哪家便宜？」
- 「帮我记到购物清单里」

涉及读取其他应用、屏幕内容或写入本机数据的操作，均按你为对应 Bot 授予的权限范围执行。

## 主要能力

下列功能以 `main` 当前实现为准。各正式版包含的内容请查看对应[发布说明](https://github.com/505406227/hermes-android/releases)。

- **本机**　内置 [Hermes Agent 1.1.2](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.2)（对齐 `d8778557d325`）。登录模型账号或填写 API 密钥。会话留在手机上，推理由所选服务完成。
- **远端**　使用自己的 Hermes Webapp 地址登录。远端 `v1.1.1` 及其他受支持站点见[兼容性与部署核对清单](docs/compatibility.md)。
- **聊天与文件**　切换模型，预览网页和图表，把日程加入日历，保存 Word、Excel 和 PowerPoint 文件。私聊中有来源记录的文件可保存到「下载/Hermes」，取回远端文件需要原会话访问权限。
- **提醒**　离开应用后的远程提醒需自行配置[通知中继](relay/README.md)和兼容的服务器连接器，可选用 Firebase 加快唤醒。
- **气泡与手机操作**　在标准私聊里点「⋯ → [悬浮气泡](docs/android.md#让助手使用手机)」，切到其他应用后仍可继续原会话。允许 Bot 查看或操作手机需要单独授权。

应用更新提醒位于设置中，可在「关于 Hermes → 应用更新」开启自动下载更新。

[兼容性与核对清单](docs/compatibility.md#远端部署核对清单) · [头像设置](docs/avatars.md) · [数据与权限](docs/android.md#数据与权限) · [从源码构建](docs/local-gateway.md#从源码构建) · [开发交接](docs/handoff.md) · [反馈问题](https://github.com/505406227/hermes-android/issues)

本项目的原创部分采用 [MIT 许可证](LICENSE)。
