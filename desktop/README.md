# Tele Dock — Desktop

Tauri 2 desktop app for Windows: Home, Keyboard, Pairing, Devices
and Settings screens in a small window, plus a system tray menu.
All protocol, pairing, settings and storage logic lives in the
shared Rust crate at `../core`; this folder is the shell around it.

## Run

Needs Rust, Node.js and the Tauri prerequisites for Windows
(Microsoft C++ Build Tools and WebView2).

```sh
npm install
npm run dev     # run the app
npm run build   # build an NSIS installer
```

Frontend only, in a browser (settings persist to localStorage;
pairing and devices show their empty state):

```sh
npm run preview
# http://127.0.0.1:8471/?screen=home&theme=dark&lang=en
```

## Layout

- `src/` — vanilla JS/CSS frontend, no build step. UI text lives in
  `src/i18n/<code>.json` (English and Bengali complete; the other 13
  languages fall back to English for now, Arabic/Urdu render RTL).
  `src/qrcode.js` is a vendored MIT-licensed QR generator; see its
  header.
- `src-tauri/` — Rust shell: window, tray menu and the Tauri
  commands the frontend calls, backed by `tele-dock-core`.
