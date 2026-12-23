package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.core.view.children
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.LocalHermesReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

// Two 2x2 frames (red, blue) without a loop extension. The player must loop even after the original ends.
internal fun avatarTestGif(): ByteArray {
    val header = "GIF89a".encodeToByteArray() + byteArrayOf(2, 0, 2, 0, -128, 0, 0, -1, 0, 0, 0, 0, -1)
    val block = byteArrayOf(33, -7, 4, 0, 28, 0, 0, 0, 44, 0, 0, 0, 0, 2, 0, 2, 0, 0, 2, 4)
    val red = block + byteArrayOf(4, 65, 16, 5, 0)
    val blue = block + byteArrayOf(12, -61, 48, 5, 0)
    return header + red + blue + 59.toByte()
}

/** All pixels are generated here. These tests never request permission to read the user's gallery. */
@RunWith(AndroidJUnit4::class)
class AvatarDeviceTest {
    // Compose tests run on a virtual clock. Drive the host scale separately from the in-app preference.
    private val systemMotion =
        object : MotionDurationScale {
            override var scaleFactor by mutableFloatStateOf(1f)
        }

    @get:Rule val ui = createComposeRule(ComposeUiTestConfig(effectContext = systemMotion))

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-${UUID.randomUUID()}"
    private val root = File(context.cacheDir, "composer-camera/$name").apply { check(mkdirs()) }
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val directory = File(root, "copies")
    private val book = BotAvatarBook(prefs, directory)
    private val bot = "garden"

    @After
    fun cleanUp() {
        context.deleteSharedPreferences(name)
        root.deleteRecursively()
    }

    private fun fixture(
        filename: String,
        bytes: ByteArray,
    ): Uri {
        val file = File(root, filename).apply { writeBytes(bytes) }
        return FileProvider.getUriForFile(context, "${context.packageName}.composer", file)
    }

    private fun png(color: Int) =
        fixture(
            "$color.png",
            avatarPng(Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }),
        )

    private fun gif() = fixture("two.gif", avatarTestGif())

    private fun webp(): Uri {
        fun n(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte(), 0)

        fun chunk(
            type: String,
            payload: ByteArray,
        ) = type.encodeToByteArray() + n(payload.size) + 0.toByte() + payload

        fun frame(color: Int): ByteArray {
            val tile = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            val stream = ByteArrayOutputStream()
            check(tile.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, stream))
            val info = n(0) + n(0) + n(31) + n(31) + n(280) + 2.toByte()
            // A platform encoder can include VP8X and color profiles. ANMF only accepts the pixel chunk for this opaque tile.
            val still = stream.toByteArray()
            val input = ByteBuffer.wrap(still).order(ByteOrder.LITTLE_ENDIAN)
            input.position(12)
            while (input.remaining() >= 8) {
                val start = input.position()
                val type = still.decodeToString(start, start + 4)
                val length = input.getInt(start + 4)
                val end = start + 8 + length + (length and 1)
                if (type == "VP8 " || type == "VP8L") return chunk("ANMF", info + still.copyOfRange(start, end))
                input.position(end)
            }
            error("Encoder returned no image data")
        }

        val canvas = chunk("VP8X", byteArrayOf(2, 0, 0, 0) + n(31) + n(31))
        val setup = "WEBP".encodeToByteArray() + canvas + chunk("ANIM", ByteArray(6))
        return fixture("two.webp", chunk("RIFF", setup + frame(Color.RED) + frame(Color.BLUE)))
    }

    private fun save(
        dynamic: Boolean,
        vararg selections: Uri,
    ) = runBlocking(Dispatchers.Main) {
        book.update(bot) { select(context, it, selections.toList(), dynamic) }
    }

    private fun View.player(): AvatarImageView? =
        when (this) {
            is AvatarImageView -> this
            is ViewGroup -> children.firstNotNullOfOrNull { it.player() }
            else -> null
        }

    private fun awaitColor(
        red: Boolean = false,
        blue: Boolean = false,
    ) {
        ui.waitUntil(6_000L) {
            val pixels = ui.onNodeWithTag("avatar").captureToImage().toPixelMap()
            val pixel = pixels[pixels.width / 2, pixels.height / 2]
            when {
                red -> pixel.red > 0.8 && pixel.blue < 0.2 && pixel.green < 0.2
                blue -> pixel.blue > 0.8 && pixel.red < 0.2 && pixel.green < 0.2
                else -> pixel.green > 0.8 && pixel.red < 0.2 && pixel.blue < 0.2
            }
        }
    }

    @Test
    fun gifLoopsAtWorkAndStopsOnIdleReducedMotionOrScroll() = exerciseClip(gif(), "gif")

    @Test
    fun animatedWebpUsesTheSamePlaybackPolicy() = exerciseClip(webp(), "webp")

    private fun exerciseClip(
        uri: Uri,
        extension: String,
    ) {
        save(false, png(Color.GREEN))
        save(true, uri)
        val reopened = BotAvatarBook(prefs, directory)
        val choice = reopened.choice(bot)
        assertEquals(extension, choice.clip?.substringAfterLast('.'))
        assertEquals(AvatarSettings(), reopened.choice("second"))
        val working = mutableStateOf(false)
        val reduce = mutableStateOf(false)
        val remote = mutableStateOf(false)
        lateinit var view: View
        lateinit var scroll: ScrollState
        ui.setContent {
            view = LocalView.current
            scroll = rememberScrollState()
            CompositionLocalProvider(LocalAvatarBook provides reopened, LocalHermesReducedMotion provides reduce.value) {
                Column(Modifier.height(100.dp).verticalScroll(scroll)) {
                    BotAvatar(bot, 72.dp, Modifier.testTag("avatar"), working = working.value, isRemote = remote.value)
                    Spacer(Modifier.height(440.dp))
                }
            }
        }
        ui.onNodeWithTag("avatar").assertHasNoClickAction()
        awaitColor()
        ui.runOnIdle { working.value = true }
        awaitColor(red = true)
        awaitColor(blue = true)
        awaitColor(red = true)
        val started = ui.runOnIdle { view.player()?.drawable }
        assertTrue(started is AnimatedImageDrawable && started.isRunning)
        assertEquals(AnimatedImageDrawable.REPEAT_INFINITE, (started as AnimatedImageDrawable).repeatCount)
        ui.runOnIdle { working.value = false }
        awaitColor()
        assertFalse((started as? Animatable)?.isRunning == true)

        ui.runOnIdle { working.value = true }
        awaitColor(blue = true)
        ui.runOnIdle { reduce.value = true }
        awaitColor()
        ui.runOnIdle { reduce.value = false }
        awaitColor(red = true)
        ui.runOnIdle { systemMotion.scaleFactor = 0f }
        awaitColor()
        ui.runOnIdle { systemMotion.scaleFactor = 1f }
        awaitColor(blue = true)
        val beforeScroll = ui.runOnIdle { view.player()?.drawable }
        ui.runOnIdle { scroll.dispatchRawDelta(scroll.maxValue.toFloat()) }
        ui.waitUntil(5_000L) {
            ui.runOnUiThread { (view.player()?.drawable as? BitmapDrawable)?.bitmap?.getPixel(0, 0) == Color.GREEN }
        }
        assertFalse((beforeScroll as? Animatable)?.isRunning == true)
        ui.runOnIdle { scroll.dispatchRawDelta(-scroll.maxValue.toFloat()) }
        awaitColor(blue = true)
        ui.runOnIdle { remote.value = true }
        ui.runOnIdle { assertNull(view.player()) }
    }

    @Test
    fun orderedSlideshowLoopsAndAlwaysStaticOverridesActivity() {
        save(false, png(Color.GREEN))
        save(true, png(Color.RED), png(Color.BLUE))
        val working = mutableStateOf(false)
        ui.setContent {
            CompositionLocalProvider(LocalAvatarBook provides book) {
                BotAvatar(bot, 72.dp, Modifier.testTag("avatar"), working = working.value)
            }
        }
        awaitColor()
        runBlocking(Dispatchers.Main) { book.update(bot) { it.copy(playback = AvatarPlayback.Always) } }
        awaitColor(red = true)
        ui.mainClock.advanceTimeBy(AVATAR_SLIDE_MILLIS)
        awaitColor(blue = true)
        ui.mainClock.advanceTimeBy(AVATAR_SLIDE_MILLIS)
        awaitColor(red = true)
        ui.runOnIdle { systemMotion.scaleFactor = 0f }
        awaitColor()
        ui.mainClock.advanceTimeBy(AVATAR_SLIDE_MILLIS)
        awaitColor()
        ui.runOnIdle { systemMotion.scaleFactor = 1f }
        awaitColor(red = true)
        ui.runOnIdle { working.value = true }
        runBlocking(Dispatchers.Main) { book.update(bot) { it.copy(playback = AvatarPlayback.Static) } }
        awaitColor()
        ui.mainClock.advanceTimeBy(AVATAR_SLIDE_MILLIS * 2)
        awaitColor()
    }

    @Test
    fun oddCameraDimensionsRemainReadableAsAStillAndAsSlidesAfterReopening() {
        val bytes = ByteArrayOutputStream()
        val original = Bitmap.createBitmap(AVATAR_SIZE * 2 + 1, 259, Bitmap.Config.ARGB_8888)
        original.eraseColor(Color.GREEN)
        assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 94, bytes))
        val picture = fixture("odd.jpg", bytes.toByteArray())
        save(false, picture)
        save(true, picture, png(Color.BLUE))
        val reopened = BotAvatarBook(prefs, directory)
        val selection = reopened.choice(bot)
        for (name in listOf(requireNotNull(selection.still), selection.motion.first())) {
            val image = requireNotNull(runBlocking { reopened.thumbnails.read(name) })
            assertTrue(image.width in 1..AVATAR_SIZE && image.height in 1 until image.width)
            assertTrue(Color.green(image.getPixel(0, 0)) > 220)
        }
    }

    @Test
    fun invalidMotionAndPartialSelectionKeepThePriorPictureAndOriginal() {
        val green = png(Color.GREEN)
        save(false, green)
        val saved = book.choice(bot)
        val broken = fixture("empty.png", byteArrayOf(1, 2, 3))
        val truncated = fixture("cut.gif", avatarTestGif().copyOf(12))
        val invalid = listOf(listOf(green), listOf(truncated), listOf(green, broken), List(MAX_AVATAR_SLIDES + 1) { green })
        for (uris in invalid) {
            assertTrue(runCatching { save(true, *uris.toTypedArray()) }.isFailure)
            assertEquals(saved, BotAvatarBook(prefs, directory).choice(bot))
            assertEquals(saved.files, directory.list().orEmpty().toSet())
        }
        runBlocking(Dispatchers.Main) { book.update(bot) { AvatarSettings() } }
        assertTrue(directory.list().orEmpty().isEmpty())
        assertTrue(requireNotNull(context.contentResolver.openInputStream(green)).use { it.read() } >= 0)
    }

    private class Picker :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry get() = this
        var code = 0
        var multiple = false

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            code = requestCode
            multiple = contract is ActivityResultContracts.PickMultipleVisualMedia
            check(multiple || contract is ActivityResultContracts.PickVisualMedia)
        }
    }

    @Test
    fun settingsSelectPicturesChangeModesAndResetOnlyThisBot() {
        val registry = Picker()
        val store =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected network request") },
                { NativeProfileDirectory(bot, listOf(bot, "second")) },
            )
        runBlocking {
            store.refreshDirectory()
            book.update("second") { select(context, it, listOf(png(Color.BLUE)), false) }
        }
        val other = book.choice("second")
        ui.setContent {
            HermesTheme {
                DisposableEffect(store) { onDispose(store::close) }
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry,
                    LocalAvatarBook provides book,
                    LocalAvatarDirectory provides store,
                ) {
                    ProfileSettingsAvatar(store, book, bot, requireNotNull(store.avatarGrant(bot))) {}
                }
            }
        }

        fun click(title: String) {
            ui.onNodeWithText(title).performScrollTo().performClick()
        }

        fun await(saved: (AvatarSettings) -> Boolean) {
            ui.waitUntil(6_000L) {
                ui.runOnUiThread { saved(book.choice(bot)) } &&
                    runCatching { ui.onNodeWithText("始终静止").assertIsEnabled() }.isSuccess
            }
        }

        ui.onNodeWithContentDescription(bot).assertHasNoClickAction()
        ui.onNodeWithText("当前头像").assertExists()
        ui.onNodeWithText("播放方式").assertExists()
        ui.onNodeWithText("工作时播放").assertIsSelected()
        ui.onNodeWithText("恢复默认头像").assertIsNotEnabled()
        click("静态头像")
        ui.runOnIdle { registry.dispatchResult<Uri?>(registry.code, null) }
        await { it == AvatarSettings() }
        click("静态头像")
        val green = png(Color.GREEN)
        ui.runOnIdle {
            assertFalse(registry.multiple)
            registry.dispatchResult(registry.code, green)
        }
        await { it.still != null }
        val still = requireNotNull(book.choice(bot).still)
        assertTrue(runBlocking { book.thumbnails.read(still) } != null)
        click("动态头像")
        ui.runOnIdle { registry.dispatchResult(registry.code, emptyList<Uri>()) }
        await { it.still == still && it.motion.isEmpty() }
        click("动态头像")
        val clip = gif()
        ui.runOnIdle {
            assertTrue(registry.multiple)
            registry.dispatchResult(registry.code, listOf(clip))
        }
        await { it.clip != null }
        ui.onNodeWithText("GIF").assertExists()
        for (mode in listOf(AvatarPlayback.Always, AvatarPlayback.Static, AvatarPlayback.Working)) {
            click(mode.label)
            await { it.playback == mode }
            ui.onNodeWithText(mode.label).assertIsSelected()
        }
        ui.onNodeWithContentDescription("移除静态头像").performClick()
        await { it.still == null }
        assertNull(book.thumbnails.cached(still))
        ui.onNodeWithText("使用动态头像首帧").assertExists()
        click("恢复默认头像")
        await { it == AvatarSettings() }
        ui.onNodeWithText("恢复默认头像").assertIsNotEnabled()
        assertEquals(other, BotAvatarBook(prefs, directory).choice("second"))
        assertEquals(other.files, directory.list().orEmpty().toSet())
    }
}
