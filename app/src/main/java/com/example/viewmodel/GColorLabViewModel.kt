package com.example.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.OpticalAiService
import com.example.data.CuratedCameraProfiles
import com.example.data.ExifAndVaultManager
import com.example.data.GColorLabDatabase
import com.example.data.GColorLabRepository
import com.example.data.PersonalTasteEntity
import com.example.data.SavedEditEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.CapturedLensMetadata
import com.example.engine.DeviceCapabilities
import com.example.engine.DeviceCapabilityResolver
import com.example.engine.OklabAndStatsAnalyzer
import com.example.engine.SixStageOpticalEngine
import com.example.model.CameraAspectMode
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.LightingBucket
import com.example.model.SubLensCategory
import com.google.firebase.ai.type.QuotaExceededException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val TAG = "GColorLabVM"

enum class AppTab {
    STUDIO_HUB,
    DNA_LAB,
    LIVE_CAMERA,
    DARKROOM_EDITOR
}

enum class DnaLabSubTab {
    SOURCE_HP_DNA,
    TARGET_CAMERA_DNA
}

data class SampleCameraGroup(
    val signatureKey: String,
    val displayLabel: String,
    val isInternalPipeline: Boolean,
    val uris: List<Uri>,
    val lensSummary: String
)

sealed interface CalibrationUiState {
    data object Idle : CalibrationUiState
    data class Running(val stepMessage: String) : CalibrationUiState
    data class Success(val message: String, val aiWarning: String? = null) : CalibrationUiState
    data class Error(val message: String) : CalibrationUiState
}

sealed interface GenerativeFilmUiState {
    data object Idle : GenerativeFilmUiState
    data object Loading : GenerativeFilmUiState
    data class Success(val bitmap: Bitmap) : GenerativeFilmUiState
    data class Error(val message: String) : GenerativeFilmUiState
}

data class EditorState(
    val sourceUri: Uri? = null,
    val originalPreviewBitmap: Bitmap? = null,
    val renderedPreviewBitmap: Bitmap? = null,
    val isRenderingPreview: Boolean = false,
    val exifInfo: ExifInspectionResult? = null,
    val isExactSourceMatch: Boolean = true,
    val sliders: EditSliders = EditSliders(),
    val splitFraction: Float = 1.0f, // 1.0 = full after, 0.5 = 50/50 split
    val showBeforeAfterSplit: Boolean = false,
    val histR: IntArray = IntArray(64),
    val histG: IntArray = IntArray(64),
    val histB: IntArray = IntArray(64),
    val sceneAiNote: String? = null,
    val isSceneAiLoading: Boolean = false,
    val sceneAiError: String? = null,
    val generativeState: GenerativeFilmUiState = GenerativeFilmUiState.Idle,
    val showGenerativeOutput: Boolean = false,
    val isExportingMaster: Boolean = false,
    val statusBanner: String? = null
)

class GColorLabViewModel(application: Application) : AndroidViewModel(application) {

    private val database = GColorLabDatabase.getInstance(application)
    private val repository = GColorLabRepository(database.dao())
    private val aiService = OpticalAiService()

    val sourceProfiles: StateFlow<List<SourceSensorDnaEntity>> = repository.sourceProfiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val targetProfiles: StateFlow<List<TargetCameraDnaEntity>> = repository.targetProfiles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val personalTaste: StateFlow<PersonalTasteEntity?> = repository.personalTaste
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val savedEdits: StateFlow<List<SavedEditEntity>> = repository.savedEdits
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _deviceCapabilities = MutableStateFlow<DeviceCapabilities?>(null)
    val deviceCapabilities: StateFlow<DeviceCapabilities?> = _deviceCapabilities.asStateFlow()

    private val _currentTab = MutableStateFlow(AppTab.STUDIO_HUB)
    val currentTab: StateFlow<AppTab> = _currentTab.asStateFlow()

    private val _dnaLabSubTab = MutableStateFlow(DnaLabSubTab.SOURCE_HP_DNA)
    val dnaLabSubTab: StateFlow<DnaLabSubTab> = _dnaLabSubTab.asStateFlow()

    private val _selectedSourceId = MutableStateFlow<Long?>(null)
    val selectedSourceId: StateFlow<Long?> = _selectedSourceId.asStateFlow()

    private val _selectedTargetId = MutableStateFlow("leica_m11_classic")
    val selectedTargetId: StateFlow<String> = _selectedTargetId.asStateFlow()

    private val _selectedBrandFilter = MutableStateFlow(CameraBrandSystem.LEICA)
    val selectedBrandFilter: StateFlow<CameraBrandSystem> = _selectedBrandFilter.asStateFlow()

    private val _detectedSampleGroups = MutableStateFlow<List<SampleCameraGroup>>(emptyList())
    val detectedSampleGroups: StateFlow<List<SampleCameraGroup>> = _detectedSampleGroups.asStateFlow()

    private val _calibrationState = MutableStateFlow<CalibrationUiState>(CalibrationUiState.Idle)
    val calibrationState: StateFlow<CalibrationUiState> = _calibrationState.asStateFlow()

    // Live Camera state
    private val _cameraAspectMode = MutableStateFlow(CameraAspectMode.CLASSIC_3_2)
    val cameraAspectMode: StateFlow<CameraAspectMode> = _cameraAspectMode.asStateFlow()

    private val _cameraCalibrationMode = MutableStateFlow(false)
    val cameraCalibrationMode: StateFlow<Boolean> = _cameraCalibrationMode.asStateFlow()

    private val _isCapturingPhoto = MutableStateFlow(false)
    val isCapturingPhoto: StateFlow<Boolean> = _isCapturingPhoto.asStateFlow()

    private val _cameraFeedback = MutableStateFlow<String?>(null)
    val cameraFeedback: StateFlow<String?> = _cameraFeedback.asStateFlow()

    // Darkroom Editor state
    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    private val _vaultMessage = MutableStateFlow<String?>(null)
    val vaultMessage: StateFlow<String?> = _vaultMessage.asStateFlow()

    private var previewRenderJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val caps = withContext(Dispatchers.Default) {
                DeviceCapabilityResolver.discover(application)
            }
            _deviceCapabilities.value = caps

            repository.ensureSeeded()
            val sources = database.dao().getAllSourceProfilesOnce()
            val defaultSrc = sources.firstOrNull { it.isActiveDefault } ?: sources.firstOrNull()
            _selectedSourceId.value = defaultSrc?.id

            // Prepare a rich optical reference test card so Darkroom works immediately on launch
            val sampleBmp = createOpticalTestReferenceScene()
            _editorState.update {
                it.copy(
                    originalPreviewBitmap = sampleBmp,
                    exifInfo = ExifInspectionResult(
                        make = android.os.Build.MANUFACTURER.replaceFirstChar { c -> c.uppercase() },
                        model = android.os.Build.MODEL,
                        software = "G-ColorLab Sample Optical Card",
                        exifSignatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
                        displaySourceLabel = "Kartu Uji Optik G-ColorLab",
                        focalLength35mm = 35,
                        subLens = SubLensCategory.MAIN_WIDE,
                        fNumber = 1.4f,
                        iso = 100,
                        shutterSpeed = "1/250s",
                        detectedLighting = LightingBucket.DAYLIGHT,
                        isInternalLockedPipeline = true,
                        rawFocalLengthMm = 6.8f,
                        imageWidthPx = sampleBmp.width,
                        imageHeightPx = sampleBmp.height
                    )
                )
            }
            schedulePreviewRender(immediate = true)
        }
    }

    private fun resolveCapabilitiesSync(): DeviceCapabilities {
        return _deviceCapabilities.value ?: DeviceCapabilityResolver.discover(getApplication()).also {
            _deviceCapabilities.value = it
        }
    }

    fun selectTab(tab: AppTab) {
        if (tab != AppTab.LIVE_CAMERA) {
            _cameraCalibrationMode.value = false
        }
        _currentTab.value = tab
    }

    fun selectDnaLabSubTab(subTab: DnaLabSubTab) {
        _dnaLabSubTab.value = subTab
        _calibrationState.value = CalibrationUiState.Idle
    }

    fun openCameraForInternalCalibration() {
        _cameraCalibrationMode.value = true
        _currentTab.value = AppTab.LIVE_CAMERA
        _cameraFeedback.value = "Mode Kalibrasi Internal: Jepret objek sekitar untuk memperkaya DNA 1-Pipeline."
    }

    fun setCameraAspect(mode: CameraAspectMode) {
        _cameraAspectMode.value = mode
    }

    fun clearVaultMessage() {
        _vaultMessage.value = null
    }

    fun clearEditorBanner() {
        _editorState.update { it.copy(statusBanner = null, sceneAiError = null) }
    }

    fun selectBrandFilter(brand: CameraBrandSystem) {
        _selectedBrandFilter.value = brand
        val firstInBrand = targetProfiles.value.firstOrNull { it.brandSystem == brand.name }
        if (firstInBrand != null) {
            selectTargetProfile(firstInBrand)
        }
    }

    fun selectTargetProfile(target: TargetCameraDnaEntity) {
        _selectedTargetId.value = target.id
        runCatching { CameraBrandSystem.valueOf(target.brandSystem) }.getOrNull()?.let {
            _selectedBrandFilter.value = it
        }
        _editorState.update { state ->
            state.copy(
                sliders = state.sliders.copy(
                    intensity = if (target.isCustomRecipe) target.savedSliderIntensity else 1.0f,
                    opticalPopDeDigitalize = target.midFreqPopBoost,
                    skinToneLock = target.skinProtectionDefault,
                    microTextureGrain = target.defaultGrain,
                    emulsionHalation = target.redHalationStrength,
                    warmthBias = if (target.isCustomRecipe) target.savedSliderWarmth else 0f,
                    lensFalloff = target.preCurveCos4Vignette,
                    isMonochromeOverride = target.isMonochrome
                ),
                showGenerativeOutput = false,
                sceneAiNote = null,
                sceneAiError = null
            )
        }
        schedulePreviewRender(immediate = true)
    }

    fun selectSourceProfile(source: SourceSensorDnaEntity) {
        _selectedSourceId.value = source.id
        viewModelScope.launch(Dispatchers.IO) {
            repository.setActiveSource(source.id)
        }
        _editorState.update { it.copy(isExactSourceMatch = true) }
        schedulePreviewRender(immediate = true)
    }

    fun updateSliders(transform: (EditSliders) -> EditSliders) {
        _editorState.update { state ->
            state.copy(
                sliders = transform(state.sliders),
                showGenerativeOutput = false
            )
        }
        schedulePreviewRender(immediate = false)
    }

    fun toggleBeforeAfter(enabled: Boolean) {
        _editorState.update {
            it.copy(
                showBeforeAfterSplit = enabled,
                splitFraction = if (enabled && it.splitFraction > 0.92f) 0.5f else it.splitFraction
            )
        }
    }

    fun updateSplitFraction(fraction: Float) {
        _editorState.update { it.copy(splitFraction = fraction.coerceIn(0.05f, 0.95f)) }
    }

    fun toggleShowGenerative(showGen: Boolean) {
        _editorState.update { it.copy(showGenerativeOutput = showGen) }
    }

    fun loadPhotoIntoEditor(uri: Uri, openEditorTab: Boolean = true) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val caps = resolveCapabilitiesSync()
            val exif = ExifAndVaultManager.inspectUri(ctx, uri)
            val (matchedSource, isExact) = repository.matchOrRecommendSourceProfile(exif)
            val bmp = ExifAndVaultManager.loadOrientedBitmap(
                context = ctx,
                uri = uri,
                maxDimension = caps.computeTier.previewMaxDimensionPx,
                preferWideGamutP3 = caps.supportsWideColorGamutP3
            ) ?: return@launch

            _selectedSourceId.value = matchedSource.id
            _editorState.update { state ->
                state.copy(
                    sourceUri = uri,
                    originalPreviewBitmap = bmp,
                    exifInfo = exif,
                    isExactSourceMatch = isExact,
                    generativeState = GenerativeFilmUiState.Idle,
                    showGenerativeOutput = false,
                    sceneAiNote = null,
                    sceneAiError = null,
                    statusBanner = if (isExact) {
                        "EXIF Cocok: ${matchedSource.profileName} • ${exif.subLens.shortTag} (${caps.computeTier.badgeLabel})"
                    } else {
                        "Sumber terdeteksi: ${exif.displaySourceLabel} (${exif.subLens.shortTag}). Kalibrasi di DNA Lab untuk presisi penuh."
                    }
                )
            }
            if (openEditorTab) {
                _currentTab.value = AppTab.DARKROOM_EDITOR
            }
            schedulePreviewRender(immediate = true)
        }
    }

    private fun schedulePreviewRender(immediate: Boolean) {
        previewRenderJob?.cancel()
        previewRenderJob = viewModelScope.launch(Dispatchers.Default) {
            if (!immediate) delay(45)
            val orig = _editorState.value.originalPreviewBitmap ?: return@launch
            val caps = resolveCapabilitiesSync()
            val srcList = sourceProfiles.value.ifEmpty { database.dao().getAllSourceProfilesOnce() }
            val tgtList = targetProfiles.value.ifEmpty { database.dao().getAllTargetProfilesOnce() }

            val src = srcList.firstOrNull { it.id == _selectedSourceId.value }
                ?: srcList.firstOrNull()
                ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
            val tgt = tgtList.firstOrNull { it.id == _selectedTargetId.value }
                ?: tgtList.firstOrNull()
                ?: CuratedCameraProfiles.builtInTargetProfiles().first()

            _editorState.update { it.copy(isRenderingPreview = true) }
            val sliders = _editorState.value.sliders
            val exif = _editorState.value.exifInfo
            val taste = personalTaste.value

            val outBmp = SixStageOpticalEngine.processBitmap(
                input = orig,
                sourceDna = src,
                targetDna = tgt,
                sliders = sliders,
                exifInfo = exif,
                personalTaste = taste,
                includeExhibitionFrame = sliders.opticalFrameStamp,
                capabilities = caps
            )
            val (hr, hg, hb) = OklabAndStatsAnalyzer.computeFastRgbHistogram(outBmp)

            _editorState.update {
                it.copy(
                    renderedPreviewBitmap = outBmp,
                    isRenderingPreview = false,
                    histR = hr,
                    histG = hg,
                    histB = hb
                )
            }
        }
    }

    /**
     * Refines 2x In-Sensor Crop vs Optical Telephoto classification within a multi-photo batch
     * when a 1x MAIN_WIDE baseline photo from the exact same camera is present.
     */
    private fun refineBatchSubLensClassification(
        items: List<Pair<Uri, ExifInspectionResult>>
    ): List<Pair<Uri, ExifInspectionResult>> {
        val mainSample = items.firstOrNull {
            it.second.subLens == SubLensCategory.MAIN_WIDE && it.second.rawFocalLengthMm > 0f
        }?.second ?: return items

        return items.map { (uri, exif) ->
            if (exif.focalLength35mm in 42..65) {
                val refined = ExifAndVaultManager.classifySubLens(
                    focal35mm = exif.focalLength35mm,
                    rawFocalMm = exif.rawFocalLengthMm,
                    fNumber = exif.fNumber,
                    imageWidthPx = exif.imageWidthPx,
                    imageHeightPx = exif.imageHeightPx,
                    mainBaselineFocalMm = mainSample.rawFocalLengthMm,
                    mainBaselineFNumber = mainSample.fNumber
                )
                uri to exif.copy(subLens = refined)
            } else {
                uri to exif
            }
        }
    }

    // --- Multi-Pipeline Gallery Sample Grouping & Lifelong Calibration ---
    fun inspectGallerySamplesForSourceDna(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val rawInspected = uris.map { uri -> uri to ExifAndVaultManager.inspectUri(ctx, uri) }
            val groups = rawInspected.groupBy { it.second.exifSignatureKey }.map { (sig, list) ->
                val refinedList = refineBatchSubLensClassification(list)
                val firstExif = refinedList.first().second
                val lenses = refinedList.map { it.second.subLens.shortTag }.distinct().joinToString(", ")
                SampleCameraGroup(
                    signatureKey = sig,
                    displayLabel = firstExif.displaySourceLabel,
                    isInternalPipeline = firstExif.isInternalLockedPipeline,
                    uris = refinedList.map { it.first },
                    lensSummary = lenses
                )
            }
            _detectedSampleGroups.value = groups
            if (groups.size == 1) {
                calibrateSourceGroup(groups.first())
            }
        }
    }

    fun calibrateSourceGroup(group: SampleCameraGroup) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            _calibrationState.value = CalibrationUiState.Running(
                "Mengekstrak statistik Oklab 12-pita, Halo Overshoot & EXIF sub-lensa (${group.uris.size} foto)..."
            )
            try {
                val (pairs, sampleBitmaps) = withContext(Dispatchers.Default) {
                    val inspectedBatch = refineBatchSubLensClassification(
                        group.uris.map { uri ->
                            uri to ExifAndVaultManager.inspectUri(ctx, uri, forceInternalPipeline = group.isInternalPipeline)
                        }
                    )
                    val statPairs = mutableListOf<Pair<ExifInspectionResult, com.example.model.ImageOpticalStats>>()
                    val aiBmps = mutableListOf<Bitmap>()
                    inspectedBatch.forEachIndexed { idx, (uri, exif) ->
                        val bmp = ExifAndVaultManager.loadOrientedBitmap(ctx, uri, maxDimension = 768)
                        if (bmp != null) {
                            val stats = OklabAndStatsAnalyzer.analyzeBitmap(bmp)
                            statPairs.add(exif to stats)
                            if (idx < 4) aiBmps.add(bmp) else bmp.recycle()
                        }
                    }
                    statPairs to aiBmps
                }

                if (pairs.isEmpty()) {
                    _calibrationState.value = CalibrationUiState.Error("Gagal membaca piksel foto sampel.")
                    return@launch
                }

                _calibrationState.value = CalibrationUiState.Running(
                    "Menyuling kalibrasi mandiri ISP & elipsoid kulit 3D via Gemini AI ke database lokal..."
                )

                var aiWarning: String? = null
                val aiDistilled = try {
                    val avgHf = pairs.map { it.second.hfSharpnessIndex }.average()
                    val avgHalo = pairs.map { it.second.haloOvershootIndex }.average()
                    val avgMicro = pairs.map { it.second.microVarianceDeficit }.average()
                    val avgL = pairs.map { it.second.oklabMeanL }.average()
                    val summary = String.format(
                        Locale.US,
                        "Samples=%d, OklabMeanL=%.2f, HF=%.2f, HaloOvershoot=%.2f, MicroVarDeficit=%.2f",
                        pairs.size,
                        avgL,
                        avgHf,
                        avgHalo,
                        avgMicro
                    )
                    aiService.distillSourceSensorDna(sampleBitmaps, group.displayLabel, summary)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "AI distillation warning during source calibration", e)
                    aiWarning = "Distilasi AI dilewati (${e.localizedMessage ?: "offline/gangguan"}); metrik fisik ISP & Oklab 12-pita lokal berhasil disimpan penuh."
                    null
                } finally {
                    sampleBitmaps.forEach { if (!it.isRecycled) it.recycle() }
                }

                val savedProfile = withContext(Dispatchers.IO) {
                    val merged = repository.mergeSourceCalibrationBatch(
                        signatureKey = group.signatureKey,
                        displayLabel = group.displayLabel,
                        isInternalPipeline = group.isInternalPipeline,
                        sampleStats = pairs,
                        aiResult = aiDistilled
                    )
                    repository.setActiveSource(merged.id)
                    merged
                }

                _selectedSourceId.value = savedProfile.id
                _detectedSampleGroups.update { list -> list.filterNot { it.signatureKey == group.signatureKey } }
                _calibrationState.value = CalibrationUiState.Success(
                    message = "${savedProfile.profileName} diperbarui! Total ${savedProfile.sampleCount} sampel • Skor Presisi ${savedProfile.maturityScore}%.",
                    aiWarning = aiWarning
                )
                schedulePreviewRender(immediate = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Source calibration failed", e)
                _calibrationState.value = CalibrationUiState.Error(e.localizedMessage ?: "Kalibrasi sensor gagal.")
            }
        }
    }

    // --- Target Camera Reference Lab (Scene-Normalized Learning from real Leica / Fuji / Ricoh / Hasselblad photos) ---
    fun calibrateTargetCameraReferences(
        uris: List<Uri>,
        brand: CameraBrandSystem,
        customName: String,
        enrichTargetId: String?
    ) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            _calibrationState.value = CalibrationUiState.Running(
                "Membedah distribusi Oklab ter-regularisasi & cross-talk 12-pita dari ${uris.size} foto referensi ${brand.displayName}..."
            )
            try {
                val (statsList, aiBmps) = withContext(Dispatchers.Default) {
                    val st = mutableListOf<com.example.model.ImageOpticalStats>()
                    val bmps = mutableListOf<Bitmap>()
                    uris.forEachIndexed { idx, uri ->
                        val bmp = ExifAndVaultManager.loadOrientedBitmap(ctx, uri, maxDimension = 768)
                        if (bmp != null) {
                            st.add(OklabAndStatsAnalyzer.analyzeBitmap(bmp))
                            if (idx < 4) bmps.add(bmp) else bmp.recycle()
                        }
                    }
                    st to bmps
                }

                if (statsList.isEmpty()) {
                    _calibrationState.value = CalibrationUiState.Error("Tidak dapat membaca foto referensi.")
                    return@launch
                }

                _calibrationState.value = CalibrationUiState.Running(
                    "Menyuling tanda tangan optik bebas bias cahaya ${brand.displayName} via Gemini AI..."
                )

                var aiWarn: String? = null
                val aiTarget = try {
                    aiService.distillTargetCameraReference(aiBmps, brand, statsList)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Target AI distillation warning", e)
                    aiWarn = "Analisis AI dilewati (${e.localizedMessage ?: "gangguan jaringan"}); ekstraksi matriks Oklab 12-pita ter-regularisasi berhasil disimpan."
                    null
                } finally {
                    aiBmps.forEach { if (!it.isRecycled) it.recycle() }
                }

                val savedTarget = withContext(Dispatchers.IO) {
                    repository.mergeTargetReferenceBatch(
                        targetIdToEnrich = enrichTargetId,
                        customName = customName,
                        brandSystem = brand,
                        statsList = statsList,
                        aiResult = aiTarget
                    )
                }

                selectTargetProfile(savedTarget)
                _calibrationState.value = CalibrationUiState.Success(
                    message = "Target DNA '${savedTarget.name}' siap digunakan (${savedTarget.referenceSampleCount} sampel referensi)!",
                    aiWarning = aiWarn
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Target reference extraction failed", e)
                _calibrationState.value = CalibrationUiState.Error(e.localizedMessage ?: "Ekstraksi kamera referensi gagal.")
            }
        }
    }

    // --- Live Locked-ISP Camera Capture (Direct 1-Pipeline Processing or Internal Calibration) ---
    fun handleLockedCameraCapture(
        rawCapturedBitmap: Bitmap,
        lensMeta: CapturedLensMetadata
    ) {
        val ctx = getApplication<Application>()
        val isCalibShot = _cameraCalibrationMode.value
        val aspect = _cameraAspectMode.value

        viewModelScope.launch {
            _isCapturingPhoto.value = true
            try {
                val caps = withContext(Dispatchers.Default) { resolveCapabilitiesSync() }
                val subLens = lensMeta.subLensCategory
                val exif = ExifInspectionResult(
                    make = android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
                    model = android.os.Build.MODEL,
                    software = "G-ColorLab Locked-ISP",
                    exifSignatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
                    displaySourceLabel = "Kamera Internal G-ColorLab",
                    focalLength35mm = lensMeta.focal35mm,
                    subLens = subLens,
                    fNumber = lensMeta.fNumber,
                    iso = 125,
                    shutterSpeed = "1/160s",
                    detectedLighting = LightingBucket.DAYLIGHT,
                    isInternalLockedPipeline = true,
                    rawFocalLengthMm = lensMeta.rawFocalMm,
                    rawExposureTimeSec = "0.00625",
                    imageWidthPx = rawCapturedBitmap.width,
                    imageHeightPx = rawCapturedBitmap.height
                )

                if (isCalibShot) {
                    val stats = withContext(Dispatchers.Default) {
                        OklabAndStatsAnalyzer.analyzeBitmap(rawCapturedBitmap)
                    }
                    val aiRes = try {
                        aiService.distillSourceSensorDna(
                            listOf(rawCapturedBitmap),
                            "Kamera Internal Locked-ISP",
                            String.format(
                                Locale.US,
                                "LiveShot Lens=%s(%dmm f/%.2f) OklabMeanL=%.2f, HF=%.2f, HaloOvershoot=%.2f, MicroVarDeficit=%.2f",
                                subLens.name,
                                lensMeta.focal35mm,
                                lensMeta.fNumber,
                                stats.oklabMeanL,
                                stats.hfSharpnessIndex,
                                stats.haloOvershootIndex,
                                stats.microVarianceDeficit
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Internal calibration AI optional pass skipped", e)
                        null
                    }
                    val updated = withContext(Dispatchers.IO) {
                        val p = repository.mergeSourceCalibrationBatch(
                            signatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
                            displayLabel = "Kamera Internal G-ColorLab (${exif.model})",
                            isInternalPipeline = true,
                            sampleStats = listOf(exif to stats),
                            aiResult = aiRes
                        )
                        repository.setActiveSource(p.id)
                        p
                    }
                    _selectedSourceId.value = updated.id
                    _cameraFeedback.value = "Sampel ke-${updated.sampleCount} (${lensMeta.focal35mm}mm ${lensMeta.zoomLabel}) masuk ke DNA Kamera Internal (Presisi ${updated.maturityScore}%)!"
                } else {
                    val src = database.dao().findInternalCameraProfile()
                        ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
                    val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
                        ?: CuratedCameraProfiles.builtInTargetProfiles().first()
                    val sliders = _editorState.value.sliders

                    val masterBmp = withContext(Dispatchers.Default) {
                        SixStageOpticalEngine.processBitmap(
                            input = rawCapturedBitmap,
                            sourceDna = src,
                            targetDna = tgt,
                            sliders = sliders,
                            exifInfo = exif,
                            personalTaste = personalTaste.value,
                            aspectCrop = aspect,
                            includeExhibitionFrame = sliders.opticalFrameStamp,
                            capabilities = caps
                        )
                    }

                    val outUri = withContext(Dispatchers.IO) {
                        val u = ExifAndVaultManager.saveMasterJpegToGallery(
                            context = ctx,
                            bitmap = masterBmp,
                            targetProfileName = tgt.name,
                            exifInfo = exif,
                            isInternalCapture = true,
                            preferWideGamutP3 = caps.supportsWideColorGamutP3
                        )
                        if (u != null) {
                            repository.recordUserTasteAndHistory(u.toString(), src, tgt, exif, sliders)
                        }
                        u
                    }
                    if (masterBmp !== rawCapturedBitmap && !masterBmp.isRecycled) {
                        masterBmp.recycle()
                    }

                    if (outUri != null) {
                        _cameraFeedback.value = "Tersimpan (${tgt.name} • ${lensMeta.focal35mm}mm ${lensMeta.zoomLabel} • ${aspect.label})!"
                        loadPhotoIntoEditor(outUri, openEditorTab = false)
                    } else {
                        _cameraFeedback.value = "Gagal menyimpan foto ke Galeri."
                    }
                }
            } finally {
                if (!rawCapturedBitmap.isRecycled) {
                    rawCapturedBitmap.recycle()
                }
                _isCapturingPhoto.value = false
            }
        }
    }

    // --- Darkroom AI Scene Auto-Match, Generative Film Render, Custom Recipe & Master Full-Res Export ---
    fun runSceneAwareAiAutoMatch() {
        val orig = _editorState.value.originalPreviewBitmap ?: return
        val src = sourceProfiles.value.firstOrNull { it.id == _selectedSourceId.value }
            ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()

        viewModelScope.launch {
            _editorState.update { it.copy(isSceneAiLoading = true, sceneAiError = null) }
            try {
                val res = aiService.analyzeSceneAutoAdapt(orig, src, tgt, _editorState.value.sliders)
                _editorState.update {
                    it.copy(
                        isSceneAiLoading = false,
                        sliders = res.recommendedSliders,
                        sceneAiNote = res.sceneReasoningIndonesian,
                        showGenerativeOutput = false
                    )
                }
                schedulePreviewRender(immediate = true)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Scene AI timed out", e)
                _editorState.update {
                    it.copy(isSceneAiLoading = false, sceneAiError = "Analisis adegan AI melebihi batas waktu. Silakan coba lagi.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Scene AI failed", e)
                _editorState.update {
                    it.copy(isSceneAiLoading = false, sceneAiError = e.localizedMessage ?: "Analisis adegan AI gagal.")
                }
            }
        }
    }

    fun runGenerativeOpticalFilmRender(extraHint: String = "") {
        val baseInput = _editorState.value.renderedPreviewBitmap ?: _editorState.value.originalPreviewBitmap ?: return
        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()

        viewModelScope.launch {
            _editorState.update {
                it.copy(
                    generativeState = GenerativeFilmUiState.Loading,
                    showGenerativeOutput = true
                )
            }
            try {
                val genBmp = aiService.renderGenerativeOpticalFilm(baseInput, tgt, extraHint)
                _editorState.update {
                    it.copy(
                        generativeState = GenerativeFilmUiState.Success(genBmp),
                        showGenerativeOutput = true
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Generative film timed out", e)
                _editorState.update {
                    it.copy(
                        generativeState = GenerativeFilmUiState.Error(
                            "Sintesis gambar AI melebihi 60 detik. Engine 6-Lapis tetap aktif digunakan."
                        ),
                        showGenerativeOutput = false
                    )
                }
            } catch (e: QuotaExceededException) {
                Log.e(TAG, "Generative film quota exceeded", e)
                _editorState.update {
                    it.copy(
                        generativeState = GenerativeFilmUiState.Error(
                            "Batas kuota gambar generatif tercapai (memerlukan paket Blaze Firebase). Engine 6-Lapis tetap aktif 100%."
                        ),
                        showGenerativeOutput = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Generative film failed", e)
                _editorState.update {
                    it.copy(
                        generativeState = GenerativeFilmUiState.Error(
                            e.localizedMessage ?: "Sintesis gambar AI gagal."
                        ),
                        showGenerativeOutput = false
                    )
                }
            }
        }
    }

    fun saveCurrentAsCustomRecipe(name: String) {
        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value } ?: return
        val sliders = _editorState.value.sliders
        viewModelScope.launch(Dispatchers.IO) {
            val saved = repository.saveCustomUserRecipe(name, tgt, sliders)
            _selectedTargetId.value = saved.id
            _selectedBrandFilter.value = CameraBrandSystem.CUSTOM_USER
            _editorState.update { it.copy(statusBanner = "Resep '${saved.name}' tersimpan permanen di perangkat!") }
        }
    }

    fun exportMasterPhotoToGallery() {
        val ctx = getApplication<Application>()
        val state = _editorState.value
        val src = sourceProfiles.value.firstOrNull { it.id == _selectedSourceId.value }
            ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()

        viewModelScope.launch {
            _editorState.update { it.copy(isExportingMaster = true) }
            try {
                val caps = withContext(Dispatchers.Default) { resolveCapabilitiesSync() }
                val maxExportEdge = caps.computeTier.maxExportEdgePx

                val (outUri, exportedDims) = withContext(Dispatchers.IO) {
                    val genState = state.generativeState
                    var createdMaster = false
                    val finalBmp = if (state.showGenerativeOutput && genState is GenerativeFilmUiState.Success) {
                        genState.bitmap
                    } else {
                        val fullResInput = state.sourceUri?.let {
                            ExifAndVaultManager.loadOrientedBitmap(
                                context = ctx,
                                uri = it,
                                maxDimension = maxExportEdge,
                                preferWideGamutP3 = caps.supportsWideColorGamutP3
                            )
                        } ?: state.originalPreviewBitmap ?: return@withContext (null to "")

                        val processed = SixStageOpticalEngine.processBitmap(
                            input = fullResInput,
                            sourceDna = src,
                            targetDna = tgt,
                            sliders = state.sliders,
                            exifInfo = state.exifInfo,
                            personalTaste = personalTaste.value,
                            includeExhibitionFrame = state.sliders.opticalFrameStamp,
                            capabilities = caps
                        )
                        if (fullResInput !== state.originalPreviewBitmap) {
                            fullResInput.recycle()
                        }
                        createdMaster = true
                        processed
                    }

                    val dimsLabel = "${finalBmp.width}×${finalBmp.height}px"
                    val savedUri = ExifAndVaultManager.saveMasterJpegToGallery(
                        context = ctx,
                        bitmap = finalBmp,
                        targetProfileName = tgt.name,
                        exifInfo = state.exifInfo,
                        isInternalCapture = state.exifInfo?.isInternalLockedPipeline == true,
                        preferWideGamutP3 = caps.supportsWideColorGamutP3
                    )
                    if (createdMaster && finalBmp !== state.renderedPreviewBitmap) {
                        finalBmp.recycle()
                    }
                    if (savedUri != null) {
                        repository.recordUserTasteAndHistory(
                            outputUri = savedUri.toString(),
                            sourceProfile = src,
                            targetProfile = tgt,
                            exifInfo = state.exifInfo,
                            sliders = state.sliders
                        )
                    }
                    savedUri to dimsLabel
                }

                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = if (outUri != null) {
                            "Master JPEG 100% ($exportedDims • ${caps.computeTier.badgeLabel}) tersimpan ke Galeri + EXIF utuh!"
                        } else {
                            "Gagal mengekspor foto ke Galeri."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Master export failed", e)
                _editorState.update {
                    it.copy(isExportingMaster = false, statusBanner = "Ekspor gagal: ${e.localizedMessage}")
                }
            }
        }
    }

    // --- .gclab Portable Vault Export / Import via SAF ---
    fun exportGclabVaultToUri(uri: Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = repository.exportVaultJson()
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                }
                _vaultMessage.value = "Brankas DNA seumur hidup (.gclab) berhasil dicadangkan!"
            } catch (e: Exception) {
                Log.e(TAG, "Vault export error", e)
                _vaultMessage.value = "Gagal mencadangkan .gclab: ${e.localizedMessage}"
            }
        }
    }

    fun importGclabVaultFromUri(uri: Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val maxBytes = 2 * 1024 * 1024 // 2 MB strict vault ceiling
                val raw = ctx.contentResolver.openInputStream(uri)?.use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw IllegalArgumentException("Ukuran berkas .gclab melebihi batas aman 2 MB.")
                        }
                        out.write(buf, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                } ?: throw IllegalStateException("Berkas kosong.")
                val count = repository.restoreVaultJson(raw)
                _vaultMessage.value = "Berhasil memulihkan $count entri DNA & resep dari brankas .gclab!"
                schedulePreviewRender(immediate = true)
            } catch (e: Exception) {
                Log.e(TAG, "Vault restore error", e)
                _vaultMessage.value = "Gagal memulihkan .gclab: ${e.localizedMessage}"
            }
        }
    }

    fun deleteCustomTarget(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteCustomTarget(id)
            if (_selectedTargetId.value == id) {
                _selectedTargetId.value = "leica_m11_classic"
                schedulePreviewRender(immediate = true)
            }
        }
    }

    /**
     * Generates a rich optical color-science test scene (sky gradient, foliage, urban red brick,
     * warm portrait skin sphere, tungsten street lamp highlight, and deep shadow steps)
     * so users can experience 3D cross-talk, halation, skin lock, and MTF pop right away.
     */
    private fun createOpticalTestReferenceScene(): Bitmap {
        val w = 840
        val h = 560
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1. Golden-hour to deep cyan dusk sky gradient
        p.shader = LinearGradient(
            0f, 0f, 0f, h * 0.62f,
            intArrayOf(Color.rgb(34, 88, 168), Color.rgb(92, 146, 204), Color.rgb(238, 196, 152)),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h * 0.62f, p)

        // 2. Urban shadow architecture + foliage + warm brick blocks
        p.shader = null
        p.color = Color.rgb(26, 30, 36)
        canvas.drawRect(0f, h * 0.55f, w.toFloat(), h.toFloat(), p)

        // Lush green foliage mass (tests Fujifilm Classic Neg / Leica foliage shift!)
        p.shader = RadialGradient(
            w * 0.22f, h * 0.64f, w * 0.24f,
            Color.rgb(62, 148, 68), Color.rgb(22, 64, 32), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.22f, h * 0.64f, w * 0.22f, p)

        // Warm red/terracotta street facade (tests Ricoh Positive Film & Leica vermilion!)
        p.shader = LinearGradient(
            w * 0.66f, h * 0.32f, w.toFloat(), h * 0.88f,
            Color.rgb(198, 58, 46), Color.rgb(88, 26, 24), Shader.TileMode.CLAMP
        )
        canvas.drawRect(w * 0.68f, h * 0.34f, w * 0.96f, h * 0.88f, p)

        // Warm tropical/natural skin-tone sphere in center-foreground (tests 3D Oklab Skin Ellipsoid!)
        p.shader = RadialGradient(
            w * 0.46f, h * 0.48f, w * 0.16f,
            intArrayOf(Color.rgb(236, 186, 154), Color.rgb(194, 134, 102), Color.rgb(98, 60, 44)),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.48f, h * 0.52f, w * 0.145f, p)

        // Bright point streetlamp highlight (tests Specular Local-Contrast Halation & Soft-Knee Shoulder!)
        p.shader = RadialGradient(
            w * 0.78f, h * 0.22f, w * 0.08f,
            intArrayOf(Color.rgb(255, 252, 244), Color.rgb(255, 214, 145), Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.78f, h * 0.22f, w * 0.08f, p)

        // Bottom 6-patch mini ColorChecker strip
        p.shader = null
        val patchColors = intArrayOf(
            Color.rgb(194, 150, 130), // Light Skin
            Color.rgb(115, 82, 68),   // Warm Tropical Skin
            Color.rgb(87, 108, 67),   // Olive Foliage
            Color.rgb(194, 54, 48),   // Primary Red
            Color.rgb(231, 199, 31),  // Street Yellow
            Color.rgb(46, 68, 156)    // Cobalt Blue
        )
        val pw = w / patchColors.size.toFloat()
        patchColors.forEachIndexed { idx, col ->
            p.color = col
            canvas.drawRect(idx * pw, h * 0.91f, (idx + 1) * pw, h.toFloat(), p)
        }
        return bmp
    }
}
