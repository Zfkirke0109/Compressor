package compress.joshattic.us

import compress.joshattic.us.EvidenceBudget.RunFootprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EvidenceBudgetTest {

    private val now = 1_797_000_000_000L
    private fun run(ageDays: Int, clips: Long = 0, frames: Long = 0, records: Long = MB, armed: Boolean = false) =
        RunFootprint("batch_${now - ageDays * DAY - 1}", clips, frames, records, armed)

    /**
     * The Dec 8 2026 folder: thirty runs, clips from a switch that never turned itself off. Every
     * clip goes and every record stays.
     */
    @Test fun theFolderThatReachedFourGigabytesKeepsItsHistoryAndLosesItsClips() {
        val runs = (0 until 30).map { run(ageDays = it, clips = 150 * MB, frames = 1_500_000, records = 450_000) }
        val plan = EvidenceBudget.plan(runs, now)
        assertEquals(runs.map { it.name }, plan.dropClips)
        assertTrue("43.7 MB of traces fit their own budget", plan.dropFrames.isEmpty())
        assertTrue("no run record is ever deleted to pay for clips", plan.dropRuns.isEmpty())
    }

    @Test fun clipsAreKeptOnlyForAnArmedRunAndOnlyForAWhile() {
        val fresh = run(ageDays = 1, clips = 40 * MB, armed = true)
        val unarmed = run(ageDays = 2, clips = 40 * MB)
        val old = run(ageDays = 8, clips = 40 * MB, armed = true)
        assertEquals(listOf(unarmed.name, old.name), EvidenceBudget.plan(listOf(fresh, unarmed, old), now).dropClips)
    }

    @Test fun armedRunsShareOneClipBudgetNewestFirst() {
        val newest = run(ageDays = 0, clips = 200 * MB, armed = true)
        val tooMuch = run(ageDays = 1, clips = 60 * MB, armed = true)
        val fits = run(ageDays = 2, clips = 50 * MB, armed = true)
        assertEquals(listOf(tooMuch.name), EvidenceBudget.plan(listOf(newest, tooMuch, fits), now).dropClips)
    }

    @Test fun frameTracesPastTheirCapGoOldestFirst() {
        val runs = (0 until 5).map { run(ageDays = it, frames = 20 * MB) }
        assertEquals(runs.drop(3).map { it.name }, EvidenceBudget.plan(runs, now).dropFrames)
    }

    @Test fun recordsPastTheirCapGoAWholeRunAtATimeButTheNewestRunsAlwaysStay() {
        val huge = (0 until 8).map { run(ageDays = it, records = 30 * MB) }
        assertEquals(huge.drop(EvidenceBudget.MIN_RUNS_WITH_RECORDS).map { it.name }, EvidenceBudget.plan(huge, now).dropRuns)
        // A run deleted whole is not also listed for its parts.
        val withClips = huge.map { it.copy(clipBytes = MB) }
        assertEquals(huge.take(EvidenceBudget.MIN_RUNS_WITH_RECORDS).map { it.name }, EvidenceBudget.plan(withClips, now).dropClips)
    }

    @Test fun nothingIsTakenFromTheRunBeingWritten() {
        val writing = run(ageDays = 0, clips = 400 * MB, frames = 100 * MB, records = 90 * MB)
        val plan = EvidenceBudget.plan(listOf(writing), now, protect = setOf(writing.name))
        assertTrue(plan.isEmpty)
    }

    /** What the run being written already uses still counts, so the rest make room for it. */
    @Test fun theRunBeingWrittenCountsAgainstTheBudget() {
        val writing = run(ageDays = 0, clips = 250 * MB, armed = true)
        val previous = run(ageDays = 1, clips = 20 * MB, armed = true)
        assertEquals(listOf(previous.name), EvidenceBudget.plan(listOf(writing, previous), now, setOf(writing.name)).dropClips)
    }

    @Test fun aRunDatedAfterTheClockWasSetBackIsJudgedBySizeAlone() {
        val future = RunFootprint("batch_${now + 90 * DAY}", clipBytes = 10 * MB, recordBytes = MB, clipsArmed = true)
        assertTrue(EvidenceBudget.plan(listOf(future), now).isEmpty)
    }

    /** The worst case the rules allow, which used to be about 15 GB of clips alone. */
    @Test fun everythingTogetherStaysUnderFourHundredMegabytes() {
        val ceiling = EvidenceBudget.MAX_CLIP_BYTES + EvidenceBudget.MAX_FRAME_BYTES + EvidenceBudget.MAX_RECORD_BYTES
        assertTrue(ceiling <= 400 * MB)
    }

    private companion object {
        const val MB = 1024L * 1024
        const val DAY = 24L * 60 * 60 * 1000
    }
}
