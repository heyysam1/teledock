# Tele Dock

Tele Dock turns an Android phone into a keyboard for a Windows PC.
Type on the phone with any keyboard app — including Bengali input
methods and voice typing — and the text appears at the PC cursor.
Everything stays local: no account, no cloud, no internet connection
needed.

> **Status: early development (0.1.0).** There are no packaged
> releases yet; build from source as described below. The keyboard
> path is implemented and covered by automated tests, but it has not
> yet been widely tested on real hardware, so expect rough edges.

## What works today

- **Keyboard, Live mode** — text is mirrored to the PC as you type,
  including corrections, autocorrect and voice replacements. Edits
  are computed per grapheme cluster, so Bengali conjuncts, vowel
  signs, ZWJ/ZWNJ sequences and emoji are treated as single units.
- **Keyboard, Compose mode** — write the whole text on the phone,
  then send it with one tap.
- **Direct keys** — Backspace, Enter and Tab buttons on the phone;
  the newline behaviour (Enter vs Shift+Enter) and an optional
  clipboard-paste path for long text are settings.
- **Three connection paths** — Wi-Fi, USB tethering, and Bluetooth
  Classic (RFCOMM). The same encrypted protocol runs over all three.
- **Pairing** — scan the QR code shown on the PC, or enter the
  6-digit code and confirm the matching fingerprint on both screens.
  Paired phones reconnect automatically and can be removed from the
  desktop Devices screen.
- **Encrypted, local-only sessions** — Noise protocol
  (`Noise_IK_25519_ChaChaPoly_SHA256` for QR pairing and reconnects,
  `Noise_XX_25519_ChaChaPoly_SHA256` for code pairing). Nothing is
  accepted from an unpaired device, and pairing always asks for
  confirmation on the PC.
- **Settings sync** — keyboard mode, theme, language and connection
  preferences stay in step between phone and PC. English and Bengali
  are fully translated; 13 more languages are declared and currently
  fall back to English (Arabic and Urdu already get RTL layout).
- **Desktop app** — a small Tauri window with Home, Keyboard,
  Pairing, Devices and Settings screens, plus a system tray menu.
  The Keyboard screen mirrors the live text and shows the measured
  round-trip latency.

## Planned, not yet implemented

- Phone microphone as a PC microphone, with noise cancellation.
- Phone camera as a PC webcam.
- Per-app audio routing and equalizer on the desktop.
- Editing UI for per-app keyboard rules (the rule engine exists;
  rules cannot be edited from the UI yet).
- Automatic PC discovery on the local network (reconnect currently
  uses the PC address stored at pairing time).
- Complete translations for the remaining 13 languages.
- Update checks and registering "Start with Windows" (the setting
  exists but is not wired to the OS yet).

The Microphone and Webcam blocks in the apps are placeholders for
the planned features; they do not capture audio or video today.

## Test builds

Every push to `main` builds both apps in GitHub Actions. Open the
**Actions** tab, choose the latest **Build** run, and download the
artifacts at the bottom of the run page:

- `tele-dock-windows` — the NSIS installer (`*-setup.exe`) and the
  standalone `tele-dock-desktop.exe`. The builds are unsigned, so
  Windows SmartScreen may ask before running them.
- `tele-dock-android-debug` — `tele-dock-debug.apk`, a debug-signed
  APK for direct installation on a phone.

Artifacts are kept for 14 days. To build from source instead, see
below.

## Build and run

### Desktop (Windows)

Prerequisites: [Rust](https://rustup.rs), [Node.js](https://nodejs.org),
and the [Tauri prerequisites for Windows](https://v2.tauri.app/start/prerequisites/)
(Microsoft C++ Build Tools and WebView2).

```sh
cd desktop
npm install
npm run dev     # run the app
npm run build   # build an NSIS installer
```

### Android

Prerequisites: JDK 17 and the Android SDK (API 35), or Android
Studio. The app runs on Android 8.0 (API 26) and newer.

```sh
cd android
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Or open the `android/` folder in Android Studio and run it on a
phone.

### Pair and type

1. Start the desktop app and open **Pairing**. A QR code and a
   6-digit code are shown.
2. Open Tele Dock on the phone, tap **Pair**, and scan the QR code
   (same Wi-Fi network), or enter the code plus the PC address shown
   on the desktop.
3. Confirm the pairing on the PC.
4. Open **Keyboard** on the phone and type. In Live mode the text
   lands in whichever PC app has focus.

For USB, connect the cable, turn on USB tethering on the phone, and
use the USB tab on both sides. For Bluetooth, pair the phone and PC
in the system Bluetooth settings first, then choose the PC in the
phone app's Bluetooth section and enter the code from the desktop.

Note: Windows does not let any app type into a window that runs as
administrator. Tele Dock detects this and says so on both screens
instead of silently dropping text.

## Repository layout

- `core/` — shared Rust crate: wire protocol, pairing, Noise
  sessions, settings, storage, the keyboard receiver, transport
  abstraction, and the Windows text-injection and Bluetooth code.
- `desktop/` — Tauri 2 shell (vanilla JS/CSS frontend, no build
  step) around `core/`.
- `android/` — Kotlin + Jetpack Compose phone app.
- `tests/` — cross-implementation protocol vectors and UI/manifest
  tests.

## Tests

```sh
cd core && cargo test                 # Rust core
node --test tests/desktop-ui.test.mjs tests/android-manifest.test.mjs
cd android && ./gradlew testDebugUnitTest
```

The Rust and Kotlin implementations are checked against the same
protocol vectors in `tests/cross_impl_vectors.json`, so both sides
agree byte for byte on the wire format.

## License

Tele Dock is free software, licensed under the
[GNU General Public License v3.0](LICENSE) (GPL-3.0-only).

The vendored QR code generator in `desktop/src/qrcode.js` is by
Kazuhiko Arase and remains under its MIT license; see the header in
that file.
