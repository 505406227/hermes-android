package app.hermes.android

internal const val HERMES_NATIVE_GATEWAY_PROTOCOL = "hermes-native-gateway-ws-rest"

/**
 * Local Agent execution environments supported or tracked by the client.
 *
 * All environments speak the unmodified upstream Hermes native Gateway protocol (WS/REST) and
 * share the same scoped authorization model and UI contracts. No environment modifies production
 * upstream Hermes.
 */
internal enum class LocalAgentEnvironmentKind {
    /** Embedded proot runtime inside the app UID; convenient, never claims OS permission isolation. */
    EMBEDDED_PROOT,

    /** Separate-process, separate-UID runtime communicating over explicit IPC and native Gateway. */
    STANDALONE_RUNTIME,

    /** User-managed Termux companion app running unmodified Hermes over authenticated loopback. */
    COMPANION_TERMUX,

    /**
     * Experimental Android Virtualization Framework VM path. Relies on `@SystemApi` and the
     * restricted `MANAGE_VIRTUAL_MACHINE` permission, so it is unsupported on ordinary third-party
     * APKs and is never release-blocking.
     */
    AVF_EXPERIMENTAL,
}

internal enum class EnvironmentIsolationLevel {
    SAME_UID_CONVENIENCE,
    SEPARATE_UID_IPC,
    EXTERNAL_COMPANION_APP,
    HARDWARE_VM_EXPERIMENTAL,
}

internal enum class EnvironmentSupportStatus {
    SUPPORTED,
    IN_DEVELOPMENT,
    EXPERIMENTAL_UNSUPPORTED,
}

/**
 * Canonical capability and trust metadata for a local Agent execution environment.
 *
 * Enforces hard architectural invariants:
 * - [LocalAgentEnvironmentKind.EMBEDDED_PROOT] shares the app UID and cannot claim Android
 *   permission isolation.
 * - [LocalAgentEnvironmentKind.COMPANION_TERMUX] connects over native Hermes Gateway without
 *   requiring Termux `RUN_COMMAND`.
 * - [LocalAgentEnvironmentKind.AVF_EXPERIMENTAL] is non-blocking for releases.
 */
internal data class LocalAgentEnvironmentSpec(
    val kind: LocalAgentEnvironmentKind,
    val isolation: EnvironmentIsolationLevel,
    val supportStatus: EnvironmentSupportStatus,
    val nativeProtocol: String = HERMES_NATIVE_GATEWAY_PROTOCOL,
    val claimsAndroidPermissionIsolation: Boolean,
    val requiresRunCommandPermission: Boolean = false,
    val releaseBlocking: Boolean = false,
) {
    init {
        require(nativeProtocol.isNotBlank()) { "nativeProtocol must not be blank" }
        require(kind != LocalAgentEnvironmentKind.EMBEDDED_PROOT || !claimsAndroidPermissionIsolation) {
            "EMBEDDED_PROOT runs in the same Android UID and must not claim Android permission isolation"
        }
        require(kind != LocalAgentEnvironmentKind.COMPANION_TERMUX || !requiresRunCommandPermission) {
            "COMPANION_TERMUX native Gateway connection must not require RUN_COMMAND"
        }
        require(kind != LocalAgentEnvironmentKind.AVF_EXPERIMENTAL || !releaseBlocking) {
            "AVF_EXPERIMENTAL is unsupported on ordinary third-party APKs and must not be release-blocking"
        }
    }
}

internal object LocalAgentEnvironments {
    val embeddedProot =
        LocalAgentEnvironmentSpec(
            kind = LocalAgentEnvironmentKind.EMBEDDED_PROOT,
            isolation = EnvironmentIsolationLevel.SAME_UID_CONVENIENCE,
            supportStatus = EnvironmentSupportStatus.SUPPORTED,
            nativeProtocol = HERMES_NATIVE_GATEWAY_PROTOCOL,
            claimsAndroidPermissionIsolation = false,
            requiresRunCommandPermission = false,
            releaseBlocking = true,
        )

    val standaloneRuntime =
        LocalAgentEnvironmentSpec(
            kind = LocalAgentEnvironmentKind.STANDALONE_RUNTIME,
            isolation = EnvironmentIsolationLevel.SEPARATE_UID_IPC,
            supportStatus = EnvironmentSupportStatus.IN_DEVELOPMENT,
            nativeProtocol = HERMES_NATIVE_GATEWAY_PROTOCOL,
            claimsAndroidPermissionIsolation = true,
            requiresRunCommandPermission = false,
            releaseBlocking = false,
        )

    val companionTermux =
        LocalAgentEnvironmentSpec(
            kind = LocalAgentEnvironmentKind.COMPANION_TERMUX,
            isolation = EnvironmentIsolationLevel.EXTERNAL_COMPANION_APP,
            supportStatus = EnvironmentSupportStatus.IN_DEVELOPMENT,
            nativeProtocol = HERMES_NATIVE_GATEWAY_PROTOCOL,
            claimsAndroidPermissionIsolation = true,
            requiresRunCommandPermission = false,
            releaseBlocking = false,
        )

    val avfExperimental =
        LocalAgentEnvironmentSpec(
            kind = LocalAgentEnvironmentKind.AVF_EXPERIMENTAL,
            isolation = EnvironmentIsolationLevel.HARDWARE_VM_EXPERIMENTAL,
            supportStatus = EnvironmentSupportStatus.EXPERIMENTAL_UNSUPPORTED,
            nativeProtocol = HERMES_NATIVE_GATEWAY_PROTOCOL,
            claimsAndroidPermissionIsolation = true,
            requiresRunCommandPermission = false,
            releaseBlocking = false,
        )

    val all: List<LocalAgentEnvironmentSpec> =
        listOf(
            embeddedProot,
            standaloneRuntime,
            companionTermux,
            avfExperimental,
        )
}
