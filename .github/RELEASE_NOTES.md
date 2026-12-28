## AutoForge v3.6.0 — Lossless Audio Router, OBD-II Telemetry, Native Wireless AA Dongle, Car Profiles & Drive Health Edition

Made by **Fluxolo** · [`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge) · Upgrades cleanly in place over `v3.5.0` and earlier (`io.github.fluxolo.rustaabridge`).

### 1. Shizuku Lossless Car Audio Router (48 kHz 16-bit Stereo PCM)
- **Shell-Free `app_process` Shizuku `AudioPolicy` Worker (`ShizukuAudioRouterWorker`):** Captures phone media apps (Spotify, YouTube Music, Anghami, Waze, Maps) at fixed full-scale 48 kHz 16-bit stereo PCM (`1,536 kbps` uncompressed) with automatic `RULE_EXCLUDE_UID` feedback prevention and triple crash-safety (stdin EOF watchdog + loopback socket EOF + `AudioService` death cleanup so phone audio is never stranded).
- **Pinned Low-Latency Output + Direct AA 48 kHz PCM Route:** Adds `Lossless 48 kHz Stereo PCM` to Settings › Audio & Lossless Routing so both Google Android Auto and BetterAuto App negotiate uncompressed `CODEC_AUDIO_PCM` over `PERFORMANCE_MODE_LOW_LATENCY` `AudioTrack` pinned to USB Audio / AUX / Car Bluetooth A2DP.

### 2. OBD-II Bluetooth Live Telemetry & Fault Code Reader (Rust `bridge-core::obd2`)
- **Pure Rust ELM327 Engine:** Parses SAE J1979 Mode 01 PIDs (RPM, Speed, Coolant Temp, MAP/Baro → Turbo Boost PSI/kPa, Throttle, Engine Load, STFT & LTFT Fuel Trim, Control Module Voltage + `ATRV` fallback, Intake Temp, Fuel Tank Level, Oil Temp, MIL status), handles 11-bit CAN headers (`7E8...`) and ISO-TP multi-frame Mode 03/07 DTC decoding (65+ built-in SAE J2012 descriptions), and validates Mode 04 clear ACKs.
- **3 Live Surfaces:** Full **OBD-II Telemetry** phone screen (with Demo Mode + safety-gated Clear Fault Codes confirmation), live gauges inside **BetterAuto Cockpit → Vitals**, and an optional zero-touch-blocking compact telemetry pill over **Android Auto** (`RPM · Coolant · Boost · Volts`).

### 3. Hardware Native Wireless Android Auto RFCOMM Responder on Spare Phone (Rust `aa-proto::wireless_rfcomm`)
- **Emulates a Real AAWireless / MA1 Hardware Dongle:** Spare Phone (`Car Dongle`) now advertises the official Wireless Android Auto Bluetooth RFCOMM service (`4de17a00-52cb-11e6-bdf4-0800200c9a66`), completes the full `aap_protobuf.aaw` Wi-Fi bootstrap handshake (`WifiVersion` / `WifiStart` / `WifiInfo` / `WifiPing`), and accepts incoming TCP connections on port `5288` spliced at wire speed into `AaSession`.
- **Zero Companion App Needed on Phone:** Pair any Android phone (your main phone, standalone BetterAuto, or a passenger's phone) to the Spare Phone over standard Bluetooth and connect wirelessly via Android's native Wireless AA stack!

### 4. Per-Car Profiles & Auto-Brightness Curve (Rust `aa-proto::night_mode` + `bridge-core::settings`)
- **19-Key Per-Car Profiles Screen:** Save, inspect, apply, and auto-bind complete car profiles (bitrate, FPS, DPI, lossless audio, BetterAuto/AA mode, night mode, auto-dimming curve) to each car's USB ID and/or Bluetooth MAC fingerprint.
- **Solar + Ambient Light Auto-Brightness Curve:** Combines Astronomical Almanac solar elevation with a Schmitt-trigger ambient light sensor (`2.5×` lux hysteresis + 4-second temporal hold) so tunnels, garages, and dusk smoothly flip Android Auto & BetterAuto Cockpit mid-drive without flickering, plus a gentle anti-glare night dimming scrim.

### 5. Built-in One-Tap Drive Health Report (Rust `bridge-core::drive_health`)
- **Post-Drive Home Badge & Full Report Sheet:** Automatically tracks uptime, exact frame drop rate, Welford bitrate stability %, average FPS, keyframes, AA/USB/audio recoveries, and peak battery temperature / thermal headroom during every drive with zero extra threads, grades each drive (`A+` to `D`) with an actionable tip, stores the last 15 drives, and supports 1-tap text sharing.

### Downloads
- **`AutoForge-v3.6.0-arm64-v8a.apk`** — recommended for modern 64-bit ARM Android phones (Samsung Galaxy, Lenovo K14 Plus, Pixel, Xiaomi, OnePlus).
- **`AutoForge-v3.6.0-universal.apk`** — works on every ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **`AutoForge-v3.6.0-x86_64.apk`** — for x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
