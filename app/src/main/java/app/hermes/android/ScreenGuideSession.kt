package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One explicit grant. A tool call borrows the foreground window; idle time never reads the screen. */
internal class ScreenGuideSession(
    private val service: PhoneAssistService,
    val source: GuideSource,
    val grant: GuideGrant,
) {
    private val gateway = source.account.api.nativeGateway
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val deviceId = UUID.randomUUID().toString()
    private val notice = GuideNotice(service, ::pause, ::resume, ::stop)
    private val reader = ScreenGuideReader(service, this, ::covered)
    private val views = LinkedHashMap<PhoneCallScope, PhoneComputerView>()
    private val appIds = mutableMapOf<String, Int>()
    private var apps: List<PhoneAssistTarget>? = null
    private var access: PhoneComputerAccess? = null
    private var lease: (() -> Boolean)? = null
    private var closed = false
    private var paused = false
    private var nextCapture = 0L
    private var acting = false
    private var imaging = false
    val canCapture get() = imaging && live()
    val handsOn get() = acting && live()
    val followsWindows get() = live()

    private fun live() =
        !closed &&
            !paused &&
            source.authorized() &&
            DashboardSessions.get(service).account === source.account &&
            lease?.invoke() == true

    private fun covered(rect: Rect) = SessionBubbleHost.covers(rect)

    private fun stop() = service.closeTask(this)

    fun onArrived() = publish()

    private fun publish() {
        if (!source.authorized()) return service.closeTask(this, userInitiated = false)
        val registration = PhoneComputerAccess(source.account.storage.identity, source.profile, deviceId, source.access, ::handle)
        access = registration
        registration.register()
        notice.update(paused = false, watching = false, active = false)
        sync()
    }

    // New chat connections announce access on open. Only refresh already connected
    // sessions here. A dropped connection must not cancel the user's local grant.
    private fun sync() {
        scope.launch {
            if (source.authorized()) gateway.refreshConnectedPhone(source.profile)
        }
    }

    private fun revoke() {
        access?.close()
        access = null
        views.clear()
        // The suspended handler still owns this (now invalid) lease until its
        // finally block. A quick resume must not lend a new call's lease to it.
        sync()
    }

    private fun pause() {
        if (closed || paused) return
        paused = true
        revoke()
        notice.update(paused = true, watching = false, active = false)
    }

    private fun resume() {
        if (closed || !paused) return
        paused = false
        publish()
    }

    fun onClosed() {
        if (closed) return
        closed = true
        revoke()
        notice.close()
    }

    private fun unavailable() = computerFailure("no_window", "No permitted foreground window is available.")

    private fun stale() = computerFailure("stale_element", "This view is no longer current.")

    private fun restricted() = computerFailure("not_allowed", "Unavailable in this app or screen.")

    private fun unknown() = computerFailure("outcome_unknown", "Input may have arrived. The outcome is unknown.")

    private fun accepted() = JSONObject().put("ok", true).put("message", "Action accepted by Android.")

    private fun pid(pkg: String) = appIds.getOrPut(pkg) { appIds.size + 1 }

    private fun title(pkg: String): String =
        apps?.firstOrNull { it.pkg == pkg }?.label?.take(96)
            ?: when (pkg) {
                service.packageName -> "Hermes"
                "com.android.systemui" -> "系统界面"
                "com.android.settings" -> "系统设置"
                else -> "Android"
            }

    private suspend fun allowedApps(): List<PhoneAssistTarget> {
        apps?.let { return it }
        val result =
            withContext(Dispatchers.IO) {
                phoneAssistTargets(
                    service,
                    allowSelfApp = grant.allowSelfApp,
                    allowSystemUi = grant.allowSystemUi,
                ).filter { grant.canRead(it.pkg) }
            }
        if (!live()) return emptyList()
        apps = result
        return result
    }

    private suspend fun handle(
        owner: PhoneCallScope,
        call: PhoneComputerCall,
        valid: () -> Boolean,
    ): JSONObject {
        if (lease != null || closed || paused || !valid()) return restricted()
        lease = valid
        try {
            if (!live()) return restricted()
            val params = call.args
            acting = call.name !in setOf("list_windows", "list_apps", "get_window_state", "get_desktop_state")
            imaging = call.mode != "ax" && (call.name.startsWith("get_") || call.name == "click" && params.has("x"))
            notice.update(paused = false, watching = true, active = acting)
            if (call.name == "list_apps") {
                val list = JSONArray()
                for (app in allowedApps()) list.put(JSONObject().put("name", app.label.take(96)).put("pid", pid(app.pkg)))
                return JSONObject().put("apps", list)
            }
            if (call.name == "bring_to_front") return launchApp(call)
            if (call.after) delay(270)
            val page = foreground(wait = call.after || call.name == "list_windows")
            if (call.name == "list_windows") return windows(page, call)
            if (page == null || !live()) return unavailable()
            allowedApps()
            val frame = reader.read() ?: return unavailable()
            if (!live() || frame.packageName != page.pkg || frame.window != page.id) return stale()
            if (call.name == "get_window_state" || call.name == "get_desktop_state") {
                if (call.name == "get_window_state" && !call.after && !matches(params, frame)) return stale()
                return capture(owner, call, frame)
            }
            val seen = views.remove(owner) ?: return stale()
            if (seen.frame != frame || !matches(params, frame)) return stale()
            if (!grant.canControl(page.pkg)) return restricted()
            return apply(call, seen)
        } finally {
            lease = null
            acting = false
            imaging = false
            if (!closed) {
                service.guideFocus(this)
                notice.update(paused, watching = false, active = false)
            }
        }
    }

    private suspend fun foreground(wait: Boolean): GuideWindow? {
        val attempts = if (wait) 10 else 1
        repeat(attempts) { i ->
            if (i > 0) delay(110)
            if (!live()) return null
            service.guideFocus(this, acquire = true)?.let { return it }
        }
        return null
    }

    private fun matches(
        args: JSONObject,
        frame: PhoneFrame,
    ): Boolean =
        args.nativeInteger("pid") == pid(frame.packageName).toLong() &&
            (!args.has("window_id") || args.nativeInteger("window_id") == frame.window.toLong() + 1L)

    private suspend fun windows(
        page: GuideWindow?,
        call: PhoneComputerCall,
    ): JSONObject {
        val list = JSONArray()
        val available = allowedApps()
        val app = call.request.optString("app")
        val focus = call.request.opt("action") == "focus_app" && call.request.opt("bring_to_front") == true
        val launch = available.singleOrNull { it.label.equals(app, true) && grant.canControl(it.pkg) }
        if (page != null) {
            list.put(
                JSONObject()
                    .put("pid", pid(page.pkg))
                    .put("window_id", page.id + 1L)
                    .put("app_name", title(page.pkg))
                    .put("title", title(page.pkg))
                    .put("is_on_screen", true),
            )
        }
        if (focus && launch != null && launch.pkg != page?.pkg) {
            list.put(
                JSONObject()
                    .put("pid", pid(launch.pkg))
                    .put("window_id", launcherWindow(launch.pkg))
                    .put("app_name", launch.label)
                    .put("title", launch.label)
                    .put("is_on_screen", false),
            )
        }
        return JSONObject().put("windows", list)
    }

    private fun launcherWindow(pkg: String) = 1_000_000L + pid(pkg)

    private suspend fun launchApp(call: PhoneComputerCall): JSONObject {
        val label = call.request.opt("app") as? String ?: return restricted()
        val target =
            withContext(Dispatchers.IO) {
                phoneAssistTargets(
                    service,
                    allowSelfApp = grant.allowSelfApp,
                    allowSystemUi = grant.allowSystemUi,
                ).singleOrNull { grant.canControl(it.pkg) && it.label.equals(label, true) }
            } ?: return restricted()
        if (!live() || call.args.nativeInteger("pid") != pid(target.pkg).toLong()) return stale()
        val window = call.args.nativeInteger("window_id")
        if (window != launcherWindow(target.pkg)) {
            val front = foreground(false) ?: return stale()
            if (front.pkg != target.pkg || front.id + 1L != window) return stale()
            return accepted()
        }
        return try {
            if (!live()) return restricted()
            target.launch(service)
            accepted()
        } catch (_: RuntimeException) {
            unavailable()
        }
    }

    private suspend fun capture(
        owner: PhoneCallScope,
        call: PhoneComputerCall,
        frame: PhoneFrame,
    ): JSONObject {
        views.remove(owner)
        val count =
            if (call.mode == "vision") {
                0
            } else {
                minOf(
                    frame.elements.size,
                    (call.args.nativeInteger("max_elements") ?: 100L).coerceIn(1, 100).toInt(),
                )
            }
        val image = if (canCapture) picture(frame, count, call.mode == "som") else null
        if (!live() || reader.read() != frame) return stale()
        if (image == null && count == 0) return restricted()
        val view = PhoneComputerView(frame, pid(frame.packageName), pixels = image?.first, count = count)
        views.keys.removeAll { it.session == owner.session }
        if (views.size >= 8) views.remove(views.keys.first())
        views[owner] = view
        return view.encode(title(frame.packageName), image?.second, call.mode)
    }

    private suspend fun picture(
        frame: PhoneFrame,
        count: Int,
        mark: Boolean,
    ): Pair<PhonePixels, String>? {
        val wait = nextCapture - SystemClock.uptimeMillis()
        if (wait > 0L) delay(wait)
        if (!canCapture || reader.read() != frame) return null
        val proof = service.visualEvidence(this, null, viewport = true) ?: return null
        val area = proof.geometry.visible
        nextCapture = SystemClock.uptimeMillis() + 360L
        val image = service.selectedImage(proof, area) ?: return null
        return try {
            image.encodePhoneView(frame, area, count, mark)?.takeIf {
                canCapture && service.visualEvidence(this, null, viewport = true) == proof
            }
        } finally {
            image.recycle()
        }
    }

    private suspend fun apply(
        call: PhoneComputerCall,
        seen: PhoneComputerView,
    ): JSONObject {
        val frame = seen.frame
        val args = call.args
        val index = args.nativeInteger("element_index")
        val item = if (index != null) seen.locate(index, args.opt("element_token") as? String) ?: return stale() else null
        val step: PhoneStep
        val target: PhoneElement
        var text: String? = null
        when (call.name) {
            "click" -> {
                if (item == null) return clickAt(seen, args)
                target = item
                step = if (target.role == PhoneRole.Editor) PhoneStep.Focus else PhoneStep.Open
            }
            "scroll" -> {
                step = if (args.opt("direction") == "up") PhoneStep.Backward else PhoneStep.Forward
                target = item ?: frame.elements.singleOrNull { step in it.steps } ?: return restricted()
            }
            "press_key" -> {
                if (!service.permitsControl(this, PhoneStep.Open, frame.packageName, frame.window) || !live()) return restricted()
                return if (service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) accepted() else unknown()
            }
            "type_text", "set_value" -> {
                step = PhoneStep.Insert
                target = item ?: frame.elements.singleOrNull { it.focused && step in it.steps } ?: return restricted()
                text = args.getString(if (call.name == "set_value") "value" else "text")
                if (!grant.fill || text.isBlank() || text.length > 4096 || privateGuideLabel(text)) return restricted()
                // This editor port inserts at a proven cursor. Never append when a replace was requested.
                if (call.name == "set_value" && target.editor?.digest != phoneTextDigest("")) return restricted()
            }
            else -> return restricted()
        }
        return submit(frame, target, step, text)
    }

    private fun submit(
        frame: PhoneFrame,
        target: PhoneElement,
        step: PhoneStep,
        text: String?,
    ): JSONObject {
        if (!live() || step !in target.steps) return restricted()
        return when (reader.apply(frame, target, step, text)) {
            PhoneSubmission.Stale -> stale()
            PhoneSubmission.Unconfirmed -> unknown()
            PhoneSubmission.Accepted -> accepted()
        }
    }

    private suspend fun clickAt(
        view: PhoneComputerView,
        args: JSONObject,
    ): JSONObject {
        val pixels = view.pixels ?: return stale()
        val x = args.nativeInteger("x")?.takeIf { it in 0L until pixels.width.toLong() }?.toInt() ?: return stale()
        val y = args.nativeInteger("y")?.takeIf { it in 0L until pixels.height.toLong() }?.toInt() ?: return stale()
        val (px, py) = pixels.fromImage(x, y) ?: return stale()
        val frame = view.frame
        val matches = frame.elements.filter { PhoneStep.Open in it.steps && it.box()?.contains(px, py) == true }
        if (matches.size == 1) return submit(frame, matches.single(), PhoneStep.Open, null)
        if (!canCapture || matches.isNotEmpty()) return restricted()
        val hit = visualTapTarget(pixels.area, px - pixels.area.left, py - pixels.area.top, pixels.lines) ?: return restricted()
        val area = hit.bounds.rect().apply { offset(pixels.area.left, pixels.area.top) }
        if (covered(area)) return restricted()
        val fresh = picture(frame, 0, false)?.first ?: return stale()
        if (fresh.area != pixels.area ||
            fresh.digest != pixels.digest ||
            service.visualEvidence(this, area.visualBox(), px to py) == null ||
            !service.permitsControl(this, PhoneStep.Open, frame.packageName, frame.window) ||
            !live() ||
            covered(area)
        ) {
            return stale()
        }
        currentCoroutineContext().ensureActive()
        return if (service.dispatchGesture(guideTapGesture(px, py), null, null)) accepted() else unknown()
    }
}
