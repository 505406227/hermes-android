package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

@Suppress("ktlint:standard:property-naming")
internal const val UpdateInterval = 60 * 60 * 1000L

@Suppress("ktlint:standard:property-naming")
internal const val ClientProject = "https://github.com/505406227/hermes-android"
private const val RELEASES = "$ClientProject/releases"
private const val RELEASES_API = "https://api.github.com/repos/505406227/hermes-android/releases"
private const val MAX_APK_BYTES = 1024L * 1024 * 1024
private val sha256Syntax = Regex("[a-f0-9]{64}")
private val stableSyntax = Regex("""v([0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6})-([1-9][0-9]{0,9})""")

/** Release discovery runs on every resume and hourly while visible, even with downloads off. */
internal class ForegroundUpdateChecks(
    private val scope: CoroutineScope,
    private val check: () -> Unit,
) {
    private var ticker: Job? = null

    fun resume() {
        pause()
        ticker =
            scope.launch {
                while (isActive) {
                    check()
                    delay(UpdateInterval)
                }
            }
    }

    fun pause() {
        ticker?.cancel()
        ticker = null
    }
}

internal enum class ReleaseAbi(
    val abiName: String,
    val assetSuffix: String,
) {
    ARM64("arm64-v8a", "arm64"),
    X86_64("x86_64", "x86_64"),
    ;

    companion object {
        /**
         * Resolves the device's primary supported release ABI from Android's ordered
         * `Build.SUPPORTED_ABIS` list (`arm64-v8a` or `x86_64`), failing closed (`null`) on
         * unsupported 32-bit-only or unknown architectures.
         */
        fun fromSupportedAbis(supportedAbis: Array<String>): ReleaseAbi? {
            val primary = supportedAbis.firstOrNull()?.trim()
            if (!primary.isNullOrEmpty()) {
                entries.firstOrNull { it.abiName == primary }?.let { return it }
            }
            return supportedAbis.firstNotNullOfOrNull { candidate ->
                val cleaned = candidate.trim()
                entries.firstOrNull { it.abiName == cleaned }
            }
        }

        fun fromAssetSuffixOrNull(suffix: String?): ReleaseAbi? {
            val cleaned = suffix?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.assetSuffix == cleaned || it.abiName == cleaned }
        }
    }
}

@ConsistentCopyVisibility
internal data class StableBuild private constructor(
    val version: String,
    val code: Long,
    val abi: ReleaseAbi = ReleaseAbi.ARM64,
) {
    val tag get() = "v$version-$code"
    val name get() = "Hermes-Android-$version-$code-${abi.assetSuffix}.apk"
    val directory get() = "$RELEASES/download/$tag"

    companion object {
        fun from(
            tag: String,
            abi: ReleaseAbi = ReleaseAbi.ARM64,
        ): StableBuild? {
            val (version, code) = stableSyntax.matchEntire(tag)?.destructured ?: return null
            return StableBuild(version, code.toIntOrNull()?.toLong() ?: return null, abi)
        }
    }
}

internal data class UpdateVersionLabels(
    val isSameUpstreamRevision: Boolean,
    val currentLabel: String,
    val offerTitle: String,
    val offerDetail: String?,
    val bannerAvailableLabel: String,
    val bannerReadyLabel: String,
    val overviewBadge: String,
)

private val leadingVersionPrefix = Regex("^[vV]")
private val prereleaseBuildSuffix = Regex("-(debug|preview)$", RegexOption.IGNORE_CASE)

private fun normalizeUpstreamVersion(versionName: String): String =
    versionName
        .trim()
        .replace(leadingVersionPrefix, "")
        .replace(prereleaseBuildSuffix, "")

internal fun isSameUpstreamRevision(
    currentVersionName: String,
    currentVersionCode: Long,
    latestVersionName: String,
    latestVersionCode: Long,
): Boolean {
    val currentNormalized = normalizeUpstreamVersion(currentVersionName)
    val latestNormalized = normalizeUpstreamVersion(latestVersionName)
    return currentNormalized.isNotEmpty() &&
        currentNormalized == latestNormalized &&
        latestVersionCode > currentVersionCode
}

private fun formatDisplayVersion(versionName: String): String = versionName.trim().replace(leadingVersionPrefix, "")

internal fun resolveCurrentVersionLabel(
    currentVersionName: String,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = AppStrings.resolve(locale, AppStringKey.UPDATE_CURRENT_VERSION, formatDisplayVersion(currentVersionName))

internal fun resolveNewVersionTitle(
    versionName: String,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = AppStrings.resolve(locale, AppStringKey.UPDATE_NEW_VERSION_TITLE, formatDisplayVersion(versionName))

internal fun resolveUpdateVersionLabels(
    currentVersionName: String,
    currentVersionCode: Long,
    latestVersionName: String,
    latestVersionCode: Long,
    locale: HermesLocale = HermesLocale.ZH_CN,
): UpdateVersionLabels {
    val latestDisplay = formatDisplayVersion(latestVersionName)
    val sameRevision =
        isSameUpstreamRevision(
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            latestVersionName = latestVersionName,
            latestVersionCode = latestVersionCode,
        )
    if (!sameRevision) {
        return UpdateVersionLabels(
            isSameUpstreamRevision = false,
            currentLabel = resolveCurrentVersionLabel(currentVersionName, locale),
            offerTitle = AppStrings.resolve(locale, AppStringKey.UPDATE_NEW_VERSION_TITLE, latestDisplay),
            offerDetail = null,
            bannerAvailableLabel = AppStrings.resolve(locale, AppStringKey.UPDATE_BANNER_NEW_VERSION, latestDisplay),
            bannerReadyLabel = AppStrings.resolve(locale, AppStringKey.UPDATE_BANNER_NEW_VERSION_READY, latestDisplay),
            overviewBadge = "v$latestDisplay",
        )
    }
    val currentDisplay = formatDisplayVersion(currentVersionName)
    val revisionName = AppStrings.resolve(locale, AppStringKey.UPDATE_REVISION_LABEL, latestDisplay)
    return UpdateVersionLabels(
        isSameUpstreamRevision = true,
        currentLabel = AppStrings.resolve(locale, AppStringKey.UPDATE_CURRENT_WITH_BUILD, currentDisplay, currentVersionCode),
        offerTitle = AppStrings.resolve(locale, AppStringKey.UPDATE_AVAILABLE_TITLE),
        offerDetail =
            AppStrings.resolve(
                locale,
                AppStringKey.UPDATE_REVISION_DETAIL,
                revisionName,
                currentVersionCode,
                latestVersionCode,
            ),
        bannerAvailableLabel = AppStrings.resolve(locale, AppStringKey.UPDATE_BANNER_REVISION, revisionName),
        bannerReadyLabel = AppStrings.resolve(locale, AppStringKey.UPDATE_BANNER_REVISION_READY, revisionName),
        overviewBadge = revisionName,
    )
}

internal data class ClientRelease(
    val build: StableBuild,
    val bytes: Long,
    val sha256: String,
    val notes: String,
) {
    init {
        require(bytes in 1..MAX_APK_BYTES && sha256Syntax.matches(sha256))
    }

    val version get() = build.version
    val code get() = build.code
    val apkUrl get() = "${build.directory}/${build.name}"
    val page get() = "$RELEASES/tag/${build.tag}"
    val fileId
        get() =
            if (build.abi == ReleaseAbi.ARM64) {
                "$code-$sha256"
            } else {
                "$code-${build.abi.assetSuffix}-$sha256"
            }

    fun saved(): String =
        JSONObject()
            .put("tag", build.tag)
            .put("abi", build.abi.assetSuffix)
            .put("size", bytes)
            .put("sha", sha256)
            .put("notes", notes)
            .toString()

    companion object {
        fun restored(value: String): ClientRelease? =
            runCatching {
                val row = JSONObject(value)
                val abi =
                    if (!row.has("abi") || row.isNull("abi")) {
                        ReleaseAbi.ARM64
                    } else {
                        requireNotNull(ReleaseAbi.fromAssetSuffixOrNull(row.getString("abi")))
                    }
                ClientRelease(
                    requireNotNull(StableBuild.from(row.getString("tag"), abi)),
                    row.getLong("size"),
                    row.getString("sha"),
                    row.getString("notes").take(600),
                )
            }.getOrNull()

        fun parse(
            row: JSONObject,
            tag: String,
            abi: ReleaseAbi = ReleaseAbi.ARM64,
        ): ClientRelease? {
            val build = StableBuild.from(tag, abi) ?: return null
            if (row.opt("prerelease") != false || row.opt("draft") != false || row.optString("tag_name") != tag) return null
            val assets = row.optJSONArray("assets") ?: return null
            val file =
                (0 until assets.length()).mapNotNull(assets::optJSONObject).singleOrNull {
                    it.optString("name") == build.name
                } ?: return null
            if (file.optString("state") != "uploaded" ||
                file.optString("browser_download_url") != "${build.directory}/${build.name}"
            ) {
                return null
            }
            val digest = file.optString("digest")
            val bytes = file.optLong("size", -1)
            if (!digest.startsWith("sha256:") || !sha256Syntax.matches(digest.drop(7)) || bytes !in 1..MAX_APK_BYTES) return null
            val notes =
                row
                    .optString("body")
                    .lineSequence()
                    .map(String::trim)
                    .filter { it.startsWith("- ") || it.startsWith("* ") }
                    .map {
                        it
                            .drop(2)
                            .replace("**", "")
                            .trim()
                            .take(120)
                    }.filter { it.isNotBlank() && "http" !in it }
                    .take(5)
                    .joinToString("\n")
                    .take(600)
            return ClientRelease(build, bytes, digest.drop(7), notes)
        }
    }
}

internal fun isGitHubAsset(value: String): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.isHttps &&
        url.port == 443 &&
        url.username.isEmpty() &&
        url.password.isEmpty() &&
        url.host in
        setOf(
            "github.com",
            "release-assets.githubusercontent.com",
            "objects.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )
}

/** One lookup or transfer, including its redirects. Only automatic transfers stop on opt-out. */
internal class UpdateRequest(
    val automatic: Boolean = false,
) {
    @Volatile var stopped = false
        private set

    @Volatile var userPaused = false
        private set
    private var active: Call? = null

    @Synchronized fun stop() {
        stopped = true
        active?.cancel()
        active = null
    }

    @Synchronized fun pauseByUser() {
        userPaused = true
        stop()
    }

    fun execute(call: Call): Response {
        synchronized(this) {
            if (stopped) throw IOException("Stopped")
            active = call
        }
        return call.execute()
    }
}

internal fun interface ReleaseLookup {
    /** Null means the installed client is current. An unavailable feed must leave a cached update intact. */
    fun latest(
        installed: Long,
        known: ClientRelease?,
        operation: UpdateRequest,
    ): ClientRelease?
}

internal object UpdateTargets {
    val pointer = ServiceTarget.phone(ServiceId.GITHUB_RELEASE_POINTER, ServiceAction.HEAD)
    val metadata = ServiceTarget.phone(ServiceId.GITHUB_RELEASE_API, ServiceAction.GET)

    // Only a stable release tag and file name. Never include a signed CDN destination or query.
    fun asset(
        url: String,
        head: Boolean = false,
    ): ServiceTarget {
        val stable = url.substringBefore('?')
        return ServiceTarget.phone(
            ServiceId.GITHUB_RELEASE_ASSET,
            if (head) ServiceAction.HEAD else ServiceAction.DOWNLOAD,
            ServiceScope.of(stable.substringBeforeLast('/').substringAfterLast('/'), stable.substringAfterLast('/')),
        )
    }
}

/** This dedicated transport never receives a Dashboard cookie, a model key or any conversation data. */
internal class GitHubUpdates(
    client: OkHttpClient = OkHttpClient(),
    private val abi: ReleaseAbi = ReleaseAbi.ARM64,
    private val services: ServiceAvailability = ServiceAvailability(),
) : ReleaseLookup {
    private val pointerTarget = UpdateTargets.pointer
    private val metadataTarget = UpdateTargets.metadata

    private fun admit(
        target: ServiceTarget,
        operation: UpdateRequest,
    ) {
        if (!services.mayRead(target, manual = !operation.automatic)) throw UpdateFailure(UpdateIssue.Unavailable)
    }

    private val http =
        client
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

    private fun request(url: String) =
        Request
            .Builder()
            .url(url)
            .header("User-Agent", "Hermes-Android-Updater")
            .header("Cache-Control", "no-cache")
            .header("Accept-Encoding", "identity")

    // Some networks replay an old /latest redirect even with no-cache. Use a new,
    // anonymous URL for discovery only. Never change asset URLs or resume identities.
    private fun lookup(url: String) =
        request("$url?check=${java.util.UUID.randomUUID()}")
            .header("Cache-Control", "no-cache, no-store")

    private fun pointer(operation: UpdateRequest): StableBuild? {
        admit(pointerTarget, operation)
        val observation = services.begin(pointerTarget)
        try {
            operation.execute(http.newCall(lookup("$RELEASES/latest").head().build())).use { response ->
                val destination = response.header("Location")?.let { response.request.url.resolve(it) }?.toString()
                val prefix = "$RELEASES/tag/"
                val stable =
                    if (response.isRedirect && destination?.startsWith(prefix) == true) {
                        StableBuild.from(destination.removePrefix(prefix), abi)
                    } else {
                        null
                    }
                if (!operation.stopped && response.networkResponse != null) {
                    when {
                        stable != null -> observation.success()
                        response.code in 400..599 -> observation.httpFailure(response)
                        else -> observation.unknown()
                    }
                }
                return stable
            }
        } catch (error: IOException) {
            if (!operation.stopped) transportIssue(error)?.let { observation.failure(it) }
            throw error
        }
    }

    override fun latest(
        installed: Long,
        known: ClientRelease?,
        operation: UpdateRequest,
    ): ClientRelease? {
        // Avoid spending the shared anonymous API quota for every unlock or app switch.
        val pointer =
            try {
                pointer(operation)
            } catch (_: IOException) {
                null
            }
        if (pointer != null) {
            if (pointer.code <= installed) return null
            if (known?.build == pointer && known.notes.isNotBlank()) {
                confirmWithdrawnByHead(operation, pointer.tag)
                return known
            }
        }
        val url = if (pointer == null) "$RELEASES_API/latest" else "$RELEASES_API/tags/${pointer.tag}"
        var missingAssetForTag: String? = null
        val metadata =
            try {
                admit(metadataTarget, operation)
                val client = http.observing(services, metadataTarget)
                operation.execute(client.newCall(lookup(url).header("Accept", "application/vnd.github+json").build())).use {
                    when {
                        (it.code == 403 || it.code == 429) && pointer != null -> null
                        pointer == null && it.code == 404 && it.networkResponse != null ->
                            throw UpdateFailure(UpdateIssue.Withdrawn, it.code)
                        pointer != null && (it.code == 404 || it.code == 410) && it.networkResponse != null ->
                            throw UpdateFailure(UpdateIssue.Withdrawn, it.code, tag = pointer.tag)
                        else ->
                            try {
                                val json = JSONObject(it.smallText())
                                val effectiveTag = pointer?.tag ?: json.optString("tag_name")
                                if (effectiveTag.isNotEmpty() && isAssetMissingFromRelease(json, effectiveTag, abi, it)) {
                                    missingAssetForTag = effectiveTag
                                }
                                json
                            } catch (_: org.json.JSONException) {
                                throw UpdateFailure(UpdateIssue.Metadata)
                            }
                    }
                }
            } catch (failure: IOException) {
                if (failure is UpdateFailure && failure.issue == UpdateIssue.Withdrawn) throw failure
                if (pointer == null) throw failure
                null
            }
        if (metadata != null) {
            val tag = pointer?.tag ?: metadata.getString("tag_name")
            val release = ClientRelease.parse(metadata, tag, abi)
            if (release != null) return release.takeIf { it.code > installed }
            if (missingAssetForTag == tag) confirmWithdrawnByHead(operation, tag)
            throw UpdateFailure(UpdateIssue.Metadata)
        }
        // The same public release ships a checksum file for networks with an exhausted API quota.
        val stable = pointer ?: throw UpdateFailure(UpdateIssue.Metadata)
        if (known?.build == stable) {
            confirmWithdrawnByHead(operation, stable.tag)
            return known
        }
        val line =
            asset(operation, "${stable.directory}/SHA256SUMS.txt")
                .use {
                    if ((it.code == 404 || it.code == 410) && it.networkResponse != null) {
                        confirmWithdrawnByHead(operation, stable.tag)
                        throw UpdateFailure(UpdateIssue.Metadata, it.code)
                    }
                    it.smallText()
                }.lineSequence()
                .singleOrNull { it.endsWith("  ${stable.name}") }
                ?: run {
                    confirmWithdrawnByHead(operation, stable.tag)
                    throw UpdateFailure(UpdateIssue.Metadata)
                }
        val digest = line.removeSuffix("  ${stable.name}")
        val length =
            asset(operation, "${stable.directory}/${stable.name}", head = true).use {
                if ((it.code == 404 || it.code == 410) && it.networkResponse != null) {
                    throw UpdateFailure(UpdateIssue.Withdrawn, it.code, tag = stable.tag)
                }
                if (it.code != 200) throw UpdateFailure(UpdateIssue.Http, it.code)
                it.header("Content-Length")?.toLongOrNull() ?: throw UpdateFailure(UpdateIssue.Metadata)
            }
        if (!sha256Syntax.matches(digest) || length !in 1..MAX_APK_BYTES) throw UpdateFailure(UpdateIssue.Metadata)
        return ClientRelease(stable, length, digest, "")
    }

    private fun isAssetMissingFromRelease(
        metadata: JSONObject,
        tag: String,
        abi: ReleaseAbi,
        response: Response,
    ): Boolean {
        val build = StableBuild.from(tag, abi) ?: return false
        if (metadata.opt("prerelease") != false || metadata.opt("draft") != false || metadata.optString("tag_name") != tag) {
            return false
        }
        val assets = metadata.optJSONArray("assets") ?: return false
        if (response.header("Link").orEmpty().contains("rel=\"next\"", ignoreCase = true)) return false
        return (0 until assets.length()).mapNotNull(assets::optJSONObject).none {
            it.optString("name") == build.name && it.optString("state") == "uploaded"
        }
    }

    private fun confirmWithdrawnByHead(
        operation: UpdateRequest,
        tag: String,
    ) {
        val build = StableBuild.from(tag, abi) ?: return
        var withdrawnCode: Int? = null
        try {
            asset(operation, "${build.directory}/${build.name}", head = true).use { resp ->
                if ((resp.code == 404 || resp.code == 410) && resp.networkResponse != null) {
                    withdrawnCode = resp.code
                }
            }
        } catch (_: IOException) {
            // Transient network failures and offline errors stay distinct from confirmed withdrawal.
        }
        val code = withdrawnCode ?: return
        throw UpdateFailure(UpdateIssue.Withdrawn, code, tag = tag)
    }

    private fun Response.smallText(): String {
        if (code != 200) throw UpdateFailure(UpdateIssue.Http, code)
        if (body.source().request(512 * 1024L + 1)) throw UpdateFailure(UpdateIssue.Metadata)
        return body.string()
    }

    fun download(
        release: ClientRelease,
        offset: Long,
        operation: UpdateRequest,
    ): Response = asset(operation, release.apkUrl, offset)

    private fun asset(
        operation: UpdateRequest,
        url: String,
        offset: Long = 0L,
        head: Boolean = false,
    ): Response {
        val target = UpdateTargets.asset(url, head)
        admit(target, operation)
        val client = http.observing(services, target)
        var current = url
        repeat(4) {
            if (!isGitHubAsset(current)) throw UpdateFailure(UpdateIssue.Redirect)
            val builder = request(current)
            if (offset > 0L) builder.header("Range", "bytes=$offset-")
            if (head) builder.head()
            val response = operation.execute(client.newCall(builder.build()))
            if (!response.isRedirect) return response
            current =
                response.use {
                    it.request.url
                        .resolve(it.header("Location").orEmpty())
                        ?.toString() ?: throw UpdateFailure(UpdateIssue.Redirect)
                }
        }
        throw UpdateFailure(UpdateIssue.Redirect)
    }
}
