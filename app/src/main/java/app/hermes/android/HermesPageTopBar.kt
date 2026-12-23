package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesTopBar

@Composable
internal fun HermesPageTopBar(
    title: String,
    onBack: () -> Unit,
    backEnabled: Boolean = true,
    action: @Composable () -> Unit = {},
) {
    HermesTopBar(
        title,
        modifier = Modifier.foldedHeader(),
        navigation = {
            HermesIconTouchButton(
                HermesIcon.Back,
                stringResource(R.string.navigate_back),
                onBack,
                enabled = backEnabled,
                iconSize = 24.dp,
            )
        },
        trailingExtra = { action() },
    )
}
