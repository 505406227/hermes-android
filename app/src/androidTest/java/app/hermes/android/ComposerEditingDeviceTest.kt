package app.hermes.android

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ComposerEditingDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val fixture = "typing-" + java.util.UUID.randomUUID()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After fun removeFixture() {
        context.deleteSharedPreferences(fixture)
    }

    @Test
    fun keyboardWakeNeverCapturesModifiersShortcutsLongPressOrImeGeneratedKeys() {
        fun event(
            code: Int = KeyEvent.KEYCODE_A,
            meta: Int = 0,
            flags: Int = 0,
            repeat: Int = 0,
        ) = KeyEvent(
            1L,
            1L,
            KeyEvent.ACTION_DOWN,
            code,
            repeat,
            meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            flags,
            android.view.InputDevice.SOURCE_KEYBOARD,
        )
        assertTrue(event().isPlainReentryKey())
        // Only a pending ordinary character can put these literal follow-ups in order.
        assertTrue(event(KeyEvent.KEYCODE_ENTER).isPlainReentryKey(waiting = true, multiline = true))
        assertTrue(event(KeyEvent.KEYCODE_ENTER, KeyEvent.META_SHIFT_ON).isPlainReentryKey(waiting = true, multiline = true))
        assertTrue(event(KeyEvent.KEYCODE_NUMPAD_ENTER).isPlainReentryKey(waiting = true, multiline = true))
        assertTrue(!event(KeyEvent.KEYCODE_ENTER).isPlainReentryKey(waiting = true))
        assertTrue(event(meta = KeyEvent.META_SHIFT_ON).isPlainReentryKey(waiting = true))
        assertTrue(event(repeat = 1).isPlainReentryKey(waiting = true))
        for (key in listOf(
            event(KeyEvent.KEYCODE_SHIFT_LEFT),
            event(KeyEvent.KEYCODE_CTRL_LEFT),
            event(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON),
            event(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.META_META_ON),
            event(meta = KeyEvent.META_ALT_ON or KeyEvent.META_CTRL_ON),
            event(flags = KeyEvent.FLAG_CANCELED),
            event(flags = KeyEvent.FLAG_SOFT_KEYBOARD),
            event(flags = KeyEvent.FLAG_EDITOR_ACTION),
            event(flags = KeyEvent.FLAG_FALLBACK),
        )) {
            assertTrue(!key.isPlainReentryKey(waiting = true, multiline = true))
        }
        for (key in listOf(
            event(KeyEvent.KEYCODE_ENTER),
            event(KeyEvent.KEYCODE_BACK),
            event(KeyEvent.KEYCODE_TAB),
            event(KeyEvent.KEYCODE_CTRL_LEFT),
            event(KeyEvent.KEYCODE_DEL),
            event(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON),
            event(KeyEvent.KEYCODE_ENTER, KeyEvent.META_META_ON),
            event(meta = KeyEvent.META_ALT_ON or KeyEvent.META_CTRL_ON),
            event(meta = KeyEvent.META_SHIFT_ON),
            event(flags = KeyEvent.FLAG_CANCELED),
            event(flags = KeyEvent.FLAG_LONG_PRESS),
            event(flags = KeyEvent.FLAG_SOFT_KEYBOARD),
            event(flags = KeyEvent.FLAG_EDITOR_ACTION),
            event(flags = KeyEvent.FLAG_FALLBACK),
            event(repeat = 1),
        )) {
            assertTrue(!key.isPlainReentryKey())
        }
    }

    @Test
    fun focusedEditorKeepsKeyOrderAcrossKeyboardDismissal() = checkKeys(wholeChat = false)

    @Test
    fun shellBurstsKeepOrderInAChatWithPersistentDraftAndKeyboardShortcuts() = checkKeys(wholeChat = true)

    private fun inputWitness(
        view: View,
        session: SessionState,
        event: KeyEvent,
        start: Long,
    ): String {
        val elapsed = SystemClock.uptimeMillis() - start
        val waiting = session.keyboardEdits.awaitingInput
        val visible = view.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
        val eligible = event.isPlainReentryKey(waiting = waiting, multiline = true)
        return "${elapsed}ms ime=$visible focused=${view.isFocused}/${view.hasWindowFocus()} " +
            "eligible=$eligible pending=$waiting matches=${session.keyboardEdits.matches()} " +
            "composing=${session.composerEditor.composition != null}"
    }

    /** Both dispatch paths use only generated input. Diagnostics never record actual keys or text. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun checkKeys(wholeChat: Boolean) {
        val owner = ChatState()
        val current = owner.composer.apply { botProfile = "default" }
        val store = ComposerDraftStore(context.getSharedPreferences(fixture, Context.MODE_PRIVATE))
        if (wholeChat) current.bindDraft(store, store.newSlot("default"))
        val intake = AttachmentIntake(owner, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val onSend: (String) -> Unit = { error("Typing must not submit") }
        val onStop: (LiveTurn) -> Unit = { error("Typing must not stop a task") }
        val keyboard = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var expected = emptyList<Int>()
        val before = mutableListOf<Int>()
        val after = mutableListOf<Int>()
        val positions = mutableListOf<String>()
        var started = 0L
        // Observe connection renewals and cursor moves without reading or delaying IME content.
        val observer =
            PlatformTextInputInterceptor { request, next ->
                next.startInputMethod(
                    PlatformTextInputMethodRequest { info ->
                        val delegate = request.createInputConnection(info)
                        positions += "open(" + info.initialSelStart + "," + info.initialSelEnd + ")"
                        object : InputConnectionWrapper(delegate, false) {
                            override fun setSelection(
                                start: Int,
                                end: Int,
                            ): Boolean {
                                positions += "select($start,$end)"
                                return super.setSelection(start, end)
                            }

                            override fun setComposingRegion(
                                start: Int,
                                end: Int,
                            ): Boolean {
                                positions += "range($start,$end)"
                                return super.setComposingRegion(start, end)
                            }
                        }
                    },
                )
            }
        lateinit var view: View
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                view = LocalView.current
                HermesTheme(darkTheme = true) {
                    InterceptPlatformTextInput(observer) {
                        Box(
                            Modifier
                                .width(320.dp)
                                .imePadding()
                                .onPreInterceptKeyBeforeSoftKeyboard {
                                    val key = it.nativeKeyEvent
                                    if (key.action == KeyEvent.ACTION_DOWN) {
                                        before += expected.indexOf(key.keyCode)
                                        if (before.size <= 2) positions += "pre${before.size} " + inputWitness(view, current, key, started)
                                    }
                                    false
                                }.onPreviewKeyEvent {
                                    if (it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                                        after += expected.indexOf(it.nativeKeyEvent.keyCode)
                                        if (after.size <= 2) {
                                            positions += "post${after.size} " +
                                                inputWitness(view, current, it.nativeKeyEvent, started)
                                        }
                                        val editor = current.composerEditor
                                        positions += "${editor.text.length}/${editor.selection.end}/${editor.composition}"
                                    }
                                    false
                                },
                        ) {
                            if (wholeChat) {
                                ChatScreen(
                                    p = LocalPalette.current,
                                    session = current,
                                    access = ChatSessionAccess(),
                                    history =
                                        ChatHistoryPaging(
                                            loadScope = rememberCoroutineScope(),
                                            loadPage = { _, _ -> null },
                                            onRetryHistory = {},
                                        ),
                                    turns =
                                        ChatTurnActions(
                                            onSend = onSend,
                                            onStop = onStop,
                                            onRetry = {},
                                            onSettled = {},
                                            onTogglePart = { _, _ -> },
                                            onApproval = { _, _, _ -> },
                                            onClarify = { _, _, _ -> },
                                        ),
                                    composer =
                                        ChatComposerSlice(
                                            queue = current.queue,
                                            queueActions = queueActions,
                                            attachmentIntake = intake,
                                            onSendDroppedPhoto = { _, _ -> false },
                                        ),
                                    modifier = Modifier.hermesExternalKeyboardShortcuts { false },
                                    slash =
                                        ChatSlashSlice(
                                            slashCapabilities = SlashCommandCapabilities(sessionAuthority = true),
                                        ),
                                )
                            } else {
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = current,
                                    queue = current.queue,
                                    actions = queueActions,
                                    runningInput = RunningInput.Queue,
                                    onSend = onSend,
                                    onStop = onStop,
                                )
                            }
                        }
                    }
                }
            }
        }

        fun waitForKeyboard(visible: Boolean) {
            ui.waitUntil(5_000L) {
                ui.runOnUiThread { view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == visible }
            }
            ui.waitForIdle()
        }
        val input = ui.onNodeWithTag("composer-text")

        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {
                assertTrue("System input was not injected", it.readBytes().isEmpty())
            }
        }

        fun type(
            sample: String,
            dismissed: Boolean,
        ) {
            ui.runOnIdle { current.input = "" }
            input.performTouchInput { click() }
            waitForKeyboard(true)
            if (dismissed) {
                if (wholeChat) {
                    shell("input keyevent BACK")
                } else {
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        val now = SystemClock.uptimeMillis()
                        assertTrue(automation.injectInputEvent(KeyEvent(now, now, action, KeyEvent.KEYCODE_BACK, 0), true))
                    }
                }
                waitForKeyboard(false)
                // Exercise the settled, still-focused state after Back as well as
                // the immediate edits in the open-keyboard control.
                val dismissedAt = SystemClock.uptimeMillis()
                ui.waitUntil(4_000L) { SystemClock.uptimeMillis() - dismissedAt > 2_000L }
            }
            input.assertIsFocused()
            ui.runOnIdle {
                before.clear()
                after.clear()
                positions.clear()
            }
            val events = requireNotNull(keyboard.getEvents(sample.toCharArray()))
            ui.runOnIdle {
                expected = events.filter { it.action == KeyEvent.ACTION_DOWN }.map { it.keyCode }
                started = SystemClock.uptimeMillis()
            }
            if (wholeChat) {
                require(sample.all { it in 'a'..'z' || it == '-' })
                shell("input text $sample")
            } else {
                for (event in events) assertTrue(automation.injectInputEvent(event, true))
            }
            ui.runOnIdle {
                val trace = "dismissed=$dismissed beforeIME=$before afterIME=$after positions=$positions"
                assertTrue(trace, sample == current.input)
                assertEquals(trace, TextRange(sample.length), current.composerEditor.selection)
            }
        }
        if (wholeChat) type("pending-c", true)
        type("pending-c", false)
        type("abcdefghi", true)
        repeat(if (wholeChat) 3 else 1) { type("pending-c", true) }
        if (wholeChat) {
            ui.runOnIdle {
                current.flushEditorDraft()
                assertTrue("Draft mismatch", store.read(current.composerSlot) == current.input)
                current.input = ""
                current.flushEditorDraft()
            }
        }
    }

    @Test
    fun composingTextAndRestoredSelectionStayWithTheirEditor() {
        val current = SessionState("synthetic").apply { input = "AB" }
        var active: InputConnection? = null
        val observer =
            PlatformTextInputInterceptor { request, next ->
                next.startInputMethod(
                    PlatformTextInputMethodRequest { info ->
                        request.createInputConnection(info).also { active = it }
                    },
                )
            }
        ui.setContent {
            HermesTheme(darkTheme = false) {
                Column {
                    OutlinedTextField(value = "", onValueChange = {}, modifier = Modifier.testTag("other-field"))
                    InterceptPlatformTextInput(observer) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = current,
                            queue = current.queue,
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            onSend = { error("Composing must not send the draft") },
                            onStop = { error("Composing must not stop a task") },
                        )
                    }
                }
            }
        }
        val input = ui.onNodeWithTag("composer-text")
        input.performTouchInput { click() }
        ui.waitUntil(5_000L) { ui.runOnUiThread { active != null } }
        ui.runOnIdle {
            val ime = requireNotNull(active)
            // Tapping an existing word can put that word back into the IME's composing
            // region. End the current word before starting a new one at the requested caret.
            assertEquals("AB", current.input)
            assertTrue(ime.finishComposingText())
            assertEquals("AB", current.input)
            assertEquals(null, current.composerEditor.composition)
            assertTrue(ime.setSelection(1, 1))
            assertEquals(TextRange(1), current.composerEditor.selection)
            assertTrue(ime.setComposingText("ni", 1))
            assertEquals("AniB", current.input)
            assertEquals(TextRange(1, 3), current.composerEditor.composition)
            assertTrue(ime.setComposingText("nihao", 1))
            assertEquals(TextRange(1, 6), current.composerEditor.composition)
            assertTrue(ime.commitText("你好", 1))
            assertEquals("A你好B", current.input)
            assertEquals(TextRange(3), current.composerEditor.selection)
            assertEquals(null, current.composerEditor.composition)
        }
        ui.onNodeWithTag("other-field").performTouchInput { click() }
        input.assertIsNotFocused()
        ui.runOnIdle {
            assertEquals("A你好B", current.input)
            assertEquals(TextRange(3), current.composerEditor.selection)
        }
    }

    @Test
    fun onlyTheEditorsRealImeCommitCanAdvanceABufferedKey() {
        val current = SessionState("synthetic").apply { input = "AB" }
        val field = current.composerEditor
        var active: InputConnection? = null
        val observer =
            PlatformTextInputInterceptor { request, next ->
                next.startInputMethod(
                    PlatformTextInputMethodRequest { info ->
                        request.createInputConnection(info).also { active = it }
                    },
                )
            }
        ui.setContent {
            HermesTheme(darkTheme = true) {
                InterceptPlatformTextInput(observer) {
                    androidx.compose.foundation.text.BasicTextField(
                        state = field,
                        inputTransformation = current.keyboardEdits,
                        modifier = Modifier.width(240.dp).testTag("witness"),
                    )
                }
            }
        }
        ui.onNodeWithTag("witness").performTouchInput { click() }
        ui.waitUntil(5_000L) { ui.runOnUiThread { active != null } }
        ui.runOnIdle {
            val ime = requireNotNull(active)
            assertTrue(ime.finishComposingText())
            assertTrue(ime.setSelection(1, 1))
            val callbacks = mutableListOf<() -> Unit>()
            val deadlines = mutableListOf<() -> Unit>()
            val delivered = mutableListOf<Int>()
            val fence =
                KeyboardReentry<Int, Int>(
                    onNoEcho = { deadlines += it },
                    afterDispatch = { callbacks += it },
                    deliver = { delivered += it },
                    edits = current.keyboardEdits,
                )

            fun queue() {
                val original = field.text
                val caret = field.selection
                val unchanged = { field.text === original && field.selection == caret && field.composition == null }
                fence.shown()
                fence.before(91, true, false, { true }, unchanged)
                fence.before(7, true, false, { true }, unchanged)
                assertTrue(fence.after(7, true) { 7 })
            }

            fun posted() {
                callbacks.toList().forEach { it() }
                callbacks.clear()
            }

            fun drain() {
                posted()
                deadlines.toList().forEach { it() }
                deadlines.clear()
            }
            queue()
            // A real platform commit replaces an echo even though no KeyEvent arrived for it.
            assertTrue(ime.commitText("你", 1))
            assertEquals("A你B", current.input)
            assertEquals(TextRange(2), field.selection)
            // A real commit must advance the queue without a frame or a deadline.
            assertEquals(1, callbacks.size)
            posted()
            assertEquals(listOf(7), delivered)
            drain()
            assertEquals(listOf(7), delivered)
            queue()
            assertTrue(!fence.after(53, true) { 53 })
            assertTrue(ime.commitText("好", 1))
            assertEquals("A你好B", current.input)
            assertEquals(TextRange(3), field.selection)
            current.input = ""
            current.input = "A你好B"
            field.edit { selection = TextRange(3) }
            drain()
            assertEquals(listOf(7), delivered)
            queue()
            field.edit { selection = TextRange(0) }
            drain()
            assertEquals(listOf(7), delivered)
            queue()
            current.input = ""
            drain()
            assertEquals(listOf(7), delivered)
            assertEquals("", current.input)
            queue()
            assertTrue(ime.setComposingText("pin", 1))
            // Even an elapsed missing-echo budget cannot insert into an active candidate.
            drain()
            assertEquals(TextRange(0, 3), field.composition)
            assertEquals(listOf(7), delivered)
            assertTrue(ime.commitText("拼", 1))
            posted()
            assertEquals("拼", current.input)
            assertEquals(null, field.composition)
            assertEquals(listOf(7, 7), delivered)
            drain()
            assertEquals(listOf(7, 7), delivered)
            queue()
            assertTrue(ime.setComposingText("yin", 1))
            drain()
            assertEquals(listOf(7, 7), delivered)
            assertTrue(ime.finishComposingText())
            fence.compositionEnded()
            posted()
            assertEquals("拼yin", current.input)
            assertEquals(null, field.composition)
            assertEquals(listOf(7, 7, 7), delivered)
            drain()
            assertEquals(listOf(7, 7, 7), delivered)

            // Without a buffered follower, an actual commit unblocks the next user action
            // synchronously. It does not need to wait for a posted callback or the deadline.
            fence.shown()
            fence.before(200, true, false, { true }, { true })
            assertTrue(current.keyboardEdits.awaitingInput)
            assertTrue(ime.commitText("字", 1))
            assertTrue(!current.keyboardEdits.awaitingInput)
            drain()
            assertEquals("拼yin字", current.input)
            assertEquals(listOf(7, 7, 7), delivered)
        }
    }

    @Composable
    private fun EditableComposer(
        state: SessionState,
        sent: MutableList<String>,
    ) {
        ChatComposer(
            p = LocalPalette.current,
            session = state,
            queue = state.queue,
            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
            runningInput = RunningInput.Queue,
            onSend = { sent.add(it) },
            onStop = { error("Typing cannot stop a task") },
            keyboardSubmissionAllowed = { true },
        )
    }

    @Test
    fun systemShiftEnterInsertsOneLineAtTheCaretWithoutSubmitting() {
        val state = SessionState("shift-enter")
        val sent = mutableListOf<String>()
        lateinit var view: View
        ui.setContent {
            view = LocalView.current
            HermesTheme(darkTheme = false) { EditableComposer(state, sent) }
        }
        val field = ui.onNodeWithTag("composer-text")
        field.performTouchInput { click() }
        ui.waitUntil(5_000L) {
            ui.runOnUiThread { view.hasWindowFocus() && view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }
        }
        ui.runOnIdle {
            state.input = "甲乙"
            state.composerEditor.edit { selection = TextRange(1) }
        }
        field.assertIsFocused()
        // Use Android input dispatch and the active IME, including both modifier edges.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val start = SystemClock.uptimeMillis()
        val shifted = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON

        fun inject(
            code: Int,
            action: Int,
            modifiers: Int,
        ) {
            val event =
                KeyEvent(
                    start,
                    SystemClock.uptimeMillis(),
                    action,
                    code,
                    0,
                    modifiers,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0,
                    0,
                    android.view.InputDevice.SOURCE_KEYBOARD,
                )
            assertTrue(automation.injectInputEvent(event, true))
        }
        try {
            inject(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_DOWN, shifted)
            try {
                inject(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, shifted)
            } finally {
                inject(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP, shifted)
            }
        } finally {
            inject(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_UP, 0)
        }
        field.assertIsFocused()
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals("甲\n乙", state.input)
            assertEquals(TextRange(2), state.composerEditor.selection)
        }
    }

    /**
     * Exercise the real composer and AndroidComposeView. Inject just the dispatch interleaving:
     * hold the opening post, deliver the following hardware events, then return the IME copy.
     * This does not assert that a physical device or a particular IME produced the race.
     */
    @Test
    fun aDelayedFirstKeyProtectsTheDraftFromBothSendChordsAndKeepsLiteralInput() {
        val state = SessionState("keyboard").apply { input = "Q" }
        val sent = mutableListOf<String>()
        lateinit var view: View
        var active: InputConnection? = null
        val observer =
            PlatformTextInputInterceptor { request, next ->
                next.startInputMethod(
                    PlatformTextInputMethodRequest { info ->
                        request.createInputConnection(info).also { active = it }
                    },
                )
            }
        ui.setContent {
            view = LocalView.current
            HermesTheme(darkTheme = false) {
                InterceptPlatformTextInput(observer) {
                    EditableComposer(state, sent)
                }
            }
        }
        val field = ui.onNodeWithTag("composer-text")
        field.performTouchInput { click() }

        fun keyboard(visible: Boolean) {
            ui.waitUntil(5_000L) {
                ui.runOnUiThread { active != null && view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == visible }
            }
            ui.waitForIdle()
            field.assertIsFocused()
        }
        keyboard(true)
        val started = SystemClock.uptimeMillis()
        val visibilityBeforeHide =
            ui.runOnIdle {
                val visible = view.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                view.windowInsetsController?.hide(WindowInsets.Type.ime())
                visible
            }
        keyboard(false)

        fun down(
            code: Int,
            modifiers: Int = 0,
            repeat: Int = 0,
        ): KeyEvent {
            val now = SystemClock.uptimeMillis()
            return KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                code,
                repeat,
                modifiers,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                android.view.InputDevice.SOURCE_KEYBOARD,
            )
        }

        fun pass(event: KeyEvent): Boolean = view.dispatchKeyEventPreIme(event) || view.dispatchKeyEvent(event)
        ui.runOnIdle {
            val ime = requireNotNull(active)
            assertTrue(ime.finishComposingText())
            assertTrue(ime.setSelection(1, 1))
            val opener = down(KeyEvent.KEYCODE_A)
            val consumed = view.dispatchKeyEventPreIme(opener)
            val trace = "beforeHide=$visibilityBeforeHide " + inputWitness(view, state, opener, started)
            assertTrue(trace, !consumed)
            assertTrue(trace, state.keyboardEdits.awaitingInput)
            val ctrl = down(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON)
            pass(ctrl)
            // Only a first key is outstanding. Submitting the pre-existing draft is unsafe.
            assertTrue(view.dispatchKeyEventPreIme(down(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON)))
            pass(KeyEvent.changeAction(ctrl, KeyEvent.ACTION_UP))
            assertTrue(view.dispatchKeyEvent(down(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.META_META_ON)))
            pass(down(KeyEvent.KEYCODE_B))
            val shift = down(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_ON)
            pass(shift)
            pass(down(KeyEvent.KEYCODE_C, KeyEvent.META_SHIFT_ON))
            pass(down(KeyEvent.KEYCODE_C, KeyEvent.META_SHIFT_ON, repeat = 1))
            pass(KeyEvent.changeAction(shift, KeyEvent.ACTION_UP))
            pass(down(KeyEvent.KEYCODE_ENTER))
            assertTrue(view.dispatchKeyEventPreIme(down(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.META_META_ON)))
            assertTrue(view.dispatchKeyEvent(down(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON)))
            assertTrue(sent.isEmpty())
            assertEquals("Q", state.input)
            assertTrue(view.dispatchKeyEvent(KeyEvent(opener)))
            assertEquals("Qa", state.input)
            assertTrue(state.keyboardEdits.awaitingInput)
        }
        ui.waitUntil(3_000L) { ui.runOnUiThread { !state.keyboardEdits.awaitingInput } }
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals("QabCC\n", state.input)
            assertEquals(TextRange(state.input.length), state.composerEditor.selection)
            assertTrue(requireNotNull(active).finishComposingText())
        }
        ui.waitForIdle()
        ui.runOnIdle {
            // No pending input. A new, explicit send proceeds immediately and only once.
            assertTrue(pass(down(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON)))
            assertTrue(pass(down(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, repeat = 1)))
            assertEquals(listOf("QabCC"), sent)
        }
    }

    @Test
    fun aTapDuringAnUnresolvedKeyDoesNotResubmitAfterInputSettles() {
        val state = SessionState("pending").apply { input = "新草稿" }
        val sent = mutableListOf<String>()
        ui.setContent {
            HermesTheme(darkTheme = false) {
                ChatComposer(
                    p = LocalPalette.current,
                    session = state,
                    queue = state.queue,
                    actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                    runningInput = RunningInput.Queue,
                    onSend = { sent.add(it) },
                    onStop = { error("Cannot stop") },
                )
            }
        }
        ui.runOnIdle { state.keyboardEdits.begin() }
        ui.onNodeWithTag("composer-action").performClick()
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals("新草稿", state.input)
            state.input = "新草稿已更新"
        }
        ui.waitForIdle()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        ui.onNodeWithTag("composer-action").performClick()
        ui.runOnIdle { assertEquals(listOf("新草稿已更新"), sent) }
    }

    @Test
    fun shortRtlWindowKeepsCommandPickerAndPreservesArguments() {
        val current =
            SessionState("synthetic").apply {
                botProfile = "example"
                sessionId = "sid"
                input = "/que"
            }
        val opened = mutableListOf<Pair<SlashCommandId, String>>()
        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalSoftwareKeyboardController provides null,
            ) {
                HermesTheme(darkTheme = false) {
                    Box(Modifier.width(320.dp)) {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = current,
                            queue = current.queue,
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            availableHeight = 202.dp,
                            onSend = { error("A control must not be submitted as a chat message") },
                            onStop = { error("A command must not stop an unrelated task") },
                            slashCapabilities = SlashCommandCapabilities(sessionAuthority = true),
                            onSlashCommand = { opened += it.id to it.argument },
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("/queue").performClick()
        ui.runOnIdle {
            assertTrue(opened.isEmpty())
            assertEquals("/queue ", current.input)
        }
        ui.onNodeWithTag("composer-text").performTextReplacement("/title  新标题")
        ui.onNodeWithTag("composer-action").performClick()
        ui.runOnIdle {
            assertEquals(listOf(SlashCommandId.Title to "新标题"), opened)
            assertEquals("/title  新标题", current.input)
        }
    }
}
