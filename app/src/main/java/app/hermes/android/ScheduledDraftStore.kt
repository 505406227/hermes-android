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
    val repeatTouched: Boolean = false,
    val catchUp: Boolean = false,
    val catchUpUnlimited: Boolean = false,
    val catchUpTouched: Boolean = false,
    val grace: Int = 60,
    val deliver: String? = null,
    val model: String? = null,
    val provider: String? = null,
    val reasoningEffort: String? = null,
    val pausedInstall: String? = null,
    val rawScheduleExpr: String? = null,
    val script: String? = null,
    val noAgent: Boolean = false,
    val skillsCsv: String = "",
    val contextFromCsv: String = "",
    val enabledToolsetsCsv: String = "",
    val workdir: String? = null,
    val baseUrl: String? = null,
    val wrapResponse: Boolean? = null,
    val failureDeliver: String? = null,
    val monitorScript: String? = null,
    val monitorUrl: String? = null,
    val attachToSession: Boolean? = null,
) {
    override fun toString() = "ScheduledDraft(redacted)"
}

internal data class PendingScheduledAction(
    val profile: String,
    val jobId: String,
    val operation: ScheduledOperation,
    val baselineLastRun: String,
    val baselineEnabled: Boolean,
    val baselineState: String,
    val startedAtMs: Long,
    val uncertain: Boolean,
) {
    val key: String get() = "pending_action:$profile:$jobId"

    fun isConfirmedBy(current: ScheduledTask): Boolean =
        when (operation) {
            ScheduledOperation.RUN -> {
                val advancedLast =
                    current.last.isNotBlank() &&
                        current.last != baselineLastRun &&
                        run {
                            val curInstant = taskInstant(current.last)
                            val baseInstant = taskInstant(baselineLastRun)
                            if (curInstant != null && baseInstant != null) curInstant > baseInstant else true
                        }
                val terminalTransition = current.hasExplicitState && current.terminal && current.state != baselineState
                advancedLast || current.hasActiveLiveExecution || terminalTransition
            }
            ScheduledOperation.PAUSE -> current.hasExplicitState && current.hasExplicitEnabled && !current.scheduleEnabled
            ScheduledOperation.RESUME -> current.hasExplicitState && current.hasExplicitEnabled && current.scheduleEnabled
            ScheduledOperation.CANCEL ->
                current.liveRunning == false ||
                    (current.hasExplicitState && !current.state.equals("running", true) && current.liveRunning != true)
            ScheduledOperation.EDIT, ScheduledOperation.CREATE, ScheduledOperation.DELETE -> false
        }

    fun encode(): String =
        JSONObject()
            .put("version", 1)
            .put("profile", profile)
            .put("jobId", jobId)
            .put("operation", operation.name)
            .put("baselineLastRun", baselineLastRun)
            .put("baselineEnabled", baselineEnabled)
            .put("baselineState", baselineState)
            .put("startedAtMs", startedAtMs)
            .put("uncertain", uncertain)
            .toString()

    companion object {
        fun decode(raw: String): PendingScheduledAction? =
            runCatching {
                val json = StrictJsonReader(raw, maxDepth = 2, maxKeys = 16).read() as JSONObject
                require(json.get("version") == 1)
                val profile = (json.get("profile") as String).takeIf { nativeProfileName.matches(it) } ?: return null
                val jobId = (json.get("jobId") as String).takeIf { jobIdPattern.matches(it) } ?: return null
                PendingScheduledAction(
                    profile = profile,
                    jobId = jobId,
                    operation = ScheduledOperation.valueOf(json.get("operation") as String),
                    baselineLastRun = json.optString("baselineLastRun", ""),
                    baselineEnabled = json.get("baselineEnabled") as Boolean,
                    baselineState = json.optString("baselineState", ""),
                    startedAtMs = (json.get("startedAtMs") as Number).toLong(),
                    uncertain = json.get("uncertain") as Boolean,
                )
            }.getOrNull()
    }
}

internal data class PendingBlueprintSubmission(
    val id: String,
    val profile: String,
    val blueprintKey: String,
    val blueprintTitle: String,
    val fingerprint: String,
    val valuesSummary: String,
    val startedAtMs: Long,
    val savedId: String? = null,
    val partialSave: Boolean = false,
    val uncertain: Boolean = true,
) {
    val key: String get() = "blueprint:$profile:$id"

    fun encode(): String =
        JSONObject()
            .put("version", 1)
            .put("id", id)
            .put("profile", profile)
            .put("blueprintKey", blueprintKey)
            .put("blueprintTitle", blueprintTitle)
            .put("fingerprint", fingerprint)
            .put("valuesSummary", valuesSummary)
            .put("startedAtMs", startedAtMs)
            .put("savedId", savedId)
            .put("partialSave", partialSave)
            .put("uncertain", uncertain)
            .toString()

    companion object {
        fun fingerprint(
            profile: String,
            blueprintKey: String,
            values: Map<String, Any?>,
        ): String {
            val canonical =
                values.entries
                    .map { (k, v) -> k.trim() to (v?.toString()?.trim().orEmpty()) }
                    .filter { (k, _) -> k.isNotEmpty() }
                    .sortedBy { it.first }
                    .joinToString("\u0000") { (k, v) -> "${k.length}:$k=${v.length}:$v" }
            return "$profile\u0000${blueprintKey.trim()}\u0000$canonical".encodeUtf8().sha256().hex()
        }

        fun decode(raw: String): PendingBlueprintSubmission? =
            runCatching {
                val json = StrictJsonReader(raw, maxDepth = 2, maxKeys = 16).read() as JSONObject
                require(json.get("version") == 1)
                val profile = (json.get("profile") as String).takeIf { nativeProfileName.matches(it) } ?: return null
                val savedId =
                    if (json.has("savedId") && !json.isNull("savedId")) {
                        (json.get("savedId") as String).takeIf { jobIdPattern.matches(it) }
                    } else {
                        null
                    }
                PendingBlueprintSubmission(
                    id = json.get("id") as String,
                    profile = profile,
                    blueprintKey = json.get("blueprintKey") as String,
                    blueprintTitle = json.get("blueprintTitle") as String,
                    fingerprint = json.get("fingerprint") as String,
                    valuesSummary = json.optString("valuesSummary", ""),
                    startedAtMs = (json.get("startedAtMs") as Number).toLong(),
                    savedId = savedId,
                    partialSave = json.optBoolean("partialSave", false),
                    uncertain = json.optBoolean("uncertain", true),
                )
            }.getOrNull()
    }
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

    private fun commitValue(
        key: String,
        value: String?,
    ): Boolean {
        val targetPrefs = prefs
        return if (targetPrefs == null) {
            if (value == null) memory.remove(key) else memory[key] = value
            true
        } else {
            targetPrefs.commitOrRestore(mapOf(key to value))
        }
    }

    fun pendingAction(
        profile: String,
        jobId: String,
    ): PendingScheduledAction? =
        synchronized(lock) {
            read("pending_action:$profile:$jobId")?.let(PendingScheduledAction::decode)
        }

    fun pendingActionsForProfiles(profiles: Set<String>): Map<Pair<String, String>, PendingScheduledAction> =
        synchronized(lock) {
            val out = LinkedHashMap<Pair<String, String>, PendingScheduledAction>()
            val records = prefs?.all ?: memory
            for ((k, value) in records) {
                if (!k.startsWith("pending_action:") || value !is String) continue
                val parsed = PendingScheduledAction.decode(value) ?: continue
                if (parsed.profile in profiles) out[parsed.profile to parsed.jobId] = parsed
            }
            out
        }

    fun reserveAction(
        profile: String,
        task: ScheduledTask,
        operation: ScheduledOperation,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingScheduledAction? =
        synchronized(lock) {
            if (!nativeProfileName.matches(profile) || !jobIdPattern.matches(task.id)) return@synchronized null
            val key = "pending_action:$profile:${task.id}"
            if (read(key) != null) return@synchronized null
            val record =
                PendingScheduledAction(
                    profile = profile,
                    jobId = task.id,
                    operation = operation,
                    baselineLastRun = task.last,
                    baselineEnabled = task.scheduleEnabled,
                    baselineState = task.state,
                    startedAtMs = nowMs,
                    uncertain = true,
                )
            if (!commitValue(key, record.encode())) null else record
        }

    fun updatePendingAction(record: PendingScheduledAction): Boolean =
        synchronized(lock) {
            if (read(record.key) == null) return@synchronized false
            commitValue(record.key, record.encode())
        }

    fun clearPendingAction(
        profile: String,
        jobId: String,
    ): Boolean =
        synchronized(lock) {
            val key = "pending_action:$profile:$jobId"
            if (read(key) == null) return@synchronized true
            commitValue(key, null)
        }

    fun pendingBlueprints(profiles: Set<String>): List<PendingBlueprintSubmission> =
        synchronized(lock) {
            val records = prefs?.all ?: memory
            records.entries
                .asSequence()
                .filter { (k, v) -> k.startsWith("blueprint:") && v is String }
                .mapNotNull { (_, v) -> PendingBlueprintSubmission.decode(v as String) }
                .filter { it.profile in profiles }
                .sortedByDescending { it.startedAtMs }
                .toList()
        }

    fun pendingBlueprintMatch(
        profile: String,
        blueprintKey: String,
        values: Map<String, Any?>,
    ): PendingBlueprintSubmission? {
        val fp = PendingBlueprintSubmission.fingerprint(profile, blueprintKey, values)
        return pendingBlueprints(setOf(profile)).firstOrNull { it.fingerprint == fp }
    }

    fun reserveBlueprint(
        profile: String,
        blueprintKey: String,
        blueprintTitle: String,
        values: Map<String, Any?>,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingBlueprintSubmission? =
        synchronized(lock) {
            if (!nativeProfileName.matches(profile) || blueprintKey.isBlank()) return@synchronized null
            val fp = PendingBlueprintSubmission.fingerprint(profile, blueprintKey, values)
            if (pendingBlueprints(setOf(profile)).any { it.fingerprint == fp }) return@synchronized null
            val summary =
                values.entries
                    .map { (k, v) -> k.trim() to v?.toString()?.trim().orEmpty() }
                    .filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }
                    .sortedBy { it.first }
                    .joinToString(" · ") { (k, v) -> "$k=${v.take(60)}" }
                    .take(300)
            val record =
                PendingBlueprintSubmission(
                    id = UUID.randomUUID().toString(),
                    profile = profile,
                    blueprintKey = blueprintKey.trim(),
                    blueprintTitle = blueprintTitle.trim().ifBlank { blueprintKey.trim() },
                    fingerprint = fp,
                    valuesSummary = summary,
                    startedAtMs = nowMs,
                    uncertain = true,
                )
            if (!commitValue(record.key, record.encode())) null else record
        }

    fun recordBlueprintCreated(
        record: PendingBlueprintSubmission,
        savedId: String,
        partial: Boolean,
    ): PendingBlueprintSubmission? =
        synchronized(lock) {
            if (!jobIdPattern.matches(savedId) || read(record.key) == null) return@synchronized null
            val next = record.copy(savedId = savedId, partialSave = partial, uncertain = partial)
            if (!commitValue(record.key, next.encode())) null else next
        }

    fun releaseBlueprint(record: PendingBlueprintSubmission): Boolean =
        synchronized(lock) {
            if (read(record.key) == null) return@synchronized true
            commitValue(record.key, null)
        }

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
        val followUpFailed get() = entry?.followUpFailed == true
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

        fun recordId(
            id: String,
            partial: Boolean,
            followUpFailed: Boolean = false,
        ): Boolean =
            submitted &&
                savedId == null &&
                jobIdPattern.matches(id) &&
                update(entry?.copy(savedId = id, partialSave = partial, followUpFailed = followUpFailed))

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
        val followUpFailed: Boolean = false,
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
                    if (followUpFailed) put("followUpFailed", true)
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
                        if (repeatTouched) put("repeatTouched", true)
                        put("catchUp", catchUp)
                        if (catchUpUnlimited) put("catchUpUnlimited", true)
                        if (catchUpTouched) put("catchUpTouched", true)
                        put("grace", grace)
                        put("deliver", deliver)
                        put("model", model)
                        put("provider", provider)
                        put("reasoningEffort", reasoningEffort)
                        put("pausedInstall", pausedInstall)
                        if (!rawScheduleExpr.isNullOrBlank()) put("rawScheduleExpr", rawScheduleExpr)
                        if (!script.isNullOrBlank()) put("script", script)
                        if (noAgent) put("noAgent", true)
                        if (skillsCsv.isNotBlank()) put("skillsCsv", skillsCsv)
                        if (contextFromCsv.isNotBlank()) put("contextFromCsv", contextFromCsv)
                        if (enabledToolsetsCsv.isNotBlank()) put("enabledToolsetsCsv", enabledToolsetsCsv)
                        if (!workdir.isNullOrBlank()) put("workdir", workdir)
                        if (!baseUrl.isNullOrBlank()) put("baseUrl", baseUrl)
                        if (wrapResponse != null) put("wrapResponse", wrapResponse)
                        if (!failureDeliver.isNullOrBlank()) put("failureDeliver", failureDeliver)
                        if (!monitorScript.isNullOrBlank()) put("monitorScript", monitorScript)
                        if (!monitorUrl.isNullOrBlank()) put("monitorUrl", monitorUrl)
                        if (attachToSession != null) put("attachToSession", attachToSession)
                    }
                }.toString()
    }

    private fun readEntry(raw: String): Entry {
        val json = StrictJsonReader(raw, maxDepth = 2, maxKeys = 64).read() as JSONObject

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
                repeatTouched = json.optBoolean("repeatTouched", false),
                catchUp = json.get("catchUp") as Boolean,
                catchUpUnlimited = json.optBoolean("catchUpUnlimited", false),
                catchUpTouched = json.optBoolean("catchUpTouched", false),
                grace = json.get("grace") as Int,
                deliver = optional("deliver"),
                model = optional("model"),
                provider = optional("provider"),
                reasoningEffort = optional("reasoningEffort"),
                pausedInstall = optional("pausedInstall")?.also { require(json.has("draftId") && validCronInstall.matches(it)) },
                rawScheduleExpr = optional("rawScheduleExpr"),
                script = optional("script"),
                noAgent = json.optBoolean("noAgent", false),
                skillsCsv = optional("skillsCsv").orEmpty(),
                contextFromCsv = optional("contextFromCsv").orEmpty(),
                enabledToolsetsCsv = optional("enabledToolsetsCsv").orEmpty(),
                workdir = optional("workdir"),
                baseUrl = optional("baseUrl"),
                wrapResponse = if (json.has("wrapResponse") && !json.isNull("wrapResponse")) json.get("wrapResponse") as Boolean else null,
                failureDeliver = optional("failureDeliver"),
                monitorScript = optional("monitorScript"),
                monitorUrl = optional("monitorUrl"),
                attachToSession = json.opt("attachToSession") as? Boolean,
            )
        require(form.day in 1..31 && form.interval in cronIntervalRange(form.unit))
        // Earlier versions only recorded an id after a partially completed create.
        val install = optional("install")?.also { require(submitted && validCronInstall.matches(it)) }
        val fields = optional("fields")?.also { require(submitted) }
        val followUpFailed = id != null && json.optBoolean("followUpFailed", false)
        return Entry(form, draftId, submitted, id, id != null && json.optBoolean("partialSave", true), install, fields, followUpFailed)
    }
}
