#!/usr/bin/env bash
# One-time signing setup, run inside a GitHub Codespace on this repo.
# The built-in Codespace token cannot write Actions secrets, so first:
#   env -u GH_TOKEN -u GITHUB_TOKEN gh auth login
#   env -u GH_TOKEN -u GITHUB_TOKEN bash tools/setup-signing.sh
# If a run fails partway, delete any secrets it set in the GitHub UI,
# then run it again.
# Generates the Tauri updater keypair and the Android release keystore,
# stores every private value as a GitHub Actions secret, writes only the
# Tauri public key into tauri.conf.json, then deletes all local private
# material. Nothing private is printed. Refuses to overwrite existing
# secrets, because replacing them would break updates for installed apps.
set -euo pipefail

cd "$(dirname "$0")/.."

for tool in gh node npm keytool openssl python3 base64; do
  command -v "$tool" >/dev/null || { echo "Missing tool: $tool" >&2; exit 1; }
done
gh auth status >/dev/null

existing="$(gh secret list --json name --jq '.[].name')"
for name in TAURI_SIGNING_PRIVATE_KEY TAURI_SIGNING_PRIVATE_KEY_PASSWORD \
            ANDROID_KEYSTORE_BASE64 ANDROID_KEYSTORE_PASSWORD \
            ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD; do
  if grep -qx "$name" <<<"$existing"; then
    echo "Secret $name already exists. Refusing to replace signing keys." >&2
    exit 1
  fi
done

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
chmod 700 "$work"

tauri_password="$(openssl rand -base64 32)"
android_password="$(openssl rand -base64 32)"

(cd desktop && npm ci --silent)
(cd desktop && npx tauri signer generate --ci \
  -w "$work/tauri.key" --password "$tauri_password" >/dev/null)

keytool -genkeypair -keystore "$work/teledock.keystore" \
  -alias teledock -keyalg RSA -keysize 4096 -validity 10000 \
  -storepass "$android_password" -keypass "$android_password" \
  -dname "CN=Tele Dock" >/dev/null 2>&1

gh secret set TAURI_SIGNING_PRIVATE_KEY < "$work/tauri.key"
printf '%s' "$tauri_password" | gh secret set TAURI_SIGNING_PRIVATE_KEY_PASSWORD
base64 -w0 "$work/teledock.keystore" | gh secret set ANDROID_KEYSTORE_BASE64
printf '%s' "$android_password" | gh secret set ANDROID_KEYSTORE_PASSWORD
printf '%s' "teledock" | gh secret set ANDROID_KEY_ALIAS
printf '%s' "$android_password" | gh secret set ANDROID_KEY_PASSWORD

python3 - "$work/tauri.key.pub" <<'PY'
import json, pathlib, sys
conf_path = pathlib.Path("desktop/src-tauri/tauri.conf.json")
conf = json.loads(conf_path.read_text())
conf["plugins"]["updater"]["pubkey"] = pathlib.Path(sys.argv[1]).read_text().strip()
conf_path.write_text(json.dumps(conf, indent=2) + "\n")
PY

echo "Signing secrets stored. Public key written to tauri.conf.json."
echo "Commit tauri.conf.json. Private keys exist only as GitHub secrets"
echo "and cannot be read back; deleting them breaks future updates."
