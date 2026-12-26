package com.navassist

import android.app.Application
import com.navassist.core.audio.AlertKey
import com.navassist.core.audio.AlertPriority
import com.navassist.core.audio.AlertRequest
import com.navassist.core.audio.AudioQueue
import com.navassist.core.coordinator.ModeCoordinator
import com.navassist.core.coordinator.ResourceCoordinator
import com.navassist.core.health.ConnectivityMonitor
import com.navassist.core.health.HealthMonitor
import com.navassist.data.crypto.CryptoManager
import com.navassist.data.db.DrishtiDatabase
import com.navassist.data.resources.ResourceManager
import com.navassist.data.settings.SettingsRepository
import com.navassist.depth.DistancePipeline
import com.navassist.emergency.AndroidEmergencyMessageSender
import com.navassist.emergency.ContactRepository
import com.navassist.emergency.SosController
import com.navassist.navigation.advisor.ObstacleAwareNavigationAdvisor
import com.navassist.navigation.guidance.OutdoorGuidanceEngine
import com.navassist.navigation.indoor.PdrPositioningProvider
import com.navassist.navigation.location.AndroidLocationProvider
import com.navassist.navigation.osm.OsmOnlineClient
import com.navassist.navigation.poi.PoiRepository
import com.navassist.navigation.routing.GraphHopperRoutingEngine
import com.navassist.navigation.routing.HybridOsmRoutingEngine
import com.navassist.terrain.TerrainAssessor
import com.navassist.vision.CameraXFrameSource
import com.navassist.vision.FrameQualityGate
import com.navassist.vision.MediaPipeVisionDetector
import com.navassist.vision.MovementStateMonitor
import com.navassist.vision.ObstacleEngine
import com.navassist.vision.OnnxVisionDetector
import com.navassist.vision.OverheadObstacleProcessor
import com.navassist.vision.PitchAndMotionMonitor
import com.navassist.vision.SceneDescriptionEngine
import com.navassist.vision.SortLiteTracker
import com.navassist.voice.asr.ListeningState
import com.navassist.voice.asr.OfflineVoiceModelManager
import com.navassist.voice.asr.TieredAndroidSpeechEngine
import com.navassist.voice.asr.VoskOfflineSpeechEngine
import com.navassist.voice.command.CommandProcessor
import com.navassist.voice.command.DuplicateGuard
import com.navassist.voice.tts.AudioFocusController
import com.navassist.voice.tts.EarconPlayer
import com.navassist.voice.tts.HapticController
import com.navassist.voice.tts.TtsManager
import com.navassist.voice.wakeword.ForegroundWakeWordDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class DrishtiContainer(app: Application) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val database = DrishtiDatabase.getInstance(app)
    val settingsRepo = SettingsRepository(app)
    val resourceManager = ResourceManager(app)
    val cryptoManager = CryptoManager()

    val focusController = AudioFocusController(app)
    val ttsManager = TtsManager(app, focusController)
    val hapticController = HapticController(app)
    val earconPlayer = EarconPlayer()
    val audioQueue = AudioQueue(appScope, ttsManager, hapticController)

    val modeCoordinator = ModeCoordinator()
    val resourceCoordinator = ResourceCoordinator()
    val healthMonitor = HealthMonitor()
    val connectivityMonitor = ConnectivityMonitor(app)

    val offlineVoiceModelManager = OfflineVoiceModelManager(
        modelDir = resourceManager.voskModelDir,
        assetOpener = { rel -> runCatching { app.assets.open("vosk_en/$rel") }.getOrNull() }
    )
    val voskSpeechEngine = VoskOfflineSpeechEngine(app, resourceManager.voskModelDir, offlineVoiceModelManager)
    val speechEngine = TieredAndroidSpeechEngine(app, voskSpeechEngine)
    val commandProcessor = CommandProcessor()
    val duplicateGuard = DuplicateGuard()

    val frameSource = CameraXFrameSource(app)
    val qualityGate = FrameQualityGate()
    val pitchMonitor = PitchAndMotionMonitor(app)
    val movementMonitor = MovementStateMonitor()
    val detector = OnnxVisionDetector(app)
    val fallbackDetector = MediaPipeVisionDetector(app)
    val tracker = SortLiteTracker()
    val obstacleEngine = ObstacleEngine()
    val overheadProcessor = OverheadObstacleProcessor()
    val sceneDescriptionEngine = SceneDescriptionEngine()
    val distancePipeline = DistancePipeline()
    val terrainAssessor = TerrainAssessor()

    val locationProvider = AndroidLocationProvider(app)
    val osmOnlineClient = OsmOnlineClient()
    val offlineRoutingEngine = GraphHopperRoutingEngine(resourceManager)
    val guidanceEngine = OutdoorGuidanceEngine()
    val obstacleAdvisor = ObstacleAwareNavigationAdvisor()
    val pdrProvider = PdrPositioningProvider(app)

    val contactRepository = ContactRepository(database.trustedContactDao(), cryptoManager)
    val messageSender = AndroidEmergencyMessageSender(app)
    val sosController = SosController(appScope, contactRepository, messageSender) { msg ->
        val t = System.currentTimeMillis()
        audioQueue.submit(
            AlertRequest(
                id = "sos-$t",
                key = AlertKey("sos"),
                priority = AlertPriority.P1_CRITICAL,
                text = msg,
                createdAtMs = t,
                expiresAtMs = t + 10_000L,
                bypassCooldown = true,
                userRequested = true
            )
        )
    }

    lateinit var orchestrator: DrishtiOrchestrator
        private set

    val routingEngine = HybridOsmRoutingEngine(
        offlineGraphHopper = offlineRoutingEngine,
        onlineClient = osmOnlineClient,
        isOnlineAndAllowed = {
            healthMonitor.snapshot.value.internetOnline && !orchestrator.uiState.value.settings.offlineModeOnly
        }
    )

    val poiRepository = PoiRepository(
        poiDao = database.poiDao(),
        savedDao = database.savedDestinationDao(),
        onlineClient = osmOnlineClient,
        isOnlineAndAllowed = {
            healthMonitor.snapshot.value.internetOnline && !orchestrator.uiState.value.settings.offlineModeOnly
        }
    )

    val wakeWordDetector = ForegroundWakeWordDetector(
        context = app,
        scope = appScope,
        isTtsSpeaking = { audioQueue.isSpeaking.value },
        isAsrBusy = {
            val ls = speechEngine.listeningState.value
            ls == ListeningState.LISTENING || ls == ListeningState.STARTING || ls == ListeningState.PROCESSING
        },
        onSpeechDetectedForWakeCheck = { orchestrator.onWakeAudioDetected() }
    )

    init {
        orchestrator = DrishtiOrchestrator(app, this)
    }
}

class DrishtiApplication : Application() {
    lateinit var container: DrishtiContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = DrishtiContainer(this)
    }
}
