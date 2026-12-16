package app.hermes.android.gateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.hermes.device.PhoneProtocol
import okhttp3.HttpUrl
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Provider(
    val url: HttpUrl,
    val model: String,
    val key: String,
)

/** Android owns all credential access. No preferences from the remote client are shared. */
internal class ProviderVault(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)
    val instance: String =
        prefs.getString("home", null)?.takeIf(PhoneProtocol.instance::matches)
            ?: UUID.randomUUID().toString().replace("-", "").also {
                check(prefs.edit().putString("home", it).commit())
            }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val spec =
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(spec)
            }.generateKey()
    }

    fun summary(): String =
        JSONObject()
            .put("instance", instance)
            .put("configured", prefs.contains("provider"))
            .put("base", prefs.getString("base", PhoneProtocol.OLLAMA))
            .put("model", prefs.getString("model", PhoneProtocol.SUGGESTED_MODEL))
            .put("hasKey", prefs.getBoolean("hasKey", false))
            .toString()

    fun read(): Provider {
        val base = checkNotNull(PhoneProtocol.endpoint(prefs.getString("base", "").orEmpty()))
        val model = checkNotNull(prefs.getString("model", null)?.takeIf(PhoneProtocol.modelId::matches))
        val data = Base64.decode(checkNotNull(prefs.getString("provider", null)), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        cipher.updateAAD("$instance\n$base\n$model".toByteArray())
        val plain = cipher.doFinal(data, 12, data.size - 12)
        return try {
            Provider(base, model, plain.decodeToString())
        } finally {
            plain.fill(0)
        }
    }

    fun save(config: JSONObject) {
        val url = requireNotNull(PhoneProtocol.endpoint(config.getString("base")))
        val model = config.getString("model").trim()
        require(PhoneProtocol.modelId.matches(model))
        // An edit to the URL must never send a saved secret to a different destination.
        val secret =
            if (config.optBoolean("reuse")) {
                val old = read()
                require(old.url == url)
                old.key
            } else {
                config.getString("key").trim()
            }
        require(PhoneProtocol.validKey(secret))
        require(url.host != "ollama.com" || secret.isNotEmpty())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        cipher.updateAAD("$instance\n$url\n$model".toByteArray())
        val bytes = secret.toByteArray()
        val data =
            try {
                cipher.iv + cipher.doFinal(bytes)
            } finally {
                bytes.fill(0)
            }
        check(
            prefs
                .edit()
                .putString("provider", Base64.encodeToString(data, Base64.NO_WRAP))
                .putString("base", url.toString())
                .putString("model", model)
                .putBoolean("hasKey", secret.isNotEmpty())
                .commit(),
        )
    }

    fun forget() {
        check(
            prefs
                .edit()
                .remove("provider")
                .remove("model")
                .remove("base")
                .remove("hasKey")
                .commit(),
        )
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
    }

    companion object {
        private const val ALIAS = "hermes.on.device.model.v1"
    }
}
