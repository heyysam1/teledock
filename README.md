# Tele Dock

Tele Dock turns an Android phone into a keyboard for a Windows PC.
Type on the phone with any keyboard app — including Bengali input
methods and voice typing — and the text appears at the PC cursor.
Everything stays local: no account, no cloud, no internet connection
needed.

> **Status: early development.** Packaged downloads are published on
> the [Releases](../../releases) page; see [Download](#download)
> below. The keyboard path is implemented and covered by automated
> tests, but it has not yet been widely tested on real hardware, so
> expect rough edges.

## What works today

- **Keyboard, Live mode** — text is mirrored to the PC as you type,
  including corrections, autocorrect and voice replacements. Edits
  are computed per code point (an emoji sequence counts as one unit),
  matching what one Backspace press deletes in the target app, so
  Bengali conjuncts and vowel signs never duplicate while typing.
- **Keyboard, Compose mode** — write the whole text on the phone,
  then send it with one tap.
- **Direct keys** — Backspace, Enter and Tab buttons on the phone;
  the newline behaviour (Enter vs Shift+Enter) and an optional
  clipboard-paste path for long text are settings.
- **Three connection paths** — Wi-Fi, USB (adb reverse), and Bluetooth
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
- **Settings sync** — keyboard mode, language and connection
  preferences stay in step between phone and PC; theme is per-device and
  never syncs. All 15 UI languages are fully translated on both
  platforms (Arabic and Urdu render RTL).
- **Desktop app** — a small Tauri window with Home, Keyboard, Drop,
  Pairing, Devices and Settings screens, plus a system tray menu.
  The Keyboard screen mirrors the live text and shows the measured
  round-trip latency.
- **Update checks** — both apps check GitHub for the latest release
  (automatically after start, and manually from Settings) and offer
  the newer version when one exists: the desktop installs the signed
  update in-app when a signed release is available and otherwise
  opens the release page, and the phone downloads the release APK
  in-app. This check (and the update download itself) is the only
  internet use; the keyboard path needs none.

## Planned, not yet implemented

- **Voice dictation on the phone (TinyASR)** — not working in the
  current downloads. The keyboard screen has a mic button with
  Auto / Bengali / English choice, and the code for model-pack
  download (Bengali + English + voice-activity + language-ID packs,
  about 75 MB once, then fully offline) and the recording and
  transcription pipeline is in place, using Telegram's open-source
  [TinyASR](https://github.com/dkaraush/tinyasr) (Apache 2.0) on the
  phone CPU. But the native TinyASR library is not built or packaged
  yet — it is built per-ABI with `tools/build-tinyasr-android.sh`
  (Rust + Android NDK) — so until a build includes it and it has been
  verified end to end on a phone, the mic button says dictation is
  not in that build instead of pretending to transcribe.
- **Drop (messages, photos, files)** — the Drop screen exists in
  both apps (chat-style window with composer and mic options), but
  it is a shell only: nothing is sent or received yet and the chat
  stays empty.
- Phone microphone as a PC microphone, with noise cancellation.
- Phone camera as a PC webcam.
- Per-app audio routing and equalizer on the desktop.
- Editing UI for per-app keyboard rules (the rule engine exists;
  rules cannot be edited from the UI yet).
- Automatic PC discovery on the local network (reconnect currently
  uses the PC address stored at pairing time).
- Complete translations for the remaining 13 languages.
- Registering "Start with Windows" (the setting exists but is not
  wired to the OS yet).

The Microphone and Webcam blocks in the apps are placeholders for
the planned features; they do not capture audio or video today.

## Download

Get the latest version from the [Releases](../../releases) page.
Each release has direct download files — no need to dig through
build artifacts:

| File | What it is |
| --- | --- |
| `Tele-Dock-<version>-setup.exe` | Windows installer (recommended) |
| `Tele-Dock-<version>-portable.exe` | Windows app, no installation needed |
| `Tele-Dock-<version>.apk` | Android app (Android 8.0 or newer) |
| `Tele-Dock-<version>.zip` | All three files above in one zip |

GitHub also attaches the source code as `.zip` and `.tar.gz`
archives on the same page.

Install the desktop app on the PC and the APK on the phone, then
pair them as described under [Pair and type](#pair-and-type). The
portable exe needs the Microsoft Edge WebView2 runtime, which is
already present on most Windows 10 and 11 PCs. The Windows builds
are unsigned, so SmartScreen may ask before running them; choose
**More info → Run anyway** if it does. On Android, allow installing
from your browser or file manager when asked.

### Test builds

Every push to `main` also builds both apps in GitHub Actions, but
does not publish a release. Open the **Actions** tab, choose the
latest **Build** run, and download the artifacts at the bottom of
the run page:

- `tele-dock-windows` — the setup and portable exes, named with a
  `dev-<commit>` version.
- `tele-dock-android` — the release APK, named the same way.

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
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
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

For USB, connect the cable, turn on USB debugging on the phone, then
press **Start** next to your phone in the desktop USB tab and tap
**Connect over USB** on the phone. No IP address is typed; the QR/code
above is only for the first pairing. For Bluetooth, open the Bluetooth
section on the phone, choose your PC from the device list (Search finds
nearby PCs that are not paired yet), and enter the code from the
desktop. The desktop Bluetooth tab lists the devices Windows knows.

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
node --test tests/desktop-ui.test.mjs tests/android-manifest.test.mjs tests/i18n.test.mjs
cd android && ./gradlew testDebugUnitTest
```

The Rust and Kotlin implementations are checked against the same
protocol vectors in `tests/cross_impl_vectors.json`, so both sides
agree byte for byte on the wire format.

## Releasing

Releases are built by the **Build** workflow. A plain push to
`main` only produces test artifacts; a release is published when a
version tag is pushed, or when the workflow is run manually:

1. Bump the version everywhere it is shown or shipped:
   `desktop/src-tauri/tauri.conf.json` (version and window title),
   `desktop/package.json`, `desktop/src-tauri/Cargo.toml`,
   `core/Cargo.toml`, `desktop/src/index.html`, `desktop/src/app.js`,
   `desktop/src/boot.js`, and `android/app/build.gradle.kts`
   (`versionName`, and `versionCode` by one). The version-sync test in
   `tests/desktop-ui.test.mjs` fails if any of these is missed; update
   it to the new version too. Then push to `main`.
2. Either push a tag — `git tag v0.1.3 && git push origin v0.1.3` —
   or open **Actions → Build → Run workflow** and enter the version
   (`0.1.3`); the tag is created for you.
3. The workflow builds Windows and Android, then publishes a GitHub
   release named after the tag with the setup exe, portable exe,
   APK and an all-in-one zip attached as direct downloads. A version
   with a suffix, such as `0.2.0-beta.1`, is marked as a prerelease.

## License

Tele Dock is free software, licensed under the
[GNU General Public License v3.0](LICENSE) (GPL-3.0-only).

The vendored QR code generator in `desktop/src/qrcode.js` is by
Kazuhiko Arase and remains under its MIT license; see the header in
that file.
