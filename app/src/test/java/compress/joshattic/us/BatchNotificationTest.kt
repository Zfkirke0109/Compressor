package compress.joshattic.us

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchNotificationTest {

    private fun item(n: Int, terminal: BatchTerminalResult? = null, out: Long = 0L) = BatchVideoItem(
        sourceUri = TestUris.named("v$n"), originalName = "private name $n.mp4", originalSize = 100L * MB, originalWidth = 1920,
        originalHeight = 1080, originalBitrate = 0, originalAudioBitrate = 0, originalFps = 30f, durationMs = 1_000L,
        status = when (terminal) {
            null -> BatchItemStatus.Pending
            BatchTerminalResult.CANCELLED -> BatchItemStatus.Cancelled
            else -> BatchItemStatus.Done
        },
        terminalResult = terminal, outputSize = out
    )

    private fun state(vararg items: BatchVideoItem, pause: String? = null) =
        BatchCompressorUiState(deviceProfile = "test", items = items.toList(), pauseReason = pause)

    private val encoding = item(9).copy(status = BatchItemStatus.Compressing, phase = ItemPhase.ENCODING, phaseFraction = 0.42f)

    @Test
    fun itSaysWhichVideoWhatIsHappeningAndWhatWasGained() {
        val notice = BatchNotificationText.running(
            state(
                BatchResume.alreadyCompressed(item(0)), item(1, BatchTerminalResult.TRANSCODED_SMALLER, 60L * MB),
                item(2, BatchTerminalResult.SKIPPED_WOULD_DEGRADE), encoding, item(4)
            )
        )
        assertEquals("Video 3 of 4", notice.title)
        assertEquals("Encoding 42% • 40.0 MiB smaller so far", notice.text)
        assertEquals(2 to 4, notice.done to notice.total)
    }

    @Test
    fun aWaitSaysWhatItIsWaitingFor() {
        assertEquals("Getting the next video ready", BatchNotificationText.running(state(item(1), item(2))).text)
        assertEquals("Letting the phone cool down", BatchNotificationText.running(state(item(1), pause = "Letting the phone cool down")).text)
    }

    @Test
    fun theLastVideoIsNeverCountedPastTheEnd() {
        assertEquals("Video 1 of 1", BatchNotificationText.running(state(item(1, BatchTerminalResult.FAILED))).title)
    }

    @Test
    fun theEndSaysHowItWentAndHowToGoOn() {
        val done = item(1, BatchTerminalResult.TRANSCODED_SMALLER, 60L * MB)
        val left = item(2, BatchTerminalResult.CANCELLED)
        val finished = BatchNotificationText.ended(listOf(done, item(3, BatchTerminalResult.SKIPPED_WOULD_DEGRADE)), stop = null)
        assertEquals("Finished 2 videos", finished.title)
        assertEquals("1 compressed, 40.0 MiB smaller", finished.text)

        val paused = BatchNotificationText.ended(listOf(done, left), BatchStopCause.TIME_LIMIT)
        assertEquals("Paused after 1 of 2 videos", paused.title)
        assertTrue(paused.text, paused.text.contains("daily limit") && paused.text.contains("the other 1"))
        assertEquals("Stopped after 1 of 2 videos", BatchNotificationText.ended(listOf(done, left), BatchStopCause.USER).title)
    }

    /** A notification is readable on the lock screen. */
    @Test
    fun noFileIsEverNamed() {
        val items = listOf(item(1, BatchTerminalResult.TRANSCODED_SMALLER, 60L * MB), encoding, item(2, BatchTerminalResult.CANCELLED))
        val notices = listOf(BatchNotificationText.running(state(*items.toTypedArray()))) +
            (BatchStopCause.entries + null).map { BatchNotificationText.ended(items, it) }
        for (notice in notices) assertFalse("$notice", notice.toString().contains("private name"))
    }

    @Test
    fun aStopReachesOnlyTheBatchThatIsRunning() {
        val asked = mutableListOf<Pair<String, BatchStopCause>>()
        assertFalse("nothing is running", RunningBatch.requestStop(BatchStopCause.USER))
        val first = RunningBatch.attach { asked += "first" to it }
        val second = RunningBatch.attach { asked += "second" to it }
        try {
            // The end of the first run must not take the second one's Stop button away.
            RunningBatch.detach(first)
            assertTrue(RunningBatch.requestStop(BatchStopCause.TIME_LIMIT))
        } finally {
            RunningBatch.detach(second)
        }
        assertFalse(RunningBatch.requestStop(BatchStopCause.USER))
        assertEquals(listOf("second" to BatchStopCause.TIME_LIMIT), asked)
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}
