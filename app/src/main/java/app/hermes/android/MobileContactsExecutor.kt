package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds
import org.json.JSONArray
import org.json.JSONObject

internal const val CONTACTS_DEFAULT_LIMIT = 5
internal const val CONTACTS_MAX_LIMIT = 10
internal const val CONTACTS_MAX_QUERY_LENGTH = 200

internal data class ContactLabeledValue(
    val value: String,
    val label: String? = null,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("value", value)
            if (!label.isNullOrBlank()) put("label", label)
        }
}

internal data class ContactRecord(
    val id: String,
    val displayName: String,
    val phones: List<ContactLabeledValue> = emptyList(),
    val emails: List<ContactLabeledValue> = emptyList(),
    val birthday: String? = null,
    val addresses: List<ContactLabeledValue> = emptyList(),
) {
    /** Serializes ONLY the explicitly permitted contact fields (`phone`, `email`, `birthday`, `address`). */
    fun toScopedWireJson(allowedFields: Set<String>): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("name", displayName)
            if ("phone" in allowedFields && phones.isNotEmpty()) {
                put("phones", JSONArray(phones.map { it.toJson() }))
            }
            if ("email" in allowedFields && emails.isNotEmpty()) {
                put("emails", JSONArray(emails.map { it.toJson() }))
            }
            if ("birthday" in allowedFields && !birthday.isNullOrBlank()) {
                put("birthday", birthday)
            }
            if ("address" in allowedFields && addresses.isNotEmpty()) {
                put("addresses", JSONArray(addresses.map { it.toJson() }))
            }
        }
}

internal interface ContactsProviderBackend {
    fun hasReadPermission(): Boolean

    fun searchContacts(
        query: String,
        limit: Int,
        fields: Set<String>,
    ): List<ContactRecord>

    fun searchContacts(
        query: String,
        limit: Int,
        fields: Set<String>,
        checkActive: () -> Unit,
    ): List<ContactRecord> {
        checkActive()
        return searchContacts(query, limit, fields)
    }
}

internal data class ValidatedContactsSearch(
    val query: String,
    val limit: Int,
    val fields: Set<String>,
)

/**
 * Android `ContactsContract` scoped search executor conforming to `hermes-mobile-app-connector`
 * v2.0.4 `contacts.search`. Never dumps the address book and strictly strips unshared fields.
 */
internal class MobileContactsExecutor(
    private val backend: ContactsProviderBackend,
) {
    fun preflightWireSearch(
        arguments: JSONObject,
        allowedFields: Set<String>,
    ): ValidatedContactsSearch {
        check(backend.hasReadPermission()) { "READ_CONTACTS permission not granted" }
        val normalizedAllowed = allowedFields.intersect(MOBILE_CONNECTOR_CONTACT_FIELDS)
        require(normalizedAllowed.isNotEmpty()) { "No contact detail categories are shared with this agent" }

        val queryRaw = arguments.opt("query")
        require(
            queryRaw is String &&
                queryRaw.isNotBlank() &&
                queryRaw.length <= CONTACTS_MAX_QUERY_LENGTH &&
                queryRaw.none(Char::isISOControl),
        ) {
            "A contacts search needs a non-empty name, email address, or phone number"
        }
        val query = queryRaw.trim()
        val limit = parseLimit(arguments)
        val requestedFields = parseRequestedFields(arguments, normalizedAllowed)
        return ValidatedContactsSearch(query = query, limit = limit, fields = requestedFields)
    }

    fun executeWireSearch(
        arguments: JSONObject,
        allowedFields: Set<String>,
        checkActive: () -> Unit = {},
    ): JSONObject {
        val validated = preflightWireSearch(arguments, allowedFields)
        checkActive()

        val matches =
            backend
                .searchContacts(
                    query = validated.query,
                    limit = validated.limit,
                    fields = validated.fields,
                    checkActive = checkActive,
                ).take(validated.limit)
        checkActive()
        return JSONObject()
            .put("contacts", JSONArray(matches.map { it.toScopedWireJson(validated.fields) }))
            .put("count", matches.size)
            .put("query", validated.query)
    }

    private fun parseLimit(arguments: JSONObject): Int {
        if (!arguments.has("limit") || arguments.isNull("limit")) return CONTACTS_DEFAULT_LIMIT
        val raw = arguments.get("limit")
        require(raw is Number && raw !is Boolean) { "limit must be a number from 1 to $CONTACTS_MAX_LIMIT" }
        val value = raw.toDouble()
        require(value.isFinite() && value == value.toInt().toDouble() && value.toInt() in 1..CONTACTS_MAX_LIMIT) {
            "limit must be a whole number from 1 to $CONTACTS_MAX_LIMIT"
        }
        return value.toInt()
    }

    private fun parseRequestedFields(
        arguments: JSONObject,
        allowedFields: Set<String>,
    ): Set<String> {
        if (!arguments.has("fields") || arguments.isNull("fields")) return allowedFields
        val array =
            arguments.opt("fields") as? JSONArray
                ?: throw IllegalArgumentException("fields must be a list of shared contact detail categories")
        if (array.length() == 0) return allowedFields
        return buildSet {
            for (i in 0 until array.length()) {
                val rawItem =
                    array.opt(i) as? String
                        ?: throw IllegalArgumentException("fields must contain valid contact detail names")
                val field = rawItem.trim().lowercase()
                require(field in MOBILE_CONNECTOR_CONTACT_FIELDS && field in allowedFields) {
                    "One or more requested contact details are not shared with this agent"
                }
                add(field)
            }
        }
    }
}

internal fun normalizePhoneDigits(raw: String): String = raw.filter { it.isDigit() }

internal fun escapeSqlLikeLiteral(raw: String): String =
    buildString(raw.length) {
        for (ch in raw) {
            if (ch == '\\' || ch == '%' || ch == '_') {
                append('\\')
            }
            append(ch)
        }
    }

internal class AndroidContactsProviderBackend(
    context: Context,
) : ContactsProviderBackend {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override fun hasReadPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    override fun searchContacts(
        query: String,
        limit: Int,
        fields: Set<String>,
    ): List<ContactRecord> = searchContacts(query, limit, fields) {}

    override fun searchContacts(
        query: String,
        limit: Int,
        fields: Set<String>,
        checkActive: () -> Unit,
    ): List<ContactRecord> =
        try {
            searchContactsUnchecked(query, limit, fields, checkActive)
        } catch (error: SecurityException) {
            throw IllegalStateException("READ_CONTACTS permission not granted", error)
        }

    private fun searchContactsUnchecked(
        query: String,
        limit: Int,
        fields: Set<String>,
        checkActive: () -> Unit,
    ): List<ContactRecord> {
        checkActive()
        check(hasReadPermission()) { "READ_CONTACTS not granted" }
        val trimmed = query.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()
        val matchedIds = LinkedHashMap<String, String>()
        val likeArg = "%${escapeSqlLikeLiteral(trimmed)}%"

        // 1. Match by display name
        resolver
            .query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ? ESCAPE '\\'",
                arrayOf(likeArg),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext() && matchedIds.size < limit) {
                    checkActive()
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1).orEmpty()
                    matchedIds.putIfAbsent(id, name)
                }
            }

        // 2. Match by email address only when "email" is in shared contact_fields (no privacy oracle)
        if (matchedIds.size < limit && "email" in fields) {
            checkActive()
            resolver
                .query(
                    CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(CommonDataKinds.Email.CONTACT_ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                    "${CommonDataKinds.Email.ADDRESS} LIKE ? ESCAPE '\\'",
                    arrayOf(likeArg),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext() && matchedIds.size < limit) {
                        checkActive()
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1).orEmpty()
                        matchedIds.putIfAbsent(id, name)
                    }
                }
        }

        // 3. Match by phone number only when "phone" is in shared contact_fields (no privacy oracle)
        val digits = normalizePhoneDigits(trimmed)
        if (matchedIds.size < limit && "phone" in fields && digits.length >= 3) {
            checkActive()
            val digitPattern = "%${escapeSqlLikeLiteral(digits)}%"
            resolver
                .query(
                    CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        CommonDataKinds.Phone.CONTACT_ID,
                        ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                        CommonDataKinds.Phone.NUMBER,
                        CommonDataKinds.Phone.NORMALIZED_NUMBER,
                    ),
                    "${CommonDataKinds.Phone.NUMBER} LIKE ? ESCAPE '\\' OR " +
                        "${CommonDataKinds.Phone.NORMALIZED_NUMBER} LIKE ? ESCAPE '\\'",
                    arrayOf(digitPattern, digitPattern),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext() && matchedIds.size < limit) {
                        checkActive()
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1).orEmpty()
                        matchedIds.putIfAbsent(id, name)
                    }
                }
        }

        return matchedIds.entries.take(limit).map { (contactId, displayName) ->
            checkActive()
            ContactRecord(
                id = contactId,
                displayName = displayName,
                phones = if ("phone" in fields) loadPhones(contactId) else emptyList(),
                emails = if ("email" in fields) loadEmails(contactId) else emptyList(),
                birthday = if ("birthday" in fields) loadBirthday(contactId) else null,
                addresses = if ("address" in fields) loadAddresses(contactId) else emptyList(),
            )
        }
    }

    private fun loadPhones(contactId: String): List<ContactLabeledValue> =
        resolver
            .query(
                CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(CommonDataKinds.Phone.NUMBER, CommonDataKinds.Phone.TYPE, CommonDataKinds.Phone.LABEL),
                "${CommonDataKinds.Phone.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val number = cursor.getString(0)?.trim().orEmpty()
                        if (number.isEmpty()) continue
                        val type = cursor.getInt(1)
                        val customLabel = cursor.getString(2)
                        val label = CommonDataKinds.Phone.getTypeLabel(app.resources, type, customLabel).toString()
                        add(ContactLabeledValue(value = number, label = label))
                    }
                }.distinct()
            }.orEmpty()

    private fun loadEmails(contactId: String): List<ContactLabeledValue> =
        resolver
            .query(
                CommonDataKinds.Email.CONTENT_URI,
                arrayOf(CommonDataKinds.Email.ADDRESS, CommonDataKinds.Email.TYPE, CommonDataKinds.Email.LABEL),
                "${CommonDataKinds.Email.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val email = cursor.getString(0)?.trim().orEmpty()
                        if (email.isEmpty()) continue
                        val type = cursor.getInt(1)
                        val customLabel = cursor.getString(2)
                        val label = CommonDataKinds.Email.getTypeLabel(app.resources, type, customLabel).toString()
                        add(ContactLabeledValue(value = email, label = label))
                    }
                }.distinct()
            }.orEmpty()

    private fun loadBirthday(contactId: String): String? =
        resolver
            .query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(CommonDataKinds.Event.START_DATE),
                "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ? " +
                    "AND ${CommonDataKinds.Event.TYPE} = ?",
                arrayOf(
                    contactId,
                    CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                    CommonDataKinds.Event.TYPE_BIRTHDAY.toString(),
                ),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }

    private fun loadAddresses(contactId: String): List<ContactLabeledValue> =
        resolver
            .query(
                CommonDataKinds.StructuredPostal.CONTENT_URI,
                arrayOf(
                    CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS,
                    CommonDataKinds.StructuredPostal.TYPE,
                    CommonDataKinds.StructuredPostal.LABEL,
                ),
                "${CommonDataKinds.StructuredPostal.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val formatted = cursor.getString(0)?.trim().orEmpty()
                        if (formatted.isEmpty()) continue
                        val type = cursor.getInt(1)
                        val customLabel = cursor.getString(2)
                        val label =
                            CommonDataKinds.StructuredPostal
                                .getTypeLabel(app.resources, type, customLabel)
                                .toString()
                        add(ContactLabeledValue(value = formatted, label = label))
                    }
                }.distinct()
            }.orEmpty()
}
