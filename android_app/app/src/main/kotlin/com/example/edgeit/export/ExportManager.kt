package com.example.edgeit.export

import android.content.Context
import android.content.Intent
import android.graphics.*
import android.media.*
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import com.example.edgeit.model.EdgeType
import com.example.edgeit.model.SessionTelemetry
import com.example.edgeit.model.SkateSide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs

object ExportManager {

    /**
     * Exports a synchronized CSV file containing every 100Hz telemetry sample mapped to video time.
     */
    fun exportCsv(
        context: Context,
        session: SessionTelemetry,
        skateSide: SkateSide,
        tareOffset: Float
    ): File {
        val baseName = session.videoFile.nameWithoutExtension
        val dir = session.videoFile.parentFile ?: context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val csvFile = File(dir, "${baseName}_telemetry.csv")

        FileWriter(csvFile).use { writer ->
            writer.append("VideoTime_ms,VideoTime_formatted,RawAngle_deg,TareOffset_deg,NetAngle_deg,EdgeType,SkateSide\n")

            for (pt in session.points) {
                val netAngle = pt.angleDeg - tareOffset
                val edgeType = session.getEdgeType(pt.angleDeg, skateSide, tareOffset)

                val sec = pt.videoRelativeMs / 1000
                val ms = abs(pt.videoRelativeMs % 1000)
                val timeFormatted = String.format(Locale.US, "%02d:%02d.%03d", sec / 60, sec % 60, ms)

                writer.append("${pt.videoRelativeMs},")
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
     * Renders an MP4 video with the blade roll gauge and telemetry HUD burned into every frame.
     */
    suspend fun exportBurnedInVideo(
        context: Context,
        session: SessionTelemetry,
        skateSide: SkateSide,
        tareOffset: Float,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.Default) {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(session.videoFile.absolutePath)

        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1000L
        val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

        // Normalize portrait/landscape
        val isRotated = rotation == 90 || rotation == 270
        val targetWidth = if (isRotated) rawHeight else rawWidth
        val targetHeight = if (isRotated) rawWidth else rawHeight

        // Target 720p resolution for high-speed hardware encoding
        val outWidth = if (targetWidth > targetHeight) 1280 else 720
        val outHeight = if (targetWidth > targetHeight) 720 else 1280

        val baseName = session.videoFile.nameWithoutExtension
        val dir = session.videoFile.parentFile ?: context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val outFile = File(dir, "${baseName}_hud_export.mp4")
        if (outFile.exists()) outFile.delete()

        // 30 fps export
        val fps = 30
        val frameIntervalUs = 1_000_000L / fps
        val totalFrames = ((durationMs * 1000L) / frameIntervalUs).coerceAtLeast(1L)

        // Setup MediaCodec encoder
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000) // 6 Mbps
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false

        val bufferInfo = MediaCodec.BufferInfo()

        // Drawing Paints
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 42f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setShadowLayer(4f, 2f, 2f, android.graphics.Color.BLACK)
        }

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(210, 20, 20, 20)
            style = Paint.Style.FILL
        }

        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(90, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        val bladePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL_AND_STROKE
            strokeCap = Paint.Cap.ROUND
        }

        val icePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.argb(180, 64, 196, 255)
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
        }

        try {
            for (frameIdx in 0 until totalFrames) {
                val timeUs = frameIdx * frameIntervalUs
                val currentVideoMs = timeUs / 1000L

                // Extract video frame
                val frameBitmap = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)

                val canvas = inputSurface.lockCanvas(null)

                // 1. Draw camera video frame scaled
                if (frameBitmap != null) {
                    val destRect = Rect(0, 0, outWidth, outHeight)
                    canvas.drawBitmap(frameBitmap, null, destRect, null)
                    frameBitmap.recycle()
                } else {
                    canvas.drawColor(android.graphics.Color.BLACK)
                }

                // 2. Fetch Telemetry for this exact millisecond
                val pt = session.getPointAt(currentVideoMs)
                val rawAngle = pt?.angleDeg ?: 0f
                val netAngle = rawAngle - tareOffset
                val edgeType = session.getEdgeType(rawAngle, skateSide, tareOffset)

                val (edgeColor, edgeLabel) = when (edgeType) {
                    EdgeType.INSIDE -> Pair(android.graphics.Color.parseColor("#00E676"), "INSIDE EDGE")
                    EdgeType.OUTSIDE -> Pair(android.graphics.Color.parseColor("#FF9100"), "OUTSIDE EDGE")
                    EdgeType.FLAT -> Pair(android.graphics.Color.WHITE, "FLAT")
                }

                // 3. Draw Floating Sports HUD Card (Top-Right)
                val cardW = 280f
                val cardH = 200f
                val cardX = outWidth - cardW - 30f
                val cardY = 50f
                val cardRect = RectF(cardX, cardY, cardX + cardW, cardY + cardH)

                canvas.drawRoundRect(cardRect, 20f, 20f, cardBgPaint)
                canvas.drawRoundRect(cardRect, 20f, 20f, cardBorderPaint)

                // 4. Draw Blade Gauge
                val gaugeCenterX = cardX + cardW / 2f
                val iceY = cardY + 95f

                // Ice line
                canvas.drawLine(gaugeCenterX - 75f, iceY, gaugeCenterX + 75f, iceY, icePaint)
                canvas.drawLine(gaugeCenterX, iceY - 8f, gaugeCenterX, iceY + 8f, cardBorderPaint)

                // Rotate blade on ice contact point
                canvas.save()
                canvas.rotate(netAngle, gaugeCenterX, iceY)

                bladePaint.color = edgeColor
                bladePaint.strokeWidth = 10f
                // Stanchion
                canvas.drawLine(gaugeCenterX, iceY, gaugeCenterX, iceY - 60f, bladePaint)
                // Hollow
                canvas.drawCircle(gaugeCenterX, iceY, 5f, bladePaint)
                // Plate
                bladePaint.strokeWidth = 6f
                canvas.drawLine(gaugeCenterX - 25f, iceY - 60f, gaugeCenterX + 25f, iceY - 60f, bladePaint)

                canvas.restore()

                // 5. Numeric Angle Text
                val angleSign = if (netAngle > 0) "+" else ""
                val angleText = String.format(Locale.US, "%s%.1f°", angleSign, netAngle)
                textPaint.color = android.graphics.Color.WHITE
                textPaint.textSize = 34f
                val textW = textPaint.measureText(angleText)
                canvas.drawText(angleText, gaugeCenterX - textW / 2f, cardY + 145f, textPaint)

                // 6. Edge Badge
                badgePaint.color = edgeColor
                val badgeW = 160f
                val badgeH = 34f
                val badgeX = gaugeCenterX - badgeW / 2f
                val badgeY = cardY + 155f
                val badgeRect = RectF(badgeX, badgeY, badgeX + badgeW, badgeY + badgeH)
                badgePaint.alpha = 50
                canvas.drawRoundRect(badgeRect, 8f, 8f, badgePaint)
                badgePaint.alpha = 255
                badgePaint.style = Paint.Style.STROKE
                badgePaint.strokeWidth = 2f
                canvas.drawRoundRect(badgeRect, 8f, 8f, badgePaint)
                badgePaint.style = Paint.Style.FILL

                val labelPaint = Paint(textPaint).apply {
                    textSize = 20f
                    color = edgeColor
                    setShadowLayer(0f, 0f, 0f, 0)
                }
                val labelW = labelPaint.measureText(edgeLabel)
                canvas.drawText(edgeLabel, gaugeCenterX - labelW / 2f, badgeY + 24f, labelPaint)

                // 7. Skate Side indicator (Top-Left badge)
                val skateLabel = if (skateSide == SkateSide.RIGHT) "RIGHT SKATE" else "LEFT SKATE"
                val skateTextPaint = Paint(labelPaint).apply {
                    color = android.graphics.Color.parseColor("#40C4FF")
                    textSize = 24f
                }
                canvas.drawText("⛸️ $skateLabel", 40f, 80f, skateTextPaint)

                inputSurface.unlockCanvasAndPost(canvas)

                // Drain encoder output
                while (true) {
                    val status = encoder.dequeueOutputBuffer(bufferInfo, 0)
                    if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw IllegalStateException("Format changed twice")
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (status >= 0) {
                        val encodedData = encoder.getOutputBuffer(status)
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(status, false)
                    }
                }

                onProgress((frameIdx.toFloat() / totalFrames).coerceIn(0f, 1f))
            }

            // Signal End of Stream
            encoder.signalEndOfInputStream()

            while (true) {
                val status = encoder.dequeueOutputBuffer(bufferInfo, 10000)
                if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                } else if (status >= 0) {
                    val encodedData = encoder.getOutputBuffer(status)
                    if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(status, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        } finally {
            try { encoder.stop(); encoder.release() } catch (e: Exception) {}
            try { if (muxerStarted) { muxer.stop(); muxer.release() } } catch (e: Exception) {}
            retriever.release()
            inputSurface.release()
        }

        onProgress(1.0f)
        outFile
    }
}

