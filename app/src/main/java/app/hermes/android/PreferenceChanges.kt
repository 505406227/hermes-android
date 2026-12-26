package app.hermes.android

import android.content.SharedPreferences

private val preferenceTransferLock = Any()

/** Chat files already have a per-file writer. Keep the existing monitor for unrelated stores. */
internal fun <T> SharedPreferences.withPreferenceWriter(block: () -> T): T =
    if (this is ChatPreferences) writing(block) else synchronized(this, block)

internal fun SharedPreferences.commitOrRestore(fields: Map<String, Any?>): Boolean =
    withPreferenceWriter {
        val changes = PreferenceChanges()
        changes.stage(this, fields)
        changes.save()
    }

/** Commit each file once. SharedPreferences can change in-memory values even when commit reports failure. */
internal class PreferenceChanges {
    private val changes = linkedMapOf<SharedPreferences, MutableMap<String, Any?>>()
    private val published = mutableListOf<() -> Unit>()
    private val observed = mutableSetOf<SharedPreferences>()

    /** Include read-only parts of the reviewed snapshot in the same ordered lock set. */
    fun observe(prefs: SharedPreferences) {
        observed.add(prefs)
    }

    fun stage(
        prefs: SharedPreferences,
        fields: Map<String, Any?>,
        onSuccess: () -> Unit = {},
    ) {
        changes.getOrPut(prefs) { linkedMapOf() }.putAll(fields)
        published += onSuccess
    }

    private fun write(
        prefs: SharedPreferences,
        fields: Map<String, Any?>,
    ): Boolean {
        val editor = prefs.edit()
        fields.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                else -> error("不支持的设置类型")
            }
        }
        return editor.commit()
    }

    /** Lock all involved preference files in deterministic order before checking [current] and committing. */
    fun saveIfCurrent(
        storage: SharedPreferences,
        current: () -> Boolean,
    ): Boolean {
        val action = saveIfCurrentDeferred(storage, current) ?: return false
        action()
        return true
    }

    fun saveIfCurrentDeferred(
        storage: SharedPreferences,
        current: () -> Boolean,
    ): (() -> Unit)? {
        val files = (changes.keys + observed + storage).sortedBy(System::identityHashCode)

        fun lockAndRun(index: Int): (() -> Unit)? =
            if (index >= files.size) {
                if (current() && writeAll()) {
                    { published.forEach { it() } }
                } else {
                    null
                }
            } else {
                files[index].withPreferenceWriter { lockAndRun(index + 1) }
            }
        return if (files.size > 1) {
            synchronized(preferenceTransferLock) { lockAndRun(0) }
        } else {
            lockAndRun(0)
        }
    }

    fun save(): Boolean {
        if (!writeAll()) return false
        published.forEach { it() }
        return true
    }

    private fun writeAll(): Boolean {
        val rollback = mutableListOf<() -> Unit>()
        try {
            for ((file, fields) in changes) {
                val all = file.all
                val previous = fields.keys.associateWith { all[it] }
                require(previous.values.all { it == null || it is String || it is Int || it is Long || it is Boolean })
                rollback.add { write(file, previous) }
                check(write(file, fields))
            }
        } catch (_: Exception) {
            rollback.asReversed().forEach { runCatching { it() } }
            return false
        }
        return true
    }
}
