package app.hermes.android

import app.hermes.android.designsystem.HermesThemeMode
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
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

    private fun buildZip(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
