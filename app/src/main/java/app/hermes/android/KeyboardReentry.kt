package app.hermes.android

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange

/**
 * Observe user edits only during a pending crossing. A real key or IME commit can legitimately
 * change the field before the posted release. A programmatic replace or moved selection cannot.
 * This transformation never changes the buffer, selection, composition or keyboard options.
 */
internal class KeyboardEditWitness(
    val editor: TextFieldState,
) : InputTransformation {
    private class Pending(
        val initial: CharSequence,
        var caret: TextRange,
        val changed: () -> Unit,
    ) {
        var committed: String? = null
        var buffered = false
    }

    private var pending: Pending? = null

    // Sample at the actual user action, never at composition time. No submit is queued.
    val awaitingInput: Boolean
        get() = pending?.let { matches() && (it.buffered || it.committed == null || editor.composition != null) } == true

    fun buffered() {
        pending?.buffered = true
    }

    fun begin(changed: () -> Unit = {}) {
        pending = Pending(editor.text, editor.selection, changed)
    }

    // An IME can commit text instead of returning the consumed down. Only trust it after the
    // editor has applied the transformation and the selection is visible outside the edit.
    fun hasCommittedInput(): Boolean = pending?.committed != null && editor.composition == null && matches()

    fun isComposingInput(): Boolean = pending?.committed != null && editor.composition != null && matches()

    fun invalidate() {
        pending = null
    }

    fun matches(): Boolean {
        val seen = pending ?: return false
        if (seen.caret != editor.selection) return false
        val committed = seen.committed
        return if (committed == null) {
            editor.text === seen.initial && editor.composition == null
        } else {
            editor.text.contentEquals(committed)
        }
    }

    override fun TextFieldBuffer.transformInput() {
        val seen = pending ?: return
        if (originalSelection != seen.caret || !originalText.contentEquals(seen.committed ?: seen.initial)) {
            invalidate()
        } else if (changes.changeCount == 0) {
            if (selection != originalSelection) invalidate()
        } else if (length == 0 || !selection.collapsed || changes.changeCount != 1 || changes.getRange(0).collapsed) {
            // A clear, deletion or independent selection supersedes the pending input.
            invalidate()
        } else {
            // Immutable snapshot for this dispatch only. Never retain the mutable text buffer.
            seen.committed = asCharSequence().toString()
            seen.caret = selection
            seen.changed()
        }
    }
}

/**
 * Android dispatches ordinary keys through ImeInputStage. An IME may consume the opening
 * key and return it using InputConnection.sendKeyEvent on a different post-IME queue.
 * In that case another *original* input can already be at the editor. Only that crossing
 * needs a fence. Never synthesize a missing first key or sort events by key code or time.
 *
 * All text goes through the IME. Retain only a copy of a key it already let through.
 * Return those copies to the same editor after the opening down or
 * a real input commit. Drawing a frame is not a dispatch boundary. A deadline only handles
 * the exceptional case where the IME consumes the down without returning any input.
 */
internal class KeyboardReentry<K : Any, E : Any>(
    private val onNoEcho: (() -> Unit) -> Unit,
    private val afterDispatch: (() -> Unit) -> Unit,
    private val deliver: (E) -> Unit,
    private val edits: KeyboardEditWitness? = null,
    private val samePress: (K, K) -> Boolean = { _, _ -> true },
) {
    private class Opening<K : Any, E : Any>(
        val first: K,
        val ownsFocus: () -> Boolean,
        val untouched: () -> Boolean,
    ) {
        val following = mutableSetOf<K>()
        val deferred = mutableListOf<E>()
        var openingDispatched = false
        var checkingEdit = false
        var composing = false
        var deadline: Any? = null
    }

    private var opening: Opening<K, E>? = null
    var visibleInFocus = false
        private set
    private var delivering = false

    fun shown() {
        visibleInFocus = true
    }

    fun detach() {
        visibleInFocus = false
        opening = null
        edits?.invalidate()
    }

    fun before(
        key: K,
        down: Boolean,
        keyboardVisible: Boolean,
        ownsFocus: () -> Boolean,
        untouched: () -> Boolean,
    ) {
        if (delivering) return
        val current = opening
        if (current != null) {
            if (current.ownsFocus()) current.following += key else detach()
            return
        }
        if (!down || !visibleInFocus || keyboardVisible) return
        visibleInFocus = false
        if (ownsFocus() && untouched()) {
            val actual = Opening<K, E>(key, ownsFocus, untouched)
            opening = actual
            // A send chord can follow the first key even before a second character exists.
            edits?.begin { checkEditor(actual) }
            // Forget a lone down eaten by the IME. A later unrelated key should not wait.
            armExpiry(actual)
        }
    }

    private fun armExpiry(current: Opening<K, E>) {
        // Never capture the opening draft, press or owner in a delayed callback.
        val ticket = Any()
        current.deadline = ticket
        onNoEcho {
            val waiting = opening
            if (waiting != null && waiting.deadline === ticket) release(waiting)
        }
    }

    private fun checkEditor(current: Opening<K, E>) {
        if (opening !== current || current.openingDispatched || current.checkingEdit) return
        current.checkingEdit = true
        afterDispatch {
            current.checkingEdit = false
            if (opening === current && !current.openingDispatched) {
                if (edits?.hasCommittedInput() == true) {
                    release(current)
                } else if (edits?.isComposingInput() == true) {
                    current.composing = true
                } else {
                    detach()
                }
            }
        }
    }

    fun compositionEnded() {
        val current = opening ?: return
        if (current.composing) {
            current.composing = false
            // finishComposingText can end a word without changing its text.
            checkEditor(current)
        }
    }

    fun after(
        key: K,
        down: Boolean,
        copy: () -> E,
    ): Boolean {
        if (delivering) return false
        val current = opening ?: return false
        if (!current.ownsFocus()) {
            detach()
            return false
        }
        if (current.deferred.isNotEmpty() && !(edits?.matches() ?: current.untouched())) {
            // The user already replaced this draft. Let new input through immediately.
            detach()
            return false
        }
        if (current.openingDispatched ||
            current.deferred.isNotEmpty() &&
            (!down || edits?.hasCommittedInput() == true)
        ) {
            // Only a down can be the opening key. The IME may return distinct copies
            // for subsequent downs and ups as well. None can overtake a buffered original.
            current.deferred += copy()
            return true
        }
        // A returned copy can have a new Android object identity. A later copy of a different
        // physical press is not proof that the opener reached the editor.
        if (key == current.first || !current.following.remove(key) && samePress(current.first, key)) {
            if (down) {
                current.openingDispatched = true
                if (current.deferred.isEmpty()) {
                    opening = null
                    edits?.invalidate()
                } else {
                    afterDispatch { release(current) }
                }
            }
            return false
        }
        if (current.deferred.isEmpty()) {
            if (!down) return false
            if (!current.untouched() || edits?.matches() == false) {
                detach()
                return false
            }
            edits?.buffered()
            // Start the no-echo budget at the actual crossing, even if the IME was slow
            // before that. Later keys, key ups and animation frames cannot shorten or extend it.
            armExpiry(current)
        }
        current.deferred += copy()
        return true
    }

    private fun release(current: Opening<K, E>) {
        if (opening !== current) return
        if (current.deferred.isNotEmpty() && !current.openingDispatched && edits?.isComposingInput() == true) {
            // An active composing word is an IME response, not a missing echo. Neither expiry
            // nor a modifier should inject a key into a candidate before it is committed.
            if (current.ownsFocus()) current.composing = true else detach()
            return
        }
        opening = null
        delivering = true
        try {
            if (current.deferred.isEmpty() || !(edits?.matches() ?: current.untouched())) return
            for (event in current.deferred) {
                if (!current.ownsFocus() || edits?.matches() == false) return
                deliver(event)
            }
        } finally {
            edits?.invalidate()
            delivering = false
        }
    }
}

/** Only equality is used. The framework owns the original KeyEvent. */
private data class PhysicalDispatch(
    val instance: Int,
    val device: Int,
    val source: Int,
    val scan: Int,
    val key: Int,
    val action: Int,
    val shifted: Boolean,
    val repeat: Int,
)

/** A modifier never starts or releases a crossing. While one is pending, a literal Shift
 * character, a repeated printable key or a chat newline can follow the ordinary letters.
 * Never buffer a command, dead key, IME editor action or a system-generated control. */
internal fun KeyEvent.isPlainReentryKey(
    waiting: Boolean = false,
    multiline: Boolean = false,
): Boolean {
    if (action != KeyEvent.ACTION_DOWN &&
        action != KeyEvent.ACTION_UP ||
        !isFromSource(InputDevice.SOURCE_KEYBOARD) ||
        isCanceled ||
        isSystem ||
        flags and (KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_FALLBACK or KeyEvent.FLAG_EDITOR_ACTION) != 0 ||
        !hasNoModifiers() &&
        !(waiting && hasModifiers(KeyEvent.META_SHIFT_ON)) ||
        !waiting &&
        (repeatCount > 0 || isLongPress)
    ) {
        return false
    }
    if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) return waiting && multiline
    return isPrintingKey && unicodeChar != 0 && unicodeChar and KeyCharacterMap.COMBINING_ACCENT == 0
}

private fun KeyEvent.physicalDispatch(
    waiting: Boolean,
    multiline: Boolean,
): PhysicalDispatch? {
    if (!isPlainReentryKey(waiting, multiline)) return null
    return PhysicalDispatch(System.identityHashCode(this), deviceId, source, scanCode, keyCode, action, isShiftPressed, repeatCount)
}

// This upper bound applies only to a missing reply. An ordinary key, IME echo or commit never
// waits for it. Do not try to recover an absent down by generating or replaying the first key.
private const val NO_ECHO_LIMIT_MS = 300L

/** For ordinary chat and model-search text only. Never apply to secrets or transformed fields. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.keepKeyboardOrder(
    edits: KeyboardEditWitness,
    allowed: () -> Boolean = { true },
    onUnsettledSend: (() -> Unit)? = null,
    multiline: Boolean = onUnsettledSend != null,
): Modifier {
    val editor = edits.editor
    val view = LocalView.current
    val permission = rememberUpdatedState(allowed)
    val accessibility = remember(view) { view.context.getSystemService(AccessibilityManager::class.java) }
    val fence =
        remember(view, edits) {
            KeyboardReentry<PhysicalDispatch, KeyEvent>(
                onNoEcho = { callback -> view.postDelayed({ callback() }, NO_ECHO_LIMIT_MS) },
                afterDispatch = { callback -> view.post { callback() } },
                deliver = { view.dispatchKeyEvent(it) },
                edits = edits,
                // Equality of the physical dispatch only. Never inspect entered text or sort by time.
                samePress = { original, copy -> original.copy(instance = copy.instance) == copy },
            )
        }
    val focused = remember(fence) { androidx.compose.runtime.mutableStateOf(false) }

    // Use the same window for both observations. The IME may already be hidden by the
    // next composition, and a search popup above it can have a zero bottom inset.
    fun observeIme(): Boolean? {
        val visible = view.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
        if (visible == true && focused.value && view.isFocused && view.hasWindowFocus()) fence.shown()
        return visible
    }

    val composing = editor.composition != null
    SideEffect { if (!composing) fence.compositionEnded() }
    DisposableEffect(fence) {
        // Install with the editor, not one recomposition after it gains focus. Never replace
        // Compose's insets callbacks or read insets on each frame once visibility is known.
        val tree = view.viewTreeObserver
        val draw =
            ViewTreeObserver.OnPreDrawListener {
                if (!fence.visibleInFocus && focused.value) observeIme()
                true
            }
        val focus =
            ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (!hasFocus) {
                    fence.detach()
                } else if (focused.value) {
                    observeIme()
                }
            }
        tree.addOnPreDrawListener(draw)
        tree.addOnWindowFocusChangeListener(focus)
        onDispose {
            if (tree.isAlive) {
                tree.removeOnPreDrawListener(draw)
                tree.removeOnWindowFocusChangeListener(focus)
            }
            fence.detach()
        }
    }
    return onFocusChanged { focus ->
        focused.value = focus.isFocused
        if (focus.isFocused) observeIme() else fence.detach()
    }.onPreInterceptKeyBeforeSoftKeyboard { e ->
        // Back can dismiss a just-opened keyboard before the next draw. Observe it but
        // never consume Back, request focus, show the keyboard or change a candidate.
        val visible = observeIme()
        val event = e.nativeKeyEvent
        if (editor.composition != null) return@onPreInterceptKeyBeforeSoftKeyboard false
        val waiting = edits.awaitingInput
        if (waiting &&
            onUnsettledSend != null &&
            e.hermesShortcut(composerFocused = true) == ExternalShortcutAction.SendMessage
        ) {
            // The IME can finish before this same chord reaches the post-IME queue.
            // Reject the command now. Never store a pending send or manufacture another key.
            if (event.repeatCount == 0 && !event.isCanceled) onUnsettledSend()
            return@onPreInterceptKeyBeforeSoftKeyboard true
        }
        val key = event.physicalDispatch(waiting, multiline = multiline)
        if (key != null) {
            val window = view.windowToken
            val text = editor.text
            val selection = editor.selection
            fence.before(
                key,
                event.action == KeyEvent.ACTION_DOWN,
                keyboardVisible = visible != false,
                ownsFocus = {
                    window != null &&
                        view.windowToken === window &&
                        view.isAttachedToWindow &&
                        view.isFocused &&
                        view.hasWindowFocus() &&
                        focused.value &&
                        accessibility?.isTouchExplorationEnabled != true &&
                        allowed() &&
                        permission.value()
                },
                untouched = { editor.composition == null && editor.text === text && editor.selection == selection },
            )
        }
        false
    }.onPreviewKeyEvent { e ->
        // An IME candidate can start between the two dispatch stages. Its keystrokes
        // belong to the composing word, never to an earlier hardware crossing.
        if (editor.composition != null) return@onPreviewKeyEvent false
        val event = e.nativeKeyEvent
        val key =
            event.physicalDispatch(
                waiting = edits.awaitingInput,
                multiline = multiline,
            ) ?: return@onPreviewKeyEvent false
        fence.after(key, event.action == KeyEvent.ACTION_DOWN) { KeyEvent(event) }
    }
}
