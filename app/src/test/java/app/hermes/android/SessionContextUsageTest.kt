package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionContextUsageTest {
    private val zh = HermesLocale.ZH_CN
    private val zhRes = TestXmlResources.resourcesFor(zh)
    private val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
    private val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
    private val measured = SessionContextSummary(25, 100, percent = 99)
    private val categories = listOf(ContextCategorySlice("a", "A", 5), ContextCategorySlice("b", "B", 10))

    @Test
    fun missingUsageNeverBorrowsThePlaceholderNumberOrCategoryTotal() {
        for (summary in listOf(measured.copy(usageKnown = false), measured.copy(usedTokens = -1))) {
            val unknown = summary.copy(estimated = true, categories = categories)
            assertNull(unknown.knownUsedTokens)
            assertNull(unknown.usageFraction)
            assertNull(unknown.contextPercentLabel(zh))
            assertEquals("— / 100", unknown.contextTokenCounts(zhRes, zh))
            assertEquals("— / —", unknown.copy(maxTokens = 0).contextTokenCounts(zhRes, zh))
            assertEquals("上下文用量未知 · 容量 100", unknown.toolsUsageLabel(zhRes, zh))
            assertTrue(computeContextBarLayout(unknown).segments.isEmpty())
        }
    }

    @Test
    fun missingWindowKeepsCountsAndNeverDrawsAFullBar() {
        for (capacity in listOf(0L, -1L)) {
            val unknown = measured.copy(maxTokens = capacity)
            assertEquals("25 / —", unknown.contextTokenCounts(zhRes, zh))
            assertEquals("About 25 / —", unknown.copy(estimated = true).contextTokenCounts(enRes, HermesLocale.EN))
            assertNull(unknown.contextPercentLabel(zh))
            assertTrue(computeContextBarLayout(unknown).segments.isEmpty())
            assertTrue(computeContextBarLayout(unknown.copy(categories = categories)).segments.isEmpty())
        }
    }

    @Test
    fun zeroAndEstimatesRemainDistinctAndIgnoreTheRawPercentField() {
        val zero = measured.copy(usedTokens = 0, categories = categories)
        assertEquals("0 / 100", zero.contextTokenCounts(zhRes, zh))
        assertEquals("0%", zero.contextPercentLabel(zh))
        assertTrue(computeContextBarLayout(zero).segments.isEmpty())
        val estimate = measured.copy(estimated = true)
        assertEquals("约 25 / 100", estimate.contextTokenCounts(zhRes, zh))
        assertEquals("≈25%", estimate.contextPercentLabel(zh))
        assertEquals("نحو \u206625 / 100\u2069", estimate.contextTokenCounts(arRes, HermesLocale.AR))
        assertEquals("\u2066≈25%\u2069", estimate.contextPercentLabel(HermesLocale.AR))
        assertEquals("25%", measured.contextPercentLabel(zh))
        assertEquals(
            "12,345 / 67,890",
            measured.copy(usedTokens = 12345, maxTokens = 67890).contextTokenCounts(zhRes, zh),
        )
    }

    @Test
    fun barsRespectMeasuredUsageEvenWhenTheBreakdownIsPartialOrInconsistent() {
        val plain = computeContextBarLayout(measured)
        assertEquals(0.25f, plain.segments.single().weight, 0.0001f)
        val partial = computeContextBarLayout(measured.copy(categories = categories))
        assertEquals(listOf(0.05f, 0.10f), partial.segments.map { it.weight })
        assertEquals(0.10f, partial.uncategorizedWeight, 0.0001f)
        assertEquals(0.75f, partial.remainingWeight, 0.0001f)
        val excess = computeContextBarLayout(measured.copy(usedTokens = 5, categories = categories))
        assertEquals(0.05f, excess.segments.sumOf { it.weight.toDouble() }.toFloat(), 0.0001f)
        assertEquals(0.95f, excess.remainingWeight, 0.0001f)
        val overLimit = measured.copy(usedTokens = 125)
        assertEquals("125 / 100", overLimit.contextTokenCounts(zhRes, zh))
        assertEquals("100%", overLimit.contextPercentLabel(zh))
        assertEquals(0f, computeContextBarLayout(overLimit).remainingWeight, 0.0001f)
    }
}
