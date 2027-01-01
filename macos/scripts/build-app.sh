#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MACOS_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BUILD_DIR="${MACOS_DIR}/build"
APP_BUNDLE="${BUILD_DIR}/AirBridge.app"
CONFIG="release"
INSTALL=false

for arg in "$@"; do
    case "$arg" in
        --debug)
            CONFIG="debug"
            ;;
        --release)
            CONFIG="release"
            ;;
        --install)
            INSTALL=true
            ;;
        -h|--help)
            echo "Usage: $(basename "$0") [--debug|--release] [--install]"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            echo "Usage: $(basename "$0") [--debug|--release] [--install]" >&2
            exit 1
            ;;
    esac
done

echo "Building AirBridgeApp (${CONFIG})..."
swift build --package-path "${MACOS_DIR}" -c "${CONFIG}"

BIN_DIR="$(swift build --package-path "${MACOS_DIR}" -c "${CONFIG}" --show-bin-path)"
BINARY_PATH="${BIN_DIR}/AirBridgeApp"
INFO_PLIST="${MACOS_DIR}/Packaging/Info.plist"

if [[ ! -x "${BINARY_PATH}" ]]; then
    echo "Error: built binary not found at ${BINARY_PATH}" >&2
    exit 1
fi

if [[ ! -f "${INFO_PLIST}" ]]; then
    echo "Error: Info.plist not found at ${INFO_PLIST}" >&2
    exit 1
fi

echo "Assembling ${APP_BUNDLE}..."
rm -rf "${APP_BUNDLE}"
mkdir -p "${APP_BUNDLE}/Contents/MacOS" "${APP_BUNDLE}/Contents/Resources"

cp "${BINARY_PATH}" "${APP_BUNDLE}/Contents/MacOS/AirBridgeApp"
cp "${INFO_PLIST}" "${APP_BUNDLE}/Contents/Info.plist"
chmod +x "${APP_BUNDLE}/Contents/MacOS/AirBridgeApp"

IDENTITY="${CODESIGN_IDENTITY:--}"
echo "Signing with identity '${IDENTITY}'..."
codesign --force --deep --sign "${IDENTITY}" "${APP_BUNDLE}"

echo ""
echo "Successfully built AirBridge.app (${CONFIG})"
echo "  Bundle: ${APP_BUNDLE}"

if [[ "${INSTALL}" == "true" ]]; then
    echo ""
    echo "Installing to /Applications/AirBridge.app..."
    rm -rf /Applications/AirBridge.app
    cp -R "${APP_BUNDLE}" /Applications/AirBridge.app
    echo "Successfully installed /Applications/AirBridge.app"
else
    echo ""
    echo "Next steps:"
    echo "  Run now:  open \"${APP_BUNDLE}\""
    echo "  Install:  rm -rf /Applications/AirBridge.app && cp -R \"${APP_BUNDLE}\" /Applications/AirBridge.app"
    echo ""
    echo "Note: Launch at Login and Finder Services work best once AirBridge.app is moved to /Applications and launched once."
fi
