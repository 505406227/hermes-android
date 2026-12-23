package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.hermes.android.designsystem.HermesMotionTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.File

// Pages and the closed drawer stay composed to retain scroll positions, even when completely covered.
internal val LocalAvatarPageVisible = compositionLocalOf { true }

/** The caller owns the status label and dot. Remote members never inherit the same-named local Bot's photo. */
@Composable
internal fun BotAvatar(
    botKey: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    bitmap: Bitmap? = null,
    working: Boolean = false,
    isRemote: Boolean = false,
    contentDescription: String? = null,
) {
    val directory = LocalAvatarDirectory.current
    val local =
        botKey?.takeIf {
            !isRemote && it.isNotBlank() && (directory == null || directory.avatarGrant(it) != null)
        }
    val photo = local?.let { bitmap ?: directory?.avatars?.get(it) }?.takeUnless { it.isRecycled }
    val book = LocalAvatarBook.current
    val choice = if (book != null && local != null) book.choice(local) else null
    val label = contentDescription
    Box(
        modifier.size(size).clip(CircleShape).clearAndSetSemantics {
            if (label != null) this.contentDescription = label
        },
    ) {
        val fallback: @Composable () -> Unit = {
            if (photo != null) {
                Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                SmallAvatar(if (isRemote) botKey.orEmpty() else local.orEmpty(), size = size, isRemote = isRemote)
            }
        }
        if (book != null && choice?.idleImage != null) {
            // Discard in-flight decodes and transitions on rebinding, even if both Bots have the same label.
            key(book, local, choice.still, choice.motion) {
                GalleryAvatar(book, choice, working, fallback)
            }
        } else {
            fallback()
        }
    }
}

@Composable
private fun GalleryAvatar(
    book: BotAvatarBook,
    choice: AvatarSettings,
    working: Boolean,
    fallback: @Composable () -> Unit,
) {
    val name = requireNotNull(choice.idleImage)
    var still by remember { mutableStateOf(book.thumbnails.cached(name)) }
    LaunchedEffect(name) {
        if (still == null) still = book.thumbnails.read(name) ?: choice.cover?.takeUnless { it == name }?.let { book.thumbnails.read(it) }
    }
    val base = still
    if (base == null) {
        fallback()
        return
    }
    if (choice.motion.isEmpty() || !LocalAvatarPageVisible.current) {
        Image(base.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        return
    }

    val resources = LocalResources.current
    val idle = remember(resources, base) { base.toDrawable(resources) }
    var visible by remember { mutableStateOf(false) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED) && LocalWindowInfo.current.isWindowFocused
    val reduced = rememberReducedMotion()
    val play = choice.shouldPlay(working, visible, foreground, reduced)
    var frame by remember(play, resources) { mutableStateOf<Drawable?>(null) }
    LaunchedEffect(play, resources) {
        if (!play) return@LaunchedEffect
        try {
            val clip = choice.clip
            if (clip != null) {
                playAvatarClip(File(book.directory, clip)) { frame = it }
            } else {
                while (isActive) {
                    for (slide in choice.motion) {
                        val image = book.thumbnails.read(slide) ?: return@LaunchedEffect
                        frame = image.toDrawable(resources)
                        delay(AVATAR_SLIDE_MILLIS)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing local file never affects the session or its status.
        } finally {
            frame = null
        }
    }
    AndroidView(
        factory = ::AvatarImageView,
        modifier = Modifier.fillMaxSize().onVisibilityChanged(minFractionVisible = 0.01f) { visible = it },
        onRelease = { it.clear() },
        update = { it.show(frame ?: idle, fade = visible && foreground && !reduced && (choice.clip == null || !play)) },
    )
}

/** Owns the platform drawable callback only while attached. A stopped clip can fade into its static photo. */
@android.annotation.SuppressLint("AppCompatCustomView") // Compose hosts a framework drawable on API 34+, without an AppCompat theme.
internal class AvatarImageView(
    context: Context,
) : ImageView(context) {
    private var current: Drawable? = null
    private var shown = false
    private val finishFade = Runnable { setImageDrawable(current) }

    init {
        scaleType = ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipToOutline = true
        outlineProvider =
            object : ViewOutlineProvider() {
                override fun getOutline(
                    view: View,
                    outline: Outline,
                ) = outline.setOval(0, 0, view.width, view.height)
            }
    }

    fun show(
        next: Drawable,
        fade: Boolean,
    ) {
        val previous = current
        if (previous === next) {
            if (!fade && drawable is TransitionDrawable) finishTransition()
            return
        }
        removeCallbacks(finishFade)
        (previous as? Animatable)?.stop()
        current = next
        if (fade && shown && previous != null && next !is Animatable) {
            val crossfade = TransitionDrawable(arrayOf(previous, next)).apply { isCrossFadeEnabled = true }
            setImageDrawable(crossfade)
            crossfade.startTransition(HermesMotionTokens.Durations.AvatarFadeMs)
            postDelayed(finishFade, HermesMotionTokens.Durations.AvatarFadeMs + 20L)
        } else {
            setImageDrawable(next)
            if (shown) (next as? Animatable)?.start()
        }
    }

    private fun finishTransition() {
        removeCallbacks(finishFade)
        if (drawable is TransitionDrawable) setImageDrawable(current)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        if (!isVisible) finishTransition()
        val animated = current as? Animatable ?: return
        if (isVisible) animated.start() else animated.stop()
    }

    override fun onDetachedFromWindow() {
        shown = false
        finishTransition()
        (current as? Animatable)?.stop()
        super.onDetachedFromWindow()
    }

    fun clear() {
        removeCallbacks(finishFade)
        (current as? Animatable)?.stop()
        current = null
        setImageDrawable(null)
    }
}
