package com.example.edgeit.export

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.*
import com.example.edgeit.model.EdgeType
import com.example.edgeit.model.SessionTelemetry
import com.example.edgeit.model.SkateSide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

@UnstableApi
object ExportManager {

    /**
     * Exports a synchronized CSV file containing every 100Hz telemetry sample mapped to video time.
     */
    fun exportCsv(
        context: Context,
        session: SessionTelemetry,
        skateSide: SkateSide,
        tareOffset: Float,
        manualOffsetMs: Long = 290L,
        edgeMarginDeg: Float = 3f
    ): File {
        val baseName = session.videoFile.nameWithoutExtension
        val dir = session.videoFile.parentFile ?: context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val csvFile = File(dir, "${baseName}_telemetry.csv")

        FileWriter(csvFile).use { writer ->
            writer.append("VideoTime_ms,SyncOffset_ms,AdjustedVideoTime_ms,VideoTime_formatted,RawAngle_deg,TareOffset_deg,NetAngle_deg,EdgeType,SkateSide\n")

            for (pt in session.points) {
                val adjustedTime = pt.videoRelativeMs + manualOffsetMs
                val netAngle = pt.angleDeg - tareOffset
                val edgeType = session.getEdgeType(pt.angleDeg, skateSide, tareOffset, edgeMarginDeg)

                val sec = adjustedTime / 1000
                val ms = abs(adjustedTime % 1000)
                val timeFormatted = String.format(Locale.US, "%02d:%02d.%03d", sec / 60, sec % 60, ms)

                writer.append("${pt.videoRelativeMs},")
                writer.append("$manualOffsetMs,")
                writer.append("$adjustedTime,")
                writer.append("$timeFormatted,")
                writer.append(String.format(Locale.US, "%.2f,", pt.angleDeg))
                writer.append(String.format(Locale.US, "%.2f,", tareOffset))
                writer.append(String.format(Locale.US, "%.2f,", netAngle))
                writer.append("${edgeType.name},")
                writer.append("${skateSide.name}\n")
            }
        }

        return csvFile
    }

    /**
     * Shares any file using the Android system ShareSheet.
     */
    fun shareFile(context: Context, file: File, mimeType: String, title: String) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            file
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(intent, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    /**
     * Renders a fluid MP4 video with the blade roll gauge and telemetry HUD burned into every frame
     * using Android Media3 Transformer hardware acceleration.
     */
    suspend fun exportBurnedInVideo(
        context: Context,
        session: SessionTelemetry,
        skateSide: SkateSide,
        tareOffset: Float,
        manualOffsetMs: Long = 290L,
        targetFps: Int = 60,
        edgeMarginDeg: Float = 3f,
        minFlatDurationMs: Long = 20L,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.Main) {
        val retriever = android.media.MediaMetadataRetriever()
        retriever.setDataSource(session.videoFile.absolutePath)

        val rawWidth = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
        val rawHeight = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1280
        val rotation = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        retriever.release()

        val isRotated = rotation == 90 || rotation == 270
        val outWidth = if (isRotated) rawHeight else rawWidth
        val outHeight = if (isRotated) rawWidth else rawHeight

        val baseName = session.videoFile.nameWithoutExtension
        val dir = session.videoFile.parentFile ?: context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val outFile = File(dir, "${baseName}_hud_${targetFps}fps.mp4")
        if (outFile.exists()) outFile.delete()

        // Precompute flat intervals for transition duration tracking
        val flatIntervals = session.computeFlatIntervals(tareOffset, edgeMarginDeg, minFlatDurationMs)

        // Persistent bitmap and canvas for drawing overlay
        val overlayBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlayBitmap)

        // Drawing Paints
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 32f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
        }

        val flatTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B0BEC5")
            textSize = 18f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 18, 18, 18)
            style = Paint.Style.FILL
        }

        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(100, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL_AND_STROKE
            strokeCap = Paint.Cap.ROUND
        }

        val icePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 64, 196, 255)
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
        }

        val overlay: TextureOverlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap {
                val currentVideoMs = (presentationTimeUs / 1000L) + manualOffsetMs

                // Clear canvas with transparent color
                overlayBitmap.eraseColor(Color.TRANSPARENT)

                // Fetch Telemetry for this exact millisecond
                val pt = session.getPointAt(currentVideoMs)
                val rawAngle = pt?.angleDeg ?: 0f
                val netAngle = rawAngle - tareOffset
                val edgeType = session.getEdgeType(rawAngle, skateSide, tareOffset, edgeMarginDeg)
                val flatTimeMs = session.getFlatTimeAt(currentVideoMs, flatIntervals, tareOffset, edgeMarginDeg, minFlatDurationMs)

                val (edgeColor, edgeLabel) = when (edgeType) {
                    EdgeType.INSIDE -> Pair(Color.parseColor("#00E676"), "INSIDE EDGE")
                    EdgeType.OUTSIDE -> Pair(Color.parseColor("#FF9100"), "OUTSIDE EDGE")
                    EdgeType.FLAT -> Pair(Color.WHITE, "FLAT")
                }

                // Sports HUD Card (Top-Right)
                val cardW = 280f
                val cardH = 210f
                val cardX = outWidth - cardW - 30f
                val cardY = 50f
                val cardRect = RectF(cardX, cardY, cardX + cardW, cardY + cardH)

                canvas.drawRoundRect(cardRect, 20f, 20f, cardBgPaint)
                canvas.drawRoundRect(cardRect, 20f, 20f, cardBorderPaint)

                // Blade Gauge
                val gaugeCenterX = cardX + cardW / 2f
                val iceY = cardY + 85f

                // Ice line
                canvas.drawLine(gaugeCenterX - 75f, iceY, gaugeCenterX + 75f, iceY, icePaint)
                canvas.drawLine(gaugeCenterX, iceY - 8f, gaugeCenterX, iceY + 8f, cardBorderPaint)

                // Rotate blade on ice contact point
                canvas.save()
                canvas.rotate(netAngle, gaugeCenterX, iceY)

                bladePaint.color = edgeColor
                bladePaint.strokeWidth = 10f
                // Stanchion
                canvas.drawLine(gaugeCenterX, iceY, gaugeCenterX, iceY - 55f, bladePaint)
                // Hollow
                canvas.drawCircle(gaugeCenterX, iceY, 5f, bladePaint)
                // Plate
                bladePaint.strokeWidth = 6f
                canvas.drawLine(gaugeCenterX - 25f, iceY - 55f, gaugeCenterX + 25f, iceY - 55f, bladePaint)

                canvas.restore()

                // Numeric Angle Text
                val angleSign = if (netAngle > 0) "+" else ""
                val angleText = String.format(Locale.US, "%s%.1f°", angleSign, netAngle)
                textPaint.color = Color.WHITE
                val textW = textPaint.measureText(angleText)
                canvas.drawText(angleText, gaugeCenterX - textW / 2f, cardY + 128f, textPaint)

                // Flat Transition Duration (under angle)
                val flatText = if (flatTimeMs != null) "Flat: ${flatTimeMs} ms" else "Flat: -- ms"
                val flatW = flatTimePaint.measureText(flatText)
                canvas.drawText(flatText, gaugeCenterX - flatW / 2f, cardY + 152f, flatTimePaint)

                // Edge Badge
                badgePaint.color = edgeColor
                val badgeW = 160f
                val badgeH = 30f
                val badgeX = gaugeCenterX - badgeW / 2f
                val badgeY = cardY + 165f
                val badgeRect = RectF(badgeX, badgeY, badgeX + badgeW, badgeY + badgeH)
                badgePaint.alpha = 50
                canvas.drawRoundRect(badgeRect, 8f, 8f, badgePaint)
                badgePaint.alpha = 255
                badgePaint.style = Paint.Style.STROKE
                badgePaint.strokeWidth = 2f
                canvas.drawRoundRect(badgeRect, 8f, 8f, badgePaint)
                badgePaint.style = Paint.Style.FILL

                val labelPaint = Paint(textPaint).apply {
                    textSize = 19f
                    color = edgeColor
                    setShadowLayer(0f, 0f, 0f, 0)
                }
                val labelW = labelPaint.measureText(edgeLabel)
                canvas.drawText(edgeLabel, gaugeCenterX - labelW / 2f, badgeY + 22f, labelPaint)

                // Skate Side indicator (Top-Left badge)
                val skateLabel = if (skateSide == SkateSide.RIGHT) "RIGHT SKATE" else "LEFT SKATE"
                val skateTextPaint = Paint(labelPaint).apply {
                    color = Color.parseColor("#40C4FF")
                    textSize = 24f
                }
                canvas.drawText("⛸️ $skateLabel", 40f, 80f, skateTextPaint)

                return overlayBitmap
            }
        }

        val videoEffects = mutableListOf<androidx.media3.common.Effect>(
            OverlayEffect(listOf(overlay))
        )

        if (targetFps == 30) {
            try {
                videoEffects.add(0, FrameDropEffect.createDefaultFrameDropEffect(30f))
            } catch (e: Exception) {
                // If frame drop effect unavailable, proceed with default framerate
            }
        }

        val effects = Effects(
            /* audioProcessors = */ emptyList(),
            /* videoEffects = */ videoEffects
        )

        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(session.videoFile)))
            .setEffects(effects)
            .build()

        suspendCancellableCoroutine { continuation ->
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        onProgress(1.0f)
                        if (continuation.isActive) {
                            continuation.resume(outFile)
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(exportException)
                        }
                    }
                })
                .build()

            // Progress polling loop
            val pollingJob = CoroutineScope(Dispatchers.Main).launch {
                val progressHolder = ProgressHolder()
                while (continuation.isActive) {
                    val state = transformer.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress / 100f)
                    }
                    delay(150)
                }
            }

            continuation.invokeOnCancellation {
                pollingJob.cancel()
                transformer.cancel()
            }

            transformer.start(editedMediaItem, outFile.absolutePath)
        }
    }
}
