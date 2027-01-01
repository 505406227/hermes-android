package app.hermes.android

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

private const val MIC = Manifest.permission.RECORD_AUDIO

/** A blocked microphone has its own settings link. Never retry it as part of a batch. */
internal fun requestableRuntimePermissions(
    permissions: List<String>,
    microphone: RuntimePermissionState,
): List<String> =
    when (microphone) {
        RuntimePermissionState.NOT_REQUESTED, RuntimePermissionState.DENIED_RETRYABLE -> permissions
        else -> permissions.filterNot { it == MIC }
    }

internal enum class DictationPermissionStep { Record, Explain, Request, Settings, KeepTyping, Ready }

internal fun dictationPermissionOnTap(
    permission: RuntimePermissionState,
    needsDisclosure: Boolean,
): DictationPermissionStep =
    when (permission) {
        RuntimePermissionState.GRANTED -> DictationPermissionStep.Record
        RuntimePermissionState.NOT_REQUESTED -> if (needsDisclosure) DictationPermissionStep.Explain else DictationPermissionStep.Request
        RuntimePermissionState.DENIED_RETRYABLE -> DictationPermissionStep.Explain
        RuntimePermissionState.PERMANENTLY_DENIED, RuntimePermissionState.UNAVAILABLE -> DictationPermissionStep.Settings
    }

/** A settings visit never carries a recording request. Only the original, live prompt can start one. */
internal fun dictationPermissionOnReturn(
    permission: RuntimePermissionState,
    promptGranted: Boolean? = null,
    currentRequest: Boolean = false,
): DictationPermissionStep =
    when {
        permission != RuntimePermissionState.GRANTED -> DictationPermissionStep.KeepTyping
        currentRequest && promptGranted == true -> DictationPermissionStep.Record
        else -> DictationPermissionStep.Ready
    }

internal class DictationAttempt(
    val disclosureResIds: List<Int> = emptyList(),
    val current: () -> Boolean,
    val beforeRequest: () -> Unit = {},
    val cancel: () -> Unit = {},
    val record: () -> Unit,
)

internal fun dispatchDictationTap(
    permission: RuntimePermissionState,
    attempt: DictationAttempt,
    onExplain: () -> Unit,
    onRequest: () -> Unit,
    onSettings: () -> Unit,
): DictationPermissionStep {
    val step = dictationPermissionOnTap(permission, attempt.disclosureResIds.isNotEmpty())
    when (step) {
        DictationPermissionStep.Record -> attempt.record()
        DictationPermissionStep.Explain -> onExplain()
        DictationPermissionStep.Request -> onRequest()
        DictationPermissionStep.Settings -> onSettings()
        else -> attempt.cancel()
    }
    return step
}

private class DictationPrompt(
    val attempt: DictationAttempt,
    val settings: Boolean,
)

@Composable
internal fun rememberDictationPermission(onExternalChange: (Boolean) -> Unit = {}): (DictationAttempt) -> Unit {
    val context = LocalContext.current
    val effectiveLocale = LocalHermesLocale.current
    val localizedContext by rememberUpdatedState(
        LocalLocalizedContext.current ?: context.forHermesLocale(effectiveLocale),
    )
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val external by rememberUpdatedState(onExternalChange)
    var prompt by remember { mutableStateOf<DictationPrompt?>(null) }
    var pending by remember { mutableStateOf<DictationAttempt?>(null) }
    // Reserve the launcher across recreation without retaining the old recording or send intent.
    var awaitingResult by rememberSaveable { mutableStateOf(false) }
    var visitingSettings by rememberSaveable { mutableStateOf(false) }

    fun report(step: DictationPermissionStep) {
        val message = if (step == DictationPermissionStep.Ready) R.string.dictation_ready else R.string.dictation_denied
        Toast.makeText(context, localizedContext.getString(message), Toast.LENGTH_LONG).show()
    }

    DisposableEffect(lifecycle, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && (visitingSettings || prompt != null)) {
                    val actual = context.microphonePermission()
                    if (visitingSettings || actual == RuntimePermissionState.GRANTED) {
                        visitingSettings = false
                        external(false)
                        prompt?.attempt?.cancel?.invoke()
                        prompt = null
                        report(dictationPermissionOnReturn(actual))
                    }
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            pending?.cancel?.invoke()
            prompt?.attempt?.cancel?.invoke()
        }
    }

    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            awaitingResult = false
            external(false)
            context.recordMicrophoneResult(results)
            val attempt = pending
            pending = null
            val current = attempt?.current?.invoke() == true
            val step = dictationPermissionOnReturn(context.microphonePermission(), results[MIC], current)
            if (attempt != null && step == DictationPermissionStep.Record) {
                attempt.record()
            } else {
                attempt?.cancel?.invoke()
                if (current) report(step)
            }
        }

    fun request(attempt: DictationAttempt) {
        if (!attempt.current() || awaitingResult || visitingSettings) {
            attempt.cancel()
            return
        }
        attempt.beforeRequest()
        pending = attempt
        awaitingResult = true
        external(true)
        try {
            launcher.launch(arrayOf(MIC))
        } catch (_: RuntimeException) {
            pending = null
            awaitingResult = false
            external(false)
            prompt = DictationPrompt(attempt, settings = true)
        }
    }

    fun visitSettings() {
        val plan =
            SystemPermissionRouter.planIntents(
                context.packageName,
                SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
            )
        visitingSettings = true
        external(true)
        if (AndroidSystemPermissionLauncher(context).launch(plan) !is SystemPermissionLaunchResult.Launched) {
            visitingSettings = false
            external(false)
            Toast.makeText(context, localizedContext.getString(R.string.dictation_settings_unavailable), Toast.LENGTH_LONG).show()
        }
    }

    prompt?.let { shown ->
        val attempt = shown.attempt
        if (attempt.current()) {
            val explanation =
                if (attempt.disclosureResIds.isNotEmpty()) {
                    val parts = ArrayList<String>(attempt.disclosureResIds.size)
                    for (resId in attempt.disclosureResIds) {
                        parts.add(stringResource(resId))
                    }
                    parts.joinToString("\n")
                } else {
                    stringResource(R.string.dictation_explanation)
                }
            SettingsConfirmDialog(
                title = stringResource(R.string.dictation_access),
                impact =
                    if (shown.settings) {
                        explanation + "\n\n" + stringResource(R.string.dictation_settings_help)
                    } else {
                        explanation
                    },
                confirmLabel =
                    stringResource(
                        if (shown.settings) R.string.dictation_open_settings else R.string.dictation_allow,
                    ),
                cancelLabel = stringResource(R.string.dictation_later),
                onDismiss = {
                    if (prompt === shown) {
                        prompt = null
                        attempt.cancel()
                    }
                },
                onConfirm = {
                    if (prompt !== shown) return@SettingsConfirmDialog
                    prompt = null
                    when {
                        !attempt.current() -> attempt.cancel()
                        shown.settings -> {
                            attempt.cancel()
                            visitSettings()
                        }
                        else -> request(attempt)
                    }
                },
            )
        } else {
            LaunchedEffect(shown) {
                if (prompt === shown) prompt = null
                attempt.cancel()
            }
        }
    }

    return start@{ attempt ->
        if (!attempt.current() || awaitingResult || prompt != null || visitingSettings) {
            attempt.cancel()
            return@start
        }
        dispatchDictationTap(
            permission = context.microphonePermission(),
            attempt = attempt,
            onExplain = { prompt = DictationPrompt(attempt, settings = false) },
            onRequest = { request(attempt) },
            onSettings = { prompt = DictationPrompt(attempt, settings = true) },
        )
    }
}
