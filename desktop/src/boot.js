/* Tele Dock boot guard. Loaded before every other script.
 *
 * Purpose: the window must never sit black and silent, and a startup
 * failure must say exactly where it stopped. This file paints a visible
 * loading line immediately, polyfills the modern APIs app.js needs,
 * loads the remaining scripts itself (one by one, so a load or parse
 * failure names the file), keeps the FIRST error on screen (the watchdog
 * must never overwrite it), and forwards errors to the Rust startup log.
 * app.js removes the overlay after its first render.
 *
 * Written in ES5 on purpose: it has to run on the oldest WebView2 that
 * could plausibly be installed, including ones that cannot parse app.js.
 * No inline script, so the CSP (script-src 'self') stays intact.
 */
(function () {
  "use strict";

  var BOOT_VERSION = "0.1.3";
  var LOG_PATH = "%APPDATA%\\com.teledock.desktop\\logs\\startup.log";
  var SCRIPTS = ["i18n-en.js", "qrcode.js", "update.js", "app.js"];
  var booted = false;
  var overlay = null;
  var pendingLogs = [];
  var firstError = null;
  var loadedScripts = [];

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
  if (typeof Object.values !== "function") {
    Object.values = function (obj) {
      var out = [];
      for (var key in obj) {
        if (Object.prototype.hasOwnProperty.call(obj, key)) out.push(obj[key]);
      }
      return out;
    };
  }
  if (!Array.prototype.includes) {
    Array.prototype.includes = function (value) {
      return this.indexOf(value) !== -1;
    };
  }
  if (!Array.prototype.find) {
    Array.prototype.find = function (fn) {
      for (var i = 0; i < this.length; i++) {
        if (fn(this[i], i, this)) return this[i];
      }
      return undefined;
    };
  }
  if (!String.prototype.includes) {
    String.prototype.includes = function (value) {
      return this.indexOf(value) !== -1;
    };
  }
  if (!String.prototype.startsWith) {
    String.prototype.startsWith = function (value) {
      return this.slice(0, value.length) === value;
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
        "word-break:break-word;overflow:auto;";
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
  function stageReport() {
    return "Scripts loaded: " +
      (loadedScripts.length ? loadedScripts.join(", ") : "none") +
      "\napp.js started: " +
      (window.__TELE_DOCK_APP_STARTED__ ? "yes" : "no") +
      "\nBrowser: " + navigator.userAgent;
  }
  function showError(message) {
    log("error", message);
    /* After a successful boot the real UI owns the screen; log only. */
    if (booted) return;
    /* The first error is the useful one; later ones only add noise. */
    if (!firstError) firstError = message;
    showOverlay(
      "Tele Dock " + BOOT_VERSION + " could not start.\n\n" + firstError +
      "\n\n" + stageReport() +
      "\n\nStartup log:\n" + LOG_PATH,
      true
    );
  }

  window.addEventListener("error", function (event) {
    /* Resource load failures (a script that 404s or is blocked) arrive
       here in the capture phase with the element as target. */
    var target = event.target;
    if (target && target !== window && target.tagName === "SCRIPT") {
      showError("Failed to load script: " +
        (target.getAttribute("src") || "unknown"));
      return;
    }
    var where = event.filename
      ? " (" + event.filename + ":" + (event.lineno || 0) + ")"
      : "";
    var detail = event.message || "unknown script error";
    if (event.error && event.error.stack) detail += "\n" + event.error.stack;
    showError(detail + where);
  }, true);
  window.addEventListener("unhandledrejection", function (event) {
    var reason = event.reason;
    var detail = reason && reason.stack
      ? reason.stack
      : "unhandled rejection: " + String(reason);
    showError(detail);
  });
  document.addEventListener("securitypolicyviolation", function (event) {
    showError("Blocked by content security policy: " +
      event.violatedDirective + " " + (event.blockedURI || ""));
  });

  /* Watchdog: catches failures no error event reports (for example a
     script the engine could not parse at all). It must not hide an
     earlier, real error. */
  var watchdog = setTimeout(function () {
    if (!booted) {
      showError(
        "The interface did not start within 6 seconds."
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

  /* Load the rest ourselves, in order, naming any file that fails.
     A parse error in a classic script still fires onload in some
     engines, so app.js also sets __TELE_DOCK_APP_STARTED__ first. */
  function loadNext(index) {
    if (index >= SCRIPTS.length) {
      log("info", "all scripts loaded: " + loadedScripts.join(", ") +
        ", app started: " + !!window.__TELE_DOCK_APP_STARTED__);
      if (!window.__TELE_DOCK_APP_STARTED__) {
        showError(
          "app.js loaded but did not run. " +
          "The browser engine may be too old to parse it."
        );
      }
      return;
    }
    var name = SCRIPTS[index];
    var script = document.createElement("script");
    script.src = name;
    script.onload = function () {
      loadedScripts.push(name);
      log("info", "loaded " + name);
      loadNext(index + 1);
    };
    script.onerror = function () {
      showError("Failed to load script: " + name);
    };
    document.body.appendChild(script);
  }
  loadNext(0);
})();
