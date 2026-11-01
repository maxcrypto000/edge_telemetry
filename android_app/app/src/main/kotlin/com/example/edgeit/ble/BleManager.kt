package com.example.edgeit.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.*

sealed class BleConnectionState {
    object Disconnected : BleConnectionState()
    object Scanning : BleConnectionState()
    object Connecting : BleConnectionState()
    data class Connected(val deviceName: String, val address: String) : BleConnectionState()
}

sealed class DumpState {
    object Idle : DumpState()
    object WaitingForHeader : DumpState()
    data class Downloading(val bytesReceived: Int, val totalBytes: Int, val progress: Float) : DumpState()
    data class Completed(val data: ByteArray) : DumpState()
    data class Error(val message: String) : DumpState()
}

class BleManager(private val context: Context) {
    companion object {
        private const val TAG = "EdgeIt_BLE"
        val UART_SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val RX_CHAR_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // App writes to XIAO
        val TX_CHAR_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // App listens to XIAO
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        const val TARGET_DEVICE_NAME = "edge-it"
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    private var bluetoothGatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    private var isConnectingOrConnected = false
    private var currentScanCallback: ScanCallback? = null
    private var disconnectJob: Job? = null

    // True while recording session is active (for auto-reconnect on ice)
    var isSessionActive: Boolean = false

    // Deduplication of incoming BLE messages within short window
    private var lastMessageText: String = ""
    private var lastMessageTimeMs: Long = 0

    private val _connectionState = MutableStateFlow<BleConnectionState>(BleConnectionState.Disconnected)
    val connectionState: StateFlow<BleConnectionState> = _connectionState.asStateFlow()

    private val _dumpState = MutableStateFlow<DumpState>(DumpState.Idle)
    val dumpState: StateFlow<DumpState> = _dumpState.asStateFlow()

    private var dumpExpectedBytes: Int = 0
    private var dumpBuffer: java.io.ByteArrayOutputStream? = null
    var onDumpCompleted: ((ByteArray) -> Unit)? = null

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _clockOffsetMs = MutableStateFlow<Long?>(null)
    val clockOffsetMs: StateFlow<Long?> = _clockOffsetMs.asStateFlow()

    private val _lastRttMs = MutableStateFlow<Long?>(null)
    val lastRttMs: StateFlow<Long?> = _lastRttMs.asStateFlow()

    private val _batteryLevel = MutableStateFlow<Int?>(null)
    val batteryLevel: StateFlow<Int?> = _batteryLevel.asStateFlow()

    private val _batteryVoltage = MutableStateFlow<Float?>(null)
    val batteryVoltage: StateFlow<Float?> = _batteryVoltage.asStateFlow()

    // Callbacks for protocol events
    var onAckStartReceived: (() -> Unit)? = null
    var onAckStopReceived: ((recordsCount: Long) -> Unit)? = null
    var onEmergencyShutdownReceived: (() -> Unit)? = null

    // For RTT calculation
    private var pingSendTimeMs: Long = 0
    private var startSendTimeMs: Long = 0

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    fun addLog(msg: String) {
        val timestamp = timeFormat.format(Date())
        val entry = "$timestamp - $msg"
        Log.i(TAG, entry)
        _logs.value = (_logs.value + entry).takeLast(50)
    }

    @SuppressLint("MissingPermission")
    fun startScanAndConnect() {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            addLog("Bluetooth is disabled or not available")
            return
        }

        if (isConnectingOrConnected || _connectionState.value !is BleConnectionState.Disconnected) {
            addLog("Already connected or scanning")
            return
        }

        val scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            addLog("BLE Scanner not available")
            return
        }

        stopScanInternal()

        _connectionState.value = BleConnectionState.Scanning
        addLog("Scanning for '$TARGET_DEVICE_NAME'...")

        val filter = ScanFilter.Builder()
            .setDeviceName(TARGET_DEVICE_NAME)
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result?.device?.let { device ->
                    val name = device.name ?: ""
                    if (name.equals(TARGET_DEVICE_NAME, ignoreCase = true)) {
                        synchronized(this@BleManager) {
                            if (isConnectingOrConnected) return
                            isConnectingOrConnected = true
                        }
                        addLog("Found target: $name (${device.address}). Connecting...")
                        stopScanInternal()
                        connectToDevice(device)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                addLog("Scan failed with error: $errorCode")
                synchronized(this@BleManager) {
                    isConnectingOrConnected = false
                }
                _connectionState.value = BleConnectionState.Disconnected
            }
        }

        currentScanCallback = scanCallback
        scanner.startScan(listOf(filter), settings, scanCallback)

        // Timeout scan after 10 seconds if not found
        CoroutineScope(Dispatchers.Main).launch {
            delay(10000)
            if (_connectionState.value is BleConnectionState.Scanning) {
                stopScanInternal()
                synchronized(this@BleManager) {
                    isConnectingOrConnected = false
                }
                _connectionState.value = BleConnectionState.Disconnected
                addLog("Scan timed out. Device not found.")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        currentScanCallback?.let {
            try {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(it)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping scan", e)
            }
        }
        currentScanCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        _connectionState.value = BleConnectionState.Connecting
        try {
            bluetoothGatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing previous gatt", e)
        }
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        val gatt = bluetoothGatt
        if (gatt == null) {
            cleanupGatt()
            return
        }

        addLog("Initiating BLE disconnect...")
        // 1. Notify peripheral to disconnect its side
        sendCommand("DISCONNECT")

        // 2. Request GAP link disconnect over the air
        gatt.disconnect()

        // 3. Fallback safety timer: do NOT close immediately so LL_TERMINATE_IND can be sent over the air.
        // Wait for onConnectionStateChange(STATE_DISCONNECTED); close only if callback does not arrive in 1.5s.
        disconnectJob?.cancel()
        disconnectJob = CoroutineScope(Dispatchers.Main).launch {
            delay(1500)
            if (bluetoothGatt != null) {
                addLog("BLE disconnect timeout reached; forcing local cleanup")
                cleanupGatt()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun forceReset() {
        addLog("Force resetting BLE connection & scanner...")
        stopScanInternal()
        disconnectJob?.cancel()
        try {
            bluetoothGatt?.disconnect()
        } catch (e: Exception) {}
        cleanupGatt()
    }

    @SuppressLint("MissingPermission")
    private fun cleanupGatt() {
        try {
            bluetoothGatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing gatt", e)
        }
        bluetoothGatt = null
        rxCharacteristic = null
        txCharacteristic = null
        synchronized(this@BleManager) {
            isConnectingOrConnected = false
        }
        _batteryLevel.value = null
        _batteryVoltage.value = null
        _connectionState.value = BleConnectionState.Disconnected
        addLog("BLE connection cleared")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt?, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                addLog("GATT Connected. Discovering services...")
                gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                gatt?.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                addLog("GATT Disconnected")
                disconnectJob?.cancel()
                cleanupGatt()

                // If on ice during an active recording session, attempt auto-reconnect
                if (isSessionActive) {
                    addLog("[ICE] Out of range! Skate recording autonomously. Auto-reconnecting...")
                    CoroutineScope(Dispatchers.Main).launch {
                        delay(1200)
                        if (isSessionActive && _connectionState.value is BleConnectionState.Disconnected) {
                            startScanAndConnect()
                        }
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && gatt != null) {
                val uartService = gatt.getService(UART_SERVICE_UUID)
                if (uartService != null) {
                    rxCharacteristic = uartService.getCharacteristic(RX_CHAR_UUID)
                    txCharacteristic = uartService.getCharacteristic(TX_CHAR_UUID)

                    if (txCharacteristic != null) {
                        // Enable local notifications
                        gatt.setCharacteristicNotification(txCharacteristic, true)

                        // Enable remote CCCD notifications
                        val descriptor = txCharacteristic?.getDescriptor(CCCD_UUID)
                        if (descriptor != null) {
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gatt.writeDescriptor(descriptor)
                            addLog("Subscribed to Nordic UART TX notifications")
                        }
                    }

                    val name = gatt.device.name ?: TARGET_DEVICE_NAME
                    _connectionState.value = BleConnectionState.Connected(name, gatt.device.address)
                    addLog("Ready for telemetry commands!")

                    // Auto-sync clock upon connection & query battery
                    CoroutineScope(Dispatchers.Main).launch {
                        delay(400)
                        if (_connectionState.value is BleConnectionState.Connected) {
                            addLog("[AUTO-SYNC] Performing initial clock synchronization...")
                            syncClock()
                            delay(300)
                            sendQueryBattery()
                        }
                    }
                } else {
                    addLog("Nordic UART Service not found on device!")
                }
            } else {
                addLog("Service discovery failed: $status")
            }
        }

        @Deprecated("Deprecated in Java for API 33+")
        override fun onCharacteristicChanged(gatt: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            // Guard against duplicate callback on Android 13+
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
                characteristic?.value?.let { data ->
                    handleIncomingData(data)
                }
            }
        }

        // Android 13+ callback
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncomingData(value)
        }
    }

    private fun handleIncomingData(value: ByteArray) {
        val currentDump = _dumpState.value
        if (currentDump is DumpState.Downloading) {
            // Check if this chunk is the completion sentinel "\nDUMP_DONE\n"
            val textCheck = try {
                String(value, StandardCharsets.UTF_8).trim()
            } catch (e: Exception) {
                ""
            }

            if (textCheck.contains("DUMP_DONE")) {
                val finalBytes = dumpBuffer?.toByteArray() ?: ByteArray(0)
                addLog("[DUMP] Completed via DUMP_DONE! Received ${finalBytes.size} bytes.")
                _dumpState.value = DumpState.Completed(finalBytes)
                CoroutineScope(Dispatchers.Main).launch {
                    onDumpCompleted?.invoke(finalBytes)
                }
                return
            }

            // Write raw binary payload into buffer
            dumpBuffer?.write(value)
            val currentSize = dumpBuffer?.size() ?: 0
            val total = dumpExpectedBytes
            val progress = if (total > 0) (currentSize.toFloat() / total).coerceIn(0f, 1f) else 0f
            _dumpState.value = DumpState.Downloading(currentSize, total, progress)

            if (currentSize >= total && total > 0) {
                val finalBytes = dumpBuffer?.toByteArray() ?: ByteArray(0)
                addLog("[DUMP] All $total bytes received! Finalizing...")
                _dumpState.value = DumpState.Completed(finalBytes)
                CoroutineScope(Dispatchers.Main).launch {
                    onDumpCompleted?.invoke(finalBytes)
                }
            }
            return
        }

        // Standard text message processing
        val text = String(value, StandardCharsets.UTF_8).trim()
        handleIncomingMessage(text)
    }

    private fun handleIncomingMessage(text: String) {
        val receiveTimeMs = System.currentTimeMillis()

        // Deduplicate identical text packets received within 150ms
        if (text == lastMessageText && (receiveTimeMs - lastMessageTimeMs) < 150) {
            Log.d(TAG, "Deduplicated repeated BLE RX message: $text")
            return
        }
        lastMessageText = text
        lastMessageTimeMs = receiveTimeMs

        addLog("[BLE RX] $text")

        when {
            text.startsWith("PONG:") -> {
                val xiaoMillis = text.substringAfter("PONG:").trim().toLongOrNull() ?: 0L
                val rtt = receiveTimeMs - pingSendTimeMs
                // Offset calculation: PhoneClock - (XiaoClock + RTT/2)
                val offset = receiveTimeMs - (xiaoMillis + rtt / 2)
                _lastRttMs.value = rtt
                _clockOffsetMs.value = offset
                addLog("[SYNC] PONG received! RTT=${rtt}ms, Clock Offset=${offset}ms")
            }
            text.startsWith("ACK_START") -> {
                isSessionActive = true
                val skateMillis = text.substringAfter("ACK_START").trim().toLongOrNull()
                val rtt = receiveTimeMs - startSendTimeMs
                if (skateMillis != null && skateMillis > 0 && startSendTimeMs > 0) {
                    val offset = receiveTimeMs - (skateMillis + rtt / 2)
                    _lastRttMs.value = rtt
                    _clockOffsetMs.value = offset
                    addLog("[SYNC AT START] RTT=${rtt}ms, Clock Offset=${offset}ms (Skate: ${skateMillis}ms)")
                }
                addLog("[EVENT] ACK_START received! Triggering camera instantly...")
                CoroutineScope(Dispatchers.Main).launch {
                    onAckStartReceived?.invoke()
                }
            }
            text.startsWith("ACK_STOP") -> {
                isSessionActive = false
                val count = text.substringAfter("ACK_STOP").trim().toLongOrNull() ?: 0L
                addLog("[EVENT] ACK_STOP received! Total records on skate: $count")
                CoroutineScope(Dispatchers.Main).launch {
                    onAckStopReceived?.invoke(count)
                }
            }
            text.startsWith("ACK_DUMP") -> {
                val expected = text.substringAfter("ACK_DUMP").trim().toIntOrNull() ?: 0
                if (expected > 0) {
                    dumpExpectedBytes = expected
                    dumpBuffer = java.io.ByteArrayOutputStream(expected)
                    _dumpState.value = DumpState.Downloading(0, expected, 0f)
                    addLog("[DUMP] Skate initiating stream: $expected bytes expected")
                } else {
                    _dumpState.value = DumpState.Error("No data on skate flash")
                    addLog("[DUMP ERROR] Skate reported 0 bytes to dump")
                }
            }
            text.startsWith("ERR_") -> {
                _dumpState.value = DumpState.Error(text)
                addLog("[BLE ERROR] $text")
            }
            text.startsWith("ACK_DISCONNECT") -> {
                addLog("[EVENT] Skate ACK_DISCONNECT received")
            }
            text.startsWith("ACK_CALIBRATE") -> {
                addLog("[EVENT] Skate IMU Recalibration Complete! Gyro zeroed.")
                CoroutineScope(Dispatchers.Main).launch {
                    onCalibrateCompleted?.invoke()
                }
            }
            text.startsWith("ACK_STANDBY") -> {
                addLog("[EVENT] Skate entered Deep Sleep (System OFF). Wakes on RESET button.")
                disconnect()
            }
            text.startsWith("BATT:SHUTDOWN") -> {
                addLog("[EMERGENCY] Skate initiated Low Voltage Cutoff (<=10%) emergency shutdown!")
                _batteryLevel.value = 0
                disconnect()
                CoroutineScope(Dispatchers.Main).launch {
                    onEmergencyShutdownReceived?.invoke()
                }
            }
            text.startsWith("BATT:") -> {
                val payload = text.removePrefix("BATT:").trim()
                val parts = payload.split(":")
                val pct = parts.getOrNull(0)?.toIntOrNull()
                val volts = parts.getOrNull(1)?.toFloatOrNull()
                if (pct != null) {
                    _batteryLevel.value = pct
                }
                if (volts != null) {
                    _batteryVoltage.value = volts
                }
                addLog("[BATTERY] Skate battery: ${pct ?: "--"}% (${String.format(Locale.US, "%.2fV", volts ?: 0f)})")
            }
        }
    }

    fun startDump() {
        if (_connectionState.value !is BleConnectionState.Connected) {
            addLog("[DUMP] Cannot dump: Not connected to skate")
            _dumpState.value = DumpState.Error("Not connected")
            return
        }
        addLog("[DUMP] Requesting telemetry binary dump...")
        dumpExpectedBytes = 0
        dumpBuffer = java.io.ByteArrayOutputStream()
        _dumpState.value = DumpState.WaitingForHeader
        sendCommand("DUMP")
    }

    fun resetDumpState() {
        _dumpState.value = DumpState.Idle
        dumpBuffer = null
        dumpExpectedBytes = 0
    }

    @SuppressLint("MissingPermission")
    fun sendCommand(cmd: String): Boolean {
        val gatt = bluetoothGatt ?: return false
        val rx = rxCharacteristic ?: return false

        val bytes = (cmd + "\n").toByteArray(StandardCharsets.UTF_8)
        rx.value = bytes
        rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val success = gatt.writeCharacteristic(rx)
        if (success) {
            addLog("[BLE TX] $cmd")
        } else {
            addLog("[BLE TX ERROR] Failed to send $cmd")
        }
        return success
    }

    fun syncClock() {
        pingSendTimeMs = System.currentTimeMillis()
        sendCommand("PING")
    }

    fun sendStart() {
        startSendTimeMs = System.currentTimeMillis()
        sendCommand("START")
    }

    fun sendStop() {
        sendCommand("STOP")
    }

    var onCalibrateCompleted: (() -> Unit)? = null

    fun sendCalibrate() {
        sendCommand("CALIBRATE")
    }

    fun sendStandby() {
        sendCommand("STANDBY")
    }

    fun sendQueryBattery() {
        sendCommand("BATT")
    }
}

