package app.hermes.android

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The page and the draft must belong to the same visible conversation throughout a handoff. */
internal class WebDraftDelivery(
    val provenance: WebPreviewProvenance,
    private val editor: SessionState,
    private val access: TaskAccess,
    private val location: TaskLocation,
    private val attachments: AttachmentIntake,
    private val owner: AttachmentOwner,
    private val state: ChatState,
) {
    private val epoch = editor.historyEpoch
    private val binding =
        taskKey(
            editor.webScopeId,
            location.owner.login.toString(),
            location.owner.authentication.toString(),
            location.owner.grant.toString(),
            location.owner.profileEpoch.toString(),
            location.sessionEpoch.toString(),
            location.accessRevision.toString(),
            location.historySessionId,
            epoch.toString(),
        )

    fun scopeFor(
        page: WebPreviewProvenance,
        tabId: String,
    ) = page.scopeForTab(binding + tabId)

    suspend fun accept(
        store: WebCommentSessionStore,
        scope: WebCommentScopeKey,
        page: WebPageContext,
    ): WebCommentHandoffPayload? {
        if (page.provenance?.sessionScopeKey?.let { it != provenance.sessionScopeKey } == true) return null
        val selection = PasteTarget(editor)
        val original = store.stateFor(scope)

        fun current() =
            scope.tabId.startsWith(binding) &&
                scope.sessionKey == provenance.sessionScopeKey &&
                state.current === editor &&
                editor.historyEpoch == epoch &&
                access.resolve(location) === editor &&
                attachments.owns(owner) &&
                selection.current(editor) &&
                store.stateFor(scope) === original
        if (!current()) return null
        val preview = store.prepareComposerHandoff(scope, page) ?: return null
        if (preview.attachments.size > attachments.remainingPhotoSlots(editor)) return null
        val staged = mutableListOf<ComposerAttachment>()
        var saved = false
        try {
            for (crop in preview.attachments) {
                if (!current() || !SmartPastePolicy.isSupportedImageMime(crop.mime)) return null
                withContext(Dispatchers.IO) {
                    staged +=
                        attachments.store.importFile(
                            crop.fileName,
                            crop.mime,
                            crop.bytes.size.toLong(),
                            crop.bytes,
                            "web-comment:${crop.pinNumber}",
                        )
                }
            }
            if (!current()) return null
            return store.handoffToComposer(
                scope,
                WebCommentComposerPorts { payload ->
                    saved = current() &&
                        preview == payload &&
                        staged.all { it.isImage } &&
                        editor.addPreparedDraft(
                            payload.promptText,
                            staged,
                            attachments.remainingPhotoSlots(editor),
                            allowGroup = true,
                        )
                    saved
                },
                page,
            )
        } finally {
            if (!saved) withContext(NonCancellable + Dispatchers.IO) { staged.forEach(attachments.store::discard) }
        }
    }
}

internal val LocalWebDraft = staticCompositionLocalOf<WebDraftDelivery?> { null }

/** Tabs and the file tracker must agree on the physical history. Before a history
 * is bound, use only the editor's random identity, never a guessed server session. */
internal fun SessionState.previewSession(profile: String): String {
    val detached = "draft:$webScopeId"
    if (botProfile != profile || directoryLegacy || showingPreview) return detached
    hostedRoomKey?.let { return it }
    if (placeholderSid) return detached
    val id = historySessionId ?: sessionId ?: return detached
    return id.takeIf {
        validatePhysicalSessionIdForMutation(it) == null && it.sessionProfile() == null && !it.startsWith("group:")
    } ?: detached
}

@Composable
internal fun rememberWebDraftDelivery(
    accountKey: String,
    state: ChatState,
    session: SessionState,
    access: TaskAccess,
    attachments: AttachmentIntake,
): WebDraftDelivery? {
    val location = access.locate(session) ?: return null
    val target = attachments.dropOwner(session) ?: return null
    val source = session.previewSession(location.owner.profile)
    return remember(accountKey, state, session, session.historyEpoch, access, attachments, target, location, source) {
        val owner = location.owner
        WebDraftDelivery(
            WebPreviewProvenance(owner.server, accountKey, owner.profile, source),
            session,
            access,
            location,
            attachments,
            target,
            state,
        )
    }
}

@Composable
internal fun rememberCommentSubmit(
    store: WebCommentSessionStore,
    scope: WebCommentScopeKey,
    recipient: WebDraftDelivery?,
    ports: WebCommentComposerPorts? = null,
): (WebPageContext, (WebCommentHandoffPayload) -> Unit) -> Unit {
    val context = LocalContext.current
    val jobs = rememberCoroutineScope()
    var busy by remember(store, scope) { mutableStateOf(false) }
    return submit@{ page, accepted ->
        if (busy) return@submit
        busy = true
        jobs.launch {
            val result =
                try {
                    if (ports != null) {
                        store.handoffToComposer(scope, ports, page)
                    } else {
                        recipient?.accept(store, scope, page)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } finally {
                    busy = false
                }
            if (result != null) {
                accepted(result)
            } else {
                Toast.makeText(context, "批注已保留。请检查原对话、图片数量和手机存储后重试。", Toast.LENGTH_LONG).show()
            }
        }
    }
}
