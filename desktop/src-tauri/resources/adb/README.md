# Bundled adb (packaging step, not in git)

USB connect uses adb. Release packaging places the official Android SDK
Platform-Tools files here, unmodified, before building the installer:

- `adb.exe`
- `AdbWinApi.dll`
- `AdbWinUsbApi.dll`
- the platform-tools `NOTICE.txt`

Source: https://developer.android.com/tools/releases/platform-tools
adb is part of the Android Open Source Project, Apache License 2.0; the
Android SDK License Agreement defers to that license for open-source
components. Keep the NOTICE file with the binaries and credit it in the
app About/licenses. The binaries are not committed to this repository.

Without them the app still works: it falls back to the user's own
platform-tools (ANDROID_HOME / %LOCALAPPDATA%\Android\Sdk) and then
PATH, and Advanced settings can point at any adb executable. The
portable zip may instead carry an `adb` folder beside the exe.
