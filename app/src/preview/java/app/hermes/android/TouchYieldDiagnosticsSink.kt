package app.hermes.android

import android.content.Context

internal object TouchYieldDiagnosticsSink {
    fun emit(
        ctx: Context,
        diag: TouchYieldPauseDiagnostic,
    ) = Unit
}
