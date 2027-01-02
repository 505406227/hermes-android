package app.hermes.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class NativeAccountIdentity(
    val userId: String,
    val provider: String,
) {
    init {
        require(userId.isNotBlank() && provider.isNotBlank() && provider == provider.trim())
    }

    override fun toString() = "NativeAccountIdentity(redacted)"
}

// Keep the default identity-based toString: tokens must never appear in diagnostics.
internal class NativeCredentials(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtSeconds: Long,
    val userId: String,
    val provider: String = "nous",
    val beforeProviderIsolation: Boolean = false,
    val loginId: String? = null,
) {
    val account = NativeAccountIdentity(userId, provider)
}

internal interface NativeCredentialStore {
    fun read(): NativeCredentials?

    fun write(credentials: NativeCredentials?)
}

internal class KeystoreNativeCredentialStore(
    context: Context,
    private val origin: String,
    prefsName: String = DEFAULT_PREFS_NAME,
) : NativeCredentialStore {
    init {
        require(prefsName.isNotBlank())
    }

    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun read(): NativeCredentials? {
        val sealed = prefs.getString(origin, null) ?: return null
        return try {
            val parts = sealed.split('.', limit = 2)
            if (parts.size != 2) return null
            val secret = key(create = false) ?: return null
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])))
            cipher.updateAAD(origin.encodeToByteArray())
            val json = JSONObject(cipher.doFinal(Base64.getDecoder().decode(parts[1])).decodeToString())
            val provider = json.opt("provider") as? String ?: return null
            val loginId =
                (json.opt("login_id") as? String)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
            NativeCredentials(
                accessToken = json.getString("access"),
                refreshToken = json.getString("refresh"),
                expiresAtSeconds = json.getLong("expires"),
                userId = json.getString("user"),
                provider = provider,
                beforeProviderIsolation = !json.has("account_storage"),
                loginId = loginId,
            )
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    override fun write(credentials: NativeCredentials?) {
        val editor = prefs.edit()
        if (credentials == null) {
            editor.remove(origin)
        } else {
            val data =
                JSONObject()
                    .put("access", credentials.accessToken)
                    .put("refresh", credentials.refreshToken)
                    .put("expires", credentials.expiresAtSeconds)
                    .put("user", credentials.userId)
                    .put("provider", credentials.provider)
                    .put("account_storage", 2)
                    .apply {
                        val safeLoginId =
                            credentials.loginId
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
                        if (safeLoginId != null) put("login_id", safeLoginId)
                    }
            try {
                val cipher = Cipher.getInstance(TRANSFORM)
                cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
                cipher.updateAAD(origin.encodeToByteArray())
                val encoder = Base64.getEncoder()
                val ciphertext = encoder.encodeToString(cipher.doFinal(data.toString().encodeToByteArray()))
                editor.putString(origin, encoder.encodeToString(cipher.iv) + "." + ciphertext)
            } catch (_: GeneralSecurityException) {
                throw NativeSignInException("手机无法安全保存登录信息")
            }
        }
        if (!editor.commit()) throw NativeSignInException("手机无法保存登录状态")
    }

    private companion object {
        const val DEFAULT_PREFS_NAME = "hermes_native_login"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val KEY_ALIAS = "hermes.native.login.v1"

        @Synchronized
        fun key(create: Boolean): SecretKey? {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keys.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            if (!create) return null
            val spec =
                KeyGenParameterSpec
                    .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec)
                generateKey()
            }
        }
    }
}
