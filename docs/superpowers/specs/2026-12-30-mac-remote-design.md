# AirBridge Mac Remote ("ControlMyMac") Design Specification

- **Date:** 2026-12-30
- **Status:** Approved
- **License:** Apache-2.0
- **Protocol:** Wire Protocol v1 ([PROTOCOL.md](../../../PROTOCOL.md))

## 1. Intent

Mac Remote ("ControlMyMac") lets a paired Android phone control a Mac over AirBridge's existing
authenticated transports: direct mutual-TLS LAN, end-to-end encrypted blind relay, and E2EE BLE
GATT. It turns the phone already sitting next to the user into a couch media controller, backup
trackpad/keyboard, and one-tap launcher for local Mac actions without installing a separate server,
creating an account, or punching holes in a firewall.

Because AirBridge already maintains pinned mutual-TLS / E2EE sessions and a strict control-channel
envelope contract, extending that channel keeps the entire trust boundary, pairing model, and
zero-cloud posture intact.

## 2. v1 Scope

In scope:

- **Quick Controls**
  - Media transport: play/pause, next track, previous track.
  - System audio: volume up, volume down, mute toggle.
  - Display: brightness up, brightness down.
  - Power: lock screen, sleep Mac.
- **Trackpad & Keyboard**
  - Relative pointer movement (`move`), single-tap click, double-tap, two-finger right-click,
    two-finger scroll (`scroll`), and drag lock (`mouse_down` / `mouse_up`).
  - Client-side sensitivity scaling.
  - Typed UTF-8 text injection (`text`, 1–512 bytes) and shortcut chips (`key` with optional
    `cmd` / `shift` / `opt` / `ctrl` modifiers).
- **Run Actions**
  - Configured macOS Shortcuts (`shortcut`), app launchers (`app`), and named shell scripts
    (`script`).
  - Triggered by tap (`actionId`) or voice query (`voiceQuery`).
  - Optional raw shell command (`rawCommand`) behind an explicit opt-in toggle.
  - Execution feedback via `remote_result` with status, optional truncated UTF-8 output (up to
    4096 bytes), and optional exit code (`-255...255`).
- **Capability Discovery**
  - Phone requests current policy flags, Accessibility permission state, and opaque action
    summaries using `remote_capabilities_request` / `remote_capabilities`.

Explicit non-goals for v1:

- Live screen streaming, screenshots, or video remote desktop.
- Multi-touch pinch/rotate/mission-control gestures beyond single/double/right-click, scroll, and
  drag lock.
- Arbitrary file browsing or editing from Remote (covered by `file_search_*` / `file_fetch_*`).
- Unauthenticated or unpaired control.

## 3. Safety Model

1. **Master switch OFF by default.** All incoming remote commands are rejected with `disabled`
   until the user explicitly enables Mac Remote on macOS.
2. **Guided Accessibility check.** Mac Remote reports `accessibilityGranted` in
   `remote_capabilities` and exposes a guided macOS Settings prompt. Pointer/keyboard injection,
   media keys, and brightness keys return `permission_required` when Accessibility is missing.
   Volume (AppleScript), sleep (`pmset sleepnow`), and lock (`pmset displaysleepnow` fallback) do
   not strictly require Accessibility.
3. **Sensitive actions & 60s Approval HUD.** Sleep Mac (and optionally Lock Screen when
   `sensitiveSystemActionsRequireApproval` is enabled) plus any action flagged
   `requiresApproval` respond immediately with `awaiting_approval` and present a 60-second Approval
   HUD on the Mac. If denied or expired, the Mac replies `denied` and does not execute.
4. **Mac-enforced LAN-only (`sourceIsLan`).** The Mac evaluates transport origin locally from the
   connection object (never from a phone-supplied flag). When `sensitiveSystemActionsLanOnly`,
   `inputLanOnly`, or an action's `lanOnly` flag is set, relay and BLE requests are rejected with
   `lan_required`.
5. **Raw shell OFF by default.** `rawShellEnabled` defaults to `false`. Even when enabled, raw
   shell commands **always** require 60-second Approval HUD confirmation and obey the LAN-only
   gate when `sensitiveSystemActionsLanOnly` is enabled.
6. **Least knowledge on the phone.** The phone never receives script bodies, executable commands,
   or filesystem paths. `remote_capabilities` exposes only opaque `actionId` UUIDs, display names,
   kinds, and policy booleans (`requiresApproval`, `lanOnly`).
7. **Strict wire validation.** Integers only (no floats), canonical lowercase RFC 4122 UUIDs,
   `additionalProperties: false`, optional fields omitted when absent and explicit `null` rejected,
   and exact UTF-8 byte-length bounds.

## 4. Protocol Summary

Six additive Wire Protocol v1 packet types (§6.24–§6.29 of [PROTOCOL.md](../../../PROTOCOL.md))
bring the total from 23 to 29:

| # | `type` | Direction | Purpose |
| --- | --- | --- | --- |
| 24 | `remote_capabilities_request` | Android → macOS | Query current remote policy, permissions, and configured actions. |
| 25 | `remote_capabilities` | macOS → Android | Return flags, Accessibility state, and opaque action summaries. |
| 26 | `remote_system_control` | Android → macOS | Run a quick system/media/power control command. |
| 27 | `remote_input` | Android → macOS | Send pointer, scroll, drag, text, or shortcut key input. |
| 28 | `remote_action_run` | Android → macOS | Trigger a configured action, voice query, or opt-in raw shell command. |
| 29 | `remote_result` | macOS → Android | Report approval progress, completion, output, exit code, or refusal. |

Because receivers ignore unknown packet types (PROTOCOL §4), older peers degrade cleanly.

## 5. Approaches Considered

### A. Extend AirBridge v1 control channel with 6 additive packet types (chosen)

Pros:
- Reuses existing mutual-TLS, E2EE relay, BLE GATT, framing, dedupe, and TrustStore pinning.
- Works identically on LAN, Relay, and BLE with a single server-side `sourceIsLan` policy gate.
- Zero extra ports, listeners, or background daemons.
- Forward-compatible under Wire Protocol v1's unknown-packet rule.

Cons:
- Pointer deltas share the TCP/JSON control frame path, which has higher overhead than raw UDP.
- Requires keeping `PROTOCOL.md`, JSON Schema, golden vectors, Swift, and Kotlin in sync.

Mitigation: trackpad events are coalesced on the client and represented as compact integer deltas
(`-4096...4096`). Latency over LAN is well within interactive feel without a second transport.

### B. Separate TCP/UDP remote-control channel

Pros:
- Lower framing overhead for high-rate UDP mouse deltas.

Cons:
- Doubles transport/discovery/firewall complexity and requires a new handshake/pinning path.
- Does not work cleanly over AirBridge's existing blind WebSocket relay or BLE GATT link.
- Increases attack surface outside the single-port TLS listener design.

Rejected for v1.

### C. WebRTC data channel

Pros:
- Built-in congestion control and unreliable/unordered mode for pointer movement.

Cons:
- Heavy native dependency on both macOS and Android, conflicting with the FOSS/minimal-binary and
  zero-cloud (no STUN/TURN infrastructure) goals.
- Complicates F-Droid reproducible builds and duplicates encryption already provided by TLS/E2EE.

Rejected for v1.

## 6. Success Criteria

- Master switch starts OFF; enabling it without Accessibility guides the user clearly and returns
  `permission_required` only for actions that require Accessibility.
- Sensitive commands and flagged actions respect both `lanOnly` (`sourceIsLan`) and the 60s
  Approval HUD; raw shell is disabled by default and always prompts when enabled.
- Phone never sees local script contents or filesystem paths.
- All 29 golden control vectors pass in both Swift (`swift test`) and Kotlin
  (`./gradlew :protocol-core:test`).
- Quick Controls, Trackpad & Keyboard, and Run Actions feel responsive over LAN and fail gracefully
  with clear status feedback over Relay/BLE or when disabled/denied.
