# Hermes Android 技术演进清单

按[长期规则](technology-evolution.md)维护。2026-12-21 基线为构建 47 的 [38a532a](https://github.com/505406227/hermes-android/tree/38a532aec440e7438d0255b6d41e20501d8835c6)。下文记录基线、升级决定和待验行为。当前提交和各项结果以[开发交接](handoff.md)为准。已合入的变化写在对应条目，基线快照保留用于比对。

[版本明细](technology-versions.csv)按组件提供 349 行可筛选记录，包含官方分发地址、当前及稳定候选、可查到的中间版本和实际解析分支。Android 五列依次为发布运行、调试运行、调试编译、单测运行、设备测试运行。五份 x86_64 解析图合计 238 个不同坐标，29 个由项目直接解析，209 个经依赖引入，另查 ARM64 发布图中的 GeckoView。33 个坐标在编译或运行配置间存在版本差异。明细同时覆盖上游锁导出的 94 个 wheel、构建工具、Worker、独立中继和可选技术。空白表示该图未引入或未取得该项数据。上游的版本列表会持续变化。

稳定候选依据官方元数据中的正式版本、发布标签或稳定渠道，排除预览版与撤回的 Python 文件。候选仍需审查具体分支和运行条件。Guava 的空占位组件用于避免类冲突，ODML Image 尚未发现正式版。不要把独立发布的传递依赖全部强制改为最高版本。查清真正引入它的模块、约束和升级影响。每次升级后更新版本、证据与验收。

## 先处理交付与运行风险

| 优先级及基线 | 官方变化和决策 | 可删除的旧实现、成本与验收 |
| --- | --- | --- |
| P0 组件源码包 | [运行时锁](https://github.com/NousResearch/hermes-agent/blob/a6a705983d77be85fa50121eb5f7768f4f6c321d/uv.lock)和双 ABI 同锁运行时发现 5 项旧源码。[6f1c833](https://github.com/505406227/hermes-android/commit/6f1c833) 已对齐 certifi 2026.11.20、firecrawl-anydoc 0.2.5、lxml 6.2.1、ReportLab 5.1.3、XlsxWriter 3.3.6。 | 14 份 Python 组件归档逐一与上游锁比对。更新 5 份已核对实际下载、URL、字节数、SHA-256 和许可。其余归档未替换。两个新运行时已核对上游包版本和 14 份源码锁。最终源码 ZIP 与签名 APK 仍须逐项复验。 |
| P0 Gradle 9.9.2 → [9.9.4](https://docs.gradle.org/9.9.4/release-notes.html) | 9.9.3 修复 Windows 内存盘启动。9.9.4 修复 Kotlin DSL 和仓库过滤问题并更新构建依赖。[官方校验值](https://services.gradle.org/distributions/gradle-9.9.4-bin.zip.sha256)与发行元数据一致。 | [130fda1](https://github.com/505406227/hermes-android/commit/130fda129c1d20f3703db741670a8ed46ff6228b) 已固定新地址和摘要。两个官方版本的脚本、JAR 相同，现有 JAR 匹配。官方分发下载和 JDK 25、AGP 9.5.1 的离线配置通过，接续核验完整构建、单测、Lint、双 ABI、升级与签名。 |
| P0 GeckoView 162.0.20261214154921 → [162.0.20261218144139](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/162.0.20261218144139/geckoview-arm64-v8a-162.0.20261218144139.pom) | [旧标签](https://hg.mozilla.org/releases/mozilla-release/json-rev/fdd738b6e67272b321ff9d63b5fe032badd32d90)实际对应 Android 162.0.1，原声明指向 162.0。[新标签](https://hg.mozilla.org/releases/mozilla-release/json-rev/b9752a64d66f3a56ba7c6ae2811da23650f41a50)对应 Android 162.0.2。双 ABI 四份 POM 的 14 条依赖相同。 | [789041c](https://github.com/505406227/hermes-android/commit/789041c070417f644396789c839b29f221eb29a9) 已更新应用和仓库中的 MPL 源码链接。已核对 [源码摘要](https://archive.mozilla.org/pub/firefox/releases/162.0.2/SHA256SUMS)、[ARM64](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/162.0.20261218144139/geckoview-arm64-v8a-162.0.20261218144139.aar)与 [x86_64](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-x86_64/162.0.20261218144139/geckoview-x86_64-162.0.20261218144139.aar)。AAR 分别约 89.7 与 94.6 MiB，须按各自 ABI 实测安装、内存、页面与升级。 |

GeckoView 两个源码修订之间有 [13 个提交](https://hg.mozilla.org/releases/mozilla-release/json-log?rev=ancestors%28b9752a64d66f3a56ba7c6ae2811da23650f41a50%29%20-%20ancestors%28fdd738b6e67272b321ff9d63b5fe032badd32d90%29)。优先验[滚动位置](https://hg.mozilla.org/releases/mozilla-release/rev/8b7fa20b9073c6c313b497901c3cacbb8ed4f856)、[页面切换](https://hg.mozilla.org/releases/mozilla-release/rev/aedd4217a749329bb1e57399a77d5df75fe63d2d)、[双向预格式文本](https://hg.mozilla.org/releases/mozilla-release/rev/c63e35c8d51e734386238b526c646728079a7f6d)、[SVG 文字](https://hg.mozilla.org/releases/mozilla-release/rev/40487145eb5b4f2d2e109406211ccf50a3023a97)、[音频](https://hg.mozilla.org/releases/mozilla-release/rev/cb12df964bb7b66a5cad4968d6772fd32e546f00)和 [WebRTC](https://hg.mozilla.org/releases/mozilla-release/rev/b603428c0f58172711deed265b23179d0096c531)。该分支[关闭 fetch 请求体流式上传](https://hg.mozilla.org/releases/mozilla-release/rev/d1c1456e0420da4957fb1a5f31fe9bdbcdf147f1)并调整 [webRequest 对流的读取](https://hg.mozilla.org/releases/mozilla-release/rev/b9752a64d66f3a56ba7c6ae2811da23650f41a50)。隔离网页分别检查普通上传、流式上传与流式响应。原生 OkHttp 上传、系统登录标签与离线 Worker 单独验收。未将同期 Firefox 桌面公告算作 Android 改进。

## Android 与工具链

| 基线 → 稳定候选 | 新能力、收益和代价 | 实施与验收 |
| --- | --- | --- |
| API 34 起，target 34，compile 37.2，Build Tools 37.0.0 | [SDK 清单](https://dl.google.com/android/repository/repository2-3.xml)稳定平台 37.2，另有扩展 25。38 beta 不作正式基线。Platform Tools 37.0.3、命令行工具 24.0、模拟器 37.3.10、NDK 30.0.16248370 是分发候选。工程使用预构建原生库。 | 先分别评估 [35](https://developer.android.com/about/versions/15/behavior-changes-15)、[36](https://developer.android.com/about/versions/16/behavior-changes-16)、[37](https://developer.android.com/about/versions/17/behavior-changes-17) 的目标版本变化。重测系统栏、返回、局域网、权限、后台、16 KiB 页和旧用户升级。保留 API 34 行为测试。 |
| [AGP 9.5.1 → 9.5.3](https://developer.android.com/build/releases/agp-9-5-0-release-notes) | 9.5.2 修复含多 JAR 的 AAR 合并、隔离项目和 Compose 预览配置。9.5.3 无公开修复条目。AGP 9.5 最低 Gradle 9.6、JDK 17。构建图含 AAPT2 Proto 9.5.1-16666295、Lint Model 32.5.1、bundletool 1.18.3。 | P1 成组更新，复核合并资源、嵌入归档、Lint、签名与可复现性。评估分进程内存预算及隔离恢复测试，检查授权不会被错误恢复。 |
| Temurin 25.0.4+7，Java 输出 17 | [发行通道](https://api.adoptium.net/v3/info/available_releases)最新 LTS 为 25，最新正式功能版 27。[Gradle 兼容表](https://docs.gradle.org/current/userguide/compatibility.html)列明 Java 25 自 9.1 起可运行。 | 分开验证守护进程、编译目标和 Android API。升级构建宿主前记录供应商和完整补丁。 |
| Kotlin、Compose 编译器、KGP 2.4.21 → [2.5.0](https://kotlinlang.org/docs/whatsnew25.html) | 未使用返回值检查默认生效，新增稳定的编译期常量和版本化重载能力。避免忽略失败回执。协程 Android 与 Test 1.11.0 已与正式分发一致。 | P1 同步检查 [Kotlin 兼容性](https://kotlinlang.org/docs/compatibility-guide-25.html)、AGP 内建 Kotlin、Compose 与测试编译。核查取消、超时和并发回执。 |
| [Compose BOM 2026.11.01 → 2026.12.00](https://dl.google.com/dl/android/maven2/androidx/compose/compose-bom/2026.12.00/compose-bom-2026.12.00.pom) | UI、Foundation、Runtime 和 UI Test 1.13.0 → 1.13.1。Material 3 维持 1.5.0。[列表缓存窗口](https://developer.android.com/jetpack/androidx/releases/compose-foundation#1.13.1)更新和[重组跟踪](https://developer.android.com/jetpack/androidx/releases/compose-runtime#1.13.1)修复可用于定位长回复卡顿。 | P1 在长历史、流式输出、中文输入、大字体、分屏和阅读定位上测量收益。窗口配置生效不能证明卡顿消失。 |
| [Activity Compose 1.13.0 → 1.13.1](https://developer.android.com/jetpack/androidx/releases/activity#1.13.1)，[Core 1.19.1 → 1.20.0](https://developer.android.com/jetpack/androidx/releases/core#1.20.0) | 前者处理首帧上报异常，后者支持绑定生命周期的视图监听器、字体和辅助信息。Lifecycle 实际运行 2.11.0、编译 2.10.0，稳定 2.11.1。 | P1 查找能由生命周期清理替换的监听器。验证旋转、登录回调、返回、进程回收和草稿。 |
| [FCM 26.0.0 → 26.0.3](https://firebase.google.com/support/release-notes/android)，[Tasks 18.4.0 → 18.4.1](https://developers.google.com/android/guides/releases) | 26.0.1 修复主题队列，.2 恢复令牌去重和限流重试，.3 支持通知 ID 并修复异常通知崩溃。Tasks 所在版本调整后台绑定回调，所需 Basement 至少 18.10.0。 | P1 复查 SDK 许可、自动初始化和设备登记。真实项目验撤销、令牌轮换、离线、后台和进程回收。应用仅发送同步唤醒，通知 ID 功能不能替代跨设备去重。 |
| OkHttp、MockWebServer、TLS 5.5.1，Okio 3.18.1 → [3.18.2](https://github.com/lysine-dev/okio/blob/main/CHANGELOG.md) | 主库与稳定版一致。Okio 修复旧版编译调用方的 Base64 补位。 | P1 沿依赖图核实调用版本。对比 WebSocket、回环授权、附件传输和重试后请求体。 |
| CommonMark 与三扩展 0.33.0、AndroidSVG 1.4、Reorderable 3.1.0、ML Kit 中文 16.0.1 | [当前声明](../THIRD_PARTY_NOTICES.md)所列直引版本与正式分发一致。动态 OCR 与捆绑 OCR 分别核对。 | 重测长表格、删除线、任务列表、SVG、拖放和离线中文识别。评估 Compose 原生拖放是否完整覆盖排序与无障碍。 |
| JUnit 4.13.2、AndroidX Test Runner 1.7.0、Ext JUnit 1.3.0，[JSON 20260814 → 20261213](https://github.com/stleary/JSON-java/releases/tag/20261213) | 原坐标前三项与分发一致。JSON 更新键复用、转义与指针处理，JVM 测试使用真实解析器。 | 比较 Android 系统解析器与 JVM 行为，保留真实设备测试。测试库变动不计入 APK 运行能力。 |
| [ktlint 插件 14.2.0 → 15.0.1](https://github.com/JLLeitschuh/ktlint-gradle/releases) | 15.0.0 支持 ktlint 2.x，要求 Gradle 8.5、守护进程 JDK 17 以上。15.0.1 修复 Guava 变体选择。 | 独立验证规则集和现有基线。避免批量改写无关源码。 |

## 其他执行环境、服务与历史限制

详见[跨栈能力与复查](technology-capabilities.md)。按[真实任务验收](mobile-task-acceptance.md)逐路径记录结果。源码、单测、模拟器、原版联调、模型、外部服务、真机各用相应证据。上述更新候选均须在新栈验证后再宣布通过。

## 如何在下次审查时刷新

1. 在候选提交核对[版本目录](../gradle/libs.versions.toml)、[构建脚本](../app/build.gradle.kts)、[插件](../build.gradle.kts)、[仓库设置](../settings.gradle.kts)和 [Wrapper](../gradle/wrapper/gradle-wrapper.properties)。用 `git grep` 查源码、脚本、部署和声明中的分散版本，包含 ABI 条件、版本白名单、用户可见版本文字和文件名。
2. 运行 `./gradlew buildEnvironment` 和 `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`，按需用 `-PgatewayAbi=x86_64` 切换架构，并将配置依次换成 `debugRuntimeClasspath`、`debugCompileClasspath`、`debugUnitTestRuntimeClasspath`、`debugAndroidTestRuntimeClasspath`。Windows 使用 `gradlew.bat`。有版本分歧时运行 `:app:dependencyInsight` 查实际选择和引入链。不要从缓存目录推断制品内容。
3. 按[本机运行时构建](local-gateway.md#从源码构建)分别生成两架构，核对安装戳、上游声明和锁、选中的 wheel、实际归档中的元数据、组件来源和许可。复查 Worker 的浏览器入口、传递模块、摘要和声明，以及中继、可选服务、测试和发布依赖。
4. 逐行更新分发地址、基线和候选，补做发布说明、源码差异与历史能力复评。登记撤回、预览、最低 API 或不兼容的例外。更新本清单或相应主题页并回填交接。以新栈实际结果替代待验项，保留未覆盖的每条路径。
