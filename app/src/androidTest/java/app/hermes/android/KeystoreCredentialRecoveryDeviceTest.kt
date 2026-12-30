package app.hermes.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class KeystoreCredentialRecoveryDeviceTest {
    private fun loginPrefs(context: Context) = context.getSharedPreferences("hermes_native_login", Context.MODE_PRIVATE)

    private fun syntheticCredentials(tag: String): NativeCredentials =
        NativeCredentials(
            accessToken = "synthetic-access-$tag",
            refreshToken = "synthetic-refresh-$tag",
            expiresAtSeconds = 1_900_000_000L,
            userId = "user-$tag",
            provider = "local",
            loginId = "login-$tag",
        )

    private fun assertCredentialsEqual(
        expected: NativeCredentials,
        actual: NativeCredentials?,
    ) {
        assertNotNull(actual)
        val value = requireNotNull(actual)
        assertEquals(expected.accessToken, value.accessToken)
        assertEquals(expected.refreshToken, value.refreshToken)
        assertEquals(expected.expiresAtSeconds, value.expiresAtSeconds)
        assertEquals(expected.userId, value.userId)
        assertEquals(expected.provider, value.provider)
        assertEquals(expected.loginId, value.loginId)
        assertEquals(expected.beforeProviderIsolation, value.beforeProviderIsolation)
        assertEquals(expected.account, value.account)
    }

    private fun removeOrigins(
        context: Context,
        vararg origins: String,
    ) {
        val editor = loginPrefs(context).edit()
        for (origin in origins) editor.remove(origin)
        editor.commit()
    }

    @Test
    fun corruptNonBase64AndMissingSeparatorReturnNullWithoutAffectingControlOrigin() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val corruptOrigin = "https://keystore-malformed-$suffix.example.invalid/"
        val controlOrigin = "https://keystore-control-$suffix.example.invalid/"
        val prefs = loginPrefs(context)
        val controlStore = KeystoreNativeCredentialStore(context, controlOrigin)
        val corruptStore = KeystoreNativeCredentialStore(context, corruptOrigin)
        val controlCreds = syntheticCredentials("control-$suffix")
        try {
            controlStore.write(controlCreds)
            assertCredentialsEqual(controlCreds, controlStore.read())

            val malformedValues =
                listOf(
                    "not!valid!base64.also!not!base64",
                    Base64.getEncoder().encodeToString("missing-separator-payload".encodeToByteArray()),
                    "",
                    ".",
                )
            for (malformed in malformedValues) {
                assertTrue(prefs.edit().putString(corruptOrigin, malformed).commit())
                assertNull(corruptStore.read())
                assertCredentialsEqual(controlCreds, controlStore.read())
            }
        } finally {
            removeOrigins(context, corruptOrigin, controlOrigin)
        }
    }

    @Test
    fun truncatedAndBitFlippedGcmPayloadsReturnNullWithoutAffectingControlOrigin() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val originA = "https://keystore-gcm-source-$suffix.example.invalid/"
        val corruptOrigin = "https://keystore-gcm-corrupt-$suffix.example.invalid/"
        val controlOrigin = "https://keystore-gcm-control-$suffix.example.invalid/"
        val prefs = loginPrefs(context)
        val sourceStore = KeystoreNativeCredentialStore(context, originA)
        val corruptStore = KeystoreNativeCredentialStore(context, corruptOrigin)
        val controlStore = KeystoreNativeCredentialStore(context, controlOrigin)
        val sourceCreds = syntheticCredentials("source-$suffix")
        val controlCreds = syntheticCredentials("control-$suffix")
        try {
            controlStore.write(controlCreds)
            sourceStore.write(sourceCreds)
            val sealed = requireNotNull(prefs.getString(originA, null))
            val parts = sealed.split('.', limit = 2)
            assertEquals(2, parts.size)

            val decoder = Base64.getDecoder()
            val encoder = Base64.getEncoder()
            val iv = decoder.decode(parts[0])
            val ciphertext = decoder.decode(parts[1])
            assertTrue(iv.isNotEmpty())
            assertTrue(ciphertext.size > 16)

            val flippedCiphertext = ciphertext.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() }
            val flippedIv = iv.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            val tamperedSamples =
                listOf(
                    encoder.encodeToString(iv) + "." + encoder.encodeToString(ciphertext.copyOf(ciphertext.size - 1)),
                    encoder.encodeToString(iv) + "." + encoder.encodeToString(ciphertext.copyOf(4)),
                    encoder.encodeToString(iv.copyOf(iv.size / 2)) + "." + encoder.encodeToString(ciphertext),
                    encoder.encodeToString(iv) + "." + encoder.encodeToString(flippedCiphertext),
                    encoder.encodeToString(flippedIv) + "." + encoder.encodeToString(ciphertext),
                )
            for (tampered in tamperedSamples) {
                // Tamper under originA to exercise GCM integrity checks independently of origin AAD mismatch.
                assertTrue(prefs.edit().putString(originA, tampered).commit())
                assertNull(sourceStore.read())
                // Also verify an unrelated corrupt origin entry fails cleanly.
                assertTrue(prefs.edit().putString(corruptOrigin, tampered).commit())
                assertNull(corruptStore.read())
                assertCredentialsEqual(controlCreds, controlStore.read())
            }

            // Restoring the unmodified sealed payload for originA should remain valid.
            assertTrue(prefs.edit().putString(originA, sealed).commit())
            assertCredentialsEqual(sourceCreds, sourceStore.read())
            assertCredentialsEqual(controlCreds, controlStore.read())
        } finally {
            removeOrigins(context, originA, corruptOrigin, controlOrigin)
        }
    }

    @Test
    fun sealedEntryCopiedToDifferentOriginFailsAadAndReturnsNull() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val originA = "https://keystore-aad-a-$suffix.example.invalid/"
        val originB = "https://keystore-aad-b-$suffix.example.invalid/"
        val controlOrigin = "https://keystore-aad-control-$suffix.example.invalid/"
        val prefs = loginPrefs(context)
        val storeA = KeystoreNativeCredentialStore(context, originA)
        val storeB = KeystoreNativeCredentialStore(context, originB)
        val controlStore = KeystoreNativeCredentialStore(context, controlOrigin)
        val credsA = syntheticCredentials("origin-a-$suffix")
        val controlCreds = syntheticCredentials("control-$suffix")
        try {
            controlStore.write(controlCreds)
            storeA.write(credsA)
            val sealedA = requireNotNull(prefs.getString(originA, null))
            assertTrue(prefs.edit().putString(originB, sealedA).commit())

            assertNull(storeB.read())
            assertCredentialsEqual(credsA, storeA.read())
            assertCredentialsEqual(controlCreds, controlStore.read())
        } finally {
            removeOrigins(context, originA, originB, controlOrigin)
        }
    }
}
