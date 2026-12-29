# Hermes Android

在手机上运行 [Hermes Agent](https://github.com/NousResearch/hermes-agent)，也可以连接自己的服务器。

> 这是个人自用的非官方客户端，由 AI 辅助开发。
> 本项目与 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 团队无隶属关系，未获官方背书。
> 应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他素材见[第三方声明](THIRD_PARTY_NOTICES.md)。

**[下载最新正式版](https://github.com/505406227/hermes-android/releases/latest)** · [核对安装包](docs/android.md#核对安装包) · [安装说明](docs/local-gateway.md)

适用于 Android 14 及以上的 ARM64 手机。请在发布页的 **Assets** 中选择以 `-arm64.apk` 结尾的安装包。升级时直接覆盖安装，保留原有数据。请勿先卸载。旧系统可继续使用[构建 45](https://github.com/505406227/hermes-android/releases/tag/v1.0.4-45)。

下列功能以 `main` 的实现为准。已发布的功能请看对应版本的[发布说明](https://github.com/505406227/hermes-android/releases)。

- **本机**　内置 [Hermes Agent 1.1.1](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.1)。登录模型账号或填写 API 密钥。会话留在手机上，推理由所选服务完成。
- **远端**　用自己的 Hermes Webapp 地址登录。
- **聊天**　切换模型，预览网页和图表，把日程加入日历，保存 Word、Excel 和 PowerPoint 文件。
- **文件**　私聊中有来源记录的文件可保存到「下载/Hermes」。取回远端文件需要原会话的访问权限。
- **提醒**　离开应用后的远程提醒需自行配置[通知中继](relay/README.md)和兼容的服务器连接器。可选用 Firebase 加快唤醒。

在标准私聊里点「⋯ → [悬浮气泡](docs/android.md#让助手使用手机)」，切到其他应用后也能继续原会话。允许 Bot 查看或操作手机需要单独授权。更新提醒在设置里，可在「关于 Hermes → 应用更新」开启自动更新。

[连接帮助](docs/compatibility.md) · [头像设置](docs/avatars.md) · [数据与权限](docs/android.md#数据与权限) · [从源码构建](docs/local-gateway.md#从源码构建) · [开发交接](docs/handoff.md) · [反馈问题](https://github.com/505406227/hermes-android/issues)

<details>
<summary>远端部署核对清单</summary>

| 功能 | 如何核实 |
| --- | --- |
| Bot、资料和聊天 | `runtime.describe` 只说明连接初始实例的运行信息。用 `profiles.describe(name)` 核对目标 Bot 的名称和配置，再确认新建及重开的会话都由该 Bot 处理。 |
| 群聊 | 确认 `gateway.ready.payload.session_authority == true`，再检查 `groups.capabilities` 返回的可用功能和当前账号的群组权限。 |

</details>

本项目的原创部分采用 [MIT 许可证](LICENSE)。
