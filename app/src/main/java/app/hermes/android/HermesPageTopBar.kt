package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesTopBar

@Composable
internal fun navigationBackLabel(): String =
    when (LocalHermesLocale.current) {
        HermesLocale.SYSTEM, HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR ->
            stringResource(R.string.navigate_back)
        else -> stringResource(R.string.parity_top_back)
    }

@Composable
internal fun HermesPageTopBar(
    title: String,
    onBack: () -> Unit,
    backEnabled: Boolean = true,
    action: @Composable () -> Unit = {},
) {
    HermesTopBar(
        title,
        navigation = {
            HermesIconTouchButton(
                HermesIcon.Back,
                navigationBackLabel(),
                onBack,
                enabled = backEnabled,
                iconSize = 24.dp,
            )
        },
        trailingExtra = { action() },
    )
}
