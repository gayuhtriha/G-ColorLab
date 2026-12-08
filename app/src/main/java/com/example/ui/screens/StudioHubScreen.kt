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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.ai.AiEndpointConfigState
import com.example.ai.AiModelEndpointConfig
import com.example.data.PersonalTasteEntity
import com.example.data.SavedEditEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.MediaPickerLimitHelper
import com.example.model.CameraBrandSystem
import com.example.model.ExportJpegQuality
import com.example.viewmodel.AppTab

@Composable
fun StudioHubScreen(
    sourceProfiles: List<SourceSensorDnaEntity>,
    targetProfiles: List<TargetCameraDnaEntity>,
    selectedSourceId: Long?,
    selectedTargetId: String,
    personalTaste: PersonalTasteEntity?,
    savedEdits: List<SavedEditEntity>,
    vaultMessage: String?,
    aiEndpointConfig: AiEndpointConfigState = AiEndpointConfigState(),
    exportJpegQuality: ExportJpegQuality = ExportJpegQuality.DEFAULT,
    onSelectExportJpegQuality: (ExportJpegQuality) -> Unit = {},
    onDismissVaultMessage: () -> Unit,
    onNavigateTab: (AppTab) -> Unit,
    onImportPhotosToEditor: (List<Uri>) -> Unit,
    onReopenSavedEdit: (SavedEditEntity) -> Unit = {},
    onSelectTargetAndOpenEditor: (TargetCameraDnaEntity) -> Unit,
    onExportVault: (Uri) -> Unit,
    onImportVault: (Uri) -> Unit,
    onSaveAiEndpoints: (String, String, String) -> Result<AiEndpointConfigState> = { _, _, _ ->
        Result.success(AiEndpointConfigState())
    },
    onSaveAiEndpointsWithKey: ((String, String, String, String) -> Result<AiEndpointConfigState>)? = null,
    onResetAiEndpoints: () -> Unit = {}
) {
    val safeMaxPickItems = remember { MediaPickerLimitHelper.getSafeMaxPickLimit(50) }
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = safeMaxPickItems)
    ) { uris ->
        if (uris.isNotEmpty()) onImportPhotosToEditor(uris)
    }
    var hubBrandFilter by rememberSaveable { mutableStateOf("ALL") }
    var showAiEndpointDialog by rememberSaveable { mutableStateOf(false) }

    val exportVaultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) onExportVault(uri)
    }

    val importVaultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onImportVault(uri)
    }

    val activeSource = sourceProfiles.firstOrNull { it.id == selectedSourceId } ?: sourceProfiles.firstOrNull()
    val activeTarget = targetProfiles.firstOrNull { it.id == selectedTargetId } ?: targetProfiles.firstOrNull()

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .testTag("studio_hub_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.extraLarge,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(216.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.img_hero_optical_lab_1796400167274),
                            contentDescription = stringResource(R.string.cd_hero_banner),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.Black.copy(alpha = 0.25f),
                                            Color.Black.copy(alpha = 0.88f)
                                        )
                                    )
                                )
                        )
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(20.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "6-STAGE LINEAR FLOAT & OKLAB ENGINE",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "G-ColorLab",
                                style = MaterialTheme.typography.displaySmall,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Text(
                                text = "Belajar seumur hidup dari Sensor DNA perangkat Anda untuk replikasi optik Leica, Ricoh GR, Fujifilm, Hasselblad, Kodak & Ilford.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (!vaultMessage.isNullOrBlank()) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onDismissVaultMessage() }
                    ) {
                        Text(
                            text = vaultMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = { onNavigateTab(AppTab.LIVE_CAMERA) },
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                            .testTag("hub_open_camera_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary
                        ),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Icon(Icons.Filled.CameraAlt, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Kamera Langsung", style = MaterialTheme.typography.labelLarge)
                    }

                    OutlinedButton(
                        onClick = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp)
                            .testTag("hub_import_photo_button"),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Icon(
                            Icons.Filled.PhotoLibrary,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "Impor Galeri",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onNavigateTab(AppTab.DNA_LAB) }
                        .testTag("active_dual_dna_card"),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = MaterialTheme.shapes.large
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.Memory,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "ACTIVE DUAL-DNA PIPELINE",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            Text(
                                text = "100% OFFLINE READY • ZERO EXPIRY",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            text = activeSource?.profileName ?: "Menyiapkan Sensor DNA...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "➔ Dipetakan ke ${activeTarget?.name ?: "Leica M Classic"} (${activeTarget?.subtitle.orEmpty()})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(14.dp))

                        val maturity = (activeSource?.maturityScore ?: 25) / 100f
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Skor Kematangan DNA: ${activeSource?.maturityScore ?: 25}% (${activeSource?.sampleCount ?: 0} sampel)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "+ Tambah Sampel",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { maturity.coerceIn(0.05f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = MaterialTheme.colorScheme.secondary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                        )

                        if ((personalTaste?.editCount ?: 0) > 0) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Signature Taste Pribadi aktif belajar dari ${personalTaste?.editCount} sesi ekspor Anda",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }
                    }
                }
            }

            item {
                val filteredHubTargets = remember(targetProfiles, hubBrandFilter) {
                    if (hubBrandFilter == "ALL") {
                        targetProfiles
                    } else {
                        val sub = targetProfiles.filter { it.brandSystem == hubBrandFilter }
                        sub.ifEmpty { targetProfiles }
                    }
                }
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Katalog Karakter Kamera & Film",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = "Buka Darkroom",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier
                                .clickable { onNavigateTab(AppTab.DARKROOM_EDITOR) }
                                .padding(4.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = "ALL") {
                            FilterChip(
                                selected = hubBrandFilter == "ALL",
                                onClick = { hubBrandFilter = "ALL" },
                                label = { Text("Semua (${targetProfiles.size})") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier.testTag("hub_brand_chip_all")
                            )
                        }
                        items(CameraBrandSystem.entries, key = { it.name }) { brand ->
                            FilterChip(
                                selected = hubBrandFilter == brand.name,
                                onClick = { hubBrandFilter = brand.name },
                                label = { Text(brand.displayName) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = Color.White
                                ),
                                modifier = Modifier.testTag("hub_brand_chip_${brand.name.lowercase()}")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(filteredHubTargets, key = { it.id }) { profile ->
                            val isSelected = profile.id == selectedTargetId
                            val brandLabel = runCatching { CameraBrandSystem.valueOf(profile.brandSystem).badgeCode }
                                .getOrDefault("OPTIC")
                            Card(
                                modifier = Modifier
                                    .width(210.dp)
                                    .clickable { onSelectTargetAndOpenEditor(profile) }
                                    .testTag("hub_target_card_${profile.id}"),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isSelected) {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    }
                                ),
                                border = BorderStroke(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                ),
                                shape = MaterialTheme.shapes.medium
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = brandLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.secondary,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                            )
                                        }
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowForward,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(10.dp))
                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = profile.subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = profile.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shape = MaterialTheme.shapes.large
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Tune,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Brankas Cadangan Lokal Seumur Hidup (.gclab)",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Simpan atau pulihkan seluruh database Sensor DNA multi-lensa, Target Camera DNA, dan Signature Taste Anda secara lokal tanpa perlu akun atau cloud.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { exportVaultLauncher.launch("GColorLab_DNA_Vault.gclab") },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("export_gclab_button")
                            ) {
                                Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Ekspor .gclab", style = MaterialTheme.typography.labelLarge)
                            }
                            OutlinedButton(
                                onClick = { importVaultLauncher.launch(arrayOf("application/json", "*/*")) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("import_gclab_button")
                            ) {
                                Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pulihkan .gclab", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }

            if (savedEdits.isNotEmpty()) {
                item {
                    Column {
                        Text(
                            text = "Riwayat Hasil Master (Buka Sesi Non-Destruktif)",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(savedEdits, key = { it.id }) { item ->
                                Card(
                                    modifier = Modifier
                                        .width(172.dp)
                                        .clickable { onReopenSavedEdit(item) },
                                    shape = MaterialTheme.shapes.medium,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                                ) {
                                    Column {
                                        Box {
                                            AsyncImage(
                                                model = item.outputUri,
                                                contentDescription = item.targetProfileName,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(115.dp),
                                                contentScale = ContentScale.Crop
                                            )
                                            if (item.sourceInputUri.isNotBlank()) {
                                                Surface(
                                                    color = Color.Black.copy(alpha = 0.72f),
                                                    shape = RoundedCornerShape(bottomStart = 6.dp),
                                                    modifier = Modifier.align(Alignment.TopEnd)
                                                ) {
                                                    Text(
                                                        text = "RAW SESI",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.secondary,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        Column(modifier = Modifier.padding(10.dp)) {
                                            Text(
                                                text = item.targetProfileName,
                                                style = MaterialTheme.typography.labelLarge,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${item.subLensLabel} • ${item.lightingLabel}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.secondary,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (aiEndpointConfig.hasAnyUserOverride) {
                                "Endpoint AI (Override Lokal Aktif)"
                            } else {
                                "Endpoint AI (${aiEndpointConfig.primarySource.badgeLabel})"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (aiEndpointConfig.hasAnyUserOverride) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        Text(
                            text = "JPEG ${exportJpegQuality.shortLabel} • ${aiEndpointConfig.effectivePrimaryModel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = { showAiEndpointDialog = true },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("hub_ai_endpoint_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.cd_ai_endpoint_settings),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.ai_endpoint_settings_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        if (showAiEndpointDialog) {
            AiEndpointSettingsDialog(
                config = aiEndpointConfig,
                exportJpegQuality = exportJpegQuality,
                onSelectExportJpegQuality = onSelectExportJpegQuality,
                onDismiss = { showAiEndpointDialog = false },
                onSave = { primary, fallback, image, customKey ->
                    if (onSaveAiEndpointsWithKey != null) {
                        onSaveAiEndpointsWithKey(primary, fallback, image, customKey)
                    } else {
                        onSaveAiEndpoints(primary, fallback, image)
                    }
                },
                onResetToDefault = {
                    onResetAiEndpoints()
                    onSelectExportJpegQuality(ExportJpegQuality.DEFAULT)
                    showAiEndpointDialog = false
                }
            )
        }
    }
}

@Composable
private fun AiEndpointSettingsDialog(
    config: AiEndpointConfigState,
    exportJpegQuality: ExportJpegQuality,
    onSelectExportJpegQuality: (ExportJpegQuality) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, String, String, String) -> Result<AiEndpointConfigState>,
    onResetToDefault: () -> Unit
) {
    var primaryModelText by rememberSaveable(config.effectivePrimaryModel) {
        mutableStateOf(config.effectivePrimaryModel)
    }
    var fallbackModelText by rememberSaveable(config.effectiveFallbackModel) {
        mutableStateOf(config.effectiveFallbackModel)
    }
    var imageModelText by rememberSaveable(config.effectiveImageModel) {
        mutableStateOf(config.effectiveImageModel)
    }
    var customApiKeyText by rememberSaveable(config.userCustomApiKey) {
        mutableStateOf(config.userCustomApiKey)
    }
    var validationError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("ai_endpoint_settings_dialog"),
        title = {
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
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.ai_endpoint_settings_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.ai_endpoint_action_cancel)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Kualitas Kompresi Ekspor JPEG",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.secondary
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
                            modifier = Modifier.testTag("hub_jpeg_quality_chip_${opt.quality}")
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.ai_endpoint_settings_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = primaryModelText,
                    onValueChange = {
                        primaryModelText = it
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.ai_endpoint_label_primary)) },
                    placeholder = { Text(AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL) },
                    supportingText = {
                        Text("Sumber aktif: ${config.primarySource.badgeLabel} (Default: ${AiModelEndpointConfig.DEFAULT_PRIMARY_MODEL})")
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_endpoint_primary_input")
                )

                OutlinedTextField(
                    value = fallbackModelText,
                    onValueChange = {
                        fallbackModelText = it
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.ai_endpoint_label_fallback)) },
                    placeholder = { Text(AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL) },
                    supportingText = {
                        Text("Sumber aktif: ${config.fallbackSource.badgeLabel} (Default: ${AiModelEndpointConfig.DEFAULT_FALLBACK_MODEL})")
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_endpoint_fallback_input")
                )

                OutlinedTextField(
                    value = imageModelText,
                    onValueChange = {
                        imageModelText = it
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.ai_endpoint_label_image)) },
                    placeholder = { Text(AiModelEndpointConfig.DEFAULT_IMAGE_MODEL) },
                    supportingText = {
                        Text("Sumber aktif: ${config.imageSource.badgeLabel} (Default: ${AiModelEndpointConfig.DEFAULT_IMAGE_MODEL})")
                    },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_endpoint_image_input")
                )

                OutlinedTextField(
                    value = customApiKeyText,
                    onValueChange = {
                        customApiKeyText = it
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.ai_endpoint_label_custom_key)) },
                    placeholder = { Text("Opsional • Disimpan privat lokal") },
                    supportingText = {
                        Text(stringResource(R.string.ai_endpoint_hint_custom_key))
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ai_endpoint_custom_api_key_input")
                )

                if (!validationError.isNullOrBlank()) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onResetToDefault,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("ai_endpoint_reset_button")
            ) {
                Text(stringResource(R.string.ai_endpoint_action_reset))
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val result = onSave(primaryModelText, fallbackModelText, imageModelText, customApiKeyText)
                    result.fold(
                        onSuccess = { onDismiss() },
                        onFailure = { err ->
                            validationError = err.localizedMessage
                                ?: "Format konfigurasi endpoint tidak valid."
                        }
                    )
                },
                modifier = Modifier
                    .height(48.dp)
                    .testTag("ai_endpoint_save_button")
            ) {
                Text(stringResource(R.string.ai_endpoint_action_save))
            }
        }
    )
}
