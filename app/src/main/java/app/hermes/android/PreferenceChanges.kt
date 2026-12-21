package app.hermes.android

import android.content.SharedPreferences

internal fun SharedPreferences.commitOrRestore(fields: Map<String, Any?>): Boolean =
    synchronized(this) {
        val changes = PreferenceChanges()
        changes.stage(this, fields)
        changes.save()
    }

/** Commit each file once. SharedPreferences can change in-memory values even when commit reports failure. */
internal class PreferenceChanges {
    private val changes = linkedMapOf<SharedPreferences, MutableMap<String, Any?>>()
    private val published = mutableListOf<() -> Unit>()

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

    fun save(): Boolean {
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
        published.forEach { it() }
        return true
    }
}
