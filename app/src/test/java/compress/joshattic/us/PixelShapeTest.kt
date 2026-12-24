package compress.joshattic.us

import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import compress.joshattic.us.Mp4Boxes.one
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * Non-square pixels, from the source through the encode and into the finished file.
 *
 * December 8 capture: job_c6accb72d1f7 (1440x720) and job_039effee311c (960x544) could not be
 * scored at any bitrate because every probe came back at another size, "1440x720 vs 1440x810" and
 * "960x544 vs 968x544". Media3 redraws a picture with non-square pixels on square ones.
 */
class PixelShapeTest {

    // ---- the fraction behind Media3's float ----

    @Test
    fun theFractionIsRecoveredFromMedia3sFloat() {
        // The two shapes the capture's sizes imply, then the ones the H.264 standard names.
        val shapes = listOf(
            8 to 9, 136 to 135, 1 to 1, 12 to 11, 10 to 11, 16 to 11, 40 to 33, 24 to 11, 20 to 11, 32 to 11,
            80 to 33, 18 to 11, 15 to 11, 64 to 33, 160 to 99, 4 to 3, 3 to 2, 2 to 1, 1 to 2, 1216 to 1215
        )
        for ((h, v) in shapes) {
            assertEquals("$h:$v", PixelShape.of(h, v), PixelShape.ofRatio(h.toFloat() / v))
        }
    }

    @Test
    fun anyFractionComesBackAsOneThatDrawsTheSamePicture() {
        val random = Random(20261208)
        repeat(5_000) {
            val h = random.nextInt(1, 5_000)
            val v = random.nextInt(1, 5_000)
            val ratio = h.toFloat() / v
            val shape = checkNotNull(PixelShape.ofRatio(ratio)) { "$h:$v" }
            assertEquals("$h:$v came back as $shape", ratio, shape.h.toFloat() / shape.v, 0f)
        }
    }

    @Test
    fun aNeighbouringFractionIsTheSameShapeAndAnotherShapeIsNot() {
        // Shapes a hair off square are common in downloads that were resized once.
        for ((h, v) in listOf(20_480 to 20_479, 65_536 to 65_535, 6_400 to 6_399, 1_215 to 1_216, 3_999 to 4_000)) {
            val declared = PixelShape.of(h, v)!!
            val fromMedia3 = PixelShape.ofRatio(h.toFloat() / v)!!
            assertTrue("$declared as $fromMedia3", declared.drawsLike(fromMedia3) && fromMedia3.drawsLike(declared))
            assertFalse("$declared", declared.drawsLike(PixelShape.SQUARE))
        }
        assertEquals("20461:20460", PixelShape.ofRatio(20_480f / 20_479f).toString())
        assertTrue(verdict(PixelShape.of(20_480, 20_479), PixelShape.of(20_461, 20_460)).verified)
        assertFalse(PixelShape.of(8, 9)!!.drawsLike(PixelShape.of(9, 8)!!))
        assertFalse(PixelShape.of(136, 135)!!.drawsLike(PixelShape.of(135, 134)!!))
    }

    @Test
    fun whatIsNoShapeIsRefused() {
        for (ratio in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) assertNull("$ratio", PixelShape.ofRatio(ratio))
        assertNull(PixelShape.of(0, 1))
        assertNull(PixelShape.of(1, 0))
        assertNull(PixelShape.of(-8, 9))
        // Media3's muxer writes square as 65536:65536.
        assertEquals(PixelShape.SQUARE, PixelShape.of(1 shl 16, 1 shl 16))
        assertTrue(PixelShape.of(1080, 1080)!!.isSquare)
    }

    @Test
    fun aPictureStoredOnItsSideTurnsThePixelWithIt() {
        val shape = PixelShape.of(8, 9)!!
        // Media3 stores an upright video lying down with a quarter turn.
        assertEquals("9:8", SourcePixels(shape, 0).shapeIn(90).toString())
        assertEquals("9:8", SourcePixels(shape, 0).shapeIn(270).toString())
        assertEquals("9:8", SourcePixels(shape, 90).shapeIn(0).toString())
        // Same axes: nothing to turn.
        assertEquals("8:9", SourcePixels(shape, 90).shapeIn(90).toString())
        assertEquals("8:9", SourcePixels(shape, 90).shapeIn(270).toString())
        assertEquals("8:9", SourcePixels(shape, 0).shapeIn(180).toString())
    }

    // ---- what Media3 is handed ----

    /** Collects the formats an extractor's output receives. */
    private class Tracks : ExtractorOutput {
        val formats = ArrayList<Format>()
        private val sink = Proxy.newProxyInstance(TrackOutput::class.java.classLoader, arrayOf(TrackOutput::class.java)) { _, method, args ->
            if (method.name == "format") formats += args[0] as Format
            null
        } as TrackOutput
        override fun track(id: Int, type: Int): TrackOutput = sink
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
    }

    @Test
    fun media3IsHandedTheSourcesOwnGridAndTheShapeIsKept() {
        val tracks = Tracks()
        val seen = ArrayList<SourcePixels>()
        val grid = OwnPixelGrid(tracks) { seen += it }
        val video = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1440).setHeight(720)
        grid.track(0, C.TRACK_TYPE_VIDEO).format(video.setPixelWidthHeightRatio(8f / 9f).setRotationDegrees(90).build())
        assertEquals(1f, tracks.formats.single().pixelWidthHeightRatio, 0f)
        assertEquals("1440x720", tracks.formats.single().run { "${width}x$height" })
        assertEquals(listOf(SourcePixels(PixelShape.of(8, 9)!!, 90)), seen)

        // Square pixels and every other kind of track: the very format the extractor made.
        val square = video.setPixelWidthHeightRatio(1f).build()
        grid.track(0, C.TRACK_TYPE_VIDEO).format(square)
        assertSame(square, tracks.formats[1])
        assertTrue(seen[1].shape.isSquare)
        val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
        grid.track(1, C.TRACK_TYPE_AUDIO).format(audio)
        assertSame(audio, tracks.formats[2])
        assertEquals(2, seen.size)
    }

    // ---- the finished file ----

    /** 640x360, stored with a quarter turn: a player shows it upright. */
    private fun turned(): ByteArray = Media3Host.inModule("src/androidTest/assets/edit_whole_168.mp4").readBytes()

    /** The same file with the turn taken out of its track header. */
    private fun straight(): ByteArray = turned().also { file ->
        val matrix = videoHeader(file) + 40
        ByteBuffer.wrap(file).putInt(matrix, 0x10000).putInt(matrix + 4, 0).putInt(matrix + 12, 0).putInt(matrix + 16, 0x10000)
    }

    /** [source]'s tracks as Media3's own muxer writes them. */
    private fun written(source: ByteArray, block: (File) -> Unit) {
        val output = File.createTempFile("pixelshape", ".mp4")
        try {
            Media3Host.transmux(source, output)
            block(output)
        } finally {
            output.delete()
        }
    }

    private fun read(file: File) = FileInputStream(file).channel.use(Mp4PixelShape::read)

    /** Position of the video track's header, whose matrix starts at 40 in version 0. */
    private fun videoHeader(file: ByteArray): Int =
        Mp4Boxes.track(file, "vide").let { Mp4Boxes.boxes(file, it.start, it.end).one("tkhd").start }

    @Test
    fun media3sMuxerCallsEveryPixelSquareAndTheShapeIsWrittenOverThat() = written(straight()) { file ->
        val before = file.readBytes()
        assertEquals(Mp4PixelShape.Reading(PixelShape.SQUARE, quarterTurned = false), read(file))
        val video = Media3Host.describe(before).getValue("video")
        assertEquals(1f, video.pixelRatio, 0f)

        assertEquals(PixelShape.of(8, 9), Mp4PixelShape.restore(file, SourcePixels(PixelShape.of(8, 9)!!, 0)))

        assertEquals(PixelShape.of(8, 9), read(file)!!.shape)
        val after = file.readBytes()
        // In place: the same length, and only the shape's eight bytes and the drawn width differ.
        assertEquals(before.size, after.size)
        val changed = before.indices.filter { before[it] != after[it] }
        assertTrue("changed ${changed.size} bytes", changed.size in 1..12)
        // Media3's own reader takes the shape from the file, and every sample is the one it was.
        val drawn = Media3Host.describe(after)
        assertEquals(8f / 9f, drawn.getValue("video").pixelRatio, 0f)
        assertEquals(video.size, drawn.getValue("video").size)
        assertEquals(video.payloadDigests, drawn.getValue("video").payloadDigests)
        assertTrue(video.timesUs.contentEquals(drawn.getValue("video").timesUs))
        assertEquals(Media3Host.describe(before).getValue("audio").payloadDigests, drawn.getValue("audio").payloadDigests)
        // The header's drawn width agrees with it, in 1/65,536 pixels; the height is as it was.
        val (width, height) = video.size.split("x").map(String::toLong)
        val header = videoHeader(after)
        assertEquals(width * 8 * 0x10000 / 9, ByteBuffer.wrap(after).getInt(header + 76).toLong() and 0xFFFFFFFFL)
        assertEquals(height * 0x10000, ByteBuffer.wrap(after).getInt(header + 80).toLong() and 0xFFFFFFFFL)
    }

    @Test
    fun anUprightVideoMedia3StoredOnItsSideGetsTheTurnedShape() = written(turned()) { file ->
        assertTrue(read(file)!!.quarterTurned)
        // The source stood upright with 8:9 pixels; the file holds it lying down.
        assertEquals("9:8", Mp4PixelShape.restore(file, SourcePixels(PixelShape.of(8, 9)!!, 0)).toString())
        // A source that was itself stored lying down keeps its own.
        assertEquals("8:9", Mp4PixelShape.restore(file, SourcePixels(PixelShape.of(8, 9)!!, 90)).toString())
    }

    @Test
    fun aFileWithNowhereToWriteTheShapeIsLeftAlone() = written(straight()) { file ->
        val bytes = file.readBytes()
        val at = String(bytes, Charsets.ISO_8859_1).indexOf("pasp")
        assertTrue(at > 0)
        "free".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, at)
        file.writeBytes(bytes)
        // It says nothing, which a player takes as square; and the caller learns nothing was written.
        assertEquals(PixelShape.SQUARE, read(file)!!.shape)
        assertNull(Mp4PixelShape.restore(file, SourcePixels(PixelShape.of(8, 9)!!, 0)))
        assertTrue(bytes.contentEquals(file.readBytes()))
    }

    @Test
    fun whatIsNoMp4IsNotRead() {
        val file = File.createTempFile("pixelshape", ".mp4")
        try {
            for (bytes in listOf(ByteArray(0), ByteArray(4_096) { 7 }, "moov".toByteArray())) {
                file.writeBytes(bytes)
                assertNull(read(file))
                assertNull(Mp4PixelShape.restore(file, SourcePixels(PixelShape.SQUARE, 0)))
                assertTrue(bytes.contentEquals(file.readBytes()))
            }
        } finally {
            file.delete()
        }
    }

    // ---- the verdict ----

    private fun verdict(
        source: PixelShape?, output: PixelShape?, mode: BatchQualityMode = BatchQualityMode.PERCEPTUAL_LOSSLESS,
        outputTurn: Int = 0, width: Int = 1440, height: Int = 720
    ): OutputVerificationReport {
        val info = VideoSourceInfo(
            width = width, height = height, frameRate = 30f, durationMs = 60_000, totalBitrate = 20_000_000, audioBitrate = 0,
            videoMime = MimeTypes.VIDEO_H264, audioMime = null, colorTransfer = null, colorStandard = null
        )
        val tracks = OutputVerifier.TrackProbe(
            videoCodec = MimeTypes.VIDEO_H264, audioCodec = null, videoBitrate = 20_000_000, audioBitrate = 0,
            colorTransfer = MediaFormat.COLOR_TRANSFER_SDR_VIDEO, colorStandard = MediaFormat.COLOR_STANDARD_BT709,
            colorRange = MediaFormat.COLOR_RANGE_LIMITED, audioChannelCount = null, audioSampleRate = null, videoFrameRate = 30f
        )
        return OutputVerifier.verify(
            OutputVerifier.VerificationInput(
                mode = mode, source = info,
                outputFileProbe = OutputVerifier.FileProbe(width, height, 30f, 60_000, outputTurn),
                sourceTrackProbe = tracks.copy(pixelShape = source),
                outputTrackProbe = tracks.copy(videoCodec = MimeTypes.VIDEO_H265, videoBitrate = 18_000_000, pixelShape = output),
                sourceMetadata = VideoMetadataSnapshot(), outputMetadata = VideoMetadataSnapshot(),
                sourceSize = 150_000_000, outputSize = 135_000_000, privacyMode = MetadataPrivacyMode.PRESERVE_ALL,
                videoTimeline = MediaTimelineEvidence.compare(longArrayOf(0L, 33_333L), longArrayOf(0L, 33_333L))
            )
        )
    }

    @Test
    fun aCopyDrawnInOtherProportionsNeverPassesInAnyMode() {
        val eightNine = PixelShape.of(8, 9)
        for (mode in listOf(BatchQualityMode.PERCEPTUAL_LOSSLESS, BatchQualityMode.HIGH_QUALITY, BatchQualityMode.STORAGE_SAVER)) {
            val lost = verdict(eightNine, PixelShape.SQUARE, mode)
            assertFalse(mode.name, lost.verified)
            assertFalse(mode.name, lost.replacementSafe)
            assertEquals(mode.name, listOf("pixelShapeMatches"), lost.failedChecks)
            assertTrue(lost.replacementBlockReason, "1:1 instead of 8:9" in lost.replacementBlockReason.orEmpty())
            assertEquals("1440x720 -> 1440x720 (pixel shape 8:9 -> 1:1) warn", lost.video)

            val kept = verdict(eightNine, eightNine, mode)
            assertTrue("${mode.name}: ${kept.failedChecks}", kept.verified)
            assertEquals("1440x720 -> 1440x720 (pixel shape 8:9 -> 8:9) ok", kept.video)
        }
        assertFalse(verdict(eightNine, null, BatchQualityMode.PERCEPTUAL_LOSSLESS).verified)
    }

    @Test
    fun anOrdinaryVideoReadsAsItAlwaysDid() {
        // Neither side declares a shape, or Media3's muxer declared square: the same thing.
        for (output in listOf(null, PixelShape.SQUARE)) {
            val report = verdict(null, output)
            assertTrue(report.failedChecks.toString(), report.verified)
            assertEquals("1440x720 -> 1440x720 ok", report.video)
        }
    }

    @Test
    fun theShapeIsJudgedWithTheTurnTheFileCarries() {
        // An upright 720x1440 source with 8:9 pixels, stored by Media3 as 1440x720 with a quarter turn.
        assertTrue(verdict(PixelShape.of(8, 9), PixelShape.of(9, 8), outputTurn = 90, width = 720, height = 1440).verified)
        assertEquals(
            listOf("pixelShapeMatches"),
            verdict(PixelShape.of(8, 9), PixelShape.of(8, 9), outputTurn = 90, width = 720, height = 1440).failedChecks
        )
    }
}
