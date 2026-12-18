# AirBridge Design Specification

- **Date:** 2026-12-18
- **Status:** Approved
- **License:** Apache-2.0
- **Protocol:** Wire Protocol v1 ([PROTOCOL.md](../../../PROTOCOL.md))

## 1. Intent

AirBridge connects an Android phone and a Mac as peers on the same local network. It should feel
like Apple Continuity and AirDrop across the platform boundary while remaining completely
zero-cloud: no accounts, no relay servers, no analytics.

The product is a convenience bridge, not a sync service. All traffic is direct, on-LAN, and only
between devices the user explicitly paired by scanning a QR code.

## 2. Product principles

1. **Zero cloud.** No server is required for discovery, pairing, transfer or notifications.
2. **Explicit trust.** Pairing is a deliberate QR scan; there is no silent trust-on-first-use.
3. **FOSS only.** Apache-2.0, FLOSS dependencies, F-Droid compatible, no Google Play Services.
4. **Protocol first.** The wire format is language-neutral, specified, schema-checked, and tested
   with shared golden vectors.
5. **Native on both ends.** SwiftUI/AppKit on macOS, Kotlin/Jetpack Compose on Android.

## 3. v1 scope

In scope:

- mDNS/Bonjour discovery on the local link.
- Single-port TLS transport with mutual authentication and certificate pinning.
- QR-based pairing with a 120-second, single-use token.
- AirDrop-style file transfer in both directions with per-file SHA-256 verification and safe
  filename handling.
- Notification mirroring Android → macOS with quick reply and synced dismiss.
- Smart clipboard: bidirectional text sync, OTP detection with optional auto-copy, and optional
  background Android clipboard access through Shizuku or ADB.
- Incoming call HUD on macOS with silence and reject actions.
- Peer battery indicator.

Notable non-goals for v1: call audio, multi-hop/off-LAN delivery, multi-device groups, non-text
clipboard types, and rich notification action sets.

## 4. Deferred features

- **Bluetooth HFP call audio.** v1 only mirrors call state and forwards silence/reject. Carrying
  audio would require a Bluetooth HFP profile implementation on both ends, platform audio
  routing, and a much larger security review.
- **Off-LAN relay servers.** Would contradict the zero-cloud principle unless self-hosted.
  Any future relay must be optional, end-to-end encrypted, and never required for the core
  experience.
- Rich notification actions, clipboard images/HTML, device groups, Windows/Linux clients.

## 5. Architectural approaches considered

### A. Pure Kotlin + Swift with shared JSON and golden vectors (chosen)

Each platform implements the protocol natively, guided by `PROTOCOL.md`, the JSON Schema, and
shared vectors.

Pros:
- Best platform integration and UX (AppKit/SwiftUI, Android services and Compose).
- No cross-language runtime or FFI; small binaries and simple builds.
- Protocol artifacts are readable and testable by both sides.
- Keeps F-Droid and macOS packaging straightforward.

Cons:
- Two implementations of framing, pairing, and file handling can drift.
- Bug fixes may need to land twice.

Mitigation: golden vectors are normative, both CI jobs consume them, and protocol changes require
spec + schema + vectors + both implementations in one pull request.

### B. Rust core exposed through UniFFI

One protocol implementation in Rust, generated Kotlin and Swift bindings.

Pros: single hardened implementation, memory safety, strong crypto ecosystem.
Cons: large native binaries, a more complex build (Rust toolchains in both CI jobs), FFI
lifecycle friction with Android services and Swift concurrency, harder reproducible F-Droid
builds, and platform networking/keystore integration still has to be native.

Rejected for v1: the protocol is small (JSON envelopes, TLS, length-prefixed streams); duplicated
integration code is a smaller risk than duplicated *and cross-compiled* runtime complexity.

### C. Fork KDE Connect

KDE Connect already does pairing, clipboard, notifications, file transfer and a phone ↔ desktop
model.

Pros: mature feature set.
Cons: GPL-licensed (incompatible with an Apache-2.0 codebase), Qt/KDE-centric desktop client,
heavy Android app, and a protocol not designed for this product's TLS pinning and QR flow. A fork
would inherit large amounts of code we would have to re-architect.

Rejected: license mismatch and poor fit.

## 6. Monorepo architecture

```
airbridge/
├── android/                  # Kotlin
│   ├── protocol-core/        # Discovery, TLS, framing, envelopes, models, vectors
│   └── app/                  # Compose UI, foreground service, feature bridges
├── macos/                    # Swift
│   ├── Sources/AirBridgeCore # Discovery, TLS, framing, envelopes, TrustStore
│   ├── Sources/AirBridgeApp  # Menu-bar app, HUD, UI
│   └── Tests/
├── protocol/schemas/         # JSON Schema + golden vectors (normative)
├── docs/superpowers/         # Specs and plans
└── .github/workflows/        # CI for both platforms
```

Platform layers mirror each other:

1. **Discovery** – mDNS advertise/browse and service validation.
2. **Transport** – TLS identity, pinning, channel discriminator, framing.
3. **Session** – envelopes, packet dispatch, keepalive.
4. **Features** – clipboard, notifications, calls, battery, files.
5. **UI** – pairing, display, prompts, progress.

## 7. Security model

- **Identity:** per-install ECDSA P-256 self-signed certificate; private key in Keychain /
  Android Keystore-backed storage.
- **Pairing:** QR carries the full SHA-256 certificate fingerprint plus a 128-bit, 120-second,
  single-use token. The scanner verifies the server certificate; the host verifies the claimed
  client fingerprint against the presented certificate and the token.
- **Ongoing trust:** mutual TLS with both fingerprints pinned in a TrustStore. Any mismatch aborts
  before application data.
- **Discovery is untrusted:** mDNS TXT records are hints only; the 16-hex fingerprint there is
  never sufficient to connect.
- **Data:** TLS 1.2+ with ECDHE; no cloud; no telemetry; clipboard contents and OTPs are never
  logged.
- **Files:** basename sanitization (control characters, bidi overrides, reserved names, length),
  fixed destination directory, temporary file plus atomic rename after size and hash checks.
- **Replay/abuse:** single-use expiring tokens, envelope ID dedupe, per-peer rate limiting of
  pairing attempts.
- **Least privilege:** notification access, clipboard access and Shizuku/ADB are opt-in and can
  be revoked; features degrade gracefully.

Out of scope: a compromised OS or a device already unlocked by an attacker. AirBridge does not
defend against a malicious user with control of the paired endpoint.

## 8. Success criteria

- A user can pair a Mac and an Android phone in under 30 seconds by scanning one QR code.
- A 1 GB file transfers over Wi-Fi with matching SHA-256 and no path-traversal possibility.
- A notification appears on the Mac, can be replied to, and dismisses on both sides.
- Clipboard text syncs without echo loops; OTP auto-copy is reliable for the golden cases.
- Both CI jobs are green and all golden vectors pass on both platforms.
- No runtime dependency outside the two platforms and their standard frameworks.
