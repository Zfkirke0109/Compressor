package compress.joshattic.us.quality

/**
 * Where to score, and where the probe clip that carries a window must START.
 *
 * Two facts from the b163 capture (batch_1790270611232) shape this:
 *
 *  1. A 1.2 s probe clip scores the encoder's warm-up, not its steady state. The clip's first
 *     frame is an I-frame coded before rate control has adapted, and the frames after it are
 *     coded while it adapts. Those frames do not respond to the target bitrate: in 140 of 175
 *     windows scored at two or more ratios, the worst frame's score was identical to two decimals
 *     across the ratios. The same three windows of job_be917e463748 scored min 91.65 / 90.0 /
 *     89.96 inside the clip and 96.04 / 96.13 / 96.00 in the full encode at the same ratio, where
 *     they sit mid-stream after convergence. So every probe window is now preceded by a LEAD-IN
 *     of at least [MIN_LEAD_IN_US] that is encoded and decoded but never scored. The scored frames
 *     then come from the encoder's steady state, as they do in the full encode.
 *
 *  2. Decoding to a window costs whatever lies between the previous keyframe and the window. Four
 *     ladders and both 30-minute files timed out at 60 s exporting a 1.2 s clip, which means the
 *     previous keyframe was minutes earlier. So the clip starts AT a keyframe, and the window is
 *     placed after it. If the nearest keyframe before the wanted position is more than
 *     [MAX_LEAD_IN_US] back, the window moves forward to the next keyframe instead, provided that
 *     keyframe is itself within [MAX_LEAD_IN_US] of the wanted position; otherwise the window is
 *     given up, with the reason recorded. Until the October 1 review a window with no keyframe in
 *     reach fell back to the file's opening keyframe, so every hard position of a long-GOP file
 *     collapsed onto one window of the opening scene, and a next keyframe minutes away replaced
 *     the requested content. A window that cannot measure the content it was planned for is
 *     absent evidence, not a substitute.
 *
 * Two things the December 8 capture added, both only for windows that would otherwise be given up.
 * A 23-minute 1080p30 file with a keyframe every 3 s had none within 12 s of its second and third
 * window, in three batches, so nothing of it was measured:
 *
 *  - The picture can end before the file does, when the sound runs on. The windows are then spread
 *    over the picture (see [SyncSampleIndex.pictureEndUs]), all of it, not over a stretch in which
 *    there is nothing to see.
 *  - What a lead-in costs is its frames times their size, and 12 s was set for 4K60. A smaller or
 *    slower picture may start further back for the same work (see [farthestLeadInUs]). The window
 *    stays on the content it was planned for.
 *
 * Certification uses the same windows (without a clip, so without a lead-in). That keeps the
 * probe and certification scores of one file directly comparable, frame for frame, and it means
 * the reference decode for certification also starts at a keyframe.
 *
 * Pure: the keyframe index is injected, so the placement rules are unit-tested.
 */
object ProbeWindowPlanner {

    /** Keyframe lookup on the source. Both lookups return a sample presentation time, or null when none. */
    interface SyncSampleIndex {
        fun previousSyncUs(targetUs: Long): Long?
        fun nextSyncUs(targetUs: Long): Long?

        /** How long the video track says it is. Free to ask, and not to be relied on by itself. */
        val declaredDurationUs: Long? get() = null

        /**
         * When the last frame is shown, found in the frames themselves; null when it was not
         * established. Costs a seek and a read of the last group of pictures.
         */
        fun pictureEndUs(): Long? = null
    }

    /**
     * One planned window. [clipStartUs] is the keyframe the probe clip starts at; the lead-in is
     * `startUs - clipStartUs`. [anchor] says how the window was placed, for the record.
     */
    data class PlannedWindow(
        val clipStartUs: Long,
        val startUs: Long,
        val endUs: Long,
        val anchor: Anchor
    ) {
        val leadInUs: Long get() = startUs - clipStartUs
        fun scoreWindowForCertification(): ScoreWindow =
            ScoreWindow(startUs, endUs, contextUs = MotionContext.CERTIFICATION_CONTEXT_US)
        fun scoreWindowForProbeClip(): ScoreWindow =
            ScoreWindow(startUs, endUs, distStartUs = 0L, alignFirstFrames = true, leadInUs = leadInUs)
    }

    enum class Anchor {
        /** The previous keyframe was within reach; the window stayed where it was wanted. */
        PREVIOUS_KEYFRAME,

        /** The previous keyframe was too far back; the window moved to just after the next one. */
        NEXT_KEYFRAME,

        /** No keyframe index was available; the clip starts [MIN_LEAD_IN_US] before the window. */
        UNINDEXED
    }

    /** A window that could not be placed, and why. */
    data class Unplaceable(val wantedStartUs: Long, val reason: String)

    /** [pictureEndUs] is set when the windows are spread over a picture that ends before the file does. */
    data class Plan(
        val windows: List<PlannedWindow>,
        val unplaceable: List<Unplaceable>,
        val pictureEndUs: Long? = null
    ) {
        /** Why this plan may not be measured, or null when every wanted window has its place. */
        fun incomplete(): String? = when {
            unplaceable.isNotEmpty() -> "the video could not be sampled everywhere it has to be: " + unplaceable.joinToString("; ") { it.reason }
            windows.isEmpty() -> "its picture is too short to sample"
            else -> null
        }
    }

    /**
     * Encoded and decoded but not scored: long enough for the encoder's rate control to leave its
     * initial state and for at least one full GOP at Media3's default 1 s I-frame interval to
     * pass before the first scored frame.
     */
    const val MIN_LEAD_IN_US = 2_000_000L

    /**
     * Longest lead-in worth decoding before giving up on the wanted position. At 12 s the extra
     * decode and encode is still a few seconds of work on this device class; a keyframe further
     * back than that is the long-GOP case, where the window moves forward instead.
     */
    const val MAX_LEAD_IN_US = 12_000_000L

    /** No picture is small enough to start further back than this. */
    const val FARTHEST_LEAD_IN_US = 60_000_000L

    private const val PIXELS_PER_SECOND_4K60 = 3840.0 * 2160.0 * 60.0

    /**
     * How far before its window a clip of this picture may start when no keyframe is nearer: as many
     * pixels as [MAX_LEAD_IN_US] of 4K60 holds. Never less than [MAX_LEAD_IN_US], which is also the
     * answer when the size or the frame rate is not known.
     */
    fun farthestLeadInUs(width: Int, height: Int, fps: Double): Long {
        val pixelsPerSecond = width.toDouble() * height * fps
        if (!(pixelsPerSecond > 0.0)) return MAX_LEAD_IN_US
        return (MAX_LEAD_IN_US * (PIXELS_PER_SECOND_4K60 / pixelsPerSecond))
            .coerceIn(MAX_LEAD_IN_US.toDouble(), FARTHEST_LEAD_IN_US.toDouble()).toLong()
    }

    /** [farthestLeadInUs] is this picture's own, or [MAX_LEAD_IN_US] when it is not known. */
    fun plan(
        durationUs: Long,
        index: SyncSampleIndex?,
        windowUs: Long = QualityProbePolicy.BASE_WINDOW_US,
        farthestLeadInUs: Long = MAX_LEAD_IN_US
    ): Plan {
        val overFile = planOver(durationUs, index, windowUs, farthestLeadInUs, pictureEndUs = null)
        val lastWindowEndUs = QualityProbePolicy.probeWindows(durationUs, windowUs).lastOrNull()?.endUs ?: return overFile
        // Asked only where there may be no picture: a window without a place or with a keyframe far
        // behind it, or a track that itself claims to end before the last window does.
        val inDoubt = overFile.unplaceable.isNotEmpty() || overFile.windows.any { it.leadInUs > MAX_LEAD_IN_US } ||
            (index?.declaredDurationUs ?: Long.MAX_VALUE) < lastWindowEndUs
        val pictureEndUs = if (inDoubt) index?.pictureEndUs() else null
        if (pictureEndUs == null || pictureEndUs >= lastWindowEndUs) return overFile
        return planOver(pictureEndUs, index, windowUs, farthestLeadInUs, pictureEndUs)
    }

    private fun planOver(
        durationUs: Long, index: SyncSampleIndex?, windowUs: Long, farthestLeadInUs: Long, pictureEndUs: Long?
    ): Plan {
        val wanted = QualityProbePolicy.probeWindows(durationUs, windowUs)
        if (wanted.isEmpty()) return Plan(emptyList(), emptyList(), pictureEndUs)
        val windows = mutableListOf<PlannedWindow>()
        val unplaceable = mutableListOf<Unplaceable>()
        for (w in wanted) {
            val placed = place(w.startUs, durationUs, windowUs, index, farthestLeadInUs)
            if (placed != null) windows += placed
            else unplaceable += Unplaceable(w.startUs, outOfReach(w.startUs, index))
        }
        // Two wanted positions can collapse onto one keyframe (a long-GOP source); score it once.
        val distinct = windows.distinctBy { it.startUs }
        if (distinct.size != windows.size) {
            unplaceable += Unplaceable(-1, "requested windows collapsed onto the same content")
        }
        return Plan(distinct, unplaceable, pictureEndUs)
    }

    /** Names the nearest keyframes, so that a record says how far out of reach the window was. */
    private fun outOfReach(wantedStartUs: Long, index: SyncSampleIndex?): String {
        val target = (wantedStartUs - MIN_LEAD_IN_US).coerceAtLeast(0L)
        val before = index?.previousSyncUs(target)?.let { "the last one before it is at ${clock(it)}" } ?: "there is none before it"
        val after = index?.nextSyncUs(target)?.let { "the next one is at ${clock(it)}" } ?: "there is none after it"
        return "no keyframe close enough to ${clock(wantedStartUs)}: $before and $after"
    }

    /** 1:02:03, or 4:33 under an hour. */
    internal fun clock(us: Long): String {
        val s = us / 1_000_000
        val minutes = String.format(java.util.Locale.US, if (s >= 3_600) "%02d" else "%d", s / 60 % 60)
        return (if (s >= 3_600) "${s / 3_600}:" else "") + minutes + String.format(java.util.Locale.US, ":%02d", s % 60)
    }

    internal fun place(
        wantedStartUs: Long,
        durationUs: Long,
        windowUs: Long,
        index: SyncSampleIndex?,
        farthestLeadInUs: Long = MAX_LEAD_IN_US
    ): PlannedWindow? {
        val latestStart = (durationUs - windowUs).coerceAtLeast(0L)
        if (index == null) {
            val clipStart = (wantedStartUs - MIN_LEAD_IN_US).coerceAtLeast(0L)
            return PlannedWindow(clipStart, wantedStartUs, wantedStartUs + windowUs, Anchor.UNINDEXED)
        }
        val target = (wantedStartUs - MIN_LEAD_IN_US).coerceAtLeast(0L)
        val previous = index.previousSyncUs(target)
        if (previous != null && previous >= 0L && wantedStartUs - previous <= MAX_LEAD_IN_US) {
            // Short clips: the window may have to sit closer to the keyframe than MIN_LEAD_IN_US
            // allows, because the file is not long enough. The lead-in is whatever fits.
            val start = (previous + MIN_LEAD_IN_US).coerceAtMost(latestStart).coerceAtLeast(previous)
            val startFinal = maxOf(start, wantedStartUs.coerceAtMost(latestStart)).coerceAtMost(latestStart)
            return PlannedWindow(previous, startFinal, startFinal + windowUs, Anchor.PREVIOUS_KEYFRAME)
        }
        val next = index.nextSyncUs(target)
        if (next != null && next >= target && next - target <= MAX_LEAD_IN_US &&
            next + MIN_LEAD_IN_US <= latestStart) {
            val start = next + MIN_LEAD_IN_US
            return PlannedWindow(next, start, start + windowUs, Anchor.NEXT_KEYFRAME)
        }
        // Nothing near on either side. The wanted content itself is still better than none, when the
        // picture is small enough to decode up to it for what twelve seconds of 4K60 take.
        if (previous != null && previous >= 0L && wantedStartUs <= latestStart && wantedStartUs - previous <= farthestLeadInUs) {
            return PlannedWindow(previous, wantedStartUs, wantedStartUs + windowUs, Anchor.PREVIOUS_KEYFRAME)
        }
        // Substituting the opening scene for every inaccessible window measures different
        // content. Keep the coverage failure explicit; callers must not certify a reduced plan.
        return null
    }
}
