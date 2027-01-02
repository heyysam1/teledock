// Android manifest / foreground-service regressions (blocker: Android 14+
// connectedDevice prerequisite).
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const manifest = readFileSync(
  new URL("../android/app/src/main/AndroidManifest.xml", import.meta.url),
  "utf8"
);
const service = readFileSync(
  new URL(
    "../android/app/src/main/java/com/teledock/app/transport/KeyboardSessionService.kt",
    import.meta.url
  ),
  "utf8"
);

test("connectedDevice foreground service prerequisites are declared", () => {
  assert.match(manifest, /android\.permission\.FOREGROUND_SERVICE"/);
  assert.match(
    manifest,
    /android\.permission\.FOREGROUND_SERVICE_CONNECTED_DEVICE/
  );
  // Android 14+ also requires holding one prerequisite permission at
  // startForeground time.
  assert.match(manifest, /android\.permission\.CHANGE_NETWORK_STATE/);
  assert.match(manifest, /android\.permission\.BLUETOOTH_CONNECT/);
  assert.match(manifest, /android:foregroundServiceType="connectedDevice"/);
});

test("system bar icons follow the in-app theme, not the system theme", () => {
  const themeKt = readFileSync(
    new URL(
      "../android/app/src/main/java/com/teledock/app/ui/theme/Theme.kt",
      import.meta.url
    ),
    "utf8"
  );
  // Light app theme -> dark icons, dark app theme -> light icons, on both
  // the status bar and the navigation bar. enableEdgeToEdge() alone keys
  // off system night mode, which made the icons invisible when the
  // in-app theme differed.
  assert.match(themeKt, /isAppearanceLightStatusBars = !dark/);
  assert.match(themeKt, /isAppearanceLightNavigationBars = !dark/);
  const themesXml = readFileSync(
    new URL("../android/app/src/main/res/values/themes.xml", import.meta.url),
    "utf8"
  );
  // First frame (dark window background) starts with light bar icons.
  assert.match(themesXml, /windowLightStatusBar">false</);
  assert.match(themesXml, /windowLightNavigationBar">false</);
});

test("startForeground failure stops the service instead of crashing", () => {
  assert.match(service, /runCatching/);
  assert.match(service, /stopSelf\(\)/);
});

test("voice dictation declares mic permission and optional feature", () => {
  assert.match(manifest, /android\.permission\.RECORD_AUDIO/);
  assert.match(
    manifest,
    /android\.hardware\.microphone"[^>]*android:required="false"/
  );
});

test("bluetooth discovery permissions are declared for every API level", () => {
  // Android 12+: SCAN finds nearby devices, CONNECT reads/connects
  // bonded ones. Without SCAN the device list only ever showed bonded
  // devices, so a new PC never appeared.
  assert.match(manifest, /android\.permission\.BLUETOOTH_CONNECT/);
  assert.match(manifest, /android\.permission\.BLUETOOTH_SCAN/);
  assert.match(manifest, /neverForLocation/);
  // Android 11 and below: classic discovery needs location.
  assert.match(
    manifest,
    /ACCESS_FINE_LOCATION"[^>]*android:maxSdkVersion="30"/
  );
});
