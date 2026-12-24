package compress.joshattic.us

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** How long comparing a finished copy with its source may take, and what is said when it takes longer. */
class TrackReadLimitTest {

    @Test
    fun theLimitGrowsWithTheVideo() {
        fun seconds(durationUs: Long) = TrackReadLimit(durationUs, "the sound").seconds
        assertEquals(60, seconds(2_000_000))
        assertEquals(60, seconds(240_000_000))
        assertEquals(61, seconds(244_000_000))
        // job_5c4afca4e829: verified in 46 s on a warm phone, and stopped at 30.
        assertEquals(379, seconds(1_519_491_000))
        assertEquals(1_800, seconds(7_200_000_000))
        // A track that does not say how long it is.
        assertEquals(600, seconds(0))
        assertEquals(600, seconds(-1))
    }

    @Test
    fun aComparisonThatRunsOutOfTimeSaysSo() {
        var now = 5L
        val limit = TrackReadLimit(1_519_491_000, "the sound") { now }
        now += 379_000_000_000
        limit.check()
        now += 1
        val reached = assertThrows(TrackReadLimit.Reached::class.java) { limit.check() }
        assertEquals("reading the sound took longer than 379 s", reached.message)
    }

    @Test
    fun whatStoppedAComparisonIsItsReason() {
        val stopped = AudioTrackIdentity.Outcome(
            AudioTrackIdentity.Result.UNAVAILABLE, 0, unavailableBecause = "reading the sound took longer than 379 s"
        )
        assertEquals("reading the sound took longer than 379 s", stopped.failureReason)
        assertEquals(
            "audio preservation could not be verified (reading the sound took longer than 379 s)",
            AudioPreservation.describe(
                BatchQualityMode.PERCEPTUAL_LOSSLESS, sourceHasAudio = true, packetsIdentical = false, packetsCompared = 0,
                inferredStreamCopy = true, identityFailure = stopped.failureReason
            )
        )
        // Identical audio, and a comparison nothing stopped, have no reason to give.
        assertNull(AudioTrackIdentity.Outcome(AudioTrackIdentity.Result.IDENTICAL, 376).failureReason)
    }
}
