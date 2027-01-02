// Desktop frontend regressions (no Tauri): run with node --test
// tests/desktop-ui.test.mjs Loads desktop/src/app.js in a stub DOM and drives
// its real render / click paths: locked pairing state.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const appJs = readFileSync(new URL("../desktop/src/app.js", import.meta.url), "utf8");
const qrJs = readFileSync(new URL("../desktop/src/qrcode.js", import.meta.url), "utf8");
const updateJs = readFileSync(new URL("../desktop/src/update.js", import.meta.url), "utf8");
const strings = {
  en: JSON.parse(readFileSync(new URL("../desktop/src/i18n/en.json", import.meta.url), "utf8")),
  bn: JSON.parse(readFileSync(new URL("../desktop/src/i18n/bn.json", import.meta.url), "utf8")),
};

async function loadApp({ search = "", storedSettings = null, tauri = null, fetchFails = false, boot = null, github = null, githubFails = false, dismissedUpdate = null } = {}) {
  const handlers = {};
  const appEl = {
    addEventListener(type, fn) { handlers[type] = fn; },
  };
  let htmlValue = "";
  let htmlChanged = false;
  Object.defineProperty(appEl, "innerHTML", {
    get: () => htmlValue,
    set: (v) => { htmlValue = v; htmlChanged = true; },
  });
  // Fake Live Input mirror: a fresh element per render (like the real DOM),
  // with scroll geometry the test can grow between renders to simulate new
  // mirror text arriving. Carries a text node + selection so selection
  // preserve / delete / paste paths can be driven.
  const selectionCalls = [];
  const selection = {
    rangeCount: 0, anchorNode: null, anchorOffset: 0,
    focusNode: null, focusOffset: 0,
    setBaseAndExtent(node, start, node2, end) {
      selectionCalls.push([start, end]);
      this.rangeCount = 1;
      this.anchorNode = node; this.anchorOffset = start;
      this.focusNode = node2; this.focusOffset = end;
    },
  };
  let documentStub = null;
  let documentFocused = true;
  let focusCallCount = 0;
  const makeLiveEl = (scrollHeight, text = "") => {
    const textNode = { nodeType: 3, textContent: text };
    const el = {
      scrollTop: 0, scrollHeight, clientHeight: 200,
      firstChild: textNode, childNodes: [textNode], dataset: {},
      contains: (n) => n === el || n === textNode,
      focus: () => {
        focusCallCount += 1;
        if (documentStub) documentStub.activeElement = el;
      },
    };
    return el;
  };
  let liveEl = makeLiveEl(1000);
  let pendingMirrorHeight = null;
  const storage = new Map();
  if (storedSettings) storage.set("tele-dock-settings", JSON.stringify(storedSettings));
  if (dismissedUpdate) storage.set("tele-dock-dismissed-update", dismissedUpdate);
  const opened = [];
  const timers = [];
  const sandbox = {
    console,
    structuredClone,
    URLSearchParams,
    setInterval: () => 0,
    setTimeout: (fn, ms) => { timers.push({ fn, ms }); return timers.length; },
    clearTimeout: () => {},
    window: {
      TELE_DOCK_STRINGS_EN: strings.en,
      open: (url) => { opened.push(url); },
      ...(tauri ? { __TAURI__: tauri.bridge } : {}),
      ...(boot ? { __TELE_DOCK_BOOT__: boot } : {}),
    },
    location: { search },
    localStorage: {
      getItem: (k) => storage.get(k) ?? null,
      setItem: (k, v) => storage.set(k, v),
      removeItem: (k) => storage.delete(k),
    },
    fetch: async (url) => {
      if (url.includes("api.github.com")) {
        if (githubFails || fetchFails) throw new Error("offline");
        return { ok: true, json: async () => github ?? strings.en };
      }
      if (fetchFails) throw new Error("fetch failed");
      return {
        json: async () => (url.includes("bn.json") ? strings.bn : strings.en),
      };
    },
    document: {
      documentElement: { dataset: {} },
      activeElement: null,
      hasFocus: () => documentFocused,
      getSelection: () => selection,
      getElementById: (id) => (id === "app" ? appEl : null),
      querySelector: (sel) => {
        if (sel !== ".live-input-text" ||
            !appEl.innerHTML.includes("live-input-text")) return null;
        if (htmlChanged && pendingMirrorHeight !== null) {
          liveEl = makeLiveEl(
            pendingMirrorHeight, liveEl.firstChild.textContent);
          pendingMirrorHeight = null;
        }
        htmlChanged = false;
        return liveEl;
      },
    },
  };
  documentStub = sandbox.document;
  vm.createContext(sandbox);
  vm.runInContext(qrJs, sandbox); // boot.js loads it before app.js
  vm.runInContext(updateJs, sandbox);
  vm.runInContext(appJs, sandbox);
  // Let the async init (settings + strings + first render) settle.
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
  const click = (dataset) =>
    handlers.click({ target: { closest: () => ({ dataset }) } });
  const runTimers = () => { for (const t of timers.splice(0)) t.fn(); };
  return {
    html: () => appEl.innerHTML, click, storage, runTimers, opened,
    liveEl: () => liveEl,
    growMirror: (h) => { pendingMirrorHeight = h; },
    selectionCalls,
    setLiveText: (text) => { liveEl.firstChild.textContent = text; },
    setSelection: (start, end) => {
      selection.rangeCount = 1;
      selection.anchorNode = liveEl.firstChild;
      selection.anchorOffset = start;
      selection.focusNode = liveEl.firstChild;
      selection.focusOffset = end;
    },
    focusLive: () => { sandbox.document.activeElement = liveEl; },
    setDocumentFocused: (v) => { documentFocused = v; },
    focusCalls: () => focusCallCount,
    keydown: (key, opts = {}) => handlers.keydown({
      key, ...opts, preventDefault: () => {},
      target: { closest: () => liveEl },
    }),
    paste: (text) => handlers.paste({
      preventDefault: () => {},
      clipboardData: { getData: () => text },
      target: { closest: () => liveEl },
    }),
    emitTauri: async (name, payload) => {
      await tauri.listeners[name]({ payload });
      for (let i = 0; i < 5; i++) await new Promise((r) => setImmediate(r));
    },
  };
}

test("locked pairing screen shows the locked state, no QR/code/manual", async () => {
  const { html } = await loadApp({ search: "?screen=pairing&locked=1" });
  assert.match(html(), /Pairing locked/);
  assert.match(html(), /Try again in 300s/);
  assert.match(html(), /id="pair-locked-countdown"/);
  assert.doesNotMatch(html(), /Manual entry/);
  assert.doesNotMatch(html(), /qr-box/);
  // The code card shows placeholders only while locked.
  assert.match(html(), /••• •••/);
});

test("locked pairing screen in Bangla", async () => {
  const { html } = await loadApp({ search: "?screen=pairing&locked=1&lang=bn" });
  assert.match(html(), /পেয়ারিং বন্ধ আছে/);
  assert.match(html(), /সেকেন্ড পর আবার চেষ্টা করুন/);
});

test("unlocked pairing screen is unchanged (manual entry, no lock text)", async () => {
  const { html } = await loadApp({ search: "?screen=pairing" });
  assert.match(html(), /Manual entry/);
  assert.doesNotMatch(html(), /Pairing locked/);
});

test("reset preserves unknown fields and language, resets the rest", async () => {
  const { click, storage } = await loadApp({
    search: "?screen=settings",
    storedSettings: {
      theme: "light",
      language: "bn",
      future_field: { x: 1 },
      another_unknown: "keep-me",
    },
  });
  await click({ action: "reset" }); // arm
  await click({ action: "reset" }); // confirm
  const saved = JSON.parse(storage.get("tele-dock-settings"));
  assert.deepEqual(saved.future_field, { x: 1 });
  assert.equal(saved.another_unknown, "keep-me");
  assert.equal(saved.theme, "dark");
  assert.equal(saved.language, "bn");
});

test("theme change is device-only and does not bump the shared stamp", async () => {
  const { click, storage } = await loadApp({
    search: "?screen=settings",
    storedSettings: {
      theme: "dark",
      updated_at: 123,
      shared_updated_at: 123,
    },
  });
  await click({ action: "theme", to: "light" });
  let saved = JSON.parse(storage.get("tele-dock-settings"));
  assert.equal(saved.theme, "light");
  // No shared stamp bump: the phone must not follow the desktop theme.
  assert.equal(saved.shared_updated_at, 123);
  assert.ok(saved.updated_at > 123);
  // A shared field still bumps the shared stamp, so sync stays intact.
  await click({ action: "toggle", id: "notifications" });
  saved = JSON.parse(storage.get("tele-dock-settings"));
  assert.equal(saved.notifications, false);
  assert.ok(saved.shared_updated_at > 123);
});

// Desktop keyboard screen
test("keyboard screen shows live mirror, pill order, real latency", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_pc=DESKTOP-PC" +
      "&kb_transport=wifi&kb_latency=12&kb_mirror=" +
      encodeURIComponent("আমি এখন লিখছি"),
  });
  assert.match(html(), /Live input/);
  assert.match(html(), /আমি এখন লিখছি/);
  assert.match(html(), /12 ms/);
  // No backend names on the design screen.
  assert.doesNotMatch(html(), /DESKTOP-PC/);
  // Pill order Wi-Fi, Bluetooth, USB.
  const wifi = html().indexOf("Wi-Fi");
  const bt = html().indexOf("Bluetooth");
  const usb = html().indexOf("USB");
  assert.ok(wifi >= 0 && wifi < bt && bt < usb, "pill order");
  // Input mode is the real keyboard_mode setting, not a design placeholder.
  assert.match(html(), /Input mode/);
});

test("keyboard screen disconnected shows no fake latency", async () => {
  const { html } = await loadApp({ search: "?screen=keyboard" });
  assert.match(html(), /No phone connected/);
  assert.doesNotMatch(html(), /\d+ ms/);
});

test("keyboard error code shows a clear message", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_error=elevated_window",
  });
  assert.match(html(), /runs as administrator/);
});

// Pill slide-back
test("pill tap on unavailable path slides there and back", async () => {
  const { html, click, runTimers } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_transport=wifi&kb_latency=9",
  });
  await click({ action: "pill", to: "bluetooth" });
  // Thumb moved to Bluetooth (index 1) right after the tap.
  assert.match(html(), /--pill-index:1/);
  runTimers();
  // ...and back to the active Wi-Fi (index 0).
  assert.match(html(), /--pill-index:0/);
  // Tapping the live path does not schedule a revert.
  await click({ action: "pill", to: "wifi" });
  assert.match(html(), /--pill-index:0/);
});

test("home keyboard card shows real on state when connected", async () => {
  const { html } = await loadApp({
    search: "?screen=home&kb_connected=1&kb_phone=Pixel&kb_transport=usb&kb_latency=4",
  });
  assert.match(html(), />Pixel</);
  assert.match(html(), /Connected via USB/);
  assert.match(html(), />Active</);
  // Feature toggle on.
  assert.match(html(), /data-action="toggle-keyboard"[^>]*aria-checked="true"|aria-checked="true"[^>]*data-action="toggle-keyboard"/);
});

test("settings keyboard rows exist and mode choice saves", async () => {
  const { html, click, storage } = await loadApp({ search: "?screen=settings" });
  assert.match(html(), /Paste long text/);
  assert.match(html(), /Shift \+ Enter/);
  assert.match(html(), /Connection priority/);
  await click({ action: "setting-choice", key: "keyboard_mode", to: "compose" });
  const saved = JSON.parse(storage.get("tele-dock-settings"));
  assert.equal(saved.keyboard_mode, "compose");
});

test("en and bn desktop strings have identical keys", async () => {
  assert.deepEqual(Object.keys(strings.en).sort(), Object.keys(strings.bn).sort());
});

test("bluetooth pairing tab shows unavailable state honestly", async () => {
  const { html } = await loadApp({ search: "?screen=pairing&tab=bluetooth" });
  assert.match(html(), /Bluetooth is not available on this PC/);
  assert.doesNotMatch(html(), /Turn on Bluetooth on your phone/);
});

test("bluetooth pairing tab shows device list when available", async () => {
  const devices = encodeURIComponent(JSON.stringify([
    { name: "My Phone", address: "AA:BB:CC:DD:EE:01", connected: true,
      authenticated: true, remembered: true },
    { name: "Headphones", address: "AA:BB:CC:DD:EE:02", connected: false,
      authenticated: true, remembered: true },
  ]));
  const { html } = await loadApp({
    search: "?screen=pairing&tab=bluetooth&bt_available=1&bt_devices=" + devices,
  });
  assert.match(html(), /Bluetooth devices/);
  assert.match(html(), /My Phone/);
  assert.match(html(), /Connected/);
  assert.match(html(), /Headphones/);
  assert.match(html(), /Paired/);
  assert.match(html(), /choose this PC/);
  assert.doesNotMatch(html(), /not available/);
});

test("bluetooth tab distinguishes no radio from listener failure", async () => {
  const noRadio = await loadApp({
    search: "?screen=pairing&tab=bluetooth&bt_radio=0&bt_devices=%5B%5D",
  });
  assert.match(noRadio.html(), /No Bluetooth radio was found/);
  const failed = await loadApp({
    search: "?screen=pairing&tab=bluetooth&bt_devices=%5B%5D" +
      "&bt_error=" + encodeURIComponent("bluetooth SDP register failed (WSA error 10022)") +
      "&debug=1",
  });
  assert.match(failed.html(), /could not start listening/);
  // The raw reason only shows in debug mode.
  assert.match(failed.html(), /WSA error 10022/);
});

test("usb pairing tab lists adb devices with one-click Start", async () => {
  const devices = encodeURIComponent(JSON.stringify([
    { serial: "ABC123", state: "device", label: "Pixel 7", ready: true,
      reverse_active: false },
    { serial: "XYZ789", state: "unauthorized", label: "XYZ789", ready: false,
      reverse_active: false },
  ]));
  const { html } = await loadApp({
    search: "?screen=pairing&tab=usb&usb_devices=" + devices,
  });
  assert.match(html(), /USB devices/);
  assert.match(html(), /Pixel 7/);
  assert.match(html(), /data-action="usb-start"\s+data-id="ABC123"/);
  assert.match(html(), /Allow USB debugging on your phone/);
  assert.match(html(), /USB debugging/);
  assert.doesNotMatch(html(), /tethering/i);
});

test("usb tab says when adb is missing and when no phone is found", async () => {
  const noAdb = await loadApp({
    search: "?screen=pairing&tab=usb&adb_found=0&usb_devices=%5B%5D",
  });
  assert.match(noAdb.html(), /needs adb/);
  const none = await loadApp({
    search: "?screen=pairing&tab=usb&usb_devices=%5B%5D",
  });
  assert.match(none.html(), /No phone found/);
});

test("advanced settings show debug mode, adb path and diagnostics", async () => {
  const { html } = await loadApp({
    search: "?screen=settings&debug=1&diagnostics=" +
      encodeURIComponent("bluetooth listener: true\nadb: C:\\adb\\adb.exe"),
  });
  assert.match(html(), /Advanced/);
  assert.match(html(), /Debug mode/);
  assert.match(html(), /adb path/);
  assert.match(html(), /bluetooth listener: true/);
});

test("keyboard screen keeps the bottom nav (design 06)", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel",
  });
  assert.match(html(), /bottom-nav/);
});

test("keyboard full preview is a full page, back returns", async () => {
  const { html, click } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel" +
      "&kb_mirror=" + encodeURIComponent("আমি এখন লিখছি"),
  });
  // Expand button on the Live Input card opens the preview page.
  assert.match(html(), /live-preview-btn" data-action="nav" data-to="keyboard-preview"/);
  assert.match(html(), /aria-label="Preview"/);
  await click({ action: "nav", to: "keyboard-preview" });
  // Full page: preview text fills it; no mode/connection cards, no nav.
  assert.match(html(), /keyboard-preview-text/);
  assert.match(html(), /আমি এখন লিখছি/);
  assert.doesNotMatch(html(), /mode-card|connection-card|bottom-nav/);
  // Back arrow returns to the Keyboard screen.
  assert.match(html(), /data-action="back" data-to="keyboard"/);
  await click({ action: "back", to: "keyboard" });
  assert.match(html(), /Live input/);
  assert.match(html(), /mode-card/);
});

test("pairing screen shows no backend address or fingerprint", async () => {
  const payload = encodeURIComponent(JSON.stringify({
    code: "482913", pc_name: "DESKTOP-PC", fingerprint: "abcdef0123456789",
    host: "192.168.1.2", port: 47123,
  }));
  const { html } = await loadApp({
    search: `?screen=pairing&qr_payload=${payload}`,
  });
  assert.match(html(), /482 913/);
  assert.match(html(), /Scan with the Tele Dock app/);
  assert.doesNotMatch(html(), /192\.168/);
  assert.doesNotMatch(html(), /fingerprint|PC code|DESKTOP-PC/i);
  assert.doesNotMatch(html(), /bottom-nav/);
});

test("pairing QR is the styled EC-Q code with the sailboat mark", async () => {
  // Real-shaped payload (300 chars): EC-Q gives an 81-module grid.
  // EC-H would be 89 modules and scanned worse in decode tests, and
  // accent finder rings failed them too, so both choices are pinned
  // here: ink rings, accent centres, logo disc in the middle.
  const payload = encodeURIComponent(JSON.stringify({
    v: 1, host: "192.168.1.10", port: 47821, token: "a1b2c3d4".repeat(8),
    code: "482913", pc_name: "DESKTOP-PC",
    pc_pubkey_b64: "A".repeat(43) + "=", fingerprint: "b".repeat(64),
  }));
  const { html } = await loadApp({
    search: `?screen=pairing&qr_payload=${payload}`,
  });
  assert.match(html(), /viewBox="0 0 81 81"/);
  assert.match(html(), /stroke="#171615"/); // finder rings stay ink
  assert.match(html(), /fill="#f23a1d"/); // accent finder centres
  assert.match(html(), /url\(#qr-logo\)/); // sailboat disc
  assert.doesNotMatch(html(), /qr-box empty/);
});

test("device details and connection screens render real state", async () => {
  const details = await loadApp({
    search: "?screen=device&preview_devices=1&device=preview",
  });
  assert.match(details.html(), /My Phone/);
  assert.match(details.html(), /12 ms/);
  assert.match(details.html(), /Unpair/);
  const conn = await loadApp({
    search: "?screen=connection&preview_devices=1",
  });
  assert.match(conn.html(), /Wi-Fi/);
  assert.match(conn.html(), /12 ms/);
  // Unmeasured transports show a dash, never an invented latency.
  assert.equal(conn.html().match(/\d+ ms/g).length, 1);
});

test("live mirror follows new text at the bottom, preserves scroll-up", async () => {
  const { click, liveEl, growMirror } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_transport=wifi" +
      "&kb_mirror=" + encodeURIComponent("লম্বা লেখা"),
  });
  // First render: mirror is at the bottom (following).
  assert.equal(liveEl().scrollTop, liveEl().scrollHeight);
  // New text grows the mirror while at the bottom: follow it.
  liveEl().scrollTop = liveEl().scrollHeight - liveEl().clientHeight;
  growMirror(1400);
  await click({ action: "pill", to: "wifi" }); // forces a render
  assert.equal(liveEl().scrollTop, 1400);
  // User scrolled up to read: new text must not yank the view down.
  liveEl().scrollTop = 100;
  growMirror(1800);
  await click({ action: "pill", to: "wifi" });
  assert.equal(liveEl().scrollTop, 100);
});

function keyboardTauri(calls) {
  const listeners = {};
  return {
    listeners,
    bridge: {
      core: {
        invoke: async (cmd, args) => {
          calls.push([cmd, args]);
          if (cmd === "get_settings") return {};
          if (cmd === "list_devices") return [];
          if (cmd === "get_connection_state") return { connected_device_ids: [] };
          return null;
        },
      },
      event: { listen: (name, fn) => { listeners[name] = fn; } },
    },
  };
}
const keyboardState = (mirror) => ({
  connected: true, device_id: "phone", phone_name: "Pixel", pc_name: "PC",
  transport: "wifi", latency_ms: 9, feature_on: true, mirror,
  error_code: null, bluetooth_available: false,
});
const setTextCalls = (calls) =>
  calls.filter(([cmd]) => cmd === "set_keyboard_text")
    .map(([, args]) => args.text);

test("keyboard Clear All empties the mirror and tells the phone", async () => {
  const calls = [];
  const app = await loadApp({
    search: "?screen=keyboard", tauri: keyboardTauri(calls),
  });
  await app.emitTauri("keyboard-state", keyboardState("আমি ভালো"));
  assert.match(app.html(), /data-action="clear-keyboard"/);
  assert.match(app.html(), /Clear all/);
  await app.click({ action: "clear-keyboard" });
  assert.deepEqual(setTextCalls(calls), [""]);
  assert.doesNotMatch(app.html(), /আমি ভালো/);
  // Empty mirror: the button disables instead of clearing nothing.
  assert.match(app.html(), /data-action="clear-keyboard"\s+disabled/);
});

test("mirror selection survives re-render; delete and paste sync to phone", async () => {
  const calls = [];
  const app = await loadApp({
    search: "?screen=keyboard", tauri: keyboardTauri(calls),
  });
  await app.emitTauri("keyboard-state", keyboardState("abcd"));
  app.setLiveText("abcd");
  app.setSelection(1, 3); // "bc"
  app.focusLive();
  app.growMirror(1000); // fresh DOM node on the next render, like the real one
  await app.click({ action: "pill", to: "wifi" }); // forces a render
  // Selection restored on the new node, so Copy has something to copy.
  assert.deepEqual(app.selectionCalls.at(-1), [1, 3]);
  // Backspace deletes the selection and syncs the replacement to the phone.
  app.setLiveText("abcd");
  app.setSelection(1, 3);
  await app.keydown("Backspace");
  assert.deepEqual(setTextCalls(calls), ["ad"]);
  // Paste replaces the selection.
  app.setLiveText("ad");
  app.setSelection(1, 1);
  await app.paste("XYZ");
  assert.deepEqual(setTextCalls(calls), ["ad", "aXYZd"]);
  // A latency-only pong must not re-render under an active selection.
  app.setLiveText("aXYZd");
  app.setSelection(0, 2);
  const before = app.html();
  await app.emitTauri("keyboard-state",
    { ...keyboardState("aXYZd"), latency_ms: 20 });
  assert.equal(app.html(), before);
});

test("keyboard not-claimed error shows a clear message", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_error=keyboard_not_claimed",
  });
  assert.match(html(), /not connected yet/);
});

test("background renders never restore Live Input focus", async () => {
  // Typing into another app must not depend on the desktop Keyboard
  // page or its cursor, and background keyboard-state renders (one per
  // injected edit) must not call focus() while another app owns it:
  // document.activeElement still points at the Live Input box after
  // switching away.
  const calls = [];
  const app = await loadApp({
    search: "?screen=keyboard", tauri: keyboardTauri(calls),
  });
  await app.emitTauri("keyboard-state", keyboardState("আমি"));
  app.focusLive();
  app.setDocumentFocused(false);
  const before = app.focusCalls();
  await app.emitTauri("keyboard-state", keyboardState("আমি ভালো"));
  assert.equal(app.focusCalls(), before,
    "no focus() while the Tele Dock window is not focused");
  // While the window itself is focused, focus restore still works so
  // selection delete/paste keep working across re-renders.
  app.focusLive();
  app.setDocumentFocused(true);
  await app.emitTauri("keyboard-state", keyboardState("আমি ভালো আছি"));
  assert.ok(app.focusCalls() > before,
    "focus restored when the Tele Dock window is focused");
});

test("keyboard rejection never raises the desktop window", () => {
  // A rejected edit used to show+focus the Tele Dock window, stealing
  // the cursor from the app the user is typing into; later text then
  // landed in Tele Dock until the other app was re-focused.
  const libRs = readFileSync(
    new URL("../desktop/src-tauri/src/lib.rs", import.meta.url), "utf8");
  const start = libRs.indexOf("KeyboardOutcome::Rejected");
  const end = libRs.indexOf("KeyboardOutcome::Claimed", start);
  assert.ok(start >= 0 && end > start);
  const rejectedArm = libRs.slice(start, end);
  assert.doesNotMatch(rejectedArm, /show_main|set_focus/);
});

test("transport-changed event refreshes bluetooth availability in place", async () => {
  // Bind settles after the pairing tab rendered unavailable: the transport-
  // changed event must refresh and re-render to the available steps without a
  // tab switch.
  let bluetoothAvailable = false;
  const listeners = {};
  const tauri = {
    listeners,
    bridge: {
      core: {
        invoke: async (cmd) => {
          if (cmd === "get_settings") return {};
          if (cmd === "get_pairing_info") return {
            code: "123456", qr_payload: "{}", pc_name: "PC",
            fingerprint: "abcd", fingerprint_short: "abcd",
            host: "192.168.1.2", port: 47123, expires_at_ms: null,
            locked: false, locked_until_ms: null,
            usb_host: null, bluetooth_available: bluetoothAvailable,
          };
          if (cmd === "get_transport_info") return {
            usb_host: null, bluetooth_available: bluetoothAvailable,
            bluetooth_error: null,
          };
          if (cmd === "get_bluetooth_info") return {
            available: bluetoothAvailable, radio_present: true,
            radio_name: "PC", error: null,
            devices: bluetoothAvailable ? [{
              name: "My Phone", address: "AA:BB:CC:DD:EE:01",
              connected: false, authenticated: true, remembered: true,
            }] : [],
          };
          if (cmd === "list_devices") return [];
          if (cmd === "get_connection_state") return { connected_device_ids: [] };
          return null;
        },
      },
      event: { listen: (name, fn) => { listeners[name] = fn; } },
    },
  };
  const { html, emitTauri } = await loadApp({
    search: "?screen=pairing&tab=bluetooth",
    tauri,
  });
  assert.match(html(), /Bluetooth is not available on this PC/);
  bluetoothAvailable = true;
  await emitTauri("transport-changed", true);
  assert.match(html(), /My Phone/);
  assert.doesNotMatch(html(), /not available/);
  // Accept loop death flips it back just as honestly.
  bluetoothAvailable = false;
  await emitTauri("transport-changed", false);
  assert.match(html(), /could not start listening/);
});

test("bundled English strings match i18n/en.json", () => {
  const src = readFileSync(
    new URL("../desktop/src/i18n-en.js", import.meta.url), "utf8");
  const bundled = JSON.parse(src.slice(src.indexOf("{"), src.lastIndexOf("}") + 1));
  assert.deepEqual(bundled, strings.en);
});

test("renders even when fetch and backend settings both fail", async () => {
  const tauri = {
    listeners: {},
    bridge: {
      core: { invoke: async () => { throw new Error("ipc down"); } },
      event: { listen: () => {} },
    },
  };
  const { html } = await loadApp({ tauri, fetchFails: true });
  assert.match(html(), /Tele/);
  assert.match(html(), /Keyboard/);
});

// Black-window fix (0.1.2): boot guard, visible window, version sync.
const readDesktop = (rel) =>
  readFileSync(new URL(`../desktop/${rel}`, import.meta.url), "utf8");

test("version 0.1.3 is in sync everywhere it is shown or shipped", () => {
  const conf = JSON.parse(readDesktop("src-tauri/tauri.conf.json"));
  assert.equal(conf.version, "0.1.3");
  assert.match(readDesktop("src-tauri/Cargo.toml"), /^version = "0\.1\.3"$/m);
  assert.equal(JSON.parse(readDesktop("package.json")).version, "0.1.3");
  assert.match(appJs, /const APP_VERSION = "0\.1\.3";/);
  assert.match(readDesktop("src/boot.js"), /BOOT_VERSION = "0\.1\.3"/);
  assert.match(readDesktop("src/index.html"), /<title>Tele Dock 0\.1\.3<\/title>/);
  assert.match(conf.app.windows[0].title, /0\.1\.3/);
  const readApp = (rel) =>
    readFileSync(new URL(`../${rel}`, import.meta.url), "utf8");
  assert.match(readApp("core/Cargo.toml"), /^version = "0\.1\.3"$/m);
  assert.match(readApp("android/app/build.gradle.kts"), /versionName = "0\.1\.3"/);
  assert.match(readApp("android/app/build.gradle.kts"), /versionCode = 4/);
});

test("window starts visible with matching background; nsis icons set", () => {
  const conf = JSON.parse(readDesktop("src-tauri/tauri.conf.json"));
  const win = conf.app.windows[0];
  // Hidden-then-shown before WebView2 first paint is the black window.
  assert.equal(win.visible, true);
  assert.equal(win.backgroundColor, "#0a0a0a");
  assert.equal(conf.bundle.windows.nsis.installerIcon, "icons/icon.ico");
  assert.equal(conf.bundle.windows.nsis.uninstallerIcon, "icons/icon.ico");
  assert.ok(conf.bundle.icon.includes("icons/icon.ico"));
  // CSP unchanged: boot.js is an external same-origin script.
  assert.match(conf.app.security.csp, /script-src 'self'/);
  // Update check may reach exactly one outside host: the GitHub API.
  assert.match(conf.app.security.csp,
    /connect-src 'self' ipc: http:\/\/ipc\.localhost https:\/\/api\.github\.com/);
  assert.doesNotMatch(conf.app.security.csp, /script-src[^;]*unsafe-inline/);
});

test("index.html loads only boot.js; boot loads the rest in order", () => {
  const html = readDesktop("src/index.html");
  assert.match(html, /src="boot\.js"/);
  assert.doesNotMatch(html, /src="app\.js"/);
  const boot = readDesktop("src/boot.js");
  assert.match(boot, /\["i18n-en\.js", "qrcode\.js", "update\.js", "app\.js"\]/);
});

function loadBoot({ withTauri = true } = {}) {
  const handlers = {};
  const invokes = [];
  const timers = [];
  const body = {
    children: [],
    appendChild(el) { el.parentNode = body; body.children.push(el); },
    removeChild(el) {
      el.parentNode = null;
      body.children = body.children.filter((c) => c !== el);
    },
  };
  const sandbox = {
    console,
    setTimeout: (fn, ms) => { timers.push({ fn, ms }); return timers.length; },
    clearTimeout: () => {},
    navigator: { userAgent: "test-webview" },
    document: {
      body,
      addEventListener: (type, fn) => { handlers[type] = fn; },
      createElement: () => ({
        style: {}, textContent: "", parentNode: null,
        getAttribute: () => null,
      }),
    },
    window: {
      addEventListener: (type, fn) => { handlers[type] = fn; },
      ...(withTauri
        ? { __TAURI__: { core: { invoke: async (cmd, args) => { invokes.push([cmd, args]); } } } }
        : {}),
    },
  };
  vm.createContext(sandbox);
  vm.runInContext(readDesktop("src/boot.js"), sandbox);
  return { sandbox, handlers, invokes, timers, body };
}

test("boot.js paints a loading line and polyfills structuredClone", () => {
  const { sandbox, body, invokes } = loadBoot();
  assert.equal(body.children[0].id, "boot-overlay");
  assert.match(body.children[0].textContent, /Loading/);
  assert.match(body.children[0].textContent, /0\.1\.3/);
  // The polyfill app.js depends on at top level.
  assert.equal(typeof sandbox.window.structuredClone, "function");
  assert.equal(
    JSON.stringify(sandbox.window.structuredClone({ a: [1, { b: 2 }] })),
    JSON.stringify({ a: [1, { b: 2 }] }));
  assert.ok(invokes.some(([cmd]) => cmd === "frontend_log"));
});

test("boot.js shows startup errors on screen and logs them", () => {
  const { handlers, body, invokes } = loadBoot();
  handlers.error({
    message: "structuredClone is not defined",
    filename: "app.js", lineno: 52,
  });
  assert.match(body.children[0].textContent, /could not start/);
  assert.match(body.children[0].textContent, /structuredClone is not defined/);
  assert.ok(invokes.some(([cmd, args]) =>
    cmd === "frontend_log" && args.level === "error" &&
    args.message.includes("structuredClone")));
  handlers.unhandledrejection({ reason: new Error("ipc exploded") });
  // First error stays on screen; later ones must not overwrite it.
  assert.match(body.children[0].textContent, /structuredClone is not defined/);
});

test("boot watchdog reports an app that never starts", () => {
  const { timers, body } = loadBoot();
  assert.equal(timers.length, 1);
  timers[0].fn();
  assert.match(body.children[0].textContent, /did not start/);
});

test("boot ready removes the overlay and notifies Rust", () => {
  const { sandbox, body, invokes, handlers } = loadBoot();
  sandbox.window.__TELE_DOCK_BOOT__.ready();
  assert.ok(!body.children.some((c) => c.id === "boot-overlay"));
  assert.ok(invokes.some(([cmd]) => cmd === "frontend_ready"));
  // A later runtime error is logged, not painted over the live UI.
  handlers.error({ message: "late boom", filename: "app.js", lineno: 1 });
  assert.ok(!body.children.some((c) => c.id === "boot-overlay"));
  assert.ok(invokes.some(([cmd, args]) =>
    cmd === "frontend_log" && args.message.includes("late boom")));
});

test("app.js signals boot ready after its first render", async () => {
  let readyCalls = 0;
  const { html } = await loadApp({ boot: { ready: () => { readyCalls++; } } });
  assert.match(html(), /Tele/);
  assert.equal(readyCalls, 1);
});

// Regression (0.1.2): Tauri's injected global script declares its own
// top-level bindings (isTauri among them). app.js must load in the same
// global scope without an "already declared" SyntaxError, which is what
// left Sami's 0.1.1 window on the boot error screen.
test("app.js loads beside Tauri-injected globals without name collisions", async () => {
  const handlers = {};
  const appEl = { addEventListener() {}, innerHTML: "" };
  const sandbox = {
    console,
    structuredClone,
    URLSearchParams,
    setInterval: () => 0,
    setTimeout: () => 0,
    clearTimeout: () => {},
    location: { search: "" },
    localStorage: { getItem: () => null, setItem: () => {} },
    fetch: async () => ({ json: async () => strings.en }),
    document: {
      documentElement: { dataset: {} },
      getElementById: (id) => (id === "app" ? appEl : null),
      querySelector: () => null,
    },
    window: {
      TELE_DOCK_STRINGS_EN: strings.en,
      __TAURI__: {
        core: { invoke: async () => { throw new Error("ipc down"); } },
        event: { listen: () => {} },
      },
      addEventListener: (type, fn) => { handlers[type] = fn; },
    },
  };
  sandbox.window.window = sandbox.window;
  vm.createContext(sandbox);
  // What Tauri injects before our scripts, plus the other two scripts
  // boot.js loads, all sharing one global scope like the real WebView.
  vm.runInContext(
    "const isTauri = true; const invoke = () => {}; const app = null;",
    sandbox);
  vm.runInContext(readDesktop("src/i18n-en.js"), sandbox);
  vm.runInContext(readDesktop("src/qrcode.js"), sandbox);
  vm.runInContext(readDesktop("src/update.js"), sandbox);
  vm.runInContext(appJs, sandbox); // must not throw SyntaxError
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
  assert.equal(sandbox.window.__TELE_DOCK_APP_STARTED__, true);
  assert.match(appEl.innerHTML, /Keyboard/);
});

test("app.js declares no top-level isTauri binding", () => {
  assert.doesNotMatch(appJs, /\bconst isTauri\b/);
  assert.doesNotMatch(appJs, /\bcatch \{/); // optional catch binding, ES2019
});

// Drop shell (design/drop): empty chat, composer, mic popup, delete options.
test("drop screen is an honest empty chat with composer and nav", async () => {
  const { html } = await loadApp({ search: "?screen=drop" });
  assert.match(html(), /Nothing here yet/);
  assert.match(html(), /placeholder="Message"/);
  assert.match(html(), /data-action="drop-attach"/);
  assert.match(html(), /data-action="drop-mic"/);
  assert.match(html(), /data-action="drop-send"/);
  assert.match(html(), /bottom-nav/);
  assert.match(html(), /data-to="drop" class="active"/);
  // No sample bubbles pretending to be real messages.
  assert.doesNotMatch(html(), /notes\.pdf|Hey, sending|10:41/);
  // Disconnected: no invented peer name.
  assert.match(html(), /No phone connected/);
});

test("drop mic button opens the two-icon popup and mode switches", async () => {
  const { html, click } = await loadApp({ search: "?screen=drop" });
  assert.doesNotMatch(html(), /drop-mic-popup/);
  await click({ action: "drop-mic" });
  assert.match(html(), /drop-mic-popup/);
  assert.match(html(), /data-to="dictate"/);
  assert.match(html(), /data-to="voice" aria-label="Voice note"/);
  await click({ action: "drop-mic-mode", to: "dictate" });
  assert.match(html(), /drop-mic-choice active"\s*\n?\s*data-action="drop-mic-mode" data-to="dictate"/);
  await click({ action: "drop-mic" });
  assert.doesNotMatch(html(), /drop-mic-popup/);
});

test("drop delete options and image viewer menu render", async () => {
  const del = await loadApp({ search: "?screen=drop&drop_delete=1" });
  assert.match(del.html(), /Delete this item\?/);
  assert.match(del.html(), /Delete for me/);
  assert.match(del.html(), /Delete for everyone/);
  assert.match(del.html(), />Cancel</);
  const viewer = await loadApp({ search: "?screen=drop&drop_viewer=1" });
  assert.match(viewer.html(), />Share</);
  assert.match(viewer.html(), />Save</);
  assert.match(viewer.html(), />Copy</);
  assert.match(viewer.html(), /drop-menu-row danger/);
  // Viewer menu Delete leads to the delete options, Cancel path closes.
  await viewer.click({ action: "drop-ask-delete" });
  assert.match(viewer.html(), /Delete for everyone/);
  await viewer.click({ action: "drop-delete-done" });
  assert.doesNotMatch(viewer.html(), /Delete this item/);
});

// Update check (GitHub releases): version comparison, release parsing,
// silent automatic check, dismissible banner, working Settings button.
function loadUpdate() {
  const sandbox = {
    console, setTimeout, clearTimeout, AbortController,
    module: { exports: {} },
  };
  vm.createContext(sandbox);
  vm.runInContext(updateJs, sandbox);
  return sandbox.module.exports;
}

test("compareVersions orders releases the semver way", () => {
  const { compareVersions, isNewerVersion } = loadUpdate();
  const cases = [
    ["0.1.3", "0.1.3", 0],
    ["v0.1.3", "0.1.3", 0],
    ["0.1.4", "0.1.3", 1],
    ["0.1.2", "0.1.3", -1],
    ["0.1.10", "0.1.9", 1], // numeric, not lexicographic
    ["0.2", "0.2.0", 0], // missing segments are zero
    ["1.0.0", "0.9.9", 1],
    ["1.0.0", "1.0.0-beta", 1], // release outranks its prereleases
    ["1.0.0-beta", "1.0.0-beta.1", -1],
    ["1.0.0-beta.2", "1.0.0-beta.10", -1],
    ["1.0.0-alpha.1", "1.0.0-alpha.beta", -1], // numeric < alphanumeric
    ["1.0.0+build5", "1.0.0", 0], // build metadata never orders
  ];
  for (const [a, b, want] of cases) {
    assert.equal(compareVersions(a, b), want, `${a} vs ${b}`);
    assert.equal(compareVersions(b, a), want === 0 ? 0 : -want, `${b} vs ${a}`);
  }
  for (const bad of ["", "latest", "0.1.x", "v", null, undefined, 3]) {
    assert.equal(compareVersions(bad, "0.1.3"), null, String(bad));
    assert.equal(isNewerVersion(bad, "0.1.3"), false, String(bad));
  }
});

test("parseRelease only surfaces a newer published release", () => {
  const { parseRelease } = loadUpdate();
  const rel = (over) => ({
    tag_name: "v0.1.4",
    html_url: "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
    draft: false, prerelease: false, ...over,
  });
  assert.deepEqual({ ...parseRelease(rel(), "0.1.3") }, {
    status: "available", version: "0.1.4",
    url: "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
  });
  assert.equal(parseRelease(rel({ tag_name: "v0.1.3" }), "0.1.3").status,
    "up-to-date");
  assert.equal(parseRelease(rel({ tag_name: "v0.1.2" }), "0.1.3").status,
    "up-to-date");
  assert.equal(parseRelease(rel({ draft: true }), "0.1.3").status, "up-to-date");
  assert.equal(parseRelease(rel({ prerelease: true }), "0.1.3").status,
    "up-to-date");
  assert.equal(parseRelease(rel({ tag_name: "nightly" }), "0.1.3").status,
    "failed");
  assert.equal(parseRelease(null, "0.1.3").status, "failed");
  // A download link pointing anywhere else is never trusted.
  assert.equal(
    parseRelease(rel({ html_url: "https://example.com/evil" }), "0.1.3").url,
    "https://github.com/heyysam1/teledock/releases/latest");
  assert.equal(parseRelease(rel({ html_url: undefined }), "0.1.3").url,
    "https://github.com/heyysam1/teledock/releases/latest");
});

test("checkForUpdate hits the releases endpoint and never throws", async () => {
  const { checkForUpdate, ENDPOINT } = loadUpdate();
  assert.equal(ENDPOINT,
    "https://api.github.com/repos/heyysam1/teledock/releases/latest");
  let asked = null;
  const ok = await checkForUpdate("0.1.3", async (url) => {
    asked = url;
    return { ok: true, json: async () => ({ tag_name: "v0.2.0" }) };
  });
  assert.equal(asked, ENDPOINT);
  assert.equal(ok.status, "available");
  assert.equal(ok.version, "0.2.0");
  const httpError = await checkForUpdate("0.1.3",
    async () => ({ ok: false, status: 403, json: async () => ({}) }));
  assert.equal(httpError.status, "failed");
  const offline = await checkForUpdate("0.1.3",
    async () => { throw new Error("offline"); });
  assert.equal(offline.status, "failed");
  const badJson = await checkForUpdate("0.1.3",
    async () => ({ ok: true, json: async () => { throw new Error("x"); } }));
  assert.equal(badJson.status, "failed");
});

const newerRelease = {
  tag_name: "v0.1.4",
  html_url: "https://github.com/heyysam1/teledock/releases/tag/v0.1.4",
  draft: false, prerelease: false,
};

test("automatic check shows a dismissible banner for a newer release", async () => {
  const { html, click, storage, opened } =
    await loadApp({ github: newerRelease });
  assert.match(html(), /update-banner/);
  assert.match(html(), /Tele Dock 0\.1\.4 is available/);
  await click({ action: "open-update" });
  assert.deepEqual(opened, [newerRelease.html_url]);
  await click({ action: "dismiss-update" });
  assert.doesNotMatch(html(), /update-banner/);
  // Dismissal is remembered for this version.
  assert.equal(storage.get("tele-dock-dismissed-update"), "0.1.4");
});

test("dismissed version stays hidden until a manual check asks again", async () => {
  const { html, click, storage } = await loadApp({
    search: "?screen=settings",
    github: newerRelease,
    dismissedUpdate: "0.1.4",
  });
  assert.doesNotMatch(html(), /update-banner/);
  await click({ action: "check-updates" });
  assert.match(html(), /update-banner/);
  assert.equal(storage.has("tele-dock-dismissed-update"), false);
});

test("settings check reports up to date, and failure quietly", async () => {
  const current = await loadApp({
    search: "?screen=settings",
    github: { ...newerRelease, tag_name: "v0.1.3" },
  });
  assert.doesNotMatch(current.html(), /update-banner/);
  await current.click({ action: "check-updates" });
  assert.match(current.html(), /You're up to date/);

  const offline = await loadApp({
    search: "?screen=settings", githubFails: true,
  });
  // Automatic failure is silent: no banner, no note, app untouched.
  assert.doesNotMatch(offline.html(), /update-banner/);
  assert.doesNotMatch(offline.html(), /Couldn't check/);
  assert.match(offline.html(), /Check for updates/);
  await offline.click({ action: "check-updates" });
  assert.match(offline.html(), /Couldn't check for updates/);
});

test("updater is configured for the GitHub latest.json, pubkey pending", () => {
  const conf = JSON.parse(readDesktop("src-tauri/tauri.conf.json"));
  assert.deepEqual(conf.plugins.updater.endpoints, [
    "https://github.com/heyysam1/teledock/releases/latest/download/latest.json",
  ]);
  // Empty until the signing keypair is generated: the updater then
  // refuses (signature check cannot be disabled) and the banner falls
  // back to the release page instead of installing anything unsigned.
  assert.equal(typeof conf.plugins.updater.pubkey, "string");
  assert.equal(conf.plugins.updater.windows.installMode, "passive");
  const cap = JSON.parse(readDesktop("src-tauri/capabilities/default.json"));
  assert.ok(cap.permissions.includes("updater:default"));
  assert.match(readDesktop("src-tauri/Cargo.toml"),
    /^tauri-plugin-updater = "2"$/m);
});

function tauriBridge(invokeImpl) {
  const listeners = {};
  return {
    listeners,
    bridge: {
      core: {
        invoke: async (cmd, args) => {
          if (cmd === "get_settings") return {};
          if (cmd === "list_devices") return [];
          if (cmd === "get_connection_state") {
            return { connected_device_ids: [] };
          }
          return invokeImpl(cmd, args);
        },
      },
      event: { listen: (name, fn) => { listeners[name] = fn; } },
    },
  };
}

test("banner Download installs in-app through the Tauri updater", async () => {
  const calls = [];
  const tauri = tauriBridge(async (cmd) => {
    calls.push(cmd);
    if (cmd === "install_update") return true;
    return null;
  });
  const { html, click } = await loadApp({ github: newerRelease, tauri });
  assert.match(html(), /Tele Dock 0\.1\.4 is available/);
  await click({ action: "open-update" });
  assert.deepEqual(calls, ["install_update"]); // no browser involved
  assert.match(html(), /Downloading update… 100%/);
});

test("unsigned/unavailable updater falls back to the release page", async () => {
  const calls = [];
  const tauri = tauriBridge(async (cmd, args) => {
    calls.push([cmd, args]);
    if (cmd === "install_update") throw new Error("no pubkey");
    return null;
  });
  const { html, click } = await loadApp({ github: newerRelease, tauri });
  await click({ action: "open-update" });
  assert.match(html(), /install in the app/);
  await click({ action: "open-update" });
  assert.deepEqual(calls.map(([cmd]) => cmd),
    ["install_update", "open_release_page"]);
  assert.equal(calls[1][1].url, newerRelease.html_url);
});
