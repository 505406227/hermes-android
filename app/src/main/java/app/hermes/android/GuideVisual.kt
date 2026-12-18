package app.hermes.android

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.Display
import androidx.annotation.RequiresApi

@RequiresApi(30)
internal fun guideTapGesture(x: Int, y: Int): GestureDescription {
    // Android rounds each coordinate. Adding a half pixel could move the hit beyond the selection.
    val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    return GestureDescription.Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
        .build()
}
