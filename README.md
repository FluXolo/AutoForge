<p align="center">
  <img src="docs/logo.svg" alt="AutoForge" width="480" />
</p>

# AutoForge

**AutoForge** (formerly **rustAAbridge**, repo [`FluXolo/AutoForge`](https://github.com/FluXolo/AutoForge), Android package `io.github.fluxolo.rustaabridge`) is a Rust-core Android Auto bridge built by **Fluxolo**, inspired by [CarAALink](https://github.com/JObersi10/CarAALink) and [AA-Bridge](https://github.com/Trabiz0/AA-Bridge). All core protocols, transports, session state machines, reverse wireless relay, Shizuku UI parsing, and diagnostics run in Rust (`rust/`) via JNI (`libaabridge.so`), paired with a **Crimson Carbon Cockpit** Kotlin/Compose Android shell (`app/`).

AutoForge brings Android Auto to cars whose screen only supports CarbitLink (EasyConnection) or QDLink phone mirroring — over a USB cable, built-in car Wi-Fi, or **Auto-Pilot Spare-Phone Wireless**.

<p align="center">
  <img src="docs/screenshots/android-auto-starting.webp" alt="Android Auto starting on the screen of a 2026 Geely Emgrand" width="640" />
</p>

## Screenshots

<p align="center">
  <img src="docs/screenshots/home-searching.png" alt="AutoForge looking for the car" height="440" />
  <img src="docs/screenshots/nearby-cars.jpg" alt="Choosing the car from the Nearby cars list, with the car screen on its phone-link page" height="440" />
  <img src="docs/screenshots/home-connected.jpg" alt="AutoForge connected, with Android Auto on the car screen" height="440" />
</p>
<p align="center">
  <img src="docs/screenshots/car-screen.jpg" alt="Android Auto with Google Maps and media on the car screen" width="640" />
</p>
<p align="center"><sub>Geely Emgrand head unit running Android Auto via AutoForge.</sub></p>

## Will it work in my car?

- **Tested:** 2026/2027 Geely Emgrand (Egypt, CarbitLink `EC-KY-4350` and Neusoft `QDriveLink` `1760×720 @ 60fps`), over cable and wireless. One other CarbitLink head unit over cable.
- **Likely to work:** cars from Geely, Chery, Jetour, BAIC, JAC, GAC and Proton whose screen has CarbitLink, EasyConnection, QDLink, or a "phone link" app.
- **Tried it in your car?** Open an [issue](../../issues) with the car model and year, the name of the phone-link app on the car screen, cable or wireless, and whether it worked.

## Hardware Dongle Guide (Geely Emgrand Luxury 2027 — Egypt)

The 2027 Geely Emgrand Luxury trim in Egypt ships with **wired Apple CarPlay + wired QDLink** and no built-in car Wi-Fi:

| Option | Compatibility | Notes |
| --- | --- | --- |
| **Auto-Pilot Spare-Phone Wireless (Free)** | Works | Leave an old Android 10+ spare phone plugged into USB; your Main Phone stays in your pocket with 4G/5G active. |
| **CarlinKit 4.0 (`CPC200-CP2A`)** | Works | Converts wired CarPlay → wireless Android Auto. |
| **Ottocast U2-X Pro** | Works | Converts wired CarPlay → wireless Android Auto. |
| **CarPlay AI Boxes** (CarlinKit Tbox Plus/Ultra, Ottocast OttoAibox P3) | Works | Runs full Android on the CarPlay channel. |
| **WIZCAR T01** | Avoid | CarbitLink-only; incompatible with QDLink. |
| **CarlinKit 5.0 / 2air, AAWireless, Motorola MA1** | Avoid | Require factory wired Android Auto. |
| **CarlinKit 3.0** | Avoid | CarPlay-only. |

## What you need

- An Android 10 or newer phone with Android Auto
- A car whose screen has CarbitLink, EasyConnection or QDLink
- A USB data cable, built-in car Wi-Fi, or an old spare Android 10+ phone for Auto-Pilot Wireless

## Download

Download the latest release from [Releases](https://github.com/FluXolo/AutoForge/releases/latest):

- **Universal (`AutoForge-*-universal.apk`):** works on all supported devices (`arm64-v8a`, `armeabi-v7a`, `x86_64`).
- **64-bit ARM (`AutoForge-*-arm64-v8a.apk`):** smaller APK for modern `v8a` Android phones.
- **64-bit x86 (`AutoForge-*-x86_64.apk`):** smaller APK for `x64` devices and emulators.
- **`SHA256SUMS.txt`:** checksums for verification.

Upgrades seamlessly over `rustAAbridge v2.x` (`io.github.fluxolo.rustaabridge`).

## Setup & Key Features

- **1-Tap Shizuku Head Unit Server & Quick Settings Tile:**
  Enable opt-in Shizuku integration in **Settings → Android Auto & Driving** to start/stop Android Auto's head unit server (`am start-foreground-service -W` / `am stop-service`), pre-warm the server silently on car Bluetooth connect, or toggle it anytime from the Home card or the **AA Server** Quick Settings tile.
- **Auto-Pilot Spare-Phone Wireless:**
  In **Settings → Connection & Wireless → Wireless & Spare Phone**, set your daily phone to **Main phone (Stays in pocket)** and your spare Android 10+ phone to **Spare phone (Car Dongle)**, select your paired Main Phone Bluetooth, and keep Auto-Pilot on. It negotiates `LocalOnlyHotspot` (or `WifiP2pManager` fallback) + encrypted SHA-256 PIN tunnel (`RAA_REV1`) while keeping 4G/5G mobile data active on your Main Phone. Optional **Kiosk Dim** lowers the spare phone screen brightness while streaming.
- **Car-Matched Auto Bitrate & Force Reset Car Link:**
  Default bitrate (`0` / Auto) matches `115%` of the car's requested bitrate (`3.5–6.0 Mbps`) to prevent mid-drive write stalls while staying sharp. If a head unit ever stalls, tap **Force Reset Car Link** on Home.
- **Clean Categorized Settings:**
  Organized into **Connection & Wireless**, **Android Auto & Driving**, **Display & Convenience**, **Advanced** (warning-gated with **Reset to defaults**), and **App & Support**.
- **Built-in Car Wi-Fi (Opt-In):**
  Automatic wireless scanning is **off by default** for USB-only cars. Enable **Auto-search for wireless cars** only if your car has built-in CarbitLink Wi-Fi Direct or QDLink Wi-Fi.

## If something goes wrong

- **"Android Auto needs a tap":** Android Auto's server stops when your phone restarts. Tap **Start** on the Home Server Card, the **AA Server** Quick Settings tile, or open Android Auto → ⋮ → Start head unit server.
- **Connection stalled after unplug/replug:** Tap **Force Reset Car Link** on Home to abort pending reconnects and reset the link.
- **The QDLink app opens instead:** Go to Settings → Apps → QDLink → Open by default, clear it, plug in again, and choose **AutoForge → Always**.
- **Stuck on "Starting…":** Force-stop Android Auto and start its head unit server again.

## Building

Needs JDK 17, Android SDK + NDK (`27.2.12479018`), Rust (`stable`), and `cargo-ndk`.

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk

cd rust
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo build --release -p aabridge-jni
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o ../app/src/main/jniLibs build --release -p aabridge-jni
cd ..

./gradlew testDebugUnitTest assembleRelease
```

Release builds are signed with `keystore.properties` (gitignored) when present, or fall back to `app/debug.keystore`. See [docs/RELEASE_SIGNING.md](docs/RELEASE_SIGNING.md).

## Credits

Built by **Fluxolo** with a Rust core. Inspired by and honoring the builders behind the idea:
- **JObersi10** — [CarAALink](https://github.com/JObersi10/CarAALink)
- **Ali Morgan (`alimorgaan`)** — early community builds and testing
- **Eyad (`Trabiz0`)** — [AA-Bridge](https://github.com/Trabiz0/AA-Bridge)

The Android Auto head unit certificate comes from aasdk; see [PROVENANCE.md](app/src/main/assets/aa/PROVENANCE.md).

## License

GPL-3.0, see [LICENSE](LICENSE).

Android Auto is a trademark of Google LLC. AutoForge is not affiliated with Google or the makers of CarbitLink or QDLink.
