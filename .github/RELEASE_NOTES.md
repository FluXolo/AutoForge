# AutoForge v3.3.0 — True Zero-Recode Hardware Dongle Edition

Built in Rust by **Fluxolo** ([`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge)). Upgrades seamlessly over `v3.2.0` / `v3.1.0` / `v3.0.0` without uninstalling.

## What's Fixed & Upgraded in v3.3.0 (Proven Directly From Paired `SM-S947B` + `Lenovo K14 Plus` Logs)

### 1. True Zero-Recode Hardware Dongle Mode (No Screen Mirroring!)
- **Eliminates double transcoding on budget spare phones:** In `CAR_DONGLE` mode, **Zero-Recode Direct H.264 Passthrough** is now **ON by default**. AutoForge no longer creates a VirtualDisplay, `AaVideoDecoder`, or `CarVideoEncoder` (which triggered `OMX.sprd.h264.encoder error -22` and 15–21 FPS lag on Unisoc/budget spare phones).
- **Wire-speed forwarding:** Your Main Phone encodes Android Auto **once** on its flagship hardware encoder; the Spare Phone acts strictly as a pure Rust Wi-Fi → USB QDLink packet forwarder (`< 1 ms` processing, ~1% CPU).
- **Smart 720p (`1280×720 @ 60fps`) Auto-Matching for Dongle Mode:** Matches 720p car screens (such as the Geely Emgrand `1760×720`) 1:1 while cutting Wi-Fi bandwidth by **2.25×** (`~2.5–3.8 Mbps` instead of `6–12 Mbps`), eliminating 2.4 GHz bufferbloat.

### 2. Complete Elimination of 2.4 GHz Radio Collision Storms (820 ms Ping → Wired-Like Latency)
- **Full radio silence once streaming:**
  - On the **Spare Phone**, connecting via Classic Hotspot Relay immediately shuts down any competing `LocalOnlyHotspot`, 100ms BLE beacon, and Classic BT RFCOMM retry loop (`pauseForClassicRelay`) while keeping the `WIFI_MODE_FULL_LOW_LATENCY` lock active — dedicating 100% of a 2.4 GHz single-antenna chip to Android Auto video.
  - On **Auto-Pilot Reverse Bridge**, BLE advertising automatically stops the instant the Main Phone connects (and re-arms only on disconnect).
  - On the **Main Phone**, both active BLE scanning and OS background BLE `PendingIntent` wakeups are immediately silenced the moment a client connects (eliminating the 300ms BroadcastReceiver storm during drives) and automatically re-armed after disconnecting.
- **2.4 GHz-friendly startup order:** On 2.4 GHz-only spare phones already on Wi-Fi, AutoForge checks Classic Hotspot Relay first before starting a competing `LocalOnlyHotspot`.

### 3. Zero-Drop Tunnel Recovery & Cleanup
- **`ReverseRelayBridge` 2.0s standby grace (`relay.rs`):** Waits up to 2.0s for a reconnecting Main Phone standby tunnel instead of closing local AA connections with `version read: failed to fill whole buffer`.
- **Fast 3-attempt relay failover & clean `CAR_DONGLE` retry (`CarSession.kt`):** Fails over between Auto-Pilot and Hotspot Relay in ~3s instead of stalling for 16s, and never polls the Spare Phone's own local port `5277`.
- **Full AutoForge identity:** Updated AA Service Discovery head-unit identity from legacy `rustAAbridge` to `AutoForge`.

## Downloads
- **`AutoForge-v3.3.0-universal.apk`** — Works on all Android devices (recommended).
- **`AutoForge-v3.3.0-arm64-v8a.apk`** — Smaller build for modern 64-bit ARM phones.
- **`AutoForge-v3.3.0-x86_64.apk`** — For x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
