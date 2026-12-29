# 第三方声明与素材来源

Hermes Android 是个人独立维护的 AI 辅助作品，未获上游背书。这里记录使用的资源、用途、改动与组件许可。各项许可适用于对应的第三方内容。

## 上游

[Hermes Agent](https://github.com/NousResearch/hermes-agent) 由 [Nous Research](https://nousresearch.com/) 开发。同一应用可以连接用户指定的 Webapp，也可以在手机上运行 Hermes。本机模式采用 [Hermes Agent v1.1.2](https://github.com/NousResearch/hermes-agent/tree/d8778557d325ba4ad5c7da02ec9717c7e7b72e66) 的运行代码，按 [MIT 许可和凭据说明](gateway/notices/Hermes.txt) 分发。用户自行配置模型服务，本项目不提供上游的登录凭据。

## 内置运行环境

本机模式使用 [Termux](https://github.com/termux/termux-packages/tree/00564e78050100a7d815e82cb7640270845831b1) 提供的 [PRoot](gateway/notices/PRoot.txt)、[talloc](gateway/notices/talloc.txt) 和 [libandroid-shmem](gateway/notices/libandroid-shmem.txt)。PRoot 以独立进程启动。APK 还包含 [CPython](gateway/notices/CPython.txt)、Debian 运行文件和上游锁定的 Python 依赖（含 MIT 许可的 [quickjs-ng](gateway/notices/quickjs-ng.txt)）。

文档工具使用 python-docx、openpyxl 和 python-pptx。打包的文档依赖还包括 et-xmlfile、lxml、XlsxWriter、pypdf 和 ReportLab。订阅读取使用 Hermes 自带的 [RSS 解析器](https://github.com/NousResearch/hermes-agent/blob/d8778557d325ba4ad5c7da02ec9717c7e7b72e66/optional-skills/research/rss-feeds/scripts/feed.py)。[Android 工具代码](gateway/runtime/phone_documents)与上游源码分开存放。直连 Anthropic Messages 路径另包含上游 `uv.lock` 锁定的纯 Python 依赖 `anthropic` 0.125.0 和 `docstring-parser` 0.18.0（均为 MIT 许可，声明保留于 `deps/*.dist-info`）。

本机运行环境同时内置官方 [hermes-mobile-app-connector 2.0.4](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector)（MIT License, Copyright (c) 2026 Nous Research），原样打包于 `assets/runtime.tgz` 的 `app/plugins/hermes-mobile-app-connector/` 并附仓库 `LICENSE` 原文。其运行时依赖 `cryptography` 50.0.2 已随上游依赖集打包。

手机文件工具采用 [just-bash 3.6.5](https://github.com/vercel-labs/just-bash/tree/d24d395cb311cf79f074dbe87a8bacffc9b804f9) 浏览器版，配合 diff 8.0.4、sprintf-js 1.1.3 和 turndown 7.2.5。[构建脚本](gateway/phone-shell/prepare.py)校验软件包，替换浏览器入口依赖，在离线 Worker 中运行。许可与版权信息见 APK 中的 PhoneShell.txt 和[依赖声明](gateway/notices/PhoneShellModules.txt)。

APK 内的 `assets/notices` 存放[许可文本](gateway/notices)。`assets/runtime.tgz` 内的 `app/LICENSE`、`usr/share/common-licenses`、`usr/share/doc/*/copyright` 及 `deps/*.dist-info` 保留相应组件的版权和许可。

在[发布列表](https://github.com/505406227/hermes-android/releases)中选择与 APK 相同的版本和构建号。第三方源码和构建脚本位于该版本 **Assets** 中以 `-sources.zip` 结尾的文件，校验值见同页的 `SHA256SUMS.txt`。

[组件来源与校验值](gateway/runtime/component-sources.json) · [构建与替换](docs/local-gateway.md#从源码构建)

## 内置浏览器

使用 Mozilla 发布的 [GeckoView 162.0.20261218144139](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/162.0.20261218144139/geckoview-arm64-v8a-162.0.20261218144139.pom)，未改动其代码。GeckoView 依照 [MPL 2.0](app/src/main/assets/licenses/public-suffix-list-mpl-2.0.txt) 分发。浏览器组件的其他许可与版权声明随引擎提供，见应用内「关于 Hermes → 许可、版权与第三方声明 → 浏览器组件声明」。

[Mozilla 源码版本](https://hg.mozilla.org/releases/mozilla-release/rev/b9752a64d66f3a56ba7c6ae2811da23650f41a50) · [Mozilla 162.0.2 源码包](https://archive.mozilla.org/pub/firefox/releases/162.0.2/source/firefox-162.0.2.source.tar.xz) · [GeckoView Java 源码](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/162.0.20261218144139/geckoview-arm64-v8a-162.0.20261218144139-sources.jar)

## 图标与图像

- 启动图标和「关于」页使用 Nous Research 的 [Hermes Agent 桌面版图稿](https://github.com/NousResearch/hermes-agent/blob/3158e0779add50282a6fa69e16e4eb2a26a9a623/apps/desktop/assets/icon.icon/Assets/art-light.png)。原始 [PNG](./app/src/main/res/drawable-nodpi/hermes_foreground.png) 未改动，客户端通过 Android 资源适配图标尺寸。见[随包的版权和 MIT 许可](./app/src/main/assets/licenses/hermes-agent.txt)。通用头像由[客户端](./app/src/main/java/app/hermes/android)绘制。用户图库图片不随工程分发。
- [Google Material Design Icons](https://github.com/google/material-design-icons/blob/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/LICENSE) 采用 Apache License 2.0。下列 24 dp 图标保留原轮廓，按 Android VectorDrawable 调整路径写法，省略透明占位路径，并按界面需要设置着色或方向。见[许可全文](./app/src/main/assets/licenses/apache-2.0.txt)。
- [Tabler Icons 的 steering-wheel](https://github.com/tabler/tabler-icons/blob/e38c1c2c9bce814509e68e0da4c02e1438d9231c/icons/outline/steering-wheel.svg) 由 Paweł Kuna 等贡献者提供。客户端合并 SVG 线段并转换为 [Android 矢量图](./app/src/main/res/drawable/ic_steering_wheel.xml)。见[上游许可](https://github.com/tabler/tabler-icons/blob/e38c1c2c9bce814509e68e0da4c02e1438d9231c/LICENSE)及[随包的版权和 MIT 许可](./app/src/main/assets/licenses/tabler-icons.txt)。

| Google 原始图标 | 本地文件 |
|---|---|
| [add](https://github.com/google/material-design-icons/blob/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/src/content/add/materialicons/24px.svg) | [ic_add.xml](./app/src/main/res/drawable/ic_add.xml) |
| [arrow_upward](https://github.com/google/material-design-icons/blob/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/src/navigation/arrow_upward/materialicons/24px.svg) | [ic_send.xml](./app/src/main/res/drawable/ic_send.xml) |
| [chevron_right](https://github.com/google/material-design-icons/blob/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/src/navigation/chevron_right/materialicons/24px.svg) | [ic_chevron_right.xml](./app/src/main/res/drawable/ic_chevron_right.xml) |
| [settings](https://github.com/google/material-design-icons/blob/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/src/action/settings/materialicons/24px.svg) | [ic_settings.xml](./app/src/main/res/drawable/ic_settings.xml) |

## 运行时

依赖声明见 [Android 模块](./app/build.gradle.kts)和[版本目录](./gradle/libs.versions.toml)。应用内可从「关于 Hermes → 许可、版权与第三方声明」查看[随包声明](./app/src/main/assets/licenses)。运行时依赖通过 Gradle 引用，未自行修改其库代码。下表的 Apache 2.0 许可全文[随包提供](./app/src/main/assets/licenses/apache-2.0.txt)。

| 项目及版本 | 用途 | 声明 |
|---|---|---|
| [WebRTC Android SDK 150.7871.10](https://github.com/webrtc-sdk/android/releases/tag/v150.7871.10)（[Maven Central](https://repo.maven.apache.org/maven2/io/github/webrtc-sdk/android-prefixed-stripped/150.7871.10/)） | GPT Live 实时语音和数据通道 | Android 打包工程采用 MIT，[WebRTC 引擎](https://github.com/livekit/libwebrtc/tree/45da21b2e48019b9b7c4ef158e73aad7cfb7793e)采用 BSD-3-Clause。见[许可、专利声明与依赖署名](gateway/notices/WebRTC.txt) |
| [CommonMark Java 0.33.0](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0) 及表格、删除线、任务列表扩展 | Markdown 消息 | BSD-2-Clause，分别保留 [JAR 内 Atlassian 署名](./app/src/main/assets/licenses/commonmark.txt)和[源码 Robin Stocker 署名](./app/src/main/assets/licenses/commonmark-source.txt) |
| [Reorderable 3.1.0](https://github.com/Calvin-LL/Reorderable/tree/v3.1.0) | Compose 拖放排序 | Calvin-LL 及贡献者，Apache 2.0 |
| [ML Kit 中文文字识别 16.0.1](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) | 在获准的应用缺少可读控件时识别窗口中的文字 | Google，[服务条款和隐私说明](https://developers.google.com/ml-kit/terms) |
| [Firebase Cloud Messaging 26.0.3](https://dl.google.com/dl/android/maven2/com/google/firebase/firebase-messaging/26.0.3/firebase-messaging-26.0.3.pom) 和 [Firebase Installations 20.0.0](https://dl.google.com/dl/android/maven2/com/google/firebase/firebase-installations/20.0.0/firebase-installations-20.0.0.pom) | 用户确认 Firebase 项目后登记安装标识和接收唤醒信号 | Google 与项目贡献者，[Firebase Android SDK](https://github.com/firebase/firebase-android-sdk/blob/main/LICENSE) 中这两个库采用 Apache 2.0 |
| [Google Play services Tasks 18.4.1](https://dl.google.com/dl/android/maven2/com/google/android/gms/play-services-tasks/18.4.1/play-services-tasks-18.4.1.pom) | 等待登记或撤销等异步操作完成 | Google，发布说明指定 [Android Software Development Kit License](https://developer.android.com/studio/terms.html) |
| [AndroidSVG 1.4](https://github.com/BigBadaboom/androidsvg/tree/Release_1.4) | SVG 渲染 | Paul LeBeau，Apache 2.0 |
| [OkHttp 5.5.1](https://github.com/lysine-dev/okhttp/tree/parent-5.5.1) 和 [Okio 3.18.1](https://github.com/lysine-dev/okio/tree/parent-3.18.1) | HTTP、WebSocket 和数据流 | Square 及项目贡献者，Apache 2.0 |
| [Public Suffix List](https://publicsuffix.org/list/) | OkHttp 的域名后缀表 | MPL 2.0，详见下文 |
| [AndroidX](https://developer.android.com/jetpack/androidx) 和 [Jetpack Compose](https://developer.android.com/develop/ui/compose/bom/bom-mapping) | Core KTX 1.20.0、Activity Compose 1.13.1、Lifecycle 2.11.1、Compose BOM 2026.12.00（UI/Foundation 1.13.1、Material 3 1.5.0）、ProfileInstaller 1.4.1 等 | Android Open Source Project 及贡献者，Apache 2.0 |
| [AndroidX Browser 1.10.0](https://developer.android.com/jetpack/androidx/releases/browser#1.10.0) | 使用系统浏览器的 Custom Tabs 登录和授权 | Android Open Source Project 及贡献者，Apache 2.0 |
| [AndroidX WorkManager 2.12.0](https://developer.android.com/jetpack/androidx/releases/work#2.12.0) | 后台中继同步、定时更新与唤醒任务调度 | Android Open Source Project 及贡献者，Apache 2.0 |
| [AndroidX Health Connect 1.1.0](https://developer.android.com/jetpack/androidx/releases/health) | 在授权范围内读取与写入健康数据 | Android Open Source Project 及贡献者，Apache 2.0（传递依赖 `connect-client-external-protobuf` 采用 BSD-3-Clause，随包保留于 `META-INF`） |
| [Kotlin 2.5.0](https://github.com/JetBrains/kotlin/tree/v2.5.0) 和[协程 1.11.0](https://github.com/Kotlin/kotlinx.coroutines/tree/1.11.0) | Kotlin 运行环境、异步任务 | JetBrains 及贡献者，Apache 2.0 |

WebRTC 的[媒体、传输与基础库声明](gateway/notices/WebRTC-Dependencies.txt)及 [Android 与 LLVM 声明](gateway/notices/WebRTC-Android.txt)根据同版[依赖锁](https://github.com/livekit/libwebrtc/blob/45da21b2e48019b9b7c4ef158e73aad7cfb7793e/DEPS)、构建配置和[许可脚本](https://github.com/livekit/libwebrtc/blob/45da21b2e48019b9b7c4ef158e73aad7cfb7793e/tools_webrtc/libs/generate_licenses.py)汇集。上游 AAR 未附逐架构生成的许可清单，补文涵盖头文件及可能被链接器移除的代码。This software is based in part on the work of the Independent JPEG Group.

OkHttp 的 [Android 域名后缀数据](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/okhttp/src/androidMain/assets/PublicSuffixDatabase.list)随包原样提供。对应的[可读数据](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat)及[来源声明](https://github.com/lysine-dev/okhttp/blob/parent-5.5.1/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/NOTICE)可在同一版本查阅。见[随包 MPL 2.0 全文](./app/src/main/assets/licenses/public-suffix-list-mpl-2.0.txt)。

使用 `./gradlew :app:dependencies --configuration releaseRuntimeClasspath` 可核对完整的运行时依赖树，包括传递引入的 AndroidX、JetBrains 组件、Guava、Guava ListenableFuture、Protocol Buffers 和 JSpecify 等。

### 通知相关的库和自托管中继

随 APK 提供的 [google-mobile-01 至 google-mobile-10](app/src/main/assets/licenses) 来自 Google Maven 的 AAR 内 `third_party_licenses.txt`。按各包所附索引提取，合并相同文本，调整空白并为长文分段。与 [apache-2.0](app/src/main/assets/licenses/apache-2.0.txt) 相同的许可共用该全文，涉及的组件见 [components.txt](app/src/main/assets/licenses/components.txt)。来源包括 Google Play services 的 Tasks、Base、Basement、Cloud Messaging 和 Stats，Firebase 的 IID Interop 和 Measurement Connector，以及 Android Data Transport Runtime。

[通知中继](relay/README.md)由管理员独立部署。基础服务使用 Python 标准库。选择 Firebase 唤醒时，服务端另行安装 [google-auth](https://github.com/googleapis/google-auth-library-python/blob/main/LICENSE) 和 [Requests](https://github.com/psf/requests/blob/main/LICENSE)，两者均采用 Apache 2.0。具体版本要求和登记步骤见[中继说明](relay/README.md#可选的-firebase-唤醒)。

[隔离联验](docs/relay-verification.md)单独读取管理员提供的 Hermes Mobile Connector [2.0.3](https://github.com/NousResearch/hermes-official-plugins/tree/b9edfe2e231aa896917703dc7c968cf51a7ac322/hermes-mobile-app-connector) 或 [2.0.4](https://github.com/NousResearch/hermes-official-plugins/tree/104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060/hermes-mobile-app-connector) 归档。该测试需要 [cryptography](https://github.com/pyca/cryptography/blob/main/LICENSE)，可按 Apache 2.0 或 BSD 许可使用。中继程序、隔离联验脚本和服务器凭据不随 APK 提供；`hermes-mobile-app-connector` 2.0.4 源码已随本机运行环境内置于 `assets/runtime.tgz`。

## 构建与测试

工程包含 [Gradle Wrapper 9.9.4](https://github.com/gradle/gradle/tree/v9.9.4) 的启动脚本和 JAR。脚本保留原始声明，发行包地址与 SHA-256 见 [Wrapper 配置](./gradle/wrapper/gradle-wrapper.properties)。Gradle 与 [Android Gradle Plugin 9.5.3](https://dl.google.com/dl/android/maven2/com/android/tools/build/gradle/9.5.3/gradle-9.5.3.pom) 均使用 [Apache 2.0](./app/src/main/assets/licenses/apache-2.0.txt)。单元测试使用 [JSON-java（org.json）20261213](https://github.com/stleary/JSON-java)（Public Domain，仅用于 JVM 单元测试，不随 APK 分发）。其余构建插件、JUnit 4.13.2、AndroidX Test 和测试辅助库的声明见[版本目录](./gradle/libs.versions.toml)，测试使用合成数据。
