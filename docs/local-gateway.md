# 在手机上运行 Hermes

[下载 Hermes Android APK](https://github.com/505406227/hermes-android/releases/download/v1.0.4-34-preview.2/Hermes-Android-1.0.4-34-arm64.apk) · ARM64 手机 · 本机模式需要 Android 10 或更高版本

只装一个 APK。本机和远端共用同一个图标。建议留出 1 GB 空间。

## 第一次使用

- **本机**　Ollama 云服务默认填入 `deepseek-v4.1-flash:1017`。要试新版，可把模型名改成 `deepseek-v4.1-flash:1214`。填入[自己的 API 密钥](https://ollama.com/settings/keys)，点「启动 Hermes」。第一次启动要展开文件，请等到消息列表出现。点右上角的「＋」，选 `default`，就可以聊天了。
- **其他模型服务**　在「本机」填写 OpenAI 兼容的 HTTPS 地址、模型名和对应密钥。地址可以以 `/v1` 或 `/chat/completions` 结尾。工具调用需要模型和服务商支持。
- **远端**　填入自己的 Hermes Webapp 地址，按站点提供的方式登录。

已经在使用正式版时，直接覆盖安装，再从消息左上角的服务器列表选「本机」。要换模型，点列表里的「本机」，选「停止并修改模型」。修改服务地址后请重新填写密钥。

## 在消息里看网页

让助手用一个 HTML 代码块画一张图表，或用 SVG 画一幅图。内容会随回复显示。可放大、查看源码或保存。网页的样式、数据和脚本请放在同一个代码块里。生成的页面不加载外部资源，点播放才运行内嵌脚本。内嵌文档的编码后地址上限为 2 MiB，超出时可查看源码或另存文件。

点消息里的网址可直接浏览。也可以从会话菜单打开「浏览器」输入网址。普通网页需要联网。

## 会话与隐私

- 本机模式运行 Hermes Agent 1.0.4。会话、待办和记忆保存在手机里。所选模型服务会收到消息及所需上下文，按其规则计费。应用不含模型权重和个人密钥。
- 密钥使用 Android Keystore 保护。本机运行进程只接受同一应用的连接。聊天和实时连接使用临时票据。
- 本机先支持文字对话、待办、记忆和会话检索。切换服务器、停止运行或系统回收进程时，正在执行的任务可能中断。
- 清除模型配置会保留会话。**卸载应用或清除应用数据会删除本机会话、记忆和模型配置。**
- 本预览版与正式版同包名、同签名。安装后不能直接降级到版本号较低的正式版。第一个预览版使用独立存储，旧会话不会自动转入本版。需要保留时请勿卸载旧版。

## 从源码构建

按[安卓构建说明](android.md#从源码构建)准备 JDK 和 SDK，再安装 Git、CPython 3.14 和 uv。运行以下命令会生成一个包含运行环境和浏览器的 APK。

```shell
./gradlew :app:assembleDebug
```

Windows 使用 `.\gradlew.bat`。x86_64 模拟器加 `-PgatewayAbi=x86_64`。首次构建需要联网，缓存齐备后可加 `--offline`。构建脚本读取 [Hermes v1.0.4 的固定提交](https://github.com/NousResearch/hermes-agent/tree/3158e0779add50282a6fa69e16e4eb2a26a9a623)，按上游 `uv.lock` 校验依赖。镜像分层与 Termux 组件的校验值见 [sources.json](../gateway/runtime/sources.json)。

如已有上游 Git 仓库，可以加 `-PhermesRepo=/path/to/hermes-agent`。要复用或替换运行环境，也可单独准备。

```shell
python -I -B gateway/runtime/prepare.py --abi arm64-v8a --cache build/hermes-cache --work build/prepared
./gradlew -PgatewayRuntime=build/prepared :app:assembleDebug
```

首次准备请选择空目录。可按 [prepare.py](../gateway/runtime/prepare.py) 的文件映射替换 `lib` 下的原生组件，或更改运行环境后重新生成 `runtime.tar.gz`，再用自己的签名构建。

[第三方源码和构建脚本](https://github.com/505406227/hermes-android/releases/download/v1.0.4-34-preview.2/Hermes-Android-1.0.4-34-sources.zip)供开发者查阅。手机只需安装 APK。见[许可与来源](../THIRD_PARTY_NOTICES.md)。
