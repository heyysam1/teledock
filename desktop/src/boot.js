/* Tele Dock boot guard. Loaded before every other script.
 *
 * Purpose: the window must never sit black and silent. This file paints a
 * visible loading line immediately, polyfills the few modern APIs app.js
 * needs at top level (an old WebView2 runtime missing structuredClone used
 * to kill app.js before its first render, leaving only the CSS background),
 * shows any startup error on screen, and forwards errors to the Rust
 * startup log. app.js removes the overlay after its first render.
 *
 * Written in ES5 on purpose: it has to run on the oldest WebView2 that
 * could plausibly be installed, including ones that cannot parse app.js.
 * No inline script, so the CSP (script-src 'self') stays intact.
 */
(function () {
  "use strict";

  var BOOT_VERSION = "0.1.1";
  var booted = false;
  var overlay = null;
  var pendingLogs = [];

  /* --- polyfills for APIs app.js uses at top level / first render --- */
  if (typeof window.structuredClone !== "function") {
    window.structuredClone = function (value) {
      return value === undefined ? value : JSON.parse(JSON.stringify(value));
    };
  }
  if (typeof Object.entries !== "function") {
    Object.entries = function (obj) {
      var out = [];
      for (var key in obj) {
        if (Object.prototype.hasOwnProperty.call(obj, key)) {
          out.push([key, obj[key]]);
        }
      }
      return out;
    };
  }

  /* --- forwarding to the Rust startup log (best effort, queued) --- */
  function invoke(cmd, args) {
    try {
      var core = window.__TAURI__ && window.__TAURI__.core;
      if (core && typeof core.invoke === "function") {
        var p = core.invoke(cmd, args);
        if (p && typeof p.catch === "function") p.catch(function () {});
        return true;
      }
    } catch (e) { /* bridge not up yet */ }
    return false;
  }
  function log(level, message) {
    var entry = { level: level, message: String(message).slice(0, 2000) };
    if (!invoke("frontend_log", entry)) pendingLogs.push(entry);
  }
  function flushLogs() {
    var queue = pendingLogs;
    pendingLogs = [];
    for (var i = 0; i < queue.length; i++) {
      if (!invoke("frontend_log", queue[i])) pendingLogs.push(queue[i]);
    }
  }

  /* --- visible loading / error overlay --- */
  function showOverlay(text, isError) {
    if (!overlay) {
      overlay = document.createElement("div");
      overlay.id = "boot-overlay";
      overlay.style.cssText =
        "position:fixed;inset:0;z-index:9999;display:flex;" +
        "flex-direction:column;align-items:center;justify-content:center;" +
        "gap:10px;padding:28px;text-align:center;background:#0a0a0a;" +
        "color:#f2efe9;font-family:'Segoe UI',system-ui,sans-serif;" +
        "font-size:15px;line-height:1.5;white-space:pre-wrap;" +
        "word-break:break-word;";
      document.body.appendChild(overlay);
    }
    overlay.style.color = isError ? "#ff8a75" : "#f2efe9";
    overlay.textContent = text;
  }
  function hideOverlay() {
    if (overlay && overlay.parentNode) {
      overlay.parentNode.removeChild(overlay);
    }
    overlay = null;
  }
  function showError(message) {
    log("error", message);
    /* After a successful boot the real UI owns the screen; log only. */
    if (!booted) {
      showOverlay(
        "Tele Dock " + BOOT_VERSION + " could not start.\n\n" + message +
        "\n\nDetails were written to the startup log " +
        "(app data folder, logs/startup.log).",
        true
      );
    }
  }

  window.addEventListener("error", function (event) {
    var where = event.filename
      ? " (" + event.filename + ":" + (event.lineno || 0) + ")"
      : "";
    var detail = event.message || "unknown script error";
    if (event.error && event.error.stack) detail += "\n" + event.error.stack;
    showError(detail + where);
  });
  window.addEventListener("unhandledrejection", function (event) {
    var reason = event.reason;
    var detail = reason && reason.stack
      ? reason.stack
      : "unhandled rejection: " + String(reason);
    showError(detail);
  });

  /* Watchdog: catches failures no error event reports (for example a
     script the engine could not parse at all). */
  var watchdog = setTimeout(function () {
    if (!booted) {
      showError(
        "The interface did not start within 6 seconds. " +
        "app.js may have failed to load or run."
      );
    }
  }, 6000);

  showOverlay("Tele Dock\nLoading…  v" + BOOT_VERSION, false);
  log("info", "boot.js running, version " + BOOT_VERSION +
    ", userAgent: " + navigator.userAgent);
  window.addEventListener("load", flushLogs);

  window.__TELE_DOCK_BOOT__ = {
    version: BOOT_VERSION,
    log: log,
    /* Called by app.js right after its first render. */
    ready: function () {
      booted = true;
      clearTimeout(watchdog);
      hideOverlay();
      flushLogs();
      log("info", "first render done");
      invoke("frontend_ready", {});
    },
  };
})();
