package app.hermes.android

/** Recorder peak samples are not speech recognition. Ignore an isolated click and never count a sampling gap as silence. */
internal class VoicePauseDetector(
    private val pauseMs: Int,
) {
    private var lastSample: Long? = null
    private var onset: Long? = null
    private var lastSound: Long? = null
    val heardSound: Boolean get() = lastSound != null

    internal fun reached(
        elapsedMs: Long,
        level: Float,
    ): Boolean {
        val previous = lastSample
        lastSample = elapsedMs
        if (previous != null && elapsedMs - previous !in 1L..400L || level !in 0f..1f) {
            onset = null
            lastSound = null
        }
        if (level !in 0f..1f) return false
        val audible = lastSound
        if (audible != null) {
            if (level >= .018f) {
                lastSound = elapsedMs
                return false
            }
            return elapsedMs - audible >= pauseMs
        }
        if (level >= .04f) {
            val start = onset ?: elapsedMs
            onset = start
            if (elapsedMs - start >= 200L) lastSound = elapsedMs
        } else {
            onset = null
        }
        return false
    }
}
