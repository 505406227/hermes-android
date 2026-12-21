# 从私聊回复和工作台保存原件

仅在隔离的 Hermes 实例和可丢弃的 Android 14 以上测试设备操作。设备至少预留 1 GiB 空间，使用合成账号和专用下载目录。没有上传、目录授权或代发步骤。

## 操作与预期

1. 在独立测试会话产生一份带有 `write_file` 成功回执的受管文件，另在不同目录生成同名等长但内容不同的另一份文件。历史中要保留原工具请求、唯一调用号和对应结果。确认回复和工作台各有两份文件，同一轮重复引用一份文件时只留一张对应卡片。点「查看原消息」应回到同一个 Bot 和实际会话。切换账号或撤回会话访问权后不能沿用刚才的卡片、选址或下载。
2. 点击「保存到下载」。从下载、暂存、写入到回读期间保持此页打开。完成后在系统文件管理器「下载/Hermes」按实际名称打开。文件大小和内容摘要要与原件相符。重复保存同名文件时，原有文件必须保留，第二份使用系统分配的名称。无需目录树、全盘或媒体读取权限。
3. 写入期间从文件管理器检查，不应看到未完成的普通文件。分别在开始写入、写入 65,536 字节后、回读期间取消或撤权。测试时另用一次强制停止进程，再重新打开应用。检查本次隐藏行已清理，之前的公开文件仍可打开，私有暂存已消失，没有自动续传、自动重试或复用上一次授权。若系统存储当时不可用，恢复后再次启动应用核对。
4. 对超过预览预算的原件再试「分块另存」，在系统选择器中另选新文件。确认保存完成后能回读同样的字节。分别让提供方返回非空旧文件、短写、同长度错误内容、结束时失败或无法回读。应用必须拒绝旧目标，或报告结果未确认。对方已收到的内容仍需人工核查，不能承诺云端同步完成。再用先撤权、后恢复的旧选址结果确认没有新写入。
5. 在自选位置写入期间强制停止应用。重开原账号的文件卡，再次另存前应提示核对。点「我已核对」只清除对应的本机提示，不打开文档或再次下载。其他账号、其他 Bot、失效来源均不得使用这条提示访问内容。
6. 在首次取回前用不同内容等长覆盖原始文本文件，尽量保留修改时间。带可核实原文的回执应被拒绝，下载目录不应出现替换件。再测试先保存一份、随后覆盖、隐藏新版并重开旧收藏。再次取回必须核对第一份已验文件的摘要和最新已知回执。
7. 使用 `image_generate` 图片回执分别验证 25 MiB 以及多出 1 字节的情况。前者可直接「保存到下载」，后者由原版媒体服务拒绝。不能退回任意路径下载。若是通过 `write_file` 在受管目录产生的图片，按文件回执核对和下载。

## 自动化

按仓库构建说明准备调试运行时，运行 `:app:testDebugUnitTest`，重点查看以下用例。

- `ServerDeliveryTest`、`PrivateReplyFilesTest` 和 `ManagedSaveTest` 覆盖跨页来源、重复卡、旧收藏、等长替换、响应中断、磁盘预算和超过原 256 MiB 边界的实际暂存。
- `GeneratedImageStreamTest` 检查数据 URL 流式解码、服务端上限、异常字段及撤权。`VerifiedDeliveryTest` 检查写后回读、取消、短写、换账号、旧回执和写盘失败。`DeliveryAccessTest` 检查授权代际。
- `MobileReadingGuideTest` 与 `FirstPhoneInputTest` 保持可选说明、设置预览和实际首轮一致。这两种按钮都由手机用户主动点击，不增加 Bot 的设备写入授权。

在已安装最新调试 APK 和配套测试 APK 的专用模拟器上执行以下命令。将 `$SERIAL` 设为该模拟器的序列号，先用 `adb -s "$SERIAL" shell pm list instrumentation` 核实调试测试包名。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e class app.hermes.android.DownloadDeliveryDeviceTest app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell am instrument -w -r -e class app.hermes.android.LibraryArtifactsDeviceTest app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

`DownloadDeliveryDeviceTest` 使用实际 Android 下载目录、文件描述符和合成输入。最大的测试按块生成 268,435,457 个大写 ASCII 字母 X，检验私有暂存、待发布下载、关闭、回读和发布后的再次打开。期望 SHA-256 为 `97176bdc189cd0d9546be75102ce6cf0d32349224b4fee009a8eb9cb78bbdefe`。其他测试在 65,536 字节撤权、核对同名文件、重建未完成行和同一描述符回退。测试只清理本轮随机前缀、所有者与代际均匹配的合成输出。模拟中断记录的测试不能替代实际强杀进程或原版服务联验。

## 原版与平台边界

- 参考 [Hermes v1.0.8 文件接口](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/hermes_cli/web_routers/files.py)。在独立、固定版本的受管根目录按块生成上述文本，分别改变长度为 268,435,455、268,435,456 和 268,435,457 字节。用同一 Bot 与实际会话调用 `/api/fs/stat`、`/api/fs/download`、`/api/fs/stat`，逐个记录状态码、字节数和摘要。错误会话必须被拒绝。直接生成的大文件仅用于测量文件路由，不能作为模型真实生成或整机网络联调的证据。
- [Android 的待发布媒体机制](https://developer.android.com/training/data-storage/shared/media#toggle-pending-status)用于「保存到下载」。应用只对本次创建的隐藏行写入。清理需同时核实 [原始代际和所有者](https://developer.android.com/reference/android/provider/MediaStore.MediaColumns)、存储卷版本、位置、文件名与未发布状态。不能确认时交由系统处理其过期行。发布后不再自动删除，用户应通过系统文件管理器管理下载。
- [系统另存选择器](https://developer.android.com/training/data-storage/shared/documents-files#create-file)先创建文件，第三方提供方未必支持不截断的读写模式、回读、撤回或向接收端报告中断。自选位置无法保证全程隐藏。需要完整后再显示时请选择「保存到下载」。
