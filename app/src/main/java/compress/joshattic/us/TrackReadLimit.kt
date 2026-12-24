package compress.joshattic.us

import android.media.MediaFormat

/**
 * How long reading one whole track for a comparison may take before it is given up.
 *
 * The work grows with the video and with how warm the phone is. On December 8 job_5c4afca4e829, 25
 * minutes long, was verified in 8.5 to 23 s in the cooler runs and took 46 s in the last. The limit
 * was a fixed 30 s, so that run gave up on a finished copy a third smaller, and its record did not
 * say why. Now a comparison may take a quarter of the time the video plays, and at least a minute.
 * It is there for a file whose track never ends, not to hurry one that does.
 */
internal class TrackReadLimit(durationUs: Long, private val what: String, private val nanoTime: () -> Long = System::nanoTime) {

    val seconds: Long = maxOf(MINIMUM_SECONDS, if (durationUs > 0) durationUs / 4_000_000 else UNKNOWN_LENGTH_SECONDS)
    private val started = nanoTime()

    fun check() {
        if (nanoTime() - started > seconds * 1_000_000_000L) throw Reached("reading $what took longer than $seconds s")
    }

    class Reached(message: String) : Exception(message)

    companion object {
        private const val MINIMUM_SECONDS = 60L
        private const val UNKNOWN_LENGTH_SECONDS = 600L

        fun of(track: MediaFormat, what: String) = TrackReadLimit(
            if (track.containsKey(MediaFormat.KEY_DURATION)) track.getLong(MediaFormat.KEY_DURATION) else 0L, what
        )
    }
}
