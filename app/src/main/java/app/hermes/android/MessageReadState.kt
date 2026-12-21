package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/** This account's local markers never acknowledge an approval or manufacture a server event. */
internal class MessageReadState(
    private val prefs: SharedPreferences,
    val owner: String,
) {
    private val prefix = botPreferencePrefix(owner) + "conversation."
    private var read by mutableStateOf(prefs.getStringSet(prefix + "read", null).orEmpty().toSet())
    private var marked by mutableStateOf(prefs.getStringSet(prefix + "marked", null).orEmpty().toSet())

    fun hasRead(key: String): Boolean = key in read

    fun read(keys: Collection<String>) {
        val new = keys.filterNot(read::contains)
        if (new.isEmpty()) return
        read = (read.toList() + new).takeLast(2048).toSet()
        prefs.edit { putStringSet(prefix + "read", read) }
    }

    fun marked(key: String): Boolean = key in marked

    fun clearMarks(keys: Set<String>) {
        if (keys.none(marked::contains)) return
        marked = marked - keys
        prefs.edit { putStringSet(prefix + "marked", marked) }
    }

    fun mark(
        key: String,
        value: Boolean,
    ) {
        if (value == marked(key)) return
        marked = if (value) marked + key else marked - key
        prefs.edit { putStringSet(prefix + "marked", marked) }
    }
}
