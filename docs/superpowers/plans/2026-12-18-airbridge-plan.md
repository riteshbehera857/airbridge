# AirBridge Implementation Plan

- **Date:** 2026-12-18
- **Status:** In progress
- **Design:** [2026-12-18-airbridge-design.md](../specs/2026-12-18-airbridge-design.md)
- **Protocol:** [PROTOCOL.md](../../../PROTOCOL.md)

Six phases. Each phase ends green on both CI jobs and leaves the repository in a releasable state
of quality. Phases 2 and 3 can run in parallel once Phase 1 is merged.

## Phase 1 – Repository foundation and protocol contract

**Goal:** a clean Apache-2.0 monorepo with the normative protocol artifacts.

Deliverables:
- LICENSE, README, CONTRIBUTING, .gitignore, CI workflow.
- `PROTOCOL.md` Wire Protocol v1.
- `protocol/schemas/envelope.schema.json` plus pairing, control-packet and OTP golden vectors.
- Design spec and this plan.

Exit criteria:
- All JSON files parse and the schema is valid draft 2020-12.
- Vectors cover all 16 packet types and the QR/OTP cases.
- CI workflow defined for both platforms (jobs become meaningful as code lands).

## Phase 2 – macOS core

**Goal:** `AirBridgeCore` in Swift implements the protocol without UI.

Deliverables:
- Certificate/identity generation and Keychain-backed key storage.
- TrustStore with pinning and revocation.
- mDNS advertise/browse via Network.framework (`NWListener`, `NWBrowser`).
- Single-port TLS listener and client with mutual authentication and ALPN.
- Channel discriminator, control framing, bulk framing primitives.
- Envelope codec for all 16 packet types.
- Test suite consuming the golden vectors.

Exit criteria:
- `cd macos && swift build && swift test` passes.
- Certificate pinning, malformed frames, and oversized lengths are covered by tests.

## Phase 3 – Android core

**Goal:** `:protocol-core` in Kotlin implements the same contract.

Deliverables:
- Android Keystore-backed P-256 identity and certificate generation.
- TrustStore persisted with encrypted preferences.
- NSD discovery (`NsdManager`) with TXT validation.
- TLS server/client sockets with mutual authentication and ALPN.
- Framing and envelope codec mirroring the Swift API surface.
- JVM unit tests consuming the shared vectors.

Exit criteria:
- `cd android && ./gradlew :protocol-core:test` passes.
- The same vectors produce the same canonical results as Swift.
- No Google Play Services dependency.

## Phase 4 – Pairing and trusted sessions

**Goal:** two real devices pair and reconnect securely.

Deliverables:
- macOS menu-bar app (SwiftUI/AppKit) with QR display and device list.
- Android Compose app with QR scanner, foreground service, and permissions flow.
- Pair request/accept/reject handling with user confirmation and token expiry.
- Trusted reconnect in both directions, revocation UI, and channel tie-break.
- Keepalive ping/pong and connection status.

Exit criteria:
- Pair once by QR, then reconnect without the QR.
- A changed certificate is rejected; revoking forces re-pairing.
- Expired or reused tokens are rejected with `bad_token`.

## Phase 5 – Continuity features

**Goal:** the daily-driver feature set.

Deliverables:
- Clipboard sync with echo suppression and OTP detection/auto-copy.
- Optional background clipboard via Shizuku or ADB on Android (opt-in, documented).
- Notification mirroring Android → macOS, quick reply, and synced dismiss.
- Incoming call HUD with silence and reject.
- Peer battery indicator from `device_status`.

Exit criteria:
- Golden OTP cases pass on both platforms.
- No clipboard or OTP content in logs.
- Features degrade gracefully when permissions are missing.

## Phase 6 – File transfer, hardening and release

**Goal:** ship a hardened, F-Droid-ready v1.

Deliverables:
- `file_offer`/`accept`/`reject`/`complete` UI and the bulk transfer channel.
- Progress, cancellation, partial-file cleanup, and hash verification.
- Filename sanitization test corpus (traversal, bidi, reserved names, long names).
- End-to-end tests over loopback and LAN; fuzz the framing parsers.
- Privacy/F-Droid metadata, versioning, changelog, signed release artifacts.

Exit criteria:
- Large-file transfer verifies end to end and never writes outside the destination directory.
- `./gradlew :protocol-core:test :app:assembleDebug` and `swift test` pass.
- F-Droid build metadata present; release notes and tag created.
