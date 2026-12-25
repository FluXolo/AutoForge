# AutoForge v3.0.0

Formerly **rustAAbridge** (`FluXolo/AutoForge`). Built by **Fluxolo** with a Rust core (`aa-proto`, `carlink-proto`, `bridge-core`, `aabridge-jni`) and the new **Crimson Carbon Cockpit** Android UI (`io.github.fluxolo.rustaabridge` — installs directly over v2.x releases without uninstalling).

## What's New

### Reliability & Log-Proven Bug Fixes
Fixed all root causes identified from real **Geely Emgrand (`Neusoft/QDriveLink`, `1760×720 @ 60fps`)** field logs where disconnects locked up until a car restart:
- **Eliminated Duplicate USB Attach Race:** Deduplicated back-to-back `USB_ACCESSORY_ATTACHED` intents in both `MainActivity` and `UsbLinkForegroundService` so `/dev/usb_accessory` is never opened twice (`os error 19`).
- **Fixed Leaked `/dev/usb_accessory` File Descriptor:** Switched cable I/O to ART-owned `FileInputStream`/`FileOutputStream` (`carSessionStartCableIo`) with an `on_close_io` hook in Rust so `close()` cleanly unblocks kernel `f_accessory.c` reads/writes instead of stalling on `os error 5` / `watchdog: no CAR_INFO after 12s`.
- **Clean Soft-Close & Video Backpressure:** Capped queued video frames (`MAX_QUEUED_VIDEO_FRAMES = 4`) while preserving control frames and sending `VIDEO_CTRL PlayStatus=0` on stop so the head unit resets cleanly without needing a reboot.
- **Car-Matched Auto Bitrate (Fixes Mid-Drive Write Stalls):** Default bitrate is now `0` (**Auto**), matching `115%` of the car's requested bitrate clamped to `3.5–6.0 Mbps` (e.g., `3.80 Mbps → 4.37 Mbps` on Geely Emgrand) to stop 10-second write stalls.
- **1-Tap "Force Reset Car Link":** New recovery action on Home cancels pending reconnects and resets the USB/wireless transport immediately.
- **Stopped Automatic Wireless Searching:** Wireless scanning is now gated behind an explicit **OFF-by-default** toggle (`Auto-search for wireless cars`) so USB-only cars stop searching in the background.
- **Background Stability:** Avoided requesting microphone FGS type for background QDLink/Pocket/Pre-warm starts, attached JVM thread when dropping JNI `GlobalRef`s, and added IPv4+IPv6 loopback probing for port `5277`.

### Shizuku Automation & Quick Settings
- **Fixed Shizuku `uid=2000` Block:** Removed the old `uid != 0` gate in `HeadUnitAutoStart`. Now runs `am start-foreground-service -W` (with clean fallbacks) and `am stop-service -n ... || am force-stop ...` directly via Shizuku before ever falling back to UI tapping.
- **1-Tap Head Unit Server Card on Home:** Start, Stop, or Open Android Auto's head unit server with a single tap.
- **Quick Settings Tile (`AA Server`):** Toggle Android Auto's head unit server directly from your notification shade.
- **Pre-Warm AA on Car Bluetooth:** Optional setting silently starts Android Auto's server via Shizuku when your car's Bluetooth connects (without launching wireless Wi-Fi scans).

### Auto-Pilot Spare-Phone Wireless
- **Zero-Touch Dual-Phone Relay (`RAA_REV1` + SHA-256 PIN):** Pairs a **Main Phone** (in your pocket) with an old **Spare Phone** (left plugged into the car USB port) over Bluetooth RFCOMM handoff + `LocalOnlyHotspot` (with `WifiP2pManager` fallback).
- **Keeps 4G/5G Mobile Data Active:** Connects via `WifiNetworkSpecifier` without `NET_CAPABILITY_INTERNET` so your Main Phone keeps full cellular data while streaming Android Auto.
- **Spare-Phone Kiosk Dimming & Samsung Routines Guide:** Dims the spare phone display during streaming to reduce heat, and includes an in-app **Samsung Modes & Routines** setup guide.

### Crimson Carbon Cockpit UI & Organization
- **Redesigned Visual Identity:** Carbon-black surfaces, forged-crimson glow, animated **36-tick tachometer ring**, pulsing radar wave, glass-bordered cards, and new **AutoForge** vector emblem.
- **Categorized Settings:** Reorganized into **Connection & Wireless**, **Android Auto & Driving**, **Display & Convenience**, **Advanced** (guarded with warning dialog + Reset), and **App & Support**.
- **Origins of the Forge:** Credits **JObersi10** (`CarAALink`), **Ali Morgan (`alimorgaan`)**, **Eyad (`Trabiz0`)**, and **Fluxolo** (long-press the wordmark or tap About 7 times). Zero ads, zero donation links, zero tracking.

## Geely Emgrand Luxury 2027 (Egypt) Hardware Dongle Guide

The 2027 Geely Emgrand Luxury trim in Egypt provides **wired Apple CarPlay + wired QDLink** with no built-in car Wi-Fi:
- **Recommended Dongles (convert wired CarPlay → wireless Android Auto):** CarlinKit 4.0 (`CPC200-CP2A`), Ottocast U2-X Pro, or full CarPlay AI Boxes (CarlinKit Tbox Plus/Ultra, Ottocast OttoAibox P3).
- **Do NOT buy:** WIZCAR T01 (CarbitLink-only, incompatible with QDLink), CarlinKit 5.0 / 2air / AAWireless / Motorola MA1 (require factory wired AA), CarlinKit 3.0 (CarPlay-only).
- **Free Alternative:** Use AutoForge's **Auto-Pilot Spare-Phone Wireless** mode with any old Android 10+ spare phone left in the console.

## Downloads

- **`AutoForge-v3.0.0-universal.apk`** — Universal APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`); works on all supported Android devices.
- **`AutoForge-v3.0.0-arm64-v8a.apk`** — Smaller build for 64-bit ARM (`v8a`) phones.
- **`AutoForge-v3.0.0-x86_64.apk`** — Smaller build for 64-bit x86 (`x64`) devices/emulators.
- **`SHA256SUMS.txt`** — SHA-256 checksums for verification.

> Upgrades in place over `rustAAbridge v2.x` (`io.github.fluxolo.rustaabridge`).
