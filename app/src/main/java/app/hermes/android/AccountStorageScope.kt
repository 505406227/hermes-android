package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl
import java.security.MessageDigest
import java.util.Base64

/** The identity never changes. A completed legacy import publishes a separate, fully verified set of files. */
internal class AccountStorageScope private constructor(
    val identity: String,
    val key: String = identity,
    internal val previousIdentity: String? = null,
) {
    internal val chatFile = "mo.chat.$key"
    internal val avatarFile = "mo.avatars.$key"
    val searchDatabaseName = "mo_local_session_search.$key"

    fun chatPreferences(context: Context): SharedPreferences =
        ChatPreferences.of(context.getSharedPreferences(chatFile, Context.MODE_PRIVATE))

    fun avatarPreferences(context: Context) = context.getSharedPreferences(avatarFile, Context.MODE_PRIVATE)

    // The old import included unlabelled shared files. Its contents stay in quarantine.
    internal fun legacyImport() = AccountStorageScope(identity, "$identity-imported")

    internal fun recovering() = AccountStorageScope(identity, "$identity-recovering", previousIdentity)

    internal fun recovered() = AccountStorageScope(identity, "$identity-recovered", previousIdentity)

    fun owns(storageKey: String): Boolean =
        storageKey == identity || storageKey == "$identity-recovering" || storageKey == "$identity-recovered"

    companion object {
        internal fun registered(identity: String): AccountStorageScope {
            if (!Regex("account-[A-Za-z0-9_-]{43}").matches(identity)) throw LocalDataMigrationException()
            return AccountStorageScope(identity)
        }

        fun forAccount(
            origin: HttpUrl,
            account: NativeAccountIdentity,
        ): AccountStorageScope =
            AccountStorageScope(
                identity = digest(origin, "v2\u0000$origin\u0000${account.provider.length}:${account.provider}${account.userId}"),
                previousIdentity = beforeProviders(origin, account.userId).identity,
            )

        fun forCompanionTermux(
            endpoint: TermuxEndpointValidation.Accepted,
            account: NativeAccountIdentity,
        ): AccountStorageScope =
            AccountStorageScope(
                identity =
                    digest(
                        origin = endpoint.origin,
                        input =
                            "termux-companion-v1\u0000${endpoint.origin}\u0000" +
                                "${account.provider.length}:${account.provider}${account.userId}",
                        allowCompanionTermux = true,
                    ),
                previousIdentity = null,
            )

        // Only for finding pre-upgrade data. Never open this namespace as a signed-in account.
        fun beforeProviders(
            origin: HttpUrl,
            userId: String,
        ): AccountStorageScope = AccountStorageScope(digest(origin, "$origin\u0000$userId"))

        private fun digest(
            origin: HttpUrl,
            input: String,
            allowCompanionTermux: Boolean = false,
        ): String {
            require(
                (origin.isHttps || allowCompanionTermux) &&
                    origin == origin.resolve("/") &&
                    origin.username.isEmpty() &&
                    origin.password.isEmpty(),
            )
            val bytes = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
            val id = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            return "account-$id"
        }
    }
}
