package com.example.edgeit.camera

import android.content.Context
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class CameraManager(private val context: Context) {
    companion object {
        private const val TAG = "EdgeIt_Camera"
    }

    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var isStartingRecording = false

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordingDurationSec = MutableStateFlow(0)
    val recordingDurationSec: StateFlow<Int> = _recordingDurationSec.asStateFlow()

    private var durationJob: Job? = null

    fun initializeCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onInitialized: () -> Unit = {}
    ) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            // 1. Preview
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            // 2. Video Recorder with 1080p target (and 720p fallback)
            val qualitySelector = QualitySelector.from(
                Quality.FHD,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
            )

            val recorder = Recorder.Builder()
                .setQualitySelector(qualitySelector)
                .build()

            videoCapture = VideoCapture.withOutput(recorder)

            // 3. Select Back Camera
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    videoCapture
                )
                Log.i(TAG, "CameraX successfully bound to lifecycle targeting 1080p")
                onInitialized()
            } catch (exc: Exception) {
                Log.e(TAG, "Use case binding failed", exc)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun startRecording(
        outputFile: File,
        onStarted: () -> Unit = {},
        onFinalized: (File) -> Unit = {},
        onError: (String) -> Unit = {}
    ) {
        val capture = videoCapture ?: run {
            onError("VideoCapture not ready")
            return
        }

        if (activeRecording != null || _isRecording.value || isStartingRecording) {
            Log.w(TAG, "startRecording ignored: recording is already active or starting")
            return
        }

        isStartingRecording = true
        val fileOutputOptions = FileOutputOptions.Builder(outputFile).build()

        activeRecording = capture.output
            .prepareRecording(context, fileOutputOptions)
            .apply {
                // Enable audio if permission is granted
                try {
                    withAudioEnabled()
                } catch (e: SecurityException) {
                    Log.w(TAG, "Audio permission not granted, recording video only")
                }
            }
            .start(ContextCompat.getMainExecutor(context)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Start -> {
                        isStartingRecording = false
                        _isRecording.value = true
                        _recordingDurationSec.value = 0
                        durationJob = CoroutineScope(Dispatchers.Main).launch {
                            while (isActive && _isRecording.value) {
                                delay(1000)
                                _recordingDurationSec.value += 1
                            }
                        }
                        Log.i(TAG, "VideoRecordEvent.Start: Recording officially launched into ${outputFile.name}")
                        onStarted()
                    }
                    is VideoRecordEvent.Finalize -> {
                        isStartingRecording = false
                        durationJob?.cancel()
                        _isRecording.value = false
                        activeRecording = null
                        if (!recordEvent.hasError()) {
                            Log.i(TAG, "VideoRecordEvent.Finalize: Video saved cleanly to ${outputFile.absolutePath}")
                            onFinalized(outputFile)
                        } else {
                            Log.e(TAG, "VideoRecordEvent.Finalize with error: ${recordEvent.error}")
                            onError("Video error: ${recordEvent.error}")
                        }
                    }
                }
            }
    }

    fun stopRecording() {
        isStartingRecording = false
        activeRecording?.stop()
        activeRecording = null
        durationJob?.cancel()
        _isRecording.value = false
    }
}

