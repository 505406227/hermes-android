# 从私聊回复和工作台保存原件

仅在隔离的 Hermes 实例和可丢弃的 Android 14 以上测试设备操作。设备至少预留 1 GiB 空间，使用合成账号和专用下载目录。没有上传、目录授权或代发步骤。

## 操作与预期

1. 在独立测试会话产生一份带有 `write_file` 成功回执的受管文件，另在不同目录生成同名等长但内容不同的另一份文件。历史中要保留原工具请求、唯一调用号和对应结果。确认回复和工作台各有两份文件，同一轮重复引用一份文件时只留一张对应卡片。点「查看原消息」应回到同一个 Bot 和实际会话。切换账号或撤回会话访问权后不能沿用刚才的卡片、选址或下载。
2. 点击「保存到下载」。从下载、暂存、写入到回读期间保持此页打开。完成后在系统文件管理器「下载/Hermes」按实际名称打开。文件大小和内容摘要要与原件相符。重复保存同名文件时，原有文件必须保留，第二份使用系统分配的名称。无需目录树、全盘或媒体读取权限。
3. 写入期间从文件管理器检查，不应看到未完成的普通文件。分别在开始写入、写入 65,536 字节后、回读期间取消或撤权。测试时另用一次强制停止进程，再重新打开应用。检查本次隐藏行已清理，之前的公开文件仍可打开，私有暂存已消失，没有自动续传、自动重试或复用上一次授权。若系统存储当时不可用，恢复后再次启动应用核对。
4. 对超过预览预算的原件再试「分块另存」，在系统选择器中另选新文件。确认保存完成后能回读同样的字节。分别让提供方返回非空旧文件、短写、同长度错误内容、结束时失败或无法回读。应用必须拒绝旧目标，或报告结果未确认。对方已收到的内容仍需人工核查，不能承诺云端同步完成。再用先撤权、后恢复的旧选址结果确认没有新写入。
5. 在自选位置写入期间强制停止应用。重开原账号的文件卡，再次另存前应提示核对。点「我已核对」只清除对应的本机提示，不打开文档或再次下载。其他账号、其他 Bot、失效来源均不得使用这条提示访问内容。
6. 在首次取回前用不同内容等长覆盖原始文本文件，尽量保留修改时间。带可核实原文的回执应被拒绝，下载目录不应出现替换件。再测试先保存一份、随后覆盖、隐藏新版并重开旧收藏。再次取回必须核对第一份已验文件的摘要和最新已知回执。
7. 使用 `image_generate` 图片回执分别验证 25 MiB 以及多出 1 字节的情况。前者可直接「保存到下载」，后者由原版媒体服务拒绝。不能退回任意路径下载。原版 `write_file` 写入 UTF-8 文本，合成二进制回执仅用于检查客户端防护。
8. 给原版 `write_file` 准备已有 LF、CRLF、UTF-8 BOM 和 BOM 加 CRLF 的文本，统一以 LF 原文覆盖。分别在同页和翻过历史页后保存，核实原版保留的换行、BOM 与 `bytes_written`。再做同长替换并还原修改时间，确认首次取回也拒绝。三处 LF 转换和添加一个 BOM 都可能增加 3 字节，此时首份通过检查的内容应锁定，后续换成另一种也须拒绝。

## 工作台报告

1. 在原版受管工作区准备带本地配图的合成 Markdown，分别尝试超过普通预览预算但不超过 8 MiB 的有效源文件、恰好 8 MiB、再多 1 字节的文件。前两份可预览开头并导出全文，后一份应保留原件保存入口。预览后若修改正文，不应提交新内容或旧片段。
2. 分别通过原版 `/api/fs/export-report` 导出超过 6 MiB 的 DOCX 和 PDF，独立核实两份文件有效且包含预期内容，记录大小与 SHA-256。手机端点「保存 Word 到下载」或「保存 PDF 到下载」，完成后点「打开已保存的文件」。有兼容阅读器时应以只读权限打开，没有时应提示文件仍可从保存位置找回。重开工作台再进同一份报告，另存到系统选择器中的新位置，核对两份手机文件与首次导出的摘要，确认未重复生成。
3. 再做截断、替换、撤权、断流、同名文件、取消与冷启动检查。未确认的服务端结果不能自动重试。原版导出回执只提供 Markdown 快照摘要，DOCX、PDF 首次下载前若已被替换为另一份同样有效的文件，无法仅据回执辨别。首次完整验证后会锁定原件摘要。
4. 服务端报告导出与手机工具 `phone_office` 是两种独立来源。手机工具操作设备授权的文档，不能用作上述服务端导出或大文件下载的通过证据。

## 自动化

按仓库构建说明准备调试运行时，运行 `:app:testDebugUnitTest`，重点查看以下用例。

- `ServerDeliveryTest`、`PrivateReplyFilesTest` 和 `ManagedSaveTest` 覆盖跨页来源、重复卡、旧收藏、等长替换、响应中断、磁盘预算和超过原 256 MiB 边界的实际暂存。
- `ReportSourceTest` 检查 UTF-8、8 MiB 边界、分块 JSON 与撤权。`ReportExportsTest` 和 `ReportDeliveryTest` 检查导出回执、去重、有效期、暂存、格式和原件摘要。JVM 的 PDF 测试使用替代解析器，需结合设备端 `PdfRenderer` 实测。
- `GeneratedImageStreamTest` 检查数据 URL 流式解码、服务端上限、异常字段及撤权。`VerifiedDeliveryTest` 检查写后回读、取消、短写、换账号、旧回执和写盘失败。`DeliveryAccessTest` 检查授权代际。
- `MobileReadingGuideTest` 与 `FirstPhoneInputTest` 保持可选说明、设置预览和实际首轮一致。这两种按钮都由手机用户主动点击，不增加 Bot 的设备写入授权。

在已安装最新调试 APK 和配套测试 APK 的专用模拟器上执行以下命令。将 `$SERIAL` 设为该模拟器的序列号，先用 `adb -s "$SERIAL" shell pm list instrumentation` 核实调试测试包名。

```sh
adb -s "$SERIAL" shell am instrument -w -r -e class app.hermes.android.DownloadDeliveryDeviceTest app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell am instrument -w -r -e class app.hermes.android.LibraryArtifactsDeviceTest app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell am instrument -w -r -e class app.hermes.android.ReportExportDeviceTest app.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
```

`DownloadDeliveryDeviceTest` 使用实际 Android 下载目录、文件描述符和合成输入。最大的测试按块生成 268,435,457 个大写 ASCII 字母 X，检验私有暂存、待发布下载、关闭、回读和发布后的再次打开。期望 SHA-256 为 `97176bdc189cd0d9546be75102ce6cf0d32349224b4fee009a8eb9cb78bbdefe`。其他测试在 65,536 字节撤权、核对同名文件、重建未完成行和同一描述符回退。测试只清理本轮随机前缀、所有者与代际均匹配的合成输出。模拟中断记录的测试不能替代实际强杀进程或原版服务联验。

默认报告测试使用隔离的合成回执和文件。可在空白调试模拟器的应用私有缓存中预先放入本次原版导出的 `verified-report.docx` 和 `verified-report.pdf`，每份须超过普通预览预算。运行 `DownloadDeliveryDeviceTest` 时附加 `-e report_sha256_docx "$DOCX_SHA256" -e report_sha256_pdf "$PDF_SHA256"`，摘要用小写十六进制。测试先独立核对指定摘要，再通过本地替代传输将该原件送入真实的下载、回读与打开路径。PDF 另用系统渲染器绘制首页和末页。该步骤不代表模拟器直连原版服务，也不会自动启动外部阅读器。

另在 `ReportExportDeviceTest` 附加 `-e report_download docx -e report_picker docx -e report_sha256_docx "$DOCX_SHA256"` 可点按保存到下载，重开后再打开真实系统另存选择器。可同时在私有缓存放入原版导出时的合成 `verified-report.md` 小样本，限 64 KiB，并附加 `-e report_sha256_md "$MD_SHA256"`。只在专用模拟器的新目录中选取随机测试名，保存后核对两处文件的摘要，随后清理本次测试的文件。默认不开启这一步。

## 原版与平台边界

- 参考 [Hermes v1.0.8 文件接口](https://github.com/NousResearch/hermes-agent/blob/v1.0.8/hermes_cli/web_routers/files.py)。在独立、固定版本的受管根目录按块生成上述文本，分别改变长度为 268,435,455、268,435,456 和 268,435,457 字节。用同一 Bot 与实际会话调用 `/api/fs/stat`、`/api/fs/download`、`/api/fs/stat`，逐个记录状态码、字节数和摘要。错误会话必须被拒绝。直接生成的大文件仅用于测量文件路由，不能作为模型真实生成或整机网络联调的证据。
- [Android 的待发布媒体机制](https://developer.android.com/training/data-storage/shared/media#toggle-pending-status)用于「保存到下载」。应用只对本次创建的隐藏行写入。清理需同时核实 [原始代际和所有者](https://developer.android.com/reference/android/provider/MediaStore.MediaColumns)、存储卷版本、位置、文件名与未发布状态。不能确认时交由系统处理其过期行。发布后不再自动删除，用户应通过系统文件管理器管理下载。
- [系统另存选择器](https://developer.android.com/training/data-storage/shared/documents-files#create-file)先创建文件，第三方提供方未必支持不截断的读写模式、回读、撤回或向接收端报告中断。自选位置无法保证全程隐藏。需要完整后再显示时请选择「保存到下载」。
