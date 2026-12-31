package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalMaterial3Api::class)
@RunWith(AndroidJUnit4::class)
class ModalBottomSheetScrollDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun scrollableModalBottomSheetReachesFinalItemAndDismissesAtNormalAndLargeFontScales() {
        val open = mutableStateOf(true)
        val fontScale = mutableStateOf(1.0f)
        val dismissCalled = mutableStateOf(false)
        val activeSheetState = mutableStateOf<SheetState?>(null)
        var hideSheet: (() -> Unit)? = null

        ui.setContent {
            val baseDensity = LocalDensity.current
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale.value)) {
                MaterialTheme {
                    if (open.value) {
                        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                        activeSheetState.value = sheetState
                        hideSheet = {
                            scope.launch {
                                sheetState.hide()
                                if (!sheetState.isVisible) {
                                    dismissCalled.value = true
                                    open.value = false
                                }
                            }
                        }
                        ModalBottomSheet(
                            onDismissRequest = {
                                dismissCalled.value = true
                                open.value = false
                            },
                            sheetState = sheetState,
                        ) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 16.dp, vertical = 12.dp)
                                        .testTag("sheet-scroll-body"),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                for (i in 1..24) {
                                    Text(
                                        text = "Sheet item $i",
                                        modifier = Modifier.fillMaxWidth().testTag("sheet-item-$i"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        ui.onNodeWithTag("sheet-item-24").performScrollTo().assertIsDisplayed()

        ui.runOnIdle {
            fontScale.value = 1.75f
        }
        ui.onNodeWithTag("sheet-item-24").performScrollTo().assertIsDisplayed()

        ui.runOnIdle {
            hideSheet?.invoke()
        }
        ui.waitUntil(timeoutMillis = 5_000) {
            dismissCalled.value && !open.value && activeSheetState.value?.isVisible != true
        }
        ui.onAllNodesWithTag("sheet-scroll-body").assertCountEquals(0)
        assertFalse(open.value)
    }
}
