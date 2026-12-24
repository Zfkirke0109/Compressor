package compress.joshattic.us

import compress.joshattic.us.Mp4BoxReader.find
import compress.joshattic.us.Mp4BoxReader.handler
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * The one edit an MP4 usually puts on its sound: it starts after the samples an AAC encoder warms
 * up on, and its length says where the sound ends. The app copies the sound of a Perceptually
 * Lossless video packet for packet, and this edit is where the copy went wrong, on the way in and
 * on the way out. Both cost encodes whose pictures were never looked at (December 8 capture).
 *
 * **On the way in** ([forMedia3]). Media3 keeps every packet of such a track and hands the warm-up
 * on as an encoder delay, but only while the edit ends no more than two samples past the last
 * packet (BoxParser.canApplyEditWithGaplessInfo, 1.11.0). Past that it cuts the track at the edit
 * instead: the packets before it are gone, and so is the delay. A muxer that rounds the length up
 * to a whole millisecond ends the edit up to 48 samples late. job_e7daba2b75d1 and
 * job_5c4afca4e829 (849 and 923 MB) lost two sound packets of 68,218 and 65,441 this way, in every
 * batch they were in, and with them a copy a third smaller.
 *
 * **On the way out** ([endBefore]). Media3's muxer writes the edit in units of 1/10,000 s and
 * leaves the source's end padding out. The platform reads the difference as a few samples to drop
 * that the source has not, or none where the source has some.
 *
 * Neither is a tolerance, and nothing here is evidence: the finished file is compared with the
 * source packet by packet, as before. Pure (java.nio only), and never throws for a malformed file.
 */
object Mp4AudioEdit {

    /** Bytes a reader is given in place of the ones a file holds from [position] on. The file is not changed. */
    class Shown(val position: Long, val bytes: ByteArray) {
        /** Lays them over [count] bytes at [offset] of [buffer], which were read from [filePosition] of the file. */
        fun over(buffer: ByteArray, offset: Int, count: Int, filePosition: Long) {
            val from = maxOf(position, filePosition)
            val until = minOf(position + bytes.size, filePosition + count)
            for (at in from until until) buffer[offset + (at - filePosition).toInt()] = bytes[(at - position).toInt()]
        }

        override fun equals(other: Any?): Boolean = other is Shown && other.position == position && other.bytes.contentEquals(bytes)
        override fun hashCode(): Int = 31 * position.hashCode() + bytes.contentHashCode()
        override fun toString(): String = "${bytes.size} bytes at $position"
    }

    /**
     * What to show Media3 in place of the sound's edit length, so that it keeps the whole track:
     * the longest length that ends within the track. Null when Media3 reads the file as it is, or
     * when it cuts the track for a reason no other length changes (an edit that really trims).
     */
    fun forMedia3(channel: SeekableByteChannel): Shown? = runCatching {
        val movie = Movie.of(Mp4BoxReader.moov(channel) ?: return null) ?: return null
        val edit = movie.soundEdit ?: return null
        val packets = movie.soundPackets() ?: return null
        fun kept(length: Long) = packets.keptBy(edit.start, edit.start + Math.multiplyExact(length, movie.soundTimescale) / movie.timescale)
        val declared = edit.length.value ?: return null
        if (kept(declared)) return null
        val within = Math.multiplyExact(packets.duration - edit.start, movie.timescale) / movie.soundTimescale
        if (within !in 1 until declared || !kept(within)) return null
        Shown(movie.position + edit.length.at, edit.length.bytesOf(within))
    }.getOrNull()

    /**
     * Makes the sound of the finished [file] end [padding] samples before its last packet does, to
     * the sample, and returns whether it was written. The movie's clock is set to the sound's for
     * it: at 1/10,000 s most lengths have no exact value. That clock also times the length of every
     * track and edit, so they are written again in its units. No box moves or changes size, no
     * sample is touched, and where the sound starts stays as it is.
     *
     * Only for a file with exactly one sound track, on a clock of [sampleRate], that has exactly
     * one edit already. Anything else is left alone.
     */
    fun endBefore(file: File, padding: Int, sampleRate: Int): Boolean = runCatching {
        RandomAccessFile(file, "rw").use { handle ->
            val movie = Movie.of(Mp4BoxReader.moov(handle.channel) ?: return false) ?: return false
            val edit = movie.soundEdit ?: return false
            val length = (movie.soundDuration ?: return false) - edit.start - padding
            if (padding < 0 || length <= 0 || movie.soundTimescale != sampleRate.toLong()) return false
            movie.moveToClock(movie.soundTimescale)
            edit.length.value = length
            handle.seek(movie.position)
            handle.write(movie.payload)
            true
        }
    }.getOrDefault(false)

    /** A length inside the movie box, 4 or 8 bytes by its box's version. All ones means it is not known. */
    private class Length(private val data: ByteBuffer, val at: Int, private val wide: Boolean) {
        var value: Long?
            get() = if (wide) data.getLong(at).takeIf { it >= 0 } else (data.getInt(at).toLong() and 0xFFFFFFFFL).takeIf { it != 0xFFFFFFFFL }
            set(new) = bytesOf(requireNotNull(new)).forEachIndexed { i, byte -> data.put(at + i, byte) }

        /** [length] as this field holds it. 32-bit fields are kept to 31: some readers take them as signed. */
        fun bytesOf(length: Long): ByteArray {
            require(length in 0..(if (wide) Long.MAX_VALUE else Int.MAX_VALUE.toLong())) { "length out of range" }
            return if (wide) ByteBuffer.allocate(8).putLong(length).array() else ByteBuffer.allocate(4).putInt(length.toInt()).array()
        }
    }

    private class Edit(val start: Long, val length: Length)

    /** When each packet of the sound starts, on the sound's clock, and when the last one ends. */
    private class Packets(private val runs: List<Pair<Long, Long>>) {
        private val count = runs.sumOf { it.first }
        val duration = runs.sumOf { Math.multiplyExact(it.first, it.second) }

        private fun startOf(index: Long): Long {
            var left = index
            var time = 0L
            for ((packets, length) in runs) {
                val taken = minOf(left, packets)
                time += taken * length
                left -= taken
            }
            return time
        }

        /**
         * Media3's own condition for keeping every packet (Media3ParserParityTest holds it against
         * Media3): the edit starts within the first four packets and ends within the last four, or
         * at most two units after them.
         */
        fun keptBy(start: Long, end: Long): Boolean = count >= 2 && start >= 0 &&
            start < startOf(minOf(NEAR, count - 1)) && startOf(maxOf(count - NEAR, 0)) < end && end <= duration + TOLERANCE

        companion object {
            private const val NEAR = 4L
            private const val TOLERANCE = 2L
        }
    }

    /** The movie box of a file with exactly one sound track, and the fields of it this object reads or writes. */
    private class Movie private constructor(moov: Mp4BoxReader.Moov, private val sound: Mp4BoxReader.Box) {
        val payload = moov.payload
        val position = moov.position
        private val data = ByteBuffer.wrap(payload)
        private val top = Mp4BoxReader.boxes(data, 0, payload.size)
        private val header = top.first { it.kind == MVHD }
        private val soundHeader = checkNotNull(data.find(sound, Mp4BoxReader.MDIA, MDHD))
        val timescale = clockOf(header)
        val soundTimescale = clockOf(soundHeader)
        val soundDuration = lengthOf(soundHeader).value

        /** The sound's edit, when it has exactly one and it is not an empty one. */
        val soundEdit = editsOf(sound).singleOrNull()?.takeIf { it.start >= 0 }

        init { require(timescale > 0 && soundTimescale > 0) { "no clock" } }

        private fun wide(box: Mp4BoxReader.Box) = data.get(box.start).toInt() == 1
        private fun clockAt(header: Mp4BoxReader.Box) = header.start + if (wide(header)) 20 else 12
        private fun clockOf(header: Mp4BoxReader.Box) = data.getInt(clockAt(header)).toLong() and 0xFFFFFFFFL
        private fun lengthOf(header: Mp4BoxReader.Box) = Length(data, clockAt(header) + 4, wide(header))

        /** Where each entry of a counted list starts. The count is the file's own word, so it has to fit the box. */
        private fun entries(list: Mp4BoxReader.Box, bytes: Int): List<Int> {
            val count = data.getInt(list.start + 4)
            require(count in 0..(list.end - list.start - 8) / bytes) { "a list longer than its box" }
            return List(count) { list.start + 8 + it * bytes }
        }

        private fun editsOf(track: Mp4BoxReader.Box): List<Edit> {
            val list = data.find(track, EDTS, ELST) ?: return emptyList()
            return entries(list, if (wide(list)) 20 else 12).map { at ->
                Edit(if (wide(list)) data.getLong(at + 8) else data.getInt(at + 4).toLong(), Length(data, at, wide(list)))
            }
        }

        /** Null for a track whose packets are reordered or whose tables disagree. */
        fun soundPackets(): Packets? {
            val table = data.find(sound, Mp4BoxReader.MDIA, Mp4BoxReader.MINF, Mp4BoxReader.STBL) ?: return null
            if (data.find(table, CTTS) != null) return null
            val times = data.find(table, STTS) ?: return null
            val runs = entries(times, 8).map { at ->
                (data.getInt(at).toLong() and 0xFFFFFFFFL) to (data.getInt(at + 4).toLong() and 0xFFFFFFFFL)
            }
            val sizes = data.find(table, STSZ) ?: return null
            return Packets(runs).takeIf { runs.sumOf { run -> run.first } == data.getInt(sizes.start + 8).toLong() }
        }

        /** Restates every length on the movie's clock in units of 1/[units] s, to the nearest one. */
        fun moveToClock(units: Long) {
            val tracks = top.filter { it.kind == Mp4BoxReader.TRAK }
            val lengths = listOf(lengthOf(header)) + tracks.flatMap { track ->
                val head = checkNotNull(data.find(track, TKHD))
                editsOf(track).map { it.length } + Length(data, head.start + if (wide(head)) 28 else 20, wide(head))
            }
            for (length in lengths) length.value?.let { length.value = (Math.multiplyExact(it, units) + timescale / 2) / timescale }
            data.putInt(clockAt(header), Math.toIntExact(units))
        }

        companion object {
            fun of(moov: Mp4BoxReader.Moov): Movie? {
                val data = ByteBuffer.wrap(moov.payload)
                val sound = Mp4BoxReader.boxes(data, 0, moov.payload.size)
                    .filter { it.kind == Mp4BoxReader.TRAK && data.handler(it) == SOUN }.singleOrNull() ?: return null
                return Movie(moov, sound)
            }
        }
    }

    private val SOUN = Mp4BoxReader.fourCc("soun")
    private val MVHD = Mp4BoxReader.fourCc("mvhd")
    private val TKHD = Mp4BoxReader.fourCc("tkhd")
    private val MDHD = Mp4BoxReader.fourCc("mdhd")
    private val EDTS = Mp4BoxReader.fourCc("edts")
    private val ELST = Mp4BoxReader.fourCc("elst")
    private val STTS = Mp4BoxReader.fourCc("stts")
    private val STSZ = Mp4BoxReader.fourCc("stsz")
    private val CTTS = Mp4BoxReader.fourCc("ctts")
}
