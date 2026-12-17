package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Rect
import app.hermes.android.gateway.PhoneProtocol
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** No one can send these pixels by opening the editor or tapping the selection itself. */
internal class GuideRegionPreview(
    val text: String,
    val thumbnail: Bitmap,
    val canAttach: Boolean,
    val app: String,
)

/** A selection belongs to one window. It cannot follow the user into another app. */
internal class GuideRegionSession(
    private val service: PhoneAssistService,
    private val client: PhoneTaskControl,
    private val scope: CoroutineScope,
    private val bubble: GuideBubble,
    private val active: () -> Boolean,
    private val imageSupported: () -> Boolean,
    private val instruction: () -> Unit,
    private val update: (String?, Rect?) -> Unit,
    private val finish: (String?, Rect?) -> Unit,
    private val submit: suspend (String, ByteArray?) -> String?,
    private val action: (Boolean) -> Unit,
) {
    private var origin: GuideVisualOwner? = null
    private val visual = GuideVisual(service, client, bubble::covers) {
        origin != null && active() && service.visualOwner(client)?.page == origin?.page
    }
    private val picker = GuideRegionPicker(service, ::choose) { finish(null, null) }
    private var job: Job? = null
    private var pending: GuideVisualFrame? = null
    var preview: GuideRegionPreview? = null
        private set
    val busy get() = origin != null
    val selecting get() = picker.visible
    var watching = false
        private set
    val supported get() = visual.available

    fun begin() {
        val owner = service.visualOwner(client)
        if (owner == null || !active() || !supported || owner.page != service.guideWindow(client)) {
            finish("这一页无法框选", null)
            return
        }
        origin = owner
        if (!picker.open()) finish("这一页无法框选", null)
    }

    fun reset() {
        origin = null
        watching = false
        picker.close()
        job?.cancel()
        job = null
        preview = null
        pending?.close()
        pending = null
    }

    fun checkWindow() {
        if (!busy || client.inInstruction) return
        val owner = service.visualOwner(client)
        if (owner?.page != origin?.page || (picker.visible && owner != origin)) finish(null, null)
    }

    private fun choose(purpose: GuideRegionPurpose, area: Rect) {
        if (!picker.visible) return
        picker.close()
        val owner = origin ?: return
        if (owner != service.visualOwner(client) || !active()) return finish("画面变了，请重新框选", null)
        watching = purpose == GuideRegionPurpose.Watch
        update(if (watching) "在看这块" else "正在看这块…", area)
        job = scope.launch {
            delay(320)
            if (owner != service.visualOwner(client)) return@launch finish("画面变了，请重新框选", null)
            val frame = visual.capture(area) ?: return@launch finish("这块没看清，请再框一次", null)
            try {
                val text = frame.words()
                when (purpose) {
                    GuideRegionPurpose.Read -> finish(text.ifEmpty { "没找到文字" }, null)
                    GuideRegionPurpose.Watch -> {
                        frame.close()
                        if (text.isEmpty()) finish("请框住想看的文字或数字", null)
                        else watch(area, text, frame)
                    }
                    GuideRegionPurpose.Ask -> {
                        val images = imageSupported()
                        if (text.isEmpty() && !images) return@launch finish("请选支持看图的模型", null)
                        val thumbnail = frame.bitmap.fit(420, copy = true)
                        pending = frame
                        preview = GuideRegionPreview(text, thumbnail, images, frame.packageName)
                        instruction()
                    }
                }
            } finally {
                if (pending !== frame) frame.close()
            }
        }
    }

    private fun GuideVisualFrame.words() = hits.joinToString("\n") { it.label }.take(2800).trim()

    private suspend fun watch(area: Rect, initial: String, original: GuideVisualFrame) {
        val geometry = original.evidence.geometry
        var prior = original
        val watch = GuideRegionWatch(initial)
        val label = initial.replace('\n', ' ').take(30)
        update("正在留意「$label」", area)
        var misses = 0
        while (currentCoroutineContext().isActive) {
            delay(1800L)
            val frame = visual.capture(area, prior)
            if (frame == null) {
                if (++misses >= 3) return finish("看不到这块了", null)
                continue
            }
            frame.use {
                if (it.evidence.geometry != geometry) return finish("画面变了，请重新框选", null)
                prior = it
                misses = 0
                val next = it.words()
                if (watch.changed(next)) {
                    val replacement = next.replace('\n', ' ').take(65)
                    return finish("「$label」变成了「$replacement」", area)
                }
            }
        }
    }

    // A dialog and IME can invalidate the original window epoch. Reacquire the same pixels,
    // never substitute a later frame into the user's question.
    fun ask(input: GuideRequest) {
        val selected = pending ?: return finish(null, null)
        val attach = input.attachImage
        val area = selected.bounds
        val stamp = selected.digest
        val geometry = selected.evidence.geometry
        if (attach && (preview?.canAttach != true || !imageSupported())) return finish("请选支持看图的模型", null)
        if (input.intent == GuideIntent.Do && client.grant?.canControl(selected.packageName) != true) {
            return finish("这个应用只允许查看", null)
        }
        pending = null
        preview = null
        selected.close()
        update("正在看这块…", area)
        job = scope.launch {
            delay(420)
            val frame = visual.capture(area, selected) ?: return@launch finish("画面变了，请重新框选", null)
            frame.use {
                if (stamp != it.digest || geometry != it.evidence.geometry || !visual.current(it)) {
                    return@launch finish("画面变了，请重新框选", null)
                }
                val q = GuideRegionQuestion(input, area.width(), area.height(), it.hits)
                val prompt = q.prompt ?: return@launch finish("这块没看清", null)
                val result = q.local() ?: run {
                    val bytes = if (attach) it.bitmap.jpegForQuestion()
                        ?: return@launch finish("请框小一点", null) else null
                    val raw = try {
                        if (!visual.current(frame)) return@launch finish("画面变了，请重新框选", null)
                        submit(prompt, bytes)
                    } finally {
                        bytes?.fill(0)
                    }
                    currentCoroutineContext().ensureActive()
                    q.answer(raw)
                }
                if (!active() || !visual.current(it)) return@launch finish(null, null)
                if (result == null) return@launch finish(if (attach) "这次没能读图" else "没能看清这块", null)
                val x = result.x
                val y = result.y
                if (x == null || y == null) return@launch finish(result.text, null)
                val hit = it.hits.singleOrNull { word -> word.bounds.contains(x, y) }
                val point = hit?.bounds?.rect() ?: Rect(x - 20, y - 20, x + 20, y + 20).apply {
                    intersect(0, 0, area.width(), area.height())
                }
                point.offset(area.left, area.top)
                if (input.intent != GuideIntent.Do) return@launch finish(result.text, point)
                if (hit == null || visualTapTarget(it.area, x, y, it.hits) == null) {
                    return@launch finish("这里交给你", point)
                }
                update("点「${hit.label}」", area)
                delay(450)
                if (!visual.current(it) || !active()) return@launch finish("画面变了，请重新框选", null)
                action(true)
                val outcome = try { visual.tap(it, x, y, explicit = true) } finally { action(false) }
                currentCoroutineContext().ensureActive()
                when (outcome) {
                    PhoneOutcome.Verified -> finish("已点选「${hit.label}」", null)
                    PhoneOutcome.Unknown -> finish("请看一下刚才的结果", null)
                    PhoneOutcome.Stale -> finish("这一步交给你", null)
                }
            }
        }
    }
}

private fun Bitmap.fit(limit: Int, copy: Boolean = false): Bitmap {
    val scale = limit.toFloat() / maxOf(width, height)
    if (scale >= 1f) return if (copy) copy(Bitmap.Config.ARGB_8888, false) else this
    return Bitmap.createScaledBitmap(this, (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1), true)
}

private suspend fun Bitmap.jpegForQuestion(): ByteArray? = withContext(Dispatchers.Default) {
    val original = this@jpegForQuestion
    for (size in listOf(PhoneProtocol.GUIDE_IMAGE_SIDE, 896, 600)) {
        ensureActive()
        val image = original.fit(size)
        try {
            val bytes = ByteArrayOutputStream()
            if (image.compress(Bitmap.CompressFormat.JPEG, 83, bytes) && bytes.size() <= PhoneProtocol.GUIDE_IMAGE_BYTES) {
                return@withContext bytes.toByteArray()
            }
        } finally {
            if (image !== original) image.recycle()
        }
    }
    null
}
