# Hermes Android

在手机上用 [Hermes Agent](https://github.com/NousResearch/hermes-agent)。可以直接在手机上运行，也可以接着用自己服务器上的 Hermes。

这是独立开发的非官方客户端。**个人自用，按需维护，不提供技术支持。**

**[下载安卓版](https://github.com/505406227/hermes-android/releases/latest)** · [发行说明](RELEASE_NOTES.md) · [核对安装包](docs/android.md#核对安装包)

适用于 Android 14 及以上的 ARM64 手机。在下载页展开 **Assets**，选文件名以 `-arm64.apk` 结尾的安装包。

> **已经装了构建 51 或 52？** 请保留现有安装。构建 50 无法修复闪退，卸载可能会丢失本机的聊天记录和草稿。[查看升级说明](RELEASE_NOTES.md#已经装了构建-51-或-52)

## 第一次打开

**没有服务器也能用。** 选「本机」，登录模型账号或填写 API 密钥，选好模型，点「启动 Hermes」。聊天记录保存在手机上。选用云端模型时，消息会发给对应的模型服务。

**已经有 Hermes 服务器？** 选「远端」，填入平时在浏览器里打开的 Hermes Webapp 地址，按页面提示登录。[查看连接说明](docs/compatibility.md)

## 聊天时能做什么

首次安装后，读屏和悬浮气泡默认关闭。打开气泡只是在别的应用上方显示对话，不会同时授权助手读取屏幕。

- **边看边问。** 在普通私聊里点「⋯ → 悬浮气泡」，切到其他应用也能继续聊。要让助手看屏幕或操作手机，需要另行[授权](docs/android.md#让助手使用手机)。
- **把结果带走。** 在对话里预览网页和图表，把日程加入系统日历，或把生成的 Word、Excel 和 PowerPoint 文件保存到手机。

如果希望离开应用后也收到远端提醒，服务器需要安装兼容的连接器，并配置[通知中继](relay/README.md)。

## 开发版预览

以下示例使用 Android 模拟器和模拟数据。开发版尚未发布，构建 50 的变化见[发行说明](RELEASE_NOTES.md)。

### 上午两场会撞了，后续讨论约几点？

Hermes 找出重叠的半小时，保留原来的两场会，把讨论安排在 11:30 到 12:30。

<a href="docs/media/calendar-conflict.mp4"><img src="docs/media/calendar-conflict.webp" width="250" alt="冲突日历实录终帧：保留原两场重叠会议，新建 11:30–12:30 后续讨论"></a>

[看 36 秒实录](docs/media/calendar-conflict.mp4)

### 给自习留点时间

> 下周一到周五，每天帮我留两个小时自习，别跟开会的时间撞上。

日历里多了五段自习时间，原来的六场会一场没动。

### 每周五提醒，法定节假日跳过

2027 年的第一个周五正好是元旦。Hermes 跳过了 1 月 1 日，把第一次提醒排在 1 月 8 日。

### 断网了，刚写的消息还在吗？

选好照片，写了三行字，断网后重新打开聊天。照片和文字都在。恢复连接后，消息仍留在草稿里，等你点发送。

## 说明与致谢

本项目由 AI 辅助开发。感谢 [Nous Research](https://nousresearch.com/) 和 Hermes Agent 的贡献者。本项目与 Nous Research 及 Hermes Agent 团队无隶属关系，未获官方背书。

想用官方客户端，可以去 [Google Play 下载 Hermes](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile)。

应用图标取自 [Hermes 桌面版](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。其他组件与素材见[第三方声明](THIRD_PARTY_NOTICES.md)。本项目的原创部分采用 [MIT 许可证](LICENSE)。

[安装与更新](docs/android.md) · [本机运行](docs/local-gateway.md) · [数据与权限](docs/android.md#数据与权限) · [头像设置](docs/avatars.md) · [参与贡献](CONTRIBUTING.md) · [复现构建](CONTRIBUTING.md#复现-github-actions-的构建)
