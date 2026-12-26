package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal const val PROFILE_HISTORY_LIMIT = 100

/**
 * One desktop history window can cover many Bots. Only accept explicitly owned rows
 * in the currently verified roster. A preview can add/update rows, never evict them.
 */
internal suspend fun readProfileHistory(
    owners: Set<String>,
    includeExternal: Boolean,
    preview: (String, List<DirectorySession>) -> Unit,
    forkChildKeys: Set<String> = emptySet(),
    requestPage: suspend (Int) -> JSONObject,
): Map<String, DirectoryResponse>? {
    val entries = owners.associateWith { linkedMapOf<String, DirectorySession>() }
    val failed = mutableSetOf<String>()
    val counted = mutableSetOf<String>()
    val seen = mutableSetOf<String>()
    var offset = 0
    var end = Int.MAX_VALUE

    fun publish() {
        for ((profile, rows) in entries) {
            if (profile !in failed && rows.isNotEmpty()) preview(profile, rows.values.sortedWith(mostRecentDirectorySession))
        }
    }

    try {
        do {
            val page = requestPage(offset)
            val rows = page.optJSONArray("sessions") ?: throw invalidDirectory()
            val totals = page.optJSONObject("profile_totals") ?: throw invalidDirectory()
            val errors = page.optJSONArray("errors") ?: throw invalidDirectory()
            val storage = page.optJSONObject("storage")
            val total = page.pageInt("total") ?: throw invalidDirectory()
            if (page.pageInt("offset") != offset || page.pageInt("limit") != PROFILE_HISTORY_LIMIT) throw invalidDirectory()
            for (i in 0 until errors.length()) {
                val owner = errors.optJSONObject(i)?.nativeText("profile")?.takeIf(String::isNotBlank) ?: throw invalidDirectory()
                if (owner in owners) failed.add(owner)
            }
            for (profile in owners) {
                if (storage?.nativeText(profile) == "corrupt") failed.add(profile)
                if (totals.pageInt(profile) != null) counted.add(profile)
            }
            end = minOf(end, total)
            val count = minOf(rows.length(), PROFILE_HISTORY_LIMIT)
            var progressed = false
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: throw invalidDirectory()
                val owner = row.nativeText("profile").takeIf(String::isNotBlank) ?: throw invalidDirectory()
                val id = row.nativeText("id").takeIf(String::isNotBlank) ?: throw invalidDirectory()
                if (index < count && seen.add(profileSessionKey(owner, id))) progressed = true
                val bucket = entries[owner] ?: continue
                if (owner in failed || index >= count && !row.directoryFlag("pinned")) continue
                if (totals.pageInt(owner) == null) throw invalidDirectory()
                row.directorySession(owner, DirectoryArchivedMode.INCLUDE, includeExternal)?.let { entry ->
                    bucket.putRecent(entry, forkChildKeys)
                }
            }
            if (offset.toLong() + count >= end) break
            if (!progressed) throw invalidDirectory()
            if (offset == 0) publish()
            offset += count
        } while (true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val status = (failure as? ApiException)?.httpCode
        if (offset == 0 && (status == 404 || status == 405)) return null
        if (status == 401) throw failure
        if (status != 403 && offset > PROFILE_HISTORY_LIMIT) publish()
        return owners.associateWith { DirectoryResponse(Result.failure(failure)) }
    }
    return entries.mapValues { (profile, rows) ->
        when {
            profile in failed -> DirectoryResponse(Result.failure(invalidDirectory()))
            // Hermes omits profiles that do not have a state.db yet.
            profile !in counted -> DirectoryResponse(Result.success(emptyList()), missingStore = true)
            else -> DirectoryResponse(Result.success(rows.values.sortedWith(mostRecentDirectorySession)))
        }
    }
}

internal fun mergeHistoryPreview(
    previous: List<DirectorySession>,
    window: List<DirectorySession>,
    forkChildKeys: Set<String> = emptySet(),
): List<DirectorySession> {
    val normalizedWindow = window.map { it.normalizedForForks(forkChildKeys) }
    val normalizedPrevious = previous.map { it.normalizedForForks(forkChildKeys) }

    fun key(entry: DirectorySession) =
        if (entry.isRealFork(forkChildKeys)) "fork:${entry.storedSessionId}" else "lineage:${entry.lineageRootId}"
    val updated = normalizedWindow.mapTo(mutableSetOf(), ::key)
    return (normalizedWindow + normalizedPrevious.filterNot { key(it) in updated }).sortedWith(mostRecentDirectorySession)
}
