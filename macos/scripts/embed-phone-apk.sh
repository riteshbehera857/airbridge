#!/usr/bin/env bash
# Copies the built phone app into the Mac app bundle, so the Mac can offer it as an update
# (PROTOCOL §8.6). With no APK built it does nothing, and the Mac offers no update.
#
# Usage: embed-phone-apk.sh <Resources directory> [<APK output directory>]
set -euo pipefail

RESOURCES="${1:?Usage: $(basename "$0") <Resources directory> [<APK output directory>]}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK_DIR="${2:-${AIRBRIDGE_APK_DIR:-${SCRIPT_DIR}/../../android/app/build/outputs/apk/debug}}"
METADATA="${APK_DIR}/output-metadata.json"

if [[ ! -f "${METADATA}" ]]; then
    echo "No phone app built in ${APK_DIR}: this Mac app will not offer phone updates."
    exit 0
fi

field() { plutil -extract "elements.0.$1" raw -o - "${METADATA}"; }

VERSION_CODE="$(field versionCode)"
VERSION_NAME="$(field versionName)"
APK="${APK_DIR}/$(field outputFile)"

if [[ ! -f "${APK}" ]]; then
    echo "Error: ${METADATA} names an APK that is not there: ${APK}" >&2
    exit 1
fi
if [[ ! "${VERSION_CODE}" =~ ^[1-9][0-9]*$ || ! "${VERSION_NAME}" =~ ^[A-Za-z0-9._+-]{1,64}$ ]]; then
    echo "Error: unexpected version in ${METADATA}" >&2
    exit 1
fi

cp "${APK}" "${RESOURCES}/AirBridgePhone.apk"
printf '{"versionCode":%s,"versionName":"%s"}\n' "${VERSION_CODE}" "${VERSION_NAME}" \
    > "${RESOURCES}/AirBridgePhone.json"
echo "Bundled phone app ${VERSION_NAME} (${VERSION_CODE})."
