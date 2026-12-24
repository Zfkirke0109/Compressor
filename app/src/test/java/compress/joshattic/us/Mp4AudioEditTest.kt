package compress.joshattic.us

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import compress.joshattic.us.Mp4Boxes.one
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * The edit on a sound track that is copied: what Media3 makes of one whose length was rounded up,
 * and how the finished file is made to end where its source does.
 *
 * December 8 capture: job_e7daba2b75d1 and job_5c4afca4e829 were encoded a third smaller five times
 * between them and thrown away each time, for a copy that had lost its first two sound packets and
 * its encoder delay. Four short clips read an end padding other than their source's.
 *
 * Media3's own parser and muxer run here (Media3Host). The platform's extractor, whose word the
 * verifier goes by, runs only on a phone: [platformReads] is its arithmetic.
 */
class Mp4AudioEditTest {

    private fun asset(name: String): ByteArray = Media3Host.inModule("src/androidTest/assets/$name").readBytes()
    private val whole by lazy { asset("edit_whole_168.mp4") }
    private val tail by lazy { asset("edit_tail_168.mp4") }

    private fun <T> onDisk(bytes: ByteArray, use: (File) -> T): T {
        val file = File.createTempFile("sound", ".mp4")
        try {
            file.writeBytes(bytes)
            return use(file)
        } finally {
            file.delete()
        }
    }

    private fun shownFor(bytes: ByteArray): Mp4AudioEdit.Shown? =
        onDisk(bytes) { file -> FileInputStream(file).channel.use(Mp4AudioEdit::forMedia3) }

    /** The file as Media3 reads it through the export's data source. */
    private fun ByteArray.with(shown: Mp4AudioEdit.Shown): ByteArray = copyOf().also { shown.over(it, 0, it.size, 0) }

    private fun transmux(bytes: ByteArray): ByteArray = onDisk(ByteArray(0)) { file ->
        Media3Host.transmux(bytes, file)
        file.readBytes()
    }

    private fun sound(bytes: ByteArray) = Media3Host.describe(bytes).getValue("audio")

    private fun elst(file: ByteArray, handler: String): Mp4Boxes.Box {
        val trak = Mp4Boxes.track(file, handler)
        val edts = Mp4Boxes.boxes(file, trak.start, trak.end).one("edts")
        return Mp4Boxes.boxes(file, edts.start, edts.end).one("elst")
    }

    /** [file] with the one entry of its sound's edit list saying something else. */
    private fun withSoundEdit(file: ByteArray, start: Long, length: Long): ByteArray = file.copyOf().also { copy ->
        val list = elst(copy, "soun")
        val data = ByteBuffer.wrap(copy)
        if (copy[list.start].toInt() == 1) {
            data.putLong(list.start + 8, length).putLong(list.start + 16, start)
        } else {
            data.putInt(list.start + 8, length.toInt()).putInt(list.start + 12, start.toInt())
        }
    }

    private fun movieHeader(file: ByteArray) = Mp4Boxes.moov(file).let { Mp4Boxes.boxes(file, it.start, it.end).one("mvhd") }

    private fun soundHeader(file: ByteArray): Mp4Boxes.Box {
        val trak = Mp4Boxes.track(file, "soun")
        val mdia = Mp4Boxes.boxes(file, trak.start, trak.end).one("mdia")
        return Mp4Boxes.boxes(file, mdia.start, mdia.end).one("mdhd")
    }

    /**
     * The encoder delay and padding the platform's extractor reports for the sound of [file]: the
     * integer arithmetic of AOSP's MPEG4Extractor (getTrackMetaData), for one edit or none.
     */
    private fun platformReads(file: ByteArray, sampleRate: Long = 48_000): Pair<Int, Int>? {
        val (segment, mediaTime) = Mp4Boxes.edits(file, Mp4Boxes.track(file, "soun"))?.single() ?: return null
        val movieScale = Mp4Boxes.timescale(file, movieHeader(file))
        val header = soundHeader(file)
        val scale = Mp4Boxes.timescale(file, header)
        val durationUs = Mp4Boxes.duration(file, header) * 1_000_000 / scale
        val delay = if (mediaTime > 0) (mediaTime * sampleRate + scale / 2) / scale else 0
        val past = durationUs * movieScale - (segment * 1_000_000 + mediaTime * movieScale * 1_000_000 / scale)
        val padding = if (past > 0) (past * sampleRate + movieScale / 2 * 1_000_000) / (movieScale * 1_000_000) else 0
        return delay.toInt() to padding.toInt()
    }

    private fun appCompares(source: ByteArray, sourceTable: Media3Host.Track, copy: ByteArray): AudioTrackIdentity.Outcome {
        fun config(file: ByteArray, track: Media3Host.Track) = platformReads(file).let { read ->
            fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
            AudioTrackIdentity.Config(track.mime, 2, 48_000, read?.first, read?.second, List(3) { track.codecData.map(::hex).getOrNull(it) })
        }
        // The platform lists every packet of the table, timed from where the edit starts.
        fun packets(file: ByteArray, track: Media3Host.Track): Iterator<AudioPacketEvidence.Packet> {
            val shift = (platformReads(file)?.first ?: 0) * 1_000_000L / 48_000
            return track.payloadDigests.indices.map { AudioPacketEvidence.Packet(track.payloadDigests[it].toByteArray(), track.timesUs[it] - shift, 1) }.iterator()
        }
        val written = sound(copy)
        return AudioTrackIdentity.compareTimed(
            packets(source, sourceTable), packets(copy, written), config(source, sourceTable), config(copy, written), 0, 0
        )
    }

    // The sound of edit_whole_168: 376 packets, 385,024 samples at 48 kHz, the movie on a clock of
    // 1/1,000,000 s. With the capture's encoder delay of 2,048 it lasts 7,978.67 ms. A muxer that
    // rounds up to a whole millisecond writes 7,979 ms, which is 16 samples past the last packet.
    private val roundedUp by lazy { withSoundEdit(whole, 2048, 7_979_000) }

    // ---- What Media3 reads -----------------------------------------------------------------------

    @Test
    fun aLengthRoundedUpToTheMillisecondCostsMedia3TheFirstPacketsAndTheDelay() {
        val table = sound(whole)
        val read = sound(roundedUp)
        assertEquals(376, table.payloadDigests.size)
        assertEquals("Media3 ${Media3Host.version}", 374, read.payloadDigests.size)
        assertEquals(table.payloadDigests.drop(2), read.payloadDigests)
        assertEquals(0, read.encoderDelay)
        assertEquals(0L, read.timesUs.first())
        // The platform reads the same source with all its packets, this delay and no padding, which
        // is what the capture recorded for both large files.
        assertEquals(2048 to 0, platformReads(roundedUp))
        // So the copy is refused, with the capture's reason.
        val copy = transmux(roundedUp)
        assertNull(platformReads(copy))
        val outcome = appCompares(roundedUp, table, copy)
        assertEquals(AudioTrackIdentity.Result.DIFFERENT, outcome.result)
        assertEquals("decoder configuration differs", outcome.failureReason)
        assertEquals(376 to 374, outcome.evidence!!.sourcePackets to outcome.evidence!!.outputPackets)
    }

    @Test
    fun shownALengthThatEndsWithinTheTrackMedia3KeepsEveryPacketAndTheCopyIsIdentical() {
        val shown = checkNotNull(shownFor(roundedUp))
        val view = roundedUp.with(shown)
        // Four bytes of the edit list, and nothing else.
        val changed = roundedUp.indices.filter { view[it] != roundedUp[it] }
        assertEquals(elst(roundedUp, "soun").start + 8L, shown.position)
        assertEquals(4, shown.bytes.size)
        assertTrue(changed.isNotEmpty() && changed.all { it - shown.position in 0..3 })
        assertEquals(listOf(7_978_666L to 2048L), Mp4Boxes.edits(view, Mp4Boxes.track(view, "soun")))

        val table = sound(whole)
        val read = sound(view)
        assertEquals(table.payloadDigests, read.payloadDigests)
        assertEquals(2048, read.encoderDelay)

        // Through Media3's muxer, and then given the end of the source.
        onDisk(transmux(view)) { copy ->
            assertEquals(2048, platformReads(copy.readBytes())!!.first)
            assertTrue(Mp4AudioEdit.endBefore(copy, 0, 48_000))
            val finished = copy.readBytes()
            assertEquals(2048 to 0, platformReads(finished))
            val outcome = appCompares(roundedUp, table, finished)
            assertEquals(outcome.failureReason, AudioTrackIdentity.Result.IDENTICAL, outcome.result)
            assertEquals(376, outcome.packets)
        }
    }

    @Test
    fun nothingIsShownWhereMedia3ReadsTheWholeTrackOrTheEditReallyTrims() {
        for (file in listOf(whole, tail, withSoundEdit(whole, 2048, 7_978_666), withSoundEdit(whole, 0, 8_021_333))) assertNull(shownFor(file))
        // Two samples late is what Media3 allows, and three are not.
        assertNull(shownFor(withSoundEdit(whole, 1024, 8_000_050)))
        assertNotNull(shownFor(withSoundEdit(whole, 1024, 8_000_063)))
        // Starts after the fourth packet, or ends before the last four: the maker cut the sound there.
        assertNull(shownFor(withSoundEdit(whole, 4096, 9_000_000)))
        assertNull(shownFor(withSoundEdit(whole, 1024, 7_000_000)))
        // An edit without a length stands for the rest of the track. Media3 has its own rule for it.
        assertNull(shownFor(withSoundEdit(whole, 1024, 0)))
        // No edit, no sound, no movie.
        assertNull(shownFor(Mp4Boxes.withoutEditList(whole, "soun")))
        assertNull(shownFor(ByteArray(0)))
        assertNull(shownFor(ByteArray(64) { 7 }))
        assertNull(shownFor(whole.copyOf(4_000)))
    }

    @Test
    fun theRuleIsMedia3sOwnForAnyEdit() {
        val random = Random(20261208)
        var cut = 0
        repeat(400) {
            val (file, samples, packets) = if (random.nextBoolean()) Triple(whole, 385_024L, 376) else Triple(tail, 336_496L, 329)
            val start = random.nextLong(0, 5_000)
            // Around the end of the track, where the rule turns, and now and then anywhere.
            val end = if (random.nextInt(8) == 0) random.nextLong(start + 1, samples * 2) else samples + random.nextLong(-5_000, 200)
            val edited = withSoundEdit(file, start, (end - start) * 1_000_000 / 48_000)
            val asIs = sound(edited)
            val shown = shownFor(edited)
            val what = "start $start, end $end of $samples"
            if (shown == null) {
                val trims = start >= 4_096 || end <= samples - 3 * 1_024
                assertTrue("$what: ${asIs.payloadDigests.size} packets, delay ${asIs.encoderDelay}", trims ||
                    asIs.payloadDigests.size == packets && asIs.encoderDelay.toLong() == start)
            } else {
                cut++
                assertTrue("$what: nothing was lost", asIs.payloadDigests.size < packets || asIs.encoderDelay.toLong() != start)
                val read = sound(edited.with(shown))
                assertEquals(what, packets, read.payloadDigests.size)
                assertEquals(what, start, read.encoderDelay.toLong())
            }
        }
        assertTrue("$cut of 400 edits needed another length", cut in 5..100)
    }

    // ---- What the export reads -------------------------------------------------------------------

    @Test
    fun theShownBytesLandWhereTheyBelongHoweverTheFileIsRead() {
        val shown = Mp4AudioEdit.Shown(100, byteArrayOf(1, 2, 3, 4))
        val file = ByteArray(256) { 0x55 }
        val expected = file.copyOf().also { byteArrayOf(1, 2, 3, 4).copyInto(it, 100) }
        for (step in 1..130) {
            val read = ByteArray(256)
            for (at in 0 until 256 step step) {
                val count = minOf(step, 256 - at)
                // Into a buffer that is filled from somewhere else than its start.
                val buffer = ByteArray(count + 7)
                file.copyInto(buffer, 7, at, at + count)
                shown.over(buffer, 7, count, at.toLong())
                buffer.copyInto(read, at, 7, 7 + count)
                assertTrue(buffer.take(7).all { it == 0.toByte() })
            }
            assertArrayEquals("in steps of $step", expected, read)
        }
    }

    @Test
    fun theExportsDataSourceReadsTheShownBytesAndTheFileIsNotTouched() {
        class Bytes(private val file: ByteArray) : DataSource {
            private var at = 0
            override fun open(dataSpec: DataSpec): Long { at = dataSpec.position.toInt(); return (file.size - at).toLong() }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (at == file.size) return -1
                val count = minOf(length, file.size - at)
                file.copyInto(buffer, offset, at, at + count)
                at += count
                return count
            }
            override fun getUri(): Uri? = null
            override fun close() = Unit
            override fun addTransferListener(transferListener: TransferListener) = Unit
        }
        fun ExportInputProbe.readFrom(position: Int, step: Int): ByteArray {
            val source = createDataSource()
            source.open(DataSpec.Builder().setUri(TestUris.placeholder).setPosition(position.toLong()).build())
            val all = ArrayList<Byte>()
            val buffer = ByteArray(step)
            while (true) {
                val n = source.read(buffer, 0, step)
                if (n < 0) break
                for (i in 0 until n) all += buffer[i]
            }
            source.close()
            return all.toByteArray()
        }
        val file = ByteArray(5_000) { (it % 97).toByte() }
        val before = file.copyOf()
        val shown = Mp4AudioEdit.Shown(1_022, byteArrayOf(-1, -2, -3, -4))
        val expected = file.copyOf().also { shown.over(it, 0, it.size, 0) }
        val probe = ExportInputProbe({ Bytes(file) }, shown)
        // From the start, from behind the edit, from the middle of it, and again on a new source.
        for ((position, step) in listOf(0 to 1_024, 0 to 1, 2_000 to 512, 1_024 to 3, 1_023 to 1_024)) {
            assertArrayEquals("from $position in steps of $step", expected.copyOfRange(position, 5_000), probe.readFrom(position, step))
        }
        assertArrayEquals(before, file)
        assertArrayEquals(file, ExportInputProbe({ Bytes(file) }).readFrom(0, 1_000))
        assertEquals(5L, probe.report().opens.toLong())
    }

    // ---- The end of the finished file ------------------------------------------------------------

    @Test
    fun anyEndPaddingIsWrittenToTheSample() {
        for ((name, source, packets) in listOf(Triple("whole", whole, 376), Triple("tail", tail, 329))) {
            val copy = transmux(source)
            val before = Media3Host.describe(copy)
            // 2 is what the capture's copies read for a source without any, 485 what a source had.
            for (padding in listOf(0, 1, 2, 3, 47, 48, 485, 1_023, 2_048)) onDisk(copy) { file ->
                assertTrue(Mp4AudioEdit.endBefore(file, padding, 48_000))
                val finished = file.readBytes()
                assertEquals("$name $padding", 1024 to padding, platformReads(finished))
                val after = Media3Host.describe(finished)
                val heard = after.getValue("audio")
                assertEquals("$name $padding", 1024 to padding, heard.encoderDelay to heard.encoderPadding)
                assertEquals("$name $padding", packets, heard.payloadDigests.size)
                assertEquals(before.getValue("audio").payloadDigests, heard.payloadDigests)
                assertArrayEquals(before.getValue("audio").timesUs, heard.timesUs)
                assertArrayEquals(before.getValue("video").timesUs, after.getValue("video").timesUs)
                assertEquals(copy.size, finished.size)
                assertEquals(before.getValue("video").payloadDigests, after.getValue("video").payloadDigests)
            }
        }
    }

    @Test
    fun everyLengthOnTheMoviesClockStaysWhereItWas() {
        // The fixture itself has what a finished file may have beside the sound: a picture that
        // starts after an empty edit, on a movie clock of another speed.
        onDisk(whole) { file ->
            assertTrue(Mp4AudioEdit.endBefore(file, 0, 48_000))
            val finished = file.readBytes()
            fun seconds(bytes: ByteArray): List<Double> {
                val moov = Mp4Boxes.moov(bytes)
                val scale = Mp4Boxes.timescale(bytes, movieHeader(bytes)).toDouble()
                val data = ByteBuffer.wrap(bytes)
                val tracks = Mp4Boxes.boxes(bytes, moov.start, moov.end).filter { it.kind == "trak" }
                return (listOf(Mp4Boxes.duration(bytes, movieHeader(bytes))) +
                    tracks.map { data.getInt(Mp4Boxes.boxes(bytes, it.start, it.end).one("tkhd").start + 20).toLong() } +
                    tracks.flatMap { trak -> Mp4Boxes.edits(bytes, trak).orEmpty().map { it.first } }).map { it / scale }
            }
            assertEquals(48_000L, Mp4Boxes.timescale(finished, movieHeader(finished)))
            val was = seconds(whole)
            val now = seconds(finished)
            assertEquals(6, was.size)
            was.zip(now).forEachIndexed { i, (a, b) -> assertEquals("length $i", a, b, 0.5 / 48_000 + 1e-9) }
            // The picture's first frame is timed by such an edit: within half of 1/48,000 s.
            val first = checkNotNull(Mp4EditTimeline.fromMoov(Mp4Boxes.moovPayload(finished))).presentedFirstUs!!
            assertEquals(97_488.0, first.toDouble(), 11.0)
        }
    }

    @Test
    fun aFileThatCannotHoldItIsLeftAsItIs() {
        fun refused(bytes: ByteArray, padding: Int = 0, rate: Int = 48_000) = onDisk(bytes) { file ->
            assertFalse(Mp4AudioEdit.endBefore(file, padding, rate))
            assertArrayEquals(bytes, file.readBytes())
        }
        // No edit to write it into, a sound on another clock, a padding longer than the sound.
        refused(Mp4Boxes.withoutEditList(whole, "soun"))
        refused(whole, rate = 44_100)
        refused(whole, padding = 385_024 - 1_024)
        refused(whole, padding = -1)
        // An empty edit is no start to count from.
        refused(withSoundEdit(whole, -1, 1_000))
        // A length that would not fit its field on the finer clock.
        val slow = whole.copyOf().also { ByteBuffer.wrap(it).putInt(movieHeader(it).start + 12, 10) }
        refused(slow)
        // An edit list that claims more entries than its box holds.
        val long = whole.copyOf().also { ByteBuffer.wrap(it).putInt(elst(it, "soun").start + 4, Int.MAX_VALUE) }
        refused(long)
        assertNull(shownFor(long))
        refused(ByteArray(0))
        refused(whole.copyOf(4_000))
    }

    @Test
    fun theSourcesPaddingIsWrittenOnlyIntoACopyThatIsOtherwiseConfiguredLikeIt() {
        val asc = byteArrayOf(0x11, 0x90.toByte(), 0x56, 0xe5.toByte(), 0x00)
        fun config(delay: Int?, padding: Int?, rate: Int = 48_000, csd: ByteArray? = asc) =
            AudioTrackIdentity.Config("audio/mp4a-latm", 2, rate, delay, padding, listOf(csd, null, null))
        val toWrite = AudioEndPadding::toWrite
        // The capture's four short clips.
        assertEquals(0, toWrite(config(1024, 0), config(1024, 2)))
        assertEquals(485, toWrite(config(1024, 485), config(1024, 0)))
        // An absent value is none.
        assertEquals(0, toWrite(config(1024, null), config(1024, 2)))
        assertNull(toWrite(config(1024, 0), config(1024, null)))
        assertNull(toWrite(config(1024, 0), config(1024, 0)))
        // Not this sound: another start, rate or codec setup, or a setup that cannot be read.
        assertNull(toWrite(config(2048, 0), config(null, null)))
        assertNull(toWrite(config(2048, 0), config(1024, 2)))
        assertNull(toWrite(config(1024, 0), config(1024, 2, rate = 44_100)))
        assertNull(toWrite(config(1024, 0), config(1024, 2, csd = byteArrayOf(0x12, 0x10))))
        assertNull(toWrite(config(1024, 0, csd = null), config(1024, 2, csd = null)))
    }
}
