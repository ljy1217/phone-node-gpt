#!/usr/bin/env bash
set -Eeuo pipefail
set +x

ROOT="$(cd "$(dirname "\${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="$ROOT/android"
WEB_DIR="$ROOT/pond-download"
APP_ID="org.publicphoneverifier.android"
PAGE_URL="https://pond-mobile1-download.vercel.app/download"
APK_URL="$PAGE_URL/latest.apk"
MANIFEST_URL="$PAGE_URL/latest.json"
APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"
PIN_DIR="$(mktemp -d)"
trap 'rm -rf "$PIN_DIR"' EXIT

fail() {
  printf 'POND release stopped: %s\n' "$*" >&2
  exit 1
}

for cmd in git curl jq sha256sum java vercel apksigner apkanalyzer; do
  command -v "$cmd" >/dev/null 2>&1 || fail "Required command not found: $cmd"
done

branch="$(git -C "$ROOT" branch --show-current)"
[[ "$branch" == "main" ]] || fail "Release only from the reviewed main branch; current branch is $branch."
[[ -z "$(git -C "$ROOT" status --porcelain)" ]] || fail "Working tree must be clean before release."

[[ -f "$WEB_DIR/.vercel/project.json" ]] || fail "Link pond-download to the existing Vercel project once: vercel link --cwd pond-download --project pond-mobile1-download"
vercel whoami >/dev/null 2>&1 || fail "Sign in to the Vercel CLI first with: vercel login"

read -r -p "Permanent POND release keystore path: " POND_RELEASE_STORE_FILE
[[ -f "$POND_RELEASE_STORE_FILE" ]] || fail "Keystore file not found."
read -r -p "Release key alias: " POND_RELEASE_KEY_ALIAS
read -r -s -p "Keystore password: " POND_RELEASE_STORE_PASSWORD
printf '\n'
read -r -s -p "Key password: " POND_RELEASE_KEY_PASSWORD
printf '\n'
[[ -n "$POND_RELEASE_KEY_ALIAS" && -n "$POND_RELEASE_STORE_PASSWORD" && -n "$POND_RELEASE_KEY_PASSWORD" ]] || fail "Alias and passwords are required."

export POND_RELEASE_STORE_FILE POND_RELEASE_STORE_PASSWORD POND_RELEASE_KEY_ALIAS POND_RELEASE_KEY_PASSWORD
(
  cd "$ANDROID_DIR"
  ./gradlew --no-daemon :app:assembleRelease
)
unset POND_RELEASE_STORE_PASSWORD POND_RELEASE_KEY_PASSWORD

[[ -f "$APK" ]] || fail "Gradle did not produce the expected release APK."
"$APKSIGNER" verify "$APK" >/dev/null || fail "APK signature verification failed."
app_id="$("$APKANALYZER" manifest application-id "$APK")"
[[ "$app_id" == "$APP_ID" ]] || fail "Unexpected applicationId: $app_id"
version_code="$("$APKANALYZER" manifest version-code "$APK")"
version_name="$("$APKANALYZER" manifest version-name "$APK")"
[[ "$version_code" =~ ^[0-9]+$ ]] || fail "APK versionCode is invalid."

signer_output="$("$APKSIGNER" verify --print-certs "$APK")"
signer_count="$(printf '%s\n' "$signer_output" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ { n++ } END { print n+0 }')"
[[ "$signer_count" == "1" ]] || fail "Expected exactly one APK signing certificate."
signer_sha256="$(printf '%s\n' "$signer_output" | awk -F': ' '/^Signer #1 certificate SHA-256 digest:/ { print $2; exit }' | tr -d ':' | tr '[:upper:]' '[:lower:]')"
[[ "$signer_sha256" =~ ^[0-9a-f]{64}$ ]] || fail "Could not read the APK signing certificate fingerprint."

previous_manifest="$PIN_DIR/previous.json"
curl --fail --silent --show-error "$MANIFEST_URL" -o "$previous_manifest" || fail "Could not read the currently published POND manifest."
previous_status="$(jq -r '.status // empty' "$previous_manifest")"
previous_code="$(jq -r '.versionCode // 0' "$previous_manifest")"
previous_signer="$(jq -r '.signerSha256 // empty' "$previous_manifest" | tr -d ':' | tr '[:upper:]' '[:lower:]')"
if [[ "$previous_status" == "available" ]]; then
  [[ "$version_code" -gt "$previous_code" ]] || fail "versionCode must increase beyond the published version $previous_code."
  [[ "$signer_sha256" == "$previous_signer" ]] || fail "Signing certificate differs from the published POND app; refusing an un-installable update."
elif [[ "$previous_status" != "unavailable" ]]; then
  fail "The published manifest has an unknown status; refusing deployment."
fi

apk_sha256="$(sha256sum "$APK" | awk '{print $1}')"
source_commit="$(git -C "$ROOT" rev-parse HEAD)"
deploy_dir="$PIN_DIR/site"
mkdir -p "$deploy_dir/download"
cp -a "$WEB_DIR/." "$deploy_dir/"
cp "$APK" "$deploy_dir/download/latest.apk"
jq -n \
  --arg appId "$APP_ID" \
  --arg apkUrl "$APK_URL" \
  --arg sha256 "$apk_sha256" \
  --arg signerSha256 "$signer_sha256" \
  --arg versionName "$version_name" \
  --arg sourceCommit "$source_commit" \
  --argjson versionCode "$version_code" \
  '{status:"available",appId:$appId,versionCode:$versionCode,versionName:$versionName,apkUrl:$apkUrl,sha256:$sha256,signerSha256:$signerSha256,sourceCommit:$sourceCommit}' \
  > "$deploy_dir/download/latest.json"

mkdir -p "$deploy_dir/.vercel"
cp "$WEB_DIR/.vercel/project.json" "$deploy_dir/.vercel/project.json"
vercel --cwd "$deploy_dir" --prod --yes

published_manifest="$PIN_DIR/published.json"
curl --fail --silent --show-error "$MANIFEST_URL" -o "$published_manifest" || fail "Production manifest could not be fetched after deployment."
[[ "$(jq -r '.versionCode' "$published_manifest")" == "$version_code" ]] || fail "Production manifest version does not match the release APK."
[[ "$(jq -r '.signerSha256' "$published_manifest" | tr -d ':' | tr '[:upper:]' '[:lower:]')" == "$signer_sha256" ]] || fail "Production signer fingerprint does not match the release APK."

published_apk="$PIN_DIR/published.apk"
curl --fail --silent --show-error "$APK_URL" -o "$published_apk" || fail "Production APK could not be downloaded after deployment."
published_sha256="$(sha256sum "$published_apk" | awk '{print $1}')"
[[ "$published_sha256" == "$apk_sha256" ]] || fail "Downloaded APK SHA-256 does not match the built APK."
"$APKSIGNER" verify "$published_apk" >/dev/null || fail "Published APK signature verification failed."

printf 'POND release published.\n'
printf 'URL: %s\n' "$PAGE_URL"
printf 'Version: %s (%s)\n' "$version_name" "$version_code"
printf 'APK SHA-256: %s\n' "$apk_sha256"
printf 'Signer SHA-256: %s\n' "$signer_sha256"
printf 'Source commit: %s\n' "$source_commit"
