package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit

internal data class PhotoReview(
    private val account: String,
    private val rows: Map<String, String?>,
) {
    val count: Int get() = rows.size
}

/** An in-memory view, never an attachment ID, upload reference, or input for a retry. */
class SentPhotoPreview internal constructor(
    internal val target: SentPhotoTarget,
    internal val caption: String,
    internal val photos: List<UserBubbleAttachment>,
) {
    internal fun forMessage(
        account: String,
        profile: String?,
        session: String?,
        message: ChatMsg,
    ): List<UserBubbleAttachment>? {
        if (target.owner.accountKey != account ||
            target.owner.profile != profile ||
            target.session != session ||
            target.row != message.serverId ||
            message.role != "user" ||
            message.plainText != caption.trim() ||
            !message.hasHiddenOriginalAttachments ||
            message.attachmentNames.takeLast(photos.size) != photos.map { it.name }
        ) {
            return null
        }
        val documents = message.attachmentNames.dropLast(photos.size)
        return userBubbleAttachmentsForMessage(documents, message.attachmentIds) + photos
    }
}

internal typealias PhotoLookup = (Long, NativeImageHistory) -> SentPhotoPreview?

internal class SentPhotoStore(
    private val account: String,
    private val prefs: SharedPreferences,
    private val store: ComposerAttachmentStore,
) {
    constructor(context: Context, account: String) :
        this(account, context.accountPreferences("sentPhotos", account), ComposerAttachmentStore(context))

    private fun owner(profile: String) = NativeUploadOwner(account, profile)

    fun remember(
        profile: String,
        session: String,
        uploadSession: String,
        row: Long,
        checkpoint: NativeCheckpoint,
        text: String,
    ) {
        val target = SentPhotoTarget(owner(profile), session, row)
        val now = System.currentTimeMillis()
        val value = target.record(uploadSession, checkpoint, text, now) ?: return
        synchronized(prefs) {
            val existing = prefs.all
            val retained =
                existing.entries
                    .asSequence()
                    .filter { (key, data) -> key != target.key && data is String && SentPhotoTarget.fresh(data, now) }
                    .sortedByDescending { SentPhotoTarget.timestamp(it.value as String) }
                    .take(MAX_PHOTO_RECORDS - 1)
                    .map { it.key }
                    .toSet()
            prefs.edit {
                (existing.keys - retained).forEach { remove(it) }
                putString(target.key, value)
            }
        }
    }

    fun lookup(
        profile: String,
        session: String,
    ): PhotoLookup =
        find@{ row, album ->
            if (profile.isBlank() || session.isBlank() || row <= 0) return@find null
            val target = SentPhotoTarget(owner(profile), session, row)
            val receipt = prefs.getString(target.key, null) ?: return@find null
            val confirmed = target.match(receipt, album, System.currentTimeMillis()) ?: return@find null
            val photos =
                confirmed.files.mapIndexed { index, item ->
                    val uri: Uri? =
                        runCatching {
                            if (store.matchesPhoto(item, album.images[index].sha256)) store.previewUri(item) else null
                        }.getOrNull()
                    UserBubbleAttachment("photo-$index", item.name, true, uri, confirmed.sources[index])
                }
            if (prefs.getString(target.key, null) != receipt) return@find null
            SentPhotoPreview(target, confirmed.caption, photos)
        }

    fun source(
        profile: String,
        session: String,
        message: ChatMsg,
        photo: UserBubbleAttachment,
    ): LibrarySentPhoto? {
        val row = message.serverId?.takeIf { it > 0 } ?: return null
        if (message.role != "user" || !photo.isImage || photo.localUri == null) return null
        val target = SentPhotoTarget(owner(profile), session, row)
        val receipt = prefs.getString(target.key, null) ?: return null
        val now = System.currentTimeMillis()
        val source =
            if (message.photoPreview != null) {
                if (message.photoPreview.forMessage(account, profile, session, message)?.contains(photo) != true) return null
                photo.source
            } else {
                if (photo.id !in message.attachmentIds) return null
                target.liveSource(receipt, photo.id, now)
            } ?: return null
        val file = source.resolve(target, receipt, now) ?: return null
        return source.takeIf { file.name == photo.name && store.previewUri(file) == photo.localUri }
    }

    fun available(item: SafeLibraryArtifact): Boolean {
        val picture = item.picture ?: return false
        val target = SentPhotoTarget(owner(item.profile), item.sessionId, item.messageId ?: return false)
        return picture.matches(target, prefs.getString(target.key, null), System.currentTimeMillis())
    }

    /** Run on the IO dispatcher. Never return a replacement blob or extend an expired record. */
    fun read(item: SafeLibraryArtifact): ByteArray {
        val picture = requireNotNull(item.picture)
        val target = SentPhotoTarget(owner(item.profile), item.sessionId, requireNotNull(item.messageId))
        val file = checkNotNull(picture.resolve(target, prefs.getString(target.key, null), System.currentTimeMillis()))
        val bytes = store.read(file)
        check(imageDigest(bytes) == picture.digest && available(item))
        return bytes
    }

    fun forget(
        profile: String,
        sessions: Set<String>? = null,
    ) {
        if (profile.isBlank()) return
        val owner = owner(profile)
        val prefixes = sessions?.map { SentPhotoTarget.sessionPrefix(owner, it) } ?: listOf(SentPhotoTarget.profilePrefix(owner))
        discardWhen { key, _ -> prefixes.any { key.startsWith(it) } }
    }

    fun retainProfiles(allowed: Set<String>) {
        val keep = allowed.filter(String::isNotBlank).mapTo(mutableSetOf()) { SentPhotoTarget.profilePrefix(owner(it)) }
        discardWhen { key, _ -> keep.none { key.startsWith(it) } }
    }

    fun prune() {
        val now = System.currentTimeMillis()
        discardWhen { _, data -> data !is String || !SentPhotoTarget.fresh(data, now) }
    }

    private fun discardWhen(remove: (String, Any?) -> Boolean) {
        synchronized(prefs) {
            val discard = prefs.all.filter { (key, value) -> remove(key, value) }.keys
            if (discard.isNotEmpty()) prefs.edit { discard.forEach { remove(it) } }
        }
    }

    fun review(): PhotoReview {
        val values = prefs.all
        return PhotoReview(account, values.mapValues { it.value?.let { value -> phoneTextDigest(value.toString()) } })
    }

    fun clear(
        snapshot: PhotoReview,
        current: () -> Boolean = { true },
    ): Boolean =
        synchronized(prefs) {
            if (!current() || review() != snapshot) return false
            val editor = prefs.edit().clear()
            if (!current()) return false
            editor.commit()
        }
}

private const val MAX_PHOTO_RECORDS = 128
