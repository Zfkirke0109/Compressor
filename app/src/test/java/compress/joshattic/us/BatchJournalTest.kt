package compress.joshattic.us

import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A run must survive the process it runs in. On Dec 8 2026 the app's task was removed 34 minutes
 * into a batch of 108 videos, and nothing of the batch was left when the app was opened again.
 */
class BatchJournalTest {

    private fun video(n: Int, result: JournaledResult? = null, interruptions: Int = 0) = JournaledVideo(
        uri = "content://provider/document/video%3A$n", name = "clip $n.mp4", sourceBytes = 1_000_000L + n,
        width = 1920, height = 1080, fps = 29.97f, durationMs = 60_000L + n, interruptions = interruptions, result = result
    )

    private fun run(vararg videos: JournaledVideo, id: String = "batch_1") =
        JournaledRun(id, linkedMapOf("quality" to "Perceptually Lossless", "replaceOriginals" to "true"), videos.toList())

    private val compressed = JournaledResult(
        BatchItemStatus.Done, BatchTerminalResult.TRANSCODED_SMALLER, outputBytes = 600_000L,
        outputPath = "/data/cache/a_Compressed.mp4", outputMode = "Perceptually Lossless", message = "HEVC • copy ready",
        measuredQuality = "VMAF 96.8 on average, over 3 samples"
    )
    private val kept = JournaledResult(
        BatchItemStatus.Skipped, BatchTerminalResult.SKIPPED_WOULD_DEGRADE,
        message = "Kept original:\n94.1 of 95.5 needed\t(3 windows) = below; ü 日本 100% & more"
    )

    private fun <T> withJournal(block: (BatchJournal, File) -> T): T {
        val dir = File.createTempFile("journal", "").let { it.delete(); it.mkdirs(); it }
        try {
            val file = File(dir, "deeper/run-v1.log")
            return block(BatchJournal(file), file)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** What the next process reads: a new instance over the same file. */
    private fun nextProcess(file: File) = BatchJournal(file).read()

    @Test
    fun aProcessKilledMidVideoLeavesTheResultsAndTheListOfWhatIsLeft() = withJournal { journal, file ->
        assertTrue(journal.begin(run(video(0), video(1), video(2))))
        journal.started(video(0).uri)
        journal.ended(video(0).uri, compressed)
        journal.started(video(1).uri)

        val back = checkNotNull(nextProcess(file))
        assertEquals("batch_1", back.batchId)
        assertEquals("true", back.settings["replaceOriginals"])
        assertEquals(listOf(compressed, null, null), back.videos.map { it.result })
        assertEquals(listOf("clip 0.mp4", "clip 1.mp4", "clip 2.mp4"), back.videos.map { it.name })
        assertEquals(29.97f, back.videos[2].fps)
        // No closing record: the process ended, and the video it was on is the only one marked.
        assertEquals(BatchStopCause.PROCESS_ENDED, back.stop)
        assertEquals(listOf(0, 1, 0), back.videos.map { it.interruptions })
    }

    @Test
    fun everyCharacterOfARowSurvives() = withJournal { journal, file ->
        val odd = video(0).copy(name = "a\tb=c%20\n日本語 & \"q\".mp4", uri = "content://x/y?z=1&t=\ta")
        journal.begin(run(odd))
        journal.ended(odd.uri, kept)
        val back = checkNotNull(nextProcess(file))
        assertEquals(odd.copy(result = kept), back.videos.single())
    }

    @Test
    fun aStopSaysWhyAndBlamesNoVideo() = withJournal { journal, file ->
        for (cause in BatchStopCause.entries.filter { it != BatchStopCause.PROCESS_ENDED }) {
            journal.begin(run(video(0), video(1)))
            journal.started(video(0).uri)
            journal.stopped(cause)
            val back = checkNotNull(nextProcess(file))
            assertEquals(cause, back.stop)
            assertEquals("${cause.name} is not a death", listOf(0, 0), back.videos.map { it.interruptions })
        }
    }

    @Test
    fun aRunThatReachedItsEndOffersNothingToGoOnWith() = withJournal { journal, file ->
        journal.begin(run(video(0)))
        journal.started(video(0).uri)
        journal.ended(video(0).uri, compressed)
        journal.finished()
        val back = checkNotNull(nextProcess(file))
        assertNull(back.stop)
        assertEquals(compressed, back.videos.single().result)
    }

    @Test
    fun aDeathWhileCoolingDownIsNotTheFinishedVideosFault() = withJournal { journal, file ->
        journal.begin(run(video(0), video(1)))
        journal.started(video(0).uri)
        journal.ended(video(0).uri, compressed)
        // Killed in the wait before the next video.
        assertEquals(listOf(0, 0), checkNotNull(nextProcess(file)).videos.map { it.interruptions })
    }

    @Test
    fun aReplacementInterruptedByDeathIsNamedWithWhatItWasToBecome() = withJournal { journal, file ->
        journal.begin(run(video(0), video(1)))
        journal.started(video(0).uri)
        journal.replacing(video(0).uri, compressed)
        assertEquals(0 to compressed, checkNotNull(nextProcess(file)).interruptedReplacement)

        // Once its result is on record there is nothing open about it.
        journal.ended(video(0).uri, compressed.copy(status = BatchItemStatus.Replaced))
        journal.started(video(1).uri)
        assertNull(checkNotNull(nextProcess(file)).interruptedReplacement)
    }

    @Test
    fun aSavedCopyIsNoLongerOnlyInTheApp() = withJournal { journal, file ->
        journal.begin(run(video(0)))
        journal.ended(video(0).uri, compressed)
        journal.finished()
        assertTrue(checkNotNull(nextProcess(file)?.videos?.single()?.result).isUnsavedCopy)
        journal.published(video(0).uri)
        assertFalse(checkNotNull(nextProcess(file)?.videos?.single()?.result).isUnsavedCopy)
    }

    @Test
    fun aLineCutShortByAKillIsDoneAgainRatherThanHalfBelieved() = withJournal { journal, file ->
        journal.begin(run(video(0), video(1)))
        journal.started(video(0).uri)
        val beforeEnd = file.length()
        journal.ended(video(0).uri, compressed)
        val whole = file.readBytes()
        for (cut in beforeEnd.toInt() until whole.size - 1) {
            file.writeBytes(whole.copyOf(cut))
            val back = checkNotNull(nextProcess(file))
            assertNull("cut at $cut", back.videos[0].result)
            assertEquals("cut at $cut", 1, back.videos[0].interruptions)
        }
        // What is written after the cut line is still read: it starts on a line of its own.
        file.writeBytes(whole.copyOf(whole.size - 5))
        val next = BatchJournal(file)
        next.read()
        next.started(video(1).uri)
        next.ended(video(1).uri, kept)
        assertEquals(kept, checkNotNull(nextProcess(file)).videos[1].result)
    }

    @Test
    fun whatIsNotThisJournalIsNeverGuessedAt() = withJournal { journal, file ->
        file.parentFile!!.mkdirs()
        for (text in listOf("", "\n\n", "hello", "{\"json\":true}", "compressor-batch-journal\tversion=2\t.\n")) {
            file.writeText(text)
            assertNull(text, nextProcess(file))
        }
        // A video's own line lost: every later index would name another video.
        journal.begin(run(video(0), video(1), video(2)))
        file.writeText(file.readLines().filterNot { it.startsWith("video\ti=1\t") }.joinToString("\n", postfix = "\n"))
        assertNull(nextProcess(file))
    }

    @Test
    fun aResultThisBuildHasNoNameForMeansTheVideoIsDoneAgain() = withJournal { journal, file ->
        journal.begin(run(video(0)))
        journal.ended(video(0).uri, compressed)
        file.writeText(file.readText().replace("terminal=TRANSCODED_SMALLER", "terminal=FROM_A_LATER_BUILD"))
        assertNull(checkNotNull(nextProcess(file)).videos.single().result)
    }

    @Test
    fun aNewRunReplacesTheOldOneWhole() = withJournal { journal, file ->
        journal.begin(run(video(0), video(1)))
        journal.ended(video(0).uri, compressed)
        journal.begin(run(video(5), id = "batch_2"))
        val back = checkNotNull(nextProcess(file))
        assertEquals("batch_2", back.batchId)
        assertEquals(listOf(video(5)), back.videos)
        assertEquals("no temporary file is left", listOf(file.name), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun aVideoOfNoKnownRunIsNotWritten() = withJournal { journal, file ->
        // Nothing begun: a late callback after the list was cleared.
        journal.started(video(0).uri)
        journal.stopped(BatchStopCause.USER)
        assertFalse(file.exists())

        journal.begin(run(video(0)))
        val size = file.length()
        journal.started("content://some/other")
        assertEquals(size, file.length())

        journal.discard()
        assertFalse(journal.exists)
        journal.ended(video(0).uri, compressed)
        assertFalse(file.exists())
    }

    @Test
    fun theSameResultIsWrittenOnce() = withJournal { journal, file ->
        journal.begin(run(video(0)))
        journal.started(video(0).uri)
        journal.ended(video(0).uri, compressed)
        val size = file.length()
        journal.ended(video(0).uri, compressed)
        assertEquals(size, file.length())
        // A changed one is, and so is the same one after the video was tried again.
        journal.ended(video(0).uri, compressed.copy(status = BatchItemStatus.Replaced))
        assertTrue(file.length() > size)
        journal.started(video(0).uri)
        journal.ended(video(0).uri, compressed.copy(status = BatchItemStatus.Replaced))
        assertEquals(0, checkNotNull(nextProcess(file)).videos.single().interruptions)
    }

    @Test
    fun aJournalThatCannotBeWrittenStopsNothing() {
        // The directory's own name is taken by a file: every write fails.
        val taken = File.createTempFile("journal", "")
        try {
            val journal = BatchJournal(File(taken, "run-v1.log"))
            assertFalse(journal.begin(run(video(0))))
            journal.started(video(0).uri)
            journal.ended(video(0).uri, compressed)
            journal.stopped(BatchStopCause.USER)
            journal.finished()
            journal.discard()
            assertNull(journal.read())
        } finally {
            taken.delete()
        }
    }

    @Test
    fun aResultIsUnsavedOnlyWhileTheAppHasTheOnlyCopy() {
        assertTrue(compressed.isUnsavedCopy)
        assertFalse(compressed.copy(outputPath = null).isUnsavedCopy)
        assertFalse(compressed.copy(galleryCopySaved = true).isUnsavedCopy)
        assertFalse(compressed.copy(copySaved = true).isUnsavedCopy)
        assertTrue(compressed.copy(copySaved = false).isUnsavedCopy)
        assertFalse(compressed.copy(status = BatchItemStatus.Replaced).isUnsavedCopy)
    }

    /** The journal is closed in the `finally` of a coroutine that is usually cancelled by then. */
    @Test
    fun aCancelledRunStillClosesItsJournalAndGetsToTheRestOfItsCleanup() = runBlocking {
        val main = Executors.newSingleThreadExecutor()
        try {
            var written = false
            var cleanedUp = false
            var started = false
            val job = CoroutineScope(main.asCoroutineDispatcher()).launch {
                try {
                    started = true
                    awaitCancellation()
                } finally {
                    ioToTheEnd { written = true }
                    cleanedUp = true
                }
            }
            while (!started) Thread.sleep(1)
            job.cancelAndJoin()
            assertTrue(written)
            assertTrue("the wake lock and the service are released after the journal", cleanedUp)
        } finally {
            main.shutdownNow()
        }
        assertNotNull(main)
    }
}
