package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class EmptySessionsCleanupDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun routeChangeDiscardsThePreviousCountWithoutDeleting() {
        val target = mutableStateOf(EmptySessionTarget("review", "fixture", 1, 9L, route = 1L))
        val reads = mutableListOf<Long>()
        ui.setContent {
            HermesTheme {
                EmptySessionsCleanupDialog(
                    target = target.value,
                    onCountEmpty = { candidate ->
                        reads += candidate.route
                        Result.success(if (candidate.route == 1L) 2 else 0)
                    },
                    onDeleteEmpty = { _, _ -> throw AssertionError("a previous count is not authority") },
                    onDismiss = {},
                )
            }
        }
        ui.onNodeWithText("确认清理").assertIsDisplayed()
        ui.runOnIdle { target.value = target.value.copy(route = 2L) }
        ui.onNodeWithText("没有可清理的空会话").assertIsDisplayed()
        ui.onNodeWithText("确认清理").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(1L, 2L), reads) }
    }

    @Test fun unknownCleanupOffersAReadOnlyRecountAndNeverCarriesOverThePriorBot() {
        val first = EmptySessionTarget("review", "fixture", 1, 9L)
        val target = mutableStateOf(first)
        val reads = mutableListOf<EmptySessionTarget>()
        val writes = mutableListOf<Pair<EmptySessionTarget, Int>>()
        ui.setContent {
            HermesTheme {
                EmptySessionsCleanupDialog(
                    target = target.value,
                    onCountEmpty = { candidate ->
                        reads += candidate
                        when (reads.size) {
                            1 -> Result.success(2)
                            2 -> Result.failure(ApiException("offline"))
                            else -> Result.success(0)
                        }
                    },
                    onDeleteEmpty = { candidate, count ->
                        writes += candidate to count
                        Result.failure(ApiException("timeout", maybeAccepted = true))
                    },
                    onDismiss = { throw AssertionError("uncertain cleanup cannot dismiss as successful") },
                )
            }
        }
        ui.onNodeWithText("清理空会话 · review").assertIsDisplayed()
        ui.onNodeWithText("执行时符合条件的全部会话", substring = true).assertIsDisplayed()
        ui.onNodeWithText("确认清理").performClick()
        ui.onNodeWithText("清理结果未确认").assertIsDisplayed()
        ui.onNodeWithText("确认清理").assertDoesNotExist()
        ui.onNodeWithText("重新统计").performClick()
        ui.onNodeWithText("暂时无法统计空会话").assertIsDisplayed()
        ui.onNodeWithText("确认清理").assertDoesNotExist()
        val other = first.copy(profile = "next", grant = 10L)
        ui.runOnIdle { target.value = other }
        ui.onNodeWithText("清理空会话 · next").assertIsDisplayed()
        ui.onNodeWithText("没有可清理的空会话").assertIsDisplayed()
        ui.onNodeWithText("确认清理").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(first, first, other), reads)
            assertEquals(listOf(first to 2), writes)
        }
    }
}
