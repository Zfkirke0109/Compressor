package compress.joshattic.us.quality

import compress.joshattic.us.quality.ProbeWindowPlanner.Anchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Probe clips must start at a keyframe and score only after a lead-in; see ProbeWindowPlanner
 * for the b163 evidence (identical minimum scores across bitrates; probe-vs-full gap of ~6).
 */
class ProbeWindowPlannerTest {

    /** A source with keyframes every [gapUs]. */
    private fun regular(gapUs: Long) = object : ProbeWindowPlanner.SyncSampleIndex {
        override fun previousSyncUs(targetUs: Long) = (targetUs / gapUs) * gapUs
        override fun nextSyncUs(targetUs: Long) = ((targetUs + gapUs - 1) / gapUs) * gapUs
    }

    /** A source with a single keyframe at 0 (a screen recording or stream capture). */
    private val singleKeyframe = object : ProbeWindowPlanner.SyncSampleIndex {
        override fun previousSyncUs(targetUs: Long) = 0L
        override fun nextSyncUs(targetUs: Long): Long? = null
    }

    private val minute = 60_000_000L

    @Test
    fun aShortGopSourceKeepsItsWantedPositionsWithAtLeastTwoSecondsOfLeadIn() {
        val plan = ProbeWindowPlanner.plan(durationUs = 2 * minute, index = regular(1_000_000L))
        assertEquals(3, plan.windows.size)
        assertTrue(plan.unplaceable.isEmpty())
        for (w in plan.windows) {
            assertEquals(Anchor.PREVIOUS_KEYFRAME, w.anchor)
            assertTrue("lead-in ${w.leadInUs}", w.leadInUs >= ProbeWindowPlanner.MIN_LEAD_IN_US)
            assertTrue(w.leadInUs <= ProbeWindowPlanner.MAX_LEAD_IN_US)
            assertEquals(0L, w.clipStartUs % 1_000_000L) // on a keyframe
            assertEquals(1_200_000L, w.endUs - w.startUs)
        }
        // The window did not drift away from where it was wanted.
        val wanted = QualityProbePolicy.probeWindows(2 * minute).map { it.startUs }
        plan.windows.zip(wanted).forEach { (w, want) -> assertTrue(kotlin.math.abs(w.startUs - want) < 1_000_000L) }
    }

    @Test
    fun aLongGopSourceMovesTheWindowToJustAfterTheNextKeyframe() {
        // Keyframes every 60 s: the previous one is up to a minute back, beyond MAX_LEAD_IN_US.
        val plan = ProbeWindowPlanner.plan(durationUs = 10 * minute, index = regular(minute))
        assertTrue(plan.windows.isNotEmpty())
        for (w in plan.windows) {
            assertEquals(0L, w.clipStartUs % minute)
            assertTrue(w.leadInUs in ProbeWindowPlanner.MIN_LEAD_IN_US..ProbeWindowPlanner.MAX_LEAD_IN_US)
        }
    }

    @Test
    fun aSingleKeyframeSourceHasNoReachableWindowsAndSaysSo() {
        // The b163 30-minute files: any window away from the start means decoding from 0. Until the
        // October 1 review every position collapsed onto one window of the opening scene; that is
        // not the content the windows were planned for, so each is unplaceable instead.
        val plan = ProbeWindowPlanner.plan(durationUs = 30 * minute, index = singleKeyframe)
        assertTrue(plan.windows.isEmpty())
        assertEquals(QualityProbePolicy.probeWindows(30 * minute, QualityProbePolicy.BASE_WINDOW_US).size, plan.unplaceable.size)
    }

    // ---- The December 8 file whose second and third window had no keyframe near ----------------

    /** Keyframes every [gapUs] while there is a picture, which is until [endUs]. */
    private fun ending(endUs: Long, gapUs: Long, declaredUs: Long? = null) = object : ProbeWindowPlanner.SyncSampleIndex {
        private val last = (endUs / gapUs) * gapUs
        var asked = 0
        override fun previousSyncUs(targetUs: Long) = minOf((targetUs / gapUs) * gapUs, last)
        override fun nextSyncUs(targetUs: Long) = (((targetUs + gapUs - 1) / gapUs) * gapUs).takeIf { it <= last }
        override val declaredDurationUs = declaredUs
        override fun pictureEndUs(): Long { asked++; return endUs }
    }

    private val december8 = 1_387_764_000L

    @Test
    fun aPictureThatEndsBeforeTheSoundIsSampledAllThrough() {
        // The capture gives the length of the file, a keyframe every 3 s and none near 693,882 ms or
        // 1,110,211 ms. Where its picture ends it does not say; any end before 681 s fits.
        for (declared in listOf(null, 507_900_000L, december8)) {
            val index = ending(endUs = 507_900_000L, gapUs = 3_000_000L, declaredUs = declared)
            val plan = ProbeWindowPlanner.plan(december8, index, farthestLeadInUs = ProbeWindowPlanner.farthestLeadInUs(1920, 1080, 30.0))
            assertNull(plan.incomplete())
            assertEquals(507_900_000L, plan.pictureEndUs)
            assertEquals(1, index.asked)
            val wanted = QualityProbePolicy.probeWindows(507_900_000L).map { it.startUs }
            assertEquals(3, plan.windows.size)
            plan.windows.zip(wanted).forEach { (w, want) ->
                assertTrue(kotlin.math.abs(w.startUs - want) < 3_000_000L)
                assertTrue(w.endUs <= 507_900_000L)
                assertTrue(w.leadInUs in ProbeWindowPlanner.MIN_LEAD_IN_US..ProbeWindowPlanner.MAX_LEAD_IN_US)
            }
        }
    }

    @Test
    fun aWindowBehindTheEndOfThePictureIsNotReachedWithALongLeadIn() {
        // The picture ends at 670 s, so 60 s back from 694 s there is a keyframe, but nothing to score.
        val index = ending(endUs = 670_000_000L, gapUs = 3_000_000L)
        val plan = ProbeWindowPlanner.plan(700_000_000L, object : ProbeWindowPlanner.SyncSampleIndex by index {
            override fun pictureEndUs() = 520_000_000L
            override fun previousSyncUs(targetUs: Long) = minOf(index.previousSyncUs(targetUs), 519_000_000L)
            override fun nextSyncUs(targetUs: Long) = index.nextSyncUs(targetUs)?.takeIf { it <= 519_000_000L }
        }, farthestLeadInUs = ProbeWindowPlanner.FARTHEST_LEAD_IN_US)
        assertEquals(520_000_000L, plan.pictureEndUs)
        assertTrue(plan.windows.all { it.endUs <= 520_000_000L })
        assertNull(plan.incomplete())
    }

    @Test
    fun whereEveryWindowHasItsPlaceNothingIsAskedAndNothingMoves() {
        for (duration in listOf(3_000_000L, 9_000_000L, 10_500_000L, minute, 10 * minute, 60 * minute)) {
            for (gap in listOf(500_000L, 1_000_000L, 3_000_000L, 10_000_000L)) {
                val index = object : ProbeWindowPlanner.SyncSampleIndex by regular(gap) {
                    override fun pictureEndUs(): Long = error("asked for $duration/$gap")
                }
                val plan = ProbeWindowPlanner.plan(duration, index, farthestLeadInUs = ProbeWindowPlanner.FARTHEST_LEAD_IN_US)
                assertEquals(ProbeWindowPlanner.plan(duration, regular(gap)), plan)
                assertNull(plan.pictureEndUs)
            }
        }
    }

    @Test
    fun aLengthTheTrackOnlyClaimsMovesNothing() {
        // A wrong header must not take a video that can be measured today out of measurement.
        val index = object : ProbeWindowPlanner.SyncSampleIndex by regular(1_000_000L) {
            override val declaredDurationUs = 1_000_000L
            override fun pictureEndUs(): Long = 2 * minute - 33_000L
        }
        assertEquals(ProbeWindowPlanner.plan(2 * minute, regular(1_000_000L)), ProbeWindowPlanner.plan(2 * minute, index))
    }

    @Test
    fun aSmallPictureMayStartFurtherBackForTheSameWork() {
        assertEquals(12_000_000L, ProbeWindowPlanner.farthestLeadInUs(3840, 2160, 60.0))
        assertEquals(12_000_000L, ProbeWindowPlanner.farthestLeadInUs(2160, 3840, 120.0))
        assertEquals(27_000_000L, ProbeWindowPlanner.farthestLeadInUs(2560, 1440, 60.0))
        assertEquals(48_000_000L, ProbeWindowPlanner.farthestLeadInUs(1920, 1080, 60.0))
        assertEquals(60_000_000L, ProbeWindowPlanner.farthestLeadInUs(1920, 1080, 30.0))
        // Not known: the limit that holds for every picture.
        for ((w, h, fps) in listOf(Triple(0, 0, 30.0), Triple(1920, 1080, 0.0), Triple(1920, 1080, Double.NaN))) {
            assertEquals(12_000_000L, ProbeWindowPlanner.farthestLeadInUs(w, h, fps))
        }
    }

    @Test
    fun aDistantKeyframeIsUsedOnlyWhenThereIsNoNearerOne() {
        // Keyframes at 0, 100 s, 200 s … of ten minutes: the windows want 120, 299.4 and 480 s.
        val index = regular(100_000_000L)
        assertEquals(listOf(120_000L, 480_000L), ProbeWindowPlanner.plan(10 * minute, index).unplaceable.map { it.wantedStartUs / 1000 })
        val plan = ProbeWindowPlanner.plan(10 * minute, index, farthestLeadInUs = 60_000_000L)
        // 480 s lies 80 s after its keyframe, too far for any picture. It stays absent.
        assertEquals(listOf(480_000L), plan.unplaceable.map { it.wantedStartUs / 1000 })
        val far = plan.windows.first()
        assertEquals(100_000_000L, far.clipStartUs)
        assertEquals(120_000_000L, far.startUs)
        assertEquals(20_000_000L, far.leadInUs)
        // The one that has a keyframe just ahead of it is placed as it always was.
        assertEquals(Anchor.NEXT_KEYFRAME, plan.windows.last().anchor)
        assertEquals(302_000_000L, plan.windows.last().startUs)
    }

    @Test
    fun whatIsOutOfReachNamesItsNearestKeyframes() {
        val why = ProbeWindowPlanner.plan(durationUs = 30 * minute, index = singleKeyframe).incomplete().orEmpty()
        assertTrue(why, "no keyframe close enough to 6:00: the last one before it is at 0:00 and there is none after it" in why)
        assertEquals("1:02:03", ProbeWindowPlanner.clock(3_723_999_999L))
        assertEquals("4:33", ProbeWindowPlanner.clock(273_000_000L))
        assertEquals("0:09", ProbeWindowPlanner.clock(9_000_000L))
    }

    @Test
    fun withoutAnIndexTheClipStillStartsALeadInBeforeTheWindow() {
        val plan = ProbeWindowPlanner.plan(durationUs = 2 * minute, index = null)
        assertEquals(3, plan.windows.size)
        for (w in plan.windows) {
            assertEquals(Anchor.UNINDEXED, w.anchor)
            assertEquals(ProbeWindowPlanner.MIN_LEAD_IN_US, w.leadInUs)
        }
    }

    @Test
    fun aVeryShortClipTakesWhateverLeadInFits() {
        // 3 s clip, one centred window: the lead-in is whatever room there is before it.
        val plan = ProbeWindowPlanner.plan(durationUs = 3_000_000L, index = regular(1_000_000L))
        assertEquals(1, plan.windows.size)
        val w = plan.windows.single()
        assertTrue(w.endUs <= 3_000_000L)
        assertTrue(w.leadInUs in 0L..ProbeWindowPlanner.MIN_LEAD_IN_US)
    }

    @Test
    fun probeAndCertificationScoreTheSameFrames() {
        val w = ProbeWindowPlanner.plan(2 * minute, regular(1_000_000L)).windows.first()
        val probe = w.scoreWindowForProbeClip()
        val cert = w.scoreWindowForCertification()
        assertEquals(cert.startUs, probe.startUs)
        assertEquals(cert.endUs, probe.endUs)
        assertEquals(0L, probe.distStartUs)
        assertTrue(probe.alignFirstFrames)
        assertEquals(w.leadInUs, probe.leadInUs)
        assertEquals(0L, cert.leadInUs)
    }
}
