package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException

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
        val target = changes.getOrPut(prefs) { linkedMapOf() }
        fields.forEach { (key, value) ->
            target[key] = if (value is Set<*>) copyStringSet(value) ?: value else value
        }
        published += onSuccess
    }

    private fun copyStringSet(value: Set<*>): MutableSet<String>? {
        val copy = LinkedHashSet<String>(value.size)
        for (item in value) {
            if (item !is String) return null
            copy.add(item)
        }
        return copy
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
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    val copy = copyStringSet(value) ?: error("不支持的设置类型")
                    editor.putStringSet(key, copy)
                }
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

    /**
     * Roll back supported prior values identically on failure. Unrepresentable corrupted prior values
     * (including sets with non-String elements) are omitted so healing overwrites are not blocked or re-corrupted.
     */
    private fun writeAll(): Boolean {
        val rollback = mutableListOf<() -> Unit>()
        try {
            for ((file, fields) in changes) {
                val all = file.all
                val previous = linkedMapOf<String, Any?>()
                for (key in fields.keys) {
                    val prior = all[key]
                    when (prior) {
                        null, is Boolean, is Int, is Long, is Float, is String -> previous[key] = prior
                        is Set<*> -> copyStringSet(prior)?.let { previous[key] = it }
                        else -> Unit
                    }
                }
                if (previous.isNotEmpty()) rollback.add { write(file, previous) }
                check(write(file, fields))
            }
        } catch (failure: Throwable) {
            // A failed editor can publish to RAM before throwing. Restore every file, even if a later
            // rollback is interrupted, then propagate cancellation or a fatal failure to the caller.
            var abort = failure.takeUnless { it is Exception && it !is CancellationException }
            for (restore in rollback.asReversed()) {
                try {
                    restore()
                } catch (problem: Throwable) {
                    if (problem is Exception && problem !is CancellationException) continue
                    val prior = abort
                    when {
                        prior == null -> abort = problem
                        prior is CancellationException && problem !is CancellationException -> {
                            problem.addSuppressed(prior)
                            abort = problem
                        }
                        prior !== problem -> prior.addSuppressed(problem)
                    }
                }
            }
            if (abort != null) throw abort
            return false
        }
        return true
    }
}
