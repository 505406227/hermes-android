package app.hermes.android

import kotlin.math.abs

internal const val MIN_SCROLL_DISPLACEMENT_PX: Int = 4
internal const val UNDEFINED_SCROLL_DELTA: Int = -1
internal const val MIN_SCROLL_EVENT_SOURCE_IOU: Float = 0.5f
internal const val MAX_DUPLICATE_NEIGHBORS: Int = 4
private const val EXACT_PAIRING_GROUP_LIMIT: Int = 32

internal enum class ScrollProgressVerdict {
    Confirmed,
    NoProgress,
    Unverifiable,
}

internal data class ScrollEventFact(
    val uptimeMs: Long,
    val packageName: String?,
    val windowId: Int,
    val sourceBounds: GuideVisualBox?,
    val scrollDeltaX: Int,
    val scrollDeltaY: Int,
)

private data class ScrollItemKey(
    val role: PhoneRole,
    val label: String,
    val fullLabelDigest: String?,
)

private data class IndexedScrollItem(
    val box: GuideVisualBox,
    val key: ScrollItemKey,
)

private data class ScrollPairCandidate(
    val bi: Int,
    val ai: Int,
    val dist: Long,
)

/**
 * Pure scroll-progress evaluator isolated from screen reading, input dispatch, and touch-yield.
 *
 * 1. Primary signal: target-window and source-matched Android scroll event deltas
 *    (`AccessibilityRecord.getScrollDeltaX/Y`). When matched events carry a defined primary delta,
 *    their verdict is authoritative (never falls through to secondary heuristics on bounce/cross-axis).
 * 2. Secondary signal: axis-aligned displacement of matched elements in the target region.
 *
 * In-place text/area replacements, ads, countdowns, and cross-axis motion never confirm scrolling.
 */
internal fun evaluateScrollProgress(
    before: PhoneFrame,
    after: PhoneFrame,
    step: PhoneStep,
    beforeBox: GuideVisualBox? = null,
    afterBox: GuideVisualBox? = beforeBox,
    scrollEvents: List<ScrollEventFact> = emptyList(),
): ScrollProgressVerdict {
    val (vertical, eventSign, itemSign) =
        when (step) {
            PhoneStep.Forward -> Triple(true, 1, -1)
            PhoneStep.Backward -> Triple(true, -1, 1)
            PhoneStep.ScrollRight -> Triple(false, 1, -1)
            PhoneStep.ScrollLeft -> Triple(false, -1, 1)
            else -> return ScrollProgressVerdict.Unverifiable
        }

    // Primary check: target-window and source-matched Android scroll event deltas.
    if (scrollEvents.isNotEmpty() && beforeBox != null && beforeBox.valid) {
        var matchedPrimaryCount = 0
        var sumPrimary = 0L
        var sumCross = 0L
        for (ev in scrollEvents) {
            if (ev.packageName == null || ev.packageName != before.packageName) continue
            if (ev.windowId != before.window) continue
            val src = ev.sourceBounds?.takeIf(GuideVisualBox::valid) ?: continue
            if (guideBoxIoU(src, beforeBox) < MIN_SCROLL_EVENT_SOURCE_IOU) continue
            val primaryDelta = if (vertical) ev.scrollDeltaY else ev.scrollDeltaX
            val crossDelta = if (vertical) ev.scrollDeltaX else ev.scrollDeltaY
            if (primaryDelta == UNDEFINED_SCROLL_DELTA) continue
            matchedPrimaryCount++
            sumPrimary += primaryDelta.toLong()
            if (crossDelta != UNDEFINED_SCROLL_DELTA) {
                sumCross += crossDelta.toLong()
            }
        }
        if (matchedPrimaryCount > 0) {
            val signedPrimary = sumPrimary * eventSign
            return if (signedPrimary >= MIN_SCROLL_DISPLACEMENT_PX &&
                abs(sumCross) * 2L <= abs(sumPrimary)
            ) {
                ScrollProgressVerdict.Confirmed
            } else {
                ScrollProgressVerdict.Unverifiable
            }
        }
    }

    fun primaryStart(b: GuideVisualBox): Int = if (vertical) b.top else b.left

    fun primaryEnd(b: GuideVisualBox): Int = if (vertical) b.bottom else b.right

    fun crossStart(b: GuideVisualBox): Int = if (vertical) b.left else b.top

    fun crossEnd(b: GuideVisualBox): Int = if (vertical) b.right else b.bottom

    fun collect(
        frame: PhoneFrame,
        region: GuideVisualBox?,
    ): List<IndexedScrollItem> =
        frame.elements.mapNotNull { el ->
            if (el.role == PhoneRole.Scroll) return@mapNotNull null
            val b = el.box()?.takeIf(GuideVisualBox::valid) ?: return@mapNotNull null
            if (region != null && !b.intersects(region)) return@mapNotNull null
            IndexedScrollItem(b, ScrollItemKey(el.role, el.label, el.fullLabelDigest))
        }

    fun boxOrder(): Comparator<IndexedScrollItem> =
        compareBy(
            { primaryStart(it.box) },
            { crossStart(it.box) },
            { primaryEnd(it.box) },
            { crossEnd(it.box) },
        )

    fun lowerBoundPrimaryStart(
        sorted: List<IndexedScrollItem>,
        target: Int,
    ): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (primaryStart(sorted[mid].box) < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun boxDistance(
        aBox: GuideVisualBox,
        bBox: GuideVisualBox,
    ): Long =
        abs(primaryStart(aBox).toLong() - primaryStart(bBox).toLong()) +
            abs(primaryEnd(aBox).toLong() - primaryEnd(bBox).toLong()) +
            abs(crossStart(aBox).toLong() - crossStart(bBox).toLong()) +
            abs(crossEnd(aBox).toLong() - crossEnd(bBox).toLong())

    val beforeItems = collect(before, beforeBox)
    val afterItems = collect(after, afterBox)
    if (beforeItems.isEmpty() && afterItems.isEmpty()) return ScrollProgressVerdict.Unverifiable
    if (beforeItems.size == afterItems.size &&
        beforeItems.indices.all { i ->
            beforeItems[i].key == afterItems[i].key && beforeItems[i].box == afterItems[i].box
        }
    ) {
        return ScrollProgressVerdict.NoProgress
    }

    val beforeByKey = LinkedHashMap<ScrollItemKey, ArrayList<IndexedScrollItem>>()
    for (item in beforeItems) {
        beforeByKey.getOrPut(item.key) { ArrayList() }.add(item)
    }
    val afterByKey = LinkedHashMap<ScrollItemKey, ArrayList<IndexedScrollItem>>()
    for (item in afterItems) {
        afterByKey.getOrPut(item.key) { ArrayList() }.add(item)
    }

    var stationaryCount = 0
    var movedOnAxisCount = 0
    var reverseCount = 0
    var offAxisOrReverseCount = 0
    var unmatchedBeforeCount = 0
    var unmatchedAfterCount = 0

    fun classifyPair(
        bBox: GuideVisualBox,
        aBox: GuideVisualBox,
    ) {
        val dStart = primaryStart(aBox).toLong() - primaryStart(bBox).toLong()
        val dEnd = primaryEnd(aBox).toLong() - primaryEnd(bBox).toLong()
        val bothTranslated =
            dStart * itemSign >= MIN_SCROLL_DISPLACEMENT_PX &&
                dEnd * itemSign >= MIN_SCROLL_DISPLACEMENT_PX
        val startPinnedNearEdge =
            beforeBox != null && abs(primaryStart(bBox).toLong() - primaryStart(beforeBox).toLong()) <= 8L
        val endPinnedNearEdge =
            beforeBox != null && abs(primaryEnd(bBox).toLong() - primaryEnd(beforeBox).toLong()) <= 8L
        val pinnedBothEdges = startPinnedNearEdge && endPinnedNearEdge
        val clippedEdgeShift =
            !pinnedBothEdges &&
                (
                    (
                        startPinnedNearEdge &&
                            dEnd * itemSign >= MIN_SCROLL_DISPLACEMENT_PX &&
                            dStart * itemSign >= 0L
                    ) ||
                        (
                            endPinnedNearEdge &&
                                dStart * itemSign >= MIN_SCROLL_DISPLACEMENT_PX &&
                                dEnd * itemSign >= 0L
                        )
                )
        val primaryMag =
            minOf(abs(dStart), abs(dEnd))
                .coerceAtLeast(if (clippedEdgeShift) maxOf(abs(dStart), abs(dEnd)) else 0L)
        val crossMag =
            maxOf(
                abs(crossStart(aBox).toLong() - crossStart(bBox).toLong()),
                abs(crossEnd(aBox).toLong() - crossEnd(bBox).toLong()),
            )
        if ((bothTranslated || clippedEdgeShift) && crossMag * 2L <= primaryMag) {
            movedOnAxisCount++
        } else {
            val movedOpposite =
                dStart * itemSign <= -MIN_SCROLL_DISPLACEMENT_PX &&
                    dEnd * itemSign <= -MIN_SCROLL_DISPLACEMENT_PX
            if (movedOpposite) reverseCount++
            offAxisOrReverseCount++
        }
    }

    val comparator = boxOrder()
    for ((key, bGroup) in beforeByKey) {
        val aGroup = afterByKey.remove(key)
        if (aGroup == null) {
            unmatchedBeforeCount += bGroup.size
            continue
        }
        val matchedB = BooleanArray(bGroup.size)
        val matchedA = BooleanArray(aGroup.size)

        // Pass 0: exact (key, box) multiset matches in O(N), safe for any number of duplicates.
        val exactAfter = HashMap<GuideVisualBox, ArrayDeque<Int>>(aGroup.size)
        for (ai in aGroup.indices) {
            exactAfter.getOrPut(aGroup[ai].box) { ArrayDeque() }.addLast(ai)
        }
        for (bi in bGroup.indices) {
            val queue = exactAfter[bGroup[bi].box] ?: continue
            if (queue.isNotEmpty()) {
                val ai = queue.removeFirst()
                matchedB[bi] = true
                matchedA[ai] = true
                stationaryCount++
            }
        }

        val bAfterExact = ArrayList<IndexedScrollItem>()
        for (bi in bGroup.indices) {
            if (!matchedB[bi]) bAfterExact.add(bGroup[bi])
        }
        val aAfterExact = ArrayList<IndexedScrollItem>()
        for (ai in aGroup.indices) {
            if (!matchedA[ai]) aAfterExact.add(aGroup[ai])
        }
        if (bAfterExact.isEmpty() || aAfterExact.isEmpty()) {
            unmatchedBeforeCount += bAfterExact.size
            unmatchedAfterCount += aAfterExact.size
            continue
        }

        val bSorted = if (bAfterExact.size > 1) bAfterExact.sortedWith(comparator) else bAfterExact
        val aSorted = if (aAfterExact.size > 1) aAfterExact.sortedWith(comparator) else aAfterExact
        val jitterMatchedB = BooleanArray(bSorted.size)
        val jitterMatchedA = BooleanArray(aSorted.size)

        // Pass 1: near-exact (< 4px) stationary matches using a coordinate-range sweep.
        var scanLo = 0
        for (bi in bSorted.indices) {
            val bBox = bSorted[bi].box
            val bStart = primaryStart(bBox).toLong()
            val minStart = bStart - (MIN_SCROLL_DISPLACEMENT_PX - 1)
            val maxStart = bStart + (MIN_SCROLL_DISPLACEMENT_PX - 1)
            while (scanLo < aSorted.size && primaryStart(aSorted[scanLo].box).toLong() < minStart) {
                scanLo++
            }
            var bestAi = -1
            var bestDist = Long.MAX_VALUE
            var ai = scanLo
            while (ai < aSorted.size && primaryStart(aSorted[ai].box).toLong() <= maxStart) {
                if (!jitterMatchedA[ai]) {
                    val aBox = aSorted[ai].box
                    val pDiff =
                        maxOf(
                            abs(primaryStart(aBox).toLong() - bStart),
                            abs(primaryEnd(aBox).toLong() - primaryEnd(bBox).toLong()),
                        )
                    val cDiff =
                        maxOf(
                            abs(crossStart(aBox).toLong() - crossStart(bBox).toLong()),
                            abs(crossEnd(aBox).toLong() - crossEnd(bBox).toLong()),
                        )
                    if (pDiff < MIN_SCROLL_DISPLACEMENT_PX && cDiff < MIN_SCROLL_DISPLACEMENT_PX) {
                        val dist = pDiff + cDiff
                        if (dist < bestDist) {
                            bestDist = dist
                            bestAi = ai
                        }
                    }
                }
                ai++
            }
            if (bestAi >= 0) {
                jitterMatchedB[bi] = true
                jitterMatchedA[bestAi] = true
                stationaryCount++
            }
        }

        // Pass 2: all-pairs greedy pairing for small groups, O(N log N) bounded neighbor pairing for large groups.
        val remB = ArrayList<IndexedScrollItem>()
        for (bi in bSorted.indices) {
            if (!jitterMatchedB[bi]) remB.add(bSorted[bi])
        }
        val remA = ArrayList<IndexedScrollItem>()
        for (ai in aSorted.indices) {
            if (!jitterMatchedA[ai]) remA.add(aSorted[ai])
        }
        if (remB.isEmpty() || remA.isEmpty()) {
            unmatchedBeforeCount += remB.size
            unmatchedAfterCount += remA.size
            continue
        }
        if (remB.size == 1 && remA.size == 1) {
            classifyPair(remB[0].box, remA[0].box)
            continue
        }
        val candidates = ArrayList<ScrollPairCandidate>()
        if (remB.size <= EXACT_PAIRING_GROUP_LIMIT && remA.size <= EXACT_PAIRING_GROUP_LIMIT) {
            for (bi in remB.indices) {
                val bBox = remB[bi].box
                for (ai in remA.indices) {
                    candidates.add(ScrollPairCandidate(bi, ai, boxDistance(remA[ai].box, bBox)))
                }
            }
        } else {
            for (bi in remB.indices) {
                val bBox = remB[bi].box
                val pivot = lowerBoundPrimaryStart(remA, primaryStart(bBox))
                val lo = (pivot - MAX_DUPLICATE_NEIGHBORS).coerceAtLeast(0)
                val hi = (pivot + MAX_DUPLICATE_NEIGHBORS + 1).coerceAtMost(remA.size)
                for (ai in lo until hi) {
                    candidates.add(ScrollPairCandidate(bi, ai, boxDistance(remA[ai].box, bBox)))
                }
                val idxLo = (bi - MAX_DUPLICATE_NEIGHBORS).coerceAtLeast(0)
                val idxHi = (bi + MAX_DUPLICATE_NEIGHBORS + 1).coerceAtMost(remA.size)
                for (ai in idxLo until idxHi) {
                    if (ai < lo || ai >= hi) {
                        candidates.add(ScrollPairCandidate(bi, ai, boxDistance(remA[ai].box, bBox)))
                    }
                }
            }
        }
        candidates.sortBy { it.dist }
        val usedB = BooleanArray(remB.size)
        val usedA = BooleanArray(remA.size)
        var pairedCount = 0
        for (cand in candidates) {
            if (usedB[cand.bi] || usedA[cand.ai]) continue
            usedB[cand.bi] = true
            usedA[cand.ai] = true
            pairedCount++
            classifyPair(remB[cand.bi].box, remA[cand.ai].box)
        }
        unmatchedBeforeCount += remB.size - pairedCount
        unmatchedAfterCount += remA.size - pairedCount
    }
    for (remainingAfter in afterByKey.values) {
        unmatchedAfterCount += remainingAfter.size
    }

    if (movedOnAxisCount == 0 &&
        offAxisOrReverseCount == 0 &&
        unmatchedBeforeCount == 0 &&
        unmatchedAfterCount == 0
    ) {
        return ScrollProgressVerdict.NoProgress
    }
    // Keep >= stationaryCount so 1 sticky header + 1 moving card confirms,
    // while requiring strictly more forward than reverse displacement (no 1:1 ties).
    if (movedOnAxisCount >= 1 &&
        movedOnAxisCount >= stationaryCount &&
        movedOnAxisCount > reverseCount
    ) {
        return ScrollProgressVerdict.Confirmed
    }
    return ScrollProgressVerdict.Unverifiable
}
