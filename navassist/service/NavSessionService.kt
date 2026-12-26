package com.navassist.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.navassist.DrishtiApplication
import com.navassist.MainActivity
import com.navassist.R
import com.navassist.core.audio.AlertKey
import com.navassist.core.audio.AlertPriority
import com.navassist.core.audio.AlertRequest
import com.navassist.core.audio.HapticPattern
import com.navassist.core.model.AppMode
import com.navassist.core.model.DetectedObjectUi
import com.navassist.core.model.DistanceEstimate
import com.navassist.core.model.MovementState
import com.navassist.core.model.SubsystemState
import com.navassist.core.model.TerrainState
import com.navassist.vision.MovementTransition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service owning the single CameraX ImageAnalysis pipeline, IMU, watchdogs,
 * and adaptive thermal/battery throttling so detection and audio continue with screen off (PRD 3.0 §9).
 */
class NavSessionService : LifecycleService() {

    private val pipelineStarting = AtomicBoolean(false)
    private var cameraStarted = false
    private var retryCount = 0
    private var lastThermalWarningMs = 0L
    private var batteryManager: BatteryManager? = null
    private var cachedDetector: com.navassist.vision.VisionDetector? = null
    private var cachedDetectorLabel: String = "Initializing…"

    private val thermalListener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PowerManager.OnThermalStatusChangedListener { status ->
            val app = application as DrishtiApplication
            val throttled = status >= PowerManager.THERMAL_STATUS_MODERATE
            app.container.frameSource.targetIntervalMs = if (throttled) 250L else 100L
            app.container.healthMonitor.update { it.copy(thermalThrottled = throttled) }
            val now = System.currentTimeMillis()
            if (throttled && now - lastThermalWarningMs > 45_000L) {
                lastThermalWarningMs = now
                lifecycleScope.launch {
                    app.container.audioQueue.submit(
                        AlertRequest(
                            id = "thermal-$now",
                            key = AlertKey("health", detail = "thermal"),
                            priority = AlertPriority.P1_CRITICAL,
                            text = "Phone is warm. Reducing camera analysis rate; critical warnings stay active.",
                            createdAtMs = now,
                            expiresAtMs = now + 6_000L
                        )
                    )
                }
            }
        }
    } else null

    override fun onCreate() {
        super.onCreate()
        batteryManager = getSystemService(BATTERY_SERVICE) as? BatteryManager
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            thermalListener?.let { listener -> runCatching { pm.addThermalStatusListener(listener) } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val app = application as DrishtiApplication
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            stopPipeline()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val modeName = intent?.getStringExtra(EXTRA_MODE) ?: AppMode.INDOOR.name
        val notification = buildNotification("Drishti active ($modeName)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        startPipeline(app)
        return START_STICKY
    }

    private fun startPipeline(app: DrishtiApplication) {
        if (cameraStarted || !pipelineStarting.compareAndSet(false, true)) return
        val c = app.container
        c.pitchMonitor.start()

        lifecycleScope.launch {
            val (activeDetector, detStatus) = withContext(Dispatchers.Default) {
                var status = c.detector.initialize()
                var chosen: com.navassist.vision.VisionDetector = c.detector
                if (!status.available) {
                    status = c.fallbackDetector.initialize()
                    chosen = c.fallbackDetector
                }
                chosen to status
            }
            cachedDetector = activeDetector
            val detLabel = if (detStatus.available) {
                "${detStatus.modelName} (${detStatus.delegate})"
            } else {
                detStatus.errorReason ?: "Detector unavailable"
            }
            cachedDetectorLabel = detLabel

            c.healthMonitor.update {
                it.copy(
                    inference = if (detStatus.available) SubsystemState.ACTIVE else SubsystemState.UNAVAILABLE,
                    camera = SubsystemState.ACTIVE
                )
            }

            var lastFpsCalcMs = System.currentTimeMillis()
            var frameCounter = 0

            c.frameSource.start(
                lifecycleOwner = this@NavSessionService,
                surfaceProvider = null,
                onFrame = { frame ->
                    frameCounter++
                    val now = frame.timestampMs
                    if (now - lastFpsCalcMs >= 1000L) {
                        val fps = frameCounter * 1000f / (now - lastFpsCalcMs).coerceAtLeast(1L)
                        frameCounter = 0
                        lastFpsCalcMs = now
                        val pct = (batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100).coerceIn(0, 100)
                        c.healthMonitor.update { it.copy(analysisFps = fps, batteryPercent = pct) }
                    }

                    val imu = c.pitchMonitor.imuState.value
                    val movementTransition = c.movementMonitor.update(
                        stepCount = imu.stepCount,
                        linearAccelEma = imu.linearAccelEma,
                        turnRateDegPerSec = imu.turnRateDegPerSec,
                        hasStepSensor = imu.hasStepSensor,
                        pdrMovedRecently = false,
                        nowMs = now
                    )
                    val movementState = c.movementMonitor.state.value
                    if (movementTransition != MovementTransition.NONE) {
                        c.orchestrator.onMovementTransition(movementTransition, movementState)
                    }

                    // Adaptive FPS: standby slows heavy inference down to lightweight safety watchdog (~1.1-1.5 Hz)
                    if (!c.healthMonitor.snapshot.value.thermalThrottled) {
                        val isOutdoor = c.modeCoordinator.currentMode.value == AppMode.OUTDOOR
                        c.frameSource.targetIntervalMs = when {
                            movementState == MovementState.STANDBY && isOutdoor -> 900L
                            movementState == MovementState.STANDBY -> 650L
                            isOutdoor && movementState == MovementState.ACTIVE_WALKING -> 140L
                            isOutdoor -> 240L
                            movementState == MovementState.ACTIVE_WALKING -> 90L
                            else -> 180L
                        }
                    }

                    val qResult = c.qualityGate.assessLumaPlane(frame.lumaPlane, frame.width, frame.height, imu.pitchValid)
                    c.healthMonitor.update {
                        it.copy(
                            pitchValid = imu.pitchValid,
                            visionReliable = !qResult.visionUnreliable
                        )
                    }

                    if (!qResult.usable) {
                        frame.bitmap.recycle()
                        if (qResult.visionUnreliable) {
                            lifecycleScope.launch {
                                c.audioQueue.submit(
                                    AlertRequest(
                                        id = "vis-unrel-$now",
                                        key = AlertKey("vision", detail = qResult.issue.name),
                                        priority = AlertPriority.P1_CRITICAL,
                                        text = qResult.issue.spokenNotice.ifBlank { "Camera view unclear. Please slow down." },
                                        createdAtMs = now,
                                        expiresAtMs = now + 2_500L
                                    )
                                )
                            }
                        }
                        return@start
                    }

                    val inferStartNs = System.nanoTime()
                    val rawDets = activeDetector.detect(frame.bitmap)
                    val inferMs = ((System.nanoTime() - inferStartNs) / 1_000_000L).coerceAtLeast(1L)
                    frame.bitmap.recycle()

                    val tracked = c.tracker.update(rawDets, now, movementState == MovementState.ACTIVE_WALKING)
                    val settings = app.container.orchestrator.uiState.value.settings
                    val distances = mutableMapOf<Int, DistanceEstimate>()
                    for (d in tracked) {
                        distances[d.trackId] = c.distancePipeline.estimate(
                            detection = d,
                            mountHeightMeters = settings.mountHeightMeters,
                            pitchDownDeg = imu.pitchDegrees,
                            pitchValid = imu.pitchValid,
                            verticalFovDeg = frame.verticalFovDeg
                        )
                    }
                    c.distancePipeline.pruneStaleTracks(now)

                    val terrain = c.terrainAssessor.assess(
                        detections = tracked,
                        lumaPlane = frame.lumaPlane,
                        width = frame.width,
                        height = frame.height,
                        visionReliable = !qResult.visionUnreliable,
                        pitchValid = imu.pitchValid,
                        timestampMs = now
                    )

                    val overheadHazards = c.overheadProcessor.evaluate(
                        detections = tracked,
                        distances = distances,
                        pitchDownDeg = imu.pitchDegrees
                    )
                    val speakableOverhead = c.overheadProcessor.filterSpeakable(overheadHazards, now)
                    val overheadByTrack = overheadHazards.associateBy { it.trackId }

                    c.orchestrator.updateSceneSnapshot(
                        detections = tracked,
                        distances = distances,
                        overheadHazards = overheadHazards,
                        terrain = terrain,
                        visionReliable = !qResult.visionUnreliable
                    )

                    val uiObjects = tracked.map { d ->
                        val dist = distances[d.trackId]
                        val oh = overheadByTrack[d.trackId]
                        DetectedObjectUi(
                            trackId = d.trackId,
                            label = d.label,
                            distanceDisplay = dist?.uiDisplay ?: "Unavailable",
                            directionLabel = d.direction.shortLabel,
                            detectionPercent = (d.score * 100).toInt(),
                            distanceConfidence = dist?.confidence ?: com.navassist.core.model.DistanceConfidence.LOW,
                            sourceBadge = dist?.tier?.badge ?: "Unavailable",
                            statusLabel = when {
                                oh != null && oh.isPathObstructing -> "Overhead hazard in path"
                                oh != null -> "Overhead obstacle"
                                d.isApproaching -> "Approaching"
                                d.inPathZone -> "Obstacle in path"
                                else -> "Side"
                            },
                            centerX = d.box.centerX,
                            estimatedMeters = dist?.meters,
                            isApproaching = d.isApproaching,
                            isOverheadHazard = oh != null
                        )
                    }

                    val isOutdoor = c.modeCoordinator.currentMode.value == AppMode.OUTDOOR
                    val navAdvice = c.obstacleAdvisor.evaluate(
                        detections = tracked,
                        distances = distances,
                        terrain = terrain,
                        isOutdoorNavigating = isOutdoor && c.orchestrator.uiState.value.activePolyline.isNotEmpty(),
                        nowMs = now,
                        overheadHazards = overheadHazards.map { it.toHazardSummary() }
                    )

                    val advisorySummary = when {
                        navAdvice != null -> navAdvice.summaryText
                        overheadHazards.isNotEmpty() -> overheadHazards.first().summaryText
                        else -> ""
                    }

                    // Single atomic state publication (avoids double recomposition per frame)
                    c.orchestrator.updateLivePerception(
                        objects = uiObjects,
                        terrain = terrain,
                        pitchDegrees = imu.pitchDegrees,
                        detectorInfo = detLabel,
                        advisoryText = advisorySummary,
                        rerouteRequested = navAdvice?.requestReroute == true,
                        frameInferenceMs = inferMs
                    )

                    lifecycleScope.launch {
                        val isStandby = c.movementMonitor.state.value == MovementState.STANDBY
                        if (navAdvice != null && (!isStandby || navAdvice.alert.priority == AlertPriority.P1_CRITICAL)) {
                            c.audioQueue.submit(navAdvice.alert)
                        } else if (speakableOverhead.isNotEmpty() && (!isStandby || speakableOverhead.first().isPathObstructing)) {
                            c.audioQueue.submit(speakableOverhead.first().toAlertRequest(now))
                        } else if (terrain.state == TerrainState.HAZARDOUS && terrain.hazardType != null) {
                            c.audioQueue.submit(
                                AlertRequest(
                                    id = "terr-$now",
                                    key = AlertKey("terrain", detail = terrain.hazardType!!.name),
                                    priority = AlertPriority.P1_CRITICAL,
                                    text = terrain.hazardType!!.spokenWarning,
                                    createdAtMs = now,
                                    expiresAtMs = now + 2_000L,
                                    haptic = HapticPattern.CRITICAL_BURST
                                )
                            )
                        }
                        val obsAlerts = c.obstacleEngine.evaluate(
                            detections = tracked,
                            distances = distances,
                            nowMs = now,
                            overheadTrackIds = overheadByTrack.keys
                        )
                        for (a in obsAlerts) {
                            // In STANDBY, suppress routine non-critical alerts while preserving P1 critical hazard safety
                            if (!isStandby || a.priority == AlertPriority.P1_CRITICAL) {
                                c.audioQueue.submit(a)
                            }
                        }
                    }
                },
                onError = { _ ->
                    cameraStarted = false
                    pipelineStarting.set(false)
                    c.healthMonitor.update { it.copy(camera = SubsystemState.UNAVAILABLE) }
                    handleCameraFailureWithBoundedRetry(app)
                }
            )
            cameraStarted = true
            pipelineStarting.set(false)
        }
    }

    private fun handleCameraFailureWithBoundedRetry(app: DrishtiApplication) {
        if (retryCount < 3) {
            retryCount++
            lifecycleScope.launch {
                val t = System.currentTimeMillis()
                app.container.audioQueue.submit(
                    AlertRequest(
                        id = "cam-retry-$t",
                        key = AlertKey("camera", detail = "retry"),
                        priority = AlertPriority.P1_CRITICAL,
                        text = "Camera interrupted. Retrying.",
                        createdAtMs = t,
                        expiresAtMs = t + 3_000L
                    )
                )
                delay(1500L * retryCount)
                startPipeline(app)
            }
        } else {
            lifecycleScope.launch {
                val t = System.currentTimeMillis()
                app.container.audioQueue.submit(
                    AlertRequest(
                        id = "cam-fail-$t",
                        key = AlertKey("camera", detail = "failed"),
                        priority = AlertPriority.P1_CRITICAL,
                        text = "Camera detection stopped. Please use your cane and restart Drishti from the notification.",
                        createdAtMs = t,
                        expiresAtMs = t + 6_000L
                    )
                )
            }
        }
    }

    private fun stopPipeline() {
        cameraStarted = false
        pipelineStarting.set(false)
        val app = application as DrishtiApplication
        app.container.frameSource.stop()
        app.container.pitchMonitor.stop()
        app.container.tracker.reset()
        app.container.movementMonitor.reset()
        app.container.terrainAssessor.reset()
        app.container.obstacleEngine.reset()
        app.container.overheadProcessor.reset()
        app.container.obstacleAdvisor.reset()
        app.container.healthMonitor.update { it.copy(camera = SubsystemState.READY, analysisFps = 0f) }
    }

    override fun onDestroy() {
        stopPipeline()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            thermalListener?.let { listener -> runCatching { pm.removeThermalStatusListener(listener) } }
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Drishti Active Guidance",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps camera obstacle awareness and walking guidance active while screen is off."
        }
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val listenIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("trigger_voice", true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NavSessionService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Drishti Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_btn_speak_now, "Listen", listenIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "drishti_session_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.navassist.action.START_SESSION"
        const val ACTION_STOP = "com.navassist.action.STOP_SESSION"
        const val EXTRA_MODE = "extra_mode"
    }
}
