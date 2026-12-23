package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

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
    private val login =
        prefs.getString("login", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("login", it).apply() }
    private val assets = File(context.filesDir, "bot-avatars/$account/$login")
    val current: Boolean get() = prefs.getString("login", null) == login
    val directoryDenied: Boolean get() = prefs.getBoolean("denied", false)

    // Older snapshots may show Bot names without a confirmed owner. Those names
    // cannot unlock a model preference store after a cold start.
    fun hasModelPreferenceReceipt(profile: String): Boolean =
        current && !directoryDenied && approvals.matches(receipt, "v1") && approvals.matches(profile, login)

    fun directory(): NativeProfileDirectory? {
        if (!current) return null
        val checked = approvals.matches(receipt, "v1")
        val raw = prefs.getString("directory", null) ?: return noGrants.takeIf { checked }
        return runCatching {
            val json = JSONObject(raw)
            val current = json.getString("default_profile")
            val profiles = json.getJSONArray("profiles")
            val names = List(profiles.length()) { profiles.getString(it) }
            require((current.isEmpty() || nativeProfileName.matches(current)) && names.all(nativeProfileName::matches))
            val cached = NativeProfileDirectory(current, names, activeProfile = json.optString("active_profile", current))
            if (checked || json.optBoolean("verified_owners")) {
                cached.restrictedTo(names.filter { approvals.matches(it, login) }.toSet())
            } else {
                cached
            }
        }.getOrElse { noGrants }
    }

    fun saveDirectory(
        value: NativeProfileDirectory,
        complete: Boolean = true,
    ) {
        if (!current) return
        if (complete) {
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
        val known = directory() ?: noGrants
        val expired = known.profiles - allowed
        val retained = known.restrictedTo(allowed)
        if (!approvals.matches(receipt, "v1")) {
            // Migrate only the intersection with a previously visible legacy snapshot.
            // The separate marker also fences an old XML file if saving the subset fails.
            retained.profiles.forEach { approvals.grant(it, login) }
            approvals.grant(receipt, "v1")
        } else if (expired.isEmpty()) {
            return
        }
        expired.forEach(approvals::revoke)
        saveDirectory(retained, complete = false)
    }

    fun read(name: String): Pair<BotProfileSummary, BotProfileDetails?>? {
        if (!current) return null
        val raw = prefs.getString("profile.$name", null) ?: return null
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

    private fun draftKey(name: String, field: BotProfileField) = "draft.$name.${field.name}"

    fun draft(name: String, field: BotProfileField): BotFieldDraft? {
        if (!current) return null
        val raw = prefs.getString(draftKey(name, field), null) ?: return null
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

    fun saveDraft(name: String, field: BotProfileField, draft: BotFieldDraft?) {
        if (!current) return
        val encoded = draft?.let {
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

    fun avatar(name: String): Bitmap? = runCatching { file(name).inputStream().use(BitmapFactory::decodeStream) }.getOrNull()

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
        synchronized(prefs) {
            if (current) prefs.edit().clear().apply()
            assets.listFiles()?.forEach { it.delete() }
            assets.delete()
        }
    }

    fun forgetDirectory(denied: Boolean) {
        if (current) {
            directory()?.profiles?.forEach(approvals::revoke)
            prefs.commitRevocation {
                remove("directory")
                putBoolean("denied", denied)
            }
        }
    }
}
