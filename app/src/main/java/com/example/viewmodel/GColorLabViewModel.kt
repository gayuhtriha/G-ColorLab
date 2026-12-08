package com.example.viewmodel

import android.app.Application
import android.content.Context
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
import com.example.ai.AiEndpointConfigState
import com.example.ai.AiModelEndpointManager
import com.example.ai.OpticalAiService
import com.example.data.CuratedCameraProfiles
import com.example.data.ExifAndVaultManager
import com.example.data.GColorLabDatabase
import com.example.data.GColorLabRepository
import com.example.data.PersonalTasteEntity
import com.example.data.SavedEditEntity
import com.example.data.SourceSensorDnaEntity
import com.example.data.TargetCameraDnaEntity
import com.example.engine.BatchCalibrationAggregator
import com.example.engine.CapturedLensMetadata
import com.example.engine.CubeLutExporter
import com.example.engine.DeviceCapabilities
import com.example.engine.DeviceCapabilityResolver
import com.example.engine.IndexedSampleTelemetry
import com.example.engine.MediaPickerLimitHelper
import com.example.engine.OklabAndStatsAnalyzer
import com.example.engine.PanoramaCarouselExporter
import com.example.engine.SixStageOpticalEngine
import com.example.model.CameraAspectMode
import com.example.model.CameraBrandSystem
import com.example.model.EditSliders
import com.example.model.ExifInspectionResult
import com.example.model.ExportJpegQuality
import com.example.model.ImageOpticalStats
import com.example.model.LightingBucket
import com.example.model.LutExportMode
import com.example.model.SensorTextureType
import com.example.model.SubLensCategory
import com.google.firebase.ai.type.QuotaExceededException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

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
    data class Running(
        val stepMessage: String,
        val processedCount: Int = 0,
        val totalCount: Int = 0
    ) : CalibrationUiState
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
    val sessionQueueUris: List<Uri> = emptyList(),
    val activeQueueIndex: Int = 0,
    val originalPreviewBitmap: Bitmap? = null,
    val comparisonOriginalBitmap: Bitmap? = null,
    val dragPreviewBitmap: Bitmap? = null,
    val renderedPreviewBitmap: Bitmap? = null,
    val editorAspectCrop: CameraAspectMode? = null,
    val isRenderingPreview: Boolean = false,
    val isSliderDragging: Boolean = false,
    val exifInfo: ExifInspectionResult? = null,
    val isExactSourceMatch: Boolean = true,
    val sliders: EditSliders = EditSliders(),
    val splitFraction: Float = 1.0f,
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
    val isBatchExporting: Boolean = false,
    val batchExportCompleted: Int = 0,
    val batchExportTotal: Int = 0,
    val statusBanner: String? = null
)

private enum class PreviewRenderMode {
    IMMEDIATE_SHARP,
    INTERACTIVE_DRAG,
    SLIDER_RELEASE_SETTLE
}

private data class PreviewRenderTrigger(
    val sequence: Long,
    val mode: PreviewRenderMode
)

class GColorLabViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        const val DRAG_PREVIEW_MAX_EDGE_PX = 840
        const val SHARP_PREVIEW_MAX_EDGE_PX = 1600
        const val SLIDER_SETTLE_DELAY_MS = 120L

        private const val EXPORT_PREFS_NAME = "gcolorlab_export_prefs"
        private const val PREF_KEY_JPEG_QUALITY = "jpeg_quality"
        private const val PREF_KEY_LUT_MODE = "lut_export_mode"

        fun computeDownscaledDimensions(srcW: Int, srcH: Int, maxEdgePx: Int): Pair<Int, Int> {
            val safeW = srcW.coerceAtLeast(1)
            val safeH = srcH.coerceAtLeast(1)
            val longest = max(safeW, safeH)
            if (longest <= maxEdgePx) return safeW to safeH
            val scale = maxEdgePx.toFloat() / longest.toFloat()
            val outW = (safeW * scale).roundToInt().coerceAtLeast(16)
            val outH = (safeH * scale).roundToInt().coerceAtLeast(16)
            return outW to outH
        }

        fun classifyLiveCaptureLighting(iso: Int): LightingBucket = when {
            iso >= 700 -> LightingBucket.LOW_LIGHT
            iso >= 260 -> LightingBucket.WARM_INDOOR
            iso >= 140 -> LightingBucket.OVERCAST_SHADE
            else -> LightingBucket.DAYLIGHT
        }

        fun buildDefaultSlidersForTarget(target: TargetCameraDnaEntity): EditSliders {
            return EditSliders(
                intensity = if (target.isCustomRecipe) target.savedSliderIntensity else 1.0f,
                opticalPopDeDigitalize = target.midFreqPopBoost,
                skinToneLock = target.skinProtectionDefault,
                microTextureGrain = target.defaultGrain,
                emulsionHalation = target.redHalationStrength,
                warmthBias = if (target.isCustomRecipe) target.savedSliderWarmth else 0f,
                lensFalloff = target.preCurveCos4Vignette,
                isMonochromeOverride = target.isMonochrome,
                opticalFrameStamp = if (target.isCustomRecipe) target.savedOpticalFrameStamp else false,
                applySignatureTaste = if (target.isCustomRecipe) target.savedApplySignatureTaste else false
            )
        }
    }

    private val database = GColorLabDatabase.getInstance(application)
    private val repository = GColorLabRepository(database.dao())
    private val aiEndpointManager = AiModelEndpointManager(application)
    private val aiService = OpticalAiService(endpointProvider = { aiEndpointManager.configState.value })
    private val exportPrefs = application.getSharedPreferences(EXPORT_PREFS_NAME, Context.MODE_PRIVATE)

    val aiEndpointConfig: StateFlow<AiEndpointConfigState> = aiEndpointManager.configState

    private val _exportJpegQuality = MutableStateFlow(
        ExportJpegQuality.fromQualityInt(
            exportPrefs.getInt(PREF_KEY_JPEG_QUALITY, ExportJpegQuality.DEFAULT.quality)
        )
    )
    val exportJpegQuality: StateFlow<ExportJpegQuality> = _exportJpegQuality.asStateFlow()

    private val _lutExportMode = MutableStateFlow(
        runCatching {
            LutExportMode.valueOf(exportPrefs.getString(PREF_KEY_LUT_MODE, LutExportMode.PURE_TARGET_D65.name).orEmpty())
        }.getOrDefault(LutExportMode.PURE_TARGET_D65)
    )
    val lutExportMode: StateFlow<LutExportMode> = _lutExportMode.asStateFlow()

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

    private val _cameraAspectMode = MutableStateFlow(CameraAspectMode.CLASSIC_3_2)
    val cameraAspectMode: StateFlow<CameraAspectMode> = _cameraAspectMode.asStateFlow()

    private val _cameraCalibrationMode = MutableStateFlow(false)
    val cameraCalibrationMode: StateFlow<Boolean> = _cameraCalibrationMode.asStateFlow()

    private val _isCapturingPhoto = MutableStateFlow(false)
    val isCapturingPhoto: StateFlow<Boolean> = _isCapturingPhoto.asStateFlow()

    private val _cameraFeedback = MutableStateFlow<String?>(null)
    val cameraFeedback: StateFlow<String?> = _cameraFeedback.asStateFlow()

    private val _editorState = MutableStateFlow(EditorState())
    val editorState: StateFlow<EditorState> = _editorState.asStateFlow()

    private val _vaultMessage = MutableStateFlow<String?>(null)
    val vaultMessage: StateFlow<String?> = _vaultMessage.asStateFlow()

    private val previewSequence = AtomicLong(0L)
    private val previewTriggerFlow = MutableStateFlow<PreviewRenderTrigger?>(null)
    private val previewRenderMutex = Mutex()
    private var calibrationJob: Job? = null
    private var batchExportJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.Default) {
            previewTriggerFlow.filterNotNull().collectLatest { trigger ->
                when (trigger.mode) {
                    PreviewRenderMode.IMMEDIATE_SHARP -> {
                        renderEditorPreviewPass(useDragResolution = false)
                    }
                    PreviewRenderMode.INTERACTIVE_DRAG -> {
                        renderEditorPreviewPass(useDragResolution = true)
                        delay(SLIDER_SETTLE_DELAY_MS)
                        _editorState.update { it.copy(isSliderDragging = false) }
                        renderEditorPreviewPass(useDragResolution = false)
                    }
                    PreviewRenderMode.SLIDER_RELEASE_SETTLE -> {
                        delay(SLIDER_SETTLE_DELAY_MS)
                        _editorState.update { it.copy(isSliderDragging = false) }
                        renderEditorPreviewPass(useDragResolution = false)
                    }
                }
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            launch { ExifAndVaultManager.cleanStaleCacheFiles(application) }
            launch { aiEndpointManager.fetchRemoteConfigIfAvailableAsync() }
            val caps = withContext(Dispatchers.Default) {
                DeviceCapabilityResolver.discover(application)
            }
            _deviceCapabilities.value = caps

            repository.ensureSeeded()
            val sources = database.dao().getAllSourceProfilesOnce()
            val defaultSrc = sources.firstOrNull { it.isActiveDefault } ?: sources.firstOrNull()
            _selectedSourceId.value = defaultSrc?.id

            val sampleBmp = createOpticalTestReferenceScene()
            val dragBmp = createDragPreviewBitmap(sampleBmp, DRAG_PREVIEW_MAX_EDGE_PX)
            _editorState.update {
                it.copy(
                    originalPreviewBitmap = sampleBmp,
                    comparisonOriginalBitmap = sampleBmp,
                    dragPreviewBitmap = dragBmp,
                    exifInfo = ExifInspectionResult(
                        make = "G-ColorLab",
                        model = "Optical Reference Card",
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
        _cameraFeedback.value = "Mode Kalibrasi Internal aktif: Jepret objek sekitar untuk memperkaya DNA 1-Pipeline."
    }

    fun toggleCameraCalibrationMode() {
        setCameraCalibrationMode(!_cameraCalibrationMode.value)
    }

    fun setCameraCalibrationMode(enabled: Boolean) {
        _cameraCalibrationMode.value = enabled
        _currentTab.value = AppTab.LIVE_CAMERA
        _cameraFeedback.value = if (enabled) {
            "Mode Kalibrasi Internal aktif: Jepret objek sekitar untuk memperkaya DNA 1-Pipeline."
        } else {
            "Mode Pemotretan Normal aktif: Jepretan langsung diproses ke Galeri."
        }
    }

    fun setCameraAspect(mode: CameraAspectMode) {
        _cameraAspectMode.value = mode
    }

    fun setEditorAspectCrop(mode: CameraAspectMode?) {
        _editorState.update { it.copy(editorAspectCrop = mode, showGenerativeOutput = false) }
        schedulePreviewRender(immediate = true)
    }

    fun clearVaultMessage() {
        _vaultMessage.value = null
    }

    fun saveAiEndpointOverrides(
        primaryInput: String,
        fallbackInput: String,
        imageInput: String
    ): Result<AiEndpointConfigState> = saveAiEndpointOverridesWithKey(
        primaryInput = primaryInput,
        fallbackInput = fallbackInput,
        imageInput = imageInput,
        customApiKeyInput = null
    )

    fun saveAiEndpointOverridesWithKey(
        primaryInput: String,
        fallbackInput: String,
        imageInput: String,
        customApiKeyInput: String?
    ): Result<AiEndpointConfigState> {
        return runCatching {
            val updated = aiEndpointManager.saveUserOverrides(
                primaryInput = primaryInput,
                fallbackInput = fallbackInput,
                imageInput = imageInput,
                customApiKeyInput = customApiKeyInput
            )
            val keySuffix = if (updated.hasCustomApiKey) " • Custom API Key siap" else ""
            _vaultMessage.value =
                "Endpoint AI aktif: ${updated.effectivePrimaryModel} • ${updated.effectiveFallbackModel} • ${updated.effectiveImageModel}$keySuffix"
            updated
        }
    }

    fun resetAiEndpointOverrides() {
        val updated = aiEndpointManager.resetUserOverridesToDefault()
        _vaultMessage.value =
            "Endpoint AI dikembalikan ke default (${updated.effectivePrimaryModel} • ${updated.effectiveFallbackModel} • ${updated.effectiveImageModel})."
    }

    fun setExportJpegQuality(quality: ExportJpegQuality) {
        _exportJpegQuality.value = quality
        exportPrefs.edit().putInt(PREF_KEY_JPEG_QUALITY, quality.quality).apply()
    }

    fun setLutExportMode(mode: LutExportMode) {
        _lutExportMode.value = mode
        exportPrefs.edit().putString(PREF_KEY_LUT_MODE, mode.name).apply()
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
                sliders = buildDefaultSlidersForTarget(target),
                showGenerativeOutput = false,
                sceneAiNote = null,
                sceneAiError = null
            )
        }
        schedulePreviewRender(immediate = true)
    }

    fun resetCurrentSlidersToProfileDefault() {
        val activeId = _selectedTargetId.value
        val tgtList = targetProfiles.value
        val target = tgtList.firstOrNull { it.id == activeId }
            ?: CuratedCameraProfiles.findBuiltInTargetById(activeId)
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()
        _editorState.update { state ->
            state.copy(
                sliders = buildDefaultSlidersForTarget(target),
                isSliderDragging = false,
                showGenerativeOutput = false,
                statusBanner = "Konsol optik dikembalikan ke kalibrasi default '${target.name}'."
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
                isSliderDragging = false,
                showGenerativeOutput = false
            )
        }
        schedulePreviewRender(immediate = true)
    }

    fun updateSlidersInteractive(transform: (EditSliders) -> EditSliders) {
        _editorState.update { state ->
            state.copy(
                sliders = transform(state.sliders),
                isSliderDragging = true,
                showGenerativeOutput = false
            )
        }
        emitPreviewTrigger(PreviewRenderMode.INTERACTIVE_DRAG)
    }

    fun finishSliderInteractiveDrag() {
        if (!_editorState.value.isSliderDragging) return
        emitPreviewTrigger(PreviewRenderMode.SLIDER_RELEASE_SETTLE)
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

    fun loadPhotosIntoEditor(uris: List<Uri>, openEditorTab: Boolean = true) {
        if (uris.isEmpty()) return
        val capped = uris.take(MediaPickerLimitHelper.DEFAULT_BATCH_MAX_ITEMS)
        val queue = if (capped.size > 1) capped else emptyList()
        loadSingleUriIntoEditorInternal(
            uri = capped.first(),
            sessionQueue = queue,
            queueIndex = 0,
            openEditorTab = openEditorTab
        )
    }

    fun loadPhotoIntoEditor(uri: Uri, openEditorTab: Boolean = true) {
        loadSingleUriIntoEditorInternal(
            uri = uri,
            sessionQueue = emptyList(),
            queueIndex = 0,
            openEditorTab = openEditorTab
        )
    }

    fun appendPhotosToEditorQueue(newUris: List<Uri>) {
        if (newUris.isEmpty()) return
        val state = _editorState.value
        val existingBase = when {
            state.sessionQueueUris.isNotEmpty() -> state.sessionQueueUris
            state.sourceUri != null -> listOf(state.sourceUri)
            else -> emptyList()
        }
        val merged = (existingBase + newUris).distinct().take(MediaPickerLimitHelper.DEFAULT_BATCH_MAX_ITEMS)
        if (merged.isEmpty()) return
        if (state.sourceUri == null) {
            loadPhotosIntoEditor(merged, openEditorTab = false)
            return
        }
        val newActiveIdx = merged.indexOf(state.sourceUri).coerceAtLeast(0)
        _editorState.update {
            it.copy(
                sessionQueueUris = if (merged.size > 1) merged else emptyList(),
                activeQueueIndex = newActiveIdx,
                statusBanner = "Antrean batch diperbarui: ${merged.size} foto siap diproses."
            )
        }
    }

    fun removeQueuePhotoAt(index: Int) {
        val state = _editorState.value
        val queue = state.sessionQueueUris
        if (index !in queue.indices || state.isBatchExporting) return
        val updatedQueue = queue.toMutableList().also { it.removeAt(index) }
        if (updatedQueue.isEmpty()) return
        val nextQueueForState = if (updatedQueue.size > 1) updatedQueue else emptyList()
        if (index == state.activeQueueIndex) {
            val nextIdx = index.coerceAtMost(updatedQueue.lastIndex)
            loadSingleUriIntoEditorInternal(
                uri = updatedQueue[nextIdx],
                sessionQueue = nextQueueForState,
                queueIndex = if (nextQueueForState.isEmpty()) 0 else nextIdx,
                openEditorTab = false
            )
        } else {
            val adjustedActive = if (index < state.activeQueueIndex) {
                (state.activeQueueIndex - 1).coerceAtLeast(0)
            } else {
                state.activeQueueIndex
            }
            _editorState.update {
                it.copy(
                    sessionQueueUris = nextQueueForState,
                    activeQueueIndex = if (nextQueueForState.isEmpty()) 0 else adjustedActive
                )
            }
        }
    }

    fun selectQueuePhoto(index: Int) {
        val queue = _editorState.value.sessionQueueUris
        if (index !in queue.indices) return
        if (index == _editorState.value.activeQueueIndex && _editorState.value.sourceUri == queue[index]) return
        loadSingleUriIntoEditorInternal(
            uri = queue[index],
            sessionQueue = queue,
            queueIndex = index,
            openEditorTab = false
        )
    }

    /**
     * Re-opens an exported photo session non-destructively from Studio Hub:
     * restores the original ungraded `sourceInputUri`, target camera profile, and exact `EditSliders`
     * so users never accidentally double-grade an already-baked/framed export JPEG.
     */
    fun reopenSavedEditSession(entry: SavedEditEntity) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val allTargets = targetProfiles.value.ifEmpty { database.dao().getAllTargetProfilesOnce() }
            val matchedTarget = allTargets.firstOrNull { it.id == entry.targetProfileId }
                ?: allTargets.firstOrNull { it.name == entry.targetProfileName }
            val restoredSliders = EditSliders.fromJsonOrNull(entry.slidersJson)

            val rawSourceUri = entry.sourceInputUri.takeIf { it.isNotBlank() }
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            val canReadOriginal = rawSourceUri != null && runCatching {
                ctx.contentResolver.openInputStream(rawSourceUri)?.use { true } ?: false
            }.getOrDefault(false)

            if (canReadOriginal) {
                if (matchedTarget != null) {
                    _selectedTargetId.value = matchedTarget.id
                    runCatching { CameraBrandSystem.valueOf(matchedTarget.brandSystem) }.getOrNull()?.let {
                        _selectedBrandFilter.value = it
                    }
                }
                loadSingleUriIntoEditorInternal(
                    uri = rawSourceUri,
                    sessionQueue = emptyList(),
                    queueIndex = 0,
                    openEditorTab = true,
                    overrideSliders = restoredSliders ?: matchedTarget?.let { buildDefaultSlidersForTarget(it) },
                    overrideBanner = "Sesi non-destruktif '${entry.targetProfileName}' dipulihkan dari foto sumber asli!"
                )
            } else {
                // Fallback for direct camera shots or moved originals: open output at 0% intensity (view-only, zero double-grade!)
                val outUri = runCatching { Uri.parse(entry.outputUri) }.getOrNull()
                val canReadOut = outUri != null && runCatching {
                    ctx.contentResolver.openInputStream(outUri)?.use { true } ?: false
                }.getOrDefault(false)
                if (canReadOut) {
                    loadSingleUriIntoEditorInternal(
                        uri = outUri,
                        sessionQueue = emptyList(),
                        queueIndex = 0,
                        openEditorTab = true,
                        overrideSliders = EditSliders(intensity = 0f, opticalFrameStamp = false),
                        overrideBanner = "Menampilkan hasil jadi '${entry.targetProfileName}' (Intensitas disetel 0% agar tidak ter-grade ganda)."
                    )
                } else {
                    _vaultMessage.value = "Berkas foto riwayat sudah dipindahkan atau dihapus dari penyimpanan perangkat."
                }
            }
        }
    }

    private fun loadSingleUriIntoEditorInternal(
        uri: Uri,
        sessionQueue: List<Uri>,
        queueIndex: Int,
        openEditorTab: Boolean,
        overrideSliders: EditSliders? = null,
        overrideBanner: String? = null
    ) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val caps = resolveCapabilitiesSync()
            val exif = ExifAndVaultManager.inspectUri(ctx, uri)
            val (matchedSource, isExact) = repository.matchOrRecommendSourceProfile(exif)
            val sharpBmp = ExifAndVaultManager.loadOrientedBitmap(
                context = ctx,
                uri = uri,
                maxDimension = SHARP_PREVIEW_MAX_EDGE_PX,
                preferWideGamutP3 = caps.supportsWideColorGamutP3
            ) ?: return@launch
            val dragBmp = withContext(Dispatchers.Default) {
                createDragPreviewBitmap(sharpBmp, DRAG_PREVIEW_MAX_EDGE_PX)
            }

            val queueBadge = if (sessionQueue.size > 1) {
                " [Antrean ${queueIndex + 1}/${sessionQueue.size}]"
            } else {
                ""
            }

            _selectedSourceId.value = matchedSource.id
            _editorState.update { state ->
                state.copy(
                    sourceUri = uri,
                    sessionQueueUris = sessionQueue,
                    activeQueueIndex = queueIndex,
                    originalPreviewBitmap = sharpBmp,
                    comparisonOriginalBitmap = sharpBmp,
                    dragPreviewBitmap = dragBmp,
                    sliders = overrideSliders ?: state.sliders,
                    isSliderDragging = false,
                    exifInfo = exif,
                    isExactSourceMatch = isExact,
                    generativeState = GenerativeFilmUiState.Idle,
                    showGenerativeOutput = false,
                    sceneAiNote = null,
                    sceneAiError = null,
                    statusBanner = overrideBanner ?: if (isExact) {
                        "EXIF Cocok: ${matchedSource.profileName} • ${exif.subLens.shortTag} (${caps.computeTier.badgeLabel})$queueBadge"
                    } else {
                        "Sumber terdeteksi: ${exif.displaySourceLabel} (${exif.subLens.shortTag})$queueBadge. Kalibrasi di DNA Lab untuk presisi penuh."
                    }
                )
            }
            if (openEditorTab) {
                _currentTab.value = AppTab.DARKROOM_EDITOR
            }
            schedulePreviewRender(immediate = true)
        }
    }

    private fun createDragPreviewBitmap(source: Bitmap, maxEdgePx: Int): Bitmap {
        val (dstW, dstH) = computeDownscaledDimensions(source.width, source.height, maxEdgePx)
        if (dstW == source.width && dstH == source.height) return source
        return Bitmap.createScaledBitmap(source, dstW, dstH, true)
    }

    private fun emitPreviewTrigger(mode: PreviewRenderMode) {
        previewTriggerFlow.value = PreviewRenderTrigger(
            sequence = previewSequence.incrementAndGet(),
            mode = mode
        )
    }

    private fun schedulePreviewRender(immediate: Boolean) {
        emitPreviewTrigger(
            if (immediate) PreviewRenderMode.IMMEDIATE_SHARP else PreviewRenderMode.SLIDER_RELEASE_SETTLE
        )
    }

    private suspend fun renderEditorPreviewPass(useDragResolution: Boolean) = previewRenderMutex.withLock {
        val stateSnapshot = _editorState.value
        val sharpOrig = stateSnapshot.originalPreviewBitmap ?: return@withLock
        val inputBmp = if (useDragResolution) {
            stateSnapshot.dragPreviewBitmap ?: sharpOrig
        } else {
            sharpOrig
        }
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
        try {
            val latestState = _editorState.value
            val sliders = latestState.sliders
            val exif = latestState.exifInfo
            val aspectCrop = latestState.editorAspectCrop
            val taste = personalTaste.value

            val outBmp = SixStageOpticalEngine.processBitmap(
                input = inputBmp,
                sourceDna = src,
                targetDna = tgt,
                sliders = sliders,
                exifInfo = exif,
                personalTaste = taste,
                aspectCrop = aspectCrop,
                includeExhibitionFrame = sliders.opticalFrameStamp,
                capabilities = caps
            )
            val compBeforeBmp = SixStageOpticalEngine.prepareComparisonBeforeBitmap(
                input = inputBmp,
                targetDna = tgt,
                exifInfo = exif,
                aspectCrop = aspectCrop,
                includeExhibitionFrame = sliders.opticalFrameStamp,
                preferDisplayP3 = caps.supportsWideColorGamutP3
            )
            val (hr, hg, hb) = OklabAndStatsAnalyzer.computeFastRgbHistogram(outBmp)

            _editorState.update {
                it.copy(
                    renderedPreviewBitmap = outBmp,
                    comparisonOriginalBitmap = compBeforeBmp,
                    isRenderingPreview = false,
                    histR = hr,
                    histG = hg,
                    histB = hb
                )
            }
        } finally {
            _editorState.update {
                if (it.isRenderingPreview) it.copy(isRenderingPreview = false) else it
            }
        }
    }

    private fun refineBatchSubLensClassification(
        items: List<Pair<Uri, ExifInspectionResult>>
    ): List<Pair<Uri, ExifInspectionResult>> {
        val mainSample = items.firstOrNull {
            it.second.subLens == SubLensCategory.MAIN_WIDE && it.second.rawFocalLengthMm > 0f
        }?.second ?: return items

        return items.map { (uri, exif) ->
            if (exif.focalLength35mm in 42..65 || exif.digitalZoomRatio >= 1.75f) {
                val refined = ExifAndVaultManager.classifySubLens(
                    focal35mm = exif.focalLength35mm,
                    rawFocalMm = exif.rawFocalLengthMm,
                    fNumber = exif.fNumber,
                    imageWidthPx = exif.imageWidthPx,
                    imageHeightPx = exif.imageHeightPx,
                    mainBaselineFocalMm = mainSample.rawFocalLengthMm,
                    mainBaselineFNumber = mainSample.fNumber,
                    digitalZoomRatio = exif.digitalZoomRatio
                )
                uri to exif.copy(subLens = refined)
            } else {
                uri to exif
            }
        }
    }

    fun cancelCalibrationBatch() {
        calibrationJob?.cancel()
        calibrationJob = null
        _calibrationState.value = CalibrationUiState.Idle
    }

    fun inspectGallerySamplesForSourceDna(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        calibrationJob?.cancel()
        calibrationJob = viewModelScope.launch {
            try {
                val totalSelected = uris.size
                _calibrationState.value = CalibrationUiState.Running(
                    stepMessage = "Memindai EXIF, higienitas sampel & sub-lensa (0 / $totalSelected)...",
                    processedCount = 0,
                    totalCount = totalSelected
                )

                var skippedGradedCount = 0
                var skippedNoExifCount = 0

                val groups = withContext(Dispatchers.IO) {
                    val validInspected = ArrayList<Pair<Uri, ExifInspectionResult>>(totalSelected)
                    uris.forEachIndexed { idx, uri ->
                        ensureActive()
                        val exif = ExifAndVaultManager.inspectUri(ctx, uri)
                        when (GColorLabRepository.validateSourceCalibrationSample(exif, allowInternalCapture = false)) {
                            GColorLabRepository.SourceSampleVerdict.ACCEPTED -> {
                                validInspected.add(uri to exif)
                            }
                            GColorLabRepository.SourceSampleVerdict.REJECTED_GCOLORLAB_GRADED -> {
                                skippedGradedCount++
                            }
                            GColorLabRepository.SourceSampleVerdict.REJECTED_MISSING_CAMERA_EXIF -> {
                                skippedNoExifCount++
                            }
                        }
                        _calibrationState.value = CalibrationUiState.Running(
                            stepMessage = "Memindai EXIF sampel ${idx + 1} / $totalSelected • ${exif.displaySourceLabel} (${exif.subLens.shortTag})...",
                            processedCount = idx + 1,
                            totalCount = totalSelected
                        )
                    }
                    validInspected.groupBy { it.second.exifSignatureKey }.map { (sig, list) ->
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
                }

                if (groups.isEmpty()) {
                    _detectedSampleGroups.value = emptyList()
                    val reason = buildString {
                        append("Semua sampel ditolak demi menjaga kemurnian Sensor DNA: ")
                        if (skippedGradedCount > 0) {
                            append("$skippedGradedCount berkas sudah di-grade oleh G-ColorLab (mencegah feedback loop). ")
                        }
                        if (skippedNoExifCount > 0) {
                            append("$skippedNoExifCount berkas tanpa EXIF kamera asli (screenshot/unduhan chat).")
                        }
                    }.trim()
                    _calibrationState.value = CalibrationUiState.Error(reason)
                    return@launch
                }

                val hygieneNote = if (skippedGradedCount + skippedNoExifCount > 0) {
                    "Filter Higienitas DNA melewati ${skippedGradedCount + skippedNoExifCount} berkas non-kamera/hasil edit G-ColorLab."
                } else {
                    null
                }

                _detectedSampleGroups.value = groups
                runSequentialSourceGroupsCalibration(groups, extraHygieneWarning = hygieneNote)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Batch EXIF inspection/calibration failed", e)
                _calibrationState.value = CalibrationUiState.Error(
                    e.localizedMessage ?: "Gagal memproses batch sampel sensor."
                )
            }
        }
    }

    fun calibrateSourceGroup(group: SampleCameraGroup) {
        calibrationJob?.cancel()
        calibrationJob = viewModelScope.launch {
            try {
                runSequentialSourceGroupsCalibration(listOf(group))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Source calibration failed", e)
                _calibrationState.value = CalibrationUiState.Error(e.localizedMessage ?: "Kalibrasi sensor gagal.")
            }
        }
    }

    private suspend fun runSequentialSourceGroupsCalibration(
        groups: List<SampleCameraGroup>,
        extraHygieneWarning: String? = null
    ) {
        if (groups.isEmpty()) return
        val ctx = getApplication<Application>()
        val grandTotalPhotos = groups.sumOf { it.uris.size }.coerceAtLeast(1)
        var globalProcessed = 0
        val completedProfiles = mutableListOf<SourceSensorDnaEntity>()
        val aiWarnings = mutableListOf<String>()
        if (!extraHygieneWarning.isNullOrBlank()) {
            aiWarnings.add(extraHygieneWarning)
        }

        for ((groupIndex, group) in groups.withIndex()) {
            val groupPrefix = if (groups.size > 1) {
                "[Grup ${groupIndex + 1}/${groups.size}: ${group.displayLabel}] "
            } else {
                ""
            }

            data class StreamedSourceSample(
                val uri: Uri,
                val exif: ExifInspectionResult,
                val stats: ImageOpticalStats
            )

            val streamedSamples = withContext(Dispatchers.Default) {
                val inspectedBatch = refineBatchSubLensClassification(
                    group.uris.map { uri ->
                        ensureActive()
                        uri to ExifAndVaultManager.inspectUri(
                            ctx,
                            uri,
                            forceInternalPipeline = group.isInternalPipeline
                        )
                    }
                )
                val analyzed = ArrayList<StreamedSourceSample>(inspectedBatch.size)
                inspectedBatch.forEach { (uri, exif) ->
                    ensureActive()
                    globalProcessed++
                    _calibrationState.value = CalibrationUiState.Running(
                        stepMessage = "${groupPrefix}Menganalisis sampel $globalProcessed / $grandTotalPhotos • Membaca EXIF, Lensa (${exif.subLens.shortTag}) & Oklab...",
                        processedCount = globalProcessed,
                        totalCount = grandTotalPhotos
                    )
                    val subsampledBmp = ExifAndVaultManager.loadOrientedBitmap(ctx, uri, maxDimension = 896)
                    if (subsampledBmp != null) {
                        try {
                            val st = OklabAndStatsAnalyzer.analyzeBitmap(subsampledBmp)
                            analyzed.add(StreamedSourceSample(uri, exif, st))
                        } finally {
                            if (!subsampledBmp.isRecycled) {
                                subsampledBmp.recycle()
                            }
                        }
                    }
                }
                analyzed
            }

            if (streamedSamples.isEmpty()) {
                continue
            }

            val existingCount = withContext(Dispatchers.IO) {
                val ex = if (group.isInternalPipeline) {
                    database.dao().findInternalCameraProfile()
                } else {
                    database.dao().findSourceBySignature(group.signatureKey)
                }
                ex?.sampleCount ?: 0
            }

            val indexedTelemetry = streamedSamples.mapIndexed { idx, s ->
                IndexedSampleTelemetry(
                    sampleIndex = idx,
                    subLens = s.exif.subLens,
                    lighting = s.exif.detectedLighting,
                    stats = s.stats
                )
            }
            val batchSummary = BatchCalibrationAggregator.selectStratifiedMedoids(
                samples = indexedTelemetry,
                maxMedoids = BatchCalibrationAggregator.MAX_AI_MEDOID_IMAGES,
                priorSampleCount = existingCount,
                hasAiDistillation = true
            )

            _calibrationState.value = CalibrationUiState.Running(
                stepMessage = "${groupPrefix}Menyuling ${batchSummary.selectedMedoidIndices.size} medoid representatif (dari ${streamedSamples.size} foto) via Gemini AI...",
                processedCount = globalProcessed,
                totalCount = grandTotalPhotos
            )

            val medoidBitmaps = mutableListOf<Bitmap>()
            val aiDistilled = try {
                withContext(Dispatchers.IO) {
                    for (medoidIdx in batchSummary.selectedMedoidIndices) {
                        ensureActive()
                        val medoidUri = streamedSamples[medoidIdx].uri
                        ExifAndVaultManager.loadOrientedBitmap(ctx, medoidUri, maxDimension = 640)?.let {
                            medoidBitmaps.add(it)
                        }
                    }
                }
                aiService.distillSourceSensorDna(
                    sampleBitmaps = medoidBitmaps,
                    cameraLabel = group.displayLabel,
                    localStatsSummary = batchSummary.telemetryPromptText
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI distillation warning during source batch calibration", e)
                aiWarnings.add(
                    "${group.displayLabel}: distilasi AI dilewati (${e.localizedMessage ?: "offline/gangguan"}), 100% statistik fisik Oklab 12-pita disimpan."
                )
                null
            } finally {
                medoidBitmaps.forEach { if (!it.isRecycled) it.recycle() }
            }

            val statPairs = streamedSamples.map { it.exif to it.stats }
            val savedProfile = withContext(Dispatchers.IO) {
                val merged = repository.mergeSourceCalibrationBatch(
                    signatureKey = group.signatureKey,
                    displayLabel = group.displayLabel,
                    isInternalPipeline = group.isInternalPipeline,
                    sampleStats = statPairs,
                    aiResult = aiDistilled
                )
                repository.setActiveSource(merged.id)
                merged
            }

            completedProfiles.add(savedProfile)
            _selectedSourceId.value = savedProfile.id
            _detectedSampleGroups.update { list -> list.filterNot { it.signatureKey == group.signatureKey } }
        }

        if (completedProfiles.isEmpty()) {
            _calibrationState.value = CalibrationUiState.Error("Gagal membaca piksel foto sampel.")
            return
        }

        val successMessage = if (completedProfiles.size == 1) {
            val p = completedProfiles.first()
            "${p.profileName} diperbarui! Total kumulatif ${p.sampleCount} sampel • Skor Presisi ${p.maturityScore}%."
        } else {
            val details = completedProfiles.joinToString(" • ") {
                "${it.profileName} (${it.sampleCount} sampel, Presisi ${it.maturityScore}%)"
            }
            "Auto-Grouping selesai (${completedProfiles.size} pipeline kamera terpisah): $details"
        }

        _calibrationState.value = CalibrationUiState.Success(
            message = successMessage,
            aiWarning = aiWarnings.distinct().joinToString(" | ").ifBlank { null }
        )
        schedulePreviewRender(immediate = true)
    }

    fun calibrateTargetCameraReferences(
        uris: List<Uri>,
        brand: CameraBrandSystem,
        customName: String,
        enrichTargetId: String?
    ) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        calibrationJob?.cancel()
        calibrationJob = viewModelScope.launch {
            val totalRefs = uris.size
            _calibrationState.value = CalibrationUiState.Running(
                stepMessage = "Memeriksa higienitas & mengekstrak Oklab ter-regularisasi (0 / $totalRefs foto ${brand.displayName})...",
                processedCount = 0,
                totalCount = totalRefs
            )
            try {
                var skippedSelfGraded = 0
                val analyzedPairs = withContext(Dispatchers.Default) {
                    val list = ArrayList<Pair<Uri, ImageOpticalStats>>(totalRefs)
                    uris.forEachIndexed { idx, uri ->
                        ensureActive()
                        val exif = ExifAndVaultManager.inspectUri(ctx, uri)
                        if (!GColorLabRepository.validateTargetReferenceSample(exif)) {
                            skippedSelfGraded++
                            return@forEachIndexed
                        }
                        _calibrationState.value = CalibrationUiState.Running(
                            stepMessage = "Menganalisis referensi ${idx + 1} / $totalRefs • Oklab & Cross-Talk 12-Pita (${brand.displayName})...",
                            processedCount = idx + 1,
                            totalCount = totalRefs
                        )
                        val subsampledBmp = ExifAndVaultManager.loadOrientedBitmap(ctx, uri, maxDimension = 896)
                        if (subsampledBmp != null) {
                            try {
                                list.add(uri to OklabAndStatsAnalyzer.analyzeBitmap(subsampledBmp))
                            } finally {
                                if (!subsampledBmp.isRecycled) {
                                    subsampledBmp.recycle()
                                }
                            }
                        }
                    }
                    list
                }

                if (analyzedPairs.isEmpty()) {
                    val errMsg = if (skippedSelfGraded > 0) {
                        "Semua sampel referensi ditolak ($skippedSelfGraded berkas merupakan hasil ekspor G-ColorLab sendiri). Gunakan foto asli dari kamera/film referensi."
                    } else {
                        "Tidak dapat membaca foto referensi."
                    }
                    _calibrationState.value = CalibrationUiState.Error(errMsg)
                    return@launch
                }

                val statsList = analyzedPairs.map { it.second }
                val batchSummary = BatchCalibrationAggregator.selectTargetReferenceMedoids(
                    statsList = statsList,
                    maxMedoids = BatchCalibrationAggregator.MAX_AI_MEDOID_IMAGES
                )

                _calibrationState.value = CalibrationUiState.Running(
                    stepMessage = "Menyuling ${batchSummary.selectedMedoidIndices.size} medoid adegan (dari ${statsList.size} referensi ${brand.displayName}) via Gemini AI...",
                    processedCount = totalRefs,
                    totalCount = totalRefs
                )

                val medoidBmps = mutableListOf<Bitmap>()
                val warnings = mutableListOf<String>()
                if (skippedSelfGraded > 0) {
                    warnings.add("Filter Higienitas Target menolak $skippedSelfGraded foto hasil ekspor G-ColorLab.")
                }
                val aiTarget = try {
                    withContext(Dispatchers.IO) {
                        for (medoidIdx in batchSummary.selectedMedoidIndices) {
                            ensureActive()
                            val medoidUri = analyzedPairs[medoidIdx].first
                            ExifAndVaultManager.loadOrientedBitmap(ctx, medoidUri, maxDimension = 640)?.let {
                                medoidBmps.add(it)
                            }
                        }
                    }
                    aiService.distillTargetCameraReference(
                        referenceBitmaps = medoidBmps,
                        brandSystem = brand,
                        localStats = statsList,
                        aggregatedTelemetrySummary = batchSummary.telemetryPromptText
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Target AI distillation warning", e)
                    warnings.add("Analisis AI dilewati (${e.localizedMessage ?: "gangguan jaringan"}); ekstraksi matriks Oklab 12-pita dari ${statsList.size} foto berhasil disimpan.")
                    null
                } finally {
                    medoidBmps.forEach { if (!it.isRecycled) it.recycle() }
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

                val minL = statsList.minOf { it.oklabMeanL }
                val maxL = statsList.maxOf { it.oklabMeanL }
                val spreadTag = String.format(Locale.US, "Rentang Luminansi %.2f–%.2f", minL, maxL)

                selectTargetProfile(savedTarget)
                _calibrationState.value = CalibrationUiState.Success(
                    message = "Target DNA '${savedTarget.name}' siap digunakan (${savedTarget.referenceSampleCount} sampel referensi kumulatif • $spreadTag)!",
                    aiWarning = warnings.joinToString(" | ").ifBlank { null }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Target reference extraction failed", e)
                _calibrationState.value = CalibrationUiState.Error(e.localizedMessage ?: "Ekstraksi kamera referensi gagal.")
            }
        }
    }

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
                val safeIso = lensMeta.iso.coerceIn(25, 25600)
                val exif = ExifInspectionResult(
                    make = (android.os.Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() },
                    model = android.os.Build.MODEL ?: "Device",
                    software = "G-ColorLab Locked-ISP",
                    exifSignatureKey = CuratedCameraProfiles.INTERNAL_PIPELINE_KEY,
                    displaySourceLabel = "Kamera Internal G-ColorLab",
                    focalLength35mm = lensMeta.focal35mm,
                    subLens = subLens,
                    fNumber = lensMeta.fNumber,
                    iso = safeIso,
                    shutterSpeed = lensMeta.shutterSpeed.ifBlank { "1/160s" },
                    detectedLighting = classifyLiveCaptureLighting(safeIso),
                    isInternalLockedPipeline = true,
                    rawFocalLengthMm = lensMeta.rawFocalMm,
                    rawExposureTimeSec = lensMeta.rawExposureTimeSec.ifBlank { "0.00625" },
                    imageWidthPx = rawCapturedBitmap.width,
                    imageHeightPx = rawCapturedBitmap.height,
                    hasRawCameraMakeOrModel = true,
                    digitalZoomRatio = if (subLens == SubLensCategory.INSENSOR_CROP_2X) 2.0f else 1.0f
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
                                "LiveShot Lens=%s(%dmm f/%.2f ISO%d %s) OklabMeanL=%.2f, HF=%.2f, HaloOvershoot=%.2f, MicroVarDeficit=%.2f",
                                subLens.name,
                                lensMeta.focal35mm,
                                lensMeta.fNumber,
                                safeIso,
                                exif.shutterSpeed,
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
                            displayLabel = "Kamera Internal G-ColorLab",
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
                    val jpegQualityInt = _exportJpegQuality.value.quality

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
                            preferWideGamutP3 = caps.supportsWideColorGamutP3,
                            jpegQuality = jpegQualityInt
                        )
                        if (u != null) {
                            repository.recordUserTasteAndHistory(
                                outputUri = u.toString(),
                                sourceProfile = src,
                                targetProfile = tgt,
                                exifInfo = exif,
                                sliders = sliders,
                                sourceInputUri = ""
                            )
                        }
                        u
                    }
                    if (masterBmp !== rawCapturedBitmap && !masterBmp.isRecycled) {
                        masterBmp.recycle()
                    }

                    if (outUri != null) {
                        _cameraFeedback.value = "Tersimpan (${tgt.name} • ${lensMeta.focal35mm}mm ${lensMeta.zoomLabel} • ${aspect.label} • JPEG ${jpegQualityInt}%)!"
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
        val state = _editorState.value
        // Always feed unframed optical image to Gemini so white exhibition borders aren't hallucinated or doubled
        val orig = state.originalPreviewBitmap ?: return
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
                val cleanBase = state.editorAspectCrop?.let { SixStageOpticalEngine.cropToAspect(orig, it) } ?: orig
                val genBmp = try {
                    aiService.renderGenerativeOpticalFilm(cleanBase, tgt, extraHint)
                } finally {
                    if (cleanBase !== orig && !cleanBase.isRecycled) cleanBase.recycle()
                }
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
                            "Batas kuota gambar generatif tercapai. Engine 6-Lapis tetap aktif 100%."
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
            _editorState.update { it.copy(statusBanner = "Resep '${saved.name}' (beserta opsi bingkai & taste) tersimpan permanen!") }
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
                val jpegQualityInt = _exportJpegQuality.value.quality

                val (outUri, exportedDims) = withContext(Dispatchers.IO) {
                    val genState = state.generativeState
                    var createdMaster = false
                    val finalBmp = if (state.showGenerativeOutput && genState is GenerativeFilmUiState.Success) {
                        if (state.sliders.opticalFrameStamp) {
                            createdMaster = true
                            SixStageOpticalEngine.renderExhibitionOpticalFrame(
                                photo = genState.bitmap,
                                targetDna = tgt,
                                exifInfo = state.exifInfo,
                                preferDisplayP3 = caps.supportsWideColorGamutP3,
                                recyclePhoto = false
                            )
                        } else {
                            genState.bitmap
                        }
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
                            aspectCrop = state.editorAspectCrop,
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
                        preferWideGamutP3 = caps.supportsWideColorGamutP3,
                        jpegQuality = jpegQualityInt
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
                            sliders = state.sliders,
                            sourceInputUri = state.sourceUri?.toString().orEmpty()
                        )
                    }
                    savedUri to dimsLabel
                }

                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = if (outUri != null) {
                            "Master JPEG ${jpegQualityInt}% ($exportedDims • ${caps.computeTier.badgeLabel}) tersimpan ke Galeri + EXIF utuh!"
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

    fun cancelBatchExport() {
        batchExportJob?.cancel()
        batchExportJob = null
        _editorState.update {
            it.copy(
                isBatchExporting = false,
                statusBanner = "Batch ekspor dihentikan (${it.batchExportCompleted}/${it.batchExportTotal} foto telah tersimpan)."
            )
        }
    }

    fun exportBatchQueueToGallery() {
        val ctx = getApplication<Application>()
        val stateSnapshot = _editorState.value
        val queue = stateSnapshot.sessionQueueUris
        if (queue.isEmpty() || stateSnapshot.isBatchExporting) return

        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()
        val sliders = stateSnapshot.sliders
        val aspectCrop = stateSnapshot.editorAspectCrop

        batchExportJob?.cancel()
        batchExportJob = viewModelScope.launch {
            _editorState.update {
                it.copy(
                    isBatchExporting = true,
                    batchExportCompleted = 0,
                    batchExportTotal = queue.size,
                    statusBanner = "Menjalankan Batch Export ${tgt.name} (0 / ${queue.size})..."
                )
            }
            var savedCount = 0
            try {
                val caps = withContext(Dispatchers.Default) { resolveCapabilitiesSync() }
                val maxExportEdge = caps.computeTier.maxExportEdgePx
                val jpegQualityInt = _exportJpegQuality.value.quality

                withContext(Dispatchers.IO) {
                    queue.forEachIndexed { idx, uri ->
                        ensureActive()
                        val itemExif = ExifAndVaultManager.inspectUri(ctx, uri)
                        val (matchedSrc, _) = repository.matchOrRecommendSourceProfile(itemExif)

                        val fullInput = ExifAndVaultManager.loadOrientedBitmap(
                            context = ctx,
                            uri = uri,
                            maxDimension = maxExportEdge,
                            preferWideGamutP3 = caps.supportsWideColorGamutP3
                        )
                        if (fullInput != null) {
                            val processed: Bitmap = try {
                                withContext(Dispatchers.Default) {
                                    SixStageOpticalEngine.processBitmap(
                                        input = fullInput,
                                        sourceDna = matchedSrc,
                                        targetDna = tgt,
                                        sliders = sliders,
                                        exifInfo = itemExif,
                                        personalTaste = personalTaste.value,
                                        aspectCrop = aspectCrop,
                                        includeExhibitionFrame = sliders.opticalFrameStamp,
                                        capabilities = caps
                                    )
                                }
                            } finally {
                                if (!fullInput.isRecycled) fullInput.recycle()
                            }

                            try {
                                val savedUri = ExifAndVaultManager.saveMasterJpegToGallery(
                                    context = ctx,
                                    bitmap = processed,
                                    targetProfileName = tgt.name,
                                    exifInfo = itemExif,
                                    isInternalCapture = itemExif.isInternalLockedPipeline,
                                    preferWideGamutP3 = caps.supportsWideColorGamutP3,
                                    jpegQuality = jpegQualityInt
                                )
                                if (savedUri != null) {
                                    savedCount++
                                    repository.recordUserTasteAndHistory(
                                        outputUri = savedUri.toString(),
                                        sourceProfile = matchedSrc,
                                        targetProfile = tgt,
                                        exifInfo = itemExif,
                                        sliders = sliders,
                                        sourceInputUri = uri.toString()
                                    )
                                }
                            } finally {
                                if (!processed.isRecycled) processed.recycle()
                            }
                        }

                        _editorState.update {
                            it.copy(
                                batchExportCompleted = idx + 1,
                                statusBanner = "Batch Export ${tgt.name}: ${idx + 1} / ${queue.size} selesai..."
                            )
                        }
                    }
                }

                _editorState.update {
                    it.copy(
                        isBatchExporting = false,
                        statusBanner = "Batch Export selesai: $savedCount / ${queue.size} Master JPEG ${jpegQualityInt}% (${tgt.name}) tersimpan di Galeri!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Batch export failed", e)
                _editorState.update {
                    it.copy(
                        isBatchExporting = false,
                        statusBanner = "Batch ekspor terhenti ($savedCount/${queue.size} tersimpan): ${e.localizedMessage}"
                    )
                }
            }
        }
    }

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
                val maxBytes = 2 * 1024 * 1024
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

    fun showExternalShareRejectedWarning() {
        _currentTab.value = AppTab.DARKROOM_EDITOR
        _editorState.update {
            it.copy(
                statusBanner = "Kiriman ditolak: hanya URI gambar eksternal berskema content:// yang diizinkan."
            )
        }
    }

    fun exportCubeLutToUri(uri: Uri) {
        val ctx = getApplication<Application>()
        val state = _editorState.value
        val mode = _lutExportMode.value
        val src = sourceProfiles.value.firstOrNull { it.id == _selectedSourceId.value }
            ?: CuratedCameraProfiles.createInitialInternalSourceProfile()
        val tgt = targetProfiles.value.firstOrNull { it.id == _selectedTargetId.value }
            ?: CuratedCameraProfiles.builtInTargetProfiles().first()

        viewModelScope.launch {
            _editorState.update { it.copy(isExportingMaster = true) }
            try {
                withContext(Dispatchers.IO) {
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Tidak dapat membuka berkas tujuan .cube.")
                    out.use { stream ->
                        CubeLutExporter.writeCubeLutToStream(
                            outputStream = stream,
                            sourceDna = src,
                            targetDna = tgt,
                            sliders = state.sliders,
                            exifInfo = null,
                            personalTaste = personalTaste.value,
                            gridSize = CubeLutExporter.DEFAULT_LUT_GRID_SIZE,
                            lutMode = mode
                        )
                    }
                }
                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = "3D LUT 33×33×33 (.cube • ${mode.shortLabel}) untuk '${tgt.name}' berhasil disimpan!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "3D LUT .cube export failed", e)
                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = "Gagal mengekspor 3D LUT (.cube): ${e.localizedMessage}"
                    )
                }
            }
        }
    }

    fun exportPanoramaCarouselToGallery() {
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
                val jpegQualityInt = _exportJpegQuality.value.quality

                val savedUris = withContext(Dispatchers.IO) {
                    val fullResInput = state.sourceUri?.let {
                        ExifAndVaultManager.loadOrientedBitmap(
                            context = ctx,
                            uri = it,
                            maxDimension = maxExportEdge,
                            preferWideGamutP3 = caps.supportsWideColorGamutP3
                        )
                    } ?: state.originalPreviewBitmap ?: return@withContext emptyList()

                    val inputAspect = fullResInput.width.toFloat() / fullResInput.height.toFloat().coerceAtLeast(1f)
                    val panoAspectCrop = if (inputAspect < 1.65f) CameraAspectMode.XPAN_65_24 else null

                    val panoBmp: Bitmap = try {
                        withContext(Dispatchers.Default) {
                            SixStageOpticalEngine.processBitmap(
                                input = fullResInput,
                                sourceDna = src,
                                targetDna = tgt,
                                sliders = state.sliders,
                                exifInfo = state.exifInfo,
                                personalTaste = personalTaste.value,
                                aspectCrop = panoAspectCrop,
                                includeExhibitionFrame = false,
                                capabilities = caps
                            )
                        }
                    } finally {
                        if (fullResInput !== state.originalPreviewBitmap && !fullResInput.isRecycled) {
                            fullResInput.recycle()
                        }
                    }

                    try {
                        val uris = PanoramaCarouselExporter.exportCarouselToGallery(
                            context = ctx,
                            gradedPanorama = panoBmp,
                            targetProfileName = tgt.name,
                            exifInfo = state.exifInfo,
                            preferWideGamutP3 = caps.supportsWideColorGamutP3,
                            jpegQuality = jpegQualityInt
                        )
                        uris.firstOrNull()?.let { firstUri ->
                            repository.recordUserTasteAndHistory(
                                outputUri = firstUri.toString(),
                                sourceProfile = src,
                                targetProfile = tgt,
                                exifInfo = state.exifInfo,
                                sliders = state.sliders,
                                sourceInputUri = state.sourceUri?.toString().orEmpty()
                            )
                        }
                        uris
                    } finally {
                        if (panoBmp !== state.renderedPreviewBitmap && !panoBmp.isRecycled) {
                            panoBmp.recycle()
                        }
                    }
                }

                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = if (savedUris.size >= 3) {
                            "Carousel Panorama XPan (${savedUris.size - 1} slide 4:5 mulus + 1 bingkai penuh Obsidian Matte) tersimpan di Galeri!"
                        } else {
                            "Gagal mengekspor Carousel Panorama ke Galeri."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Panorama carousel export failed", e)
                _editorState.update {
                    it.copy(
                        isExportingMaster = false,
                        statusBanner = "Ekspor Carousel Panorama gagal: ${e.localizedMessage}"
                    )
                }
            }
        }
    }

    fun createCustomTargetProfileSlot(
        name: String,
        brand: CameraBrandSystem,
        texture: SensorTextureType,
        isMonochrome: Boolean,
        onCreated: ((TargetCameraDnaEntity) -> Unit)? = null
    ) {
        viewModelScope.launch {
            val slot = withContext(Dispatchers.IO) {
                repository.createEmptyCustomTargetSlot(
                    name = name,
                    brandSystem = brand,
                    textureType = texture,
                    isMonochrome = isMonochrome
                )
            }
            selectTargetProfile(slot)
            _calibrationState.value = CalibrationUiState.Success(
                message = "Profil baru '${slot.name}' dibuat (0 sampel). Pilih foto referensi untuk melatih 100% empiris!"
            )
            onCreated?.invoke(slot)
        }
    }

    fun deleteCustomTarget(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteCustomTarget(id)
            if (_selectedTargetId.value == id) {
                val fallback = database.dao().getAllTargetProfilesOnce().firstOrNull()
                _selectedTargetId.value = fallback?.id ?: "leica_m11_classic"
                schedulePreviewRender(immediate = true)
            }
            _calibrationState.value = CalibrationUiState.Success(
                message = "Profil kamera/resep kustom berhasil dihapus."
            )
        }
    }

    fun deleteExternalSourceProfile(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteExternalSource(id)
            val remaining = database.dao().getAllSourceProfilesOnce()
            if (_selectedSourceId.value == id) {
                val nextActive = remaining.firstOrNull { it.isActiveDefault } ?: remaining.firstOrNull()
                if (nextActive != null) {
                    _selectedSourceId.value = nextActive.id
                    repository.setActiveSource(nextActive.id)
                }
                schedulePreviewRender(immediate = true)
            }
            _calibrationState.value = CalibrationUiState.Success(
                message = "Profil kamera eksternal berhasil dihapus."
            )
        }
    }

    fun resetTargetProfileToFactory(id: String) {
        viewModelScope.launch {
            val reset = withContext(Dispatchers.IO) {
                repository.resetTargetProfileToFactory(id)
            } ?: return@launch
            if (_selectedTargetId.value == id) {
                selectTargetProfile(reset)
            } else {
                schedulePreviewRender(immediate = true)
            }
            _calibrationState.value = CalibrationUiState.Success(
                message = "Profil '${reset.name}' dikembalikan ke kalibrasi pabrik (0 sampel empiris)."
            )
        }
    }

    fun resetSourceProfileToFactory(id: Long) {
        viewModelScope.launch {
            val reset = withContext(Dispatchers.IO) {
                repository.resetSourceProfileToFactory(id)
            } ?: return@launch
            schedulePreviewRender(immediate = true)
            _calibrationState.value = CalibrationUiState.Success(
                message = "Profil '${reset.profileName}' direset ke kalibrasi awal (0 sampel empiris)."
            )
        }
    }

    private fun createOpticalTestReferenceScene(): Bitmap {
        val w = 1280
        val h = 854
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        p.shader = LinearGradient(
            0f, 0f, 0f, h * 0.62f,
            intArrayOf(Color.rgb(34, 88, 168), Color.rgb(92, 146, 204), Color.rgb(238, 196, 152)),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h * 0.62f, p)

        p.shader = null
        p.color = Color.rgb(26, 30, 36)
        canvas.drawRect(0f, h * 0.55f, w.toFloat(), h.toFloat(), p)

        p.shader = RadialGradient(
            w * 0.22f, h * 0.64f, w * 0.24f,
            Color.rgb(62, 148, 68), Color.rgb(22, 64, 32), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.22f, h * 0.64f, w * 0.22f, p)

        p.shader = LinearGradient(
            w * 0.66f, h * 0.32f, w.toFloat(), h * 0.88f,
            Color.rgb(198, 58, 46), Color.rgb(88, 26, 24), Shader.TileMode.CLAMP
        )
        canvas.drawRect(w * 0.68f, h * 0.34f, w * 0.96f, h * 0.88f, p)

        p.shader = RadialGradient(
            w * 0.46f, h * 0.48f, w * 0.16f,
            intArrayOf(Color.rgb(236, 186, 154), Color.rgb(194, 134, 102), Color.rgb(98, 60, 44)),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.48f, h * 0.52f, w * 0.145f, p)

        p.shader = RadialGradient(
            w * 0.78f, h * 0.22f, w * 0.08f,
            intArrayOf(Color.rgb(255, 252, 244), Color.rgb(255, 214, 145), Color.TRANSPARENT),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(w * 0.78f, h * 0.22f, w * 0.08f, p)

        p.shader = null
        val patchColors = intArrayOf(
            Color.rgb(194, 150, 130),
            Color.rgb(115, 82, 68),
            Color.rgb(87, 108, 67),
            Color.rgb(194, 54, 48),
            Color.rgb(231, 199, 31),
            Color.rgb(46, 68, 156)
        )
        val pw = w / patchColors.size.toFloat()
        patchColors.forEachIndexed { idx, col ->
            p.color = col
            canvas.drawRect(idx * pw, h * 0.91f, (idx + 1) * pw, h.toFloat(), p)
        }
        return bmp
    }
}
