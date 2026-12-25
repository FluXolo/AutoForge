# AutoForge v3.2.0 — Zero-Touch "Set & Forget" Edition

Built in Rust by **Fluxolo** ([`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge)). Upgrades seamlessly over `v3.1.0` / `v3.0.0` / `v2.x` without uninstalling.

## What's New in v3.2.0

### 1. Zero-Touch "Set & Forget" Spare-Phone Wireless
- **1-Tap "Enable Set & Forget" Quick Setup:** On either your Main Phone (pocket) or Spare Phone (stays permanently in the car), one tap requests every required permission, configures all recommended zero-touch settings, protects background standby from battery killers, and arms Auto-Pilot immediately.
- **Encrypted BLE Auto-Pilot Beacon (Zero Classic Bluetooth Pairing Needed):**
  - Spare Phone advertises a lightweight 16-bit BLE Service UUID (`0xAF01`) carrying only a 4-byte SHA-256 PIN tag + random nonce (zero plaintext Wi-Fi credentials ever hit the air) and serves the Wi-Fi credentials encrypted with **AES-256-GCM** over GATT.
  - Main Phone registers an **OS-offloaded hardware-filtered BLE scan** (`PendingIntent`) that survives reboots and process kills with negligible battery draw — automatically waking your locked pocket phone the instant you get in the car, even when Classic Bluetooth is busy with car hands-free audio!
- **Car-Power & Boot Auto-Wake (`CarWakeReceiver`):**
  - Spare Phone automatically starts Auto-Pilot (Hotspot + BLE Beacon + Reverse Bridge) and probes USB the moment your car's ignition powers the USB port (`ACTION_POWER_CONNECTED` / `BOOT_COMPLETED`).
  - When you turn off the car (`ACTION_POWER_DISCONNECTED`), a 15-second grace period absorbs engine-crank dips before cleanly sleeping Auto-Pilot and restoring brightness.
  - Main Phone automatically shuts down Android Auto's head unit server via Shizuku after you leave the car.

### 2. Zero-Lag Adaptive 5 GHz Wi-Fi & Low-Latency Locks
- **Adaptive Wi-Fi Band Selection (`Auto 5 GHz` / `5 GHz` / `2.4 GHz`):** Prefers 5 GHz on Wi-Fi Direct / SoftAP to avoid 2.4 GHz Bluetooth audio interference, with automatic 2.4 GHz fallback for older spare phones, and displays the active Wi-Fi band & link speed live.
- **Low-Latency Wi-Fi Locks & Socket Tuning:** Acquires `WIFI_MODE_FULL_LOW_LATENCY` locks on both phones during wireless sessions (eliminating Wi-Fi powersave beacon jitter) plus `IPTOS_LOWDELAY` + 256 KiB TCP buffers.

### 3. Live Pre-Flight Cockpit Checklist & Paired Log Export
- **Live Pre-Flight Checklist:** Collapsible green/amber/red status card on both **Home** and **Wireless Relay** showing USB Car Link, Shizuku, Android Auto Server (`5277`), Unrestricted Battery, Bluetooth/BLE Beacon, 5 GHz Wi-Fi, and Set & Forget status — each with a 1-tap fix button.
- **Paired Role-Tagged Log Exports:** Exported archives are named `AutoForge-logs-MAIN-<Model>-<timestamp>.zip` / `AutoForge-logs-SPARE-<Model>-<timestamp>.zip` and automatically include a live `preflight-summary.log` snapshot (with matching PIN digest prefix, never raw PIN).

## Downloads
- **`AutoForge-v3.2.0-universal.apk`** — Works on all Android devices (recommended).
- **`AutoForge-v3.2.0-arm64-v8a.apk`** — Smaller build for modern 64-bit ARM phones.
- **`AutoForge-v3.2.0-x86_64.apk`** — For x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
