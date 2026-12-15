package com.example.edgeit.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.example.edgeit.export.ExportManager
import com.example.edgeit.model.EdgeType
import com.example.edgeit.model.SessionTelemetry
import com.example.edgeit.model.SkateSide
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    session: SessionTelemetry,
    initialSkateSide: SkateSide = SkateSide.RIGHT,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // ExoPlayer state
    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(session.videoFile)))
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            exoPlayer.release()
        }
    }

    var isPlaying by remember { mutableStateOf(true) }
    var isHudVisible by remember { mutableStateOf(true) }
    var currentVideoMs by remember { mutableLongStateOf(0L) }
    var totalDurationMs by remember { mutableLongStateOf(1L) }
    var currentSpeed by remember { mutableFloatStateOf(1.0f) }

    var skateSide by remember { mutableStateOf(initialSkateSide) }
    var tareOffset by remember { mutableFloatStateOf(0f) }
    var edgeMarginDeg by remember { mutableFloatStateOf(3f) }
    var minFlatDurationMs by remember { mutableLongStateOf(20L) }
    var manualOffsetMs by remember { mutableLongStateOf(290L) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    val hasTelemetry = session.points.isNotEmpty()

    // Export state
    var showExportDialog by remember { mutableStateOf(false) }
    var selectedExportFps by remember { mutableIntStateOf(60) }
    var isExportingVideo by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }

    // Precompute completed flat intervals for transition duration tracking
    val flatIntervals = remember(session, tareOffset, edgeMarginDeg, minFlatDurationMs) {
        session.computeFlatIntervals(tareOffset, edgeMarginDeg, minFlatDurationMs)
    }

    // Real-time 60Hz polling loop of player position
    LaunchedEffect(exoPlayer) {
        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    totalDurationMs = exoPlayer.duration.coerceAtLeast(1L)
                }
            }
        })

        while (isActive) {
            currentVideoMs = exoPlayer.currentPosition
            totalDurationMs = exoPlayer.duration.coerceAtLeast(1L)
            delay(16) // ~60fps sync with video frames
        }
    }

    // Telemetry lookup at current frame with manual sync offset applied
    val adjustedVideoMs = currentVideoMs + manualOffsetMs
    val currentPoint = remember(adjustedVideoMs) {
        session.getPointAt(adjustedVideoMs)
    }
    val rawAngle = currentPoint?.angleDeg ?: 0f
    val netAngle = rawAngle - tareOffset
    val edgeType = session.getEdgeType(rawAngle, skateSide, tareOffset, edgeMarginDeg)
    val currentFlatTimeMs = remember(adjustedVideoMs, flatIntervals, tareOffset, edgeMarginDeg, minFlatDurationMs) {
        session.getFlatTimeAt(adjustedVideoMs, flatIntervals, tareOffset, edgeMarginDeg, minFlatDurationMs)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable { isHudVisible = !isHudVisible }
    ) {
        // 1. Fullscreen Video Surface
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false // Custom sports HUD overlay
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Top Header Bar (Close, Sync Status, Settings, Export)
        AnimatedVisibility(
            visible = isHudVisible,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Close / Back button
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC212121)),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("← Back", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }

                // Centered Sync Status Chip (Tapping opens settings directly)
                Box(
                    modifier = Modifier
                        .background(Color(0xCC212121), RoundedCornerShape(10.dp))
                        .clickable { showSettingsDialog = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (!hasTelemetry) {
                            "Video Only"
                        } else if (manualOffsetMs == 290L) {
                            "Sync: +290ms"
                        } else if (manualOffsetMs != 0L) {
                            "Sync: ${if (manualOffsetMs > 0) "+" else ""}${manualOffsetMs}ms"
                        } else {
                            "Synced (0ms)"
                        },
                        color = if (!hasTelemetry) Color(0xFF90A4AE) else if (manualOffsetMs != 0L) Color(0xFFFFD54F) else Color(0xFF81C784),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Settings ⚙️ Button
                    IconButton(
                        onClick = { showSettingsDialog = true },
                        modifier = Modifier
                            .size(32.dp)
                            .background(Color(0xCC212121), RoundedCornerShape(8.dp))
                    ) {
                        Text("⚙️", color = Color.White, fontSize = 14.sp)
                    }

                    Spacer(modifier = Modifier.width(6.dp))

                    // Export Button
                    Button(
                        onClick = { showExportDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.height(32.dp)
                    ) {
                        Text("Export 📤", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 3. Telemetry HUD Overlay (Top-Right Floating Sports HUD)
        AnimatedVisibility(
            visible = isHudVisible,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 50.dp, end = 12.dp)
        ) {
            if (hasTelemetry) {
                Box(
                    modifier = Modifier
                        .background(Color(0xD9101010), RoundedCornerShape(14.dp))
                        .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(14.dp))
                        .padding(10.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        // Interactive Skate Blade Roll Gauge Canvas
                        SkateBladeGauge(
                            rollAngleDeg = netAngle,
                            edgeType = edgeType,
                            modifier = Modifier.size(110.dp, 80.dp)
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        // Numeric Angle Display
                        val angleSign = if (netAngle > 0) "+" else ""
                        Text(
                            text = String.format(Locale.US, "%s%.1f°", angleSign, netAngle),
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false
                        )

                        Spacer(modifier = Modifier.height(2.dp))

                        // Flat Transition Duration (under angle)
                        val flatText = if (currentFlatTimeMs != null) "Flat: ${currentFlatTimeMs} ms" else "Flat: -- ms"
                        Text(
                            text = flatText,
                            color = Color(0xFFB0BEC5),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false
                        )

                        Spacer(modifier = Modifier.height(3.dp))

                        // Edge Classification Badge
                        val (edgeColor, edgeLabel) = when (edgeType) {
                            EdgeType.INSIDE -> Pair(Color(0xFF00E676), "INSIDE EDGE")
                            EdgeType.OUTSIDE -> Pair(Color(0xFFFF9100), "OUTSIDE EDGE")
                            EdgeType.FLAT -> Pair(Color(0xFFE0E0E0), "FLAT")
                        }

                        Box(
                            modifier = Modifier
                                .background(edgeColor.copy(alpha = 0.2f), RoundedCornerShape(6.dp))
                                .border(1.dp, edgeColor, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = edgeLabel,
                                color = edgeColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .background(Color(0xCC1A1A1A), RoundedCornerShape(12.dp))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "⚪ No Telemetry Data",
                        color = Color(0xFFB0BEC5),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // 4. Rolling Curve Sparkline (Bottom-Left)
        AnimatedVisibility(
            visible = isHudVisible && hasTelemetry,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 12.dp, bottom = 95.dp)
        ) {
            Box(
                modifier = Modifier
                    .background(Color(0xD9101010), RoundedCornerShape(10.dp))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
                    .padding(6.dp)
            ) {
                Column {
                    Text(
                        text = "ROLL CURVE (±1.5s)",
                        color = Color(0xFFB0BEC5),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    RollingCurveSparkline(
                        session = session,
                        currentVideoMs = adjustedVideoMs,
                        tareOffset = tareOffset,
                        modifier = Modifier.size(160.dp, 45.dp)
                    )
                }
            }
        }

        // 5. Bottom Playback Controls & Scrubber
        AnimatedVisibility(
            visible = isHudVisible,
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .navigationBarsPadding()
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .background(Color(0xE6141414), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                // Timeline Scrubber Slider
                Slider(
                    value = (currentVideoMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { fraction ->
                        val targetMs = (fraction * totalDurationMs).toLong()
                        exoPlayer.seekTo(targetMs)
                        currentVideoMs = targetMs
                    },
                    modifier = Modifier.fillMaxWidth().height(20.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF00E676),
                        activeTrackColor = Color(0xFF00E676),
                        inactiveTrackColor = Color(0x40FFFFFF)
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Play / Pause & Replay
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                if (isPlaying) {
                                    exoPlayer.pause()
                                } else {
                                    if (exoPlayer.playbackState == Player.STATE_ENDED) {
                                        exoPlayer.seekTo(0)
                                    }
                                    exoPlayer.play()
                                }
                            },
                            modifier = Modifier
                                .size(32.dp)
                                .background(Color(0xFF2C2C2C), CircleShape)
                        ) {
                            Text(
                                text = if (isPlaying) "⏸" else "▶",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        // Time display
                        val curSec = currentVideoMs / 1000
                        val curMs = (currentVideoMs % 1000) / 100
                        val totSec = totalDurationMs / 1000
                        Text(
                            text = String.format(Locale.US, "%02d.%d / %02d s", curSec, curMs, totSec),
                            color = Color.White,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    // Speed Selector Chips (0.25x, 0.5x, 1x)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        listOf(0.25f to "0.25x", 0.5f to "0.5x", 1.0f to "1x").forEach { (speed, label) ->
                            val isSelected = currentSpeed == speed
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 2.dp)
                                    .background(
                                        if (isSelected) Color(0xFF1E88E5) else Color(0xFF2C2C2C),
                                        RoundedCornerShape(6.dp)
                                    )
                                    .clickable {
                                        currentSpeed = speed
                                        exoPlayer.setPlaybackSpeed(speed)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }

        // 6. Settings Modal Dialog
        if (showSettingsDialog) {
            var offsetInputText by remember { mutableStateOf(manualOffsetMs.toString()) }

            AlertDialog(
                onDismissRequest = { showSettingsDialog = false },
                title = {
                    Text(
                        text = "⚙️ Review & Sync Settings",
                        fontWeight = FontWeight.Bold,
                        fontSize = 17.sp,
                        color = Color.White
                    )
                },
                text = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        // 1. Skate Foot Selection
                        Text("Skate Blade Foot", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF90CAF9))
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF262626), RoundedCornerShape(8.dp))
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(
                                        if (skateSide == SkateSide.RIGHT) Color(0xFF1E88E5) else Color.Transparent,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .clickable { skateSide = SkateSide.RIGHT }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Right Skate ⛸️", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(
                                        if (skateSide == SkateSide.LEFT) Color(0xFF1E88E5) else Color.Transparent,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .clickable { skateSide = SkateSide.LEFT }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Left Skate ⛸️", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // 2. Edge Deadband Margin (Flat Zone)
                        Text("Edge Flat Deadband Margin", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFFFB74D))
                        Text("Angles within ±${edgeMarginDeg.toInt()}° are classified as FLAT", fontSize = 11.sp, color = Color(0xFFAAAAAA))
                        Spacer(modifier = Modifier.height(6.dp))

                        // Quick-select segmented buttons: ±3°, ±5°, ±7°, ±10°
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF262626), RoundedCornerShape(8.dp))
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            listOf(3f, 5f, 7f, 10f).forEach { margin ->
                                val isSelected = edgeMarginDeg == margin
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .background(
                                            if (isSelected) Color(0xFFFF9100) else Color.Transparent,
                                            RoundedCornerShape(6.dp)
                                        )
                                        .clickable { edgeMarginDeg = margin }
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "±${margin.toInt()}°",
                                        color = if (isSelected) Color.Black else Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Fine-tune Stepper [-1°] and [+1°]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Button(
                                onClick = { edgeMarginDeg = (edgeMarginDeg - 1f).coerceAtLeast(1f) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("-1°", fontSize = 11.sp, color = Color.White)
                            }

                            Text(
                                text = "Active: ±${edgeMarginDeg.toInt()}°",
                                color = Color(0xFFFFB74D),
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )

                            Button(
                                onClick = { edgeMarginDeg = (edgeMarginDeg + 1f).coerceAtMost(25f) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("+1°", fontSize = 11.sp, color = Color.White)
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // 3. Minimum Flat Duration Filter (Noise Rejection)
                        Text("Minimum Flat Duration Filter", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF64B5F6))
                        Text("Flat intervals shorter than ${minFlatDurationMs}ms are ignored as chatter", fontSize = 11.sp, color = Color(0xFFAAAAAA))
                        Spacer(modifier = Modifier.height(6.dp))

                        // Quick-select chips: 10ms, 20ms, 50ms, 100ms
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF262626), RoundedCornerShape(8.dp))
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            listOf(10L, 20L, 50L, 100L).forEach { duration ->
                                val isSelected = minFlatDurationMs == duration
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .background(
                                            if (isSelected) Color(0xFF1E88E5) else Color.Transparent,
                                            RoundedCornerShape(6.dp)
                                        )
                                        .clickable { minFlatDurationMs = duration }
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "${duration}ms",
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Fine-tune Steppers [-10ms] and [+10ms]
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Button(
                                onClick = { minFlatDurationMs = (minFlatDurationMs - 10L).coerceAtLeast(0L) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("-10ms", fontSize = 11.sp, color = Color.White)
                            }

                            Text(
                                text = "Active: ${minFlatDurationMs} ms",
                                color = Color(0xFF64B5F6),
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )

                            Button(
                                onClick = { minFlatDurationMs = (minFlatDurationMs + 10L).coerceAtMost(500L) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("+10ms", fontSize = 11.sp, color = Color.White)
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // 4. Tare / Zero Calibration
                        Text("Blade Tare / Zero Calibration", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF80CBC4))
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Tare: ${String.format(Locale.US, "%.1f°", tareOffset)}",
                                fontSize = 12.sp,
                                color = Color.White,
                                fontFamily = FontFamily.Monospace
                            )
                            Row {
                                Button(
                                    onClick = { tareOffset = rawAngle },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00897B)),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text("Tare Here (${String.format(Locale.US, "%.1f°", rawAngle)})", fontSize = 11.sp, color = Color.White)
                                }
                                if (tareOffset != 0f) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Button(
                                        onClick = { tareOffset = 0f },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF424242)),
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        modifier = Modifier.height(30.dp),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text("Reset", fontSize = 11.sp, color = Color.White)
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // 5. Manual Telemetry Sync Offset
                        Text("Manual Telemetry Sync Offset", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFFFD54F))
                        Text(
                            "Fine-tune blade touchdown or turn reversals with video frames",
                            fontSize = 11.sp,
                            color = Color(0xFFAAAAAA)
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        // Stepper Buttons
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            listOf(-50L, -10L, 10L, 50L).forEach { delta ->
                                Button(
                                    onClick = {
                                        manualOffsetMs += delta
                                        offsetInputText = manualOffsetMs.toString()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF333333)),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = if (delta > 0) "+${delta}ms" else "${delta}ms",
                                        fontSize = 11.sp,
                                        color = Color.White
                                    )
                                }
                            }
                            if (manualOffsetMs != 0L) {
                                Button(
                                    onClick = {
                                        manualOffsetMs = 0L
                                        offsetInputText = "0"
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF555555)),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    modifier = Modifier.height(30.dp),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text("0ms", fontSize = 11.sp, color = Color(0xFFFFD54F))
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Precise Keyboard Input
                        OutlinedTextField(
                            value = offsetInputText,
                            onValueChange = { newVal ->
                                offsetInputText = newVal
                                val parsed = newVal.toLongOrNull()
                                if (parsed != null) {
                                    manualOffsetMs = parsed
                                }
                            },
                            label = { Text("Exact Offset (ms)", fontSize = 12.sp) },
                            prefix = { Text("Offset: ", color = Color(0xFFFFD54F), fontSize = 12.sp) },
                            suffix = { Text("ms", color = Color(0xFFAAAAAA), fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { showSettingsDialog = false },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5))
                    ) {
                        Text("Done", color = Color.White)
                    }
                },
                containerColor = Color(0xFF1E1E1E)
            )
        }

        // 7. Export Options Dialog
        if (showExportDialog) {
            AlertDialog(
                onDismissRequest = { showExportDialog = false },
                title = {
                    Text("Export Session", fontWeight = FontWeight.Bold)
                },
                text = {
                    Column {
                        Text("Choose export format:", fontSize = 14.sp)
                        Spacer(modifier = Modifier.height(16.dp))

                        // Option 1: CSV Export
                        Button(
                            onClick = {
                                showExportDialog = false
                                val csv = ExportManager.exportCsv(context, session, skateSide, tareOffset, manualOffsetMs, edgeMarginDeg)
                                ExportManager.shareFile(context, csv, "text/csv", "Share Telemetry CSV")
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E88E5)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("📄 Export CSV Telemetry", fontWeight = FontWeight.SemiBold)
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // Option 2: Burned-In MP4 Video with FPS selection
                        Text("Burned-in Video Framerate:", fontSize = 12.sp, color = Color(0xFFB0BEC5), fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF262626), RoundedCornerShape(8.dp))
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(
                                        if (selectedExportFps == 60) Color(0xFF00E676) else Color.Transparent,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .clickable { selectedExportFps = 60 }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "⛸️ 60 FPS (Ultra)",
                                    color = if (selectedExportFps == 60) Color.Black else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(
                                        if (selectedExportFps == 30) Color(0xFF00E676) else Color.Transparent,
                                        RoundedCornerShape(6.dp)
                                    )
                                    .clickable { selectedExportFps = 30 }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "⚡ 30 FPS (Fast)",
                                    color = if (selectedExportFps == 30) Color.Black else Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Button(
                            onClick = {
                                showExportDialog = false
                                isExportingVideo = true
                                exportProgress = 0f
                                scope.launch {
                                    try {
                                        val mp4 = ExportManager.exportBurnedInVideo(
                                            context = context,
                                            session = session,
                                            skateSide = skateSide,
                                            tareOffset = tareOffset,
                                            manualOffsetMs = manualOffsetMs,
                                            targetFps = selectedExportFps,
                                            edgeMarginDeg = edgeMarginDeg,
                                            minFlatDurationMs = minFlatDurationMs,
                                            onProgress = { p -> exportProgress = p }
                                        )
                                        isExportingVideo = false
                                        ExportManager.shareFile(context, mp4, "video/mp4", "Share Telemetry Video")
                                    } catch (e: Exception) {
                                        isExportingVideo = false
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("🎬 Render & Share Video", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { showExportDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // 7. Video Rendering Progress Overlay
        if (isExportingVideo) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .padding(24.dp)
                        .background(Color(0xFF212121), RoundedCornerShape(16.dp))
                        .padding(24.dp)
                ) {
                    Text("Rendering Video with HUD...", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(16.dp))
                    LinearProgressIndicator(
                        progress = { exportProgress },
                        color = Color(0xFF00E676),
                        trackColor = Color(0x33FFFFFF),
                        modifier = Modifier.width(220.dp).height(8.dp).clip(RoundedCornerShape(4.dp))
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "${(exportProgress * 100).toInt()}% complete",
                        color = Color(0xFFB0BEC5),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

/**
 * Interactive 2D Canvas rendering the cross-section of a figure skating blade
 * tilting dynamically relative to the ice surface line.
 */
@Composable
fun SkateBladeGauge(
    rollAngleDeg: Float,
    edgeType: EdgeType,
    modifier: Modifier = Modifier
) {
    val bladeColor = when (edgeType) {
        EdgeType.INSIDE -> Color(0xFF00E676)
        EdgeType.OUTSIDE -> Color(0xFFFF9100)
        EdgeType.FLAT -> Color.White
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val centerX = w / 2f
        val iceY = h * 0.85f

        // 1. Ice Surface Baseline
        drawLine(
            color = Color(0x6640C4FF),
            start = Offset(10f, iceY),
            end = Offset(w - 10f, iceY),
            strokeWidth = 3f,
            cap = StrokeCap.Round
        )

        // 2. Center Zero Tick
        drawLine(
            color = Color(0x40FFFFFF),
            start = Offset(centerX, iceY - 8f),
            end = Offset(centerX, iceY + 8f),
            strokeWidth = 2f
        )

        // 3. Angular Reference Arc
        val arcRadius = 55f
        drawArc(
            color = Color(0x25FFFFFF),
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(centerX - arcRadius, iceY - arcRadius),
            size = androidx.compose.ui.geometry.Size(arcRadius * 2f, arcRadius * 2f),
            style = Stroke(width = 2f)
        )

        // 4. Tilting Skate Blade Graphic
        // Rotates strictly around its contact point on the ice surface (centerX, iceY)
        rotate(degrees = rollAngleDeg, pivot = Offset(centerX, iceY)) {
            // Blade Stanchion (Cross-section)
            val bladeW = 8f
            val bladeH = 50f
            val bladeTop = iceY - bladeH

            // Vertical blade column
            drawLine(
                color = bladeColor,
                start = Offset(centerX, iceY),
                end = Offset(centerX, bladeTop),
                strokeWidth = bladeW,
                cap = StrokeCap.Round
            )

            // Blade Hollow (Concave curved edge on the ice)
            drawCircle(
                color = bladeColor,
                radius = 4f,
                center = Offset(centerX, iceY)
            )

            // Sole Plate / Top mounting stanchion
            val plateW = 24f
            drawLine(
                color = bladeColor.copy(alpha = 0.9f),
                start = Offset(centerX - plateW / 2f, bladeTop),
                end = Offset(centerX + plateW / 2f, bladeTop),
                strokeWidth = 4f,
                cap = StrokeCap.Round
            )
        }
    }
}

/**
 * 2-Second Rolling Curve Sparkline around current video frame.
 */
@Composable
fun RollingCurveSparkline(
    session: SessionTelemetry,
    currentVideoMs: Long,
    tareOffset: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val midY = h / 2f

        // Draw Zero Baseline
        drawLine(
            color = Color(0x40FFFFFF),
            start = Offset(0f, midY),
            end = Offset(w, midY),
            strokeWidth = 1f
        )

        // Draw Center Cursor (Current Video Time)
        val cursorX = w * 0.75f // 75% across width: shows 1.5s past, 0.5s future
        drawLine(
            color = Color(0xFFFFEB3B),
            start = Offset(cursorX, 0f),
            end = Offset(cursorX, h),
            strokeWidth = 2f
        )

        // Time window: [currentVideoMs - 1500, currentVideoMs + 500]
        val windowStart = currentVideoMs - 1500
        val windowDuration = 2000f

        val path = Path()
        var firstPoint = true

        // 45 degrees max scale
        val maxAngle = 45f

        for (i in 0 until 50) {
            val sampleTime = windowStart + (i * 40) // Every 40ms (~25 samples/sec)
            val pt = session.getPointAt(sampleTime)
            if (pt != null) {
                val x = (i / 49f) * w
                val net = pt.angleDeg - tareOffset
                val normalizedY = (net / maxAngle).coerceIn(-1f, 1f)
                val y = midY - (normalizedY * (h / 2f - 4f))

                if (firstPoint) {
                    path.moveTo(x, y)
                    firstPoint = false
                } else {
                    path.lineTo(x, y)
                }
            }
        }

        drawPath(
            path = path,
            color = Color(0xFF00E676),
            style = Stroke(width = 2.5f, cap = StrokeCap.Round)
        )
    }
}

