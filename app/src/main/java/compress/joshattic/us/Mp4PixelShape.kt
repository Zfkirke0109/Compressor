package compress.joshattic.us

import compress.joshattic.us.Mp4BoxReader.find
import compress.joshattic.us.Mp4BoxReader.handler
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * The pixel shape an MP4 declares for its one video track: read, and written into the file.
 *
 * Media3's muxer writes 1:1 for every video (Boxes.paspBox, 1.11.0). Correcting that rewrites a few
 * bytes in place: the `pasp` box of the sample entry, which is where players take the shape from,
 * and the display width in the track header, which some use instead and which would otherwise
 * contradict it. No box moves or changes size, and no sample is touched.
 */
object Mp4PixelShape {

    data class Reading(
        /** 1:1 when the file declares none, which is what a player then assumes. */
        val shape: PixelShape,
        /** The picture is stored lying on its side, and the track header turns it upright. */
        val quarterTurned: Boolean
    )

    /** Null when the file is not an MP4 with exactly one video track. Never throws for a malformed file. */
    fun read(channel: SeekableByteChannel): Reading? = runCatching { layout(channel)?.reading }.getOrNull()

    /**
     * Makes [file] declare the shape that draws it like [source], and returns what the file then
     * says. Null when it could not be written: the file has no single video track, or its sample
     * entry has no box to hold a shape. The verifier reads the finished file again either way.
     */
    fun restore(file: File, source: SourcePixels): PixelShape? = runCatching {
        RandomAccessFile(file, "rw").use { handle ->
            val layout = layout(handle.channel) ?: return null
            if (layout.shapeAt.isEmpty() || layout.shapeAt.any { it == null }) return null
            val shape = source.shapeIn(if (layout.reading.quarterTurned) 90 else 0)
            for (position in layout.shapeAt.filterNotNull()) {
                handle.seek(position)
                handle.writeInt(shape.h)
                handle.writeInt(shape.v)
            }
            // The track header's size is what the picture measures once drawn, in 1/65,536 pixels.
            val drawn = layout.codedWidth.toLong() * shape.h * 0x10000L / shape.v
            if (drawn in 1L..0xFFFFFFFFL) {
                handle.seek(layout.drawnWidthAt)
                handle.writeInt(drawn.toInt())
            }
            layout(handle.channel)?.reading?.shape
        }
    }.getOrNull()

    private class Layout(
        val reading: Reading,
        /** File position of each sample entry's `pasp` payload; null for an entry without one. */
        val shapeAt: List<Long?>,
        val codedWidth: Int,
        /** File position of the track header's width. */
        val drawnWidthAt: Long
    )

    private fun layout(channel: SeekableByteChannel): Layout? {
        val moov = Mp4BoxReader.moov(channel) ?: return null
        val data = ByteBuffer.wrap(moov.payload)
        val video = Mp4BoxReader.boxes(data, 0, moov.payload.size)
            .filter { it.kind == Mp4BoxReader.TRAK && data.handler(it) == Mp4BoxReader.VIDE }.singleOrNull() ?: return null
        val header = data.find(video, TKHD) ?: return null
        val matrix = header.start + if (data.get(header.start).toInt() == 1) 52 else 40
        val descriptions = data.find(video, Mp4BoxReader.MDIA, Mp4BoxReader.MINF, Mp4BoxReader.STBL, STSD) ?: return null
        val entries = Mp4BoxReader.boxes(data, descriptions.start + 8, descriptions.end)
        if (entries.isEmpty()) return null
        val boxes = entries.map { data.find(PASP, it.start + VISUAL_ENTRY_BYTES, it.end) }
        val shapes = boxes.map { box -> box?.let { PixelShape.of(data.getInt(it.start), data.getInt(it.start + 4)) } ?: PixelShape.SQUARE }
        return Layout(
            // A file whose entries disagree has no one shape; it is read as undeclared by its first.
            Reading(shapes.first(), quarterTurned = data.getInt(matrix) == 0 && data.getInt(matrix + 16) == 0),
            boxes.map { box -> box?.let { moov.position + it.start } },
            codedWidth = data.getShort(entries.first().start + 24).toInt() and 0xFFFF,
            drawnWidthAt = moov.position + matrix + 36
        )
    }

    /** Fixed fields of a video sample entry, before the boxes it contains. */
    private const val VISUAL_ENTRY_BYTES = 78
    private val TKHD = Mp4BoxReader.fourCc("tkhd")
    private val STSD = Mp4BoxReader.fourCc("stsd")
    private val PASP = Mp4BoxReader.fourCc("pasp")
}
