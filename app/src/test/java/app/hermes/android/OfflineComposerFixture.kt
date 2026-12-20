package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.lang.reflect.Proxy

/** Reuse the same preferences across fresh controller and session instances, with no Android services. */
internal class OfflineComposerFixture : ContextWrapper(null) {
    private val stores = mutableMapOf<String, SharedPreferences>()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String,
        mode: Int,
    ): SharedPreferences =
        stores.getOrPut(name) {
            val data = mutableMapOf<String, Any?>()
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "getAll" -> data.toMap()
                    "contains" -> data.containsKey(args[0])
                    "getString", "getLong", "getInt", "getBoolean", "getFloat", "getStringSet" ->
                        data[args[0]] ?: args[1]
                    "edit", "apply" -> proxy
                    "putString", "putStringSet", "putLong", "putInt", "putBoolean", "putFloat" ->
                        proxy.also {
                            data[args[0] as String] = args[1]
                        }
                    "remove" -> proxy.also { data.remove(args[0]) }
                    "clear" -> proxy.also { data.clear() }
                    "commit" -> true
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args[0]
                    else -> error("Unexpected SharedPreferences call ${method.name}")
                }
            } as SharedPreferences
        }

    fun controller(
        account: String = "test",
        allowed: (String) -> Boolean = {
            true
        },
    ): SprintWorkspaceController {
        val url = "https://example.invalid/".toHttpUrl()
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor {
                    error("No network in offline tests")
                }.build()
        val credentials =
            object : NativeCredentialStore {
                override fun read(): NativeCredentials? = null

                override fun write(credentials: NativeCredentials?) = error("No login in offline tests")
            }
        return SprintWorkspaceController(
            this,
            Api(url, client, HermesNativeAuth(url, client, credentials)),
            account,
            CoroutineScope(Dispatchers.Unconfined),
            { 1 },
            { true },
            allowed,
        )
    }
}
