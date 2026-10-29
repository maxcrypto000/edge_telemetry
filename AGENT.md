# AGENT.md - "edge-it" Development Guide

## Project Overview
"edge-it" is a high-performance telemetry system for figure skating. It synchronizes a smartphone's video recording (60 fps) with a hardware IMU (100 Hz) attached to the skate blade to measure and overlay the real-time edge angle on the video playback.

## Hardware & Storage
- **Board:** XIAO nRF52840 Sense (with IMU LSM6DS3).
- **Storage:** MUST use the onboard 2MB QSPI Flash (via Adafruit_SPIFlash + FatFS or LittleFS). Do NOT use InternalFS.
- **Data Format:** Binary append, 8-byte struct (`uint32_t local_timestamp_ms`, `float angle`).
- **Capacity:** The 2MB QSPI allows for ~40 minutes of continuous recording at 100Hz.

## Telemetry & Sensor Fusion
- Apply Madgwick or Mahony filter to the IMU data to compensate for centrifugal forces and calculate the true roll/edge angle.
- Sampling rate: strictly 100 Hz (every 10ms).

## Sync & Bluetooth Protocol (Ping-Pong & Event-Driven)
- **Connection & Offset (Ping-Pong):** Upon BLE connection, the App sends a `PING` command. XIAO replies with its current `millis()`. App calculates `Round Trip Time (RTT) / 2` to establish the temporal Offset between the phone's clock and the XIAO's hardware clock.
- **Recording (Event-Driven):** 
  1. User presses "REC" on the Android App.
  2. App sends a `START` command via BLE (video does NOT start yet).
  3. XIAO begins logging to QSPI Flash and immediately replies with `ACK_START`.
  4. App receives `ACK_START` and instantly triggers the 60fps video recording.
- **Stopping:** App sends `STOP`. XIAO stops logging and closes the file safely.
- **Data Dump:** App requests data via BLE. XIAO streams the binary file over BLE at maximum MTU/throughput.

---

## 🛑 GLOBAL RULE: TEST-DRIVEN MILESTONES
After completing each phase below, YOU MUST PAUSE. Do not proceed to the next phase. Provide the code and clear instructions for the user to perform a functional hardware/software test. Only proceed to the next phase when the user explicitly confirms the test has passed.

### Phase 1: Core Firmware (Sensors & Storage)
- Initialize IMU (100Hz), apply Madgwick/Mahony filter, initialize 2MB QSPI Flash.
- Implement a loop to format the Flash and write the 8-byte structs.
- **Functional Test 1:** Provide Arduino code to read the Flash via USB Serial Monitor to verify the binary data structure and angle accuracy while the user manually tilts the board.

### Phase 2: BLE Communications & Sync
- Implement BLE UART Server on XIAO.
- Implement `PING` (respond with millis), `START` (start logging + send `ACK_START`), and `STOP` (stop logging).
- **Functional Test 2:** Instruct the user to use a generic BLE scanner app (e.g., nRF Connect) to manually send `PING`, `START`, and `STOP` text commands and verify the XIAO's responses.

### Phase 3: Android App - Camera & BLE Control
- Create Android UI with a "Connect" and "REC" button.
- Implement Ping-Pong offset calculation upon connection.
- Implement Event-Driven camera start (strictly wait for `ACK_START` before launching the 60fps video).
- **Functional Test 3:** Connect the app to XIAO, press REC, and verify via logs that the video strictly starts upon receiving the XIAO's ACK.

### Phase 4: Data Dump & Video HUD
- Implement high-speed BLE dump on XIAO (using `availableForWrite()` to avoid buffer overflows/crashes).
- Android App receives the binary dump, applies the saved Offset to sync timestamps, and processes the data.
- Implement video playback with a synced overlay of the angle (matching the video frame to the nearest timestamp).
- **Functional Test 4:** Record a real test, download data via Bluetooth (should take ~3 seconds for a 2-minute clip), and watch the playback to verify telemetry synchronization.