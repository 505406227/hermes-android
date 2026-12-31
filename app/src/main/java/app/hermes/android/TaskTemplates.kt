package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** A new-chat draft is a specific slot. A missing, rebound or group-owned slot must not
 * silently become the presently visible conversation. */
internal data class PrivateDraftRecipient(
    val owner: TaskOwner,
    val binding: HostedGroups.AttachmentScope,
    val editor: SessionState?,
    val revision: Long? = editor?.accessRevision,
)

internal class TemplateRouting(
    val source: (TaskTemplate) -> DeliveryPermission?,
    val recipient: (String) -> PrivateDraftRecipient?,
    val place: (PrivateDraftRecipient, String, List<ComposerAttachment>) -> Boolean,
)

internal fun SessionState.addPreparedDraft(
    text: String,
    files: List<ComposerAttachment>,
    remainingImages: Int,
    allowGroup: Boolean = false,
): Boolean {
    if (text.isBlank() ||
        stale ||
        previewUnavailable ||
        directoryViewOnly ||
        placeholderSid ||
        hostedRoomKey != null &&
        !allowGroup ||
        replacement.writing ||
        workflow.writing ||
        sideImageDispatch != null ||
        queue.steering?.keptDraft == true ||
        rewrite != null ||
        files.count { it.isImage } > remainingImages.coerceAtLeast(0)
    ) {
        return false
    }
    val merged = draftAttachments + files
    if (merged.map { it.id }.distinct().size != merged.size || !fitsComposerAttachments(merged)) return false
    return saveComposer(queue, if (input.isEmpty()) text else "$input\n\n$text", merged, editingAttachments = files.isNotEmpty())
}

private val taskTemplateField = Regex("""\{\{(?:材料|重点)\}\}""")

internal data class TaskTemplate(
    val id: String,
    val name: String,
    val body: String,
    val profile: String?,
    val room: String?,
    val session: String? = null,
    val ownerRetired: Boolean = false,
) {
    val hasSource: Boolean get() = room != null || session != null
    val sourceUnavailable: Boolean get() = hasSource && (ownerRetired || profile.isNullOrBlank())

    override fun toString() = "TaskTemplate(redacted)"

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
    private val evidence: DeliveryEvidence? = null,
) {
    constructor(context: Context, accountKey: String) : this(
        context.accountPreferences("templates", accountKey),
        DeliveryEvidence(context, accountKey, "template-owners"),
    )

    // Sealing the index also protects a pre-upgrade XML snapshot if the subsequent edit
    // fails. A newly created template is individually checked even before the first refresh.
    private fun sealedIndex() = evidence?.matches("index", "v1") == true

    private fun decode(
        id: String,
        raw: Any?,
        checked: Boolean,
    ): TaskTemplate? =
        runCatching {
            val data = JSONObject(raw as String)
            val retired =
                data.optBoolean("ownerRetired", false) ||
                    data.opt("profile") is String &&
                    (checked || data.optBoolean("verified")) &&
                    evidence?.matches("row:$id", raw) != true
            val room = data.opt("room") as? String
            val session = data.opt("session") as? String
            val profile = data.opt("profile") as? String
            TaskTemplate(
                id,
                data.getString("name"),
                data.getString("body"),
                profile.takeUnless { retired && room == null && session == null },
                room,
                session,
                retired,
            )
        }.getOrNull()

    private fun readRows(
        checked: Boolean = sealedIndex(),
        snapshot: Map<String, *> = prefs.all,
    ) = snapshot.mapNotNull { (id, raw) -> decode(id, raw, checked) }.sortedBy { it.name }

    // A failed local write cannot restore an old binding in this open account.
    private val pending = mutableSetOf<String>()
    var entries by mutableStateOf(readRows().filterNot { it.sourceUnavailable })
        private set

    private fun publish(rows: List<TaskTemplate>) {
        val old = entries.associateBy { it.id }
        entries = rows.filterNot { it.sourceUnavailable }.map { row -> old[row.id]?.takeIf { it == row } ?: row }
    }

    fun current(template: TaskTemplate) =
        synchronized(prefs) {
            entries.any { it === template } && decode(template.id, prefs.getString(template.id, null), sealedIndex()) == template
        }

    fun save(template: TaskTemplate): Boolean =
        synchronized(prefs) {
            if (template.ownerRetired || template.sourceUnavailable || prefs.contains(template.id)) return false
            val data =
                JSONObject()
                    .put("name", template.name)
                    .put("body", template.body)
                    .put("profile", template.profile)
                    .put("room", template.room)
                    .put("session", template.session)
            val bound = evidence != null && template.profile != null
            if (bound) data.put("verified", true)
            val payload = data.toString()
            if (bound && evidence?.grant("row:${template.id}", payload) != true) return false
            if (!prefs.commitOrRestore(mapOf(template.id to payload))) {
                if (bound) evidence?.revoke("row:${template.id}")
                return false
            }
            entries = (entries + template).sortedBy { it.name }
            true
        }

    /** Only a verified removal or denial comes here. Never detach on cache miss, timeout or logout. */
    fun retainProfiles(allowed: Set<String>) = retire { it.profile != null && it.profile !in allowed }

    fun retireProfile(profile: String) = retire { it.profile == profile }

    fun retireRoom(
        profile: String,
        key: String,
    ) = retire { it.profile == profile && it.room == key }

    // The same account file is also narrowed by background directory checks. Never restore an
    // older in-memory snapshot over that revocation, even if the same Bot name is listed again.
    private fun retire(matches: (TaskTemplate) -> Boolean) =
        synchronized(prefs) {
            val writes = mutableMapOf<String, String>()
            val checked = sealedIndex()
            var canSeal = !checked && evidence != null
            val snapshot = prefs.all
            val rows =
                readRows(checked, snapshot).map { row ->
                    val raw = snapshot[row.id] as String
                    if (row.id !in pending && (row.ownerRetired || !matches(row))) {
                        if (canSeal && row.profile != null && !row.ownerRetired) {
                            canSeal = evidence?.grant("row:${row.id}", raw) == true
                        }
                        return@map row
                    }
                    evidence?.revoke("row:${row.id}")
                    val data = JSONObject(raw).put("ownerRetired", true)
                    // A private template is still personal text. A session or group template may
                    // never become an account-wide template, even on a subsequent grant.
                    if (!row.hasSource) data.remove("profile")
                    writes[row.id] = data.toString()
                    row.copy(profile = row.profile.takeIf { row.hasSource }, ownerRetired = true)
                }
            if (canSeal && rows.isNotEmpty()) evidence?.grant("index", "v1")
            if (writes.isNotEmpty()) {
                val saved = prefs.commitRevocation { writes.forEach { (id, data) -> putString(id, data) } }
                if (saved) pending.removeAll(writes.keys) else pending.addAll(writes.keys)
            }
            publish(rows)
        }

    fun forget(storedId: String): Unit =
        synchronized(prefs) {
            val removed =
                readRows().filter {
                    val sid = it.session ?: return@filter false
                    when {
                        sid.sessionProfile() != null -> sid == storedId
                        it.profile != null -> profileSessionKey(it.profile, sid) == storedId
                        else -> sid == storedId
                    }
                }
            if (removed.isNotEmpty()) {
                val ids = removed.mapTo(mutableSetOf()) { it.id }
                retire { it.id in ids }
                prefs.commitRevocation { ids.forEach { remove(it) } }
                entries = entries.filterNot { it.id in ids }
            }
        }
}
