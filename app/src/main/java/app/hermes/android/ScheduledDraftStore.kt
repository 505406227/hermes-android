package app.hermes.android

import android.content.SharedPreferences
import androidx.core.content.edit
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

internal data class ScheduledDraft(
    val target: String?,
    val title: String,
    val prompt: String,
    val kind: CronScheduleKind,
    val date: LocalDate,
    val time: LocalTime,
    val weekdays: Set<Int> = setOf(1),
    val day: Int = 1,
    val interval: Int = 30,
    val unit: CronIntervalUnit = CronIntervalUnit.MINUTES,
    val timezone: String? = null,
    val phoneZone: String? = null,
    val repeat: String = "",
    val catchUp: Boolean = false,
    val grace: Int = 60,
    val deliver: String? = null,
    val model: String? = null,
    val provider: String? = null,
    val reasoningEffort: String? = null,
    val pausedInstall: String? = null,
    val rawScheduleExpr: String? = null,
) {
    override fun toString() = "ScheduledDraft(redacted)"
}

// Production supplies a separate preferences file for each authenticated server account.
internal class ScheduledDraftStore(
    private val prefs: SharedPreferences? = null,
) {
    private val memory = mutableMapOf<String, String>()
    private val lock = prefs ?: memory

    fun open(
        profile: String,
        overview: Boolean,
        initialPrompt: String?,
    ): Slot {
        val seed = initialPrompt?.encodeUtf8()?.sha256()?.hex() ?: "blank"
        val key = "draft:$profile:$overview:$seed"
        return synchronized(lock) { Slot(this, key, read(key), profile.takeUnless { overview }) }
    }

    private fun read(key: String): String? = prefs?.getString(key, null) ?: memory[key]

    // Compose can reference a missing stability field when an inner class crosses files after incremental builds.
    internal class Slot internal constructor(
        private val store: ScheduledDraftStore,
        private val key: String,
        private var raw: String?,
        private val fixedTarget: String?,
    ) {
        private var entry = raw?.let { runCatching { store.readEntry(it) }.getOrNull() }
        private var closed = false
        val invalid get() = raw != null && entry == null
        val draft get() = entry?.draft
        val submitted get() = entry?.submitted == true
        val savedId get() = entry?.savedId
        val partialSave get() = entry?.partialSave == true
        val installation get() = entry?.install ?: draft?.pausedInstall
        val request get() = entry?.request()
        private val localId = UUID.randomUUID()
        val draftId get() = entry?.draftId ?: localId

        fun stillPending(id: UUID): Boolean =
            synchronized(store.lock) {
                !closed && submitted && draftId == id && store.read(key) == raw
            }

        fun edit(form: ScheduledDraft): Boolean =
            !invalid &&
                !submitted &&
                (fixedTarget == null || form.target == fixedTarget) &&
                (form.pausedInstall == null || validCronInstall.matches(form.pausedInstall)) &&
                update(Entry(form, draftId), durable = false)

        // Commit before POST. A cancelled coroutine cannot make the same draft editable again.
        fun reserve(
            owner: String,
            pausedTarget: PausedCronTarget? = null,
            payload: JSONObject? = null,
            install: String? = pausedTarget?.installId,
        ): Boolean =
            synchronized(store.lock) {
                val form = draft ?: return@synchronized false
                if (submitted || owner != form.target || install != null && !validCronInstall.matches(install)) return@synchronized false
                if (form.pausedInstall != pausedTarget?.installId ||
                    pausedTarget != null &&
                    (pausedTarget.profile != owner || pausedTarget.draftId != draftId || pausedTarget.installId != install)
                ) {
                    return@synchronized false
                }
                val fields = payload ?: runCatching { form.creationFields() }.getOrNull() ?: return@synchronized false
                val effective = runCatching { ScheduledCreation.from(fields) }.getOrNull() ?: return@synchronized false
                if (effective != request || pendingMatch(effective, install) != null) return@synchronized false
                update(Entry(form, draftId, submitted = true, install = install, fields = fields.toString()))
            }

        // "All Bots", a single Bot and a seeded editor have separate drafts. They can still
        // submit the same job, so a pending receipt must outlive the surface that created it.
        fun pendingMatch(
            effective: ScheduledCreation? = request,
            install: String? = installation,
        ): Slot? =
            synchronized(store.lock) {
                val form = draft ?: return@synchronized null
                if (effective == null) return@synchronized null
                val records = store.prefs?.all ?: store.memory
                for ((other, value) in records) {
                    if (other == key || !other.startsWith("draft:") || value !is String) continue
                    val saved = runCatching { store.readEntry(value) }.getOrNull() ?: continue
                    if (!saved.submitted || saved.draft.target != form.target) continue
                    val destination = saved.install ?: saved.draft.pausedInstall
                    if (destination != null && install != null && destination != install) continue
                    if (saved.request() == effective) return@synchronized Slot(store, other, value, form.target)
                }
                null
            }

        fun recordId(id: String, partial: Boolean): Boolean =
            submitted && savedId == null && jobIdPattern.matches(id) && update(entry?.copy(savedId = id, partialSave = partial))

        fun reject(): Boolean = submitted && savedId == null && update(entry?.copy(submitted = false, install = null, fields = null))

        fun closeReview(owner: String): Boolean = submitted && owner == draft?.target && update(null)

        /** Only after an explicit user review. A previously spent draft ID must never be reused. */
        fun keepAsDraft(owner: String): Boolean {
            val form = draft?.takeIf { submitted && it.target == owner } ?: return false
            return update(Entry(form, UUID.randomUUID()))
        }

        fun discard(): Boolean = !submitted && update(null)

        private fun update(
            next: Entry?,
            durable: Boolean = true,
        ): Boolean =
            synchronized(store.lock) {
                if (closed || store.read(key) != raw) return@synchronized false
                if (next != null && entry == next) return@synchronized true
                val encoded = next?.encode()
                val prefs = store.prefs
                when {
                    prefs == null -> if (encoded == null) store.memory.remove(key) else store.memory[key] = encoded
                    !durable -> prefs.edit { putString(key, encoded) }
                    else -> if (!prefs.commitOrRestore(mapOf(key to encoded))) return@synchronized false
                }
                entry = next
                raw = encoded
                closed = next == null
                true
            }
    }

    private data class Entry(
        val draft: ScheduledDraft,
        val draftId: UUID,
        val submitted: Boolean = false,
        val savedId: String? = null,
        val partialSave: Boolean = false,
        val install: String? = null,
        val fields: String? = null,
    ) {
        fun request() =
            runCatching {
                ScheduledCreation.from(fields?.let { JSONObject(it) } ?: draft.creationFields())
            }.getOrNull()

        fun encode(): String =
            JSONObject()
                .apply {
                    put("version", 1)
                    put("revision", UUID.randomUUID().toString())
                    put("draftId", draftId.toString())
                    put("submitted", submitted)
                    put("savedId", savedId)
                    put("install", install)
                    put("fields", fields)
                    if (savedId != null) put("partialSave", partialSave)
                    with(draft) {
                        put("target", target)
                        put("title", title)
                        put("prompt", prompt)
                        put("kind", kind.name)
                        put("date", date.toString())
                        put("time", time.toString())
                        put("weekdays", weekdays.sorted().joinToString(","))
                        put("day", day)
                        put("interval", interval)
                        put("unit", unit.name)
                        put("timezone", timezone)
                        put("phoneZone", phoneZone)
                        put("repeat", repeat)
                        put("catchUp", catchUp)
                        put("grace", grace)
                        put("deliver", deliver)
                        put("model", model)
                        put("provider", provider)
                        put("reasoningEffort", reasoningEffort)
                        put("pausedInstall", pausedInstall)
                        if (!rawScheduleExpr.isNullOrBlank()) put("rawScheduleExpr", rawScheduleExpr)
                    }
                }.toString()
    }

    private fun readEntry(raw: String): Entry {
        val json = StrictJsonReader(raw, maxDepth = 2, maxKeys = 32).read() as JSONObject

        fun string(key: String) = json.get(key) as String

        fun optional(key: String) = if (json.has(key)) string(key) else null
        require(json.get("version") == 1)
        UUID.fromString(string("revision"))
        val draftId =
            optional("draftId")?.let { value ->
                UUID.fromString(value).also { require(it.toString() == value) }
            } ?: UUID.randomUUID()
        val submitted = json.get("submitted") as Boolean
        val id = optional("savedId")
        require(id == null || submitted && jobIdPattern.matches(id))
        val target = optional("target")
        require(target != null || !submitted)
        val form =
            ScheduledDraft(
                target = target,
                title = string("title"),
                prompt = string("prompt"),
                kind = CronScheduleKind.valueOf(string("kind")),
                date = LocalDate.parse(string("date")),
                time = LocalTime.parse(string("time")),
                weekdays = string("weekdays").split(",").map { it.toInt().also { day -> require(day in 1..7) } }.toSet(),
                day = json.get("day") as Int,
                interval = json.get("interval") as Int,
                unit = CronIntervalUnit.valueOf(string("unit")),
                timezone = optional("timezone")?.also { require(isValidIanaTimezone(it)) },
                phoneZone = optional("phoneZone"),
                repeat = string("repeat"),
                catchUp = json.get("catchUp") as Boolean,
                grace = json.get("grace") as Int,
                deliver = optional("deliver"),
                model = optional("model"),
                provider = optional("provider"),
                reasoningEffort = optional("reasoningEffort"),
                pausedInstall = optional("pausedInstall")?.also { require(json.has("draftId") && validCronInstall.matches(it)) },
                rawScheduleExpr = optional("rawScheduleExpr"),
            )
        require(form.day in 1..31 && form.interval in cronIntervalRange(form.unit))
        // Earlier versions only recorded an id after a partially completed create.
        val install = optional("install")?.also { require(submitted && validCronInstall.matches(it)) }
        val fields = optional("fields")?.also { require(submitted) }
        return Entry(form, draftId, submitted, id, id != null && json.optBoolean("partialSave", true), install, fields)
    }
}
