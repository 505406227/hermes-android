package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * API 34+ device tests verifying `#1305` per-route `PendingIntent` isolation, opaque URI data,
 * superseded route cancellation, same-route update preservation, and dismiss cleanup.
 */
@RunWith(AndroidJUnit4::class)
class AgentProgressNotificationDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val publisher = AgentProgressNotificationPublisher(context)
    private val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

    private val origin = "https://progress-notif-test.invalid"
    private val account = "acct-progress-test"
    private val profile = "default"

    @After
    fun tearDown() {
        publisher.dismiss()
        manager.cancel(AgentProgressNotificationPublisher.NOTIFICATION_ID)
        waitUntilNotificationGone()
    }

    private fun grantNotifications() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(
                    "pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}",
                ),
            ).use { it.readBytes() }
        publisher.ensureChannel()
        val deadlineMs = SystemClock.elapsedRealtime() + 5_000L
        while (
            !notificationAvailable(context, AgentProgressNotificationPublisher.CHANNEL_ID) &&
            SystemClock.elapsedRealtime() < deadlineMs
        ) {
            Thread.sleep(50L)
        }
        assertTrue(
            "POST_NOTIFICATIONS and progress channel must be enabled on API 34+ device",
            notificationAvailable(context, AgentProgressNotificationPublisher.CHANNEL_ID),
        )
    }

    private fun specFor(
        sessionKey: String,
        runKey: String,
        stage: AgentLiveStage,
        toolCalls: Int = 0,
        apiLevel: Int = 34,
        locale: HermesLocale = HermesLocale.ZH_CN,
        attentionKind: AgentAttentionKind =
            if (stage == AgentLiveStage.WAITING) AgentAttentionKind.APPROVAL else AgentAttentionKind.NONE,
    ): AgentProgressNotificationSpec =
        requireNotNull(
            projector.project(
                localRuns =
                    listOf(
                        LocalAgentRunProgress(
                            serverOrigin = origin,
                            accountId = account,
                            profileKey = profile,
                            agentDisplayName = "Hermes",
                            sessionKey = sessionKey,
                            stage = stage,
                            toolCalls = toolCalls,
                            attentionNeeded = stage == AgentLiveStage.WAITING,
                            attentionLabel = null,
                            startedAtEpochSec = 1_766_380_000L,
                            stoppable = false,
                            runKey = runKey,
                            attentionKind = attentionKind,
                        ),
                    ),
                allowedProfiles = setOf(profile),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = apiLevel,
                locale = locale,
                context = context,
            ),
        )

    private fun waitForPostedNotification(predicate: (Notification) -> Boolean): Notification {
        val deadlineMs = SystemClock.elapsedRealtime() + 5_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            val posted =
                manager.activeNotifications
                    .firstOrNull { it.id == AgentProgressNotificationPublisher.NOTIFICATION_ID }
                    ?.notification
            if (posted != null && predicate(posted)) return posted
            Thread.sleep(50L)
        }
        fail("Timed out waiting for progress notification update")
        throw AssertionError("Unreachable")
    }

    private fun waitUntilNotificationGone() {
        val deadlineMs = SystemClock.elapsedRealtime() + 3_000L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            val exists =
                manager.activeNotifications.any {
                    it.id == AgentProgressNotificationPublisher.NOTIFICATION_ID
                }
            if (!exists) return
            Thread.sleep(50L)
        }
    }

    private fun assertPendingIntentCancelled(
        label: String,
        pendingIntent: PendingIntent,
    ) {
        try {
            pendingIntent.send()
            fail("$label PendingIntent should have been cancelled")
        } catch (_: PendingIntent.CanceledException) {
            // Expected: cancelled handle cannot fire or deliver another route's extras.
        }
    }

    @Test
    fun distinctPendingIntentsCancelSupersededRouteAndDismiss() {
        grantNotifications()
        val specA = specFor(sessionKey = "sess-a", runKey = "run-a", stage = AgentLiveStage.THINKING)
        val specB = specFor(sessionKey = "sess-b", runKey = "run-b", stage = AgentLiveStage.WAITING, toolCalls = 2)
        val routeA = requireNotNull(buildAgentProgressJumpRoute(specA.jumpTarget))
        val routeB = requireNotNull(buildAgentProgressJumpRoute(specB.jumpTarget))

        val intentA = requireNotNull(AgentProgressJumpIntent.createIntent(context, specA.jumpTarget))
        val intentB = requireNotNull(AgentProgressJumpIntent.createIntent(context, specB.jumpTarget))
        assertFalse(intentA.filterEquals(intentB))
        assertNotNull(intentA.data)
        assertNotNull(intentB.data)
        assertNotEquals(intentA.data, intentB.data)
        val dataA = intentA.dataString.orEmpty()
        assertTrue(dataA.startsWith("hermes-progress://jump/"))
        assertFalse(dataA.contains("progress-notif-test.invalid"))
        assertFalse(dataA.contains(account))
        assertFalse(dataA.contains("sess-a"))

        // Tampered data URI must be rejected and stripped cleanly; valid intent consumes exactly once.
        val tampered =
            requireNotNull(AgentProgressJumpIntent.createIntent(context, specB.jumpTarget))
                .setData(routeA.toIntentUri())
        assertNull(AgentProgressJumpIntent.consume(tampered))
        assertNull(tampered.action)
        assertNull(tampered.data)
        assertNull(tampered.getStringExtra(EXTRA_AGENT_PROGRESS_SESSION_KEY))

        assertEquals(routeB, AgentProgressJumpIntent.consume(intentB))
        assertNull(intentB.action)
        assertNull(intentB.data)
        assertNull(intentB.getStringExtra(EXTRA_AGENT_PROGRESS_SESSION_KEY))
        assertNull(AgentProgressJumpIntent.consume(intentB))

        // Publish route A and capture the real posted PendingIntent handle.
        val piAInput = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specA.jumpTarget))
        assertTrue(publisher.publish(specA, piAInput))
        val notifA = waitForPostedNotification { it.contentIntent != null }
        val piA = requireNotNull(notifA.contentIntent)
        assertEquals(Notification.VISIBILITY_PRIVATE, notifA.visibility)
        assertFalse(publisher.isRouteDismissedOrSuperseded(routeA))
        assertEquals(piA, AgentProgressJumpIntent.lookupPendingIntent(context, routeA))

        // Publish route B: must yield a distinct PendingIntent, supersede A, and cancel piA.
        val piBInput = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specB.jumpTarget))
        assertTrue(publisher.publish(specB, piBInput))
        val notifB = waitForPostedNotification { it.contentIntent != null && it.contentIntent != piA }
        val piB = requireNotNull(notifB.contentIntent)
        assertNotEquals(piA, piB)
        assertTrue(publisher.isRouteDismissedOrSuperseded(routeA))
        assertFalse(publisher.isRouteDismissedOrSuperseded(routeB))
        assertNull(AgentProgressJumpIntent.lookupPendingIntent(context, routeA))
        assertEquals(piB, AgentProgressJumpIntent.lookupPendingIntent(context, routeB))
        assertPendingIntentCancelled("Superseded route A", piA)

        // Dismiss cancels route B and removes the notification cleanly.
        publisher.dismiss()
        waitUntilNotificationGone()
        assertTrue(publisher.isRouteDismissedOrSuperseded(routeB))
        assertNull(AgentProgressJumpIntent.lookupPendingIntent(context, routeB))
        assertPendingIntentCancelled("Dismissed route B", piB)
        assertTrue(
            manager.activeNotifications.none { it.id == AgentProgressNotificationPublisher.NOTIFICATION_ID },
        )
    }

    @Test
    fun republishingSameRouteKeepsPendingIntentAliveAcrossStageUpdates() {
        grantNotifications()
        val specThinking = specFor(sessionKey = "sess-same", runKey = "run-same", stage = AgentLiveStage.THINKING)
        val specTool = specFor(sessionKey = "sess-same", runKey = "run-same", stage = AgentLiveStage.TOOL, toolCalls = 2)
        val route = requireNotNull(buildAgentProgressJumpRoute(specThinking.jumpTarget))

        val pi1Input = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specThinking.jumpTarget))
        assertTrue(publisher.publish(specThinking, pi1Input))
        val notif1 = waitForPostedNotification { it.contentIntent != null }
        val pi1 = requireNotNull(notif1.contentIntent)

        val pi2Input = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specTool.jumpTarget))
        assertTrue(publisher.publish(specTool, pi2Input))
        val notif2 =
            waitForPostedNotification { notif ->
                val text = notif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                text?.contains("2") == true
            }
        val pi2 = requireNotNull(notif2.contentIntent)

        assertEquals(pi1, pi2)
        assertEquals(pi2, AgentProgressJumpIntent.lookupPendingIntent(context, route))
        assertFalse(publisher.isRouteDismissedOrSuperseded(route))

        publisher.dismiss()
        waitUntilNotificationGone()
        assertPendingIntentCancelled("Dismissed updated route", pi2)
    }

    @Test
    fun waitingOmitsProgressBarAndRunningUsesIndeterminateProgress() {
        grantNotifications()
        val waitingSpec = specFor(sessionKey = "sess-wait", runKey = "run-wait", stage = AgentLiveStage.WAITING)
        val piWait = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, waitingSpec.jumpTarget))
        assertTrue(publisher.publish(waitingSpec, piWait))
        val waitingNotif =
            waitForPostedNotification { notif ->
                notif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == waitingSpec.title
            }
        assertEquals(0, waitingNotif.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0))
        assertEquals(0, waitingNotif.extras.getInt(Notification.EXTRA_PROGRESS, 0))
        assertFalse(waitingNotif.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            val waitingApi36 =
                specFor(
                    sessionKey = "sess-wait-36",
                    runKey = "run-wait-36",
                    stage = AgentLiveStage.WAITING,
                    apiLevel = Build.VERSION.SDK_INT,
                )
            val notif36 = publisher.buildNotification(waitingApi36, null, null)
            val template = notif36.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
            assertFalse("WAITING must not apply fake ProgressStyle on API 36+", template.contains("ProgressStyle"))
            assertEquals(0, notif36.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0))
        }

        val runningSpec =
            specFor(sessionKey = "sess-run", runKey = "run-run", stage = AgentLiveStage.TOOL, toolCalls = 2)
        val piRun = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, runningSpec.jumpTarget))
        assertTrue(publisher.publish(runningSpec, piRun))
        val runningNotif =
            waitForPostedNotification { notif ->
                notif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == runningSpec.title
            }
        assertTrue(runningNotif.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false))
        assertEquals(0, runningNotif.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0))
        assertEquals(0, runningNotif.extras.getInt(Notification.EXTRA_PROGRESS, 0))
    }

    @Test
    fun disabledNotificationsReturnFalseAndDismissActiveNotification() {
        grantNotifications()
        var allowed = true
        val gatedPublisher = AgentProgressNotificationPublisher(context, notificationsAllowedOverride = { allowed })
        val specA = specFor(sessionKey = "sess-gate-a", runKey = "run-gate-a", stage = AgentLiveStage.THINKING)
        val piAInput = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specA.jumpTarget))
        assertTrue(gatedPublisher.publish(specA, piAInput))
        val notifA = waitForPostedNotification { it.contentIntent != null }
        val piA = requireNotNull(notifA.contentIntent)

        allowed = false
        val specB = specFor(sessionKey = "sess-gate-b", runKey = "run-gate-b", stage = AgentLiveStage.TOOL)
        val piBInput = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specB.jumpTarget))
        assertFalse(gatedPublisher.publish(specB, piBInput))
        waitUntilNotificationGone()
        assertPendingIntentCancelled("Dismissed route A after notifications disabled", piA)
        assertPendingIntentCancelled("Rejected route B while notifications disabled", piBInput)
        assertTrue(
            manager.activeNotifications.none { it.id == AgentProgressNotificationPublisher.NOTIFICATION_ID },
        )
    }

    @Test
    fun accountSwitchRejectsActiveRouteAndDismissCancelsPendingIntent() {
        grantNotifications()
        val specB = specFor(sessionKey = "sess-acct", runKey = "run-acct", stage = AgentLiveStage.WAITING)
        val routeB = requireNotNull(buildAgentProgressJumpRoute(specB.jumpTarget))
        val piBInput = requireNotNull(AgentProgressJumpIntent.createPendingIntent(context, specB.jumpTarget))
        assertTrue(publisher.publish(specB, piBInput))
        val notifB = waitForPostedNotification { it.contentIntent != null }
        val piB = requireNotNull(notifB.contentIntent)

        assertEquals(
            AgentProgressJumpValidation.Rejected("account_or_server_mismatch"),
            validateAgentProgressJumpRoute(
                route = routeB,
                activeAccountId = "acct-other",
                activeServerOrigin = origin,
                authorizedProfiles = setOf(profile),
                isSessionValid = { _, _, _ -> true },
                isExpiredOrDismissed = publisher.isRouteDismissedOrSuperseded(routeB),
            ),
        )

        publisher.dismiss()
        waitUntilNotificationGone()
        assertTrue(publisher.isRouteDismissedOrSuperseded(routeB))
        assertNull(AgentProgressJumpIntent.lookupPendingIntent(context, routeB))
        assertPendingIntentCancelled("Dismissed route B on account switch", piB)
    }

    @Test
    fun ensureChannelUpdatesLocalizedNameWithoutResettingImportance() {
        grantNotifications()
        publisher.ensureChannel(HermesLocale.EN)
        val enChannel = requireNotNull(manager.getNotificationChannel(AgentProgressNotificationPublisher.CHANNEL_ID))
        assertEquals("Live task progress", enChannel.name?.toString())
        assertEquals(AgentProgressCopy.channelDescription(HermesLocale.EN, context), enChannel.description)
        assertEquals(NotificationManager.IMPORTANCE_LOW, enChannel.importance)

        publisher.ensureChannel(HermesLocale.ZH_CN)
        val zhChannel = requireNotNull(manager.getNotificationChannel(AgentProgressNotificationPublisher.CHANNEL_ID))
        assertEquals("任务实时进度", zhChannel.name?.toString())
        assertEquals(AgentProgressCopy.channelDescription(HermesLocale.ZH_CN, context), zhChannel.description)
        assertEquals(NotificationManager.IMPORTANCE_LOW, zhChannel.importance)
    }
}
