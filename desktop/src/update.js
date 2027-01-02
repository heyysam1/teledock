/* Tele Dock update check (desktop).
 *
 * Asks GitHub for the latest published release of heyysam1/teledock and
 * compares its tag with the running version. No account, no token, no
 * telemetry: one unauthenticated GET, and only the tag and release URL
 * are read. Every failure (offline, rate-limited, malformed reply) is a
 * plain "failed" result the caller can stay silent about; this file
 * never throws and never blocks startup.
 *
 * Loaded by boot.js before app.js, like qrcode.js. Pure logic, no DOM,
 * so tests/desktop-ui.test.mjs can drive it directly.
 */
(function () {
  "use strict";

  var ENDPOINT =
    "https://api.github.com/repos/heyysam1/teledock/releases/latest";
  var RELEASES_URL = "https://github.com/heyysam1/teledock/releases/latest";
  var RELEASE_PREFIX = "https://github.com/heyysam1/teledock/releases/";
  var TIMEOUT_MS = 8000;

  /* "v0.1.4", "0.2", "1.0.0-beta.1" -> { core: [..], pre: [..] | null }.
     Anything else -> null, so a tag we cannot read is never "newer". */
  function parseVersion(value) {
    if (typeof value !== "string") return null;
    var text = value.trim().replace(/^[vV]/, "");
    if (!text) return null;
    var plus = text.indexOf("+"); // build metadata never orders versions
    if (plus >= 0) text = text.slice(0, plus);
    var pre = null;
    var dash = text.indexOf("-");
    if (dash >= 0) {
      pre = text.slice(dash + 1).split(".");
      text = text.slice(0, dash);
      for (var i = 0; i < pre.length; i++) {
        if (!/^[0-9A-Za-z-]+$/.test(pre[i])) return null;
      }
    }
    var parts = text.split(".");
    var core = [];
    for (var j = 0; j < parts.length; j++) {
      if (!/^\d+$/.test(parts[j])) return null;
      core.push(Number(parts[j]));
    }
    return { core: core, pre: pre };
  }

  /* -1 / 0 / 1, or null when either side is unreadable. Missing core
     segments count as 0 ("0.2" == "0.2.0"); a release outranks its own
     prereleases ("1.0.0" > "1.0.0-beta"), prerelease identifiers compare
     numerically when both are numbers (semver rules). */
  function compareVersions(a, b) {
    var left = parseVersion(a);
    var right = parseVersion(b);
    if (!left || !right) return null;
    var length = Math.max(left.core.length, right.core.length);
    for (var i = 0; i < length; i++) {
      var l = left.core[i] || 0;
      var r = right.core[i] || 0;
      if (l !== r) return l < r ? -1 : 1;
    }
    if (!left.pre && !right.pre) return 0;
    if (!left.pre) return 1;
    if (!right.pre) return -1;
    var preLength = Math.max(left.pre.length, right.pre.length);
    for (var k = 0; k < preLength; k++) {
      if (k >= left.pre.length) return -1;
      if (k >= right.pre.length) return 1;
      var li = left.pre[k];
      var ri = right.pre[k];
      if (li === ri) continue;
      var ln = /^\d+$/.test(li);
      var rn = /^\d+$/.test(ri);
      if (ln && rn) return Number(li) < Number(ri) ? -1 : 1;
      if (ln !== rn) return ln ? -1 : 1; // numeric < alphanumeric
      return li < ri ? -1 : 1;
    }
    return 0;
  }

  function isNewerVersion(candidate, current) {
    return compareVersions(candidate, current) === 1;
  }

  /* GitHub release JSON -> { status, version?, url? }. Drafts and
     prereleases never count (releases/latest already excludes them;
     this is belt and braces). The download link is only trusted when
     it points at this repo's releases; anything else falls back to
     the canonical releases page. */
  function parseRelease(json, currentVersion) {
    if (!json || typeof json !== "object") return { status: "failed" };
    if (json.draft || json.prerelease) return { status: "up-to-date" };
    var tag = typeof json.tag_name === "string" ? json.tag_name.trim() : "";
    var version = tag.replace(/^[vV]/, "");
    var order = compareVersions(version, currentVersion);
    if (order === null) return { status: "failed" };
    if (order <= 0) return { status: "up-to-date" };
    var url = typeof json.html_url === "string" &&
      json.html_url.indexOf(RELEASE_PREFIX) === 0
      ? json.html_url
      : RELEASES_URL;
    return { status: "available", version: version, url: url };
  }

  /* One GET with a hard timeout. Resolves to a parseRelease result, or
     { status: "failed" } for offline / HTTP error / bad JSON. The
     fetch function is injectable for tests; the app passes none. */
  function checkForUpdate(currentVersion, fetchFn) {
    var doFetch = fetchFn ||
      (typeof fetch === "function" ? fetch : null);
    if (!doFetch) return Promise.resolve({ status: "failed" });
    var options = {
      headers: { Accept: "application/vnd.github+json" },
    };
    var timer = null;
    if (typeof AbortController === "function") {
      var controller = new AbortController();
      options.signal = controller.signal;
      timer = setTimeout(function () { controller.abort(); }, TIMEOUT_MS);
    }
    function done(result) {
      if (timer) clearTimeout(timer);
      return result;
    }
    return doFetch(ENDPOINT, options)
      .then(function (response) {
        if (!response || response.ok === false) {
          return done({ status: "failed" });
        }
        return response.json().then(function (json) {
          return done(parseRelease(json, currentVersion));
        });
      })
      .catch(function () { return done({ status: "failed" }); });
  }

  var api = {
    ENDPOINT: ENDPOINT,
    RELEASES_URL: RELEASES_URL,
    parseVersion: parseVersion,
    compareVersions: compareVersions,
    isNewerVersion: isNewerVersion,
    parseRelease: parseRelease,
    checkForUpdate: checkForUpdate,
  };
  if (typeof window !== "undefined") window.TeleDockUpdate = api;
  if (typeof module !== "undefined" && module.exports) {
    module.exports = api;
  }
})();
