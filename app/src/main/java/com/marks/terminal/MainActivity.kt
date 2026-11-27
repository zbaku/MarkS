package com.marks.terminal

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import com.marks.terminal.service.BridgeFileHandlers
import com.marks.terminal.service.SafHost
import com.marks.terminal.state.TerminalAppState
import com.marks.terminal.ui.TerminalScreen

/**
 * Thin Activity entrypoint: edge-to-edge setup, SAF ActivityResult bridge,
 * incoming ACTION_SEND capture, notification session routing, and debug runners.
 */
class MainActivity : ComponentActivity(), SafHost {
    private var incomingIntent by mutableStateOf<Intent?>(null)
    private var activeAppState: TerminalAppState? = null
    @Volatile
    private var pendingSafCallback: ((List<Uri>) -> Unit)? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional notification permission */ }

    private val safOpenSingle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        consumeSaf(if (uri != null) listOf(uri) else emptyList())
    }
    private val safOpenMulti = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        consumeSaf(uris)
    }
    private val safTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        consumeSaf(if (uri != null) listOf(uri) else emptyList())
    }
    private val safCreate = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        consumeSaf(if (uri != null) listOf(uri) else emptyList())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(0xFF0E0F12.toInt()),
        )
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        BridgeFileHandlers.registerSafHost(this)
        incomingIntent = intent
        val composeView = ComposeView(this).apply {
            (this as AbstractComposeView).consumeWindowInsets = false
            setContent {
                val scope = rememberCoroutineScope()
                var drawerOpen by remember { mutableStateOf(false) }
                val appState = remember {
                    TerminalAppState(
                        context = this@MainActivity,
                        scope = scope,
                        onDrawerToggle = { open -> drawerOpen = open },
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
                    incomingIntent?.let {
                        incomingIntent = null
                        handleIntent(it, appState)
                    }
                }

                TerminalScreen(
                    state = appState,
                    drawerOpen = drawerOpen,
                    onDrawerOpenChange = { drawerOpen = it },
                )
            }
        }
        setContentView(composeView)
    }

    override fun onDestroy() {
        BridgeFileHandlers.registerSafHost(null)
        consumeSaf(emptyList())
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        activeAppState?.onAppResumed()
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

    override fun launchSafOpen(multiple: Boolean, mimeTypes: Array<String>, onResult: (List<Uri>) -> Unit) = runSaf(onResult) {
        if (multiple) safOpenMulti.launch(mimeTypes) else safOpenSingle.launch(mimeTypes)
    }

    override fun launchSafTree(onResult: (List<Uri>) -> Unit) = runSaf(onResult) { safTree.launch(null) }

    override fun launchSafCreate(suggestedName: String, mimeType: String, onResult: (List<Uri>) -> Unit) =
        runSaf(onResult) { safCreate.launch(suggestedName) }

    private fun runSaf(onResult: (List<Uri>) -> Unit, launch: () -> Unit) {
        runOnUiThread {
            pendingSafCallback?.invoke(emptyList())
            pendingSafCallback = onResult
            runCatching(launch).onFailure { consumeSaf(emptyList()) }
        }
    }

    private fun consumeSaf(uris: List<Uri>) {
        val cb = pendingSafCallback
        pendingSafCallback = null
        cb?.invoke(uris)
    }

    private fun handleIntent(intent: Intent, appState: TerminalAppState) {
        BridgeFileHandlers.handleIncomingShareIntent(this, intent) { msg -> appState.showToast(msg) }
        val targetSessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
        if (targetSessionId > 0) appState.focusSessionById(targetSessionId)
        val debugView = intent.getStringExtra(EXTRA_DEBUG_VIEW)
        if (!debugView.isNullOrBlank()) appState.applyDebugView(debugView)
        val debugAction = intent.getStringExtra(EXTRA_DEBUG_ACTION)
        if (!debugAction.isNullOrBlank()) appState.queueDebugAction(debugAction)
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_DEBUG_VIEW = "debug_view"
        const val EXTRA_DEBUG_ACTION = "debug_action"
    }
}
