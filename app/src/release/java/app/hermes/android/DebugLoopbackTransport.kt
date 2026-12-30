package app.hermes.android

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal object DebugLoopbackTransport {
    fun configure(
        ctx: Context,
        origin: HttpUrl,
        base: OkHttpClient,
    ): OkHttpClient = base
}
