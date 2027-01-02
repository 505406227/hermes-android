package app.hermes.android

/** Production launcher locator compiled when `-PenableStandaloneRuntime=true`. */
internal object StandaloneRuntimeLaunchers {
    fun current(): StandaloneRuntimeLauncher? = StandaloneRuntimeSessionHost.shared
}
