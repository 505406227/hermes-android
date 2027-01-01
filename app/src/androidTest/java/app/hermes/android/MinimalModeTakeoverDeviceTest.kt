package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies live phone-action banner UI entry, localized visible text, TalkBack labels,
 * stop affordance, route navigation, and coordinator cancellation routing in both Standard
 * and Minimal modes across Chinese and English locales.
 *
 * Scope note: injects a synthetic [MobileCapability.CALENDAR] ledger record with an
 * `onCancel` callback, so this test validates UI/routing/coordinator cancellation only —
 * separate from real OS or tool-execution cancellation.
 */
class MinimalModeTakeoverDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class Storage : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        val key = "test-minimal-takeover-" + UUID.randomUUID()
        private val root = File(baseContext.cacheDir, key).apply { check(mkdir()) }
        private val files = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = root

        override fun getNoBackupFilesDir(): File = root

        override fun getCacheDir(): File = root

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val local = "$key-$name"
            synchronized(files) { files.add(local) }
            return baseContext.getSharedPreferences(local, mode)
        }

        fun close() {
            synchronized(files) { files.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            check(root.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && root.canonicalFile.name == key)
            if (root.exists()) check(root.deleteRecursively())
        }
    }

    @Test
    fun standardModeShowsLiveBannerAndStopsExecutionWhilePreservingDraft() {
        verifyLiveBannerAndStop(minimal = false, locale = HermesLocale.ZH_CN)
    }

    @Test
    fun minimalModeShowsLiveBannerAndStopsExecutionWhilePreservingDraft() {
        verifyLiveBannerAndStop(minimal = true, locale = HermesLocale.ZH_CN)
    }

    @Test
    fun standardModeEnglishShowsLocalizedLiveBannerAndStopsExecution() {
        verifyLiveBannerAndStop(minimal = false, locale = HermesLocale.EN)
    }

    @Test
    fun minimalModeEnglishShowsLocalizedLiveBannerAndStopsExecution() {
        verifyLiveBannerAndStop(minimal = true, locale = HermesLocale.EN)
    }

    private fun verifyLiveBannerAndStop(
        minimal: Boolean,
        locale: HermesLocale,
    ) {
        val storage = Storage()
        val origin = "https://127.0.0.1/".toHttpUrl()
        val http = OkHttpClient.Builder().addInterceptor { error("Unexpected HTTP") }.build()
        val identity = NativeAccountIdentity(userId = "synth-takeover", provider = "local")
        val credentials =
            object : NativeCredentialStore {
                override fun read(): NativeCredentials? = null

                override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
            }
        val api = Api(origin, http, HermesNativeAuth(origin, http, credentials))
        val scope = AccountStorageScope.forAccount(origin, identity)
        val account = DashboardAccount(api, scope, identity.userId)
        val registration = MobileRegistration(storage, scope, "default", previous = false)
        val deviceId = "dev-takeover-" + UUID.randomUUID()
        registration.prepare(deviceId, withdrawing = false)
        registration.acknowledge(deviceId, withdrawn = false)
        MobileRegistration.notifyChanged()

        val navigation = MobileNavigation(HomePage.Chat, scope.identity)
        val draftText = if (locale == HermesLocale.ZH_CN) "保留的草稿内容" else "Preserved draft content"
        val scopeSummary = if (locale == HermesLocale.ZH_CN) "今天至明天" else "Today to tomorrow"
        val sessionId = "sid-live-takeover"
        val session =
            SessionState("chat-key-takeover").apply {
                this.sessionId = sessionId
                botProfile = "default"
                composerEditor.setTextAndPlaceCursorAtEnd(draftText)
            }
        val actionName = "phone_calendar.list"
        val localized = storage.forHermesLocale(locale)
        val capabilityLabel = localizedCapabilityLabel(storage, MobileCapability.CALENDAR, locale)
        val statusLabel = localizedExecutionStatusLabel(storage, MobileExecutionStatus.RUNNING, locale)
        val operationLabel = localizedMobileOperation(storage, actionName, locale)
        val bannerText = "$capabilityLabel · $statusLabel"
        val stopLabel = localized.getString(R.string.parity_phone_control_stop)
        val stopDescription =
            localized.getString(
                R.string.parity_mobile_live_banner_stop_desc,
                "default",
                capabilityLabel,
                operationLabel,
            )
        val openGrantsLabel = localized.getString(R.string.parity_mobile_live_banner_open_grants)
        val bannerBodyMatcher =
            SemanticsMatcher("has onClick label '$openGrantsLabel'") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == openGrantsLabel
            }

        var mounted by mutableStateOf(true)
        var root: ParityRootState? = null
        var subject: MobileGrantSubject? = null
        try {
            ui.setContent {
                if (mounted) {
                    val host = rememberParityRootState(storage, api, scope.identity, navigation)
                    SideEffect { root = host }
                    HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Window, themeMode = HermesThemeMode.Light)) {
                        CompositionLocalProvider(LocalContext provides storage) {
                            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                                ParityChatInlineBanners(
                                    parity = host,
                                    api = api,
                                    dashboardAccount = account,
                                    activeProfile = "default",
                                    session = session,
                                    commandCenterSnapshot = CommandCenterSnapshot(),
                                    minimal = minimal,
                                    onJumpToCommandCenterItem = {},
                                    onRequestStop = {},
                                )
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()

            // Idle chat adds zero live execution banner UI in both modes.
            ui.onNodeWithContentDescription(stopDescription).assertDoesNotExist()
            ui.onNode(bannerBodyMatcher).assertDoesNotExist()

            val activeRoot = requireNotNull(root)
            val activeSubject = requireNotNull(resolveActiveMobileGrantSubject(storage, api, account, "default"))
            subject = activeSubject
            val cancelCalled = AtomicBoolean(false)
            val handle =
                requireNotNull(
                    activeRoot.mobileCoordinator.begin(
                        request =
                            MobileActionAccessRequest(
                                subject = activeSubject,
                                capability = MobileCapability.CALENDAR,
                                operation = MobileOperationType.READ,
                                actionName = actionName,
                                requestId = "req-takeover-" + UUID.randomUUID(),
                                nowWallMs = System.currentTimeMillis(),
                                taskId = "task-takeover",
                                sessionId = sessionId,
                            ),
                        grant = null,
                        autonomous = true,
                        scopeSummary = scopeSummary,
                        initialStatus = MobileExecutionStatus.RUNNING,
                        onCancel = { cancelCalled.set(true) },
                    ),
                )
            ui.waitForIdle()

            // Active execution displays the live banner and clickable Stop control in both modes.
            ui
                .onNodeWithText(bannerText)
                .assertIsDisplayed()
            ui
                .onNodeWithText(stopLabel, useUnmergedTree = true)
                .assertIsDisplayed()
            ui
                .onNodeWithContentDescription(stopDescription)
                .assertIsDisplayed()
                .assertHasClickAction()

            // Tapping the banner body navigates cleanly to MobileGrants while preserving chat state.
            ui.onNode(bannerBodyMatcher).assertIsDisplayed().performClick()
            ui.waitForIdle()
            val page = navigation.overlay as? NavigationOverlay.Page
            assertEquals("minimal=$minimal locale=$locale should open MobileGrants", ParityRoute.MobileGrants, page?.route)
            assertEquals(sessionId, session.sessionId)
            assertEquals(draftText, session.composerEditor.text.toString())
            ui.runOnIdle { navigation.overlay = null }
            ui.waitForIdle()

            // Tapping inline Stop terminates the coordinator entry and invokes onCancel.
            ui.onNodeWithContentDescription(stopDescription).performClick()
            ui.waitForIdle()

            // Assert coordinator / device final state independently from chat state.
            assertTrue("onCancel callback must run for minimal=$minimal locale=$locale", cancelCalled.get())
            val entry =
                requireNotNull(
                    activeRoot.mobileCoordinator.ledgerFlow.value
                        .firstOrNull { it.entryId == handle.entryId },
                )
            assertEquals(MobileExecutionStatus.CANCELLED_BY_USER, entry.status)
            assertTrue(entry.status.terminal)
            assertNotNull(entry.finishedAtWallMs)
            ui.onNodeWithContentDescription(stopDescription).assertDoesNotExist()
            ui.onNode(bannerBodyMatcher).assertDoesNotExist()

            // Assert chat / draft state separately (never inferring stopped from unchanged sid).
            assertEquals(sessionId, session.sessionId)
            assertEquals(draftText, session.composerEditor.text.toString())
            assertTrue(session.messages.isEmpty())
        } finally {
            subject?.let { active -> root?.mobileCoordinator?.revokeSubject(active) }
            ui.runOnIdle { mounted = false }
            ui.waitForIdle()
            api.deactivate()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            storage.close()
        }
    }
}
