# Hermes Android `<VERSION_NAME>`（构建 `<VERSION_CODE>`）

> **使用说明（正式发布时删除本提示块）**
>
> - 这是纯占位符模板。仅在发布时的 **GitHub Release 正文**或生成的发布产物中填写实际值，**不要把填好的内容提交回候选或发布分支**，以免发布提交号偏离已验证的 GitHub Actions `head SHA`。
> - 签名和公开发布均须获得明确授权。候选提交尚未冻结前，不得填写、签名、发布或消耗正式发版验收。
> - 请勿写入内部 IP、主机名、密钥、凭据、令牌或原始日志。
> - 直接粘贴到 GitHub Release 正文时，请将仓库内相对链接替换为对应标签下的完整地址，并删除多余的占位行。

## 版本与提交

| 项目 | 填写内容 |
| --- | --- |
| 版本名 | `<VERSION_NAME>` |
| 构建号（`versionCode`） | `<VERSION_CODE>` |
| 发布标签 | `<RELEASE_TAG>` |
| 精确发布提交 SHA | `<CANDIDATE_COMMIT_SHA>` |
| 发布时间（UTC） | `<PUBLISHED_AT_UTC>` |
| 系统与架构要求 | Android 14 及以上（`minSdk <MIN_SDK>` / `targetSdk <TARGET_SDK>`），`<SUPPORTED_ABIS>` |
| 内置 Hermes Agent 版本 | `<HERMES_AGENT_VERSION>` |

## 验证摘要

- **GitHub Actions `Android 14+ CI` 运行直链**（`workflow_dispatch`，`run_emulator_api34=true`）：`<GITHUB_ACTIONS_API34_RUN_URL>`
- **`head SHA` 一致性确认**：`Actions head SHA == <CANDIDATE_COMMIT_SHA>`（`<HEAD_SHA_MATCH_STATUS>`）
- **必需 CI 任务**（ARM64 单元测试、ARM64 Debug APK 构建及 ABI / 16 KiB 对齐 / WebRTC 校验、ktlint 与基线检查、Debug Lint、适用的 Python 与文案检查）：`<REQUIRED_CI_JOBS_STATUS>`
- **ARM64 正式包核验**（同一提交 `<CANDIDATE_COMMIT_SHA>` 上执行 `scripts/release_assets.py --verify`）：`<RELEASE_ASSETS_VERIFY_STATUS>`

### Android 14（API 34）模拟器验收（`android-ci-api34-reports`）

| 场景 | 验收重点 | 结果 | 原始 JUnit 核对 |
| --- | --- | --- | --- |
| 覆盖安装与冷启动 | 同调试签名证书的真实低版本 → 高版本覆盖安装（`<FROM_VERSION_CODE>` → `<TO_VERSION_CODE>`），`firstInstallTime` 不变、数据保留、新 PID 冷启动 | `<STATUS_OVERWRITE>` | `<JUNIT_OVERWRITE>` |
| 登录与连接 | `<LOGIN_CONNECT_NOTE>` | `<STATUS_LOGIN_CONNECT>` | `<JUNIT_LOGIN_CONNECT>` |
| 消息发送与接收 | `<MESSAGING_NOTE>` | `<STATUS_MESSAGING>` | `<JUNIT_MESSAGING>` |
| 草稿恢复 | `<DRAFT_RECOVERY_NOTE>` | `<STATUS_DRAFT_RECOVERY>` | `<JUNIT_DRAFT_RECOVERY>` |
| 审批与通知 | `<APPROVAL_NOTIFICATION_NOTE>` | `<STATUS_APPROVAL_NOTIFICATION>` | `<JUNIT_APPROVAL_NOTIFICATION>` |
| 断线重连 | `<RECONNECT_NOTE>` | `<STATUS_RECONNECT>` | `<JUNIT_RECONNECT>` |
| `InstallationTest`（保留基线） | `<INSTALLATION_TEST_NOTE>` | `<STATUS_INSTALLATION_TEST>` | `<JUNIT_INSTALLATION_TEST>` |

原始 JUnit XML 汇总（须基于上传的 `android-ci-api34-reports` 核对）：总用例 `<TOTAL_CASES>` · missing `<MISSING_COUNT>` · duplicate `<DUPLICATE_COUNT>` · unexpected `<UNEXPECTED_COUNT>` · skipped `<SKIPPED_COUNT>` · failed `<FAILED_COUNT>`（正式发版要求后五项均为 `0`）。

## 已发布签名正式包与校验值

| 文件名 | ABI / 变体说明 | SHA-256（须与 `SHA256SUMS.txt` 一致） |
| --- | --- | --- |
| `<APK_FILENAME_1>` | `<ABI_OR_VARIANT_1>` | `<APK_SHA256_1>` |
| `<APK_FILENAME_2>` | `<ABI_OR_VARIANT_2>` | `<APK_SHA256_2>` |

仅发布单个 APK 时删除第 2 行；同时发布多个 APK 时按实际数量增补，逐个列出文件名与对应 SHA-256。

随附文件校验：

- 源码压缩包：`<SOURCES_ZIP_FILENAME>`，SHA-256：`<SOURCES_ZIP_SHA256>`
- 校验清单：`SHA256SUMS.txt`（须包含上述所有实际发布文件的 SHA-256）

下载全部发布文件至仓库外的空目录后，可在 `<RELEASE_TAG>` 对应提交的干净检出目录中执行 `python -B scripts/release_assets.py --verify /path/to/downloads` 核对 ARM64 正式 APK、`-sources.zip` 与 `SHA256SUMS.txt`（需要安装对应版本的 Android SDK Build Tools）。步骤见[核对正式版 APK 对应的提交](../CONTRIBUTING.md#核对正式版-apk-对应的提交)与[核对安装包](android.md#核对安装包)。

## 功能变化

- `<CHANGE_ITEM_1>`
- `<CHANGE_ITEM_2>`
- `<FIX_ITEM_1>`

## 升级方法

- 从更早的正式构建升级时，直接打开新版 APK 覆盖安装，保留原有数据，不要先卸载或清除应用数据。
- `<UPGRADE_SPECIAL_NOTE>`

## 已知限制与未验证边界

- **已知问题与限制**：`<KNOWN_LIMITATIONS>`
- **未验证的真机边界**（API 34 模拟器不替代 ARM64 真机验证，如 `<OEM_OR_ANDROID_VERSION_GAPS>`）：`<UNVERIFIED_REAL_DEVICE_BOUNDARIES>`

---

参考：[发布流程](../CONTRIBUTING.md#发布新版本) · [核对正式版 APK 对应的提交](../CONTRIBUTING.md#核对正式版-apk-对应的提交) · [核对安装包](android.md#核对安装包)
