package compress.joshattic.us

import java.util.Locale

/**
 * Text that describes what one phase is doing ("Finalizing: writing the source's metadata…").
 * It belongs to [phase] and is shown only while the row is in that phase: the v1.6.311 recording
 * showed "Verifying output" above a finalizing detail written before verification began, because
 * the row kept one free-form message across every phase. Durable text (an outcome, a refusal, a
 * warning) is not a detail and lives in [BatchVideoItem.message].
 */
data class PhaseDetail(val phase: ItemPhase, val text: String)

/**
 * Why this item is on a later attempt, kept on the row from the moment the attempt starts until the
 * item is reset, whatever the encoder's poller or a later phase writes. [ordinal] is this item's own
 * attempt number (its attempt ledger), never the batch-wide callback token: token 21 in the
 * recording was the item's second attempt, not its twenty-first.
 */
data class AttemptContext(val ordinal: Int, val total: Int, val reason: String) {
    val label: String get() = "Attempt $ordinal of $total"

    companion object {
        /**
         * The context of the safer-rung retry. [rejectedRatio] is the first candidate's ratio, [saferRatio]
         * the measured rung the retry encodes at; [why] says what refused the first candidate.
         */
        fun saferRungRetry(ordinal: Int, total: Int, rejectedRatio: Double, saferRatio: Double, why: RetryCause): AttemptContext {
            val first = String.format(Locale.US, "%.2f", rejectedRatio)
            val safer = String.format(Locale.US, "%.2f", saferRatio)
            val cause = when (why) {
                RetryCause.MEASURED_BELOW_BAR -> "the first candidate ($first) did not pass the quality check"
                RetryCause.NOT_CERTIFIED -> "the first candidate ($first) could not be certified"
                RetryCause.VERIFICATION_FAILED -> "the first candidate ($first) failed output verification"
                RetryCause.TEST_VETO -> "an instrumented test refused the first candidate ($first); not a quality measurement"
            }
            return AttemptContext(ordinal, total, "$cause, so it was discarded; encoding again at the safer measured ratio $safer, which is larger")
        }
    }
}

/** What refused the attempt a retry replaces. */
enum class RetryCause { MEASURED_BELOW_BAR, NOT_CERTIFIED, VERIFICATION_FAILED, TEST_VETO }

/**
 * What has happened, or will happen, to the user's original and to the compressed copy, in words.
 * "Copy ready" (an output inside the app) and "copy saved" (proven in the gallery) are different
 * states, and a replacement that left the original incomplete is never described as kept.
 */
object OriginalStatus {
    enum class Tone { NEUTRAL, DONE, WARNING }

    data class Line(val text: String, val tone: Tone)

    fun describe(item: BatchVideoItem, replaceOriginals: Boolean): Line = when {
        item.replacementOutcome == ReplacementOutcome.AT_RISK_ORIGINAL_PRESERVED ->
            Line("Original may be incomplete; an intact copy of it was saved to the gallery. Check the original.", Tone.WARNING)
        item.replacementOutcome == ReplacementOutcome.AT_RISK_RECOVERY_RETAINED ->
            Line("Original may be incomplete; an intact copy is held inside the app. Do not clear the app's storage.", Tone.WARNING)
        item.status == BatchItemStatus.Replaced ->
            Line("Original replaced by the verified copy", Tone.DONE)
        // A replacement asked for and not made. Only a proven save is "saved": copySaved is null
        // when none was attempted (the output was missing when the replacement came to run).
        item.status == BatchItemStatus.SavedCopy -> {
            // A refused replacement never opened the original. One whose write did not stand wrote the
            // rollback copy back and read it back equal: the original's bytes, but not a file left alone.
            val original = if (item.replacementOutcome in RESTORED) "Original restored intact after a failed replacement" else "Original untouched"
            when (item.copySaved) {
                true -> Line("$original; copy saved to the gallery", Tone.DONE)
                false -> Line("$original; saving a copy failed", Tone.WARNING)
                null -> Line("$original; no copy was saved", Tone.WARNING)
            }
        }
        item.status == BatchItemStatus.Compressing ->
            Line(if (replaceOriginals) "Original untouched until its copy is verified" else "Original untouched; a separate copy is being made", Tone.NEUTRAL)
        item.status == BatchItemStatus.Done && item.outputSize > 0L && item.outputPath != null ->
            if (item.galleryCopySaved) Line("Original untouched; copy saved to the gallery", Tone.DONE)
            else Line("Original untouched; copy ready in the app, not saved yet", Tone.NEUTRAL)
        item.status == BatchItemStatus.Pending && !item.isAlreadyCompressed ->
            Line(if (replaceOriginals) "Original will be replaced only after its copy is verified" else "Original stays untouched (copy mode)", Tone.NEUTRAL)
        else -> Line("Original untouched; no copy was made", Tone.NEUTRAL)
    }

    /** The replacement opened the original for writing and the rollback copy was written back. */
    private val RESTORED = setOf(
        ReplacementTransaction.RESTORED_WRITE_FAILED,
        ReplacementTransaction.RESTORED_READBACK_UNAVAILABLE,
        ReplacementTransaction.RESTORED_READBACK_MISMATCH
    )
}

/**
 * The row's badge, a few words read before anything else on it. What happened to the original
 * outranks how the encode went: a row's terminal result is set before its replacement runs, so a
 * row whose original may now be incomplete would otherwise still read "Compressed". A copy is
 * called saved only when its save was proven ([OriginalStatus] says the same in full).
 */
object StatusLabel {

    /** The badges the batch's end notice points to, by these words. */
    const val ORIGINAL_AT_RISK = "Original at risk"
    const val NOT_REPLACED = "Not replaced"

    fun of(item: BatchVideoItem): String {
        if (isAtRisk(item)) return ORIGINAL_AT_RISK
        when (item.status) {
            BatchItemStatus.Replaced -> return "Replaced"
            BatchItemStatus.SavedCopy -> return if (item.copySaved == true) "Copy saved" else NOT_REPLACED
            else -> Unit
        }
        item.terminalResult?.let { return it.badge }
        return when {
            item.status == BatchItemStatus.Skipped || item.isAlreadyCompressed -> "Skipped"
            item.status == BatchItemStatus.Compressing ->
                item.phaseFraction?.takeIf { item.phase.hasFraction }?.let { "${item.phase.label} ${(it * 100f).toInt()}%" }
                    ?: item.phase.label
            item.status == BatchItemStatus.Done -> "Copy ready"
            item.status == BatchItemStatus.Failed -> "Failed"
            item.status == BatchItemStatus.Cancelled -> BatchTerminalResult.CANCELLED.badge
            else -> "Ready"
        }
    }

    /** Whether the badge is drawn as an error: a failure, an original at risk, or no copy where one was due. */
    fun isAlarming(item: BatchVideoItem): Boolean = isAtRisk(item) || isFailed(item) || isNotReplacedAndNotSaved(item)

    /** A replacement failed and its rollback could not be confirmed: the original may be incomplete. */
    fun isAtRisk(item: BatchVideoItem): Boolean =
        item.replacementOutcome == ReplacementOutcome.AT_RISK_ORIGINAL_PRESERVED ||
            item.replacementOutcome == ReplacementOutcome.AT_RISK_RECOVERY_RETAINED

    /** The encode itself failed. */
    fun isFailed(item: BatchVideoItem): Boolean = item.terminalResult?.isFailure == true || item.status == BatchItemStatus.Failed

    /** A replacement was asked for and not made, and the output was not saved as a copy in its place. */
    fun isNotReplacedAndNotSaved(item: BatchVideoItem): Boolean = item.status == BatchItemStatus.SavedCopy && item.copySaved != true
}

/**
 * The result block's first line. A row's terminal result is the encode's, and it is settled before a
 * replacement runs: on its own it read "Compressed", in the colour of a success, under a badge that
 * said the original was at risk. When a replacement was asked for and did not happen the line says
 * so, and it is drawn as a success only on a row whose badge is not an alarm. Null for a row without
 * a result, and where the line would only repeat the badge ("Failed").
 */
object OutcomeLine {

    fun of(item: BatchVideoItem): OriginalStatus.Line? {
        val terminal = item.terminalResult ?: return null
        // The badge says it, and [OwnOutputText] says how the app knows.
        if (terminal == BatchTerminalResult.SKIPPED_ALREADY_COMPRESSED) return null
        val text = when {
            terminal.isFailure -> terminal.label
            StatusLabel.isAtRisk(item) -> "${terminal.label}, but replacing the original failed"
            StatusLabel.isNotReplacedAndNotSaved(item) -> "${terminal.label}, but the original was not replaced"
            else -> terminal.label
        }
        if (text == StatusLabel.of(item)) return null
        return OriginalStatus.Line(text, if (StatusLabel.isAlarming(item)) OriginalStatus.Tone.WARNING else OriginalStatus.Tone.DONE)
    }
}

/**
 * A row's sizes. While a video is worked on: the size expected, and the finished copy's once there
 * is one. The file being written is not shown: the muxer reserves room ahead and gives it back when it
 * closes the file, so its length ran past the estimate and then dropped (Dec 8 2026 recording).
 */
object SizeText {

    /** "Original: 1920x1080 • 29.97 fps • 95.4 MiB". The rate was cut to a whole number, so 29.97 read "29fps". */
    fun original(item: BatchVideoItem): String {
        val fps = item.originalFps
        val rate = if (!fps.isFinite() || fps <= 0f) null else {
            val text = String.format(Locale.US, "%.2f", fps)
            "${if (text.contains('.')) text.trimEnd('0').trimEnd('.') else text} fps"
        }
        return "Original: " + listOfNotNull("${item.originalWidth}x${item.originalHeight}", rate, bytes(item.originalSize)).joinToString(" • ")
    }

    fun active(item: BatchVideoItem): String {
        val copy = item.candidateOutputSize
        if (copy > 0L) return "Finished copy: ${bytes(copy)}, ${difference(item.originalSize, copy)}; not accepted yet"
        if (item.targetOutputSize <= 0L) return "No size estimate yet"
        return "About ${bytes(item.targetOutputSize)} expected" + if (item.estimateIsProvisional) " (before measuring)" else ""
    }

    /** Null for a video that has no new file: an original beside itself is not a before and an after. */
    fun beforeAfter(item: BatchVideoItem): String? {
        if (item.outputSize <= 0L || !BatchTally.hasNewFile(item)) return null
        val change = difference(item.originalSize, item.outputSize)
        // A size reduction is not freed space: the original may still sit beside this output.
        val note = if (item.terminalResult?.countsAsRealCompression == true) "" else " (not a compression)"
        return "${bytes(item.originalSize)} → ${bytes(item.outputSize)}, $change$note"
    }

    /**
     * What became of a re-encode that was finished, or not, and then not used. A copy that is not
     * smaller is ruled out by that alone; [reason], whatever else was wrong, stays in the record.
     */
    fun discardedCopy(sourceBytes: Long, copyBytes: Long?, reason: String): String =
        if (copyBytes != null && copyBytes > 0L) {
            val why = if (sourceBytes in 1..copyBytes) "it is not smaller than the original" else reason
            "A finished copy of ${bytes(copyBytes)} (${difference(sourceBytes, copyBytes)}) was discarded: $why."
        } else {
            "The re-encode could not be used: $reason."
        }

    /** A size as the batch screen shows it, on a row and in the totals. Some clips are a few hundred KiB. */
    fun bytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val kib = 1024.0
        return when {
            safe >= kib * kib * kib -> String.format(Locale.US, "%.2f GiB", safe / (kib * kib * kib))
            safe >= kib * kib -> String.format(Locale.US, "%.1f MiB", safe / (kib * kib))
            safe >= kib -> String.format(Locale.US, "%.1f KiB", safe / kib)
            else -> "$safe B"
        }
    }

    private fun difference(from: Long, to: Long): String =
        if (from <= 0L || from == to) "the same size"
        else "${percent(kotlin.math.abs(to - from), from)} ${if (to < from) "smaller" else "larger"}"

    /** Rounded down, so a saving is never overstated; to a tenth below 10 %. */
    fun percent(part: Long, whole: Long): String {
        val tenths = part * 1000L / whole
        return if (tenths >= 100L) "${tenths / 10}%" else String.format(Locale.US, "%.1f%%", tenths / 10.0)
    }
}

/** What the source file says about itself; null when it says nothing, which is most downloaded videos. */
object MetadataLine {
    /** For the batch as a whole; null when no selected video says when or where it was recorded. */
    fun found(items: List<BatchVideoItem>): String? {
        val dates = items.count { it.metadataSnapshot.hasDate }
        val locations = items.count { it.metadataSnapshot.hasLocation }
        if (dates == 0 && locations == 0) return null
        return "Of ${items.size} source file${if (items.size == 1) "" else "s"}, $dates ${if (dates == 1) "has" else "have"} a date and " +
            "$locations ${if (locations == 1) "has" else "have"} a location. New files follow your metadata privacy setting."
    }

    fun of(snapshot: VideoMetadataSnapshot): String? = listOfNotNull(
        snapshot.dateDiagnosticLabel.takeIf { snapshot.hasDate },
        "location".takeIf { snapshot.hasLocation }
    ).takeIf { it.isNotEmpty() }?.joinToString(" and ", prefix = "Source metadata: ")
}

/** The batch's settings in one line, for when the card that changes them is folded. */
object SettingsLine {
    const val LOCKED = "These settings are fixed while a batch runs. They can be changed when it ends or is stopped."

    fun of(state: BatchCompressorUiState): String = listOfNotNull(
        RecommendationPreview.qualityName(state.qualityPreset),
        "fast search".takeIf { state.qualityPreset == BatchQualityPreset.ORIGINAL.label && !state.exhaustivePerceptualLossless },
        "codec ${state.codecOption}",
        // Only the lossy presets may cap it; in the others the choice is locked to the source's own.
        "frame rate ${state.frameRateOption}".takeIf { state.frameRateOption != BatchFrameRateOption.ORIGINAL.label },
        state.metadataPrivacyMode.replaceFirstChar { it.lowercase() },
        "${state.thermalMode.lowercase()} cooling, ${state.cooldownSeconds} s between videos",
        if (state.replaceOriginals) "originals are replaced" else "originals are kept"
    ).joinToString(" • ") + if (state.isCompressing) ". Fixed while the batch runs." else ""
}

/** What was selected, before a run has done anything with it. */
object SelectionText {
    fun of(items: List<BatchVideoItem>): String {
        val leftOut = items.count { it.isAlreadyCompressed }
        return when {
            items.isEmpty() -> "No readable videos found."
            leftOut == 0 -> "Ready: ${items.size} video${if (items.size == 1) "" else "s"} selected."
            items.size == 1 -> "This video is already compressed, so it is left out."
            leftOut == items.size -> "All ${items.size} selected videos are already compressed, so they are left out."
            else -> "Ready: ${items.size} videos selected, $leftOut of them already compressed and left out."
        }
    }
}

/** The main button, named for what it does to the videos on screen as they stand. */
object StartButtonText {
    fun of(state: BatchCompressorUiState): String {
        val count = state.compressibleCount
        return when {
            count == 0 -> "Nothing to compress"
            state.stoppedRun != null -> "Start over with all $count"
            state.startsWithTheRest -> "Compress the ${state.remainingCount} not done yet"
            state.items.any { !it.isAlreadyCompressed && it.terminalResult != null && !BatchResume.isSettled(it) } -> "Compress all $count again"
            else -> "Compress $count video${if (count == 1) "" else "s"}"
        }
    }

    /** Why the button does nothing, when it does; null while it has something to do. */
    fun whyNothing(state: BatchCompressorUiState): String? = when {
        state.compressibleCount > 0 -> null
        state.items.all { it.isAlreadyCompressed } ->
            "This app already compressed ${if (state.items.size == 1) "this video" else "all of these videos"}. To compress one again anyway, say so in its row."
        else -> "Every video here has been dealt with. Select others to go on."
    }
}

/** What a row says about a video that is one of this app's own outputs, and the choice it offers. */
object OwnOutputText {
    fun of(item: BatchVideoItem): String? = item.ownOutput?.let { own ->
        when {
            item.isAlreadyCompressed -> "${own.note} Left out, because each further round of compression loses a little more."
            item.terminalResult == null -> "${own.note} You chose to compress it again, which loses a little more."
            else -> own.note
        }
    }

    /** Only a video that no run has worked on can be taken in or left out. */
    fun canChoose(item: BatchVideoItem): Boolean = item.ownOutput != null && (item.isAlreadyCompressed || BatchResume.isUntried(item))

    fun choice(item: BatchVideoItem): String = if (item.isAlreadyCompressed) "Compress it again anyway" else "Leave it out after all"
}

/** Asking before copies that exist only inside the app are lost with the list that shows them. */
data class UnsavedCopiesText(val title: String, val body: String, val proceed: String) {
    enum class Action { START_OVER, CLEAR, SELECT_OTHERS }

    companion object {
        fun of(count: Int, action: Action): UnsavedCopiesText {
            val copies = if (count == 1) "1 finished copy is" else "$count finished copies are"
            val them = if (count == 1) "it" else "them"
            val what = when (action) {
                Action.START_OVER -> "Starting over makes every video again and deletes"
                Action.CLEAR -> "Clearing the batch deletes"
                Action.SELECT_OTHERS -> "Opening other videos deletes"
            }
            return UnsavedCopiesText(
                title = if (count == 1) "Save the finished copy first?" else "Save the $count finished copies first?",
                body = "$copies only inside the app, not in your gallery yet. $what $them. Your originals are not affected.",
                proceed = if (count == 1) "Delete the copy" else "Delete $count copies"
            )
        }
    }
}

/**
 * What the batch says above the list when it ends. A failed replacement is not a failed item (its
 * encode succeeded), so a count of failures alone let a batch that put an original at risk end
 * "Finished N outputs" with no warning: the only notice was on that item's row, wherever in the
 * list it was. The warning counts every row whose badge is an alarm ([StatusLabel.isAlarming]),
 * each once, the originals at risk first.
 */
object BatchEndNotice {

    /** Every video under the words its row shows. The total is a size reduction, not space saved ([AcceptedReduction]). */
    fun finished(items: List<BatchVideoItem>): String {
        val tally = BatchTally.of(items)
        val total = when {
            tally.compressed == 0 -> " No video was made smaller."
            tally.compressed == 1 -> " The compressed one is ${SizeText.bytes(tally.smallerBytes)} smaller than its original."
            else -> " The compressed ones are ${SizeText.bytes(tally.smallerBytes)} smaller than their originals."
        }
        return "Finished ${items.size} video${if (items.size == 1) "" else "s"}: ${tally.breakdown}.$total"
    }

    fun warning(items: List<BatchVideoItem>): String? {
        val (atRisk, others) = items.partition(StatusLabel::isAtRisk)
        val (failed, rest) = others.partition(StatusLabel::isFailed)
        val notReplaced = rest.count(StatusLabel::isNotReplacedAndNotSaved)
        val heldInApp = atRisk.count { it.replacementOutcome == ReplacementOutcome.AT_RISK_RECOVERY_RETAINED }
        val parts = buildList {
            if (atRisk.size == 1) {
                add("1 original may be incomplete after a failed replacement: see the item marked \"${StatusLabel.ORIGINAL_AT_RISK}\" for where its intact copy is.")
            } else if (atRisk.size > 1) {
                add("${atRisk.size} originals may be incomplete after a failed replacement: see the items marked \"${StatusLabel.ORIGINAL_AT_RISK}\" for where their intact copies are.")
            }
            // Only the app holds these: clearing its storage would delete the last intact original.
            if (heldInApp == 1) add("An intact copy is held inside the app, so do not clear the app's storage.")
            else if (heldInApp > 1) add("$heldInApp intact copies are held inside the app, so do not clear the app's storage.")
            if (failed.isNotEmpty()) add("${failed.size} item${if (failed.size == 1) "" else "s"} failed. Tap each item for details.")
            // What became of each original is its row's to say: untouched, or restored after a failed write.
            if (notReplaced == 1) {
                add("1 original was not replaced and its output was not saved as a copy either: see the item marked \"${StatusLabel.NOT_REPLACED}\".")
            } else if (notReplaced > 1) {
                add("$notReplaced originals were not replaced and their outputs were not saved as copies either: see the items marked \"${StatusLabel.NOT_REPLACED}\".")
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    /**
     * The message of a batch stopped by an unhandled failure. It still owes the warning about the
     * rows it finished; [existing] is a message already on screen, kept as it is.
     */
    fun stopped(items: List<BatchVideoItem>, existing: String?, cause: String): String {
        val message = existing ?: "Batch stopped: $cause"
        val warning = warning(items) ?: return message
        return if (message.startsWith(warning)) message else "$warning $message"
    }
}

/**
 * What applying a recommendation would change, for the whole batch. The recommendation is shown on
 * one item but its settings are the batch's, and some of them leave Perceptually Lossless or cap the
 * frame rate; the user is shown each change before it is made. Its savings and risk figures are
 * rules of thumb about the kind of clip, not measurements of this file.
 */
data class RecommendationPreview(
    val changes: List<String>,
    val leavesPerceptuallyLossless: Boolean,
    val capsFrameRate: Boolean
) {
    val changesAnything: Boolean get() = changes.isNotEmpty()

    companion object {
        fun of(recommendation: CompressionRecommendation, quality: String, codec: String, frameRate: String): RecommendationPreview {
            val changes = mutableListOf<String>()
            if (recommendation.qualityPreset != quality) {
                changes += "Quality: ${qualityName(quality)} → ${qualityName(recommendation.qualityPreset)}"
            }
            if (recommendation.codecOption != codec) changes += "Codec: $codec → ${recommendation.codecOption}"
            val caps = recommendation.frameRateOption != frameRate && recommendation.frameRateOption != BatchFrameRateOption.ORIGINAL.label
            if (recommendation.frameRateOption != frameRate) {
                changes += "Frame rate: $frameRate → ${recommendation.frameRateOption}" + if (caps) " (frames are dropped)" else ""
            }
            return RecommendationPreview(
                changes = changes,
                leavesPerceptuallyLossless = quality == BatchQualityPreset.ORIGINAL.label && recommendation.qualityPreset != quality,
                capsFrameRate = caps
            )
        }

        /** The preset's name, with "lossy" on every preset that is. */
        fun qualityName(label: String): String = when (label) {
            BatchQualityPreset.ORIGINAL.label -> "Perceptually Lossless"
            BatchQualityPreset.REMUX_ONLY.label -> "Remux Only (no re-encode)"
            else -> "$label (lossy)"
        }

        /** How the static figures are labelled wherever they are shown. */
        fun estimateLine(recommendation: CompressionRecommendation): String =
            "Rule-of-thumb estimate for this kind of clip, not measured: about ${recommendation.expectedSavings} smaller, " +
                "${recommendation.qualityRisk.lowercase(Locale.US)} quality risk"
    }
}
