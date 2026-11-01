/**
 * @file edge_firmware.ino
 * @brief "edge-it" Figure Skating Telemetry System - Phase 1 & 2: Sensors, Storage & BLE Sync
 * @target Seeed Studio XIAO nRF52840 Sense
 * 
 * Capabilities:
 * - Deterministic 100Hz (10ms) sampling loop
 * - LSM6DS3 6-DoF IMU read (accel + gyro) with hardware power management & gyro calibration
 * - 6-DoF Madgwick sensor fusion filter for real-time edge angle (Roll)
 * - 2MB Onboard QSPI NOR Flash storage via Adafruit_SPIFlash + FatFS (SdFat)
 * - 8-byte packed binary struct persistence with 256-byte (32-record) RAM page buffer
 * - BLE UART Server (Nordic UART Service) via Bluefruit library
 * - Event-Driven & Ping-Pong synchronization protocol:
 *     * PING  -> PONG:<millis>
 *     * START -> ACK_START (starts 100Hz logging to clean telemetry.bin)
 *     * STOP  -> ACK_STOP <record_count> (flushes RAM buffer & safely closes file)
 * - Status LED indicator (Blinks when advertising, solid ON when connected, OFF when logging)
 * - Interactive USB Serial CLI for debugging and data verification
 */

#include <Arduino.h>
#include <bluefruit.h>
#include <services/BLEBas.h>
#include <Wire.h>
#include <LSM6DS3.h>
#include <SPI.h>
#include "SdFat_Adafruit_Fork.h"
#include <Adafruit_SPIFlash.h>

// =============================================================================
// 1. DATA STRUCTURE DEFINITION (STRICT 8 BYTES)
// =============================================================================
#pragma pack(push, 1)
struct TelemetryRecord {
  uint32_t timestamp_ms; // 4 bytes: board millis()
  float angle;           // 4 bytes: Roll angle in degrees
};
#pragma pack(pop)

// Compile-time verification of struct size
static_assert(sizeof(TelemetryRecord) == 8, "CRITICAL ERROR: TelemetryRecord must be exactly 8 bytes!");

// RAM Page Buffer: 32 records * 8 bytes = 256 bytes (1 QSPI Flash page)
constexpr size_t BUFFER_RECORDS = 32;
constexpr size_t BUFFER_SIZE_BYTES = BUFFER_RECORDS * sizeof(TelemetryRecord);
TelemetryRecord ramBuffer[BUFFER_RECORDS];
size_t bufferIndex = 0;

// Telemetry file path on FatFS
const char* TELEMETRY_FILENAME = "telemetry.bin";
File32 logFile;

// =============================================================================
// 2. HARDWARE: QSPI FLASH & FATFS SETUP
// =============================================================================
Adafruit_FlashTransport_QSPI flashTransport;
Adafruit_SPIFlash flash(&flashTransport);
FatVolume fatfs;

// Explicit device definition for Puya P25Q16H (2MB QSPI Flash on XIAO nRF52840 Sense)
SPIFlash_Device_t const p25q16h = {
  .total_size = (1UL << 21), // 2 MiB = 2,097,152 bytes
  .start_up_time_us = 10000,
  .manufacturer_id = 0x85,
  .memory_type = 0x60,
  .capacity = 0x15,
  .max_clock_speed_mhz = 55,
  .quad_enable_bit_mask = 0x02,
  .has_sector_protection = 1,
  .supports_fast_read = 1,
  .supports_qspi = 1,
  .supports_qspi_writes = 1,
  .write_status_register_split = 1,
  .single_status_byte = 0,
  .is_fram = 0,
};

// =============================================================================
// 3. HARDWARE: LSM6DS3 IMU & SENSOR FUSION
// =============================================================================
LSM6DS3 imu(I2C_MODE, 0x6A);

// Gyro calibration offsets (dps)
float gyroBiasX = 0.0f;
float gyroBiasY = 0.0f;
float gyroBiasZ = 0.0f;
bool isCalibrated = false;

// Madgwick 6-DoF Filter Implementation
class MadgwickFilter {
public:
  float beta;          // Algorithm gain
  float q0, q1, q2, q3; // Quaternion orientation
  float invSampleFreq; // 1.0f / sampleFreq

  MadgwickFilter() : beta(0.12f), q0(1.0f), q1(0.0f), q2(0.0f), q3(0.0f), invSampleFreq(0.01f) {}

  void init(float sampleRateHz, float betaGain = 0.12f) {
    beta = betaGain;
    invSampleFreq = 1.0f / sampleRateHz;
    q0 = 1.0f; q1 = 0.0f; q2 = 0.0f; q3 = 0.0f;
  }

  // Fast inverse square root
  static float invSqrt(float x) {
    float halfx = 0.5f * x;
    float y = x;
    long i = *(long*)&y;
    i = 0x5f3759df - (i >> 1);
    y = *(float*)&i;
    y = y * (1.5f - (halfx * y * y));
    return y;
  }

  // 6-DoF Update (gyro in rad/s, accel in arbitrary consistent units)
  void update(float gx, float gy, float gz, float ax, float ay, float az) {
    float recipNorm;
    float s0, s1, s2, s3;
    float qDot1, qDot2, qDot3, qDot4;
    float _2q0, _2q1, _2q2, _2q3, _4q0, _4q1, _4q2, _8q1, _8q2, q0q0, q1q1, q2q2, q3q3;

    // Rate of change of quaternion from gyroscope
    qDot1 = 0.5f * (-q1 * gx - q2 * gy - q3 * gz);
    qDot2 = 0.5f * ( q0 * gx + q2 * gz - q3 * gy);
    qDot3 = 0.5f * ( q0 * gy - q1 * gz + q3 * gx);
    qDot4 = 0.5f * ( q0 * gz + q1 * gy - q2 * gx);

    // Compute feedback only if accelerometer measurement valid (avoids NaN in normalise)
    if (!((ax == 0.0f) && (ay == 0.0f) && (az == 0.0f))) {
      // Normalise accelerometer measurement
      recipNorm = invSqrt(ax * ax + ay * ay + az * az);
      ax *= recipNorm;
      ay *= recipNorm;
      az *= recipNorm;

      // Auxiliary variables to avoid repeated arithmetic
      _2q0 = 2.0f * q0;
      _2q1 = 2.0f * q1;
      _2q2 = 2.0f * q2;
      _2q3 = 2.0f * q3;
      _4q0 = 4.0f * q0;
      _4q1 = 4.0f * q1;
      _4q2 = 4.0f * q2;
      _8q1 = 8.0f * q1;
      _8q2 = 8.0f * q2;
      q0q0 = q0 * q0;
      q1q1 = q1 * q1;
      q2q2 = q2 * q2;
      q3q3 = q3 * q3;

      // Gradient descent algorithm corrective step
      s0 = _4q0 * q2q2 + _2q2 * ax + _4q0 * q1q1 - _2q1 * ay;
      s1 = _4q1 * q3q3 - _2q3 * ax + 4.0f * q0q0 * q1 - _2q0 * ay - _4q1 + _8q1 * q1q1 + _8q1 * q2q2 + _4q1 * az;
      s2 = 4.0f * q0q0 * q2 + _2q0 * ax + _4q2 * q3q3 - _2q3 * ay - _4q2 + _8q2 * q1q1 + _8q2 * q2q2 + _4q2 * az;
      s3 = 4.0f * q1q1 * q3 - _2q1 * ax + 4.0f * q2q2 * q3 - _2q2 * ay;
      recipNorm = invSqrt(s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3); // normalise step magnitude
      s0 *= recipNorm;
      s1 *= recipNorm;
      s2 *= recipNorm;
      s3 *= recipNorm;

      // Apply feedback step
      qDot1 -= beta * s0;
      qDot2 -= beta * s1;
      qDot3 -= beta * s2;
      qDot4 -= beta * s3;
    }

    // Integrate rate of change of quaternion to yield quaternion
    q0 += qDot1 * invSampleFreq;
    q1 += qDot2 * invSampleFreq;
    q2 += qDot3 * invSampleFreq;
    q3 += qDot4 * invSampleFreq;

    // Normalise quaternion
    recipNorm = invSqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3);
    q0 *= recipNorm;
    q1 *= recipNorm;
    q2 *= recipNorm;
    q3 *= recipNorm;
  }

  // Calculate Roll (tilt around longitudinal X axis of skate) in degrees
  float getRoll() const {
    return atan2f(2.0f * (q0 * q1 + q2 * q3), 1.0f - 2.0f * (q1 * q1 + q2 * q2)) * (180.0f / (float)PI);
  }

  // Calculate Pitch (tilt around lateral Y axis) in degrees
  float getPitch() const {
    float sinp = 2.0f * (q0 * q2 - q3 * q1);
    if (fabsf(sinp) >= 1.0f)
      return copysignf(90.0f, sinp); // use 90 degrees if out of range
    else
      return asinf(sinp) * (180.0f / (float)PI);
  }
};

MadgwickFilter filter;

// =============================================================================
// 4. BLE UART SERVICE & BLUEFRUIT STACK
// =============================================================================
BLEUart bleuart;
BLEBas blebas;

// Forward declarations
void startAdv(void);
void connect_callback(uint16_t conn_handle);
void disconnect_callback(uint16_t conn_handle, uint8_t reason);
void measureBattery(bool forceSend = false);
void stopRecording();
void triggerEmergencyShutdown();
bool isUsbConnected();

// =============================================================================
// BATTERY SENSING & LVC SAFEGUARD (Seeed XIAO nRF52840 Sense)
// =============================================================================
#ifndef VBAT_ENABLE
#define VBAT_ENABLE 14
#endif

#ifndef PIN_VBAT
#define PIN_VBAT 32
#endif

uint32_t lastBatteryCheckMs = 0;
int lastBatteryPct = -1;
float lastBatteryVolts = 0.0f;
uint8_t lowBattConsecutiveHits = 0;

bool isUsbConnected() {
#if defined(NRF52840_XXAA)
  if (NRF_POWER->USBREGSTATUS & POWER_USBREGSTATUS_VBUSDETECT_Msk) {
    return true;
  }
#endif
  if (Serial) {
    return true;
  }
  return false;
}

void triggerEmergencyShutdown() {
  Serial.println(F("\n[CRITICAL BATTERY] Battery <= 10%! Initiating emergency Low Voltage Cutoff (LVC)..."));

  // 1. Safely flush and close active recording file if recording on ice
  stopRecording();

  // 2. Notify connected phone over BLE
  if (Bluefruit.connected()) {
    const char* shutdownMsg = "BATT:SHUTDOWN\n";
    bleuart.write((const uint8_t*)shutdownMsg, strlen(shutdownMsg));
    bleuart.flush();
    delay(100);
    Bluefruit.disconnect(Bluefruit.connHandle());
    delay(100);
  }

  // 3. Power off IMU sensor
  digitalWrite(PIN_LSM6DS3TR_C_POWER, LOW);

  // 4. Turn off all status LEDs (Active LOW -> HIGH is OFF)
  digitalWrite(LED_BLUE, HIGH);
  digitalWrite(LED_RED, HIGH);
  digitalWrite(LED_GREEN, HIGH);

  // 5. Disable battery divider (High-Z) to eliminate quiescent leakage in sleep
  pinMode(VBAT_ENABLE, INPUT);

  Serial.println(F("[LVC] Entering System OFF deep sleep (~2uA). Wake via RESET or USB charge."));
  delay(50);

  // 6. Enter System OFF deep sleep (~2uA)
  sd_power_system_off();
}

void measureBattery(bool forceSend) {
  // 1. Enable voltage divider circuit (Active LOW)
  pinMode(VBAT_ENABLE, OUTPUT);
  digitalWrite(VBAT_ENABLE, LOW);

  // Allow high-impedance 1M divider and internal capacitor to settle
  delayMicroseconds(100);

  // Set ADC resolution to 12 bits (0..4095)
  analogReadResolution(12);

  // Discard first conversion to settle SAR ADC sample & hold
  analogRead(PIN_VBAT);

  // Oversample 8 readings for noise rejection
  uint32_t adcSum = 0;
  constexpr int SAMPLES = 8;
  for (int i = 0; i < SAMPLES; i++) {
    adcSum += analogRead(PIN_VBAT);
    delayMicroseconds(20);
  }

  // 2. Disable divider immediately to eliminate parasitic current drain
  pinMode(VBAT_ENABLE, INPUT);

  float rawAvg = (float)adcSum / (float)SAMPLES;

  // Calculate voltage at battery terminals:
  // V_pin = (ADC_raw / 4096.0) * 3.6V
  // V_bat = V_pin * ((1000k + 510k) / 510k) = V_pin * 2.960784
  // Factor = (3.6 / 4096.0) * (1510.0 / 510.0) ≈ 0.00260274 V/count
  float vbat = rawAvg * 0.00260274f;

  // Approximate LiPo state of charge (3.30V empty, 4.18V full)
  int pct = (int)roundf(((vbat - 3.30f) / (4.18f - 3.30f)) * 100.0f);
  if (pct > 100) pct = 100;
  if (pct < 0) pct = 0;

  lastBatteryPct = pct;
  lastBatteryVolts = vbat;

  // Update BLE standard Battery Service (BAS)
  blebas.write((uint8_t)pct);

  // If connected and requested, push over Nordic UART Service
  if (Bluefruit.connected() && forceSend) {
    char buf[48];
    int len = snprintf(buf, sizeof(buf), "BATT:%d:%.2f\n", pct, vbat);
    bleuart.write((const uint8_t*)buf, len);
  }
}

// =============================================================================
// 5. APPLICATION STATE & TIMING
// =============================================================================
enum AppState {
  STATE_IDLE,
  STATE_STREAMING,
  STATE_RECORDING
};

AppState currentState = STATE_IDLE;
uint32_t lastSampleMicros = 0;
uint32_t lastStreamMillis = 0;
uint32_t recordStartMillis = 0;
uint32_t recordDurationMillis = 0; // 0 = continuous until STOP command
uint32_t totalRecordsWritten = 0;

// BLE RX Line Buffer
char bleRxBuffer[64];
uint8_t bleRxIndex = 0;

// =============================================================================
// 6. HELPER FUNCTIONS
// =============================================================================

// Explicitly power on onboard LSM6DS3TR-C (connected to P1.08 / 6D_PWR)
void powerOnIMU() {
#ifdef PIN_LSM6DS3TR_C_POWER
  pinMode(PIN_LSM6DS3TR_C_POWER, OUTPUT);
  digitalWrite(PIN_LSM6DS3TR_C_POWER, HIGH);
#elif defined(D15)
  pinMode(D15, OUTPUT);
  digitalWrite(D15, HIGH);
#endif

#if defined(NRF52840_XXAA)
  // Ensure high-drive power delivery on P1.08 (internal 6D_PWR)
  NRF_P1->PIN_CNF[8] = ((uint32_t)NRF_GPIO_PIN_DIR_OUTPUT << GPIO_PIN_CNF_DIR_Pos)
                            | ((uint32_t)NRF_GPIO_PIN_INPUT_DISCONNECT << GPIO_PIN_CNF_INPUT_Pos)
                            | ((uint32_t)NRF_GPIO_PIN_NOPULL << GPIO_PIN_CNF_PULL_Pos)
                            | ((uint32_t)NRF_GPIO_PIN_H0H1 << GPIO_PIN_CNF_DRIVE_Pos)
                            | ((uint32_t)NRF_GPIO_PIN_NOSENSE << GPIO_PIN_CNF_SENSE_Pos);
  NRF_P1->OUTSET = (1UL << 8);
#endif

  // Allow 60ms for power rail and internal regulator to settle (datasheet cold boot: 35-50ms)
  delay(60);
}

// Probe an I2C address for WHO_AM_I register (0x0F)
uint8_t probeI2C(TwoWire &wireInstance, uint8_t addr) {
  wireInstance.beginTransmission(addr);
  wireInstance.write((uint8_t)0x0F);
  if (wireInstance.endTransmission(false) != 0) {
    return 0x00;
  }
  if (wireInstance.requestFrom((uint8_t)addr, (size_t)1) != 1) {
    return 0x00;
  }
  return (uint8_t)wireInstance.read();
}

bool formatFlash() {
  Serial.println(F("\n[FLASH] Formatting 2MB QSPI Flash with FatFS..."));
  Serial.println(F("[FLASH] This may take a few seconds..."));

  FatFormatter formatter;
  uint8_t secBuffer[512];
  if (!formatter.format(&flash, secBuffer, &Serial)) {
    Serial.println(F("[FLASH ERROR] Format failed!"));
    return false;
  }
  
  if (!fatfs.begin(&flash)) {
    Serial.println(F("[FLASH ERROR] Failed to remount FatFS after format!"));
    return false;
  }

  Serial.println(F("[FLASH SUCCESS] Flash formatted and mounted successfully!"));
  return true;
}

void printMenu() {
  Serial.println(F("\n=================================================="));
  Serial.println(F("      edge-it Telemetry CLI (Phase 1 & 2)         "));
  Serial.println(F("=================================================="));
  Serial.println(F(" BLE Status: Advertising as 'edge-it' (NUS UART)"));
  Serial.println(F(" [s] Toggle live IMU stream (Roll angle)"));
  Serial.println(F(" [c] Calibrate Gyro (hold board motionless for 2s)"));
  Serial.println(F(" [r] Record 10s test to QSPI Flash (manual test)"));
  Serial.println(F(" [d] Dump and verify binary data from QSPI Flash"));
  Serial.println(F(" [i] Inspect Flash hardware & filesystem info"));
  Serial.println(F(" [b] Read battery voltage & percentage"));
  Serial.println(F(" [f] Format QSPI Flash (erases FatFS)"));
  Serial.println(F(" [?] Show this menu"));
  Serial.println(F("=================================================="));
  Serial.print(F("Current Status: "));
  Serial.println(isCalibrated ? F("Calibrated") : F("UN-CALIBRATED (press 'c')"));
  Serial.print(F("Command > "));
}

void calibrateGyro() {
  Serial.println(F("\n[CALIBRATION] Starting Gyro Zero-Rate Calibration..."));
  Serial.println(F("[CALIBRATION] >> KEEP THE BOARD COMPLETELY STILL <<"));
  delay(1000);

  constexpr int SAMPLES = 200;
  float sumX = 0, sumY = 0, sumZ = 0;

  for (int i = 0; i < SAMPLES; i++) {
    sumX += imu.readFloatGyroX();
    sumY += imu.readFloatGyroY();
    sumZ += imu.readFloatGyroZ();
    delay(10);
    if (i % 40 == 0) Serial.print(F("."));
  }
  Serial.println();

  gyroBiasX = sumX / SAMPLES;
  gyroBiasY = sumY / SAMPLES;
  gyroBiasZ = sumZ / SAMPLES;
  isCalibrated = true;

  Serial.println(F("[CALIBRATION] Calibration Complete!"));
  Serial.print(F("Offsets (dps) -> X: ")); Serial.print(gyroBiasX, 4);
  Serial.print(F(" | Y: ")); Serial.print(gyroBiasY, 4);
  Serial.print(F(" | Z: ")); Serial.println(gyroBiasZ, 4);
  Serial.print(F("Command > "));
}

void flushRamBuffer() {
  if (bufferIndex > 0 && logFile.isOpen()) {
    size_t bytesToWrite = bufferIndex * sizeof(TelemetryRecord);
    size_t bytesWritten = logFile.write((const uint8_t*)ramBuffer, bytesToWrite);
    if (bytesWritten != bytesToWrite) {
      Serial.println(F("\n[ERROR] QSPI write mismatch!"));
    }
    totalRecordsWritten += bufferIndex;
    bufferIndex = 0;
  }
}

void startRecording(uint32_t durationMs = 0) {
  if (!isCalibrated) {
    Serial.println(F("\n[WARN] Gyro uncalibrated. Running quick calibration..."));
    calibrateGyro();
  }

  // Remove existing file for a fresh synchronized recording session
  if (fatfs.exists(TELEMETRY_FILENAME)) {
    fatfs.remove(TELEMETRY_FILENAME);
  }

  logFile = fatfs.open(TELEMETRY_FILENAME, FILE_WRITE);
  if (!logFile.isOpen()) {
    Serial.println(F("\n[ERROR] Failed to open telemetry.bin for writing!"));
    return;
  }

  bufferIndex = 0;
  totalRecordsWritten = 0;
  recordDurationMillis = durationMs;
  recordStartMillis = millis();
  currentState = STATE_RECORDING;

  // Reset 100Hz timing reference so flash open/remove overhead doesn't cause a catch-up burst
  lastSampleMicros = micros();

  Serial.print(F("\n>>> RECORDING STARTED: Logging 100Hz to QSPI Flash ("));
  if (durationMs > 0) {
    Serial.print(durationMs / 1000);
    Serial.println(F("s timed test) <<<"));
  } else {
    Serial.println(F("continuous until STOP) <<<"));
  }
}

void stopRecording() {
  if (currentState == STATE_RECORDING) {
    // Flush any remaining records in RAM page buffer
    flushRamBuffer();
    logFile.sync();
    logFile.close();

    currentState = STATE_IDLE;
    Serial.println(F("\n>>> RECORDING COMPLETE <<<"));
    Serial.print(F("Total records saved: ")); Serial.println(totalRecordsWritten);
    Serial.print(F("Total data size: ")); Serial.print(totalRecordsWritten * sizeof(TelemetryRecord)); Serial.println(F(" bytes"));
    Serial.print(F("Command > "));
  }
}

void dumpAndVerifyFlash() {
  Serial.println(F("\n=================================================="));
  Serial.println(F("           QSPI FLASH BINARY DATA DUMP            "));
  Serial.println(F("=================================================="));

  if (!fatfs.exists(TELEMETRY_FILENAME)) {
    Serial.println(F("[ERROR] No telemetry file found. Run 'r' or BLE 'START' first!"));
    Serial.print(F("Command > "));
    return;
  }

  File32 f = fatfs.open(TELEMETRY_FILENAME, FILE_READ);
  if (!f.isOpen()) {
    Serial.println(F("[ERROR] Failed to open telemetry file for reading!"));
    Serial.print(F("Command > "));
    return;
  }

  size_t fileSize = f.fileSize();
  Serial.print(F("File: ")); Serial.println(TELEMETRY_FILENAME);
  Serial.print(F("File Size: ")); Serial.print(fileSize); Serial.println(F(" bytes"));

  if (fileSize % sizeof(TelemetryRecord) != 0) {
    Serial.println(F("[WARNING] File size is not a multiple of 8 bytes! Struct padding/truncation issue detected."));
  }

  size_t expectedRecords = fileSize / sizeof(TelemetryRecord);
  Serial.print(F("Total 8-byte Records: ")); Serial.println(expectedRecords);
  Serial.println(F("--------------------------------------------------"));
  Serial.println(F(" Index | Timestamp (ms) | Delta (ms) | Edge Angle (deg) "));
  Serial.println(F("--------------------------------------------------"));

  TelemetryRecord record;
  uint32_t lastTs = 0;
  size_t count = 0;
  float minAngle = 999.0f, maxAngle = -999.0f;
  bool timingOk = true;

  while (f.read((uint8_t*)&record, sizeof(TelemetryRecord)) == sizeof(TelemetryRecord)) {
    int32_t dt = (count == 0) ? 0 : (int32_t)(record.timestamp_ms - lastTs);
    
    // Check timing jitter (should be ~10ms for 100Hz)
    if (count > 0 && (dt < 7 || dt > 15)) {
      timingOk = false;
    }

    if (record.angle < minAngle) minAngle = record.angle;
    if (record.angle > maxAngle) maxAngle = record.angle;

    // Print first 20 records, and periodic samples thereafter
    if (count < 20 || count % 50 == 0 || count >= expectedRecords - 5) {
      char buf[80];
      snprintf(buf, sizeof(buf), " %5u | %14lu | %10ld | %16.2f", 
               (unsigned int)count, (unsigned long)record.timestamp_ms, (long)dt, record.angle);
      Serial.println(buf);
    } else if (count == 20) {
      Serial.println(F("  ...  |      ...       |    ...     |       ...        (skipping middle records)"));
    }

    lastTs = record.timestamp_ms;
    count++;
  }

  f.close();

  Serial.println(F("--------------------------------------------------"));
  Serial.println(F("                 VERIFICATION RESULTS             "));
  Serial.println(F("--------------------------------------------------"));
  Serial.print(F("Records Decoded: ")); Serial.print(count);
  Serial.print(F(" / ")); Serial.println(expectedRecords);
  Serial.print(F("Min Angle: ")); Serial.print(minAngle, 2); Serial.println(F(" deg"));
  Serial.print(F("Max Angle: ")); Serial.print(maxAngle, 2); Serial.println(F(" deg"));
  Serial.print(F("Angle Range: ")); Serial.print(maxAngle - minAngle, 2); Serial.println(F(" deg"));
  Serial.print(F("100Hz Timing Integrity (10ms +/- 3ms): "));
  Serial.println(timingOk ? F("PASSED [OK]") : F("CHECK JITTER (acceptable during serial debug)"));
  Serial.println(count == expectedRecords ? F("Struct Integrity: PASSED (100% 8-byte aligned)") : F("Struct Integrity: FAILED"));
  Serial.println(F("=================================================="));
  Serial.print(F("Command > "));
}

void inspectFlash() {
  Serial.println(F("\n[INFO] Inspecting QSPI Flash & FatFS..."));
  Serial.print(F("Flash JEDEC ID: 0x")); Serial.println(flash.getJEDECID(), HEX);
  Serial.print(F("Total Flash Size: ")); Serial.print(flash.size() / 1024); Serial.println(F(" KB (2048 KB Expected)"));

  if (fatfs.exists(TELEMETRY_FILENAME)) {
    File32 f = fatfs.open(TELEMETRY_FILENAME, FILE_READ);
    if (f.isOpen()) {
      Serial.print(F("Found: ")); Serial.print(TELEMETRY_FILENAME);
      Serial.print(F(" (")); Serial.print(f.fileSize()); Serial.print(F(" bytes, "));
      Serial.print(f.fileSize() / sizeof(TelemetryRecord)); Serial.println(F(" records)"));
      f.close();
    }
  } else {
    Serial.println(F("No telemetry file recorded yet."));
  }
  Serial.print(F("Command > "));
}

// Visual status LED management
void updateLeds() {
  if (currentState == STATE_RECORDING) {
    // Turn LED OFF while logging to save battery & avoid noise
    digitalWrite(LED_BLUE, HIGH); // Active LOW -> HIGH turns OFF
  } else if (Bluefruit.connected()) {
    // Solid ON when BLE is connected
    digitalWrite(LED_BLUE, LOW);  // Active LOW -> LOW turns ON
  } else {
    // Blink at 2Hz when advertising
    uint32_t now = millis();
    if ((now / 250) % 2 == 0) {
      digitalWrite(LED_BLUE, LOW);  // ON
    } else {
      digitalWrite(LED_BLUE, HIGH); // OFF
    }
  }
}

// =============================================================================
// 7. BLE PROTOCOL & DISPATCHER
// =============================================================================

void dumpOverBle() {
  if (currentState == STATE_RECORDING) {
    const char* err = "ERR_RECORDING_ACTIVE\n";
    bleuart.write((const uint8_t*)err, strlen(err));
    Serial.println(F("[BLE DUMP ERROR] Cannot dump while recording is active. Send STOP first."));
    return;
  }
  if (!fatfs.exists(TELEMETRY_FILENAME)) {
    const char* err = "ERR_NO_DATA\n";
    bleuart.write((const uint8_t*)err, strlen(err));
    Serial.println(F("[BLE DUMP ERROR] No telemetry file found."));
    return;
  }

  File32 f = fatfs.open(TELEMETRY_FILENAME, FILE_READ);
  if (!f.isOpen()) {
    const char* err = "ERR_OPEN_FAILED\n";
    bleuart.write((const uint8_t*)err, strlen(err));
    Serial.println(F("[BLE DUMP ERROR] Failed to open telemetry file for reading."));
    return;
  }

  size_t fileSize = f.fileSize();
  char header[48];
  int hlen = snprintf(header, sizeof(header), "ACK_DUMP %lu\n", (unsigned long)fileSize);
  bleuart.write((const uint8_t*)header, hlen);
  bleuart.flush();
  delay(40); // Allow central to process header and enter binary reception mode

  uint8_t buffer[240];
  size_t bytesSent = 0;

  while (f.available() && Bluefruit.connected()) {
    size_t toRead = sizeof(buffer);
    if (toRead > (size_t)f.available()) toRead = f.available();
    int bytesRead = f.read(buffer, toRead);
    if (bytesRead <= 0) break;

    size_t written = 0;
    while (written < (size_t)bytesRead && Bluefruit.connected()) {
      size_t ret = bleuart.write(buffer + written, bytesRead - written);
      if (ret > 0) {
        written += ret;
      } else {
        delay(4); // Wait for BLE stack TX FIFO to clear
      }
    }
    bytesSent += bytesRead;
  }

  f.close();
  bleuart.flush();

  if (Bluefruit.connected()) {
    const char* doneMsg = "\nDUMP_DONE\n";
    bleuart.write((const uint8_t*)doneMsg, strlen(doneMsg));
    bleuart.flush();
  }

  Serial.print(F("[BLE DUMP] Completed. Sent "));
  Serial.print(bytesSent);
  Serial.print(F(" of "));
  Serial.print(fileSize);
  Serial.println(F(" bytes."));
}

void processBleCommand(const char* cmd) {
  // Trim leading whitespace
  while (*cmd == ' ' || *cmd == '\t') cmd++;

  if (strcasecmp(cmd, "PING") == 0) {
    uint32_t now = millis();
    char rsp[48];
    int len = snprintf(rsp, sizeof(rsp), "PONG:%lu\n", (unsigned long)now);
    bleuart.write((const uint8_t*)rsp, len);

    Serial.print(F("[BLE RX] PING -> [BLE TX] "));
    Serial.print(rsp);
  }
  else if (strcasecmp(cmd, "START") == 0) {
    Serial.println(F("[BLE RX] START -> Beginning 100Hz recording to QSPI Flash"));
    startRecording(0); // 0 = continuous until STOP command

    uint32_t now = millis();
    char rsp[48];
    int len = snprintf(rsp, sizeof(rsp), "ACK_START %lu\n", (unsigned long)now);
    bleuart.write((const uint8_t*)rsp, len);
    Serial.print(F("[BLE TX] "));
    Serial.print(rsp);
  }
  else if (strcasecmp(cmd, "STOP") == 0) {
    Serial.println(F("[BLE RX] STOP -> Halting recording and closing file"));
    stopRecording();

    char rsp[48];
    int len = snprintf(rsp, sizeof(rsp), "ACK_STOP %lu\n", (unsigned long)totalRecordsWritten);
    bleuart.write((const uint8_t*)rsp, len);

    Serial.print(F("[BLE TX] "));
    Serial.print(rsp);
  }
  else if (strcasecmp(cmd, "DUMP") == 0) {
    Serial.println(F("[BLE RX] DUMP -> Streaming binary telemetry to central"));
    dumpOverBle();
  }
  else if (strcasecmp(cmd, "CALIBRATE") == 0) {
    Serial.println(F("[BLE RX] CALIBRATE -> Running Gyro calibration & filter reset"));
    calibrateGyro();
    filter.init(100.0f, 0.12f);

    const char* rsp = "ACK_CALIBRATE\n";
    bleuart.write((const uint8_t*)rsp, strlen(rsp));
    Serial.print(F("[BLE TX] "));
    Serial.print(rsp);
  }
  else if (strcasecmp(cmd, "BATT") == 0) {
    Serial.println(F("[BLE RX] BATT -> Reading battery level"));
    measureBattery(true);
    Serial.print(F("[BLE TX] BATT:"));
    Serial.print(lastBatteryPct);
    Serial.print(F(":"));
    Serial.println(lastBatteryVolts, 2);
  }
  else if (strcasecmp(cmd, "STANDBY") == 0) {
    Serial.println(F("[BLE RX] STANDBY -> Entering System OFF deep sleep (~2uA)"));
    const char* rsp = "ACK_STANDBY\n";
    bleuart.write((const uint8_t*)rsp, strlen(rsp));
    bleuart.flush();
    delay(100);

    // Disable battery divider (High-Z) to eliminate parasitic draw in deep sleep
    pinMode(VBAT_ENABLE, INPUT);

    // Power off IMU
    digitalWrite(PIN_LSM6DS3TR_C_POWER, LOW);

    // Turn off LEDs (active LOW -> HIGH is OFF)
    digitalWrite(LED_BLUE, HIGH);
    digitalWrite(LED_RED, HIGH);
    digitalWrite(LED_GREEN, HIGH);

    // Disconnect BLE
    Bluefruit.disconnect(Bluefruit.connHandle());
    delay(100);

    // System OFF deep sleep (wakes on RESET button or USB)
    sd_power_system_off();
  }
  else if (strcasecmp(cmd, "DISCONNECT") == 0) {
    Serial.println(F("[BLE RX] DISCONNECT -> Terminating BLE connection from peripheral"));
    const char* rsp = "ACK_DISCONNECT\n";
    bleuart.write((const uint8_t*)rsp, strlen(rsp));
    delay(20);
    Bluefruit.disconnect(Bluefruit.connHandle());
  }
  else {
    Serial.print(F("[BLE RX UNKNOWN] '"));
    Serial.print(cmd);
    Serial.println(F("'"));
    const char* rsp = "ERR_UNKNOWN_CMD\n";
    bleuart.write((const uint8_t*)rsp, strlen(rsp));
  }
}

void handleBleRx() {
  while (bleuart.available()) {
    char c = (char)bleuart.read();
    if (c == '\n' || c == '\r') {
      if (bleRxIndex > 0) {
        bleRxBuffer[bleRxIndex] = '\0';
        processBleCommand(bleRxBuffer);
        bleRxIndex = 0;
      }
    } else {
      if (bleRxIndex < sizeof(bleRxBuffer) - 1) {
        bleRxBuffer[bleRxIndex++] = c;
      }
    }
  }

  // Also process if characters were sent without a trailing newline (standard in nRF Connect)
  if (bleRxIndex > 0 && !bleuart.available()) {
    bleRxBuffer[bleRxIndex] = '\0';
    processBleCommand(bleRxBuffer);
    bleRxIndex = 0;
  }
}

void startAdv(void) {
  Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
  Bluefruit.Advertising.addTxPower();
  Bluefruit.Advertising.addService(bleuart);
  Bluefruit.Advertising.addService(blebas);
  Bluefruit.ScanResponse.addName();

  Bluefruit.Advertising.restartOnDisconnect(true);
  Bluefruit.Advertising.setInterval(32, 244);    // in unit of 0.625 ms (20ms to 152.5ms)
  Bluefruit.Advertising.setFastTimeout(30);      // 30 seconds in fast advertising
  Bluefruit.Advertising.start(0);                // 0 = advertise continuously
}

void connect_callback(uint16_t conn_handle) {
  BLEConnection* conn = Bluefruit.Connection(conn_handle);
  char central_name[32] = { 0 };
  if (conn) {
    conn->getPeerName(central_name, sizeof(central_name));
  }

  Serial.print(F("\n[BLE] Connected to peer: "));
  Serial.println(central_name[0] ? central_name : "Unknown Central");
  Serial.print(F("Command > "));

  // Reset battery check timer on connect
  lastBatteryCheckMs = millis();
}

void disconnect_callback(uint16_t conn_handle, uint8_t reason) {
  (void) conn_handle;
  (void) reason;

  Serial.println(F("\n[BLE] Disconnected from peer. Restarting advertising..."));
  
  if (currentState == STATE_RECORDING) {
    Serial.println(F("[BLE] Disconnected while recording: continuing autonomous 100Hz IMU logging to flash."));
    // Skater is on the ice out of phone range: KEEP LOGGING!
    // Bluefruit.Advertising.restartOnDisconnect(true) will advertise so phone can auto-reconnect.
  }
  Serial.print(F("Command > "));
}

// =============================================================================
// 8. SETUP & ARDUINO INITIALIZATION
// =============================================================================
void setup() {
  Serial.begin(115200);

  // Initialize status LED pins
  pinMode(LED_BLUE, OUTPUT);
  pinMode(LED_RED, OUTPUT);
  pinMode(LED_GREEN, OUTPUT);
  digitalWrite(LED_BLUE, HIGH);  // Active low -> OFF
  digitalWrite(LED_RED, HIGH);   // Active low -> OFF
  digitalWrite(LED_GREEN, HIGH); // Active low -> OFF

  // Wait up to 3 seconds for USB Serial to open (non-blocking if battery powered)
  uint32_t startWait = millis();
  while (!Serial && (millis() - startWait < 3000));

  delay(200);
  Serial.println(F("\n\n=================================================="));
  Serial.println(F("  edge-it Telemetry - Phase 2: BLE & Sensors      "));
  Serial.println(F("=================================================="));

#if !defined(TARGET_SEEED_XIAO_NRF52840_SENSE) && !defined(TARGET_SEEED_XIAO_NRF52840_SENSE_PLUS)
  Serial.println(F("[BOARD WARNING] Board selected in Arduino IDE appears to be 'XIAO nRF52840' instead of 'XIAO nRF52840 Sense'!"));
  Serial.println(F("[BOARD WARNING] Please select: Tools > Board > Seeed nRF52 Boards > Seeed XIAO nRF52840 Sense"));
#endif

  // 1. Initialize QSPI Flash
  Serial.print(F("[INIT] Initializing 2MB QSPI Flash... "));
  if (!flash.begin(&p25q16h) && !flash.begin()) {
    Serial.println(F("FAILED!"));
    Serial.println(F("[FATAL] Could not initialize QSPI Flash. Check hardware."));
    while (1) delay(500);
  }
  Serial.println(F("OK!"));
  Serial.print(F("[INIT] Flash JEDEC ID: 0x")); Serial.println(flash.getJEDECID(), HEX);
  Serial.print(F("[INIT] Flash Size: ")); Serial.print(flash.size() / 1024); Serial.println(F(" KB"));

  // 2. Mount FatFS
  Serial.print(F("[INIT] Mounting FatFS on QSPI Flash... "));
  if (!fatfs.begin(&flash)) {
    Serial.println(F("Filesystem unformatted. Formatting now..."));
    if (!formatFlash()) {
      Serial.println(F("[FATAL] FatFS format/mount failed!"));
      while (1) delay(500);
    }
  } else {
    Serial.println(F("OK!"));
  }

  // 3. Power on and Initialize LSM6DS3 IMU
  Serial.println(F("[INIT] Powering on onboard LSM6DS3TR-C IMU (P1.08 / 6D_PWR)..."));
  powerOnIMU();

#if WIRE_INTERFACES_COUNT > 1
  Wire1.begin();
#endif
  Wire.begin();

  // Configure IMU settings
  imu.settings.accelSampleRate = 104; // 104Hz ODR
  imu.settings.accelRange = 4;        // +/- 4g range
  imu.settings.gyroSampleRate = 104;  // 104Hz ODR
  imu.settings.gyroRange = 2000;      // +/- 2000 dps range

  bool imuOk = false;
  for (int attempt = 1; attempt <= 4; attempt++) {
    Serial.print(F("[INIT] Initializing LSM6DS3 IMU driver (attempt "));
    Serial.print(attempt);
    Serial.print(F("/4)... "));
    if (imu.begin() == 0) {
      imuOk = true;
      Serial.println(F("OK!"));
      break;
    }
    Serial.println(F("retrying in 50ms..."));
    delay(50);
  }

  if (!imuOk) {
    Serial.println(F("[FATAL] LSM6DS3 IMU communication failed."));
    while (1) delay(500);
  }

  // 4. Initialize Madgwick filter for 100Hz rate
  filter.init(100.0f, 0.12f);

  // 5. Run automatic gyro zero calibration
  calibrateGyro();

  // 6. Initialize Bluefruit BLE Stack
  Serial.print(F("[INIT] Initializing Bluefruit BLE Stack... "));
  Bluefruit.autoConnLed(false); // Manual LED control
  Bluefruit.configPrphBandwidth(BANDWIDTH_MAX);
  Bluefruit.begin();
  Bluefruit.setTxPower(4);      // +4 dBm TX power
  Bluefruit.setName("edge-it");

  Bluefruit.Periph.setConnectCallback(connect_callback);
  Bluefruit.Periph.setDisconnectCallback(disconnect_callback);

  // Initialize Nordic UART Service (NUS)
  bleuart.begin();

  // Initialize Battery Service (BAS)
  blebas.begin();

  // Initial battery measurement (disables divider after reading)
  measureBattery(false);

  // Start advertising
  startAdv();
  Serial.println(F("OK!"));
  Serial.println(F("[BLE] Advertising as 'edge-it' (Nordic UART Service)"));

  // Print CLI command menu
  printMenu();

  lastSampleMicros = micros();
}

// =============================================================================
// 9. MAIN DETERMINISTIC LOOP
// =============================================================================
void loop() {
  // Update status LEDs
  updateLeds();

  // Handle incoming BLE UART commands
  handleBleRx();

  // ---------------------------------------------------------------------------
  // BATTERY MONITORING & LVC SAFEGUARD (<= 10% Deep Sleep with 5-sample debounce)
  // ---------------------------------------------------------------------------
  uint32_t nowMs = millis();
  // If battery is in warning range (<= 10%), check every 2 seconds for 5-sample (10s) debounce.
  // Otherwise, check and push every 60 seconds.
  uint32_t battInterval = (lastBatteryPct >= 0 && lastBatteryPct <= 10) ? 2000 : 60000;

  if (nowMs - lastBatteryCheckMs >= battInterval) {
    lastBatteryCheckMs = nowMs;
    measureBattery(Bluefruit.connected());

    // Evaluate Low Voltage Cutoff (LVC) safeguard if NOT connected to USB power
    if (!isUsbConnected()) {
      if (lastBatteryPct <= 10) {
        lowBattConsecutiveHits++;
        Serial.print(F("[WARN LVC] Battery <= 10% (reading "));
        Serial.print(lowBattConsecutiveHits);
        Serial.println(F("/5)..."));

        if (lowBattConsecutiveHits >= 5) {
          triggerEmergencyShutdown();
        }
      } else {
        // Voltage recovered above 10% (transient impact dip ended), reset debounce
        lowBattConsecutiveHits = 0;
      }
    } else {
      // Plugged into USB power, reset debounce counter
      lowBattConsecutiveHits = 0;
    }
  }

  // Check for incoming USB Serial CLI commands
  if (Serial.available()) {
    String line = Serial.readStringUntil('\n');
    line.trim();

    if (line.equalsIgnoreCase("PING") || line.equalsIgnoreCase("START") || line.equalsIgnoreCase("STOP")) {
      Serial.print(F("[SERIAL CLI] Received command: "));
      Serial.println(line);
      processBleCommand(line.c_str());
    } else if (line.length() >= 1) {
      char cmd = line.charAt(0);
      switch (cmd) {
        case 's':
        case 'S':
          if (currentState == STATE_STREAMING) {
            currentState = STATE_IDLE;
            Serial.println(F("\n[STREAM] Live IMU stream stopped."));
            Serial.print(F("Command > "));
          } else if (currentState == STATE_IDLE) {
            currentState = STATE_STREAMING;
            Serial.println(F("\n[STREAM] Live Edge Roll Angle Stream (20Hz display, 100Hz fusion)"));
            Serial.println(F("Tilt the board to observe angle. Press 's' to stop."));
            Serial.println(F("--------------------------------------------------"));
            Serial.println(F(" Roll (deg) | Pitch (deg) | Accel X, Y, Z (g)"));
            Serial.println(F("--------------------------------------------------"));
          }
          break;

        case 'c':
        case 'C':
          if (currentState == STATE_IDLE) {
            calibrateGyro();
          }
          break;

        case 'r':
        case 'R':
          if (currentState == STATE_IDLE) {
            startRecording(10000); // Record for 10 seconds (manual test)
          }
          break;

        case 'd':
        case 'D':
          if (currentState == STATE_IDLE) {
            dumpAndVerifyFlash();
          }
          break;

        case 'i':
        case 'I':
          if (currentState == STATE_IDLE) {
            inspectFlash();
          }
          break;

        case 'b':
        case 'B':
          measureBattery(false);
          Serial.print(F("[BATTERY] Voltage: "));
          Serial.print(lastBatteryVolts, 2);
          Serial.print(F(" V | Level: "));
          Serial.print(lastBatteryPct);
          Serial.println(F("%"));
          Serial.print(F("Command > "));
          break;

        case 'f':
        case 'F':
          if (currentState == STATE_IDLE) {
            formatFlash();
            Serial.print(F("Command > "));
          }
          break;

        case '?':
        case 'h':
        case 'H':
          printMenu();
          break;

        default:
          break;
      }
    }
  }

  // ---------------------------------------------------------------------------
  // STRICT 100 HZ (10,000 MICROSECONDS) SAMPLING & FUSION
  // ---------------------------------------------------------------------------
  uint32_t currentMicros = micros();
  if (currentMicros - lastSampleMicros >= 10000) {
    if (currentMicros - lastSampleMicros >= 20000) {
      lastSampleMicros = currentMicros;
    } else {
      lastSampleMicros += 10000;
    }

    // Read Raw Sensors
    float ax = imu.readFloatAccelX();
    float ay = imu.readFloatAccelY();
    float az = imu.readFloatAccelZ();

    float gx = imu.readFloatGyroX() - gyroBiasX;
    float gy = imu.readFloatGyroY() - gyroBiasY;
    float gz = imu.readFloatGyroZ() - gyroBiasZ;

    // Convert gyroscope degrees/sec to radians/sec for Madgwick
    constexpr float DEG_TO_RAD_FACTOR = 0.01745329251f;
    float gx_rad = gx * DEG_TO_RAD_FACTOR;
    float gy_rad = gy * DEG_TO_RAD_FACTOR;
    float gz_rad = gz * DEG_TO_RAD_FACTOR;

    // Update Madgwick Sensor Fusion Filter
    filter.update(gx_rad, gy_rad, gz_rad, ax, ay, az);

    // Extract current Roll angle (edge angle)
    float rollAngle = filter.getRoll();

    // -------------------------------------------------------------------------
    // RECORDING STATE: Append to 256-byte RAM Page Buffer
    // -------------------------------------------------------------------------
    if (currentState == STATE_RECORDING) {
      uint32_t nowMs = millis();

      ramBuffer[bufferIndex].timestamp_ms = nowMs;
      ramBuffer[bufferIndex].angle = rollAngle;
      bufferIndex++;

      // When RAM buffer fills (32 records = 256 bytes), flush 1 Flash page
      if (bufferIndex >= BUFFER_RECORDS) {
        flushRamBuffer();
      }

      // Check if timed recording duration has elapsed (if non-zero)
      if (recordDurationMillis > 0 && (nowMs - recordStartMillis >= recordDurationMillis)) {
        stopRecording();
      }
    }
  }

  // ---------------------------------------------------------------------------
  // STREAMING STATE: Human-Readable Serial Monitor Output (20 Hz Display)
  // ---------------------------------------------------------------------------
  if (currentState == STATE_STREAMING) {
    uint32_t nowMs = millis();
    if (nowMs - lastStreamMillis >= 50) { // 50ms = 20 Hz display rate
      lastStreamMillis = nowMs;

      float roll = filter.getRoll();
      float pitch = filter.getPitch();
      float ax = imu.readFloatAccelX();
      float ay = imu.readFloatAccelY();
      float az = imu.readFloatAccelZ();

      char strBuf[80];
      snprintf(strBuf, sizeof(strBuf), "  %7.2f   |   %7.2f   | (%5.2f, %5.2f, %5.2f)",
               roll, pitch, ax, ay, az);
      Serial.println(strBuf);
    }
  }
}
