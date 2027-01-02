# Hermes Android `<VERSION_NAME>`（构建 `<VERSION_CODE>`）

> 占位符模板：仅在获准发布后的 GitHub Release 正文中填写并删除本提示，勿提交回候选或发布分支。

## 更新内容

- `<CHANGE_ITEM_1>`
- `<CHANGE_ITEM_2>`
- `<FIX_ITEM_1>`

## 升级方法

- 直接覆盖安装新版 APK，保留原有数据，不要先卸载或清除应用数据。`<UPGRADE_SPECIAL_NOTE>`

## 已知限制

- `<KNOWN_LIMITATIONS>`
- 未验证的真机边界：`<UNVERIFIED_REAL_DEVICE_BOUNDARIES>`

## 验证与校验

- 精确提交：`<CANDIDATE_COMMIT_SHA>`（标签 `<RELEASE_TAG>`，Android 14+ / `<SUPPORTED_ABIS>`）
- GitHub Actions 验收运行（`workflow_dispatch`，`run_emulator_api34=true`）：`<GITHUB_ACTIONS_API34_RUN_URL>`（已确认 `Actions head SHA == <CANDIDATE_COMMIT_SHA>`）

| 文件名 | 说明 | SHA-256（与 `SHA256SUMS.txt` 一致） |
| --- | --- | --- |
| `<APK_FILENAME_1>` | `<ABI_OR_VARIANT_1>` | `<APK_SHA256_1>` |
| `<APK_FILENAME_2>` | `<ABI_OR_VARIANT_2>` | `<APK_SHA256_2>` |

单 APK 发布时删除第 2 行；多 APK 发布时逐一列出全部实际发布文件。随附 `<SOURCES_ZIP_FILENAME>`（SHA-256：`<SOURCES_ZIP_SHA256>`）与 `SHA256SUMS.txt`。

- 核对文件摘要（对比 `SHA256SUMS.txt`）：[核对安装包](android.md#核对安装包)
- 核对单个 ARM64 正式 APK 对应的提交（`scripts/release_assets.py --verify` 仅校验单 ARM64 APK）：[核对正式版 APK 对应的提交](../CONTRIBUTING.md#核对正式版-apk-对应的提交)
- 维护者发版清单：[发布新版本](../CONTRIBUTING.md#发布新版本)
