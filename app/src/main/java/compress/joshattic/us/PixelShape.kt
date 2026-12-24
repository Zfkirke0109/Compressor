package compress.joshattic.us

/**
 * The shape one pixel is drawn in: [h] wide for every [v] tall, in lowest terms. 1:1 for nearly
 * every video. A 1440x720 picture with 8:9 pixels is drawn 1280 wide.
 *
 * The app has to know because of what Media3 does with it. Before an encode, Media3 redraws such a
 * picture on a grid of square pixels (DefaultVideoFrameProcessor, 1.11.0), so the output has
 * another size than its source: 1440x810 for the file above, and 968x544 for a 960x544 source with
 * 136:135 pixels. The scorer then had two pictures of different sizes and no score, the verifier
 * would have refused the output for its size, and the picture had been resampled without anyone
 * asking for it. Two files of the December 8 capture could not be measured for this reason alone.
 *
 * So Media3 is handed the source's own pixel grid ([ExportInputProbe]), and the shape is written
 * into the finished file, where players read it ([Mp4PixelShape]).
 */
class PixelShape private constructor(val h: Int, val v: Int) {

    val isSquare: Boolean get() = h == v

    /** The same pixel in a picture stored a quarter turn round. */
    fun turned(): PixelShape = PixelShape(v, h)

    /**
     * True when no player could draw the two differently: less than a hundredth of a pixel apart
     * across an 8K picture. Media3 hands a shape on as a float, so a fraction of large numbers
     * (20480:20479) comes back as a neighbour of it (20461:20460), not as itself.
     */
    fun drawsLike(other: PixelShape): Boolean {
        val mine = h.toDouble() * other.v
        val theirs = other.h.toDouble() * v
        return kotlin.math.abs(mine - theirs) <= 1e-6 * theirs
    }

    override fun equals(other: Any?): Boolean = other is PixelShape && other.h == h && other.v == v
    override fun hashCode(): Int = 31 * h + v
    override fun toString(): String = "$h:$v"

    companion object {
        val SQUARE = PixelShape(1, 1)

        /** Null unless both numbers are positive, as the MP4 specification asks of a declared shape. */
        fun of(h: Int, v: Int): PixelShape? {
            if (h <= 0 || v <= 0) return null
            var a = h
            var b = v
            while (b != 0) {
                val rest = a % b
                a = b
                b = rest
            }
            return PixelShape(h / a, v / a)
        }

        /**
         * The simplest fraction that Media3 would have turned into [ratio]. Its Format carries the
         * shape only as `(float) h / v`, and a file needs the two numbers. The continued fraction of
         * the value reaches the original pair long before a float runs out of digits.
         */
        fun ofRatio(ratio: Float): PixelShape? {
            if (!ratio.isFinite() || ratio <= 0f) return null
            var rest = ratio.toDouble()
            var h0 = 0L
            var h1 = 1L
            var v0 = 1L
            var v1 = 0L
            repeat(MAX_TERMS) {
                val whole = kotlin.math.floor(rest).toLong()
                val h = whole * h1 + h0
                val v = whole * v1 + v0
                if (h > Int.MAX_VALUE || v > Int.MAX_VALUE) return null
                if (h > 0L && h.toFloat() / v.toFloat() == ratio) return of(h.toInt(), v.toInt())
                h0 = h1; h1 = h
                v0 = v1; v1 = v
                val fraction = rest - whole
                if (fraction <= 0.0) return null
                rest = 1.0 / fraction
            }
            return null
        }

        private const val MAX_TERMS = 40
    }
}

/**
 * How a source stores and draws its picture: the shape of a pixel, and the turn a player applies
 * to the stored picture. [rotationDegrees] matters because Media3 stores an upright video lying
 * down with a turn, and a pixel that was 8:9 is then 9:8.
 */
data class SourcePixels(val shape: PixelShape, val rotationDegrees: Int) {

    /** The shape a file must declare to be drawn like this source, given its own [outputRotationDegrees]. */
    fun shapeIn(outputRotationDegrees: Int): PixelShape =
        if ((outputRotationDegrees - rotationDegrees) % 180 == 0) shape else shape.turned()
}
