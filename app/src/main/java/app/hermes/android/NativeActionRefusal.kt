package app.hermes.android

internal enum class NativeWrite {
    Steer,
    QueueSteer,
    QueueEdit,
    Goal,
    GoalPrompt,
    Replacement,
    Side,
    Workflow,
}

/** Interpret only the failed write itself. An unrelated read that fails after the ACK says nothing about delivery. */
internal fun Exception.definitelyDeclined(action: NativeWrite): Boolean {
    if (this is ApiException) return !maybeAccepted
    if (this !is NativeGatewayRpcException) return false
    if (code == -32601 ||
        code == -32602 ||
        reason in
        setOf(
            "unknown_method",
            "method_not_found",
            "invalid_params",
            "profile_mismatch",
            "profile_not_found",
        )
    ) {
        return true
    }
    // During a targeted replacement the original turn can reject interruption AFTER the new
    // admission was stored. In particular a remote permission_denied is not definitive there.
    if (action == NativeWrite.Replacement) return false
    if (code == 4003 || reason == "permission_denied") return true
    return when (action) {
        NativeWrite.Steer ->
            reason in
                setOf(
                    "unsupported_control",
                    "stale_generation",
                    "steer_unavailable",
                    "execution_not_ready",
                    "session_idle",
                    "not_found",
                )
        NativeWrite.QueueSteer ->
            reason in
                setOf(
                    "unsupported_control",
                    "steer_unavailable",
                    "session_idle",
                    "admission_started",
                )
        NativeWrite.QueueEdit -> reason in setOf("unsupported_control", "admission_started")
        NativeWrite.Goal, NativeWrite.Side, NativeWrite.Workflow ->
            reason in
                setOf("unsupported_control", "command_unavailable")
        NativeWrite.GoalPrompt, NativeWrite.Replacement -> false
    }
}

internal fun Exception.steerResult() = if (definitelyDeclined(NativeWrite.Steer)) SteerDelivery.Rejected else SteerDelivery.Unknown
