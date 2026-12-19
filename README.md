# Hermes Android

在手机上运行 [Hermes Agent](https://github.com/NousResearch/hermes-agent)，也可以连接自己的服务器。

> 这是个人自用的非官方客户端，由 AI 辅助开发。源码公开供学习和研究。
> 本项目与 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 团队无隶属关系，未获官方背书。
> 应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他素材见[第三方声明](THIRD_PARTY_NOTICES.md)。

**[下载 APK](https://github.com/505406227/hermes-android/releases/download/v1.0.4-45/Hermes-Android-1.0.4-45-arm64.apk)** · [最近更新](https://github.com/505406227/hermes-android/releases/latest) · [安装说明](docs/local-gateway.md)

ARM64 手机只装一个 APK。直接覆盖安装，保留原有数据。有新版时，设置图标会显示小圆点。默认由你点下载，可在「关于 Hermes → 应用更新」开启自动更新。

- **本机**　登录模型账号或填写 API 密钥。会话留在手机上，推理由所选服务完成。
- **远端**　用自己的 Hermes Webapp 地址登录。
- **聊天**　切换模型，预览网页和图表，把日程加入日历，保存 Word、Excel 和 PowerPoint 文件。

[开发中的构建 46](docs/android.md#让助手使用手机)支持把私聊悬浮在其他应用上，也可以单独授权 Bot 操作手机。构建 46 起仅支持 Android 14 及以上。上面的下载链接仍是正式版 45。

[连接帮助](docs/compatibility.md) · [头像设置](docs/avatars.md) · [数据与权限](docs/android.md#数据与权限) · [从源码构建](docs/local-gateway.md#从源码构建) · [反馈问题](https://github.com/505406227/hermes-android/issues)

<details>
<summary>远端部署核对清单</summary>

| 功能 | 如何核实 |
| --- | --- |
| Bot、资料和聊天 | `runtime.describe` 只说明连接初始实例的运行信息。用 `profiles.describe(name)` 核对目标 Bot 的名称和配置，再确认新建及重开的会话都由该 Bot 处理。 |
| 群聊 | 确认 `gateway.ready.payload.session_authority == true`，再检查 `groups.capabilities` 返回的可用功能和当前账号的群组权限。 |

</details>

项目原创部分尚未指定开源许可证。
