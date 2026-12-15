package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Only unclaimed leftward drags on the transcript reach this modifier. A rightward
 * drag belongs to the existing sessions drawer. A vertical scroll or selection wins. */
@Composable
internal fun Modifier.openChatSidePanel(open: (() -> Unit)?): Modifier {
    if (open == null) return this
    val launch by rememberUpdatedState(open)
    return semantics {
        customActions = listOf(CustomAccessibilityAction("查看会话活动与产出") { launch(); true })
    }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var travel = 0f
            val start =
                awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                    if (over < 0 && change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                        travel = -over
                        change.consume()
                    }
                } ?: return@awaitEachGesture
            val released =
                horizontalDrag(start.id) {
                    travel -= it.positionChange().x
                    it.consume()
                }
            if (released && travel > minOf(64.dp.toPx(), size.width * .18f)) launch()
        }
    }
}

/** A temporary right-hand drawer, independent of persistent split mode. The chat
 * remains composed and the secondary controls are not mounted until requested. */
@Composable
internal fun ChatSidePanel(
    owner: String,
    enabled: Boolean,
    panes: Set<SplitSecondaryPane>,
    secondary: @Composable (SplitSecondaryPane, () -> Unit) -> Unit,
    content: @Composable (open: (() -> Unit)?, covering: Boolean) -> Unit,
) {
    val drawer = key(owner) { rememberDrawerState(DrawerValue.Closed) }
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val pageOrder = listOf(SplitSecondaryPane.SUBAGENT, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.CRON).filter { it in panes }
    val available = enabled && pageOrder.isNotEmpty()
    val covering = drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed || drawer.isAnimationRunning
    var chosen by remember(owner) { mutableStateOf<SplitSecondaryPane?>(null) }
    val active = chosen?.takeIf { it in pageOrder } ?: pageOrder.firstOrNull()
    val close: () -> Unit = { scope.launch { drawer.close() } }
    LaunchedEffect(drawer, available) { if (!available) drawer.snapTo(DrawerValue.Closed) }
    val open: (() -> Unit)? =
        if (available && !covering) {
            {
                keyboard?.hide()
                scope.launch { drawer.open() }
            }
        } else {
            null
        }
    val original = LocalLayoutDirection.current
    BoxWithConstraints {
        val panelWidth = minOf(420.dp, maxWidth - 30.dp).coerceAtLeast(1.dp)
        // Material's drawer is start-aligned. Mirror its host only, never the text or focus order.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            ModalNavigationDrawer(
                drawerState = drawer,
                gesturesEnabled = covering,
                drawerContent = {
                    CompositionLocalProvider(LocalLayoutDirection provides original) {
                        ModalDrawerSheet(
                            modifier = Modifier.width(panelWidth).fillMaxHeight(),
                            windowInsets = WindowInsets(0, 0, 0, 0),
                            drawerShape = RoundedCornerShape(topStart = 22.dp, bottomStart = 22.dp),
                        ) {
                            if (covering && available && active != null) {
                                Column(Modifier.testTag("chat-side-panel")) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(start = 14.dp, end = 5.dp, top = 8.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        HermesSegmentedControl(
                                            options = pageOrder.map { if (it == SplitSecondaryPane.SUBAGENT) "子代理" else it.label },
                                            selectedIndex = pageOrder.indexOf(active),
                                            onSelect = { chosen = pageOrder[it] },
                                            modifier = Modifier.weight(1f),
                                        )
                                        HermesIconButton(AppIconName.Close, "收起右侧栏", onClick = close)
                                    }
                                    Box(Modifier.weight(1f)) { key(owner, active) { secondary(active, close) } }
                                }
                            }
                        }
                    }
                },
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides original) {
                    Box(if (covering) Modifier.clearAndSetSemantics {} else Modifier) { content(open, covering) }
                }
            }
        }
        BackHandler(enabled = covering) { close() }
    }
}
