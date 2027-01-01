package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThirdPartyNoticesTest {
    @Test
    fun thirdPartyNoticesAndPackagedComponentsMatchVersionCatalog() {
        val repoRoot = locateRepoRoot()
        val versions = parseTomlVersions(File(repoRoot, "gradle/libs.versions.toml"))
        val notices = File(repoRoot, "THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val components =
            File(repoRoot, "app/src/main/assets/licenses/components.txt").readText(Charsets.UTF_8)
        val geckoNotice =
            File(repoRoot, "app/src/main/assets/licenses/GeckoView.txt").readText(Charsets.UTF_8)

        fun ver(key: String): String = versions[key] ?: error("Missing '$key' in libs.versions.toml")

        val webRtc = "WebRTC Android SDK ${ver("webrtc")}"
        val expectedInNotices =
            listOf(
                "Android Gradle Plugin ${ver("agp")}",
                webRtc,
                "Kotlin ${ver("kotlin")}",
                "协程 ${ver("coroutines")}",
                "Compose BOM ${ver("composeBom")}",
                "Activity Compose ${ver("activityCompose")}",
                "AndroidX Browser ${ver("browser")}",
                "Core KTX ${ver("coreKtx")}",
                "Lifecycle ${ver("lifecycle")}",
                "AndroidX WorkManager ${ver("work")}",
                "AndroidX Health Connect ${ver("healthConnect")}",
                "ProfileInstaller ${ver("profileinstaller")}",
                "OkHttp ${ver("okhttp")}",
                "GeckoView ${ver("geckoview")}",
                "CommonMark Java ${ver("commonmark")}",
                "AndroidSVG ${ver("androidsvg")}",
                "Reorderable ${ver("reorderable")}",
                "ML Kit 中文文字识别 ${ver("mlkitTextChinese")}",
                "Firebase Cloud Messaging ${ver("firebaseMessaging")}",
                "Google Play services Tasks ${ver("playServicesTasks")}",
                "JUnit ${ver("junit")}",
                "JSON-java（org.json）${ver("json")}",
            )
        for (needle in expectedInNotices) {
            assertTrue("THIRD_PARTY_NOTICES.md missing: $needle", notices.contains(needle))
        }

        val expectedInComponents =
            listOf(
                webRtc,
                "Kotlin ${ver("kotlin")}",
                "协程 ${ver("coroutines")}",
                "Compose BOM ${ver("composeBom")}",
                "Activity Compose ${ver("activityCompose")}",
                "AndroidX Browser ${ver("browser")}",
                "Core KTX ${ver("coreKtx")}",
                "Lifecycle ${ver("lifecycle")}",
                "AndroidX WorkManager ${ver("work")}",
                "AndroidX Health Connect ${ver("healthConnect")}",
                "ProfileInstaller ${ver("profileinstaller")}",
                "OkHttp ${ver("okhttp")}",
                "GeckoView ${ver("geckoview")}",
                "CommonMark Java ${ver("commonmark")}",
                "AndroidSVG ${ver("androidsvg")}",
                "Reorderable ${ver("reorderable")}",
                "Firebase Cloud Messaging ${ver("firebaseMessaging")}",
                "Google Play services Tasks ${ver("playServicesTasks")}",
            )
        for (needle in expectedInComponents) {
            assertTrue("components.txt missing: $needle", components.contains(needle))
        }

        val webRtcNotice = File(repoRoot, "gateway/notices/WebRTC.txt").readText(Charsets.UTF_8)
        val coordinate = "io.github.webrtc-sdk:android-prefixed-stripped:${ver("webrtc")}"
        assertTrue("components.txt missing $coordinate", components.contains(coordinate))
        val expectedInWebRtc =
            listOf(
                webRtc,
                coordinate,
                "Copyright (c) 2023 WebRTC SDKs",
                "Copyright (c) 2011, The WebRTC project authors.",
                "Additional IP Rights Grant (Patents)",
                "for this implementation of the WebRTC code package shall terminate",
            )
        for (needle in expectedInWebRtc) {
            assertTrue("WebRTC.txt missing: $needle", webRtcNotice.contains(needle))
        }
        val dependencies = File(repoRoot, "gateway/notices/WebRTC-Dependencies.txt").readText(Charsets.UTF_8)
        val android = File(repoRoot, "gateway/notices/WebRTC-Android.txt").readText(Charsets.UTF_8)
        assertTrue(dependencies.contains(webRtc) && android.contains(webRtc))
        assertTrue(dependencies.contains("This software is based in part on the work of the Independent JPEG Group."))
        assertTrue(android.contains("android_toolchain/NOTICE"))
        assertTrue(
            "GeckoView.txt missing version ${ver("geckoview")}",
            geckoNotice.contains("GeckoView ${ver("geckoview")}"),
        )
        assertTrue(
            "THIRD_PARTY_NOTICES.md should record connect-client-external-protobuf BSD-3-Clause",
            notices.contains("connect-client-external-protobuf") &&
                notices.contains("BSD-3-Clause"),
        )
        assertTrue(
            "components.txt should record connect-client-external-protobuf BSD-3-Clause",
            components.contains("connect-client-external-protobuf") &&
                components.contains("BSD-3-Clause"),
        )
    }

    @Test
    fun phoneShellVersionsAndLocalLinksInThirdPartyNoticesAreValid() {
        val repoRoot = locateRepoRoot()
        val notices = File(repoRoot, "THIRD_PARTY_NOTICES.md").readText(Charsets.UTF_8)
        val preparePy = File(repoRoot, "gateway/phone-shell/prepare.py").readText(Charsets.UTF_8)
        val modulesNotice =
            File(repoRoot, "gateway/notices/PhoneShellModules.txt").readText(Charsets.UTF_8)

        val pkgRegex =
            Regex("\"(just-bash|diff|sprintf-js|turndown)\"\\s*:\\s*\\(\"([^\"]+)\"")
        val shellVersions =
            pkgRegex.findAll(preparePy).associate {
                it.groupValues[1] to it.groupValues[2]
            }
        assertTrue("prepare.py should pin just-bash and turndown", shellVersions.size == 4)
        for ((pkg, version) in shellVersions) {
            assertTrue(
                "THIRD_PARTY_NOTICES.md missing $pkg $version",
                notices.contains("$pkg $version"),
            )
        }
        assertTrue(
            "PhoneShellModules.txt missing just-bash ${shellVersions["just-bash"]}",
            modulesNotice.contains("just-bash ${shellVersions["just-bash"]}"),
        )

        val linkRegex = Regex("""\[[^\]]+]\(([^)]+)\)""")
        for (match in linkRegex.findAll(notices)) {
            val target = match.groupValues[1].trim()
            if (target.startsWith("http://") || target.startsWith("https://")) continue
            val relativePath = target.substringBefore('#').removePrefix("./")
            val resolved = File(repoRoot, relativePath)
            assertTrue(
                "Broken local link in THIRD_PARTY_NOTICES.md: $target -> ${resolved.path}",
                resolved.exists(),
            )
        }

        // Obsolete Android 8 WebP reader reference was removed with API 34+ baseline.
        assertFalse(
            "THIRD_PARTY_NOTICES.md should not mention removed Android 8 WebP reader",
            notices.contains("Android 8 的动图读取"),
        )
    }

    @Test
    fun t4TargetSdk36EdgeToEdgePredictiveBackAndFgsComplianceAreIntact() {
        val repoRoot = locateRepoRoot()
        val appGradle = File(repoRoot, "app/build.gradle.kts").readText(Charsets.UTF_8)
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        val mainActivity =
            File(repoRoot, "app/src/main/java/app/hermes/android/MainActivity.kt")
                .readText(Charsets.UTF_8)
        val connectorSvc =
            File(repoRoot, "app/src/main/java/app/hermes/android/MobileConnectorBackgroundService.kt")
                .readText(Charsets.UTF_8)
        val listeningSvc =
            File(repoRoot, "app/src/main/java/app/hermes/android/ListeningService.kt")
                .readText(Charsets.UTF_8)

        assertTrue("minSdk must remain 34", appGradle.contains("minSdk = 34"))
        assertTrue("targetSdk must be 36 (T4)", appGradle.contains("targetSdk = 36"))
        assertFalse(
            "targetSdk 37 is deferred for ACCESS_LOCAL_NETWORK",
            appGradle.contains("targetSdk = 37"),
        )
        assertTrue(
            "Predictive Back must be enabled in AndroidManifest.xml",
            manifest.contains("android:enableOnBackInvokedCallback=\"true\""),
        )
        assertTrue(
            "MainActivity must use enableEdgeToEdge",
            mainActivity.contains("enableEdgeToEdge("),
        )
        assertFalse(
            "MainActivity must not use deprecated window.statusBarColor",
            mainActivity.contains("window.statusBarColor"),
        )
        assertFalse(
            "MainActivity must not use deprecated window.navigationBarColor",
            mainActivity.contains("window.navigationBarColor"),
        )
        assertFalse(
            "MainActivity must not use deprecated LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES",
            mainActivity.contains("LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES"),
        )
        assertTrue(
            "MobileConnectorBackgroundService must handle API 35+ dataSync FGS onTimeout",
            connectorSvc.contains("override fun onTimeout(") &&
                connectorSvc.contains("ForegroundServiceStartNotAllowedException"),
        )
        assertTrue(
            "ListeningService must pass explicit FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK",
            listeningSvc.contains("ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK"),
        )
    }

    @Test
    fun projectMitLicenseReadmeAndBundledNoticeStayConsistent() {
        val repoRoot = locateRepoRoot()
        val licenseFile = File(repoRoot, "LICENSE")
        assertTrue("Root LICENSE file must exist", licenseFile.isFile)
        val licenseText = licenseFile.readText(Charsets.UTF_8)
        assertFalse("LICENSE must use LF line endings", licenseText.contains("\r"))
        val expectedMit =
            """
            MIT License

            Copyright (c) 2026 505406227 and contributors

            Permission is hereby granted, free of charge, to any person obtaining a copy
            of this software and associated documentation files (the "Software"), to deal
            in the Software without restriction, including without limitation the rights
            to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
            copies of the Software, and to permit persons to whom the Software is
            furnished to do so, subject to the following conditions:

            The above copyright notice and this permission notice shall be included in all
            copies or substantial portions of the Software.

            THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
            IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
            FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
            AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
            LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
            OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
            SOFTWARE.
            """.trimIndent() + "\n"
        assertEquals(expectedMit, licenseText)

        val readme = File(repoRoot, "README.md").readText(Charsets.UTF_8)
        assertTrue("README must declare unofficial client status", readme.contains("非官方"))
        assertTrue("README must declare independent development", readme.contains("独立开发"))
        assertTrue("README must disclaim affiliation and endorsement", readme.contains("无隶属关系") && readme.contains("背书"))
        assertTrue("README must preserve Nous attribution", readme.contains("Nous Research"))
        assertTrue("README must preserve Hermes Agent credit", readme.contains("Hermes Agent"))
        assertTrue(
            "README must link the official mobile client on Google Play",
            readme.contains("https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile"),
        )
        assertTrue("README must preserve THIRD_PARTY_NOTICES.md", readme.contains("THIRD_PARTY_NOTICES.md"))
        assertTrue("README must link docs/compatibility.md", readme.contains("docs/compatibility.md"))
        assertTrue("README must declare MIT license linked to root LICENSE", readme.contains("MIT") && readme.contains("(LICENSE)"))
        val brokenLinks = findBrokenLocalDocumentLinks(readme, repoRoot)
        assertTrue(
            "Broken local link in README.md: ${brokenLinks.joinToString()}",
            brokenLinks.isEmpty(),
        )

        val appGradle = File(repoRoot, "app/build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "app/build.gradle.kts must bundle root LICENSE as assets/licenses/hermes-android.txt",
            appGradle.contains("rootProject.file(\"LICENSE\")") &&
                appGradle.contains("into(\"assets/licenses\")") &&
                appGradle.contains("rename { \"hermes-android.txt\" }"),
        )
        assertEquals("Hermes Android", formatNoticeDisplayTitle("hermes-android"))
    }

    @Test
    fun localLinkCheckerRecognizesHtmlMediaAndEmptyAltMarkdownImages() {
        val sample =
            """
            <a href="docs/media/sample-clip.mp4"><img src='docs/media/sample-cover.webp' data-src="docs/ignored.webp" alt="cover"></a>
            <img src=docs/media/unquoted.webp>
            ![](docs/media/no-alt.png "title")
            [Guide](<./docs/guide with space.md#section>)
            [Again](docs/media/sample-clip.mp4)
            <!-- <img src="docs/media/commented.webp"> -->
            ```html
            <img src="docs/media/in-fence.webp">
            ```
            <a href="https://example.com/a">ext</a>
            <a href="//example.com/b">proto</a>
            <a href="mailto:test@example.com">mail</a>
            <a href="tel:+10000000">tel</a>
            <a href="javascript:void(0)">js</a>
            <a href="ftp://example.com/f">ftp</a>
            <a href="data:image/png;base64,abc">data</a>
            <a href="#local-anchor">anchor</a>
            [Web](http://example.com)
            """.trimIndent()
        assertEquals(
            listOf(
                "docs/media/sample-clip.mp4",
                "docs/media/sample-cover.webp",
                "docs/media/unquoted.webp",
                "docs/media/no-alt.png",
                "./docs/guide with space.md#section",
                "docs/media/sample-clip.mp4",
            ),
            extractLocalDocumentLinks(sample),
        )
        val tempRoot =
            kotlin.io.path
                .createTempDirectory("readme-links-test")
                .toFile()
        try {
            File(tempRoot, "docs/media").mkdirs()
            File(tempRoot, "docs/media/present.webp").writeBytes(byteArrayOf(1))
            assertEquals(
                listOf("docs/media/missing.webp"),
                findBrokenLocalDocumentLinks(
                    "<img src=\"docs/media/present.webp\"><img src=\"docs/media/missing.webp\">",
                    tempRoot,
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun extractLocalDocumentLinks(markdown: String): List<String> {
        val cleaned =
            markdown
                .replace(Regex("(?s)<!--.*?-->"), "")
                .replace(Regex("(?s)```.*?```"), "")
        val markdownLinkRegex = Regex("""!?\[[^\]]*]\((?:<([^>]+)>|([^)\s]+))(?:\s+[^)]*)?\)""")
        val htmlAttrRegex = Regex("""(?i)(?<![A-Za-z0-9_-])(?:src|href)\s*=\s*(?:"([^"]+)"|'([^']+)'|([^\s>"']+))""")
        val targets = mutableListOf<Pair<Int, String>>()
        for (match in htmlAttrRegex.findAll(cleaned)) {
            val raw =
                match.groupValues[1]
                    .ifEmpty { match.groupValues[2] }
                    .ifEmpty { match.groupValues[3] }
                    .trim()
            if (isLocalDocumentTarget(raw)) targets += match.range.first to raw
        }
        for (match in markdownLinkRegex.findAll(cleaned)) {
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
            if (isLocalDocumentTarget(raw)) targets += match.range.first to raw
        }
        return targets.sortedBy { it.first }.map { it.second }
    }

    private fun isLocalDocumentTarget(target: String): Boolean {
        if (target.isEmpty() || target.startsWith("#") || target.startsWith("//")) return false
        val lower = target.lowercase()
        return !lower.startsWith("http://") &&
            !lower.startsWith("https://") &&
            !lower.startsWith("mailto:") &&
            !lower.startsWith("tel:") &&
            !lower.startsWith("javascript:") &&
            !lower.startsWith("ftp:") &&
            !lower.startsWith("data:")
    }

    private fun findBrokenLocalDocumentLinks(
        markdown: String,
        repoRoot: File,
    ): List<String> =
        extractLocalDocumentLinks(markdown).filter { target ->
            val pathPart = target.substringBefore('#').substringBefore('?').removePrefix("./")
            pathPart.isNotEmpty() && !File(repoRoot, pathPart).exists()
        }

    private fun locateRepoRoot(): File {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "gradle/libs.versions.toml").isFile }
            ?: error("Could not locate repo root from ${File(".").absolutePath}")
    }

    private fun parseTomlVersions(file: File): Map<String, String> {
        var inVersions = false
        val entryRegex = Regex("""^([A-Za-z0-9_-]+)\s*=\s*"([^"]+)"\s*$""")
        return buildMap {
            for (rawLine in file.readLines(Charsets.UTF_8)) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("[")) {
                    inVersions = line == "[versions]"
                    continue
                }
                if (!inVersions) continue
                val match = entryRegex.matchEntire(line) ?: continue
                put(match.groupValues[1], match.groupValues[2])
            }
        }
    }
}
