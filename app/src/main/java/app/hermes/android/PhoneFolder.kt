package app.hermes.android

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal const val PHONE_HOME = "/home/phone"
internal const val PHONE_FILE_LIMIT = 6 * 1024 * 1024

internal class FolderProblem(
    val notice: String,
    val reason: String,
    val nameIssue: PhoneNameIssue? = null,
) : IOException(reason)

internal fun phonePath(path: String): Boolean =
    path.isNotEmpty() &&
        path.length <= 2048 &&
        path.split('/').let { parts ->
            parts.size <= 32 &&
                parts.all {
                    it.isNotBlank() &&
                        it.length <= 255 &&
                        it != "." &&
                        it != ".." &&
                        it.none { c -> c.isISOControl() || c == '\\' || c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069' }
                }
        }

internal data class PhoneFolder(
    val owner: String,
    val profile: String,
    val uri: Uri,
    val label: String,
    val deviceId: String,
    val edit: Boolean,
    val revision: String,
    val siteKey: String,
) {
    override fun toString() = "PhoneFolder(redacted)"
}

/** Grants are per server, account and bot. Never put a tree URI into the model context or a backup. */
internal class PhoneFolders(
    context: Context,
) {
    private val app = context.applicationContext
    private val multi by lazy { MultiFolderStorageManager(AndroidStorageGrantBackend(app)) }
    private val prefs = context.getSharedPreferences("phone_bot_folders", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    fun folder(
        owner: String,
        profile: String,
    ): PhoneFolder? =
        runCatching {
            val saved = JSONObject(prefs.getString(key(owner, profile), null) ?: return null)
            if (saved.optString("owner") != phoneTextDigest(owner)) return null
            val savedProfile = saved.optString("profile")
            if (savedProfile.isNotEmpty() && savedProfile != profile) return null
            PhoneFolder(
                owner,
                profile,
                Uri.parse(saved.getString("tree")),
                saved.getString("label"),
                saved.getString("id"),
                saved.getBoolean("edit"),
                saved.getString("revision"),
                saved.getString("site"),
            )
        }.getOrNull()

    fun current(value: PhoneFolder): Boolean =
        folder(value.owner, value.profile) == value &&
            resolver.persistedUriPermissions.any {
                it.uri == value.uri && it.isReadPermission && (!value.edit || it.isWritePermission)
            }

    fun choose(
        owner: String,
        profile: String,
        tree: Uri,
        edit: Boolean,
        site: String,
        valid: () -> Boolean,
    ): PhoneFolder {
        require(site.isNotBlank() && owner.isNotBlank() && profile.isNotBlank() && DocumentsContract.isTreeUri(tree))
        require(tree.scheme == "content" && !tree.authority.isNullOrBlank())
        val mask = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (edit) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        return synchronized(lock) {
            check(valid())
            val old = folder(owner, profile)
            resolver.takePersistableUriPermission(tree, mask)
            try {
                val root = tree.root()
                val name =
                    checkNotNull(resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null))
                        .use {
                            check(it.moveToFirst() && it.getString(1) == Document.MIME_TYPE_DIR)
                            it
                                .getString(0)
                                .orEmpty()
                                .take(100)
                                .ifBlank { "我的文件" }
                        }
                check(valid())
                val next =
                    PhoneFolder(
                        owner,
                        profile,
                        tree,
                        name,
                        old?.deviceId ?: UUID.randomUUID().toString(),
                        edit,
                        UUID.randomUUID().toString(),
                        phoneTextDigest(site),
                    )
                save(next)
                if (old != null) releaseUnused(old.uri)
                next
            } catch (e: Exception) {
                releaseUnused(tree)
                throw e
            }
        }
    }

    fun remove(value: PhoneFolder) =
        synchronized(lock) {
            if (folder(value.owner, value.profile) == value) {
                check(prefs.edit().remove(key(value.owner, value.profile)).commit())
                releaseUnused(value.uri)
                revokeLegacyFolderSubjectGrants(phoneTextDigest(value.owner), value.profile, value.deviceId)
            }
        }

    fun revokeWrites(value: PhoneFolder): PhoneFolder =
        synchronized(lock) {
            check(folder(value.owner, value.profile) == value)
            value.copy(edit = false, revision = UUID.randomUUID().toString()).also {
                save(it)
                releaseUnused(value.uri)
            }
        }

    private fun save(value: PhoneFolder) {
        val data =
            JSONObject()
                .put("tree", value.uri.toString())
                .put("label", value.label)
                .put("edit", value.edit)
                .put("revision", value.revision)
                .put("owner", phoneTextDigest(value.owner))
                .put("site", value.siteKey)
                .put("id", value.deviceId)
                .put("profile", value.profile)
        check(prefs.edit().putString(key(value.owner, value.profile), data.toString()).commit())
    }

    fun forgetSite(site: String) {
        val hash = phoneTextDigest(site)
        try {
            forget { _, value -> value.optString("site") == hash }
        } finally {
            multi.revokeAllForSite(site)
        }
    }

    fun retainProfiles(
        owner: String,
        roster: List<String>,
    ) {
        val hash = phoneTextDigest(owner)
        val active = roster.mapTo(hashSetOf()) { key(owner, it) }
        try {
            forget { id, value -> id !in active && value.optString("owner") == hash }
        } finally {
            multi.retainProfiles(owner, roster.toSet())
        }
    }

    fun revokeProfile(
        owner: String,
        profile: String,
    ) {
        try {
            forget { id, _ -> id == key(owner, profile) }
        } finally {
            multi.revokeAllForProfile(owner, profile)
        }
    }

    fun revokeMatchingProfiles(
        owner: String,
        removes: (String) -> Boolean,
    ) {
        try {
            forget { id, value -> phoneFolderMatchesOwnerProfile(id, value, owner, removes) }
        } finally {
            multi.revokeMatchingProfiles(owner, removes)
        }
    }

    private fun forget(matches: (String, JSONObject) -> Boolean) =
        synchronized(lock) {
            val removed =
                prefs.all.mapNotNull { (id, raw) ->
                    val value = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
                    if (matches(id, value)) Triple(id, Uri.parse(value.getString("tree")), value) else null
                }
            if (removed.isNotEmpty()) {
                val editor = prefs.edit()
                removed.forEach { (id, _, _) -> editor.remove(id) }
                check(editor.commit())
                removed.map { it.second }.distinct().forEach(::releaseUnused)
                removed.forEach { (_, _, value) ->
                    val ownerHash = value.optString("owner")
                    val profile = value.optString("profile")
                    val deviceId = value.optString("id")
                    if (ownerHash.isNotBlank() && deviceId.isNotBlank()) {
                        revokeLegacyFolderSubjectGrants(ownerHash, profile, deviceId)
                    }
                }
            }
        }

    private fun revokeLegacyFolderSubjectGrants(
        ownerHash: String,
        profile: String,
        deviceId: String,
    ) {
        runCatching {
            val store = MobileGrantStore.forContext(app)
            val coordinator = MobileExecutionCoordinator(store)
            store
                .registeredSubjects()
                .filter { subject ->
                    subject.deviceId == deviceId &&
                        phoneTextDigest(subject.accountIdentity) == ownerHash &&
                        (profile.isBlank() || subject.botProfile == profile)
                }.forEach { subject -> coordinator.revokeSubject(subject) }
        }
    }

    /** One persisted Android grant can back both single-folder and multi-folder access for different Bots. */
    internal fun releaseUnused(uri: Uri) {
        // A save may be between two provider renames. Revoke the Bot immediately,
        // but keep the Android permission for returning the original to its name.
        val hold = leases[uri]
        if (hold != null) {
            hold.release = { releaseUnused(uri) }
            return
        }
        val flags = mutableListOf<Boolean>()
        for (raw in prefs.all.values) {
            val record = runCatching { JSONObject(raw as String) }.getOrNull() ?: return
            if (record.optString("tree") == uri.toString()) flags.add(record.opt("edit") as? Boolean ?: return)
        }
        val references = multi.referencesForTree(uri.toString()) ?: return
        val held = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return
        val decision = unusedFolderPermissions(flags, references, held.isReadPermission, held.isWritePermission)
        var release = 0
        if (decision.read) release = Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (decision.write) release = release or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (release != 0) runCatching { resolver.releasePersistableUriPermission(uri, release) }
    }

    companion object {
        internal val lock = Any()

        private class Hold(
            var count: Int = 0,
            var release: (() -> Unit)? = null,
        )

        private val leases = mutableMapOf<Uri, Hold>()

        fun <T> duringSave(
            uri: Uri,
            work: () -> T,
        ): T {
            val hold = synchronized(lock) { leases.getOrPut(uri) { Hold() }.also { it.count++ } }
            try {
                return work()
            } finally {
                synchronized(lock) {
                    if (--hold.count == 0) {
                        leases.remove(uri)
                        hold.release?.invoke()
                    }
                }
            }
        }

        internal fun key(
            owner: String,
            profile: String,
        ) = phoneTextDigest("$owner\u0000$profile")
    }
}

internal fun phoneFolderMatchesOwnerProfile(
    recordId: String,
    record: JSONObject,
    owner: String,
    removes: (String) -> Boolean,
): Boolean {
    if (record.optString("owner") != phoneTextDigest(owner)) return false
    val profile = record.optString("profile").takeIf { it.isNotBlank() } ?: return false
    return recordId == PhoneFolders.key(owner, profile) && removes(profile)
}

private fun Uri.root() = DocumentsContract.buildDocumentUriUsingTree(this, DocumentsContract.getTreeDocumentId(this))

internal class PhoneTree(
    private val resolver: ContentResolver,
    private val folder: PhoneFolder,
    private val request: PhoneFileRequest,
    private val records: PhoneBackupRecords? = null,
    private val valid: () -> Boolean,
) {
    private class Item(
        val path: String,
        val uri: Uri,
        val dir: Boolean,
        val size: Long,
        val modified: Long,
    ) {
        var digest: ByteArray? = null
        var version: StageVersion? = null
    }

    private val items = mutableListOf<Item>()
    private val index = linkedMapOf<String, Item>()
    private var readBytes = 0L
    private val tree = folder.uri

    private fun guard() {
        if (!valid()) throw FolderProblem("已停止共享", "Folder access ended")
    }

    private fun limit(): Nothing = throw FolderProblem("请改选小一点的文件夹", "Folder exceeds the mobile file limit")

    fun manifest(): JSONArray {
        guard()
        val root = Item("", tree.root(), true, 0L, 0L)
        val remaining = ArrayDeque(listOf(root))
        val seen = mutableSetOf(root.uri)
        index[""] = root
        val rows = JSONArray()
        var chars = 0
        while (remaining.isNotEmpty()) {
            val parent = remaining.removeFirst()
            for (item in children(parent)) {
                if (!request.visible(item.path, item.dir)) continue
                chars += item.path.length
                if (chars > 750_000 || items.size >= 8192) limit()
                check(seen.add(item.uri) && !index.containsKey(item.path))
                items.add(item)
                index[item.path] = item
                if (item.dir) remaining.addLast(item)
                rows.put(
                    JSONObject()
                        .put("path", item.path)
                        .put("dir", item.dir)
                        .put("size", item.size)
                        .put("time", item.modified),
                )
            }
        }
        guard()
        return rows
    }

    private fun children(parent: Item): List<Item> {
        guard()
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent.uri))
        val columns =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        return checkNotNull(resolver.query(listing, columns, null, null, null)).use { cursor ->
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
            buildList {
                while (cursor.moveToNext()) {
                    if (size % 128 == 0) guard()
                    if (size >= 8192) limit()
                    val basename = checkNotNull(cursor.getString(1))
                    val path = if (parent.path.isEmpty()) basename else "${parent.path}/$basename"
                    if ('/' in basename || !phonePath(path)) throw FolderProblem("文件名无法识别", "Invalid document name")
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, checkNotNull(cursor.getString(0)))
                    add(
                        Item(
                            path,
                            uri,
                            cursor.getString(2) == Document.MIME_TYPE_DIR,
                            if (cursor.isNull(3)) -1L else cursor.getLong(3),
                            cursor.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    fun read(handle: Int): String {
        val item = items.getOrNull(handle)?.takeIf { !it.dir } ?: error("Bad handle")
        guard()
        val data = load(item)
        readBytes += data.size
        if (readBytes > 24 * 1024 * 1024) limit()
        item.digest = digest(data)
        guard()
        return Base64.encodeToString(data, Base64.NO_WRAP)
    }

    private fun load(item: Item): ByteArray {
        if (item.size > PHONE_FILE_LIMIT) limit()
        guard()
        return checkNotNull(resolver.openInputStream(item.uri)).use(::readContents)
    }

    private fun readContents(input: InputStream): ByteArray {
        val buffer = ByteArray(32768)
        val bytes = ByteArrayOutputStream()
        while (true) {
            if (Thread.currentThread().isInterrupted) throw IOException("Interrupted")
            guard()
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > PHONE_FILE_LIMIT) limit()
            bytes.write(buffer, 0, count)
        }
        return bytes.toByteArray()
    }

    /** Writes never trust paths or provider IDs supplied by the worker. Only one file can change per confirmation. */
    fun prepare(changes: JSONArray): PhoneWrite {
        guard()
        if (!folder.edit) throw FolderProblem("文件夹为只读", "The user granted read-only access")
        if (changes.length() != 1) throw FolderProblem("请一次修改一个文件", "Only one file may change per approval")
        val change = changes.getJSONObject(0)
        val path = change.getString("path")
        check(request.canSave(path) && phonePath(path) && !change.getBoolean("dir"))
        val content = Base64.decode(change.getString("body"), Base64.NO_WRAP)
        if (content.size > PHONE_FILE_LIMIT) limit()
        val previous = index[path]
        val actual = fresh(path)
        check(actual?.uri == previous?.uri && actual?.dir != true)
        val original = actual?.let(::loadForChange)
        check(previous?.digest == null || digest(checkNotNull(original)).contentEquals(previous.digest))
        return PhoneWrite(path, content, original, actual?.version)
    }

    private fun versionAt(uri: Uri): StageVersion =
        checkNotNull(resolver.openFileDescriptor(uri, "r")?.use { phoneFileVersion(it.fileDescriptor) })

    // Bind the user's approval to the document at that name, even if another
    // document later appears there with identical bytes and a reused URI.
    private fun loadForChange(item: Item): ByteArray {
        if (item.size > PHONE_FILE_LIMIT) limit()
        var first: StageVersion? = null
        repeat(2) {
            guard()
            val file = checkNotNull(resolver.openFileDescriptor(item.uri, "r"))
            ParcelFileDescriptor.AutoCloseInputStream(file).use { input ->
                val descriptor = file.fileDescriptor
                val before = checkNotNull(phoneFileVersion(descriptor))
                first?.let { check(it.metadataAdvanced(before)) }
                val data = readContents(input)
                check(before.size == data.size.toLong())
                val status = before.pathStatus({ versionAt(item.uri) }, { phoneFileVersion(descriptor) }, ::guard)
                if (status == StagePathStatus.Current) {
                    item.version = before
                    return data
                }
                check(status == StagePathStatus.Recheck && item.uri.isSystemDocument())
                first = before
            }
        }
        throw FolderProblem("文件正在变化，请重新核对", "The document version did not settle")
    }

    private fun fresh(path: String): Item? {
        var parent = index.getValue("")
        val segments = path.split('/')
        for ((i, segment) in segments.withIndex()) {
            val target = if (parent.path.isBlank()) segment else "${parent.path}/$segment"
            val matches = children(parent).filter { it.path == target }
            check(matches.size <= 1)
            if (i == segments.lastIndex) return matches.singleOrNull()
            parent = matches.single()
            check(parent.dir && parent.uri == index[target]?.uri)
        }
        error("Bad path")
    }

    // A document may be reachable through several trees (and several bots). Keep the
    // comparison, installation and verification together, on the IO dispatcher.
    fun save(write: PhoneWrite) =
        synchronized(saveLock) {
            PhoneFolders.duringSave(tree) { replace(write) }
        }

    private fun replace(write: PhoneWrite) {
        guard()
        check(folder.edit && request.canSave(write.path) && phonePath(write.path))
        val parent = index.getValue(write.path.substringBeforeLast('/', ""))
        val name = write.path.substringAfterLast('/')
        val key = UUID.randomUUID().toString()
        val staging = parent.child("Hermes-$key.tmp")
        val original = parent.child("Hermes-original-$key-${name.takeLast(65)}")

        fun checkOriginal(): Item? {
            val now = fresh(write.path)
            check(now?.uri == index[write.path]?.uri && now?.dir != true)
            if (now != null) {
                check(loadForChange(now).contentEquals(checkNotNull(write.previous)))
                check(now.version == write.previousVersion)
            } else {
                check(write.previous == null && write.previousVersion == null)
            }
            return now
        }

        checkOriginal()
        check(fresh(staging) == null && fresh(original) == null)
        guard()
        val stageRecord = "stage:$key"
        records?.begin(folder.owner, stageRecord)
        val backup = PhoneRenameAttempt()
        val installation = PhoneRenameAttempt()
        var backupRecorded = false
        var retained: Item? = null
        var stage: Item? = null
        var evidence: PhoneStagingFile? = null
        var stageGone = false
        var nameIssue: PhoneNameIssue? = null
        try {
            guard()
            val created =
                checkNotNull(
                    DocumentsContract.createDocument(
                        resolver,
                        parent.uri,
                        "application/octet-stream",
                        staging.substringAfterLast('/'),
                    ),
                )
            val temp = checkNotNull(fresh(staging))
            check(!temp.dir && temp.uri == created && index.values.none { it.uri == created })
            stage = temp
            val proof =
                PhoneStagingFile(created, resolver::openFileDescriptor) {
                    check(fresh(staging)?.uri == created)
                }
            evidence = proof
            proof.write(write.contents, ::guard)
            val ready = verified(staging, created, write.contents)
            // Never truncate a user's document. A provider without rename support
            // fails here with the original still intact.
            val existing = checkOriginal()
            if (existing != null) {
                // Set before the rename. The provider can move the document and then
                // throw, or the Bot can be disconnected during the response.
                retained =
                    move(existing, original, checkNotNull(write.previous), backup) {
                        proof.verify(::guard)
                        records?.begin(folder.owner, key)
                        backupRecorded = true
                        guard()
                        checkNotNull(write.previousVersion)
                    }
            }
            val saved =
                move(ready, write.path, write.contents, installation) {
                    val version = proof.verify(::guard)
                    records?.prepareInstallation(folder.owner, key)
                    guard()
                    version
                }
            stage = null
            stageGone = true
            saved.digest = digest(write.contents)
            index[write.path] = saved
        } catch (failure: Exception) {
            nameIssue = (failure as? FolderProblem)?.nameIssue
            // A revoked session cannot make more reads or install any new data.
            // Only allow local recovery of these two randomly named documents.
            val repair = PhoneTree(resolver, folder, request) { true }
            repair.index.putAll(index)
            if (backupRecorded && write.previous != null) {
                val restoration = PhoneRenameAttempt()
                try {
                    if (backup.dispatched && repair.fresh(write.path) == null) {
                        val old = checkNotNull(repair.fresh(original))
                        val known = retained
                        if (known != null) check(old.uri == known.uri)
                        repair.move(old, write.path, write.previous, restoration) { version ->
                            check(checkNotNull(write.previousVersion).sameFile(version))
                            check(known == null || known.version == version)
                            version
                        }
                    }
                } catch (recovery: Exception) {
                    (recovery as? FolderProblem)?.nameIssue?.let { nameIssue = it }
                    failure.addSuppressed(recovery)
                } finally {
                    val clear =
                        backup.backupResolved(restoration) {
                            runCatching {
                                repair.fresh(original) == null && repair.fresh(write.path) != null
                            }.getOrDefault(false)
                        }
                    records?.finish(key, clear)
                }
            }
            stageGone =
                runCatching {
                    val item = repair.fresh(staging) ?: return@runCatching true
                    val proof = evidence ?: return@runCatching false
                    if (stage?.uri != item.uri || item.dir || !proof.matches(item.uri, item.size, write.contents)) {
                        return@runCatching false
                    }
                    val last = repair.fresh(staging) ?: return@runCatching true
                    if (last.uri != item.uri || last.dir || last.size != item.size || !proof.unchanged()) {
                        return@runCatching false
                    }
                    DocumentsContract.deleteDocument(resolver, item.uri)
                }.getOrDefault(false)
            throw failure
        } finally {
            evidence?.close()
            records?.finishStage(folder.owner, key, stageGone, installation, nameIssue)
        }
        retained?.let {
            val removed = cleanup(it, checkNotNull(write.previous), index.getValue(write.path))
            records?.finish(key, removed)
        }
    }

    private fun Item.child(name: String) = if (path.isBlank()) name else "$path/$name"

    private fun verified(
        path: String,
        uri: Uri,
        bytes: ByteArray,
        renamed: StageVersion? = null,
    ): Item {
        val present = fresh(path)
        if (present == null || present.dir || present.uri != uri || !loadForChange(present).contentEquals(bytes)) {
            if (renamed != null) throw PhoneNameIssue.Unconfirmed.problem()
            error("The source document changed")
        }
        if (renamed != null && !renamed.sameFile(checkNotNull(present.version))) {
            throw PhoneNameIssue.Unconfirmed.problem()
        }
        return present
    }

    private fun move(
        source: Item,
        path: String,
        bytes: ByteArray,
        attempt: PhoneRenameAttempt,
        beforeRename: (StageVersion) -> StageVersion,
    ): Item {
        if (fresh(path) != null) throw PhoneNameIssue.Occupied.problem()
        val checked = verified(source.path, source.uri, bytes)
        guard()
        val expected = beforeRename(checkNotNull(checked.version))
        val moved =
            changeDocument(checked, expected, finalNames = { renameNamesMatch(source, path) }) {
                attempt.dispatch {
                    DocumentsContract.renameDocument(resolver, source.uri, path.substringAfterLast('/'))
                        ?: throw PhoneNameIssue.Unconfirmed.problem()
                }
            }
        return attempt.verify { verified(path, moved, bytes, expected) }
    }

    // Document IDs are opaque. Do not guess a destination URI, or treat an
    // unsupported direct lookup as proof that the destination is vacant.
    private fun renameNamesMatch(
        source: Item,
        destination: String,
    ): Boolean {
        val parentPath = source.path.substringBeforeLast('/', "")

        fun uncertain(): Nothing = throw FolderProblem("无法核对原文件夹中的名称，已停止保存", "Unable to verify the directory names")

        if (destination.substringBeforeLast('/', "") != parentPath) uncertain()
        val parent = index[parentPath] ?: uncertain()
        val parentId = DocumentsContract.getDocumentId(parent.uri)
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
        val names =
            PhoneRenameNames(
                DocumentsContract.getDocumentId(source.uri),
                source.path.substringAfterLast('/'),
                destination.substringAfterLast('/'),
            )
        val cursor = resolver.query(listing, columns, null, null, null) ?: uncertain()
        cursor.use {
            fun incomplete(): Boolean {
                val extras = cursor.extras
                return extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    extras.containsKey(DocumentsContract.EXTRA_ERROR) ||
                    extras.containsKey(DocumentsContract.EXTRA_INFO)
            }

            val id = it.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val name = it.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val count = it.count
            if (id < 0 || name < 0 || count !in 1..8192 || incomplete()) uncertain()
            var seen = 0
            while (it.moveToNext()) {
                if (seen > 0 && seen % 128 == 0) guard()
                if (++seen > count) uncertain()
                names.observe(it.getString(id), it.getString(name))
            }
            if (seen != count || incomplete()) uncertain()
        }
        if (names.occupied) throw PhoneNameIssue.Occupied.problem()
        if (!names.canRename) uncertain()
        return true
    }

    private fun <T> changeDocument(
        item: Item,
        expected: StageVersion,
        destinationMatches: () -> Boolean = { true },
        finalNames: (() -> Boolean)? = null,
        change: () -> T,
    ): T {
        check(expected.sameFile(checkNotNull(item.version)))
        guard()
        return checkNotNull(resolver.openFileDescriptor(item.uri, "r")).use { held ->
            val ready =
                expected.readyToMove(
                    directoryMatches = { fresh(item.path)?.uri == item.uri && destinationMatches() },
                    atPath = { versionAt(item.uri) },
                    held = { phoneFileVersion(held.fileDescriptor) },
                    finalNames = finalNames,
                    guard = ::guard,
                )
            if (!ready) throw FolderProblem("文件已变化，请核对后再保存", "The source or destination changed")
            change()
        }
    }

    private fun cleanup(
        item: Item,
        bytes: ByteArray,
        installed: Item,
    ): Boolean {
        // Only our own scratch document or an unchanged backup, never a newly
        // appearing document at the user's requested path. Leave it if unsure.
        return runCatching {
            val backup = verified(item.path, item.uri, bytes)
            val expected = checkNotNull(item.version)
            val stillInstalled = {
                fresh(installed.path)?.uri == installed.uri && versionAt(installed.uri) == installed.version
            }
            changeDocument(backup, expected, stillInstalled) {
                DocumentsContract.deleteDocument(resolver, item.uri)
            }
        }.getOrDefault(false)
    }

    private companion object {
        val saveLock = Any()
    }

    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}

internal class PhoneWrite(
    val path: String,
    val contents: ByteArray,
    val previous: ByteArray?,
    val previousVersion: StageVersion?,
)
