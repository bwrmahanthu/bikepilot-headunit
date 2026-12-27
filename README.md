# BikePilot Headunit

A motorcycle-focused Android Auto headunit and real-time OBD-II telemetry dashboard (`com.bikepilot.headunit`), built on top of [Open Headunit](https://github.com/andreknieriem/open-headunit).



> **Download Latest Debug APK:** [bikepilot-headunit-debug.apk](https://github.com/bwrmahanthu/bikepilot-headunit/releases/download/latest-debug/bikepilot-headunit-debug.apk)  
> Signed consistently across releases — install updates in-place (`adb install -r`) to preserve odometer, trips, fuel calibration, and settings.

---

## Screenshots

### Dark Mode
| Dashboard (Split-Screen AA) | Cluster |
| :---: | :---: |
| ![Dashboard Dark Mode](docs/screenshots/dashboard-dark.png) | ![Cluster Dark Mode](docs/screenshots/cluster-dark.png) |

| Diagnostics | Tachometer Style Picker (10 Designs) |
| :---: | :---: |
| ![Diagnostics Dark Mode](docs/screenshots/diagnostics-dark.png) | ![Tachometer Style Picker](docs/screenshots/tachometer-picker.png) |

| Settings (Dark) | Settings (Light) |
| :---: | :---: |
| ![Settings Dark Mode](docs/screenshots/settings-dark.png) | ![Settings Light Mode](docs/screenshots/settings-light.png) |

### Light Mode
| Cluster (Light) | Telemetry Sparklines (Light) |
| :---: | :---: |
| ![Cluster Light Mode](docs/screenshots/cluster-light.png) | ![Telemetry Light Mode](docs/screenshots/telemetry-light.png) |

---

## Features

### 8-Tab Landscape Interface
Ordered for quick riding access with an icon-only bottom navigation bar:

1. **Dashboard** — Split-screen cockpit (~40% live bike telemetry / ~60% embedded Android Auto maps) with RPM bar, speed, customizable Gear/PID slot, ride score (out of 10), unified `ODO | TRIP | BATT | THR` strip, engine temp, avg fuel, range, and optional compact ECO bar.
2. **Cluster** — Fullscreen minimalist motorcycle gauge cluster with curved segmented RPM tachometer, optional 10-LED motorsport shift-lights strip, giant speed readout, customizable Gear/PID slot, optional ECO bar, odometer, Trip 1, throttle, battery, engine temp, avg fuel, and instant fuel.
3. **Navigation** — Fullscreen embedded Android Auto projection with fit/fill toggle and split-view return chip.
4. **Advanced Cluster** — Live grid of user-selectable ECU PIDs (`STFT`, `LTFT`, ignition timing, MAP, MAF, barometric altitude, engine run time, lambda/AFR, O₂ voltage, EVAP purge, injector timing, DTC-clear history, and more), plus an engine health verdict card and climb/slope readout.
5. **Telemetry** — Real-time sparkline charts (`RPM`, `Speed`, `Engine Temp`, `Throttle`) paused automatically when hidden to save CPU/RAM, acceleration timers (`0–60`, `0–100`, `40–80`), elevation/slope, optional lean angle sensor, and ride history.
6. **Media** — Compact playback control tab.
7. **Diagnostics** — Read/clear stored & pending DTCs, freeze-frame data, MIL status, live fuel-trim health badge (`OK` / `LEAN` / `RICH` / `AIR LEAK`), and battery cranking dip test (`< 9.6 V` warning).
8. **Settings** — Vehicle profile, speedometer calibration (scale & offset), throttle calibration (min/max TPS), fill-up fuel calibration, gear ratio learning, OBD-II protocol & adapter picker, tachometer & accent color picker, Advanced Cluster PID selector, ECO bar toggles, Dark/Light mode, lean-angle toggle, and ride log export.

---

### Tachometers & Visual Customization
- **10 Tachometer Styles** (selectable independently for **Cluster**, **Dashboard**, or **Both** with live preview): `OLED Blades`, `Plasma`, `MotoGP LED`, `Twin Rail`, `Aero Sweep`, `KTM Slash`, `BMW M`, `Panigale`, `Matrix LED`, `AMG Hyper`.
- **6 Accent Colors:** `Auto`, `RE Amber`, `Racing Red`, `Ice Cyan`, `Stealth White`, `Acid Green`.
- **Standalone 10-LED Top Shift Lights Strip** on Cluster (toggleable).
- **Dynamic Cold Redline** — Temporarily lowers amber/redline while engine coolant is cold (`< 65°C`).
- **Dark & Light Mode** — Full high-contrast Light Mode palette with minimal capsule toggle switches.

### Hardware Button Shortcuts
- **Volume Up / Down** — Cycle next / previous tab (suppresses the system volume popup while inside the app).
- **Volume Down (hold 3 s)** — Toggle Dark / Light Mode.
- **Volume Up (hold 3 s)** — Trigger OBD-II reconnect.

### OBD-II Telemetry & Engine Analytics
- **Fast ELM327 Polling** — Adaptive tab-aware polling with optional single-frame CAN reply hints (`01XX1`, auto-fallback), precompiled parsers, and reusable I/O buffers.
- **Gear Estimation** — Matches fresh back-to-back `RPM + Speed` pairs against vehicle ratios (default Scram 411: `[142.0, 89.3, 69.5, 57.1, 48.7]`), holds the last engaged gear during clutch-in dips while rolling, and shows `N` only at `0 km/h`.
- **Customizable Gear Slots** — Tap the Gear tile on either **Dashboard** or **Cluster** to replace it with any **Advanced Cluster** PID (e.g. `STFT`, `LTFT`, `INST FUEL`, `ALT`, `TIMING`, `MAP`), or leave it empty as a minimal `+` button. Assigned PIDs are always kept polled.
- **Physics-Based Economy Analyzer & Hints** — Tracks fuel vs baseline, RPM/gear band, aero drag, throttle/load/lambda enrichment, and thermal/trim health, showing live hints including `ENG BRK`, `COASTING`, `SHIFT UP`, `LUGGING`, `COLD REV`, `RICH LOAD`, `HARD BRK`, `OPTIMAL`, and `CRUISING`. Separate toggles let you hide the ECO bar on Dashboard and/or Cluster.
- **Persistent Stats** — Atomic batched `SharedPreferences` saves for odometer, Trip 1, Trip 2, fuel used, and average fuel. Resetting Trip 1 preserves average fuel.
- **Ride Data Export** — Export ride telemetry as **CSV** and **JSON** for analysis or tuning.

### Android Auto Projection
- Supports **Wireless (Wi-Fi Direct / Native / Headunit Server)**, **Wired USB-OTG**, and **Self-Mode**.
- Honors Open Headunit's **`SurfaceView` / `TextureView`** renderer setting inside the embedded Dashboard and Navigation host:
  - **`SurfaceView` (`DIRECT_DISPLAY`)** bypasses GPU compositing via hardware overlay — tested on Realme C20 (Helio G35) jumping from `11–22 fps` on `TextureView` to **`48–51 fps`**, `0` dropped frames, and ~50% lower app CPU.
  - **`TextureView`** keeps rounded corners on split-screen Dashboard.

---

## Performance Tips (Low-RAM Headunits)
- **Disconnect home Wi-Fi** while using Wi-Fi Direct Android Auto to prevent 2.4 GHz radio time-slicing (`NoA` stalls).
- **Use `SurfaceView`** in Settings for the smoothest map dragging and lowest touch latency (relaunch the app after switching).
- **Keep Lean Angle OFF** in Settings unless you need it to save battery.
- **Use ISO 15765-4 CAN 11/500** (protocol `6`) for fastest OBD-II response on modern bikes like the Scram 411.

---

## Building & CI
All APK builds and bike unit tests run automatically on **GitHub Actions** ([`.github/workflows/build-debug-apk.yml`](.github/workflows/build-debug-apk.yml)) on pushes to `main`:
- Runs `:app:testGithubDebugUnitTest --tests "com.andrerinas.openheadunit.bike.*"`.
- Signs the debug APK with the repository secret `DEBUG_KEYSTORE_BASE64` so every build upgrades in-place without losing saved bike data.
- Publishes the latest APK to the `latest-debug` GitHub Release.

To upgrade an existing install while preserving saved data:
```bash
adb install -r bikepilot-headunit-debug.apk
```

### Key Code Structure
```text
app/src/main/java/com/andrerinas/openheadunit/bike/
├── aa/       # Embedded AA controller (SurfaceView/TextureView), touch overlay, host state
├── model/    # Data models, gear/fuel calculations, EconomyAnalyzer, DTC dictionary
├── obd/      # ELM327 Bluetooth source, protocol parser, repository, CSV/JSON logger, IMU
└── ui/       # BikeDashboardActivity, TachometerRenderer (10 styles), ShiftLights, EcoIndicator, theme helper
```

---

## Credits & License
Based on [Open Headunit](https://github.com/andreknieriem/open-headunit) (a revived fork of Michael Reid's original [headunit](https://github.com/mikereidis/headunit) project).  
Licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).
