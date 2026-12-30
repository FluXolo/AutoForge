## AutoForge v3.8.0 — Power Saving USB Guard, Full BetterAuto Parity & YouTube Car Theater

### Power Saving Mode & Zero-Drop USB Recovery
- **Power Saving Mode Guard (`PowerSaveGuard`)**:
  - Fixes Samsung One UI / Android Power Saving Mode cutting off car USB / AOA connections after ~1 second and leaving the port stuck in charge-only mode.
  - Automatically pauses Power Saving Mode while driving via allowlisted Shizuku commands (`settings put global low_power 0`, default ON in Settings) and cleanly restores it when you unplug.
  - Live Home Screen & Pre-Flight warning banner with 1-tap **Fix** when Power Saving Mode is active.
  - Adaptive Power-Saving Encoder fallback: if Power Saving Mode stays active (e.g. without Shizuku), automatically throttles H.264 output to `30 fps / 2.5 Mbps` so a 70%-capped CPU never stalls or trips the USB write watchdog.
- **Smart USB Gadget Recovery (`svc usb resetUsbGadget`)**:
  - Tapping **Connect USB** (or Pre-Flight USB fix) while the cable supplies power (`BATTERY_PLUGGED_USB`) without AOA now automatically pauses Power Saving, resets the USB-C gadget controller via Shizuku so the car head unit immediately re-runs AOA without unplugging, and re-probes automatically over 5 seconds.
- **Pre-Warm, Cold Shizuku & Rapid-Replug Race Fixes**:
  - Fixed `ACTION_PREWARM_AA` shutting down via `cleanUp()` -> `carGone(stopServer = true)`, which could stop the very Android Auto server it just pre-warmed.
  - Fixed cold-attach Shizuku race (when USB AOA briefly bounces `adbd`): `CarSession` now automatically triggers silent AA server start via `Shizuku.OnBinderReceivedListener` and `startServerPoll()` the moment Shizuku reconnects — zero manual taps required.
  - Fixed `UsbAttachTrampolineActivity` 2-second dedup dropping genuine immediate reconnects after a 1-second `EIO`/`ENODEV` drop.

### Built-in BetterAuto Cockpit — Full Upstream Feature Parity
- **Turn-by-Turn Navigation (`BetterAutoNavigation`)**:
  - Free **Photon (OpenStreetMap)** place search biased near car GPS + Android Geocoder fallback + Saved Places (Home / Work) & Recent Destinations.
  - Free **Valhalla (FOSSGIS OSM)** turn-by-turn routing with automatic **OSRM** fallback, live route polyline + destination pin drawn directly on the Compose Canvas road map, speed-aware auto-zoom, next-turn maneuver HUD, off-route auto-rerouting, and spoken **TTS voice prompts** with audio ducking.
- **Live Outside Weather & Calendar Agenda**:
  - Free **Open-Meteo** live outside temperature & weather conditions on the Clock widget and Status Bar (metric/imperial synced).
  - Device Calendar Agenda widget (opt-in `READ_CALENDAR`) with 1-tap navigate to event locations.
- **Music & Status Bar Parity**:
  - Persistent mini Now-Playing / YouTube pill in the Status Bar across all tabs.
  - Dynamic album-art color extraction tinting the Music widget & Fullscreen Music screen, interactive live seek/scrub progress bar, and multi-app Media Session switcher.
- **Full Phone Experience**:
  - Sub-tabs for **Favorites**, **Recents** (real Call Log), **Contacts** with **A–Z Alphabet Jump**, and **Keypad**, plus Active Call mic mute control.
- **Notifications & Voice Assistant**:
  - Incoming Notification Heads-Up Banner on any tab, app filter chips, **TTS Read Aloud**, **Voice Dictated Replies**, quick replies, and 1-tap Dismiss.
  - In-Car **Voice Assistant** (`🎙`) supporting *"Navigate to..."*, *"YouTube..."*, *"Call..."*, *"Play / Pause / Next"*, *"Read messages"*, *"Quiet mode"*, and tab switching.
- **OBD-II Fault Code Diagnostics**:
  - Built-in plain-English SAE J2012 OBD-II fault code explanations + **Clear DTCs** action directly in the Vehicle/Vitals tab.

### Built-in YouTube Car Theater Player
- Dedicated **YouTube** tab (`BetterAutoYouTubeLayer`) using a persistent hardware-accelerated `WebView` mounted in the car `Presentation` (with 1-tap `SW/HW` video layer toggle for universal GPU compatibility).
- Full `WebChromeClient` **Theater Fullscreen** mode, car-safe transport controls (`-10s`, Play/Pause, `+10s`, Next, `1x–2x` Speed), persistent sign-in cookies, steering-wheel media key controls, **On-Screen Car QWERTY Search Keyboard**, **Voice Search**, and **Background Audio Keep-Alive** so YouTube music/podcasts keep playing while viewing the Live Map.
- **Share from Phone to Car**: share any `youtube.com`, `youtu.be`, `music.youtube.com`, or Shorts link to **Play on AutoForge Car** (or paste in BetterAuto Settings) to play immediately on the car screen.

### Downloads
- **`AutoForge-v3.8.0-arm64-v8a.apk`** — Recommended for modern 64-bit Android phones (Galaxy S25/S26, Lenovo K14 Plus, Pixel, etc.)
- **`AutoForge-v3.8.0-universal.apk`** — Universal APK supporting all ABIs
- **`AutoForge-v3.8.0-x86_64.apk`** — For x86_64 emulators / head units
- **`SHA256SUMS.txt`** — Verified SHA-256 checksums for every APK
