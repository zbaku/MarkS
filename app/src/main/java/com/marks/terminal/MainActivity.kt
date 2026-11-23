package com.marks.terminal

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.TerminalScreen
import kotlinx.coroutines.launch

/**
 * Thin Activity entrypoint: edge-to-edge setup, notification permission,
 * incoming ACTION_SEND / notification session routing, and debug view intents.
 */
class MainActivity : ComponentActivity() {
    private var incomingIntent by mutableStateOf<Intent?>(null)
    private var activeAppState: TerminalAppState? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional notification permission */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0xFF000000.toInt()),
            navigationBarStyle = SystemBarStyle.dark(0xFF0E0F12.toInt()),
        )
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        incomingIntent = intent
        setContent {
            val scope = rememberCoroutineScope()
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            val appState = remember {
                TerminalAppState(
                    context = this,
                    scope = scope,
                    onDrawerToggle = { open ->
                        scope.launch { if (open) drawerState.open() else drawerState.close() }
                    },
                )
            }
            activeAppState = appState

            DisposableEffect(appState) {
                appState.startOrReconnect(resetKind = null)
                onDispose {
                    activeAppState = null
                    appState.dispose()
                }
            }

            LaunchedEffect(incomingIntent) {
                incomingIntent?.let { handleIntent(it, appState) }
            }

            TerminalScreen(state = appState, drawerState = drawerState)
        }
    }

    override fun onStop() {
        super.onStop()
        activeAppState?.saveAllSnapshotsAsync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        incomingIntent = intent
    }

    private fun handleIntent(intent: Intent, appState: TerminalAppState) {
        if (intent.action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrEmpty()) {
                appState.copySharedText(sharedText)
            }
        }
        val targetSessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
        if (targetSessionId > 0) {
            appState.focusSessionById(targetSessionId)
        }
        val debugView = intent.getStringExtra(EXTRA_DEBUG_VIEW)
        if (!debugView.isNullOrBlank()) {
            appState.applyDebugView(debugView)
        }
        val debugAction = intent.getStringExtra(EXTRA_DEBUG_ACTION)
        if (!debugAction.isNullOrBlank()) {
            appState.queueDebugAction(debugAction)
        }
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_DEBUG_VIEW = "debug_view"
        const val EXTRA_DEBUG_ACTION = "debug_action"
    }
}
