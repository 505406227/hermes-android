package app.hermes.android

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.input.ImeAction
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.FutureTask

/**
 * Explicit opt-in on a disposable API 34+ emulator with a synthetic local Bot and a blank private
 * composer. Run alone. Do not launch an account from the general test suite. Observe the actual
 * activity without adding logging or a test route to the shipped application.
 */
class ComposerHostDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private fun <T> main(block: () -> T): T {
        val task = FutureTask<T> { block() }
        instrumentation.runOnMainSync(task)
        return task.get()
    }

    private fun await(
        timeout: Long,
        condition: () -> Boolean,
    ): Boolean {
        val end = SystemClock.elapsedRealtime() + timeout
        do {
            if (condition()) return true
            SystemClock.sleep(75L)
        } while (SystemClock.elapsedRealtime() < end)
        return false
    }

    /** The debug build retains the workspace field. Look up only the current editor, never a
     * preference file, a credential, a previous session or the content of an accessibility node. */
    private fun MainActivity.currentEditor(): SessionState? {
        if (dashboard.account?.api?.phone == null) return null
        val workspace =
            MainActivity::class.java
                .getDeclaredField("workspace")
                .apply { isAccessible = true }
                .get(this) ?: return null
        val state =
            workspace.javaClass
                .getDeclaredField("state")
                .apply { isAccessible = true }
                .get(workspace) as ChatState
        if (!state.logged || state.restoring) return null
        return state.current.takeIf {
            it === state.composer &&
                it.botProfile != null &&
                it.sessionId == null &&
                it.hostedRoomKey == null &&
                it.live == null &&
                !it.queue.hasSources &&
                it.queue.entries.isEmpty() &&
                it.draftAttachments.isEmpty() &&
                !it.stale &&
                !it.directoryViewOnly
        }
    }

    private fun MainActivity.blankEditor(): SessionState? = currentEditor()?.takeIf { it.input.isEmpty() }

    private fun visibleEditor(): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != context.packageName) return null
        val editors = mutableListOf<AccessibilityNodeInfo>()

        fun find(node: AccessibilityNodeInfo) {
            if (node.isEditable && node.isVisibleToUser && node.isEnabled && !node.isPassword) editors += node
            for (index in 0 until node.childCount) node.getChild(index)?.let(::find)
        }
        find(root)
        return editors.singleOrNull()
    }

    private fun shell(command: String) {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(fd).use {
            assertTrue("System input command failed", it.readBytes().isEmpty())
        }
    }

    /**
     * Optional, synthetic-only control. The editor is transient and in the same Android window
     * as the real chat. The window, IME, density, focus transition and key burst stay fixed.
     * Capture ordinal positions only. Never read a key or content from a different editor.
     */
    @Test
    fun compareKeyboardBoundariesInOneRealWindow() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("composerCompare") == "true")
        checkSyntheticEditors(guardedOnly = false)
    }

    /** A separate hard gate for the product paths. Keep the full diagnostic comparison intact. */
    @Test
    fun guardedEditorsRetainOrderAfterKeyboardDismissal() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("composerGuarded") == "true")
        checkSyntheticEditors(guardedOnly = true)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun checkSyntheticEditors(guardedOnly: Boolean) {
        assumeTrue(
            InstrumentationRegistry.getArguments().getString("composerIsolated") == "true" &&
                context.packageName.endsWith(".debug") &&
                Build.HARDWARE in setOf("goldfish", "ranchu"),
        )
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val host = instrumentation.startActivitySync(intent) as MainActivity
        try {
            assertTrue(
                "Requires an empty synthetic local chat",
                await(90_000L) {
                    main { host.hasWindowFocus() && host.blankEditor() != null } && visibleEditor() != null
                },
            )
            val owner = main { requireNotNull(host.blankEditor()) }
            val root = main { host.findViewById<ViewGroup>(android.R.id.content) }
            val keyboard = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)

            fun shown() =
                host.window.decorView.rootWindowInsets
                    ?.isVisible(WindowInsets.Type.ime()) == true

            fun current() = host.hasWindowFocus() && host.blankEditor() === owner

            fun compare(
                kind: String,
                sample: String,
            ): Boolean {
                val trace = mutableListOf<String>()
                val expected =
                    requireNotNull(keyboard.getEvents(sample.toCharArray()))
                        .filter { it.action == KeyEvent.ACTION_DOWN }
                        .map { it.keyCode }
                var armed = false
                val instances = mutableMapOf<Int, Int>()
                val presses = mutableMapOf<List<Int>, Int>()
                var started = 0L

                fun noteEvent(
                    stage: String,
                    event: KeyEvent,
                ) {
                    if (guardedOnly && armed && trace.size < 240) {
                        // Anonymous ordinals show original versus forwarded dispatches without
                        // retaining the borrowed event, key codes, device IDs or entered text.
                        val instance = instances.getOrPut(System.identityHashCode(event)) { instances.size }
                        val physical = listOf(event.deviceId, event.source, event.scanCode, event.keyCode, event.action)
                        val press = presses.getOrPut(physical) { presses.size }
                        val elapsed = SystemClock.uptimeMillis() - started
                        val action = if (event.action == KeyEvent.ACTION_DOWN) "d" else "u"
                        val eligible = if (event.isPlainReentryKey()) "+" else "-"
                        trace += "$stage$action$press/$instance$eligible$elapsed"
                        return
                    }
                    if (armed && event.action == KeyEvent.ACTION_DOWN && trace.size < 96) {
                        val position = expected.indexOf(event.keyCode)
                        trace += stage + position + "/" + event.flags + (if (shown()) "+" else "-")
                    }
                }

                fun monitor(
                    info: EditorInfo,
                    delegate: InputConnection,
                ): InputConnection {
                    if (kind == "noExtract" || kind == "searchExtract") {
                        info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    }
                    if (trace.size < 96) trace += "i" + info.inputType + "/" + info.imeOptions
                    return object : InputConnectionWrapper(delegate, false) {
                        override fun sendKeyEvent(event: KeyEvent): Boolean {
                            noteEvent("s", event)
                            return super.sendKeyEvent(event)
                        }
                    }
                }
                val modern = TextFieldState()
                val edits = if (kind.startsWith("guarded")) KeyboardEditWitness(modern) else null
                val frame =
                    main {
                        object : FrameLayout(host) {
                            override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
                                noteEvent("p", event)
                                // Is requesting the keyboard before normal IME dispatch sufficient?
                                // Never consume the key, post a copy or change the focused editor.
                                if (kind == "preShow" &&
                                    armed &&
                                    event.action == KeyEvent.ACTION_DOWN &&
                                    event.isPrintingKey &&
                                    event.hasNoModifiers() &&
                                    event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0 &&
                                    modern.composition == null &&
                                    !shown()
                                ) {
                                    val target = findFocus()
                                    val imm = context.getSystemService(InputMethodManager::class.java)
                                    if (target != null && imm != null && imm.isActive(target)) {
                                        trace += "show=" + imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
                                    }
                                }
                                return super.dispatchKeyEventPreIme(event)
                            }
                        }.apply {
                            id = View.generateViewId()
                            isSaveEnabled = false
                            setBackgroundColor(android.graphics.Color.WHITE)
                        }
                    }
                val field: View =
                    main {
                        if (kind.startsWith("native")) {
                            object : EditText(host) {
                                override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
                                    super.onCreateInputConnection(outAttrs)?.let { monitor(outAttrs, it) }
                            }.apply {
                                if (kind == "nativeSearch") {
                                    // Configuration observed in the emulator's own Settings search.
                                    setSingleLine(true)
                                    inputType = InputType.TYPE_CLASS_TEXT or
                                        InputType.TYPE_TEXT_FLAG_ENABLE_TEXT_CONVERSION_SUGGESTIONS
                                    imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                                }
                            }
                        } else {
                            val input =
                                PlatformTextInputInterceptor { request, next ->
                                    next.startInputMethod(
                                        PlatformTextInputMethodRequest { info ->
                                            monitor(info, request.createInputConnection(info))
                                        },
                                    )
                                }
                            ComposeView(host).apply {
                                setContent {
                                    InterceptPlatformTextInput(input) {
                                        val search = kind == "search" || kind == "searchExtract" || kind == "guardedSearch"
                                        val modifier =
                                            if (edits != null) {
                                                Modifier
                                                    .fillMaxSize()
                                                    .onPreInterceptKeyBeforeSoftKeyboard {
                                                        noteEvent("b", it.nativeKeyEvent)
                                                        false
                                                    }.keepKeyboardOrder(edits, ::current)
                                                    .onPreviewKeyEvent {
                                                        noteEvent("a", it.nativeKeyEvent)
                                                        false
                                                    }
                                            } else {
                                                Modifier.fillMaxSize()
                                            }
                                        BasicTextField(
                                            state = modern,
                                            inputTransformation = edits,
                                            modifier = modifier,
                                            lineLimits = if (search) TextFieldLineLimits.SingleLine else TextFieldLineLimits.MultiLine(),
                                            // ModelSearch in the app uses the default action on a single line.
                                            // Preserve the explicit IME_ACTION_SEARCH diagnostic in the full comparison.
                                            keyboardOptions =
                                                if (search && !guardedOnly) {
                                                    KeyboardOptions(imeAction = ImeAction.Search)
                                                } else {
                                                    KeyboardOptions.Default
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                val original = main { requireNotNull(host.window.callback) }
                val observer =
                    object : Window.Callback by original {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            noteEvent("w", event)
                            return original.dispatchKeyEvent(event)
                        }
                    }
                var passed = false
                try {
                    main {
                        assertTrue(current())
                        field.id = View.generateViewId()
                        field.isSaveEnabled = false
                        frame.addView(field, -1, -1)
                        host.window.callback = observer
                        root.addView(frame, -1, -1)
                    }
                    assertTrue(
                        "The transient editor did not attach",
                        await(4_000L) {
                            main { current() && field.isShown && field.width > 0 && field.height > 0 }
                        },
                    )
                    val tap =
                        main {
                            val xy = IntArray(2)
                            field.getLocationOnScreen(xy)
                            "input tap " + (xy[0] + field.width / 2) + " " + (xy[1] + field.height / 4)
                        }
                    shell(tap)
                    assertTrue(
                        "The transient editor did not open the IME",
                        await(5_000L) {
                            main { current() && frame.hasFocus() && shown() }
                        },
                    )
                    SystemClock.sleep(1_400L)
                    shell("input keyevent BACK")
                    SystemClock.sleep(2_300L)
                    main {
                        assertTrue("Wrong target before burst", current() && frame.hasFocus() && !shown())
                        started = SystemClock.uptimeMillis()
                        armed = true
                    }
                    require(sample.all { it in 'a'..'z' || it == '-' })
                    shell("input text " + sample)
                    SystemClock.sleep(600L)
                    passed =
                        main {
                            armed = false
                            val text =
                                when {
                                    field is EditText -> field.text.toString()
                                    else -> modern.text.toString()
                                }
                            assertTrue("Unexpected focus or draft change", current() && frame.hasFocus())
                            text == sample &&
                                (
                                    !guardedOnly ||
                                        modern.selection.collapsed &&
                                        modern.selection.end == sample.length
                                )
                        }
                } finally {
                    main {
                        armed = false
                        host.window.callback = original
                        root.removeView(frame)
                        if (field is ComposeView) field.disposeComposition()
                    }
                    val result = "control=" + kind + " pass=" + passed + " " + trace.joinToString(" ")
                    instrumentation.sendStatus(2, Bundle().apply { putString("stream", result + "\n") })
                }
                return passed
            }
            // Keep every existing sample fixed. Compare both native configurations with the same input.
            val checks =
                if (guardedOnly) {
                    listOf(
                        "guarded" to "pending-c",
                        "guardedSearch" to "abcdefghi",
                        "guarded" to "abcdefghi",
                        "guardedSearch" to "pending-c",
                        "guarded" to "aabbccdd",
                        "guardedSearch" to "aabbccdd",
                    )
                } else {
                    listOf(
                        "state" to "pending-c",
                        "native" to "abcdefghi",
                        "nativeSearch" to "abcdefghi",
                        "search" to "pending-c",
                        "noExtract" to "abcdefghi",
                        "searchExtract" to "pending-c",
                        "preShow" to "abcdefghi",
                        "state" to "pending-c",
                        "guarded" to "pending-c",
                        "guardedSearch" to "abcdefghi",
                        "guarded" to "abcdefghi",
                    )
                }
            val outcomes = checks.map { (kind, sample) -> compare(kind, sample) }
            assertTrue("IME control comparison " + outcomes, outcomes.all { it })
        } finally {
            main { host.finish() }
        }
    }

    @Test
    fun firstBurstInRealActivityRetainsOrderAcrossBackAndReentry() {
        assumeTrue(
            "Requires an explicitly prepared emulator, local synthetic account and no saved draft.",
            InstrumentationRegistry.getArguments().getString("composerIsolated") == "true" &&
                context.packageName.endsWith(".debug") &&
                Build.HARDWARE in setOf("goldfish", "ranchu"),
        )
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val host = instrumentation.startActivitySync(intent) as MainActivity
        try {
            assertTrue(
                "Expected an idle, empty local new chat",
                await(90_000L) {
                    main { host.hasWindowFocus() && host.blankEditor() != null } && visibleEditor() != null
                },
            )
            val session = main { requireNotNull(host.blankEditor()) }
            val editor = session.composerEditor
            val slot = main { session.composerSlot }
            val access = main { session.accessRevision }
            val keyboard = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)

            fun shown() =
                host.window.decorView.rootWindowInsets
                    ?.isVisible(WindowInsets.Type.ime()) == true

            fun sameTarget() =
                host.hasWindowFocus() &&
                    host.currentEditor() === session &&
                    session.composerSlot == slot &&
                    session.accessRevision == access &&
                    session.live == null &&
                    session.sessionId == null &&
                    session.draftAttachments.isEmpty() &&
                    !session.queue.hasSources

            fun focus() {
                val node = requireNotNull(visibleEditor())
                val area = Rect().also { node.getBoundsInScreen(it) }
                assertTrue(main { sameTarget() && host.blankEditor() === session })
                shell("input tap " + area.centerX() + " " + area.centerY())
                assertTrue("Keyboard did not open", await(5_000L) { main { shown() } })
                SystemClock.sleep(1_400L)
            }

            fun burst(
                index: Int,
                sample: String,
                back: Boolean,
            ): Boolean {
                focus()
                if (back) {
                    shell("input keyevent BACK")
                    SystemClock.sleep(2_300L)
                }
                assertTrue("Unexpected keyboard state", main { sameTarget() && shown() != back && host.blankEditor() === session })
                assertTrue("Composer lost focus", visibleEditor()?.isFocused == true)
                require(sample.all { it in 'a'..'z' || it == '-' })
                val expected =
                    requireNotNull(keyboard.getEvents(sample.toCharArray()))
                        .filter { it.action == KeyEvent.ACTION_DOWN }
                        .map { it.keyCode }
                // No key codes or characters in any diagnostics. Just generated-event ordinals,
                // soft-key flag, text length, selection and composition boundaries.
                val trace = mutableListOf<String>()

                fun position(): String {
                    val cursor = editor.selection
                    val composing = editor.composition
                    return editor.text.length.toString() + "/" + cursor.start + "-" + cursor.end +
                        (if (composing == null) "" else "[" + composing.start + "-" + composing.end + "]")
                }
                val original = main { requireNotNull(host.window.callback) }
                val observer =
                    object : Window.Callback by original {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            if (event.action != KeyEvent.ACTION_DOWN || trace.size > 80) return original.dispatchKeyEvent(event)
                            val ordinal = expected.indexOf(event.keyCode)
                            val source = if (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) "s" else "k"
                            trace += source + ordinal + ":" + position()
                            return original.dispatchKeyEvent(event).also { trace += (if (it) "+" else "-") + position() }
                        }
                    }
                var previous = main { position() }
                val subscription =
                    Snapshot.registerApplyObserver { _, _ ->
                        if (Looper.myLooper() == Looper.getMainLooper() && trace.size < 80) {
                            val now = position()
                            if (previous != now) trace += "v" + now
                            previous = now
                        }
                    }
                var ok = false
                try {
                    main { host.window.callback = observer }
                    shell("input text " + sample)
                    SystemClock.sleep(600L)
                    ok =
                        main {
                            sameTarget() &&
                                editor.text.toString() == sample &&
                                editor.selection.collapsed &&
                                editor.selection.end == sample.length
                        }
                } finally {
                    subscription.dispose()
                    main {
                        host.window.callback = original
                        trace += "end" + position()
                        if (sameTarget() && session.input.toList().sorted() == sample.toList().sorted()) session.input = ""
                    }
                    val message = "burst=" + index + " back=" + back + " pass=" + ok + " " + trace.joinToString(" ")
                    instrumentation.sendStatus(2, Bundle().apply { putString("stream", message + "\n") })
                }
                assertTrue("Generated draft could not safely be cleared", main { host.blankEditor() === session })
                return ok
            }
            val outcomes =
                listOf(
                    burst(1, "pending-c", true),
                    burst(2, "abcdefghi", true),
                    burst(3, "pending-c", false),
                    burst(4, "pending-c", true),
                    burst(5, "aabbccdd", true),
                    burst(6, "abcdefghi", true),
                )
            assertTrue("Keyboard order or caret changed. See numeric trace. " + outcomes, outcomes.all { it })
        } finally {
            main { host.finish() }
        }
    }
}
