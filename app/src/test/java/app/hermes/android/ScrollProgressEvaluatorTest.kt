package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

class ScrollProgressEvaluatorTest {
    private val pkg = "com.example.shop"
    private val windowId = 7
    private val feedBox = GuideVisualBox(0, 100, 1080, 1900)

    private fun frame(
        els: List<PhoneElement>,
        win: Int = windowId,
        packageName: String = pkg,
    ) = PhoneFrame(win, 0, 0, els, packageName = packageName)

    private fun ev(
        dx: Int = 0,
        dy: Int = 0,
        win: Int = windowId,
        packageName: String? = pkg,
        bounds: GuideVisualBox? = feedBox,
        uptimeMs: Long = 100L,
    ) = ScrollEventFact(uptimeMs, packageName, win, bounds, dx, dy)

    @Test
    fun inPlaceTextReplacementNeverConfirmsWithoutMatchedScrollEvent() {
        val docA = PhoneElement("0.d", PhoneRole.Text, "Chapter 1", "40 200 1040 1600")
        val docB = PhoneElement("0.d", PhoneRole.Text, "Chapter 2", "40 200 1040 1600")
        val before = frame(listOf(docA))
        val after = frame(listOf(docB))

        // Without a matched scroll event, all 4 directions stay Unverifiable.
        for (step in listOf(PhoneStep.Forward, PhoneStep.Backward, PhoneStep.ScrollRight, PhoneStep.ScrollLeft)) {
            assertEquals(
                "expected Unverifiable without scroll event for $step",
                ScrollProgressVerdict.Unverifiable,
                evaluateScrollProgress(before, after, step, feedBox),
            )
        }

        // Positive contrast: target-window and source-matched Forward delta confirms Forward only.
        val fwdEvent = listOf(ev(dx = 0, dy = 420))
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(before, after, PhoneStep.Forward, feedBox, scrollEvents = fwdEvent),
        )
        for (step in listOf(PhoneStep.Backward, PhoneStep.ScrollRight, PhoneStep.ScrollLeft)) {
            assertEquals(
                "expected Unverifiable with Forward delta for $step",
                ScrollProgressVerdict.Unverifiable,
                evaluateScrollProgress(before, after, step, feedBox, scrollEvents = fwdEvent),
            )
        }

        // Mismatched window, package, source bounds, small banner, null bounds, or UNDEFINED (-1) reject.
        val bannerBox = GuideVisualBox(200, 200, 1080, 460)
        val badEvents =
            listOf(
                ev(dy = 420, win = windowId + 1),
                ev(dy = 420, packageName = "com.example.ad"),
                ev(dy = 420, packageName = null),
                ev(dy = 420, bounds = bannerBox),
                ev(dy = 420, bounds = null),
                ev(dx = UNDEFINED_SCROLL_DELTA, dy = UNDEFINED_SCROLL_DELTA),
            )
        for (bad in badEvents) {
            assertEquals(
                "bad event $bad must not confirm Forward",
                ScrollProgressVerdict.Unverifiable,
                evaluateScrollProgress(before, after, PhoneStep.Forward, feedBox, scrollEvents = listOf(bad)),
            )
        }
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.Backward,
                feedBox,
                scrollEvents = listOf(ev(dx = 0, dy = UNDEFINED_SCROLL_DELTA)),
            ),
        )
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.ScrollLeft,
                feedBox,
                scrollEvents = listOf(ev(dx = UNDEFINED_SCROLL_DELTA, dy = 0)),
            ),
        )
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.ScrollRight,
                feedBox,
                scrollEvents = listOf(ev(dx = UNDEFINED_SCROLL_DELTA, dy = 0)),
            ),
        )
    }

    @Test
    fun matchedScrollEventsAreAuthoritativeAgainstStraySecondaryMotion() {
        val toastBefore = PhoneElement("0.t", PhoneRole.Text, "Toast", "40 500 300 560")
        val toastUp = PhoneElement("0.t", PhoneRole.Text, "Toast", "40 460 300 520")
        val before = frame(listOf(toastBefore))
        val after = frame(listOf(toastUp))

        // Cross-axis-dominated matched scroll event must not fall through to secondary element shift.
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.Forward,
                feedBox,
                scrollEvents = listOf(ev(dx = 300, dy = 10)),
            ),
        )

        // Overscroll + bounce canceling to 0 must not fall through to secondary element shift.
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.Forward,
                feedBox,
                scrollEvents = listOf(ev(dy = 20, uptimeMs = 10L), ev(dy = -20, uptimeMs = 20L)),
            ),
        )

        // Opposite-direction matched scroll event vetoes even when stray element shifted.
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                before,
                after,
                PhoneStep.Forward,
                feedBox,
                scrollEvents = listOf(ev(dy = -300)),
            ),
        )

        // Multi-event smooth scroll sums cleanly and confirms even on in-place replacement.
        val docA = PhoneElement("0.d", PhoneRole.Text, "Page 1", "40 200 1040 1600")
        val docB = PhoneElement("0.d", PhoneRole.Text, "Page 2", "40 200 1040 1600")
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(
                frame(listOf(docA)),
                frame(listOf(docB)),
                PhoneStep.Forward,
                feedBox,
                scrollEvents = listOf(ev(dy = 120, uptimeMs = 10L), ev(dy = 180, uptimeMs = 20L)),
            ),
        )

        // Event with primaryDelta=-1 and large crossDelta=300 must not poison sumCross of a valid event.
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(
                frame(listOf(docA)),
                frame(listOf(docB)),
                PhoneStep.Forward,
                feedBox,
                scrollEvents =
                    listOf(
                        ev(dx = 300, dy = UNDEFINED_SCROLL_DELTA, uptimeMs = 5L),
                        ev(dx = 0, dy = 100, uptimeMs = 10L),
                    ),
            ),
        )

        // 5-item replacement without matched scroll event stays Unverifiable; confirms with matched event.
        val pageA =
            (0 until 5).map { i ->
                val top = 220 + i * 300
                PhoneElement("0.p$i", PhoneRole.Button, "Old $i", "40 $top 1040 ${top + 260}")
            }
        val pageB =
            (0 until 5).map { i ->
                val top = 220 + i * 300
                PhoneElement("0.q$i", PhoneRole.Button, "New $i", "40 $top 1040 ${top + 260}")
            }
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(pageA), frame(pageB), PhoneStep.Forward, feedBox),
        )
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(
                frame(pageA),
                frame(pageB),
                PhoneStep.Forward,
                feedBox,
                scrollEvents = listOf(ev(dy = 600)),
            ),
        )
    }

    @Test
    fun rejectsNoiseBouncesTiesAndResizesWhileKeepingRealDisplacement() {
        val card1 = PhoneElement("0.1", PhoneRole.Button, "Product A", "40 500 1040 820")
        val card2 = PhoneElement("0.2", PhoneRole.Button, "Product B", "40 860 1040 1180")
        val card3 = PhoneElement("0.3", PhoneRole.Button, "Product C", "40 1220 1040 1540")
        val timer10 = PhoneElement("0.4", PhoneRole.Text, "00:10", "40 140 220 188")
        val timer09 = PhoneElement("0.4", PhoneRole.Text, "00:09", "40 140 220 188")
        val bannerA = PhoneElement("0.5", PhoneRole.Button, "Banner 1", "200 200 1080 460")
        val bannerShiftedX = PhoneElement("0.5", PhoneRole.Button, "Banner 1", "0 200 880 460")

        // Countdown & horizontal banner drift never confirm vertical scroll.
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                frame(listOf(timer10, card1, card2, card3)),
                frame(listOf(timer09, card1, card2, card3)),
                PhoneStep.Forward,
                feedBox,
            ),
        )
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                frame(listOf(bannerA, card1, card2)),
                frame(listOf(bannerShiftedX, card1, card2)),
                PhoneStep.Forward,
                feedBox,
            ),
        )

        // Exact 1:1 forward/reverse tie stays Unverifiable.
        val fwdBefore = PhoneElement("0.f", PhoneRole.Button, "Fwd", "40 500 400 600")
        val fwdAfter = PhoneElement("0.f", PhoneRole.Button, "Fwd", "40 460 400 560")
        val revItemBefore = PhoneElement("0.r", PhoneRole.Button, "Rev", "40 800 400 900")
        val revItemAfter = PhoneElement("0.r", PhoneRole.Button, "Rev", "40 840 400 940")
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(
                frame(listOf(fwdBefore, revItemBefore)),
                frame(listOf(fwdAfter, revItemAfter)),
                PhoneStep.Forward,
                feedBox,
            ),
        )

        // Reverse-dominated bounce with 1 small upward toast returns Unverifiable.
        val revBefore =
            listOf(
                PhoneElement("0.r1", PhoneRole.Button, "Card 1", "40 300 1040 500"),
                PhoneElement("0.r2", PhoneRole.Button, "Card 2", "40 540 1040 740"),
                PhoneElement("0.r3", PhoneRole.Button, "Card 3", "40 780 1040 980"),
                PhoneElement("0.up", PhoneRole.Text, "Toast", "40 1600 300 1640"),
            )
        val revAfter =
            listOf(
                PhoneElement("0.r1", PhoneRole.Button, "Card 1", "40 360 1040 560"),
                PhoneElement("0.r2", PhoneRole.Button, "Card 2", "40 600 1040 800"),
                PhoneElement("0.r3", PhoneRole.Button, "Card 3", "40 840 1040 1040"),
                PhoneElement("0.up", PhoneRole.Text, "Toast", "40 1560 300 1600"),
            )
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(revBefore), frame(revAfter), PhoneStep.Forward, feedBox),
        )

        // Peeking off-screen tail, full-viewport 4px inset resize, and diagonal cross-axis move reject.
        val peekA = PhoneElement("0.pk", PhoneRole.Text, "Peek A", "40 1890 1040 2900")
        val peekB = PhoneElement("0.pk", PhoneRole.Text, "Peek B", "40 1890 1040 2900")
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(listOf(peekA)), frame(listOf(peekB)), PhoneStep.Forward, feedBox),
        )
        val fullA = PhoneElement("0.fv", PhoneRole.Text, "Body", "0 100 1080 1900")
        val fullB = PhoneElement("0.fv", PhoneRole.Text, "Body", "0 100 1080 1896")
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(listOf(fullA)), frame(listOf(fullB)), PhoneStep.Forward, feedBox),
        )
        val diagA = PhoneElement("0.dg", PhoneRole.Button, "Tile", "100 500 400 700")
        val diagB = PhoneElement("0.dg", PhoneRole.Button, "Tile", "120 490 420 690")
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(listOf(diagA)), frame(listOf(diagB)), PhoneStep.Forward, feedBox),
        )

        // Clipped top-edge shift confirms.
        val clipBefore = PhoneElement("0.cl", PhoneRole.Button, "Long Card", "40 102 1040 420")
        val clipAfter = PhoneElement("0.cl", PhoneRole.Button, "Long Card", "40 100 1040 360")
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(frame(listOf(clipBefore)), frame(listOf(clipAfter)), PhoneStep.Forward, feedBox),
        )

        // Noisy vertical list scroll and horizontal carousel shift confirm.
        val card1Up = PhoneElement("0.1", PhoneRole.Button, "Product A", "40 460 1040 780")
        val card2Up = PhoneElement("0.2", PhoneRole.Button, "Product B", "40 820 1040 1140")
        val stickyHeader = PhoneElement("0.hdr", PhoneRole.Text, "Header", "0 100 1080 180")
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(
                frame(listOf(stickyHeader, card1)),
                frame(listOf(stickyHeader, card1Up)),
                PhoneStep.Forward,
                feedBox,
            ),
        )
        val noisyBefore = frame(listOf(timer10, bannerA, card1, card2))
        val noisyAfter = frame(listOf(timer09, bannerShiftedX, card1Up, card2Up))
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(noisyBefore, noisyAfter, PhoneStep.Forward, feedBox),
        )
        val hBox = GuideVisualBox(0, 200, 1080, 460)
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(frame(listOf(bannerA)), frame(listOf(bannerShiftedX)), PhoneStep.ScrollRight, hBox),
        )
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(frame(listOf(bannerShiftedX)), frame(listOf(bannerA)), PhoneStep.ScrollLeft, hBox),
        )
    }

    @Test
    fun duplicateLabelBandsHandleReorderJitterAndStackedScroll() {
        val hBox = GuideVisualBox(0, 0, 1080, 1900)

        // 11 identical buttons sharing primaryStart (left=880), reversed in after -> NoProgress.
        val col11 =
            (0 until 11).map { i ->
                val top = 100 + i * 100
                PhoneElement("0.p$i", PhoneRole.Button, "+", "880 $top 960 ${top + 60}")
            }
        assertEquals(
            ScrollProgressVerdict.NoProgress,
            evaluateScrollProgress(frame(col11), frame(col11.reversed()), PhoneStep.ScrollRight, hBox),
        )

        // 6 identical buttons sharing left=880 jittered -2px to left=878 -> NoProgress.
        val col6 = col11.take(6)
        val col6Jitter =
            (0 until 6).map { i ->
                val top = 100 + i * 100
                PhoneElement("0.p$i", PhoneRole.Button, "+", "878 $top 958 ${top + 60}")
            }
        assertEquals(
            ScrollProgressVerdict.NoProgress,
            evaluateScrollProgress(frame(col6), frame(col6Jitter), PhoneStep.ScrollRight, hBox),
        )

        // 5 stationary + 10 stacked identical buttons scrolling right (left 400 -> 360) -> Confirmed.
        val stationary5 =
            (0 until 5).map { i ->
                val top = 100 + i * 100
                PhoneElement("0.s$i", PhoneRole.Button, "+", "100 $top 180 ${top + 60}")
            }
        val stack10Before =
            (0 until 10).map { i ->
                val top = 100 + i * 100
                PhoneElement("0.m$i", PhoneRole.Button, "+", "400 $top 480 ${top + 60}")
            }
        val stack10After =
            (0 until 10).map { i ->
                val top = 100 + i * 100
                PhoneElement("0.m$i", PhoneRole.Button, "+", "360 $top 440 ${top + 60}")
            }
        assertEquals(
            ScrollProgressVerdict.Confirmed,
            evaluateScrollProgress(
                frame(stationary5 + stack10Before),
                frame(stationary5 + stack10After),
                PhoneStep.ScrollRight,
                hBox,
            ),
        )

        // 3 duplicate-label reverse bounce stays Unverifiable.
        val dupBefore =
            listOf(
                PhoneElement("0.1", PhoneRole.Button, "加入购物车", "40 400 320 480"),
                PhoneElement("0.2", PhoneRole.Button, "加入购物车", "40 700 320 780"),
                PhoneElement("0.3", PhoneRole.Button, "加入购物车", "40 1000 320 1080"),
            )
        val dupBounce =
            listOf(
                PhoneElement("0.1", PhoneRole.Button, "加入购物车", "40 420 320 500"),
                PhoneElement("0.2", PhoneRole.Button, "加入购物车", "40 720 320 800"),
                PhoneElement("0.3", PhoneRole.Button, "加入购物车", "40 1020 320 1100"),
            )
        assertEquals(
            ScrollProgressVerdict.Unverifiable,
            evaluateScrollProgress(frame(dupBefore), frame(dupBounce), PhoneStep.Forward, feedBox),
        )
    }

    @Test
    fun duplicateLabel250ItemsStaysFastAndConfirmed() {
        val count = 250
        val beforeEls =
            (0 until count).map { i ->
                val top = 120 + i * 180
                PhoneElement("0.d$i", PhoneRole.Button, "Same", "40 $top 500 ${top + 120}")
            }
        // Shift -60px (< 90px half-pitch) so nearest-neighbor pairing is unambiguous without a scroll event.
        val afterEls =
            (0 until count).map { i ->
                val top = 60 + i * 180
                PhoneElement("0.d$i", PhoneRole.Button, "Same", "40 $top 500 ${top + 120}")
            }
        val largeBox = GuideVisualBox(0, 0, 1080, 50_000)
        val before = frame(beforeEls)
        val after = frame(afterEls)
        var verdict = ScrollProgressVerdict.Unverifiable
        val elapsedNs =
            measureNanoTime {
                verdict = evaluateScrollProgress(before, after, PhoneStep.Forward, largeBox)
            }
        val elapsedMs = elapsedNs / 1_000_000.0
        println("DUP_250_ELAPSED_MS=$elapsedMs")
        assertEquals(ScrollProgressVerdict.Confirmed, verdict)
        assertTrue("Expected < 1000ms for 250 duplicate-label items, got ${elapsedMs}ms", elapsedMs < 1000.0)
    }
}
