package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfAppSemanticYieldTest {
    private val selfPkg = "app.hermes.android"
    private val systemUiPkg = "com.android.systemui"
    private val targetPkg = "com.android.chrome"

    @Test
    fun bannerUnmountScrollAfterResumeIsIgnoredWhenTapPrecededOrMatchedResume() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L

        assertTrue(
            shouldIgnoreSelfAppSemanticEvent(
                kind = SemanticInteractionKind.Scroll,
                eventPkg = selfPkg,
                selfPkg = selfPkg,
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
                nowUptimeMs = resumeAt + 16L,
                resumeClickGraceUntilMs = graceUntil,
                lastResumeAtMs = resumeAt,
                lastSelfAppInteractionAtMs = resumeAt,
            ),
        )
    }

    @Test
    fun untouchedStreamingScrollAndTextChangeInSelfAppAreIgnored() {
        for (kind in listOf(SemanticInteractionKind.Scroll, SemanticInteractionKind.TextChange)) {
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = 5_000L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = 0L,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = 15_000L,
                    resumeClickGraceUntilMs = 10_250L,
                    lastResumeAtMs = 10_000L,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
        }
    }

    @Test
    fun postResumeSelfAppInteractionWithinWindowAllowsPause() {
        val resumeAt = 10_000L
        val interactionAt = resumeAt + 300L
        for (kind in listOf(SemanticInteractionKind.Scroll, SemanticInteractionKind.TextChange)) {
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = interactionAt,
                    resumeClickGraceUntilMs = resumeAt + 250L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = interactionAt,
                ),
            )
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = interactionAt + 500L,
                    resumeClickGraceUntilMs = resumeAt + 250L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = interactionAt,
                ),
            )
        }
    }

    @Test
    fun interactionBeforeFirstResumeAllowsSelfAppPauseWithinWindow() {
        for (kind in listOf(SemanticInteractionKind.Scroll, SemanticInteractionKind.TextChange)) {
            assertFalse(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = 5_020L,
                    resumeClickGraceUntilMs = 0L,
                    lastResumeAtMs = 0L,
                    lastSelfAppInteractionAtMs = 5_000L,
                ),
            )
        }
    }

    @Test
    fun staleAndFutureSelfAppInteractionsRemainIgnored() {
        val resumeAt = 10_000L
        val interactionAt = 11_000L
        for (kind in listOf(SemanticInteractionKind.Scroll, SemanticInteractionKind.TextChange)) {
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = interactionAt + 501L,
                    resumeClickGraceUntilMs = resumeAt + 250L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = interactionAt,
                ),
            )
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = kind,
                    eventPkg = selfPkg,
                    selfPkg = selfPkg,
                    nowUptimeMs = interactionAt - 1L,
                    resumeClickGraceUntilMs = resumeAt + 250L,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = interactionAt,
                ),
            )
        }
    }

    @Test
    fun selfAppAndSystemUiClicksRespectResumeGraceWindowOnly() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (pkg in listOf(selfPkg, systemUiPkg)) {
            assertTrue(
                shouldIgnoreSelfAppSemanticEvent(
                    kind = SemanticInteractionKind.Click,
                    eventPkg = pkg,
                    selfPkg = selfPkg,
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
                    nowUptimeMs = graceUntil,
                    resumeClickGraceUntilMs = graceUntil,
                    lastResumeAtMs = resumeAt,
                    lastSelfAppInteractionAtMs = 0L,
                ),
            )
        }
    }

    @Test
    fun targetAppAndNullPackageEventsAreNeverIgnored() {
        val resumeAt = 10_000L
        val graceUntil = resumeAt + 250L
        for (pkg in listOf(targetPkg, null)) {
            for (kind in SemanticInteractionKind.entries) {
                assertFalse(
                    shouldIgnoreSelfAppSemanticEvent(
                        kind = kind,
                        eventPkg = pkg,
                        selfPkg = selfPkg,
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
