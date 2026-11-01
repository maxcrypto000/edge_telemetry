package com.example.edgeit.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.edgeit.ble.BleConnectionState
import com.example.edgeit.ble.BleManager
import com.example.edgeit.ble.DumpState
import com.example.edgeit.camera.CameraManager
import com.example.edgeit.model.SessionTelemetry
import com.example.edgeit.model.SkateSide
import com.example.edgeit.model.TelemetryParser
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

@Composable
fun MainScreen(
    bleManager: BleManager,
    cameraManager: CameraManager,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val connectionState by bleManager.connectionState.collectAsState()
    val clockOffset by bleManager.clockOffsetMs.collectAsState()
    val lastRtt by bleManager.lastRttMs.collectAsState()
    val logs by bleManager.logs.collectAsState()
    val dumpState by bleManager.dumpState.collectAsState()
    val batteryLevel by bleManager.batteryLevel.collectAsState()
    val batteryVoltage by bleManager.batteryVoltage.collectAsState()

    val isRecording by cameraManager.isRecording.collectAsState()
    val durationSec by cameraManager.recordingDurationSec.collectAsState()

    var isWaitingForAck by remember { mutableStateOf(false) }
    var permissionsGranted by remember { mutableStateOf(false) }

    // Calibration & Standby Dialog states
    var showCalibrateDialog by remember { mutableStateOf(false) }
    var isCalibrating by remember { mutableStateOf(false) }
    var showStandbyDialog by remember { mutableStateOf(false) }
    var showTopOverflowMenu by remember { mutableStateOf(false) }

    // Session synchronization tracking
    var videoStartEpochMs by remember { mutableLongStateOf(0L) }
    var lastRecordedVideoFile by remember { mutableStateOf<File?>(null) }
    var activePlaybackSession by remember { mutableStateOf<SessionTelemetry?>(null) }
    var skateSide by remember { mutableStateOf(SkateSide.RIGHT) }
    var isGalleryOpen by remember { mutableStateOf(false) }
    var openedPlaybackFromGallery by remember { mutableStateOf(false) }

    val previewView = remember { PreviewView(context) }

    // Required permissions
    val requiredPermissions = remember {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_SCAN)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        list.toTypedArray()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        permissionsGranted = results.values.all { it }
        if (permissionsGranted) {
            cameraManager.initializeCamera(lifecycleOwner, previewView)
        } else {
            bleManager.addLog("Camera or BLE permissions were denied")
        }
    }

    LaunchedEffect(Unit) {
        val allGranted = requiredPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            permissionsGranted = true
            cameraManager.initializeCamera(lifecycleOwner, previewView)
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    // Connect event-driven camera start: Triggered ONLY when ACK_START is received from XIAO
    LaunchedEffect(Unit) {
        bleManager.onAckStartReceived = {
            isWaitingForAck = false
            videoStartEpochMs = System.currentTimeMillis()
            val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val videoFile = File(moviesDir, "edge_skate_${videoStartEpochMs}.mp4")
            bleManager.addLog("[CAMERA] ACK_START received! Launching video recording into ${videoFile.name}")
            cameraManager.startRecording(
                outputFile = videoFile,
                onStarted = {
                    bleManager.addLog("[CAMERA] Video capture active at 60 fps")
                },
                onFinalized = { file ->
                    lastRecordedVideoFile = file
                    bleManager.addLog("[CAMERA] Video saved cleanly: ${file.name} (${file.length() / 1024} KB)")
                },
                onError = { err ->
                    bleManager.addLog("[CAMERA ERROR] $err")
                }
            )
        }

        bleManager.onAckStopReceived = { recordsCount ->
            bleManager.addLog("[SUMMARY] Session complete. $recordsCount IMU records on skate flash.")
        }

        bleManager.onCalibrateCompleted = {
            isCalibrating = false
            showCalibrateDialog = false
            bleManager.addLog("[CALIBRATION] Sensor gyro biases zeroed and filter reset!")
        }

        bleManager.onDumpCompleted = { bytes ->
            val vFile = lastRecordedVideoFile
            val offset = clockOffset ?: 0L
            if (vFile != null && bytes.isNotEmpty()) {
                val binFile = File(vFile.parentFile, vFile.nameWithoutExtension + ".bin")
                try {
                    FileOutputStream(binFile).use { it.write(bytes) }
                    val points = TelemetryParser.parseBinary(bytes, offset, videoStartEpochMs)
                    TelemetryParser.saveSessionMetadata(vFile, videoStartEpochMs, offset, points.size)
                    bleManager.addLog("[SYNC] Parsed ${points.size} telemetry points synced with video!")
                    val session = SessionTelemetry(
                        videoFile = vFile,
                        binFile = binFile,
                        videoStartEpochMs = videoStartEpochMs,
                        clockOffsetMs = offset,
                        points = points
                    )
                    activePlaybackSession = session
                } catch (e: Exception) {
                    bleManager.addLog("[ERROR] Failed to save binary dump: ${e.message}")
                }
            }
        }
    }

    // -------------------------------------------------------------
    // Fullscreen Telemetry Video Player View
    // -------------------------------------------------------------
    val sessionToPlay = activePlaybackSession
    if (sessionToPlay != null) {
        PlayerScreen(
            session = sessionToPlay,
            initialSkateSide = skateSide,
            onClose = {
                activePlaybackSession = null
                if (!openedPlaybackFromGallery) {
                    bleManager.resetDumpState()
                }
                openedPlaybackFromGallery = false
            }
        )
        return
    }

    if (isGalleryOpen) {
        GalleryScreen(
            onClose = { isGalleryOpen = false },
            onSelectSession = { session ->
                openedPlaybackFromGallery = true
                activePlaybackSession = session
            }
        )
        return
    }

    // -------------------------------------------------------------
    // Main Live Camera & Recording Screen
    // -------------------------------------------------------------
    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        // 1. Camera Viewfinder (Full Screen)
        if (permissionsGranted) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Camera & BLE Permissions Required",
                    color = Color.White,
                    fontSize = 16.sp
                )
            }
        }

        // 2. Top Status Bar (Telemetry HUD)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xCC1A1A1A), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Connection Status Chip
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (statusColor, statusText) = when (val state = connectionState) {
                        is BleConnectionState.Connected -> Pair(Color(0xFF4CAF50), "Connected (${state.deviceName})")
                        BleConnectionState.Connecting -> Pair(Color(0xFFFFC107), "Connecting...")
                        BleConnectionState.Scanning -> Pair(Color(0xFFFF9800), "Scanning...")
                        BleConnectionState.Disconnected -> Pair(Color(0xFFE53935), "Disconnected")
                    }
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(statusColor, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = statusText,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // Connect / Disconnect Action Button + Overflow '⋮' Menu
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (connectionState) {
                        is BleConnectionState.Connected -> {
                            Button(
                                onClick = { bleManager.disconnect() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Disconnect", fontSize = 11.sp, color = Color.White, maxLines = 1, softWrap = false)
                            }
                        }
                        is BleConnectionState.Scanning, is BleConnectionState.Connecting -> {
                            Button(
                                onClick = { bleManager.forceReset() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Cancel", fontSize = 11.sp, color = Color.White, maxLines = 1, softWrap = false)
                            }
                        }
                        is BleConnectionState.Disconnected -> {
                            Button(
                                onClick = { bleManager.startScanAndConnect() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Connect", fontSize = 11.sp, color = Color.White, maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.width(4.dp))

                    // Overflow Menu
                    Box {
                        IconButton(
                            onClick = { showTopOverflowMenu = true },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Text("⋮", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }

                        DropdownMenu(
                            expanded = showTopOverflowMenu,
                            onDismissRequest = { showTopOverflowMenu = false },
                            modifier = Modifier.background(Color(0xFF262626))
                        ) {
                            if (connectionState is BleConnectionState.Connected) {
                                val battLevel = batteryLevel
                                val battVolt = batteryVoltage
                                val battColor = when {
                                    battLevel == null -> Color.Gray
                                    battLevel >= 50 -> Color(0xFF69F0AE)
                                    battLevel >= 20 -> Color(0xFFFFD54F)
                                    else -> Color(0xFFFF5252)
                                }
                                val battIcon = when {
                                    battLevel == null -> "🔋"
                                    battLevel >= 20 -> "🔋"
                                    else -> "🪫"
                                }
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(battIcon, fontSize = 16.sp)
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column {
                                                Text(
                                                    text = if (battLevel != null) "Skate Battery: $battLevel%" else "Skate Battery: Reading...",
                                                    color = battColor,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                if (battVolt != null) {
                                                    Text(
                                                        text = String.format(Locale.US, "%.2f V (LiPo)", battVolt),
                                                        color = Color(0xFFAAAAAA),
                                                        fontSize = 11.sp
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    onClick = {
                                        bleManager.sendQueryBattery()
                                    }
                                )
                                HorizontalDivider(color = Color(0x33FFFFFF))

                                DropdownMenuItem(
                                    text = { Text("🎯 Calibrate Sensor (Zero Gyro)", color = Color.White, fontSize = 13.sp) },
                                    onClick = {
                                        showTopOverflowMenu = false
                                        showCalibrateDialog = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("🌙 Sleep Skate (Standby)", color = Color(0xFFB39DDB), fontSize = 13.sp) },
                                    onClick = {
                                        showTopOverflowMenu = false
                                        showStandbyDialog = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("↻ Force Re-sync Clock", color = Color(0xFF80CBC4), fontSize = 13.sp) },
                                    onClick = {
                                        showTopOverflowMenu = false
                                        bleManager.syncClock()
                                    }
                                )
                                HorizontalDivider(color = Color(0x33FFFFFF))
                            }
                            DropdownMenuItem(
                                text = { Text("⚠️ Reset BLE Adapter", color = Color(0xFFEF9A9A), fontSize = 13.sp) },
                                onClick = {
                                    showTopOverflowMenu = false
                                    bleManager.forceReset()
                                }
                            )
                        }
                    }
                }
            }

            // Sync Stats & Skate Side Selector (When Connected)
            AnimatedVisibility(visible = connectionState is BleConnectionState.Connected) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .background(Color(0xCC1A1A1A), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val isSynced = clockOffset != null
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .background(if (isSynced) Color(0xFF00E676) else Color(0xFFFF9100), CircleShape)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isSynced) "Synced (${lastRtt ?: 0}ms)" else "Not Synced",
                            color = if (isSynced) Color(0xFF81C784) else Color(0xFFFFB74D),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    // Skate Side Toggle
                    Box(
                        modifier = Modifier
                            .background(Color(0xFF333333), RoundedCornerShape(6.dp))
                            .clickable {
                                skateSide = if (skateSide == SkateSide.RIGHT) SkateSide.LEFT else SkateSide.RIGHT
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (skateSide == SkateSide.RIGHT) "Right Skate ⛸️" else "Left Skate ⛸️",
                            color = Color(0xFF80D8FF),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // Subtle Low Battery Alert (< 15%)
            AnimatedVisibility(visible = connectionState is BleConnectionState.Connected && (batteryLevel ?: 100) < 15) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .background(Color(0xD9C62828), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "🪫 Skate Battery Low (${batteryLevel ?: 0}%) — Recharge Soon",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Ice Autonomous Recording Alert (When out of BLE range during active recording)
            AnimatedVisibility(visible = isRecording && connectionState !is BleConnectionState.Connected) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .background(Color(0xE6E65100), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    Text(
                        text = "⚠️ SKATE OUT OF RANGE — RECORDING CONTINUES ON FLASH (AUTO-RECONNECTING...)",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // On-Screen Event Logs
            val listState = rememberLazyListState()
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) {
                    listState.animateScrollToItem(logs.size - 1)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 95.dp)
                    .padding(top = 8.dp)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                LazyColumn(state = listState) {
                    items(logs.takeLast(10)) { logEntry ->
                        Text(
                            text = logEntry,
                            color = when {
                                logEntry.contains("ACK_START") || logEntry.contains("DUMP") || logEntry.contains("Offset") -> Color(0xFF69F0AE)
                                logEntry.contains("ERROR") -> Color(0xFFFF5252)
                                logEntry.contains("PONG") -> Color(0xFF40C4FF)
                                else -> Color(0xFFE0E0E0)
                            },
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 13.sp
                        )
                    }
                }
            }
        }

        // 3. Post-Recording Telemetry Download Hub Card (Shown after recording finishes)
        val videoFile = lastRecordedVideoFile
        if (!isRecording && videoFile != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .background(Color(0xEE1E1E1E), RoundedCornerShape(16.dp))
                    .border(1.dp, Color(0xFF4CAF50), RoundedCornerShape(16.dp))
                    .padding(18.dp)
            ) {
                // Top-right '✕' Dismiss Button
                IconButton(
                    onClick = {
                        lastRecordedVideoFile = null
                        bleManager.resetDumpState()
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(28.dp)
                ) {
                    Text("✕", color = Color(0xFFAAAAAA), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "SESSION CAPTURED",
                        color = Color(0xFF4CAF50),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = videoFile.name,
                        color = Color.White,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(modifier = Modifier.height(14.dp))

                    when (val dump = dumpState) {
                        is DumpState.Idle -> {
                            val isConnected = connectionState is BleConnectionState.Connected
                            Button(
                                onClick = { bleManager.startDump() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                                enabled = isConnected,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().height(44.dp)
                            ) {
                                Text(
                                    text = if (isConnected) "Download Skate Telemetry" else "Connect Skate to Download",
                                    color = Color.Black,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                        is DumpState.WaitingForHeader -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = Color(0xFF00E676), modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Connecting to telemetry stream...",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        is DumpState.Downloading -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                LinearProgressIndicator(
                                    progress = { dump.progress },
                                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                    color = Color(0xFF00E676),
                                    trackColor = Color(0x33FFFFFF)
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Streaming IMU Flash: ${(dump.progress * 100).toInt()}% (${dump.bytesReceived} / ${dump.totalBytes} bytes)",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        is DumpState.Completed -> {
                            Button(
                                onClick = {
                                    // Session is ready
                                    bleManager.onDumpCompleted?.invoke(dump.data)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().height(44.dp)
                            ) {
                                Text(
                                    text = "Open Telemetry Video Player ▶",
                                    color = Color.Black,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                        is DumpState.Error -> {
                            Text(
                                text = "Download Error: ${dump.message}",
                                color = Color(0xFFFF5252),
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(
                                onClick = { bleManager.startDump() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5))
                            ) {
                                Text("Retry Download", color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // 4. Bottom Controls (Event-Driven REC / STOP Button)
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 24.dp)
        ) {
            when {
                isWaitingForAck -> {
                    // Pulsing / Waiting state
                    Button(
                        onClick = { /* Disabled while waiting */ },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF9800)),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .height(64.dp)
                            .padding(horizontal = 24.dp)
                            .border(2.dp, Color.White, RoundedCornerShape(24.dp))
                    ) {
                        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "WAITING FOR ACK_START...",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
                isRecording -> {
                    // Active Recording state
                    val minutes = durationSec / 60
                    val seconds = durationSec % 60
                    val timeString = String.format("%02d:%02d", minutes, seconds)

                    Button(
                        onClick = {
                            bleManager.addLog("[USER] STOP clicked -> Stopping camera & sending STOP")
                            cameraManager.stopRecording()
                            bleManager.sendStop()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                        shape = RoundedCornerShape(32.dp),
                        modifier = Modifier
                            .height(68.dp)
                            .padding(horizontal = 20.dp)
                            .border(3.dp, Color.White, RoundedCornerShape(32.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .background(Color.White, RoundedCornerShape(3.dp))
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "STOP REC ($timeString)",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
                else -> {
                    // Idle state: Gallery Button (Left) + REC Button (Center)
                    val isConnected = connectionState is BleConnectionState.Connected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        // Gallery Button (Left)
                        Button(
                            onClick = { isGalleryOpen = true },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC212121)),
                            shape = CircleShape,
                            modifier = Modifier
                                .size(56.dp)
                                .border(1.5.dp, Color(0x66FFFFFF), CircleShape),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("🖼️", fontSize = 22.sp)
                        }

                        Spacer(modifier = Modifier.width(36.dp))

                        // REC Button (Center)
                        Button(
                            onClick = {
                                if (!isConnected) {
                                    bleManager.addLog("Connect to 'edge-it' before recording!")
                                } else {
                                    // Dismiss previous session banner on new REC
                                    lastRecordedVideoFile = null
                                    bleManager.resetDumpState()

                                    isWaitingForAck = true
                                    bleManager.addLog("[USER] REC clicked -> Sent START via BLE")
                                    bleManager.sendStart()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isConnected) Color(0xFFE53935) else Color(0xFF757575)
                            ),
                            shape = CircleShape,
                            modifier = Modifier
                                .size(76.dp)
                                .border(3.dp, Color.White, CircleShape),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text(
                                text = "REC",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                        }

                        Spacer(modifier = Modifier.width(36.dp))

                        // Equal-width spacer on right to ensure REC remains centered
                        Spacer(modifier = Modifier.size(56.dp))
                    }
                }
            }
        }

        // 5. Sensor Calibration Dialog
        if (showCalibrateDialog) {
            AlertDialog(
                onDismissRequest = { if (!isCalibrating) showCalibrateDialog = false },
                title = { Text("Recalibrate IMU Sensor", fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        Text(
                            text = "Keep the skate blade completely still on flat ice during calibration (takes ~2 seconds).",
                            fontSize = 13.sp
                        )
                        if (isCalibrating) {
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(color = Color(0xFF00E676), modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(10.dp))
                                Text("Zeroing gyro biases on skate...", fontSize = 12.sp, color = Color(0xFF00E676))
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            isCalibrating = true
                            bleManager.sendCalibrate()
                        },
                        enabled = !isCalibrating,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676))
                    ) {
                        Text("Calibrate Now", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    if (!isCalibrating) {
                        TextButton(onClick = { showCalibrateDialog = false }) {
                            Text("Cancel")
                        }
                    }
                }
            )
        }

        // 6. Deep Sleep / Standby Dialog
        if (showStandbyDialog) {
            AlertDialog(
                onDismissRequest = { showStandbyDialog = false },
                title = { Text("Put Skate in Standby?", fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        text = "The XIAO board will enter Deep Sleep (System OFF), drawing only ~2µA so the battery will not discharge in your skate bag.\n\nTo wake it up when you skate again, press the physical RESET button on the board.",
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showStandbyDialog = false
                            bleManager.sendStandby()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF5E35B1))
                    ) {
                        Text("Enter Deep Sleep 🌙", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showStandbyDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}


