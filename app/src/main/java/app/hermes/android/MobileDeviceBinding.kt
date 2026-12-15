package app.hermes.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

private const val INSTALL_KEY = "mo.mobile.connector.v2"
private const val PREVIOUS_INSTALL_KEY = "mo.mobile.connector.v1"

internal class MissingMobileBinding : IllegalStateException("原安装密钥不可用，远端权限未确认")

/** Withdrawal must never create a key. A freshly generated token cannot revoke a prior device. */
@Synchronized
internal fun existingMobileBinding(
    account: AccountStorageScope,
    profile: String,
    previous: Boolean,
): MobileBinding {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val alias = if (previous) PREVIOUS_INSTALL_KEY else INSTALL_KEY
    val key = keyStore.getKey(alias, null) as? SecretKey ?: throw MissingMobileBinding()
    return deriveMobileBinding(key, account.identity, profile)
}

@Synchronized
internal fun mobileBinding(
    account: AccountStorageScope,
    profile: String,
): MobileBinding {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val key =
        store.getKey(INSTALL_KEY, null) as? SecretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(INSTALL_KEY, KeyProperties.PURPOSE_SIGN).build())
                generateKey()
            }
    return deriveMobileBinding(key, account.identity, profile)
}

internal fun deriveMobileBinding(
    key: SecretKey,
    identity: String,
    profile: String,
): MobileBinding {
    fun derive(purpose: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal("$purpose:$identity:$profile".encodeToByteArray()))
    }
    return MobileBinding("android-" + derive("device").take(24), derive("token"))
}
