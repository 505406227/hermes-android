package app.hermes.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientReleaseTest {
    private val base = "https://github.com/505406227/hermes-android/releases"
    private val tag = "v1.0.4-36"
    private val apk = "Hermes-Android-1.0.4-36-arm64.apk"
    private val digest = "a".repeat(64)

    private fun release() =
        JSONObject()
            .put("tag_name", tag)
            .put("draft", false)
            .put("prerelease", false)
            .put("body", "[下载 APK](https://example.org)\n\n- 改进提醒。\n- 支持续传。")
            .put(
                "assets",
                JSONArray().put(
                    JSONObject()
                        .put("state", "uploaded")
                        .put("size", 207000000L)
                        .put("name", apk)
                        .put("digest", "sha256:$digest")
                        .put("browser_download_url", "$base/download/$tag/$apk"),
                ),
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun coldStartEveryResumeAndEachForegroundHourAreIndependent() =
        runTest {
            var checks = 0
            val trigger = ForegroundUpdateChecks(backgroundScope) { checks++ }
            trigger.resume()
            runCurrent()
            assertEquals(1, checks)
            advanceTimeBy(3_599_999L)
            runCurrent()
            assertEquals(1, checks)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, checks)
            repeat(4) {
                trigger.pause()
                trigger.resume()
                runCurrent()
            }
            assertEquals(6, checks)
            advanceTimeBy(7_200_000L)
            runCurrent()
            assertEquals(8, checks)
            trigger.pause()
            advanceTimeBy(3_600_001L)
            runCurrent()
            assertEquals(8, checks)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun repeatedResumeDoesNotAccumulateHourlyTimers() =
        runTest {
            var checks = 0
            val ticker = ForegroundUpdateChecks(backgroundScope) { checks++ }
            repeat(3) {
                ticker.resume()
                runCurrent()
            }
            assertEquals(3, checks)
            advanceTimeBy(2 * UpdateInterval)
            runCurrent()
            assertEquals(5, checks)
            ticker.pause()
        }

    @Test
    fun stoppedRequestCannotSendAnApiFallbackOrRedirect() {
        val operation = UpdateRequest(automatic = true)
        var calls = 0
        val source =
            GitHubUpdates(
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        calls++
                        operation.stop()
                        response(chain.request(), 404)
                    }.build(),
            )
        assertTrue(runCatching { source.latest(35, null, operation) }.isFailure)
        assertEquals(1, calls)
    }

    @Test
    fun onlyCompletePublishedArm64BuildCanBeOffered() {
        val result = requireNotNull(ClientRelease.parse(release(), tag))
        assertEquals(36L, result.code)
        assertEquals("1.0.4", result.version)
        assertEquals("改进提醒。\n支持续传。", result.notes)
        assertEquals("$base/download/$tag/$apk", result.apkUrl)
        assertEquals(digest, result.sha256)
        assertNull(ClientRelease.parse(release().put("draft", true), tag))
        assertNull(ClientRelease.parse(release().put("prerelease", true), tag))
        assertNull(ClientRelease.parse(release().put("tag_name", "v1.0.4-36-preview.2"), tag))
        assertNull(ClientRelease.parse(release(), "v1.0.4-37"))
        for ((key, value) in listOf(
            "name" to apk.replace("arm64", "x86"),
            "digest" to "sha256:unknown",
            "size" to -1,
            "size" to Long.MAX_VALUE,
            "state" to "starter",
            "browser_download_url" to "https://github.com/others/project/releases/download/$tag/$apk",
        )) {
            val item = release()
            item.getJSONArray("assets").getJSONObject(0).put(key, value)
            assertNull(key, ClientRelease.parse(item, tag))
        }
    }

    @Test
    fun eachWakeChecksTheStablePointerEvenWithinOneSecond() {
        val calls = mutableListOf<String>()
        val source =
            GitHubUpdates(
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        assertNull(req.header("Authorization"))
                        assertNull(req.header("Cookie"))
                        calls.add("${req.method} ${req.url.host}${req.url.encodedPath}")
                        when {
                            req.url.host == "github.com" && req.url.encodedPath.endsWith("/releases/latest") ->
                                response(req, 302).newBuilder().header("Location", "$base/tag/$tag").build()
                            req.url.host == "github.com" && req.url.encodedPath.endsWith(".apk") ->
                                response(req, 200)
                            req.url.host == "api.github.com" -> response(req, 200, release().toString())
                            else -> error("Unexpected request: ${req.url}")
                        }
                    }.build(),
            )
        repeat(3) { assertNull(source.latest(36, null, UpdateRequest())) }
        assertNull(source.latest(37, null, UpdateRequest()))
        assertEquals(4, calls.size)
        assertTrue(calls.all { it.startsWith("HEAD github.com/") && it.endsWith("/releases/latest") })
        val next = requireNotNull(source.latest(35, null, UpdateRequest()))
        assertEquals(next, source.latest(35, next, UpdateRequest()))
        val tail = calls.takeLast(4)
        assertTrue(tail[0].startsWith("HEAD github.com/") && tail[0].endsWith("/releases/latest"))
        assertTrue(tail[1].startsWith("GET api.github.com/"))
        assertTrue(tail[2].startsWith("HEAD github.com/") && tail[2].endsWith("/releases/latest"))
        assertTrue(tail[3].startsWith("HEAD github.com/") && tail[3].endsWith(".apk"))
    }

    @Test
    fun aCacheIgnoringHeadersCannotHideANewReleaseAcrossWakes() {
        val seen = mutableMapOf<String, String>()
        var published = "v1.0.4-35"
        val lookup =
            GitHubUpdates(
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "HEAD") {
                            val tagAtFirstCheck = seen.getOrPut(req.url.toString()) { published }
                            response(req, 302).newBuilder().header("Location", "$base/tag/$tagAtFirstCheck").build()
                        } else {
                            assertEquals("api.github.com", req.url.host)
                            response(req, 200, release().toString())
                        }
                    }.build(),
            )
        assertNull(lookup.latest(35, null, UpdateRequest()))
        published = tag
        val found = lookup.latest(35, null, UpdateRequest())
        assertEquals(36L, found?.code)
        assertEquals(2, seen.size)
        assertEquals("$base/download/$tag/$apk", found?.apkUrl)
    }

    @Test
    fun fallbackChecksAlsoRefreshTheLatestMetadata() {
        val prior = mutableSetOf<String>()
        val lookup =
            GitHubUpdates(
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "HEAD") {
                            response(req, 405)
                        } else {
                            assertEquals("api.github.com", req.url.host)
                            assertTrue(prior.add(req.url.toString()))
                            response(req, 200, release().toString())
                        }
                    }.build(),
            )
        repeat(2) { assertEquals(36L, lookup.latest(35, null, UpdateRequest())?.code) }
    }

    @Test
    fun downloadHostsAndReleaseNamesAreRestricted() {
        assertTrue(isGitHubAsset("https://release-assets.githubusercontent.com/github-production-release-asset/123"))
        for (u in listOf(
            "https://evil.com/",
            "http://github.com/",
            "https://github.com.evil.com/",
            "https://x@github.com/",
            "https://github.com:8000/",
        )) {
            assertFalse(isGitHubAsset(u))
        }
        for (t in listOf("v1.0.4-36-preview", "v1.0.4-36-alpha.1", "v1.0.4-36/../../foo", "v1.0.4-0", "36")) {
            assertNull(StableBuild.from(t))
        }
    }

    @Test
    fun anonymousQuotaDoesNotBlockARealStableReleaseOrTrustAThirdPartyRedirect() {
        var thirdParty = false
        val hits = mutableListOf<String>()
        val source =
            GitHubUpdates(
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        hits.add(req.url.host)
                        if (req.url.encodedPath.endsWith(".apk") || req.url.host == "release-assets.githubusercontent.com") {
                            if (!thirdParty) assertEquals("HEAD", req.method)
                        }
                        when {
                            req.url.encodedPath.endsWith("/releases/latest") ->
                                response(req, 302).newBuilder().header("Location", "$base/tag/$tag").build()
                            req.url.host == "api.github.com" -> response(req, 403)
                            req.url.encodedPath.endsWith("SHA256SUMS.txt") ->
                                response(req, 200, "$digest  $apk\n$digest  other.zip\n")
                            req.url.host == "github.com" ->
                                response(req, 302)
                                    .newBuilder()
                                    .header(
                                        "Location",
                                        if (thirdParty) {
                                            "https://example.invalid/unsigned.apk"
                                        } else {
                                            "https://release-assets.githubusercontent.com/a"
                                        },
                                    ).build()
                            req.url.host == "release-assets.githubusercontent.com" ->
                                response(req, 200).newBuilder().header("Content-Length", "207000000").build()
                            else -> error("Foreign request")
                        }
                    }.build(),
            )
        val next = requireNotNull(source.latest(35, null, UpdateRequest()))
        assertEquals(next, ClientRelease.restored(next.saved()))
        assertEquals(digest, next.sha256)
        assertEquals(207000000L, next.bytes)
        thirdParty = true
        assertTrue(runCatching { source.download(next, 0, UpdateRequest()).close() }.isFailure)
        assertFalse("example.invalid" in hits)
    }

    @Test
    fun unsupportedHeadCanUseLatestMetadataButNeverOffersAPreview() {
        var preview = false
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (req.method == "HEAD") {
                        response(req, 405)
                    } else {
                        response(req, 200, release().put("prerelease", preview).toString())
                    }
                }.build()
        val source = GitHubUpdates(client)
        assertEquals(36L, source.latest(35L, null, UpdateRequest())?.code)
        preview = true
        assertTrue(runCatching { source.latest(35L, null, UpdateRequest()) }.getOrNull() == null)
    }

    @Test
    fun multiAbiReleaseMatchesDeviceAbiInMetadataSha256FallbackAndPersistence() {
        val x86Apk = "Hermes-Android-1.0.4-36-x86_64.apk"
        val x86Digest = "b".repeat(64)
        val dualAbiRelease =
            release().apply {
                getJSONArray("assets").put(
                    JSONObject()
                        .put("state", "uploaded")
                        .put("size", 215_000_000L)
                        .put("name", x86Apk)
                        .put("digest", "sha256:$x86Digest")
                        .put("browser_download_url", "$base/download/$tag/$x86Apk"),
                )
            }

        val arm64 = requireNotNull(ClientRelease.parse(dualAbiRelease, tag, ReleaseAbi.ARM64))
        assertEquals(ReleaseAbi.ARM64, arm64.build.abi)
        assertEquals("$base/download/$tag/$apk", arm64.apkUrl)
        assertEquals(digest, arm64.sha256)

        val x8664 = requireNotNull(ClientRelease.parse(dualAbiRelease, tag, ReleaseAbi.X86_64))
        assertEquals(ReleaseAbi.X86_64, x8664.build.abi)
        assertEquals("$base/download/$tag/$x86Apk", x8664.apkUrl)
        assertEquals(x86Digest, x8664.sha256)
        assertEquals("36-x86_64-$x86Digest", x8664.fileId)

        // Single-ABI arm64 release must not be offered to an x86_64 device.
        assertNull(ClientRelease.parse(release(), tag, ReleaseAbi.X86_64))

        // Persistence preserves x86_64 ABI and restores legacy arm64 JSON without "abi".
        assertEquals(x8664, ClientRelease.restored(x8664.saved()))
        val legacyArm64Json =
            JSONObject()
                .put("tag", tag)
                .put("size", 207_000_000L)
                .put("sha", digest)
                .put("notes", "改进提醒。")
                .toString()
        val restoredLegacy = requireNotNull(ClientRelease.restored(legacyArm64Json))
        assertEquals(ReleaseAbi.ARM64, restoredLegacy.build.abi)
        assertEquals("$base/download/$tag/$apk", restoredLegacy.apkUrl)

        // Unknown persisted ABI must fail closed instead of silently falling back to arm64.
        val unknownAbiJson =
            JSONObject()
                .put("tag", tag)
                .put("abi", "mips64")
                .put("size", 207_000_000L)
                .put("sha", digest)
                .put("notes", "改进提醒。")
                .toString()
        assertNull(ClientRelease.restored(unknownAbiJson))

        // SHA256SUMS.txt quota fallback selects the matching x86_64 APK.
        val x86Lookup =
            GitHubUpdates(
                client =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            val req = chain.request()
                            when {
                                req.url.encodedPath.endsWith("/releases/latest") ->
                                    response(req, 302)
                                        .newBuilder()
                                        .header("Location", "$base/tag/$tag")
                                        .build()
                                req.url.host == "api.github.com" -> response(req, 403)
                                req.url.encodedPath.endsWith("SHA256SUMS.txt") ->
                                    response(req, 200, "$digest  $apk\n$x86Digest  $x86Apk\n")
                                req.url.encodedPath.endsWith(x86Apk) ->
                                    response(req, 200)
                                        .newBuilder()
                                        .header("Content-Length", "215000000")
                                        .build()
                                else -> error("Unexpected request: ${req.url}")
                            }
                        }.build(),
                abi = ReleaseAbi.X86_64,
            )
        val resolved = requireNotNull(x86Lookup.latest(35L, null, UpdateRequest()))
        assertEquals(ReleaseAbi.X86_64, resolved.build.abi)
        assertEquals(x86Digest, resolved.sha256)
        assertEquals(215_000_000L, resolved.bytes)
        assertEquals("$base/download/$tag/$x86Apk", resolved.apkUrl)
    }

    @Test
    fun sameUpstreamRevisionUsesDistinctLocalizedCopyWhileNewVersionStaysUnchanged() {
        assertTrue(isSameUpstreamRevision("1.1.2", 53L, "1.1.2", 54L))
        assertTrue(isSameUpstreamRevision("v1.1.2", 53L, " 1.1.2 ", 54L))
        assertTrue(isSameUpstreamRevision("V1.1.2", 53L, "1.1.2", 54L))
        assertTrue(isSameUpstreamRevision("1.1.2-debug", 53L, "1.1.2", 54L))
        assertTrue(isSameUpstreamRevision("1.1.2-preview", 53L, "1.1.2", 54L))
        assertTrue(isSameUpstreamRevision("V1.1.2-PREVIEW", 53L, "v1.1.2-debug", 54L))
        assertFalse(isSameUpstreamRevision("1.1.2", 53L, "1.2.0", 60L))
        assertFalse(isSameUpstreamRevision("1.1.2", 53L, "1.1.2", 53L))
        assertFalse(isSameUpstreamRevision("1.1.2", 54L, "1.1.2", 53L))
        assertFalse(isSameUpstreamRevision("-debug", 53L, "-preview", 54L))
        assertFalse(isSameUpstreamRevision("", 53L, "", 54L))

        val debugRevision = resolveUpdateVersionLabels("1.1.2-debug", 53L, "1.1.2", 54L, HermesLocale.ZH_CN)
        assertTrue(debugRevision.isSameUpstreamRevision)
        assertEquals("当前 v1.1.2-debug（构建 53）", debugRevision.currentLabel)
        assertEquals("1.1.2 修订版 · 构建 53 → 54", debugRevision.offerDetail)

        val zhRevision = resolveUpdateVersionLabels("1.1.2", 53L, "1.1.2", 54L, HermesLocale.ZH_CN)
        assertTrue(zhRevision.isSameUpstreamRevision)
        assertEquals("当前 v1.1.2（构建 53）", zhRevision.currentLabel)
        assertEquals("有可用更新", zhRevision.offerTitle)
        assertEquals("1.1.2 修订版 · 构建 53 → 54", zhRevision.offerDetail)
        assertEquals("1.1.2 修订版 · 更新", zhRevision.bannerAvailableLabel)
        assertEquals("1.1.2 修订版已就绪 · 安装", zhRevision.bannerReadyLabel)
        assertEquals("1.1.2 修订版", zhRevision.overviewBadge)

        val enRevision = resolveUpdateVersionLabels("1.1.2", 53L, "1.1.2", 54L, HermesLocale.EN)
        assertTrue(enRevision.isSameUpstreamRevision)
        assertEquals("Current v1.1.2 (build 53)", enRevision.currentLabel)
        assertEquals("Update available", enRevision.offerTitle)
        assertEquals("1.1.2 revision · Build 53 → 54", enRevision.offerDetail)
        assertEquals("1.1.2 revision · Update", enRevision.bannerAvailableLabel)
        assertEquals("1.1.2 revision ready · Install", enRevision.bannerReadyLabel)
        assertEquals("1.1.2 revision", enRevision.overviewBadge)

        val arRevision = resolveUpdateVersionLabels("1.1.2", 53L, "1.1.2", 54L, HermesLocale.AR)
        assertTrue(arRevision.isSameUpstreamRevision)
        assertEquals("تحديث متاح", arRevision.offerTitle)
        assertEquals("مراجعة 1.1.2", arRevision.overviewBadge)
        assertEquals("مراجعة 1.1.2 · تحديث", arRevision.bannerAvailableLabel)
        assertEquals("مراجعة 1.1.2 جاهزة · تثبيت", arRevision.bannerReadyLabel)
        assertTrue(arRevision.currentLabel.contains("53") || arRevision.currentLabel.contains("٥٣"))
        assertTrue(
            arRevision.offerDetail.orEmpty().contains("\u206653 → 54\u2069") ||
                arRevision.offerDetail.orEmpty().contains("\u2066٥٣ → ٥٤\u2069"),
        )
        val localizedSamples =
            listOf(
                enRevision.currentLabel,
                enRevision.offerTitle,
                enRevision.offerDetail.orEmpty(),
                enRevision.bannerAvailableLabel,
                enRevision.bannerReadyLabel,
                arRevision.currentLabel,
                arRevision.offerTitle,
                arRevision.offerDetail.orEmpty(),
                arRevision.bannerAvailableLabel,
                arRevision.bannerReadyLabel,
            )
        for (value in localizedSamples) {
            assertFalse("Unexpected Han text: $value", value.any { it in '一'..'龥' })
        }

        val zhNextVersion = resolveUpdateVersionLabels("1.1.2", 53L, "1.2.0", 60L, HermesLocale.ZH_CN)
        assertFalse(zhNextVersion.isSameUpstreamRevision)
        assertEquals("当前 v1.1.2", zhNextVersion.currentLabel)
        assertEquals("新版本 v1.2.0", zhNextVersion.offerTitle)
        assertNull(zhNextVersion.offerDetail)
        assertEquals("新版本 v1.2.0 · 更新", zhNextVersion.bannerAvailableLabel)
        assertEquals("v1.2.0 已就绪 · 安装", zhNextVersion.bannerReadyLabel)
        assertEquals("v1.2.0", zhNextVersion.overviewBadge)

        val enNextVersion = resolveUpdateVersionLabels("1.1.2", 53L, "1.2.0", 60L, HermesLocale.EN)
        assertFalse(enNextVersion.isSameUpstreamRevision)
        assertEquals("Current v1.1.2", enNextVersion.currentLabel)
        assertEquals("New version v1.2.0", enNextVersion.offerTitle)
        assertNull(enNextVersion.offerDetail)
        assertEquals("New version v1.2.0 · Update", enNextVersion.bannerAvailableLabel)
        assertEquals("v1.2.0 ready · Install", enNextVersion.bannerReadyLabel)
        assertEquals("v1.2.0", enNextVersion.overviewBadge)

        val arNextVersion = resolveUpdateVersionLabels("1.1.2", 53L, "1.2.0", 60L, HermesLocale.AR)
        assertFalse(arNextVersion.isSameUpstreamRevision)
        assertEquals("الحالي v1.1.2", arNextVersion.currentLabel)
        assertEquals("إصدار جديد v1.2.0", arNextVersion.offerTitle)
        assertNull(arNextVersion.offerDetail)
        assertEquals("إصدار جديد v1.2.0 · تحديث", arNextVersion.bannerAvailableLabel)
        assertEquals("الإصدار v1.2.0 جاهز · تثبيت", arNextVersion.bannerReadyLabel)
        assertEquals("v1.2.0", arNextVersion.overviewBadge)

        assertEquals("当前 v1.1.2", resolveCurrentVersionLabel("1.1.2", HermesLocale.ZH_CN))
        assertEquals("当前 v1.1.2", resolveCurrentVersionLabel("v1.1.2", HermesLocale.ZH_CN))
        assertEquals("当前 v1.1.2", resolveCurrentVersionLabel("V1.1.2", HermesLocale.ZH_CN))
        assertEquals("当前 v1.1.2", resolveCurrentVersionLabel(" 1.1.2 ", HermesLocale.ZH_CN))
        assertEquals("新版本 v1.2.0", resolveNewVersionTitle("V1.2.0", HermesLocale.ZH_CN))
        val enCurrentPlain = resolveCurrentVersionLabel("1.1.2", HermesLocale.EN)
        val enCurrentPrefixed = resolveCurrentVersionLabel("v1.1.2", HermesLocale.EN)
        val enCurrentUpper = resolveCurrentVersionLabel("V1.1.2", HermesLocale.EN)
        val enCurrentSpaced = resolveCurrentVersionLabel(" 1.1.2 ", HermesLocale.EN)
        val enOfferUpper = resolveNewVersionTitle("V1.2.0", HermesLocale.EN)
        assertEquals("Current v1.1.2", enCurrentPlain)
        assertEquals("Current v1.1.2", enCurrentPrefixed)
        assertEquals("Current v1.1.2", enCurrentUpper)
        assertEquals("Current v1.1.2", enCurrentSpaced)
        assertEquals("New version v1.2.0", enOfferUpper)
        val arCurrentPlain = resolveCurrentVersionLabel("1.1.2", HermesLocale.AR)
        val arCurrentPrefixed = resolveCurrentVersionLabel("v1.1.2", HermesLocale.AR)
        val arCurrentUpper = resolveCurrentVersionLabel("V1.1.2", HermesLocale.AR)
        val arCurrentSpaced = resolveCurrentVersionLabel(" 1.1.2 ", HermesLocale.AR)
        val arOfferUpper = resolveNewVersionTitle("V1.2.0", HermesLocale.AR)
        assertEquals("الحالي v1.1.2", arCurrentPlain)
        assertEquals("الحالي v1.1.2", arCurrentPrefixed)
        assertEquals("الحالي v1.1.2", arCurrentUpper)
        assertEquals("الحالي v1.1.2", arCurrentSpaced)
        assertEquals("إصدار جديد v1.2.0", arOfferUpper)

        val nextVersionLocalizedSamples =
            listOf(
                enNextVersion.currentLabel,
                enNextVersion.offerTitle,
                enNextVersion.bannerAvailableLabel,
                enNextVersion.bannerReadyLabel,
                enNextVersion.overviewBadge,
                arNextVersion.currentLabel,
                arNextVersion.offerTitle,
                arNextVersion.bannerAvailableLabel,
                arNextVersion.bannerReadyLabel,
                arNextVersion.overviewBadge,
                enCurrentPlain,
                enCurrentPrefixed,
                enCurrentUpper,
                enCurrentSpaced,
                enOfferUpper,
                arCurrentPlain,
                arCurrentPrefixed,
                arCurrentUpper,
                arCurrentSpaced,
                arOfferUpper,
            )
        for (value in nextVersionLocalizedSamples) {
            assertFalse("Unexpected Han text: $value", value.any { it in '一'..'龥' })
        }

        assertEquals(
            "搜索设置、密钥、声音、账单、日志…",
            AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.SETUP_SEARCH_HINT),
        )
        assertEquals(
            "Search settings, keys, voice, billing, logs…",
            AppStrings.resolve(HermesLocale.EN, AppStringKey.SETUP_SEARCH_HINT),
        )
        assertEquals(
            "البحث في الإعدادات والمفاتيح والصوت والفوترة والسجلات…",
            AppStrings.resolve(HermesLocale.AR, AppStringKey.SETUP_SEARCH_HINT),
        )
    }

    private fun response(
        request: Request,
        code: Int,
        text: String = "",
    ) = Response
        .Builder()
        .protocol(Protocol.HTTP_1_1)
        .request(request)
        .code(code)
        .message("")
        .body(text.toResponseBody())
        .build()
}
