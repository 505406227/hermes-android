package app.hermes.android.gateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android owns all credential access. No preferences from the remote client are shared. */
internal class ProviderVault(
    context: Context,
) {
    private val legacyConfig = File(context.noBackupFilesDir, "hermes-home/.hermes/config.yaml")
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

    private val associatedData get() = "providers:2:$instance".toByteArray()

    private fun decrypt(
        payload: String,
        aad: ByteArray,
    ): String {
        val data = Base64.decode(payload, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(data, 12, data.size - 12)
        return try {
            plain.decodeToString()
        } finally {
            plain.fill(0)
        }
    }

    /** First slot is the saved default. Commit an edit and its selection together. */
    @Synchronized
    fun read(): List<Provider> {
        val payload = prefs.getString("providers", null)
        if (payload != null) {
            val saved = JSONArray(decrypt(payload, associatedData))
            return List(saved.length()) { Provider.decode(saved.getJSONObject(it)) }
        }
        val old = prefs.getString("provider", null) ?: return emptyList()
        val base = checkNotNull(PhoneProtocol.endpoint(prefs.getString("base", "").orEmpty()))
        val model = checkNotNull(prefs.getString("model", null)?.takeIf(PhoneProtocol.modelId::matches))
        val credential = decrypt(old, "$instance\n$base\n$model".toByteArray())
        val route =
            runCatching {
                require(legacyConfig.length() in 1..524288)
                val config = JSONObject(legacyConfig.readText()).getJSONObject("model")
                require(config.optString("default") == model && config.optString("provider") == "custom")
                RelayRoute.legacy(config)
            }.getOrNull()
        return listOf(Provider(base, model, credential, route = route)).also(::store)
    }

    @Synchronized
    fun store(entries: List<Provider>) {
        require(entries.map { it.id }.distinct().size == entries.size)
        val edit =
            prefs
                .edit()
                .remove("provider")
                .remove("model")
                .remove("base")
                .remove("hasKey")
        if (entries.isEmpty()) {
            check(edit.remove("providers").commit())
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        cipher.updateAAD(associatedData)
        val bytes = JSONArray(entries.map { it.encode() }).toString().toByteArray()
        val data =
            try {
                cipher.iv + cipher.doFinal(bytes)
            } finally {
                bytes.fill(0)
            }
        check(edit.putString("providers", Base64.encodeToString(data, Base64.NO_WRAP)).commit())
    }

    fun summary() =
        JSONObject()
            .put("instance", instance)
            .put("profiles", JSONArray(read().map { it.summary() }))
            .toString()

    fun resolve(config: JSONObject): Provider {
        val id = config.optString("id")
        val original = id.takeIf { it.isNotEmpty() }?.let { selected -> read().single { it.id == selected } }
        if (original?.account != null) {
            require(config.optString("key").isEmpty() && config.optString("base") == original.url.toString())
            return original.copy(model = config.optString("model", original.model).trim())
        }
        val base = requireNotNull(PhoneProtocol.endpoint(config.getString("base")))
        val model = config.optString("model").trim()
        val name = config.optString("label").trim().ifEmpty { PhoneProtocol.label(base) }
        require(name.length <= 80 && name.none(Char::isISOControl))
        val secret =
            if (config.optBoolean("reuse")) {
                require(original != null && original.url == base)
                original.key
            } else {
                config.getString("key").trim()
            }
        require(PhoneProtocol.validKey(secret) && (base.host != "ollama.com" || secret.isNotEmpty()))
        val mode =
            when {
                config.has("apiMode") -> config.getString("apiMode").also { require(it in Provider.VALID_API_MODES) }
                original != null && original.url == base -> original.apiMode
                else -> Provider.detectApiMode(base)
            }
        return original?.edit(base, model, secret, name, mode) ?: Provider(base, model, secret, label = name, apiMode = mode)
    }

    @Synchronized
    fun rememberAccount(
        provider: AccountProvider,
        model: String,
    ): String {
        val saved = read()
        val entry =
            saved.firstOrNull { it.account == provider }?.let {
                it.copy(model = model.ifEmpty { it.model })
            } ?: Provider(provider.url, model, "", label = provider.label, account = provider)
        store(listOf(entry) + saved.filterNot { it.account == provider })
        return entry.id
    }

    fun save(config: JSONObject) {
        val entry = resolve(config)
        require(PhoneProtocol.modelId.matches(entry.model))
        val rest = read().filterNot { it.id == entry.id }
        store(listOf(entry) + rest)
    }

    fun forget(id: String) {
        val entries = read()
        require(entries.any { it.id == id })
        store(entries.filterNot { it.id == id })
    }

    companion object {
        private const val ALIAS = "hermes.on.device.model.v1"
    }
}
