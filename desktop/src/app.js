"use strict";
(function () {
window.__TELE_DOCK_APP_STARTED__ = true;

/* Tele Dock desktop frontend (vanilla). All UI text comes from i18n/*.json. */

const APP_VERSION = "0.1.2";
const LANGS = [
  { code: "en", rtl: false }, { code: "bn", rtl: false }, { code: "hi", rtl: false },
  { code: "ur", rtl: true }, { code: "ar", rtl: true }, { code: "es", rtl: false },
  { code: "fr", rtl: false }, { code: "de", rtl: false }, { code: "pt", rtl: false },
  { code: "ru", rtl: false }, { code: "zh", rtl: false }, { code: "ja", rtl: false },
  { code: "ko", rtl: false }, { code: "id", rtl: false }, { code: "tr", rtl: false },
];

/* Settings schema mirrors */
const DEFAULT_SETTINGS = {
  schema_version: 1,
  theme: "dark",
  language: "en",
  auto_reconnect: true,
  notifications: true,
  haptic_feedback: true,
  keyboard_mode: "live",
  keyboard_paste_long_text: false,
  newline_behavior: "enter",
  microphone: {
    noise_cancellation: true, nc_strength: "medium", gain_db: 0,
    muted: false, codec: "opus", wpm_enabled: false,
  },
  webcam: { resolution: "720p", fps: 30, camera: "front" },
  connection_priority: ["wifi", "usb", "bluetooth"],
  start_with_windows: false,
  minimize_to_tray: true,
  launch_minimized: false,
  keyboard_per_app_enabled: false,
  active_mic_preset_id: "flat",
  active_speaker_preset_id: "flat",
  updated_at: 0,
  shared_updated_at: null,
  updated_by: "desktop",
};
/* Shared fields sync; device-only fields never bump the shared stamp. */
const SHARED_KEYS = [
  "theme", "language", "auto_reconnect", "notifications", "keyboard_mode",
  "keyboard_paste_long_text", "newline_behavior", "microphone", "webcam",
  "connection_priority",
];

const state = {
  screen: "home",           // home | pairing | devices | settings | tray (preview)
  pairTab: "wifi",          // wifi | bluetooth | usb
  manualOpen: false,
  settings: structuredClone(DEFAULT_SETTINGS),
  lastSavedSettings: null,  // snapshot for shared-vs-device stamp decision
  devices: [],
  connectedIds: [],         // device ids with a live session (real state)
  pairing: null,            // { code, qr_payload, pc_name, fingerprint_short, host, port, expires_at_ms, locked, locked_until_ms }
  pairConfirmQueue: [],     // [{ id, phone_name, phone_fingerprint_short, pc_fingerprint_short, expires_at_ms }]
                            // FIFO: a second request never overwrites the
                            // first
  strings: {},
  resetArmed: false,
  /*
   * Keyboard state (real, from Rust keyboard-state events; latency only when
   * measured, mirror is the Live Input text).
   */
  keyboard: {
    connected: false, device_id: null, phone_name: null, pc_name: "",
    transport: null, latency_ms: null, feature_on: false,
    mirror: "", error_code: null, bluetooth_available: false,
  },
  transportInfo: { usb_host: null, bluetooth_available: false },
  /*
   * Pill slide-back: transient display while an unavailable path animates in
   * and back to the active one.
   */
  pillDisplay: undefined, // undefined = show active; null = none; else transport id
  pillTimer: null,
  removeArmedId: null,
  deleteArmedId: null,
  updateNote: false,
};

const params = new URLSearchParams(location.search);
const invoke = window.__TAURI__ && window.__TAURI__.core
  ? window.__TAURI__.core.invoke
  : null;
const inTauri = typeof invoke === "function";

/* I18n */
async function loadStrings(lang) {
  /* Bundled English is the floor: a failed fetch must never blank the UI. */
  let en = window.TELE_DOCK_STRINGS_EN || {};
  try {
    en = await (await fetch("i18n/en.json")).json();
  } catch (e) { /* keep bundled strings */ }
  if (lang === "en") return en;
  try {
    const local = await (await fetch(`i18n/${lang}.json`)).json();
    const merged = { ...en };
    for (const [k, v] of Object.entries(local)) {
      if (!k.startsWith("_")) merged[k] = v;
    }
    return merged;
  } catch (e) {
    return en;
  }
}
function t(key, vars) {
  let s = state.strings[key] || key;
  if (vars) for (const [k, v] of Object.entries(vars)) s = s.replace(`{${k}}`, v);
  return s;
}
function applyLocale() {
  const lang = state.settings.language;
  const meta = LANGS.find((l) => l.code === lang) || LANGS[0];
  document.documentElement.lang = lang;
  document.documentElement.dir = meta.rtl ? "rtl" : "ltr";
  document.documentElement.dataset.theme = state.settings.theme;
}

/* Icons (filled) */
function wifiIcon(size) {
  const cx = 12, cy = 19.5;
  const arc = (r, w) => {
    const a1 = (225 * Math.PI) / 180, a2 = (315 * Math.PI) / 180;
    const p = (rr, a) => `${(cx + rr * Math.cos(a)).toFixed(2)} ${(cy + rr * Math.sin(a)).toFixed(2)}`;
    return `<path d="M${p(r, a1)} A${r} ${r} 0 0 1 ${p(r, a2)} L${p(r - w, a2)} A${r - w} ${r - w} 0 0 0 ${p(r - w, a1)} Z"/>`;
  };
  return `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="currentColor">${arc(10.5, 2.6)}${arc(6.6, 2.6)}<circle cx="12" cy="19" r="2.1"/></svg>`;
}
function gearIcon(size) {
  let spokes = "";
  for (let i = 0; i < 8; i++) {
    spokes += `<rect x="10.8" y="1.8" width="2.4" height="5" rx="1.1" transform="rotate(${i * 45} 12 12)"/>`;
  }
  return `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="currentColor">${spokes}<path fill-rule="evenodd" d="M12 4.6a7.4 7.4 0 1 0 0 14.8 7.4 7.4 0 0 0 0-14.8Zm0 4.6a2.8 2.8 0 1 0 0 5.6 2.8 2.8 0 0 0 0-5.6Z"/></svg>`;
}
const ICONS = {
  home: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M12 3.2 21.5 11.6a.8.8 0 0 1-.55 1.4H19v7.2a.8.8 0 0 1-.8.8h-4.4v-6.2H10.2V21H5.8a.8.8 0 0 1-.8-.8V13H3.05a.8.8 0 0 1-.55-1.4L12 3.2Z"/></svg>`,
  phone: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M8.5 2h7A2.5 2.5 0 0 1 18 4.5v15A2.5 2.5 0 0 1 15.5 22h-7A2.5 2.5 0 0 1 6 19.5v-15A2.5 2.5 0 0 1 8.5 2Zm-1 3.2v12.6h9V5.2h-9ZM12 20.4a1.25 1.25 0 1 0 0-2.5 1.25 1.25 0 0 0 0 2.5Z"/></svg>`,
  gear: gearIcon,
  keyboard: (s) => {
    let keys = "";
    for (const y of [9.4, 12.6]) for (let i = 0; i < 6; i++)
      keys += `<rect x="${4.6 + i * 2.65}" y="${y}" width="1.8" height="1.8" rx="0.5" style="fill:var(--cut,var(--bg))"/>`;
    keys += `<rect x="8" y="15.6" width="8" height="1.7" rx="0.85" style="fill:var(--cut,var(--bg))"/>`;
    return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><rect x="2.4" y="6" width="19.2" height="12" rx="2.6"/>${keys}</svg>`;
  },
  mic: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><rect x="9" y="2.4" width="6" height="11.2" rx="3"/><path d="M5.4 11a6.6 6.6 0 0 0 13.2 0h-2.3a4.3 4.3 0 0 1-8.6 0H5.4Z"/><rect x="11" y="17.6" width="2" height="3.2"/><rect x="8" y="20.8" width="8" height="1.7" rx="0.85"/></svg>`,
  webcam: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><rect x="2.6" y="6.8" width="13.4" height="10.4" rx="3"/><circle cx="9.3" cy="12" r="3.1" style="fill:var(--cut,var(--bg))"/><circle cx="9.3" cy="12" r="1.45"/><path d="M16.8 10.1 21.4 7.4v9.2l-4.6-2.7Z"/></svg>`,
  wifi: wifiIcon,
  bluetooth: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M15.6 12 19.2 8.4 13.6 2.8v7.2L9.6 6 8.1 7.5l4.5 4.5-4.5 4.5 1.5 1.5 4-4v7.2l5.6-5.6L15.6 12Zm-1.1-5.4 2.4 2.3-2.4 2.4V6.6Zm0 10.8v-4.7l2.4 2.4-2.4 2.3Z"/></svg>`,
  usb: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M8.6 2.2h2.2v5.4H8.6V2.2Zm4.6 0h2.2v5.4h-2.2V2.2ZM5.8 7.6h12.4v3.2a6.2 6.2 0 0 1-5.1 6.1v4.9h-2.2v-4.9a6.2 6.2 0 0 1-5.1-6.1V7.6Z"/></svg>`,
  back: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M15.6 4.4 8 12l7.6 7.6 1.9-1.9L11.8 12l5.7-5.7-1.9-1.9Z"/></svg>`,
  plus: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M11 4.6h2v6.4h6.4v2H13v6.4h-2V13H4.6v-2H11V4.6Z"/></svg>`,
  qr: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M3.6 3.6h7v7h-7v-7Zm2 2v3h3v-3h-3ZM13.4 3.6h7v7h-7v-7Zm2 2v3h3v-3h-3ZM3.6 13.4h7v7h-7v-7Zm2 2v3h3v-3h-3Z"/><rect x="13.4" y="13.4" width="3.1" height="3.1"/><rect x="17.3" y="17.3" width="3.1" height="3.1"/><rect x="17.3" y="13.4" width="3.1" height="1.6"/><rect x="13.4" y="17.3" width="1.6" height="3.1"/></svg>`,
  grip: (s) => {
    let dots = "";
    for (const x of [9, 15]) for (const y of [6, 12, 18]) dots += `<circle cx="${x}" cy="${y}" r="1.9"/>`;
    return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor">${dots}</svg>`;
  },
  lock: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M12 2.8a5.2 5.2 0 0 1 5.2 5.2v2.6h1.3A2.5 2.5 0 0 1 21 13.1v6.1a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 19.2v-6.1a2.5 2.5 0 0 1 2.5-2.5h1.3V8A5.2 5.2 0 0 1 12 2.8Zm0 2.6a2.6 2.6 0 0 0-2.6 2.6v2.6h5.2V8A2.6 2.6 0 0 0 12 5.4Z"/><circle cx="12" cy="15.8" r="1.9" style="fill:var(--card-2)"/></svg>`,
};
const icon = (name, size = 22) => ICONS[name](size);

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) =>
    ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

/*
 * Backend bridge: in the Tauri app every call goes to Rust commands
 * backed by tele-dock-core.
 */
async function backendLoadSettings() {
  if (inTauri) {
    try {
      const s = await Promise.race([
        invoke("get_settings"),
        new Promise((_, reject) =>
          setTimeout(() => reject(new Error("settings timeout")), 3000)),
      ]);
      return { ...structuredClone(DEFAULT_SETTINGS), ...s };
    } catch (e) { return structuredClone(DEFAULT_SETTINGS); }
  }
  try {
    const raw = localStorage.getItem("tele-dock-settings");
    if (raw) return { ...structuredClone(DEFAULT_SETTINGS), ...JSON.parse(raw) };
  } catch (e) { /* preview storage unavailable */ }
  return structuredClone(DEFAULT_SETTINGS);
}
async function saveSettings() {
  const now = Date.now();
  const prev = state.lastSavedSettings || DEFAULT_SETTINGS;
  const sharedChanged = SHARED_KEYS.some(
    (k) => JSON.stringify(state.settings[k]) !== JSON.stringify(prev[k]));
  state.settings.updated_at = now;
  if (sharedChanged) state.settings.shared_updated_at = now;
  else if (state.settings.shared_updated_at == null)
    state.settings.shared_updated_at = prev.updated_at || 0;
  state.settings.updated_by = "desktop";
  state.lastSavedSettings = structuredClone(state.settings);
  if (inTauri) {
    try { await invoke("set_settings", { settings: state.settings }); } catch (e) { /* keep UI state */ }
  } else {
    try { localStorage.setItem("tele-dock-settings", JSON.stringify(state.settings)); } catch (e) { /* ignore */ }
  }
}
async function refreshPairing() {
  if (!inTauri) { state.pairing = null; return; }
  try { state.pairing = await invoke("get_pairing_info"); }
  catch (e) { state.pairing = null; }
}
async function refreshTransportInfo() {
  if (!inTauri) return;
  try {
    state.transportInfo = await invoke("get_transport_info");
    if (state.pairing) {
      state.pairing.usb_host = state.transportInfo.usb_host;
      state.pairing.bluetooth_available = state.transportInfo.bluetooth_available;
    }
  } catch (e) { /* keep last known */ }
}
async function refreshDevices() {
  if (!inTauri) { state.devices = []; state.connectedIds = []; return; }
  try { state.devices = await invoke("list_devices"); }
  catch (e) { state.devices = []; }
  try {
    const info = await invoke("get_connection_state");
    state.connectedIds = info.connected_device_ids || [];
  } catch (e) { state.connectedIds = []; }
}
function connectedDevice() {
  return state.devices.find((d) => state.connectedIds.includes(d.id)) || null;
}
/* Real QR from the exact payload the phone scans (vendored qrcode.js). */
function qrSvg(payload) {
  if (!payload || typeof qrcode !== "function") return null;
  try {
    const qr = qrcode(0, "M");
    qr.addData(payload);
    qr.make();
    return qr.createSvgTag({ cellSize: 4, margin: 0, scalable: true });
  } catch (e) { return null; }
}

/* Shared pieces */
const FEATURES = [
  { id: "keyboard", icon: "keyboard", label: "feature_keyboard" },
  { id: "microphone", icon: "mic", label: "feature_microphone" },
  { id: "webcam", icon: "webcam", label: "feature_webcam" },
];
function header(backTo) {
  return `<header class="header">
    ${backTo ? `<button class="back-btn" data-action="back" data-to="${backTo}" aria-label="${t("back")}">${icon("back", 20)}</button>` : ""}
    <div class="brand">Tele <span class="dock">Dock</span></div>
    <div class="spacer"></div>
    <div class="status-dot ${state.connectedIds.length ? "live" : ""}" aria-hidden="true"></div>
  </header>`;
}
function bottomNav(active) {
  const item = (id, ic, label) =>
    `<button data-action="nav" data-to="${id}" class="${active === id ? "active" : ""}">${icon(ic, 20)}<span>${t(label)}</span></button>`;
  return `<nav class="bottom-nav">
    ${item("home", "home", "nav_home")}
    ${item("devices", "phone", "nav_devices")}
    ${item("settings", "gear", "nav_settings")}
  </nav>`;
}
function toggle(id, on, disabled = false) {
  return `<button class="toggle" role="switch" aria-checked="${on}" ${disabled ? "disabled" : ""}
    data-action="toggle" data-id="${id}" aria-label="${id}"></button>`;
}

/* Connection pill: order Wi-Fi, Bluetooth, USB everywhere. */
const PILL_ORDER = ["wifi", "bluetooth", "usb"];
function pillTap(active, tapped) {
  if (tapped === active) return { display: active, revert: false };
  return { display: tapped, revert: true };
}
function connectionPill(active) {
  const display = state.pillDisplay !== undefined ? state.pillDisplay : active;
  const index = PILL_ORDER.indexOf(display);
  const labels = { wifi: "tab_wifi", bluetooth: "tab_bluetooth", usb: "tab_usb" };
  const icons = { wifi: "wifi", bluetooth: "bluetooth", usb: "usb" };
  return `<div class="conn-pill" role="tablist">
    <div class="conn-pill-thumb ${index < 0 ? "hidden" : ""}"
      style="--pill-index:${Math.max(index, 0)}"></div>
    ${PILL_ORDER.map((id) => `<button role="tab" data-action="pill" data-to="${id}"
      class="${display === id ? "active" : ""}" aria-selected="${active === id}">
      ${icon(icons[id], 17)}${t(labels[id])}</button>`).join("")}
  </div>`;
}
function keyboardErrorText(code) {
  const key = {
    keyboard_busy: "keyboard_error_busy",
    keyboard_not_claimed: "keyboard_error_not_claimed",
    keyboard_off: "keyboard_error_off",
    keyboard_blocked_app: "keyboard_error_blocked_app",
    elevated_window: "keyboard_error_elevated",
    inject_failed_partial: "keyboard_error_partial",
    inject_failed: "keyboard_error_inject_failed",
    bad_keyboard_message: "keyboard_error_inject_failed",
  }[code];
  return key ? t(key) : null;
}

/* Screens */
function homeScreen() {
  const [kb, mic, cam] = FEATURES;
  const connected = connectedDevice();
  return `${header()}
  <main class="main">
    <section class="card status-card">
      <div class="status-icon">${icon("phone", 26)}</div>
      <div class="feature-grow">
        <div class="status-title">${connected
          ? escapeHtml(t("home_connected", { phone: connected.name }))
          : t("home_disconnected")}</div>
        <div class="status-sub">${connected ? t("devices_connected") : t("home_no_phone")}</div>
      </div>
    </section>
    <section class="card feature-wide feature-link" data-action="nav" data-to="keyboard"
      role="button" tabindex="0">
      <div class="feature-icon" style="--cut:var(--card-2)">${icon(kb.icon, 26)}</div>
      <div class="feature-grow">
        <div class="feature-name">${t(kb.label)}</div>
        <div class="feature-state">${connected
          ? t(state.keyboard.feature_on ? "feature_on" : "feature_off")
          : t("feature_waiting")}</div>
      </div>
      <button class="toggle" role="switch"
        aria-checked="${!!(connected && state.keyboard.feature_on)}"
        ${connected ? "" : "disabled"}
        data-action="toggle-keyboard" aria-label="${t(kb.label)}"></button>
    </section>
    <div class="feature-grid">
      ${[mic, cam].map((f) => `
      <section class="card feature-tile">
        <div class="feature-icon" style="--cut:var(--card-2)">${icon(f.icon, 26)}</div>
        <div>
          <div class="feature-name">${t(f.label)}</div>
          <div class="feature-state">${t("feature_waiting")}</div>
        </div>
        <div class="feature-foot">${toggle(f.id, false, true)}</div>
      </section>`).join("")}
    </div>
    <button class="btn-primary" data-action="nav" data-to="pairing">${icon("plus", 20)}${t("home_pair_phone")}</button>
  </main>
  ${bottomNav("home")}`;
}

/*
 * Desktop Keyboard: Live Input box with the text anchored at the top,
 * connection pill, real names/latency, toggle.
 */
function keyboardScreen() {
  const k = state.keyboard;
  const error = k.error_code ? keyboardErrorText(k.error_code) : null;
  const meta = [];
  if (k.connected && k.phone_name) meta.push(escapeHtml(k.phone_name));
  if (k.connected && k.latency_ms != null)
    meta.push(escapeHtml(t("keyboard_latency", { ms: k.latency_ms })));
  return `${header("home")}
  <main class="main">
    <section class="card live-input-card">
      <div class="code-label" style="text-align:start">${t("keyboard_live_input")}</div>
      <div class="live-input-text">${escapeHtml(k.mirror || "")}<span class="live-cursor"></span></div>
    </section>
    ${error ? `<div class="keyboard-error">${escapeHtml(error)}</div>` : ""}
    ${connectionPill(k.connected ? k.transport : null)}
    <section class="card keyboard-meta-card">
      <div class="feature-grow">
        <div class="device-name">${meta.length ? meta.join(" · ") : t("home_no_phone")}</div>
        ${k.connected && k.pc_name ? `<div class="device-sub">${escapeHtml(k.pc_name)}</div>` : ""}
      </div>
      <button class="toggle" role="switch" aria-checked="${!!(k.connected && k.feature_on)}"
        ${k.connected ? "" : "disabled"}
        data-action="toggle-keyboard" aria-label="${t("feature_keyboard")}"></button>
    </section>
  </main>
`;
}

function codeCells() {
  /* While locked no code is shown: it cannot pair until the lock lifts. */
  const code = state.pairing && !state.pairing.locked && state.pairing.code
    ? String(state.pairing.code) : "";
  return `<div class="code-cells">${Array.from({ length: 6 }, (_, i) =>
    code[i]
      ? `<div class="code-cell">${escapeHtml(code[i])}</div>`
      : `<div class="code-cell empty">•</div>`).join("")}</div>`;
}
function pairingScreen() {
  const tabs = [
    { id: "wifi", icon: "wifi", label: "tab_wifi" },
    { id: "bluetooth", icon: "bluetooth", label: "tab_bluetooth" },
    { id: "usb", icon: "usb", label: "tab_usb" },
  ];
  let body = "";
  const locked = !!(state.pairing && state.pairing.locked);
  if (locked) {
    /* Locked state only: no QR/code that would fail, just when to retry. */
    const seconds = state.pairing.locked_until_ms
      ? Math.max(0, Math.ceil((state.pairing.locked_until_ms - Date.now()) / 1000))
      : 0;
    body = `<div class="pair-big-icon">${icon("lock", 38)}</div>
      <div class="pair-locked-title">${t("pair_locked")}</div>
      <p class="pair-hint" id="pair-locked-countdown">${escapeHtml(
        t("pair_locked_retry", { seconds }))}</p>`;
  } else if (state.pairTab === "wifi") {
    const svg = state.pairing ? qrSvg(state.pairing.qr_payload) : null;
    body = `<div class="qr-frame"><div class="qr-inner ${svg ? "" : "empty"}">${svg || icon("qr", 64)}</div></div>
      <p class="pair-hint">${t("pair_scan")}</p>
      ${state.pairing ? `<p class="pair-meta">
        ${escapeHtml(t("pair_address", { address: `${state.pairing.host}:${state.pairing.port}` }))}<br>
        ${escapeHtml(t("pair_fingerprint", { fingerprint: state.pairing.fingerprint_short || "" }))}
      </p>` : ""}`;
  } else if (state.pairTab === "bluetooth") {
    const btAvailable = state.transportInfo.bluetooth_available ||
      (state.pairing && state.pairing.bluetooth_available);
    body = btAvailable
      ? `<div class="pair-big-icon">${icon("bluetooth", 38)}</div>
      <div class="usb-steps">
      ${["pair_bt_step1", "pair_bt_step2"].map((k, i) =>
        `<div class="usb-step"><span class="step-num">${i + 1}</span><span>${t(k)}</span></div>`).join("")}
      </div>`
      : `<div class="pair-big-icon">${icon("bluetooth", 38)}</div>
      <p class="pair-hint">${t("pair_bluetooth_unavailable")}</p>`;
  } else {
    body = `<div class="usb-steps">
      ${["pair_usb_step1", "pair_usb_step2", "pair_usb_step3"].map((k, i) =>
        `<div class="usb-step"><span class="step-num">${i + 1}</span><span>${t(k)}</span></div>`).join("")}
    </div>
    ${state.pairing && state.pairing.usb_host ? `<p class="pair-meta">${escapeHtml(
      t("pair_usb_address", { address: `${state.pairing.usb_host}:${state.pairing.port}` }))}</p>` : ""}`;
  }
  return `${header("home")}
  <main class="main">
    <div class="segmented" role="tablist">
      ${tabs.map((tab) => `<button role="tab" data-action="pair-tab" data-to="${tab.id}"
        class="${state.pairTab === tab.id ? "active" : ""}">${icon(tab.icon, 18)}${t(tab.label)}</button>`).join("")}
    </div>
    <section class="card pair-card">${body}</section>
    <section class="card code-card">
      <div class="code-label">${t("pair_code")}</div>
      ${codeCells()}
      ${!locked && state.pairing && state.pairing.expires_at_ms
        ? `<p class="pair-meta" id="pair-countdown">${escapeHtml(t("pair_expires", {
            seconds: Math.max(0, Math.ceil((state.pairing.expires_at_ms - Date.now()) / 1000)),
          }))}</p>`
        : ""}
      ${locked ? "" : `<button class="btn-quiet" data-action="manual">${t("pair_manual")}</button>
      ${state.manualOpen ? `<p class="manual-hint">${t("pair_manual_hint")}</p>` : ""}`}
    </section>
  </main>
  ${bottomNav("home")}`;
}

function devicesScreen() {
  const list = state.devices.filter((d) => !d.revoked);
  const revoked = state.devices.filter((d) => d.revoked);
  const activeRows = list.map((d) => `
      <section class="card device-row">
        <div class="status-icon">${icon("phone", 24)}</div>
        <div class="feature-grow">
          <div class="device-name">${escapeHtml(d.name)}</div>
          <div class="device-sub">${state.connectedIds.includes(d.id)
            ? t("devices_connected") : t("home_disconnected")}</div>
        </div>
        <button class="remove-btn" data-action="revoke" data-id="${escapeHtml(d.id)}">
          ${state.removeArmedId === d.id ? t("device_remove_confirm") : t("device_remove")}
        </button>
      </section>`).join("");
  // Revoked phones stay visible so the stale record can be deleted for good
  // (it no longer blocks the phone re-pairing with a new key).
  const revokedRows = revoked.map((d) => `
      <section class="card device-row">
        <div class="status-icon">${icon("phone", 24)}</div>
        <div class="feature-grow">
          <div class="device-name">${escapeHtml(d.name)}</div>
          <div class="device-sub">${t("device_revoked")}</div>
        </div>
        <button class="remove-btn" data-action="delete-device" data-id="${escapeHtml(d.id)}">
          ${state.deleteArmedId === d.id ? t("device_delete_confirm") : t("device_delete")}
        </button>
      </section>`).join("");
  const body = list.length === 0 && revoked.length === 0
    ? `<section class="card empty-card">
        <div class="empty-icon">${icon("phone", 36)}</div>
        <div class="empty-title">${t("devices_empty_title")}</div>
        <p class="empty-hint">${t("devices_empty_hint")}</p>
      </section>`
    : activeRows + revokedRows;
  return `${header()}
  <main class="main">
    ${body}
    ${list.length || revoked.length ? `<div style="flex:1"></div>` : ""}
    <button class="btn-primary" data-action="nav" data-to="pairing">${icon("plus", 20)}${t("devices_pair_new")}</button>
  </main>
  ${bottomNav("devices")}`;
}

function settingRow(labelKey, control, subKey) {
  return `<div class="setting-row">
    <div class="setting-label">${t(labelKey)}${subKey ? `<div class="setting-sub">${t(subKey)}</div>` : ""}</div>
    ${control}
  </div>`;
}
function settingsScreen() {
  const s = state.settings;
  const connLabel = { wifi: "tab_wifi", usb: "tab_usb", bluetooth: "tab_bluetooth" };
  return `${header()}
  <main class="main scroll" id="settings-main">
    <div class="section-label">${t("settings_appearance")}</div>
    <section class="card settings-card">
      ${settingRow("settings_theme", `<div class="segmented theme-segmented">
        <button data-action="theme" data-to="dark" class="${s.theme === "dark" ? "active" : ""}">${t("theme_dark")}</button>
        <button data-action="theme" data-to="light" class="${s.theme === "light" ? "active" : ""}">${t("theme_light")}</button>
      </div>`)}
      ${settingRow("settings_language", `<select class="lang-select" data-action-change="language" aria-label="${t("settings_language")}">
        ${LANGS.map((l) => `<option value="${l.code}" ${s.language === l.code ? "selected" : ""}>${t(`lang_${l.code}`)}</option>`).join("")}
      </select>`)}
    </section>

    <div class="section-label">${t("settings_connection")}</div>
    <section class="card settings-card">
      ${settingRow("settings_auto_reconnect", toggle("auto_reconnect", s.auto_reconnect))}
      ${settingRow("settings_notifications", toggle("notifications", s.notifications))}
      <div style="padding:12px 0 6px">
        <div class="setting-label" style="margin-bottom:4px">${t("settings_connection_priority")}</div>
        <div id="priority-list">
        ${s.connection_priority.map((c, i) => `
          <div class="priority-row" draggable="true" tabindex="0" data-conn="${c}">
            <span class="priority-order">${i + 1}</span>
            <span class="priority-name">${t(connLabel[c])}</span>
            <span class="grip">${icon("grip", 18)}</span>
          </div>`).join("")}
        </div>
      </div>
    </section>

    <div class="section-label">${t("settings_keyboard")}</div>
    <section class="card settings-card">
      ${settingRow("settings_keyboard_mode", `<div class="segmented theme-segmented">
        <button data-action="setting-choice" data-key="keyboard_mode" data-to="live" class="${s.keyboard_mode === "live" ? "active" : ""}">${t("mode_live")}</button>
        <button data-action="setting-choice" data-key="keyboard_mode" data-to="compose" class="${s.keyboard_mode === "compose" ? "active" : ""}">${t("mode_compose")}</button>
      </div>`)}
      ${settingRow("settings_newline", `<div class="segmented theme-segmented">
        <button data-action="setting-choice" data-key="newline_behavior" data-to="enter" class="${s.newline_behavior === "enter" ? "active" : ""}">${t("newline_enter")}</button>
        <button data-action="setting-choice" data-key="newline_behavior" data-to="shift_enter" class="${s.newline_behavior === "shift_enter" ? "active" : ""}">${t("newline_shift_enter")}</button>
      </div>`)}
      ${settingRow("settings_paste_long", toggle("keyboard_paste_long_text", s.keyboard_paste_long_text))}
      ${settingRow("settings_per_app_keyboard", toggle("keyboard_per_app_enabled", s.keyboard_per_app_enabled))}
    </section>

    <div class="section-label">${t("settings_windows")}</div>
    <section class="card settings-card">
      ${settingRow("settings_start_with_windows", toggle("start_with_windows", s.start_with_windows))}
      ${settingRow("settings_minimize_to_tray", toggle("minimize_to_tray", s.minimize_to_tray))}
      ${settingRow("settings_launch_minimized", toggle("launch_minimized", s.launch_minimized))}
    </section>

    <div class="section-label">${t("settings_about")}</div>
    <section class="card settings-card">
      <div class="about-row">
        <div class="setting-label">Tele <span style="color:var(--accent)">Dock</span>
          <div class="setting-sub">${t("settings_version", { version: APP_VERSION })}</div>
        </div>
      </div>
      <div style="padding:4px 0 14px">
        <button class="btn-quiet" data-action="check-updates">${t("settings_check_updates")}</button>
        ${state.updateNote ? `<p class="update-note">${t("settings_updates_unavailable")}</p>` : ""}
      </div>
    </section>

    <button class="btn-quiet btn-danger-text" data-action="reset">
      ${state.resetArmed ? t("settings_reset_confirm") : t("settings_reset")}
    </button>
    <div style="height:6px"></div>
  </main>
  ${bottomNav("settings")}`;
}

function trayScreen() {
  const connected = connectedDevice();
  return `<div class="tray-wrap"><div class="tray-panel">
    <div class="tray-phone">
      <div class="status-icon" style="width:42px;height:42px">${icon("phone", 22)}</div>
      <div>
        <div class="device-name">${connected ? escapeHtml(connected.name) : t("home_no_phone")}</div>
        <div class="device-sub">${connected ? t("devices_connected") : t("home_disconnected")}</div>
      </div>
    </div>
    <div class="tray-divider"></div>
    ${FEATURES.map((f) => {
      const stateText = f.id === "keyboard" && connected
        ? t(state.keyboard.feature_on ? "feature_on" : "feature_off")
        : t("feature_waiting");
      const inner = `${icon(f.icon, 20)}<span>${t(f.label)}</span><span class="feature-state">${stateText}</span>`;
      return f.id === "keyboard"
        ? `<button class="tray-row" style="--cut:var(--card)" data-action="nav" data-to="keyboard">${inner}</button>`
        : `<div class="tray-row" style="--cut:var(--card)">${inner}</div>`;
    }).join("")}
    ${connected && state.keyboard.latency_ms != null
      ? `<div class="tray-row"><span class="feature-state">${escapeHtml(
          t("keyboard_latency", { ms: state.keyboard.latency_ms }))}</span></div>` : ""}
    <div class="tray-divider"></div>
    <button class="tray-row" data-action="nav" data-to="home">${icon("home", 20)}<span>${t("tray_open")}</span></button>
    <button class="tray-row" data-action="nav" data-to="settings">${icon("gear", 20)}<span>${t("tray_settings")}</span></button>
    <button class="tray-quit">${t("tray_quit")}</button>
  </div></div>`;
}

/* Render + events */
const app = document.getElementById("app");
/*
 * Live Input mirror follows new text at the bottom, unless the user has
 * scrolled up to read earlier text.
 */
function mirrorShouldFollow(el) {
  if (!el) return true;
  return el.scrollHeight - el.scrollTop - el.clientHeight <= 48;
}
function render() {
  const scrollEl = document.getElementById("settings-main");
  const scrollTop = scrollEl ? scrollEl.scrollTop : 0;
  const liveEl = document.querySelector(".live-input-text");
  const liveScroll = liveEl ? liveEl.scrollTop : 0;
  const followMirror = mirrorShouldFollow(liveEl);
  const screens = {
    home: homeScreen, pairing: pairingScreen, devices: devicesScreen,
    settings: settingsScreen, tray: trayScreen, keyboard: keyboardScreen,
  };
  app.innerHTML = (screens[state.screen] || homeScreen)() + confirmOverlay();
  const next = document.getElementById("settings-main");
  if (next) next.scrollTop = scrollTop;
  const nextLive = document.querySelector(".live-input-text");
  if (nextLive) {
    nextLive.scrollTop = followMirror ? nextLive.scrollHeight : liveScroll;
  }
  bindPriorityDrag();
}
function confirmOverlay() {
  const c = state.pairConfirmQueue[0];
  if (!c) return "";
  const waiting = state.pairConfirmQueue.length - 1;
  return `<div class="confirm-overlay"><section class="confirm-card">
    <div class="confirm-title">${escapeHtml(t("pair_confirm_title", { phone: c.phone_name }))}</div>
    <p class="confirm-body">${escapeHtml(t("pair_confirm_body", {
      phone_code: c.phone_fingerprint_short, pc_code: c.pc_fingerprint_short,
    }))}</p>
    ${c.expires_at_ms ? `<p class="confirm-body" id="pair-confirm-countdown">${escapeHtml(
      t("pair_confirm_expires", {
        seconds: Math.max(0, Math.ceil((c.expires_at_ms - Date.now()) / 1000)),
      }))}</p>` : ""}
    ${waiting > 0 ? `<p class="confirm-body">${escapeHtml(
      t("pair_confirm_queue", { count: waiting }))}</p>` : ""}
    <div class="confirm-actions">
      <button class="btn-quiet" data-action="pair-reject">${t("pair_confirm_reject")}</button>
      <button class="btn-primary" data-action="pair-accept">${t("pair_confirm_accept")}</button>
    </div>
  </section></div>`;
}
async function go(screen) {
  state.screen = screen;
  state.resetArmed = false;
  state.removeArmedId = null;
  state.deleteArmedId = null;
  if (screen === "pairing") await refreshPairing();
  if (screen === "devices" || screen === "home") await refreshDevices();
  if ((screen === "keyboard" || screen === "home") && inTauri) {
    try { state.keyboard = await invoke("get_keyboard_state"); } catch (e) { /* keep */ }
  }
  render();
}

app.addEventListener("click", async (e) => {
  const el = e.target.closest("[data-action]");
  if (!el) return;
  const { action, to, id } = el.dataset;
  if (action === "nav" || action === "back") await go(to);
  else if (action === "pair-tab") {
    state.pairTab = to;
    render();
    if (inTauri) {
      if (to === "bluetooth") {
        try { await invoke("retry_bluetooth"); } catch (e) { /* unavailable */ }
      }
      await refreshTransportInfo();
      render();
    }
  }
  else if (action === "pill") {
    const active = state.keyboard.connected ? state.keyboard.transport : null;
    const decision = pillTap(active, to);
    state.pillDisplay = decision.display;
    render();
    if (state.pillTimer) clearTimeout(state.pillTimer);
    if (decision.revert) {
      state.pillTimer = setTimeout(() => {
        state.pillDisplay = undefined;
        render();
      }, 380);
    } else {
      state.pillDisplay = undefined;
    }
  }
  else if (action === "toggle-keyboard") {
    const next = !state.keyboard.feature_on;
    state.keyboard.feature_on = next;
    render();
    if (inTauri) {
      try { state.keyboard.feature_on = await invoke("set_keyboard_feature", { on: next }); }
      catch (e) { state.keyboard.feature_on = !next; }
      render();
    }
  }
  else if (action === "setting-choice") {
    state.settings[el.dataset.key] = to;
    render(); await saveSettings();
  }
  else if (action === "pair-accept" || action === "pair-reject") {
    // Answer the head of the queue; the next waiting request (if any) is
    // shown next instead of having been overwritten.
    const c = state.pairConfirmQueue.shift();
    render();
    if (c && inTauri) {
      try { await invoke("respond_pairing", { id: c.id, accept: action === "pair-accept" }); }
      catch (e) { /* connection thread times out and rejects */ }
    }
  }
  else if (action === "manual") { state.manualOpen = !state.manualOpen; render(); }
  else if (action === "theme") {
    state.settings.theme = to;
    applyLocale(); render(); await saveSettings();
  } else if (action === "toggle") {
    if (id in state.settings && typeof state.settings[id] === "boolean") {
      state.settings[id] = !state.settings[id];
      render(); await saveSettings();
    }
  } else if (action === "revoke") {
    if (state.removeArmedId !== id) { state.removeArmedId = id; render(); return; }
    if (inTauri) { try { await invoke("revoke_device", { id }); } catch (e) { /* keep list */ } }
    state.removeArmedId = null;
    await refreshDevices(); render();
  } else if (action === "delete-device") {
    if (state.deleteArmedId !== id) { state.deleteArmedId = id; render(); return; }
    if (inTauri) { try { await invoke("delete_device", { id }); } catch (e) { /* keep list */ } }
    state.deleteArmedId = null;
    await refreshDevices(); render();
  } else if (action === "check-updates") {
    state.updateNote = true; render();
  } else if (action === "reset") {
    if (!state.resetArmed) { state.resetArmed = true; render(); return; }
    const lang = state.settings.language;
    /*
     * Unknown fields from a newer version survive reset, like Android: they
     * ride along flattened in the settings object, so keep every key this
     * version does not know instead of dropping it.
     */
    const unknown = {};
    for (const [key, value] of Object.entries(state.settings)) {
      if (!(key in DEFAULT_SETTINGS)) unknown[key] = structuredClone(value);
    }
    state.settings = { ...structuredClone(DEFAULT_SETTINGS), ...unknown };
    state.settings.language = lang;
    state.resetArmed = false;
    state.strings = await loadStrings(lang);
    applyLocale(); render(); await saveSettings();
  }
});
app.addEventListener("change", async (e) => {
  const el = e.target.closest("[data-action-change]");
  if (!el) return;
  if (el.dataset.actionChange === "language") {
    state.settings.language = el.value;
    state.strings = await loadStrings(el.value);
    applyLocale(); render(); await saveSettings();
  }
});

/* Connection priority: drag to reorder, arrow keys too */
function bindPriorityDrag() {
  const list = document.getElementById("priority-list");
  if (!list) return;
  let dragged = null;
  list.querySelectorAll(".priority-row").forEach((row) => {
    row.addEventListener("dragstart", () => { dragged = row; row.classList.add("dragging"); });
    row.addEventListener("dragend", async () => {
      row.classList.remove("dragging");
      state.settings.connection_priority =
        [...list.querySelectorAll(".priority-row")].map((r) => r.dataset.conn);
      render(); await saveSettings();
    });
    row.addEventListener("dragover", (e) => {
      e.preventDefault();
      if (!dragged || dragged === row) return;
      const rect = row.getBoundingClientRect();
      const after = e.clientY > rect.top + rect.height / 2;
      list.insertBefore(dragged, after ? row.nextSibling : row);
    });
    row.addEventListener("keydown", async (e) => {
      if (e.key !== "ArrowUp" && e.key !== "ArrowDown") return;
      e.preventDefault();
      const order = [...state.settings.connection_priority];
      const i = order.indexOf(row.dataset.conn);
      const j = e.key === "ArrowUp" ? i - 1 : i + 1;
      if (j < 0 || j >= order.length) return;
      [order[i], order[j]] = [order[j], order[i]];
      state.settings.connection_priority = order;
      render(); await saveSettings();
      const next = document.querySelector(`.priority-row[data-conn="${row.dataset.conn}"]`);
      if (next) next.focus();
    });
  });
}

/* Init */
(async function init() {
  /* First paint from bundled strings and defaults; backend state replaces
     it below. Nothing the backend does can leave a black window. */
  state.strings = window.TELE_DOCK_STRINGS_EN || {};
  applyLocale();
  render();
  /* First paint is on screen: drop the boot overlay, tell Rust. */
  if (window.__TELE_DOCK_BOOT__) window.__TELE_DOCK_BOOT__.ready();
  state.settings = await backendLoadSettings();
  state.lastSavedSettings = structuredClone(state.settings);
  /* Preview-only overrides for screenshots; never persisted. */
  if (params.get("theme")) state.settings.theme = params.get("theme");
  if (params.get("lang")) state.settings.language = params.get("lang");
  if (params.get("screen")) state.screen = params.get("screen");
  if (params.get("tab")) state.pairTab = params.get("tab");
  /* Preview/screenshot only: a real-shaped keyboard state from the URL. */
  if (!inTauri && params.get("kb_connected")) {
    state.keyboard = {
      connected: true,
      device_id: "preview",
      phone_name: params.get("kb_phone") || "",
      pc_name: params.get("kb_pc") || "",
      transport: params.get("kb_transport") || "wifi",
      latency_ms: params.get("kb_latency") ? Number(params.get("kb_latency")) : null,
      feature_on: params.get("kb_feature") !== "0",
      mirror: params.get("kb_mirror") || "",
      error_code: params.get("kb_error") || null,
      bluetooth_available: params.get("bt_available") === "1",
    };
    state.transportInfo = {
      usb_host: params.get("usb_host") || null,
      bluetooth_available: params.get("bt_available") === "1",
    };
    state.devices = [{ id: "preview", name: state.keyboard.phone_name, revoked: false }];
    state.connectedIds = ["preview"];
    render();
  }
  /* Preview/screenshot only: a real pairing payload passed in the URL. */
  if (!inTauri && params.get("qr_payload")) {
    try {
      const qr = JSON.parse(params.get("qr_payload"));
      state.pairing = {
        code: qr.code, qr_payload: params.get("qr_payload"), pc_name: qr.pc_name,
        fingerprint: qr.fingerprint,
        fingerprint_short: (qr.fingerprint || "").slice(0, 16).replace(/(.{4})(?=.)/g, "$1-"),
        host: qr.host, port: qr.port,
        expires_at_ms: Date.now() + 5 * 60 * 1000,
      };
    } catch (e) { /* ignore bad preview payload */ }
  }
  /* Preview/screenshot only: the locked pairing state. */
  if (!inTauri && params.get("locked")) {
    state.pairing = {
      code: "", qr_payload: "", pc_name: "", fingerprint: "",
      fingerprint_short: "", host: "", port: 0, expires_at_ms: null,
      locked: true, locked_until_ms: Date.now() + 5 * 60 * 1000,
    };
  }
  state.strings = await loadStrings(state.settings.language);
  applyLocale();
  if (state.screen === "pairing" && !state.pairing) await refreshPairing();
  if ((state.screen === "devices" || state.screen === "home") &&
      !(!inTauri && params.get("kb_connected"))) await refreshDevices();
  render();
  /* Pairing countdown; on expiry a fresh offer replaces the old one. */
  setInterval(async () => {
    /*
     * Pairing-confirmation countdown; an expired head drops out of the queue
     * (its connection thread has already timed out and rejected) and the next
     * waiting request takes its place.
     */
    const head = state.pairConfirmQueue[0];
    if (head && head.expires_at_ms) {
      const leftMs = head.expires_at_ms - Date.now();
      if (leftMs <= 0) {
        state.pairConfirmQueue.shift();
        render();
      } else {
        const el = document.getElementById("pair-confirm-countdown");
        if (el) el.textContent = t("pair_confirm_expires", {
          seconds: Math.ceil(leftMs / 1000),
        });
      }
    }
    if (state.screen !== "pairing" || !state.pairing) return;
    /* Locked: count down to the unlock, then a fresh offer replaces it. */
    if (state.pairing.locked) {
      if (!state.pairing.locked_until_ms) return;
      const lockedLeft = state.pairing.locked_until_ms - Date.now();
      if (lockedLeft <= 0) {
        if (inTauri) { await refreshPairing(); render(); }
        return;
      }
      const lockedEl = document.getElementById("pair-locked-countdown");
      if (lockedEl) lockedEl.textContent = t("pair_locked_retry", {
        seconds: Math.ceil(lockedLeft / 1000),
      });
      return;
    }
    if (!state.pairing.expires_at_ms) return;
    const left = state.pairing.expires_at_ms - Date.now();
    if (left <= 0) {
      if (inTauri) { await refreshPairing(); render(); }
      return;
    }
    const el = document.getElementById("pair-countdown");
    if (el) el.textContent = t("pair_expires", { seconds: Math.ceil(left / 1000) });
  }, 1000);
  if (params.get("scroll") === "bottom") {
    const el = document.getElementById("settings-main");
    if (el) el.scrollTop = el.scrollHeight;
  }

  /* Tray "Settings" opens this screen in the real app. */
  if (inTauri && window.__TAURI__.event) {
    const listen = window.__TAURI__.event.listen;
    listen("open-settings", () => go("settings"));
    listen("pairing-request", (event) => {
      // Queue, never overwrite: every request gets its own answer.
      if (!state.pairConfirmQueue.some((c) => c.id === event.payload.id)) {
        state.pairConfirmQueue.push(event.payload);
      }
      render();
    });
    listen("open-keyboard", () => go("keyboard"));
    listen("keyboard-state", (event) => {
      state.keyboard = event.payload;
      if (state.screen === "keyboard" || state.screen === "home" || state.screen === "tray")
        render();
    });
    listen("connection-changed", async () => {
      await refreshDevices();
      render();
    });
    /*
     * Bluetooth bind settled (or its accept loop died) after the tab already
     * rendered: refresh transport facts and re-render instead of leaving the
     * stale unavailable/available state.
     */
    listen("transport-changed", async () => {
      await refreshTransportInfo();
      render();
    });
    listen("settings-updated", async (event) => {
      state.settings = { ...structuredClone(DEFAULT_SETTINGS), ...event.payload };
      state.lastSavedSettings = structuredClone(state.settings);
      state.strings = await loadStrings(state.settings.language);
      applyLocale();
      render();
    });
  }
})();
})();
