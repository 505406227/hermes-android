package app.hermes.android

import android.content.Context

internal object TouchYieldDiagnosticsSink {
    fun isEnabled(ctx: Context): Boolean = false

    fun emit(
        ctx: Context,
        diag: TouchYieldPauseDiagnostic,
    ) = Unit
}
