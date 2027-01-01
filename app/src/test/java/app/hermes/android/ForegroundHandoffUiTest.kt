package app.hermes.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundHandoffUiTest {
    private val owner = MobileGrantSubject("https://phone.invalid", "account", "device", "bot")
    private val pending = ForegroundHandoffItem(owner, 7L, 2, 101L, 1L)

    @Test
    fun aLivePrivateChatForTheOwnerIsTheOnlyDirectDestination() {
        fun route(
            profile: String?,
            livePrivate: Boolean,
        ) = pending.destination(owner, 7L, profile, livePrivate, 100L)
        assertEquals(ForegroundHandoffDestination.CURRENT_CHAT, route("bot", true))
        assertEquals(ForegroundHandoffDestination.PRIVATE_HISTORY, route("other", true))
        assertEquals(ForegroundHandoffDestination.PRIVATE_HISTORY, route(null, true))
        assertEquals(ForegroundHandoffDestination.PRIVATE_HISTORY, route("bot", false))
    }

    @Test
    fun staleNotificationOrDraftedActionCannotTargetANewOwnerOrGeneration() {
        val previousOwners =
            listOf(
                owner.copy(serverOrigin = "https://other.invalid"),
                owner.copy(accountIdentity = "other"),
                owner.copy(deviceId = "other"),
                owner.copy(botProfile = "other"),
            )
        for (stale in previousOwners) {
            assertNull(pending.destination(stale, 7L, "bot", true, 100L))
        }
        assertNull(pending.destination(owner, 6L, "bot", true, 100L))
        assertEquals(
            ForegroundHandoffDestination.CURRENT_CHAT,
            pending.destination(owner.copy(serverOrigin = owner.serverOrigin + "/"), 7L, "bot", true, 100L),
        )
    }

    @Test
    fun aReplacementWithTheSameOwnerAndCountInvalidatesAnEarlierTap() {
        val next = pending.copy(revision = 2L)
        assertNull(next.destination(owner, 7L, "bot", true, 100L, pending))
        assertNull(next.destination(owner, 7L, "other", false, 100L, pending))
        assertEquals(ForegroundHandoffDestination.PRIVATE_HISTORY, next.destination(owner, 7L, "other", false, 100L, next))
    }

    @Test
    fun identicalBotNamesRemainDistinguishableInTheCardAndFilter() {
        val first = SidebarBotFilterOption("bot", "Rose")
        val second = SidebarBotFilterOption("other", "Rose")
        assertEquals("Rose", pending.botLabel(listOf(first)))
        assertEquals("Rose (bot)", pending.botLabel(listOf(first, second)))
    }

    @Test
    fun expiryOrAnEmptySummaryStopsBothRoutes() {
        for (livePrivate in listOf(true, false)) {
            assertNull(pending.destination(owner, 7L, "bot", livePrivate, 101L))
            assertNull(pending.copy(count = 0).destination(owner, 7L, "bot", livePrivate, 100L))
        }
    }

    @Test
    fun historyShowsOnlyPrivateRowsForThisOwner() {
        assertTrue(pending.includesConversation("bot", isRoom = false))
        assertFalse(pending.includesConversation("bot", isRoom = true))
        assertFalse(pending.includesConversation("other", isRoom = false))
        assertFalse(pending.includesConversation(null, isRoom = false))
    }

    @Test
    fun anUnknownCloudSourceAndOldDraftCannotHideTheOpenPrivateChatAction() {
        val local =
            SessionState("old").apply {
                botProfile = "bot"
                sessionId = "old"
                placeholderSid = true
            }
        val summary = MessageSummary("", 1L, 0, MessageStatus.Idle)
        val legacy = SessionSidebarItem("local:old", "旧会话草稿", null, false, 1L, {}, profileName = "bot", hasLocalDraft = true)
        val draft = MessageFeedRow(legacy, summary, null, local)
        val remote = DirectorySession("id", emptySet(), "云端会话", 1L, false, source = "")
        val unknown = SessionSidebarItem("session:id", "云端会话", null, false, 1L, {}, remote, profileName = "bot")
        val history = listOf(draft, MessageFeedRow(unknown, summary, null))
        assertTrue(pending.privateRows(history).isEmpty())
        val staleLabel = unknown.copy(sourceChannel = "desktop")
        assertTrue(pending.privateRows(listOf(MessageFeedRow(staleLabel, summary, null))).isEmpty())
        val native = MessageFeedRow(unknown.copy(directoryEntry = remote.copy(source = "desktop")), summary, null)
        assertEquals(listOf(native), pending.privateRows(history + native))
        assertEquals(2, history.size)
    }

    @Test
    fun onlyAnExplicitRetryAfterTheServerWaitCanRestartReception() {
        var retries = 0
        for (reason in ForegroundHandoffRetryReason.entries - ForegroundHandoffRetryReason.REVIEW_RECEIPT) {
            val failure = ForegroundHandoffFailure(reason, 1_000L)
            val waiting =
                failure.notice(failure.waitMs(500L, 11_100L)) { retries++ }.recovery { error("Unexpected receipt") }
            assertTrue(waiting.message.contains("12 秒"))
            assertNull(waiting.action)
            val before = retries
            val ready = failure.notice(failure.waitMs(1_000L, 0L)) { retries++ }.recovery { error("Unexpected receipt") }
            assertEquals("重试接收", ready.label)
            if (reason == ForegroundHandoffRetryReason.LOGIN || reason == ForegroundHandoffRetryReason.ACCESS) {
                assertTrue(ready.message.contains("本机配对"))
            }
            assertEquals(before, retries)
            ready.action!!.invoke()
            assertEquals(before + 1, retries)
            val inactive = ForegroundHandoffRetry(reason, 0L, null).recovery { error("Unexpected receipt") }
            assertNull(inactive.action)
        }
    }

    @Test
    fun anUnconfirmedResultCanOnlyOpenManualReview() {
        var reviews = 0
        val previous = ForegroundHandoffRetry(ForegroundHandoffRetryReason.REVIEW_RECEIPT, 0L) { error("No replay") }
        val review = previous.recovery { reviews++ }
        assertEquals("核对上次结果", review.label)
        assertEquals(0, reviews)
        review.action!!.invoke()
        assertEquals(1, reviews)
    }

    @Test
    fun losingTheActivePrivateChatOrQueuePreventsBothOldButtons() {
        var current = true
        var opened = 0
        for (reason in listOf(ForegroundHandoffRetryReason.NETWORK, ForegroundHandoffRetryReason.REVIEW_RECEIPT)) {
            val failure = ForegroundHandoffRetry(reason, 0L) { opened++ }
            current = true
            val action = failure.recovery { opened++ }.guarded { current }.action!!
            current = false
            action()
            assertEquals(0, opened)
        }
    }

    @Test
    fun pendingItemsFollowLockAndResumeEvenWhenTheQueueDoesNotChange() {
        var onLock: (() -> Unit)? = null
        var onPresent: (() -> Unit)? = null
        var observer: LifecycleEventObserver? = null
        val screen =
            object : Lifecycle(), LifecycleOwner {
                override val lifecycle: Lifecycle get() = this
                override var currentState = State.RESUMED

                override fun addObserver(observerValue: LifecycleObserver) {
                    observer = observerValue as LifecycleEventObserver
                }

                override fun removeObserver(observerValue: LifecycleObserver) {
                    if (observer === observerValue) observer = null
                }

                fun deliver(event: Event) {
                    currentState = event.targetState
                    observer?.onStateChanged(this, event)
                }
            }
        var open = true
        val lock =
            object : PhoneLock {
                override fun unlocked() = open

                override fun observe(handler: () -> Unit): AutoCloseable {
                    onLock = handler
                    return AutoCloseable { onLock = null }
                }
            }
        var visible = false
        val watch =
            observeHandoffVisibility(
                screen,
                lock,
                observeUserPresent = { handler ->
                    onPresent = handler
                    AutoCloseable { onPresent = null }
                },
            ) { visible = it }
        assertTrue(visible)
        open = false
        onLock!!.invoke()
        assertFalse(visible)
        screen.deliver(Lifecycle.Event.ON_PAUSE)
        screen.deliver(Lifecycle.Event.ON_RESUME)
        onPresent!!.invoke()
        assertFalse(visible)
        open = true
        onPresent!!.invoke()
        assertTrue(visible)
        screen.deliver(Lifecycle.Event.ON_PAUSE)
        onPresent!!.invoke()
        assertFalse(visible)
        screen.deliver(Lifecycle.Event.ON_RESUME)
        assertTrue(visible)
        watch.close()
        assertNull(observer)
        assertNull(onLock)
        assertNull(onPresent)
    }

    @Test
    fun recoveryFenceRejectsLockPauseMobileActionProfileChangeAndStaleRevision() {
        var retried = 0
        var reviewed = 0
        var visible = true
        var hasAccount = true
        var accountReady = true
        var resumed = true
        var unlocked = true
        var mobileActionBusy = false
        var currentProfile: String? = owner.botProfile
        var privateChat = true
        var canShow = true
        var latestItem: ForegroundHandoffItem? = pending

        fun makeRecovery(failure: ForegroundHandoffRetry): HandoffRecovery =
            guardHandoffRecovery(
                item = pending,
                failure = failure,
                onReviewReceipt = { reviewed++ },
                visible = { visible },
                hasDashboardAccount = { hasAccount },
                handoffAccountReady = { accountReady },
                lifecycleResumed = { resumed },
                resultUnlocked = { unlocked },
                hasMobileActionChat = { mobileActionBusy },
                currentSessionProfile = { currentProfile },
                handoffPrivateChat = { privateChat },
                canShowHandoff = { canShow },
                readLatestItem = { latestItem },
            )

        val retryAction =
            makeRecovery(ForegroundHandoffRetry(ForegroundHandoffRetryReason.NETWORK, 0L) { retried++ }).action!!
        val reviewAction =
            makeRecovery(
                ForegroundHandoffRetry(ForegroundHandoffRetryReason.REVIEW_RECEIPT, 0L) { error("No replay") },
            ).action!!

        visible = false
        retryAction()
        visible = true
        hasAccount = false
        retryAction()
        hasAccount = true
        accountReady = false
        retryAction()
        accountReady = true
        resumed = false
        retryAction()
        resumed = true
        unlocked = false
        retryAction()
        unlocked = true
        mobileActionBusy = true
        retryAction()
        mobileActionBusy = false
        currentProfile = "other"
        retryAction()
        currentProfile = owner.botProfile
        privateChat = false
        retryAction()
        privateChat = true
        canShow = false
        retryAction()
        canShow = true
        latestItem = pending.copy(revision = pending.revision + 1L)
        retryAction()
        reviewAction()
        assertEquals(0, retried)
        assertEquals(0, reviewed)

        latestItem = pending
        retryAction()
        reviewAction()
        assertEquals(1, retried)
        assertEquals(1, reviewed)
    }
}
