package com.example.edgeit.ui

import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.edgeit.model.SessionTelemetry
import com.example.edgeit.model.TelemetryParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun GalleryScreen(
    onClose: () -> Unit,
    onSelectSession: (SessionTelemetry) -> Unit
) {
    val context = LocalContext.current
    val moviesDir = remember {
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
    }

    // Refreshable list of video files
    var videoFiles by remember {
        mutableStateOf(
            moviesDir.listFiles { file ->
                file.isFile && file.name.endsWith(".mp4", ignoreCase = true)
            }?.sortedByDescending { it.lastModified() } ?: emptyList()
        )
    }

    var fileToDelete by remember { mutableStateOf<File?>(null) }
    val dateFormat = remember { SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()) }

    fun refreshFiles() {
        videoFiles = moviesDir.listFiles { file ->
            file.isFile && file.name.endsWith(".mp4", ignoreCase = true)
        }?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    // Refresh file list every time the gallery screen becomes active
    LaunchedEffect(Unit) {
        refreshFiles()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF121212))
            .systemBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF262626)),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Text("← Back", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }

                Spacer(modifier = Modifier.width(12.dp))

                Text(
                    text = "Skate Gallery",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    softWrap = false
                )

                Spacer(modifier = Modifier.weight(1f))

                // Badge for clips count (will never wrap or squish)
                Box(
                    modifier = Modifier
                        .background(Color(0xFF262626), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${videoFiles.size} clips",
                        color = Color(0xFF90A4AE),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Session List or Empty State
            if (videoFiles.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "🎬 No Recorded Sessions",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Record a video with edge-it to see telemetry reviews here.",
                            color = Color(0xFF888888),
                            fontSize = 13.sp
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(videoFiles, key = { it.absolutePath }) { file ->
                        val hasTelemetry = remember(file) { TelemetryParser.hasTelemetry(file) }
                        val fileSizeMb = remember(file) { file.length() / (1024f * 1024f) }
                        val formattedDate = remember(file) {
                            val epoch = file.nameWithoutExtension.removePrefix("edge_skate_").toLongOrNull()
                                ?: file.lastModified()
                            dateFormat.format(Date(epoch))
                        }

                        // Dim un-synced takes to 55%
                        val cardAlpha = if (hasTelemetry) 1.0f else 0.55f

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(cardAlpha)
                                .clickable {
                                    val session = TelemetryParser.loadSession(file)
                                    onSelectSession(session)
                                },
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (hasTelemetry) Color(0x3300E676) else Color(0x22FFFFFF)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = formattedDate,
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(3.dp))

                                    Text(
                                        text = file.name,
                                        color = Color(0xFF888888),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )

                                    Spacer(modifier = Modifier.height(8.dp))

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // Telemetry status badge
                                        if (hasTelemetry) {
                                            Box(
                                                modifier = Modifier
                                                    .background(Color(0x2600E676), RoundedCornerShape(6.dp))
                                                    .border(1.dp, Color(0xFF00E676), RoundedCornerShape(6.dp))
                                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "🟢 Telemetry Synced",
                                                    color = Color(0xFF00E676),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .background(Color(0x22FFFFFF), RoundedCornerShape(6.dp))
                                                    .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(6.dp))
                                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "⚪ No Telemetry Data",
                                                    color = Color(0xFFB0BEC5),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.width(8.dp))

                                        Text(
                                            text = String.format(Locale.US, "%.1f MB", fileSizeMb),
                                            color = Color(0xFFAAAAAA),
                                            fontSize = 11.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }

                                // Delete button
                                IconButton(
                                    onClick = { fileToDelete = file },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Text("🗑️", fontSize = 16.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Delete Confirmation Dialog
        fileToDelete?.let { file ->
            AlertDialog(
                onDismissRequest = { fileToDelete = null },
                title = { Text("Delete Session?") },
                text = {
                    Text(
                        "Are you sure you want to delete '${file.name}' along with its skate telemetry data? This cannot be undone.",
                        fontSize = 13.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val baseName = file.nameWithoutExtension
                            val bin = File(file.parentFile, "$baseName.bin")
                            val meta = File(file.parentFile, "$baseName.meta.json")
                            val csv = File(file.parentFile, "${baseName}_telemetry.csv")
                            val exportMp4 = File(file.parentFile, "${baseName}_hud_30fps.mp4")
                            val exportMp460 = File(file.parentFile, "${baseName}_hud_60fps.mp4")

                            file.delete()
                            if (bin.exists()) bin.delete()
                            if (meta.exists()) meta.delete()
                            if (csv.exists()) csv.delete()
                            if (exportMp4.exists()) exportMp4.delete()
                            if (exportMp460.exists()) exportMp460.delete()

                            fileToDelete = null
                            refreshFiles()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                    ) {
                        Text("Delete", color = Color.White)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { fileToDelete = null }) {
                        Text("Cancel")
                    }
                },
                containerColor = Color(0xFF212121)
            )
        }
    }
}

