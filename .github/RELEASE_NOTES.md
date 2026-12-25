# AutoForge v3.1.0 — Extreme Reliability & Wireless Overhaul

Built by **Fluxolo** on a hardened Rust core (`aa-proto`, `carlink-proto`, `bridge-core`, `aabridge-jni`) and the **Crimson Carbon Cockpit** Android UI (`io.github.fluxolo.rustaabridge` — installs directly over v2.x/v3.0.0 without uninstalling).

## What's Fixed (Proven from v3.0.0 Field Logs)

### Single-Device USB Reliability & Zero-Stutter Video
- **Active USB Car Detection (`Connect Car (USB)` + Auto-Probe):** `MainActivity` now actively checks `UsbManager.accessoryList` on launch/resume/re-open and requests USB permission automatically — fixing cases where Android did not re-fire `ACTION_USB_ACCESSORY_ATTACHED` (e.g., plugging in before opening AutoForge, switching out of Pocket mode, or after a reset). Added a 1-tap **Connect Car (USB)** button on Home.
- **Fixed Quick Replug Lockout:** `USB_ACCESSORY_DETACHED` now immediately closes the dead session and clears the duplicate-attach cache so unplugging and replugging within seconds always reconnects cleanly.
- **Zero-Allocation Persistent JNI Thread Attachment:** Switched USB cable I/O threads (`JniUsbReader`/`JniUsbWriter`) to `attach_current_thread_permanently()` so 60 fps USB streaming no longer creates/destroys 120+ ART thread peers per second.
- **Linux `f_accessory.c` Hardening:** Retries USB 2.0 Zero-Length Packets (`n == 0`) instead of treating them as EOF, chunks USB writes to `<= 16 KiB` (`BULK_BUFFER_SIZE`) for older spare-phone kernels, and logs real Java `IOException` causes.
- **GOP-Clean Backpressure & Working Soft-Close:** Fixed `QdTransport::stop()` so `VIDEO_CTRL PlayStatus=0` is actually transmitted to the head unit before closing the link, and upgraded backpressure to flush stale frames cleanly and wait for a fresh SPS/PPS+IDR so the car decoder never renders corrupted P-frames or pixelation.

### Spare-Phone + Main-Phone Wireless Overhaul (Auto-Pilot + Classic Hotspot Relay)
- **Eliminated `Address already in use (os error 98)`:** Both `RelayHost::stop()` and `ReverseRelayBridge::stop()` now wake and join their listener threads before returning — verified with 25× back-to-back zero-delay restart stress tests.
- **Fixed Lazy AA Open & Infinite Reconnects in Auto-Pilot (`RAA_REV1`):** The Main Phone no longer opens `127.0.0.1:5277` prematurely while sitting idle (which caused AA's server to time out). It now maintains a `PING`/`PONG` standby tunnel, lazily opens AA the instant the car connects (`OPEN`/`RDY\0`), and auto-replenishes after every session.
- **Background-Proof Auto-Pilot Wi-Fi & BT Handoff:**
  - Uses Insecure RFCOMM + 256-bit SHA-256 PIN verification (with Secure RFCOMM fallback) so paired phones connect cleanly even with the screen off.
  - Prioritizes SoftAP/Hotspot interfaces (`swlan*`/`ap*`/`p2p*`) over home `wlan0` and sends all candidate IPs.
  - Uses Shizuku `cmd wifi connect-network` first on the Main Phone (zero popup even when locked in your pocket!) while keeping 4G/5G cellular active, falling back to `WifiNetworkSpecifier`.
- **Bulletproof Classic Hotspot Relay Discovery:** Scans all `TRANSPORT_WIFI` networks (`dhcpServerAddress`, default gateways, inferred `.1` subnet gateways, and common Android hotspot subnets), ignores `EINTR` (`os error 4`), and adds a **direct TCP `RAA_PRB1` fallback probe** when hotspot firewalls drop UDP broadcasts.
- **Live Wireless Diagnostics & Manual Controls:** Main Phone displays its active Hotspot/Wi-Fi IP(s), Spare Phone adds an optional **Manual Main Phone IP** override and a **1-Tap Start/Stop Auto-Pilot Now** test button, and fixed the `"Main Phone Bluetooth: %1$s"` label bug.

### Faster Shizuku Head Unit Server Automation
- **Zero-Waste Fail-Fast on Android 17 (`uid=2000`):** Immediately skips redundant sleeps when Android rejects non-exported `am start-foreground-service` (`Error: Requires permission not exported`) or `am stop-service`, jumping straight to UI-tap start / `am force-stop` (3× faster).

## Stress Test Suite Verified
- 25× rapid fixed-port `RelayHost` & `ReverseRelayBridge` restart tests (zero `EADDRINUSE`).
- 3-session lazy-open `ReverseRelayBridge` throughput test (384 KiB full-duplex byte-for-byte verified).
- UDP-blocked → TCP `RAA_PRB1` fallback discovery test.
- 1,000-frame QDLink slow-writer burst test + live wire `VIDEO_CTRL PlayStatus=0` soft-close verification.
- End-to-end JNI `CarSessionCableIoStressTest` replaying a real Geely Emgrand `Neusoft/QDriveLink` (`1760×720 @ 60fps`) session + 120 H.264 frames across `libaabridge.so`.

## Downloads

- **`AutoForge-v3.1.0-universal.apk`** — Universal APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **`AutoForge-v3.1.0-arm64-v8a.apk`** — Smaller build for 64-bit ARM (`v8a`) phones.
- **`AutoForge-v3.1.0-x86_64.apk`** — Smaller build for 64-bit x86 (`x64`) devices/emulators.
- **`SHA256SUMS.txt`** — SHA-256 checksums for verification.
