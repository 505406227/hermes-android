package app.hermes.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.PowerManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val WALLPAPER_PHOTO_CACHE_CAPACITY = 2
private const val MIN_RENDER_EFFECT_BLUR_PX = 0.5f
private const val MAX_BLUR_VIEWPORT_FRACTION = 0.25f

internal enum class WallpaperBlurMode {
    NONE,
    GPU_RENDER_EFFECT,
}

@Immutable
internal data class WallpaperBlurSpec(
    val mode: WallpaperBlurMode,
    val radiusDp: Dp,
    val animateTransitions: Boolean,
)

/**
 * Maps wallpaper blur strength (`0..4`) to a hardware Android 14+ GPU `RenderEffect` blur radius.
 * - Strength `0` skips offscreen layer allocation completely.
 * - Low-power Battery Saver skips GPU blur on live surfaces (preserving WYSIWYG in editor preview).
 * - Reduced motion keeps full static GPU blur readability with animated transitions disabled.
 */
internal fun resolveWallpaperBlur(
    strength: Int,
    reducedMotion: Boolean = false,
    powerSaveMode: Boolean = false,
    preview: Boolean = false,
): WallpaperBlurSpec {
    val clamped = strength.coerceIn(0, 4)
    val allowMotion = !reducedMotion && !powerSaveMode
    if (clamped == 0 || (powerSaveMode && !preview)) {
        return WallpaperBlurSpec(
            mode = WallpaperBlurMode.NONE,
            radiusDp = 0.dp,
            animateTransitions = allowMotion,
        )
    }
    val radius =
        when (clamped) {
            1 -> 4.dp
            2 -> 9.dp
            3 -> 15.dp
            else -> 22.dp
        }
    return WallpaperBlurSpec(
        mode = WallpaperBlurMode.GPU_RENDER_EFFECT,
        radiusDp = radius,
        animateTransitions = allowMotion,
    )
}

/**
 * Converts [blurDp] to a finite GPU blur radius in pixels, clamped to at most 25% of the shortest
 * surface dimension so compact editor previews remain faithful and `RenderEffect.createBlurEffect`
 * never receives a non-positive or non-finite radius.
 */
internal fun wallpaperBlurRadiusPx(
    blurDp: Dp,
    density: Float,
    targetWidth: Int,
    targetHeight: Int,
): Float {
    if (blurDp <= 0.dp || !density.isFinite() || density <= 0f || targetWidth <= 0 || targetHeight <= 0) {
        return 0f
    }
    val raw = blurDp.value * density
    if (!raw.isFinite() || raw <= 0f) return 0f
    val maxSafe = minOf(targetWidth, targetHeight) * MAX_BLUR_VIEWPORT_FRACTION
    val clamped = minOf(raw, maxSafe)
    return if (clamped >= MIN_RENDER_EFFECT_BLUR_PX && clamped.isFinite()) clamped else 0f
}

internal fun wallpaperEffectiveOpacity(
    style: HermesThemePackSpec,
    dark: Boolean,
): Float = ((style.wallpaperOpacityPercent / 100f) * if (dark) (1f - style.wallpaperDimPercent / 100f) else 1f).coerceIn(0f, 1f)

/**
 * Content-addressed (SHA-256) bounded LRU cache for decoded wallpaper images so blur, crop,
 * opacity, and screen transitions never re-decode or allocate bitmaps on the main thread.
 */
internal class WallpaperPhotoCache<T : Any>(
    private val maxEntries: Int = WALLPAPER_PHOTO_CACHE_CAPACITY,
) {
    init {
        require(maxEntries > 0)
    }

    private val entries =
        object : LinkedHashMap<String, T>(maxEntries + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>?): Boolean = size > maxEntries
        }

    fun get(id: String): T? = synchronized(entries) { entries[id] }

    fun put(
        id: String,
        value: T,
    ) {
        synchronized(entries) {
            entries[id] = value
        }
    }

    fun remove(id: String): T? = synchronized(entries) { entries.remove(id) }

    fun size(): Int = synchronized(entries) { entries.size }

    fun clear() {
        synchronized(entries) {
            entries.clear()
        }
    }
}

private val decodedWallpaperPhotos = WallpaperPhotoCache<ImageBitmap>()

internal fun evictDecodedWallpaperPhoto(id: String) {
    decodedWallpaperPhotos.remove(id)
}

@Composable
internal fun ReadingDensity(content: @Composable () -> Unit) {
    val base = LocalDensity.current
    val scale = LocalHermesAppearance.current.readingSize.factor
    val adjusted =
        remember(base, scale) {
            if (scale == 1f) base else Density(base.density, base.fontScale * scale)
        }
    CompositionLocalProvider(LocalDensity provides adjusted, content = content)
}

@Composable
internal fun Modifier.readingWallpaper(
    area: HermesWallpaperArea,
    style: HermesThemePackSpec = LocalHermesAppearance.current,
    preview: Boolean = false,
    pending: PendingWallpaper? = null,
): Modifier {
    if ((!preview && !style.shows(area)) || style.wallpaperKind == HermesWallpaperKind.Plain) return this
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.4f
    val opacity = wallpaperEffectiveOpacity(style, dark)
    if (opacity == 0f) return this
    val isPhoto = style.wallpaperKind == HermesWallpaperKind.Photo
    val picture = if (isPhoto) rememberWallPhoto(requireNotNull(style.wallpaperSha256), pending) else null
    val blurSpec =
        if (isPhoto) {
            resolveWallpaperBlur(
                strength = style.wallpaperBlur,
                reducedMotion = rememberReducedMotion(),
                powerSaveMode = rememberPowerSaveMode(),
                preview = preview,
            )
        } else {
            WallpaperBlurSpec(WallpaperBlurMode.NONE, 0.dp, animateTransitions = false)
        }
    // Allocate an offscreen GPU RenderNode layer only when photo blur is actively requested;
    // foreground content draws outside this layer and remains razor-sharp.
    val blurLayer =
        if (isPhoto &&
            picture != null &&
            blurSpec.mode == WallpaperBlurMode.GPU_RENDER_EFFECT
        ) {
            rememberGraphicsLayer()
        } else {
            null
        }
    return drawWithCache {
        val radius = size.maxDimension.coerceAtLeast(1f)
        val mist =
            if (style.wallpaperKind == HermesWallpaperKind.Mist) {
                Brush.radialGradient(
                    colors = listOf(scheme.tertiary, scheme.primary.copy(alpha = 0f)),
                    center = Offset(size.width * .12f, size.height * .16f),
                    radius = radius * .68f,
                )
            } else {
                null
            }
        val light =
            if (style.wallpaperKind == HermesWallpaperKind.Mist) {
                Brush.radialGradient(
                    colors = listOf(scheme.primary, scheme.secondary.copy(alpha = 0f)),
                    center = Offset(size.width * .95f, size.height * .8f),
                    radius = radius * .74f,
                )
            } else {
                null
            }
        val target = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1))
        val crop = picture?.let { wallCrop(it.width, it.height, target.width, target.height, style) }
        val blurRadiusPx =
            if (blurLayer != null && picture != null && crop != null) {
                wallpaperBlurRadiusPx(blurSpec.radiusDp, density, target.width, target.height)
            } else {
                0f
            }
        val activeBlurLayer =
            if (blurLayer != null && picture != null && crop != null && blurRadiusPx > 0f && !blurLayer.isReleased) {
                blurLayer.clip = true
                blurLayer.alpha = opacity
                blurLayer.renderEffect =
                    RenderEffect
                        .createBlurEffect(blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP)
                        .asComposeRenderEffect()
                blurLayer.record(
                    density = this,
                    layoutDirection = layoutDirection,
                    size = target,
                ) {
                    drawImage(
                        image = picture,
                        srcOffset = IntOffset(crop.x, crop.y),
                        srcSize = IntSize(crop.width, crop.height),
                        dstSize = target,
                        filterQuality = FilterQuality.Medium,
                    )
                }
                blurLayer
            } else {
                if (blurLayer != null && !blurLayer.isReleased) {
                    blurLayer.renderEffect = null
                }
                null
            }
        onDrawBehind {
            when (style.wallpaperKind) {
                HermesWallpaperKind.Plain -> Unit
                HermesWallpaperKind.Mist -> {
                    if (mist != null) drawRect(mist, alpha = opacity)
                    if (light != null) drawRect(light, alpha = opacity)
                }
                HermesWallpaperKind.Photo ->
                    if (activeBlurLayer != null && !activeBlurLayer.isReleased) {
                        drawLayer(activeBlurLayer)
                    } else if (picture != null && crop != null) {
                        drawImage(
                            picture,
                            srcOffset = IntOffset(crop.x, crop.y),
                            srcSize = IntSize(crop.width, crop.height),
                            dstSize = target,
                            alpha = opacity,
                            filterQuality = FilterQuality.Medium,
                        )
                    }
            }
        }
    }
}

@Composable
private fun rememberPowerSaveMode(): Boolean {
    val context = LocalContext.current.applicationContext
    val powerManager = remember(context) { runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull() }
    var powerSave by remember(powerManager) {
        mutableStateOf(runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false))
    }
    DisposableEffect(context, powerManager) {
        if (powerManager == null) {
            onDispose { }
        } else {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        ctx: Context?,
                        intent: Intent?,
                    ) {
                        if (intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                            powerSave = runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
                        }
                    }
                }
            val registered =
                runCatching {
                    context.registerReceiver(
                        receiver,
                        IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                        Context.RECEIVER_NOT_EXPORTED,
                    )
                    true
                }.getOrDefault(false)
            powerSave = runCatching { powerManager.isPowerSaveMode }.getOrDefault(false)
            onDispose {
                if (registered) {
                    runCatching { context.unregisterReceiver(receiver) }
                }
            }
        }
    }
    return powerSave
}

@Composable
private fun rememberWallPhoto(
    id: String,
    pending: PendingWallpaper?,
): ImageBitmap? {
    if (!wallKey.matches(id)) return null
    val context = LocalContext.current.applicationContext
    val matchingPending = pending?.takeIf { it.id == id }
    val cached =
        if (matchingPending == null) {
            remember(context, id) {
                if (context.wallpaperImages().contains(id)) {
                    decodedWallpaperPhotos.get(id)
                } else {
                    evictDecodedWallpaperPhoto(id)
                    null
                }
            }
        } else {
            null
        }
    if (cached != null) return cached
    // Decoded bitmap is independent of blur/crop/opacity: changing sliders reuses this ImageBitmap.
    return key(context, id, matchingPending) {
        val image by produceState<ImageBitmap?>(null) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        context
                            .wallpaperImages()
                            .bitmap(id, matchingPending)
                            ?.asImageBitmap()
                            ?.also { if (matchingPending == null) decodedWallpaperPhotos.put(id, it) }
                    }.getOrNull()
                }
        }
        image
    }
}
