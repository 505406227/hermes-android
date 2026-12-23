package app.hermes.android

import androidx.compose.runtime.Composable
import app.hermes.android.designsystem.rememberHermesReducedMotion

/** Shared by Compose views and the animation lifecycle of platform-backed avatar drawables. */
@Composable
internal fun rememberReducedMotion(): Boolean = rememberHermesReducedMotion()
