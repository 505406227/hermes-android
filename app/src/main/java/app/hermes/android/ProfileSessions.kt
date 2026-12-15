package app.hermes.android

/** Only local keys use this prefix. The WS always receives the original Hermes ID. */
internal fun profileSessionKey(
    profile: String?,
    id: String,
): String = if (profile == null) id else "mo-bot/$profile/$id"

internal fun String.sessionProfile(): String? =
    if (startsWith("mo-bot/")) removePrefix("mo-bot/").substringBefore('/').takeIf(String::isNotEmpty) else null

internal fun String.rawSessionId(): String = if (sessionProfile() == null) this else removePrefix("mo-bot/").substringAfter('/')

internal fun newComposerSlot(profile: String?): String = profileSessionKey(profile, "new")

internal fun NativeGateway.forSession(profile: String?): NativeGateway = profile?.let(::withProfile) ?: this
