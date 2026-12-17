package app.hermes.android

import android.Manifest
import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionManager
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.content.Context
import android.content.pm.PackageManager
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * These are two optional exact provider IDs, not Android-wide function names. Only the already
 * selected system clock may handle them. No model-provided IDs, arguments or returned intents.
 * A negative probe permits a visible Intent. An uncertain invocation never permits a retry.
 */
internal suspend fun guideDisplayFunction(
    kind: GuideDirectKind,
    permitted: () -> Boolean,
    enabled: suspend (String) -> Boolean,
    execute: suspend (String) -> Boolean,
): String? {
    val id = kind.displayFunction ?: return null
    if (!permitted()) return "已取消"
    val available = try {
        withTimeoutOrNull(600L) { enabled(id) } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    currentCoroutineContext().ensureActive()
    if (!permitted()) return "已取消"
    if (!available) return null
    val done = try {
        withTimeoutOrNull(3500L) { execute(id) } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    currentCoroutineContext().ensureActive()
    if (!permitted()) return "已取消"
    return if (done) GuideDirectCommand(kind).handoff() else "请在时钟里查看"
}

@RequiresApi(36)
internal suspend fun guideDirectFunction(
    context: Context,
    pkg: String,
    kind: GuideDirectKind,
    permitted: () -> Boolean,
): String? {
    fun canInvoke() = context.checkSelfPermission(Manifest.permission.EXECUTE_APP_FUNCTIONS) == PackageManager.PERMISSION_GRANTED
    if (!canInvoke()) return null
    val manager = context.getSystemService(AppFunctionManager::class.java) ?: return null
    return guideDisplayFunction(
        kind,
        permitted = { permitted() && canInvoke() },
        enabled = { id ->
            val enabled = CompletableDeferred<Boolean>()
            // API 36 reports an absent declaration or a caller outside the OS allowlist via onError.
            manager.isAppFunctionEnabled(
                id, pkg, context.mainExecutor,
                object : OutcomeReceiver<Boolean, Exception> {
                    override fun onResult(result: Boolean) { enabled.complete(result) }
                    override fun onError(error: Exception) { enabled.complete(false) }
                },
            )
            enabled.await()
        },
        execute = { id ->
            val reply = CompletableDeferred<Boolean>()
            val signal = CancellationSignal()
            try {
                manager.executeAppFunction(
                    ExecuteAppFunctionRequest.Builder(pkg, id).build(), context.mainExecutor, signal,
                    object : OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> {
                        override fun onResult(result: ExecuteAppFunctionResponse) { reply.complete(true) }
                        override fun onError(error: AppFunctionException) { reply.complete(false) }
                    },
                )
                reply.await()
            } finally {
                if (!reply.isCompleted) signal.cancel()
            }
        },
    )
}
