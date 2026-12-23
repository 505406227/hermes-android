# 首用、关于与第三方声明

当前客户端的 Android 包为 `app.hermes.android`。Google Play 上的 Hermes Agent 由 Nous Research 发布，目标包为 `ai.nousresearch.hermes.mobile`。商店应用 `com.android.vending` 负责处理外部链接。它与本客户端的可选 Firebase 推送注册有各自的运行条件。不能用其中一个的可用性判断另外两个。

## 入口与资源

从 `MainActivity` 进入 `ProjectIntroduction.kt` 的 `ProjectWelcome`，凭据输入前就可阅读开发来源、进入关于页或直接打开本机及远端表单。`AboutHermes.kt` 保留上游、本项目、反馈、隐私、诊断与许可证入口。离线时本地署名和已随包分发的材料仍应可读。

| 用途 | 固定目标或资源 | 调用与降级 |
| --- | --- | --- |
| 首次说明中的官方客户端 | [Hermes Agent 在 Google Play 的条目](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile) | `ProjectWelcome → OfficialMobileLink`。链接可见后才考虑状态检查。两种连接入口无需等待，位置不随检查结果改变。不可达或没有处理程序时提供复制 |
| 关于页中的官方客户端 | [同一官方条目](https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile) | `AboutHermes → OfficialMobileLink`。两处共用 `link.play.google.com` 和在途检查。需要时由用户重试 |
| 上游源码 | [NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent) | `AboutHermes` 和 `NoticesScreen` 中的 `LinkRow`。保留来源，无法打开时复制地址 |
| 发布方 | [Nous Research](https://nousresearch.com/) | `NOUS_HOMEPAGE`。单独的 `link.nousresearch.com`，无需登录或提交任何账号信息 |
| 本项目源码 | [505406227/hermes-android](https://github.com/505406227/hermes-android) | `res/values/site.xml` 的 `client_repository`。即使更新 API 暂不可用也保留仓库地址 |
| 公开反馈 | [GitHub Issues](https://github.com/505406227/hermes-android/issues) | `FeedbackLink`。提示移除私人内容。点击打开网页，不直接发送报告 |
| 查看版本 | [本项目最新 Release](https://github.com/505406227/hermes-android/releases/latest) | 无应用内更新入口时提供网页。应用内下载另走 `ClientRelease` 的 GitHub API 和资产校验 |
| 文字识别条款 | [ML Kit 条款](https://developers.google.com/ml-kit/terms) | `NoticesScreen` 通过独立 `link.external` 目标打开。网址不可达时不禁用随包 OCR |
| Firefox 源码 | [Mozilla 162.0.2 源码目录](https://archive.mozilla.org/pub/firefox/releases/162.0.2/source/) | 与 `THIRD_PARTY_NOTICES.md` 一同核对版本。外链不可用时仍可查看本地许可 |
| Gecko 许可 | `about:license` | `NoticesScreen → BrowserDialog → EmbeddedBrowser`，由引擎自身提供，无需网络探测 |
| 应用与第三方声明 | `assets/licenses/*.txt`、`assets/notices/*.txt`、`META-INF` 中的 LICENSE 与 NOTICE | `packagedNotices` 遍历基础 APK 和 split APK，合并相同正文并保留来源标签。无网络请求 |

## 如何解释访问状态

1. `ProjectLinkHandlers.resolve` 通过系统包管理器查询 Play Store 和通用 HTTPS 浏览器。`https://example.invalid/` 只用作本地 Intent 匹配参数。工作区无 Google 服务、没有应用商店或有多个浏览器时都不应据此判断联网状态。
2. `OfficialHermesPlay.check` 仅在入口可见、生命周期允许、当前网络满足条件并通过刷新门限时走 `ServiceChecks.officialPlay`。显式重试仍需设备未断网。匿名 HTTPS HEAD 固定到官方条目，不携带账户、会话、用户 URL、Cookie 或应用认证。请求禁用跳转和自动重发。
3. `OfficialHermesPlay.confirmed` 只接受符合预期的 TLS、状态码和响应头。重定向、门户或响应特征变化不能当成成功。成功最多证明本次网页响应，不能保证地区可下载、设备兼容、已安装或 Play 服务可用。
4. `PublicPageLink → ProjectLinkHandlers.open` 在用户点击后尝试商店，再选择合适的 HTTPS 浏览器。其余公开地址只在用户选择时跳转，按 `projectLinkTarget` 的主机和路径分隔目标。Intent 发出后页面载入情况由外部应用控制。缺少可观测响应时服务状态维持未知。
5. `ServiceAvailability` 的网络变化可使旧状态失效。恢复时不得主动打开应用商店、安装、登录、发送反馈或重做此前被中断的业务。

[回到逆向审计与复跑说明](service-dependencies.md)
