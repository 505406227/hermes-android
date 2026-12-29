package app.hermes.android.gateway

import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class ProviderVaultApplyModelTest {
    private class MemoryPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removed = linkedSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values?.toSet() }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removed += key }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removed.forEach(data::remove)
                    pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun newVault(
        prefs: SharedPreferences,
        keyHolder: Array<SecretKey?>,
    ): ProviderVault =
        ProviderVault(
            prefs = prefs,
            legacyConfig = File("nonexistent-config.yaml"),
            keyProvider = { create ->
                keyHolder[0] ?: run {
                    check(create)
                    KeyGenerator
                        .getInstance("AES")
                        .apply { init(256) }
                        .generateKey()
                        .also { keyHolder[0] = it }
                }
            },
            deleteKey = { keyHolder[0] = null },
            encodeBase64 = { Base64.getEncoder().encodeToString(it) },
            decodeBase64 = { Base64.getDecoder().decode(it) },
        )

    @Test
    fun freshVaultDoesNotRequestModelApplyOnStart() {
        val vault = newVault(MemoryPrefs(), arrayOfNulls(1))
        assertFalse(vault.pendingModelApply())
        vault.clearPendingModelApply()
        assertFalse(vault.pendingModelApply())
    }

    @Test
    fun saveSetsOneShotApplyFlagAndRouteStoreLeavesItFalse() {
        val prefs = MemoryPrefs()
        val keyHolder = arrayOfNulls<SecretKey>(1)
        val vault = newVault(prefs, keyHolder)

        vault.save(
            JSONObject()
                .put("base", "https://api.example.com/v1")
                .put("model", "model-a")
                .put("key", "sk-test-a")
                .put("label", "Provider A"),
        )
        assertTrue(vault.pendingModelApply())
        assertTrue(newVault(prefs, keyHolder).pendingModelApply())

        vault.clearPendingModelApply()
        assertFalse(vault.pendingModelApply())
        assertFalse(newVault(prefs, keyHolder).pendingModelApply())

        val current = vault.read()
        val route = RelayRoute(42680, "a".repeat(64))
        vault.store(current.map { it.copy(route = route) })
        assertFalse(vault.pendingModelApply())
    }

    @Test
    fun rememberAccountSetsFlagAndForgettingLastProviderClearsIt() {
        val prefs = MemoryPrefs()
        val keyHolder = arrayOfNulls<SecretKey>(1)
        val vault = newVault(prefs, keyHolder)

        val accountId = vault.rememberAccount(AccountProvider.Nous, "hermes-3")
        assertTrue(vault.pendingModelApply())
        vault.clearPendingModelApply()
        assertFalse(vault.pendingModelApply())

        vault.save(
            JSONObject()
                .put("base", "https://api.anthropic.com/v1")
                .put("model", "claude-sonnet-4-6")
                .put("key", "sk-test-b")
                .put("label", "Claude"),
        )
        assertTrue(vault.pendingModelApply())
        vault.clearPendingModelApply()
        assertEquals(2, vault.read().size)

        // Forgetting an OAuth account even outside slot 0 marks model apply so config cannot stay orphaned.
        vault.forget(accountId)
        assertTrue(vault.pendingModelApply())
        assertEquals(1, vault.read().size)

        // Removing the final provider clears the pending apply flag.
        val lastId = vault.read().single().id
        vault.forget(lastId)
        assertFalse(vault.pendingModelApply())
        assertTrue(vault.read().isEmpty())
    }

    @Test
    fun forgetSetsApplyFlagForSlotZeroButNotNonSlotZeroApiProvider() {
        val prefs = MemoryPrefs()
        val keyHolder = arrayOfNulls<SecretKey>(1)
        val vault = newVault(prefs, keyHolder)

        val p1 = Provider("https://api.example.com/v1".toHttpUrl(), "model-1", "sk-1", label = "One")
        val p2 = Provider("https://api.deepseek.com/v1".toHttpUrl(), "model-2", "sk-2", label = "Two")
        val p3 = Provider("https://openrouter.ai/api/v1".toHttpUrl(), "model-3", "sk-3", label = "Three")
        vault.store(listOf(p1, p2, p3))
        assertFalse(vault.pendingModelApply())

        // Removing a non-slot-0 API provider leaves the flag false.
        vault.forget(p2.id)
        assertFalse(vault.pendingModelApply())
        assertEquals(listOf(p1.id, p3.id), vault.read().map { it.id })

        // Removing slot 0 marks model apply true so the next cold start replaces the removed default.
        vault.forget(p1.id)
        assertTrue(vault.pendingModelApply())
        assertEquals(listOf(p3.id), vault.read().map { it.id })
    }

    @Test
    fun storeDoesNotMarkPendingEvenWhenAddingProviderDirectly() {
        val prefs = MemoryPrefs()
        val keyHolder = arrayOfNulls<SecretKey>(1)
        val vault = newVault(prefs, keyHolder)
        val provider = Provider("https://api.example.com/v1".toHttpUrl(), "model-c", "sk-test-c")
        vault.store(listOf(provider))
        assertFalse(vault.pendingModelApply())
        assertEquals(listOf(provider.id), vault.read().map { it.id })
    }

    @Test
    fun storePreservesPendingModelApplyWhenNonEmptyAndClearsWhenEmpty() {
        val prefs = MemoryPrefs()
        val keyHolder = arrayOfNulls<SecretKey>(1)
        val vault = newVault(prefs, keyHolder)

        vault.save(
            JSONObject()
                .put("base", "https://api.example.com/v1")
                .put("model", "model-a")
                .put("key", "sk-test-a")
                .put("label", "Provider A"),
        )
        assertTrue(vault.pendingModelApply())

        val route = RelayRoute(42681, "b".repeat(64))
        vault.store(vault.read().map { it.copy(route = route) })
        assertTrue(vault.pendingModelApply())
        assertTrue(newVault(prefs, keyHolder).pendingModelApply())

        vault.store(emptyList())
        assertFalse(vault.pendingModelApply())
    }
}
