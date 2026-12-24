package compress.joshattic.us

import compress.joshattic.us.quality.RungEvidence
import compress.joshattic.us.quality.WindowRef
import compress.joshattic.us.quality.WindowScore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a row says about the scores behind its outcome. The numbers are the ones the gate read. */
class MeasuredQualityTest {

    private fun window(mean: Double, p5: Double = 95.0, min: Double = 92.0, frames: Int = 48) = WindowScore(frames, mean, p5, min)

    private fun rung(ratio: Double, vararg scores: WindowScore, outcome: String = RungEvidence.MEASURED) = RungEvidence(
        ratio = ratio, outcome = outcome, verdict = null, requestedVideoBitrate = (ratio * 1_000_000).toInt(), configId = "c$ratio",
        windows = scores.indices.map { WindowRef(it * 1_000L, it * 1_000L + 900L) }, scores = scores.toList(),
        rateFactors = emptyList(), rateDiag = null, elapsedMs = 1L
    )

    @Test
    fun aCertifiedOutputShowsItsLowestScoresAndWhatIsNeeded() {
        assertEquals(
            "Measured quality: VMAF 96.1 on average, 93.0 in the weakest 5% of frames and 88.0 in the worst frame, over 2 samples. 95.5, 91 and 84 are needed.",
            MeasuredQuality.certified(listOf(window(96.12, 94.0, 88.0), window(97.0, 93.0, 90.0)))
        )
        assertNull("nothing was scored", MeasuredQuality.certified(emptyList()))
        assertNull("too few frames decide nothing", MeasuredQuality.certified(listOf(window(97.0, frames = 3))))
    }

    @Test
    fun aMissNeverReadsAsMeetingTheNumberBesideIt() {
        assertEquals("The finished copy scored an average VMAF of 95.4 (95.5 needed).", MeasuredQuality.rejectedCopy(listOf(window(95.4999))))
        // Stored a hair under the value it stands for.
        assertEquals("The finished copy scored VMAF 90.9 in the weakest 5% of frames (91 needed).", MeasuredQuality.rejectedCopy(listOf(window(96.0, 90.99))))
        assertEquals("The finished copy scored VMAF 83.0 in the worst frame (84 needed).", MeasuredQuality.rejectedCopy(listOf(window(96.0, 92.0, 83.0))))
        assertNull("no miss, so nothing to say", MeasuredQuality.rejectedCopy(listOf(window(96.0))))
    }

    @Test
    fun theClosestTryIsTheOneThatMissedByLeast() {
        val text = MeasuredQuality.closestTry(
            listOf(rung(0.60, window(88.0)), rung(0.77, window(91.4)), rung(0.97, window(94.17), window(95.9)))
        )
        assertEquals("Closest try: an average VMAF of 94.1 (95.5 needed), at 97% of the original's video bitrate. 3 bitrates were tried.", text)
    }

    @Test
    fun aRungThatPassedOrDecidedNothingIsNotATryThatMissed() {
        assertNull(MeasuredQuality.closestTry(emptyList()))
        assertNull(MeasuredQuality.closestTry(listOf(rung(0.9, window(97.0), window(97.0), window(97.0)))))
        assertNull(MeasuredQuality.closestTry(listOf(rung(0.9, window(80.0), outcome = RungEvidence.MISALIGNED))))
        // One failed next to one that could not be scored: only the first is a bitrate that was tried.
        val text = MeasuredQuality.closestTry(listOf(rung(0.9, window(80.0)), rung(0.95, outcome = RungEvidence.UNAVAILABLE)))
        assertTrue(text, text!!.endsWith("1 bitrate was tried."))
    }

    @Test
    fun theSameBitrateMeasuredAgainIsOneTry() {
        val text = MeasuredQuality.closestTry(listOf(rung(0.95, window(90.0)), rung(0.95, window(90.0))))!!
        assertTrue(text, text.endsWith("1 bitrate was tried."))
    }

    @Test
    fun onlyAVideoWithFewBitsIsToldThatItHasFew() {
        val limit = "This phone's video encoder could not keep the picture as close to the original as Perceptually Lossless asks in fewer bits."
        assertEquals("$limit The video already uses only 0.045 bits per pixel, which leaves little to remove.", MeasuredQuality.whyKept(0.0451))
        for (other in listOf(null, 0.0, 0.08, 0.3)) assertEquals(limit, MeasuredQuality.whyKept(other))
        // It names the phone's encoder, not the video, as what fell short.
        assertFalse(limit.contains("already efficient", ignoreCase = true))
    }
}
