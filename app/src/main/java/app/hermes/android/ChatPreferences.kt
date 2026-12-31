package app.hermes.android

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One gate per account file, including editors created before a move. Android writes the entire
 * preferences map, so even an unrelated edit must not flush an unconfirmed draft promotion.
 * Never use the framework preferences object as the monitor for disk I/O.
 */
internal class ChatPreferences private constructor(
    private val storage: SharedPreferences,
) : SharedPreferences by storage {
    private val writer = ReentrantLock()
    private var moving: Attempt? = null

    private class Receipt(
        val encoded: String,
        val ownerProfile: String?,
        val grant: () -> Unit,
    )

    private val pending = WeakHashMap<FileEditor, MutableMap<String, Receipt>>()

    // Building a checkpoint is not evidence of persistence. An editor can be dropped, reused or
    // superseded by a different commit before its caller finally submits it.
    fun grantAfterCommit(
        editor: SharedPreferences.Editor,
        key: String,
        encoded: String,
        ownerProfile: String?,
        grant: () -> Unit,
    ): Boolean =
        writing {
            if (editor !is FileEditor || editor.owner !== this) return@writing false
            pending.getOrPut(editor) { mutableMapOf() }[key] = Receipt(encoded, ownerProfile, grant)
            true
        }

    fun stagedString(
        editor: SharedPreferences.Editor,
        key: String,
    ): String? = writer.withLock { if (editor is FileEditor && editor.owner === this) editor.stagedString(key) else null }

    fun ownsDraftEditor(editor: SharedPreferences.Editor): Boolean =
        writer.isHeldByCurrentThread && editor is FileEditor && editor.owner === this

    fun stagedDraftBackups(editor: SharedPreferences.Editor): Map<String, *> {
        check(ownsDraftEditor(editor))
        return (editor as FileEditor).draftBackups()
    }

    fun cancelPendingGrants(allowed: Set<String>) {
        writing {
            for (receipts in pending.values) {
                receipts.values.removeAll { it.ownerProfile == null || it.ownerProfile !in allowed }
            }
        }
    }

    fun cancelGrant(key: String) {
        writing { forget(listOf(key)) }
    }

    private fun forget(
        keys: Collection<String?>,
        except: FileEditor? = null,
        clear: Boolean = false,
    ) {
        for ((editor, receipts) in pending) {
            if (editor === except) continue
            if (clear) receipts.clear() else receipts.keys.removeAll(keys)
        }
    }

    private val observers =
        WeakHashMap<SharedPreferences.OnSharedPreferenceChangeListener, SharedPreferences.OnSharedPreferenceChangeListener>()

    private class Batch {
        val thread = Thread.currentThread()
        val changes = linkedSetOf<Notice>()
    }

    private data class Notice(
        val owner: ChatPreferences,
        val listener: SharedPreferences.OnSharedPreferenceChangeListener,
        val key: String?,
        val mainThread: Boolean,
    ) {
        fun send() {
            if (mainThread) {
                // Android posted the original event to main during a worker commit.
                Handler(Looper.getMainLooper()).post { deliver() }
            } else {
                deliver()
            }
        }

        private fun deliver() {
            if (synchronized(owner.observers) { listener in owner.observers }) {
                listener.onSharedPreferenceChanged(owner, key)
            }
        }
    }

    // Guarded by observers. One batch spans even nested writes to two account files.
    private var batch: Batch? = null

    private fun changed(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
        key: String?,
    ) {
        synchronized(observers) {
            val open = batch
            if (open != null) {
                synchronized(open) { open.changes.add(Notice(this, listener, key, open.thread !== Thread.currentThread())) }
                return
            }
        }
        Notice(this, listener, key, false).send()
    }

    // The framework and our registry both use weak references. Keep the bridge alive while
    // callers hold their listeners, even if they retrieve the file through a temporary handle.
    private fun retainIfNeeded() {
        synchronized(observers) {
            synchronized(handles) {
                if (observers.isNotEmpty() || visible.fields.isNotEmpty()) pinned.add(this) else pinned.remove(this)
            }
        }
    }

    private class Snapshot(
        val fields: Map<String, String?>,
    )

    @Volatile private var visible = Snapshot(emptyMap())

    fun <T> writing(block: () -> T): T {
        if (writer.isHeldByCurrentThread) return block()
        val parent = notifications.get()
        val events = parent ?: Batch().also(notifications::set)
        writer.lock()
        synchronized(observers) { batch = events }
        var primary: Throwable? = null
        try {
            return block()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            synchronized(observers) {
                batch = null
                writer.unlock()
            }
            if (parent == null) {
                notifications.remove()
                var error = primary
                for (change in events.changes) {
                    try {
                        change.send()
                    } catch (failure: Throwable) {
                        if (error == null) {
                            error = failure
                        } else if (error !== failure) {
                            error.addSuppressed(failure)
                        }
                    }
                }
                if (primary == null && error != null) throw error
            }
        }
    }

    val movingDraft: Boolean get() = writer.withLock { moving != null }

    private class Attempt(
        val before: Map<String, String?>,
    ) {
        var tentative = true
        var changed = false
    }

    // Reads on other threads see the old fields while disk I/O is in flight. The writer can
    // observe a more recent edit after a synchronous nested save. Retry if the view changed.
    private inline fun <T> read(block: (Map<String, String?>) -> T): T {
        while (true) {
            val snapshot = visible
            val prior = if (writer.isHeldByCurrentThread && moving?.tentative == false) emptyMap() else snapshot.fields
            val result = block(prior)
            if (snapshot === visible) return result
        }
    }

    private fun quarantineCorruptKey(key: String?) {
        if (key != null) {
            storage.edit().remove(key).apply()
        }
    }

    /**
     * Reads a string directly from backing storage without deleting on [ClassCastException].
     * Used for fail-closed fences and pre-checks before [readSavedSessionIndex] inspects the key.
     */
    internal fun peekRawStringNoQuarantine(
        key: String?,
        onTypeMismatch: () -> Unit = {},
    ): String? =
        read { prior ->
            if (key in prior) {
                prior[key]
            } else {
                try {
                    storage.getString(key, null)
                } catch (_: ClassCastException) {
                    onTypeMismatch()
                    null
                }
            }
        }

    /**
     * Reads a string set directly from backing storage without deleting on [ClassCastException].
     * Returns null on type mismatch so access-revocation fences remain fail-closed even if wrapped.
     */
    internal fun peekRawStringSetOrFailClosed(key: String?): Set<String>? =
        try {
            storage.getStringSet(key, emptySet()).orEmpty()
        } catch (_: ClassCastException) {
            null
        }

    internal fun peekRawStringOrQuarantine(
        key: String?,
        onTypeMismatch: () -> Unit,
    ): String? =
        read { prior ->
            if (key in prior) {
                prior[key]
            } else {
                try {
                    storage.getString(key, null)
                } catch (_: ClassCastException) {
                    quarantineCorruptKey(key)
                    onTypeMismatch()
                    null
                }
            }
        }

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? =
        read { prior ->
            if (key in prior) prior[key] ?: defValue else storage.readStringOrQuarantine(key, defValue)
        }

    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = storage.readStringSetOrQuarantine(key, defValues)

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = storage.readIntOrQuarantine(key, defValue)

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = storage.readLongOrQuarantine(key, defValue)

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = storage.readFloatOrQuarantine(key, defValue)

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = storage.readBooleanOrQuarantine(key, defValue)

    override fun contains(key: String?): Boolean =
        read { prior ->
            if (key in prior) prior[key] != null else storage.contains(key)
        }

    override fun getAll(): MutableMap<String, *> =
        read { prior ->
            if (prior.isEmpty()) return@read storage.all
            val snapshot = LinkedHashMap<String, Any?>(storage.all)
            for ((key, value) in prior) {
                if (value == null) snapshot.remove(key) else snapshot[key] = value
            }
            snapshot
        }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener == null) return
        synchronized(observers) {
            if (listener in observers) return
            val target = WeakReference(listener)
            val bridge =
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    val callback = target.get()
                    if (callback == null) retainIfNeeded() else changed(callback, key)
                }
            storage.registerOnSharedPreferenceChangeListener(bridge)
            observers[listener] = bridge
            retainIfNeeded()
        }
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener == null) return
        synchronized(observers) {
            observers.remove(listener)?.let(storage::unregisterOnSharedPreferenceChangeListener)
            retainIfNeeded()
        }
    }

    override fun edit(): SharedPreferences.Editor = FileEditor(storage.edit())

    private inner class FileEditor(
        private val delegate: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by delegate {
        val owner get() = this@ChatPreferences
        private val keys = mutableSetOf<String?>()
        private var cleared = false
        private val ownerChanges = mutableMapOf<String, String?>()

        fun stagedString(key: String): String? =
            when {
                key in keys -> ownerChanges[key]
                cleared -> null
                key == KEY_DRAFT -> peekRawStringNoQuarantine(key)
                else -> getString(key, null)
            }

        fun draftBackups(): Map<String, *> {
            val originals = mutableMapOf<String, Any?>()
            if (!cleared) originals.putAll(all.filterKeys { it.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX) })
            for (key in keys) {
                if (key == null || !key.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX)) continue
                val value = ownerChanges[key]
                if (value == null) originals.remove(key) else originals[key] = value
            }
            return originals
        }

        private fun trackOwner(key: String): Boolean =
            key == KEY_DRAFT || key == "mo_composer_initial_bot" || key.startsWith(KEY_DRAFT_CORRUPT_BACKUP_PREFIX)

        private inline fun record(
            key: String?,
            update: () -> Unit,
        ): SharedPreferences.Editor =
            apply {
                writer.withLock {
                    // A second edit supersedes the staged grant even when the bytes match again.
                    if (key != null) pending[this]?.remove(key)
                    if (key != null && trackOwner(key)) ownerChanges.remove(key)
                    keys.add(key)
                    update()
                }
            }

        override fun putString(
            key: String?,
            value: String?,
        ) = record(key) {
            if (key != null && trackOwner(key)) ownerChanges[key] = value
            if (value == null) delegate.remove(key) else delegate.putString(key, value)
        }

        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ) = record(key) { delegate.putStringSet(key, values) }

        override fun putInt(
            key: String?,
            value: Int,
        ) = record(key) { delegate.putInt(key, value) }

        override fun putLong(
            key: String?,
            value: Long,
        ) = record(key) { delegate.putLong(key, value) }

        override fun putFloat(
            key: String?,
            value: Float,
        ) = record(key) { delegate.putFloat(key, value) }

        override fun putBoolean(
            key: String?,
            value: Boolean,
        ) = record(key) { delegate.putBoolean(key, value) }

        override fun remove(key: String?) = record(key) { delegate.remove(key) }

        override fun clear(): SharedPreferences.Editor =
            apply {
                writer.withLock {
                    pending.remove(this)
                    cleared = true
                    delegate.clear()
                }
            }

        private fun prepare(): Boolean {
            forget(keys, except = this, clear = cleared)
            val attempt = moving
            if (attempt != null) {
                if (cleared || keys.any { it in attempt.before }) attempt.changed = true
                if (attempt.tentative && !cleared) {
                    // A synchronous nested commit cannot be postponed. Put the old values in
                    // that same editor except where the newer edit explicitly owns a field.
                    for ((key, value) in attempt.before) {
                        if (key !in keys) delegate.setText(key, value)
                    }
                }
                attempt.tentative = false
            }
            // If even compensation threw before updating RAM, include those fields in the
            // next real write. A field explicitly edited since the failure wins.
            val repairing = attempt == null && visible.fields.isNotEmpty()
            if (repairing && !cleared) {
                for ((key, value) in visible.fields) {
                    if (key !in keys) delegate.setText(key, value)
                }
            }
            keys.clear()
            ownerChanges.clear()
            cleared = false
            return repairing
        }

        private inline fun write(submit: () -> Boolean): Boolean {
            val attempt = moving
            val prior = if (attempt?.tentative == true) storage.all else null
            val previouslyChanged = attempt?.changed == true
            var accepted = false
            try {
                val repairing = prepare()
                accepted = submit()
                if (accepted && repairing) clearRecovery()
                return accepted
            } finally {
                // A nested editor may throw before it actually applies the old fields. Planning
                // that edit is not compensation. Preserve genuinely newer writes if it did apply.
                if (!accepted && prior != null && attempt != null) {
                    val after = runCatching { storage.all }.getOrNull()
                    if (after == null || attempt.before.keys.all { prior[it] == after[it] }) {
                        attempt.tentative = true
                        attempt.changed = previouslyChanged
                    }
                }
            }
        }

        override fun commit(): Boolean =
            writing {
                try {
                    if (!write { delegate.commit() }) return@writing false
                    for ((key, receipt) in pending.remove(this).orEmpty()) {
                        if (storage.all[key] == receipt.encoded) receipt.grant()
                    }
                    true
                } finally {
                    pending.remove(this)
                }
            }

        override fun apply() {
            writing {
                pending.remove(this)
                write {
                    delegate.apply()
                    true
                }
            }
        }
    }

    private fun SharedPreferences.Editor.setText(
        key: String,
        value: String?,
    ) {
        if (value == null) remove(key) else putString(key, value)
    }

    private fun clearRecovery() {
        visible = Snapshot(emptyMap())
        retainIfNeeded()
    }

    private fun persist(values: Map<String, String?>): Boolean {
        val editor = storage.edit()
        for ((key, value) in values) editor.setText(key, value)
        return editor.commit()
    }

    /**
     * All slot moves use the same compensation. The normal path performs one synchronous
     * commit. A retry is reserved for a nested raw writer or an unacknowledged restoration.
     */
    fun publish(
        changes: Map<String, String?>,
        onConfirmed: () -> Unit,
    ): Boolean =
        writing {
            if (moving != null) return@writing false
            // A previous double failure may have left an unacknowledged map in memory.
            // Repair unrelated fields together with the next explicit move in one commit.
            val update = if (visible.fields.isEmpty()) changes else visible.fields + changes
            val old = all
            val before = linkedMapOf<String, String?>()
            for (key in update.keys) {
                val value = old[key]
                if (value != null && value !is String) return@writing false
                before[key] = value as String?
            }
            val attempt = Attempt(before)
            forget(update.keys)
            moving = attempt
            visible = Snapshot(attempt.before)
            var confirmed = false
            var primary: Throwable? = null
            try {
                repeat(2) {
                    attempt.tentative = true
                    if (!persist(update) || attempt.changed) return@writing false
                    if (attempt.tentative) {
                        confirmed = true
                        attempt.tentative = false
                        onConfirmed()
                        return@writing true
                    }
                }
                false
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                var compensated = confirmed || !attempt.tentative
                var firstFailure: Throwable? = null
                try {
                    attempt.tentative = false
                    repeat(2) {
                        if (!compensated && !attempt.changed) {
                            try {
                                compensated = persist(attempt.before)
                            } catch (failure: Throwable) {
                                if (firstFailure == null) firstFailure = failure
                                if (primary != null && primary !== failure) primary.addSuppressed(failure)
                            }
                        }
                    }
                } finally {
                    forget(update.keys)
                    moving = null
                    if (compensated || attempt.changed) {
                        clearRecovery()
                    } else {
                        // Keep the last confirmed view until a later editor can repair the file.
                        retainIfNeeded()
                    }
                }
                if (primary == null && firstFailure != null && !compensated) throw requireNotNull(firstFailure)
            }
        }

    companion object {
        private val handles = mutableListOf<WeakReference<ChatPreferences>>()
        private val pinned = mutableSetOf<ChatPreferences>()
        private val notifications = ThreadLocal<Batch>()

        fun of(storage: SharedPreferences): ChatPreferences {
            if (storage is ChatPreferences) return storage
            return synchronized(handles) {
                handles.removeAll { it.get() == null }
                handles.firstNotNullOfOrNull { it.get()?.takeIf { owner -> owner.storage === storage } }
                    ?: ChatPreferences(storage).also { handles.add(WeakReference(it)) }
            }
        }
    }
}

/**
 * Reads a typed preference entry; on [ClassCastException] (wrong persisted value type),
 * removes only that single corrupted key and returns [defValue].
 * Never swallows other exceptions and never clears sibling entries.
 */
internal fun SharedPreferences.readStringOrQuarantine(
    key: String?,
    defValue: String?,
): String? =
    try {
        getString(key, defValue)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValue
    }

internal fun SharedPreferences.readStringSetOrQuarantine(
    key: String?,
    defValues: MutableSet<String>?,
): MutableSet<String>? =
    try {
        getStringSet(key, defValues)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValues
    }

internal fun SharedPreferences.readIntOrQuarantine(
    key: String?,
    defValue: Int,
): Int =
    try {
        getInt(key, defValue)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValue
    }

internal fun SharedPreferences.readLongOrQuarantine(
    key: String?,
    defValue: Long,
): Long =
    try {
        getLong(key, defValue)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValue
    }

internal fun SharedPreferences.readFloatOrQuarantine(
    key: String?,
    defValue: Float,
): Float =
    try {
        getFloat(key, defValue)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValue
    }

internal fun SharedPreferences.readBooleanOrQuarantine(
    key: String?,
    defValue: Boolean,
): Boolean =
    try {
        getBoolean(key, defValue)
    } catch (_: ClassCastException) {
        if (key != null) edit().remove(key).apply()
        defValue
    }
