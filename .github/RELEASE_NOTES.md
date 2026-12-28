## AutoForge v3.5.0 — Silent Background Shizuku & Optional BetterAuto Edition

Made by **Fluxolo** · [`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge) · Upgrades cleanly in place over `v3.4.0` and earlier (`io.github.fluxolo.rustaabridge`).

### 1. Truly Silent Background Shizuku Start & Stop (Zero Screen Popups!)
- **Fixed `am` Commands:** Removed the invalid `-W` flag from `am start-foreground-service`, added `--user <currentUserId>` for Samsung Dual Messenger / multi-user compatibility, and streamlined stop to execute `am force-stop --user <u0> com.google.android.projection.gearhead` directly in ~120 ms whenever `am stop-service` is blocked on unrooted `uid=2000`.
- **Brand-New Invisible Off-Screen Virtual Display Engine (`HeadUnitShellWorker`):** On unrooted phones (where Android blocks `uid=2000` from calling `exported="false"` services directly), AutoForge now runs a single shell-free `/system/bin/app_process` Shizuku worker that creates an **invisible off-screen virtual display** (`VirtualDeviceManager` with `LOCK_STATE_ALWAYS_UNLOCKED` on Android 14–17, or a trusted off-screen `DisplayManager` display on Android 10–13), starts Android Auto Settings strictly there, clicks *Start head unit server* via in-process `UiAutomation`, and tears down the virtual display — **never opening Android Auto on your phone screen, never interrupting WhatsApp, and working even while your phone is locked in your pocket**.
- **Silent-Only Mode (ON by default):** New Settings toggle guarantees AutoForge never falls back to visible screen tapping unless you explicitly opt in.
- **Expanded Multilingual UI Recognition:** Added Arabic, Italian, Spanish, French, and German Head Unit Server menu label detection in Rust `bridge-core`.

### 2. Optional BetterAuto Integration (Inspired by [`simoneluconi/BetterAuto`](https://github.com/simoneluconi/BetterAuto), GPL-3.0)
Choose your preferred car interface anytime in **Settings › Car Interface / BetterAuto (Optional)** (Google Android Auto remains the default):
- **Built-in BetterAuto Cockpit:** A calm, road-safe, 60 FPS car dashboard rendered directly inside AutoForge — **no Google Android Auto Head Unit Server or Shizuku needed**, starts in `< 100 ms` even with the phone locked! Includes a customizable Home dashboard (Clock, Live GPS Speed & Compass, Now Playing Music, Latest Messages), full-screen Music player, Live Trip & Navigation HUD, Quick-Dial Phone + Keypad, RAM-only Notifications with Privacy/Quiet modes & 1-tap Quick Replies, Bridge/Phone Vitals, Day/Night auto-theming, on-phone **Interactive Preview**, steering-wheel media key support, and an instant **"Android Auto"** live hot-switch button right on the car screen.
- **External BetterAuto Companion Bridge:** Connects directly to the standalone [`simoneluconi/BetterAuto`](https://github.com/simoneluconi/BetterAuto) APK on ANY QDriveLink / CarbitLink car (AutoForge's Rust AAP receiver accepts BetterAuto's self-signed TLS certificate automatically!), adds **lossless 48 kHz stereo PCM audio** support in Rust + `AaAudioPlayer`, and includes a 1-tap Shizuku switcher (`pm enable` / `pm disable-user`) between Google Android Auto and BetterAuto.

### Downloads
- **`AutoForge-v3.5.0-arm64-v8a.apk`** — recommended for modern 64-bit ARM Android phones (Samsung Galaxy, Lenovo K14 Plus, Pixel, Xiaomi, OnePlus).
- **`AutoForge-v3.5.0-universal.apk`** — works on every ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **`AutoForge-v3.5.0-x86_64.apk`** — for x86_64 emulators / tablets.
- **`SHA256SUMS.txt`** — SHA-256 verification checksums for all APKs.
