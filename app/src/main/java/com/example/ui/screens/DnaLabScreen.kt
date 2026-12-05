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
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Science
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
    onDeleteCustomTarget: (String) -> Unit
) {
    var refBrand by rememberSaveable { mutableStateOf(CameraBrandSystem.LEICA) }
    var refCustomName by rememberSaveable { mutableStateOf("") }
    var enrichExistingTargetId by rememberSaveable { mutableStateOf<String?>(null) }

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
                    val lensCounts = parseCountsMap(src.lensOffsetsJson)
                    val lightCounts = parseCountsMap(src.lightingBucketsJson)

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
                                        text = if (src.pipelineType == PipelineSourceType.INTERNAL_LOCKED_CAMERA.name) {
                                            "LOCKED-ISP 1-DATABASE PIPELINE"
                                        } else {
                                            "AUTO-EXIF EXTERNAL PIPELINE"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    Text(src.profileName, style = MaterialTheme.typography.titleMedium)
                                }
                                if (isSelected) {
                                    Icon(
                                        Icons.Filled.CheckCircle,
                                        contentDescription = "Profil Sumber Aktif",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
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
                // TAB 2: TARGET CAMERA REFERENCE LAB (Learn from real Leica / Fuji / Ricoh / Hasselblad photos)
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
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
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Masukkan hingga $safeMaxPickItems foto sampel asli kamera Leica, Ricoh GR, Fujifilm, Hasselblad, atau scan emulsi Kodak & Ilford sekaligus. G-ColorLab menyuling statistik Oklab 12-pita & medoid adegan menjadi DNA Target abadi.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Spacer(modifier = Modifier.height(12.dp))
                            val referenceBrands = remember {
                                listOf(
                                    CameraBrandSystem.LEICA,
                                    CameraBrandSystem.RICOH_GR,
                                    CameraBrandSystem.FUJIFILM,
                                    CameraBrandSystem.HASSELBLAD,
                                    CameraBrandSystem.KODAK,
                                    CameraBrandSystem.ILFORD
                                )
                            }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(referenceBrands, key = { it.name }) { brand ->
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
                            val matchingBuiltIns = targetProfiles.filter { it.brandSystem == refBrand.name }
                            Text(
                                text = "Mode Pembelajaran Referensi:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilterChip(
                                    selected = enrichExistingTargetId == null,
                                    onClick = { enrichExistingTargetId = null },
                                    label = { Text("+ Buat Profil Referensi Baru") }
                                )
                                matchingBuiltIns.take(3).forEach { target ->
                                    FilterChip(
                                        selected = enrichExistingTargetId == target.id,
                                        onClick = { enrichExistingTargetId = target.id },
                                        label = { Text("Perkaya ${target.name}") }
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
                                    text = if (enrichExistingTargetId == null) {
                                        "Pilih Batch Foto ${refBrand.displayName} (≤$safeMaxPickItems) & Ekstrak DNA"
                                    } else {
                                        "Tambah Batch Sampel (≤$safeMaxPickItems) ke Profil Ini"
                                    }
                                )
                            }
                        }
                    }
                }

                // Existing Target Camera DNA Database List
                items(targetProfiles, key = { it.id }) { tgt ->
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
                                        text = "${tgt.brandSystem} • ${tgt.referenceSampleCount} SAMPEL REFERENSI",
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
                                if (!tgt.isBuiltIn) {
                                    IconButton(onClick = { onDeleteCustomTarget(tgt.id) }) {
                                        Icon(
                                            Icons.Filled.DeleteOutline,
                                            contentDescription = "Hapus profil kustom",
                                            tint = MaterialTheme.colorScheme.error
                                        )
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
