package app.hermes.android

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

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
    val intake =
        remember(state, store, state.authGeneration) {
            AttachmentIntake(state, store, { editable(it) }, { currentRoom(it) }, { currentAccess(it) }) { session, files ->
                append(session, files)
            }
        }
    var waiting by rememberSaveable { mutableStateOf<String?>(null) }
    var capture by rememberSaveable { mutableStateOf<String?>(null) }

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
            capture = null
            val owner = consume(AttachmentSource.Camera, saved)
            if (saved && output != null) {
                intake.accept(owner, listOf(output), photoOnly = true, captured = true)
            } else {
                store.discardCapture(output)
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
                            capture = output.toString()
                            camera.launch(output)
                        }
                    }
                } catch (_: Exception) {
                    waiting = null
                    intake.pickerOwner = null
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
