# AirBridge

[![CI](https://github.com/riteshbehera857/airbridge/actions/workflows/ci.yml/badge.svg)](https://github.com/riteshbehera857/airbridge/actions/workflows/ci.yml)
[![License: Apache 2.0](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

**Zero-cloud file transfer and Continuity-style features between Android and macOS.**

> **Status:** early development. AirBridge has not had a security audit, and there are no
> prebuilt releases yet, so you build it from source. Expect rough edges, and please
> [report what you find](https://github.com/riteshbehera857/airbridge/issues).

AirBridge connects your Android phone and your Mac directly over the local network. There is no
account and no telemetry: devices discover each other with mDNS/Bonjour and talk over a pinned TLS
connection on a single port. Off the LAN, AirBridge falls back to a blind, self-hostable relay
that only ever sees encrypted traffic, or to Bluetooth LE (see
[Off-LAN Connectivity](#off-lan-connectivity)).

## Features

- **AirDrop-style file transfer** between Android and macOS, with per-file verification.
- **Ask Mac for a file**: type or say what you need on the phone, and the Mac finds it in the
  folders you allowed and sends it over (see [Ask Mac for a file](#ask-mac-for-a-file)).
- **Notification mirroring** with quick reply and synced dismiss.
- **Smart clipboard**: text sync, OTP detection with auto-copy, and optional background Android
  clipboard access via Shizuku or ADB.
- **Call controls on the Mac**: answer, silence or reject a ringing call, and hang up an active
  one. You talk through the phone or its headset; the Mac can't carry call audio, because neither
  Android nor macOS lets a regular app do that (see [PROTOCOL.md](PROTOCOL.md#84-calls)).
- **Battery indicator** for the connected peer.
- **Phone updates without USB**: the Mac app carries the matching phone app and hands it to the
  paired phone (see [Updating the phone](#updating-the-phone)).

## Monorepo layout

```
airbridge/
├── android/                  # Android app + :protocol-core (Kotlin)
├── macos/                    # macOS menu-bar app + AirBridgeCore (Swift)
├── relay/                    # Zero-knowledge Go WebSocket blind relay server + Dockerfile
├── relay-cloudflare/         # Zero-knowledge Cloudflare Workers + Durable Objects blind relay
├── protocol/
│   └── schemas/              # Normative JSON Schema and golden vectors
├── docs/
│   └── superpowers/          # Design specs and implementation plans
├── .github/                  # CI, issue and pull request templates
├── PROTOCOL.md               # Wire Protocol v1 specification
├── CONTRIBUTING.md
├── SECURITY.md               # How to report vulnerabilities
├── CODE_OF_CONDUCT.md
└── README.md
```

The `protocol/` schemas and vectors are the language-neutral contract both platforms test against.

## Platforms

- **macOS** 14 (Sonoma) or newer.
- **Android** 8.0 (API 26) or newer.

Direct LAN discovery and transfer require both devices on the same local network, but AirBridge
still works off-LAN over Bluetooth LE or a blind relay. AirBridge is designed to work without any
cloud service and is intended to be F-Droid compatible.

## Getting started

1. Build and install both apps from source (see [Build and test](#build-and-test)). For the Mac,
   [packaging AirBridge.app](#package-airbridgeapp-finder-services--launch-at-login) gives you
   notifications, Launch at Login and Finder Services.
2. Put the phone and the Mac on the same Wi-Fi network for pairing.
3. On the Mac, click the AirBridge icon in the menu bar, then **Pair**. A QR code appears.
4. On the phone, open AirBridge and tap **Pair**, then **Scan Mac QR code**, and scan it.
5. Confirm on the Mac with **Pair**.

The two devices now pin each other's certificates and reconnect on their own. To stay connected
away from home, run a relay (see [Off-LAN Connectivity](#off-lan-connectivity)): on the Mac, turn
on **Blind E2EE Relay Server** in Settings and enter its URL, then enter the same URL as the
**Relay server URL** in the phone's Settings.

## Off-LAN Connectivity

In **Auto** mode AirBridge picks a transport in this priority order, and moves back to the LAN
when it becomes reachable again. The Android Home screen can also pin one route (LAN, Relay or
BLE).

1. **Direct LAN** — mDNS discovery plus pinned mTLS 1.3. Fastest option for everything, including
   large AirDrop-style file transfers.
2. **Blind E2EE Relay Server** — the Go server in `relay/`, or the Cloudflare Workers +
   Durable Objects build in `relay-cloudflare/` (fits the Workers Free plan). Self-host the Go
   server with `cd relay && go run .` or the included Dockerfile, or deploy the Cloudflare
   version with `cd relay-cloudflare && npx wrangler deploy`; either works anywhere you have
   connectivity (5G, another Wi-Fi network). It carries file transfers too, in end-to-end
   encrypted 768 KiB chunks. The relay only sees an opaque blinded room ID and
   AES-256-GCM ciphertext; it never holds keys or plaintext. While a LAN session is up, the phone
   pauses the relay and resumes it if the LAN drops.
3. **Nearby Offline Bluetooth LE** — CoreBluetooth peripheral on macOS talking to an Android BLE
   GATT central. Works with no Wi-Fi and no internet at all, for clipboard, OTPs, notifications,
   calls, and battery status. File transfers need the LAN or the relay.

## Ask Mac for a file

Need a file that's on your Mac while you're away from it? Ask from the phone.

1. On the Android Home screen, type what you need into **Ask Mac for a file**, for example
   "resume pdf from last week", or tap the mic and say it.
2. The Mac searches only the folders you allowed, using Spotlight plus a short scan of those
   folders, and the phone lists the matches with folder, size and date.
3. Tap **Send** on the one you want. It arrives like any other transfer and appears under
   **Recent transfers**.

On the Mac, **AirBridge Settings → Remote File Search** turns the feature on or off (it is on by
default) and sets which folders the phone may search: Desktop, Documents and Downloads to start
with. Use **Add Folder…** or the remove buttons to change the list, or **Reset** to go back to the
defaults. The first search may make macOS ask whether AirBridge can access those folders; a
folder you don't allow is skipped.

Turn on **Ask before sending files** in the same section to approve each request. The Mac then
shows a small panel naming the file and the phone, with **Allow** and **Deny**, and the phone shows
"Waiting for approval on your Mac…" until you answer. A request you don't answer within a minute
is denied. It is off by default.

What the phone can and can't reach:

- Only regular files inside the allowed folders. Symlinks that point outside them are refused.
- Never hidden files or folders, `.git`, `node_modules` or build folders, or files that look like
  keys or credentials (such as `id_rsa`, `.env`, `.pem`, `.p12`, `.key` or `.kdbx`).
- The phone gets temporary IDs, never file paths. Results expire after 10 minutes; search again
  after that.
- Unless **Ask before sending files** is on, any paired phone that asks gets the file with no
  prompt on the Mac, so only allow folders you are happy to fetch from.

Searching works over any connection, including Bluetooth LE; the file itself is sent over the LAN
or the relay. Voice input uses the phone's own speech recognizer; if none is installed, the mic
button is hidden. The packets are defined in [PROTOCOL.md](PROTOCOL.md) §6.20–6.23.

## Prerequisites

**macOS**

- macOS 14+
- Swift 6.0+ (Xcode 16+ or Command Line Tools)

**Android**

- JDK 17
- Android SDK 35 (compileSdk/targetSdk 35, minSdk 26) and an Android Studio installation
  recent enough to support it

No third-party runtime services are required.

## Build and test

### macOS

```sh
cd macos
swift build
swift test
```

### Android

```sh
cd android
./gradlew :protocol-core:test :app:assembleDebug :app:lintDebug
```

Both test suites consume the golden vectors in `protocol/schemas/vectors/`. A protocol change is
only complete when the Swift and Kotlin implementations agree with those vectors.

### Relay

```sh
cd relay && go test -race ./... && go build ./...
```

For the Cloudflare Workers relay:

```sh
cd relay-cloudflare && npm ci && npm run typecheck && npm test && npx wrangler deploy --dry-run
```

### Quick start

- macOS launch: `cd macos && swift run AirBridgeApp`
- Android install: `adb install android/app/build/outputs/apk/debug/app-debug.apk`
- Optional background Android clipboard access via ADB or Shizuku:
  `adb shell appops set dev.airbridge.app READ_CLIPBOARD allow`
  On Android 10+, background clipboard reads without focus are restricted by the OS. If you
  skip this step, use the AirBridge Clipboard Quick Settings tile to send the Android
  clipboard to your Mac; Mac → Android paste and Android OTP auto-copy work automatically.

#### Package AirBridge.app (Finder Services & Launch at Login)

To run AirBridge as a proper macOS app bundle with native Notifications, Launch at Login, and
Finder right-click Services (`Services → Send via AirBridge` and `Open Link on Phone (AirBridge)`):

```sh
./macos/scripts/build-app.sh           # release build (pass --debug for debug)
open macos/build/AirBridge.app
```

Move `macos/build/AirBridge.app` to `/Applications` for persistent Launch at Login and Finder
Services registration. Set `CODESIGN_IDENTITY` to sign with a Developer ID instead of ad-hoc
signing.

#### Updating the phone

Build the Android app first; `build-app.sh` then puts it inside `AirBridge.app`:

```sh
cd android && ./gradlew :app:assembleDebug && cd ..
CODESIGN_IDENTITY="<your signing identity>" ./macos/scripts/build-app.sh
```

Then quit AirBridge, replace the installed app with `macos/build/AirBridge.app` and open it again;
the Mac reads the bundled build when it starts. Sign with the same identity every time
(`security find-identity -v -p codesigning` lists them). Without `CODESIGN_IDENTITY` each build is
signed ad hoc, so macOS treats it as a different app, and the keychain prompt that follows puts the
pairing at risk.

When the Mac carries a newer build than the phone runs, the phone shows **Update available**, and
the Mac can start the update too. It goes over Wi-Fi or the relay, never Bluetooth. The first time,
Android asks you to allow AirBridge to install apps; later updates may install without asking.
Google Play Protect may still offer to scan a new build: scan it, or choose **More details**, then
**Install without scanning**.

- The first build with the updater has to be installed by hand (`adb install`, or send the APK to
  the phone and open it).
- Android only accepts an update signed with the key of the installed app, so build on the same
  computer each time.
- `versionCode` is taken from the build time, so every build is newer than the last. Pin it with
  `-Pairbridge.versionCode=N` or `SOURCE_DATE_EPOCH`.
- `-Pairbridge.updater=false` leaves the installer and its permissions out of the Android app.

## Protocol

[PROTOCOL.md](PROTOCOL.md) defines Wire Protocol v1: mDNS discovery, the single-port TLS
transport, channel framing, all control packet payloads, pairing, file transfer, and the security
model. Machine-readable schemas and test vectors live in
[`protocol/schemas/`](protocol/schemas/).

## Security

Please don't report security problems in public issues. [SECURITY.md](SECURITY.md) explains how
to report them privately and what is in scope.

## Contributing

Contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.
In short: use FOSS-only dependencies, keep the wire protocol and golden vectors in sync, and make
sure the CI checks pass. Everyone taking part is expected to follow the
[code of conduct](CODE_OF_CONDUCT.md).

## License

AirBridge is licensed under the [Apache License, Version 2.0](LICENSE).
Copyright 2026 AirBridge Contributors.

The Android app bundles the [Manrope](https://github.com/sharanda/manrope) typeface, licensed
under the [SIL Open Font License 1.1](android/app/src/main/assets/licenses/Manrope-OFL.txt).

AirBridge is an independent project and is not affiliated with or endorsed by Apple or Google.
AirDrop, Continuity and macOS are trademarks of Apple Inc.; Android is a trademark of Google LLC.
