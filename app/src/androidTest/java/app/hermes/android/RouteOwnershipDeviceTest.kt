package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Use the production upper route gate and provider UI. Every HTTP request terminates here. */
class RouteOwnershipDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun revocationCannotTransferTheOpenProviderPageToAnotherBot() {
        val first = TaskOwner("https://hermes.invalid", "account", 1, 2, "first", 8, 1L to 1L)
        val next = first.copy(profile = "next")
        val roster = mutableStateOf(listOf(first, next))
        val reads = CopyOnWriteArrayList<String>()
        val writes = CopyOnWriteArrayList<String>()
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    if (request.method == "GET") {
                        reads.add(request.url.queryParameter("profile").orEmpty())
                    } else {
                        writes.add(request.method)
                    }
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("Synthetic")
                        .body("{}".toResponseBody())
                        .build()
                }.build()
        val lookup = { id: String -> roster.value.singleOrNull { it.profile == id } }
        val page = ParityRoute.Providers.boundPage(first.profile, false, lookup)
        ui.setContent {
            HermesTheme {
                BoundRoutePage(page, roster.value.first().profile, lookup, false, {}) { selected ->
                    val providers =
                        remember(selected) {
                            ProviderManagementClient("https://hermes.invalid/".toHttpUrl(), client) { selected }
                        }
                    ProviderManagementScreen(providers, selected, onBack = {})
                }
            }
        }
        ui.waitUntil(10_000) { reads.isNotEmpty() }
        ui.runOnIdle { roster.value = listOf(next) }
        ui.waitUntil(10_000) { ui.onAllNodes(hasText(CHANGED_ROUTE_OWNER)).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(CHANGED_ROUTE_OWNER).assertIsDisplayed()
        ui.runOnIdle { roster.value = listOf(first.copy(grant = 9), next) }
        ui.waitForIdle()
        ui.onNodeWithText(CHANGED_ROUTE_OWNER).assertIsDisplayed()
        assertEquals(listOf("first"), reads.toList())
        assertTrue(writes.isEmpty())
    }
}
