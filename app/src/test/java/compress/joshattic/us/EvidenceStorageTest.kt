package compress.joshattic.us

import compress.joshattic.us.quality.FrameTraceRequest
import compress.joshattic.us.quality.ScoringCandidateEvidence
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceStorageTest {

    private val now = 1_797_000_000_000L

    private fun <T> inRoot(block: (File) -> T): T {
        val root = Files.createTempDirectory("evidence").toFile()
        return try { block(root) } finally { root.deleteRecursively() }
    }

    private fun write(file: File, bytes: Int) { file.parentFile!!.mkdirs(); file.writeBytes(ByteArray(bytes) { 1 }) }

    /** A run as an earlier build left it: records, traces and clips with no sign they were armed. */
    private fun legacyRun(root: File, ageMs: Long): File {
        val run = File(root, "batch_${now - ageMs}")
        write(File(run, "session.jsonl"), 300)
        write(File(run, "decisions.log"), 200)
        write(File(run, "frames/a.jsonl.gz"), 100)
        write(File(run, "candidates/${"a".repeat(64)}.mp4"), 5_000)
        return run
    }

    @Test fun theFirstSweepAfterTheUpdateFreesTheClipsAndKeepsTheHistory() = inRoot { root ->
        val runs = (1..3).map { legacyRun(root, it * 60_000L) }
        write(File(root, "crashes/crash-1.log"), 50)

        assertEquals(15_000L, EvidenceStorage.sweep(root, now))

        for (run in runs) {
            assertFalse(File(run, "candidates").exists())
            assertEquals(300L, File(run, "session.jsonl").length())
            assertEquals(200L, File(run, "decisions.log").length())
            assertTrue(File(run, "frames/a.jsonl.gz").isFile)
        }
        assertTrue("crash reports are not run evidence", File(root, "crashes/crash-1.log").isFile)
        assertEquals("a second sweep has nothing left to do", 0L, EvidenceStorage.sweep(root, now))
    }

    @Test fun usageSeparatesWhatIsKeptFromWhatIsBulky() = inRoot { root ->
        legacyRun(root, 1_000)
        val usage = EvidenceStorage.usage(root)
        assertEquals(EvidenceStorage.Usage(clipBytes = 5_000, frameBytes = 100, recordBytes = 500, runs = 1), usage)
        assertEquals("5.5 KB in 1 run, of which 500 B is run history. 100 B of frame traces and 4.9 KB of video clips can be deleted.", usage.describe())
        assertEquals(
            "2.0 KB in 3 runs, of which 2.0 KB is run history. No clips or frame traces are stored, so there is nothing to delete.",
            EvidenceStorage.Usage(recordBytes = 2_048, runs = 3).describe()
        )
        assertEquals("Nothing is stored yet.", EvidenceStorage.Usage().describe())
    }

    @Test fun clearingByHandKeepsRecordsAndTheRunBeingWritten() = inRoot { root ->
        val old = legacyRun(root, 60_000)
        val writing = legacyRun(root, 1_000)
        assertEquals(5_100L, EvidenceStorage.clearEvidence(root, protect = setOf(writing.name)))
        assertTrue(File(old, "session.jsonl").isFile && !File(old, "frames").exists() && !File(old, "candidates").exists())
        assertTrue(File(writing, "candidates").exists() && File(writing, "frames").exists())
    }

    @Test fun onlyOldSelfTestSessionsAreSwept() = inRoot { root ->
        val old = File(root, "selftest_old").also { write(File(it, "session.jsonl"), 10); it.setLastModified(now - 48 * 3_600_000L) }
        val fresh = File(root, "selftest_new").also { write(File(it, "session.jsonl"), 10); it.setLastModified(now - 1_000) }
        EvidenceStorage.sweep(root, now)
        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }

    /** Opening a run is where the budget is enforced while the app is in use. */
    @Test fun openingARunBringsTheOldOnesWithinBudget() = inRoot { root ->
        val old = legacyRun(root, 60_000)
        DiagnosticsRecorder.openRunDirectory(root, "batch_$now")
        assertFalse(File(old, "candidates").exists())
        assertTrue(File(old, "session.jsonl").isFile)
    }

    // --- keeping a clip

    private fun request(run: File, keep: Boolean) = FrameTraceRequest(
        File(run, "frames"), "job_000000000000", "1:0", "probe", mapOf("retainEncodedCandidates" to keep)
    )

    @Test fun aRunThatWasNotArmedKeepsNoClipAndDoesNotReadTheFile() = inRoot { root ->
        val run = File(root, "batch_1").apply { mkdirs() }
        val clip = File(root, "clip.mp4").also { write(it, 1_000) }
        val traced = ScoringCandidateEvidence.attach(request(run, keep = false), clip)!!
        assertEquals(false, traced.provenance["candidateRetained"])
        assertEquals("disabled", traced.provenance["candidateRetentionReason"])
        assertEquals(1_000L, traced.provenance["candidateBytes"])
        assertNull("no hash is taken of a file nobody keeps", traced.provenance["candidateSha256"])
        assertFalse(File(run, "candidates").exists())
        assertNull(ScoringCandidateEvidence.attach(null, clip))
    }

    @Test fun anArmedRunKeepsTheClipUnderItsHashAndTheNextSweepLeavesItThere() = inRoot { root ->
        val run = File(root, "batch_${now - 1_000}").apply { mkdirs() }
        File(run, "session.jsonl").writeText("{}\n")
        val clip = File(root, "clip.mp4").also { write(it, 1_000) }
        val traced = ScoringCandidateEvidence.attach(request(run, keep = true), clip)!!
        val kept = File(run, "candidates/${traced.provenance["candidateSha256"]}.mp4")
        assertEquals("retained", traced.provenance["candidateRetentionReason"])
        assertEquals(1_000L, kept.length())
        assertEquals(0L, EvidenceStorage.sweep(root, now))
        assertTrue(kept.isFile)
    }

    /** A whole encoded film would take the entire clip budget of the run. */
    @Test fun aFileTooLargeToBeAProbeClipIsNotKept() = inRoot { root ->
        val run = File(root, "batch_1").apply { mkdirs() }
        val film = File(root, "film.mp4")
        java.io.RandomAccessFile(film, "rw").use { it.setLength(ScoringCandidateEvidence.MAX_RETAINED_FILE_BYTES + 1) }
        val traced = ScoringCandidateEvidence.attach(request(run, keep = true), film)!!
        assertEquals("file-too-large", traced.provenance["candidateRetentionReason"])
        assertFalse(File(run, "candidates").exists())
    }

    /** A failed copy used to throw out of the scorer self-check, which makes two of these calls. */
    @Test fun aClipThatCannotBeKeptNeverThrows() = inRoot { root ->
        val clip = File(root, "clip.mp4").also { write(it, 1_000) }
        // The run directory is a file, so nothing can be created inside it.
        val blocked = File(root, "batch_1").also { it.writeText("not a directory") }
        val traced = ScoringCandidateEvidence.attach(request(blocked, keep = true), clip)!!
        assertEquals(false, traced.provenance["candidateRetained"])
        assertTrue(traced.provenance["candidateRetentionReason"].toString().startsWith("not-kept:"))
    }
}
