# Hermes Android

在手机上运行 Hermes Agent，或连接自己的服务器。

**[下载正式版 v1.0.8（构建 50）](https://github.com/505406227/hermes-android/releases/latest)** · [核对安装包](docs/android.md#核对安装包)

适用于 Android 14 及以上的 ARM64 手机。在发布页的 **Assets** 中选择 `-arm64.apk`。升级时请直接覆盖安装，保留原有数据。请勿先卸载。

> **已安装构建 51 或 52？** 构建 50 无法修复这两个版本，也不支持保留数据降级。

## 开发版预览

<sub>以下示例来自尚未发布的 main 开发版，使用 Android 模拟器和模拟数据。</sub>

### 两场会撞了，讨论排在什么时候？

上午两场会重叠了半小时。Hermes 保留了原来的安排，把后续讨论约在 11:30 到 12:30。

<a href="docs/media/calendar-conflict.mp4"><img src="docs/media/calendar-conflict.webp" width="250" alt="冲突日历实录终帧：保留原两场重叠会议，新建 11:30–12:30 后续讨论"></a>

[看 36 秒实录](docs/media/calendar-conflict.mp4)

### 在日历里安排自习

> 下周一到周五，每天帮我留两个小时自习，别跟开会的时间撞上。

原来的六场会一场没动。日历里多了五段自习时间，每天两小时。

### 周五的提醒，元旦跳过

> 每周五提醒我一次，中国法定节假日除外。

2027 年元旦正好是周五。这条提醒排到了 1 月 8 日。当天另一条普通提醒，在离开应用后照常送达。

### 断网时的草稿

选好一张照片，写了三行字。断网后重新打开聊天，照片和文字都在。恢复连接后，消息仍是草稿。

## 在手机上用 Hermes

以下功能以 main 开发版为准。正式版支持哪些功能，见[发布说明](https://github.com/505406227/hermes-android/releases)。

**本机运行**　内置 [Hermes Agent 1.1.2](https://github.com/NousResearch/hermes-agent/releases/tag/v1.1.2)。登录模型账号或填写 API 密钥，会话保存在手机上，推理由你选择的服务完成。[安装说明](docs/local-gateway.md)

**连接服务器**　用自己的 Hermes Webapp 地址登录。远端支持 `v1.1.1` 等版本，详见[兼容性说明](docs/compatibility.md)。离开应用后接收远程通知，需要兼容的服务器连接器和[通知中继](relay/README.md)，可选用 Firebase 加快唤醒。

**聊天与文件**　在对话中切换模型、预览网页和图表，把日程加入日历，保存 Word、Excel 和 PowerPoint 文件。私聊里有来源记录的文件可保存到「下载/Hermes」。取回远端文件需要原会话访问权限。

**跨应用协助**　在标准私聊的「⋯」里打开[悬浮气泡](docs/android.md#让助手使用手机)，切到其他应用也能继续聊。读取其他应用、查看屏幕内容或写入本机数据，都需要你为对应的 Bot 单独授权。

自动下载更新可在「关于 Hermes → 应用更新」开启。

## 说明与致谢

> 这是独立开发的非官方 [Hermes Agent](https://github.com/NousResearch/hermes-agent) 客户端，由 AI 辅助开发。
> 感谢 [Nous Research](https://nousresearch.com/) 及 Hermes Agent 贡献者。本项目与 Nous Research 及 Hermes Agent 团队无隶属关系，未获官方背书。
> 官方移动应用：[在 Google Play 查看官方应用 ↗](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile)。
> 应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他组件与素材见[第三方声明](THIRD_PARTY_NOTICES.md)。

[兼容性与核对清单](docs/compatibility.md#远端部署核对清单) · [头像设置](docs/avatars.md) · [数据与权限](docs/android.md#数据与权限) · [从源码构建](docs/local-gateway.md#从源码构建) · [开发交接](docs/handoff.md) · [反馈问题](https://github.com/505406227/hermes-android/issues)

本项目的原创部分采用 [MIT 许可证](LICENSE)。
