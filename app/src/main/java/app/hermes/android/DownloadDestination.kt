package app.hermes.android

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import kotlinx.coroutines.CancellationException

internal const val PENDING_DOWNLOADS = "delivery_pending_downloads"
private const val FAILED_DOWNLOAD = "无法核对下载目录中的文件，请检查可用空间或选择其他保存位置"
private val downloadsFolder = Environment.DIRECTORY_DOWNLOADS + "/Hermes/"
private val activeDownloads = mutableSetOf<Long>()

/** No URI, filename or session is persisted. A volume rebuild or a reused row
 * id invalidates the proof. A published item is never eligible for cleanup. */
internal data class PendingDownloadRow(
    val id: Long,
    val generation: Long,
    val owner: String,
    val name: String,
    val folder: String,
    val pending: Boolean,
    val volume: String,
) {
    fun fingerprint() = phoneTextDigest(listOf(id, generation, owner, name, folder, volume).joinToString("\u0000"))

    fun matches(
        proof: String,
        account: String,
        directory: String,
    ): Boolean =
        pending &&
            owner == account &&
            folder == directory &&
            id > 0 &&
            generation >= 0 &&
            volume.isNotBlank() &&
            name.isNotBlank() &&
            fingerprint() == proof

    fun selection(): Bundle =
        Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "_id=? AND generation_added=? AND owner_package_name=? AND _display_name=? AND relative_path=? AND is_pending=1",
            )
            putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                arrayOf(id.toString(), generation.toString(), owner, name, folder),
            )
        }
}

internal class PendingDownloads(
    context: Context,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PENDING_DOWNLOADS, Context.MODE_PRIVATE)
    private val resolver = app.contentResolver
    private val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    private val collection = MediaStore.Downloads.getContentUri(volume)

    private fun uri(id: Long) = MediaStore.Downloads.getContentUri(volume, id)

    private fun row(id: Long): PendingDownloadRow? {
        val columns =
            arrayOf(
                BaseColumns._ID,
                MediaColumns.GENERATION_ADDED,
                MediaColumns.OWNER_PACKAGE_NAME,
                MediaColumns.DISPLAY_NAME,
                MediaColumns.RELATIVE_PATH,
                MediaColumns.IS_PENDING,
            )
        val options = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
        val version = MediaStore.getVersion(app, volume)?.takeIf { it.isNotBlank() } ?: throw ApiException(FAILED_DOWNLOAD)
        val cursor = resolver.query(uri(id), columns, options, null) ?: throw ApiException(FAILED_DOWNLOAD)
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            if (it.count != 1 || columns.indices.any(it::isNull) || it.getLong(0) != id) throw ApiException(FAILED_DOWNLOAD)
            PendingDownloadRow(id, it.getLong(1), it.getString(2), it.getString(3), it.getString(4), it.getInt(5) == 1, version)
        }
    }

    fun begin(
        name: String,
        mime: String,
        verify: () -> Unit,
    ): PendingDownloadRow =
        synchronized(activeDownloads) {
            if (safeAttachmentBasename(name) != name || generatedMime(name) != mime) throw ApiException(FAILED_DOWNLOAD)
            val values =
                ContentValues().apply {
                    put(MediaColumns.DISPLAY_NAME, name)
                    put(MediaColumns.RELATIVE_PATH, downloadsFolder)
                    put(MediaColumns.MIME_TYPE, mime)
                    put(MediaColumns.IS_PENDING, 1)
                }
            verify()
            val inserted = resolver.insert(collection, values) ?: throw ApiException(FAILED_DOWNLOAD)
            val id = ContentUris.parseId(inserted)
            if (id <= 0 || inserted != uri(id) || id in activeDownloads) throw ApiException(FAILED_DOWNLOAD)
            val initial = row(id) ?: throw ApiException(FAILED_DOWNLOAD)
            val proof = initial.fingerprint()
            if (!initial.matches(proof, app.packageName, downloadsFolder)) throw ApiException(FAILED_DOWNLOAD)
            // On death before commit no payload has been opened. MediaStore
            // also expires abandoned pending rows independently of our journal.
            if (!prefs.edit().putString(id.toString(), proof).commit()) {
                removeHidden(id, proof)
                throw ApiException(FAILED_DOWNLOAD)
            }
            activeDownloads.add(id)
            initial
        }

    fun publish(
        initial: PendingDownloadRow,
        verify: () -> Unit,
    ): String =
        synchronized(activeDownloads) {
            val id = initial.id
            val proof = prefs.getString(id.toString(), null) ?: throw ApiException(FAILED_DOWNLOAD)
            if (id !in activeDownloads ||
                !initial.matches(proof, app.packageName, downloadsFolder) ||
                row(id) != initial
            ) {
                throw ApiException(FAILED_DOWNLOAD)
            }
            val values = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            verify()
            if (resolver.update(uri(id), values, initial.selection()) != 1) throw ApiException(FAILED_DOWNLOAD)
            val publishedMessage =
                try {
                    val finished = row(id) ?: throw ApiException(FAILED_DOWNLOAD)
                    if (finished.pending ||
                        finished.owner != initial.owner ||
                        finished.folder != initial.folder ||
                        finished.volume != initial.volume ||
                        finished.generation != initial.generation ||
                        safeAttachmentBasename(finished.name) != finished.name
                    ) {
                        throw ApiException(FAILED_DOWNLOAD)
                    }
                    "已保存并核对 · 下载/Hermes/" + finished.name
                } catch (cancelled: CancellationException) {
                    throw DeliveryPublishedCancellationException(
                        "文件已写入下载目录，但未能完成最终核对，请到下载目录核对",
                        cancelled,
                    )
                } catch (failure: Exception) {
                    throw DeliveryPublishedUnverifiedException(
                        "文件已写入下载目录，但未能完成最终核对，请到下载目录核对",
                        failure,
                    )
                } finally {
                    prefs.edit().remove(id.toString()).commit()
                    activeDownloads.remove(id)
                }
            publishedMessage
        }

    fun abort(initial: PendingDownloadRow) {
        synchronized(activeDownloads) {
            val id = initial.id
            if (activeDownloads.remove(id)) removeHidden(id, initial.fingerprint())
        }
    }

    private fun removeHidden(
        id: Long,
        proof: String,
    ) {
        val key = id.toString()
        if (id in activeDownloads || prefs.getString(key, null) != proof) return
        val item = row(id)
        if (item != null && item.matches(proof, app.packageName, downloadsFolder)) {
            if (resolver.delete(uri(id), item.selection()) != 1) return
        }
        // Absence, publication, or a mismatched generation is final. Never
        // try a broader selection or act on a replacement after a restart.
        prefs.edit().remove(key).commit()
    }

    fun recover() {
        synchronized(activeDownloads) {
            for ((key, proof) in prefs.all) {
                val id = key.toLongOrNull()?.takeIf { it > 0 && it.toString() == key } ?: continue
                if (proof is String) runCatching { removeHidden(id, proof) }
            }
        }
    }
}

internal class DownloadDestination(
    context: Context,
    private val name: String,
    private val mime: String,
) : DescriptorDestination(context) {
    private val registry = PendingDownloads(context)
    private var initial: PendingDownloadRow? = null
    public override val uri: Uri
        get() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, checkNotNull(initial).id)

    override fun open(verify: () -> Unit) {
        initial = registry.begin(name, mime, verify)
        verify()
        start(checkNotNull(resolver.openFileDescriptor(uri, "rw")))
    }

    override fun publish(verify: () -> Unit) = registry.publish(checkNotNull(initial), verify)

    override fun abort(
        length: Long,
        digest: ByteArray,
    ) {
        try {
            super.abort(length, digest)
        } finally {
            initial?.let(registry::abort)
        }
    }
}
