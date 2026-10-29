package com.example.edgeit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.example.edgeit.ble.BleManager
import com.example.edgeit.camera.CameraManager
import com.example.edgeit.ui.MainScreen
import com.example.edgeit.ui.theme.EdgeItTheme

class MainActivity : ComponentActivity() {
    private lateinit var bleManager: BleManager
    private lateinit var cameraManager: CameraManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bleManager = BleManager(this)
        cameraManager = CameraManager(this)

        enableEdgeToEdge()
        setContent {
            EdgeItTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainScreen(
                        bleManager = bleManager,
                        cameraManager = cameraManager
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraManager.stopRecording()
        bleManager.disconnect()
    }
}
