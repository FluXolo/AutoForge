## AutoForge v3.7.0 — Zero-Freeze Reliability, Silent AA Self-Healer & BetterAuto Live GPS Road Map

Made by **Fluxolo** · [`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge) · Upgrades cleanly in place over `v3.6.0` and earlier (`io.github.fluxolo.rustaabridge`).

### 1. Fixed "Stuck on Welcome Message / Android Auto Never Starts" (Zero-Connect Port 5277 Probe)
- **Root Cause Eliminated:** Replaced the active TCP `Socket().connect()` port check inside the silent Shizuku off-screen virtual display worker (`HeadUnitShellWorker`) with a **100% zero-connect passive listener check** (`/proc/net/tcp6` + `/proc/net/tcp` scan with `ServerSocket` `reuseAddress = false` bind-only fallback).
- Android Auto's `DeveloperHeadUnitNetworkService` serves only a single client slot — previously, opening and closing a probe socket consumed that slot right after starting the server and caused `VERSION_REQUEST` to time out indefinitely. Now AA's single slot is never touched before `AaSessionProbe` connects.
- Added post-click and post-listen settle timings plus IPv6 wildcard support in Rust `car_session::is_listening`, and paused Home screen port polling while Shizuku is transitioning the server.

### 2. Automatic Silent Zombie-5277 Self-Healer & Fast Handshake Recovery
- **Fast Handshake Timeout (`aa-proto::session`):** Added a dedicated `3.5 s` loopback handshake timeout (`6 s` over relay) for `VERSION_REQUEST` & TLS instead of stalling `15 s × 8 = 120 s`, restoring the full `15 s` read timeout once TLS is established.
- **Automatic Silent Self-Recovery:** If local `127.0.0.1:5277` ever accepts TCP connections but sends zero bytes twice in a row (~7 s), AutoForge automatically invokes `HeadUnitAutoStart.restartCleanly()` (`am force-stop` + silent restart, automatically trying DisplayManager off-screen fallback if VDM wedged) and reconnects hands-free.

### 3. Eliminated 15-Second USB Self-Disconnect Loop & Unplugged Battery Drain
- **Bulletproof `UsbLinkForegroundService` Singleton Guard:** Fixed a lifecycle race where tapping *Force Reset Car Link* caused the outgoing session's synchronous error state to destroy Service Instance #1 while leaving an orphaned delayed reconnect timer running — causing two service instances to collide on the USB accessory FD every 15 seconds.
- `onDestroy()` now clears all pending Handler callbacks (`removeCallbacksAndMessages(null)`), `stateListener` marshals strictly onto the main Looper, and at most one reconnect timer can ever exist.
- **Bounded Unplugged Stop (`bridge-core::link_policy`):** QDLink reconnects now check `UsbManager.accessoryList` and stop cleanly after 5 consecutive physically-absent checks (~30 s bounce grace), ending unplugged wake-lock spin while preserving unlimited in-drive recovery whenever the cable is attached.

### 4. Interactive Car Welcome Screen & Zero-Freeze Video/Sensor Hardening
- **Live Car Welcome Overlay (`AaCarPresentation`):** Keeps your custom welcome message plus a live connection status line and progress spinner that vanish on the very first decoded AA frame. If video takes more than 6 seconds, two road-safe car-screen escape buttons (**Restart Android Auto** and **Open BetterAuto**) fade in automatically.
- **Hardware Decoder Crash Recovery (`AaVideoDecoder`):** Automatically recreates `MediaCodec` on the active surface and requests a fresh IDR keyframe on non-transient codec errors, isolates per-presentation decoder teardown against races, guards against oversized NAL overflows, and synchronizes `DayNightController` sensor registration.

### 5. BetterAuto Cockpit Live GPS Road Map (Zero-SDK, Day/Night & Offline Cache)
- **Live Moving Street Map Inside Home & Map Tabs:** Added a pure Compose Canvas Web Mercator slippy-tile road map (CARTO Dark Matter / Voyager `@2x` retina tiles with OpenStreetMap HTTPS fallback) that renders at 60 FPS inside Android `Presentation` virtual displays with zero WebView/SurfaceView black-screen issues.
- **Automotive Navigation Features:** Live GPS route breadcrumb trail, rotating vehicle heading chevron, **Heading-Up / North-Up** toggle, touch drag-to-pan with one-tap **Center**, `+`/`−` zoom (`z11..18`), automatic Day/Night map style switching, instant last-known-location seeding, dual-tier RAM + bounded disk cache (`ba_map_tiles`) for offline commutes/tunnels, and 1-tap launchers for Android Auto, Google Maps, and Waze.

### Downloads
- **`AutoForge-v3.7.0-arm64-v8a.apk`** — recommended for modern 64-bit ARM Android phones (Samsung Galaxy, Lenovo K14 Plus, Pixel, Xiaomi, OnePlus).
- **`AutoForge-v3.7.0-universal.apk`** — works on every ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **`AutoForge-v3.7.0-x86_64.apk`** — for x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
