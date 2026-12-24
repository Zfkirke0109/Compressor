package compress.joshattic.us

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One set of totals for every place that shows them, and a list that knows where its videos are. */
class BatchTallyTest {

    private fun item(n: Int, terminal: BatchTerminalResult? = null, status: BatchItemStatus = BatchItemStatus.Done, out: Long = 0L) = BatchVideoItem(
        sourceUri = TestUris.named("v$n"), originalName = "$n.mp4", originalSize = 100L * MB, originalWidth = 1920,
        originalHeight = 1080, originalBitrate = 0, originalAudioBitrate = 0, originalFps = 30f, durationMs = 1_000L,
        status = if (terminal == null) BatchItemStatus.Pending else status, terminalResult = terminal, outputSize = out,
        outputPath = if (terminal?.countsAsRealCompression == true) "/cache/$n.mp4" else null
    )

    private fun compressed(n: Int, out: Long = 60L * MB) = item(n, BatchTerminalResult.TRANSCODED_SMALLER, out = out)
    private fun atLimit(n: Int) = item(n, BatchTerminalResult.SKIPPED_WOULD_DEGRADE, BatchItemStatus.Skipped)
    private fun failed(n: Int) = item(n, BatchTerminalResult.FAILED, BatchItemStatus.Failed)
    private fun notDone(n: Int) = item(n, BatchTerminalResult.CANCELLED, BatchItemStatus.Cancelled)
    private fun known(n: Int) = BatchResume.alreadyCompressed(item(n))

    private fun state(items: List<BatchVideoItem>) = BatchCompressorUiState(deviceProfile = "test", items = items)
    private fun running(items: List<BatchVideoItem>) = state(items).copy(isCompressing = true)

    @Test
    fun everyVideoThatEndedIsCountedOnceUnderTheWordsOnItsRow() {
        val items = listOf(atLimit(1), compressed(2), atLimit(3), failed(4), notDone(5), known(6), item(7))
        val tally = BatchTally.of(items)
        assertEquals(6, tally.videos)
        assertEquals(5, tally.done)
        assertEquals(1, tally.left)
        assertEquals("1 compressed, 2 at quality limit, 1 already compressed, 1 failed, 1 not done", tally.breakdown)
        assertEquals(items.count { it.terminalResult != null }, tally.outcomes.sumOf { it.count })
        for (item in items.filter { it.terminalResult != null }) {
            assertTrue(StatusLabel.of(item), tally.outcomes.any { it.badge == StatusLabel.of(item) })
        }
        assertEquals(40L * MB, tally.smallerBytes)
    }

    @Test
    fun aKeptOriginalIsNotAnOutput() {
        val tally = BatchTally.of(listOf(atLimit(1), compressed(2), failed(3), notDone(4)))
        assertEquals(1, tally.kept)
        assertEquals(1, tally.failed)
        assertFalse(BatchTally.hasNewFile(atLimit(1)))
        // The size of a kept original used to make it one of the "Outputs ready".
        assertFalse(BatchTally.hasNewFile(atLimit(1).copy(outputSize = 100L * MB)))
        assertTrue(BatchTally.hasNewFile(compressed(1)))
        assertTrue(BatchTally.hasNewFile(compressed(1).copy(outputPath = null, status = BatchItemStatus.Replaced)))
        assertTrue(BatchTally.hasNewFile(compressed(1).copy(outputPath = null, galleryCopySaved = true)))
    }

    @Test
    fun aCopyThatIsNoSmallerSavesNothing() {
        val remux = item(1, BatchTerminalResult.EXPLICIT_REMUX, out = 100L * MB).copy(outputPath = "/cache/1.mp4")
        val tally = BatchTally.of(listOf(remux))
        assertEquals(0L, tally.smallerBytes)
        assertEquals(0, tally.compressed)
        assertEquals("it has a file of its own", 0, tally.kept)
        assertEquals("1 remuxed", tally.breakdown)
    }

    @Test
    fun theTimeLeftFollowsWhatTheRunItselfTook() {
        val clock = RunClock(startedAtMs = 1_000L, doneBefore = 10)
        fun left(minutesSoFar: Double, done: Int, left: Int) =
            RunPace.timeLeft(clock, 1_000L + (minutesSoFar * 60_000).toLong(), done, left)
        assertEquals("about 20 min left", left(10.0, 20, 20))
        // The ten finished before a resume took none of this run's time.
        assertNull("two videos say too little", left(10.0, 12, 20))
        assertEquals("about 1 min left", left(1.0, 20, 2))
        assertEquals("about 5 min left", left(10.0, 20, 5))
        assertEquals("about 1 h left", left(10.0, 20, 58))
        assertEquals("about 2 h left", left(10.0, 20, 121))
        assertEquals("about 2 h 30 min left", left(10.0, 20, 150))
        assertNull("nothing is left", left(10.0, 20, 0))
        assertNull(RunPace.timeLeft(null, 60_000L, 20, 5))
    }

    @Test
    fun theHeaderSaysWhichVideoWhatIsHappeningAndWhatBecameOfTheOthers() {
        val encoding = item(9).copy(status = BatchItemStatus.Compressing, phase = ItemPhase.ENCODING, phaseFraction = 0.42f)
        val header = RunHeader.of(running(listOf(known(0), compressed(1), atLimit(2), atLimit(3), failed(4), encoding, item(5))), "about 20 min left")
        assertEquals("Video 5 of 6 • about 20 min left", header.title)
        assertEquals("Encoding 42%", header.activity)
        assertEquals("1 compressed (40.0 MiB smaller), 2 originals kept, 1 failed", header.counts)
        assertEquals(4f / 6f, header.fraction)

        val first = RunHeader.of(running(listOf(encoding, item(5))), null)
        assertEquals("Video 1 of 2", first.title)
        assertNull(first.counts)
        assertEquals(0f, first.fraction)
    }

    /** The jump to the current video counts the blocks above it; a block it missed would land it beside the video. */
    @Test
    fun aVideosPlaceInTheListCountsExactlyWhatIsDrawnAboveIt() {
        val items = listOf(compressed(1), atLimit(2), item(3))
        val states = listOf(
            state(items), running(items), running(items).copy(statusMessage = "x"), running(items).copy(statusMessage = "x", errorMessage = "y"),
            state(items).copy(stoppedRun = StoppedRun("b", BatchStopCause.PROCESS_ENDED))
        )
        for (s in states) {
            val blocks = BatchListLayout.blocksAboveVideos(s)
            assertEquals("no block twice", blocks.distinct(), blocks)
            assertEquals(blocks.size + 2, BatchListLayout.positionOf(s, 2))
        }
        // A message that comes or goes moves the videos by one, and only by one.
        assertEquals(1, BatchListLayout.positionOf(states[2], 0) - BatchListLayout.positionOf(states[1], 0))
        assertEquals(1, BatchListLayout.positionOf(states[3], 0) - BatchListLayout.positionOf(states[2], 0))
    }

    @Test
    fun aRunningBatchKeepsItsStopButtonOutOfTheList() {
        val items = listOf(compressed(1), item(2))
        val whileRunning = BatchListLayout.blocksAboveVideos(running(items))
        assertFalse(ListBlock.START in whileRunning || ListBlock.CLEAR in whileRunning)
        assertTrue("finished copies can be seen, and why they wait", ListBlock.OUTPUTS in whileRunning)
        val after = BatchListLayout.blocksAboveVideos(state(items))
        assertTrue(after.containsAll(listOf(ListBlock.START, ListBlock.OUTPUTS, ListBlock.CLEAR)))
        // Nothing selected: how to begin, and nothing about videos that are not there.
        val empty = BatchListLayout.blocksAboveVideos(state(emptyList()))
        assertEquals(listOf(ListBlock.SELECTION, ListBlock.SETTINGS, ListBlock.DIAGNOSTICS, ListBlock.HINT), empty)
        assertFalse(ListBlock.HINT in BatchListLayout.blocksAboveVideos(state(emptyList()).copy(isLoading = true)))
    }

    @Test
    fun theSummarySaysTheSameWhileARunGoesOnAsWhenItEnds() {
        val items = listOf(compressed(1), atLimit(2), atLimit(3), item(4))
        assertEquals(
            listOf(
                "So far: 1 compressed, 2 at quality limit",
                "Compressed video: 100.0 MiB → 60.0 MiB, 40.0 MiB (40%) smaller",
                "Not free space yet: 1 of 1 compressed file is a copy beside its original"
            ),
            BatchMetricsSummary.linesSoFar(running(items))
        )
        assertTrue("nothing ended, nothing to add up", BatchMetricsSummary.linesSoFar(state(listOf(item(1)))).isEmpty())
        val ended = items.dropLast(1)
        val metrics = BatchMetricsSummary(totalElapsedMs = 120_000L, totalCooldownMs = 0L, tally = BatchTally.of(ended))
        val whole = BatchMetricsSummary.linesSoFar(state(ended))
        assertEquals(whole + "Elapsed: 2.0 min • Cooldown used: 0s", metrics.summaryLines)
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}
