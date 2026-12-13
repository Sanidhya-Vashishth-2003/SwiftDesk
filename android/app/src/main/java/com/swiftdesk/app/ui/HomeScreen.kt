package com.swiftdesk.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swiftdesk.app.data.AppConfigStore
import com.swiftdesk.app.data.NearbyDesk
import com.swiftdesk.app.data.SavedDesk
import com.swiftdesk.app.ui.theme.SwiftPalette

@Composable
fun HomeScreen(
    deskId: String,
    deviceName: String,
    lanIp: String,
    relayConnected: Boolean,
    relayDetail: String,
    darkTheme: Boolean,
    accessibilityEnabled: Boolean,
    unattendedEnabled: Boolean,
    hostActivePeer: String?,
    savedDesks: List<SavedDesk>,
    nearbyDesks: List<NearbyDesk>,
    errorMessage: String?,
    onDismissError: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    onScanQr: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onStopHostSession: () -> Unit,
    onConnect: (target: String, preset: String, viewOnly: Boolean) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onRemoveSaved: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var targetInput by remember { mutableStateOf("") }
    var selectedPreset by remember { mutableStateOf("ultra") }
    var viewOnly by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf(0) } // 0 = Recent, 1 = Nearby
    var copiedFeedback by remember { mutableStateOf(false) }
    var entered by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { entered = true }

    val pulse = rememberInfiniteTransition(label = "pulse")
    val dotScale by pulse.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
        label = "dotScale"
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 28.dp)
        ) {
            // TOP BAR
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Brush.linearGradient(listOf(Color(0xFF2563EB), Color(0xFF06B6D4)))),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Bolt, contentDescription = null, tint = Color.White)
                        }
                        Column {
                            Text("SwiftDesk", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            Text(
                                if (relayConnected) "Ready · Relay & LAN" else "LAN Direct Ready",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .scale(dotScale)
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (relayConnected) SwiftPalette.Success else SwiftPalette.Warning)
                        )
                        IconButton(onClick = onToggleTheme) {
                            Icon(
                                if (darkTheme) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                contentDescription = "Toggle theme"
                            )
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Rounded.Tune, contentDescription = "Settings")
                        }
                    }
                }
            }

            // ACTIVE HOST SHARING BANNER
            if (!hostActivePeer.isNullOrBlank()) {
                item {
                    Surface(
                        color = SwiftPalette.Success.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, SwiftPalette.Success.copy(alpha = 0.4f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("$hostActivePeer is viewing this device", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                                Text("Encrypted screen share active", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Button(
                                onClick = onStopHostSession,
                                colors = ButtonDefaults.buttonColors(containerColor = SwiftPalette.Danger),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Stop", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // ERROR ALERT
            if (!errorMessage.isNullOrBlank()) {
                item {
                    Surface(
                        color = SwiftPalette.Danger.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, SwiftPalette.Danger.copy(alpha = 0.4f))
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(errorMessage, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                            IconButton(onClick = onDismissError, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }

            // CONNECT CARD (PRIMARY FOCAL POINT ON MOBILE)
            item {
                AnimatedVisibility(visible = entered, enter = fadeIn(tween(240)) + slideInVertically(tween(240)) { 18 }) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, SwiftPalette.AccentPrimary.copy(alpha = 0.4f))
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("REMOTE DESK", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = SwiftPalette.AccentTextDark)
                            Text("Connect to Laptop or Phone", fontSize = 17.sp, fontWeight = FontWeight.Bold)

                            OutlinedTextField(
                                value = targetInput,
                                onValueChange = { targetInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("9-digit ID, LAN IP, or swiftdesk:// link") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                trailingIcon = {
                                    IconButton(onClick = onScanQr) {
                                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = "Scan Internet QR")
                                    }
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = {
                                    if (targetInput.isNotBlank()) onConnect(targetInput, selectedPreset, viewOnly)
                                })
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onScanQr,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Scan QR", fontSize = 12.5.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        val clip = clipboard.getText()?.text?.trim() ?: ""
                                        if (clip.isNotEmpty()) {
                                            targetInput = clip
                                            onConnect(clip, selectedPreset, viewOnly)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Icon(Icons.Rounded.ContentPasteGo, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Paste Link", fontSize = 12.5.sp)
                                }
                            }

                            // Speed presets
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf("ultra" to "Ultra", "balanced" to "Balanced", "crisp" to "Crisp").forEach { (key, label) ->
                                    FilterChip(
                                        selected = selectedPreset == key,
                                        onClick = { selectedPreset = key },
                                        label = { Text(label, fontSize = 12.sp) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.clickable { viewOnly = !viewOnly }
                                ) {
                                    Checkbox(checked = viewOnly, onCheckedChange = { viewOnly = it })
                                    Text("View only", fontSize = 13.sp)
                                }
                                Button(
                                    onClick = { onConnect(targetInput, selectedPreset, viewOnly) },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp)
                                ) {
                                    Icon(Icons.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Connect", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }

            // THIS DESK CARD
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("THIS DESK", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(deviceName, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(deskId))
                                    copiedFeedback = true
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    if (copiedFeedback) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (copiedFeedback) "Copied" else "Copy ID", fontSize = 12.sp)
                            }
                        }

                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    AppConfigStore.formatDeskId(deskId),
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    letterSpacing = 2.sp
                                )
                                Text(
                                    "LAN IP: $lanIp · AES-256 E2EE${if (unattendedEnabled) " · Password Set" else ""}",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        if (!accessibilityEnabled) {
                            Surface(
                                color = SwiftPalette.Warning.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth().clickable { onOpenAccessibility() }
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Rounded.TouchApp, contentDescription = null, tint = SwiftPalette.Warning, modifier = Modifier.size(20.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text("Enable Remote Touch Control (OFF)", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                "Tap to open Accessibility -> Downloaded apps -> SwiftDesk. On Xiaomi/Android 14 if greyed out, tap App Info -> Allow restricted settings first.",
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Icon(Icons.Rounded.ChevronRight, contentDescription = null)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = onOpenAccessibility,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            shape = RoundedCornerShape(8.dp)
                                        ) { Text("Accessibility", fontSize = 11.5.sp) }
                                        OutlinedButton(
                                            onClick = onOpenAppSettings,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            shape = RoundedCornerShape(8.dp)
                                        ) { Text("App Info (Restricted Settings)", fontSize = 11.5.sp) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // DIRECTORY TABS (RECENT & NEARBY LAN)
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = activeTab == 0,
                        onClick = { activeTab = 0 },
                        label = { Text("Recent (${savedDesks.size})") },
                        leadingIcon = { Icon(Icons.Rounded.History, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                    FilterChip(
                        selected = activeTab == 1,
                        onClick = { activeTab = 1 },
                        label = { Text("Nearby Wi-Fi (${nearbyDesks.size})") },
                        leadingIcon = { Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
            }

            if (activeTab == 0) {
                if (savedDesks.isEmpty()) {
                    item {
                        EmptyDirectoryCard(
                            title = "No recent desks yet",
                            subtitle = "Enter your laptop's 9-digit Desk ID or switch to Nearby Wi-Fi."
                        )
                    }
                } else {
                    items(savedDesks, key = { it.target }) { d ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
                            modifier = Modifier.fillMaxWidth().clickable { onConnect(d.target, d.preset, viewOnly) }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(d.alias, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        AppConfigStore.formatDeskId(d.target),
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row {
                                    IconButton(onClick = { onToggleFavorite(d.target) }) {
                                        Icon(
                                            Icons.Rounded.Star,
                                            contentDescription = "Favorite",
                                            tint = if (d.favorite) SwiftPalette.Warning else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(onClick = { onRemoveSaved(d.target) }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove")
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (nearbyDesks.isEmpty()) {
                    item {
                        EmptyDirectoryCard(
                            title = "Scanning local Wi-Fi / LAN...",
                            subtitle = "Make sure SwiftDesk is open on your Windows laptop on the same Wi-Fi."
                        )
                    }
                } else {
                    items(nearbyDesks, key = { it.deskId }) { nd ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, SwiftPalette.AccentPrimary.copy(alpha = 0.28f)),
                            modifier = Modifier.fillMaxWidth().clickable {
                                onConnect("${nd.ip}:${nd.port}", selectedPreset, viewOnly)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(nd.deviceName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${AppConfigStore.formatDeskId(nd.deskId)} · ${nd.ip}:${nd.port}",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                AssistChip(onClick = { onConnect("${nd.ip}:${nd.port}", selectedPreset, viewOnly) }, label = { Text("LAN") })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyDirectoryCard(title: String, subtitle: String) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
