package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MobileContactsExecutorTest {
    private class FakeContactsBackend(
        var permissionGranted: Boolean = true,
        val contacts: List<ContactRecord>,
    ) : ContactsProviderBackend {
        override fun hasReadPermission(): Boolean = permissionGranted

        override fun searchContacts(
            query: String,
            limit: Int,
            fields: Set<String>,
        ): List<ContactRecord> {
            val digits = normalizePhoneDigits(query)
            return contacts
                .filter { record ->
                    record.displayName.contains(query, ignoreCase = true) ||
                        ("email" in fields && record.emails.any { it.value.contains(query, ignoreCase = true) }) ||
                        (
                            "phone" in fields &&
                                digits.length >= 3 &&
                                record.phones.any { normalizePhoneDigits(it.value).contains(digits) }
                        )
                }.take(limit)
        }
    }

    private val sampleContacts =
        (1..12).map { index ->
            ContactRecord(
                id = "c-$index",
                displayName = "Alex Member $index",
                phones = listOf(ContactLabeledValue("+1-415-555-01${index.toString().padStart(2, '0')}", "Mobile")),
                emails = listOf(ContactLabeledValue("alex$index@example.com", "Work")),
                birthday = "1990-05-${index.toString().padStart(2, '0')}",
                addresses = listOf(ContactLabeledValue("$index Market St, SF", "Home")),
            )
        }

    @Test
    fun searchEnforcesDefaultLimitMaxLimitAndStrictlyStripsUnsharedFields() {
        val backend = FakeContactsBackend(contacts = sampleContacts)
        val executor = MobileContactsExecutor(backend)

        // Default limit = 5, only "phone" shared -> emails/birthday/addresses MUST be stripped.
        val phoneOnly =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "Alex"),
                allowedFields = setOf("phone"),
            )
        assertEquals(5, phoneOnly.getInt("count"))
        val first = phoneOnly.getJSONArray("contacts").getJSONObject(0)
        assertEquals("Alex Member 1", first.getString("name"))
        assertTrue(first.has("phones"))
        assertFalse(first.has("emails"))
        assertFalse(first.has("birthday"))
        assertFalse(first.has("addresses"))

        // Explicit limit = 10 works; phone & email queries resolve matching contact.
        val maxLimit =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "Alex").put("limit", 10),
                allowedFields = setOf("phone", "email", "birthday", "address"),
            )
        assertEquals(10, maxLimit.getInt("count"))
        val fullFirst = maxLimit.getJSONArray("contacts").getJSONObject(0)
        assertTrue(fullFirst.has("phones"))
        assertTrue(fullFirst.has("emails"))
        assertEquals("1990-05-01", fullFirst.getString("birthday"))
        assertTrue(fullFirst.has("addresses"))

        // Search by phone number and email address.
        val byPhone =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "4155550112"),
                allowedFields = setOf("phone", "email"),
            )
        assertEquals(1, byPhone.getInt("count"))
        assertEquals("c-12", byPhone.getJSONArray("contacts").getJSONObject(0).getString("id"))

        val byEmail =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "alex7@example.com"),
                allowedFields = setOf("email"),
            )
        assertEquals(1, byEmail.getInt("count"))
        assertEquals("c-7", byEmail.getJSONArray("contacts").getJSONObject(0).getString("id"))
    }

    @Test
    fun searchRejectsOutOfScopeFieldsBadLimitsBadQueriesAndMissingPermission() {
        val backend = FakeContactsBackend(contacts = sampleContacts)
        val executor = MobileContactsExecutor(backend)

        // Requesting unshared field rejected.
        try {
            executor.executeWireSearch(
                arguments =
                    JSONObject()
                        .put("query", "Alex")
                        .put("fields", JSONArray(listOf("phone", "birthday"))),
                allowedFields = setOf("phone"),
            )
            fail("Expected unshared field rejection")
        } catch (_: IllegalArgumentException) {
        }

        // Empty allowedFields rejected.
        try {
            executor.executeWireSearch(JSONObject().put("query", "Alex"), allowedFields = emptySet())
            fail("Expected empty scope rejection")
        } catch (_: IllegalArgumentException) {
        }

        // Bad limits (0, 11, decimal) rejected.
        for (badLimit in listOf<Any>(0, 11, 2.5, true)) {
            try {
                executor.executeWireSearch(
                    JSONObject().put("query", "Alex").put("limit", badLimit),
                    allowedFields = setOf("phone"),
                )
                fail("Expected limit rejection for $badLimit")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Blank & >200 char queries rejected.
        for (badQuery in listOf("", "   ", "a".repeat(CONTACTS_MAX_QUERY_LENGTH + 1))) {
            try {
                executor.executeWireSearch(
                    JSONObject().put("query", badQuery),
                    allowedFields = setOf("phone"),
                )
                fail("Expected query rejection")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Missing READ_CONTACTS throws IllegalStateException.
        backend.permissionGranted = false
        try {
            executor.executeWireSearch(JSONObject().put("query", "Alex"), allowedFields = setOf("phone"))
            fail("Expected permission exception")
        } catch (_: IllegalStateException) {
        }
    }

    @Test
    fun searchBlocksUnsharedFieldPrivacyOracleAndEscapesSqlLikeWildcards() {
        val backend = FakeContactsBackend(contacts = sampleContacts)
        val executor = MobileContactsExecutor(backend)

        // Probing by email when only "phone" is shared must NOT hit contacts via email oracle.
        val emailProbe =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "alex7@example.com"),
                allowedFields = setOf("phone"),
            )
        assertEquals(0, emailProbe.getInt("count"))

        // Probing by phone when only "email" is shared must NOT hit contacts via phone oracle.
        val phoneProbe =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "4155550112"),
                allowedFields = setOf("email"),
            )
        assertEquals(0, phoneProbe.getInt("count"))

        // SQLite LIKE wildcard characters are escaped so "%" cannot dump contacts.
        assertEquals("\\%\\_\\\\50\\%", escapeSqlLikeLiteral("%_\\50%"))
        val wildcardProbe =
            executor.executeWireSearch(
                arguments = JSONObject().put("query", "%"),
                allowedFields = setOf("phone", "email"),
            )
        assertEquals(0, wildcardProbe.getInt("count"))
    }

    @Test
    fun preflightRejectsBadFieldTypesControlCharsAndNeverEchoesArbitraryFieldInput() {
        var queriesRun = 0
        val countingBackend =
            object : ContactsProviderBackend {
                override fun hasReadPermission(): Boolean = true

                override fun searchContacts(
                    query: String,
                    limit: Int,
                    fields: Set<String>,
                ): List<ContactRecord> {
                    queriesRun++
                    return emptyList()
                }
            }
        val executor = MobileContactsExecutor(countingBackend)

        // Empty fields array defaults strictly to allowedFields.
        val defaulted =
            executor.preflightWireSearch(
                arguments = JSONObject().put("query", "Alex").put("fields", JSONArray()),
                allowedFields = setOf("phone"),
            )
        assertEquals(setOf("phone"), defaulted.fields)

        // Invalid field types and ISO control chars in query fail before touching provider.
        for (badArgs in listOf(
            JSONObject().put("query", "Alex").put("fields", "phone"),
            JSONObject().put("query", "Alex").put("fields", JSONArray(listOf(123))),
            JSONObject().put("query", "Alex\u0000Inject"),
        )) {
            try {
                executor.executeWireSearch(badArgs, allowedFields = setOf("phone"))
                fail("Expected strict input validation failure")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Unshared field rejection uses generic wording without echoing raw caller input.
        try {
            executor.executeWireSearch(
                JSONObject().put("query", "Alex").put("fields", JSONArray(listOf("sensitive_custom_token"))),
                allowedFields = setOf("phone"),
            )
            fail("Expected unshared field rejection")
        } catch (error: IllegalArgumentException) {
            assertFalse(error.message.orEmpty().contains("sensitive_custom_token"))
        }
        assertEquals(0, queriesRun)
    }
}
