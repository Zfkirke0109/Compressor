package compress.joshattic.us

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * The box walking the app's own MP4 readers share: [Mp4EditTimeline] and [Mp4PixelShape]. Pure
 * (java.nio only), and nothing here interprets a box.
 */
internal object Mp4BoxReader {

    /** A box's type, and where its payload starts and ends in the buffer it was read from. */
    class Box(val kind: Int, val start: Int, val end: Int)

    /** The movie box's payload, and where in the file it starts. */
    class Moov(val payload: ByteArray, val position: Long)

    /**
     * The moov box, found by walking top-level box headers (mdat is skipped, never read). Null when
     * there is none, it is larger than [maxBytes], or a header is malformed.
     */
    fun moov(channel: SeekableByteChannel, maxBytes: Long = 64L shl 20): Moov? {
        var position = 0L
        val header = ByteBuffer.allocate(16)
        val total = channel.size()
        while (position + 8 <= total) {
            header.clear().limit(8)
            channel.position(position)
            if (!fill(channel, header)) return null
            header.flip()
            var size = header.int.toLong() and 0xFFFFFFFFL
            val kind = header.int
            var headerBytes = 8L
            if (size == 1L) {
                header.clear().limit(8)
                if (!fill(channel, header)) return null
                header.flip()
                size = header.long
                headerBytes = 16L
            } else if (size == 0L) {
                size = total - position
            }
            if (size < headerBytes) return null
            if (kind == MOOV) {
                val payload = size - headerBytes
                if (payload <= 0 || payload > maxBytes) return null
                val moov = ByteBuffer.allocate(payload.toInt())
                channel.position(position + headerBytes)
                if (!fill(channel, moov)) return null
                return Moov(moov.array(), position + headerBytes)
            }
            position += size
        }
        return null
    }

    private fun fill(channel: SeekableByteChannel, buffer: ByteBuffer): Boolean {
        while (buffer.hasRemaining()) if (channel.read(buffer) < 0) return false
        return true
    }

    /** The boxes directly inside [start, end), up to the first malformed one. */
    fun boxes(data: ByteBuffer, start: Int, end: Int): List<Box> {
        val found = ArrayList<Box>()
        var p = start
        while (p + 8 <= end) {
            var size = data.getInt(p).toLong() and 0xFFFFFFFFL
            val kind = data.getInt(p + 4)
            var headerBytes = 8
            if (size == 1L) {
                if (p + 16 > end) break
                size = data.getLong(p + 8)
                headerBytes = 16
            } else if (size == 0L) {
                size = (end - p).toLong()
            }
            if (size < headerBytes || p + size > end) break
            found += Box(kind, p + headerBytes, (p + size).toInt())
            p += size.toInt()
        }
        return found
    }

    fun ByteBuffer.find(kind: Int, start: Int, end: Int): Box? = boxes(this, start, end).firstOrNull { it.kind == kind }

    /** The box at the end of [path], each inside the one before it. */
    fun ByteBuffer.find(within: Box, vararg path: Int): Box? =
        path.fold(within as Box?) { box, kind -> box?.let { find(kind, it.start, it.end) } }

    /** A track's handler: what kind of media it carries. */
    fun ByteBuffer.handler(trak: Box): Int? = find(trak, MDIA, HDLR)?.let { getInt(it.start + 8) }

    fun fourCc(text: String): Int = text.fold(0) { acc, c -> (acc shl 8) or c.code }

    val MOOV = fourCc("moov")
    val TRAK = fourCc("trak")
    val MDIA = fourCc("mdia")
    val HDLR = fourCc("hdlr")
    val VIDE = fourCc("vide")
    val MINF = fourCc("minf")
    val STBL = fourCc("stbl")
}
