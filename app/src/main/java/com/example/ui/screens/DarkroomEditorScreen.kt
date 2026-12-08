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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ViewCarousel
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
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
import com.example.engine.CubeLutExporter
import com.example.engine.MediaPickerLimitHelper
import com.example.model.CameraAspectMode
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExportJpegQuality
import com.example.model.LutExportMode
import com.example.viewmodel.EditorState
import com.example.viewmodel.GenerativeFilmUiState
import java.util.Locale
import kotlin.math.abs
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
    exportJpegQuality: ExportJpegQuality = ExportJpegQuality.DEFAULT,
    lutExportMode: LutExportMode = LutExportMode.PURE_TARGET_D65,
    onSelectExportJpegQuality: (ExportJpegQuality) -> Unit = {},
    onSelectLutExportMode: (LutExportMode) -> Unit = {},
    onImportPhotos: (List<Uri>) -> Unit,
    onAppendQueuePhotos: (List<Uri>) -> Unit = {},
    onRemoveQueuePhoto: (Int) -> Unit = {},
    onSelectQueuePhoto: (Int) -> Unit = {},
    onExportBatchQueue: () -> Unit = {},
    onCancelBatchExport: () -> Unit = {},
    onSelectSource: (SourceSensorDnaEntity) -> Unit,
    onSelectBrand: (CameraBrandSystem) -> Unit,
    onSelectTarget: (TargetCameraDnaEntity) -> Unit,
    onSelectEditorAspectCrop: (CameraAspectMode?) -> Unit = {},
    onResetSliders: () -> Unit = {},
    onUpdateSliders: ((EditSliders) -> EditSliders) -> Unit,
    onUpdateSlidersInteractive: ((EditSliders) -> EditSliders) -> Unit = onUpdateSliders,
    onSliderDragFinished: () -> Unit = {},
    onToggleBeforeAfter: (Boolean) -> Unit,
    onUpdateSplitFraction: (Float) -> Unit,
    onRunSceneAiMatch: () -> Unit,
    onRunGenerativeFilm: (String) -> Unit,
    onToggleGenerativeOutput: (Boolean) -> Unit,
    onSaveCustomRecipe: (String) -> Unit,
    onExportMasterJpeg: () -> Unit,
    onExportCubeLut: (Uri) -> Unit = {},
    onExportPanoramaCarousel: () -> Unit = {},
    onDismissBanner: () -> Unit
) {
    val safeMaxPickItems = remember { MediaPickerLimitHelper.getSafeMaxPickLimit(50) }
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) onImportPhotos(uris)
    }
    val appendQueuePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) onAppendQueuePhotos(uris)
    }

    val cubeLutSaver = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) onExportCubeLut(uri)
    }

    var showSaveRecipeDialog by rememberSaveable { mutableStateOf(false) }
    var customRecipeName by rememberSaveable { mutableStateOf("") }
    var showSourceSelectorSheet by rememberSaveable { mutableStateOf(false) }
    var generativeHint by rememberSaveable { mutableStateOf("") }

    val activeSource = sourceProfiles.firstOrNull { it.id == selectedSourceId } ?: sourceProfiles.firstOrNull()
    val activeTarget = targetProfiles.firstOrNull { it.id == selectedTargetId } ?: targetProfiles.firstOrNull()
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
                        exportJpegQuality = exportJpegQuality,
                        onOpenSourceSheet = { showSourceSelectorSheet = true },
                        onPickPhoto = {
                            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        onAppendPhotos = {
                            appendQueuePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        onRemoveQueuePhoto = onRemoveQueuePhoto,
                        onSelectQueuePhoto = onSelectQueuePhoto,
                        onExportBatchQueue = onExportBatchQueue,
                        onCancelBatchExport = onCancelBatchExport,
                        onSelectAspectCrop = onSelectEditorAspectCrop,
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
                        activeTarget = activeTarget,
                        filteredTargets = filteredTargets,
                        selectedTargetId = selectedTargetId,
                        selectedBrand = selectedBrand,
                        personalTaste = personalTaste,
                        exportJpegQuality = exportJpegQuality,
                        lutExportMode = lutExportMode,
                        onSelectExportJpegQuality = onSelectExportJpegQuality,
                        onSelectLutExportMode = onSelectLutExportMode,
                        generativeHint = generativeHint,
                        onGenerativeHintChange = { generativeHint = it },
                        onSelectBrand = onSelectBrand,
                        onSelectTarget = onSelectTarget,
                        onResetSliders = onResetSliders,
                        onUpdateSliders = onUpdateSliders,
                        onUpdateSlidersInteractive = onUpdateSlidersInteractive,
                        onSliderDragFinished = onSliderDragFinished,
                        onRunSceneAiMatch = onRunSceneAiMatch,
                        onRunGenerativeFilm = { onRunGenerativeFilm(generativeHint) },
                        onToggleGenerativeOutput = onToggleGenerativeOutput,
                        onOpenSaveRecipeDialog = { showSaveRecipeDialog = true },
                        onRequestExportCubeLut = {
                            cubeLutSaver.launch(
                                CubeLutExporter.buildSafeLutFileName(activeTarget?.name ?: "GColorLab", lutExportMode)
                            )
                        },
                        onExportPanoramaCarousel = onExportPanoramaCarousel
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
                    exportJpegQuality = exportJpegQuality,
                    onOpenSourceSheet = { showSourceSelectorSheet = true },
                    onPickPhoto = {
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onAppendPhotos = {
                        appendQueuePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onRemoveQueuePhoto = onRemoveQueuePhoto,
                    onSelectQueuePhoto = onSelectQueuePhoto,
                    onExportBatchQueue = onExportBatchQueue,
                    onCancelBatchExport = onCancelBatchExport,
                    onSelectAspectCrop = onSelectEditorAspectCrop,
                    onToggleBeforeAfter = onToggleBeforeAfter,
                    onUpdateSplitFraction = onUpdateSplitFraction,
                    onExportMasterJpeg = onExportMasterJpeg,
                    onDismissBanner = onDismissBanner,
                    fillHeight = false
                )

                DarkroomControlsSection(
                    editorState = editorState,
                    activeTarget = activeTarget,
                    filteredTargets = filteredTargets,
                    selectedTargetId = selectedTargetId,
                    selectedBrand = selectedBrand,
                    personalTaste = personalTaste,
                    exportJpegQuality = exportJpegQuality,
                    lutExportMode = lutExportMode,
                    onSelectExportJpegQuality = onSelectExportJpegQuality,
                    onSelectLutExportMode = onSelectLutExportMode,
                    generativeHint = generativeHint,
                    onGenerativeHintChange = { generativeHint = it },
                    onSelectBrand = onSelectBrand,
                    onSelectTarget = onSelectTarget,
                    onResetSliders = onResetSliders,
                    onUpdateSliders = onUpdateSliders,
                    onUpdateSlidersInteractive = onUpdateSlidersInteractive,
                    onSliderDragFinished = onSliderDragFinished,
                    onRunSceneAiMatch = onRunSceneAiMatch,
                    onRunGenerativeFilm = { onRunGenerativeFilm(generativeHint) },
                    onToggleGenerativeOutput = onToggleGenerativeOutput,
                    onOpenSaveRecipeDialog = { showSaveRecipeDialog = true },
                    onRequestExportCubeLut = {
                        cubeLutSaver.launch(
                            CubeLutExporter.buildSafeLutFileName(activeTarget?.name ?: "GColorLab", lutExportMode)
                        )
                    },
                    onExportPanoramaCarousel = onExportPanoramaCarousel
                )
            }
        }
    }
}

@Composable
private fun DarkroomCanvasSection(
    editorState: EditorState,
    activeSource: SourceSensorDnaEntity?,
    exportJpegQuality: ExportJpegQuality,
    onOpenSourceSheet: () -> Unit,
    onPickPhoto: () -> Unit,
    onAppendPhotos: () -> Unit,
    onRemoveQueuePhoto: (Int) -> Unit,
    onSelectQueuePhoto: (Int) -> Unit,
    onExportBatchQueue: () -> Unit,
    onCancelBatchExport: () -> Unit,
    onSelectAspectCrop: (CameraAspectMode?) -> Unit,
    onToggleBeforeAfter: (Boolean) -> Unit,
    onUpdateSplitFraction: (Float) -> Unit,
    onExportMasterJpeg: () -> Unit,
    onDismissBanner: () -> Unit,
    fillHeight: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                Icon(Icons.Filled.PhotoLibrary, contentDescription = "Impor foto baru", modifier = Modifier.size(18.dp))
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
                    Text("Simpan ${exportJpegQuality.quality}%", style = MaterialTheme.typography.labelLarge)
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

        var zoomScale by remember(editorState.sourceUri) { mutableFloatStateOf(1f) }
        var panOffset by remember(editorState.sourceUri) { mutableStateOf(Offset.Zero) }
        val latestSplitEnabled by rememberUpdatedState(editorState.showBeforeAfterSplit)
        val latestSplitFraction by rememberUpdatedState(editorState.splitFraction)
        val latestUpdateSplit by rememberUpdatedState(onUpdateSplitFraction)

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
                    .clipToBounds()
                    .testTag("darkroom_preview_canvas")
                    .pointerInput(editorState.sourceUri) {
                        detectTapGestures(
                            onDoubleTap = {
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                        )
                    }
                    .pointerInput(editorState.sourceUri) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            val splitLineX = w * latestSplitFraction
                            val handleCenterY = h * 0.5f

                            val touchOnSplitHandle = latestSplitEnabled &&
                                abs(firstDown.position.x - splitLineX) <= 28.dp.toPx() &&
                                abs(firstDown.position.y - handleCenterY) <= 44.dp.toPx()

                            var draggingSplitHandle = if (zoomScale > 1.05f) {
                                touchOnSplitHandle
                            } else {
                                latestSplitEnabled && (touchOnSplitHandle || abs(firstDown.position.x - splitLineX) <= 36.dp.toPx() || zoomScale <= 1.02f)
                            }

                            do {
                                val event = awaitPointerEvent()
                                val activePointers = event.changes.filter { it.pressed }
                                if (activePointers.size >= 2) {
                                    draggingSplitHandle = false
                                    val zoomDelta = event.calculateZoom()
                                    val panDelta = event.calculatePan()
                                    val newScale = (zoomScale * zoomDelta).coerceIn(1f, 4f)
                                    val maxX = (w * (newScale - 1f)) * 0.5f
                                    val maxY = (h * (newScale - 1f)) * 0.5f
                                    zoomScale = newScale
                                    panOffset = if (newScale <= 1.01f) {
                                        Offset.Zero
                                    } else {
                                        Offset(
                                            x = (panOffset.x + panDelta.x).coerceIn(-maxX, maxX),
                                            y = (panOffset.y + panDelta.y).coerceIn(-maxY, maxY)
                                        )
                                    }
                                    event.changes.forEach { ch ->
                                        if (ch.positionChanged()) ch.consume()
                                    }
                                } else if (activePointers.size == 1) {
                                    val ch = activePointers[0]
                                    val panDelta = event.calculatePan()
                                    if (draggingSplitHandle && abs(panDelta.x) > 0.25f) {
                                        val frac = (ch.position.x / w).coerceIn(0.05f, 0.95f)
                                        latestUpdateSplit(frac)
                                        if (ch.positionChanged()) ch.consume()
                                    } else if (zoomScale > 1.02f && (abs(panDelta.x) > 0.25f || abs(panDelta.y) > 0.25f)) {
                                        val maxX = (w * (zoomScale - 1f)) * 0.5f
                                        val maxY = (h * (zoomScale - 1f)) * 0.5f
                                        panOffset = Offset(
                                            x = (panOffset.x + panDelta.x).coerceIn(-maxX, maxX),
                                            y = (panOffset.y + panDelta.y).coerceIn(-maxY, maxY)
                                        )
                                        if (ch.positionChanged()) ch.consume()
                                    }
                                }
                            } while (event.changes.any { it.pressed })

                            if (zoomScale < 1.02f) {
                                zoomScale = 1f
                                panOffset = Offset.Zero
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
                            text = "Mensintesis fisika optik & emulsi film via Gemini AI (30–60 detik)...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                } else if (activeOutputBitmap != null) {
                    val zoomLayerMod = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = zoomScale
                            scaleY = zoomScale
                            translationX = panOffset.x
                            translationY = panOffset.y
                        }

                    Image(
                        bitmap = activeOutputBitmap.asImageBitmap(),
                        contentDescription = "Pratinjau hasil optik G-ColorLab",
                        modifier = zoomLayerMod,
                        contentScale = ContentScale.Fit
                    )

                    // Geometry-matched Before/After Split (uses comparisonOriginalBitmap with identical crop & frame padding)
                    val origBmp = editorState.comparisonOriginalBitmap ?: editorState.originalPreviewBitmap
                    if (editorState.showBeforeAfterSplit && origBmp != null) {
                        val split = editorState.splitFraction
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .drawWithContent {
                                    clipRect(right = size.width * split) {
                                        this@drawWithContent.drawContent()
                                    }
                                    val lineX = size.width * split
                                    val midY = size.height * 0.5f
                                    drawLine(
                                        color = Color(0xFFD4AF6A),
                                        start = Offset(lineX, 0f),
                                        end = Offset(lineX, size.height),
                                        strokeWidth = 2.dp.toPx()
                                    )
                                    drawCircle(
                                        color = Color(0xCC09090B),
                                        radius = 16.dp.toPx(),
                                        center = Offset(lineX, midY)
                                    )
                                    drawCircle(
                                        color = Color(0xFFD4AF6A),
                                        radius = 14.dp.toPx(),
                                        center = Offset(lineX, midY)
                                    )
                                    val gripHalfH = 5.dp.toPx()
                                    val gripGap = 3.dp.toPx()
                                    drawLine(
                                        color = Color(0xFF09090B),
                                        start = Offset(lineX - gripGap, midY - gripHalfH),
                                        end = Offset(lineX - gripGap, midY + gripHalfH),
                                        strokeWidth = 1.6.dp.toPx()
                                    )
                                    drawLine(
                                        color = Color(0xFF09090B),
                                        start = Offset(lineX + gripGap, midY - gripHalfH),
                                        end = Offset(lineX + gripGap, midY + gripHalfH),
                                        strokeWidth = 1.6.dp.toPx()
                                    )
                                }
                        ) {
                            Image(
                                bitmap = origBmp.asImageBitmap(),
                                contentDescription = "Foto asli sebelum diproses",
                                modifier = zoomLayerMod,
                                contentScale = ContentScale.Fit
                            )
                        }
                    }
                }

                if (zoomScale > 1.02f) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.75f),
                        shape = RoundedCornerShape(6.dp),
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.secondary),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                            .clickable {
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                            .testTag("zoom_loupe_reset_badge")
                    ) {
                        Text(
                            text = String.format(Locale.US, "%.1fx • Ketuk 2× Reset", zoomScale),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                RgbHistogramMiniOverlay(
                    histR = editorState.histR,
                    histG = editorState.histG,
                    histB = editorState.histB,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                )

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

        // Non-Destructive Aspect Ratio Crop Selector (applies to Single Preview, Master Export & Batch Export)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "aspect_orig") {
                FilterChip(
                    selected = editorState.editorAspectCrop == null,
                    onClick = { onSelectAspectCrop(null) },
                    label = { Text("Rasio Asli", style = MaterialTheme.typography.labelMedium) },
                    modifier = Modifier.testTag("editor_aspect_original")
                )
            }
            items(CameraAspectMode.entries, key = { it.name }) { mode ->
                FilterChip(
                    selected = editorState.editorAspectCrop == mode,
                    onClick = { onSelectAspectCrop(mode) },
                    label = { Text(mode.label, style = MaterialTheme.typography.labelMedium) },
                    modifier = Modifier.testTag("editor_aspect_${mode.name.lowercase()}")
                )
            }
        }

        if (editorState.sessionQueueUris.size > 1 || editorState.sourceUri != null && editorState.sessionQueueUris.isNotEmpty()) {
            SessionFilmstripQueueBar(
                queueUris = editorState.sessionQueueUris,
                activeIndex = editorState.activeQueueIndex,
                isBatchExporting = editorState.isBatchExporting,
                batchCompleted = editorState.batchExportCompleted,
                batchTotal = editorState.batchExportTotal,
                onSelectIndex = onSelectQueuePhoto,
                onAppendPhotos = onAppendPhotos,
                onRemoveIndex = onRemoveQueuePhoto,
                onExportBatch = onExportBatchQueue,
                onCancelBatch = onCancelBatchExport
            )
        } else if (editorState.sourceUri != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = onAppendPhotos,
                    modifier = Modifier.testTag("editor_start_batch_queue_btn")
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Tambah Foto ke Antrean Batch", style = MaterialTheme.typography.labelMedium)
                }
            }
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
    onAppendPhotos: () -> Unit,
    onRemoveIndex: (Int) -> Unit,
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
                Spacer(modifier = Modifier.width(6.dp))
                if (!isBatchExporting) {
                    OutlinedButton(
                        onClick = onAppendPhotos,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .height(42.dp)
                            .testTag("editor_append_queue_btn")
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "Tambah ke antrean", modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("Tambah", style = MaterialTheme.typography.labelSmall)
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                }
                if (isBatchExporting) {
                    OutlinedButton(
                        onClick = onCancelBatch,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                        modifier = Modifier
                            .height(42.dp)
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
                            .height(42.dp)
                            .testTag("editor_batch_export_btn")
                    ) {
                        Icon(
                            Icons.Filled.Download,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "Batch (${queueUris.size})",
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
                            .size(58.dp)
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
                        if (!isBatchExporting && queueUris.size > 1) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(2.dp)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.72f))
                                    .clickable { onRemoveIndex(idx) }
                                    .testTag("filmstrip_remove_$idx"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Hapus dari antrean",
                                    tint = Color.White,
                                    modifier = Modifier.size(11.dp)
                                )
                            }
                        }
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
    activeTarget: TargetCameraDnaEntity?,
    filteredTargets: List<TargetCameraDnaEntity>,
    selectedTargetId: String,
    selectedBrand: CameraBrandSystem,
    personalTaste: PersonalTasteEntity?,
    exportJpegQuality: ExportJpegQuality,
    lutExportMode: LutExportMode,
    onSelectExportJpegQuality: (ExportJpegQuality) -> Unit,
    onSelectLutExportMode: (LutExportMode) -> Unit,
    generativeHint: String,
    onGenerativeHintChange: (String) -> Unit,
    onSelectBrand: (CameraBrandSystem) -> Unit,
    onSelectTarget: (TargetCameraDnaEntity) -> Unit,
    onResetSliders: () -> Unit,
    onUpdateSliders: ((EditSliders) -> EditSliders) -> Unit,
    onUpdateSlidersInteractive: ((EditSliders) -> EditSliders) -> Unit,
    onSliderDragFinished: () -> Unit,
    onRunSceneAiMatch: () -> Unit,
    onRunGenerativeFilm: () -> Unit,
    onToggleGenerativeOutput: (Boolean) -> Unit,
    onOpenSaveRecipeDialog: () -> Unit,
    onRequestExportCubeLut: () -> Unit,
    onExportPanoramaCarousel: () -> Unit
) {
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
                Text(
                    "Konsol Fisika Optik 6-Lapis",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onResetSliders,
                        modifier = Modifier.testTag("btn_reset_sliders")
                    ) {
                        Icon(Icons.Filled.RestartAlt, contentDescription = "Reset slider ke default profil", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(3.dp))
                        Text("Reset")
                    }
                    TextButton(
                        onClick = onOpenSaveRecipeDialog,
                        modifier = Modifier.testTag("btn_save_custom_recipe")
                    ) {
                        Icon(Icons.Filled.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Simpan Resep")
                    }
                }
            }

            val s = editorState.sliders
            val defInt = if (activeTarget?.isCustomRecipe == true) activeTarget.savedSliderIntensity else 1.0f
            val defPop = activeTarget?.midFreqPopBoost ?: 0.72f
            val defSkin = activeTarget?.skinProtectionDefault ?: 0.85f
            val defGrain = activeTarget?.defaultGrain ?: 0.42f
            val defHal = activeTarget?.redHalationStrength ?: 0.32f
            val defFalloff = activeTarget?.preCurveCos4Vignette ?: 0.38f
            val defWarmth = if (activeTarget?.isCustomRecipe == true) activeTarget.savedSliderWarmth else 0.0f

            OpticalDialSlider(
                label = "Intensitas Karakter",
                valueText = "${(s.intensity * 100).roundToInt()}%",
                value = s.intensity,
                range = 0f..1.30f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(intensity = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(intensity = defInt) } }
            )
            OpticalDialSlider(
                label = "3D Optical Pop & De-Digitalize (MTF)",
                valueText = "${(s.opticalPopDeDigitalize * 100).roundToInt()}%",
                value = s.opticalPopDeDigitalize,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(opticalPopDeDigitalize = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(opticalPopDeDigitalize = defPop) } }
            )
            OpticalDialSlider(
                label = "Skin-Tone Memory Lock",
                valueText = "${(s.skinToneLock * 100).roundToInt()}%",
                value = s.skinToneLock,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(skinToneLock = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(skinToneLock = defSkin) } }
            )
            OpticalDialSlider(
                label = "Micro-Texture / X-Trans Grain",
                valueText = "${(s.microTextureGrain * 100).roundToInt()}%",
                value = s.microTextureGrain,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(microTextureGrain = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(microTextureGrain = defGrain) } }
            )
            OpticalDialSlider(
                label = "Red-Layer Emulsion Halation",
                valueText = "${(s.emulsionHalation * 100).roundToInt()}%",
                value = s.emulsionHalation,
                range = 0f..1f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(emulsionHalation = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(emulsionHalation = defHal) } }
            )
            OpticalDialSlider(
                label = "Pre-Curve Lens Cos⁴ Falloff",
                valueText = "${(s.lensFalloff * 100).roundToInt()}%",
                value = s.lensFalloff,
                range = 0f..0.85f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(lensFalloff = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(lensFalloff = defFalloff) } }
            )
            OpticalDialSlider(
                label = "Warmth Bias",
                valueText = "${if (s.warmthBias >= 0) "+" else ""}${(s.warmthBias * 100).roundToInt()}",
                value = s.warmthBias,
                range = -0.45f..0.45f,
                onValueChange = { v -> onUpdateSlidersInteractive { it.copy(warmthBias = v) } },
                onValueChangeFinished = onSliderDragFinished,
                onResetSingle = { onUpdateSliders { it.copy(warmthBias = defWarmth) } }
            )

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

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shape = MaterialTheme.shapes.large
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Ekspor Studio & Pameran (Zero-Permission)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            Text(
                text = "Kualitas Kompresi JPEG Visual-Lossless",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ExportJpegQuality.entries, key = { it.name }) { opt ->
                    FilterChip(
                        selected = exportJpegQuality == opt,
                        onClick = { onSelectExportJpegQuality(opt) },
                        label = { Text(opt.settingsLabel, style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = Color.White
                        ),
                        modifier = Modifier.testTag("jpeg_quality_chip_${opt.quality}")
                    )
                }
            }

            Text(
                text = "Mode Referensi 3D LUT (.cube 33×33×33)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(LutExportMode.entries, key = { it.name }) { mode ->
                    FilterChip(
                        selected = lutExportMode == mode,
                        onClick = { onSelectLutExportMode(mode) },
                        label = { Text(mode.shortLabel, style = MaterialTheme.typography.labelMedium) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.secondary
                        ),
                        modifier = Modifier.testTag("lut_mode_chip_${mode.name.lowercase()}")
                    )
                }
            }
            Text(
                text = lutExportMode.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedButton(
                onClick = onRequestExportCubeLut,
                enabled = !editorState.isExportingMaster,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_export_cube_lut")
            ) {
                Icon(
                    Icons.Filled.GridOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    "Ekspor 3D LUT (.cube • ${lutExportMode.shortLabel})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            Button(
                onClick = onExportPanoramaCarousel,
                enabled = !editorState.isExportingMaster,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_export_xpan_carousel")
            ) {
                Icon(
                    Icons.Filled.ViewCarousel,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    "Ekspor Carousel Panorama (4:5)",
                    style = MaterialTheme.typography.labelLarge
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
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit = {},
    onResetSingle: () -> Unit = {}
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                valueText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.clickable { onResetSingle() }
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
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
