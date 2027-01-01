# 在手机上运行 Hermes

[下载最新正式版](https://github.com/505406227/hermes-android/releases/latest) · ARM64 手机 · 构建 46 起需要 Android 14 或更高版本

在发布页的 **Assets** 中选择以 `-arm64.apk` 结尾的文件，对照同页的 `SHA256SUMS.txt` 核对摘要后安装。本机和远端共用同一个图标。建议留出 1 GB 空间。

## 第一次使用

- **本机**　登录账号或填写密钥，选好模型后点「启动 Hermes」。首次启动需要展开文件。进入消息后，点「＋」选 Bot。
- **远端**　填入自己的 Hermes Webapp 地址，按站点提供的方式登录。

**用账号登录**　选择 ChatGPT / Codex、Nous Portal、MiniMax 国际版或 Grok。Nous Portal 会自动打开授权页。需要手输短码的服务会先显示授权码，点「打开授权页」后按服务商提示确认。只有点复制时才会把短码放入剪贴板。网关确认授权后，应用内浏览器标签页自动关闭，回到原界面选择模型。可用模型取决于你的账号。普通浏览器的降级行为见[远端登录](compatibility.md)。

**用 API 密钥**　例如，选择 Ollama，填入[自己的云端密钥](https://ollama.com/settings/keys)，搜索 `deepseek-v4.1-flash:1214`。也可以选择其他服务，或填写兼容 OpenAI 的 HTTPS 地址。如果服务没有提供模型列表，可直接输入模型名。

从消息左上角打开服务器列表，点「本机 → 管理模型服务」可添加和移除配置。账号和密钥配置可以同时保留。要在聊天里切换模型，点输入框下方的模型名。

## 聊天和文件

- 本机聊天可以直接说「把本周开支做成 Excel」。点回复里的文件即可保存，之后也能在工作台找到。需要模型支持工具调用。
- 在本机聊天里发来 Word、Excel 或 PowerPoint 附件，助手可以读正文和数据，按要求生成修改后的副本。支持 `.docx`、`.xlsx` 和 `.pptx`。原文件不变。
- 双击消息，点下载图标可另存为 Word 或 PowerPoint。消息里有表格时也能选 Excel。可在手机上转换，远端聊天也能用。
- 在「系统提示词」点「手机阅读说明」旁的铅笔，按 Bot 编辑或关闭标签。改动后右上角会出现「恢复预设」。新会话第一条消息使用当前设置。

想让助手直接读手机里的文件，可以在「设置 → 自动化」中[共享文件夹](android.md#让助手使用手机)。用本机和远端模式时都要单独授权。

## 本机工具

- 在默认 Bot 的「技能」点「＋」，选带有 `name` 和 `description` 的文字版 `SKILL.md`，核对内容后导入。脚本和依赖不会随文件安装。
- 在「MCP」点「＋」，填写 HTTPS 工具服务地址。需要认证时填写访问密钥。点服务名可查看工具。
- 把公开的 HTTPS 链接发给助手，可以读取网页正文、表格或 RSS、Atom、JSON Feed。读取时不会登录网站或执行网页脚本。

## 在消息里看网页

让助手用一个 HTML 代码块做交互图表，或用 SVG 画图。网页生成时显示等待动画，写完后在最新回复里自动播放。开始输入、滑出屏幕或收起放大的页面，预览就会停下。点静态画面可再次打开。

长页面会向下展开，超长内容可在页内滚动。双页内容可横屏查看。网页可以用 `localStorage` 保存进度。请把样式、数据和脚本放在同一个代码块里，预览不加载外部资源。

点消息里的网址可直接浏览。也可以从会话菜单打开「浏览器」输入网址。普通网页需要联网。

## 会话与隐私

- 本机模式运行 Hermes Agent 1.1.2。会话、待办和记忆保存在手机里。所选模型服务会收到消息及所需上下文，按其规则计费。应用不含模型权重和个人密钥。
- API 密钥使用 Android Keystore 保护。账号授权由 Hermes 保存在应用私有目录并负责续期。本机运行进程只接受同一应用的连接。聊天和实时连接使用临时票据。
- 切换服务器、停止运行或系统回收进程时，正在执行的任务可能中断。
- 清除模型配置会保留会话。**卸载应用或清除应用数据会删除本机会话、记忆和模型配置。**
- [更新应用](android.md#安装和更新)时请直接覆盖安装。早期单独安装的测试应用使用独立存储，需要保留旧记录时请勿卸载。

## 从源码构建

按[安卓构建说明](android.md#从源码构建)准备 JDK 和 SDK，再安装 Git、uv 及根目录 [`.python-version`](../.python-version) 锁定的 CPython 3.14.11（可通过 `-Ppython=/path/to/python3.14.11` 指定解释器）。运行以下命令会生成一个包含运行环境和浏览器的 APK。

```shell
./gradlew :app:assembleDebug
```

Windows 使用 `.\gradlew.bat`。x86_64 模拟器加 `-PgatewayAbi=x86_64`。首次构建会下载运行环境和[文件工具](../gateway/phone-shell/prepare.py)用到的 npm 软件包，无需安装 Node.js。缓存齐备后可加 `--offline`。构建脚本读取 [Hermes v1.1.2 的固定提交](https://github.com/NousResearch/hermes-agent/tree/d8778557d325ba4ad5c7da02ec9717c7e7b72e66)，按上游 `uv.lock` 校验依赖。镜像分层与 Termux 组件的校验值见 [sources.json](../gateway/runtime/sources.json)。

Termux 主站可能移除旧版软件包。在线构建遇到 HTTP 404 或 410 时，会依次从 [Termux 镜像清单](https://github.com/termux/termux-packages/wiki/Mirrors)中的 `repository.su`、`termux.librehat.com` 请求同一路径，仍按原定的大小上限和 SHA-256 校验。摘要不符时构建立刻失败。若各站均已移除该版本，可将与 `sources.json` 匹配的原始 `.deb` 文件按原文件名放到 `build/hermes-cache`。离线构建不会访问镜像。

下载官方 Python 镜像时，如果已成功获取一层，后续分层请求却收到 HTTP 401，构建脚本会重新申请匿名读取权限，校验同一份镜像清单并重试该层一次。首次请求就被拒绝、重试仍失败或内容与锁定值不符时，构建会报错停止。

如已有上游 Git 仓库，可以加 `-PhermesRepo=/path/to/hermes-agent`。要复用或替换运行环境，也可单独准备。

```shell
python -I -B gateway/runtime/prepare.py --abi arm64-v8a --cache build/hermes-cache --work build/prepared
./gradlew -PgatewayRuntime=build/prepared :app:assembleDebug
```

使用预构建包时，Gradle 会核对上游安装记录中的版本和提交、必需模块、手机启动脚本和工具插件。文件过期时，重新准备运行环境或去掉 `-PgatewayRuntime` 再构建。

本机 `phone_documents` 的三个工具通过注册接口说明各自的输入、输出和实际执行条件。工具定义、错误文字或插件代码改变后，已生成的运行时会过期。对所需架构分别重建 `runtime.tar.gz`，由 `:app:embedRuntime` 写入新的 `assets/runtime.sha256`。[运行时校验](../gateway/runtime/runtime_payload.py)逐文件比对插件内容。[组件源码包](../gateway/runtime/source_archive.py)也收录这些文件，正式发布时重新生成并校验摘要。

首次准备请选择空目录。可按 [prepare.py](../gateway/runtime/prepare.py) 的文件映射替换 `lib` 下的原生组件，或更改运行环境后重新生成 `runtime.tar.gz`，再用自己的签名构建。

第三方源码和构建脚本随 APK 一起发布。在[发布列表](https://github.com/505406227/hermes-android/releases)中选择与 APK 相同的版本和构建号，下载以 `-sources.zip` 结尾的文件。手机只需安装 APK。见[许可与来源](../THIRD_PARTY_NOTICES.md)。
