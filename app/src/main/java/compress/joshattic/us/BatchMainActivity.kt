package compress.joshattic.us

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import compress.joshattic.us.ui.theme.CompressorTheme
import java.io.File
import java.text.DateFormat
import java.util.ArrayList
import java.util.Date

class BatchMainActivity : ComponentActivity() {
    // The process's, not this screen's: a batch goes on when its screen closes (CompressorApplication).
    private val viewModel by lazy { (application as CompressorApplication).batchViewModel() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CompressorTheme {
                BatchCompressorScreen(
                    viewModel = viewModel,
                    onShareOutputs = { shareCompressedOutputs(this, viewModel) }
                )
            }
        }
        consumeIncomingVideos(
            intent,
            isReplay = savedInstanceState != null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        )
        // Diagnostics-only: logs real encoder capabilities once per process in debug builds.
        EncoderCapabilityDiagnostics.dumpOnceInBackground(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIncomingVideos(intent, isReplay = false)
    }

    private fun consumeIncomingVideos(intent: Intent?, isReplay: Boolean) {
        viewModel.receiveSharedVideos(this, extractIncomingVideoUris(intent), isReplay)
    }

    @Suppress("DEPRECATION")
    private fun extractIncomingVideoUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                } else {
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                }
            }
            else -> emptyList()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BatchCompressorScreen(
    viewModel: BatchCompressorViewModel,
    onShareOutputs: suspend () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val shareScope = rememberCoroutineScope()
    var preparingShare by remember { mutableStateOf(false) }
    var pickAfterMetadataGrant by remember { mutableStateOf(false) }
    val pickVideos = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                persistVideoPermissions(context, uris)
                viewModel.loadUris(context, uris)
            }
        }
    )
    val metadataAccessLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            if (granted) viewModel.refreshSourceMetadata(context)
            if (granted && pickAfterMetadataGrant) {
                pickVideos.launch(arrayOf("video/*"))
            }
            pickAfterMetadataGrant = false
        }
    )
    val requestOriginalMediaAccess = {
        if (needsOriginalMediaLocationPermission(context)) {
            metadataAccessLauncher.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
        } else {
            viewModel.refreshSourceMetadata(context)
        }
    }
    // The answer changes nothing about the run: it starts either way, and from the next second on its
    // progress is visible outside the app if the user allowed that.
    val notificationAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val startRun: (() -> Unit) -> Unit = { start ->
        start()
        if (needsNotificationPermission(context)) notificationAccess.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        viewModel.refreshShizukuStatus(context)
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Compressor Batch", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { innerPadding ->
        // Before a run the settings are what the screen is for. Once there are results they are in the
        // way: with the diagnostics they stood several screens tall between the top and the videos.
        val resultsOnScreen = state.isCompressing || state.items.any { !it.isAlreadyCompressed && it.terminalResult != null }
        var showSettings by rememberSaveable(resultsOnScreen) { mutableStateOf(!resultsOnScreen) }
        var showDiagnostics by rememberSaveable { mutableStateOf(false) }
        val diagnostics = remember { DiagnosticsCardState() }
        val listState = rememberLazyListState()
        var following by rememberSaveable { mutableStateOf(false) }
        // Moving the list by hand means looking at something else: following lets go.
        val draggedByHand by listState.interactionSource.collectIsDraggedAsState()
        LaunchedEffect(draggedByHand) { if (draggedByHand) following = false }
        LaunchedEffect(following, state.activeIndex) {
            if (following && state.activeIndex >= 0) {
                listState.animateScrollToItem(BatchListLayout.positionOf(state, state.activeIndex))
            }
        }
        val pickOthers = {
            if (needsOriginalMediaLocationPermission(context)) {
                pickAfterMetadataGrant = true
                metadataAccessLauncher.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
            } else {
                pickVideos.launch(arrayOf("video/*"))
            }
        }
        // What would lose copies that only the app holds, asked about before it is done.
        var asking by remember { mutableStateOf<Pair<UnsavedCopiesText.Action, () -> Unit>?>(null) }
        val unlessCopiesAreLost: (UnsavedCopiesText.Action, () -> Unit) -> Unit = { action, proceed ->
            if (state.hasUnsavedCopies) asking = action to proceed else proceed()
        }
        asking?.let { (action, proceed) ->
            UnsavedCopiesDialog(
                text = UnsavedCopiesText.of(state.unsavedCopyCount, action),
                onSave = { asking = null; viewModel.saveAllCopiesToGallery(context) },
                onProceed = { asking = null; proceed() },
                onDismiss = { asking = null }
            )
        }

        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (state.isCompressing) {
                RunHeaderBar(state, following, onFollow = { following = it }, onStop = viewModel::cancelCompression)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                BatchListLayout.blocksAboveVideos(state).forEach { block ->
                    item(key = block.name) {
                        when (block) {
                            ListBlock.SELECTION -> SelectionCard(
                                state = state,
                                onSelect = { unlessCopiesAreLost(UnsavedCopiesText.Action.SELECT_OTHERS, pickOthers) },
                                onOpenPending = {
                                    unlessCopiesAreLost(UnsavedCopiesText.Action.SELECT_OTHERS) { viewModel.openPendingVideos(context) }
                                }
                            )
                            ListBlock.STOPPED_RUN -> state.stoppedRun?.let { stopped ->
                                StoppedRunCard(
                                    stopped = stopped,
                                    state = state,
                                    onResume = { startRun { viewModel.resumeStoppedRun(context) } },
                                    onDismiss = viewModel::dismissStoppedRun
                                )
                            }
                            ListBlock.SETTINGS -> BatchSettingsCard(
                                state, viewModel, context, showSettings, onToggle = { showSettings = !showSettings }, requestOriginalMediaAccess
                            )
                            ListBlock.DIAGNOSTICS -> DiagnosticsExportCard(
                                context,
                                diagnostics,
                                shareScope,
                                showDiagnostics,
                                { showDiagnostics = !showDiagnostics },
                                state.isCompressing,
                                state.items.any { !it.isAlreadyCompressed },
                                state.isSelfChecking,
                                viewModel::runScorerSelfCheck,
                                viewModel::resetLearnedProfiles
                            )
                            ListBlock.SUMMARY -> BatchSummaryCard(state)
                            ListBlock.HIGH_QUALITY_OFFER -> HighQualityRetryCard(
                                count = state.highQualityRetryCount,
                                onRetry = { startRun { viewModel.retryUnshrunkAsHighQuality(context) } }
                            )
                            ListBlock.STATUS -> Text(
                                state.statusMessage.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            ListBlock.ERROR -> Text(
                                state.errorMessage.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                            ListBlock.START -> StartButton(state) {
                                val start = { startRun { viewModel.startCompression(context) } }
                                // Going on with the rest makes nothing again, so it deletes no copy.
                                if (state.startsWithTheRest) start() else unlessCopiesAreLost(UnsavedCopiesText.Action.START_OVER, start)
                            }
                            ListBlock.OUTPUTS -> OutputActions(
                                state = state,
                                preparingShare = preparingShare,
                                onSave = { viewModel.saveAllCopiesToGallery(context) },
                                onShare = {
                                    if (!preparingShare) {
                                        preparingShare = true
                                        shareScope.launch {
                                            try {
                                                onShareOutputs()
                                            } finally {
                                                preparingShare = false
                                            }
                                        }
                                    }
                                }
                            )
                            ListBlock.CLEAR -> Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                TextButton(
                                    onClick = { unlessCopiesAreLost(UnsavedCopiesText.Action.CLEAR) { viewModel.clear() } },
                                    enabled = !state.selectionBusy
                                ) { Text("Clear batch") }
                            }
                            ListBlock.HINT -> Text(
                                "For true replace-original mode, pick videos inside Compressor with the file picker. Videos shared from Gallery may be read-only and may need a safe copy fallback.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                itemsIndexed(
                    items = state.items,
                    key = { _, item -> item.sourceUri.toString() }
                ) { index, item ->
                    BatchItemCard(
                        index = index + 1,
                        item = item,
                        batchRunning = state.isCompressing,
                        replaceOriginals = state.replaceOriginals,
                        settings = BatchSettingsView(state.qualityPreset, state.codecOption, state.frameRateOption),
                        queuedCount = state.items.count { it.status == BatchItemStatus.Pending && !it.isAlreadyCompressed },
                        onApplyRecommendation = { viewModel.applyRecommendation(item.sourceUri) },
                        onCompressAgain = { again -> viewModel.compressAgain(item.sourceUri, again) }
                    )
                }
            }
        }
    }
}

/** The main button. With nothing to compress it is off, and says under itself why. */
@Composable
internal fun StartButton(state: BatchCompressorUiState, onStart: () -> Unit) {
    val whyNothing = StartButtonText.whyNothing(state)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(onClick = onStart, modifier = Modifier.fillMaxWidth(), enabled = !state.selectionBusy && whyNothing == null) {
            Text(StartButtonText.of(state))
        }
        whyNothing?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The running batch at a glance, above a list that may be scrolled anywhere: which video, what is
 * happening to it, what became of the others, and the way to stop. The Dec 8 2026 recording had
 * none of this on screen for most of its eight minutes. In a short window, such as half of a split
 * screen, it leaves the counts to the summary card so that the list keeps some room.
 */
@Composable
internal fun RunHeaderBar(state: BatchCompressorUiState, following: Boolean, onFollow: (Boolean) -> Unit, onStop: () -> Unit) {
    val tally = BatchTally.of(state.items)
    // Worked out again as each video ends, not with every step of the one being worked on.
    val timeLeft = remember(state.runClock, tally.done, tally.left) {
        RunPace.timeLeft(state.runClock, android.os.SystemClock.elapsedRealtime(), tally.done, tally.left)
    }
    val header = RunHeader.of(state, timeLeft)
    val shortWindow = LocalConfiguration.current.screenHeightDp < 480
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(header.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(header.activity, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                Spacer(modifier = Modifier.width(12.dp))
                OutlinedButton(onClick = onStop) { Text("Stop") }
            }
            LinearProgressIndicator(progress = { header.fraction }, modifier = Modifier.fillMaxWidth())
            if (!shortWindow) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        header.counts ?: "No video finished yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    FilterChip(selected = following, onClick = { onFollow(!following) }, label = { Text("Follow current video") })
                }
            }
        }
    }
}

/** Finished copies that exist only inside the app are about to go: save them, let them go, or neither. */
@Composable
private fun UnsavedCopiesDialog(text: UnsavedCopiesText, onSave: () -> Unit, onProceed: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text.title) },
        text = { Text(text.body) },
        confirmButton = { TextButton(onClick = onSave) { Text("Save copies") } },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = onProceed) { Text(text.proceed, color = MaterialTheme.colorScheme.error) }
            }
        }
    )
}

/** A card that folds to its title and one line, [folded], which says what is inside it now. */
@Composable
private fun FoldingCard(title: String, folded: String, open: Boolean, onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (!open) Text(folded, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val action = if (open) "Hide" else "Show"
                TextButton(onClick = onToggle, modifier = Modifier.semantics { contentDescription = "$action ${title.lowercase()}" }) { Text(action) }
            }
            if (open) content()
        }
    }
}

@Composable
private fun SelectionCard(state: BatchCompressorUiState, onSelect: () -> Unit, onOpenPending: () -> Unit) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(state.deviceProfile, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                if (state.isCompressing) {
                    "Other videos can be selected when this batch ends or is stopped."
                } else {
                    "Perceptually Lossless, the default, keeps the resolution, frame rate and audio. It measures each smaller copy against the original and keeps the original when no copy comes close enough."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = onSelect, modifier = Modifier.fillMaxWidth(), enabled = !state.selectionBusy) {
                Text(if (state.items.isEmpty()) "Select videos with write access" else "Select different videos")
            }
            if (state.pendingVideoUris.isNotEmpty()) {
                val count = state.pendingVideoUris.size
                Text(
                    if (state.hasUnsavedCopies) "Save any copies you want before opening the next selection."
                    else "Another video selection is waiting.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = onOpenPending, enabled = !state.selectionBusy, modifier = Modifier.fillMaxWidth()) {
                    Text("Open next selection ($count)")
                }
            }
        }
    }
}

@Composable
private fun OutputActions(state: BatchCompressorUiState, preparingShare: Boolean, onSave: () -> Unit, onShare: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onSave, modifier = Modifier.weight(1f), enabled = !state.selectionBusy) {
                Text(if (state.isSavingCopies) "Saving copies…" else "Save copies")
            }
            OutlinedButton(onClick = onShare, modifier = Modifier.weight(1f), enabled = !state.selectionBusy && !preparingShare) {
                Text(if (preparingShare) "Preparing…" else "Share")
            }
        }
        if (state.isCompressing) {
            Text(
                "Saving and sharing open when the batch ends. Stopping it keeps every finished video.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * A run that ended before all its videos were done: why, what it finished, and a way to go on. Shown
 * after a stop and after a restart alike. It says when going on will replace originals, because the
 * settings came back with the run and the switch may be off screen.
 */
@Composable
private fun StoppedRunCard(stopped: StoppedRun, state: BatchCompressorUiState, onResume: () -> Unit, onDismiss: () -> Unit) {
    val text = StoppedRunText.of(stopped, state)
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(text.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Button(onClick = onResume, modifier = Modifier.fillMaxWidth()) { Text(text.action) }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("Leave it as it is") }
        }
    }
}

/**
 * Post-batch offer shown after a Perceptually Lossless run that honestly kept some videos at
 * original size. High Quality is the honest lossy lever that can actually shrink those; tapping
 * re-runs only the offered videos in High Quality (see [BatchCompressorViewModel.retryUnshrunkAsHighQuality]).
 */
@Composable
private fun HighQualityRetryCard(count: Int, onRetry: () -> Unit) {
    val many = count != 1
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Try High Quality copies?",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Text(
                "Perceptually Lossless kept $count ${if (many) "originals" else "original"}. " +
                    "The bitrate estimate suggests High Quality could make ${if (many) "smaller copies" else "a smaller copy"}. " +
                    "The originals stay in place. The encoder requests the source resolution and frame rate. Quality may visibly change.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text("Try High Quality on $count ${if (many) "videos" else "video"}")
            }
        }
    }
}

/**
 * What the app's own run evidence weighs on the device, and a way to drop the bulky part of it.
 * [EvidenceBudget] keeps it bounded without anyone pressing the button; the button is for wanting
 * the space back now. Records, crash reports and everything learned are never part of it.
 */
@Composable
private fun EvidenceStorageSection(
    context: Context,
    scope: CoroutineScope,
    isCompressing: Boolean,
    enabled: Boolean,
    onFreed: (String) -> Unit
) {
    val revision by EvidenceStorage.revision.collectAsState()
    var usage by remember { mutableStateOf<EvidenceStorage.Usage?>(null) }
    var freed by remember { mutableStateOf<EvidenceStorage.Freed?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }

    LaunchedEffect(isCompressing, revision) {
        val read = withContext(Dispatchers.IO) { EvidenceStorage.usage(context) to EvidenceStorage.lastFreed(context) }
        usage = read.first
        freed = read.second
    }

    Text("Storage used by diagnostics", style = MaterialTheme.typography.labelLarge)
    Text(usage?.describe() ?: "Measuring…", style = MaterialTheme.typography.bodySmall)
    freed?.let {
        Text(
            "Last cleanup freed ${DiagnosticsExportPlan.describeSize(it.bytes)} on " +
                "${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it.atMs))}. " +
                "Run history and learned results were kept.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    OutlinedButton(
        onClick = { confirmClear = true },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled && !isCompressing && !clearing && usage?.let { it.clipBytes + it.frameBytes > 0 } == true
    ) { Text("Delete clips and frame traces, keep history") }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Delete clips and frame traces?") },
            text = {
                Text(
                    "Every run's records, the crash reports and everything the app has learned stay. The " +
                        "encoded clips and per-frame traces are deleted for good, so export them first if you " +
                        "still need them for offline scoring."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    clearing = true
                    scope.launch {
                        val bytes = withContext(Dispatchers.IO) { EvidenceStorage.clearEvidence(context) }
                        clearing = false
                        onFreed("Freed ${DiagnosticsExportPlan.describeSize(bytes)}. Run history and learned results were kept.")
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } }
        )
    }
}

/**
 * What the diagnostics card is doing, and what came of it. The screen holds this, not the card: a
 * list drops a card that is scrolled away or folded, and an export went on with nobody left to say
 * where the file was saved. Each notice stands beside the button it answers; they used to share one
 * line at the foot of a card several screens tall.
 */
@Stable
private class DiagnosticsCardState {
    enum class Place { EXPORT, STORAGE, LEARNED, TERMUX }
    data class Notice(val place: Place, val text: String, val isError: Boolean)

    var busyAt by mutableStateOf<Place?>(null)
    var notice by mutableStateOf<Notice?>(null)

    @Composable
    fun NoticeAt(place: Place) {
        if (busyAt == place) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        notice?.takeIf { it.place == place }?.let {
            Text(
                it.text,
                style = MaterialTheme.typography.bodySmall,
                color = if (it.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }
    }
}

/**
 * Diagnostics export.
 *
 * Getting captures off this device has been the slowest part of every debugging round: the
 * recorder writes to the app's private files directory, which adb cannot read across Android users
 * (from Secure Folder there is no adb route at all), and the logcat workaround is bounded by a
 * 5 MiB buffer this device will not raise — a 219-job capture arrived with its `session_start`
 * record already lost. Both buttons here need no adb, no root and no PC.
 *
 * The Termux row is offered only as a live-capture aid, and it deliberately never claims more than
 * it can verify: Termux additionally requires `allow-external-apps=true`, which no API exposes, so
 * a dispatched command is reported as *sent* and the copy-to-clipboard route stays available in
 * every state.
 */
@Composable
private fun DiagnosticsExportCard(
    context: Context,
    card: DiagnosticsCardState,
    cardScope: CoroutineScope,
    open: Boolean,
    onToggle: () -> Unit,
    isCompressing: Boolean,
    hasSelection: Boolean,
    isSelfChecking: Boolean,
    onRunScorerSelfCheck: (Context) -> Unit,
    onResetLearnedProfiles: ((Result<String>) -> Unit) -> Unit
) {
    val busy = card.busyAt != null
    fun say(place: DiagnosticsCardState.Place, text: String, isError: Boolean = false) {
        card.notice = DiagnosticsCardState.Notice(place, text, isError)
    }
    val clipboard = LocalClipboardManager.current
    val termuxAvailability = remember { DiagnosticsExporter.termuxAvailability(context) }

    fun readLearnedState() = runCatching {
        SmartPerceptualProfileEngine(
            SmartPerceptualProfileEngine.SharedPreferencesProfileStore(context.applicationContext)
        ).learnedStateIdentity()
    }.getOrNull()

    var learnedState by remember { mutableStateOf<String?>(null) }

    // Re-read learned profiles on first show and whenever a batch finishes, since the engine
    // mutates them during a run. Done in an effect on the IO dispatcher: this used to read
    // SharedPreferences and write state during composition itself, on the main thread.
    LaunchedEffect(isCompressing) {
        if (!isCompressing) learnedState = withContext(Dispatchers.IO) { readLearnedState() }
    }

    // The reset is irreversible, so the button asks first (the AlertDialog below).
    var confirmReset by remember { mutableStateOf(false) }

    fun resetLearnedProfiles() {
        card.busyAt = DiagnosticsCardState.Place.LEARNED
        onResetLearnedProfiles { result ->
            card.busyAt = null
            result.onSuccess {
                learnedState = it
                say(DiagnosticsCardState.Place.LEARNED, "Learned profiles and measurement history reset. The next batch starts from the default targets.")
            }.onFailure {
                say(DiagnosticsCardState.Place.LEARNED, "Could not reset learned profiles: ${it.message ?: "unknown error"}", isError = true)
            }
        }
    }

    // Export reads files and spawns logcat, so it never runs on the UI thread.
    fun runExport(place: DiagnosticsCardState.Place = DiagnosticsCardState.Place.EXPORT, block: () -> DiagnosticsExporter.ExportResult) {
        if (card.busyAt != null) return
        card.busyAt = place
        card.notice = null
        cardScope.launch {
            try {
                when (val result = withContext(Dispatchers.IO) { block() }) {
                    is DiagnosticsExporter.ExportResult.Written -> say(
                        place,
                        "Saved ${result.displayName} (${DiagnosticsExportPlan.describeSize(result.bytes)}) to " +
                            "Downloads/${DiagnosticsExportPlan.EXPORT_SUBDIRECTORY}."
                    )
                    is DiagnosticsExporter.ExportResult.Empty -> say(place, result.reason)
                    is DiagnosticsExporter.ExportResult.Failed -> say(place, result.reason, isError = true)
                }
            } finally {
                card.busyAt = null
            }
        }
    }

    FoldingCard(
        "Diagnostics", "Save this app's records as a ZIP, free the space they take, test the scorer, try experiments.", open, onToggle,
        content = {
            Text(
                "Save this app's own batch records and log to Downloads. No adb, root or PC needed, " +
                    "and it works inside Secure Folder.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            var scope by remember { mutableStateOf(DiagnosticsArchivePlan.Scope.CURRENT_RUN) }
            Text("What to include", style = MaterialTheme.typography.labelLarge)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DiagnosticsArchivePlan.Scope.entries.forEach { option ->
                    FilterChip(
                        selected = scope == option,
                        onClick = { scope = option },
                        label = { Text(option.label) },
                        enabled = !busy
                    )
                }
            }
            Button(
                onClick = { runExport { DiagnosticsExporter.exportArchive(context, scope) } },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy
            ) { Text("Save diagnostics ZIP to Downloads") }
            OutlinedButton(
                onClick = { runExport { DiagnosticsExporter.exportArchive(context, scope, includeEvidenceFiles = false) } },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy
            ) { Text("Save log-only ZIP to Downloads") }
            card.NoticeAt(DiagnosticsCardState.Place.EXPORT)
            Text(
                "Log-only keeps the records, decisions and crash reports for the selected scope. " +
                    "Everything also includes the learned profiles and learning history. " +
                    "Retained videos and per-frame traces stay on the device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                when (scope) {
                    DiagnosticsArchivePlan.Scope.CURRENT_RUN ->
                        "The newest batch: its records and decision log, any scorer self-check run " +
                            "just before or after it, any crash or process-exit report written since it " +
                            "started, and the device log buffer."
                    DiagnosticsArchivePlan.Scope.PREVIOUS_RUN ->
                        "The batch before the newest one, with its self-checks and the crash reports from its time."
                    DiagnosticsArchivePlan.Scope.ALL_RUNS ->
                        "Every retained run (the newest ${DiagnosticsRetention.MAX_RUNS}), every crash report, and the device log buffer."
                    DiagnosticsArchivePlan.Scope.EVERYTHING ->
                        "All runs, all crash reports, the device log buffer and the learned profiles. " +
                            "The file is named Compressor-v<version>-<time>-Everything.zip."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "One archive with a manifest.json; each run keeps its raw session.jsonl and " +
                    "decisions.log under runs/<batchId>/. Export soon after a batch: the device log " +
                    "buffer is small and overwrites itself, though the app's own records do not.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            EvidenceStorageSection(context, cardScope, isCompressing = isCompressing, enabled = !busy) { freed ->
                say(DiagnosticsCardState.Place.STORAGE, freed)
            }
            card.NoticeAt(DiagnosticsCardState.Place.STORAGE)

            HorizontalDivider()

            Text("Scorer self-check", style = MaterialTheme.typography.labelLarge)
            Text(
                "Control tests on the first selected video check that the source and a stream copy " +
                    "decode to identical frames. A 2x-bitrate encode of one window shows what this " +
                    "encoder can achieve on the clip. The result appears " +
                    "in the status line and in the next diagnostics ZIP.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { onRunScorerSelfCheck(context) },
                modifier = Modifier.fillMaxWidth(),
                // One self-check at a time; starting a batch stops a running one.
                enabled = !busy && !isCompressing && hasSelection && !isSelfChecking
            ) { Text(if (isSelfChecking) "Scorer self-check running…" else "Run scorer self-check") }

            HorizontalDivider()

            val traceState by ExportDebugTracing.state.collectAsState()
            Text("Media3 export trace", style = MaterialTheme.typography.labelLarge)
            Text(
                when (traceState) {
                    ExportDebugTracing.State.ARMED -> "Trace armed for the next batch. The summary appears in export failure messages."
                    ExportDebugTracing.State.ACTIVE -> "Recording per-stage pipeline events for this batch."
                    ExportDebugTracing.State.IDLE -> "Arm only for a targeted diagnostic batch. Long or high-frame-rate exports can accumulate substantial trace data."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (traceState == ExportDebugTracing.State.IDLE) {
                OutlinedButton(
                    onClick = ExportDebugTracing::armNextBatch,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isCompressing
                ) { Text("Arm trace for next batch") }
            }

            HorizontalDivider()

            val operationRunning by ExportDebugTracing.isOperationRunning.collectAsState()
            val canChangeExperiments = !isCompressing && !operationRunning
            var bFrames by remember { mutableStateOf(EncoderExperiments.isBFramesEnabled(context)) }
            Text("Encoder experiment: B-frames", style = MaterialTheme.typography.labelLarge)
            Text(
                "Off by default. When on, probes and encodes ask the HEVC encoder for " +
                    "${EncoderExperiments.B_FRAMES_WHEN_ENABLED} B-frames (max-bframes). On a Galaxy S26 Ultra it changed " +
                    "nothing: 59 probes made with and without it in Dec 2026 had the same size and the same scores.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = bFrames,
                    onCheckedChange = { on ->
                        if (EncoderExperiments.setBFramesEnabled(context, on)) bFrames = on
                    },
                    enabled = canChangeExperiments
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (bFrames) "B-frames requested for the next batch" else "B-frames off",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()

            var saferRetry by remember { mutableStateOf(EncoderExperiments.isSaferRungRetryEnabled(context)) }
            Text("Experiment: safer-rung retry", style = MaterialTheme.typography.labelLarge)
            Text(
                "Off by default. When a full encode fails pixel certification on measured windows, and the " +
                    "probes had also passed a higher (safer) ratio for the same file, encode once more at that " +
                    "ratio. The retry must pass every check again, including the unchanged pixel bar; if it " +
                    "fails, the original is kept. At most one retry per file. Whether it recovers anything is " +
                    "not yet measured on this device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = saferRetry,
                    onCheckedChange = { on ->
                        if (EncoderExperiments.setSaferRungRetryEnabled(context, on)) saferRetry = on
                    },
                    enabled = canChangeExperiments
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (saferRetry) "Safer-rung retry on for the next batch" else "Safer-rung retry off",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()

            var longGop by remember { mutableStateOf(EncoderExperiments.isLongGopEnabled(context)) }
            Text("Experiment: longer keyframe interval", style = MaterialTheme.typography.labelLarge)
            Text(
                "Off by default. Probes and encodes request twice the source's keyframe interval (at most " +
                    "${EncoderExperiments.LONG_GOP_MAX_SECONDS.toInt()} s). Every quality check is unchanged, and this " +
                    "setting learns separately, so it never uses or changes the ratios learned without it. In the Dec 2026 " +
                    "runs on a Galaxy S26 Ultra it moved HEVC probes by about 0.1 VMAF, too little to matter.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = longGop,
                    onCheckedChange = { on ->
                        if (EncoderExperiments.setLongGopEnabled(context, on)) longGop = on
                    },
                    enabled = canChangeExperiments
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (longGop) "Longer keyframe interval on for the next batch" else "Longer keyframe interval off",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()

            var shadowCalibration by remember { mutableStateOf(EncoderExperiments.isShadowCalibrationEnabled(context)) }
            Text("Experiment: VMAF v1 shadow calibration", style = MaterialTheme.typography.labelLarge)
            Text(
                "Off by default. Also scores certification windows with the newer VMAF v1 model, for " +
                    "calibration only: no decision reads it, and pass/fail stays on the v0.6.1 bar. It is slow " +
                    "(up to minutes per 4K window), so it runs on at most ${compress.joshattic.us.quality.ShadowCalibration.MAX_WINDOWS_PER_BATCH} " +
                    "windows per batch and never above 1080p.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = shadowCalibration,
                    onCheckedChange = { on ->
                        if (EncoderExperiments.setShadowCalibrationEnabled(context, on)) shadowCalibration = on
                    },
                    enabled = canChangeExperiments
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (shadowCalibration) "Shadow calibration on for the next batch" else "Shadow calibration off",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()

            var frameTrace by remember { mutableStateOf(EncoderExperiments.isFrameTraceEnabled(context)) }
            Text("Research: per-frame evidence", style = MaterialTheme.typography.labelLarge)
            Text("Records frame hashes, timestamps and scores for every probe, certification and self-check window. " +
                "Adds CPU and storage work. No decoded images are saved. Export the diagnostics ZIP after a focused test.",
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = frameTrace, enabled = canChangeExperiments, onCheckedChange = { on ->
                    if (EncoderExperiments.setFrameTraceEnabled(context, on)) frameTrace = on
                })
                Spacer(Modifier.width(8.dp))
                Text(if (frameTrace) "Per-frame evidence on" else "Per-frame evidence off", style = MaterialTheme.typography.bodySmall)
            }
            // Read again when a batch starts: it uses the switch up (EncoderExperiments).
            var retainCandidates by remember(isCompressing) { mutableStateOf(EncoderExperiments.isRetainCandidatesEnabled(context)) }
            Text("Research: keep encoded probe clips for one batch", style = MaterialTheme.typography.labelLarge)
            Text("Keeps the actual short videos of the next batch for offline scoring, then turns itself off. The exported ZIP " +
                "will contain video content. At most ${DiagnosticsExportPlan.describeSize(EvidenceBudget.MAX_CLIP_BYTES)} of clips stay on " +
                "the device, for ${EvidenceBudget.CLIP_LIFETIME_MS / (24 * 60 * 60 * 1000)} days. Needs per-frame evidence on.",
                style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = retainCandidates, enabled = canChangeExperiments, onCheckedChange = { on ->
                    if (EncoderExperiments.setRetainCandidatesEnabled(context, on)) retainCandidates = on
                })
                Spacer(Modifier.width(8.dp))
                Text(if (retainCandidates) "Clips will be kept for the next batch only" else "Clips are not kept", style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()

            var fullSourceHash by remember { mutableStateOf(EncoderExperiments.isFullSourceHashEnabled(context)) }
            Text("Pilot: full source hash", style = MaterialTheme.typography.labelLarge)
            Text(
                "Off by default. Reads every selected original in full before and after its job and " +
                    "records its SHA-256 in the diagnostics, to prove the pilot arms used identical files " +
                    "and that no original changed. It never modifies a file and records no names or paths, " +
                    "but it reads each original twice, so leave it off for normal batches.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = fullSourceHash,
                    onCheckedChange = { on ->
                        if (EncoderExperiments.setFullSourceHashEnabled(context, on)) fullSourceHash = on
                    },
                    enabled = canChangeExperiments
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (fullSourceHash) "Full source hash on for the next batch" else "Full source hash off",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            HorizontalDivider()
            // Which build is actually running. Checking this used to mean exporting a capture and
            // diffing a log string against the source; on 2026-09-01 a whole calibration round was
            // spent on an APK that predated the instrumentation it was meant to exercise. The
            // build number is monotonic, so "is this newer than the one I ran?" is answerable here.
            Text(
                "Build ${BuildConfig.BUILD_TAG} (${BuildConfig.GIT_COMMIT}) • v${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                learnedState?.let {
                    if (it == "empty") "No learned profiles — the next batch starts from the defaults."
                    else "Learned state: $it. Learned targets, and in Fast search the probe skips, " +
                        "carry over between runs, so a comparison against another run is not controlled."
                } ?: "Learned state unavailable.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (confirmReset) {
                AlertDialog(
                    onDismissRequest = { confirmReset = false },
                    title = { Text("Reset learned profiles?") },
                    text = {
                        Text(
                            "This erases every learned target and probe skip on this device and resets " +
                                "which measurements may train again. It cannot be undone; the next batch " +
                                "starts from the default targets."
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { confirmReset = false; resetLearnedProfiles() }) { Text("Reset") }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmReset = false }) { Text("Cancel") }
                    }
                )
            }
            OutlinedButton(
                onClick = { confirmReset = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && !isCompressing
            ) { Text("Reset learned profiles") }
            card.NoticeAt(DiagnosticsCardState.Place.LEARNED)
            Text(
                "Do this before an A/B run. The adb broadcast cannot reach a Secure Folder install " +
                    "(it is a separate Android user), so in there this button is the only way.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            Text("Live capture with Termux", style = MaterialTheme.typography.labelLarge)
            Text(
                when (termuxAvailability) {
                    DiagnosticsExportPlan.TermuxAvailability.CAN_RUN_COMMAND ->
                        "Termux can be started directly. It must also have allow-external-apps=true " +
                            "set, which cannot be checked from here — confirm the command actually ran."
                    DiagnosticsExportPlan.TermuxAvailability.INSTALLED_WITHOUT_PERMISSION ->
                        "Termux is installed but has not granted RUN_COMMAND, so it cannot be " +
                            "started from here. Copy the command and paste it into Termux."
                    DiagnosticsExportPlan.TermuxAvailability.NOT_INSTALLED ->
                        "Termux is not installed. The command is still available to copy."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { runExport(DiagnosticsCardState.Place.TERMUX) { DiagnosticsExporter.startTermuxCapture(context) } },
                    modifier = Modifier.weight(1f),
                    enabled = !busy &&
                        termuxAvailability == DiagnosticsExportPlan.TermuxAvailability.CAN_RUN_COMMAND
                ) { Text("Start in Termux") }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(DiagnosticsExporter.termuxScript(context)))
                        say(DiagnosticsCardState.Place.TERMUX, "Command copied. Paste it into Termux before starting the batch.")
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !busy
                ) { Text("Copy command") }
            }
            if (termuxAvailability != DiagnosticsExportPlan.TermuxAvailability.NOT_INSTALLED) {
                TextButton(
                    onClick = {
                        DiagnosticsExporter.termuxLaunchIntent(context)?.let { context.startActivity(it) }
                    },
                    enabled = !busy
                ) { Text("Open Termux") }
            }
            card.NoticeAt(DiagnosticsCardState.Place.TERMUX)
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchSettingsCard(
    state: BatchCompressorUiState,
    viewModel: BatchCompressorViewModel,
    context: Context,
    open: Boolean,
    onToggle: () -> Unit,
    onRequestOriginalMediaAccess: () -> Unit
) {
    FoldingCard(
        "Batch settings", SettingsLine.of(state), open, onToggle,
        content = {
            val remuxOnly = state.qualityPreset == "Remux Only"
            if (state.isCompressing) {
                Text(SettingsLine.LOCKED, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            val deviceProfile = remember { DeviceCapabilityProfiles.current() }
            Text("${deviceProfile.presetFamily} presets", style = MaterialTheme.typography.labelLarge)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BatchPresetOption.forDevice(deviceProfile).forEach { preset ->
                    val label = preset.label
                    FilterChip(
                        selected = state.selectedPreset == label,
                        onClick = { viewModel.applyPreset(label) },
                        label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.isCompressing
                    )
                }
            }
            state.selectedPreset?.let {
                Text("Preset: $it. Manual changes are still allowed.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            Text("Video mode", style = MaterialTheme.typography.labelLarge)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Remux Only", "Perceptually Lossless").forEach { label ->
                        FilterChip(
                            selected = state.qualityPreset == label,
                            onClick = { viewModel.setQuality(label) },
                            label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            enabled = !state.isCompressing
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("High Quality", "Storage Saver").forEach { label ->
                        FilterChip(
                            selected = state.qualityPreset == label,
                            onClick = { viewModel.setQuality(label) },
                            label = { Text(label, maxLines = 1) },
                            enabled = !state.isCompressing
                        )
                    }
                }
            }
            Text(
                if (remuxOnly) {
                    "No re-encode: video/audio copied unchanged. This keeps quality exact but may not shrink much."
                } else {
                    "Perceptually Lossless checks samples of a smaller encode before accepting it. High Quality is lossy and requests the source resolution and frame rate unless you select an FPS cap. Storage Saver prioritizes size and can also lower resolution."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text("Codec", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                buildList {
                    add("Auto")
                    add("HEVC")
                    add("H.264")
                    if (state.hasHardwareAv1Encoder) add("AV1")
                }.forEach { label ->
                    FilterChip(
                        selected = state.codecOption == label,
                        onClick = { viewModel.setCodec(label) },
                        label = { Text(label, maxLines = 1) },
                        enabled = !state.isCompressing && !remuxOnly
                    )
                }
            }
            Text(
                if (remuxOnly) {
                    "Disabled in Remux Only because the source codec is copied unchanged."
                } else {
                    "Auto stays HEVC-first for camera/archive/HDR clips. AV1 is explicit opt-in only when real hardware support exists."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val perceptuallyLossless = state.qualityPreset == "Perceptually Lossless"
            val fpsLocked = remuxOnly || perceptuallyLossless
            Text("Frame rate", style = MaterialTheme.typography.labelLarge)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Original", "120 fps", "60 fps").forEach { label ->
                        FilterChip(
                            selected = state.frameRateOption == label,
                            onClick = { viewModel.setFrameRate(label) },
                            label = { Text(label, maxLines = 1) },
                            enabled = !state.isCompressing && !fpsLocked
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("30 fps", "24 fps").forEach { label ->
                        FilterChip(
                            selected = state.frameRateOption == label,
                            onClick = { viewModel.setFrameRate(label) },
                            label = { Text(label, maxLines = 1) },
                            enabled = !state.isCompressing && !fpsLocked
                        )
                    }
                }
            }
            Text(
                when {
                    remuxOnly -> "Disabled in Remux Only because source timestamps and FPS are copied unchanged."
                    perceptuallyLossless -> "Disabled in Perceptually Lossless because source FPS/motion (including 120fps) is always preserved. Choose High Quality or Storage Saver to cap FPS."
                    else -> "The encoder requests the source frame rate by default. Select a cap to request 120, 60, 30, or 24 fps on faster footage."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text("Perceptually Lossless search", style = MaterialTheme.typography.labelLarge)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Switch(
                    checked = state.exhaustivePerceptualLossless,
                    onCheckedChange = { viewModel.setExhaustivePerceptualLossless(it) },
                    enabled = !state.isCompressing
                )
                Text(
                    if (state.exhaustivePerceptualLossless) "Exhaustive: measure every file" else "Fast: skip likely failures",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Text(
                if (state.exhaustivePerceptualLossless)
                    "SDR videos up to 4K get a real VMAF test before being kept as-is (a shorter test " +
                        "above 1080p), and any verified saving is kept, however small. Same quality bar: " +
                        "a file is only replaced when the test proves no visible loss. Slower and uses " +
                        "more battery, most of all on 4K. Never tested: HDR (no validated HDR quality " +
                        "model), 8K, clips under 2 seconds, and files already in a more efficient codec " +
                        "than the phone can encode (such as AV1)."
                else
                    "Skips the VMAF test for files that look already compressed, or whose type " +
                        "failed recently. Faster, but some compressible files are never tried.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text("Metadata privacy", style = MaterialTheme.typography.labelLarge)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "Preserve all metadata",
                    "Remove location only",
                    "Remove date only",
                    "Remove location + date",
                    "Keep camera/video technical metadata",
                    "Privacy mode for sharing"
                ).forEach { label ->
                    FilterChip(
                        selected = state.metadataPrivacyMode == label,
                        onClick = { viewModel.setMetadataPrivacyMode(label) },
                        label = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !state.isCompressing
                    )
                }
            }
            Text(
                MetadataPrivacyMode.fromLabel(state.metadataPrivacyMode).description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text("Thermal safety", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Conservative", "Balanced", "Fast").forEach { label ->
                    FilterChip(
                        selected = state.thermalMode == label,
                        onClick = { viewModel.setThermalMode(label) },
                        label = { Text(label, maxLines = 1) },
                        enabled = !state.isCompressing
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                OutlinedButton(
                    onClick = { viewModel.setCooldownSeconds(state.cooldownSeconds - 5) },
                    enabled = !state.isCompressing && state.cooldownSeconds > 0
                ) { Text("-5s") }

                Text(
                    "Cooldown: ${state.cooldownSeconds}s",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )

                OutlinedButton(
                    onClick = { viewModel.setCooldownSeconds(state.cooldownSeconds + 5) },
                    enabled = !state.isCompressing && state.cooldownSeconds < 60
                ) { Text("+5s") }
            }
            Text(
                state.thermalStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = { viewModel.refreshThermalStatus(context) },
                enabled = !state.isCompressing
            ) {
                Text("Check heat/battery")
            }

            HorizontalDivider()
            SettingSwitchRow("Replace originals after compression", "Off by default. Best results require selecting videos inside Compressor with write access.", state.replaceOriginals, !state.isCompressing) { viewModel.toggleReplaceOriginals() }
            SettingSwitchRow("Backup before replace", "When enabled, a backup copy is saved before any original is overwritten.", state.backupBeforeReplace, state.replaceOriginals && !state.isCompressing) { viewModel.toggleBackupBeforeReplace() }
            Text("Replace only after verification: On", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            SettingSwitchRow("Use Shizuku fallback", "Uses Shizuku only after normal Android replacement fails.", state.useShizukuFallback, state.replaceOriginals && !state.isCompressing) { viewModel.toggleShizukuFallback() }
            Text("Shizuku: ${state.shizukuStatus}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "Location metadata: grant original media access, then reselect or reload videos so Android allows unredacted GPS reads.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            // Three action buttons with long labels do not fit one phone-width row (the last,
            // "Test access", was squeezed/clipped). FlowRow wraps them cleanly at any width and font
            // scale; heightIn keeps each a >=48dp touch target with a single un-clipped label line.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { viewModel.requestShizukuPermission(context) },
                    enabled = !state.isCompressing,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Authorize Shizuku", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onRequestOriginalMediaAccess,
                    enabled = !state.isCompressing,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Metadata access", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { viewModel.testReplacementAccess(context) },
                    enabled = !state.isCompressing,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text("Test access", maxLines = 1)
                }
            }
        }
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = { onCheckedChange() }, enabled = enabled)
    }
}

/** The one place for the batch's totals. A card beside it used to count the same videos another way. */
@Composable
private fun BatchSummaryCard(state: BatchCompressorUiState) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Batch summary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("${state.items.size} video${if (state.items.size == 1) "" else "s"}, ${state.formattedTotalOriginal}")
            (state.batchMetrics?.summaryLines ?: BatchMetricsSummary.linesSoFar(state)).forEach { line ->
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
            MetadataLine.found(state.items)?.let { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** The batch settings a recommendation is compared with. */
internal data class BatchSettingsView(val quality: String, val codec: String, val frameRate: String)

/**
 * One row of the batch. Identity first (a stable name area, the status below it when the window or
 * the font is narrow), then what is happening to the original and the copy, then the active phase
 * or the result. Durable warnings stay visible; the full verification evidence folds away.
 */
@Composable
internal fun BatchItemCard(
    index: Int,
    item: BatchVideoItem,
    batchRunning: Boolean,
    replaceOriginals: Boolean,
    settings: BatchSettingsView,
    queuedCount: Int,
    onApplyRecommendation: () -> Unit,
    onCompressAgain: (Boolean) -> Unit = {}
) {
    val skipped = item.status == BatchItemStatus.Skipped || item.isAlreadyCompressed
    val cardColors = CardDefaults.outlinedCardColors(
        containerColor = if (skipped) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface
    )

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = cardColors
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ItemHeader(index, item)
            Text(
                SizeText.original(item),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val original = OriginalStatus.describe(item, replaceOriginals)
            Text(
                original.text,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (original.tone == OriginalStatus.Tone.NEUTRAL) FontWeight.Normal else FontWeight.SemiBold,
                color = when (original.tone) {
                    OriginalStatus.Tone.WARNING -> MaterialTheme.colorScheme.error
                    OriginalStatus.Tone.DONE -> MaterialTheme.colorScheme.primary
                    OriginalStatus.Tone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.testTag(ItemCardTags.ORIGINAL_STATUS)
            )
            MetadataLine.of(item.metadataSnapshot)?.let { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            OwnOutputText.of(item)?.let { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag(ItemCardTags.OWN_OUTPUT)
                )
                if (!batchRunning && OwnOutputText.canChoose(item)) {
                    TextButton(onClick = { onCompressAgain(item.isAlreadyCompressed) }, modifier = Modifier.testTag(ItemCardTags.COMPRESS_AGAIN)) {
                        Text(OwnOutputText.choice(item))
                    }
                }
            }

            if (item.status == BatchItemStatus.Compressing) {
                ActiveItemBlock(item)
            } else {
                ResultBlock(item)
            }

            item.recommendation?.takeIf { item.status == BatchItemStatus.Pending && !batchRunning }?.let { recommendation ->
                RecommendationSection(item, recommendation, settings, queuedCount, onApplyRecommendation)
            }
        }
    }
}

/** Test tags for the parts of a row whose presence or absence a test checks. */
internal object ItemCardTags {
    const val STATUS = "item-status"
    const val ORIGINAL_STATUS = "item-original-status"
    const val PHASE = "item-phase"
    const val ATTEMPT = "item-attempt"
    const val SIZE = "item-size"
    const val DETAIL = "item-phase-detail"
    const val OUTCOME = "item-outcome"
    const val MEASURED_QUALITY = "item-measured-quality"
    const val DETAILS_TOGGLE = "item-details-toggle"
    const val OWN_OUTPUT = "item-own-output"
    const val COMPRESS_AGAIN = "item-compress-again"
    const val SUGGESTION_TOGGLE = "item-suggestion-toggle"
    const val APPLY_TO_BATCH = "item-apply-to-batch"
}

@Composable
private fun ItemHeader(index: Int, item: BatchVideoItem) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // A long name and a long status cannot share a narrow row: the status goes below it, so the
        // name keeps a stable area. Large text narrows the row as much as a small window does.
        val narrow = maxWidth < 360.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
        val name = @Composable { modifier: Modifier ->
            Text(
                "$index. ${item.originalName}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = modifier
            )
        }
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                name(Modifier)
                StatusBadge(item)
            }
        } else {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                name(Modifier.weight(1f))
                Spacer(modifier = Modifier.width(10.dp))
                StatusBadge(item)
            }
        }
    }
}

/** The row's status as readable, non-interactive text (a disabled chip greys its label out). */
@Composable
private fun StatusBadge(item: BatchVideoItem) {
    val label = StatusLabel.of(item)
    val failed = StatusLabel.isAlarming(item)
    val (container, content) = when {
        failed -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        item.status == BatchItemStatus.Compressing -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        item.status == BatchItemStatus.Pending -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        color = container,
        contentColor = content,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .testTag(ItemCardTags.STATUS)
            .semantics(mergeDescendants = true) { contentDescription = "Status: $label" }
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ActiveItemBlock(item: BatchVideoItem) {
    // The phase and its own measured fraction (ItemProgressModel), never an encoder's 100 %
    // presented as the item's: finalizing, verification and certification follow.
    Text(
        ItemProgressModel.describe(item),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.testTag(ItemCardTags.PHASE)
    )
    // Why the work restarted and why the estimate grew: kept for the whole retry (R4).
    item.attemptContext?.let { attempt ->
        Text(
            "${attempt.label}: ${attempt.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag(ItemCardTags.ATTEMPT)
        )
    }
    Text(
        SizeText.active(item),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag(ItemCardTags.SIZE)
    )
    val fraction = item.phaseFraction
    if (fraction != null) {
        LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    // Only the current phase's own detail: text a finished phase wrote is obsolete (R3).
    item.detail?.takeIf { it.phase == item.phase }?.let { detail ->
        Text(
            detail.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(ItemCardTags.DETAIL)
        )
    }
    // Durable text written while the row is active (a warning) stays visible beside the phase.
    item.message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ResultBlock(item: BatchVideoItem) {
    // The encode's result, qualified when a replacement was asked for and did not happen (OutcomeLine).
    OutcomeLine.of(item)?.let { outcome ->
        Text(
            outcome.text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (outcome.tone == OriginalStatus.Tone.WARNING) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag(ItemCardTags.OUTCOME)
        )
    }
    SizeText.beforeAfter(item)?.let { line ->
        Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
    item.measuredQuality?.let { line ->
        Text(
            line,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag(ItemCardTags.MEASURED_QUALITY)
        )
    }
    item.attemptContext?.let { attempt ->
        Text(
            "${attempt.label}: ${attempt.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.testTag(ItemCardTags.ATTEMPT)
        )
    }
    // Warnings are never folded away.
    item.verificationReport?.replacementBlockReason?.let { reason ->
        Text(
            "Replacement blocked: $reason",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
    // An outcome, a failure or a replacement's account is shown; the long technical completion
    // line of a verified output goes with the verification details.
    val messageUpFront = item.status == BatchItemStatus.Failed || item.replacementOutcome != null || item.verificationReport == null
    if (messageUpFront) {
        item.message?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.status == BatchItemStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    val report = item.verificationReport
    if (report != null || item.metrics != null || (!messageUpFront && item.message != null)) {
        var expanded by rememberSaveable(item.sourceUri.toString()) { mutableStateOf(false) }
        TextButton(
            onClick = { expanded = !expanded },
            modifier = Modifier.testTag(ItemCardTags.DETAILS_TOGGLE)
        ) {
            Text(if (expanded) "Hide verification details" else "Show verification details")
        }
        if (expanded) {
            HorizontalDivider()
            report?.summaryLines?.forEach { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item.metrics?.let { metrics ->
                Text(metrics.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!messageUpFront) {
                item.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

/**
 * A recommendation is a rule of thumb about the kind of clip, and applying it changes the WHOLE
 * batch's settings, not this file's. It is folded by default, says what it would change and
 * whether that leaves Perceptually Lossless, and asks before applying (R5). Hidden while a batch runs.
 */
@Composable
private fun RecommendationSection(
    item: BatchVideoItem,
    recommendation: CompressionRecommendation,
    settings: BatchSettingsView,
    queuedCount: Int,
    onApply: () -> Unit
) {
    val preview = RecommendationPreview.of(recommendation, settings.quality, settings.codec, settings.frameRate)
    var open by rememberSaveable("suggestion-" + item.sourceUri.toString()) { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    HorizontalDivider()
    Text(
        "Suggestion: ${recommendation.title}" +
            when {
                !preview.changesAnything -> " (the batch already uses it)"
                preview.leavesPerceptuallyLossless -> " (would leave Perceptually Lossless)"
                else -> ""
            },
        style = MaterialTheme.typography.bodySmall,
        color = if (preview.leavesPerceptuallyLossless) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold
    )
    TextButton(onClick = { open = !open }, modifier = Modifier.testTag(ItemCardTags.SUGGESTION_TOGGLE)) {
        Text(if (open) "Hide suggestion" else "Show suggestion")
    }
    if (open) {
        Text(RecommendationPreview.estimateLine(recommendation), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(recommendation.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (preview.changesAnything) {
            Text("Applies to the whole batch, not only this file:", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
            preview.changes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            if (preview.leavesPerceptuallyLossless) {
                Text(
                    "Every output would be lossy, and the measured Perceptually Lossless checks would not apply.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            OutlinedButton(onClick = { confirming = true }, modifier = Modifier.testTag(ItemCardTags.APPLY_TO_BATCH)) {
                Text("Apply to entire batch…")
            }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Change the whole batch?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("These settings apply to all $queuedCount queued file${if (queuedCount == 1) "" else "s"}:")
                    preview.changes.forEach { Text("• $it") }
                    if (preview.leavesPerceptuallyLossless) {
                        Text("Outputs would be lossy: Perceptually Lossless would be off.", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { confirming = false; onApply() }) { Text("Apply to batch") }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text("Cancel") }
            }
        )
    }
}

private fun persistVideoPermissions(context: Context, uris: List<Uri>) {
    val resolver = context.contentResolver
    val readWriteFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    uris.forEach { uri ->
        runCatching { resolver.takePersistableUriPermission(uri, readWriteFlags) }
            .recoverCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
}

private fun needsOriginalMediaLocationPermission(context: Context): Boolean {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_MEDIA_LOCATION
        ) != PackageManager.PERMISSION_GRANTED
}

/** Without it a batch still runs protected, but nothing shows it outside the app. Asked for since Android 13. */
private fun needsNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

private suspend fun shareCompressedOutputs(context: Context, viewModel: BatchCompressorViewModel) {
    val state = viewModel.uiState.value
    if (state.selectionBusy) return
    val outputs = state.items.mapNotNull { item ->
        item.outputPath?.let { OutputSharing.Output(File(it), item.outputSize, item.outputName()) }
    }
    val removeLocation = MetadataPrivacyMode.fromLabel(state.metadataPrivacyMode).removeLocation
    val result = withContext(Dispatchers.IO) {
        var checked: OutputSharing.Result = OutputSharing.Result.Blocked("Another operation is active. Try sharing when it finishes.")
        ExportDebugTracing.tryRunExclusive {
            checked = OutputSharing.prepare(outputs, removeLocation, VideoMetadataPreserver::containsEmbeddedLocation)
        }
        checked
    }
    if (result is OutputSharing.Result.Blocked) {
        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
        return
    }
    val current = viewModel.uiState.value
    if (current.metadataPrivacyMode != state.metadataPrivacyMode ||
        current.items.mapNotNull { it.outputPath } != state.items.mapNotNull { it.outputPath }) {
        Toast.makeText(context, "The selection or privacy setting changed. Tap Share again.", Toast.LENGTH_LONG).show()
        return
    }
    val outputUris = (result as OutputSharing.Result.Ready).outputs.map { output ->
        FileProvider.getUriForFile(context, context.packageName + ".provider", output.file, output.displayName)
    }

    val intent = if (outputUris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, outputUris.first())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(outputUris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    context.startActivity(Intent.createChooser(intent, "Share video output${if (outputUris.size == 1) "" else "s"}"))
}
