package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfAppSemanticYieldTest {
    private val selfPkg = "app.hermes.android"
    private val systemUiPkg = "com.android.systemui"
    private val targetPkg = "com.android.chrome"
    private val interactionWindowMs = PhoneAssistService.SELF_APP_USER_INTERACTION_WINDOW_MS

    @Test
    fun bannerUnmountScrollAfterResumeIsIgnoredWhenTapPrecededOrMatchedResume() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L

        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 16L,
                resumeClickGraceUntilMs = graceUntil,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt - 20L,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 16L,
                resumeClickGraceUntilMs = graceUntil,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt,
            ),
        )
    }

    @Test
    fun untouchedStreamingScrollInSelfAppIsIgnoredOnlyWhenSentinelAttached() {
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 15_000L,
                resumeClickGraceUntilMs = 10_250L,
                lastResumeAtMs = 10_000L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = false,
                nowUptimeMs = 5_000L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = false,
                nowUptimeMs = 10_016L,
                resumeClickGraceUntilMs = 10_250L,
                lastResumeAtMs = 10_000L,
                lastSelfAppInteractionAtMs = 0L,
            ),
        )
    }

    @Test
    fun textChangeInSelfAppIsNeverIgnored() {
        val resumeAt = 1_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = 500L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = 0L,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + 16L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + interactionWindowMs + 1_500L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.TextChange,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    sentinelAttached = sentinelAttached,
                    nowUptimeMs = resumeAt + interactionWindowMs + 1_500L,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = resumeAt + 100L,
                ),
            )
        }
    }

    @Test
    fun postResumeSelfAppScrollInteractionWithinWindowAllowsPause() {
        val resumeAt = 1_000L
        val interactionAt = resumeAt + 2_000L
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + 20L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + interactionWindowMs,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = resumeAt + 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt + 1L,
            ),
        )
    }

    @Test
    fun interactionBeforeFirstResumeAllowsSelfAppScrollPauseWithinWindow() {
        assertFalse(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = 5_020L,
                resumeClickGraceUntilMs = 0L,
                lastResumeAtMs = 0L,
                lastSelfAppInteractionAtMs = 5_000L,
            ),
        )
    }

    @Test
    fun staleAndFutureSelfAppScrollInteractionsRemainIgnored() {
        val resumeAt = 10_000L
        val interactionAt = 11_000L
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt + interactionWindowMs + 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
                sentinelAttached = true,
                nowUptimeMs = interactionAt - 1L,
                resumeClickGraceUntilMs = resumeAt + 250L,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = interactionAt,
            ),
        )
    }

    @Test
    fun selfAppAndSystemUiClicksRespectResumeGraceWindowOnly() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            for (pkg in listOf(selfPkg, systemUiPkg)) {
                assertTrue(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = resumeAt,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = resumeAt + 10L,
                    ),
                )
                assertTrue(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = graceUntil - 1L,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = 0L,
                    ),
                )
                assertFalse(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = SemanticInteractionKind.Click,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
                        sentinelAttached = sentinelAttached,
                        nowUptimeMs = graceUntil,
                        resumeClickGraceUntilMs = graceUntil,
                        lastResumeAtMs = resumeAt,
                        lastSelfAppInteractionAtMs = 0L,
                    ),
                )
            }
        }
    }

    @Test
    fun targetAppEmptyAndNullPackageEventsAreNeverIgnored() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (sentinelAttached in listOf(true, false)) {
            for (pkg in listOf(targetPkg, "", null)) {
                for (kind in SemanticInteractionKind.entries) {
                    assertFalse(
                        shouldIgnoreSelfAppSemanticEvent(
                            kind = kind,
                            eventPkg = pkg,
                            selfPkg = selfPkg,
                            sentinelAttached = sentinelAttached,
                            nowUptimeMs = resumeAt + 16L,
                            resumeClickGraceUntilMs = graceUntil,
                            lastResumeAtMs = resumeAt,
                            lastSelfAppInteractionAtMs = 0L,
                        ),
                    )
                }
            }
        }
    }
}
