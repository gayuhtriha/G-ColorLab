package com.example

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.engine.ShareIntentValidator
import com.example.engine.VolumeShutterController
import com.example.firebase.configureAppCheck
import com.example.ui.screens.DarkroomEditorScreen
import com.example.ui.screens.DnaLabScreen
import com.example.ui.screens.LockedIspCameraScreen
import com.example.ui.screens.StudioHubScreen
import com.example.ui.theme.GColorLabTheme
import com.example.viewmodel.AppTab
import com.example.viewmodel.GColorLabViewModel

class MainActivity : ComponentActivity() {

    companion object {
        private const val KEY_LAST_HANDLED_SHARE_SIGNATURE = "gcolorlab_last_handled_share_signature"
    }

    private val appViewModel: GColorLabViewModel by viewModels()
    private var lastHandledShareSignature: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        configureAppCheck(this, intent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26WindowColorModeHelper.enableWideGamutIfSupported(
                window,
                resources.configuration.isScreenWideColorGamut
            )
        }

        lastHandledShareSignature = savedInstanceState?.getString(KEY_LAST_HANDLED_SHARE_SIGNATURE)
        if (savedInstanceState == null) {
            handleIncomingExternalIntent(intent)
        }

        enableEdgeToEdge()

        setContent {
            GColorLabTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    GColorLabRootApp(viewModel = appViewModel)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lastHandledShareSignature?.let { sig ->
            outState.putString(KEY_LAST_HANDLED_SHARE_SIGNATURE, sig)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingExternalIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && VolumeShutterController.handleKeyEvent(event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && VolumeShutterController.handleKeyEvent(event)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun handleIncomingExternalIntent(incoming: Intent?) {
        if (incoming == null) return
        when (incoming.action) {
            VolumeShutterController.ACTION_OPEN_LOCKED_CAMERA -> {
                appViewModel.selectTab(AppTab.LIVE_CAMERA)
            }
            VolumeShutterController.ACTION_OPEN_DARKROOM -> {
                appViewModel.selectTab(AppTab.DARKROOM_EDITOR)
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val safeUris = ShareIntentValidator.extractSafeSharedImageUris(
                    context = this,
                    intent = incoming,
                    maxItems = ShareIntentValidator.MAX_SHARED_IMAGE_URIS
                )
                val shareSig = "${incoming.action}:${incoming.type}:${safeUris.joinToString("|")}"
                if (shareSig == lastHandledShareSignature && safeUris.isNotEmpty()) {
                    return
                }
                lastHandledShareSignature = shareSig
                if (safeUris.isNotEmpty()) {
                    appViewModel.loadPhotosIntoEditor(safeUris, openEditorTab = true)
                } else {
                    appViewModel.showExternalShareRejectedWarning()
                }
            }
        }
    }

    private object Api26WindowColorModeHelper {
        @JvmStatic
        @RequiresApi(Build.VERSION_CODES.O)
        fun enableWideGamutIfSupported(window: Window, isWideGamutDisplay: Boolean): Boolean {
            if (!isWideGamutDisplay) return false
            return try {
                window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}

private data class NavDestination(
    val tab: AppTab,
    val labelRes: Int,
    val filledIcon: ImageVector,
    val outlinedIcon: ImageVector,
    val tag: String
)

@Composable
fun GColorLabRootApp(viewModel: GColorLabViewModel = viewModel()) {
    val currentTab by viewModel.currentTab.collectAsStateWithLifecycle()
    val dnaSubTab by viewModel.dnaLabSubTab.collectAsStateWithLifecycle()
    val sourceProfiles by viewModel.sourceProfiles.collectAsStateWithLifecycle()
    val targetProfiles by viewModel.targetProfiles.collectAsStateWithLifecycle()
    val selectedSourceId by viewModel.selectedSourceId.collectAsStateWithLifecycle()
    val selectedTargetId by viewModel.selectedTargetId.collectAsStateWithLifecycle()
    val selectedBrand by viewModel.selectedBrandFilter.collectAsStateWithLifecycle()
    val personalTaste by viewModel.personalTaste.collectAsStateWithLifecycle()
    val savedEdits by viewModel.savedEdits.collectAsStateWithLifecycle()
    val detectedGroups by viewModel.detectedSampleGroups.collectAsStateWithLifecycle()
    val calibrationState by viewModel.calibrationState.collectAsStateWithLifecycle()
    val cameraAspect by viewModel.cameraAspectMode.collectAsStateWithLifecycle()
    val isCamCalibMode by viewModel.cameraCalibrationMode.collectAsStateWithLifecycle()
    val isCapturing by viewModel.isCapturingPhoto.collectAsStateWithLifecycle()
    val cameraFeedback by viewModel.cameraFeedback.collectAsStateWithLifecycle()
    val editorState by viewModel.editorState.collectAsStateWithLifecycle()
    val vaultMessage by viewModel.vaultMessage.collectAsStateWithLifecycle()
    val aiEndpointConfig by viewModel.aiEndpointConfig.collectAsStateWithLifecycle()
    val exportJpegQuality by viewModel.exportJpegQuality.collectAsStateWithLifecycle()
    val lutExportMode by viewModel.lutExportMode.collectAsStateWithLifecycle()

    BackHandler(enabled = currentTab != AppTab.STUDIO_HUB) {
        viewModel.selectTab(AppTab.STUDIO_HUB)
    }

    val destinations = listOf(
        NavDestination(AppTab.STUDIO_HUB, R.string.nav_hub, Icons.Filled.Dashboard, Icons.Outlined.Dashboard, "nav_studio"),
        NavDestination(AppTab.DNA_LAB, R.string.nav_dna_lab, Icons.Filled.Science, Icons.Outlined.Science, "nav_dna_lab"),
        NavDestination(AppTab.LIVE_CAMERA, R.string.nav_camera, Icons.Filled.CameraAlt, Icons.Outlined.CameraAlt, "nav_camera"),
        NavDestination(AppTab.DARKROOM_EDITOR, R.string.nav_darkroom, Icons.Filled.Tune, Icons.Outlined.Tune, "nav_darkroom")
    )

    val internalSource = sourceProfiles.firstOrNull {
        it.pipelineType == "INTERNAL_LOCKED_CAMERA"
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 680.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        destinations.forEach { dest ->
                            val selected = currentTab == dest.tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(dest.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                modifier = Modifier.testTag(dest.tag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight(),
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        destinations.forEach { dest ->
                            val selected = currentTab == dest.tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(dest.tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                modifier = Modifier.testTag(dest.tag)
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    when (currentTab) {
                        AppTab.STUDIO_HUB -> StudioHubScreen(
                            sourceProfiles = sourceProfiles,
                            targetProfiles = targetProfiles,
                            selectedSourceId = selectedSourceId,
                            selectedTargetId = selectedTargetId,
                            personalTaste = personalTaste,
                            savedEdits = savedEdits,
                            vaultMessage = vaultMessage,
                            aiEndpointConfig = aiEndpointConfig,
                            exportJpegQuality = exportJpegQuality,
                            onSelectExportJpegQuality = viewModel::setExportJpegQuality,
                            onDismissVaultMessage = viewModel::clearVaultMessage,
                            onNavigateTab = viewModel::selectTab,
                            onImportPhotosToEditor = { uris -> viewModel.loadPhotosIntoEditor(uris, openEditorTab = true) },
                            onReopenSavedEdit = viewModel::reopenSavedEditSession,
                            onSelectTargetAndOpenEditor = { tgt ->
                                viewModel.selectTargetProfile(tgt)
                                viewModel.selectTab(AppTab.DARKROOM_EDITOR)
                            },
                            onExportVault = viewModel::exportGclabVaultToUri,
                            onImportVault = viewModel::importGclabVaultFromUri,
                            onSaveAiEndpoints = viewModel::saveAiEndpointOverrides,
                            onSaveAiEndpointsWithKey = viewModel::saveAiEndpointOverridesWithKey,
                            onResetAiEndpoints = viewModel::resetAiEndpointOverrides
                        )

                        AppTab.DNA_LAB -> DnaLabScreen(
                            subTab = dnaSubTab,
                            sourceProfiles = sourceProfiles,
                            targetProfiles = targetProfiles,
                            selectedSourceId = selectedSourceId,
                            detectedGroups = detectedGroups,
                            calibrationState = calibrationState,
                            onSelectSubTab = viewModel::selectDnaLabSubTab,
                            onSelectActiveSource = viewModel::selectSourceProfile,
                            onOpenCameraInternalCalibration = viewModel::openCameraForInternalCalibration,
                            onPickSourceGallerySamples = viewModel::inspectGallerySamplesForSourceDna,
                            onCalibrateDetectedGroup = viewModel::calibrateSourceGroup,
                            onPickTargetReferenceSamples = viewModel::calibrateTargetCameraReferences,
                            onCancelCalibration = viewModel::cancelCalibrationBatch,
                            onCreateCustomTargetSlot = viewModel::createCustomTargetProfileSlot,
                            onDeleteCustomTarget = viewModel::deleteCustomTarget,
                            onDeleteExternalSource = viewModel::deleteExternalSourceProfile,
                            onResetTargetToFactory = viewModel::resetTargetProfileToFactory,
                            onResetSourceToFactory = viewModel::resetSourceProfileToFactory
                        )

                        AppTab.LIVE_CAMERA -> LockedIspCameraScreen(
                            internalSourceDna = internalSource,
                            targetProfiles = targetProfiles,
                            selectedTargetId = selectedTargetId,
                            aspectMode = cameraAspect,
                            isCalibrationMode = isCamCalibMode,
                            isCapturing = isCapturing,
                            feedbackMessage = cameraFeedback,
                            onSelectTarget = viewModel::selectTargetProfile,
                            onSelectAspect = viewModel::setCameraAspect,
                            onToggleCalibrationMode = viewModel::toggleCameraCalibrationMode,
                            onPhotoCaptured = viewModel::handleLockedCameraCapture,
                            onOpenEditor = { viewModel.selectTab(AppTab.DARKROOM_EDITOR) }
                        )

                        AppTab.DARKROOM_EDITOR -> DarkroomEditorScreen(
                            editorState = editorState,
                            sourceProfiles = sourceProfiles,
                            targetProfiles = targetProfiles,
                            selectedSourceId = selectedSourceId,
                            selectedTargetId = selectedTargetId,
                            selectedBrand = selectedBrand,
                            personalTaste = personalTaste,
                            exportJpegQuality = exportJpegQuality,
                            lutExportMode = lutExportMode,
                            onSelectExportJpegQuality = viewModel::setExportJpegQuality,
                            onSelectLutExportMode = viewModel::setLutExportMode,
                            onImportPhotos = { uris -> viewModel.loadPhotosIntoEditor(uris, openEditorTab = false) },
                            onAppendQueuePhotos = viewModel::appendPhotosToEditorQueue,
                            onRemoveQueuePhoto = viewModel::removeQueuePhotoAt,
                            onSelectQueuePhoto = viewModel::selectQueuePhoto,
                            onExportBatchQueue = viewModel::exportBatchQueueToGallery,
                            onCancelBatchExport = viewModel::cancelBatchExport,
                            onSelectSource = viewModel::selectSourceProfile,
                            onSelectBrand = viewModel::selectBrandFilter,
                            onSelectTarget = viewModel::selectTargetProfile,
                            onSelectEditorAspectCrop = viewModel::setEditorAspectCrop,
                            onResetSliders = viewModel::resetCurrentSlidersToProfileDefault,
                            onUpdateSliders = viewModel::updateSliders,
                            onUpdateSlidersInteractive = viewModel::updateSlidersInteractive,
                            onSliderDragFinished = viewModel::finishSliderInteractiveDrag,
                            onToggleBeforeAfter = viewModel::toggleBeforeAfter,
                            onUpdateSplitFraction = viewModel::updateSplitFraction,
                            onRunSceneAiMatch = viewModel::runSceneAwareAiAutoMatch,
                            onRunGenerativeFilm = viewModel::runGenerativeOpticalFilmRender,
                            onToggleGenerativeOutput = viewModel::toggleShowGenerative,
                            onSaveCustomRecipe = viewModel::saveCurrentAsCustomRecipe,
                            onExportMasterJpeg = viewModel::exportMasterPhotoToGallery,
                            onExportCubeLut = viewModel::exportCubeLutToUri,
                            onExportPanoramaCarousel = viewModel::exportPanoramaCarouselToGallery,
                            onDismissBanner = viewModel::clearEditorBanner
                        )
                    }
                }
            }
        }
    }
}
