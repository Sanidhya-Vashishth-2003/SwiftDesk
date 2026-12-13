package com.swiftdesk.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.swiftdesk.app.crypto.PasswordAuth
import com.swiftdesk.app.data.AppConfigStore
import com.swiftdesk.app.data.NearbyDesk
import com.swiftdesk.app.data.SavedDesk
import com.swiftdesk.app.host.ScreenShareService
import com.swiftdesk.app.host.SwiftDeskAccessibilityService
import com.swiftdesk.app.media.H264SurfaceDecoder
import com.swiftdesk.app.media.PcmAudioPlayer
import com.swiftdesk.app.network.KeepAliveService
import com.swiftdesk.app.network.NetUtils
import com.swiftdesk.app.network.NetworkManager
import com.swiftdesk.app.network.TransportChannel
import com.swiftdesk.app.session.*
import com.swiftdesk.app.ui.HomeScreen
import com.swiftdesk.app.ui.RemoteSessionScreen
import com.swiftdesk.app.ui.theme.SwiftDeskTheme
import com.swiftdesk.app.ui.theme.SwiftPalette
import java.util.concurrent.ConcurrentHashMap

class MainActivity : ComponentActivity() {
    private lateinit var configStore: AppConfigStore
    private lateinit var networkManager: NetworkManager

    private var activeViewer: ViewerSession? = null
    private val hostRegistry = ConcurrentHashMap<String, AndroidHostSession>()
    private var pendingProjectionCallback: ((Boolean, String?) -> Unit)? = null
    private var pendingProjectionPreset: String = "ultra"
    private var pendingUploadDestDir: String = ""
    private var activityResumed: Boolean = false
    private var projectionLaunchedInForeground: Boolean = false

    // Observable UI state
    private val darkThemeState = mutableStateOf(true)
    private val relayConnectedState = mutableStateOf(false)
    private val relayDetailState = mutableStateOf("")
    private val savedDesksState = mutableStateOf<List<SavedDesk>>(emptyList())
    private val nearbyDesksState = mutableStateOf<List<NearbyDesk>>(emptyList())
    private val errorState = mutableStateOf<String?>(null)
    private val connectingMsgState = mutableStateOf<String?>(null)
    private val showSettingsState = mutableStateOf(false)
    private val incomingReqState = mutableStateOf<IncomingSessionRequest?>(null)
    private val passwordPromptState = mutableStateOf<PasswordPromptEvent?>(null)
    private val hostPeerNameState = mutableStateOf<String?>(null)

    // Session state
    private val inSessionState = mutableStateOf(false)
    private val sessionRemoteNameState = mutableStateOf("")
    private val sessionTransportState = mutableStateOf("")
    private val sessionFpsState = mutableStateOf(0)
    private val sessionRttState = mutableStateOf(0.0)
    private val sessionWState = mutableStateOf(1280)
    private val sessionHState = mutableStateOf(720)
    private val sessionMonitorsState = mutableStateOf<List<Pair<Int, String>>>(emptyList())
    private val sessionPlatformState = mutableStateOf("windows")
    private val sessionReconnectingState = mutableStateOf(false)
    private val chatListState = mutableStateOf<List<ChatEntry>>(emptyList())
    private val remotePathState = mutableStateOf("")
    private val remoteParentState = mutableStateOf("")
    private val remoteFilesState = mutableStateOf<List<FileItem>>(emptyList())
    private val fileStatusState = mutableStateOf<String?>(null)
    private val unattendedEnabledState = mutableStateOf(false)
    private val accessibilityEnabledState = mutableStateOf(false)

    private val notificationPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = pendingProjectionCallback
        pendingProjectionCallback = null
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            ScreenShareService.pendingStartResult = cb
            try {
                val svcIntent = Intent(this, ScreenShareService::class.java).apply {
                    putExtra(ScreenShareService.EXTRA_RESULT_CODE, res.resultCode)
                    putExtra(ScreenShareService.EXTRA_DATA, res.data)
                    putExtra(ScreenShareService.EXTRA_PRESET, pendingProjectionPreset)
                }
                startForegroundService(svcIntent)
            } catch (e: Exception) {
                val msg = "startForegroundService failed: ${e.javaClass.simpleName}: ${e.message}"
                errorState.value = msg
                ScreenShareService.completePendingStart(false, msg)
            }
        } else {
            val reason = if (!projectionLaunchedInForeground) {
                "Open SwiftDesk on the phone screen first (Android blocked background screen capture prompt)"
            } else {
                "Screen share prompt was canceled on phone (resultCode=${res.resultCode})"
            }
            errorState.value = reason
            cb?.invoke(false, reason)
        }
    }

    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@registerForActivityResult
            val name = queryFileName(uri)
            activeViewer?.uploadStream(name, bytes.size.toLong(), pendingUploadDestDir, bytes)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configStore = AppConfigStore(this)
        darkThemeState.value = configStore.darkTheme
        savedDesksState.value = configStore.getSavedDesks()
        unattendedEnabledState.value = configStore.unattendedEnabled

        networkManager = NetworkManager(
            deskId = configStore.deskId,
            deviceName = configStore.deviceName,
            onIncomingTransport = { tr -> handleIncomingTransport(tr) },
            onNearbyChanged = { list -> runOnUiThread { nearbyDesksState.value = list } },
            onRelayStatus = { ok, detail ->
                runOnUiThread {
                    relayConnectedState.value = ok
                    relayDetailState.value = detail
                }
            }
        )
        networkManager.start(configStore.relayUrl)
        KeepAliveService.update(this, "Desk ID: ${AppConfigStore.formatDeskId(configStore.deskId)} · Ready")

        accessibilityEnabledState.value = SwiftDeskAccessibilityService.instance != null
        SwiftDeskAccessibilityService.onConnectionChanged = { enabled ->
            runOnUiThread { accessibilityEnabledState.value = enabled }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val decoder = H264SurfaceDecoder(
            onStatsFps = { f -> runOnUiThread { sessionFpsState.value = f } },
            onVideoSize = { w, h -> runOnUiThread { sessionWState.value = w; sessionHState.value = h } },
            onRequestKeyframe = { activeViewer?.enqueue(com.swiftdesk.app.protocol.WireCodec.encodeFrame(com.swiftdesk.app.protocol.MsgType.REQUEST_KEYFRAME)) }
        )

        intent?.data?.toString()?.let { uri ->
            if (uri.startsWith("swiftdesk://", ignoreCase = true)) {
                startConnect(uri, configStore.defaultPreset, false, decoder)
            }
        }

        setContent {
            val isDark by darkThemeState
            SwiftDeskTheme(darkTheme = isDark) {
                if (inSessionState.value) {
                    RemoteSessionScreen(
                        remoteName = sessionRemoteNameState.value,
                        transportKind = sessionTransportState.value,
                        fps = sessionFpsState.value,
                        rttMs = sessionRttState.value,
                        videoWidth = sessionWState.value,
                        videoHeight = sessionHState.value,
                        monitors = sessionMonitorsState.value,
                        platform = sessionPlatformState.value,
                        reconnecting = sessionReconnectingState.value,
                        decoder = decoder,
                        chatEntries = chatListState.value,
                        remotePath = remotePathState.value,
                        remoteParent = remoteParentState.value,
                        remoteFiles = remoteFilesState.value,
                        fileStatus = fileStatusState.value,
                        onEnqueue = { frame -> activeViewer?.enqueue(frame) },
                        onSendChat = { txt -> activeViewer?.sendChat(txt) },
                        onPickUploadFile = { dest ->
                            pendingUploadDestDir = dest
                            filePickerLauncher.launch(arrayOf("*/*"))
                        },
                        onDisconnect = { disconnectViewer() }
                    )
                } else {
                    HomeScreen(
                        deskId = configStore.deskId,
                        deviceName = configStore.deviceName,
                        lanIp = NetUtils.getLocalLanIps().firstOrNull() ?: "127.0.0.1",
                        relayConnected = relayConnectedState.value,
                        relayDetail = relayDetailState.value,
                        darkTheme = isDark,
                        accessibilityEnabled = accessibilityEnabledState.value,
                        unattendedEnabled = unattendedEnabledState.value,
                        hostActivePeer = hostPeerNameState.value,
                        savedDesks = savedDesksState.value,
                        nearbyDesks = nearbyDesksState.value,
                        errorMessage = errorState.value,
                        onDismissError = { errorState.value = null },
                        onToggleTheme = {
                            val next = !darkThemeState.value
                            darkThemeState.value = next
                            configStore.darkTheme = next
                        },
                        onOpenSettings = { showSettingsState.value = true },
                        onScanQr = { startQrScan(decoder) },
                        onOpenAccessibility = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onOpenAppSettings = {
                            startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", packageName, null)
                                }
                            )
                        },
                        onStopHostSession = {
                            Thread { hostRegistry.values.toList().forEach { it.close() } }.start()
                        },
                        onConnect = { target, preset, viewOnly -> startConnect(target, preset, viewOnly, decoder) },
                        onToggleFavorite = { target ->
                            configStore.toggleFavorite(target)
                            savedDesksState.value = configStore.getSavedDesks()
                        },
                        onRemoveSaved = { target ->
                            configStore.removeSaved(target)
                            savedDesksState.value = configStore.getSavedDesks()
                        }
                    )
                }

                // Connecting Spinner Dialog
                connectingMsgState.value?.let { msg ->
                    AlertDialog(
                        onDismissRequest = { disconnectViewer() },
                        title = { Text("Connecting") },
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                Text(msg)
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { disconnectViewer() }) { Text("Cancel") }
                        }
                    )
                }

                // Incoming Request Modal
                incomingReqState.value?.let { req ->
                    AlertDialog(
                        onDismissRequest = {
                            req.future.complete(false)
                            incomingReqState.value = null
                        },
                        title = { Text("Incoming Connection", fontWeight = FontWeight.Bold) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("${req.clientName} wants to view/control this Android device.")
                                Text("Desk ID: ${AppConfigStore.formatDeskId(req.clientId)} · ${req.transport} · ${req.fingerprint}", style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    req.future.complete(true)
                                    incomingReqState.value = null
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = SwiftPalette.Success)
                            ) { Text("Accept") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                req.future.complete(false)
                                incomingReqState.value = null
                            }) { Text("Decline", color = SwiftPalette.Danger) }
                        }
                    )
                }

                // Unattended Password Prompt
                passwordPromptState.value?.let { prompt ->
                    var pwd by remember { mutableStateOf("") }
                    AlertDialog(
                        onDismissRequest = {
                            prompt.future.cancel(true)
                            passwordPromptState.value = null
                        },
                        title = { Text("Password Required") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Enter unattended password for ${prompt.remoteName}")
                                OutlinedTextField(value = pwd, onValueChange = { pwd = it }, label = { Text("Password") }, singleLine = true)
                            }
                        },
                        confirmButton = {
                            Button(onClick = {
                                prompt.future.complete(pwd)
                                passwordPromptState.value = null
                            }) { Text("Unlock") }
                        },
                        dismissButton = {
                            Row {
                                if (prompt.allowSkip) {
                                    TextButton(onClick = {
                                        prompt.future.complete("")
                                        passwordPromptState.value = null
                                    }) { Text("Ask Approval") }
                                }
                                TextButton(onClick = {
                                    prompt.future.cancel(true)
                                    passwordPromptState.value = null
                                }) { Text("Cancel") }
                            }
                        }
                    )
                }

                // Settings Dialog
                if (showSettingsState.value) {
                    var name by remember { mutableStateOf(configStore.deviceName) }
                    var relay by remember { mutableStateOf(configStore.relayUrl) }
                    var newPwd by remember { mutableStateOf("") }
                    var reqApproval by remember { mutableStateOf(configStore.requireApproval) }

                    AlertDialog(
                        onDismissRequest = { showSettingsState.value = false },
                        title = { Text("SwiftDesk Settings", fontWeight = FontWeight.Bold) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Device Name") }, singleLine = true)
                                OutlinedTextField(
                                    value = relay,
                                    onValueChange = { relay = it },
                                    label = { Text("Relay Hub URL (optional for Internet ID)") },
                                    placeholder = { Text("ws://192.168.1.10:8765") },
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = newPwd,
                                    onValueChange = { newPwd = it },
                                    label = { Text("Set Unattended Password (blank keeps current)") },
                                    singleLine = true
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = reqApproval, onCheckedChange = { reqApproval = it })
                                    Text("Require Accept popup", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        },
                        confirmButton = {
                            Button(onClick = {
                                if (name.isNotBlank()) configStore.deviceName = name
                                configStore.relayUrl = relay
                                configStore.requireApproval = reqApproval
                                if (newPwd.isNotEmpty()) {
                                    configStore.unattendedHash = PasswordAuth.hashPassword(newPwd)
                                    unattendedEnabledState.value = true
                                }
                                networkManager.setRelayUrl(relay)
                                showSettingsState.value = false
                            }) { Text("Save") }
                        },
                        dismissButton = {
                            Row {
                                if (configStore.unattendedEnabled) {
                                    TextButton(onClick = {
                                        configStore.unattendedHash = ""
                                        unattendedEnabledState.value = false
                                        showSettingsState.value = false
                                    }) { Text("Clear Pwd") }
                                }
                                TextButton(onClick = { showSettingsState.value = false }) { Text("Cancel") }
                            }
                        }
                    )
                }
            }
        }
    }

    private fun startConnect(rawTarget: String, preset: String, viewOnly: Boolean, decoder: H264SurfaceDecoder) {
        val target = AppConfigStore.normalizeTarget(rawTarget)
        if (target.isEmpty()) {
            errorState.value = "Please enter a 9-digit Desk ID or LAN IP address."
            return
        }
        errorState.value = null
        connectingMsgState.value = "Probing LAN Direct, P2P, and Relay..."
        chatListState.value = emptyList()
        fileStatusState.value = null

        Thread({
            try {
                val tr = networkManager.connectToTarget(target) { newRelay ->
                    configStore.relayUrl = newRelay
                }
                val vs = ViewerSession(
                    context = this,
                    configStore = configStore,
                    networkManager = networkManager,
                    transport = tr,
                    target = target,
                    preset = preset,
                    viewOnly = viewOnly,
                    decoder = decoder,
                    audioPlayer = PcmAudioPlayer(),
                    onStatusText = { s -> runOnUiThread { connectingMsgState.value = s } },
                    onPasswordPrompt = { ev ->
                        runOnUiThread {
                            connectingMsgState.value = null
                            passwordPromptState.value = ev
                        }
                    },
                    onConnected = { rName, kind, _, mons, plat ->
                        runOnUiThread {
                            connectingMsgState.value = null
                            sessionReconnectingState.value = false
                            savedDesksState.value = configStore.getSavedDesks()
                            sessionRemoteNameState.value = rName
                            sessionTransportState.value = kind
                            sessionMonitorsState.value = mons
                            sessionPlatformState.value = plat
                            inSessionState.value = true
                            KeepAliveService.update(this, "Connected to $rName")
                        }
                    },
                    onReconnecting = { rec, kind ->
                        runOnUiThread {
                            sessionReconnectingState.value = rec
                            if (!rec) sessionTransportState.value = kind
                        }
                    },
                    onRttMs = { ms -> runOnUiThread { sessionRttState.value = ms } },
                    onRemoteFiles = { path, parent, list ->
                        runOnUiThread {
                            remotePathState.value = path
                            remoteParentState.value = parent
                            remoteFilesState.value = list
                        }
                    },
                    onFileProgress = { st -> runOnUiThread { fileStatusState.value = st } },
                    onChat = { entry -> runOnUiThread { chatListState.value = chatListState.value + entry } },
                    onClosed = { err ->
                        runOnUiThread {
                            connectingMsgState.value = null
                            sessionReconnectingState.value = false
                            inSessionState.value = false
                            KeepAliveService.update(this, "Desk ID: ${AppConfigStore.formatDeskId(configStore.deskId)} · Ready")
                            if (!err.isNullOrBlank()) errorState.value = err
                        }
                    }
                )
                activeViewer = vs
                vs.startAsync()
            } catch (e: Exception) {
                runOnUiThread {
                    connectingMsgState.value = null
                    errorState.value = e.message ?: "Failed to connect"
                }
            }
        }, "android-connect").apply { isDaemon = true; start() }
    }

    private fun startQrScan(decoder: H264SurfaceDecoder) {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            val scanner = GmsBarcodeScanning.getClient(this, options)
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue?.trim()
                    if (!raw.isNullOrEmpty()) {
                        startConnect(raw, configStore.defaultPreset, false, decoder)
                    }
                }
                .addOnFailureListener { err ->
                    errorState.value = "QR scanner unavailable (${err.message}). Paste the swiftdesk:// invite link instead."
                }
        } catch (e: Exception) {
            errorState.value = "QR scanner unavailable (${e.message}). Paste the swiftdesk:// invite link instead."
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val uri = intent.data?.toString() ?: return
        if (uri.startsWith("swiftdesk://", ignoreCase = true)) {
            errorState.value = "Invite received. Tap Connect or Paste Link."
        }
    }

    private fun disconnectViewer() {
        connectingMsgState.value = null
        sessionReconnectingState.value = false
        inSessionState.value = false
        KeepAliveService.update(this, "Desk ID: ${AppConfigStore.formatDeskId(configStore.deskId)} · Ready")
        val v = activeViewer
        activeViewer = null
        if (v != null) Thread { v.close() }.start()
    }

    private fun handleIncomingTransport(tr: TransportChannel) {
        val hs = AndroidHostSession(
            context = this,
            configStore = configStore,
            transport = tr,
            hostRegistry = hostRegistry,
            onApprovalNeeded = { req -> runOnUiThread { incomingReqState.value = req } },
            onScreenShareNeeded = { preset, cb ->
                if (ScreenShareService.activeService?.isCapturing() == true) {
                    ScreenShareService.activeService?.reconfigurePreset(preset)
                    cb(true, null)
                } else {
                    pendingProjectionPreset = preset
                    pendingProjectionCallback = cb
                    runOnUiThread {
                        projectionLaunchedInForeground = activityResumed
                        KeepAliveService.update(this, "Incoming control request — allow screen share")
                        if (!projectionLaunchedInForeground) {
                            // Try bringing SwiftDesk to front so OS screen capture dialog is not blocked by Xiaomi/Android
                            runCatching {
                                startActivity(
                                    Intent(this, MainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                    }
                                )
                            }
                        }
                        try {
                            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                // Default to Entire Screen on Android 14+ instead of Single App!
                                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                            } else {
                                mpm.createScreenCaptureIntent()
                            }
                            projectionLauncher.launch(captureIntent)
                        } catch (e: Exception) {
                            pendingProjectionCallback = null
                            cb(false, "createScreenCaptureIntent failed: ${e.javaClass.simpleName}: ${e.message}")
                        }
                    }
                }
            },
            onHostStatus = { active, peer ->
                runOnUiThread {
                    hostPeerNameState.value = if (active) peer else null
                    if (active) {
                        KeepAliveService.update(this, "Sharing screen with $peer")
                        window?.decorView?.postInvalidateDelayed(250)
                        window?.decorView?.postInvalidateDelayed(700)
                    } else {
                        KeepAliveService.update(this, "Desk ID: ${AppConfigStore.formatDeskId(configStore.deskId)} · Ready")
                    }
                }
            },
            onChat = { entry -> runOnUiThread { chatListState.value = chatListState.value + entry } }
        )
        hs.startAsync()
    }

    private fun queryFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return "upload_${System.currentTimeMillis()}"
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        accessibilityEnabledState.value = SwiftDeskAccessibilityService.instance != null
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) {
            networkManager.stop()
            activeViewer?.close()
            hostRegistry.values.toList().forEach { it.close() }
            stopService(Intent(this, KeepAliveService::class.java))
        }
        super.onDestroy()
    }
}
