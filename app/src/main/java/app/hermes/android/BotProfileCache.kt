package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

private val botLoginId = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

/** The stable login slot survives process death. A new sign-in rotates it even on the same Dashboard. */
internal class BotProfileCache(
    context: Context,
    accountKey: String,
) {
    private val account = UUID.nameUUIDFromBytes(accountKey.trimEnd('/').toByteArray(Charsets.UTF_8)).toString()
    private val prefs = context.getSharedPreferences("mo.bot-profiles.$account", Context.MODE_PRIVATE)
    private val approvals = DeliveryEvidence(context, accountKey, "profile-cache")
    private val receipt = "directory:restricted"
    private val noGrants = NativeProfileDirectory("", emptyList())

    // A missing login can be initialized. A malformed login cannot own a directory or an avatar path.
    private val storedLogin =
        synchronized(prefs) {
            if (prefs.contains("login")) {
                text("login")?.takeIf(botLoginId::matches)
            } else {
                UUID.randomUUID().toString().also { prefs.edit().putString("login", it).apply() }
            }
        }
    internal val invalidOwner: Boolean get() = storedLogin == null
    private val login = storedLogin ?: UUID.randomUUID().toString()
    private val assets = File(context.filesDir, "bot-avatars/$account/$login")
    val current: Boolean get() = !invalidOwner && text("login") == login

    // Only a readable Boolean owned by this login can carry a previously confirmed rejection.
    private val denial: Boolean? get() = if (prefs.contains("denied")) prefs.all["denied"] as? Boolean else false
    val directoryDenied: Boolean get() = current && denial == true

    // A missing legacy directory can be initialized. Neither an unreadable roster nor a
    // confirmed refusal can be upgraded by the first (restrict-only) half of a refresh.
    private val readable: Boolean
        get() {
            if (!current || denial != false) return false
            return if (prefs.contains("directory")) decodedRoster() != null else !approvals.matches(receipt, "v1")
        }

    private class RosterSnapshot(
        val raw: String,
        val value: NativeProfileDirectory,
        val verified: Boolean,
    )

    // Reuse parsing only. Login, rejection, and per-Bot receipts are always checked again.
    @Volatile private var parsed: RosterSnapshot? = null

    private fun decodedRoster(): RosterSnapshot? {
        val raw = text("directory") ?: return null
        parsed?.takeIf { it.raw == raw }?.let { return it }
        return runCatching {
            val json = JSONObject(raw)
            val default = json.get("default_profile") as String
            val profiles = json.getJSONArray("profiles")
            val names = List(profiles.length()) { profiles.get(it) as String }
            val active = if (json.has("active_profile")) json.get("active_profile") as String else default
            val verified = if (json.has("verified_owners")) json.get("verified_owners") as Boolean else false
            require(names.all(nativeProfileName::matches))
            require((default.isEmpty() || default in names) && (active.isEmpty() || active in names))
            RosterSnapshot(raw, NativeProfileDirectory(default, names, activeProfile = active), verified)
        }.getOrNull()?.also { parsed = it }
    }

    private fun text(key: String): String? =
        try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }

    // A missing preview epoch is the legacy default. A corrupt one never matches that default.
    private fun previewToken(key: String): String? = if (prefs.contains(key)) text(key)?.takeIf(botLoginId::matches) else ""

    // Older snapshots may show Bot names without a confirmed owner. Those names
    // cannot unlock a model preference store after a cold start.
    fun hasModelPreferenceReceipt(profile: String): Boolean =
        readable && text("directory") != null && approvals.matches(receipt, "v1") && approvals.matches(profile, login)

    /** Pair with a receipt check on IO. A login change or a different roster invalidates the snapshot. */
    internal fun captureDirectoryAccess(): () -> Boolean {
        val captured = text("directory") ?: return { false }
        return { readable && text("directory") == captured }
    }

    /** A prior preview never belongs to a replacement login or a re-created, same-named Bot.
     * This local invalidation token cannot grant access or substitute for either directory receipt. */
    internal fun phonePreviewEpoch(profile: String): String? {
        if (!readable) return null
        val reset = previewToken("preview.reset") ?: return null
        val removed = previewToken("preview.removed.$profile") ?: return null
        return reset + removed
    }

    internal fun observeDirectory(onChanged: () -> Unit): AutoCloseable {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == "login" || key == "denied" || key == "directory" || key.startsWith("preview.")) onChanged()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun directory(): NativeProfileDirectory? {
        if (invalidOwner) return noGrants
        if (!current) return null
        if (denial != false) return noGrants
        val checked = approvals.matches(receipt, "v1")
        val roster = decodedRoster() ?: return noGrants.takeIf { checked || prefs.contains("directory") }
        val cached = roster.value
        return if (checked || roster.verified) {
            cached.restrictedTo(cached.profiles.filter { approvals.matches(it, login) }.toSet())
        } else {
            cached
        }
    }

    private fun cachedProfileNames(): Set<String> {
        val names = mutableSetOf<String>()
        for (key in prefs.all.keys) {
            val candidate =
                when {
                    key.startsWith("profile.") -> key.removePrefix("profile.")
                    key.startsWith("draft.") -> key.removePrefix("draft.").substringBeforeLast('.', "")
                    else -> ""
                }
            if (nativeProfileName.matches(candidate)) names.add(candidate)
        }
        assets.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".png")) {
                val candidate = file.name.removeSuffix(".png")
                if (nativeProfileName.matches(candidate)) names.add(candidate)
            }
        }
        return names
    }

    private fun revokeExpired(
        expired: Set<String>,
        resetPreview: Boolean = false,
    ) {
        if (expired.isEmpty() && !resetPreview) return
        synchronized(prefs) {
            if (!current) return
            // A partial roster need not be followed by a directory commit.
            prefs.commitRevocation {
                if (resetPreview) putString("preview.reset", UUID.randomUUID().toString())
                for (name in expired) {
                    putString("preview.removed.$name", UUID.randomUUID().toString())
                    remove("profile.$name")
                    BotProfileField.entries.forEach { remove(draftKey(name, it)) }
                }
            }
            expired.forEach(approvals::revoke)
            expired.forEach { name -> file(name).delete() }
        }
    }

    // Raw names may narrow access even if their receipts are missing. They never grant it.
    private fun removedProfiles(allowed: Set<String>): Set<String> =
        (decodedRoster()?.value?.profiles.orEmpty() + cachedProfileNames()).toSet() - allowed

    private fun restrictCachedProfiles(allowed: Set<String>) {
        // Some Bots only own a chat draft, with no profile fields or avatar. If the old
        // roster cannot identify them, invalidate prior previews without touching chat text.
        val unknown =
            decodedRoster() == null && (prefs.contains("directory") || denial == null || approvals.matches(receipt, "v1"))
        revokeExpired(removedProfiles(allowed), resetPreview = unknown)
    }

    fun saveDirectory(
        value: NativeProfileDirectory,
        complete: Boolean = true,
    ) {
        if (!current || !complete && !readable) return
        if (complete) {
            val allowed = value.profiles.toSet()
            restrictCachedProfiles(allowed)
            value.profiles.forEach { approvals.grant(it, login) }
            approvals.grant(receipt, "v1")
        }
        val json =
            JSONObject()
                .put("default_profile", value.defaultProfile)
                .put("profiles", JSONArray(value.profiles))
                .put("verified_owners", true)
                .put("active_profile", value.activeProfile)
        prefs.commitRevocation {
            putString("directory", json.toString())
            remove("denied")
        }
    }

    fun restrictDirectory(allowed: Set<String>) {
        if (!current) return
        if (!readable) {
            // The first response can still revoke a removed Bot. It cannot migrate a
            // damaged roster, clear a denial, or grant access to the surviving names.
            restrictCachedProfiles(allowed)
            return
        }
        val known = directory() ?: noGrants
        val expired = removedProfiles(allowed)
        val retained = known.restrictedTo(allowed)
        if (!approvals.matches(receipt, "v1")) {
            if (!prefs.contains("directory")) {
                // On a genuinely new login, write the empty view before its first receipt.
                // Once the receipt exists a missing directory must be treated as damage.
                revokeExpired(expired)
                saveDirectory(retained, complete = false)
                approvals.grant(receipt, "v1")
                return
            }
            // Migrate only the intersection with a previously visible legacy snapshot.
            // The separate marker also fences an old XML file if saving the subset fails.
            retained.profiles.forEach { approvals.grant(it, login) }
            approvals.grant(receipt, "v1")
        } else if (expired.isEmpty()) {
            return
        }
        revokeExpired(expired)
        saveDirectory(retained, complete = false)
    }

    fun read(name: String): Pair<BotProfileSummary, BotProfileDetails?>? {
        if (!readable) return null
        val raw = text("profile.$name") ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val summary =
                BotProfileSummary(
                    name,
                    json.getString("display"),
                    json.getString("title"),
                    json.getBoolean("avatar"),
                    json.optLong("revision", -1).takeIf { it >= 0 },
                    json.opt("metadata") as? String,
                )
            val info = json.optJSONObject("details")
            summary to
                info?.let {
                    BotProfileDetails(
                        summary,
                        it.getString("description"),
                        it.getString("soul"),
                        it.getString("model"),
                        it.getString("provider"),
                    )
                }
        }.getOrNull()
    }

    fun save(
        summary: BotProfileSummary,
        details: BotProfileDetails?,
    ) {
        if (!current) return
        val json =
            JSONObject()
                .put("display", summary.displayName)
                .put("title", summary.title)
                .put("avatar", summary.hasAvatar)
                .put("revision", summary.revision)
                .put("metadata", summary.botMetadata)
        if (details != null) {
            json.put(
                "details",
                JSONObject()
                    .put("description", details.description)
                    .put("soul", details.soul)
                    .put("model", details.model)
                    .put("provider", details.provider),
            )
        }
        prefs.edit().putString("profile.${summary.name}", json.toString()).apply()
    }

    private fun draftKey(
        name: String,
        field: BotProfileField,
    ) = "draft.$name.${field.name}"

    fun draft(
        name: String,
        field: BotProfileField,
    ): BotFieldDraft? {
        if (!readable) return null
        val raw = text(draftKey(name, field)) ?: return null
        return runCatching {
            val value = JSONObject(raw)
            BotFieldDraft(
                value = value.getString("value"),
                provider = value.getString("provider"),
                baseline = value.opt("baseline") as? String,
                pending = value.getBoolean("pending"),
                reviewed = value.optBoolean("reviewed"),
            )
        }.getOrNull()
    }

    fun saveDraft(
        name: String,
        field: BotProfileField,
        draft: BotFieldDraft?,
    ) {
        if (!current) return
        val encoded =
            draft?.let {
                JSONObject()
                    .put("value", it.value)
                    .put("provider", it.provider)
                    .put("baseline", it.baseline)
                    .put("pending", it.pending)
                    .put("reviewed", it.reviewed)
                    .toString()
            }
        prefs.edit().putString(draftKey(name, field), encoded).apply()
    }

    private fun file(name: String): File {
        require(nativeProfileName.matches(name))
        return File(assets, "$name.png")
    }

    fun avatar(name: String): Bitmap? =
        if (readable) runCatching { file(name).inputStream().use(BitmapFactory::decodeStream) }.getOrNull() else null

    fun avatarStagingFile(): File = File(assets, "${UUID.randomUUID()}.pending")

    /** Compression runs on IO. Only the login owner publishes a fully written file after rechecking access. */
    fun stageAvatar(
        staging: File,
        bitmap: Bitmap,
    ) {
        if (!current) return
        assets.mkdirs()
        staging.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
    }

    fun publishAvatar(
        name: String,
        staging: File?,
    ) {
        synchronized(prefs) {
            if (!current) return
            val target = file(name)
            if (staging == null) {
                target.delete()
            } else {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    fun discardAvatarStaging(staging: File) {
        staging.delete()
        if (!current) assets.delete()
    }

    fun forget(name: String) {
        synchronized(prefs) {
            if (!current) return
            val editor = prefs.edit().remove("profile.$name")
            BotProfileField.entries.forEach { editor.remove(draftKey(name, it)) }
            editor.apply()
            file(name).delete()
        }
    }

    fun clear() {
        if (invalidOwner) return
        synchronized(prefs) {
            if (current) {
                prefs
                    .edit()
                    .clear()
                    .putString("preview.reset", UUID.randomUUID().toString())
                    .apply()
            }
            assets.listFiles()?.forEach { it.delete() }
            assets.delete()
        }
    }

    fun forgetDirectory(denied: Boolean) {
        if (current) {
            val expired = directory()?.profiles.orEmpty() + cachedProfileNames()
            expired.forEach(approvals::revoke)
            expired.forEach(::forget)
            prefs.commitRevocation {
                remove("directory")
                putBoolean("denied", denied)
                putString("preview.reset", UUID.randomUUID().toString())
            }
        }
    }
}
