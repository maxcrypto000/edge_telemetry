# ⛸️ edge-it: Figure Skating Blade Telemetry System

A high-performance sports analytics and telemetry platform designed to capture, synchronize, and visualize figure skating blade roll angles with millisecond precision. 

The system pairs a hardware sensor node attached directly to the skate blade (**Seeed Studio XIAO nRF52840 Sense**) with an Android application (**CameraX + Media3 ExoPlayer + Media3 Transformer**), fusing 60 fps high-speed smartphone video with 100 Hz 6-DoF inertial telemetry.

---

## 📑 Table of Contents
1. [System Overview & Architecture](#-system-overview--architecture)
2. [Hardware Platform & Specifications](#-hardware-platform--specifications)
3. [Sensor Fusion & Biomechanical Mathematics](#-sensor-fusion--biomechanical-mathematics)
4. [Binary Storage & Flash Architecture](#-binary-storage--flash-architecture)
5. [BLE Protocol & Synchronization Pipeline](#-ble-protocol--synchronization-pipeline)
6. [State Machines & System Workflows](#-state-machines--system-workflows)
7. [Android Application Architecture](#-android-application-architecture)
8. [Video Rendering & Hardware Export Engine](#-video-rendering--hardware-export-engine)
9. [Edge Angle Classification & Biomechanics](#-edge-angle-classification--biomechanics)
10. [Setup, Flashing & Installation](#-setup-flashing--installation)

---

## 🔭 System Overview & Architecture

In figure skating, blade edge quality determines turn execution (brackets, counters, rockers, loops), jump takeoff legality (e.g. true outside edge on a Lutz vs inside edge "flutz"), and spin velocity. Human coaches assess edge depth by eye, which is constrained by optical angle and rapid rotational velocity.

`edge-it` solves this by mounting an ultra-low-power 6-DoF IMU directly onto the skate stanchion, logging blade tilt at 100 Hz to onboard QSPI flash, synchronizing with high-speed video over Bluetooth Low Energy (BLE), and reviewing the playback with a synchronized dynamic HUD.

```
+-------------------------------------------------------------+
|                Seeed Studio XIAO nRF52840 Sense             |
|                                                             |
|  [ LSM6DS3 IMU ] --(100Hz I2C)--> [ Madgwick Filter ]      |
|                                            |                |
|                                     (Roll Angle φ)          |
|                                            v                |
|  [ 2MB QSPI Flash ] <--(Page Flush)-- [ RAM Page Buffer ]   |
|         |                                                   |
|         +--(High-Speed BLE UART)-----------------+          |
+--------------------------------------------------|----------+
                                                   |
                                            (BLE Protocol)
                                                   |
                                                   v
+-------------------------------------------------------------+
|                      Android Central App                    |
|                                                             |
|  [ BLE Manager ] ------------> [ Telemetry Parser ]         |
|         |                                |                  |
|   (Sync Offset Δ)                        v                  |
|         |                     [ Session Data Model ]        |
|         v                                |                  |
|  [ CameraX 60fps ]                       v                  |
|         |                     [ Frame HUD Overlay ]         |
|         v                                |                  |
|  [ ExoPlayer Playback ] <----------------+                  |
|         |                                                   |
|         +---> [ Media3 Transformer Export (30/60 FPS) ]     |
+-------------------------------------------------------------+
```

---

## ⚡ Hardware Platform & Specifications

| Component | Specification | Description / Role |
| :--- | :--- | :--- |
| **Microcontroller** | Nordic nRF52840 | 32-bit ARM Cortex-M4F @ 64 MHz, 1MB Flash, 256KB RAM |
| **Wireless Core** | 2.4 GHz Transceiver | Bluetooth 5.0 LE, Nordic UART Service (NUS) |
| **IMU Sensor** | ST LSM6DS3TR-C | 3-axis accelerometer ($\pm 4g$), 3-axis gyroscope ($\pm 2000^\circ/\text{s}$) |
| **Non-Volatile Storage** | Puya P25Q16H | 2MB NOR Flash via 4-line Quad-SPI (QSPI) |
| **File System** | FatFS / SdFat | Formatted binary partition (`telemetry.bin`) |
| **Sampling Rate** | 100 Hz ($10.0\text{ ms}$) | High-precision non-blocking polling timer loop |
| **Form Factor** | XIAO Micro ($21 \times 17.5\text{ mm}$) | Ultra-compact, mounted on skate heel or stanchion |
| **Power Consumption** | Active: $\sim 6\text{ mA}$; Standby: $\sim 2\,\mu\text{A}$ | Nordic System OFF deep sleep with button wakeup |

---

## 📐 Sensor Fusion & Biomechanical Mathematics

### 1. Coordinate Frame Mapping
The sensor is installed upright along the longitudinal axis of the skate blade:
- **X-axis**: Perpendicular to blade (Lateral roll axis - Figure Skating Roll Angle $\phi$).
- **Y-axis**: Along the blade length (Longitudinal pitch axis $\theta$).
- **Z-axis**: Normal to the ice plate (Vertical yaw axis $\psi$).

$$\phi = \text{Roll (Blade Lean)}, \quad \theta = \text{Pitch (Rocking)}, \quad \psi = \text{Yaw (Rotational Heading)}$$

### 2. Static Gyroscope Calibration
Before skating, a 200-sample static averaging zero-calibration eliminates gyro drift bias:

$$\bar{\omega}_{\text{bias}, i} = \frac{1}{200} \sum_{k=1}^{200} \omega_{i, k}, \quad i \in \{x, y, z\}$$

Corrected angular velocity fed to the fusion algorithm:

$$\omega_{\text{corrected}, i}(t) = \omega_{\text{raw}, i}(t) - \bar{\omega}_{\text{bias}, i}$$

### 3. 6-DoF Madgwick Fusion Filter
The orientation quaternion $\mathbf{q} = [q_1, q_2, q_3, q_4]^T$ is updated iteratively at $100\text{ Hz}$ ($\Delta t = 0.01\text{ s}$):

$$\mathbf{q}_{t} = \mathbf{q}_{t-1} + \left( \frac{1}{2} \mathbf{q}_{t-1} \otimes \boldsymbol{\omega}_t - \beta \frac{\nabla f(\mathbf{q}_{t-1}, \mathbf{a}_t)}{\|\nabla f(\mathbf{q}_{t-1}, \mathbf{a}_t)\|} \right) \Delta t$$

Where:
- $\boldsymbol{\omega}_t = [0, \omega_x, \omega_y, \omega_z]$ is the angular velocity quaternion.
- $\nabla f(\mathbf{q}, \mathbf{a})$ is the objective gradient computed from normalized gravity $\mathbf{a} = [0, a_x, a_y, a_z]$.
- $\beta = 0.12$ is the convergence divergence rate tuned specifically to figure skating vibrations.

### 4. Euler Roll Angle Extraction
The blade roll angle $\phi$ in degrees is derived directly from the normalized quaternion:

$$\phi = \arctan_2\left( 2(q_1 q_2 + q_3 q_4), \; 1 - 2(q_2^2 + q_3^2) \right) \times \frac{180}{\pi}$$

---

## 💾 Binary Storage & Flash Architecture

Writing individual samples directly to NOR flash causes write-amplification and variable millisecond latency spikes that disrupt 100 Hz deterministic sampling. `edge-it` employs a strict **zero-copy 256-byte page cache**.

### 1. Packed 8-Byte Struct
Each measurement is packed with `#pragma pack(push, 1)` into exactly 8 bytes:

```cpp
#pragma pack(push, 1)
struct TelemetryRecord {
  uint32_t timestamp_ms; // 4 bytes: board millis()
  float angle;           // 4 bytes: Roll angle in degrees (IEEE 754)
};
#pragma pack(pop)
static_assert(sizeof(TelemetryRecord) == 8, "Struct must be exactly 8 bytes");
```

### 2. Page Buffer Flushing
- $32\text{ records} \times 8\text{ bytes} = 256\text{ bytes}$ (exact physical page size of the Puya P25Q16H flash).
- RAM accumulates 32 records; every $320\text{ ms}$, a single atomic block write transfers the entire page to QSPI Flash in $< 1.2\text{ ms}$.
- On receiving `STOP`, any remaining fractional records are flushed before the file is safely closed.

---

## 📶 BLE Protocol & Synchronization Pipeline

Communication operates over the **Nordic UART Service (NUS)**:
- **Service UUID**: `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`
- **RX Characteristic (Write without response)**: `6E400002-B5A3-F393-E0A9-E50E24DCCA9E`
- **TX Characteristic (Notify)**: `6E400003-B5A3-F393-E0A9-E50E24DCCA9E`

### Command Reference Table

| Command | Direction | Payload Example | Purpose |
| :--- | :--- | :--- | :--- |
| `PING` | Central $\rightarrow$ Skate | `"PING\n"` | Request clock synchronization |
| `PONG` | Skate $\rightarrow$ Central | `"PONG:1587122\n"` | Returns current board `millis()` |
| `START` | Central $\rightarrow$ Skate | `"START\n"` | Begins 100 Hz flash recording |
| `ACK_START` | Skate $\rightarrow$ Central | `"ACK_START 1587200\n"` | Confirms start with skate timestamp for instant RTT sync |
| `STOP` | Central $\rightarrow$ Skate | `"STOP\n"` | Flushes RAM and closes file |
| `ACK_STOP` | Skate $\rightarrow$ Central | `"ACK_STOP 1206\n"` | Confirms stop with total record count |
| `DUMP` | Central $\rightarrow$ Skate | `"DUMP\n"` | Initiates binary telemetry stream |
| `ACK_DUMP` | Skate $\rightarrow$ Central | `"ACK_DUMP 9648\n"` | Header declaring total binary bytes |
| `DUMP_DONE` | Skate $\rightarrow$ Central | `"\nDUMP_DONE\n"` | Signals end of binary transmission |
| `CALIBRATE` | Central $\rightarrow$ Skate | `"CALIBRATE\n"` | Runs 200-sample static gyro calibration on ice |
| `ACK_CALIBRATE`| Skate $\rightarrow$ Central | `"ACK_CALIBRATE\n"` | Confirms calibration complete & filter re-initialized |
| `STANDBY` | Central $\rightarrow$ Skate | `"STANDBY\n"` | Shuts down IMU/LEDs and enters System OFF (~2µA) |
| `DISCONNECT` | Central $\rightarrow$ Skate | `"DISCONNECT\n"` | Explicit peripheral disconnect |

### Synchronization Timing Diagram

```
Phone Central                                    Skate Peripheral (XIAO)
      |                                                    |
      |--- [BLE TX] START (T_phone_sent) ----------------->|
      |                                                    | (Initialize flash file)
      |                                                    | (T_skate_start = millis())
      |<-- [BLE RX] ACK_START <T_skate_start> -------------|
      | (T_phone_ack)                                      | (100 Hz logging active)
      |                                                    |
[Calculate RTT & Clock Offset]                             |
  RTT = T_phone_ack - T_phone_sent                         |
  T_phone_midpoint = T_phone_sent + (RTT / 2)              |
  Δ_clock_offset = T_phone_midpoint - T_skate_start        |
      |                                                    |
[Launch CameraX Video Recording]                           |
  T_video_start_epoch = System.currentTimeMillis()         |
      |                                                    |
```

### Telemetry Mapping to Video Timeline
For any record with skate timestamp $t_{\text{skate}}$:

$$t_{\text{phone\_epoch}} = t_{\text{skate}} + \Delta_{\text{clock\_offset}}$$

$$t_{\text{video\_ms}} = (t_{\text{phone\_epoch}} - T_{\text{video\_start\_epoch}}) + t_{\text{manual\_offset\_ms}}$$

---

## 🔄 State Machines & System Workflows

### 1. Skate Firmware State Machine

```mermaid
stateDiagram-v2
    [*] --> STANDBY : Battery Attached
    STANDBY --> ADVERTISING : Physical Reset Button Pressed
    
    state ADVERTISING {
        [*] --> FastBlinkLED
    }
    
    ADVERTISING --> CONNECTED : Central Connects via BLE
    
    state CONNECTED {
        [*] --> SolidLED
        SolidLED --> CALIBRATING : BLE RX "CALIBRATE"
        CALIBRATING --> SolidLED : 200 Samples Averaged
    }
    
    CONNECTED --> RECORDING : BLE RX "START"
    
    state RECORDING {
        [*] --> LED_OFF
        LED_OFF --> Sample100Hz : Timer 10ms
        Sample100Hz --> WriteRAM : 8-byte Struct
        WriteRAM --> FlushQSPI : Every 32 Records (256B)
        FlushQSPI --> LED_OFF
    }
    
    RECORDING --> AUTONOMOUS_ICE_LOGGING : BLE Disconnected (Out of Range)
    AUTONOMOUS_ICE_LOGGING --> RECORDING : BLE Reconnected (Central in Range)
    
    RECORDING --> FLUSHING : BLE RX "STOP"
    
    state FLUSHING {
        [*] --> FlushRemainingRAM
        FlushRemainingRAM --> CloseFile
        CloseFile --> SendAckStop
    }
    
    FLUSHING --> CONNECTED : Telemetry Ready on Flash
    
    CONNECTED --> DUMPING : BLE RX "DUMP"
    
    state DUMPING {
        [*] --> SendHeader
        SendHeader --> StreamChunks240B
        StreamChunks240B --> SendDumpDone
    }
    
    DUMPING --> CONNECTED : Stream Finished
    CONNECTED --> STANDBY : BLE RX "STANDBY" (sd_power_system_off)
```

### 2. Android App Central State Machine

```mermaid
stateDiagram-v2
    [*] --> Disconnected
    
    Disconnected --> Scanning : Tap "Connect"
    Scanning --> Connecting : Found "edge-it"
    Connecting --> Connected : GATT & Services Discovered
    
    state Connected {
        [*] --> AutoSyncClock
        AutoSyncClock --> Ready : PONG Received (RTT Measured)
    }
    
    Ready --> WaitingAckStart : Tap "REC" (Send START)
    WaitingAckStart --> Recording : ACK_START Received (Sync Updated)
    
    state Recording {
        [*] --> Camera60fpsActive
        Camera60fpsActive --> OutOfRangeAlert : Skate Disconnected on Ice
        OutOfRangeAlert --> Camera60fpsActive : Auto-Reconnected on Approach
    }
    
    Recording --> Stopping : Tap "STOP REC" (Send STOP)
    Stopping --> SessionReady : ACK_STOP Received & Video Saved
    
    state SessionReady {
        [*] --> HubCardDisplayed
        HubCardDisplayed --> WaitingHeader : Tap "Download Skate Telemetry"
        WaitingHeader --> Downloading : ACK_DUMP Received
        Downloading --> DumpCompleted : DUMP_DONE Received
    }
    
    DumpCompleted --> ReviewPlayer : Open Video Player
    
    state ReviewPlayer {
        [*] --> SynchronizedExoPlayer
        SynchronizedExoPlayer --> SettingsModal : Tap Settings Icon
        SettingsModal --> SynchronizedExoPlayer : Adjust Tare / Offset / Foot
        SynchronizedExoPlayer --> ExportDialog : Tap "Export"
    }
    
    ReviewPlayer --> Connected : Tap Back
```

---

## 📱 Android Application Architecture

The application is structured using **Modern Android Jetpack Compose** without legacy XML layouts, adhering to reactive unidirectional data flow.

```
com.example.edgeit
├── MainActivity.kt          # Edge-to-edge container & permission handler
├── ble
│   ├── BleManager.kt        # Nordic UART GATT client, state machine & stream parser
│   └── BleConnectionState.kt# Sealed state interface
├── camera
│   └── CameraManager.kt     # CameraX 60 fps capture engine with VideoCapture
├── model
│   ├── TelemetryRecord.kt   # 8-byte packed sample data model
│   ├── SessionTelemetry.kt  # Binary search lookup & edge classification
│   └── TelemetryParser.kt   # Robust binary parser with ASCII header defense
├── export
│   └── ExportManager.kt     # Media3 Transformer hardware encoder & CSV generator
└── ui
    ├── MainScreen.kt        # Viewfinder, overflow menu, Gallery/REC/STOP controls, download hub
    ├── GalleryScreen.kt     # Fullscreen session history, sync badge status, and deletion
    └── PlayerScreen.kt      # ExoPlayer, SkateBladeGauge canvas, settings dialog (+290ms default)
```

### Key UI Features
- **Session Gallery (`🖼️`)**: Located directly to the left of the `REC` button. Opens a dedicated fullscreen gallery listing all past skate videos with date, duration, file size, and synchronization badges (`🟢 Telemetry Synced` vs dimmed `⚪ No Telemetry Data`), with instant playback and session deletion.
- **Seamless Screen Rotation**: Configured with `configChanges` to adapt fluidly between portrait and landscape without restarting the Activity, freezing CameraX, or dropping the BLE telemetry connection.
- **+290ms Default Sync**: Preloads `+290ms` sync offset on video playback to compensate for figure skating camera ISP buffer latency, with full manual override in Settings (`⚙️`).
- **Top Overflow Menu (`⋮`)**: Houses high-impact actions without cluttering the screen:
  - 🎯 **Calibrate Sensor (Zero Gyro)**: Instructs the skater to hold still, runs static gyro zeroing on ice.
  - 🌙 **Sleep Skate (Standby)**: Sends the board into Nordic System OFF deep sleep ($\sim 2\,\mu\text{A}$).
  - ↻ **Force Re-sync Clock**: Refreshes RTT and clock offset.
  - ⚠️ **Reset BLE Adapter**: Cleans and resets local BLE GATT state.
- **Dismissable Session Hub Card**: Displays record count after filming, features an `[✕]` dismiss button, and automatically resets on starting a new take.
- **Reviewer Settings Dialog (`⚙️`)**:
  - Foot selection: `Right Skate ⛸️` / `Left Skate ⛸️`.
  - Tare 0° Calibration: Sets current video angle to zero with 1 tap.
  - Manual Sync Offset: Stepper buttons (`[-50ms]`, `[-10ms]`, `[+10ms]`, `[+50ms]`, `[0ms]`) plus a direct keyboard text field.

---

## 🎬 Video Rendering & Hardware Export Engine

### 1. Frame-by-Frame HUD Overlay
In `PlayerScreen.kt`, the custom `SkateBladeGauge` is an interactive Compose `Canvas`:
- Draws the horizontal ice baseline.
- Rotates the blade cross-section strictly around its **contact point on the ice**:
  $$\text{Pivot} = (X_{\text{center}}, Y_{\text{ice}})$$
- Renders the vertical blade stanchion, concave hollow, and sole mounting plate.
- Updates color dynamically: **Green** (Inside), **Orange** (Outside), **White** (Flat).

### 2. Media3 Transformer Hardware Video Export
Earlier methods using `MediaMetadataRetriever.OPTION_CLOSEST_SYNC` repeated identical keyframes 30–60 times, causing 1 fps stutter. `edge-it` employs the Google **Media3 Transformer** hardware pipeline:

1. **Hardware Decoder**: Reads the original 60 fps MP4 and hardware-decodes every frame sequentially.
2. **`BitmapOverlay` Shader Effect**:
   - For every presentation timestamp $t_{\text{us}}$, Media3 calls `overlay.getBitmap(presentationTimeUs)`.
   - `ExportManager` queries the synchronized telemetry at $(t_{\text{us}} / 1000 + t_{\text{manual\_offset}})$ and renders the gauge, angle, and badge to a shared transparent bitmap.
3. **OpenGL ES Composition**: Media3 composites the HUD overlay over the video frame on the GPU.
4. **Hardware Encoder**: Encodes the combined video to H.264/AVC with audio preserved.
5. **Framerate Customization**: User can export in **⚡ 30 FPS (Fast)** or **⛸️ 60 FPS (Ultra-Smooth)**.

---

## ⛸️ Edge Angle Classification & Biomechanics

```
                OUTSIDE EDGE               FLAT              INSIDE EDGE
             (Lean toward pinky toe)     (Neutral)       (Lean toward big toe)
             
                     \                      |                      /
                      \                     |                     /
                       \                    |                    /
           =============o=============  ====o====  =============o=============
                             ICE SURFACE
```

The system classifies edges according to skate foot orientation with a configurable neutral flat deadband ($\pm 3.0^\circ$):

$$\phi_{\text{net}} = \phi_{\text{raw}} - \phi_{\text{tare}}$$

### Right Skate Logic
- $\phi_{\text{net}} > +3.0^\circ \implies$ **INSIDE EDGE** (Lean toward left/inside)
- $\phi_{\text{net}} < -3.0^\circ \implies$ **OUTSIDE EDGE** (Lean toward right/outside)
- $-3.0^\circ \le \phi_{\text{net}} \le +3.0^\circ \implies$ **FLAT**

### Left Skate Logic
- $\phi_{\text{net}} > +3.0^\circ \implies$ **OUTSIDE EDGE** (Lean toward left/outside)
- $\phi_{\text{net}} < -3.0^\circ \implies$ **INSIDE EDGE** (Lean toward right/inside)
- $-3.0^\circ \le \phi_{\text{net}} \le +3.0^\circ \implies$ **FLAT**

---

## 🛠️ Setup, Flashing & Installation

### 1. Hardware Firmware (Seeed Studio XIAO nRF52840 Sense)
1. Install the **Arduino IDE 2.x**.
2. Add the Seeed nRF52 Board Package:
   - URL: `https://files.seeedstudio.com/arduino/package_seeeduino_boards_index.json`
   - Install **Seeed nRF52 Boards** via Boards Manager.
3. Install Required Arduino Libraries:
   - `Adafruit BluefruitLE nRF52`
   - `Adafruit SPIFlash`
   - `SdFat - Adafruit Fork`
   - `Seeed Arduino LSM6DS3`
4. Connect the XIAO board via USB-C.
5. Select Board: `Seeed XIAO nRF52840 Sense`, select COM port.
6. Open [`edge_firmware/edge_firmware.ino`](file:///c:/Users/maxbu/Desktop/pattinaggio/edge3/edge_firmware/edge_firmware.ino).
7. **Ensure the Arduino Serial Monitor is closed** and click **Upload**.

### 2. Android Central Application
1. Connect your Android device via USB-C and enable **USB Debugging** in Developer Options.
2. Build and install using the included Gradle wrapper:
```powershell
cd android_app
.\gradlew.bat assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r -d "app\build\outputs\apk\debug\app-debug.apk"
```
3. Launch the app (`com.example.edgeit`). Grant Camera, Microphone, and Bluetooth permissions.

---

## 📋 Typical On-Ice Workflow

1. **Power On**: Press the tiny physical reset button on the XIAO stanchion. The blue LED blinks at 2 Hz (Advertising).
2. **Connect**: Open the Android app and tap **Connect**. The LED turns solid blue; the app displays `🟢 Synced (30ms)`.
3. **Calibrate**: Tap the `⋮` menu $\rightarrow$ **🎯 Calibrate Sensor**. Keep the skate stationary on the ice for 2 seconds. The zero-offset is locked in.
4. **Film & Record**: Tap **REC**. The phone sends `START`, captures fresh RTT, and begins 60 fps recording while the skate logs at 100 Hz.
   - *If the skater skates away:* The skate logs autonomously to QSPI flash.
   - *When the skater returns:* BLE auto-reconnects seamlessly.
5. **Stop**: Tap **STOP REC**. The skate safely closes the flash file and reports record count (e.g. `1206 records`).
6. **Download Telemetry**: Tap **Download Skate Telemetry**. Binary data streams over BLE at $\sim 6\text{ KB/s}$.
7. **Review & Fine-Tune**: Tap **Open Telemetry Video Player**.
   - Tap **`⚙️`** to tweak **Manual Sync Offset** (e.g. `+20ms`) so blade touchdown matches frame impact.
   - Tap **Tare Here** if reviewing a static glide.
8. **Export & Share**: Tap **Export 📤**, choose **60 FPS Video** or **CSV**, and share directly via WhatsApp, Drive, or Gmail.
9. **Sleep**: When finished, tap `⋮` $\rightarrow$ **🌙 Sleep Skate**. The board powers down into $2\,\mu\text{A}$ sleep until the next session.

---

## 📜 License
Developed for Figure Skating Telemetry Research & Performance Analysis. All rights reserved.

