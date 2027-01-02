// i18n completeness for all 15 UI languages, both platforms:
// run with node --test tests/i18n.test.mjs
//
// Every language must carry exactly the English key set (desktop JSON and
// Android strings.xml), with the same placeholders, and no value may be
// the English text left untranslated -- except proper names / tech terms
// and correct cognates listed below.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, existsSync } from "node:fs";

const LANGS = [
  "en", "bn", "hi", "ur", "ar", "es", "fr", "de",
  "pt", "ru", "zh", "ja", "ko", "id", "tr",
];
const RTL = new Set(["ar", "ur"]);

// Values that legitimately stay identical to English in every language:
// product/feature names, tech terms, key names, language names, units.
const SAME_EVERYWHERE = new Set([
  "app_name", "drop_title", "nav_drop",
  "tab_bluetooth", "tab_usb", "tab_wifi",
  "transport_bluetooth", "transport_usb", "transport_wifi",
  "newline_enter", "keyboard_enter", "newline_shift_enter",
  "keyboard_tab", "keyboard_backspace", "settings_windows",
  "voice_bengali", "voice_detected_bn", "voice_english", "voice_detected_en",
  "keyboard_latency", "pair_port",
  ...LANGS.map((c) => `lang_${c}`),
]);

// Correct cognates: spelled exactly like English in that language.
const COGNATES = new Set([
  "fr:drop_message_placeholder", "fr:drop_message_hint",
  "fr:feature_microphone", "fr:feature_webcam",
  "fr:settings_keyboard_mode", "fr:settings_notifications",
  "fr:permission_notifications", "fr:settings_version",
  "de:feature_webcam", "de:settings_version",
  "pt:feature_webcam",
  "id:feature_keyboard", "id:settings_keyboard", "id:feature_webcam",
  "id:settings_keyboard_mode",
]);

const read = (rel) => readFileSync(new URL(`../${rel}`, import.meta.url), "utf8");
const desktop = Object.fromEntries(
  LANGS.map((c) => [c, JSON.parse(read(`desktop/src/i18n/${c}.json`))]),
);

function androidStrings(folder) {
  const xml = read(`android/app/src/main/res/${folder}/strings.xml`);
  const out = {};
  for (const m of xml.matchAll(/<string name="(\w+)">([\s\S]*?)<\/string>/g)) {
    out[m[1]] = m[2]
      .replace(/\\'/g, "'")
      .replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&");
  }
  return out;
}
// Indonesian ships twice: values-id plus values-in (legacy qualifier
// older Android resource resolution still looks for).
const androidFolders = (c) =>
  c === "en" ? ["values"] : c === "id" ? ["values-id", "values-in"] : [`values-${c}`];
const android = Object.fromEntries(
  LANGS.map((c) => [c, androidStrings(androidFolders(c)[0])]),
);

const placeholders = (s, re) => [...s.matchAll(re)].map((m) => m[0]).sort();
const desktopPh = (s) => placeholders(s, /\{\w+\}/g);
const androidPh = (s) => placeholders(s, /%(?:\d+\$[sd]|%)/g);

function checkComplete(platform, all, ph) {
  const en = all.en;
  const enKeys = Object.keys(en).sort();
  for (const lang of LANGS) {
    const strings = all[lang];
    assert.deepEqual(
      Object.keys(strings).sort(), enKeys,
      `${platform}/${lang}: key set differs from English`,
    );
    for (const key of enKeys) {
      const value = strings[key];
      assert.ok(value.trim().length > 0, `${platform}/${lang}.${key}: empty`);
      assert.deepEqual(
        ph(value), ph(en[key]),
        `${platform}/${lang}.${key}: placeholders differ from English`,
      );
      if (lang !== "en" && value === en[key]) {
        assert.ok(
          SAME_EVERYWHERE.has(key) || COGNATES.has(`${lang}:${key}`),
          `${platform}/${lang}.${key}: still English (${JSON.stringify(value)})`,
        );
      }
    }
  }
}

test("desktop: all 15 languages complete, no English leftovers", () => {
  checkComplete("desktop", desktop, desktopPh);
});

test("android: all 15 languages complete, no English leftovers", () => {
  checkComplete("android", android, androidPh);
});

test("android: values-in mirrors values-id", () => {
  assert.deepEqual(androidStrings("values-in"), android.id);
});

test("desktop and android string counts match their English source", () => {
  for (const lang of LANGS) {
    assert.equal(Object.keys(desktop[lang]).length, Object.keys(desktop.en).length);
    assert.equal(Object.keys(android[lang]).length, Object.keys(android.en).length);
  }
});

test("wiring: every language is selectable and loadable on both platforms", () => {
  const appJs = read("desktop/src/app.js");
  for (const lang of LANGS) {
    assert.match(
      appJs, new RegExp(`code: "${lang}", rtl: ${RTL.has(lang)}`),
      `desktop LANGS missing ${lang} (rtl=${RTL.has(lang)})`,
    );
    assert.ok(
      existsSync(new URL(`../desktop/src/i18n/${lang}.json`, import.meta.url)),
      `desktop i18n/${lang}.json missing`,
    );
  }
  // No silent per-key English fallback on desktop.
  assert.doesNotMatch(appJs, /merged\[k\] = v/);

  const locales = read("android/app/src/main/res/xml/locales_config.xml");
  const settingsKt = read("android/app/src/main/java/com/teledock/app/data/Settings.kt");
  for (const lang of LANGS) {
    assert.match(locales, new RegExp(`android:name="${lang}"`), `locales_config missing ${lang}`);
    assert.match(settingsKt, new RegExp(`\\("${lang}",`), `AppLanguage missing ${lang}`);
    for (const folder of androidFolders(lang)) {
      assert.ok(
        existsSync(new URL(`../android/app/src/main/res/${folder}/strings.xml`, import.meta.url)),
        `android ${folder}/strings.xml missing`,
      );
    }
  }
  // RTL flags on Android.
  for (const lang of RTL) {
    assert.match(settingsKt, new RegExp(`\\("${lang}", "[^"]+", isRtl = true\\)`));
  }
  const manifest = read("android/app/src/main/AndroidManifest.xml");
  assert.match(manifest, /android:supportsRtl="true"/);
  assert.match(manifest, /android:localeConfig="@xml\/locales_config"/);
});

test("wiring: tray labels cover all 15 languages", () => {
  const libRs = read("desktop/src-tauri/src/lib.rs");
  for (const lang of LANGS) {
    assert.ok(
      libRs.includes(`include_str!("../../src/i18n/${lang}.json")`),
      `tray_label missing ${lang}.json`,
    );
  }
});
