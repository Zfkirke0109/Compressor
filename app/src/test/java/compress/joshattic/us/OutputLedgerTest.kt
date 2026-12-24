package compress.joshattic.us

import java.io.File
import java.util.TimeZone
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One of the app's own files is known by what is in it, whatever it is called. */
class OutputLedgerTest {

    @get:Rule val folder = TemporaryFolder()

    private val dec8 = 1_796_726_454_184L
    private val store: File get() = File(folder.root, "history/outputs-v1.jsonl")
    private fun ledger(history: () -> List<MadeFile> = { emptyList() }) = OutputLedger(store, history)

    private fun video(name: String, seed: Int, size: Int = 4 shl 20) =
        folder.newFile(name).also { it.writeBytes(Random(seed).nextBytes(size)) }

    private fun made(bytes: Long, fingerprint: String? = null, from: Long = bytes * 2, durationMs: Long = 60_000L, at: Long = dec8) =
        MadeFile(bytes, fingerprint, 1920, 1080, durationMs, from, at)

    private fun OutputLedger.know(file: File) = find(file.length(), 1920, 1080, 60_000L) { SourceFingerprint.of(file) }

    @Test
    fun aRenamedOutputIsStillKnownAndAnotherFileOfItsNameIsNot() {
        val output = video("clip_Compressed.mp4", seed = 1)
        ledger().remember(made(output.length(), SourceFingerprint.of(output)))

        // A replaced original keeps the original's name. The next process has only the file on disk.
        val renamed = File(folder.root, "clip.mp4").also { check(output.renameTo(it)) }
        assertEquals(dec8, ledger().know(renamed)?.madeAtMs)

        // Of the same name, the same size, the same picture and the same length: and not the same file.
        val other = video("clip_Compressed.mp4", seed = 2)
        assertEquals(renamed.length(), other.length())
        assertNull(ledger().know(other))
    }

    @Test
    fun aFileIsReadOnlyWhenOneOfItsSizeWasMade() {
        val ledger = ledger()
        ledger.remember(made(5_000L, "fp"))
        var reads = 0
        assertNull(ledger.find(4_999L, 1920, 1080, 60_000L) { reads++; "fp" })
        assertEquals(0, reads)
        assertNotNull(ledger.find(5_000L, 1920, 1080, 60_000L) { reads++; "fp" })
        assertEquals(1, reads)
        // One that cannot be read is not known, and nothing breaks.
        assertNull(ledger.find(5_000L, 1920, 1080, 60_000L) { null })
        assertNull(ledger.find(5_000L, 1920, 1080, 60_000L) { throw java.io.IOException("gone") })
    }

    @Test
    fun outputsOlderThanTheLedgerComeFromTheRecordsOfTheirRunsOnce() {
        var asked = 0
        val history = { asked++; listOf(made(694_386_352L, durationMs = 1_467_328L), made(727_805_419L, durationMs = 1_467_328L)) }
        val first = ledger(history)
        first.open()
        // By size, picture and length, since those records have no fingerprint.
        assertNotNull(first.find(694_386_352L, 1920, 1080, 1_467_328L) { "anything" })
        assertNotNull("read back a millisecond longer", first.find(694_386_352L, 1920, 1080, 1_467_329L) { "anything" })
        assertNull("another length", first.find(694_386_352L, 1920, 1080, 1_470_000L) { "anything" })
        assertNull("another picture", first.find(694_386_352L, 1080, 1920, 1_467_328L) { "anything" })

        val next = ledger(history)
        assertNotNull(next.find(727_805_419L, 1920, 1080, 1_467_328L) { null })
        assertEquals(2, next.size)
        assertEquals("the records are read once, not at every start", 1, asked)
    }

    @Test
    fun aRunHistoryWithNothingInItIsNotReadAgainEither() {
        var asked = 0
        repeat(3) { ledger { asked++; emptyList() }.open() }
        assertEquals(1, asked)
    }

    @Test
    fun aLineCutShortByAKillCostsThatLineAndNoOther() {
        ledger().run { remember(made(1_000L, "a")); remember(made(2_000L, "b")) }
        store.writeText(store.readText().trimEnd().dropLast(9))
        val next = ledger()
        assertNotNull(next.find(1_000L, 0, 0, 0L) { "a" })
        assertNull(next.find(2_000L, 0, 0, 0L) { "b" })
        next.remember(made(3_000L, "c"))
        assertNotNull(ledger().find(3_000L, 0, 0, 0L) { "c" })
        assertEquals(2, ledger().size)
    }

    @Test
    fun theSameFileMadeAgainIsOneEntryWithTheNewerDate() {
        val ledger = ledger()
        ledger.remember(made(1_000L, "a", at = 1L))
        ledger.remember(made(1_000L, "a", at = 2L))
        ledger.remember(made(1_000L, "b", at = 3L))
        for (it in listOf(ledger, ledger())) {
            assertEquals(2, it.size)
            assertEquals(2L, it.find(1_000L, 0, 0, 0L) { "a" }?.madeAtMs)
        }
    }

    @Test
    fun theLedgerDoesNotGrowWithoutBound() {
        store.parentFile!!.mkdirs()
        val over = OutputLedger.MAX_FILES + 5
        store.bufferedWriter().use { out -> repeat(over) { out.write(OutputLedger.encode(made(1_000L + it, "f$it")) + "\n") } }
        val ledger = ledger()
        assertEquals(OutputLedger.MAX_FILES, ledger.size)
        assertNull("the oldest go first", ledger.find(1_000L, 0, 0, 0L) { "f0" })
        assertNotNull(ledger.find(1_000L + over - 1, 0, 0, 0L) { "f${over - 1}" })
        assertEquals("on disk too", OutputLedger.MAX_FILES, store.readLines().size)
        assertTrue("about 200 bytes a file at the most: ${store.length()}", store.length() < 200L * OutputLedger.MAX_FILES)
    }

    @Test
    fun aLedgerThatCannotBeWrittenStopsNothing() {
        // Its folder's place is taken by a file.
        File(folder.root, "history").writeText("in the way")
        val ledger = ledger()
        ledger.open()
        ledger.remember(made(1_000L, "a"))
        assertNotNull("this process still knows", ledger.find(1_000L, 0, 0, 0L) { "a" })
        assertEquals(0, ledger { throw IllegalStateException("no records either") }.size)
    }

    @Test
    fun nothingInAnEntryNamesTheVideo() {
        assertEquals(
            setOf("bytes", "fp", "w", "h", "ms", "from", "at", "lossy", "rounds", "first"),
            (JsonText.parse(OutputLedger.encode(made(1L, "a").copy(lossyMode = "High Quality"))) as Map<*, *>).keys
        )
    }

    // -- What the runs' own records tell -----------------------------------------------------

    private fun record(batch: String, vararg records: Map<String, Any?>, tail: String = "") =
        File(folder.root, "diagnostics/$batch").apply { mkdirs() }.resolve("session.jsonl")
            .writeText(records.joinToString("") { JsonText.line(it) + "\n" } + tail)

    private fun job(from: Long, to: Long, at: Long, accepted: Boolean = true, mode: String = "Perceptually Lossless", copy: Boolean = false, durationMs: Long = 1_467_328L) =
        mapOf(
            "eventType" to "job", "timestampMs" to at, "w" to 1080, "h" to 1808, "durationMs" to durationMs, "sourceSize" to from,
            "outputSize" to to, "finalAccepted" to accepted, "wasStreamCopy" to copy, "effectiveMode" to mode
        )

    @Test
    fun aVideoCompressedThreeTimesOverIsToldAsThat() {
        // One video of the Dec 8 2026 capture, over the three runs that each took the last one's output.
        record("batch_1796663257709", job(960_098_492L, 727_805_419L, 1L))
        record("batch_1796715796971", mapOf("eventType" to "stage", "stage" to "job"), job(727_805_419L, 694_386_352L, 2L))
        record("batch_1796726294333", job(694_386_352L, 541_866_625L, dec8), tail = "{\"eventType\":\"job\",\"cut")
        val files = RunHistory.madeFiles(File(folder.root, "diagnostics"))
        assertEquals(listOf(727_805_419L, 694_386_352L, 541_866_625L), files.map { it.bytes })
        assertEquals(listOf(1, 2, 3), files.map { it.rounds })
        assertEquals(setOf(960_098_492L), files.map { it.firstBytes }.toSet())

        val note = OwnOutput.of(files.last(), TimeZone.getTimeZone("UTC")).note
        assertEquals("This app has compressed this video 3 times, last on Dec 8, 2026: 915.6 MiB became 516.8 MiB.", note)
    }

    @Test
    fun onlyEncodesThatWereKeptCount() {
        record(
            "batch_1",
            job(1_000L, 900L, 1L, accepted = false), job(1_000L, 0L, 1L), job(1_000L, 1_000L, 1L, copy = true),
            job(1_000L, 600L, 1L, mode = "High Quality")
        )
        val only = RunHistory.madeFiles(File(folder.root, "diagnostics")).single()
        assertEquals("High Quality", only.lossyMode)
        assertEquals("This app made this file in the lossy High Quality mode on Jan 1, 1970: 1000 B became 600 B.", OwnOutput.of(only, TimeZone.getTimeZone("UTC")).note)
        assertEquals(emptyList<MadeFile>(), RunHistory.madeFiles(File(folder.root, "nowhere")))
    }

    // -- Around it ---------------------------------------------------------------------------

    @Test
    fun anOutputIsRememberedBeforeAnythingIsDoneWithIt() {
        val model = Media3Host.inModule("src/main/java/compress/joshattic/us/BatchCompressorViewModel.kt").readText()
        val finalize = model.substringAfter("private suspend fun finalizeItem(").substringBefore("private suspend fun handleItemFailure(")
        val remembered = finalize.indexOf("rememberOutput(s, outputFile)")
        assertTrue("before the original may be opened for writing", remembered in 0 until finalize.indexOf("replaceOriginalSafely("))
        // The records are read before the sweep that may drop the oldest of them.
        val start = Media3Host.inModule("src/main/java/compress/joshattic/us/CompressorApplication.kt").readText()
        assertTrue(start.indexOf("outputLedger.open()") in 0 until start.indexOf("EvidenceStorage.sweep(this)"))
    }

    @Test
    fun theFingerprintOfAFileIsTheSameHoweverItIsReached() {
        val small = video("small.mp4", seed = 3, size = 1_000)
        assertEquals(SourceFingerprint.digest(1_000L, listOf(small.readBytes())), SourceFingerprint.of(small))
        val large = video("large.mp4", seed = 4, size = (4 shl 20) + 17)
        val bytes = large.readBytes()
        val chunks = SourceFingerprint.offsets(large.length()).map { bytes.copyOfRange(it.toInt(), it.toInt() + SourceFingerprint.CHUNK) }
        assertEquals(SourceFingerprint.digest(large.length(), chunks), SourceFingerprint.of(large))
        assertNull(SourceFingerprint.of(File(folder.root, "gone.mp4")))
        assertFalse(SourceFingerprint.of(small) == SourceFingerprint.of(large))
    }
}
