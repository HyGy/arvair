#!/usr/bin/env bash
# Writes update.json (the in-app updater manifest, see ArvairUpdater.java) for a
# release APK. The app reads it from Codeberg first, then from the GitHub mirror.
#
# Usage: tools/make-update-json.sh <release.apk> <tag> [changelog-en] [changelog-hu] [out]
#   <tag>   release tag on Codeberg AND GitHub, e.g. v2026.11.30
#           (the APK must be uploaded to both releases under the same file name)
# Env:   BASE_URLS  override the download base URLs (space separated, {tag} {file}
#                   placeholders), e.g. for a local test server.
set -euo pipefail
apk=$1; tag=$2; cl_en=${3:-}; cl_hu=${4:-}; out=${5:-update.json}
aapt=$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/build-tools/*/aapt2 | sort -V | tail -1)
badging=$("$aapt" dump badging "$apk")
pkg=$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$badging")
vc=$(sed -n "s/.* versionCode='\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)
vn=$(sed -n "s/.* versionName='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)
abi=$(sed -n "s/^native-code: '\([^']*\)'.*/\1/p" <<<"$badging")
sha=$(sha256sum "$apk" | cut -d' ' -f1)
size=$(stat -c %s "$apk")
file=$(basename "$apk")
BASE_URLS=${BASE_URLS:-"https://codeberg.org/hygy/arvair/releases/download/{tag}/{file} https://github.com/HyGy/arvair/releases/download/{tag}/{file}"}
TAG="$tag" FILE="$file" PKG="$pkg" VC="$vc" VN="$vn" ABI="$abi" SHA="$sha" SIZE="$size" \
CL_EN="$cl_en" CL_HU="$cl_hu" URLS="$BASE_URLS" python3 - >"$out" <<'PY'
import json, os
e = os.environ
urls = [u.replace('{tag}', e['TAG']).replace('{file}', e['FILE']) for u in e['URLS'].split()]
cl = {k: v for k, v in (('en', e['CL_EN']), ('hu', e['CL_HU'])) if v}
print(json.dumps({"schema": 1, "packageName": e['PKG'], "versionCode": int(e['VC']),
                  "versionName": e['VN'], "abi": e['ABI'], "sizeBytes": int(e['SIZE']),
                  "sha256": e['SHA'], "apk": urls, "changelog": cl}, ensure_ascii=False, indent=2))
PY
echo "Wrote $out: $pkg $vn ($vc) $abi, $size bytes" >&2
