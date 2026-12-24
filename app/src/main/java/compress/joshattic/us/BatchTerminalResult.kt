package compress.joshattic.us

/**
 * The single, honest terminal classification every processed video receives.
 *
 * The batch UI previously collapsed everything into "Done", which made a silent stream copy, an
 * already-optimal source, and a real verified transcode look identical. This type forces one
 * unambiguous outcome per item and, critically, records whether that outcome is a *real
 * compression* — so a remux, copy, skip, rejected output, or same-size result can never be
 * counted or reported as a successful compression.
 *
 * [countsAsRealCompression] is true only when an actual encoded output was accepted, verification
 * passed, and the file became meaningfully smaller. Saving a separate copy versus replacing the
 * source is an orthogonal output-disposition choice.
 */
enum class BatchTerminalResult(
    /** What happened, in one sentence: the row's outcome line. */
    val label: String,
    /**
     * The same outcome in the few words of a row's badge and of the batch's totals. The Dec 8 2026
     * recording showed "Skipped (quality)", "Original kept" and "Already efficient" for one thing,
     * a kept original, and the last of them on files nothing had measured. The two texts of an
     * outcome sit here together so they cannot say different things again.
     */
    val badge: String,
    val countsAsRealCompression: Boolean,
    val isFailure: Boolean = false,
    val allowsOriginalReplacement: Boolean = false
) {
    /** Real perceptually-lossless (or lossy-mode) transcode that verified and shrank the file. */
    TRANSCODED_SMALLER(
        "Compressed: the smaller copy passed every check",
        "Compressed",
        countsAsRealCompression = true,
        allowsOriginalReplacement = true
    ),

    /** A lossy mode (High Quality / Storage Saver) that verified and shrank — honest, but not PL. */
    LOSSY_SMALLER(
        "Compressed in a lossy mode: some quality was traded for size",
        "Compressed (lossy)",
        countsAsRealCompression = true,
        allowsOriginalReplacement = true
    ),

    /** Real transcode that verified but did not get meaningfully smaller; original kept. */
    TRANSCODED_NOT_MEANINGFULLY_SMALLER(
        "Original kept: the finished copy is not usefully smaller", "Not smaller", countsAsRealCompression = false
    ),

    /**
     * A re-encode would not come out smaller: the size prediction for a measured ratio said so, or a
     * lossy mode's target is not below the source's own bitrate. Never the answer for a file nothing
     * was measured on; that is [KEPT_NOT_MEASURED].
     */
    ALREADY_HIGHLY_OPTIMIZED(
        "Original kept: a re-encode would not be smaller", "Not smaller", countsAsRealCompression = false
    ),

    /**
     * Perceptually Lossless kept the original without measuring what a re-encode of it would lose:
     * HDR, a frame above the scoring limit, no scorer, probes that decided nothing, or, with the
     * exhaustive search off, a guess from the kind of video it is. It says nothing about the file.
     * Until Dec 2026 these read [ALREADY_HIGHLY_OPTIMIZED].
     */
    KEPT_NOT_MEASURED(
        "Original kept: the quality of a smaller copy was not measured", "Not measured", countsAsRealCompression = false
    ),

    /**
     * The learning engine's measured evidence latched this device profile as remux-preferred
     * (repeated verification/certification failures near the maximum safe ratio), so the exact
     * stream copy was kept up-front. This is an EXPECTED, evidence-driven remux — distinct from
     * [ALREADY_HIGHLY_OPTIMIZED] (a claim about the source) and from [UNEXPECTED_REMUX] (an
     * encode that ran and could not be verified). Batch batch_20260715_103237 measured 28 such
     * items misclassified as UNEXPECTED_REMUX before this terminal existed.
     */
    REMUX_PREFERRED_BY_EVIDENCE(
        "Original kept: earlier videos like this one could not be compressed", "Kept (learned)", countsAsRealCompression = false
    ),

    /** User explicitly chose Remux Only: container repackage, never claimed as compression. */
    EXPLICIT_REMUX(
        "Remuxed (container only, not compressed)",
        "Remuxed",
        countsAsRealCompression = false,
        allowsOriginalReplacement = true
    ),

    /** PL attempted a real encode but fell back to a stream copy (encoder/verify failure). */
    UNEXPECTED_REMUX("Original kept: the re-encode could not be verified", "Not verified", countsAsRealCompression = false),

    /** The output failed independent validation; the original was retained. */
    OUTPUT_VALIDATION_FAILED("Verification failed: original kept", "Failed", countsAsRealCompression = false, isFailure = true),

    /** The encoder could not be configured/rejected the source and no remux fallback succeeded. */
    ENCODER_FAILURE("Encoder failed: original kept", "Failed", countsAsRealCompression = false, isFailure = true),

    /** Container/codec the MP4 remux path cannot carry (e.g. VP9/Opus in WebM/MKV). */
    UNSUPPORTED_CONTAINER("Unsupported container or codec: original kept", "Failed", countsAsRealCompression = false, isFailure = true),

    /** The input is one of this app's own outputs, by its ledger or by its name ([OwnOutput]); left out by design. */
    SKIPPED_ALREADY_COMPRESSED("Left out: already compressed", "Already compressed", countsAsRealCompression = false),

    /**
     * On-device pixel measurement (VMAF probe windows or output certification) proved that a
     * Perceptually Lossless re-encode of this source would visibly lose quality, so the item
     * was skipped entirely: the original stays untouched and no stream-copy is written (a remux
     * of such a source saves nothing and costs full-file I/O).
     */
    SKIPPED_WOULD_DEGRADE(
        "Original kept: no smaller copy passed the quality check", "At quality limit", countsAsRealCompression = false
    ),

    /** The batch ended before this item was done: stopped by the user, by Android, or by an error. */
    CANCELLED("Not done", "Not done", countsAsRealCompression = false),

    /** Any other unrecovered failure. */
    FAILED("Failed", "Failed", countsAsRealCompression = false, isFailure = true);
}

/**
 * Immutable, Android-free description of a finished job, so classification is pure and unit-testable.
 */
data class BatchTerminalInput(
    val requestedMode: BatchQualityMode,
    /** The mode actually used to produce the accepted output (may differ after a remux fallback). */
    val effectiveMode: BatchQualityMode,
    /** True when the effective output is a stream copy rather than a real encode. */
    val wasStreamCopy: Boolean,
    val verified: Boolean,
    val replacementSafe: Boolean,
    val sourceSize: Long,
    val outputSize: Long,
    val skippedAlreadyCompressed: Boolean = false,
    val cancelled: Boolean = false,
    val hardFailure: Boolean = false,
    /** Set when a remux was chosen up-front because the source was already efficiently encoded. */
    val preEncodeSourceAlreadyEfficient: Boolean = false,
    /**
     * Set when a remux was chosen up-front by the learning engine's measured remux-preference
     * latch (repeated near-max-ratio verification failures for this device profile) — an
     * expected evidence-driven remux, never an unexpected fallback.
     */
    val preEncodeEvidencePreferredRemux: Boolean = false,
    /** Set when a remux/transcode failed because the container/codec is unsupported. */
    val unsupportedContainer: Boolean = false,
    /** Set when an encoder configuration/runtime error forced a fallback. */
    val encoderFailed: Boolean = false,
    /**
     * Set when a keep-original decision retained the source directly with NO output written
     * (the remux fast path): there is no copy to verify, so [verified] refers to the SOURCE
     * being probed readable at retention time. Fails closed to OUTPUT_VALIDATION_FAILED when
     * the source itself could not be read.
     */
    val retainedOriginalNoOutput: Boolean = false,
    /**
     * Exhaustive Perceptually Lossless: a VERIFIED Perceptually Lossless encode that is smaller by
     * any amount counts as a size win.
     *
     * Exhaustive mode exists to find small savings. It admits any encode predicted to come out
     * smaller than the source (ExhaustivePerceptualLosslessPolicy.worthEncoding), so the 3 %
     * [MIN_MEANINGFUL_SAVINGS] bar made it do the encode and the certification, and then throw a
     * verified 1-2 % saving away as "no meaningful size win; original kept". The quality evidence
     * is not touched: [verified] must still be true, and only the savings bar is lowered.
     */
    val acceptAnyVerifiedSaving: Boolean = false,
    /**
     * With [retainedOriginalNoOutput]: the original was kept AFTER a real re-encode attempt was
     * discarded (verification rejected it, or the encoder failed), not because the plan chose to
     * keep it up front. It must read as "re-encode could not be verified", never as "already
     * efficient", because nothing established that the source was efficient. The encode was
     * simply not accepted.
     */
    val retainedAfterFailedAttempt: Boolean = false,
    /** With [retainedAfterFailedAttempt]: the size of the finished copy that was discarded; null when none was finished. */
    val discardedCopyBytes: Long? = null,
    /**
     * Set when the plan kept the original up front and no measurement of this file was behind it:
     * neither a size prediction at a measured ratio, nor the learned latch. Whatever heuristic
     * proposed it, the honest outcome is that the file was not measured.
     */
    val keptWithoutMeasurement: Boolean = false
) {
    /**
     * Meaningful-savings threshold: at least [MIN_MEANINGFUL_SAVINGS] smaller to call it a size
     * win, or any strict reduction under [acceptAnyVerifiedSaving] in Perceptually Lossless mode.
     */
    val meaningfullySmaller: Boolean
        get() = if (acceptAnyVerifiedSaving && effectiveMode == BatchQualityMode.PERCEPTUAL_LOSSLESS) {
            strictlySmaller
        } else {
            sourceSize > 0L && outputSize in 1 until sourceSize &&
                (sourceSize - outputSize).toDouble() / sourceSize.toDouble() >= MIN_MEANINGFUL_SAVINGS
        }

    val strictlySmaller: Boolean
        get() = sourceSize > 0L && outputSize in 1 until sourceSize

    /**
     * A finished copy that is no smaller than its source is ruled out by that alone, so that is
     * what the outcome says, whatever else was wrong with it. Four short clips in the December 8
     * run read "could not be verified" for copies larger than the originals.
     */
    val discardedCopyNotSmaller: Boolean
        get() = sourceSize > 0L && (discardedCopyBytes ?: 0L) >= sourceSize

    companion object {
        const val MIN_MEANINGFUL_SAVINGS = 0.03
    }
}

object BatchTerminalClassifier {
    fun classify(input: BatchTerminalInput): BatchTerminalResult {
        // Terminal states that pre-empt any output reasoning.
        if (input.cancelled) return BatchTerminalResult.CANCELLED
        if (input.skippedAlreadyCompressed) return BatchTerminalResult.SKIPPED_ALREADY_COMPRESSED
        if (input.unsupportedContainer) return BatchTerminalResult.UNSUPPORTED_CONTAINER
        if (input.hardFailure) return BatchTerminalResult.FAILED

        // Keep-original fast path: the source was retained directly, no copy written. The same
        // keep-original terminals apply (never compression); an unreadable source fails closed.
        if (input.retainedOriginalNoOutput) {
            return when {
                !input.verified -> BatchTerminalResult.OUTPUT_VALIDATION_FAILED
                input.retainedAfterFailedAttempt && !input.encoderFailed && input.discardedCopyNotSmaller ->
                    BatchTerminalResult.TRANSCODED_NOT_MEANINGFULLY_SMALLER
                // Same terminal the full stream-copy fallback produced for these cases. Only the
                // wasted copy is gone.
                input.retainedAfterFailedAttempt || input.encoderFailed -> BatchTerminalResult.UNEXPECTED_REMUX
                input.preEncodeEvidencePreferredRemux -> BatchTerminalResult.REMUX_PREFERRED_BY_EVIDENCE
                input.keptWithoutMeasurement -> BatchTerminalResult.KEPT_NOT_MEASURED
                else -> BatchTerminalResult.ALREADY_HIGHLY_OPTIMIZED
            }
        }

        // A real, verified encode that genuinely shrank the file is the only "real compression".
        if (!input.wasStreamCopy && input.verified) {
            return when {
                !input.meaningfullySmaller -> BatchTerminalResult.TRANSCODED_NOT_MEANINGFULLY_SMALLER
                input.effectiveMode == BatchQualityMode.PERCEPTUAL_LOSSLESS -> BatchTerminalResult.TRANSCODED_SMALLER
                input.effectiveMode == BatchQualityMode.HIGH_QUALITY ||
                    input.effectiveMode == BatchQualityMode.STORAGE_SAVER -> BatchTerminalResult.LOSSY_SMALLER
                else -> BatchTerminalResult.TRANSCODED_SMALLER
            }
        }

        // A real encode that ran but failed verification (and was not stream-copied afterwards).
        if (!input.wasStreamCopy && !input.verified) {
            if (input.encoderFailed) return BatchTerminalResult.ENCODER_FAILURE
            return BatchTerminalResult.OUTPUT_VALIDATION_FAILED
        }

        // A remux/copy is only an accepted non-compression outcome after independent verification.
        // Never turn an unverified stream copy into a friendly "Remuxed" or "Already efficient"
        // result, and never allow it into Done/accounting paths.
        if (input.wasStreamCopy && (!input.verified || !input.replacementSafe)) {
            return BatchTerminalResult.OUTPUT_VALIDATION_FAILED
        }

        // Stream-copy outcomes: never real compression. Distinguish WHY.
        return when {
            input.encoderFailed -> BatchTerminalResult.UNEXPECTED_REMUX
            input.requestedMode == BatchQualityMode.REMUX_ONLY -> BatchTerminalResult.EXPLICIT_REMUX
            // Before the source-efficiency inference: a heuristic about the source is not a measurement.
            input.keptWithoutMeasurement -> BatchTerminalResult.KEPT_NOT_MEASURED
            input.preEncodeSourceAlreadyEfficient -> BatchTerminalResult.ALREADY_HIGHLY_OPTIMIZED
            // The learning latch chose this stream copy up-front from measured class evidence:
            // an expected outcome, not a verification-driven surprise.
            input.preEncodeEvidencePreferredRemux -> BatchTerminalResult.REMUX_PREFERRED_BY_EVIDENCE
            // PL requested but ended as a stream copy without a clear near-optimal/encoder reason:
            // a verification-driven fallback.
            input.requestedMode == BatchQualityMode.PERCEPTUAL_LOSSLESS -> BatchTerminalResult.UNEXPECTED_REMUX
            else -> BatchTerminalResult.EXPLICIT_REMUX
        }
    }
}

data class BatchTerminalAccountingEntry(
    val terminal: BatchTerminalResult,
    val sourceBytes: Long,
    val outputBytes: Long
)

data class BatchTerminalAccountingSummary(
    val processedCount: Int,
    val realCompressionCount: Int,
    val nonCompressionCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val cancelledCount: Int,
    val realCompressionInputBytes: Long,
    val realCompressionOutputBytes: Long,
    val totalBytesSaved: Long
)

/** The accounting of the structured diagnostics. What the screens show is counted by [BatchTally]. */
object BatchTerminalAccounting {
    fun savedBytes(entry: BatchTerminalAccountingEntry): Long =
        if (entry.terminal.countsAsRealCompression) {
            (entry.sourceBytes - entry.outputBytes).coerceAtLeast(0L)
        } else {
            0L
        }

    fun summarize(entries: List<BatchTerminalAccountingEntry>): BatchTerminalAccountingSummary {
        val real = entries.filter { it.terminal.countsAsRealCompression }
        val skipped = entries.count {
            it.terminal == BatchTerminalResult.SKIPPED_ALREADY_COMPRESSED ||
                it.terminal == BatchTerminalResult.SKIPPED_WOULD_DEGRADE
        }
        val cancelled = entries.count { it.terminal == BatchTerminalResult.CANCELLED }
        val failed = entries.count { it.terminal.isFailure }
        val nonCompression = entries.count {
            !it.terminal.countsAsRealCompression &&
                !it.terminal.isFailure &&
                it.terminal != BatchTerminalResult.SKIPPED_ALREADY_COMPRESSED &&
                it.terminal != BatchTerminalResult.SKIPPED_WOULD_DEGRADE &&
                it.terminal != BatchTerminalResult.CANCELLED
        }
        return BatchTerminalAccountingSummary(
            processedCount = entries.size,
            realCompressionCount = real.size,
            nonCompressionCount = nonCompression,
            failedCount = failed,
            skippedCount = skipped,
            cancelledCount = cancelled,
            realCompressionInputBytes = real.sumOf { it.sourceBytes.coerceAtLeast(0L) },
            realCompressionOutputBytes = real.sumOf { it.outputBytes.coerceAtLeast(0L) },
            totalBytesSaved = entries.sumOf(::savedBytes)
        )
    }
}
