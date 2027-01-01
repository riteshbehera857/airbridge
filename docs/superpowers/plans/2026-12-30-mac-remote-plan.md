# AirBridge Mac Remote ("ControlMyMac") Implementation Plan

- **Date:** 2026-12-30
- **Status:** In progress
- **Design:** [2026-12-30-mac-remote-design.md](../specs/2026-12-30-mac-remote-design.md)
- **Protocol:** [PROTOCOL.md](../../../PROTOCOL.md)

Five steps implementing Mac Remote end-to-end across protocol contract, shared core libraries,
macOS app, Android app, and verification.

## Step 1 – Protocol Contract

**Goal:** Normative Wire Protocol v1 extension for the 6 additive remote packets (23 → 29).

Deliverables:
- Design spec (`docs/superpowers/specs/2026-12-30-mac-remote-design.md`) and this plan.
- `PROTOCOL.md`: Update packet count (23 → 29), add table entries #24–#29, and define §6.24–§6.29:
  - `remote_capabilities_request`
  - `remote_capabilities`
  - `remote_system_control`
  - `remote_input`
  - `remote_action_run`
  - `remote_result`
- `protocol/schemas/envelope.schema.json`: Add enum values, `oneOf` entries, and strict `$defs`
  (integers only, canonical lowercase UUIDs, `additionalProperties: false`, exact length bounds,
  discriminated `remote_input` fields, exactly-one-of `remote_action_run` fields).
- `protocol/schemas/vectors/control_packets.json`: Add 6 canonical golden vectors
  (`00000000-0000-4000-8000-000000000024` through `00000000-0000-4000-8000-000000000029`, `ts`
  `1797465600024` through `1797465600029`).

Exit criteria:
- All JSON parses cleanly and schema constraints match `PROTOCOL.md`.
- Every canonical string matches RFC 8785 JCS ordering and escaping.

## Step 2 – Swift Core & Policy

**Goal:** Strict `Sendable` Swift models, policy engine, key map, output truncation, and tests in
`AirBridgeCore`.

Deliverables:
- `macos/Sources/AirBridgeCore/ProtocolModels.swift`:
  - 6 new `PacketType` and `PacketPayload` cases, plus `RemoteActionKind`, `RemoteSystemCommand`,
    `RemoteInputKind`, `RemoteMouseButton`, `RemoteKey`, `RemoteKeyModifier`, `RemoteResultStatus`.
  - Strict `Codable` structs rejecting extra fields, explicit `null`, non-canonical UUIDs, floats,
    invalid discriminated fields, and invalid UTF-8 byte lengths.
- `macos/Sources/AirBridgeCore/MacRemotePolicy.swift`:
  - `MacRemoteActionConfig`, `MacRemotePolicyConfig` (master switch OFF, raw shell OFF),
    `ResolvedRemoteAction`, `MacRemoteDecision`.
  - `MacRemotePolicy.evaluateSystemControl`, `evaluateInput`, `evaluateActionRun`,
    `matchVoiceAction`.
  - `MacRemoteKeyMap.keyCode(for:)` and `MacRemoteOutput.truncateUTF8(_:maxBytes:)`.
- `macos/Tests/AirBridgeCoreTests/GoldenVectorTests.swift`: Update vector count 23 → 29 and validate
  all 6 new payloads.
- `macos/Tests/AirBridgeCoreTests/MacRemotePolicyTests.swift`: Cover default-off switch, LAN-only
  gates, approval rules, Accessibility checks, voice matching, keycodes, and UTF-8 truncation.

Exit criteria:
- `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools /Library/Developer/CommandLineTools/usr/bin/swift test` passes.

## Step 3 – Kotlin Protocol Core

**Goal:** Mirror the exact Wire Protocol v1 contract in Android `:protocol-core`.

Deliverables:
- `android/protocol-core/src/main/kotlin/dev/airbridge/core/ProtocolModels.kt`:
  - 6 new `PacketType` entries, enums, data classes, and strict custom serializers wired into
    `serializerFor` and `ControlEnvelopeSerializer`.
  - Reject explicit `null`, extra fields, floats/strings for integers, and invalid discriminated
    `remote_input` / `remote_action_run` fields.
- `android/protocol-core/src/test/kotlin/dev/airbridge/core/GoldenVectorTest.kt`: Update count
  23 → 29 and mirror Swift validation tests for all 6 payloads.

Exit criteria:
- `cd android && ./gradlew :protocol-core:test` passes.

## Step 4 – macOS App Integration

**Goal:** Wire Mac Remote into `AirBridgeApp` with safe execution, Approval HUD, and Settings UI.

Deliverables:
- `MacRemoteExecutor`: Execute Quick Controls (media/brightness CGEvent keys, volume AppleScript,
  lock/sleep `pmset`), Trackpad & Keyboard (`CGEvent` pointer/scroll/click/drag/text/key), and Run
  Actions (Shortcuts CLI, `NSWorkspace` / `open -a`, named shell scripts, opt-in raw shell) off
  the main actor.
- Approval HUD: 60-second confirm/deny prompt for Sleep, optional Lock, flagged actions, and raw
  shell.
- `AppController`: Handle all 6 new `PacketPayload` cases using `sourceIsLan` derived from the
  actual transport, reply with `remote_capabilities` / `remote_result`, and persist
  `MacRemotePolicyConfig`.
- `SettingsView`: Master toggle (OFF by default), guided Accessibility status/button, quick/input/
  actions/LAN-only/approval toggles, raw shell opt-in warning, and CRUD editor for configured
  Actions.

Exit criteria:
- `swift build` succeeds for `AirBridgeApp` and manual verification confirms all safety gates.

## Step 5 – Android App Integration & End-to-End Verification

**Goal:** Add Compose Remote UI and end-to-end tests/checks on Android and macOS.

Deliverables:
- State models for remote capabilities, pending action/system requests, and result history/toasts.
- `AirBridgeService`: Handle `remote_capabilities` and `remote_result`; expose send helpers for
  capabilities request, system controls, coalesced pointer/scroll/keyboard input, and action runs.
- `RemoteScreen` (Material 3 / `AirBridgeTheme` / `Components.kt`):
  - Quick Controls grid.
  - Trackpad surface (tap, double-tap, two-finger right-click, two-finger scroll, drag lock,
    sensitivity slider), typed text box, and shortcut chips.
  - Run Actions list with tap and voice trigger, optional raw shell input (shown only when
    `rawShellEnabled`), and output/exit-code feedback.
- `MainActivity`: Navigation entry to `RemoteScreen`.
- Final verification:
  - `swift test` and `swift build` on macOS.
  - `./gradlew :protocol-core:test :app:assembleDebug` on Android.
  - Manual LAN + Relay/BLE matrix covering master-off, Accessibility-missing, LAN-only rejection,
    60s approval allow/deny/timeout, and UTF-8 action output.
