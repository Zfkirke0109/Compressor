package compress.joshattic.us

import android.net.Uri

/** A run that ended before all its videos were done, as the screen offers it back. */
data class StoppedRun(
    val batchId: String,
    val cause: BatchStopCause,
    /** Why, in words. More exact than [cause] when Android says why it closed the app. */
    val explanation: String = cause.explanation
)

/** How a replacement that the process died in turned out. */
internal enum class InterruptedReplacement {
    /** The file holds the verified output. */
    COMPLETED,
    /** The file still holds the original. */
    NOT_MADE,
    /** The file may be incomplete; the original's bytes were saved to the gallery. */
    ORIGINAL_PRESERVED,
    /** The file may be incomplete; the original's bytes are held inside the app. */
    ORIGINAL_HELD;

    companion object {
        /**
         * @param verdict what the rollback copy's own journal settled, when one was found.
         * @param fileBytes the file's length now, null when it cannot be read. It decides only when
         *   no rollback copy was left: the process died before one was made or after it was no
         *   longer needed, and an accepted output is always smaller than its source.
         */
        fun of(verdict: InterruptedReplacement?, sourceBytes: Long, outputBytes: Long, fileBytes: Long?): InterruptedReplacement =
            verdict ?: if (outputBytes in 1 until sourceBytes && fileBytes == outputBytes) COMPLETED else NOT_MADE
    }
}

/**
 * Between the rows on screen and the journal: what a run writes down, and what a later process
 * makes of it. Pure, apart from carrying [Uri]s about.
 */
internal object BatchResume {

    /**
     * How often the process may die on one video before it is left out. Once proves nothing (the app
     * was swiped away, or Android wanted the memory). Twice on the same video, and resuming
     * would most likely end the same way, at the same place, every time.
     */
    const val MAX_INTERRUPTIONS = 2

    const val SET_ASIDE_MESSAGE =
        "Left out: the app closed $MAX_INTERRUPTIONS times while working on this video. Select it on its own to try again."
    const val UNREADABLE_MESSAGE =
        "This video can no longer be opened: its access ended with the app, or the file was moved. Select it again to compress it."
    const val COPY_LOST_MESSAGE = "Its copy was removed before it was saved, so it has to be made again."

    /** Whether a resumed run still has this video to do. */
    fun isRemaining(item: BatchVideoItem): Boolean =
        !item.isAlreadyCompressed && (item.terminalResult == null || item.terminalResult == BatchTerminalResult.CANCELLED) &&
            item.status != BatchItemStatus.Failed && item.status != BatchItemStatus.Skipped

    /** Whether no run has got to this video yet. */
    fun isUntried(item: BatchVideoItem): Boolean = !item.isAlreadyCompressed && item.terminalResult == null &&
        item.status == BatchItemStatus.Pending

    /**
     * Whether this row's file is no longer the video the row describes: its original was replaced, or
     * was being replaced when that failed. A new run leaves the row as it is. On Dec 8 2026 one that
     * did not encoded a replaced file again under the size and bitrate of the original it no longer
     * was. Selected again, the file is read afresh and known for one of the app's own.
     */
    fun isSettled(item: BatchVideoItem): Boolean = item.status == BatchItemStatus.Replaced || StatusLabel.isAtRisk(item)

    /** The row's result as the journal keeps it; null while there is none. A cancelled video has none. */
    fun resultOf(item: BatchVideoItem): JournaledResult? =
        if (item.terminalResult == null || item.terminalResult == BatchTerminalResult.CANCELLED) null else JournaledResult(
            status = item.status,
            terminal = item.terminalResult,
            outputBytes = item.outputSize,
            outputPath = item.outputPath,
            outputMode = item.outputMode,
            message = item.message,
            replacementOutcome = item.replacementOutcome,
            copySaved = item.copySaved,
            galleryCopySaved = item.galleryCopySaved,
            measuredQuality = item.measuredQuality
        )

    fun journaled(batchId: String, settings: Map<String, String>, items: List<BatchVideoItem>, stop: BatchStopCause?): JournaledRun =
        JournaledRun(
            batchId = batchId,
            settings = settings,
            videos = items.map { item ->
                JournaledVideo(
                    uri = item.sourceUri.toString(),
                    name = item.originalName,
                    sourceBytes = item.originalSize,
                    width = item.originalWidth,
                    height = item.originalHeight,
                    fps = item.originalFps,
                    durationMs = item.durationMs,
                    alreadyCompressed = item.isAlreadyCompressed,
                    ownOutput = item.ownOutput,
                    interruptions = item.interruptions,
                    result = if (item.isAlreadyCompressed) null else resultOf(item)
                )
            },
            stop = stop
        )

    /**
     * Whether a share was taken in before and must not be loaded again over its results.
     *
     * @param isReplay Android is showing a screen again with the intent it was first opened with.
     * @param handledHere this process took a share in already.
     * @param runOnDisk a run was on disk when this process started: the share it came from is in it.
     */
    fun shareWasConsumed(isReplay: Boolean, handledHere: Boolean, runOnDisk: Boolean): Boolean =
        isReplay && (handledHere || runOnDisk)

    /** Whether a journal still has something the user would miss: videos to do, or copies only the app holds. */
    fun isWorthRestoring(run: JournaledRun, outputExists: (String) -> Boolean): Boolean =
        (run.stop != null && run.videos.any { !it.alreadyCompressed && it.result == null }) ||
            run.interruptedReplacement != null ||
            run.videos.any { it.result?.isUnsavedCopy == true && outputExists(it.result.outputPath!!) }

    /**
     * One journaled video as a row again.
     *
     * @param source the file as it reads now; null when it cannot be opened.
     * @param replacement set only for the video whose original was being replaced when the process died.
     * @param outputUri the output's address, for a row whose output still exists.
     */
    fun row(
        video: JournaledVideo,
        uri: Uri,
        source: BatchVideoItem?,
        outputExists: (String) -> Boolean,
        outputUri: (String) -> Uri?,
        replacement: Pair<InterruptedReplacement, JournaledResult>? = null
    ): BatchVideoItem {
        // The journal's figures describe the file as it was selected: a replaced original is now its output.
        val base = (source ?: blank(uri, video)).copy(
            originalName = video.name.ifBlank { source?.originalName ?: "" },
            originalSize = video.sourceBytes,
            originalWidth = video.width,
            originalHeight = video.height,
            originalFps = video.fps,
            durationMs = video.durationMs,
            ownOutput = video.ownOutput,
            interruptions = video.interruptions
        )
        if (replacement != null) {
            val (how, planned) = replacement
            when (how) {
                InterruptedReplacement.COMPLETED ->
                    return withResult(base, planned.copy(status = BatchItemStatus.Replaced, message = "Replaced the original. The app closed just after."), outputExists, outputUri)
                InterruptedReplacement.ORIGINAL_PRESERVED, InterruptedReplacement.ORIGINAL_HELD ->
                    return withResult(
                        base,
                        planned.copy(
                            status = BatchItemStatus.SavedCopy,
                            message = "The app closed while this original was being replaced.",
                            replacementOutcome = if (how == InterruptedReplacement.ORIGINAL_PRESERVED) {
                                ReplacementOutcome.AT_RISK_ORIGINAL_PRESERVED
                            } else {
                                ReplacementOutcome.AT_RISK_RECOVERY_RETAINED
                            }
                        ),
                        outputExists, outputUri
                    )
                InterruptedReplacement.NOT_MADE -> Unit
            }
        }
        val result = video.result
        return when {
            video.alreadyCompressed -> alreadyCompressed(base)
            // A copy the system reclaimed before it was saved is gone: the video is not done.
            result != null && result.isUnsavedCopy && !outputExists(result.outputPath!!) -> pending(base, source, COPY_LOST_MESSAGE)
            result != null -> withResult(base, result, outputExists, outputUri)
            video.interruptions >= MAX_INTERRUPTIONS -> failed(base, SET_ASIDE_MESSAGE)
            else -> pending(base, source, null)
        }
    }

    private fun pending(base: BatchVideoItem, source: BatchVideoItem?, message: String?): BatchVideoItem = when {
        source == null -> failed(base, UNREADABLE_MESSAGE)
        // A different file under the same address was never selected. Its own figures, and a fresh start.
        source.originalSize != base.originalSize -> source.copy(message = "This file has changed since the run started.")
        else -> base.copy(message = message)
    }

    private fun failed(base: BatchVideoItem, message: String) =
        base.copy(status = BatchItemStatus.Failed, terminalResult = BatchTerminalResult.FAILED, progress = 1f, message = message)

    /** One of this app's own outputs, left out of the run. What it is, is in [BatchVideoItem.ownOutput]. */
    fun alreadyCompressed(item: BatchVideoItem): BatchVideoItem = item.copy(
        isAlreadyCompressed = true,
        status = BatchItemStatus.Skipped,
        progress = 1f,
        targetOutputSize = 0L,
        recommendation = null,
        terminalResult = BatchTerminalResult.SKIPPED_ALREADY_COMPRESSED,
        message = null
    )

    /** The same video in the run after all, because the user asked for it. */
    fun takenIn(item: BatchVideoItem): BatchVideoItem = item.copy(
        isAlreadyCompressed = false, status = BatchItemStatus.Pending, progress = 0f, terminalResult = null, message = null
    )

    private fun withResult(
        base: BatchVideoItem,
        result: JournaledResult,
        outputExists: (String) -> Boolean,
        outputUri: (String) -> Uri?
    ): BatchVideoItem {
        val path = result.outputPath?.takeIf(outputExists)
        return base.copy(
            status = result.status,
            progress = 1f,
            phase = ItemPhase.ENDED,
            terminalResult = result.terminal,
            outputPath = path,
            outputUri = path?.let(outputUri),
            outputSize = result.outputBytes,
            outputMode = result.outputMode,
            message = result.message,
            replacementOutcome = result.replacementOutcome,
            copySaved = result.copySaved,
            galleryCopySaved = result.galleryCopySaved,
            measuredQuality = result.measuredQuality
        )
    }

    private fun blank(uri: Uri, video: JournaledVideo) = BatchVideoItem(
        sourceUri = uri, originalName = video.name, originalSize = video.sourceBytes,
        originalWidth = video.width, originalHeight = video.height, originalBitrate = 0,
        originalAudioBitrate = 0, originalFps = video.fps, durationMs = video.durationMs
    )

    // -- Settings -----------------------------------------------------------------------------

    /** What the run was asked to do, so the videos left are treated like the ones already done. */
    fun settingsOf(state: BatchCompressorUiState): Map<String, String> = linkedMapOf(
        "quality" to state.qualityPreset,
        "frameRate" to state.frameRateOption,
        "codec" to state.codecOption,
        "metadataPrivacy" to state.metadataPrivacyMode,
        "exhaustive" to state.exhaustivePerceptualLossless.toString(),
        "thermalMode" to state.thermalMode,
        "cooldownSeconds" to state.cooldownSeconds.toString(),
        "replaceOriginals" to state.replaceOriginals.toString(),
        "backupBeforeReplace" to state.backupBeforeReplace.toString(),
        "shizukuFallback" to state.useShizukuFallback.toString()
    )

    /**
     * [state] with a run's settings back in place. Each one is taken only if this build still
     * offers it. A missing answer never turns replacement on, and never turns its backup off.
     */
    fun withSettings(state: BatchCompressorUiState, settings: Map<String, String>): BatchCompressorUiState = state.copy(
        qualityPreset = settings["quality"]?.takeIf { v -> BatchQualityPreset.entries.any { it.label == v } } ?: state.qualityPreset,
        frameRateOption = settings["frameRate"]?.takeIf { v -> BatchFrameRateOption.entries.any { it.label == v } } ?: state.frameRateOption,
        codecOption = settings["codec"]?.takeIf { v -> BatchCodecOption.entries.any { it.label == v } } ?: state.codecOption,
        metadataPrivacyMode = settings["metadataPrivacy"]?.takeIf { v -> MetadataPrivacyMode.entries.any { it.label == v } } ?: state.metadataPrivacyMode,
        exhaustivePerceptualLossless = settings["exhaustive"]?.toBooleanStrictOrNull() ?: state.exhaustivePerceptualLossless,
        thermalMode = settings["thermalMode"]?.takeIf { v -> ThermalBatchMode.entries.any { it.label == v } } ?: state.thermalMode,
        cooldownSeconds = settings["cooldownSeconds"]?.toIntOrNull()?.coerceIn(0, 60) ?: state.cooldownSeconds,
        replaceOriginals = settings["replaceOriginals"] == "true",
        backupBeforeReplace = settings["backupBeforeReplace"] != "false",
        useShizukuFallback = settings["shizukuFallback"] == "true",
        selectedPreset = null
    )
}
