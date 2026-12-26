package com.navassist

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.navassist.core.model.AppMode
import com.navassist.hardware.VolumeButtonGestureDetector
import com.navassist.ui.screens.DashboardScreen
import com.navassist.ui.screens.DiagnosticsScreen
import com.navassist.ui.screens.EmergencyScreen
import com.navassist.ui.screens.IndoorScreen
import com.navassist.ui.screens.OutdoorScreen
import com.navassist.ui.screens.SafetyOnboardingScreen
import com.navassist.ui.screens.SettingsScreen
import com.navassist.ui.screens.VoiceAssistantScreen
import com.navassist.ui.theme.DrishtiTheme

private enum class SecondaryRoute {
    NONE,
    VOICE_ASSISTANT,
    SETTINGS,
    DIAGNOSTICS
}

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    private var volumeDetector: VolumeButtonGestureDetector? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestCorePermissions()

        val app = application as DrishtiApplication
        val orchestrator = app.container.orchestrator
        orchestrator.onRequestMicPermission = {
            requestCorePermissions()
        }
        volumeDetector = VolumeButtonGestureDetector {
            orchestrator.onHardwareVolumeDoublePress()
        }
        androidx.core.view.ViewCompat.addOnUnhandledKeyEventListener(window.decorView) { _, event ->
            handleVolumeKey(event)
        }
        handleIncomingIntent(intent, orchestrator)

        setContent {
            val uiState by orchestrator.uiState.collectAsState()
            var secondary by remember { mutableStateOf(SecondaryRoute.NONE) }

            DrishtiTheme(highContrastLight = uiState.settings.highContrastLight) {
                when {
                    uiState.settings.firstRunNoticeAckMs == 0L -> {
                        SafetyOnboardingScreen(onAcknowledge = orchestrator::onAcknowledgeFirstRun)
                    }
                    uiState.mode == AppMode.EMERGENCY -> {
                        EmergencyScreen(state = uiState, actions = orchestrator)
                    }
                    secondary == SecondaryRoute.VOICE_ASSISTANT -> {
                        VoiceAssistantScreen(
                            state = uiState,
                            actions = orchestrator,
                            onBack = { secondary = SecondaryRoute.NONE }
                        )
                    }
                    secondary == SecondaryRoute.SETTINGS -> {
                        SettingsScreen(
                            state = uiState,
                            actions = orchestrator,
                            onBack = { secondary = SecondaryRoute.NONE }
                        )
                    }
                    secondary == SecondaryRoute.DIAGNOSTICS -> {
                        DiagnosticsScreen(
                            state = uiState,
                            onBack = { secondary = SecondaryRoute.NONE }
                        )
                    }
                    uiState.mode == AppMode.INDOOR -> {
                        IndoorScreen(state = uiState, actions = orchestrator)
                    }
                    uiState.mode == AppMode.OUTDOOR -> {
                        OutdoorScreen(state = uiState, actions = orchestrator)
                    }
                    else -> {
                        DashboardScreen(
                            state = uiState,
                            actions = orchestrator,
                            onOpenVoiceAssistant = { secondary = SecondaryRoute.VOICE_ASSISTANT },
                            onOpenSettings = { secondary = SecondaryRoute.SETTINGS },
                            onOpenDiagnostics = { secondary = SecondaryRoute.DIAGNOSTICS }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val orchestrator = (application as DrishtiApplication).container.orchestrator
        handleIncomingIntent(intent, orchestrator)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumeKey(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumeKey(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun handleVolumeKey(event: KeyEvent): Boolean {
        val app = application as DrishtiApplication
        val orchestrator = app.container.orchestrator
        val ui = orchestrator.uiState.value
        val busy = ui.listeningState == com.navassist.voice.asr.ListeningState.LISTENING ||
            ui.listeningState == com.navassist.voice.asr.ListeningState.STARTING
        return volumeDetector?.onAndroidKeyEvent(
            event = event,
            enabled = ui.settings.volumeButtonActivationEnabled,
            mode = ui.settings.volumeGestureMode,
            isSessionBusy = busy
        ) == true
    }

    private fun handleIncomingIntent(intent: Intent?, orchestrator: DrishtiOrchestrator) {
        val fromAssistant = intent?.getBooleanExtra("from_assistant", false) == true ||
            intent?.action == Intent.ACTION_ASSIST
        orchestrator.initialize(fromAssistant)
        if (intent?.getBooleanExtra("trigger_voice", false) == true) {
            orchestrator.onHardwareVolumeDoublePress()
        }
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
