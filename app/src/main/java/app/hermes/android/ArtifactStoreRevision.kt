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

        fun of(preferences: SharedPreferences, key: String): ArtifactStoreRevision =
            synchronized(revisions) {
                revisions.getOrPut(preferences) { mutableMapOf() }.getOrPut(key) { ArtifactStoreRevision() }
            }
    }
}

/** Only the original in-process request can release a hold after a definitive refusal. */
internal class ArtifactReview(val source: String)

/** Both foreground and headless directory checks retire these two projections
 * together. Neither one owns personal files or edits the user's documents. */
internal class ProfileArtifacts(context: Context, account: String, private val server: String) {
    private val library = LibraryArtifactIndex(context, account)
    private val discoveries = ArtifactDiscoveryTracker(context, account)

    fun restrict(allowed: Set<String>, previous: Collection<String>) {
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

    fun releaseRejected(profile: String, original: ArtifactReview): Boolean {
        if (!library.releaseRejected(profile, original)) return false
        discoveries.reviewChanged(server, profile)
        return true
    }
}
