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

test("startForeground failure stops the service instead of crashing", () => {
  assert.match(service, /runCatching/);
  assert.match(service, /stopSelf\(\)/);
});
