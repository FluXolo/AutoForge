# AutoForge v3.4.0 — Marathon Stability & Zero-Friction Edition

Built in Rust by **Fluxolo** ([`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge)). Upgrades seamlessly in place over `v3.3.0` / `v3.2.0` / `v3.1.0` without uninstalling.

## What's Fixed & Upgraded in v3.4.0

### 1. Fixed the ~1-Hour Sudden Cutoff (Marathon Drive Stability)
- **Eliminated the `requestKeyFrame()` IDR storm (`car_session.rs`, `qd.rs`, `CarVideoEncoder.kt`):** Added a strict `1.5s` cooldown across Rust and Kotlin so a momentary USB hiccup can never fire 60+ consecutive `CCodec` sync-frame requests that flood and lock up car head-unit decoders.
- **Constant Bitrate (CBR) + Exact Car-Matched Bitrate (`CarVideoEncoder.kt`, `car_session.rs`):** Prefers `BITRATE_MODE_CBR` (with automatic VBR fallback) at 100% of the car's requested bitrate (e.g., `3.8 Mbps` on Geely Emgrand instead of 9.4 Mbps / 157 KB VBR spikes), plus automatic codec recovery if a hardware encoder error occurs mid-drive.
- **Control-Frame Priority Queue (`qd.rs`):** `HEARTBEAT`, `WHITELIST_ON`, `BT_RESULT`, and `VIDEO_CTRL` now jump ahead of queued video frames so car heartbeats are never starved during complex map bursts; raised video queue headroom from `4` → `8` items and cable push-lag threshold from `80 ms` → `250 ms`.
- **Self-Healing USB Recovery (`UsbLinkForegroundService.kt`, `link_policy.rs`):** Cut first QDLink reconnect backoff from `6s` → `1.5s`, and added active `1.5s` USB accessory re-probe during the 30-second detach grace window so head-unit USB resets recover automatically even when the phone screen is locked.

### 2. Zero-Friction Seamless Driving & Faster Shizuku
- **Zero-Flash Invisible USB Launch (`UsbAttachTrampolineActivity`):** Plugging into your car no longer flashes `MainActivity` over your current app or covers Android Auto Settings during Shizuku tap-start.
- **3× Faster & Smarter Shizuku Tap-Start (`HeadUnitAutoStart.kt`, `head_unit_ui.rs`):**
  - Uses `uiautomator dump --compressed`, fixes cold `binder haven't been received` retries, and automatically backs out of stuck AA sub-screens (`Developer settings`, `Application Mode`, `Audio Codec`).
  - **Non-intrusive Bluetooth pre-warm:** Defers foreground UI tapping if you are actively using another app (like WhatsApp) and starts right when you plug in USB.
  - **3-minute default keep-warm delay:** Keeps Android Auto's Head Unit Server ready across brief stops/replugs while still auto-stopping after you park and walk away.

### 3. Unified Main Phone & True Set-and-Forget Spare Phone
- **Hybrid Wired + Wireless Standby:** Main Phone in wired mode can now also auto-accept your Spare Phone over BLE whenever no cable is plugged in (wired USB always wins automatically).
- **Android 11+ Persisted Charging Wake (`DonglePowerWakeJobService`):** Uses `JobScheduler` (`setRequiresCharging(true)`) + dynamic power broadcasts to reliably wake a Spare Phone when car ignition turns on USB power (bypassing Android 8+ manifest broadcast limits).
- **Single-Packet BLE GATT Handoff (`MTU 512` + 6s watchdog)** and smart driveway Wi-Fi checking so home Wi-Fi never delays Auto-Pilot.

### 4. Redesigned Automotive App Icon & 95% Less Disk I/O
- **Brand-new AutoForge Icon:** Deep obsidian cockpit gradient with a crimson-to-ember tachometer halo, brushed silver navigation chevron, molten forge core, and clean Material You monochrome icon + matching status-bar icon.
- **>95% less background flash writes:** Gated noisy per-second AA/QDLink heartbeats and Android framework logcat chatter behind Verbose Logging, keeping the phone cooler on multi-hour drives (~150 KB/hr instead of 4 MB/hr).

## Downloads
- **`AutoForge-v3.4.0-universal.apk`** — Works on all Android devices (recommended).
- **`AutoForge-v3.4.0-arm64-v8a.apk`** — Smaller build for modern 64-bit ARM phones.
- **`AutoForge-v3.4.0-x86_64.apk`** — For x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
