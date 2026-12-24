package compress.joshattic.us

import compress.joshattic.us.quality.VmafPairScorer
import compress.joshattic.us.quality.WindowScore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DiagnosticEventsTest {

    @Test fun retainedOriginalsHaveNoAcceptedOutputBytesInTheTerminalEvent() {
        val final = FinalAcceptance.of(
            BatchTerminalResult.ALREADY_HIGHLY_OPTIMIZED, null, 1_000_000L, null,
            retainedVerdict = "Original retained", retainedReadable = true
        )
        val event = StageEvent.terminal("source", 1, 0, BatchTerminalResult.ALREADY_HIGHLY_OPTIMIZED,
            final.acceptedOutputBytes, final.candidateBytes, 1L)
        assertFalse(final.accepted)
        assertEquals(0L, event.fields["keptBytes"])
        assertEquals(StageEvent.Reason.REJECTED, event.reasonCode)
    }

    @Test
    fun everyTerminalPathGetsAnAcceptEventThatSaysWhatWasKept() {
        // A probe skip: nothing produced, nothing kept.
        val skip = StageEvent.terminal("content://s", 260, 0, BatchTerminalResult.SKIPPED_WOULD_DEGRADE, 0L, null, 1_200L)
        assertEquals(StageEvent.Stage.ACCEPT, skip.stage)
        assertEquals(StageEvent.Reason.REJECTED, skip.reasonCode)
        assertEquals(0, skip.attemptIndex)
        assertEquals("SKIPPED_WOULD_DEGRADE", skip.fields["terminal"])
        assertEquals(0L, skip.fields["candidateBytes"])
        // A certification failure: a candidate existed but was discarded, so it is rejected even
        // though it had bytes.
        val discarded = StageEvent.terminal("content://s", 261, 1, BatchTerminalResult.SKIPPED_WOULD_DEGRADE, 0L, 14_928_138L, 9_000L)
        assertEquals(StageEvent.Reason.REJECTED, discarded.reasonCode)
        assertEquals(14_928_138L, discarded.fields["candidateBytes"])
        assertEquals(0L, discarded.fields["keptBytes"])
        // A failure never reads as accepted, whatever it kept.
        val failed = StageEvent.terminal("content://s", 262, 1, BatchTerminalResult.ENCODER_FAILURE, 5L, 5L, null)
        assertEquals(StageEvent.Reason.REJECTED, failed.reasonCode)
        // A kept result.
        val kept = StageEvent.terminal("content://s", 263, 2, BatchTerminalResult.TRANSCODED_SMALLER, 15_000_000L, 15_000_000L, 9_500L)
        assertEquals(StageEvent.Reason.ACCEPTED, kept.reasonCode)
        assertEquals(2, kept.attemptIndex)
    }

    @Test
    fun acceptedReductionIsNotCalledFreeSpaceWhileOriginalsRemain() {
        // Copy mode (the pilot): every accepted output sits beside its original.
        assertEquals(
            "Not free space yet: 3 of 3 compressed files are copies beside their originals",
            AcceptedReduction.storageNote(3, 0, backupsKept = true)
        )
        assertEquals(
            "Not free space yet: 1 of 1 compressed file is a copy beside its original",
            AcceptedReduction.storageNote(1, 0, backupsKept = false)
        )
        // Replaced, but backed up first.
        assertEquals(
            "Not free space yet: 1 of 3 compressed files is a copy beside its original; backups of 2 replaced originals are kept",
            AcceptedReduction.storageNote(3, 2, backupsKept = true)
        )
        // Replaced without backups: the reduction is freed space; nothing to qualify.
        assertEquals(null, AcceptedReduction.storageNote(2, 2, backupsKept = false))
        assertEquals(null, AcceptedReduction.storageNote(0, 0, backupsKept = true))
        val tally = BatchTally(
            videos = 2, done = 2, compressed = 1, compressedFromBytes = 20_971_520L, compressedToBytes = 15_728_640L, kept = 1,
            failed = 0, outcomes = listOf(BatchTally.Outcome("Compressed", 1), BatchTally.Outcome("Not smaller", 1))
        )
        val lines = BatchMetricsSummary(1_000L, 0L, tally).summaryLines
        assertEquals("Compressed video: 20.0 MiB → 15.0 MiB, 5.0 MiB (25%) smaller", lines[1])
        assertFalse(lines.any { it.contains("saved", ignoreCase = true) || it.contains("freed", ignoreCase = true) })
        assertEquals(true, lines.any { it.startsWith("Not free space yet") })
        assertEquals(null, AcceptedReduction.sizeLine(tally.copy(compressed = 0, compressedFromBytes = 0L, compressedToBytes = 0L)))
    }

    @Test
    fun theSnapshotHashIsOrderIndependentAndChangesWithTheState() {
        val a = LearnedStateSnapshot.of(linkedMapOf("k2" to "v2", "k1" to "v1"))
        val b = LearnedStateSnapshot.of(linkedMapOf("k1" to "v1", "k2" to "v2"))
        assertEquals(a.sha256, b.sha256)
        assertEquals(listOf("k1", "k2"), a.entries.keys.toList())
        assertNotEquals(a.sha256, LearnedStateSnapshot.of(mapOf("k1" to "v1", "k2" to "v3")).sha256)
        assertEquals(64, a.sha256.length)
        // The empty state has a hash too: "no learned state" is itself a starting state.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            LearnedStateSnapshot.of(emptyMap()).sha256
        )
    }

    @Test
    fun everyLearnedWriteIsReportedInOrderWithWhatItReplaced() {
        val writes = mutableListOf<Triple<String, String?, String>>()
        val store = RecordingProfileStore(SmartPerceptualProfileEngine.InMemoryProfileStore()) { k, before, after ->
            writes += Triple(k, before, after)
        }
        store.write("a", "1")
        store.write("a", "2")
        store.write("a", "2") // unchanged: nothing to replay
        store.write("b", "9")
        assertEquals(
            listOf(Triple("a", null, "1"), Triple("a", "1", "2"), Triple("b", null, "9")),
            writes
        )
        // Snapshot + updates replay to the final state.
        val replayed = mutableMapOf<String, String>()
        writes.forEach { (k, _, after) -> replayed[k] = after }
        assertEquals(store.snapshot(), replayed)
    }

    @Test
    fun aFailingListenerNeverLosesTheWrite() {
        val store = RecordingProfileStore(SmartPerceptualProfileEngine.InMemoryProfileStore()) { _, _, _ -> error("recorder closed") }
        store.write("a", "1")
        assertEquals("1", store.read("a"))
    }

    @Test
    fun windowEvidenceIsFullPrecision() {
        val fields = StageEvent.windowFields(
            "cert", listOf(WindowScore(comparedFrames = 14, mean = 95.42312345678, p5 = 92.856, min = 92.8561))
        )
        assertEquals("95.42312345678", fields["certMean"])
        assertEquals("14", fields["certFrames"])
        assertEquals(95.42312345678, (fields["certMean"] as String).toDouble(), 0.0)
        assertEquals(mapOf("certWindows" to 0), StageEvent.windowFields("cert", null))
    }

    @Test
    fun reasonCodesAreStable() {
        // Captures are compared across builds by these strings; renaming one breaks every comparison.
        assertEquals("cert_insufficient_frames", StageEvent.Reason.CERT_INSUFFICIENT)
        assertEquals("cert_measured_failure", StageEvent.Reason.CERT_MEASURED_FAILURE)
        assertEquals("retry_denied", StageEvent.Reason.RETRY_DENIED)
    }

    @Test
    fun productionScoringIsPlainV061WithoutThePhoneTransform() {
        // VmafNative.open defaults to phoneModel=true; the production scorer must pass false, as the
        // offline harness the thresholds were calibrated against does. b169 review: verified, not a bug.
        assertFalse(VmafPairScorer.PRODUCTION_PHONE_MODEL)
    }
}
