package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import java.util.WeakHashMap

/**
 * Android returns the same preferences object to the foreground account and its
 * background directory reader. Serialize read/modify/write on that object. Keep
 * only revisions here, never an Activity, a store, an artifact or its contents.
 */
internal class ArtifactStoreRevision private constructor() {
    var value = 0L
        private set
    var observable by mutableLongStateOf(0L)
        private set

    var retryRevocation = false

    // In-flight discovery reads, scoped to the exact server and profile.
    val readers = mutableMapOf<Pair<String, String>, Any>()
    val requests = mutableMapOf<String, ArtifactReview>()

    fun invalidate() {
        observable = ++value
    }

    companion object {
        private val revisions = WeakHashMap<SharedPreferences, MutableMap<String, ArtifactStoreRevision>>()

        fun of(
            preferences: SharedPreferences,
            key: String,
        ): ArtifactStoreRevision =
            synchronized(revisions) {
                revisions.getOrPut(preferences) { mutableMapOf() }.getOrPut(key) { ArtifactStoreRevision() }
            }
    }
}

/** The original index used an empty source tag. After retirement only an independently
 * confirmed replacement tag can authorize either library rows or discovery cards. */
internal fun verifiedArtifactOwner(
    profile: String,
    tag: String,
    proof: DeliveryEvidence?,
): String? =
    when (tag) {
        "retired" -> null
        "", "original" ->
            if (proof?.matches("retired:$profile", "v1") == true ||
                (tag.isNotEmpty() && proof?.matches("active:$profile", tag) == false)
            ) {
                null
            } else {
                ""
            }
        else -> tag.takeUnless { proof?.matches("active:$profile", it) == false }
    }

/** Only the original in-process request can release a hold after a definitive refusal. */
internal class ArtifactReview(
    val source: String,
)

/** Captures both the held owner tag and the in-process review token so a replacement hold
 * under the same tag cannot be settled by an older confirmation. */
internal class HeldArtifactOwner(
    val owner: String,
    val request: ArtifactReview?,
)

/** Both foreground and headless directory checks retire these two projections
 * together. Neither one owns personal files or edits the user's documents. */
internal class ProfileArtifacts(
    context: Context,
    account: String,
    private val server: String,
) {
    private val libraryPrefs = context.accountPreferences("library_artifacts", account)
    private val discoveryPrefs = context.accountPreferences("artifact_discovery", account)
    private val libraryRevision = ArtifactStoreRevision.of(libraryPrefs, botPreferencePrefix(account) + "items_v1")
    private val library = LibraryArtifactIndex(context, account)
    private val discoveries = ArtifactDiscoveryTracker(context, account)

    fun restrict(
        allowed: Set<String>,
        previous: Collection<String>,
    ) {
        library.retainProfiles(allowed, previous)
        discoveries.retainProfiles(server, allowed)
    }

    fun deny(profile: String) {
        library.retireProfile(profile)
        discoveries.revoke(server, profile, null)
    }

    fun verified(allowed: Set<String>) = library.verifiedProfiles(allowed)

    fun pending(profile: String): Boolean {
        library.change
        return library.underReview(profile)
    }

    fun beginReview(profile: String): ArtifactReview? {
        val original = library.beginReview(profile) ?: return null
        discoveries.reviewChanged(server, profile)
        return original
    }

    fun releaseRejected(
        profile: String,
        original: ArtifactReview,
    ): Boolean {
        if (!library.releaseRejected(profile, original)) return false
        discoveries.reviewChanged(server, profile)
        return true
    }

    /** The held owner tag together with the current in-process review token, or null. */
    fun heldIdentity(profile: String): HeldArtifactOwner? {
        library.change
        return synchronized(libraryPrefs) {
            val owner = library.heldOwner(profile) ?: return@synchronized null
            HeldArtifactOwner(owner, libraryRevision.requests[profile])
        }
    }

    /** Serialize both projections in library-first order. A failed commit cannot be
     * certified by reading back a SharedPreferences map already changed in memory. */
    fun continueAsNew(
        profile: String,
        held: HeldArtifactOwner,
        beforeWrite: () -> Unit = {},
    ): Boolean =
        synchronized(libraryPrefs) {
            synchronized(discoveryPrefs) {
                library
                    .continueAsNewOwner(profile, held, beforeWrite) { changes ->
                        discoveries.stageRemoval(server, profile, changes)
                    }.also { if (it) discoveries.reviewChanged(server, profile) }
            }
        }
}
