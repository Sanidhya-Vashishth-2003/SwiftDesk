package com.swiftdesk.app.ui

import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.swiftdesk.app.media.H264SurfaceDecoder
import com.swiftdesk.app.protocol.MouseBtn
import com.swiftdesk.app.protocol.MsgType
import com.swiftdesk.app.protocol.WireCodec
import com.swiftdesk.app.session.ChatEntry
import com.swiftdesk.app.session.FileItem
import com.swiftdesk.app.ui.theme.SwiftPalette
import org.json.JSONObject
import kotlin.math.hypot

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun RemoteSessionScreen(
    remoteName: String,
    transportKind: String,
    fps: Int,
    rttMs: Double,
    videoWidth: Int,
    videoHeight: Int,
    monitors: List<Pair<Int, String>>,
    platform: String,
    reconnecting: Boolean,
    decoder: H264SurfaceDecoder,
    chatEntries: List<ChatEntry>,
    remotePath: String,
    remoteParent: String,
    remoteFiles: List<FileItem>,
    fileStatus: String?,
    onEnqueue: (ByteArray) -> Unit,
    onSendChat: (String) -> Unit,
    onPickUploadFile: (destDir: String) -> Unit,
    onDisconnect: () -> Unit
) {
    var trackpadMode by remember { mutableStateOf(true) }
    var audioOn by remember { mutableStateOf(false) }
    var toolbarExpanded by remember { mutableStateOf(true) }
    var showQuickKeys by remember { mutableStateOf(false) }
    var showChat by remember { mutableStateOf(false) }
    var showFiles by remember { mutableStateOf(false) }
    var selectedQuality by remember { mutableStateOf("ultra") }
    var selectedMonitor by remember { mutableStateOf(0) }

    // Trackpad virtual cursor in normalized [0..1]
    var cursorX by remember { mutableStateOf(0.5f) }
    var cursorY by remember { mutableStateOf(0.5f) }

    // Pinch zoom & pan state
    var zoomScale by remember { mutableStateOf(1.0f) }
    var panX by remember { mutableStateOf(0f) }
    var panY by remember { mutableStateOf(0f) }

    // Hidden soft-keyboard input capture
    var kbdText by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboardCtrl = LocalSoftwareKeyboardController.current

    // Touch gesture tracking
    var lastX by remember { mutableStateOf(0f) }
    var lastY by remember { mutableStateOf(0f) }
    var downX by remember { mutableStateOf(0f) }
    var downY by remember { mutableStateOf(0f) }
    var downTs by remember { mutableStateOf(0L) }
    var maxPtrs by remember { mutableStateOf(1) }
    var prevTwoDist by remember { mutableStateOf(0f) }
    var prevTwoMidY by remember { mutableStateOf(0f) }
    var twoFingerMoved by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF050814))
    ) {
        // Aspect-fit hardware video SurfaceView
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val vidAspect = if (videoWidth > 0 && videoHeight > 0) videoWidth.toFloat() / videoHeight.toFloat() else (16f / 9f)
            val boxAspect = boxW / boxH
            val (surfW, surfH) = if (vidAspect > boxAspect) {
                boxW to (boxW / vidAspect)
            } else {
                (boxH * vidAspect) to boxH
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInteropFilter { ev ->
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = ev.x; downY = ev.y
                                lastX = ev.x; lastY = ev.y
                                downTs = System.currentTimeMillis()
                                maxPtrs = 1
                                twoFingerMoved = false
                                if (!trackpadMode) {
                                    val nx = ((ev.x - (boxW - surfW) / 2f) / surfW).coerceIn(0f, 1f)
                                    val ny = ((ev.y - (boxH - surfH) / 2f) / surfH).coerceIn(0f, 1f)
                                    cursorX = nx; cursorY = ny
                                    onEnqueue(WireCodec.packMouseButton(MouseBtn.LEFT, true, nx, ny))
                                }
                                true
                            }
                            MotionEvent.ACTION_POINTER_DOWN -> {
                                maxPtrs = maxOf(maxPtrs, ev.pointerCount)
                                if (ev.pointerCount == 2) {
                                    prevTwoDist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                                    prevTwoMidY = (ev.getY(0) + ev.getY(1)) / 2f
                                }
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (ev.pointerCount == 1 && maxPtrs == 1) {
                                    val dx = ev.x - lastX
                                    val dy = ev.y - lastY
                                    lastX = ev.x; lastY = ev.y
                                    if (trackpadMode) {
                                        cursorX = (cursorX + (dx / (boxW * 0.72f))).coerceIn(0f, 1f)
                                        cursorY = (cursorY + (dy / (boxH * 0.72f))).coerceIn(0f, 1f)
                                        onEnqueue(WireCodec.packMouseMove(cursorX, cursorY))
                                    } else {
                                        val nx = ((ev.x - (boxW - surfW) / 2f) / surfW).coerceIn(0f, 1f)
                                        val ny = ((ev.y - (boxH - surfH) / 2f) / surfH).coerceIn(0f, 1f)
                                        cursorX = nx; cursorY = ny
                                        onEnqueue(WireCodec.packMouseMove(nx, ny))
                                    }
                                } else if (ev.pointerCount == 2) {
                                    val dist = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                                    val midY = (ev.getY(0) + ev.getY(1)) / 2f
                                    if (prevTwoDist > 10f && kotlin.math.abs(dist - prevTwoDist) > 12f) {
                                        val ratio = dist / prevTwoDist
                                        zoomScale = (zoomScale * ratio).coerceIn(1f, 3.5f)
                                        if (zoomScale <= 1.02f) { panX = 0f; panY = 0f }
                                        prevTwoDist = dist
                                        twoFingerMoved = true
                                    } else {
                                        val scrollDy = ((midY - prevTwoMidY) * 2.4f).toInt()
                                        if (kotlin.math.abs(scrollDy) >= 8) {
                                            onEnqueue(WireCodec.packMouseWheel(0, scrollDy, cursorX, cursorY))
                                            prevTwoMidY = midY
                                            twoFingerMoved = true
                                        }
                                    }
                                }
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                val dist = hypot(ev.x - downX, ev.y - downY)
                                val dt = System.currentTimeMillis() - downTs
                                if (!trackpadMode) {
                                    onEnqueue(WireCodec.packMouseButton(MouseBtn.LEFT, false, cursorX, cursorY))
                                } else {
                                    if (maxPtrs >= 2 && !twoFingerMoved && dt < 350) {
                                        // 2-finger tap = Right click
                                        onEnqueue(WireCodec.packMouseButton(MouseBtn.RIGHT, true, cursorX, cursorY))
                                        onEnqueue(WireCodec.packMouseButton(MouseBtn.RIGHT, false, cursorX, cursorY))
                                    } else if (maxPtrs == 1 && dist < 18f && dt < 280) {
                                        // 1-finger tap = Left click
                                        onEnqueue(WireCodec.packMouseButton(MouseBtn.LEFT, true, cursorX, cursorY))
                                        onEnqueue(WireCodec.packMouseButton(MouseBtn.LEFT, false, cursorX, cursorY))
                                    }
                                }
                                true
                            }
                            else -> true
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val density = androidx.compose.ui.platform.LocalDensity.current
                val wDp = with(density) { surfW.toDp() }
                val hDp = with(density) { surfH.toDp() }

                Box(
                    modifier = Modifier
                        .size(wDp, hDp)
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panX,
                            translationY = panY
                        )
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                        decoder.attachSurface(holder.surface)
                                    }
                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        decoder.attachSurface(null)
                                    }
                                })
                            }
                        }
                    )

                    // Crisp virtual cursor dot in Trackpad mode
                    if (trackpadMode) {
                        val cxDp = wDp * cursorX
                        val cyDp = hDp * cursorY
                        Box(
                            modifier = Modifier
                                .offset(x = cxDp - 6.dp, y = cyDp - 6.dp)
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.85f))
                                .padding(2.dp)
                                .clip(CircleShape)
                                .background(SwiftPalette.AccentPrimary)
                        )
                    }
                }
            }
        }

        // Hidden BasicTextField to drive real Android soft keyboard typing onto Remote Desktop
        BasicTextField(
            value = kbdText,
            onValueChange = { newVal ->
                if (newVal.length > kbdText.length) {
                    val added = newVal.substring(kbdText.length)
                    if (added == "\n") {
                        onEnqueue(WireCodec.packKeyEvent(0x0D, true))
                        onEnqueue(WireCodec.packKeyEvent(0x0D, false))
                    } else {
                        onEnqueue(WireCodec.encodeJsonFrame(MsgType.TEXT_INPUT, JSONObject().put("text", added)))
                    }
                } else if (newVal.length < kbdText.length) {
                    onEnqueue(WireCodec.packKeyEvent(0x08, true))
                    onEnqueue(WireCodec.packKeyEvent(0x08, false))
                }
                kbdText = if (newVal.length > 40) newVal.takeLast(10) else newVal
            },
            textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
            modifier = Modifier
                .size(1.dp)
                .focusRequester(focusRequester)
        )

        // FLOATING TOP SESSION BAR
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 8.dp, start = 10.dp, end = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!toolbarExpanded) {
                SmallFloatingActionButton(
                    onClick = { toolbarExpanded = true },
                    containerColor = Color(0xD912192E),
                    contentColor = Color.White
                ) {
                    Icon(Icons.Rounded.ExpandMore, contentDescription = "Show controls")
                }
            } else {
                Surface(
                    color = Color(0xE612192E),
                    shape = RoundedCornerShape(20.dp),
                    tonalElevation = 8.dp
                ) {
                    Row(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(SwiftPalette.Success))
                        Text(
                            "$remoteName · $fps FPS · ${"%.0f".format(rttMs)}ms",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )

                        IconButton(onClick = { trackpadMode = !trackpadMode }) {
                            Icon(
                                if (trackpadMode) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                                contentDescription = "Touch mode",
                                tint = SwiftPalette.AccentTextDark
                            )
                        }

                        IconButton(onClick = {
                            focusRequester.requestFocus()
                            keyboardCtrl?.show()
                        }) {
                            Icon(Icons.Rounded.Keyboard, contentDescription = "Keyboard", tint = Color.White)
                        }

                        IconButton(onClick = { showQuickKeys = !showQuickKeys }) {
                            Icon(Icons.Rounded.Terminal, contentDescription = "Quick keys", tint = if (showQuickKeys) SwiftPalette.AccentTextDark else Color.White)
                        }

                        IconButton(onClick = {
                            audioOn = !audioOn
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.TOGGLE_AUDIO, JSONObject().put("enabled", audioOn)))
                        }) {
                            Icon(
                                if (audioOn) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeOff,
                                contentDescription = "Audio",
                                tint = if (audioOn) SwiftPalette.Success else Color.White
                            )
                        }

                        IconButton(onClick = {
                            showFiles = true
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.FILE_LIST_REQ, JSONObject().put("req_id", "1").put("path", "")))
                        }) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = "Files", tint = Color.White)
                        }

                        IconButton(onClick = { showChat = true }) {
                            Icon(Icons.Rounded.Chat, contentDescription = "Chat", tint = Color.White)
                        }

                        if (monitors.size > 1) {
                            IconButton(onClick = {
                                selectedMonitor = (selectedMonitor + 1) % monitors.size
                                onEnqueue(WireCodec.encodeJsonFrame(MsgType.SET_MONITOR, JSONObject().put("monitor_index", monitors[selectedMonitor].first)))
                            }) {
                                Icon(Icons.Rounded.Monitor, contentDescription = "Switch monitor", tint = Color.White)
                            }
                        }

                        IconButton(onClick = {
                            selectedQuality = when (selectedQuality) {
                                "ultra" -> "balanced"
                                "balanced" -> "crisp"
                                else -> "ultra"
                            }
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.SET_QUALITY, JSONObject().put("preset", selectedQuality)))
                        }) {
                            Icon(Icons.Rounded.Speed, contentDescription = "Quality", tint = Color.White)
                        }

                        IconButton(onClick = { toolbarExpanded = false }) {
                            Icon(Icons.Rounded.ExpandLess, contentDescription = "Minimize bar", tint = Color.White)
                        }

                        Button(
                            onClick = onDisconnect,
                            colors = ButtonDefaults.buttonColors(containerColor = SwiftPalette.Danger),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.CallEnd, contentDescription = "Disconnect", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // QUICK KEYS & SYSTEM ACTIONS STRIP
            AnimatedVisibility(visible = reconnecting) {
                Surface(color = Color(0xF2F59E0B), shape = RoundedCornerShape(16.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color(0xFF0F172A))
                        Text("Connection interrupted — reconnecting...", color = Color(0xFF0F172A), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            AnimatedVisibility(visible = showQuickKeys && toolbarExpanded) {
                Surface(color = Color(0xE612192E), shape = RoundedCornerShape(14.dp)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val sendKeyTap = { vk: Int ->
                            onEnqueue(WireCodec.packKeyEvent(vk, true))
                            onEnqueue(WireCodec.packKeyEvent(vk, false))
                        }
                        QuickPill("Mode: ${if (trackpadMode) "Trackpad" else "Direct"}") { trackpadMode = !trackpadMode }
                        QuickPill("Esc") { sendKeyTap(0x1B) }
                        QuickPill("Tab") { sendKeyTap(0x09) }
                        QuickPill("Win") { sendKeyTap(0x5B) }
                        QuickPill("Alt+Tab") {
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.SPECIAL_ACTION, JSONObject().put("action", "alt_tab")))
                        }
                        QuickPill("Desktop") {
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.SPECIAL_ACTION, JSONObject().put("action", "show_desktop")))
                        }
                        QuickPill("Task Mgr") {
                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.SPECIAL_ACTION, JSONObject().put("action", "task_manager")))
                        }
                        if (platform == "android") {
                            QuickPill("Back") {
                                onEnqueue(WireCodec.encodeJsonFrame(MsgType.SPECIAL_ACTION, JSONObject().put("action", "android_back")))
                            }
                            QuickPill("Home") {
                                onEnqueue(WireCodec.encodeJsonFrame(MsgType.SPECIAL_ACTION, JSONObject().put("action", "android_home")))
                            }
                        }
                        QuickPill("Reset Zoom") { zoomScale = 1f; panX = 0f; panY = 0f }
                    }
                }
            }
        }

        // FILE TRANSFER SHEET
        if (showFiles) {
            ModalBottomSheet(onDismissRequest = { showFiles = false }) {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Remote Files", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(remotePath.ifBlank { "Remote Home" }, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (remoteParent.isNotEmpty()) {
                                OutlinedButton(onClick = {
                                    onEnqueue(WireCodec.encodeJsonFrame(MsgType.FILE_LIST_REQ, JSONObject().put("req_id", "1").put("path", remoteParent)))
                                }) {
                                    Text("Up")
                                }
                            }
                            Button(onClick = { onPickUploadFile(remotePath) }) {
                                Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Upload")
                            }
                        }
                    }

                    if (!fileStatus.isNullOrBlank()) {
                        Text(fileStatus, fontSize = 12.sp, color = SwiftPalette.Success)
                    }

                    LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                        items(remoteFiles) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (item.isDir) {
                                            onEnqueue(WireCodec.encodeJsonFrame(MsgType.FILE_LIST_REQ, JSONObject().put("req_id", "1").put("path", item.path)))
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                                    Icon(
                                        if (item.isDir) Icons.Rounded.Folder else Icons.Rounded.InsertDriveFile,
                                        contentDescription = null,
                                        tint = SwiftPalette.AccentTextDark
                                    )
                                    Text(item.name, fontSize = 13.sp)
                                }
                                if (!item.isDir) {
                                    TextButton(onClick = {
                                        val tid = System.nanoTime().toString(16)
                                        onEnqueue(
                                            WireCodec.encodeJsonFrame(
                                                MsgType.FILE_DOWNLOAD_REQ,
                                                JSONObject().put("transfer_id", tid).put("path", item.path)
                                            )
                                        )
                                    }) {
                                        Text("Download")
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }
        }

        // CHAT SHEET
        if (showChat) {
            ModalBottomSheet(onDismissRequest = { showChat = false }) {
                var msgDraft by remember { mutableStateOf("") }
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 280.dp, max = 440.dp).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Live Encrypted Chat", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(chatEntries) { c ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (c.fromSelf) Arrangement.End else Arrangement.Start
                            ) {
                                Surface(
                                    color = if (c.fromSelf) SwiftPalette.AccentPrimary else MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(
                                        c.text,
                                        color = if (c.fromSelf) Color.White else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = msgDraft,
                            onValueChange = { msgDraft = it },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("Type a message...") },
                            singleLine = true
                        )
                        Button(onClick = {
                            if (msgDraft.isNotBlank()) {
                                onSendChat(msgDraft.trim())
                                msgDraft = ""
                            }
                        }) {
                            Icon(Icons.Rounded.Send, contentDescription = "Send")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickPill(label: String, onClick: () -> Unit) {
    Surface(
        color = Color(0x24FFFFFF),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clickable { onClick() }
    ) {
        Text(
            label,
            color = Color.White,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}
