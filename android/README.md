# Tele Dock — Android

Kotlin + Jetpack Compose phone app: Home, Keyboard, Pair and
Settings screens. It pairs with the Tele Dock desktop app and sends
keyboard input over Wi-Fi, USB tethering or Bluetooth Classic.

## Build

Requires JDK 17 and the Android SDK (API 35). Runs on Android 8.0
(API 26) and newer.

```sh
./gradlew assembleRelease      # APK for testing on a phone
./gradlew assembleDebug        # debug APK (development only)
./gradlew testDebugUnitTest    # unit tests
```

Test on a phone with the release build: a debug APK is debuggable and
unshrunk, so taps and scrolling feel delayed even though the app is
small. The release build is R8-shrunk, resource-shrunk and carries a
baseline profile; it is signed with the debug key so it installs
directly, which must be replaced with a real release keystore before
any public release. Its APK lands in
`app/build/outputs/apk/release/app-release.apk`.

Or open this folder in Android Studio and run it on a phone.
Dependency versions live in `gradle/libs.versions.toml`
(Gradle 8.9, AGP 8.7.3, Kotlin 2.0.21, Compose BOM 2024.12.01).

## Notes

- Permissions are requested at first use, never together at launch:
  camera only for QR scanning, Bluetooth only when the Bluetooth
  path is opened, notifications for the keyboard session service.
- The phone's Noise private key is wrapped with an Android Keystore
  AES-GCM key and excluded from backups.
- English and Bengali strings are complete; the other 13 declared
  languages fall back to English for now. Arabic and Urdu use RTL
  layout.
- The Microphone and Webcam blocks on Home are placeholders for
  planned features and do not capture audio or video yet.
