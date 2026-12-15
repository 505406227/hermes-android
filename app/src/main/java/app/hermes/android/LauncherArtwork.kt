package app.hermes.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.drawable.toBitmap

@Composable
internal fun LauncherArtwork(size: Dp) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    val image =
        remember(context, resources, configuration) {
            requireNotNull(resources.getDrawable(R.mipmap.ic_launcher_plane, context.theme)).toBitmap(216, 216).asImageBitmap()
        }
    Image(image, contentDescription = null, modifier = Modifier.size(size))
}
