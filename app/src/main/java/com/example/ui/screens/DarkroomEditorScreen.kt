package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.data.PersonalTasteEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.MediaPickerLimitHelper
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.viewmodel.EditorState
import com.example.viewmodel.GenerativeFilmUiState
import kotlin.math.max
import kotlin.math.roundToInt

@Composable
fun DarkroomEditorScreen(
    editorState: EditorState,
    sourceProfiles: List<SourceSensorDnaEntity>,
    targetProfiles: List<TargetCameraDnaEntity>,
    selectedSourceId: Long?,
    selectedTargetId: String,
    selectedBrand: CameraBrandSystem,
    personalTaste: PersonalTasteEntity?,
    onImportPhotos: (List<Uri>) -> Unit,
    onSelectQueuePhoto: (Int) -> Unit = {},
    onExportBatchQueue: () -> Unit = {},
    onCancelBatchExport: () -> Unit = {},
    onSelectSource: (SourceSensorDnaEntity) -> Unit,
    onSelectBrand: (CameraBrandSystem) -> Unit,
    onSelectTarget: (TargetCameraDnaEntity) -> Unit,
    onUpdateSliders: ((EditSliders) -> EditSliders) -> Unit,
    onToggleBeforeAfter: (Boolean) -> Unit,
    onUpdateSplitFraction: (Float) -> Unit,
    onRunSceneAiMatch: () -> Unit,
    onRunGenerativeFilm: (String) -> Unit,
    onToggleGenerativeOutput: (Boolean) -> Unit,
    onSaveCustomRecipe: (String) -> Unit,
    onExportMasterJpeg: () -> Unit,
    onDismissBanner: () -> Unit
) {
    val safeMaxPickItems = remember { MediaPickerLimitHelper.getSafeMaxPickLimit(50) }
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) onImportPhotos(uris)
    }

    var showSaveRecipeDialog by rememberSaveable { mutableStateOf(false) }
    var customRecipeName by rememberSaveable { mutableStateOf("") }
    var showSourceSelectorSheet by rememberSaveable { mutableStateOf(false) }
    var generativeHint by rememberSaveable { mutableStateOf("") }

    val activeSource = sourceProfiles.firstOrNull { it.id == selectedSourceId } ?: sourceProfiles.firstOrNull()
    val filteredTargets = remember(targetProfiles, selectedBrand) {
        val list = targetProfiles.filter { it.brandSystem == selectedBrand.name }
        list.ifEmpty { targetProfiles }
    }

    if (showSaveRecipeDialog) {
        AlertDialog(
            onDismissRequest = { showSaveRecipeDialog = false },
            title = { Text("Simpan Resep Optik Kustom") },
            text = {
                OutlinedTextField(
                    value = customRecipeName,
                    onValueChange = { customRecipeName = it },
                    label = { Text("Nama Resep (mis. Leica M Street Tropis)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    onSaveCustomRecipe(customRecipeName)
                    customRecipeName = ""
                    showSaveRecipeDialog = false
                }) {
                    Text("Simpan")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveRecipeDialog = false }) {
                    Text("Batal")
                }
            }
        )
    }

    if (showSourceSelectorSheet) {
        AlertDialog(
            onDismissRequest = { showSourceSelectorSheet = false },
            title = { Text("Pilih Profil Sensor DNA Sumber") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    sourceProfiles.forEach { src ->
                        Surface(
                            color = if (src.id == selectedSourceId) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelectSource(src)
                                    showSourceSelectorSheet = false
                                }
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(src.profileName, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "Presisi ${src.maturityScore}% • ${src.sampleCount} sampel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSourceSelectorSheet = false }) {
                    Text("Tutup")
                }
            }
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isWideTablet = maxWidth >= 700.dp

        if (isWideTablet) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .weight(1.15f)
                        .fillMaxHeight()
                        .padding(12.dp)
                ) {
                    DarkroomCanvasSection(
                        editorState = editorState,
                        activeSource = activeSource,
                        onOpenSourceSheet = { showSourceSelectorSheet = true },
                        onPickPhoto = {
                            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        onSelectQueuePhoto = onSelectQueuePhoto,
                        onExportBatchQueue = onExportBatchQueue,
                        onCancelBatchExport = onCancelBatchExport,
                        onToggleBeforeAfter = onToggleBeforeAfter,
                        onUpdateSplitFraction = onUpdateSplitFraction,
                        onExportMasterJpeg = onExportMasterJpeg,
                        onDismissBanner = onDismissBanner,
                        fillHeight = true
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(0.85f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    DarkroomControlsSection(
                        editorState = editorState,
                        filteredTargets = filteredTargets,
                        selectedTargetId = selectedTargetId,
                        selectedBrand = selectedBrand,
                        personalTaste = personalTaste,
                        generativeHint = generativeHint,
                        onGenerativeHintChange = { generativeHint = it },
                        onSelectBrand = onSelectBrand,
                        onSelectTarget = onSelectTarget,
                        onUpdateSliders = onUpdateSliders,
                        onRunSceneAiMatch = onRunSceneAiMatch,
                        onRunGenerativeFilm = { onRunGenerativeFilm(generativeHint) },
                        onToggleGenerativeOutput = onToggleGenerativeOutput,
                        onOpenSaveRecipeDialog = { showSaveRecipeDialog = true }
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("darkroom_scroll_container"),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                DarkroomCanvasSection(
                    editorState = editorState,
                    activeSource = activeSource,
                    onOpenSourceSheet = { showSourceSelectorSheet = true },
                    onPickPhoto = {
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onSelectQueuePhoto = onSelectQueuePhoto,
                    onExportBatchQueue = onExportBatchQueue,
                    onCancelBatchExport = onCancelBatchExport,
                    onToggleBeforeAfter = onToggleBeforeAfter,
                    onUpdateSplitFraction = onUpdateSplitFraction,
                    onExportMasterJpeg = onExportMasterJpeg,
                    onDismissBanner = onDismissBanner,
                    fillHeight = false
                )

                DarkroomControlsSection(
                    editorState = editorState,
                    filteredTargets = filteredTargets,
                    selectedTargetId = selectedTargetId,
                    selectedBrand = selectedBrand,
                    personalTaste = personalTaste,
                    generativeHint = generativeHint,
                    onGenerativeHintChange = { generativeHint = it },
                    onSelectBrand = onSelectBrand,
                    onSelectTarget = onSelectTarget,
                    onUpdateSliders = onUpdateSliders,
                    onRunSceneAiMatch = onRunSceneAiMatch,
                    onRunGenerativeFilm = { onRunGenerativeFilm(generativeHint) },
                    onToggleGenerativeOutput = onToggleGenerativeOutput,
                    onOpenSaveRecipeDialog = { showSaveRecipeDialog = true }
                )
            }
        }
    }
}

@Composable
private fun DarkroomCanvasSection(
    editorState: EditorState,
    activeSource: SourceSensorDnaEntity?,
    onOpenSourceSheet: () -> Unit,
    onPickPhoto: () -> Unit,
    onSelectQueuePhoto: (Int) -> Unit,
    onExportBatchQueue: () -> Unit,
    onCancelBatchExport: () -> Unit,
    onToggleBeforeAfter: (Boolean) -> Unit,
    onUpdateSplitFraction: (Float) -> Unit,
    onExportMasterJpeg: () -> Unit,
    onDismissBanner: () -> Unit,
    fillHeight: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Top Action & Auto-EXIF Source Match Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(
                    1.dp,
                    if (editorState.isExactSourceMatch) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier
                    .weight(1f)
                    .clickable { onOpenSourceSheet() }
                    .testTag("editor_source_dna_chip")
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Text(
                        text = if (editorState.isExactSourceMatch) "AUTO-EXIF MATCHED DNA" else "SOURCE DNA (PILIH MANUAL)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Text(
                        text = "${activeSource?.profileName ?: "Default"} • ${editorState.exifInfo?.subLens?.shortTag ?: "MAIN"}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            OutlinedButton(
                onClick = onPickPhoto,
                contentPadding = PaddingValues(horizontal = 12.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("editor_import_photo_btn")
            ) {
                Icon(Icons.Filled.PhotoLibrary, contentDescription = "Impor foto lain", modifier = Modifier.size(18.dp))
            }

            Spacer(modifier = Modifier.width(6.dp))

            Button(
                onClick = onExportMasterJpeg,
                enabled = !editorState.isExportingMaster,
                contentPadding = PaddingValues(horizontal = 14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("editor_export_master_btn")
            ) {
                if (editorState.isExportingMaster) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Simpan 100%", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        if (!editorState.statusBanner.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onDismissBanner() }
            ) {
                Text(
                    text = editorState.statusBanner,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        // Main Interactive Optical Canvas (Before/After Split + Live RGB Histogram)
        val canvasHeightMod = if (fillHeight) Modifier.weight(1f) else Modifier.height(320.dp)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .then(canvasHeightMod),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF09090B)),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shape = MaterialTheme.shapes.large
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(editorState.showBeforeAfterSplit) {
                        if (editorState.showBeforeAfterSplit) {
                            detectHorizontalDragGestures { change, _ ->
                                val frac = (change.position.x / size.width.toFloat()).coerceIn(0.05f, 0.95f)
                                onUpdateSplitFraction(frac)
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val genState = editorState.generativeState
                val activeOutputBitmap = if (editorState.showGenerativeOutput && genState is GenerativeFilmUiState.Success) {
                    genState.bitmap
                } else {
                    editorState.renderedPreviewBitmap ?: editorState.originalPreviewBitmap
                }

                if (editorState.showGenerativeOutput && genState is GenerativeFilmUiState.Loading) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.secondary)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Mensintesis fisika optik & emulsi film via Gemini Nano Banana 2.1 (30–60 detik)...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                } else if (activeOutputBitmap != null) {
                    Image(
                        bitmap = activeOutputBitmap.asImageBitmap(),
                        contentDescription = "Pratinjau hasil optik G-ColorLab",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )

                    // Split Before/After Loupe Overlay
                    val origBmp = editorState.originalPreviewBitmap
                    if (editorState.showBeforeAfterSplit && origBmp != null) {
                        val split = editorState.splitFraction
                        Image(
                            bitmap = origBmp.asImageBitmap(),
                            contentDescription = "Foto asli sebelum diproses",
                            modifier = Modifier
                                .fillMaxSize()
                                .drawWithContent {
                                    clipRect(right = size.width * split) {
                                        this@drawWithContent.drawContent()
                                    }
                                    val lineX = size.width * split
                                    drawLine(
                                        color = Color(0xFFD4AF6A),
                                        start = Offset(lineX, 0f),
                                        end = Offset(lineX, size.height),
                                        strokeWidth = 2.dp.toPx()
                                    )
                                },
                            contentScale = ContentScale.Fit
                        )
                    }
                }

                // Top-Right Live 64-Bin RGB Optical Histogram Overlay
                RgbHistogramMiniOverlay(
                    histR = editorState.histR,
                    histG = editorState.histG,
                    histB = editorState.histB,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                )

                // Bottom-Left Split Compare Toggle Pill
                Surface(
                    color = if (editorState.showBeforeAfterSplit) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.68f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(10.dp)
                        .clickable { onToggleBeforeAfter(!editorState.showBeforeAfterSplit) }
                        .testTag("toggle_before_after_btn")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.Compare,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (editorState.showBeforeAfterSplit) "GESER SPLIT AKTIF" else "BEFORE / AFTER",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                    }
                }
            }
        }

        // Compact Memory-Safe Session Filmstrip & Sequential Batch Export Queue (shown when >1 photo imported)
        if (editorState.sessionQueueUris.size > 1) {
            SessionFilmstripQueueBar(
                queueUris = editorState.sessionQueueUris,
                activeIndex = editorState.activeQueueIndex,
                isBatchExporting = editorState.isBatchExporting,
                batchCompleted = editorState.batchExportCompleted,
                batchTotal = editorState.batchExportTotal,
                onSelectIndex = onSelectQueuePhoto,
                onExportBatch = onExportBatchQueue,
                onCancelBatch = onCancelBatchExport
            )
        }
    }
}

@Composable
private fun SessionFilmstripQueueBar(
    queueUris: List<Uri>,
    activeIndex: Int,
    isBatchExporting: Boolean,
    batchCompleted: Int,
    batchTotal: Int,
    onSelectIndex: (Int) -> Unit,
    onExportBatch: () -> Unit,
    onCancelBatch: () -> Unit
) {
    val context = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("editor_session_filmstrip")
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Collections,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "ANTREAN SESI • ${activeIndex + 1} / ${queueUris.size} FOTO",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                if (isBatchExporting) {
                    OutlinedButton(
                        onClick = onCancelBatch,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("editor_cancel_batch_export_btn")
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Batalkan batch ekspor",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Batal ($batchCompleted/$batchTotal)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onExportBatch,
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("editor_batch_export_btn")
                    ) {
                        Icon(
                            Icons.Filled.Download,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Batch Simpan (${queueUris.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }

            if (isBatchExporting && batchTotal > 0) {
                val frac = (batchCompleted.toFloat() / batchTotal.coerceAtLeast(1).toFloat()).coerceIn(0.03f, 1f)
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = MaterialTheme.colorScheme.secondary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(queueUris, key = { idx, uri -> "$idx-$uri" }) { idx, uri ->
                    val isSelected = idx == activeIndex
                    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = borderColor,
                                shape = RoundedCornerShape(8.dp)
                            )
                            .clickable { onSelectIndex(idx) }
                            .testTag("filmstrip_item_$idx")
                    ) {
                        AsyncImage(
                            model = remember(uri) {
                                ImageRequest.Builder(context)
                                    .data(uri)
                                    .size(160)
                                    .crossfade(true)
                                    .build()
                            },
                            contentDescription = "Foto antrean ${idx + 1}",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Surface(
                            color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(topStart = 6.dp),
                            modifier = Modifier.align(Alignment.BottomEnd)
                        ) {
                            Text(
                                text = "${idx + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DarkroomControlsSection(
    editorState: EditorState,
    filteredTargets: List<TargetCameraDnaEntity>,
    selectedTargetId: String,
    selectedBrand: CameraBrandSystem,
    personalTaste: PersonalTasteEntity?,
    generativeHint: String,
    onGenerativeHintChange: (String) -> Unit,
    onSelectBrand: (CameraBrandSystem) -> Unit,
    onSelectTarget: (TargetCameraDnaEntity) -> Unit,
    onUpdateSliders: ((EditSliders) -> EditSliders) -> Unit,
    onRunSceneAiMatch: () -> Unit,
    onRunGenerativeFilm: () -> Unit,
    onToggleGenerativeOutput: (Boolean) -> Unit,
    onOpenSaveRecipeDialog: () -> Unit
) {
    // 1. Camera Brand Selector Tabs (Leica, Ricoh GR, Fujifilm, Hasselblad, Custom)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(CameraBrandSystem.entries) { brand ->
            FilterChip(
                selected = selectedBrand == brand,
                onClick = { onSelectBrand(brand) },
                label = { Text(brand.displayName, style = MaterialTheme.typography.labelLarge) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = Color.White
                ),
                modifier = Modifier.testTag("brand_chip_${brand.name.lowercase()}")
            )
        }
    }

    // 2. One-Tap Camera Profile Dial Strip
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(filteredTargets, key = { it.id }) { tgt ->
            val selected = tgt.id == selectedTargetId
            Card(
                modifier = Modifier
                    .width(168.dp)
                    .clickable { onSelectTarget(tgt) }
                    .testTag("editor_profile_card_${tgt.id}"),
                colors = CardDefaults.cardColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface
                ),
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline
                ),
                shape = MaterialTheme.shapes.medium
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = tgt.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = tgt.subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    // 3. Hybrid AI Optical Controls (Scene-Aware AI Match + Generative Film Re-Synthesis)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onRunSceneAiMatch,
                    enabled = !editorState.isSceneAiLoading,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("btn_scene_ai_match"),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary)
                ) {
                    if (editorState.isSceneAiLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Scene AI Match", style = MaterialTheme.typography.labelLarge)
                }

                Button(
                    onClick = onRunGenerativeFilm,
                    enabled = editorState.generativeState !is GenerativeFilmUiState.Loading,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("btn_generative_film_render"),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Text(
                        "AI Film Render",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            OutlinedTextField(
                value = generativeHint,
                onValueChange = onGenerativeHintChange,
                label = { Text("Nuansa ekstra AI Generatif opsional (mis. golden hour halation)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (!editorState.sceneAiNote.isNullOrBlank()) {
                Text(
                    text = "AI Colorist: ${editorState.sceneAiNote}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
            if (!editorState.sceneAiError.isNullOrBlank()) {
                Text(
                    text = editorState.sceneAiError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            when (val gs = editorState.generativeState) {
                is GenerativeFilmUiState.Error -> {
                    Text(
                        text = gs.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                is GenerativeFilmUiState.Success -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Tampilkan Hasil Sintesis AI Generatif",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Switch(
                            checked = editorState.showGenerativeOutput,
                            onCheckedChange = onToggleGenerativeOutput
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    // 4. Precision 6-Stage Optical Physics Sliders & Personalization Switches
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Konsol Fisika Optik 6-Lapis", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = onOpenSaveRecipeDialog,
                    modifier = Modifier.testTag("btn_save_custom_recipe")
                ) {
                    Icon(Icons.Filled.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Simpan Resep")
                }
            }

            val s = editorState.sliders
            OpticalDialSlider(
                label = "Intensitas Karakter",
                valueText = "${(s.intensity * 100).roundToInt()}%",
                value = s.intensity,
                range = 0f..1.30f,
                onValueChange = { v -> onUpdateSliders { it.copy(intensity = v) } }
            )
            OpticalDialSlider(
                label = "3D Optical Pop & De-Digitalize (MTF)",
                valueText = "${(s.opticalPopDeDigitalize * 100).roundToInt()}%",
                value = s.opticalPopDeDigitalize,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSliders { it.copy(opticalPopDeDigitalize = v) } }
            )
            OpticalDialSlider(
                label = "Skin-Tone Memory Lock",
                valueText = "${(s.skinToneLock * 100).roundToInt()}%",
                value = s.skinToneLock,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSliders { it.copy(skinToneLock = v) } }
            )
            OpticalDialSlider(
                label = "Micro-Texture / X-Trans Grain",
                valueText = "${(s.microTextureGrain * 100).roundToInt()}%",
                value = s.microTextureGrain,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSliders { it.copy(microTextureGrain = v) } }
            )
            OpticalDialSlider(
                label = "Red-Layer Emulsion Halation",
                valueText = "${(s.emulsionHalation * 100).roundToInt()}%",
                value = s.emulsionHalation,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSliders { it.copy(emulsionHalation = v) } }
            )
            OpticalDialSlider(
                label = "Pre-Curve Lens Cos⁴ Falloff",
                valueText = "${(s.lensFalloff * 100).roundToInt()}%",
                value = s.lensFalloff,
                range = 0f..0.85f,
                onValueChange = { v -> onUpdateSliders { it.copy(lensFalloff = v) } }
            )
            OpticalDialSlider(
                label = "Warmth Bias",
                valueText = "${if (s.warmthBias >= 0) "+" else ""}${(s.warmthBias * 100).roundToInt()}",
                value = s.warmthBias,
                range = -0.45f..0.45f,
                onValueChange = { v -> onUpdateSliders { it.copy(warmthBias = v) } }
            )

            // Signature Taste & Exhibition Optical Frame Toggles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Terapkan Signature Taste Pribadi", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "Dipelajari dari ${personalTaste?.editCount ?: 0} preferensi ekspor Anda",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = s.applySignatureTaste,
                    onCheckedChange = { checked -> onUpdateSliders { it.copy(applySignatureTaste = checked) } }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Bingkai Cetak Galeri & EXIF Stamp", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "Kertas baryta hangat dengan ukiran kamera & eksposur",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = s.opticalFrameStamp,
                    onCheckedChange = { checked -> onUpdateSliders { it.copy(opticalFrameStamp = checked) } },
                    modifier = Modifier.testTag("switch_optical_frame")
                )
            }
        }
    }
}

@Composable
private fun OpticalDialSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            Text(valueText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.secondary,
                activeTrackColor = MaterialTheme.colorScheme.primary
            )
        )
    }
}

@Composable
private fun RgbHistogramMiniOverlay(
    histR: IntArray,
    histG: IntArray,
    histB: IntArray,
    modifier: Modifier = Modifier
) {
    Surface(
        color = Color.Black.copy(alpha = 0.65f),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.2f)),
        modifier = modifier.size(width = 104.dp, height = 46.dp)
    ) {
        Canvas(modifier = Modifier.padding(4.dp)) {
            val maxPeak = max(
                1,
                max(histR.maxOrNull() ?: 1, max(histG.maxOrNull() ?: 1, histB.maxOrNull() ?: 1))
            ).toFloat()

            fun drawChannel(bins: IntArray, col: Color) {
                val path = Path()
                val stepX = size.width / (bins.size - 1).coerceAtLeast(1)
                bins.forEachIndexed { idx, count ->
                    val x = idx * stepX
                    val y = size.height * (1f - (count / maxPeak).coerceIn(0f, 1f))
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color = col, style = Stroke(width = 1.2.dp.toPx()))
            }

            drawChannel(histR, Color(0xFFFF5252).copy(alpha = 0.85f))
            drawChannel(histG, Color(0xFF69F0AE).copy(alpha = 0.80f))
            drawChannel(histB, Color(0xFF448AFF).copy(alpha = 0.85f))
        }
    }
}
