package app.hermes.android

import app.hermes.android.designsystem.HermesThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VsCodeThemeImporterTest {
    @Test
    fun stripsJsoncCommentsAndTrailingCommasWhilePreservingUrls() {
        val raw =
            """
            {
              // line comment
              "name": "Tokyo Night",
              "homepage": "https://example.invalid/theme//v1",
              /* multi-line
                 comment */
              "colors": {
                "editor.background": "#1a1b26",
                "editor.foreground": "#c0caf5",
              },
            }
            """.trimIndent()
        val parsed = JSONObject(stripJsoncCommentsAndTrailingCommas(raw))
        assertEquals("Tokyo Night", parsed.getString("name"))
        assertEquals("https://example.invalid/theme//v1", parsed.getString("homepage"))
        assertEquals("#1a1b26", parsed.getJSONObject("colors").getString("editor.background"))
    }

    @Test
    fun importsVsixFoldsLightAndDarkResolvesIncludesAndIgnoresJsFiles() {
        val vsix =
            buildZip(
                "extension/extension.js" to "throw new Error('must never execute');",
                "extension/package.json" to
                    """
                    {
                      "publisher": "acme",
                      "name": "duo-theme",
                      "displayName": "Acme Duo",
                      "contributes": {
                        "themes": [
                          { "label": "Acme Light", "uiTheme": "vs", "path": "./themes/light.json" },
                          { "label": "Acme Dark", "uiTheme": "vs-dark", "path": "./themes/dark.json" }
                        ]
                      }
                    }
                    """.trimIndent(),
                "extension/themes/base.json" to
                    """
                    {
                      "tokenColors": [
                        { "scope": "keyword", "settings": { "foreground": "#C678DD" } },
                        { "scope": ["string", "string.quoted"], "settings": { "foreground": "#98C379" } }
                      ]
                    }
                    """.trimIndent(),
                "extension/themes/light.json" to
                    """
                    {
                      "include": "./base.json",
                      "colors": {
                        "editor.background": "#FAFAFA",
                        "editor.foreground": "#24292E",
                        "button.background": "#0969DA",
                      }
                    }
                    """.trimIndent(),
                "extension/themes/dark.json" to
                    """
                    {
                      "include": "./base.json",
                      "colors": {
                        "editor.background": "#1E222A",
                        "editor.foreground": "#E5E9F0",
                        "button.background": "#61AFEF",
                      }
                    }
                    """.trimIndent(),
            )

        val imported = importVsixArchive(vsix)
        assertEquals("acme.duo-theme", imported.extensionId)
        assertEquals("Acme Duo", imported.displayName)
        assertEquals(2, imported.variants.size)
        assertEquals(1, imported.foldedPacks.size)

        val folded = imported.foldedPacks.single()
        assertEquals(HermesThemeMode.System, folded.themeMode)
        assertNotNull(folded.customLight)
        assertNotNull(folded.customDark)
        assertEquals("#FAFAFA", formatHexRgb(folded.resolveTokens(isDark = false).bgPrimary))
        assertEquals("#1E222A", formatHexRgb(folded.resolveTokens(isDark = true).bgPrimary))
        assertTrue(argbToOklch(folded.resolveTokens(isDark = true).syntaxKeyword).c > 0.05)
    }

    @Test
    fun enforcesZipSlipThemeCountAndIncludeCycleGuards() {
        val slip =
            buildZip(
                "extension/package.json" to """{"name":"bad","contributes":{"themes":[]}}""",
                "../escape.json" to """{}""",
            )
        assertTrue(runCatching { importVsixArchive(slip) }.isFailure)

        val tooManyThemes = JSONArray()
        for (i in 0..VSIX_MAX_THEMES) {
            tooManyThemes.put(JSONObject().put("label", "T$i").put("path", "./t.json"))
        }
        val manyZip =
            buildZip(
                "extension/package.json" to
                    JSONObject()
                        .put("name", "many")
                        .put("contributes", JSONObject().put("themes", tooManyThemes))
                        .toString(),
                "extension/t.json" to """{"colors":{"editor.background":"#111111"}}""",
            )
        assertTrue(runCatching { importVsixArchive(manyZip) }.isFailure)

        val cyclicZip =
            buildZip(
                "extension/package.json" to
                    """{"name":"cycle","contributes":{"themes":[{"label":"Loop","path":"./a.json"}]}}""",
                "extension/a.json" to """{"include":"./b.json","colors":{"editor.background":"#111111"}}""",
                "extension/b.json" to """{"include":"./a.json","colors":{"editor.background":"#222222"}}""",
            )
        assertTrue(runCatching { importVsixArchive(cyclicZip) }.isFailure)
    }

    @Test
    fun compositesSemiTransparentRgbaColorsOverBackgroundInsteadOfStrippingAlpha() {
        val raw =
            """
            {
              "name": "Translucent Border Dark",
              "type": "dark",
              "colors": {
                "editor.background": "#0D1117",
                "editor.foreground": "#E6EDF3",
                "panel.border": "#FFFFFF14"
              },
              "tokenColors": [
                { "scope": "comment", "settings": { "foreground": "#FFFFFF40" } }
              ]
            }
            """.trimIndent()
        val pack = importRawVsCodeThemeJson(raw)
        val tokens = pack.resolveTokens(isDark = true)
        // #FFFFFF14 (~8% alpha) composited over #0D1117 must stay dark (~#20242A), NOT opaque #FFFFFF!
        assertTrue(
            "Border should stay dark after compositing, got ${formatHexRgb(tokens.borderDefault)}",
            argbToOklch(tokens.borderDefault).l < 0.35,
        )
        assertTrue(
            "Comment should not turn pure white, got ${formatHexRgb(tokens.syntaxComment)}",
            formatHexRgb(tokens.syntaxComment) != "#FFFFFF",
        )
    }

    @Test
    fun importsJsoncThemeFilesInsideVsixAndEnforcesEntryCountLimit() {
        val jsoncVsix =
            buildZip(
                "extension/package.json" to
                    """
                    {
                      "publisher": "acme",
                      "name": "jsonc-theme",
                      "displayName": "JSONC Theme",
                      "contributes": {
                        "themes": [
                          { "label": "JSONC Dark", "uiTheme": "vs-dark", "path": "./themes/dark.jsonc" }
                        ]
                      }
                    }
                    """.trimIndent(),
                "extension/themes/dark.jsonc" to
                    """
                    {
                      // JSONC comment inside .jsonc file
                      "colors": {
                        "editor.background": "#181A1F",
                        "editor.foreground": "#E5E9F0",
                      }
                    }
                    """.trimIndent(),
            )
        val imported = importVsixArchive(jsoncVsix)
        assertEquals(1, imported.foldedPacks.size)
        assertEquals(
            "#181A1F",
            formatHexRgb(
                imported.foldedPacks
                    .single()
                    .resolveTokens(isDark = true)
                    .bgPrimary,
            ),
        )

        val bombEntries = Array(VSIX_MAX_ENTRIES + 1) { i -> "extension/junk/$i.txt" to "x" }
        val tooManyEntriesZip = buildZip(*bombEntries)
        assertTrue(runCatching { importVsixArchive(tooManyEntriesZip) }.isFailure)
    }

    @Test
    fun importsRawVsCodeThemeJsonAndDetectsDarkOrLightAutomatically() {
        val darkJson =
            """
            {
              // Pasted theme
              "name": "Nord Night",
              "colors": {
                "editor.background": "#2E3440",
                "editor.foreground": "#ECEFF4",
                "focusBorder": "#88C0D0",
              }
            }
            """.trimIndent()
        val pack = importRawVsCodeThemeJson(darkJson)
        assertEquals("Nord Night", pack.name)
        assertEquals(HermesThemeMode.Dark, pack.themeMode)
        assertNotNull(pack.customDark)
        assertEquals("#2E3440", formatHexRgb(pack.resolveTokens(isDark = true).bgPrimary))
    }

    @Test
    fun marketplaceClientSearchesAndDownloadsVsixEndToEnd() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val vsixUrl = server.url("/downloads/catppuccin.vsix").toString()
                val galleryJson =
                    JSONObject().put(
                        "results",
                        JSONArray().put(
                            JSONObject().put(
                                "extensions",
                                JSONArray().put(
                                    JSONObject()
                                        .put("extensionName", "catppuccin-vsc")
                                        .put("displayName", "Catppuccin")
                                        .put("shortDescription", "Soothing pastel theme")
                                        .put("publisher", JSONObject().put("publisherName", "Catppuccin"))
                                        .put(
                                            "statistics",
                                            JSONArray()
                                                .put(JSONObject().put("statisticName", "install").put("value", 2500000))
                                                .put(JSONObject().put("statisticName", "averagerating").put("value", 4.9)),
                                        ).put(
                                            "versions",
                                            JSONArray().put(
                                                JSONObject()
                                                    .put("version", "3.15.0")
                                                    .put(
                                                        "files",
                                                        JSONArray().put(
                                                            JSONObject()
                                                                .put("assetType", "Microsoft.VisualStudio.Services.VSIXPackage")
                                                                .put("source", vsixUrl),
                                                        ),
                                                    ),
                                            ),
                                        ),
                                ),
                            ),
                        ),
                    )
                server.enqueue(MockResponse().setResponseCode(200).setBody(galleryJson.toString()))

                val vsixBytes =
                    buildZip(
                        "extension/package.json" to
                            """
                            {
                              "publisher": "Catppuccin",
                              "name": "catppuccin-vsc",
                              "displayName": "Catppuccin",
                              "contributes": {
                                "themes": [
                                  { "label": "Catppuccin Mocha", "uiTheme": "vs-dark", "path": "./mocha.json" }
                                ]
                              }
                            }
                            """.trimIndent(),
                        "extension/mocha.json" to
                            """{"colors":{"editor.background":"#1E1E2E","editor.foreground":"#CDD6F4","button.background":"#CBA6F7"}}""",
                    )
                server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(vsixBytes)))

                val client =
                    VsCodeMarketplaceClient(
                        galleryEndpoint = server.url("/_apis/public/gallery/extensionquery"),
                        allowLoopbackHttp = true,
                    )
                val items = client.searchThemes("catppuccin")
                assertEquals(1, items.size)
                assertEquals("Catppuccin.catppuccin-vsc", items.single().extensionId)
                assertEquals(2500000L, items.single().installCount)

                val req1 = server.takeRequest()
                assertEquals("POST", req1.method)
                assertTrue(req1.getHeader("Accept").orEmpty().contains("api-version=7.1-preview.1"))
                assertTrue(req1.body.readUtf8().contains("catppuccin"))

                val imported = client.downloadAndImport(items.single())
                assertEquals(1, imported.foldedPacks.size)
                assertEquals(
                    "#1E1E2E",
                    formatHexRgb(
                        imported.foldedPacks
                            .single()
                            .resolveTokens(isDark = true)
                            .bgPrimary,
                    ),
                )
                assertFalse(
                    imported.foldedPacks
                        .single()
                        .displayName
                        .isBlank(),
                )
                assertEquals(HermesThemeMode.Dark, imported.foldedPacks.single().themeMode)
                assertEquals(
                    64,
                    imported.foldedPacks
                        .single()
                        .forInstallation()
                        .installedKey
                        ?.length,
                )
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun offlineAndRateLimitedMarketplaceRespectServiceAvailabilityAndClassifyErrors() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                var now = 0L
                val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.NONE))
                val services = ServiceAvailability(routes = routes, elapsed = { now })
                val client =
                    VsCodeMarketplaceClient(
                        galleryEndpoint = server.url("/_apis/public/gallery/extensionquery"),
                        allowLoopbackHttp = true,
                        services = services,
                    )

                assertSame(client, client.withServices(services))
                val otherServices = ServiceAvailability(routes = routes, elapsed = { now })
                assertSame(otherServices, client.withServices(otherServices).services)

                val offlineError = runCatching { client.searchThemes("nord") }.exceptionOrNull()
                assertTrue(offlineError is ServiceReadDeferred)
                assertEquals(ServiceIssue.OFFLINE, (offlineError as ServiceReadDeferred).issue)
                assertEquals(0, server.requestCount)

                routes.value = routes.value.transition(wifi.copy(captive = true, validated = false), false)
                val captiveError = runCatching { client.searchThemes("nord", manual = false) }.exceptionOrNull()
                assertTrue(captiveError is ServiceReadDeferred)
                assertEquals(ServiceIssue.CAPTIVE_PORTAL, (captiveError as ServiceReadDeferred).issue)
                assertEquals(0, server.requestCount)

                routes.value = routes.value.transition(wifi, true)
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                val rateError = runCatching { client.searchThemes("nord") }.exceptionOrNull()
                assertTrue(rateError is VsCodeMarketplaceException)
                val typedRate = rateError as VsCodeMarketplaceException
                assertEquals(ServiceIssue.RATE_LIMITED, typedRate.issue)
                assertEquals(429, typedRate.httpCode)
                assertEquals(120_000L, typedRate.retryAtMs)
                assertTrue(typedRate.retryable)
                assertEquals(1, server.requestCount)

                val deferred = runCatching { client.searchThemes("nord", manual = true) }.exceptionOrNull()
                assertTrue(deferred is ServiceReadDeferred)
                assertEquals(ServiceIssue.RATE_LIMITED, (deferred as ServiceReadDeferred).issue)
                assertEquals(1, server.requestCount)

                now += 120_000L
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"results":[{"extensions":[]}]}"""))
                assertTrue(client.searchThemes("nord").isEmpty())
                assertEquals(2, server.requestCount)
                assertEquals(ServiceStatus.AVAILABLE, services.state(client.galleryTarget).status)

                val item =
                    VsCodeMarketplaceThemeItem(
                        extensionId = "acme.rate-limited",
                        publisher = "acme",
                        extensionName = "rate-limited",
                        displayName = "Rate Limited",
                        description = "",
                        version = "1.0.0",
                        installCount = 1L,
                        averageRating = 4.0,
                        vsixUrl = server.url("/downloads/rate-limited.vsix").toString(),
                        iconUrl = null,
                    )
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "60"))
                val serverError = runCatching { client.downloadAndImport(item) }.exceptionOrNull()
                assertTrue(serverError is VsCodeMarketplaceException)
                val typedServer = serverError as VsCodeMarketplaceException
                assertEquals(ServiceIssue.SERVER, typedServer.issue)
                assertEquals(503, typedServer.httpCode)
                assertEquals(now + 60_000L, typedServer.retryAtMs)
                val downloadDeferred = runCatching { client.downloadAndImport(item) }.exceptionOrNull()
                assertTrue(downloadDeferred is ServiceReadDeferred)

                val missingItem = item.copy(extensionId = "acme.missing", version = "2.0.0")
                server.enqueue(MockResponse().setResponseCode(404))
                val missingError = runCatching { client.downloadAndImport(missingItem) }.exceptionOrNull()
                assertTrue(missingError is VsCodeMarketplaceException)
                val typedMissing = missingError as VsCodeMarketplaceException
                assertEquals(ServiceIssue.REJECTED, typedMissing.issue)
                assertFalse(typedMissing.retryable)

                val goneItem = item.copy(extensionId = "acme.gone", version = "3.0.0")
                server.enqueue(MockResponse().setResponseCode(410))
                val goneError = runCatching { client.downloadAndImport(goneItem) }.exceptionOrNull()
                assertTrue(goneError is VsCodeMarketplaceException)
                val typedGone = goneError as VsCodeMarketplaceException
                assertEquals(ServiceIssue.UNSUPPORTED, typedGone.issue)
                assertFalse(typedGone.retryable)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun rejectsUnsafeUrlsMalformedMarketplaceResponsesAndCorruptArchives() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
                val services = ServiceAvailability(routes = routes)
                val prodClient = VsCodeMarketplaceClient(allowLoopbackHttp = false, services = services)
                val baseItem =
                    VsCodeMarketplaceThemeItem(
                        extensionId = "acme.bad",
                        publisher = "acme",
                        extensionName = "bad",
                        displayName = "Bad",
                        description = "",
                        version = "1.0.0",
                        installCount = 0L,
                        averageRating = 0.0,
                        vsixUrl = "http://example.invalid/theme.vsix",
                        iconUrl = null,
                    )
                assertTrue(runCatching { prodClient.downloadAndImport(baseItem) }.isFailure)
                assertTrue(
                    runCatching { prodClient.downloadAndImport(baseItem.copy(vsixUrl = "https://u:p@example.invalid/t.vsix")) }.isFailure,
                )
                assertTrue(runCatching { prodClient.downloadAndImport(baseItem.copy(vsixUrl = "javascript:alert(1)")) }.isFailure)

                val client =
                    VsCodeMarketplaceClient(
                        galleryEndpoint = server.url("/_apis/public/gallery/extensionquery"),
                        allowLoopbackHttp = true,
                        services = services,
                    )
                server.enqueue(MockResponse().setResponseCode(200).setBody("<html>captive</html>"))
                val invalidJsonError = runCatching { client.searchThemes("html") }.exceptionOrNull()
                assertTrue(invalidJsonError is VsCodeMarketplaceException)
                assertEquals(ServiceIssue.INVALID_RESPONSE, (invalidJsonError as VsCodeMarketplaceException).issue)

                server.enqueue(MockResponse().setResponseCode(200).setBody("not-a-zip-archive-at-all-123456"))
                val badZipError =
                    runCatching {
                        client.downloadAndImport(baseItem.copy(vsixUrl = server.url("/downloads/notzip.vsix").toString()))
                    }.exceptionOrNull()
                assertTrue(badZipError is IllegalArgumentException)
                assertTrue(badZipError?.message.orEmpty().contains(".vsix"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun cancellationPropagatesAndStopsArchiveParsingWithoutPoisoningServiceState() =
        runBlocking {
            val minimalVsix =
                buildZip(
                    "extension/package.json" to
                        """{"publisher":"acme","name":"cancel","contributes":{"themes":[{"label":"Dark","path":"./t.json"}]}}""",
                    "extension/t.json" to """{"colors":{"editor.background":"#111111"}}""",
                )
            var checks = 0
            val parseCancel =
                runCatching {
                    importVsixArchive(minimalVsix) {
                        checks++
                        if (checks >= 2) throw CancellationException("cancelled")
                    }
                }.exceptionOrNull()
            assertTrue(parseCancel is CancellationException)

            val server = MockWebServer()
            server.start()
            try {
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
                val services = ServiceAvailability(routes = routes)
                val client =
                    VsCodeMarketplaceClient(
                        galleryEndpoint = server.url("/_apis/public/gallery/extensionquery"),
                        allowLoopbackHttp = true,
                        services = services,
                    )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(5, TimeUnit.SECONDS)
                        .setBody("""{"results":[]}"""),
                )
                var searchCaught: Throwable? = null
                val searchJob =
                    launch {
                        try {
                            client.searchThemes("slow")
                        } catch (t: Throwable) {
                            searchCaught = t
                            throw t
                        }
                    }
                assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
                searchJob.cancelAndJoin()
                assertTrue(searchCaught is CancellationException)
                assertEquals(ServiceStatus.UNKNOWN, services.state(client.galleryTarget).status)

                val retiringServices = ServiceAvailability(routes = routes)
                val retiringClient = client.withServices(retiringServices)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(300, TimeUnit.MILLISECONDS)
                        .setBody("""{"results":[]}"""),
                )
                var retireCaught: Throwable? = null
                val retireJob =
                    launch {
                        try {
                            retiringClient.searchThemes("retired")
                        } catch (t: Throwable) {
                            retireCaught = t
                            throw t
                        }
                    }
                assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
                retiringServices.retire()
                retireJob.join()
                assertTrue(retireCaught is CancellationException)
                assertEquals(ServiceStatus.UNKNOWN, retiringServices.state(retiringClient.galleryTarget).status)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun handlesLongNamesControlCharsBomMultiThemesAndArchiveSafetyEdgeCases() {
        val longWithEmoji = "A".repeat(127) + "😀" + "B".repeat(50)
        val galleryPayload =
            JSONObject().put(
                "results",
                JSONArray().put(
                    JSONObject().put(
                        "extensions",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("extensionName", "long-theme")
                                    .put("displayName", "  Line1\nLine2\t$longWithEmoji")
                                    .put("shortDescription", "Desc\u0007\n" + "x".repeat(400))
                                    .put("publisher", JSONObject().put("publisherName", "p".repeat(100)))
                                    .put(
                                        "statistics",
                                        JSONArray()
                                            .put(JSONObject().put("statisticName", "install").put("value", -5))
                                            .put(JSONObject().put("statisticName", "averagerating").put("value", 9.5)),
                                    ).put(
                                        "versions",
                                        JSONArray()
                                            .put(JSONObject().put("version", "0.0.1").put("files", JSONArray()))
                                            .put(
                                                JSONObject()
                                                    .put("version", "1.0.0-" + "v".repeat(100))
                                                    .put(
                                                        "files",
                                                        JSONArray()
                                                            .put(
                                                                JSONObject()
                                                                    .put("assetType", "Microsoft.VisualStudio.Services.VSIXPackage")
                                                                    .put("source", "https://example.invalid/theme.vsix"),
                                                            ).put(
                                                                JSONObject()
                                                                    .put("assetType", "Microsoft.VisualStudio.Services.Icons.Default")
                                                                    .put("source", "http://example.invalid/insecure.png"),
                                                            ),
                                                    ),
                                            ),
                                    ),
                            ).put(
                                JSONObject()
                                    .put("extensionName", "long-theme")
                                    .put("displayName", "Duplicate")
                                    .put("publisher", JSONObject().put("publisherName", "p".repeat(100)))
                                    .put(
                                        "versions",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("version", "2.0.0")
                                                .put(
                                                    "files",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("assetType", "Microsoft.VisualStudio.Services.VSIXPackage")
                                                            .put("source", "https://example.invalid/dup.vsix"),
                                                    ),
                                                ),
                                        ),
                                    ),
                            ).put(
                                JSONObject()
                                    .put("extensionName", "unsafe-scheme")
                                    .put("publisher", JSONObject().put("publisherName", "evil"))
                                    .put(
                                        "versions",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("version", "1.0.0")
                                                .put(
                                                    "files",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("assetType", "Microsoft.VisualStudio.Services.VSIXPackage")
                                                            .put("source", "javascript:alert(1)"),
                                                    ),
                                                ),
                                        ),
                                    ),
                            ),
                    ),
                ),
            )
        val parsedItems = VsCodeMarketplaceClient.parseMarketplaceResults(galleryPayload.toString())
        assertEquals(1, parsedItems.size)
        val item = parsedItems.single()
        assertEquals(64, item.publisher.length)
        assertTrue(item.displayName.length <= 128)
        assertFalse('\n' in item.displayName || '\t' in item.displayName)
        assertTrue(item.description.length <= 280)
        assertFalse('\u0007' in item.description)
        assertEquals(64, item.version.length)
        assertEquals(0L, item.installCount)
        assertEquals(5.0, item.averageRating, 0.0)
        assertNull(item.iconUrl)

        val longDisplayName = "Z".repeat(200)
        val multiVsix =
            buildZip(
                "extension/package.json" to
                    "\uFEFF" +
                    """
                    {
                      "publisher": "acme",
                      "name": "multi",
                      "displayName": "$longDisplayName",
                      "contributes": {
                        "themes": [
                          { "uiTheme": "VS", "path": "./light.json" },
                          { "uiTheme": "VS-DARK", "path": "./dark1.json" },
                          { "label": "   ", "uiTheme": "vs-dark", "path": "./dark2.json" }
                        ]
                      }
                    }
                    """.trimIndent(),
                "extension/light.json" to "\uFEFF" + """{"colors":{"editor.background":"#F5F5F5"}}""",
                "extension/dark1.json" to """{"colors":{"editor.background":"#181818"}}""",
                "extension/dark2.json" to """{"colors":{"editor.background":"#202020"}}""",
            )
        val multi = importVsixArchive(multiVsix)
        assertEquals(128, multi.displayName.length)
        assertEquals(3, multi.variants.size)
        assertFalse(multi.variants[0].isDark)
        assertTrue(multi.variants[1].isDark)
        assertTrue(multi.variants[2].isDark)
        assertNotEquals(multi.variants[1].label, multi.variants[2].label)
        assertTrue(multi.foldedPacks.all { it.displayName.length <= 128 })
        assertEquals(HermesThemeMode.System, multi.foldedPacks.first().themeMode)

        val lightOnly =
            importRawVsCodeThemeJson(
                "\uFEFF" + """{"name":"${"L".repeat(127)}😀","type":"light","colors":{"editor.background":"#FAFAFA"}}""",
            )
        assertEquals(HermesThemeMode.Light, lightOnly.themeMode)
        assertEquals(127, lightOnly.displayName.length)
        assertNotNull(lightOnly.customLight)
        assertNull(lightOnly.customDark)

        assertTrue(runCatching { importRawVsCodeThemeJson("[]") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { importRawVsCodeThemeJson("   ") }.exceptionOrNull() is IllegalArgumentException)

        val duplicateZip =
            buildZip(
                "extension/package.json" to """{"name":"dup","contributes":{"themes":[{"path":"./a.json"}]}}""",
                "extension/a.json" to """{"colors":{"editor.background":"#111111"}}""",
                "extension/./a.json" to """{"colors":{"editor.background":"#222222"}}""",
            )
        assertTrue(runCatching { importVsixArchive(duplicateZip) }.isFailure)

        val badDirZip =
            buildZip(
                "../evil/" to "",
                "extension/package.json" to """{"name":"dir","contributes":{"themes":[{"path":"./a.json"}]}}""",
                "extension/a.json" to """{"colors":{"editor.background":"#111111"}}""",
            )
        assertTrue(runCatching { importVsixArchive(badDirZip) }.isFailure)

        val badPkgZip =
            buildZip(
                "extension/package.json" to "{invalid",
            )
        assertTrue(runCatching { importVsixArchive(badPkgZip) }.exceptionOrNull() is IllegalArgumentException)

        val badIncludeZip =
            buildZip(
                "extension/package.json" to """{"name":"inc","contributes":{"themes":[{"path":"./a.json"}]}}""",
                "extension/a.json" to """{"include":123,"colors":{"editor.background":"#111111"}}""",
            )
        assertTrue(runCatching { importVsixArchive(badIncludeZip) }.exceptionOrNull() is IllegalArgumentException)

        val badUtf8Zip =
            buildBinaryZip(
                "extension/package.json" to """{"name":"utf8","contributes":{"themes":[{"path":"./a.json"}]}}""".encodeToByteArray(),
                "extension/a.json" to byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()),
            )
        assertTrue(runCatching { importVsixArchive(badUtf8Zip) }.exceptionOrNull() is IllegalArgumentException)
    }

    private fun buildZip(vararg entries: Pair<String, String>): ByteArray =
        buildBinaryZip(*entries.map { (name, content) -> name to content.encodeToByteArray() }.toTypedArray())

    private fun buildBinaryZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
