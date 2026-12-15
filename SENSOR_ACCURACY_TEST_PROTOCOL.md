# ⛸️ Edge-It: Sensor Accuracy & Biomechanical Validation Protocol
**Document Version:** 1.0.0  
**Target Platform:** Seeed Studio XIAO nRF52840 Sense + LSM6DS3 6-DoF IMU  
**Algorithm:** 100 Hz Madgwick Sensor Fusion ($\beta = 0.12$)  
**Reference Video:** 60 FPS CameraX Recording with Frame-Synchronized HUD Overlay  

---

## 1. Executive Summary & Objective

The **Edge-It** telemetry platform measures figure skating blade lean angles (Roll) at 100 Hz and synchronizes them frame-accurately with 60 fps video. 

The purpose of this document is to provide a **rigorous, repeatable, and scientifically sound validation protocol** to quantify sensor accuracy, establish operational boundaries, and verify measurement integrity using **minimalist, readily available DIY tools** (smartphones, printed protractors, ice markings, and skater-filmer teamwork).

### Validation Goals
1. **Static Linearity & Zero Accuracy:** Verify that true $0^\circ$ is flat and target angles ($\pm 10^\circ, \pm 20^\circ, \pm 30^\circ, \pm 45^\circ$) are accurate within $\pm 1.5^\circ$.
2. **Thermal Shock & Drift:** Quantify gyro zero-rate bias drift when moving from warm ambient ($+20^\circ\text{C}$) to cold arena ice ($-5^\circ\text{C}\text{ to }0^\circ\text{C}$).
3. **Centripetal & Dynamic Compensation:** Confirm the Madgwick filter rejects false horizontal acceleration during circular glides and crossovers without corrupting the roll angle.
4. **Video HUD Temporal Synchronization:** Verify that visual blade contact matches the digital HUD gauge needle frame-by-frame within $\le 30\,\text{ms}$ (1 video frame).
5. **High-G Impact Resilience:** Ensure toe picks, hops, and jump landings (up to 8–16g shock) do not cause mathematical singularity, filter divergence, or baseline angle shifts.

---

## 2. IMU Error Theory & Skating Biomechanics

Understanding *why* sensors fail on the ice helps design effective tests:

```
               +------------------------------------------------+
               |           LSM6DS3 6-DoF Sensor                 |
               |  Accelerometer (100 Hz)   Gyroscope (100 Hz)   |
               +-------------------+----------------+-----------+
                                   |                |
                    Dynamic Accel  |                | Thermal Bias
                    (Centripetal,  |                | Drift
                    Landing Shock) |                |
                                   v                v
                           +--------------------------------+
                           |  Madgwick Filter (beta = 0.12)  |
                           |  - Integrates Gyro (fast)      |
                           |  - Corrects via Gravity Vector |
                           +---------------+----------------+
                                           |
                                           v
                              Roll Angle (Blade Lean)
```

1. **Centripetal Force ($F_c = m \cdot v^2 / r$):** When skating around a circle or lob, the accelerometer senses both gravity ($1g$ downward) and centripetal acceleration ($a_c$ inward). A naive tilt sensor would falsely report leaning *more* than reality. The gyroscope integration must hold orientation during rapid turns while the accelerometer feedback only compensates long-term drift.
2. **Thermal Bias Drift ($d\omega / dT$):** MEMS Coriolis vibrating gyroscopes drift when their silicon temperature drops from locker room temperature ($20^\circ\text{C}$) to arena temperature ($0^\circ\text{C}$). If not calibrated *at ice temperature*, the filter will integrate a phantom rotation.
3. **Blade Chatter & Shock:** Figure skate blades experience extreme high-frequency vibration ($\ge 500\,\text{Hz}$) across grooved ice. The low-pass behavior of Madgwick and physical chassis damping prevent accelerometer saturation.

---

## 3. DIY Equipment & Setup Checklist

You do not need expensive optical motion capture to get professional-grade validation. Gather the following:

| Item | Purpose | DIY Specification |
|---|---|---|
| **Primary Phone** | Camera & Edge-It App | Installed `app-debug.apk` with CameraX 60 fps enabled. |
| **Secondary Phone** | Ground-Truth Reference | Any smartphone with a certified Bubble/Inclinometer App (e.g., Apple Measure, Bubble Level Pro, or Physics Toolbox). |
| **Angle Template Card** | Ground-Truth Angular Jig | Printed paper card with clean radiating lines at $0^\circ, \pm 10^\circ, \pm 20^\circ, \pm 30^\circ, \pm 45^\circ$. |
| **Solid Reference Block** | Calibration Surface | A firm rectangular book, wooden wedge, or cardboard box set on a flat table. |
| **White Chalk or Marker** | Ice Markings | For drawing straight lines and circle radiuses on the ice surface. |
| **Tape Measure / Footsteps** | Geometry Measurement | To measure circle radius ($R$) for centripetal tests. |

---

## 4. Pre-Test Procedure: Thermal Soak & Calibration

> [!IMPORTANT]
> **Never calibrate the sensor while it is warm if you intend to test it on cold ice.**

### Step 1: Physical Mounting Verification
1. Ensure the XIAO 3D-printed enclosure is clamped or taped firmly to the skate boot or blade stanchion.
2. Check for mechanical play: wiggle the enclosure with your fingers. There must be **zero flex or wobble** relative to the blade.

### Step 2: The 10-Minute "Ice Soak"
1. Take the skate into the rink area and place it near the barrier or on the ice for **10 minutes**.
2. Allow the internal MEMS silicon to equilibrate to the ambient arena temperature ($\sim 0^\circ\text{C}$ to $+5^\circ\text{C}$).

### Step 3: Zero-Rate Gyro Calibration (`CALIBRATE`)
1. Place the skate on a dead-still bench or flat rubber matting.
2. Open the Edge-It app, connect to the skate, and press `CALIBRATE` (or power cycle the node while resting motionless for 3 seconds).
3. The board collects 200 samples to zero out quiescent gyro bias ($b_x, b_y, b_z$).

---

## 5. The 5 Discrete Engineering Test Procedures

```mermaid
flowchart TD
    T1["Test 1: Static Bench Tilt & Linearity<br/>(Off-Ice: 0°, ±10°, ±20°, ±30°, ±45°)"]
    T2["Test 2: Quiescent Thermal Drift<br/>(Off-Ice: 5-min motionless drift on ice)"]
    T3["Test 3: Steady Circle & Centripetal<br/>(On-Ice: Straight glide vs. curved circle)"]
    T4["Test 4: Dynamic Edges & Video Sync<br/>(On-Ice: Slalom / 3-turns frame match)"]
    T5["Test 5: High-G Landing Shock<br/>(On-Ice: Toe picks & jump landings)"]

    T1 --> T2 --> T3 --> T4 --> T5
```

---

### Test 1: Static Bench Tilt & Linearity Test (Off-Ice)
**Purpose:** Verify the accuracy and linearity of the angle output across the entire operational range ($\pm 45^\circ$).

#### Setup:
1. Place the printed Angle Template Card flat against a vertical wall or firm book.
2. Align the skate blade against the card so the blade axis coincides with the center pivot.
3. Place your secondary reference smartphone (with digital level app) flat against the side of the blade to read the true angle.

```
          +45°      +30°    +20°  +10°   0°   -10°  -20°    -30°      -45°
             \        \       \     \    |    /     /       /        /
              \        \       \     \   |   /     /       /        /
               \        \       \     \  |  /     /       /        /
                +------------------------+------------------------+
                                    [ Blade Pivot ]
```

#### Execution:
1. Start recording in the Edge-It app.
2. Tilt the skate to each discrete angle, holding it **completely stationary for 5 seconds** at each station:
   * **$0.0^\circ$ (True Flat)**
   * **$+10.0^\circ$ (Slight Outside Edge)**
   * **$+20.0^\circ$ (Moderate Edge)**
   * **$+30.0^\circ$ (Deep Edge)**
   * **$+45.0^\circ$ (Extreme Edge / Spin entry tilt)**
   * *Repeat for negative angles: $-10^\circ, -20^\circ, -30^\circ, -45^\circ$ (Inside Edge).*
3. Stop recording and dump telemetry.

#### Analysis & Acceptance Criteria:
* **In-App:** Scrub the video; verify the HUD needle points to each bracket mark.
* **CSV Analysis:** Calculate Mean Measured Angle ($\mu$) during each 5-second stationary plateau.
* **Pass Criteria:**
  * Zero Offset: $| \text{Measured } 0^\circ | \le 1.0^\circ$
  * Linearity Error at $\pm 20^\circ$: $| \text{Error} | \le 1.5^\circ$
  * Linearity Error at $\pm 45^\circ$: $| \text{Error} | \le 2.5^\circ$

---

### Test 2: Quiescent Thermal Drift Test (Stationary on Ice)
**Purpose:** Confirm that the gyro zero-bias does not drift when resting on freezing ice over a typical skating session duration (5 minutes).

#### Setup:
1. Skate is pre-soaked on ice and calibrated.
2. Stand the skate upright (or rest the boot flat on a safe, stationary ice pad near the barrier).

#### Execution:
1. Press **Record** in the Edge-It app.
2. Leave the skate **completely untouched and motionless** for **300 seconds (5 minutes)**.
3. Press **Stop** and dump telemetry.

#### Analysis & Acceptance Criteria:
* Export CSV (`telemetry.csv`) and graph the `angle` column over time.
* Calculate total drift: $\Delta \theta = \theta(t=300\,\text{s}) - \theta(t=0\,\text{s})$.
* Calculate drift rate: $\text{Drift Rate} = \frac{|\Delta \theta|}{5} \text{ (degrees per minute)}$.
* **Pass Criteria:**
  * Maximum peak-to-peak noise: $\le 0.4^\circ$
  * Total drift after 5 minutes: $\le 1.5^\circ$ ($\le 0.3^\circ/\text{min}$)

---

### Test 3: Steady-State Glide & Centripetal Compensation Test (On-Ice)
**Purpose:** Verify that centrifugal/centripetal acceleration does not corrupt the roll angle during a curved edge.

#### Setup:
* **Skater:** Performs controlled glides.
* **Filmer:** Stands at the barrier filming perpendicular to the skater's trajectory.
* **Geometry:** Draw a clear circle on the ice (e.g., standard hockey face-off circle: Radius $R \approx 4.5\,\text{m}$ to $5.0\,\text{m}$).

```
                             [ Filmer at Barrier ]
                                       │
                                       ▼ (Video Axis)
                      ╭─────────────────────────────────╮
                     │                                   │
                    │               R = 4.5m              │
                    │                  +                  │
                    │           [Center Dot]              │
                     │                                   │
                      ╰───────────[ Skater ]────────────╯
                                   Glide on
                                 One-Foot Edge
```

#### Execution:
1. **Phase A (Flat Baseline):** Skater glides in a straight line on two flat blades ($0^\circ$) for 4 seconds directly across the camera view.
2. **Phase B (Steady Curve):** Skater establishes a sustained, single-foot edge glide along the painted circle line at steady speed ($v \approx 4\,\text{m/s}$) for one full circumference ($8\text{--}10\text{ seconds}$).
   * Skater holds the lean angle as steady as possible.
3. Stop recording and dump telemetry.

#### Theoretical Centripetal Check:
* At $v = 4\,\text{m/s}$ and $R = 4.5\,\text{m}$, the centripetal acceleration is:
  $$a_c = \frac{v^2}{R} = \frac{4^2}{4.5} \approx 3.55\,\text{m/s}^2 \approx 0.36\,g$$
* If the sensor did **not** have gyro fusion and relied solely on accelerometers, it would falsely report an extra tilt of:
  $$\phi_{\text{false}} = \arctan\left(\frac{a_c}{g}\right) = \arctan(0.36) \approx 19.8^\circ!$$
* **Pass Criteria:**
  * When the skater glides flat along a gentle curve, the sensor must report the **geometric lean of the blade relative to ice**, NOT the tilted gravity vector!
  * The roll angle should match visual blade tilt within $\pm 2.0^\circ$ without sudden drifts.

---

### Test 4: Dynamic Edge Transitions & Video Synchronization Test
**Purpose:** Verify that dynamic edge switches (slalom, consecutive outside/inside edges) match the camera frames with zero visible lag ($\le 1\text{--}2\text{ frames}$).

#### Setup:
* **Skater:** Performs a continuous series of alternating one-foot slalom curves:
  $$\text{Outside Edge (+25°)} \longrightarrow \text{Flat (0°)} \longrightarrow \text{Inside Edge (-25°)} \longrightarrow \text{Flat (0°)}$$
* **Filmer:** Tracks the skater smoothly from the boards at 60 fps, zoomed in on the skate boot and blade contact point.

```
       Outside (+25°)                 Outside (+25°)
         ╭──────╮                      ╭──────╮
────────╯        ╰────────────┼───────╯        ╰────────
                    ╰──────╯
                  Inside (-25°)
```

#### Execution:
1. Filmer presses **Record** in the Edge-It app.
2. Before skating away, skater performs a **sharp blade tap** on the ice (creates an instantaneous visual and inertial sync landmark).
3. Skater performs 4 consecutive edge oscillations across the rink.
4. Skater stops with another sharp blade stamp.
5. Filmer presses **Stop** and dumps data.

#### Analysis & Acceptance Criteria:
1. Open the video in the **Edge-It Player Screen**.
2. Frame step to the exact video frame where the blade crosses through the **vertical flat ($0^\circ$)**.
3. Read the HUD needle value.
4. Frame step to the peak lean frame; check that the HUD needle reaches its peak value at the exact same moment.
5. **Pass Criteria:**
   * Synchronization Latency: $\le 33\,\text{ms}$ ($\le 2$ video frames at 60 fps).
   * Edge Flip Detection: The transition from `OUTSIDE` badge to `INSIDE` badge occurs within $\pm 1$ video frame of the blade rolling over its flat.

---

### Test 5: High-G Landing Shock & Vibration Test
**Purpose:** Verify that violent shocks from toe picks, hops, or jump landings do not corrupt the orientation filter or cause angular "snapping".

#### Execution:
1. Skater glides forward on a steady $+15^\circ$ outside edge.
2. Skater performs a vigorous **toe pick vault or small single jump (Waltz jump or Salchow)** landing firmly back on the outside edge.
3. Skater holds the landing edge for 3 seconds.

#### Analysis & Acceptance Criteria:
* Open the exported CSV telemetry.
* Inspect the roll angle during and immediately following the impact spike ($A_z \gg 4g$).
* **Pass Criteria:**
  * **No NaN or Infinity:** The firmware math never breaks down.
  * **No Singularity / Inversion:** The roll angle must not flip $180^\circ$ or jump to $90^\circ$ upon landing.
  * **Recovery Time:** Within $100\,\text{ms}$ (10 samples) post-landing, the angle returns smoothly to the true held edge ($\approx 15^\circ \pm 2^\circ$).

---

## 6. Quantitative Analysis & Formulas (CSV Spreadsheet)

When you tap **Export CSV** in the Edge-It app player, you receive a file with:
`timestamp_ms`, `angle_deg`

### Key Metric Calculations:

1. **Mean Measurement Error ($\mu_{\text{err}}$):**
   $$\mu_{\text{err}} = \frac{1}{N} \sum_{i=1}^{N} (\theta_{\text{sensor}, i} - \theta_{\text{reference}, i})$$

2. **Root Mean Square Error ($\text{RMSE}$):**
   $$\text{RMSE} = \sqrt{\frac{1}{N} \sum_{i=1}^{N} (\theta_{\text{sensor}, i} - \theta_{\text{reference}, i})^2}$$

3. **Peak-to-Peak Noise ($V_{\text{p-p}}$ on flat glide):**
   $$V_{\text{p-p}} = \max(\theta) - \min(\theta) \quad (\text{during steady flat glide})$$

4. **Time Sync Offset ($\Delta t_{\text{sync}}$):**
   $$\Delta t_{\text{sync}} = t_{\text{HUD peak}} - t_{\text{Video peak}}$$

---

## 7. Pass / Fail Engineering Scorecard Matrix

Print or copy this scorecard into your notes when evaluating your test session:

| Test ID | Test Name | Target Parameter | Acceptable Range | Observed Result | Status (PASS / FAIL) |
|---|---|---|---|---|---|
| **T1.1** | Static Flat Zero | Neutral Blade on Level Pad | $\pm 1.0^\circ$ | `_______°` | [ ] PASS  [ ] FAIL |
| **T1.2** | Static Linearity ($\pm 20^\circ$) | Moderate Edge Tilt | $\pm 1.5^\circ$ | `_______°` | [ ] PASS  [ ] FAIL |
| **T1.3** | Static Linearity ($\pm 45^\circ$) | Deep Edge / Extreme Tilt | $\pm 2.5^\circ$ | `_______°` | [ ] PASS  [ ] FAIL |
| **T2.1** | Cold Ice Quiescent Drift | 5-Minute Motionless on Ice | $\le 1.5^\circ$ total | `_______°` | [ ] PASS  [ ] FAIL |
| **T2.2** | Stationary Noise | Flat Glide Jitter (RMS) | $\le 0.4^\circ$ | `_______°` | [ ] PASS  [ ] FAIL |
| **T3.1** | Centripetal Rejection | Continuous Circle Glide | No inward drift ($< 2.5^\circ$) | `_______°` | [ ] PASS  [ ] FAIL |
| **T4.1** | Dynamic Video Sync | Slalom Edge Reversal | $\le 33\,\text{ms}$ ($\le 2$ frames) | `_______ ms` | [ ] PASS  [ ] FAIL |
| **T4.2** | Zero-Crossing Accuracy | Flat Transition Timing | $\pm 1$ video frame | `_______ frames` | [ ] PASS  [ ] FAIL |
| **T5.1** | High-G Shock Recovery | Jump Landing Edge Recovery | $< 100\,\text{ms}$ post-shock | `_______ ms` | [ ] PASS  [ ] FAIL |
| **T5.2** | Filter Stability | Landing Impact ($> 4g$) | Zero angle divergence / flips | `Stable / Unstable` | [ ] PASS  [ ] FAIL |

---

## 8. Troubleshooting & Calibration Tuning Playbook

If a test fails, use this engineering guide to diagnose and fix the issue:

### Issue A: Measured angle drifts gradually over 2–3 minutes (Fails T2.1)
* **Root Cause:** Gyro bias was calibrated when the board was warm ($+20^\circ\text{C}$), but operated in cold ice ($0^\circ\text{C}$).
* **Remedy:** Ensure the 10-minute cold soak is observed. Perform the `CALIBRATE` command while the skate is already cold on the ice.

### Issue B: Leaning angle feels "sluggish" or lags behind rapid foot twizzles (Fails T4.1)
* **Root Cause:** Madgwick filter gain $\beta$ is tuned too low, or sampling frequency is drifting.
* **Remedy:** Increase Madgwick $\beta$ from `0.12f` to `0.18f` in `edge_firmware.ino` to give more immediate weighting to the high-speed gyroscope readings.

### Issue C: During fast circles, the angle gradually creeps inward (Fails T3.1)
* **Root Cause:** Madgwick filter gain $\beta$ is tuned too high, allowing centripetal acceleration to pull the gravity vector.
* **Remedy:** Reduce Madgwick $\beta$ from `0.12f` down to `0.08f`–`0.10f`.

### Issue D: Landing from a jump causes the angle gauge to "jump" or glitch (Fails T5.2)
* **Root Cause:** Accelerometer raw measurement clipped ($\pm 4g$ range exceeded) or physical enclosure slipped on the blade.
* **Remedy:** 
  1. Check mechanical clamping tighteners.
  2. In firmware `init()`, configure the LSM6DS3 accelerometer full-scale range to $\pm 16g$ (`imu.settings.accelRange = 16;`) so high-impact jump landings do not clip.

