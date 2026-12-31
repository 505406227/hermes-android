package app.hermes.android

import kotlinx.coroutines.CancellationException
import java.io.OutputStream

/** In v1.1.2 backup status is keyed by action name, even if the caller supplies action_id. */
internal fun BackgroundActionStatus.matchesBackupReceipt(receipt: SpawnedActionReceipt): Boolean {
    if (!receipt.ok || receipt.name != "backup" || name != receipt.name || !matchesReceipt(receipt)) return false
    return (receipt.pid != null && pid == receipt.pid) ||
        (!receipt.actionId.isNullOrBlank() && actionId == receipt.actionId)
}

/** A result from the system picker is valid for exactly the backup that launched it. */
internal class PendingBackupDownload(
    private val api: Api,
    private val profile: String,
    private val receipt: SpawnedActionReceipt,
) {
    val archive = requireNotNull(receipt.archive)
    private val generation = api.nativeGateway.authenticationGeneration
    private val services = api.services
    private val access = WorkspaceReadAccess(api, profile)

    fun verify(
        currentApi: Api,
        currentProfile: String,
        currentReceipt: SpawnedActionReceipt?,
        status: BackgroundActionStatus?,
    ) {
        if (currentApi !== api ||
            currentProfile != profile ||
            currentReceipt !== receipt ||
            status?.isTerminalSuccess != true ||
            !status.matchesBackupReceipt(receipt) ||
            api.nativeGateway.authenticationGeneration != generation ||
            api.services !== services
        ) {
            throw ApiException("实例、登录状态或备份已变化，请重新选择备份")
        }
        access.verify()
    }
}

/** CreateDocument may have created an empty file. Opening its stream may truncate it. */
internal class BackupDocument(
    private val verify: () -> Unit,
    private val open: () -> OutputStream?,
) : OutputStream() {
    private var stream: OutputStream? = null

    override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

    override fun write(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (length == 0) return
        val output =
            stream ?: run {
                verify()
                val opened = open() ?: throw ApiException("无法打开保存位置")
                stream = opened
                // A document provider can block during open, including after the owner cancels.
                verify()
                opened
            }
        output.write(bytes, offset, length)
    }

    override fun flush() {
        stream?.flush()
    }

    override fun close() {
        stream?.close()
    }

    fun failureMessage(error: Throwable): String {
        val reason =
            when (error) {
                is CancellationException -> "备份下载已取消"
                is SecurityException -> "无法写入所选位置"
                is ApiException -> error.message?.trimEnd('。') ?: "备份下载失败"
                else -> "备份保存失败"
            }
        return if (stream == null) {
            "$reason。$BACKUP_UNWRITTEN"
        } else {
            "$reason。已打开保存位置，文件可能为空或不完整。请勿用于恢复。"
        }
    }
}

internal const val BACKUP_UNWRITTEN = "未写入备份数据。系统文件选择器可能已创建空文件。"
