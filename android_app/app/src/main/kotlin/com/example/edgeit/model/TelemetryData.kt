package com.example.edgeit.model

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class SkateSide {
    RIGHT,
    LEFT
}

enum class EdgeType {
    INSIDE,
    OUTSIDE,
    FLAT
}

data class TelemetryPoint(
    val videoRelativeMs: Long,
    val angleDeg: Float
)

data class FlatInterval(
    val startVideoMs: Long,
    val endVideoMs: Long,
    val durationMs: Long
)

data class SessionTelemetry(
    val videoFile: File,
    val binFile: File,
    val videoStartEpochMs: Long,
    val clockOffsetMs: Long,
    val points: List<TelemetryPoint>
) {
    fun getPointIndexAt(currentVideoMs: Long): Int {
        if (points.isEmpty()) return -1
        if (currentVideoMs <= points.first().videoRelativeMs) return 0
        if (currentVideoMs >= points.last().videoRelativeMs) return points.size - 1

        var low = 0
        var high = points.size - 1

        while (low <= high) {
            val mid = (low + high) ushr 1
            val midVal = points[mid].videoRelativeMs

            when {
                midVal < currentVideoMs -> low = mid + 1
                midVal > currentVideoMs -> high = mid - 1
                else -> return mid
            }
        }

        val p1 = points[high.coerceAtLeast(0)]
        val p2 = points[low.coerceAtMost(points.size - 1)]
        return if (Math.abs(p1.videoRelativeMs - currentVideoMs) <= Math.abs(p2.videoRelativeMs - currentVideoMs)) {
            high.coerceAtLeast(0)
        } else {
            low.coerceAtMost(points.size - 1)
        }
    }

    fun getPointAt(currentVideoMs: Long): TelemetryPoint? {
        val idx = getPointIndexAt(currentVideoMs)
        return if (idx in points.indices) points[idx] else null
    }

    fun computeFlatIntervals(
        tareOffsetDeg: Float = 0f,
        flatThresholdDeg: Float = 10f,
        minDurationMs: Long = 20L
    ): List<FlatInterval> {
        if (points.isEmpty()) return emptyList()
        val intervals = ArrayList<FlatInterval>()
        var inFlat = false
        var startMs = 0L
        var lastFlatMs = 0L

        for (pt in points) {
            val isFlat = Math.abs(pt.angleDeg - tareOffsetDeg) <= flatThresholdDeg
            if (isFlat) {
                if (!inFlat) {
                    inFlat = true
                    startMs = pt.videoRelativeMs
                }
                lastFlatMs = pt.videoRelativeMs
            } else {
                if (inFlat) {
                    inFlat = false
                    val duration = lastFlatMs - startMs
                    if (duration >= minDurationMs) {
                        intervals.add(FlatInterval(startMs, lastFlatMs, duration))
                    }
                }
            }
        }
        if (inFlat) {
            val duration = lastFlatMs - startMs
            if (duration >= minDurationMs) {
                intervals.add(FlatInterval(startMs, lastFlatMs, duration))
            }
        }
        return intervals
    }

    fun getFlatTimeAt(
        currentVideoMs: Long,
        intervals: List<FlatInterval>,
        tareOffsetDeg: Float = 0f,
        flatThresholdDeg: Float = 10f,
        minDurationMs: Long = 20L
    ): Long? {
        val idx = getPointIndexAt(currentVideoMs)
        if (idx !in points.indices) return null

        val currentPt = points[idx]
        val isCurrentFlat = Math.abs(currentPt.angleDeg - tareOffsetDeg) <= flatThresholdDeg

        if (isCurrentFlat) {
            // Find streak start
            var streakStartMs = currentPt.videoRelativeMs
            var i = idx
            while (i >= 0 && Math.abs(points[i].angleDeg - tareOffsetDeg) <= flatThresholdDeg) {
                streakStartMs = points[i].videoRelativeMs
                i--
            }
            val elapsedMs = (currentVideoMs - streakStartMs).coerceAtLeast(0L)
            if (elapsedMs >= minDurationMs) {
                return elapsedMs
            }
            // Before reaching minDurationMs, show the prior completed transition if any
            val prior = intervals.lastOrNull { it.endVideoMs < streakStartMs }
            return prior?.durationMs
        } else {
            // On edge: latch to the most recent completed flat interval
            val lastCompleted = intervals.lastOrNull { it.endVideoMs <= currentVideoMs }
            return lastCompleted?.durationMs
        }
    }

    fun getEdgeType(
        angleDeg: Float,
        skateSide: SkateSide,
        tareOffsetDeg: Float = 0f,
        flatThreshold: Float = 10f
    ): EdgeType {
        val adjusted = angleDeg - tareOffsetDeg
        return when (skateSide) {
            SkateSide.RIGHT -> when {
                adjusted > flatThreshold -> EdgeType.INSIDE
                adjusted < -flatThreshold -> EdgeType.OUTSIDE
                else -> EdgeType.FLAT
            }
            SkateSide.LEFT -> when {
                adjusted > flatThreshold -> EdgeType.OUTSIDE
                adjusted < -flatThreshold -> EdgeType.INSIDE
                else -> EdgeType.FLAT
            }
        }
    }
}

object TelemetryParser {
    fun parseBinary(
        rawBytes: ByteArray,
        clockOffsetMs: Long,
        videoStartEpochMs: Long
    ): List<TelemetryPoint> {
        // Defensive check: If rawBytes starts with ASCII "ACK_DUMP", skip past newline '\n'
        var startOffset = 0
        if (rawBytes.size >= 8 && rawBytes[0] == 'A'.code.toByte() && rawBytes[1] == 'C'.code.toByte() && rawBytes[2] == 'K'.code.toByte()) {
            val newlineIdx = rawBytes.indexOf('\n'.code.toByte())
            if (newlineIdx >= 0 && newlineIdx + 1 < rawBytes.size) {
                startOffset = newlineIdx + 1
            }
        }

        val effectiveBytes = if (startOffset > 0) rawBytes.copyOfRange(startOffset, rawBytes.size) else rawBytes
        val recordSize = 8
        val totalRecords = effectiveBytes.size / recordSize
        val list = ArrayList<TelemetryPoint>(totalRecords)

        val buffer = ByteBuffer.wrap(effectiveBytes).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until totalRecords) {
            val xiaoTimestampMs = buffer.int.toLong() and 0xFFFFFFFFL
            val angle = buffer.float

            val phoneEpochMs = xiaoTimestampMs + clockOffsetMs
            val videoRelativeMs = phoneEpochMs - videoStartEpochMs

            list.add(TelemetryPoint(videoRelativeMs, angle))
        }

        return list
    }

    fun saveSessionMetadata(
        videoFile: File,
        videoStartEpochMs: Long,
        clockOffsetMs: Long,
        recordCount: Int
    ) {
        val metaFile = File(videoFile.parentFile, videoFile.nameWithoutExtension + ".meta.json")
        try {
            val json = JSONObject().apply {
                put("videoStartEpochMs", videoStartEpochMs)
                put("clockOffsetMs", clockOffsetMs)
                put("recordCount", recordCount)
            }
            metaFile.writeText(json.toString(2))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun hasTelemetry(videoFile: File): Boolean {
        val binFile = File(videoFile.parentFile, videoFile.nameWithoutExtension + ".bin")
        return binFile.exists() && binFile.length() > 0
    }

    fun loadSession(videoFile: File): SessionTelemetry {
        val baseName = videoFile.nameWithoutExtension
        val binFile = File(videoFile.parentFile, "$baseName.bin")
        val metaFile = File(videoFile.parentFile, "$baseName.meta.json")

        var startEpoch = 0L
        var clockOffset = 0L

        if (metaFile.exists()) {
            try {
                val json = JSONObject(metaFile.readText())
                startEpoch = json.optLong("videoStartEpochMs", 0L)
                clockOffset = json.optLong("clockOffsetMs", 0L)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // Fallback: extract timestamp from filename "edge_skate_<timestamp>"
        if (startEpoch == 0L) {
            val tsPart = baseName.removePrefix("edge_skate_")
            startEpoch = tsPart.toLongOrNull() ?: videoFile.lastModified()
        }

        val points = if (binFile.exists() && binFile.length() > 0) {
            try {
                val bytes = binFile.readBytes()
                parseBinary(bytes, clockOffset, startEpoch)
            } catch (e: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        return SessionTelemetry(
            videoFile = videoFile,
            binFile = binFile,
            videoStartEpochMs = startEpoch,
            clockOffsetMs = clockOffset,
            points = points
        )
    }
}

