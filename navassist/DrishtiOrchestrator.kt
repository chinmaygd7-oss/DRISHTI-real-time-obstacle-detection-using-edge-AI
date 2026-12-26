package com.navassist

import android.app.Application
import android.content.Intent
import androidx.camera.core.Preview
import com.navassist.core.audio.AlertKey
import com.navassist.core.audio.AlertPriority
import com.navassist.core.audio.AlertRequest
import com.navassist.core.audio.HapticPattern
import com.navassist.core.health.ConnectivityState
import com.navassist.core.model.AppMode
import com.navassist.core.model.DetectedObjectUi
import com.navassist.core.model.Detection
import com.navassist.core.model.DistanceEstimate
import com.navassist.core.model.MovementState
import com.navassist.core.model.SubsystemState
import com.navassist.core.model.TerrainAssessment
import com.navassist.core.model.TerrainState
import com.navassist.data.settings.VerbosityLevel
import com.navassist.data.settings.VolumeGestureMode
import com.navassist.emergency.SosLocationInfo
import com.navassist.emergency.SosState
import com.navassist.navigation.geo.GeoLatLon
import com.navassist.navigation.guidance.GuidanceEvent
import com.navassist.navigation.poi.DestinationCandidate
import com.navassist.navigation.routing.RouteResult
import com.navassist.navigation.routing.WalkRoute
import com.navassist.service.NavSessionService
import com.navassist.ui.screens.DrishtiActions
import com.navassist.ui.screens.DrishtiUiState
import com.navassist.ui.screens.VoiceHistoryEntry
import com.navassist.vision.MovementTransition
import com.navassist.vision.OverheadObstacleAssessment
import com.navassist.voice.asr.AsrEvent
import com.navassist.voice.asr.ListeningState
import com.navassist.voice.asr.OfflineVoiceDownloadState
import com.navassist.voice.asr.OfflineVoiceModelManager
import com.navassist.voice.command.ParsedCommand
import com.navassist.voice.command.VoiceIntent
import com.navassist.voice.wakeword.ForegroundWakeWordDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class DrishtiOrchestrator(
    private val app: Application,
    private val c: DrishtiContainer
) : DrishtiActions {

    private val _uiState = MutableStateFlow(DrishtiUiState())
    val uiState: StateFlow<DrishtiUiState> = _uiState.asStateFlow()

    private data class SceneSnapshot(
        val detections: List<Detection>,
        val distances: Map<Int, DistanceEstimate>,
        val overheadHazards: List<OverheadObstacleAssessment>,
        val terrain: TerrainAssessment,
        val visionReliable: Boolean
    )

    private var retryCount = 0
    private var pendingSlotIntent: VoiceIntent? = null
    private var candidateIndex = 0
    private var initialized = false
    private val isActivatingMic = AtomicBoolean(false)
    private var destinationSearchJob: Job? = null
    private var pendingRouteProposal: WalkRoute? = null
    private var lastOutdoorUiUpdateMs = 0L
    private var lastOutdoorAdvisory = ""
    @Volatile
    private var latestSceneSnapshot: SceneSnapshot? = null
    private var wasInStandby = false
    var onRequestMicPermission: (() -> Unit)? = null

    fun initialize(launchedFromAssistant: Boolean) {
        if (initialized) return
        initialized = true

        c.connectivityMonitor.start()
        c.appScope.launch(Dispatchers.IO) {
            val state = c.offlineVoiceModelManager.ensureReady()
            if (state is OfflineVoiceDownloadState.Installed) {
                val loaded = c.voskSpeechEngine.warmupModel()
                if (loaded) {
                    c.settingsRepo.markVoiceSetupCompleted(OfflineVoiceModelManager.MODEL_ID)
                }
            }
            c.healthMonitor.update { it.copy(onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()) }
            _uiState.update { it.copy(activeAsrTierLabel = c.speechEngine.activeTier.label) }
        }
        c.ttsManager.initialize { offlineTts ->
            c.healthMonitor.update {
                it.copy(
                    tts = SubsystemState.READY,
                    offlineTtsAvailable = offlineTts,
                    onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()
                )
            }
            c.appScope.launch {
                val cap = c.healthMonitor.buildCapabilitiesReport()
                _uiState.update { it.copy(capabilitiesReport = cap) }
                if (_uiState.value.settings.firstRunNoticeAckMs == 0L) {
                    speakSystem(
                        "Drishti helps you notice objects and routes. It does not replace your cane, guide dog, or mobility training. " +
                            "It may miss hazards and may make mistakes. Never rely on it alone. Tap I Understand or say I understand to continue.",
                        AlertPriority.P1_CRITICAL
                    )
                } else {
                    val voiceHint = when {
                        !c.offlineVoiceModelManager.isModelValid() ->
                            " Offline English voice model is not downloaded yet. Open Voice Assistant to set it up."
                        !offlineTts ->
                            " Offline English speech voice is missing; check voice setup."
                        else -> ""
                    }
                    val readyMsg = if (launchedFromAssistant) {
                        "Drishti is ready. You can say start indoor mode, start outdoor mode, or help.$voiceHint"
                    } else {
                        "Drishti is ready.$voiceHint"
                    }
                    speakSystem(readyMsg, AlertPriority.P2_IMPORTANT)
                }
            }
        }

        c.appScope.launch(Dispatchers.Default) {
            c.detector.initialize()
        }

        c.appScope.launch(Dispatchers.IO) {
            c.poiRepository.seedDemoPoisIfEmpty()
            val savedRoute = c.database.activeRouteDao().getActive()
            if (savedRoute != null && savedRoute.status == "ACTIVE") {
                _uiState.update { it.copy(hasResumeRouteOffer = true) }
            }
        }

        observeStreams()
    }

    private fun observeStreams() {
        c.appScope.launch {
            c.settingsRepo.settings.collectLatest { s ->
                c.ttsManager.updateSpeechParams(s.speechRate, s.speechPitch)
                c.hapticController.enabled = s.hapticsEnabled
                c.audioQueue.dynamicCooldownMs = s.cooldownSeconds * 1000L
                c.audioQueue.navigationAlertsEnabled = s.navigationAlertsEnabled
                c.audioQueue.obstacleAlertsEnabled = s.obstacleAlertsEnabled
                c.detector.scoreThreshold = s.detectionSensitivity
                c.speechEngine.offlineOnlyMode = s.offlineModeOnly
                c.healthMonitor.update { it.copy(onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()) }
                val mode = _uiState.value.mode
                if (s.wakeWordEnabled && (mode == AppMode.INDOOR || mode == AppMode.OUTDOOR)) {
                    c.wakeWordDetector.start()
                } else {
                    c.wakeWordDetector.stop()
                }
                _uiState.update { it.copy(settings = s) }
            }
        }
        c.appScope.launch {
            c.offlineVoiceModelManager.state.collectLatest { ds ->
                _uiState.update { it.copy(offlineVoiceDownloadState = ds) }
            }
        }
        c.appScope.launch {
            c.ttsManager.selectedVoiceLabel.collectLatest { label ->
                _uiState.update { it.copy(offlineTtsVoiceLabel = label) }
            }
        }
        c.appScope.launch {
            c.movementMonitor.state.collectLatest { ms ->
                _uiState.update { it.copy(movementState = ms) }
            }
        }
        c.appScope.launch {
            c.sosController.smsDeliveryConfirmed.collectLatest { confirmed ->
                _uiState.update { it.copy(smsDeliveryConfirmed = confirmed) }
            }
        }
        c.appScope.launch {
            c.wakeWordDetector.state.collectLatest { ws ->
                _uiState.update { it.copy(wakeWordState = ws) }
            }
        }
        c.appScope.launch {
            c.pitchMonitor.imuState.collectLatest { imu ->
                _uiState.update {
                    it.copy(
                        pitchDegrees = imu.pitchDegrees,
                        headingDegrees = imu.headingDegrees,
                        stepCount = imu.stepCount
                    )
                }
            }
        }
        c.appScope.launch {
            c.modeCoordinator.currentMode.collectLatest { m ->
                _uiState.update { it.copy(mode = m) }
            }
        }
        c.appScope.launch {
            c.healthMonitor.snapshot.collectLatest { h ->
                _uiState.update { it.copy(health = h) }
            }
        }
        c.appScope.launch {
            c.connectivityMonitor.state.collectLatest { cs ->
                c.healthMonitor.update { it.copy(internetOnline = cs != ConnectivityState.OFFLINE) }
            }
        }
        c.appScope.launch {
            c.speechEngine.listeningState.collectLatest { ls ->
                _uiState.update {
                    it.copy(
                        listeningState = ls,
                        activeAsrTierLabel = c.speechEngine.activeTier.label
                    )
                }
            }
        }
        c.appScope.launch {
            c.speechEngine.rmsDb.collectLatest { rms ->
                _uiState.update { it.copy(rmsDb = rms) }
            }
        }
        c.appScope.launch {
            c.speechEngine.partialText.collectLatest { partial ->
                _uiState.update { it.copy(partialRecognizedText = partial) }
            }
        }
        c.appScope.launch {
            c.audioQueue.isSpeaking.collectLatest { sp ->
                _uiState.update { it.copy(isSpeaking = sp) }
            }
        }
        c.appScope.launch {
            c.audioQueue.nonCriticalMuted.collectLatest { m ->
                _uiState.update { it.copy(nonCriticalMuted = m) }
            }
        }
        c.appScope.launch {
            c.audioQueue.lastSpokenText.collectLatest { txt ->
                if (txt != null) _uiState.update { it.copy(lastSpokenText = txt) }
            }
        }
        c.appScope.launch {
            c.contactRepository.observeContacts().collectLatest { list ->
                _uiState.update { it.copy(trustedContacts = list) }
            }
        }
        c.appScope.launch {
            c.database.savedDestinationDao().observeAll().collectLatest { list ->
                _uiState.update { it.copy(savedDestinations = list) }
            }
        }
        c.appScope.launch {
            c.sosController.state.collectLatest { ss ->
                _uiState.update { it.copy(sosState = ss) }
            }
        }
        c.appScope.launch {
            c.sosController.statusMessage.collectLatest { msg ->
                _uiState.update { it.copy(sosMessage = msg) }
            }
        }
        c.appScope.launch {
            c.locationProvider.latestFix.collectLatest { fix ->
                if (fix != null) {
                    _uiState.update {
                        it.copy(
                            currentLatLon = fix.position,
                            currentAccuracyMeters = fix.accuracyMeters
                        )
                    }
                    if (_uiState.value.mode == AppMode.OUTDOOR) {
                        val online = _uiState.value.health.internetOnline && !_uiState.value.settings.offlineModeOnly
                        val heading = c.pitchMonitor.imuState.value.headingDegrees
                        val (gState, events) = c.guidanceEngine.onLocationUpdate(fix, heading, online)
                        _uiState.update { it.copy(guidance = gState) }
                        for (ev in events) {
                            when (ev) {
                                is GuidanceEvent.Speak -> speakSystem(
                                    ev.text,
                                    if (ev.isUrgent) AlertPriority.P1_CRITICAL else AlertPriority.P2_IMPORTANT,
                                    isNav = true
                                )
                                is GuidanceEvent.RequestReroute -> rerouteToCurrentDestination(fix.position)
                                is GuidanceEvent.Arrived -> {
                                    c.appScope.launch(Dispatchers.IO) { c.database.activeRouteDao().clear() }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun updateSceneSnapshot(
        detections: List<Detection>,
        distances: Map<Int, DistanceEstimate>,
        overheadHazards: List<OverheadObstacleAssessment>,
        terrain: TerrainAssessment,
        visionReliable: Boolean
    ) {
        latestSceneSnapshot = SceneSnapshot(detections, distances, overheadHazards, terrain, visionReliable)
    }

    fun onMovementTransition(transition: MovementTransition, state: MovementState) {
        val mode = _uiState.value.mode
        if (mode != AppMode.INDOOR && mode != AppMode.OUTDOOR) return
        when (transition) {
            MovementTransition.ENTERED_STANDBY -> {
                wasInStandby = true
                c.appScope.launch {
                    speakSystem(
                        "Standby active. Say a command or start walking to resume.",
                        AlertPriority.P3_INFO
                    )
                }
            }
            MovementTransition.RESUMED_WALKING -> {
                if (wasInStandby) {
                    wasInStandby = false
                    c.appScope.launch {
                        if (mode == AppMode.OUTDOOR) {
                            val fix = c.locationProvider.latestFix.value
                            val staleOrMissing = fix == null ||
                                (System.currentTimeMillis() - fix.timestampMs) > 15_000L ||
                                fix.accuracyMeters > 35f
                            c.locationProvider.start(1000L)
                            val msg = if (staleOrMissing) {
                                "Walking resumed. Refreshing GPS position."
                            } else {
                                "Walking resumed."
                            }
                            speakSystem(msg, AlertPriority.P2_IMPORTANT)
                        } else {
                            speakSystem("Walking resumed.", AlertPriority.P2_IMPORTANT)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    fun updateLivePerception(
        objects: List<DetectedObjectUi>,
        terrain: com.navassist.core.model.TerrainAssessment,
        pitchDegrees: Float,
        detectorInfo: String,
        advisoryText: String = "",
        rerouteRequested: Boolean = false,
        frameInferenceMs: Long = 0L
    ) {
        val now = System.currentTimeMillis()
        val isOutdoor = _uiState.value.mode == AppMode.OUTDOOR
        val shouldEmitUi = !isOutdoor ||
            advisoryText != lastOutdoorAdvisory ||
            terrain.state == TerrainState.HAZARDOUS ||
            (now - lastOutdoorUiUpdateMs) >= 350L

        if (shouldEmitUi) {
            lastOutdoorUiUpdateMs = now
            lastOutdoorAdvisory = advisoryText
            _uiState.update {
                it.copy(
                    detections = objects,
                    terrain = terrain,
                    pitchDegrees = pitchDegrees,
                    detectorInfo = detectorInfo,
                    obstacleNavAdvisory = advisoryText,
                    lastFrameInferenceMs = if (frameInferenceMs > 0L) frameInferenceMs else it.lastFrameInferenceMs
                )
            }
        }
        if (rerouteRequested && isOutdoor && pendingRouteProposal == null) {
            c.locationProvider.latestFix.value?.position?.let { pos ->
                rerouteToCurrentDestination(pos)
            }
        }
    }

    fun onHardwareVolumeDoublePress() {
        val startNs = System.nanoTime()
        if (!_uiState.value.settings.volumeButtonActivationEnabled) return
        val ls = _uiState.value.listeningState
        if (ls == ListeningState.LISTENING || ls == ListeningState.STARTING) return
        if (!isActivatingMic.compareAndSet(false, true)) return

        c.appScope.launch {
            try {
                c.wakeWordDetector.pauseAndReleaseMic()
                c.audioQueue.interruptForListening()
                c.hapticController.play(HapticPattern.TICK)
                if (_uiState.value.settings.volumeActivationFeedback) {
                    speakSystem("Listening. How can I help you?", AlertPriority.P1_CRITICAL)
                    val waitStart = System.currentTimeMillis()
                    delay(200L)
                    while (c.audioQueue.isSpeaking.value && (System.currentTimeMillis() - waitStart) < 1_600L) {
                        delay(60L)
                    }
                    delay(120L)
                } else {
                    c.earconPlayer.playListenStart()
                    delay(220L)
                }
                c.focusController.requestExclusiveForListening()
                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                _uiState.update { it.copy(lastVoiceLatencyMs = latencyMs) }
                c.speechEngine.startListening { event ->
                    c.appScope.launch {
                        c.focusController.abandon()
                        handleAsrEvent(event)
                        if (_uiState.value.settings.wakeWordEnabled &&
                            (_uiState.value.mode == AppMode.INDOOR || _uiState.value.mode == AppMode.OUTDOOR)
                        ) {
                            c.wakeWordDetector.start()
                        }
                    }
                }
            } finally {
                isActivatingMic.set(false)
            }
        }
    }

    fun onWakeAudioDetected() {
        val mode = _uiState.value.mode
        if (mode != AppMode.INDOOR && mode != AppMode.OUTDOOR) return
        if (!_uiState.value.settings.wakeWordEnabled) return
        onTalkToDrishti()
    }

    private fun startForegroundSession(mode: AppMode) {
        val intent = Intent(app, NavSessionService::class.java).apply {
            action = NavSessionService.ACTION_START
            putExtra(NavSessionService.EXTRA_MODE, mode.name)
        }
        app.startForegroundService(intent)
    }

    private fun stopForegroundSession() {
        val intent = Intent(app, NavSessionService::class.java).apply {
            action = NavSessionService.ACTION_STOP
        }
        app.startService(intent)
    }

    override fun onAcknowledgeFirstRun() {
        c.appScope.launch {
            c.settingsRepo.acknowledgeFirstRun()
            speakSystem("Safety notice acknowledged. Drishti is ready.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onOpenIndoor() {
        c.appScope.launch {
            c.modeCoordinator.transitionTo(AppMode.INDOOR)
            startForegroundSession(AppMode.INDOOR)
            if (_uiState.value.settings.wakeWordEnabled) c.wakeWordDetector.start()
            speakSystem("Indoor mode started. Provides obstacle, terrain, and estimated distance awareness. It cannot guide to named rooms.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onOpenOutdoor() {
        c.appScope.launch {
            c.modeCoordinator.transitionTo(AppMode.OUTDOOR)
            startForegroundSession(AppMode.OUTDOOR)
            c.locationProvider.start(1000L)
            if (_uiState.value.settings.wakeWordEnabled) c.wakeWordDetector.start()
            val online = _uiState.value.health.internetOnline && !_uiState.value.settings.offlineModeOnly
            val msg = if (online) {
                "Outdoor mode started. Say a destination, or search below."
            } else {
                "Outdoor mode started offline. Offline routing requires an installed OpenStreetMap region pack."
            }
            speakSystem(msg, AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onStopMode() {
        destinationSearchJob?.cancel()
        pendingRouteProposal = null
        c.appScope.launch {
            c.wakeWordDetector.stop()
            c.guidanceEngine.stop()
            c.locationProvider.stop()
            stopForegroundSession()
            _uiState.update {
                it.copy(
                    isSearchingDestination = false,
                    pendingRouteDestinationName = "",
                    pendingRouteDistanceMeters = null,
                    pendingRouteDurationMinutes = null,
                    destinationCandidates = emptyList(),
                    activePolyline = emptyList()
                )
            }
            c.modeCoordinator.transitionTo(AppMode.IDLE)
            speakSystem("Session stopped.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onTalkToDrishti() {
        val startNs = System.nanoTime()
        c.appScope.launch {
            val ls = _uiState.value.listeningState
            if (ls == ListeningState.LISTENING || ls == ListeningState.STARTING) {
                c.speechEngine.stopListening()
                c.earconPlayer.playListenStop()
                return@launch
            }
            if (!isActivatingMic.compareAndSet(false, true)) return@launch

            try {
                c.wakeWordDetector.pauseAndReleaseMic()
                // Interrupt current speech immediately before opening mic (FR-108)
                c.audioQueue.interruptForListening()
                c.focusController.requestExclusiveForListening()
                c.hapticController.play(HapticPattern.TICK)
                c.earconPlayer.playListenStart()
                delay(220L)

                val latencyMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                _uiState.update { it.copy(lastVoiceLatencyMs = latencyMs) }

                c.speechEngine.startListening { event ->
                    c.appScope.launch {
                        c.focusController.abandon()
                        handleAsrEvent(event)
                        if (_uiState.value.settings.wakeWordEnabled &&
                            (_uiState.value.mode == AppMode.INDOOR || _uiState.value.mode == AppMode.OUTDOOR)
                        ) {
                            c.wakeWordDetector.start()
                        }
                    }
                }
            } finally {
                isActivatingMic.set(false)
            }
        }
    }

    private suspend fun handleAsrEvent(event: AsrEvent) {
        when (event) {
            is AsrEvent.Error -> {
                _uiState.update { it.copy(lastRecognizedCommand = "Voice error (${event.code})") }
                recordVoiceHistory("Voice error (${event.code})", event.spokenHint)
                if (event.code == -1) {
                    onRequestMicPermission?.invoke()
                    speakSystem(event.spokenHint, AlertPriority.P1_CRITICAL)
                    return
                }
                if (!event.recoverable) {
                    retryCount = 0
                    speakSystem(event.spokenHint, AlertPriority.P1_CRITICAL)
                } else if (retryCount < 2) {
                    retryCount++
                    speakSystem(event.spokenHint, AlertPriority.P2_IMPORTANT)
                } else {
                    retryCount = 0
                    speakSystem("${event.spokenHint} You can say help for commands.", AlertPriority.P2_IMPORTANT)
                }
            }
            is AsrEvent.Result -> {
                retryCount = 0
                if (pendingSlotIntent != null) {
                    val slotIntent = pendingSlotIntent
                    pendingSlotIntent = null
                    val filled = ParsedCommand(slotIntent!!, slot = event.bestText, rawText = event.bestText, confidence = event.confidence)
                    executeCommand(filled)
                    return
                }
                val parsed = withContext(Dispatchers.Default) {
                    c.commandProcessor.parse(event.bestText, event.confidence)
                }
                _uiState.update { it.copy(lastRecognizedCommand = event.bestText) }
                if (parsed.intent == VoiceIntent.UNKNOWN) {
                    val reply = "I didn't understand. Say help for commands."
                    recordVoiceHistory(event.bestText, reply)
                    speakSystem(reply, AlertPriority.P2_IMPORTANT)
                    return
                }
                if (parsed.intent == VoiceIntent.WAKE_ACKNOWLEDGED) {
                    val reply = "Yes, I am listening."
                    recordVoiceHistory(event.bestText, reply)
                    speakSystem(reply, AlertPriority.P2_IMPORTANT)
                    return
                }
                if (parsed.needsSlotFollowUp) {
                    pendingSlotIntent = parsed.intent
                    val prompt = when (parsed.intent) {
                        VoiceIntent.NAVIGATE_TO -> "Where would you like to go?"
                        VoiceIntent.NAVIGATE_NEAREST -> "Which category should I search for?"
                        VoiceIntent.SAVE_PLACE -> "What name should I save this place as?"
                        else -> "Please say that again."
                    }
                    speakSystem(prompt, AlertPriority.P2_IMPORTANT)
                    return
                }
                if (!c.duplicateGuard.tryAcquire(parsed)) {
                    return
                }
                try {
                    executeCommand(parsed)
                } finally {
                    c.duplicateGuard.release(parsed)
                }
            }
        }
    }

    private suspend fun executeCommand(cmd: ParsedCommand) {
        when (cmd.intent) {
            VoiceIntent.EMERGENCY -> onTriggerSos()
            VoiceIntent.CONFIRM -> {
                when {
                    _uiState.value.settings.firstRunNoticeAckMs == 0L -> onAcknowledgeFirstRun()
                    _uiState.value.sosState != SosState.IDLE -> onConfirmSos()
                    pendingRouteProposal != null -> onConfirmProposedRoute()
                    _uiState.value.destinationCandidates.isNotEmpty() -> {
                        val cand = _uiState.value.destinationCandidates.getOrNull(candidateIndex)
                        if (cand != null) onSelectDestination(cand)
                    }
                }
            }
            VoiceIntent.CANCEL -> {
                if (_uiState.value.sosState != SosState.IDLE) onCancelSos()
                else if (pendingRouteProposal != null || _uiState.value.destinationCandidates.isNotEmpty()) {
                    onCancelProposedRoute()
                }
            }
            VoiceIntent.NEXT -> {
                val cands = _uiState.value.destinationCandidates
                if (cands.isNotEmpty()) {
                    candidateIndex = (candidateIndex + 1) % cands.size
                    val cnd = cands[candidateIndex]
                    speakSystem("${cnd.name}, about ${cnd.distanceMeters?.toInt() ?: "unknown"} meters away. Say confirm or next.", AlertPriority.P2_IMPORTANT)
                }
            }
            VoiceIntent.SWITCH_INDOOR -> onOpenIndoor()
            VoiceIntent.SWITCH_OUTDOOR -> {
                if (pendingRouteProposal != null) onConfirmProposedRoute()
                else onOpenOutdoor()
            }
            VoiceIntent.STOP_NAV -> onStopMode()
            VoiceIntent.RESUME_NAV -> {
                val g = _uiState.value.guidance
                when {
                    pendingRouteProposal != null -> onConfirmProposedRoute()
                    g.destinationName.isNotBlank() -> {
                        val msg = "Continuing navigation to ${g.destinationName}. ${g.nextInstruction}"
                        speakSystem(msg, AlertPriority.P2_IMPORTANT, isNav = true)
                    }
                    _uiState.value.hasResumeRouteOffer -> onResumeSavedRoute()
                    else -> speakSystem("No active route to resume.", AlertPriority.P2_IMPORTANT)
                }
            }
            VoiceIntent.STOP_ANNOUNCEMENTS -> c.audioQueue.setNonCriticalMuted(true)
            VoiceIntent.RESUME_ANNOUNCEMENTS -> c.audioQueue.setNonCriticalMuted(false)
            VoiceIntent.REPEAT -> c.audioQueue.repeatLast()
            VoiceIntent.REPEAT_LAST_WARNING -> {
                if (!c.audioQueue.repeatLastWarning()) {
                    speakSystem("No recent warning to repeat.", AlertPriority.P2_IMPORTANT)
                }
            }
            VoiceIntent.REPEAT_SURROUNDINGS -> {
                if (!c.audioQueue.repeatLastSurroundings()) {
                    describeCurrentSurroundings()
                }
            }
            VoiceIntent.REDUCE_ANNOUNCEMENTS -> {
                c.settingsRepo.updateVerbosity(VerbosityLevel.CONCISE)
                speakSystem("Announcements reduced to concise mode.", AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.INCREASE_ANNOUNCEMENTS -> {
                c.settingsRepo.updateVerbosity(VerbosityLevel.DETAILED)
                speakSystem("Announcements set to detailed mode.", AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.SPEAK_SLOWER -> {
                val next = (_uiState.value.settings.speechRate - 0.15f).coerceAtLeast(0.6f)
                c.settingsRepo.updateSpeechRate(next)
                speakSystem("Speaking slower.", AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.SPEAK_FASTER -> {
                val next = (_uiState.value.settings.speechRate + 0.15f).coerceAtMost(1.8f)
                c.settingsRepo.updateSpeechRate(next)
                speakSystem("Speaking faster.", AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.DESCRIBE_FRONT, VoiceIntent.DESCRIBE_SURROUNDINGS -> {
                describeCurrentSurroundings()
            }
            VoiceIntent.DISTANCE_QUERY -> {
                val top = _uiState.value.detections.firstOrNull()
                val msg = if (top == null) {
                    "Distance measurement unavailable. No object is currently tracked."
                } else if (top.estimatedMeters != null) {
                    "The ${top.label} is ${top.distanceDisplay} ${top.directionLabel}."
                } else {
                    "Distance measurement unavailable. An object is detected ${top.directionLabel}."
                }
                speakSystem(msg, AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.DESTINATION_DISTANCE -> {
                val g = _uiState.value.guidance
                val msg = if (g.destinationName.isNotBlank()) {
                    "Your destination ${g.destinationName} is approximately ${g.remainingDistanceMeters.roundToInt()} meters away, about ${g.remainingMinutes} minutes."
                } else {
                    "No destination is currently active."
                }
                speakSystem(msg, AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.DESCRIBE_NEXT_OBJECT -> {
                val obj = _uiState.value.detections.getOrNull(1) ?: _uiState.value.detections.firstOrNull()
                val msg = if (obj != null) "${obj.label} ${obj.directionLabel}, ${obj.distanceDisplay}." else "No additional objects detected."
                speakSystem(msg, AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.CHECK_TERRAIN -> {
                val t = _uiState.value.terrain
                val msg = when (t.state) {
                    TerrainState.FLAT -> "Terrain appears flat. No hazard detected. Continue using your cane."
                    TerrainState.HAZARDOUS -> t.hazardType?.spokenWarning ?: "Ground hazard detected ahead."
                    TerrainState.UNCERTAIN -> "Ground ahead is uncertain. Slow down."
                }
                speakSystem(msg, AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.CHECK_CAMERA -> {
                val h = _uiState.value.health
                val msg = if (h.camera == SubsystemState.UNAVAILABLE) "Camera is unavailable." else if (!h.visionReliable) "Camera view is unclear." else "Camera is active and ready."
                speakSystem(msg, AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.CHECK_DETECTION -> {
                speakSystem("Detector status: ${_uiState.value.detectorInfo}.", AlertPriority.P2_IMPORTANT)
            }
            VoiceIntent.CAPABILITIES_REPORT -> onReadCapabilities()
            VoiceIntent.SETUP_OFFLINE_VOICE -> onDownloadOfflineVoiceModel()
            VoiceIntent.WHERE_AM_I -> onWhereAmI()
            VoiceIntent.NAVIGATE_TO -> cmd.slot?.let { startVoiceDestinationLookup(it, isCategory = false) }
            VoiceIntent.NAVIGATE_NEAREST -> {
                val cat = cmd.slot ?: return
                startVoiceDestinationLookup(cat, isCategory = true)
            }
            VoiceIntent.SAVE_PLACE -> {
                val name = cmd.slot ?: return
                val pos = c.locationProvider.latestFix.value?.position
                if (pos != null) {
                    c.poiRepository.savePlace(name, pos)
                    speakSystem("Saved current location as $name.", AlertPriority.P2_IMPORTANT)
                } else {
                    speakSystem("Cannot save place without a GPS fix.", AlertPriority.P2_IMPORTANT)
                }
            }
            VoiceIntent.DELETE_DATA -> onWipeAllData()
            VoiceIntent.WAKE_ACKNOWLEDGED -> Unit
            VoiceIntent.HELP -> {
                speakSystem(
                    "You can say: switch to indoor mode, switch to outdoor mode, what is in front of me, " +
                        "how far is the object, take me to a destination, check terrain status, repeat, stop navigation, or emergency.",
                    AlertPriority.P2_IMPORTANT
                )
            }
            VoiceIntent.UNKNOWN -> Unit
        }
    }

    override fun onSearchDestination(query: String) {
        if (query.isBlank()) return
        startVoiceDestinationLookup(query.trim(), isCategory = false)
    }

    private suspend fun switchToOutdoorSilentlyIfNeeded() {
        if (_uiState.value.mode != AppMode.OUTDOOR) {
            c.modeCoordinator.transitionTo(AppMode.OUTDOOR)
            startForegroundSession(AppMode.OUTDOOR)
            c.locationProvider.start(1000L)
            if (_uiState.value.settings.wakeWordEnabled) c.wakeWordDetector.start()
        } else {
            c.locationProvider.start(1000L)
        }
    }

    private suspend fun awaitGpsFix(timeoutMs: Long = 3_500L): GeoLatLon? {
        c.locationProvider.latestFix.value?.position?.let { return it }
        val start = System.currentTimeMillis()
        while ((System.currentTimeMillis() - start) < timeoutMs) {
            delay(150L)
            c.locationProvider.latestFix.value?.position?.let { return it }
        }
        return null
    }

    private fun startVoiceDestinationLookup(query: String, isCategory: Boolean) {
        destinationSearchJob?.cancel()
        destinationSearchJob = c.appScope.launch {
            val ack = if (isCategory) {
                "Searching for nearby ${pluralizeCategory(query)}."
            } else {
                "Searching for $query."
            }
            speakSystem(ack, AlertPriority.P2_IMPORTANT)
            _uiState.update {
                it.copy(
                    isSearchingDestination = true,
                    pendingRouteDestinationName = "",
                    pendingRouteDistanceMeters = null,
                    pendingRouteDurationMinutes = null,
                    destinationCandidates = emptyList()
                )
            }
            pendingRouteProposal = null

            // Automatically activate Outdoor Mode so the inbuilt map & GPS turn on without manual switching
            switchToOutdoorSilentlyIfNeeded()
            val pos = awaitGpsFix(timeoutMs = 3_500L)
            if (isCategory && pos == null) {
                _uiState.update { it.copy(isSearchingDestination = false) }
                speakSystem("GPS location is currently unavailable to find the nearest $query.", AlertPriority.P1_CRITICAL)
                return@launch
            }

            val searchStart = System.nanoTime()
            val rawFound = withContext(Dispatchers.IO) {
                if (isCategory && pos != null) {
                    c.poiRepository.searchNearestCategory(query, pos)
                } else {
                    c.poiRepository.search(query, pos)
                }
            }
            val searchMs = ((System.nanoTime() - searchStart) / 1_000_000L).coerceAtLeast(1L)
            _uiState.update { it.copy(lastSearchLatencyMs = searchMs) }

            if (rawFound.isEmpty()) {
                _uiState.update { it.copy(isSearchingDestination = false) }
                speakSystem("I could not find any suitable $query nearby. Please try another destination.", AlertPriority.P2_IMPORTANT)
                return@launch
            }

            if (pos != null) {
                // Rank top 3 candidates by actual walking-route availability & route distance
                val routeStart = System.nanoTime()
                val routePairs = withContext(Dispatchers.IO) {
                    coroutineScope {
                        rawFound.take(3).map { cand ->
                            async {
                                cand to c.routingEngine.computeWalkRoute(pos, cand.position, cand.name)
                            }
                        }.awaitAll()
                    }
                }
                val routeMs = ((System.nanoTime() - routeStart) / 1_000_000L).coerceAtLeast(1L)
                _uiState.update { it.copy(lastRouteLatencyMs = routeMs) }

                val reachable = routePairs
                    .mapNotNull { (cand, res) ->
                        if (res is RouteResult.Success) {
                            cand.copy(distanceMeters = res.route.totalDistanceMeters) to res.route
                        } else null
                    }
                    .sortedBy { it.second.totalDistanceMeters }

                if (reachable.isNotEmpty()) {
                    val (bestCand, bestRoute) = reachable.first()
                    val rankedCandidates = reachable.map { it.first }
                    candidateIndex = 0
                    pendingRouteProposal = bestRoute
                    _uiState.update {
                        it.copy(
                            isSearchingDestination = false,
                            destinationCandidates = rankedCandidates,
                            activePolyline = bestRoute.polyline,
                            pendingRouteDestinationName = bestRoute.destinationName,
                            pendingRouteDistanceMeters = bestRoute.totalDistanceMeters,
                            pendingRouteDurationMinutes = (bestRoute.estimatedDurationSeconds / 60).toInt().coerceAtLeast(1)
                        )
                    }
                    val spokenDist = formatSpokenDistance(bestRoute.totalDistanceMeters)
                    val mins = (bestRoute.estimatedDurationSeconds / 60).toInt().coerceAtLeast(1)
                    val multiHint = if (rankedCandidates.size > 1) {
                        " Say yes to start navigation, or say next to hear another option."
                    } else {
                        " Would you like to start navigation?"
                    }
                    speakSystem(
                        "I found ${bestCand.name}, approximately $spokenDist away, about $mins minutes walk.$multiHint",
                        AlertPriority.P2_IMPORTANT
                    )
                    return@launch
                }
            }

            _uiState.update { it.copy(isSearchingDestination = false) }
            handleDestinationMatches(rawFound, query)
        }
    }

    override fun onConfirmProposedRoute() {
        val route = pendingRouteProposal ?: return
        pendingRouteProposal = null
        c.appScope.launch {
            val (gState, events) = c.guidanceEngine.startRoute(route)
            _uiState.update {
                it.copy(
                    guidance = gState,
                    activePolyline = route.polyline,
                    destinationCandidates = emptyList(),
                    pendingRouteDestinationName = "",
                    pendingRouteDistanceMeters = null,
                    pendingRouteDurationMinutes = null
                )
            }
            speakSystem("Starting walking navigation.", AlertPriority.P2_IMPORTANT, isNav = true)
            events.filterIsInstance<GuidanceEvent.Speak>().forEach {
                speakSystem(it.text, AlertPriority.P2_IMPORTANT, isNav = true)
            }
        }
    }

    override fun onCancelProposedRoute() {
        destinationSearchJob?.cancel()
        pendingRouteProposal = null
        c.appScope.launch {
            _uiState.update {
                it.copy(
                    isSearchingDestination = false,
                    destinationCandidates = emptyList(),
                    pendingRouteDestinationName = "",
                    pendingRouteDistanceMeters = null,
                    pendingRouteDurationMinutes = null,
                    activePolyline = if (_uiState.value.guidance.destinationName.isBlank()) emptyList() else it.activePolyline
                )
            }
            speakSystem("Destination request cancelled.", AlertPriority.P2_IMPORTANT)
        }
    }

    private fun pluralizeCategory(category: String): String {
        val cName = category.trim().lowercase(Locale.US)
        return when {
            cName.endsWith("y") -> cName.dropLast(1) + "ies"
            cName.endsWith("s") -> cName
            else -> "${cName}s"
        }
    }

    private fun formatSpokenDistance(meters: Double): String {
        return if (meters >= 1000.0) {
            String.format(Locale.US, "%.1f kilometers", meters / 1000.0)
        } else {
            "${meters.roundToInt()} meters"
        }
    }

    private suspend fun handleDestinationMatches(found: List<DestinationCandidate>, query: String) {
        if (found.isEmpty()) {
            speakSystem("I could not find $query. Please check your internet connection or try another name.", AlertPriority.P2_IMPORTANT)
            return
        }
        candidateIndex = 0
        _uiState.update { it.copy(destinationCandidates = found) }
        val first = found.first()
        speakSystem("Found ${first.name}. Say confirm to start walking route, or next for another result.", AlertPriority.P2_IMPORTANT)
    }

    override fun onSelectDestination(candidate: DestinationCandidate) {
        c.appScope.launch {
            pendingRouteProposal = null
            _uiState.update {
                it.copy(
                    destinationCandidates = emptyList(),
                    pendingRouteDestinationName = "",
                    pendingRouteDistanceMeters = null,
                    pendingRouteDurationMinutes = null
                )
            }
            val startPos = c.locationProvider.latestFix.value?.position ?: awaitGpsFix(timeoutMs = 2_000L)
            if (startPos == null) {
                speakSystem("GPS location is unavailable. Wait for a GPS fix before starting navigation.", AlertPriority.P1_CRITICAL)
                return@launch
            }
            val routeStart = System.nanoTime()
            val res = withContext(Dispatchers.IO) {
                c.routingEngine.computeWalkRoute(startPos, candidate.position, candidate.name)
            }
            _uiState.update { it.copy(lastRouteLatencyMs = ((System.nanoTime() - routeStart) / 1_000_000L).coerceAtLeast(1L)) }
            when (res) {
                is RouteResult.Success -> {
                    val (gState, events) = c.guidanceEngine.startRoute(res.route)
                    _uiState.update {
                        it.copy(
                            guidance = gState,
                            activePolyline = res.route.polyline
                        )
                    }
                    events.filterIsInstance<GuidanceEvent.Speak>().forEach {
                        speakSystem(it.text, AlertPriority.P2_IMPORTANT, isNav = true)
                    }
                }
                is RouteResult.Unavailable -> {
                    speakSystem(res.reason, AlertPriority.P1_CRITICAL)
                }
            }
        }
    }

    private fun rerouteToCurrentDestination(current: GeoLatLon) {
        val destName = _uiState.value.guidance.destinationName
        val destPos = _uiState.value.activePolyline.lastOrNull() ?: return
        c.appScope.launch {
            when (val res = c.routingEngine.computeWalkRoute(current, destPos, destName)) {
                is RouteResult.Success -> {
                    val (gState, events) = c.guidanceEngine.startRoute(res.route)
                    _uiState.update { it.copy(guidance = gState, activePolyline = res.route.polyline) }
                    speakSystem("New walking route ready.", AlertPriority.P2_IMPORTANT)
                    events.filterIsInstance<GuidanceEvent.Speak>().lastOrNull()?.let {
                        speakSystem(it.text, AlertPriority.P2_IMPORTANT, isNav = true)
                    }
                }
                is RouteResult.Unavailable -> {
                    speakSystem("I could not recalculate your route. Please stop and seek assistance.", AlertPriority.P1_CRITICAL)
                }
            }
        }
    }

    private suspend fun describeCurrentSurroundings() {
        val snap = latestSceneSnapshot
        val desc = if (snap == null) {
            "Camera detection is not active right now. Start indoor or outdoor mode, and keep using your cane."
        } else {
            c.sceneDescriptionEngine.describe(
                detections = snap.detections,
                distances = snap.distances,
                overheadHazards = snap.overheadHazards,
                terrain = snap.terrain,
                visionReliable = snap.visionReliable
            )
        }
        c.audioQueue.recordSurroundingsDescription(desc)
        speakSystem(desc, AlertPriority.P2_IMPORTANT)
    }

    private fun currentSosLocationInfo(): SosLocationInfo? {
        val fix = c.locationProvider.latestFix.value ?: return null
        return SosLocationInfo(
            lat = fix.position.lat,
            lon = fix.position.lon,
            accuracyMeters = fix.accuracyMeters,
            ageSeconds = ((System.currentTimeMillis() - fix.timestampMs) / 1000L).coerceAtLeast(0L)
        )
    }

    override fun onTriggerSos() {
        c.appScope.launch {
            c.modeCoordinator.transitionTo(AppMode.EMERGENCY)
            c.sosController.beginAutoCoordinated(
                locationProvider = { currentSosLocationInfo() },
                emergencyNumber = _uiState.value.settings.emergencyNumber
            )
        }
    }

    override fun onConfirmSos() {
        c.appScope.launch {
            c.sosController.confirm(currentSosLocationInfo(), _uiState.value.settings.emergencyNumber)
        }
    }

    override fun onCancelSos() {
        c.appScope.launch {
            c.sosController.cancel()
            c.modeCoordinator.transitionTo(AppMode.IDLE)
        }
    }

    override fun onResetSosToIdle() {
        c.sosController.resetToIdle()
        c.appScope.launch {
            c.modeCoordinator.transitionTo(AppMode.IDLE)
        }
    }

    override fun onDownloadOfflineVoiceModel() {
        c.appScope.launch {
            if (c.offlineVoiceModelManager.isModelValid()) {
                val ok = c.voskSpeechEngine.warmupModel()
                c.healthMonitor.update { it.copy(onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()) }
                speakSystem(
                    if (ok) "Bundled offline English speech recognition model is installed and verified."
                    else "Offline English speech model files exist, but warmup failed.",
                    AlertPriority.P2_IMPORTANT
                )
                return@launch
            }
            val msg = if (c.offlineVoiceModelManager.hasBundledAssets()) {
                "Extracting bundled offline English speech model. Please wait."
            } else {
                "Downloading offline English speech model. Please wait."
            }
            speakSystem(msg, AlertPriority.P2_IMPORTANT)
            val result = c.offlineVoiceModelManager.ensureReady()
            when (result) {
                is OfflineVoiceDownloadState.Installed -> {
                    val loaded = c.voskSpeechEngine.warmupModel()
                    c.healthMonitor.update { it.copy(onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()) }
                    if (loaded) {
                        c.settingsRepo.markVoiceSetupCompleted(OfflineVoiceModelManager.MODEL_ID)
                        speakSystem("Offline English speech model unpacked and verified.", AlertPriority.P2_IMPORTANT)
                    } else {
                        speakSystem("Offline voice model unpacked, but failed to initialize.", AlertPriority.P1_CRITICAL)
                    }
                }
                is OfflineVoiceDownloadState.Failed -> {
                    speakSystem(result.reason, AlertPriority.P1_CRITICAL)
                }
                else -> Unit
            }
        }
    }

    override fun onOpenInstallOfflineTts() {
        runCatching {
            app.startActivity(c.ttsManager.buildInstallOfflineTtsIntent())
        }.onFailure {
            c.appScope.launch {
                speakSystem("Could not open Android text to speech voice installer.", AlertPriority.P2_IMPORTANT)
            }
        }
    }

    override fun onTestOfflineVoiceSetup() {
        c.appScope.launch {
            val asrOk = c.offlineVoiceModelManager.isModelValid() && c.voskSpeechEngine.warmupModel()
            val ttsOk = c.ttsManager.recheckOfflineVoice()
            c.healthMonitor.update {
                it.copy(
                    offlineTtsAvailable = ttsOk,
                    onDeviceAsrAvailable = c.speechEngine.isOfflineCapable()
                )
            }
            if (asrOk && ttsOk) {
                c.settingsRepo.markVoiceSetupCompleted(OfflineVoiceModelManager.MODEL_ID)
            }
            val msg = buildString {
                append(if (asrOk) "Offline English speech recognition is ready. " else "Offline English speech model is missing or needs download. ")
                append(if (ttsOk) "Offline English text to speech voice is ready." else "No offline English speech voice installed; install English voice data in settings.")
            }
            speakSystem(msg, AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onRepeatLast() {
        c.appScope.launch { c.audioQueue.repeatLast() }
    }

    override fun onToggleMuteNonCritical() {
        c.appScope.launch {
            c.audioQueue.setNonCriticalMuted(!_uiState.value.nonCriticalMuted)
        }
    }

    override fun onSaveCurrentPlace(name: String) {
        c.appScope.launch {
            val pos = c.locationProvider.latestFix.value?.position ?: return@launch
            c.poiRepository.savePlace(name, pos)
            speakSystem("Saved place $name.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onAddTrustedContact(label: String, phone: String) {
        c.appScope.launch {
            c.contactRepository.addContact(label, phone)
            speakSystem("Saved trusted contact $label.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onRemoveTrustedContact(id: Long) {
        c.appScope.launch { c.contactRepository.removeContact(id) }
    }

    override fun onWhereAmI() {
        c.appScope.launch {
            c.locationProvider.start(1000L)
            val fix = c.locationProvider.latestFix.value
            val heading = c.pitchMonitor.imuState.value.headingDegrees.roundToInt()
            val msg = if (fix != null) {
                "Your location is ${String.format(Locale.US, "%.4f", fix.position.lat)}, ${String.format(Locale.US, "%.4f", fix.position.lon)}, accuracy about ${fix.accuracyMeters.toInt()} meters, facing $heading degrees."
            } else {
                "Waiting for GPS location fix. Ensure location services are enabled."
            }
            speakSystem(msg, AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onUpdateCooldownSeconds(seconds: Int) {
        c.appScope.launch { c.settingsRepo.updateCooldownSeconds(seconds) }
    }

    override fun onUpdateNavigationAlerts(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateNavigationAlertsEnabled(enabled) }
    }

    override fun onUpdateObstacleAlerts(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateObstacleAlertsEnabled(enabled) }
    }

    override fun onUpdateDetectionSensitivity(threshold: Float) {
        c.appScope.launch { c.settingsRepo.updateDetectionSensitivity(threshold) }
    }

    override fun onUpdateOfflineMode(offline: Boolean) {
        c.appScope.launch { c.settingsRepo.updateOfflineModeOnly(offline) }
    }

    override fun onUpdateWakeWord(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateWakeWordEnabled(enabled) }
    }

    override fun onUpdateVolumeButtonEnabled(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateVolumeButtonActivationEnabled(enabled) }
    }

    override fun onUpdateVolumeGestureMode(mode: VolumeGestureMode) {
        c.appScope.launch { c.settingsRepo.updateVolumeGestureMode(mode) }
    }

    override fun onUpdateVolumeActivationFeedback(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateVolumeActivationFeedback(enabled) }
    }

    override fun onOpenBatteryOptimization() {
        runCatching {
            app.startActivity(ForegroundWakeWordDetector.buildBatterySettingsIntent(app))
        }
    }

    override fun onAttachCameraPreview(surfaceProvider: Preview.SurfaceProvider?) {
        c.frameSource.attachSurfaceProvider(surfaceProvider)
    }

    private fun recordVoiceHistory(cmd: String, reply: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = VoiceHistoryEntry(cmd, reply, ts)
        _uiState.update { it.copy(voiceHistory = (listOf(entry) + it.voiceHistory).take(15)) }
    }

    override fun onUpdateSpeechRate(rate: Float) {
        c.appScope.launch { c.settingsRepo.updateSpeechRate(rate) }
    }

    override fun onUpdateVerbosity(level: VerbosityLevel) {
        c.appScope.launch { c.settingsRepo.updateVerbosity(level) }
    }

    override fun onUpdateMountHeight(meters: Float) {
        c.appScope.launch { c.settingsRepo.updateMountHeight(meters) }
    }

    override fun onUpdateHaptics(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateHaptics(enabled) }
    }

    override fun onUpdateHighContrastLight(light: Boolean) {
        c.appScope.launch { c.settingsRepo.updateHighContrastLight(light) }
    }

    override fun onUpdateCameraPreview(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateCameraPreview(enabled) }
    }

    override fun onUpdateDiagnostics(enabled: Boolean) {
        c.appScope.launch { c.settingsRepo.updateDiagnostics(enabled) }
    }

    override fun onReadCapabilities() {
        c.appScope.launch {
            val report = c.healthMonitor.buildCapabilitiesReport()
            _uiState.update { it.copy(capabilitiesReport = report) }
            speakSystem(report, AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onWipeAllData() {
        c.appScope.launch(Dispatchers.IO) {
            c.contactRepository.deleteAll()
            c.database.savedDestinationDao().deleteAll()
            c.database.activeRouteDao().clear()
            c.database.sessionLogDao().clear()
            c.settingsRepo.resetAll()
            speakSystem("All local contacts, saved places, and settings deleted.", AlertPriority.P2_IMPORTANT)
        }
    }

    override fun onResumeSavedRoute() {
        _uiState.update { it.copy(hasResumeRouteOffer = false) }
        onOpenOutdoor()
    }

    override fun onDismissResumeRoute() {
        c.appScope.launch(Dispatchers.IO) {
            c.database.activeRouteDao().clear()
            _uiState.update { it.copy(hasResumeRouteOffer = false) }
        }
    }

    private suspend fun speakSystem(
        text: String,
        priority: AlertPriority,
        isNav: Boolean = false
    ) {
        val t = System.currentTimeMillis()
        val lastCmd = _uiState.value.lastRecognizedCommand
        if (lastCmd.isNotBlank() && (_uiState.value.voiceHistory.firstOrNull()?.recognizedCommand != lastCmd)) {
            recordVoiceHistory(lastCmd, text)
        }
        c.audioQueue.submit(
            AlertRequest(
                id = "sys-$t-${text.hashCode()}",
                key = AlertKey("system", detail = text.take(24)),
                priority = priority,
                text = text,
                createdAtMs = t,
                expiresAtMs = t + 8_000L,
                isNavigationInstruction = isNav,
                userRequested = true
            )
        )
    }
}
