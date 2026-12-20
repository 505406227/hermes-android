package app.hermes.android

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/**
 * A durable comparison target, never an instruction to write to the gateway.
 * The key is the attached physical conversation, so aliases cannot apply an old reply to a new session.
 */
internal class SessionChoiceReviews(
    context: Context,
    account: String,
) {
    private val prefs =
        context.applicationContext.accountPreferences(
            "sessionChoiceReviews",
            account,
        )

    private fun key(
        profile: String,
        sid: String,
    ): String = phoneTextDigest("choice:${profile.length}:$profile:$sid")

    private fun encode(choice: DeferredChoice): String =
        JSONObject()
            .put("id", choice.selectionId)
            .put("provider", choice.provider)
            .put("model", choice.model)
            .putOpt("effort", choice.effort)
            .put("review", choice.review.name)
            .toString()

    private fun read(key: String): DeferredChoice? {
        return try {
            val encoded = prefs.getString(key, null) ?: return null
            val row = JSONObject(encoded)
            val effort =
                if (row.has("effort")) {
                    row.opt("effort") as? String ?: return null
                } else {
                    null
                }
            if (effort != null && effort !in sessionReasoningEfforts) return null
            val provider = row.opt("provider") as? String ?: return null
            val model = row.opt("model") as? String ?: return null
            if (!FirstTurnModel("", provider, model, effort).validFields) return null
            DeferredChoice(
                provider,
                model,
                effort,
                ChoiceReview.valueOf(row.getString("review")),
                UUID.fromString(row.getString("id")).toString(),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun current(
        profile: String,
        sid: String,
    ): DeferredChoice? =
        synchronized(prefs) {
            read(key(profile, sid))
        }

    fun start(
        profile: String,
        sid: String,
        target: DeferredChoice,
    ): Attempt {
        require(
            sid.isNotBlank() &&
                FirstTurnModel(profile, target.provider, target.model, target.effort).valid,
        )
        val key = key(profile, sid)
        val original = synchronized(prefs) { read(key) }
        return Attempt(
            key,
            original,
            target.copy(
                review = ChoiceReview.Unverified,
                selectionId = UUID.randomUUID().toString(),
            ),
        )
    }

    private fun replace(
        key: String,
        expected: DeferredChoice?,
        next: DeferredChoice?,
    ): Boolean =
        synchronized(prefs) {
            read(key) == expected &&
                (expected == next || prefs.commitOrRestore(mapOf(key to next?.let(::encode))))
        }

    fun compare(
        profile: String,
        sid: String,
        expected: DeferredChoice,
        actual: SessionParameterState,
        running: Boolean,
    ): DeferredChoice? {
        val next = expected.afterRead(actual, running)
        return if (replace(key(profile, sid), expected, next)) next else current(profile, sid)
    }

    fun remove(
        profile: String,
        ids: Set<String>,
    ) {
        synchronized(prefs) {
            prefs.commitOrRestore(ids.associate { key(profile, it) to null })
        }
    }

    inner class Attempt internal constructor(
        private val key: String,
        private val previous: DeferredChoice?,
        val target: DeferredChoice,
    ) {
        var recorded = false
            private set
        var failed = false
            private set

        fun record(): Boolean {
            if (!recorded) recorded = replace(key, previous, target)
            failed = !recorded && synchronized(prefs) { read(key) == previous }
            return recorded && synchronized(prefs) { read(key) == target }
        }

        fun finish(result: SessionMutationOutcome<*>): Boolean {
            if (!recorded) return synchronized(prefs) { read(key) == previous }
            val next =
                when (result) {
                    is SessionMutationOutcome.Applied ->
                        if (result.deferred || result.value == true) {
                            target.copy(review = ChoiceReview.Waiting)
                        } else {
                            target
                        }
                    is SessionMutationOutcome.UnknownOutcome -> target
                    else -> previous
                }
            return replace(key, target, next)
        }
    }
}
