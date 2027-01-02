// Desktop frontend regressions (no Tauri): run with node --test
// tests/desktop-ui.test.mjs Loads desktop/src/app.js in a stub DOM and drives
// its real render / click paths: locked pairing state.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const appJs = readFileSync(new URL("../desktop/src/app.js", import.meta.url), "utf8");
const strings = {
  en: JSON.parse(readFileSync(new URL("../desktop/src/i18n/en.json", import.meta.url), "utf8")),
  bn: JSON.parse(readFileSync(new URL("../desktop/src/i18n/bn.json", import.meta.url), "utf8")),
};

async function loadApp({ search = "", storedSettings = null, tauri = null, fetchFails = false, boot = null } = {}) {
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
  // mirror text arriving.
  let liveEl = { scrollTop: 0, scrollHeight: 1000, clientHeight: 200 };
  let pendingMirrorHeight = null;
  const storage = new Map();
  if (storedSettings) storage.set("tele-dock-settings", JSON.stringify(storedSettings));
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
      ...(tauri ? { __TAURI__: tauri.bridge } : {}),
      ...(boot ? { __TELE_DOCK_BOOT__: boot } : {}),
    },
    location: { search },
    localStorage: {
      getItem: (k) => storage.get(k) ?? null,
      setItem: (k, v) => storage.set(k, v),
    },
    fetch: async (url) => {
      if (fetchFails) throw new Error("fetch failed");
      return {
        json: async () => (url.includes("bn.json") ? strings.bn : strings.en),
      };
    },
    document: {
      documentElement: { dataset: {} },
      getElementById: (id) => (id === "app" ? appEl : null),
      querySelector: (sel) => {
        if (sel !== ".live-input-text" ||
            !appEl.innerHTML.includes("live-input-text")) return null;
        if (htmlChanged && pendingMirrorHeight !== null) {
          liveEl = {
            scrollTop: 0,
            scrollHeight: pendingMirrorHeight,
            clientHeight: 200,
          };
          pendingMirrorHeight = null;
        }
        htmlChanged = false;
        return liveEl;
      },
    },
  };
  vm.createContext(sandbox);
  vm.runInContext(appJs, sandbox);
  // Let the async init (settings + strings + first render) settle.
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
  const click = (dataset) =>
    handlers.click({ target: { closest: () => ({ dataset }) } });
  const runTimers = () => { for (const t of timers.splice(0)) t.fn(); };
  return {
    html: () => appEl.innerHTML, click, storage, runTimers,
    liveEl: () => liveEl,
    growMirror: (h) => { pendingMirrorHeight = h; },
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
  assert.doesNotMatch(html(), /qr-frame/);
  // All six code cells are empty placeholders while locked.
  assert.equal(html().split("code-cell empty").length - 1, 6);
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

// Desktop keyboard screen
test("keyboard screen shows live mirror, pill order, real latency", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_pc=DESKTOP-PC" +
      "&kb_transport=wifi&kb_latency=12&kb_mirror=" +
      encodeURIComponent("আমি এখন লিখছি"),
  });
  assert.match(html(), /Live input/);
  assert.match(html(), /আমি এখন লিখছি/);
  assert.match(html(), /Pixel · 12 ms/);
  assert.match(html(), /DESKTOP-PC/);
  // Pill order Wi-Fi, Bluetooth, USB.
  const wifi = html().indexOf("Wi-Fi");
  const bt = html().indexOf("Bluetooth");
  const usb = html().indexOf("USB");
  assert.ok(wifi >= 0 && wifi < bt && bt < usb, "pill order");
  // Feature toggle on.
  assert.match(html(), /data-action="toggle-keyboard"[^>]*aria-checked="true"|aria-checked="true"[^>]*data-action="toggle-keyboard"/);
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
  assert.match(html(), /Pixel connected/);
  assert.match(html(), />On</);
});

test("settings keyboard rows exist and mode choice saves", async () => {
  const { html, click, storage } = await loadApp({ search: "?screen=settings" });
  assert.match(html(), /Paste long text/);
  assert.match(html(), /Shift \+ Enter/);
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

test("bluetooth pairing tab shows steps when available", async () => {
  const { html } = await loadApp({
    search: "?screen=pairing&tab=bluetooth&kb_connected=1&bt_available=1",
  });
  assert.match(html(), /Turn on Bluetooth on your phone/);
  assert.doesNotMatch(html(), /not available/);
});

test("keyboard screen has no bottom nav", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel",
  });
  assert.doesNotMatch(html(), /bottom-nav/);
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

test("keyboard not-claimed error shows a clear message", async () => {
  const { html } = await loadApp({
    search: "?screen=keyboard&kb_connected=1&kb_phone=Pixel&kb_error=keyboard_not_claimed",
  });
  assert.match(html(), /not connected yet/);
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
  assert.match(html(), /Turn on Bluetooth on your phone/);
  assert.doesNotMatch(html(), /not available/);
  // Accept loop death flips it back just as honestly.
  bluetoothAvailable = false;
  await emitTauri("transport-changed", false);
  assert.match(html(), /Bluetooth is not available on this PC/);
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
  assert.doesNotMatch(conf.app.security.csp, /script-src[^;]*unsafe-inline/);
});

test("index.html loads only boot.js; boot loads the rest in order", () => {
  const html = readDesktop("src/index.html");
  assert.match(html, /src="boot\.js"/);
  assert.doesNotMatch(html, /src="app\.js"/);
  const boot = readDesktop("src/boot.js");
  assert.match(boot, /\["i18n-en\.js", "qrcode\.js", "app\.js"\]/);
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
  vm.runInContext(appJs, sandbox); // must not throw SyntaxError
  for (let i = 0; i < 20; i++) await new Promise((r) => setImmediate(r));
  assert.equal(sandbox.window.__TELE_DOCK_APP_STARTED__, true);
  assert.match(appEl.innerHTML, /Keyboard/);
});

test("app.js declares no top-level isTauri binding", () => {
  assert.doesNotMatch(appJs, /\bconst isTauri\b/);
  assert.doesNotMatch(appJs, /\bcatch \{/); // optional catch binding, ES2019
});
