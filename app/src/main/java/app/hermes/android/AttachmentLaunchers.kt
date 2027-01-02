package app.hermes.android

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.hermes.android.designsystem.LocalHermesSemanticColors
import java.util.UUID

private class ComposerCameraContract : ActivityResultContracts.TakePicture() {
    override fun createIntent(
        context: Context,
        input: Uri,
    ): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri(context.getString(R.string.app_name), input)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
}

/** Register outside the keyed chat screen so changing conversations cannot redirect a picker result. */
@Composable
internal fun rememberComposerAttachmentIntake(
    state: ChatState,
    store: ComposerAttachmentStore,
    canEdit: (SessionState) -> Boolean = { true },
    roomScope: (SessionState) -> HostedGroups.AttachmentScope? = { null },
    profileAccess: (SessionState) -> PhoneProfileAccess? = { null },
    onAdd: (SessionState, List<ComposerAttachment>) -> Boolean,
): AttachmentIntake {
    val append by rememberUpdatedState(onAdd)
    val editable by rememberUpdatedState(canEdit)
    val currentRoom by rememberUpdatedState(roomScope)
    val currentAccess by rememberUpdatedState(profileAccess)
    val context = LocalContext.current
    val currentLocale by rememberUpdatedState(LocalHermesLocale.current)
    val intake =
        remember(state, store, state.authGeneration) {
            AttachmentIntake(
                state,
                store,
                { editable(it) },
                { currentRoom(it) },
                { currentAccess(it) },
                locale = { currentLocale },
                context = context,
            ) { session, files ->
                append(session, files)
            }
        }
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    var capture by rememberSaveable { mutableStateOf<String?>(null) }
    var captureRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    var captureAccountKey by rememberSaveable { mutableStateOf<String?>(null) }

    fun consume(
        kind: AttachmentSource,
        selected: Boolean,
    ): AttachmentOwner? {
        if (waiting != kind.name) return null
        waiting = null
        val owner = intake.pickerOwner
        intake.pickerOwner = null
        // Process recreation can restore an external result before its original in-memory chat exists.
        if (selected && owner == null && state.logged) {
            state.hint = "应用已重启，请重新选择附件"
        }
        return owner
    }
    val photos =
        rememberLauncherForActivityResult(remember { ActivityResultContracts.PickMultipleVisualMedia(MAX_COMPOSER_IMAGES) }) {
            intake.accept(consume(AttachmentSource.Photos, it.isNotEmpty()), it, photoOnly = true)
        }
    val files =
        rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenMultipleDocuments() }) {
            intake.accept(consume(AttachmentSource.Files, it.isNotEmpty()), it, photoOnly = false)
        }
    val camera =
        rememberLauncherForActivityResult(remember { ComposerCameraContract() }) { saved ->
            val output = capture?.let(Uri::parse)
            val reqId = captureRequestId
            val originAccountKey = captureAccountKey
            capture = null
            captureRequestId = null
            captureAccountKey = null
            val prefs = state.drafts?.preferences
            val currentAccountKey = state.drafts?.accountKey
            val owner = consume(AttachmentSource.Camera, saved)
            val markSaved =
                if (saved &&
                    output != null &&
                    prefs != null &&
                    reqId != null &&
                    originAccountKey == currentAccountKey
                ) {
                    PendingCameraCaptureStore.markCaptured(prefs, reqId, expectedAccountKey = originAccountKey) != null
                } else {
                    false
                }
            when (
                decideCameraResult(
                    saved = saved,
                    hasOutputUri = output != null,
                    hasPrefsAndRequestId = prefs != null && reqId != null,
                    originAccountKey = originAccountKey,
                    currentAccountKey = currentAccountKey,
                    markCapturedSucceeded = markSaved,
                    ownerMatches = owner != null && intake.owns(owner),
                )
            ) {
                CameraResultAction.DISCARD_CANCELLED -> {
                    if (originAccountKey == currentAccountKey) {
                        if (prefs != null && reqId != null) {
                            PendingCameraCaptureStore.removeRecord(prefs, reqId, expectedAccountKey = originAccountKey)
                        }
                        store.discardCapture(output)
                    }
                }
                CameraResultAction.REJECT_ACCOUNT_MISMATCH -> {
                    state.hint = "账号已切换，拍摄的照片未加入当前账号"
                }
                CameraResultAction.FAIL_MARK_CAPTURED -> {
                    val msg = "拍照记录保存失败，未能确认已保留，请检查存储空间后重试"
                    state.hint = msg
                    intake.cameraRecoveryRevision++
                    if (owner != null && intake.owns(owner)) {
                        owner.session.queueNotice = msg
                        owner.session.feedback.report(SessionIssue.Attachments, msg)
                    }
                }
                CameraResultAction.DELIVER_TO_OWNER -> {
                    val targetOwner = requireNotNull(owner)
                    val targetUri = requireNotNull(output)
                    if (prefs != null && reqId != null) {
                        intake.deliverCapturedPhoto(reqId, targetOwner, targetUri, expectedAccountKey = originAccountKey)
                    } else {
                        intake.accept(targetOwner, listOf(targetUri), photoOnly = true, captured = true)
                    }
                }
                CameraResultAction.RETAIN_FOR_ORIGINAL_DRAFT -> {
                    intake.cameraRecoveryRevision++
                    state.hint = "照片已保留，返回原会话后可加入草稿"
                }
            }
        }
    val permission =
        rememberLauncherForActivityResult(remember { ActivityResultContracts.RequestMultiplePermissions() }) {
            intake.photoAccessRevision++
        }
    SideEffect {
        intake.askPermission = { permission.launch(composerPhotoPermissions()) }
        intake.launchSystem = { owner, kind ->
            if (waiting == null) {
                waiting = kind.name
                intake.pickerOwner = owner
                try {
                    when (kind) {
                        AttachmentSource.Photos -> photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        AttachmentSource.Files -> files.launch(arrayOf("*/*"))
                        AttachmentSource.Camera -> {
                            val output = store.newCapture()
                            val reqId = UUID.randomUUID().toString()
                            val prefs = state.drafts?.preferences
                            val acctKey = state.drafts?.accountKey
                            val launchSaved =
                                if (prefs != null) {
                                    PendingCameraCaptureStore.recordLaunch(
                                        prefs,
                                        PendingCameraCapture(
                                            requestId = reqId,
                                            captureUri = output.toString(),
                                            targetSlot = owner.session.composerSlot,
                                            botProfile = owner.session.botProfile,
                                            sessionId = owner.session.historySessionId,
                                            hostedRoomKey = owner.session.hostedRoomKey,
                                            status = PendingCaptureStatus.LAUNCHED,
                                            accountKey = acctKey,
                                        ),
                                    )
                                } else {
                                    false
                                }
                            if (decideCameraLaunch(hasPrefs = prefs != null, recordLaunchSaved = launchSaved) ==
                                CameraLaunchOutcome.ABORT_PERSIST_FAILED
                            ) {
                                waiting = null
                                intake.pickerOwner = null
                                capture = null
                                captureRequestId = null
                                captureAccountKey = null
                                store.discardCapture(output)
                                val msg = "无法保存拍照记录，请检查存储空间后重试"
                                owner.session.queueNotice = msg
                                owner.session.feedback.report(SessionIssue.Attachments, msg)
                                state.hint = msg
                            } else {
                                capture = output.toString()
                                captureRequestId = reqId
                                captureAccountKey = acctKey
                                camera.launch(output)
                            }
                        }
                    }
                } catch (_: Exception) {
                    waiting = null
                    intake.pickerOwner = null
                    val reqId = captureRequestId
                    val acctKey = captureAccountKey
                    captureRequestId = null
                    captureAccountKey = null
                    if (reqId != null) {
                        state.drafts?.preferences?.let {
                            PendingCameraCaptureStore.removeRecord(it, reqId, expectedAccountKey = acctKey)
                        }
                    }
                    store.discardCapture(capture?.let(Uri::parse))
                    capture = null
                    owner.session.queueNotice =
                        when (kind) {
                            AttachmentSource.Camera -> "此设备无法打开相机"
                            else -> "无法打开系统选择器"
                        }
                }
            }
        }
    }
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle
    DisposableEffect(lifecycle, intake) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) intake.photoAccessRevision++
            }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            intake.launchSystem = null
            intake.askPermission = null
        }
    }
    return intake
}

@Composable
internal fun PendingCameraCaptureBar(
    captures: List<PendingCameraCapture>,
    onRetry: (PendingCameraCapture) -> Unit,
    onDiscard: (PendingCameraCapture) -> Unit,
) {
    val first = captures.firstOrNull() ?: return
    val semantic = LocalHermesSemanticColors.current
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        color = semantic.warningContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text =
                        if (captures.size == 1) {
                            "有 1 张拍摄照片尚未加入草稿"
                        } else {
                            "有 ${captures.size} 张拍摄照片尚未加入草稿"
                        },
                    color = semantic.onWarningContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
                first.failureReason?.takeIf(String::isNotBlank)?.let { reason ->
                    Text(
                        text = reason,
                        color = semantic.onWarningContainer,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            TextButton(onClick = { onRetry(first) }) {
                Text("加入草稿")
            }
            TextButton(onClick = { onDiscard(first) }) {
                Text("丢弃")
            }
        }
    }
}
