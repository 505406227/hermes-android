package app.hermes.android

import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import javax.net.ssl.SSLException

internal enum class UpdateStep(
    val title: String,
) {
    ManualCheck("手动检查"),
    AutomaticCheck("自动检查"),
    Schedule("安排更新"),
    ManualDownload("手动下载"),
    AutomaticDownload("自动下载"),
    Recheck("复查安装包"),
    Restore("恢复更新"),
    Save("保存更新信息"),
    VerifyForInstall("安装前检查"),
    Permission("安装权限"),
    Installer("打开安装器"),
}

internal enum class UpdateIssue(
    val title: String,
) {
    Dns("域名解析失败"),
    Timeout("连接超时"),
    Connect("连接失败"),
    Tls("安全连接失败"),
    Http("服务器拒绝请求"),
    Metadata("版本信息不完整"),
    Redirect("下载地址异常"),
    Storage("存储空间不足"),
    Range("续传范围错误"),
    Size("文件大小不符"),
    Incomplete("下载未完成"),
    Missing("安装包不存在"),
    Digest("SHA-256 不一致"),
    Move("无法保存安装包"),
    InstalledInfo("无法读取当前应用"),
    Archive("系统无法解析安装包"),
    AppInfo("缺少应用信息"),
    Package("包名不符"),
    Version("版本名不符"),
    Build("构建号不符"),
    Older("不是更高版本"),
    Debug("调试包"),
    Sdk("系统版本过低"),
    InstalledSigner("当前应用签名不符"),
    NoSigner("系统未返回唯一签名"),
    Signer("安装包签名不符"),
    Withdrawn("安装包已撤回或不存在"),
    Permission("未获安装许可"),
    Security("系统拒绝访问"),
    Unavailable("操作不可用"),
    Io("读写失败"),
    ;

    /** The same bytes cannot fix a mismatched package. Wait for a different release or checksum. */
    val incompatible: Boolean
        get() =
            when (this) {
                Package, Version, Build, Older, Debug, Sdk, InstalledSigner, Signer, Withdrawn -> true
                else -> false
            }
}

internal class UpdateFailure(
    val issue: UpdateIssue,
    val http: Int? = null,
    val actual: Long? = null,
    val digest: String? = null,
    val tag: String? = null,
    val fileId: String? = null,
) : IOException(issue.name)

internal fun Exception.updateFailure(): UpdateFailure =
    when (this) {
        is UpdateFailure -> this
        is UnknownHostException -> UpdateFailure(UpdateIssue.Dns)
        is SocketTimeoutException -> UpdateFailure(UpdateIssue.Timeout)
        is ConnectException -> UpdateFailure(UpdateIssue.Connect)
        is SSLException -> UpdateFailure(UpdateIssue.Tls)
        is SecurityException -> UpdateFailure(UpdateIssue.Security)
        is IOException -> UpdateFailure(UpdateIssue.Io)
        else -> UpdateFailure(UpdateIssue.Unavailable)
    }

/** Allow-listed fields only. Never persist exception text, URLs, server responses or release notes. */
internal class UpdateJournal(
    private val file: File,
    private val installed: Long,
) {
    private val pending = File(file.parentFile, file.name + ".tmp")
    private val entries by lazy {
        runCatching {
            if (file.length() in 1..65536L) file.readLines().takeLast(64).mapNotNull(::decode) else emptyList()
        }.getOrDefault(emptyList()).toMutableList()
    }

    private data class Event(
        val time: Long,
        val from: Long,
        val to: Long?,
        val step: UpdateStep,
        val issue: UpdateIssue?,
        val total: Long?,
        val offset: Long?,
        val completed: Long?,
        val http: Int?,
        val actual: Long?,
        val expectedDigest: String?,
        val actualDigest: String?,
    ) {
        fun encode() =
            listOf(
                time,
                from,
                to,
                step.name,
                issue?.name,
                total,
                offset,
                completed,
                http,
                actual,
                expectedDigest,
                actualDigest,
            ).joinToString("|") { it?.toString().orEmpty() }

        fun render() =
            buildString {
                append(Instant.ofEpochMilli(time))
                append("  构建 $from")
                if (to != null) append(" → $to")
                append("  " + step.title)
                append(if (issue == null) "  成功" else "  " + issue.title + " [" + issue.name + "]")
                if (http != null) append("  HTTP=$http")
                if (offset != null) append("  起点=$offset")
                if (completed != null) append("  保留字节=$completed")
                if (total != null) append("  总字节=$total")
                if (actual != null) {
                    val field =
                        when (issue) {
                            UpdateIssue.Digest, UpdateIssue.Incomplete -> "实收字节"
                            UpdateIssue.Size, UpdateIssue.Range -> "实际字节"
                            UpdateIssue.Storage -> "可用字节"
                            UpdateIssue.Sdk -> "最低API"
                            UpdateIssue.Build -> "包内构建"
                            UpdateIssue.Older -> "已安装构建"
                            else -> "实际值"
                        }
                    append("  $field=$actual")
                }
                if (expectedDigest != null) append("  预期SHA256=$expectedDigest")
                if (actualDigest != null) append("  实际SHA256=$actualDigest")
            }
    }

    private fun safeDigest(value: String?) = value?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }

    private fun decode(text: String): Event? =
        runCatching {
            val f = text.split('|')
            require(f.size == 12)
            Event(
                f[0].toLong(),
                f[1].toLong(),
                f[2].toLongOrNull(),
                UpdateStep.valueOf(f[3]),
                f[4].takeIf(String::isNotEmpty)?.let(UpdateIssue::valueOf),
                f[5].toLongOrNull(),
                f[6].toLongOrNull(),
                f[7].toLongOrNull(),
                f[8].toIntOrNull(),
                f[9].toLongOrNull(),
                safeDigest(f[10]),
                safeDigest(f[11]),
            )
        }.getOrNull()

    @Synchronized
    fun record(
        step: UpdateStep,
        target: ClientRelease? = null,
        failure: Exception? = null,
        offset: Long? = null,
        completed: Long? = null,
    ) {
        val problem = failure?.updateFailure()
        entries +=
            Event(
                System.currentTimeMillis(),
                installed,
                target?.code,
                step,
                problem?.issue,
                target?.bytes,
                offset,
                completed,
                problem?.http,
                problem?.actual,
                safeDigest(target?.sha256)?.takeIf { problem?.issue == UpdateIssue.Digest },
                safeDigest(problem?.digest),
            )
        // Repeated successful polls must not evict the evidence of a failed update.
        val success = problem == null
        if (entries.count { (it.issue == null) == success } > 32) {
            entries.removeAt(entries.indexOfFirst { (it.issue == null) == success })
        }
        runCatching {
            file.parentFile?.mkdirs()
            pending.writeText(entries.joinToString("\n") { it.encode() })
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    @Synchronized
    fun report(): String = entries.joinToString("\n") { it.render() }.ifEmpty { "暂无记录" }
}
