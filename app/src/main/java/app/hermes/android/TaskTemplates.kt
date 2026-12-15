package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import org.json.JSONObject

private val taskTemplateField = Regex("""\{\{(?:材料|重点)\}\}""")

internal data class TaskTemplate(
    val id: String,
    val name: String,
    val body: String,
    val profile: String?,
    val room: String?,
    val session: String? = null,
) {
    fun draft(
        material: String,
        focus: String,
        filenames: List<String>,
    ): String {
        val materials = (listOf(material.trim()) + filenames).filter(String::isNotBlank).joinToString("\n")
        val fields = mapOf("{{材料}}" to materials, "{{重点}}" to focus.trim())
        return buildList {
            add(taskTemplateField.replace(body) { fields.getValue(it.value) }.trim())
            if ("{{材料}}" !in body && materials.isNotBlank()) add("本次材料\n$materials")
            if ("{{重点}}" !in body && focus.isNotBlank()) add("本次重点\n${focus.trim()}")
        }.filter(String::isNotBlank).joinToString("\n\n")
    }
}

internal class TaskTemplateStore(
    private val prefs: SharedPreferences,
) {
    var entries by mutableStateOf(
        prefs.all
            .mapNotNull { (id, raw) ->
                runCatching {
                    val data = JSONObject(raw as String)
                    TaskTemplate(
                        id,
                        data.getString("name"),
                        data.getString("body"),
                        data.opt("profile") as? String,
                        data.opt("room") as? String,
                        data.opt("session") as? String,
                    )
                }.getOrNull()
            }.sortedBy { it.name },
    )
        private set

    fun save(template: TaskTemplate): Boolean {
        val data =
            JSONObject()
                .put(
                    "name",
                    template.name,
                ).put("body", template.body)
                .put("profile", template.profile)
                .put("room", template.room)
                .put("session", template.session)
        if (!prefs.edit().putString(template.id, data.toString()).commit()) return false
        entries = (entries.filterNot { it.id == template.id } + template).sortedBy { it.name }
        return true
    }

    fun forget(storedId: String) {
        val removed = entries.filter { it.session == storedId }
        if (removed.isEmpty()) return
        prefs.edit { removed.forEach { remove(it.id) } }
        entries = entries - removed.toSet()
    }
}
