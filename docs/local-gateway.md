# 在手机上运行 Hermes

适用于 ARM64 手机和 Android 10 及以上系统。预览版和正式版可以同时安装。建议先留出 1 GB 空间。

## 第一次使用

1. 安装[本机网关](https://github.com/505406227/hermes-android/releases/download/v1.0.4-33-local.1/Hermes-Gateway-1.0.4-33-arm64.apk)。它没有桌面图标。
2. 安装并打开 [Hermes 本机预览](https://github.com/505406227/hermes-android/releases/download/v1.0.4-33-local.1/Hermes-Android-1.0.4-33-local.apk)。
3. 使用 Ollama 云服务时，粘贴[自己的 API 密钥](https://ollama.com/settings/keys)，点「启动并进入」。地址和模型已填好。
4. 首次启动要展开运行文件。保持应用在前台，等消息列表出现。
5. 点右上角的「＋」，选择 `default`。试着发送「把明天下午检查报表加到待办」。

其他服务可填写支持 Chat Completions 的 HTTPS 地址、模型名和对应密钥。地址可以是服务商给出的 `/v1` 地址，也可以是完整的 `/chat/completions` 地址。工具调用需要模型和服务商都支持。

要换模型，在服务器列表点「本机」，再选「停止并修改模型」。修改服务地址后请重新填写密钥。清除模型配置会保留会话。

## 数据放在哪里

- Hermes 1.0.4、会话库、待办和记忆都在手机上。使用云模型时，消息与模型需要的上下文会发给所选服务商，按其规则计费。安装包不含模型权重或账号密钥。
- 网关用 Android Keystore 保护保存的密钥。客户端与网关通过签名权限连接。网关只在本机回环地址提供接口，聊天请求和实时连接分别申请临时票据。
- 本版先开放文字对话、待办、记忆和会话检索。系统回收进程、停止网关或切换服务器时，执行中的任务可能中断。需要长期无人值守的任务仍建议放在常驻服务器上。
- 同系列更新请覆盖安装两个包。**卸载网关或清除网关数据会删除本机会话、记忆和模型配置。** 卸载预览客户端会删除它自己的草稿、头像和设置。
- 在[预发布页](https://github.com/505406227/hermes-android/releases/tag/v1.0.4-33-local.1)核对 `SHA256SUMS.txt`。两个 APK 使用[同一公开版签名](android.md#核对安装包)。反馈问题时请只附系统版本、机型、操作步骤及错误文字，请勿提供密钥或对话原文。

## 从源码构建

除[安卓构建工具](android.md#从源码构建)外，还要安装 Git、CPython 3.14 和 uv。验证使用 uv 0.11.21。在仓库根目录执行以下命令。请用空目录生成运行文件。

```sh
git clone --depth 1 --branch v1.0.4 https://github.com/NousResearch/hermes-agent.git ../hermes-104
python -I -B gateway/runtime/prepare.py --repo ../hermes-104 --cache ../hermes-cache --work ../hermes-arm64 --abi arm64-v8a
./gradlew -PdevicePreview=true -PgatewayRuntime=../hermes-arm64 -PgatewayAbi=arm64-v8a :gateway:assembleDebug :app:assembleDebug
python -I -B gateway/runtime/verify_abi.py gateway/build/outputs/apk/debug/gateway-debug.apk ../gateway-abi.json
```

Windows 使用 `.\gradlew.bat`。模拟器使用 `x86_64` 时，将两处 ABI 和输出目录一起换掉。调试版使用同一台构建机的调试签名。正式签名构建按[安卓构建说明](android.md#从源码构建)提供自己的签名，将两个任务改为 `assembleRelease`。自签名包无法覆盖其他签名的应用。

构建脚本只读取 [Hermes 1.0.4 的固定提交](https://github.com/NousResearch/hermes-agent/tree/3158e0779add50282a6fa69e16e4eb2a26a9a623)，按其中的 `uv.lock` 校验 Python 依赖。Python 镜像分层与 Termux 组件的校验值见 [sources.json](../gateway/runtime/sources.json)。首次构建需要联网，缓存齐备后可给准备命令加 `--offline`。

### 第三方运行库

[第三方源码压缩包](https://github.com/505406227/hermes-android/releases/download/v1.0.4-33-local.1/Hermes-Gateway-1.0.4-33-sources.zip)供开发者查阅，手机无需下载。压缩包包含 Debian 源码包、Termux 构建脚本与补丁、PRoot、talloc、libandroid-shmem、CPython 及部分 Python 库的源码。项目源码从同一发布页的 Source code 下载。详情见[许可与来源](../THIRD_PARTY_NOTICES.md)。

要替换原生组件，可使用压缩包内的 Termux 构建脚本重新构建对应 ABI 的组件，将生成的 `proot`、`loader`、`libandroid-shmem.so` 和 `libtalloc.so.2.5.0` 按 [prepare.py](../gateway/runtime/prepare.py) 中的映射放入生成目录的 `lib`，然后重新构建和签署两个 APK。Debian 源码和补丁按对应的 `.dsc` 文件组合。

用以下命令重新收集并校验第三方源码。已解压的源码包根目录可直接作为缓存并加 `--offline`。

```sh
python -I -B gateway/runtime/source_archive.py --cache ../gateway-sources --out ../gateway-sources.zip
```
