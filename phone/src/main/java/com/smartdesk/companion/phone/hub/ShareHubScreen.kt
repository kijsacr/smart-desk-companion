package com.smartdesk.companion.phone.hub

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smartdesk.companion.phone.widget.ShareHubWidgetProvider
import com.smartdesk.companion.shared.HubConnectionState
import com.smartdesk.companion.shared.HubItem
import com.smartdesk.companion.shared.TailnetAddressValidator
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun ShareHubScreen(
    autoLaunchFilePicker: Boolean,
    onAutoLaunchFilePickerConsumed: () -> Unit,
    onOpenSettings: () -> Unit,
    onSendCurrentClipboard: (() -> Unit)? = null,
    readLogsGranted: Boolean = false,
    onToggleReadLogsAutoSend: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { HubPreferences(context) }

    val connectionState by ShareHubRepository.connectionState.collectAsState()
    val items by ShareHubRepository.items.collectAsState()
    val outbox by ShareHubOutbox.entries.collectAsState()
    val errorBanner by ShareHubRepository.errorBanner.collectAsState()

    var isPaired by remember { mutableStateOf(prefs.isPaired()) }
    var hostInput by remember { mutableStateOf(prefs.getEndpoint()?.hostPort ?: "") }
    var tokenInput by remember { mutableStateOf("") }
    var isPairingBusy by remember { mutableStateOf(false) }
    var pairError by remember { mutableStateOf<String?>(null) }
    var showHubOptions by remember { mutableStateOf(false) }
    var busyItemId by remember { mutableStateOf<String?>(null) }

    var notifyNewFiles by remember { mutableStateOf(prefs.isNotifyNewFilesEnabled()) }
    var clipboardAutoSync by remember { mutableStateOf(prefs.isClipboardAutoSyncEnabled()) }
    var readLogsAutoSend by remember { mutableStateOf(prefs.isReadLogsClipboardAutoSendEnabled()) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                var queued = 0
                for (uri in uris) {
                    runCatching {
                        try {
                            context.contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                            ShareHubOutbox.enqueueUri(context, uri, stageCopy = false)
                        } catch (_: SecurityException) {
                            ShareHubOutbox.enqueueUri(context, uri, stageCopy = true)
                        }
                        queued++
                    }
                }
                if (queued > 0) {
                    Toast.makeText(
                        context,
                        "Queued $queued file${if (queued == 1) "" else "s"} for Share Hub",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    LaunchedEffect(autoLaunchFilePicker, isPaired) {
        if (autoLaunchFilePicker) {
            onAutoLaunchFilePickerConsumed()
            if (isPaired) {
                filePickerLauncher.launch(arrayOf("*/*"))
            }
        }
    }

    DisposableEffect(Unit) {
        ShareHubRepository.isShareHubScreenVisible = true
        ShareHubRepository.syncStateFromPrefs(context)
        prefs.markShareHubOpened(items.firstOrNull()?.name)
        ShareHubWidgetProvider.updateAllWidgets(context)
        onDispose {
            ShareHubRepository.isShareHubScreenVisible = false
        }
    }

    // Immediate refresh + live long-poll loop while the Share Hub screen is open
    LaunchedEffect(isPaired) {
        if (!isPaired) return@LaunchedEffect
        ShareHubRepository.refreshNow(context)
        while (isActive) {
            val pollResult = ShareHubRepository.pollOnce(context, timeoutSec = 25)
            if (pollResult.isSuccess) {
                val body = pollResult.getOrNull()
                if (body != null && body.changed) {
                    ShareHubRepository.refreshNow(context)
                }
            } else {
                ShareHubRepository.refreshNow(context)
                delay(5_000L)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(44.dp)
                    .background(Color(0xFF1A1B1E), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFF2E3036), RoundedCornerShape(12.dp))
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Open Settings",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Share Hub",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val dotColor = when (connectionState) {
                        HubConnectionState.CONNECTED -> Color(0xFF34D399)
                        HubConnectionState.UNREACHABLE -> Color(0xFFF59E0B)
                        HubConnectionState.NOT_PAIRED -> Color(0xFF686C75)
                    }
                    val statusLabel = when (connectionState) {
                        HubConnectionState.CONNECTED -> "Connected • ${prefs.getEndpoint()?.hostPort.orEmpty()}"
                        HubConnectionState.UNREACHABLE -> "Tailscale off or hub unreachable"
                        HubConnectionState.NOT_PAIRED -> "Not paired"
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = statusLabel,
                        color = Color(0xFF9AA0A6),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isPaired) {
                IconButton(
                    onClick = { scope.launch { ShareHubRepository.refreshNow(context) } },
                    modifier = Modifier
                        .size(40.dp)
                        .background(Color(0xFF1A1B1E), RoundedCornerShape(12.dp))
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh Share Hub",
                        tint = Color.White
                    )
                }
            }
        }

        if (!isPaired) {
            // Pairing Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF141518), RoundedCornerShape(20.dp))
                    .border(1.dp, Color(0xFF2A2C32), RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Pair with Laptop Hub",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Open Share Hub → Pair phone on your laptop dashboard. Only Tailscale addresses (100.64.0.0/10 or *.ts.net) are permitted.",
                    color = Color(0xFF9AA0A6),
                    fontSize = 13.sp
                )

                OutlinedTextField(
                    value = hostInput,
                    onValueChange = { hostInput = it; pairError = null },
                    label = { Text("Hub Tailscale address:port") },
                    placeholder = { Text("100.x.y.z:8765 or laptop.tailnet.ts.net:8765") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF63B8FF),
                        unfocusedBorderColor = Color(0xFF3A3D45),
                        focusedLabelColor = Color(0xFF63B8FF),
                        unfocusedLabelColor = Color(0xFF9AA0A6)
                    )
                )

                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it; pairError = null },
                    label = { Text("Hub Auth Token") },
                    placeholder = { Text("Paste token or QR JSON payload") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF63B8FF),
                        unfocusedBorderColor = Color(0xFF3A3D45),
                        focusedLabelColor = Color(0xFF63B8FF),
                        unfocusedLabelColor = Color(0xFF9AA0A6)
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                            if (clipText.isNullOrEmpty()) {
                                Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                            } else if (clipText.startsWith("{")) {
                                runCatching {
                                    val obj = JSONObject(clipText)
                                    val h = obj.optString("host")
                                    val t = obj.optString("token")
                                    if (h.isNotBlank()) hostInput = h
                                    if (t.isNotBlank()) tokenInput = t
                                }.onFailure { tokenInput = clipText }
                            } else {
                                tokenInput = clipText
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Paste")
                    }

                    Button(
                        enabled = !isPairingBusy && hostInput.isNotBlank() && tokenInput.isNotBlank(),
                        onClick = {
                            val parsed = TailnetAddressValidator.parseAndValidate(hostInput)
                            if (parsed == null) {
                                pairError = "Address must be a Tailscale IP (100.64.0.0/10) or *.ts.net hostname."
                                return@Button
                            }
                            isPairingBusy = true
                            pairError = null
                            scope.launch {
                                val res = ShareHubRepository.pairAndVerify(context, parsed, tokenInput.trim())
                                isPairingBusy = false
                                if (res.isSuccess) {
                                    isPaired = true
                                    tokenInput = ""
                                    Toast.makeText(context, "Paired with laptop Share Hub", Toast.LENGTH_SHORT).show()
                                } else {
                                    pairError = res.exceptionOrNull()?.message ?: "Could not connect to hub"
                                }
                            }
                        },
                        modifier = Modifier.weight(1.3f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5))
                    ) {
                        if (isPairingBusy) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                        } else {
                            Text("Connect & Pair", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (pairError != null) {
                    Text(
                        text = pairError.orEmpty(),
                        color = Color(0xFFF87171),
                        fontSize = 13.sp
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (!ShareHubRepository.openTailscaleApp(context)) {
                            Toast.makeText(context, "Tailscale app is not installed", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("Open Tailscale")
                }
            }
        } else {
            // Unreachable banner with Open Tailscale button
            if (connectionState == HubConnectionState.UNREACHABLE) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF2A1D0E), RoundedCornerShape(16.dp))
                        .border(1.dp, Color(0xFFF59E0B), RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Tailscale off or hub unreachable",
                        color = Color(0xFFFBBF24),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    if (!errorBanner.isNullOrBlank()) {
                        Text(
                            text = errorBanner.orEmpty(),
                            color = Color(0xFFE5C07B),
                            fontSize = 12.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                if (!ShareHubRepository.openTailscaleApp(context)) {
                                    Toast.makeText(context, "Tailscale app not installed", Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD97706)),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Open Tailscale", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { scope.launch { ShareHubRepository.refreshNow(context) } },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Retry")
                        }
                    }
                }
            }

            // Primary Actions Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { filePickerLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5))
                ) {
                    Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send files", fontWeight = FontWeight.Bold)
                }

                if (onSendCurrentClipboard != null) {
                    OutlinedButton(
                        onClick = onSendCurrentClipboard,
                        modifier = Modifier.height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Send clip")
                    }
                }
            }

            // Collapsible Hub & Clipboard Sync Options Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF141518), RoundedCornerShape(16.dp))
                    .border(1.dp, Color(0xFF2A2C32), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showHubOptions = !showHubOptions },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Sync & Pairing Settings",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (showHubOptions) "Hide" else "Configure",
                        color = Color(0xFF63B8FF),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (showHubOptions) {
                    HubToggleRow(
                        title = "Notify on new Share Hub files",
                        subtitle = "Low-priority alert when laptop sends a file (paused in Performance Mode)",
                        checked = notifyNewFiles,
                        onCheckedChange = {
                            notifyNewFiles = it
                            prefs.setNotifyNewFilesEnabled(it)
                        }
                    )

                    HubToggleRow(
                        title = "Clipboard auto-sync",
                        subtitle = "Sync clipboard with laptop over Tailscale (max 8 KB, skips sensitive clips)",
                        checked = clipboardAutoSync,
                        onCheckedChange = {
                            clipboardAutoSync = it
                            prefs.setClipboardAutoSyncEnabled(it)
                        }
                    )

                    if (onToggleReadLogsAutoSend != null) {
                        HubToggleRow(
                            title = "Send phone clipboard automatically (needs one-time ADB grant)",
                            subtitle = if (readLogsGranted) {
                                "READ_LOGS granted — detects copies in background"
                            } else {
                                "Run: adb shell pm grant com.smartdesk.companion.phone android.permission.READ_LOGS"
                            },
                            checked = readLogsAutoSend && readLogsGranted,
                            enabled = readLogsGranted,
                            onCheckedChange = {
                                readLogsAutoSend = it
                                prefs.setReadLogsClipboardAutoSendEnabled(it)
                                onToggleReadLogsAutoSend(it)
                            }
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            ShareHubRepository.unpair(context)
                            isPaired = false
                            showHubOptions = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Unpair Hub", color = Color(0xFFF87171))
                    }
                }
            }

            // Outbox Queue (Queued / Uploading / Waiting for hub)
            if (outbox.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "OUTBOX (${outbox.size})",
                        color = Color(0xFF9AA0A6),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    outbox.forEach { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF1A1C22), RoundedCornerShape(14.dp))
                                .border(1.dp, Color(0xFF313540), RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.displayName,
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val statusText = when (entry.status) {
                                    OutboxStatus.UPLOADING -> "Uploading ${entry.progressPct}%"
                                    OutboxStatus.WAITING_FOR_HUB -> "Waiting for hub"
                                    OutboxStatus.QUEUED -> "Queued"
                                    OutboxStatus.FAILED -> entry.errorMessage.ifBlank { "Upload failed" }
                                }
                                Text(
                                    text = statusText,
                                    color = if (entry.status == OutboxStatus.FAILED) Color(0xFFF87171) else Color(0xFF63B8FF),
                                    fontSize = 12.sp
                                )
                            }
                            if (entry.status != OutboxStatus.UPLOADING) {
                                IconButton(onClick = { ShareHubOutbox.retryEntry(context, entry.id) }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "Retry", tint = Color(0xFF63B8FF))
                                }
                            }
                            IconButton(onClick = { ShareHubOutbox.cancelEntry(context, entry.id) }) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel", tint = Color(0xFF9AA0A6))
                            }
                        }
                    }
                }
            }

            // Shared Files List
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "SHARED FILES (${items.size})",
                    color = Color(0xFF9AA0A6),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )

                if (items.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF141518), RoundedCornerShape(16.dp))
                            .padding(20.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = "Drop files onto your laptop dashboard or tap Send files to share over Tailscale.",
                            color = Color(0xFF686C75),
                            fontSize = 14.sp
                        )
                    }
                } else {
                    items.forEach { item ->
                        ShareHubItemCard(
                            item = item,
                            isBusy = busyItemId == item.id,
                            onOpen = {
                                if (item.status != "ready") return@ShareHubItemCard
                                busyItemId = item.id
                                scope.launch {
                                    val res = ShareHubRepository.downloadAndBuildViewIntent(context, item)
                                    busyItemId = null
                                    res.onSuccess { viewIntent ->
                                        runCatching { context.startActivity(viewIntent) }
                                            .onFailure {
                                                Toast.makeText(context, "No app found to open ${item.name}", Toast.LENGTH_SHORT).show()
                                            }
                                    }.onFailure {
                                        Toast.makeText(context, "Download failed: ${it.message}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onSave = {
                                if (item.status != "ready") return@ShareHubItemCard
                                busyItemId = item.id
                                scope.launch {
                                    val res = ShareHubRepository.saveItemToDownloads(context, item)
                                    busyItemId = null
                                    res.onSuccess {
                                        Toast.makeText(context, "Saved to Downloads/SmartDesk/${item.name}", Toast.LENGTH_SHORT).show()
                                    }.onFailure {
                                        Toast.makeText(context, "Save failed: ${it.message}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onShareOnward = {
                                if (item.status != "ready") return@ShareHubItemCard
                                busyItemId = item.id
                                scope.launch {
                                    val res = ShareHubRepository.downloadAndBuildShareIntent(context, item)
                                    busyItemId = null
                                    res.onSuccess { shareIntent ->
                                        context.startActivity(Intent.createChooser(shareIntent, "Share ${item.name}"))
                                    }.onFailure {
                                        Toast.makeText(context, "Share failed: ${it.message}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onDelete = {
                                scope.launch {
                                    ShareHubRepository.deleteItem(context, item.id)
                                        .onFailure {
                                            Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                                        }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HubToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = if (enabled) Color.White else Color(0xFF888D96),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                color = Color(0xFF9AA0A6),
                fontSize = 12.sp
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF1E88E5))
        )
    }
}

@Composable
private fun ShareHubItemCard(
    item: HubItem,
    isBusy: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShareOnward: () -> Unit,
    onDelete: () -> Unit
) {
    val fromLaptop = item.source == "pc"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF141518))
            .border(1.dp, Color(0xFF2A2C32), RoundedCornerShape(16.dp))
            .clickable(enabled = !isBusy && item.status == "ready", onClick = onOpen)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        if (fromLaptop) Color(0xFF1A2942) else Color(0xFF231D34),
                        RoundedCornerShape(12.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isBusy || item.status == "uploading") {
                    CircularProgressIndicator(
                        color = Color(0xFF63B8FF),
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                } else {
                    Icon(
                        imageVector = if (fromLaptop) Icons.Default.Laptop else Icons.Default.Smartphone,
                        contentDescription = null,
                        tint = if (fromLaptop) Color(0xFF63B8FF) else Color(0xFFC084FC),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${formatHubSize(item.size)} • ${if (fromLaptop) "Laptop" else "Phone"} • ${formatRelativeTime(item.createdAt)}",
                    color = Color(0xFF9AA0A6),
                    fontSize = 12.sp
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            IconButton(onClick = onSave, enabled = !isBusy && item.status == "ready") {
                Icon(Icons.Default.Download, contentDescription = "Save to Downloads", tint = Color(0xFF63B8FF))
            }
            IconButton(onClick = onShareOnward, enabled = !isBusy && item.status == "ready") {
                Icon(Icons.Default.Share, contentDescription = "Share onward", tint = Color(0xFF9AA0A6))
            }
            IconButton(onClick = onDelete, enabled = !isBusy) {
                Icon(Icons.Default.Delete, contentDescription = "Delete from hub", tint = Color(0xFFF87171))
            }
        }
    }
}

private fun formatHubSize(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L)
    return when {
        b < 1024L -> "$b B"
        b < 1024L * 1024L -> String.format("%.1f KB", b / 1024.0)
        b < 1024L * 1024L * 1024L -> String.format("%.1f MB", b / (1024.0 * 1024.0))
        else -> String.format("%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
    }
}

private fun formatRelativeTime(epochMs: Long): String {
    val diffSec = ((System.currentTimeMillis() - epochMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 15 -> "just now"
        diffSec < 60 -> "${diffSec}s ago"
        diffSec < 3600 -> "${diffSec / 60}m ago"
        diffSec < 86400 -> "${diffSec / 3600}h ago"
        else -> "${diffSec / 86400}d ago"
    }
}
