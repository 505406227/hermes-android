package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PickerQuotaRefreshTest {
    private val quota = ProviderQuota(1L, false, false, emptyList(), emptyList(), null)

    @Test fun aLateReplyCannotOverwriteAnotherNonemptyProviderSet() =
        runTest {
            val generation = MutableStateFlow(7L)
            val release = CompletableDeferred<Unit>()
            val reads = mutableListOf<Set<String>>()
            var visible: PickerQuotaPage? = null

            fun show(names: Set<String>) =
                launch {
                    collectPickerQuota(names, generation, { true }, { requested ->
                        reads += requested
                        if ("alpha" in requested) withContext(NonCancellable) { release.await() }
                        PickerQuotaPage(7L, mapOf("alpha" to quota, "beta" to quota))
                    }) { visible = it }
                }
            val first = show(setOf("alpha"))
            runCurrent()
            first.cancel()
            val second = show(setOf("beta"))
            runCurrent()
            assertEquals(setOf("beta"), visible!!.providers.keys)
            release.complete(Unit)
            runCurrent()
            assertEquals(setOf("beta"), visible!!.providers.keys)
            assertEquals(listOf(setOf("alpha"), setOf("beta")), reads)
            first.join()
            second.cancelAndJoin()
        }

    @Test fun openingTheFirstSocketDoesNotTriggerASecondReadAndReconnectReadsOnce() =
        runTest {
            val generation = MutableStateFlow(0L)
            val reads = mutableListOf<Long>()
            var visible: PickerQuotaPage? = null
            val job =
                launch {
                    collectPickerQuota(setOf("alpha"), generation, { true }, {
                        if (generation.value == 0L) generation.value = 5L
                        reads += generation.value
                        PickerQuotaPage(generation.value, mapOf("alpha" to quota))
                    }) { visible = it }
                }
            runCurrent()
            assertEquals(listOf(5L), reads)
            generation.value = 0
            runCurrent()
            assertTrue(visible!!.providers.isEmpty())
            assertTrue(visible!!.issue!!.contains("断开"))
            generation.value = 6L
            runCurrent()
            generation.value = 6L
            runCurrent()
            assertEquals(listOf(5L, 6L), reads)
            assertEquals(6L, visible!!.generation)
            job.cancelAndJoin()
        }

    @Test fun aReplacedConnectionAndRevocationInvalidateItsInFlightResult() =
        runTest {
            val generation = MutableStateFlow(1L)
            val returned = mutableListOf<Long>()
            var allowed = true
            var visible: PickerQuotaPage? = null
            val job =
                launch {
                    collectPickerQuota(setOf("alpha"), generation, { allowed }, {
                        val active = generation.value
                        if (active == 1L) generation.value = 2L
                        PickerQuotaPage(active, mapOf("alpha" to quota))
                    }) {
                        visible = it
                        if (it != null && it.providers.isNotEmpty()) returned += it.generation
                    }
                }
            runCurrent()
            assertEquals(listOf(2L), returned)
            allowed = false
            generation.value = 3L
            runCurrent()
            assertTrue(visible!!.providers.isEmpty())
            assertTrue(visible!!.issue!!.contains("权限"))
            assertEquals(listOf(2L), returned)
            job.cancelAndJoin()
            collectPickerQuota(emptySet(), generation, { true }, { error("no request") }) { fail() }
        }
}
