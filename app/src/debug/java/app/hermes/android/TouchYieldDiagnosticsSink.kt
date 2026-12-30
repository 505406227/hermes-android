package app.hermes.android

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal object TouchYieldDiagnosticsSink {
    internal const val OPT_IN_MARKER_FILE = "debug_touch_yield_diag.flag"
    internal const val MAX_MARKER_BYTES = 64L

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var sink: ((String) -> Unit)? = null

    fun isEnabled(ctx: Context): Boolean = BuildConfig.DEBUG && (enabled || isEmulatorMarkerEnabled(ctx))

    fun emit(
        ctx: Context,
        diag: TouchYieldPauseDiagnostic,
    ) {
        if (!isEnabled(ctx)) return
        emitIfEnabled(markerEnabled = true, diag = diag)
    }

    internal fun emitForTest(diag: TouchYieldPauseDiagnostic) {
        emitIfEnabled(markerEnabled = false, diag = diag)
    }

    internal fun emitIfEnabled(
        markerEnabled: Boolean,
        diag: TouchYieldPauseDiagnostic,
    ) {
        if (!BuildConfig.DEBUG) return
        if (!enabled && !markerEnabled) return
        val payload = diag.toLogJson()
        val overrideSink = sink
        if (overrideSink != null) {
            overrideSink(payload)
        } else {
            Log.i("HermesTouchYield", payload)
        }
    }

    internal fun isEmulatorMarkerEnabled(ctx: Context): Boolean =
        try {
            if (!BuildConfig.DEBUG) return false
            if (ctx.packageName != DebugLoopbackTransport.DEBUG_PACKAGE_NAME) return false
            if (Build.HARDWARE?.let(DebugLoopbackTransport::isLoopbackEmulator) != true) return false
            val cacheDir = ctx.cacheDir ?: return false
            if (Files.isSymbolicLink(cacheDir.toPath())) return false
            val marker = File(cacheDir, OPT_IN_MARKER_FILE)
            val path = marker.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
            if (marker.canonicalFile.parentFile != cacheDir.canonicalFile) return false
            marker.length() in 1L..MAX_MARKER_BYTES
        } catch (_: Exception) {
            false
        }

    internal fun resetForTest() {
        enabled = false
        sink = null
    }
}
