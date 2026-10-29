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
import com.example.edgeit.camera.CameraManager
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun MainScreen(
    bleManager: BleManager,
    cameraManager: CameraManager,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val connectionState by bleManager.connectionState.collectAsState()
    val clockOffset by bleManager.clockOffsetMs.collectAsState()
    val lastRtt by bleManager.lastRttMs.collectAsState()
    val logs by bleManager.logs.collectAsState()

    val isRecording by cameraManager.isRecording.collectAsState()
    val durationSec by cameraManager.recordingDurationSec.collectAsState()

    var isWaitingForAck by remember { mutableStateOf(false) }
    var permissionsGranted by remember { mutableStateOf(false) }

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
            val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val videoFile = File(moviesDir, "edge_skate_${System.currentTimeMillis()}.mp4")
            bleManager.addLog("[CAMERA] ACK_START received! Launching video recording into ${videoFile.name}")
            cameraManager.startRecording(
                outputFile = videoFile,
                onStarted = {
                    bleManager.addLog("[CAMERA] Video capture active at 60 fps")
                },
                onFinalized = { file ->
                    bleManager.addLog("[CAMERA] Video saved: ${file.name} (${file.length() / 1024} KB)")
                },
                onError = { err ->
                    bleManager.addLog("[CAMERA ERROR] $err")
                }
            )
        }

        bleManager.onAckStopReceived = { recordsCount ->
            bleManager.addLog("[SUMMARY] Session complete. $recordsCount IMU records on skate flash.")
        }
    }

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

                // Connect / Disconnect / Reset Action Buttons
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (connectionState) {
                        is BleConnectionState.Connected -> {
                            Button(
                                onClick = { bleManager.disconnect() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Disconnect", fontSize = 11.sp, color = Color.White)
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Button(
                                onClick = { bleManager.forceReset() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Force Reset", fontSize = 11.sp, color = Color.White)
                            }
                        }
                        is BleConnectionState.Scanning, is BleConnectionState.Connecting -> {
                            Button(
                                onClick = { bleManager.forceReset() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Cancel", fontSize = 11.sp, color = Color.White)
                            }
                        }
                        is BleConnectionState.Disconnected -> {
                            Button(
                                onClick = { bleManager.startScanAndConnect() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5)),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Connect", fontSize = 12.sp, color = Color.White)
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Button(
                                onClick = { bleManager.forceReset() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp)
                            ) {
                                Text("Reset", fontSize = 11.sp, color = Color(0xFFB0BEC5))
                            }
                        }
                    }
                }
            }

            // Sync Stats & Ping Button (When Connected)
            AnimatedVisibility(visible = connectionState is BleConnectionState.Connected) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .background(Color(0xCC1A1A1A), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        val offsetText = clockOffset?.let { "${it}ms" } ?: "Not Synced"
                        val rttText = lastRtt?.let { "${it}ms" } ?: "--"
                        Text(
                            text = "Offset: $offsetText | RTT: $rttText",
                            color = if (clockOffset != null) Color(0xFF81C784) else Color(0xFFFFB74D),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Button(
                        onClick = { bleManager.syncClock() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00897B)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text("Sync Clock", fontSize = 11.sp, color = Color.White)
                    }
                }
            }

            // On-Screen Event Logs (Last 4 events for Functional Test 3 Verification)
            val listState = rememberLazyListState()
            LaunchedEffect(logs.size) {
                if (logs.isNotEmpty()) {
                    listState.animateScrollToItem(logs.size - 1)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 110.dp)
                    .padding(top = 8.dp)
                    .background(Color(0x99000000), RoundedCornerShape(8.dp))
                    .padding(8.dp)
            ) {
                LazyColumn(state = listState) {
                    items(logs.takeLast(10)) { logEntry ->
                        Text(
                            text = logEntry,
                            color = when {
                                logEntry.contains("ACK_START") || logEntry.contains("Offset") -> Color(0xFF69F0AE)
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

        // 3. Bottom Controls (Prominent Event-Driven REC / STOP Button)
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
                    // Idle state: REC Button
                    val isConnected = connectionState is BleConnectionState.Connected
                    Button(
                        onClick = {
                            if (!isConnected) {
                                bleManager.addLog("Connect to 'edge-it' before recording!")
                            } else {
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
                }
            }
        }
    }
}

