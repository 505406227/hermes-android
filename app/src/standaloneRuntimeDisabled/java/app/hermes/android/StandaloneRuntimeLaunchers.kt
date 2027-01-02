package app.hermes.android

/** No-op launcher locator compiled when `-PenableStandaloneRuntime` is unset. */
internal object StandaloneRuntimeLaunchers {
    fun current(): StandaloneRuntimeLauncher? = null
}
