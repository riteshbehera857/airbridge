# AirBridge

**Zero-cloud file transfer and Continuity-style features between Android and macOS.**

AirBridge connects your Android phone and your Mac directly over the local network. There is no
account, no relay server and no telemetry: devices discover each other with mDNS/Bonjour and talk
over a pinned TLS connection on a single port.

## Features

- **AirDrop-style file transfer** between Android and macOS, with per-file verification.
- **Notification mirroring** with quick reply and synced dismiss.
- **Smart clipboard**: text sync, OTP detection with auto-copy, and optional background Android
  clipboard access via Shizuku or ADB.
- **Incoming call HUD** on the Mac with silence and reject actions.
- **Battery indicator** for the connected peer.

## Monorepo layout

```
airbridge/
├── android/                  # Android app + :protocol-core (Kotlin)
├── macos/                    # macOS menu-bar app + AirBridgeCore (Swift)
├── protocol/
│   └── schemas/              # Normative JSON Schema and golden vectors
├── docs/
│   └── superpowers/          # Design specs and implementation plans
├── .github/workflows/        # CI
├── PROTOCOL.md               # Wire Protocol v1 specification
├── CONTRIBUTING.md
└── README.md
```

The `protocol/` schemas and vectors are the language-neutral contract both platforms test against.

## Platforms

- **macOS** 14 (Sonoma) or newer.
- **Android** 8.0 (API 26) or newer.

Both devices must be on the same local network for discovery and transfer. AirBridge is designed
to work without any cloud service and is intended to be F-Droid compatible.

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
./gradlew :protocol-core:test :app:assembleDebug
```

Both test suites consume the golden vectors in `protocol/schemas/vectors/`. A protocol change is
only complete when the Swift and Kotlin implementations agree with those vectors.

### Quick start

- macOS launch: `cd macos && swift run AirBridgeApp`
- Android install: `adb install android/app/build/outputs/apk/debug/app-debug.apk`
- Optional background Android clipboard access via ADB or Shizuku:
  `adb shell appops set dev.airbridge.app READ_CLIPBOARD_IN_BACKGROUND allow`

## Protocol

[PROTOCOL.md](PROTOCOL.md) defines Wire Protocol v1: mDNS discovery, the single-port TLS
transport, channel framing, all control packet payloads, pairing, file transfer, and the security
model. Machine-readable schemas and test vectors live in
[`protocol/schemas/`](protocol/schemas/).

## Contributing

Contributions are welcome. Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request.
In short: use FOSS-only dependencies, keep the wire protocol and golden vectors in sync, and make
sure both the Swift and Gradle test suites pass.

## License

AirBridge is licensed under the [Apache License, Version 2.0](LICENSE).
Copyright 2026 AirBridge Contributors.
