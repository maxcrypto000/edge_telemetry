# ⛸️ edge-it: Figure Skating Blade Telemetry System

A high-performance sports analytics and telemetry platform designed to capture, synchronize, and visualize figure skating blade roll angles with millisecond precision. 

The system pairs a hardware sensor node attached directly to the skate blade (**Seeed Studio XIAO nRF52840 Sense**) with an Android application (**CameraX + Media3 ExoPlayer + Media3 Transformer**), fusing 60 fps high-speed smartphone video with 100 Hz 6-DoF inertial telemetry.

---

## 📑 Table of Contents
1. [System Overview & Architecture](#-system-overview--architecture)
2. [Hardware Platform & Specifications](#-hardware-platform--specifications)
3. [Skate Battery Monitoring Architecture](#-skate-battery-monitoring-architecture)
4. [Sensor Fusion & Biomechanical Mathematics](#-sensor-fusion--biomechanical-mathematics)
5. [Binary Storage & Flash Architecture](#-binary-storage--flash-architecture)
6. [BLE Protocol & Synchronization Pipeline](#-ble-protocol--synchronization-pipeline)
7. [State Machines & System Workflows](#-state-machines--system-workflows)
8. [Android Application Architecture](#-android-application-architecture)
9. [Video Rendering & Hardware Export Engine](#-video-rendering--hardware-export-engine)
10. [Edge Angle Classification & Biomechanics](#-edge-angle-classification--biomechanics)
11. [Setup, Flashing & Installation](#-setup-flashing--installation)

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
| **Battery Sensing** | Active-Low Switched Divider | $1\,\text{M}\Omega / 510\,\text{k}\Omega$ network, 12-bit SAR ADC, zero standby leakage |

---

## 🔋 Skate Battery Monitoring Architecture

Monitoring the state-of-charge of a skate-mounted node without introducing parasitic drain or polluting the high-speed camera viewfinder is critical for reliable on-ice training sessions.

### 1. Hardware Sensing Circuit & Zero Standby Drain
The Seeed Studio XIAO nRF52840 Sense includes an integrated battery voltage divider connected to pin `PIN_VBAT` (`P0.31` / `AIN7`) and controlled by `VBAT_ENABLE` (`P0.14`).

- **High-Side Resistor ($R_1$)**: $1000\,\text{k}\Omega$ ($1\,\text{M}\Omega$) connected between battery positive ($V_{\text{bat}}$) and `PIN_VBAT`.
- **Low-Side Resistor ($R_2$)**: $510\,\text{k}\Omega$ connected between `PIN_VBAT` and ground through an N-channel FET switch.
- **Parasitic Drain Protection**: In typical resistor divider circuits, a continuous current of $\frac{4.2\,\text{V}}{1.51\,\text{M}\Omega} \approx 2.8\,\mu\text{A}$ permanently drains small 30–100 mAh LiPo cells even when the board is powered down. To achieve true ultra-low power standby:
  - During reading: The firmware pulls `VBAT_ENABLE` **LOW** (output mode) to switch on the ground path.
  - After reading & in System OFF deep sleep: `VBAT_ENABLE` is configured as **High-Z `INPUT`**, completely disconnecting the divider from ground and eliminating quiescent leakage current.

### 2. ADC Calibration & LiPo State-of-Charge Mathematics
The nRF52840 Successive Approximation Register (SAR) ADC is configured for:
- Resolution: $12\text{-bit}$ ($2^{12} = 4096\text{ quantization levels}$, values $0\text{--}4095$).
- Internal Reference: $0.6\,\text{V}$ with an input gain of $1/6$, yielding a full-scale range of $0.6\,\text{V} \times 6 = 3.6\,\text{V}$.

The voltage at the analog pin $V_{\text{pin}}$ is:
$$V_{\text{pin}} = \frac{\text{ADC}_{\text{raw}} \times 3.6\,\text{V}}{4096}$$

Applying the hardware voltage divider inverse transfer function:
$$V_{\text{bat}} = V_{\text{pin}} \times \left( \frac{R_1 + R_2}{R_2} \right) = V_{\text{pin}} \times \left( \frac{1000\,\text{k}\Omega + 510\,\text{k}\Omega}{510\,\text{k}\Omega} \right) \approx V_{\text{pin}} \times 2.960784$$

Combining both terms into a single multiplier:
$$V_{\text{bat}} = \text{ADC}_{\text{raw}} \times \left( \frac{3.6 \times 1510}{4096 \times 510} \right) \approx \text{ADC}_{\text{raw}} \times 0.00260274\,\text{V}$$

#### Noise Mitigation & Settling Time
Because the divider source impedance is high ($\sim 337\,\text{k}\Omega$), the internal sample-and-hold capacitor requires settling time:
1. `pinMode(VBAT_ENABLE, OUTPUT); digitalWrite(VBAT_ENABLE, LOW);`
2. `delayMicroseconds(100);` (allows RC network stabilization).
3. The first dummy SAR conversion is discarded.
4. An 8-sample oversampling burst is averaged: $\text{ADC}_{\text{raw}} = \frac{1}{8} \sum_{i=1}^8 \text{sample}_i$.

#### State-of-Charge (SoC) Percentage
Single-cell Lithium-Polymer (LiPo) voltage maps from nominal full charge ($4.18\,\text{V}$) to safe cutoff ($3.30\,\text{V}$):
$$\text{Percentage} = \text{clamp}\left( \frac{V_{\text{bat}} - 3.30\,\text{V}}{4.18\,\text{V} - 3.30\,\text{V}} \times 100, \; 0, \; 100 \right)$$

### 3. Dual-Protocol Delivery & Non-Blocking Updates
Battery telemetry is distributed over two complementary Bluetooth channels:
1. **Standard BLE Battery Service (`0x180F` / `BLEBas`)**: Maintains OS-level compatibility via `blebas.write(pct)` and GATT notifications.
2. **Nordic UART Service Stream (`BATT:<pct>:<volts>\n`)**: Transmits both percentage and millivolt-precision floating point voltage (e.g. `BATT:85:4.02\n`).

- **Push Timing**: The skate peripheral pushes a battery packet every **60 seconds** while connected, and immediately upon initial BLE handshake. Central querying is also supported via `"BATT\n"`.
- **Zero Polling Overhead**: The Android app does not poll or wake up the CPU; it passively receives the packet into a Kotlin Coroutines `StateFlow<Int?>` and `StateFlow<Float?>`.

### 4. UI Visualization & Clean Viewfinder Philosophy
To prevent visual distraction during camera filming:
- **`⋮` Overflow Menu**: Battery status is visible at the very top of the overflow menu with real-time color coding:
  - 🟢 **Green ($\ge 50\%$)**: Healthy battery.
  - 🟡 **Amber ($20\%\text{--}49\%$)**: Moderate battery.
  - 🔴 **Red ($< 20\%$)**: Depleted battery.
  - Displays percentage and terminal voltage (e.g. `🔋 Skate Battery: 85% (4.02 V LiPo)`). Tapping it sends an immediate query for a fresh reading.
- **Subtle Low Battery Warning Banner**: If the skate drops below **$15\%$**, a persistent red banner appears at the top of the viewfinder:
  `🪫 Skate Battery Low (X%) — Recharge Soon`

### 5. Automated Low Voltage Cutoff (LVC) Safeguard
Discharging miniature Lithium-Polymer pouch cells below $3.0\,\text{V}$ causes permanent chemical degradation (copper dendrite formation, swelling, and capacity collapse). A board drawing $6\text{--}8\,\text{mA}$ will drain an exhausted cell to $0\,\text{V}$ in a matter of hours.

To protect battery longevity without accidental disruptions during intense skating:
- **Threshold**: Activates when state of charge reaches $\le 10\%$ ($V_{\text{bat}} \le 3.38\,\text{V}$).
- **10-Second Impact Debounce**: Requires **5 consecutive readings over $\sim 10$ seconds** (sampled every 2 seconds once sub-$10\%$ is detected). Single-sample voltage dips from hard jump landings or blade toe-pick strikes will not trigger a shutdown.
- **USB Power Bypass**: The safeguard is bypassed if USB power is detected via Nordic hardware register (`NRF_POWER->USBREGSTATUS` / VBUS), allowing charging and bench testing.
- **Graceful Shutdown Sequence**:
  1. *Telemetry Integrity*: If actively recording on ice, flushes the RAM page buffer and safely closes `telemetry.bin` to ensure zero data loss.
  2. *Phone Notification*: Sends `BATT:SHUTDOWN\n` over BLE so the Android app presents an emergency dialogue and finalizes camera capture.
  3. *Zero-Leakage Sleep*: Disconnects IMU power, sets `pinMode(VBAT_ENABLE, INPUT)` (High-Z), and calls `sd_power_system_off()`, reducing consumption to $\sim 2\,\mu\text{A}$.
  4. *Wakeup*: The board safely sleeps until connected to USB-C charging or until the user presses the physical RESET button after recharging.

### 6. Power Consumption & Battery Longevity Estimates

| Operating Mode | Subsystems Active | Average Current Draw |
| :--- | :--- | :--- |
| **Active 100 Hz Recording** *(On Ice)* | • nRF52 CPU @ 64 MHz running Madgwick fusion<br>• LSM6DS3 IMU @ 104 Hz ($\sim 1.25\,\text{mA}$)<br>• QSPI Flash page writes every 320ms ($\sim 0.06\,\text{mA}$ avg)<br>• BLE background connected / advertising<br>• **Status LED is turned OFF** to conserve energy | **$\sim 6.0\text{ to }6.8\,\text{mA}$**<br>*(Average: **$6.5\,\text{mA}$**)* |
| **Connected Idle** *(Between takes)* | • nRF52 CPU waiting in loop<br>• IMU active<br>• Solid Blue status LED ($\sim 2.5\,\text{mA}$)<br>• BLE connection maintenance | **$\sim 7.5\text{ to }8.2\,\text{mA}$** |
| **BLE Telemetry Dump** *(Downloading)* | • High-throughput BLE UART bursts (240B MTU)<br>• Flash sequential reads | **$\sim 9.5\,\text{mA}$**<br>*(Lasts only 1–3s per take; $< 0.01\,\text{mAh}$ total)* |
| **Standby / Deep Sleep** *(Skate Bag)* | • Nordic System OFF (`sd_power_system_off`)<br>• IMU power rail completely cut via P1.08 ($0\,\mu\text{A}$)<br>• Battery divider set to High-Z ($0\,\mu\text{A}$ leakage)<br>• LEDs OFF | **$\sim 2.0\text{ to }3.0\,\mu\text{A}$**<br>*(**$0.0025\,\text{mA}$**)* |

#### Battery Run-Time by Cell Size (3.7V LiPo)

| Battery Capacity | Physical Size (Approx.) | Active Continuous Skating | Standby Storage (Deep Sleep) |
| :--- | :--- | :--- | :--- |
| **50 mAh** | $\sim 12 \times 15 \times 4\,\text{mm}$ (Ultra-compact) | **$\approx 6.5\text{ hours}$** | **$\approx 2.3\text{ years}$** |
| **100 mAh** | $\sim 15 \times 20 \times 4\,\text{mm}$ (Standard) | **$\approx 13\text{ hours}$** | **$\approx 4.5\text{ years}$** |
| **200 mAh** | $\sim 20 \times 30 \times 4\,\text{mm}$ (High capacity) | **$\approx 26\text{ hours}$** | **$> 8\text{ years}$** |

> *Estimates assume $85\%$ usable capacity accounting for the 10% Low Voltage Cutoff (LVC) safety buffer. Even accounting for a $15\%\text{--}20\%$ capacity penalty in cold ice rinks ($-3^\circ\text{C}$ to $+4^\circ\text{C}$), a tiny 50 mAh cell comfortably provides $> 5$ hours of active ice training.*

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

### 3. Flash Memory Capacity & Recording Duration
The Puya P25Q16H provides $2\text{ MB}$ ($2,097,152\text{ bytes}$) of non-volatile storage. After FatFS filesystem formatting overhead (partition tables, root directories, allocation tables), the effective data area for `telemetry.bin` is approximately **$1.95\text{ MB} \approx 2,000,000\text{ bytes}$**.

#### Data Generation Rate
$$100\text{ samples/sec} \times 8\text{ bytes/sample} = \mathbf{800\text{ bytes / second}} = \mathbf{48\text{ KB / minute}}$$

#### Continuous Uninterrupted Recording Duration
$$\frac{2,000,000\text{ bytes}}{800\text{ bytes/second}} \approx 2,500\text{ seconds} \approx \mathbf{41.6\text{ minutes}} \quad (\sim 250,000\text{ raw records})$$

#### Real-World Skating Take Sizing & BLE Transfer Speed

| Training Element | Duration | Raw Records | Telemetry Size (`telemetry.bin`) | BLE Transfer Time |
| :--- | :--- | :--- | :--- | :--- |
| **Jump Attempt** *(e.g. Axel, Lutz)* | **15 – 30 s** | $1,500\text{ -- }3,000$ | **$12\text{ -- }24\text{ KB}$** | $< 0.5\text{ second}$ |
| **Spin or Step Sequence** | **1.0 min** | $6,000$ | **$48\text{ KB}$** | $\sim 1.0\text{ second}$ |
| **Short Program Run-Through** | **2.5 min** | $15,000$ | **$120\text{ KB}$** | $\sim 2.0\text{ seconds}$ |
| **Full Free Skate Program** | **4.0 min** | $24,000$ | **$192\text{ KB}$** | $\sim 3.0\text{ seconds}$ |

> *Every time the skater starts a new take (`REC`), the firmware automatically clears the flash and starts a fresh `telemetry.bin`, resetting the full 41-minute capacity for each clip.*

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
| `BATT` | Central $\rightarrow$ Skate | `"BATT\n"` | Query current battery voltage and SoC percentage |
| `BATT:<p>:<v>`| Skate $\rightarrow$ Central | `"BATT:85:4.02\n"` | Pushed every 60s or on query with SoC % and voltage |
| `BATT:SHUTDOWN`| Skate $\rightarrow$ Central | `"BATT:SHUTDOWN\n"` | Emergency LVC alert: Battery $\le 10\%$, entering deep sleep |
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

    RECORDING --> EMERGENCY_LVC : Batt <= 10% (5 consecutive hits / 10s)
    CONNECTED --> EMERGENCY_LVC : Batt <= 10% (5 consecutive hits / 10s)
    ADVERTISING --> EMERGENCY_LVC : Batt <= 10% (5 consecutive hits / 10s)
    
    state EMERGENCY_LVC {
        [*] --> FlushSaveRecording : Stop & save if logging
        FlushSaveRecording --> SendShutdownAlert : Send BATT:SHUTDOWN
        SendShutdownAlert --> CutPowerPeripherals : Power off IMU & LEDs
    }
    EMERGENCY_LVC --> STANDBY : sd_power_system_off (~2uA)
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
- **Top Overflow Menu (`⋮`)**: Houses device management actions and health telemetry without cluttering the viewfinder:
  - 🔋 **Skate Battery Status**: Positioned at the very top of the menu with color coding (Green $\ge 50\%$, Amber $20\text{--}49\%$, Red $< 20\%$). Displays percentage and LiPo voltage (e.g. `85% (4.02V)`). Refreshes automatically every 60s, or on-demand when tapped.
  - 🎯 **Calibrate Sensor (Zero Gyro)**: Instructs the skater to hold still, runs static gyro zeroing on ice.
  - 🌙 **Sleep Skate (Standby)**: Sends the board into Nordic System OFF deep sleep ($\sim 2\,\mu\text{A}$) with zero divider leakage.
  - ↻ **Force Re-sync Clock**: Refreshes RTT and clock offset.
  - ⚠️ **Reset BLE Adapter**: Cleans and resets local BLE GATT state.
- **Low Battery Viewfinder Warning**: If the skate battery drops below $15\%$, a subtle warning banner automatically appears at the top of the camera viewfinder (`🪫 Skate Battery Low (X%) — Recharge Soon`).
- **Dismissable Session Hub Card**: Displays record count after filming, features an `[✕]` dismiss button, and automatically resets on starting a new take.
- **Maximized Clean Viewfinder**: The camera recording screen is free of obstructing sync pills and labels, giving coaches and skaters an unhindered full-screen view of the ice during takes.
- **Reviewer Settings Dialog (`⚙️`)**:
  - Foot selection: `Right Skate ⛸️` / `Left Skate ⛸️`.
  - Edge Deadband Margin: Segmented chips (`±3°`, `±5°`, `±7°`, `±10°`) and fine-tune stepper (`[-1°]`, `[+1°]`) to define the neutral flat blade threshold.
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

The system classifies edges according to skate foot orientation with a user-configurable neutral flat deadband margin ($\pm \theta_{\text{margin}}$, selectable from $\pm 3^\circ$ to $\pm 10^\circ$ in settings):

$$\phi_{\text{net}} = \phi_{\text{raw}} - \phi_{\text{tare}}$$

### Right Skate Logic
- $\phi_{\text{net}} > +\theta_{\text{margin}} \implies$ **INSIDE EDGE** (Lean toward left/inside)
- $\phi_{\text{net}} < -\theta_{\text{margin}} \implies$ **OUTSIDE EDGE** (Lean toward right/outside)
- $-\theta_{\text{margin}} \le \phi_{\text{net}} \le +\theta_{\text{margin}} \implies$ **FLAT**

### Left Skate Logic
- $\phi_{\text{net}} > +\theta_{\text{margin}} \implies$ **OUTSIDE EDGE** (Lean toward left/outside)
- $\phi_{\text{net}} < -\theta_{\text{margin}} \implies$ **INSIDE EDGE** (Lean toward right/inside)
- $-\theta_{\text{margin}} \le \phi_{\text{net}} \le +\theta_{\text{margin}} \implies$ **FLAT**

### Flat Transition Duration ("Flat Time")
In figure skating, edge quality and technical scores (GOE) depend heavily on edge transitions (e.g. rockers, counters, brackets, three-turns, slalom). A prolonged or hesitant transition results in an undesirable flat glide where momentum, flow, and turn sharpness are lost.

`edge-it` automatically tracks and displays the transition duration in milliseconds:
- **Live Counter during Flat:** While rolling through the neutral flat zone ($|\phi_{\text{net}}| \le \theta_{\text{margin}}$), the display counts up in real time (`Flat: 40 ms` $\to$ `Flat: 80 ms` $\to$ `Flat: 140 ms`).
- **Latched Freeze on Edge:** As soon as an edge is engaged, the counter latches and displays the completed transition time (`Flat: 140 ms`) until the next flat transition occurs.
- **Noise Rejection Filter:** Configurable threshold (default `20 ms`, adjustable to `10 ms`, `20 ms`, `50 ms`, `100 ms`) rejects single-sample ice chatter and transient vibrations.
- **Bidirectional Video Scrubbing:** Frame-accurate lookup that immediately updates when scrubbing forwards or backwards.
- **Burned-In Video Export:** Fully integrated into the Media3 Transformer video exporter so coaches and athletes can share MP4 clips with the exact flat time visible on screen.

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

