package compress.joshattic.us

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a later process makes of the run an earlier one left behind. */
class BatchResumeTest {

    private val uri = TestUris.named("content://v/1")
    private val out = "/cache/a_Compressed.mp4"

    private fun item(name: String = "clip.mp4", bytes: Long = 1_000_000L) = BatchVideoItem(
        sourceUri = uri, originalName = name, originalSize = bytes, originalWidth = 1920, originalHeight = 1080,
        originalBitrate = 8_000_000, originalAudioBitrate = 128_000, originalFps = 30f, durationMs = 60_000L,
        sourceVideoMime = "video/avc"
    )

    private fun done(terminal: BatchTerminalResult, status: BatchItemStatus = BatchItemStatus.Done, path: String? = null) =
        item().copy(status = status, terminalResult = terminal, outputPath = path, outputSize = if (path == null) 0L else 600_000L)

    private fun journaled(item: BatchVideoItem) =
        BatchResume.journaled("batch_1", emptyMap(), listOf(item), BatchStopCause.PROCESS_ENDED).videos.single()

    private fun row(
        video: JournaledVideo,
        source: BatchVideoItem? = item(),
        exists: Boolean = true,
        replacement: Pair<InterruptedReplacement, JournaledResult>? = null
    ) = BatchResume.row(video, uri, source, { exists }, { TestUris.named("file://$it") }, replacement)

    @Test
    fun onlyVideosWithoutAResultAreLeftToDo() {
        assertTrue(BatchResume.isRemaining(item()))
        assertTrue(BatchResume.isRemaining(item().copy(status = BatchItemStatus.Compressing)))
        assertTrue(BatchResume.isRemaining(done(BatchTerminalResult.CANCELLED, BatchItemStatus.Cancelled)))
        for (terminal in BatchTerminalResult.entries.filter { it != BatchTerminalResult.CANCELLED }) {
            assertFalse(terminal.name, BatchResume.isRemaining(done(terminal)))
        }
        assertFalse(BatchResume.isRemaining(BatchResume.alreadyCompressed(item())))
    }

    @Test
    fun aRowReadsTheSameAfterARestart() {
        val rows = listOf(
            done(BatchTerminalResult.TRANSCODED_SMALLER, path = out).copy(message = "HEVC", outputMode = "Perceptually Lossless"),
            done(BatchTerminalResult.TRANSCODED_SMALLER, BatchItemStatus.Replaced, out).copy(replacementOutcome = "replaced"),
            done(BatchTerminalResult.LOSSY_SMALLER, BatchItemStatus.SavedCopy, out).copy(copySaved = true),
            done(BatchTerminalResult.SKIPPED_WOULD_DEGRADE, BatchItemStatus.Skipped).copy(message = "Kept", measuredQuality = "Closest try: 94.1"),
            done(BatchTerminalResult.KEPT_NOT_MEASURED),
            done(BatchTerminalResult.FAILED, BatchItemStatus.Failed),
            BatchResume.alreadyCompressed(item().copy(ownOutput = OwnOutput.NAMED))
        )
        for (before in rows) {
            val after = row(journaled(before))
            fun facts(r: BatchVideoItem) = listOf(
                r.status, r.terminalResult, r.outputPath, r.outputSize, r.outputMode, r.message, r.replacementOutcome,
                r.copySaved, r.galleryCopySaved, r.originalSize, r.isAlreadyCompressed, r.ownOutput, r.measuredQuality
            )
            assertEquals(facts(before), facts(after))
            assertEquals(StatusLabel.of(before), StatusLabel.of(after))
            assertFalse(BatchResume.isRemaining(after))
        }
    }

    @Test
    fun askingForAnOwnOutputToBeCompressedAgainOutlivesTheProcess() {
        val asked = BatchResume.takenIn(BatchResume.alreadyCompressed(item().copy(ownOutput = OwnOutput.NAMED)))
        // Not looked up again on the way back, which would leave it out a second time.
        val after = row(journaled(asked))
        assertTrue(BatchResume.isRemaining(after))
        assertEquals(OwnOutput.NAMED, after.ownOutput)
    }

    @Test
    fun aRowWhoseFileIsNoLongerItsOriginalIsNotStartedOver() {
        assertTrue(BatchResume.isSettled(done(BatchTerminalResult.TRANSCODED_SMALLER, BatchItemStatus.Replaced)))
        for (outcome in listOf(ReplacementOutcome.AT_RISK_ORIGINAL_PRESERVED, ReplacementOutcome.AT_RISK_RECOVERY_RETAINED)) {
            assertTrue(outcome, BatchResume.isSettled(done(BatchTerminalResult.TRANSCODED_SMALLER, BatchItemStatus.SavedCopy).copy(replacementOutcome = outcome)))
        }
        // Everything else still has its original, a refused replacement included.
        assertFalse(BatchResume.isSettled(item()))
        assertFalse(BatchResume.isSettled(done(BatchTerminalResult.TRANSCODED_SMALLER, path = out)))
        assertFalse(BatchResume.isSettled(done(BatchTerminalResult.TRANSCODED_SMALLER, BatchItemStatus.SavedCopy, out).copy(copySaved = true)))
        // The run that starts over goes by this, and never touches such a row.
        val model = Media3Host.inModule("src/main/java/compress/joshattic/us/BatchCompressorViewModel.kt").readText()
        assertTrue(model.contains("if (item.isAlreadyCompressed || BatchResume.isSettled(item) || (onlyRemaining && !BatchResume.isRemaining(item))) {"))
    }

    @Test
    fun aVideoThatWasNeverDoneIsReadyToBeDone() {
        for (before in listOf(item(), item().copy(status = BatchItemStatus.Compressing), done(BatchTerminalResult.CANCELLED, BatchItemStatus.Cancelled))) {
            val after = row(journaled(before))
            assertEquals(BatchItemStatus.Pending, after.status)
            assertNull(after.terminalResult)
            assertTrue(BatchResume.isRemaining(after))
            // What only the file can say is read from it again.
            assertEquals("video/avc", after.sourceVideoMime)
        }
    }

    @Test
    fun aVideoWhoseAccessEndedWithTheAppSaysHowToGoOn() {
        val after = row(journaled(item("mine.mp4")), source = null)
        assertEquals(BatchItemStatus.Failed, after.status)
        assertEquals(BatchResume.UNREADABLE_MESSAGE, after.message)
        assertEquals("mine.mp4", after.originalName)
        assertFalse(BatchResume.isRemaining(after))
        // Its result, if it has one, does not depend on reading it again.
        assertEquals(BatchTerminalResult.TRANSCODED_SMALLER, row(journaled(done(BatchTerminalResult.TRANSCODED_SMALLER, path = out)), source = null).terminalResult)
    }

    @Test
    fun aVideoTheAppDiesOnTwiceIsLeftOutInsteadOfStoppingEveryRunThere() {
        val once = journaled(item()).copy(interruptions = 1)
        assertTrue(BatchResume.isRemaining(row(once)))
        assertEquals(1, row(once).interruptions)
        val twice = row(once.copy(interruptions = BatchResume.MAX_INTERRUPTIONS))
        assertFalse(BatchResume.isRemaining(twice))
        assertEquals(BatchResume.SET_ASIDE_MESSAGE, twice.message)
    }

    @Test
    fun aCopyTheSystemReclaimedBeforeItWasSavedIsMadeAgain() {
        val copy = journaled(done(BatchTerminalResult.TRANSCODED_SMALLER, path = out))
        val lost = row(copy, exists = false)
        assertTrue(BatchResume.isRemaining(lost))
        assertEquals(BatchResume.COPY_LOST_MESSAGE, lost.message)
        assertNull(lost.outputPath)
        // One already in the gallery is done, whatever became of the app's own copy of it.
        val saved = row(copy.copy(result = copy.result!!.copy(galleryCopySaved = true)), exists = false)
        assertEquals(BatchTerminalResult.TRANSCODED_SMALLER, saved.terminalResult)
        assertNull("nothing left to share from", saved.outputPath)
    }

    @Test
    fun aDifferentFileUnderTheSameAddressStartsFresh() {
        val after = row(journaled(item(bytes = 5_000L)), source = item(bytes = 9_000L))
        assertEquals(9_000L, after.originalSize)
        assertTrue(BatchResume.isRemaining(after))
    }

    @Test
    fun aReplacementTheProcessDiedInIsSettledByWhatIsInTheFile() {
        val planned = checkNotNull(BatchResume.resultOf(done(BatchTerminalResult.TRANSCODED_SMALLER, path = out)))
        val video = journaled(item()).copy(interruptions = 1)

        val completed = row(video, source = item(bytes = 600_000L), replacement = InterruptedReplacement.COMPLETED to planned)
        assertEquals("Replaced", StatusLabel.of(completed))
        assertEquals("the size of the original, not of what replaced it", 1_000_000L, completed.originalSize)
        assertEquals(600_000L, completed.outputSize)

        assertTrue("still the original: do it again", BatchResume.isRemaining(row(video, replacement = InterruptedReplacement.NOT_MADE to planned)))

        val preserved = row(video, replacement = InterruptedReplacement.ORIGINAL_PRESERVED to planned)
        val held = row(video, replacement = InterruptedReplacement.ORIGINAL_HELD to planned)
        for (atRisk in listOf(preserved, held)) {
            assertEquals(StatusLabel.ORIGINAL_AT_RISK, StatusLabel.of(atRisk))
            assertFalse("a damaged file must not be compressed", BatchResume.isRemaining(atRisk))
        }
        assertTrue(OriginalStatus.describe(preserved, true).text.contains("saved to the gallery"))
        assertTrue(OriginalStatus.describe(held, true).text.contains("held inside the app"))
    }

    @Test
    fun withoutARollbackCopyTheFilesLengthDecides() {
        fun of(verdict: InterruptedReplacement?, fileBytes: Long?, output: Long = 600L) =
            InterruptedReplacement.of(verdict, sourceBytes = 1_000L, outputBytes = output, fileBytes = fileBytes)
        assertEquals(InterruptedReplacement.COMPLETED, of(null, 600L))
        assertEquals(InterruptedReplacement.NOT_MADE, of(null, 1_000L))
        assertEquals(InterruptedReplacement.NOT_MADE, of(null, null))
        assertEquals("an output no smaller than its source is never accepted", InterruptedReplacement.NOT_MADE, of(null, 1_000L, output = 1_000L))
        // Digests outrank a length.
        for (verdict in InterruptedReplacement.entries) assertEquals(verdict, of(verdict, 600L))
    }

    @Test
    fun aRunIsBroughtBackOnlyForSomethingTheUserWouldMiss() {
        fun run(stop: BatchStopCause?, vararg items: BatchVideoItem) = BatchResume.journaled("b", emptyMap(), items.toList(), stop)
        val unsaved = done(BatchTerminalResult.TRANSCODED_SMALLER, path = out)
        val saved = unsaved.copy(galleryCopySaved = true)
        val replaced = unsaved.copy(status = BatchItemStatus.Replaced)
        val kept = done(BatchTerminalResult.SKIPPED_WOULD_DEGRADE, BatchItemStatus.Skipped)
        assertTrue("videos to do", BatchResume.isWorthRestoring(run(BatchStopCause.PROCESS_ENDED, kept, item())) { true })
        assertTrue("a copy only the app has", BatchResume.isWorthRestoring(run(null, unsaved)) { true })
        assertFalse("that copy is gone", BatchResume.isWorthRestoring(run(null, unsaved)) { false })
        assertFalse(BatchResume.isWorthRestoring(run(null, saved, replaced, kept)) { true })
        assertFalse("every video was done when it died", BatchResume.isWorthRestoring(run(BatchStopCause.PROCESS_ENDED, replaced, kept)) { true })
        assertFalse("nothing in it was ever to be done", BatchResume.isWorthRestoring(run(BatchStopCause.USER, BatchResume.alreadyCompressed(item()))) { true })
        assertTrue(
            "an original may need looking at",
            BatchResume.isWorthRestoring(run(BatchStopCause.PROCESS_ENDED, kept).copy(interruptedReplacement = 0 to BatchResume.resultOf(unsaved)!!)) { false }
        )
    }

    @Test
    fun theRunsSettingsComeBackAndADamagedOneNeverMakesThemRiskier() {
        val used = BatchCompressorUiState(
            deviceProfile = "test", qualityPreset = BatchQualityPreset.HIGH.label, frameRateOption = BatchFrameRateOption.FPS30.label,
            codecOption = BatchCodecOption.HEVC.label, metadataPrivacyMode = MetadataPrivacyMode.entries.last().label,
            exhaustivePerceptualLossless = false, thermalMode = ThermalBatchMode.FAST.label, cooldownSeconds = 30,
            replaceOriginals = true, backupBeforeReplace = false, useShizukuFallback = true, selectedPreset = "x"
        )
        val fresh = BatchCompressorUiState(deviceProfile = "test")
        assertEquals(used.copy(selectedPreset = null), BatchResume.withSettings(fresh, BatchResume.settingsOf(used)))

        val damaged = BatchResume.settingsOf(used).mapValues { "?" }
        for (settings in listOf(damaged, emptyMap())) {
            val back = BatchResume.withSettings(used, settings)
            assertFalse("replacing is never switched on by a missing answer", back.replaceOriginals)
            assertTrue("nor is its backup switched off", back.backupBeforeReplace)
            assertFalse(back.useShizukuFallback)
            assertEquals(used.qualityPreset, back.qualityPreset)
            assertEquals(used.metadataPrivacyMode, back.metadataPrivacyMode)
        }
    }

    @Test
    fun aScreenShownAgainDoesNotLoadItsShareOverTheResults() {
        // Someone shares now: always loaded.
        for (handled in listOf(false, true)) for (onDisk in listOf(false, true)) {
            assertFalse(BatchResume.shareWasConsumed(isReplay = false, handledHere = handled, runOnDisk = onDisk))
        }
        // The same screen again (a rotation, or back through the recent apps list).
        assertTrue(BatchResume.shareWasConsumed(isReplay = true, handledHere = true, runOnDisk = false))
        assertTrue(BatchResume.shareWasConsumed(isReplay = true, handledHere = false, runOnDisk = true))
        // Its process died before a run was started: the selection is all there is to bring back.
        assertFalse(BatchResume.shareWasConsumed(isReplay = true, handledHere = false, runOnDisk = false))
    }

    @Test
    fun aShareWaitsForAStoppedRunInsteadOfReplacingIt() {
        val stopped = BatchCompressorUiState(
            deviceProfile = "test", items = listOf(item()), stoppedRun = StoppedRun("b", BatchStopCause.PROCESS_ENDED)
        )
        assertTrue(stopped.shouldDeferSelection(fromShare = true, batchStarting = false))
        assertFalse("the user picking other videos means it", stopped.shouldDeferSelection(fromShare = false, batchStarting = false))
        assertFalse(stopped.copy(stoppedRun = null).shouldDeferSelection(fromShare = true, batchStarting = false))
    }

    @Test
    fun theCardSaysWhyWhatIsDoneAndThatOriginalsWillBeReplaced() {
        val state = BatchCompressorUiState(
            deviceProfile = "test",
            items = listOf(
                done(BatchTerminalResult.TRANSCODED_SMALLER, path = out), done(BatchTerminalResult.SKIPPED_WOULD_DEGRADE, BatchItemStatus.Skipped),
                item(), item(), BatchResume.alreadyCompressed(item())
            )
        )
        val stopped = StoppedRun("b", BatchStopCause.PROCESS_ENDED, "Android closed the app to free memory.")
        val text = StoppedRunText.of(stopped, state)
        assertEquals("Your last run stopped after 2 of 4 videos", text.title)
        assertEquals("Resume 2 videos", text.action)
        assertTrue(text.body, text.body.startsWith("Android closed the app to free memory."))
        assertFalse(text.body.contains("Replacing originals"))
        assertTrue(StoppedRunText.of(stopped, state.copy(replaceOriginals = true)).body.contains("Replacing originals is on"))
        assertNotNull(BatchStopCause.TIME_LIMIT.explanation)
    }
}
