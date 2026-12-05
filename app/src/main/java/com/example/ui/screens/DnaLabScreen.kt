package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Science
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.MediaPickerLimitHelper
import com.example.model.CameraBrandSystem
import com.example.model.LightingBucket
import com.example.model.PipelineSourceType
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import com.example.viewmodel.CalibrationUiState
import com.example.viewmodel.DnaLabSubTab
import com.example.viewmodel.SampleCameraGroup
import org.json.JSONObject
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DnaLabScreen(
    subTab: DnaLabSubTab,
    sourceProfiles: List<SourceSensorDnaEntity>,
    targetProfiles: List<TargetCameraDnaEntity>,
    selectedSourceId: Long?,
    detectedGroups: List<SampleCameraGroup>,
    calibrationState: CalibrationUiState,
    onSelectSubTab: (DnaLabSubTab) -> Unit,
    onSelectActiveSource: (SourceSensorDnaEntity) -> Unit,
    onOpenCameraInternalCalibration: () -> Unit,
    onPickSourceGallerySamples: (List<Uri>) -> Unit,
    onCalibrateDetectedGroup: (SampleCameraGroup) -> Unit,
    onPickTargetReferenceSamples: (List<Uri>, CameraBrandSystem, String, String?) -> Unit,
    onCancelCalibration: () -> Unit = {},
    onCreateCustomTargetSlot: (String, CameraBrandSystem, SensorTextureType, Boolean, (TargetCameraDnaEntity) -> Unit) -> Unit = { _, _, _, _, _ -> },
    onDeleteCustomTarget: (String) -> Unit,
    onDeleteExternalSource: (Long) -> Unit = {},
    onResetTargetToFactory: (String) -> Unit = {},
    onResetSourceToFactory: (Long) -> Unit = {}
) {
    var refBrand by rememberSaveable { mutableStateOf(CameraBrandSystem.LEICA) }
    var refCustomName by rememberSaveable { mutableStateOf("") }
    var enrichExistingTargetId by rememberSaveable { mutableStateOf<String?>(null) }

    var showCreateSlotDialog by rememberSaveable { mutableStateOf(false) }
    var newSlotName by rememberSaveable { mutableStateOf("") }
    var newSlotBrand by rememberSaveable { mutableStateOf(CameraBrandSystem.LEICA) }
    var newSlotTexture by rememberSaveable { mutableStateOf(SensorTextureType.LEICA_FINE_CMOS) }
    var newSlotMono by rememberSaveable { mutableStateOf(false) }

    var pendingDeleteTarget by remember { mutableStateOf<TargetCameraDnaEntity?>(null) }
    var pendingResetTarget by remember { mutableStateOf<TargetCameraDnaEntity?>(null) }
    var pendingDeleteSource by remember { mutableStateOf<SourceSensorDnaEntity?>(null) }
    var pendingResetSource by remember { mutableStateOf<SourceSensorDnaEntity?>(null) }

    val safeMaxPickItems = remember { MediaPickerLimitHelper.getSafeMaxPickLimit(50) }

    val sourceMultiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) onPickSourceGallerySamples(uris)
    }

    val targetRefMultiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) {
            onPickTargetReferenceSamples(uris, refBrand, refCustomName, enrichExistingTargetId)
        }
    }

    if (showCreateSlotDialog) {
        AlertDialog(
            onDismissRequest = { showCreateSlotDialog = false },
            title = { Text("Buat Profil Kamera / Film Baru") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Slot baru dibuat bersih (0 sampel). Saat batch foto referensi pertama dimasukkan, kurva Oklab & 12-pita dihitung 100% murni dari foto Anda.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = newSlotName,
                        onValueChange = { newSlotName = it },
                        label = { Text("Nama Profil (mis. Leica M6 Portra / Nikon FM2)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dialog_new_target_name_input")
                    )
                    Text(
                        text = "Sistem Kamera / Emulsi:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(CameraBrandSystem.entries, key = { it.name }) { b ->
                            FilterChip(
                                selected = newSlotBrand == b,
                                onClick = {
                                    newSlotBrand = b
                                    newSlotTexture = SensorTextureType.defaultForBrand(b)
                                    if (b == CameraBrandSystem.ILFORD) newSlotMono = true
                                },
                                label = { Text(b.displayName) }
                            )
                        }
                    }
                    Text(
                        text = "Topologi Mikro-Tekstur (Stage 6):",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(SensorTextureType.entries, key = { it.name }) { tex ->
                            FilterChip(
                                selected = newSlotTexture == tex,
                                onClick = { newSlotTexture = tex },
                                label = { Text(tex.label) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !newSlotMono,
                            onClick = { newSlotMono = false },
                            label = { Text("Warna (Color)") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = newSlotMono,
                            onClick = { newSlotMono = true },
                            label = { Text("Monokrom (B&W)") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onCreateCustomTargetSlot(
                            newSlotName,
                            newSlotBrand,
                            newSlotTexture,
                            newSlotMono
                        ) { created ->
                            refBrand = CameraBrandSystem.fromVaultOrFallback(created.brandSystem)
                            enrichExistingTargetId = created.id
                        }
                        newSlotName = ""
                        showCreateSlotDialog = false
                    },
                    modifier = Modifier.testTag("dialog_confirm_create_slot_btn")
                ) {
                    Text("Buat Profil")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateSlotDialog = false }) {
                    Text("Batal")
                }
            }
        )
    }

    pendingDeleteTarget?.let { tgt ->
        AlertDialog(
            onDismissRequest = { pendingDeleteTarget = null },
            title = { Text("Hapus Profil Kustom?") },
            text = {
                Text("Profil '${tgt.name}' (${tgt.referenceSampleCount} sampel referensi) akan dihapus permanen dari perangkat.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (enrichExistingTargetId == tgt.id) enrichExistingTargetId = null
                        onDeleteCustomTarget(tgt.id)
                        pendingDeleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Hapus")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteTarget = null }) {
                    Text("Batal")
                }
            }
        )
    }

    pendingResetTarget?.let { tgt ->
        AlertDialog(
            onDismissRequest = { pendingResetTarget = null },
            title = { Text("Reset ke Kalibrasi Pabrik?") },
            text = {
                Text(
                    "Seluruh hasil pelatihan pengguna (${tgt.referenceSampleCount} sampel) pada '${tgt.name}' akan dikosongkan menjadi 0 sampel dan kurva optik dikembalikan ke standar pabrik."
                )
            },
            confirmButton = {
                Button(onClick = {
                    onResetTargetToFactory(tgt.id)
                    pendingResetTarget = null
                }) {
                    Text("Reset Pabrik")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingResetTarget = null }) {
                    Text("Batal")
                }
            }
        )
    }

    pendingDeleteSource?.let { src ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSource = null },
            title = { Text("Hapus Profil Kamera Eksternal?") },
            text = {
                Text("Profil '${src.profileName}' (${src.sampleCount} sampel) akan dihapus permanen.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteExternalSource(src.id)
                        pendingDeleteSource = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Hapus")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSource = null }) {
                    Text("Batal")
                }
            }
        )
    }

    pendingResetSource?.let { src ->
        AlertDialog(
            onDismissRequest = { pendingResetSource = null },
            title = { Text("Reset ke Kalibrasi Pabrik?") },
            text = {
                Text(
                    "Data empiris '${src.profileName}' (${src.sampleCount} sampel) akan dikembalikan ke baseline awal (0 sampel) siap untuk pelatihan baru 100% murni."
                )
            },
            confirmButton = {
                Button(onClick = {
                    onResetSourceToFactory(src.id)
                    pendingResetSource = null
                }) {
                    Text("Reset Pabrik")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingResetSource = null }) {
                    Text("Batal")
                }
            }
        )
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .testTag("dna_lab_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Prism Optical Header
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(148.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.img_dna_calibration_art_1796400167039),
                            contentDescription = stringResource(R.string.cd_dna_banner),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Black.copy(alpha = 0.30f), Color.Black.copy(alpha = 0.88f))
                                    )
                                )
                        )
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(16.dp)
                        ) {
                            Text(
                                text = "LIFELONG DUAL-DNA OPTICAL LAB",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Text(
                                text = "Semakin Banyak Sampel, Semakin Identik",
                                style = MaterialTheme.typography.headlineSmall
                            )
                            Text(
                                text = "Semua hasil analisis AI disuling permanen ke database Room lokal tanpa masa kedaluwarsa.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Segmented Sub-Tab Selector
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val tabs = listOf(
                        DnaLabSubTab.SOURCE_HP_DNA to "1. Sensor DNA HP",
                        DnaLabSubTab.TARGET_CAMERA_DNA to "2. Target Kamera Asli"
                    )
                    tabs.forEach { (tab, label) ->
                        val active = subTab == tab
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clickable { onSelectSubTab(tab) }
                                .testTag("dna_subtab_${tab.name.lowercase()}"),
                            color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (active) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Live Calibration Status Banner
            item {
                when (calibrationState) {
                    is CalibrationUiState.Idle -> Unit
                    is CalibrationUiState.Running -> {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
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
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(24.dp),
                                            strokeWidth = 2.5.dp,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            if (calibrationState.totalCount > 0) {
                                                Text(
                                                    text = "BATCH PROGRES • ${calibrationState.processedCount} / ${calibrationState.totalCount} FOTO",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                            }
                                            Text(
                                                text = calibrationState.stepMessage,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    OutlinedButton(
                                        onClick = onCancelCalibration,
                                        contentPadding = PaddingValues(horizontal = 12.dp),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("btn_cancel_calibration")
                                    ) {
                                        Icon(
                                            Icons.Filled.Close,
                                            contentDescription = "Batalkan batch kalibrasi",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "Batalkan",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                                if (calibrationState.totalCount > 0) {
                                    val frac = (calibrationState.processedCount.toFloat() /
                                        calibrationState.totalCount.coerceAtLeast(1).toFloat()).coerceIn(0.03f, 1f)
                                    LinearProgressIndicator(
                                        progress = { frac },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp)),
                                        color = MaterialTheme.colorScheme.secondary,
                                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                    )
                                }
                            }
                        }
                    }
                    is CalibrationUiState.Success -> {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = calibrationState.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (!calibrationState.aiWarning.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = calibrationState.aiWarning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    is CalibrationUiState.Error -> {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                        ) {
                            Text(
                                text = calibrationState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                }
            }

            if (subTab == DnaLabSubTab.SOURCE_HP_DNA) {
                // Action Card for Source HP Sensor DNA
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Kalibrasi Multi-Pipeline & Sub-Lensa HP",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Pilih hingga $safeMaxPickItems foto sekaligus (siang, indoor, malam & sub-lensa 0.6x / 1x / 2x / Tele). Sistem memisahkan pipeline kamera secara otomatis dan mengekstrak Oklab 12-pita secara streaming bebas OOM.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = onOpenCameraInternalCalibration,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(50.dp)
                                        .testTag("btn_calibrate_internal_camera"),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                                ) {
                                    Icon(Icons.Filled.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Jepret Internal", style = MaterialTheme.typography.labelLarge)
                                }
                                OutlinedButton(
                                    onClick = {
                                        sourceMultiPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(50.dp)
                                        .testTag("btn_calibrate_gallery_samples"),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary)
                                ) {
                                    Icon(
                                        Icons.Filled.AddPhotoAlternate,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Batch Galeri (≤$safeMaxPickItems)", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                }

                // Multi-Camera EXIF Source Guard Grouping (if user picked photos from >= 2 camera apps)
                if (detectedGroups.isNotEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary)
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    text = "EXIF Source Guard: Terdeteksi ${detectedGroups.size} Pipeline Kamera Berbeda",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                                Text(
                                    text = "Pilih grup di bawah agar database training antar aplikasi kamera tidak saling tercampur:",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                detectedGroups.forEach { grp ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surface,
                                        shape = MaterialTheme.shapes.small,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(grp.displayLabel, style = MaterialTheme.typography.titleSmall)
                                                Text(
                                                    "${grp.uris.size} foto • Lensa: ${grp.lensSummary}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Button(onClick = { onCalibrateDetectedGroup(grp) }) {
                                                Text("Latih")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // List of Learned Source Sensor DNA Profiles
                items(sourceProfiles, key = { it.id }) { src ->
                    val isSelected = src.id == selectedSourceId
                    val isInternalPipeline = src.pipelineType == PipelineSourceType.INTERNAL_LOCKED_CAMERA.name
                    val canDeleteExternal = !isInternalPipeline && !src.isActiveDefault && !isSelected
                    val lensCounts = parseCountsMap(src.lensOffsetsJson)
                    val lightCounts = parseCountsMap(src.lightingBucketsJson)
                    val stateLabel = if (src.sampleCount <= 0) {
                        "PRIOR PABRIK (0 SAMPEL)"
                    } else {
                        "EMPIRIS MURNI (${src.sampleCount} SAMPEL)"
                    }

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectActiveSource(src) },
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface
                        ),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        ),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (isInternalPipeline) {
                                            "LOCKED-ISP 1-DATABASE • $stateLabel"
                                        } else {
                                            "AUTO-EXIF EXTERNAL • $stateLabel"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    Text(src.profileName, style = MaterialTheme.typography.titleMedium)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (isSelected) {
                                        Icon(
                                            Icons.Filled.CheckCircle,
                                            contentDescription = "Profil Sumber Aktif",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(end = 4.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { pendingResetSource = src },
                                        modifier = Modifier.testTag("btn_reset_source_${src.id}")
                                    ) {
                                        Icon(
                                            Icons.Filled.RestartAlt,
                                            contentDescription = "Reset ke kalibrasi pabrik",
                                            tint = MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                    if (canDeleteExternal) {
                                        IconButton(
                                            onClick = { pendingDeleteSource = src },
                                            modifier = Modifier.testTag("btn_delete_source_${src.id}")
                                        ) {
                                            Icon(
                                                Icons.Filled.DeleteOutline,
                                                contentDescription = "Hapus profil kamera eksternal",
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            LinearProgressIndicator(
                                progress = { (src.maturityScore / 100f).coerceIn(0.05f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Presisi ${src.maturityScore}% • ${src.sampleCount} sampel • De-Halo ${(src.digitalOversharpenIndex * 100).roundToInt()}% • De-HDR ${(src.hdrShadowLiftBias * 100).roundToInt()}% • Skin ${src.skinHueCenterDeg.roundToInt()}°",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                SubLensCategory.entries.forEach { lens ->
                                    val c = lensCounts[lens.name] ?: 0
                                    BadgePill("${lens.shortTag}: $c", active = c > 0)
                                }
                                LightingBucket.entries.forEach { lb ->
                                    val c = lightCounts[lb.name] ?: 0
                                    BadgePill("${lb.shortCode}: $c", active = c > 0)
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = src.aiDistilledSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            } else {
                // TAB 2: TARGET CAMERA REFERENCE LAB (Learn from real Leica / Fuji / Ricoh / Hasselblad / Analog Film photos)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        Icons.Filled.Science,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Target Camera Reference Lab",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        newSlotBrand = refBrand
                                        newSlotTexture = SensorTextureType.defaultForBrand(refBrand)
                                        newSlotMono = (refBrand == CameraBrandSystem.ILFORD)
                                        showCreateSlotDialog = true
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("btn_create_new_target_slot")
                                ) {
                                    Icon(
                                        Icons.Filled.Add,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        "+ Buat Profil Kamera/Film Baru",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Pilih hingga $safeMaxPickItems foto referensi asli. Profil dengan 0 sampel otomatis dilatih 100% empiris murni pada batch pertama, lalu terakumulasi pada batch berikutnya.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(12.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(CameraBrandSystem.entries, key = { it.name }) { brand ->
                                    FilterChip(
                                        selected = refBrand == brand,
                                        onClick = {
                                            refBrand = brand
                                            enrichExistingTargetId = null
                                        },
                                        label = { Text(brand.displayName) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer
                                        ),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("dna_ref_brand_${brand.name.lowercase()}")
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            val matchingTargets = targetProfiles.filter { it.brandSystem == refBrand.name }
                            Text(
                                text = "Target Pelatihan Referensi:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item(key = "create_inline_ref") {
                                    FilterChip(
                                        selected = enrichExistingTargetId == null,
                                        onClick = { enrichExistingTargetId = null },
                                        label = { Text("+ Ekstrak Cepat Profil Baru") },
                                        modifier = Modifier.height(48.dp)
                                    )
                                }
                                items(matchingTargets, key = { it.id }) { target ->
                                    val sampleTag = if (target.referenceSampleCount <= 0) {
                                        "0 sampel"
                                    } else {
                                        "${target.referenceSampleCount} sampel"
                                    }
                                    FilterChip(
                                        selected = enrichExistingTargetId == target.id,
                                        onClick = { enrichExistingTargetId = target.id },
                                        label = { Text("Latih ${target.name} ($sampleTag)") },
                                        modifier = Modifier.height(48.dp)
                                    )
                                }
                            }

                            if (enrichExistingTargetId == null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = refCustomName,
                                    onValueChange = { refCustomName = it },
                                    label = { Text("Nama DNA Target (mis. Leica Q3 Street Golden)") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("target_ref_name_input")
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))
                            val selectedTargetForTraining = targetProfiles.firstOrNull { it.id == enrichExistingTargetId }
                            Button(
                                onClick = {
                                    targetRefMultiPicker.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("btn_pick_target_reference_photos"),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                            ) {
                                Icon(Icons.Filled.AddPhotoAlternate, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = when {
                                        selectedTargetForTraining == null ->
                                            "Pilih Batch Foto ${refBrand.displayName} (≤$safeMaxPickItems) & Ekstrak DNA"
                                        selectedTargetForTraining.referenceSampleCount <= 0 ->
                                            "Latih 100% Empiris '${selectedTargetForTraining.name}' (≤$safeMaxPickItems Foto)"
                                        else ->
                                            "Tambah Batch Kumulatif ke '${selectedTargetForTraining.name}' (≤$safeMaxPickItems)"
                                    }
                                )
                            }
                        }
                    }
                }

                // Existing Target Camera DNA Database List
                items(targetProfiles, key = { it.id }) { tgt ->
                    val statusBadge = if (tgt.referenceSampleCount <= 0) {
                        if (tgt.isBuiltIn) "KALIBRASI PABRIK (0 SAMPEL)" else "SLOT KOSONG SIAP LATIH (0 SAMPEL)"
                    } else {
                        "EMPIRIS MURNI (${tgt.referenceSampleCount} SAMPEL)"
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${tgt.brandSystem} • $statusBadge",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    Text(tgt.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        tgt.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (tgt.isBuiltIn || tgt.referenceSampleCount > 0) {
                                        IconButton(
                                            onClick = { pendingResetTarget = tgt },
                                            modifier = Modifier.testTag("btn_reset_target_${tgt.id}")
                                        ) {
                                            Icon(
                                                Icons.Filled.RestartAlt,
                                                contentDescription = "Reset ke kalibrasi pabrik",
                                                tint = MaterialTheme.colorScheme.secondary
                                            )
                                        }
                                    }
                                    if (!tgt.isBuiltIn) {
                                        IconButton(
                                            onClick = { pendingDeleteTarget = tgt },
                                            modifier = Modifier.testTag("btn_delete_target_${tgt.id}")
                                        ) {
                                            Icon(
                                                Icons.Filled.DeleteOutline,
                                                contentDescription = "Hapus profil kustom",
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Oklab L=${"%.2f".format(tgt.oklabMeanL)}±${"%.2f".format(tgt.oklabStdL)} • 3D Pop ${(tgt.midFreqPopBoost * 100).roundToInt()}% • Shoulder ${(tgt.highlightShoulder * 100).roundToInt()}% • Cos⁴ ${(tgt.preCurveCos4Vignette * 100).roundToInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            if (tgt.aiOpticalNotes.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = tgt.aiOpticalNotes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, active: Boolean) {
    Surface(
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

private fun parseCountsMap(jsonStr: String): Map<String, Int> {
    val map = mutableMapOf<String, Int>()
    try {
        val root = JSONObject(jsonStr)
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = root.optJSONObject(k)?.optInt("count", 0) ?: 0
        }
    } catch (_: Exception) {}
    return map
}
