package com.fujimanager.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujimanager.BuildConfig
import com.fujimanager.R
import com.fujimanager.diagnostics.SessionLogEntry
import com.fujimanager.session.SessionState
import com.fujimanager.transport.CameraPreferredMode
import com.fujimanager.transport.FujifilmModelMatcher
import com.fujimanager.transport.TransportMode
import com.fujimanager.updates.ReleaseUpdateInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

private val EmptyBatchProgressFlow: StateFlow<BatchProgressUi?> = MutableStateFlow(null)
private val EmptyLogEntriesFlow: StateFlow<List<SessionLogEntry>> = MutableStateFlow(emptyList())

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    uiState: GalleryUiState,
    thumbnails: Map<Int, ImageBitmap>,
    hasWirelessReady: Boolean,
    onConnectUsb: () -> Unit,
    onConnectWifi: () -> Unit,
    onConfigureWireless: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectFilter: (MediaFilter) -> Unit,
    onToggleSortOrder: () -> Unit = {},
    onSwitchCardSlot: (Int) -> Unit = {},
    onToggleSelection: (Int) -> Unit,
    onClearSelection: () -> Unit,
    onSelectQualityMode: (JpegQualityMode) -> Unit,
    onDownloadSelected: () -> Unit,
    onCancelBatch: () -> Unit,
    onDismissSummary: () -> Unit,
    onVisibleRangeChanged: (Int, Int) -> Unit,
    debugLogEntries: List<SessionLogEntry> = emptyList(),
    onClearDebugLogs: () -> Unit = {},
    onDownloadUpdate: (ReleaseUpdateInfo) -> Unit = {},
    onOpenUpdatePage: (ReleaseUpdateInfo) -> Unit = {},
    onIgnoreUpdateVersion: (ReleaseUpdateInfo) -> Unit = {},
    onDismissUpdate: () -> Unit = {},
    onDismissUpdateStatus: () -> Unit = {},
    batchProgressFlow: StateFlow<BatchProgressUi?> = EmptyBatchProgressFlow,
    logEntriesFlow: StateFlow<List<SessionLogEntry>> = EmptyLogEntriesFlow
) {
    val isDisconnected = uiState.sessionState is SessionState.Idle ||
        uiState.sessionState is SessionState.Error
    val usbAttached = uiState.attachedUsbCamera != null
    val activeBadge = uiState.activeTransport?.badgeLabel
        ?: if (usbAttached && isDisconnected) "USB-C" else null
    val hasConfiguredWireless = (hasWirelessReady && uiState.bondedCameraMac != null) ||
        (uiState.activeProfile?.preferredMode == CameraPreferredMode.WIFI_DIRECT &&
            !uiState.activeProfile.lastWifiSsid.isNullOrBlank())
    val activeCameraLabel = uiState.activeProfile?.displayName?.takeIf { it.isNotBlank() }
        ?: uiState.bondedCameraName?.takeIf { it.isNotBlank() }
        ?: "Fotocamera Fujifilm"
    val primaryWirelessButtonLabel = when {
        !hasConfiguredWireless -> "Connetti Wi-Fi"
        FujifilmModelMatcher.isXt5Name(activeCameraLabel) -> "Connetti X-T5"
        else -> "Connetti Wi-Fi"
    }
    var showDebugSheet by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }

    BackHandler(
        enabled = uiState.selectedHandles.isNotEmpty() &&
            !showDebugSheet &&
            !(showUpdateDialog && uiState.availableUpdate != null)
    ) {
        onClearSelection()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                ),
                title = {
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "FujiManager",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (activeBadge != null) {
                                TransportBadge(label = activeBadge)
                            }
                        }
                        val subtitleText = when (val s = uiState.sessionState) {
                            is SessionState.Ready -> "${s.objectHandles.size} file su SD"
                            is SessionState.Transferring -> "Trasferimento in corso…"
                            is SessionState.Error -> "Connessione interrotta"
                            SessionState.Idle -> when {
                                usbAttached -> uiState.attachedUsbCamera?.productName ?: "Fotocamera collegata via USB-C"
                                uiState.activeProfile != null -> "Pronta: ${uiState.activeProfile.displayName}"
                                uiState.bondedCameraName != null -> "Pronta: ${uiState.bondedCameraName}"
                                else -> "Nessuna fotocamera connessa"
                            }
                            else -> "Connessione alla fotocamera…"
                        }
                        Text(
                            text = subtitleText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (!isDisconnected) {
                        OutlinedButton(
                            onClick = onDisconnect,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Disconnetti", style = MaterialTheme.typography.labelMedium)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    } else if (usbAttached) {
                        Button(
                            onClick = onConnectUsb,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Connetti USB-C", style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = {
                                if (hasConfiguredWireless) {
                                    onConnectWifi()
                                } else {
                                    onConfigureWireless()
                                }
                            }
                        ) {
                            Text("Wi-Fi")
                        }
                    } else {
                        Button(
                            onClick = {
                                if (hasConfiguredWireless) {
                                    onConnectWifi()
                                } else {
                                    onConfigureWireless()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(primaryWirelessButtonLabel, style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = onConfigureWireless) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Configura fotocamera",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    IconButton(onClick = { showDebugSheet = true }) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "Log diagnostico",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        },
        bottomBar = {
            GalleryBottomBar(
                batchProgressFlow = batchProgressFlow,
                selectedCount = uiState.selectedHandles.size,
                selectedJpegCount = uiState.selectedJpegCount,
                selectedRafCount = uiState.selectedRafCount,
                qualityMode = uiState.jpegQualityMode,
                onSelectQualityMode = onSelectQualityMode,
                onDownload = onDownloadSelected,
                onClear = onClearSelection,
                onCancelBatch = onCancelBatch
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            ConnectionBanner(
                sessionState = uiState.sessionState,
                attachedUsbAvailable = usbAttached,
                hasWirelessReady = hasConfiguredWireless,
                onRetryWifi = onConnectWifi,
                onRetryUsb = onConnectUsb,
                onConfigureWireless = onConfigureWireless,
                onShowLogs = { showDebugSheet = true }
            )

            uiState.availableUpdate?.let { update ->
                UpdateAvailableBanner(
                    update = update,
                    onReviewUpdate = { showUpdateDialog = true },
                    onDismiss = onDismissUpdate
                )
            }

            uiState.updateStatusMessage?.let { statusMsg ->
                UpdateStatusBanner(
                    message = statusMsg,
                    onDismiss = onDismissUpdateStatus
                )
            }

            uiState.batchSummary?.let { summary ->
                BatchSummaryBanner(
                    summary = summary,
                    onDismiss = onDismissSummary
                )
            }

            if (uiState.availableCardSlots.size > 1) {
                CardSlotSelectorBar(
                    slots = uiState.availableCardSlots,
                    activeSlot = uiState.activeCardSlot,
                    isSwitching = uiState.isSwitchingCardSlot,
                    enabled = !uiState.isBatchActive && !uiState.isSwitchingCardSlot,
                    onSelectSlot = onSwitchCardSlot
                )
            }

            if (uiState.allHandles.isNotEmpty()) {
                FilterChipBar(
                    activeFilter = uiState.activeFilter,
                    isFilterIndexing = uiState.isFilterIndexing,
                    sortOrder = uiState.sortOrder,
                    sortEnabled = uiState.allHandles.isNotEmpty(),
                    onSelectFilter = onSelectFilter,
                    onToggleSortOrder = onToggleSortOrder
                )
            }

            if (uiState.displayedHandles.isEmpty()) {
                EmptyGalleryPlaceholder(
                    uiState = uiState,
                    hasWirelessReady = hasConfiguredWireless,
                    onConnectUsb = onConnectUsb,
                    onConnectWifi = onConnectWifi,
                    onConfigureWireless = onConfigureWireless
                )
            } else {
                val gridState = rememberLazyGridState()
                var hasObservedSortOrder by remember { mutableStateOf(false) }
                LaunchedEffect(uiState.sortOrder) {
                    if (hasObservedSortOrder) {
                        gridState.scrollToItem(0)
                    } else {
                        hasObservedSortOrder = true
                    }
                }
                LaunchedEffect(gridState, uiState.displayedHandles.size) {
                    snapshotFlow {
                        val visible = gridState.layoutInfo.visibleItemsInfo
                        if (visible.isEmpty()) null else visible.first().index to visible.last().index
                    }
                        .distinctUntilChanged()
                        .collect { range ->
                            if (range != null) {
                                onVisibleRangeChanged(range.first, range.second)
                            }
                        }
                }

                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(
                        items = uiState.displayedHandles,
                        key = { it }
                    ) { handle ->
                        val info = uiState.objectInfoMap[handle]
                        val status = uiState.itemStatuses[handle] ?: ItemTransferStatus.NONE
                        val isSelected = handle in uiState.selectedHandles
                        PhotoGridTile(
                            bitmap = thumbnails[handle],
                            isRaf = info?.isRaf == true,
                            isSelected = isSelected,
                            transferStatus = status,
                            onClick = { onToggleSelection(handle) }
                        )
                    }
                }
            }
        }
    }

    if (showDebugSheet) {
        val collectedLogs by logEntriesFlow.collectAsStateWithLifecycle()
        val sheetEntries = if (logEntriesFlow === EmptyLogEntriesFlow) debugLogEntries else collectedLogs
        DebugDiagnosticsSheet(
            entries = sheetEntries,
            onClear = onClearDebugLogs,
            onDismiss = { showDebugSheet = false }
        )
    }

    val pendingUpdate = uiState.availableUpdate
    if (showUpdateDialog && pendingUpdate != null) {
        UpdateReleaseDialog(
            update = pendingUpdate,
            onDownload = {
                showUpdateDialog = false
                onDownloadUpdate(pendingUpdate)
            },
            onOpenGitHub = {
                showUpdateDialog = false
                onOpenUpdatePage(pendingUpdate)
            },
            onIgnoreVersion = {
                showUpdateDialog = false
                onIgnoreUpdateVersion(pendingUpdate)
            },
            onLater = { showUpdateDialog = false }
        )
    }
}

@Composable
private fun UpdateAvailableBanner(
    update: ReleaseUpdateInfo,
    onReviewUpdate: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Aggiornamento disponibile: v${update.versionName}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Text(
                    text = "Installata: v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                ) {
                    Text("Chiudi")
                }
                Button(
                    onClick = onReviewUpdate,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("Aggiorna", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun UpdateStatusBanner(
    message: String,
    onDismiss: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                Text("Ok")
            }
        }
    }
}

@Composable
private fun UpdateReleaseDialog(
    update: ReleaseUpdateInfo,
    onDownload: () -> Unit,
    onOpenGitHub: () -> Unit,
    onIgnoreVersion: () -> Unit,
    onLater: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onLater,
        title = {
            Text(text = "Nuova release ${update.versionName}")
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val sizeLabel = if (update.apkSizeBytes > 0L) {
                    " · ${formatByteSize(update.apkSizeBytes)}"
                } else {
                    ""
                }
                Text(
                    text = "v${BuildConfig.VERSION_NAME} → ${update.tagName}$sizeLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.background)
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = update.releaseNotes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = onIgnoreVersion) {
                        Text("Ignora versione")
                    }
                    TextButton(onClick = onOpenGitHub) {
                        Text("Apri su GitHub")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onLater) {
                Text("Più tardi")
            }
        },
        confirmButton = {
            Button(onClick = onDownload) {
                Text("Scarica APK")
            }
        }
    )
}

@Composable
private fun GalleryBottomBar(
    batchProgressFlow: StateFlow<BatchProgressUi?>,
    selectedCount: Int,
    selectedJpegCount: Int,
    selectedRafCount: Int,
    qualityMode: JpegQualityMode,
    onSelectQualityMode: (JpegQualityMode) -> Unit,
    onDownload: () -> Unit,
    onClear: () -> Unit,
    onCancelBatch: () -> Unit
) {
    val batchProgress by batchProgressFlow.collectAsStateWithLifecycle()
    val currentProgress = batchProgress
    when {
        currentProgress != null -> {
            BatchProgressBar(
                progress = currentProgress,
                onCancel = onCancelBatch
            )
        }
        selectedCount > 0 -> {
            SelectionActionBar(
                selectedJpegCount = selectedJpegCount,
                selectedRafCount = selectedRafCount,
                qualityMode = qualityMode,
                onSelectQualityMode = onSelectQualityMode,
                onDownload = onDownload,
                onClear = onClear
            )
        }
    }
}

@Composable
private fun TransportBadge(label: String) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun ConnectionBanner(
    sessionState: SessionState,
    attachedUsbAvailable: Boolean,
    hasWirelessReady: Boolean,
    onRetryWifi: () -> Unit,
    onRetryUsb: () -> Unit,
    onConfigureWireless: () -> Unit,
    onShowLogs: () -> Unit
) {
    val intermediateMessage = when (sessionState) {
        SessionState.BleConnecting -> "Connessione BLE alla fotocamera…"
        SessionState.BleWifiWake -> "Risveglio Access Point Wi-Fi via BLE…"
        SessionState.WifiJoining -> "Connessione alla rete Wi-Fi della fotocamera…"
        SessionState.UsbConnecting -> "Apertura interfaccia USB-C OTG…"
        is SessionState.PtpHandshaking -> "Inizializzazione sessione PTP (${sessionState.transport.badgeLabel})…"
        SessionState.Disconnecting -> "Chiusura sessione in corso…"
        else -> null
    }

    if (intermediateMessage != null) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = intermediateMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        return
    }

    if (sessionState is SessionState.Error) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = sessionState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        onClick = onShowLogs,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    ) {
                        Text("Log")
                    }
                    TextButton(
                        onClick = {
                            when {
                                sessionState.transport is TransportMode.UsbOtg && attachedUsbAvailable -> onRetryUsb()
                                hasWirelessReady -> onRetryWifi()
                                else -> onConfigureWireless()
                            }
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    ) {
                        Text("Riprova", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchSummaryBanner(
    summary: BatchSummaryUi,
    onDismiss: () -> Unit
) {
    val parts = buildList {
        if (summary.savedJpegCount > 0) {
            add("${summary.savedJpegCount} JPEG in Pictures/FujiManager")
        }
        if (summary.savedRafCount > 0) {
            add("${summary.savedRafCount} RAW in Download/FujiManager/RAW")
        }
        if (summary.errorCount > 0) {
            add("${summary.errorCount} errori")
        }
        if (summary.cancelled) {
            add("trasferimento annullato")
        }
    }
    val summaryText = if (parts.isEmpty()) {
        "Nessun file salvato"
    } else {
        parts.joinToString(" · ")
    }

    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                Text("Chiudi")
            }
        }
    }
}

@Composable
private fun CardSlotSelectorBar(
    slots: List<Int>,
    activeSlot: Int,
    isSwitching: Boolean,
    enabled: Boolean,
    onSelectSlot: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Scheda SD:",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        slots.forEach { slotId ->
            FilterChip(
                selected = activeSlot == slotId,
                enabled = enabled,
                onClick = { onSelectSlot(slotId) },
                label = { Text("Slot $slotId", maxLines = 1) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
        if (isSwitching) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun FilterChipBar(
    activeFilter: MediaFilter,
    isFilterIndexing: Boolean,
    sortOrder: GallerySortOrder,
    sortEnabled: Boolean,
    onSelectFilter: (MediaFilter) -> Unit,
    onToggleSortOrder: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MediaFilter.entries.forEach { filter ->
                FilterChip(
                    selected = activeFilter == filter,
                    onClick = { onSelectFilter(filter) },
                    label = { Text(filter.label, maxLines = 1) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                )
            }
            if (isFilterIndexing) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .size(14.dp)
                        .semantics { contentDescription = "Indicizzazione in corso" },
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        val sortIconRes = if (sortOrder == GallerySortOrder.NEWEST_FIRST) {
            R.drawable.ic_arrow_downward
        } else {
            R.drawable.ic_arrow_upward
        }
        FilterChip(
            selected = false,
            enabled = sortEnabled,
            onClick = onToggleSortOrder,
            leadingIcon = {
                Icon(
                    painter = painterResource(id = sortIconRes),
                    contentDescription = sortOrder.label,
                    modifier = Modifier.size(16.dp)
                )
            },
            label = {
                Text(
                    text = sortOrder.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            colors = FilterChipDefaults.filterChipColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                labelColor = MaterialTheme.colorScheme.onSurface,
                iconColor = MaterialTheme.colorScheme.primary
            )
        )
    }
}

@Composable
private fun PhotoGridTile(
    bitmap: ImageBitmap?,
    isRaf: Boolean,
    isSelected: Boolean,
    transferStatus: ItemTransferStatus,
    onClick: () -> Unit
) {
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    }
    val borderWidth = if (isSelected) 2.dp else 0.5.dp

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(borderWidth, borderColor, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }

        if (isRaf) {
            Surface(
                color = Color(0xCC111311),
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
            ) {
                Text(
                    text = "RAW",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }

        if (transferStatus != ItemTransferStatus.NONE) {
            val isOk = transferStatus == ItemTransferStatus.OK
            Surface(
                color = if (isOk) Color(0xCC283B27) else Color(0xCC93000A),
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
            ) {
                Text(
                    text = if (isOk) "OK" else "ERR",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (isOk) Color(0xFFCDE8CA) else Color(0xFFFFDAD6),
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }

        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Selezionato",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

@Composable
private fun SelectionActionBar(
    selectedJpegCount: Int,
    selectedRafCount: Int,
    qualityMode: JpegQualityMode,
    onSelectQualityMode: (JpegQualityMode) -> Unit,
    onDownload: () -> Unit,
    onClear: () -> Unit
) {
    val countLabel = buildString {
        when {
            selectedJpegCount > 0 && selectedRafCount > 0 ->
                append("$selectedJpegCount JPEG + $selectedRafCount RAW")
            selectedJpegCount > 0 ->
                append("$selectedJpegCount JPEG")
            else ->
                append("$selectedRafCount RAW")
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (selectedJpegCount > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Qualità JPEG:",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        JpegQualityMode.entries.forEach { mode ->
                            FilterChip(
                                selected = qualityMode == mode,
                                onClick = { onSelectQualityMode(mode) },
                                label = { Text(mode.label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = countLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TextButton(
                            onClick = onClear,
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("Deseleziona")
                        }
                    }

                    Button(onClick = onDownload) {
                        Text("Scarica")
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchProgressBar(
    progress: BatchProgressUi,
    onCancel: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${progress.currentItemIndex}/${progress.totalItems} · ${progress.filename}",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val bytesLabel = if (progress.totalBytes > 0L) {
                            "${formatByteSize(progress.bytesTransferred)} / ${formatByteSize(progress.totalBytes)}"
                        } else {
                            formatByteSize(progress.bytesTransferred)
                        }
                        Text(
                            text = bytesLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OutlinedButton(onClick = onCancel) {
                        Text("Annulla")
                    }
                }

                if (progress.totalBytes > 0L) {
                    val fraction = (progress.bytesTransferred.toFloat() / progress.totalBytes.toFloat())
                        .coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyGalleryPlaceholder(
    uiState: GalleryUiState,
    hasWirelessReady: Boolean,
    onConnectUsb: () -> Unit,
    onConnectWifi: () -> Unit,
    onConfigureWireless: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when {
                uiState.allHandles.isNotEmpty() && uiState.activeFilter != MediaFilter.ALL -> {
                    Text(
                        text = if (uiState.isFilterIndexing) {
                            "Ricerca ${uiState.activeFilter.label} sulla scheda SD…"
                        } else {
                            "Nessun file ${uiState.activeFilter.label} trovato."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                uiState.sessionState is SessionState.Ready -> {
                    Text(
                        text = "La scheda SD non contiene foto supportate.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                uiState.attachedUsbCamera != null &&
                    (uiState.sessionState is SessionState.Idle || uiState.sessionState is SessionState.Error) -> {
                    Text(
                        text = "Fujifilm rilevata su USB-C OTG.\nCollegati direttamente via cavo per massima velocità.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(onClick = onConnectUsb) {
                        Text("Connetti USB-C")
                    }
                }

                uiState.sessionState is SessionState.Idle || uiState.sessionState is SessionState.Error -> {
                    val configuredLabel = uiState.activeProfile?.displayName?.takeIf { it.isNotBlank() }
                        ?: uiState.bondedCameraName?.takeIf { it.isNotBlank() }
                    val ctaLabel = when {
                        !hasWirelessReady -> "Configura Wi-Fi / BLE"
                        FujifilmModelMatcher.isXt5Name(configuredLabel) -> "Connetti X-T5"
                        configuredLabel != null -> "Connetti $configuredLabel"
                        else -> "Connetti Wi-Fi"
                    }
                    Text(
                        text = "Collega una fotocamera Fujifilm via cavo USB-C oppure accendila per la connessione Wi-Fi.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = {
                            if (hasWirelessReady) {
                                onConnectWifi()
                            } else {
                                onConfigureWireless()
                            }
                        }
                    ) {
                        Text(ctaLabel)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DebugDiagnosticsSheet(
    entries: List<SessionLogEntry>,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    var copiedBanner by remember { mutableStateOf(false) }

    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) {
            listState.scrollToItem(entries.lastIndex)
        }
    }

    LaunchedEffect(copiedBanner) {
        if (copiedBanner) {
            delay(1500L)
            copiedBanner = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Log sessione (${entries.size}/300)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (copiedBanner) {
                        Text(
                            text = "Log copiato negli appunti",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(
                        onClick = onClear,
                        enabled = entries.isNotEmpty()
                    ) {
                        Text("Pulisci")
                    }
                    Button(
                        onClick = {
                            val text = entries.joinToString("\n") { it.formatted }
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("FujiManager Debug Log", text)
                            )
                            copiedBanner = true
                        },
                        enabled = entries.isNotEmpty()
                    ) {
                        Text(if (copiedBanner) "Copiato" else "Copia")
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

            if (entries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Nessun evento registrato in questa sessione.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.background)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(entries) { entry ->
                        Text(
                            text = entry.formatted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

private fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.0f KB".format(kb)
    val mb = kb / 1024.0
    return "%.1f MB".format(mb)
}
