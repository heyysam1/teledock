"use strict";
(function () {
window.__TELE_DOCK_APP_STARTED__ = true;

/* Tele Dock desktop frontend (vanilla). All UI text comes from i18n/*.json. */

const APP_VERSION = "0.1.3";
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
  debug_mode: false,
  adb_path: "",
  updated_at: 0,
  shared_updated_at: null,
  updated_by: "desktop",
};
/*
 * Shared fields sync; device-only fields never bump the shared stamp.
 * Theme is device-only (each device keeps its own), so it is not listed
 * here and the core merge never takes it from the phone.
 */
const SHARED_KEYS = [
  "language", "auto_reconnect", "notifications", "keyboard_mode",
  "keyboard_paste_long_text", "newline_behavior", "microphone", "webcam",
  "connection_priority",
];

const state = {
  screen: "home",           // home | pairing | devices | settings | tray (preview)
  pairTab: "wifi",          // wifi | bluetooth | usb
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
  transportInfo: { usb_host: null, bluetooth_available: false, bluetooth_error: null },
  /* Bluetooth tab: radio presence + the devices Windows knows. */
  bluetoothInfo: null,
  btSearching: false,
  /* USB tab: adb presence + the devices it sees, Start state per serial. */
  usbInfo: null,
  usbBusySerial: null,
  usbStartedSerial: null,
  usbError: null,
  diagnostics: "",
  /*
   * Pill slide-back: transient display while an unavailable path animates in
   * and back to the active one.
   */
  pillDisplay: undefined, // undefined = show active; null = none; else transport id
  pillTimer: null,
  removeArmedId: null,
  /*
   * Drop shell: draft text and which popup is open. No messages are stored
   * or shown until Drop itself is wired up, so the chat stays honestly
   * empty instead of showing sample bubbles.
   */
  dropDraft: "",
  dropMicOpen: false,
  dropMicMode: "voice",     // voice | dictate
  dropViewer: false,
  dropViewerMenu: false,
  dropMenu: false,
  dropDelete: false,
  selectedDeviceId: null,
  deleteArmedId: null,
  /*
   * Update check (update.js): the newer release GitHub reported, the
   * version whose banner was dismissed (remembered across launches,
   * so it never nags twice for the same release), and the manual
   * Settings check state. An automatic check that finds nothing, or
   * fails, changes nothing on screen.
   */
  update: null,             // { version, url } when a newer release exists
  updateDismissed: null,    // version string the user dismissed
  updateCheck: "idle",      // idle | checking | up-to-date | failed
  updateInstall: "idle",    // idle | downloading | failed (in-app install)
  updateProgress: null,     // download percent while installing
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
    /* Every language file is complete (tests/i18n.test.mjs enforces it),
       so it is used as-is: a missing key shows the key name, never
       silent English. English is only the floor when the whole file
       fails to load. */
    return await (await fetch(`i18n/${lang}.json`)).json();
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
  back: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M20.6 11H7.9l4.9-4.9-1.7-1.7L3.4 12l7.7 7.6 1.7-1.7L7.9 13h12.7v-2Z"/></svg>`,
  plus: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M11 4.6h2v6.4h6.4v2H13v6.4h-2V13H4.6v-2H11V4.6Z"/></svg>`,
  qr: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M3.6 3.6h7v7h-7v-7Zm2 2v3h3v-3h-3ZM13.4 3.6h7v7h-7v-7Zm2 2v3h3v-3h-3ZM3.6 13.4h7v7h-7v-7Zm2 2v3h3v-3h-3Z"/><rect x="13.4" y="13.4" width="3.1" height="3.1"/><rect x="17.3" y="17.3" width="3.1" height="3.1"/><rect x="17.3" y="13.4" width="3.1" height="1.6"/><rect x="13.4" y="17.3" width="1.6" height="3.1"/></svg>`,
  grip: (s) => {
    let dots = "";
    for (const x of [9, 15]) for (const y of [6, 12, 18]) dots += `<circle cx="${x}" cy="${y}" r="1.9"/>`;
    return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor">${dots}</svg>`;
  },
  laptop: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M5.6 4.6h12.8A1.6 1.6 0 0 1 20 6.2v9.6H4V6.2a1.6 1.6 0 0 1 1.6-1.6Zm.4 2v7.2h12V6.6H6Z"/><path d="M2.4 17.4h19.2l-1.5 2.2a1 1 0 0 1-.8.4H4.7a1 1 0 0 1-.8-.4L2.4 17.4Z"/></svg>`,
  chevron: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M8.4 4.4 16 12l-7.6 7.6-1.9-1.9L12.2 12 6.5 6.3l1.9-1.9Z"/></svg>`,
  devices: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M3 5.4A1.4 1.4 0 0 1 4.4 4h10.2A1.4 1.4 0 0 1 16 5.4v8.2a1.4 1.4 0 0 1-1.4 1.4H4.4A1.4 1.4 0 0 1 3 13.6V5.4Zm2 .6v7h9V6H5Z"/><path d="M7.6 16.8h3.8v2H7.6v-2ZM17.6 8.6h2.2a1.2 1.2 0 0 1 1.2 1.2v9a1.2 1.2 0 0 1-1.2 1.2h-2.2a1.2 1.2 0 0 1-1.2-1.2v-9a1.2 1.2 0 0 1 1.2-1.2Z"/></svg>`,
  tune: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M3.6 6.2h9.2v2.4H3.6V6.2Zm14 0h2.8v2.4h-2.8V6.2ZM3.6 10.8h2.8v2.4H3.6v-2.4Zm7.6 0h9.2v2.4h-9.2v-2.4ZM3.6 15.4h9.2v2.4H3.6v-2.4Zm14 0h2.8v2.4h-2.8v-2.4Z"/><circle cx="15.2" cy="7.4" r="2.3"/><circle cx="8.8" cy="12" r="2.3"/><circle cx="15.2" cy="16.6" r="2.3"/></svg>`,
  external: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M13.2 3.6h7.2v7.2h-2.4V7.7l-6.3 6.3-1.7-1.7 6.3-6.3h-3.1V3.6ZM5 5.2h4.6v2.4H7.4v8.8h8.8v-2.2h2.4V19a1.4 1.4 0 0 1-1.4 1.4H5A1.4 1.4 0 0 1 3.6 19V6.6A1.4 1.4 0 0 1 5 5.2Z"/></svg>`,
  power: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M11 3h2v8.2h-2V3Z"/><path fill-rule="evenodd" d="M6.3 6.1A8.2 8.2 0 1 0 17.7 6.1l-1.8 1.5a5.8 5.8 0 1 1-7.8 0L6.3 6.1Z"/></svg>`,
  close: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M6.4 4.6 12 10.2l5.6-5.6 1.8 1.8L13.8 12l5.6 5.6-1.8 1.8L12 13.8l-5.6 5.6-1.8-1.8L10.2 12 4.6 6.4l1.8-1.8Z"/></svg>`,
  sendPlane: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M21.9 2.1 3.4 9.3c-.9.35-.85 1.65.07 1.95l4.6 1.55 1.8 5.55c.28.87 1.42 1.05 1.97.3l2.5-3.4 4.35 3.2c.72.53 1.75.13 1.92-.75l2.3-14.1c.16-.98-.83-1.75-1.75-1.4ZM9.7 11.9 6.2 10.7l12-4.7-8.5 5.9Zm1.15 6.35-1.15-3.55 7.1-4.9-5.95 8.45Z"/></svg>`,
  arrowUp: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M11 5.4 5.7 10.7 4.3 9.3 12 1.6l7.7 7.7-1.4 1.4L13 5.4V22.4h-2V5.4Z" transform="translate(0 .8)"/></svg>`,
  waveform: (s) => {
    let bars = "";
    [7, 13, 18, 11, 16, 8].forEach((h, i) => {
      bars += `<rect x="${3.4 + i * 3.1}" y="${12 - h / 2}" width="1.9" height="${h}" rx="0.95"/>`;
    });
    return `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor">${bars}</svg>`;
  },
  dictate: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M6 2.6h8.2L19 7.4v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V4.6a2 2 0 0 1 2-2Zm7.2 2.2v3.4h3.4l-3.4-3.4ZM7.4 11h7v2h-7v-2Zm0 4h5v2h-5v-2Z"/><circle cx="17.6" cy="17.6" r="4.6" style="fill:var(--cut,var(--card-2))"/><rect x="16.5" y="14.6" width="2.2" height="4" rx="1.1"/><path d="M15.1 17.4a2.5 2.5 0 0 0 5 0h-1.3a1.2 1.2 0 0 1-2.4 0h-1.3Z"/></svg>`,
  close: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M6.4 5 12 10.6 17.6 5 19 6.4 13.4 12l5.6 5.6-1.4 1.4L12 13.4 6.4 19 5 17.6 10.6 12 5 6.4 6.4 5Z"/></svg>`,
  dots: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><circle cx="5" cy="12" r="1.9"/><circle cx="12" cy="12" r="1.9"/><circle cx="19" cy="12" r="1.9"/></svg>`,
  download: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M11 3h2v9.2l3.2-3.2 1.4 1.4L12 16l-5.6-5.6L7.8 9 11 12.2V3ZM4 18.6h16v2.4H4v-2.4Z"/></svg>`,
  copy: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M8.4 3.4h9.2a2 2 0 0 1 2 2v11.2h-2.4V5.8H8.4V3.4ZM5.6 7.4h9.2a2 2 0 0 1 2 2v9.2a2 2 0 0 1-2 2H5.6a2 2 0 0 1-2-2V9.4a2 2 0 0 1 2-2Zm.8 2.4v8.4h7.6V9.8H6.4Z"/></svg>`,
  share: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><circle cx="6" cy="12" r="2.7"/><circle cx="17.6" cy="5.2" r="2.7"/><circle cx="17.6" cy="18.8" r="2.7"/><path d="m8.3 10.9 6.9-4.2.9 1.6-6.9 4.2-.9-1.6Zm0 2.2.9-1.6 6.9 4.2-.9 1.6-6.9-4.2Z"/></svg>`,
  trash: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M9.4 3h5.2l.8 2.2h4.4v2.2H4.2V5.2h4.4L9.4 3ZM5.4 9h13.2l-.9 11a2 2 0 0 1-2 1.8H8.3a2 2 0 0 1-2-1.8L5.4 9Zm4 .8.4 8.4h2l-.4-8.4h-2Zm3.2 0-.4 8.4h2l.4-8.4h-2Z"/></svg>`,
  image: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path fill-rule="evenodd" d="M4.6 3.6h14.8a1.6 1.6 0 0 1 1.6 1.6v13.6a1.6 1.6 0 0 1-1.6 1.6H4.6A1.6 1.6 0 0 1 3 18.8V5.2a1.6 1.6 0 0 1 1.6-1.6Zm1 2.4v11.6l4.7-5.2 3.1 3.4 2.4-2.6 3.6 4V6H5.6Z"/><circle cx="9" cy="9.4" r="1.7"/></svg>`,
  expand: (s) => `<svg width="${s}" height="${s}" viewBox="0 0 24 24" fill="currentColor"><path d="M4 4h6.2v2.6H6.6v3.6H4V4Zm9.8 0H20v6.2h-2.6V6.6h-3.6V4ZM4 13.8h2.6v3.6h3.6V20H4v-6.2Zm13.4 0H20V20h-6.2v-2.6h3.6v-3.6Z"/></svg>`,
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
async function refreshBluetoothInfo(inquiry = false) {
  if (!inTauri) return;
  if (inquiry) { state.btSearching = true; render(); }
  try {
    state.bluetoothInfo = await invoke("get_bluetooth_info", { inquiry });
    state.transportInfo.bluetooth_available = state.bluetoothInfo.available;
    state.transportInfo.bluetooth_error = state.bluetoothInfo.error;
  } catch (e) { /* keep last known */ }
  state.btSearching = false;
}
async function refreshUsbInfo() {
  if (!inTauri) return;
  try { state.usbInfo = await invoke("get_usb_info"); }
  catch (e) { /* keep last known */ }
}
async function refreshDiagnostics() {
  if (!inTauri || !state.settings.debug_mode) return;
  try { state.diagnostics = await invoke("get_diagnostics"); }
  catch (e) { state.diagnostics = ""; }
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

/*
 * Update check: once at launch (silent either way) and on demand from
 * Settings. A newer release shows a dismissible banner; dismissing is
 * remembered per version, and a manual check brings it back. Network
 * failure never blocks or interrupts the app: automatic checks say
 * nothing, a manual one leaves a quiet note in Settings.
 */
const DISMISSED_UPDATE_KEY = "tele-dock-dismissed-update";
function loadDismissedUpdate() {
  try { return localStorage.getItem(DISMISSED_UPDATE_KEY); }
  catch (e) { return null; }
}
function saveDismissedUpdate(version) {
  state.updateDismissed = version;
  try {
    if (version) localStorage.setItem(DISMISSED_UPDATE_KEY, version);
    else localStorage.removeItem(DISMISSED_UPDATE_KEY);
  } catch (e) { /* dismissal just lasts this session */ }
}
async function runUpdateCheck(manual) {
  if (state.updateCheck === "checking") return;
  const checker = window.TeleDockUpdate;
  if (!checker || typeof checker.checkForUpdate !== "function") {
    if (manual) { state.updateCheck = "failed"; render(); }
    return;
  }
  state.updateCheck = "checking";
  if (manual) render();
  const result = await checker.checkForUpdate(APP_VERSION);
  if (result.status === "available") {
    if (!state.update || state.update.version !== result.version) {
      state.updateInstall = "idle";
      state.updateProgress = null;
    }
    state.update = { version: result.version, url: result.url };
    /* Asking by hand overrides an earlier dismissal of this version. */
    if (manual && state.updateDismissed === result.version) {
      saveDismissedUpdate(null);
    }
    state.updateCheck = "idle";
    render();
  } else if (result.status === "up-to-date") {
    state.update = null;
    state.updateCheck = manual ? "up-to-date" : "idle";
    if (manual) render();
  } else {
    /* Failed: keep any banner already shown, stay silent unless asked. */
    state.updateCheck = manual ? "failed" : "idle";
    if (manual) render();
  }
}
function updateBanner() {
  const update = state.update;
  if (!update || state.updateDismissed === update.version) return "";
  const downloading = state.updateInstall === "downloading";
  const text = downloading
    ? t("update_downloading", { percent: state.updateProgress ?? 0 })
    : state.updateInstall === "failed"
      ? t("update_install_failed")
      : t("update_available", { version: update.version });
  return `<div class="update-banner" role="status">
    <div class="update-banner-text">${escapeHtml(text)}</div>
    <button class="update-download" data-action="open-update"
      ${downloading ? "disabled" : ""}>${downloading
        ? `${state.updateProgress ?? 0}%` : t("update_download")}</button>
    ${downloading ? "" : `<button class="update-dismiss" data-action="dismiss-update"
      aria-label="${t("update_dismiss")}">${icon("close", 16)}</button>`}
  </div>`;
}

/*
 * Download + install inside the app (Tauri updater, signed artifacts).
 * Until a signed release exists the updater cannot verify anything, so
 * a failed in-app attempt says so and the next tap opens the release
 * page instead of leaving the user stuck.
 */
async function installUpdate() {
  const url = state.update && state.update.url;
  if (!url || state.updateInstall === "downloading") return;
  if (!inTauri || state.updateInstall === "failed") {
    if (inTauri) {
      try { await invoke("open_release_page", { url }); }
      catch (e) { /* banner stays; the user can retry */ }
    } else if (typeof window.open === "function") {
      window.open(url, "_blank", "noopener");
    }
    return;
  }
  state.updateInstall = "downloading";
  state.updateProgress = 0;
  render();
  try {
    const installed = await invoke("install_update");
    if (!installed) throw new Error("no signed update");
    /* On Windows the installer takes over and the app exits; anywhere
       else Rust restarts it. Either way this state is final. */
    state.updateProgress = 100;
    render();
  } catch (e) {
    state.updateInstall = "failed";
    state.updateProgress = null;
    render();
  }
}
/*
 * Real QR from the exact payload the phone scans (vendored qrcode.js),
 * drawn in the app's own style instead of the generic square grid:
 * rounded blob modules in ink (#171615, the design's on-qr-surface),
 * rounded finder patterns with accent centres, and the sailboat mark
 * in the middle.
 * Error correction is Q, up from the old M, so the centre logo and
 * the rounded corners cost nothing the scanner cannot recover. H was
 * tried first and scanned worse: at this payload it forces ~89
 * modules instead of ~81, and the denser grid lost more to blur and
 * distance than the extra correction gained (ZXing decode tests on
 * rendered screenshots: blur, 15-degree rotation, downscale). The
 * finder rings stay ink for the same reason — accent rings failed
 * those tests, accent centres pass. If a very long PC name ever
 * pushes the payload past Q capacity it steps down to M rather than
 * showing no code at all.
 */
let qrCache = { payload: null, svg: null };
function qrSvg(payload) {
  if (!payload || typeof qrcode !== "function") return null;
  if (qrCache.payload === payload) return qrCache.svg;
  let qr = null;
  for (const ec of ["Q", "M"]) {
    try {
      qr = qrcode(0, ec);
      qr.addData(payload);
      qr.make();
      break;
    } catch (e) { qr = null; }
  }
  if (!qr) return null;
  const n = qr.getModuleCount();
  const dark = (r, c) => r >= 0 && c >= 0 && r < n && c < n && qr.isDark(r, c);
  const inFinder = (r, c) =>
    (r < 7 && c < 7) || (r < 7 && c >= n - 7) || (r >= n - 7 && c < 7);
  /* A corner is rounded only where both neighbours are light, so runs
     of modules join into smooth blobs and module centres (what the
     scanner samples) stay fully dark. */
  const R = 0.38;
  let d = "";
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (!dark(r, c) || inFinder(r, c)) continue;
      const tl = !dark(r - 1, c) && !dark(r, c - 1);
      const tr = !dark(r - 1, c) && !dark(r, c + 1);
      const br = !dark(r + 1, c) && !dark(r, c + 1);
      const bl = !dark(r + 1, c) && !dark(r, c - 1);
      d += `M${c + (tl ? R : 0)} ${r}` +
        `h${1 - (tl ? R : 0) - (tr ? R : 0)}` +
        (tr ? `q${R} 0 ${R} ${R}` : "") +
        `v${1 - (tr ? R : 0) - (br ? R : 0)}` +
        (br ? `q0 ${R} ${-R} ${R}` : "") +
        `h${-(1 - (br ? R : 0) - (bl ? R : 0))}` +
        (bl ? `q${-R} 0 ${-R} ${-R}` : "") +
        `v${-(1 - (bl ? R : 0) - (tl ? R : 0))}` +
        (tl ? `q0 ${-R} ${R} ${-R}` : "") + "Z";
    }
  }
  const finder = (x, y) =>
    `<rect x="${x + 0.5}" y="${y + 0.5}" width="6" height="6" rx="1.9" ` +
    `fill="none" stroke="#171615" stroke-width="1"/>` +
    `<rect x="${x + 2}" y="${y + 2}" width="3" height="3" rx="0.95" fill="#f23a1d"/>`;
  /* Sailboat mark on an accent disc, white pad so no module touches it.
     Disc diameter is ~21% of the code; EC-Q recovers far more. */
  const mid = n / 2;
  const logoR = n * 0.105;
  const logo =
    `<circle cx="${mid}" cy="${mid}" r="${logoR + 1.1}" fill="#ffffff"/>` +
    /* Same orange diagonal as the app icon (tools/make-icons.py). */
    `<defs><linearGradient id="qr-logo" x1="0" y1="0" x2="1" y2="1">` +
    `<stop offset="0" stop-color="#fc741e"/><stop offset="1" stop-color="#e62c1d"/>` +
    `</linearGradient></defs>` +
    `<circle cx="${mid}" cy="${mid}" r="${logoR}" fill="url(#qr-logo)"/>` +
    `<g transform="translate(${mid} ${mid}) scale(${logoR})" fill="#ffffff">` +
    `<path d="M0 -0.62 L0.52 0.28 Q0 0.42 -0.52 0.28 Z"/>` +
    `<path d="M-0.58 0.48 L0.58 0.48 L0.38 0.72 L-0.38 0.72 Z"/></g>`;
  const svg =
    `<svg viewBox="0 0 ${n} ${n}" role="img" aria-label="QR">` +
    `<path d="${d}" fill="#171615"/>` +
    finder(0, 0) + finder(n - 7, 0) + finder(0, n - 7) + logo + "</svg>";
  qrCache = { payload, svg };
  return svg;
}

/* Shared pieces */
const FEATURES = [
  { id: "keyboard", icon: "keyboard", label: "feature_keyboard" },
  { id: "microphone", icon: "mic", label: "feature_microphone" },
  { id: "webcam", icon: "webcam", label: "feature_webcam" },
];
function header(backTo, showStatus = false) {
  const live = state.connectedIds.length > 0;
  return `<header class="header">
    ${backTo ? `<button class="back-btn" data-action="back" data-to="${backTo}" aria-label="${t("back")}">${icon("back", 19)}</button>` : ""}
    <div class="brand">Tele <span class="dock">Dock</span></div>
    <div class="spacer"></div>
    ${showStatus ? `<div class="header-status">${live ? `<span class="dot live"></span>` : ""}<span>${live ? t("devices_connected") : t("home_disconnected")}</span></div>` : ""}
  </header>`;
}
function bottomNav(active) {
  const item = (id, ic, label) =>
    `<button data-action="nav" data-to="${id}" class="${active === id ? "active" : ""}">${icon(ic, 20)}<span>${t(label)}</span></button>`;
  return `<nav class="bottom-nav">
    ${item("home", "home", "nav_home")}
    ${item("devices", "devices", "nav_devices")}
    ${item("drop", "sendPlane", "nav_drop")}
    ${item("settings", "gear", "nav_settings")}
  </nav>`;
}
function toggle(id, on, disabled = false) {
  return `<button class="toggle" role="switch" aria-checked="${on}" ${disabled ? "disabled" : ""}
    data-action="toggle" data-id="${id}" aria-label="${id}"></button>`;
}
function keyboardToggle() {
  const connected = !!connectedDevice();
  return `<button class="toggle" role="switch"
    aria-checked="${!!(connected && state.keyboard.feature_on)}"
    ${connected ? "" : "disabled"}
    data-action="toggle-keyboard" aria-label="${t("feature_keyboard")}"></button>`;
}
const TRANSPORT_LABEL = { wifi: "tab_wifi", bluetooth: "tab_bluetooth", usb: "tab_usb" };
const TRANSPORT_ICON = { wifi: "wifi", bluetooth: "bluetooth", usb: "usb" };
function transportName(id) {
  return id && TRANSPORT_LABEL[id] ? t(TRANSPORT_LABEL[id]) : null;
}
/* Real measured latency only; never a placeholder number. */
function latencyText() {
  return state.keyboard.connected && state.keyboard.latency_ms != null
    ? t("keyboard_latency", { ms: state.keyboard.latency_ms }) : null;
}
function statCard(labelKey, value, sub) {
  return `<section class="card stat-card">
    <div class="eyebrow">${t(labelKey)}</div>
    <div class="stat-value">${value}</div>
    ${sub ? `<div class="stat-sub">${sub}</div>` : ""}
  </section>`;
}
function lastSeenText(device) {
  if (!device.last_connected_at) return null;
  const then = new Date(device.last_connected_at);
  const today = new Date();
  const day = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const diff = Math.round((day(today) - day(then)) / 86400000);
  if (diff <= 0) return t("date_today");
  if (diff === 1) return t("date_yesterday");
  try {
    return new Intl.DateTimeFormat(state.settings.language,
      { month: "short", day: "numeric" }).format(then);
  } catch (e) { return null; }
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
  return `<div class="conn-pill" role="tablist">
    <div class="conn-pill-thumb ${index < 0 ? "hidden" : ""}"
      style="--pill-index:${Math.max(index, 0)}"></div>
    ${PILL_ORDER.map((id) => `<button role="tab" data-action="pill" data-to="${id}"
      class="${display === id ? "active" : ""}" aria-selected="${active === id}">
      ${t(labels[id])}</button>`).join("")}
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
function featureTile(f, { stateText, live = false, control = "", navTo = null, small = false }) {
  const inner = `
      <div class="tile-top"><div class="icon-chip" style="--cut:var(--card-2)">${icon(f.icon, 23)}</div>${control}</div>
      <div>
        <div class="feature-name">${t(f.label)}</div>
        <div class="eyebrow feature-state ${live ? "live" : ""}">${stateText}</div>
      </div>`;
  /* A section, not a button: the tile can carry its own toggle button. */
  return navTo
    ? `<section class="card feature-tile ${small ? "small" : ""}" data-action="nav" data-to="${navTo}" role="button" tabindex="0">${inner}</section>`
    : `<section class="card feature-tile ${small ? "small" : ""}">${inner}</section>`;
}
function homeScreen() {
  const [kb, mic, cam] = FEATURES;
  const connected = connectedDevice();
  if (!connected) {
    return `${header(null, true)}
  <main class="main">
    <section class="card hero-card">
      <div class="hero-art">
        <div class="icon-chip">${icon("phone", 27)}</div>
        <div class="hero-link"></div>
        <div class="icon-chip">${icon("laptop", 27)}</div>
      </div>
      <div class="hero-title">${t("home_no_phone")}</div>
      <p class="hero-sub">${t("home_tagline")}</p>
    </section>
    <div class="grid-3">
      ${featureTile(kb, { stateText: t("feature_waiting"), navTo: "keyboard", small: true })}
      ${featureTile(mic, { stateText: t("feature_waiting"), small: true })}
      ${featureTile(cam, { stateText: t("feature_waiting"), small: true })}
    </div>
    <button class="btn-primary" data-action="nav" data-to="pairing">${t("home_pair_phone")}</button>
  </main>
  ${bottomNav("home")}`;
  }
  const transport = transportName(state.keyboard.transport);
  return `${header(null, true)}
  <main class="main">
    <button class="card device-card" data-action="device" data-id="${escapeHtml(connected.id)}">
      <div class="icon-chip">${icon("phone", 24)}</div>
      <div class="grow">
        <div class="device-name">${escapeHtml(connected.name)}</div>
        <div class="device-sub eyebrow live"><span class="dot live"></span><span>${transport
          ? escapeHtml(t("connected_via", { transport })) : t("devices_connected")}</span></div>
      </div>
      <span class="chevron">${icon("chevron", 20)}</span>
    </button>
    <div class="grid-2">
      ${statCard("stat_latency", escapeHtml(latencyText() || "–"))}
      ${statCard("stat_connection", escapeHtml(transport || "–"))}
    </div>
    <div class="grid-2">
      ${featureTile(kb, {
        stateText: t(state.keyboard.feature_on ? "feature_active" : "feature_off"),
        live: state.keyboard.feature_on,
        control: keyboardToggle(), navTo: "keyboard",
      })}
      ${featureTile(mic, { stateText: t("feature_waiting"), control: toggle(mic.id, false, true) })}
    </div>
    <section class="card feature-wide">
      <div class="icon-chip" style="--cut:var(--card-2)">${icon(cam.icon, 23)}</div>
      <div class="grow">
        <div class="feature-name">${t(cam.label)}</div>
        <div class="eyebrow feature-state">${t("feature_waiting")}</div>
      </div>
      ${toggle(cam.id, false, true)}
    </section>
  </main>
  ${bottomNav("home")}`;
}

/*
 * Desktop Keyboard: Live Input box, real latency, input mode and the
 * connection pill, per design 06. The feature toggle lives on Home/tray.
 */
function keyboardScreen() {
  const k = state.keyboard;
  const s = state.settings;
  const error = k.error_code ? keyboardErrorText(k.error_code) : null;
  return `${header()}
  <main class="main">
    <section class="card live-input-card">
      <div class="live-head">
        <div class="eyebrow">${t("keyboard_live_input")}</div>
        <button class="btn-quiet live-clear" data-action="clear-keyboard"
          ${k.mirror ? "" : "disabled"}>${t("keyboard_clear_all")}</button>
        <button class="live-preview-btn" data-action="nav" data-to="keyboard-preview"
          aria-label="${t("keyboard_preview")}" title="${t("keyboard_preview")}">${icon("expand", 18)}</button>
        <div class="icon-chip" style="--cut:var(--card-2)">${icon("keyboard", 20)}</div>
      </div>
      <div class="live-input-box">
        <div class="live-input-text" tabindex="0">${escapeHtml(k.mirror || "")}<span class="live-cursor"></span></div>
      </div>
    </section>
    ${error ? `<div class="keyboard-error">${escapeHtml(error)}</div>` : ""}
    <div class="grid-2">
      ${statCard("stat_latency", escapeHtml(latencyText() || "–"),
        k.connected ? null : t("home_no_phone"))}
      <section class="card mode-card">
        <div class="eyebrow">${t("keyboard_input_mode")}</div>
        <div class="segmented">
          <button data-action="setting-choice" data-key="keyboard_mode" data-to="live" class="${s.keyboard_mode === "live" ? "active" : ""}">${t("mode_live")}</button>
          <button data-action="setting-choice" data-key="keyboard_mode" data-to="compose" class="${s.keyboard_mode === "compose" ? "active" : ""}">${t("mode_compose")}</button>
        </div>
      </section>
    </div>
    <section class="card connection-card">
      <div class="eyebrow">${t("stat_connection")}</div>
      ${connectionPill(k.connected ? k.transport : null)}
    </section>
  </main>
  ${bottomNav("home")}`;
}

/*
 * Full-page preview of the Live Input text (same as the phone): the whole
 * page is the text, no dialog/window. The mirror stays editable here
 * (select, delete, paste), exactly like the box on the Keyboard screen.
 */
function keyboardPreviewScreen() {
  const k = state.keyboard;
  return `${header("keyboard")}
  <main class="main">
    <section class="card live-input-card keyboard-preview-card">
      <div class="live-head">
        <div class="eyebrow">${t("keyboard_preview")}</div>
        <button class="btn-quiet live-clear" data-action="clear-keyboard"
          ${k.mirror ? "" : "disabled"}>${t("keyboard_clear_all")}</button>
      </div>
      <div class="live-input-box">
        <div class="live-input-text keyboard-preview-text" tabindex="0">${escapeHtml(k.mirror || "")}<span class="live-cursor"></span></div>
      </div>
    </section>
  </main>`;
}

function pairCodeText() {
  /* While locked no code is shown: it cannot pair until the lock lifts. */
  const code = state.pairing && !state.pairing.locked && state.pairing.code
    ? String(state.pairing.code) : "";
  if (!code) return "••• •••";
  return code.length === 6 ? `${code.slice(0, 3)} ${code.slice(3)}` : code;
}
/*
 * Bluetooth tab: the devices Windows knows, not just an availability
 * claim. The phone still initiates the connection (it picks this PC in
 * Tele Dock there); this list proves the PC side can see the phone and
 * says plainly when there is no radio or the listener failed.
 */
function bluetoothPairBody() {
  const info = state.bluetoothInfo;
  const available = (info && info.available) ||
    state.transportInfo.bluetooth_available ||
    (state.pairing && state.pairing.bluetooth_available);
  const devices = (info && info.devices) || [];
  const rows = devices.map((d) => {
    const label = d.connected ? t("pair_bt_connected")
      : d.authenticated ? t("pair_bt_paired") : t("pair_bt_seen");
    return `<div class="pair-device-row">
      <span class="dot ${d.connected ? "live" : ""}"></span>
      <span class="pair-device-name">${escapeHtml(d.name)}</span>
      <span class="eyebrow">${label}</span>
    </div>`;
  }).join("");
  let hint;
  if (info && !info.radio_present) hint = t("pair_bt_no_radio");
  else if (!available && info) hint = t("pair_bt_unavailable_hint");
  else if (!available) hint = t("pair_bluetooth_unavailable");
  else if (!devices.length) hint = t("pair_bt_none");
  else hint = t("pair_bt_step2");
  const debugLine = state.settings.debug_mode && info && info.error
    ? `<p class="pair-debug">${escapeHtml(info.error)}</p>` : "";
  return `<div class="pair-big-icon">${icon("bluetooth", 38)}</div>
    <p class="pair-hint">${hint}</p>
    ${debugLine}
    ${rows ? `<div class="pair-device-list">
      <div class="eyebrow">${t("pair_bt_devices")}</div>${rows}</div>` : ""}
    <button class="update-btn" data-action="bt-search" ${state.btSearching ? "disabled" : ""}>
      ${t(state.btSearching ? "pair_bt_searching" : "pair_bt_search")}</button>`;
}

/*
 * USB tab: phones adb can see, one Start press each. Start sets up the
 * reverse mapping and opens Tele Dock on the phone; no IP address is
 * typed on either side.
 */
function usbPairBody() {
  const info = state.usbInfo;
  const devices = (info && info.devices) || [];
  const rows = devices.map((d) => {
    const busy = state.usbBusySerial === d.serial;
    const started = state.usbStartedSerial === d.serial || d.reverse_active;
    const sub = !d.ready
      ? t(d.state === "unauthorized" ? "pair_usb_unauthorized" : "pair_usb_offline")
      : started ? t("pair_usb_started") : t("pair_usb_ready");
    return `<div class="pair-device-row usb-device-row">
      <span class="dot ${d.ready ? "live" : ""}"></span>
      <span class="pair-device-main">
        <span class="pair-device-name">${escapeHtml(d.label)}</span>
        <span class="pair-device-sub">${escapeHtml(sub)}</span>
      </span>
      ${d.ready ? `<button class="update-btn" data-action="usb-start"
        data-id="${escapeHtml(d.serial)}" ${busy ? "disabled" : ""}>
        ${t(busy ? "pair_usb_starting" : "pair_usb_start")}</button>` : ""}
    </div>`;
  }).join("");
  let hint = "";
  if (info && !info.adb_found) hint = t("pair_usb_no_adb");
  else if (state.usbError) hint = state.usbError;
  else if (!devices.length) hint = t("pair_usb_none");
  return `<div class="pair-big-icon">${icon("usb", 38)}</div>
    <div class="usb-steps">
      ${["pair_usb_step1", "pair_usb_step2", "pair_usb_step3"].map((k, i) =>
        `<div class="usb-step"><span class="step-num">${i + 1}</span><span>${t(k)}</span></div>`).join("")}
    </div>
    ${rows ? `<div class="pair-device-list">
      <div class="eyebrow">${t("pair_usb_devices")}</div>${rows}</div>` : ""}
    ${hint ? `<p class="pair-hint">${escapeHtml(hint)}</p>` : ""}
    <button class="update-btn" data-action="usb-refresh">${t("pair_usb_refresh")}</button>`;
}

function pairingScreen() {
  const tabs = [
    { id: "wifi", label: "tab_wifi" },
    { id: "bluetooth", label: "tab_bluetooth" },
    { id: "usb", label: "tab_usb" },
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
    body = `<div class="qr-box ${svg ? "" : "empty"}">${svg || icon("qr", 72)}</div>
      <p class="pair-hint">${t("pair_scan")}</p>`;
  } else if (state.pairTab === "bluetooth") {
    body = bluetoothPairBody();
  } else {
    body = usbPairBody();
  }
  return `${header("home")}
  <main class="main">
    <div class="segmented" role="tablist">
      ${tabs.map((tab) => `<button role="tab" data-action="pair-tab" data-to="${tab.id}"
        class="${state.pairTab === tab.id ? "active" : ""}">${t(tab.label)}</button>`).join("")}
    </div>
    <section class="card pair-card">${body}</section>
    <div class="pair-bottom ${locked ? "single" : ""}">
      <section class="card code-card">
        <div class="eyebrow">${t("pair_code")}</div>
        <div class="pair-code">${escapeHtml(pairCodeText())}</div>
      </section>
      ${locked ? "" : `<section class="card manual-card">
        <div class="eyebrow">${t("pair_manual")}</div>
        <div class="manual-text">${t("pair_manual_hint")}</div>
      </section>`}
    </div>
  </main>`;
}

function deviceTile(d) {
  const seen = lastSeenText(d);
  const parts = [transportName(d.last_connection), seen].filter(Boolean);
  const sub = d.revoked ? t("device_revoked")
    : parts.length ? parts.join(" · ") : t("home_disconnected");
  return `<button class="card device-tile" data-action="device" data-id="${escapeHtml(d.id)}">
      <div class="tile-top">
        <div class="icon-chip">${icon("phone", 22)}</div>
        <span class="chevron">${icon("chevron", 19)}</span>
      </div>
      <div>
        <div class="device-name">${escapeHtml(d.name)}</div>
        <div class="eyebrow feature-state">${escapeHtml(sub)}</div>
      </div>
    </button>`;
}
function devicesScreen() {
  const connected = connectedDevice();
  const others = state.devices.filter((d) => !connected || d.id !== connected.id);
  const transport = transportName(state.keyboard.transport);
  const latency = latencyText();
  let body = "";
  if (!state.devices.length) {
    body = `<section class="card empty-card">
        <div class="empty-icon">${icon("phone", 36)}</div>
        <div class="empty-title">${t("devices_empty_title")}</div>
        <p class="empty-hint">${t("devices_empty_hint")}</p>
      </section>`;
  } else {
    if (connected) {
      const sub = [transport, latency].filter(Boolean).join(" · ");
      body += `<button class="card device-card" data-action="device" data-id="${escapeHtml(connected.id)}">
        <div class="icon-chip">${icon("phone", 24)}</div>
        <div class="grow">
          <div class="device-name">${escapeHtml(connected.name)}</div>
          <div class="device-sub eyebrow live"><span class="dot live"></span><span>${escapeHtml(sub || t("devices_connected"))}</span></div>
        </div>
        <span class="chevron">${icon("chevron", 20)}</span>
      </button>`;
    }
    if (others.length) {
      body += `<div class="grid-2">${others.map(deviceTile).join("")}</div>`;
    }
  }
  return `${header()}
  <main class="main">
    ${body}
    <button class="btn-primary" data-action="nav" data-to="pairing">${icon("qr", 20)}${t("devices_pair_new")}</button>
  </main>
  ${bottomNav("devices")}`;
}

function deviceDetailsScreen() {
  const d = state.devices.find((x) => x.id === state.selectedDeviceId)
    || connectedDevice() || state.devices[0];
  if (!d) return devicesScreen();
  const connected = state.connectedIds.includes(d.id);
  const transport = connected
    ? transportName(state.keyboard.transport)
    : transportName(d.last_connection);
  const subParts = connected
    ? [transport, latencyText()].filter(Boolean)
    : [transport, lastSeenText(d)].filter(Boolean);
  const chip = (f, stateText, live) => `
    <section class="card feature-chip">
      <div class="eyebrow">${t(f.label)}</div>
      <div class="chip-state ${live ? "" : "off"}"><span class="dot ${live ? "live" : ""}"></span>${stateText}</div>
    </section>`;
  const [kb, mic, cam] = FEATURES;
  return `${header("devices", true)}
  <main class="main">
    <section class="card device-card">
      <div class="icon-chip">${icon("phone", 24)}</div>
      <div class="grow">
        <div class="device-name">${escapeHtml(d.name)}</div>
        <div class="device-sub eyebrow">${escapeHtml(
          d.revoked ? t("device_revoked")
          : subParts.length ? subParts.join(" · ") : t("home_disconnected"))}</div>
      </div>
      ${connected ? `<div class="active-pill"><span class="dot live"></span><span class="eyebrow live">${t("feature_active")}</span></div>` : ""}
    </section>
    <div class="grid-2">
      ${statCard("stat_latency", escapeHtml(connected ? latencyText() || "–" : "–"))}
      ${statCard("stat_connection", escapeHtml(transport || "–"))}
    </div>
    <div class="grid-3">
      ${chip(kb, connected
        ? t(state.keyboard.feature_on ? "feature_active" : "feature_off")
        : t("feature_waiting"), connected && state.keyboard.feature_on)}
      ${chip(mic, t("feature_waiting"), false)}
      ${chip(cam, t("feature_waiting"), false)}
    </div>
    <div style="flex:1"></div>
    ${d.revoked
      ? `<button class="btn-quiet btn-danger-text" data-action="delete-device" data-id="${escapeHtml(d.id)}">
          ${state.deleteArmedId === d.id ? t("device_delete_confirm") : t("device_delete")}</button>`
      : `<button class="btn-quiet" data-action="revoke" data-id="${escapeHtml(d.id)}">
          ${state.removeArmedId === d.id ? t("device_unpair_confirm") : t("device_unpair")}</button>`}
  </main>`;
}

function settingRow(labelKey, control, subKey) {
  return `<div class="setting-row">
    <div class="setting-label">${t(labelKey)}${subKey ? `<div class="setting-sub">${t(subKey)}</div>` : ""}</div>
    ${control}
  </div>`;
}
function settingsScreen() {
  const s = state.settings;
  const priority = s.connection_priority
    .map((c) => transportName(c)).filter(Boolean).join(" · ");
  return `${header()}
  <main class="main scroll" id="settings-main">
    <div class="settings-top">
      <section class="card settings-mini">
        <div class="eyebrow">${t("settings_theme")}</div>
        <div class="segmented">
          <button data-action="theme" data-to="dark" class="${s.theme === "dark" ? "active" : ""}">${t("theme_dark")}</button>
          <button data-action="theme" data-to="light" class="${s.theme === "light" ? "active" : ""}">${t("theme_light")}</button>
        </div>
      </section>
      <section class="card settings-mini">
        <div class="eyebrow">${t("settings_language")}</div>
        <div class="lang-wrap">
          <select class="lang-select" data-action-change="language" aria-label="${t("settings_language")}">
            ${LANGS.map((l) => `<option value="${l.code}" ${s.language === l.code ? "selected" : ""}>${t(`lang_${l.code}`)}</option>`).join("")}
          </select>
          <span class="chevron">${icon("chevron", 18)}</span>
        </div>
      </section>
    </div>

    <section class="card settings-card">
      ${settingRow("settings_start_with_windows", toggle("start_with_windows", s.start_with_windows))}
      ${settingRow("settings_minimize_to_tray", toggle("minimize_to_tray", s.minimize_to_tray))}
      ${settingRow("settings_launch_minimized", toggle("launch_minimized", s.launch_minimized))}
      ${settingRow("settings_auto_reconnect", toggle("auto_reconnect", s.auto_reconnect))}
      ${settingRow("settings_notifications", toggle("notifications", s.notifications))}
    </section>

    <button class="card priority-link" data-action="nav" data-to="connection">
      <div class="icon-chip">${icon("tune", 22)}</div>
      <div class="grow">
        <div class="device-name">${t("settings_connection_priority")}</div>
        <div class="device-sub eyebrow">${escapeHtml(priority)}</div>
      </div>
      <span class="chevron">${icon("chevron", 20)}</span>
    </button>

    <section class="card settings-card">
      <div class="eyebrow card-eyebrow">${t("settings_keyboard")}</div>
      ${settingRow("settings_newline", `<div class="segmented" style="width:190px;background:var(--inset)">
        <button data-action="setting-choice" data-key="newline_behavior" data-to="enter" class="${s.newline_behavior === "enter" ? "active" : ""}">${t("newline_enter")}</button>
        <button data-action="setting-choice" data-key="newline_behavior" data-to="shift_enter" class="${s.newline_behavior === "shift_enter" ? "active" : ""}">${t("newline_shift_enter")}</button>
      </div>`)}
      ${settingRow("settings_paste_long", toggle("keyboard_paste_long_text", s.keyboard_paste_long_text))}
      ${settingRow("settings_per_app_keyboard", toggle("keyboard_per_app_enabled", s.keyboard_per_app_enabled))}
    </section>

    <section class="card settings-card">
      <div class="eyebrow card-eyebrow">${t("settings_advanced")}</div>
      ${settingRow("settings_debug_mode", toggle("debug_mode", s.debug_mode), "settings_debug_hint")}
      <div class="setting-row">
        <div class="setting-label">${t("settings_adb_path")}
          <div class="setting-sub">${t("settings_adb_path_hint")}</div></div>
      </div>
      <input class="adb-path-input" data-action-change="adb-path" type="text"
        value="${escapeHtml(s.adb_path || "")}" placeholder="adb.exe"
        aria-label="${t("settings_adb_path")}" spellcheck="false">
      ${s.debug_mode ? `<div class="eyebrow card-eyebrow">${t("settings_diagnostics")}</div>
      <pre class="diagnostics">${escapeHtml(state.diagnostics || "…")}</pre>` : ""}
    </section>

    <section class="card about-card">
      <div class="grow">
        <div class="about-name">${t("settings_about")}</div>
        <div class="device-sub eyebrow">${t("settings_version", { version: APP_VERSION })}</div>
      </div>
      <button class="update-btn" data-action="check-updates"
        ${state.updateCheck === "checking" ? "disabled" : ""}>${
        t(state.updateCheck === "checking"
          ? "settings_checking_updates" : "settings_check_updates")}</button>
    </section>
    ${state.update ? `<p class="update-note">${escapeHtml(
        state.updateInstall === "downloading"
          ? t("update_downloading", { percent: state.updateProgress ?? 0 })
          : state.updateInstall === "failed"
            ? t("update_install_failed")
            : t("update_available", { version: state.update.version }))}
        <button class="update-note-link" data-action="open-update"
          ${state.updateInstall === "downloading" ? "disabled" : ""}>${t("update_download")}</button></p>`
      : state.updateCheck === "up-to-date"
        ? `<p class="update-note">${t("settings_up_to_date")}</p>`
        : state.updateCheck === "failed"
          ? `<p class="update-note">${t("settings_update_failed")}</p>` : ""}

    <button class="btn-quiet" data-action="reset">
      ${state.resetArmed ? t("settings_reset_confirm") : t("settings_reset")}
    </button>
    <div style="height:2px"></div>
  </main>
  ${bottomNav("settings")}`;
}

/*
 * Connection priority (design 10): drag or arrow-key to reorder. Only the
 * live transport has a measured latency; the rest show a dash, not a guess.
 */
function connectionScreen() {
  const order = state.settings.connection_priority;
  const ordinals = ["conn_first", "conn_second", "conn_third"];
  const latencyFor = (id) =>
    state.keyboard.connected && state.keyboard.transport === id
      ? latencyText() : null;
  const [first, ...rest] = order;
  return `${header("settings")}
  <main class="main">
    <div id="priority-list" style="display:contents">
      <section class="card priority-first priority-row" draggable="true" tabindex="0" data-conn="${first}">
        <span class="grip">${icon("grip", 18)}</span>
        <div class="icon-chip accent" style="--cut:var(--accent-soft)">${icon(TRANSPORT_ICON[first], 24)}</div>
        <div class="device-name">${transportName(first)}</div>
        <div class="priority-latency">${latencyFor(first)
          ? `<span class="dot live"></span>${escapeHtml(latencyFor(first))}` : "–"}</div>
      </section>
      <div class="grid-2">
      ${rest.map((c, i) => `
        <section class="card priority-tile priority-row" draggable="true" tabindex="0" data-conn="${c}">
          <div class="tile-top">
            <span class="grip">${icon("grip", 18)}</span>
            <div class="icon-chip" style="--cut:var(--card-2)">${icon(TRANSPORT_ICON[c], 22)}</div>
            <span class="eyebrow">${t(ordinals[i + 1])}</span>
          </div>
          <div style="margin-top:auto">
            <div class="eyebrow">${transportName(c)}</div>
            <div class="stat-value">${escapeHtml(latencyFor(c) || "–")}</div>
          </div>
        </section>`).join("")}
      </div>
    </div>
  </main>
  ${bottomNav("settings")}`;
}

/*
 * Drop: chat window shell (design/drop). Empty until Drop messages exist;
 * composer, mic popup, image viewer and delete options are in place so the
 * feature can land behind them without moving the UI.
 */
function dropMenuRows(rows) {
  return rows.map(([ic, label, action, danger]) =>
    `<button class="drop-menu-row ${danger ? "danger" : ""}" data-action="${action}">
      ${icon(ic, 19)}<span>${t(label)}</span></button>`).join("");
}
function dropScreen() {
  const connected = connectedDevice();
  const micPopup = state.dropMicOpen ? `
    <div class="drop-mic-popup" role="menu">
      <button class="drop-mic-choice ${state.dropMicMode === "dictate" ? "active" : ""}"
        data-action="drop-mic-mode" data-to="dictate" aria-label="${t("drop_dictate")}"
        style="--cut:var(--card)">${icon("dictate", 21)}</button>
      <button class="drop-mic-choice ${state.dropMicMode === "voice" ? "active" : ""}"
        data-action="drop-mic-mode" data-to="voice" aria-label="${t("drop_voice_note")}">${icon("waveform", 21)}</button>
    </div>` : "";
  const viewer = state.dropViewer ? `
  <div class="drop-viewer">
    <div class="drop-viewer-bar">
      <button class="drop-circle" data-action="drop-close-viewer" aria-label="${t("drop_close")}">${icon("close", 18)}</button>
      <div class="spacer"></div>
      <button class="drop-circle" data-action="drop-viewer-menu" aria-label="${t("drop_more")}">${icon("dots", 18)}</button>
      <button class="drop-share-pill" data-action="drop-menu-item">${t("drop_share")}</button>
    </div>
    <div class="drop-viewer-body"><div class="empty-icon">${icon("image", 36)}</div></div>
    ${state.dropViewerMenu ? `<div class="drop-menu drop-viewer-menu">${dropMenuRows([
      ["download", "drop_save", "drop-menu-item", false],
      ["copy", "drop_copy", "drop-menu-item", false],
      ["trash", "drop_delete", "drop-ask-delete", true],
    ])}</div>` : ""}
  </div>` : "";
  const menu = state.dropMenu ? `
  <div class="drop-overlay"><div class="drop-menu drop-press-menu">${dropMenuRows([
    ["download", "drop_download", "drop-menu-item", false],
    ["copy", "drop_copy", "drop-menu-item", false],
    ["share", "drop_share", "drop-menu-item", false],
    ["trash", "drop_delete", "drop-ask-delete", true],
  ])}</div></div>` : "";
  const deleteDialog = state.dropDelete ? `
  <div class="drop-overlay"><section class="drop-delete-card" role="alertdialog"
      aria-label="${t("drop_delete_title")}">
    <div class="confirm-title">${t("drop_delete_title")}</div>
    <button class="btn-quiet" data-action="drop-delete-done">${t("drop_delete_for_me")}</button>
    <button class="btn-primary drop-delete-everyone" data-action="drop-delete-done">${t("drop_delete_for_everyone")}</button>
    <button class="drop-cancel" data-action="drop-delete-done">${t("drop_cancel")}</button>
  </section></div>` : "";
  return `<header class="header">
    <div class="brand">${t("drop_title")}</div>
    <div class="spacer"></div>
    <div class="drop-peer">${connected ? `<span class="dot live"></span>` : ""}
      <span>${connected ? escapeHtml(connected.name) : t("home_no_phone")}</span></div>
  </header>
  <main class="drop-main">
    <section class="drop-empty">
      <div class="empty-icon">${icon("sendPlane", 34)}</div>
      <div class="empty-title">${t("drop_empty_title")}</div>
      <p class="empty-hint">${t("drop_empty_hint")}</p>
    </section>
    ${micPopup}
  </main>
  <div class="drop-composer">
    <button class="drop-circle" data-action="drop-attach" aria-label="${t("drop_attach")}">${icon("plus", 20)}</button>
    <input class="drop-input" data-drop-input type="text" autocomplete="off"
      placeholder="${t("drop_message_placeholder")}" aria-label="${t("drop_message_placeholder")}"
      value="${escapeHtml(state.dropDraft)}" />
    <button class="drop-circle" data-action="drop-mic" aria-label="${t("drop_voice")}"
      aria-expanded="${state.dropMicOpen}">${icon("mic", 20)}</button>
    <button class="drop-send" data-action="drop-send" aria-label="${t("drop_send")}">${icon("arrowUp", 20)}</button>
  </div>
  ${bottomNav("drop")}
  ${viewer}${menu}${deleteDialog}`;
}

function trayScreen() {
  const connected = connectedDevice();
  const [kb, mic, cam] = FEATURES;
  const row = (f, control) => `
    <div class="tray-row">
      <div class="icon-chip" style="--cut:var(--card-2)">${icon(f.icon, 21)}</div>
      <span>${t(f.label)}</span>${control}
    </div>`;
  return `<div class="tray-wrap"><div class="tray-panel">
    <div class="tray-head">
      <span class="dot ${connected ? "live" : ""}"></span>
      <div class="device-name">${connected
        ? escapeHtml(t("home_connected", { phone: connected.name }))
        : t("home_no_phone")}</div>
      ${latencyText() ? `<div class="tray-latency">${escapeHtml(latencyText())}</div>` : ""}
    </div>
    ${row(kb, keyboardToggle())}
    ${row(mic, toggle(mic.id, false, true))}
    ${row(cam, toggle(cam.id, false, true))}
    <div class="tray-divider"></div>
    <button class="tray-action" data-action="nav" data-to="home">
      <span class="tray-action-icon">${icon("external", 20)}</span><span>${t("tray_open")}</span></button>
    <button class="tray-action" data-action="nav" data-to="settings">
      <span class="tray-action-icon">${icon("gear", 20)}</span><span>${t("tray_settings")}</span></button>
    <button class="tray-action tray-quit">
      <span class="tray-action-icon">${icon("power", 20)}</span><span>${t("tray_quit")}</span></button>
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
/*
 * The mirror selection, as character offsets into the mirror text. render()
 * replaces the whole DOM on every keyboard-state event (a pong every 2s),
 * which used to destroy the selection before Copy could be pressed and
 * drop focus so Backspace/Delete did nothing. Capture before the replace,
 * restore after.
 */
function mirrorSelection(el) {
  if (!el || typeof document.getSelection !== "function") return null;
  const sel = document.getSelection();
  if (!sel || sel.rangeCount === 0) return null;
  const offsetIn = (node, offset) => {
    if (node === el) return offset === 0 ? 0 : (state.keyboard.mirror || "").length;
    if (!el.contains || !el.contains(node)) return null;
    let total = 0;
    const walk = (n) => {
      if (n === node) return total + offset;
      if (n.nodeType === 3) { total += n.textContent.length; return null; }
      for (const child of n.childNodes || []) {
        const found = walk(child);
        if (found !== null) return found;
      }
      return null;
    };
    return walk(el);
  };
  const start = offsetIn(sel.anchorNode, sel.anchorOffset);
  const end = offsetIn(sel.focusNode, sel.focusOffset);
  if (start === null || end === null) return null;
  return { start: Math.min(start, end), end: Math.max(start, end) };
}
function restoreMirrorSelection(el, saved) {
  if (!el || !saved || typeof document.getSelection !== "function") return;
  const node = el.firstChild;
  if (!node || node.nodeType !== 3) return;
  const len = node.textContent.length;
  const sel = document.getSelection();
  if (!sel || typeof sel.setBaseAndExtent !== "function") return;
  sel.setBaseAndExtent(
    node, Math.min(saved.start, len), node, Math.min(saved.end, len));
}
async function setKeyboardText(text) {
  const prev = state.keyboard.mirror || "";
  state.keyboard.mirror = text;
  render();
  if (!inTauri) return;
  try {
    await invoke("set_keyboard_text", { text });
  } catch (e) {
    /* Refused (e.g. capped mirror): show the real mirror again. */
    state.keyboard.mirror = prev;
    try { state.keyboard = await invoke("get_keyboard_state"); } catch (e2) { /* keep */ }
    render();
  }
}
function render() {
  const scrollEl = document.getElementById("settings-main");
  const scrollTop = scrollEl ? scrollEl.scrollTop : 0;
  const liveEl = document.querySelector(".live-input-text");
  const liveScroll = liveEl ? liveEl.scrollTop : 0;
  const followMirror = mirrorShouldFollow(liveEl);
  const liveSelection = mirrorSelection(liveEl);
  const liveWasFocused = !!liveEl && document.activeElement === liveEl;
  const dropWasFocused = !!(document.activeElement &&
    document.activeElement.dataset && document.activeElement.dataset.dropInput !== undefined);
  const screens = {
    home: homeScreen, pairing: pairingScreen, devices: devicesScreen,
    settings: settingsScreen, tray: trayScreen, keyboard: keyboardScreen,
    "keyboard-preview": keyboardPreviewScreen,
    device: deviceDetailsScreen, connection: connectionScreen,
    drop: dropScreen,
  };
  const screenHtml = (screens[state.screen] || homeScreen)();
  /* The update banner sits under the header, never over a screen, and
     the tray preview (no header) never carries it. */
  const banner = updateBanner();
  app.innerHTML = (banner && screenHtml.includes("</header>")
    ? screenHtml.replace("</header>", `</header>${banner}`)
    : screenHtml) + confirmOverlay();
  const next = document.getElementById("settings-main");
  if (next) next.scrollTop = scrollTop;
  /* Focus restore only while the Tele Dock window itself owns focus.
   * render() runs on every keyboard-state event (each injected edit and
   * pong), and document.activeElement still points at the Live Input
   * box after the user switches to another app; calling focus() then
   * would fight that app for the cursor. Typing into other apps must
   * never depend on the Keyboard page or its cursor. */
  const windowFocused = typeof document.hasFocus !== "function" ||
    document.hasFocus();
  const dropInput = document.querySelector("[data-drop-input]");
  if (dropInput && dropWasFocused && windowFocused) dropInput.focus();
  const nextLive = document.querySelector(".live-input-text");
  if (nextLive) {
    nextLive.scrollTop = followMirror ? nextLive.scrollHeight : liveScroll;
    if (liveWasFocused && windowFocused && typeof nextLive.focus === "function")
      nextLive.focus({ preventScroll: true });
    restoreMirrorSelection(nextLive, liveSelection);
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
  if (screen === "pairing") {
    await refreshPairing();
    if (state.pairTab === "bluetooth") await refreshBluetoothInfo(false);
    if (state.pairTab === "usb") await refreshUsbInfo();
  }
  if (screen === "settings") await refreshDiagnostics();
  if (["devices", "home", "device", "tray"].includes(screen)) await refreshDevices();
  if ((screen === "keyboard" || screen === "keyboard-preview" || screen === "home") && inTauri) {
    try { state.keyboard = await invoke("get_keyboard_state"); } catch (e) { /* keep */ }
  }
  render();
}

app.addEventListener("click", async (e) => {
  const el = e.target.closest("[data-action]");
  if (!el) return;
  const { action, to, id } = el.dataset;
  if (action === "nav" || action === "back") await go(to);
  else if (action === "device") {
    state.selectedDeviceId = id;
    await go("device");
  }
  else if (action === "pair-tab") {
    state.pairTab = to;
    render();
    if (inTauri) {
      if (to === "bluetooth") {
        try { await invoke("retry_bluetooth"); } catch (e) { /* unavailable */ }
        await refreshBluetoothInfo(false);
      }
      if (to === "usb") await refreshUsbInfo();
      await refreshTransportInfo();
      render();
    }
  }
  else if (action === "bt-search") {
    if (inTauri) {
      try { await invoke("retry_bluetooth"); } catch (e) { /* unavailable */ }
      await refreshBluetoothInfo(true);
      render();
    }
  }
  else if (action === "usb-refresh") {
    await refreshUsbInfo();
    render();
  }
  else if (action === "usb-start") {
    if (!inTauri || state.usbBusySerial) return;
    state.usbBusySerial = id;
    state.usbError = null;
    render();
    try {
      await invoke("start_usb", { serial: id });
      state.usbStartedSerial = id;
    } catch (e) {
      state.usbError = String(e);
    }
    state.usbBusySerial = null;
    await refreshUsbInfo();
    render();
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
  else if (action === "clear-keyboard") {
    await setKeyboardText("");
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
  else if (action === "theme") {
    state.settings.theme = to;
    applyLocale(); render(); await saveSettings();
  } else if (action === "toggle") {
    if (id in state.settings && typeof state.settings[id] === "boolean") {
      state.settings[id] = !state.settings[id];
      render(); await saveSettings();
      if (id === "debug_mode" && state.settings.debug_mode) {
        await refreshDiagnostics();
        render();
      }
    }
  } else if (action === "revoke") {
    if (state.removeArmedId !== id) { state.removeArmedId = id; render(); return; }
    if (inTauri) { try { await invoke("revoke_device", { id }); } catch (e) { /* keep list */ } }
    state.removeArmedId = null;
    await refreshDevices();
    if (state.screen === "device") state.screen = "devices";
    render();
  } else if (action === "delete-device") {
    if (state.deleteArmedId !== id) { state.deleteArmedId = id; render(); return; }
    if (inTauri) { try { await invoke("delete_device", { id }); } catch (e) { /* keep list */ } }
    state.deleteArmedId = null;
    await refreshDevices();
    if (state.screen === "device") state.screen = "devices";
    render();
  } else if (action === "drop-mic") {
    state.dropMicOpen = !state.dropMicOpen;
    render();
  }
  else if (action === "drop-mic-mode") {
    state.dropMicMode = to;
    render();
  }
  else if (action === "drop-attach" || action === "drop-send") {
    /* Shell only: nothing is attached or sent yet, and no sample bubble is
       shown in place of a real message. The draft stays as typed. */
    if (state.dropMicOpen) { state.dropMicOpen = false; render(); }
  }
  else if (action === "drop-viewer-menu") {
    state.dropViewerMenu = !state.dropViewerMenu;
    render();
  }
  else if (action === "drop-close-viewer") {
    state.dropViewer = false;
    state.dropViewerMenu = false;
    render();
  }
  else if (action === "drop-menu-item") {
    state.dropMenu = false;
    state.dropViewerMenu = false;
    render();
  }
  else if (action === "drop-ask-delete") {
    state.dropMenu = false;
    state.dropViewerMenu = false;
    state.dropDelete = true;
    render();
  }
  else if (action === "drop-delete-done") {
    state.dropDelete = false;
    state.dropViewer = false;
    render();
  } else if (action === "check-updates") {
    await runUpdateCheck(true);
  } else if (action === "dismiss-update") {
    if (state.update) saveDismissedUpdate(state.update.version);
    render();
  } else if (action === "open-update") {
    await installUpdate();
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
  if (el.dataset.actionChange === "adb-path") {
    state.settings.adb_path = el.value.trim();
    await saveSettings();
    await refreshUsbInfo();
    await refreshDiagnostics();
    render();
  } else if (el.dataset.actionChange === "language") {
    state.settings.language = el.value;
    state.strings = await loadStrings(el.value);
    applyLocale(); render(); await saveSettings();
  }
});

app.addEventListener("input", (e) => {
  if (e.target.dataset && e.target.dataset.dropInput !== undefined)
    state.dropDraft = e.target.value;
});

/*
 * Live Input box editing: select + Backspace/Delete removes the selection
 * (collapsed: one grapheme), paste replaces the selection, Ctrl+A selects
 * the box only. Copy is native once the selection survives re-renders.
 * Every edit goes through setKeyboardText, so the phone box and the held
 * Live diff stay in sync with the mirror.
 */
function graphemeBounds(text, at, dir) {
  if (typeof Intl !== "undefined" && Intl.Segmenter) {
    const seg = new Intl.Segmenter(undefined, { granularity: "grapheme" });
    let prev = 0;
    for (const part of seg.segment(text)) {
      const end = part.index + part.segment.length;
      if (dir < 0 && end >= at) return [part.index, Math.min(end, at)];
      if (dir > 0 && end > at) return [Math.max(part.index, at), end];
      prev = end;
    }
    return dir < 0 ? [prev, at] : [at, at];
  }
  return dir < 0 ? [Math.max(0, at - 1), at] : [at, Math.min(text.length, at + 1)];
}
app.addEventListener("keydown", async (e) => {
  if (e.key === "Escape" && state.screen === "keyboard-preview") {
    await go("keyboard");
    return;
  }
  const el = e.target.closest && e.target.closest(".live-input-text");
  if (!el) return;
  const mirror = state.keyboard.mirror || "";
  const sel = mirrorSelection(el) || { start: mirror.length, end: mirror.length };
  if ((e.ctrlKey || e.metaKey) && (e.key === "a" || e.key === "A")) {
    e.preventDefault();
    restoreMirrorSelection(el, { start: 0, end: mirror.length });
    return;
  }
  if (e.key !== "Backspace" && e.key !== "Delete") return;
  e.preventDefault();
  let { start, end } = sel;
  if (start === end) {
    [start, end] = graphemeBounds(mirror, start, e.key === "Backspace" ? -1 : 1);
  }
  if (start === end) return;
  await setKeyboardText(mirror.slice(0, start) + mirror.slice(end));
});
app.addEventListener("paste", async (e) => {
  const el = e.target.closest && e.target.closest(".live-input-text");
  if (!el) return;
  e.preventDefault();
  const pasted = ((e.clipboardData && e.clipboardData.getData("text")) || "")
    .replace(/\r\n?/g, "\n");
  if (!pasted) return;
  const mirror = state.keyboard.mirror || "";
  const sel = mirrorSelection(el) || { start: mirror.length, end: mirror.length };
  await setKeyboardText(
    mirror.slice(0, sel.start) + pasted + mirror.slice(sel.end));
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
  /* Preview/screenshot only: a paired-device list in design shape. */
  if (!inTauri && params.get("preview_devices")) {
    const day = 86400000;
    state.devices = [
      { id: "preview", name: "My Phone", revoked: false,
        last_connection: "wifi", last_connected_at: Date.now() },
      { id: "preview-2", name: "Pixel 8", revoked: false,
        last_connection: "usb", last_connected_at: Date.now() - day },
      { id: "preview-3", name: "Work Phone", revoked: false,
        last_connection: "bluetooth", last_connected_at: Date.now() - 23 * day },
    ];
    if (!params.get("kb_connected")) {
      state.keyboard = { ...state.keyboard, connected: true,
        phone_name: "My Phone", transport: "wifi", latency_ms: 12,
        feature_on: true };
      state.connectedIds = ["preview"];
    }
    if (params.get("device")) state.selectedDeviceId = params.get("device");
  }
  /* Preview/screenshot only: Bluetooth/USB device lists in design shape. */
  if (!inTauri && params.get("bt_devices")) {
    try {
      state.bluetoothInfo = {
        available: params.get("bt_available") === "1",
        radio_present: params.get("bt_radio") !== "0",
        radio_name: null,
        error: params.get("bt_error") || null,
        devices: JSON.parse(params.get("bt_devices")),
      };
    } catch (e) { /* ignore bad preview payload */ }
  }
  if (!inTauri && params.get("usb_devices")) {
    try {
      state.usbInfo = {
        adb_found: params.get("adb_found") !== "0",
        adb_path: null,
        devices: JSON.parse(params.get("usb_devices")),
        error: null,
      };
    } catch (e) { /* ignore bad preview payload */ }
  }
  if (!inTauri && params.get("debug") === "1") {
    state.settings.debug_mode = true;
    state.diagnostics = params.get("diagnostics") || "";
  }
  state.updateDismissed = loadDismissedUpdate();
  /* Preview/screenshot only: a newer-release banner from the URL. */
  if (!inTauri && params.get("update")) {
    state.updateDismissed = null;
    state.update = {
      version: params.get("update"),
      url: "https://github.com/heyysam1/teledock/releases/latest",
    };
  }
  /* Preview/screenshot only: Drop popup states from the design sheets. */
  if (!inTauri && state.screen === "drop") {
    if (params.get("drop_mic")) state.dropMicOpen = true;
    if (params.get("drop_viewer")) {
      state.dropViewer = true;
      state.dropViewerMenu = params.get("drop_viewer_menu") !== "0";
    }
    if (params.get("drop_menu")) state.dropMenu = true;
    if (params.get("drop_delete")) state.dropDelete = true;
  }
  state.strings = await loadStrings(state.settings.language);
  applyLocale();
  if (state.screen === "pairing" && !state.pairing) await refreshPairing();
  if ((state.screen === "devices" || state.screen === "home" || state.screen === "device") &&
      !(!inTauri && (params.get("kb_connected") || params.get("preview_devices"))))
    await refreshDevices();
  render();
  /* Automatic update check, after first paint and never awaited: a
     slow or failed network cannot hold the app up. The preview banner
     above is already showing, so it does not check over it. */
  if (!(!inTauri && params.get("update"))) runUpdateCheck(false);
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
    listen("update-progress", (event) => {
      if (state.updateInstall !== "downloading") return;
      const percent = Math.max(0, Math.min(100, Number(event.payload) || 0));
      if (percent !== state.updateProgress) {
        state.updateProgress = percent;
        render();
      }
    });
    listen("pairing-request", (event) => {
      // Queue, never overwrite: every request gets its own answer.
      if (!state.pairConfirmQueue.some((c) => c.id === event.payload.id)) {
        state.pairConfirmQueue.push(event.payload);
      }
      render();
    });
    listen("open-keyboard", () => go("keyboard"));
    listen("keyboard-state", (event) => {
      const prev = state.keyboard;
      state.keyboard = event.payload;
      if (!["keyboard", "home", "tray", "device", "devices", "connection"].includes(state.screen))
        return;
      /*
       * A pong every 2s emits keyboard-state with only the latency
       * changed. Re-rendering then would close the right-click menu and
       * churn the mirror while the user is selecting/copying, so a
       * latency-only update waits while a mirror selection is active;
       * the next real change (or selection clear) renders it.
       */
      const latencyOnly = prev.mirror === event.payload.mirror &&
        prev.error_code === event.payload.error_code &&
        prev.connected === event.payload.connected &&
        prev.feature_on === event.payload.feature_on &&
        prev.transport === event.payload.transport;
      if (latencyOnly && state.screen === "keyboard") {
        const sel = mirrorSelection(document.querySelector(".live-input-text"));
        if (sel && sel.end > sel.start) return;
      }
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
      if (state.screen === "pairing" && state.pairTab === "bluetooth")
        await refreshBluetoothInfo(false);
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
