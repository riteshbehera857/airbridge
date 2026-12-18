# AirBridge Wire Protocol v1

Status: **Approved**
Version: **1**
Date: **2026-12-18**

This document is the normative specification of the AirBridge wire protocol. The JSON Schema and
golden vectors under [`protocol/schemas/`](protocol/schemas/) are part of the contract. Where this
document and the schema disagree, this document wins; the disagreement must be fixed in a pull
request alongside new vectors.

## 1. Conventions

The key words MUST, MUST NOT, REQUIRED, SHALL, SHOULD, SHOULD NOT, MAY and OPTIONAL are to be
interpreted as described in RFC 2119 and RFC 8174.

- All multi-byte integers on the wire are unsigned and **big-endian** (network byte order).
- All strings are UTF-8 without a byte order mark.
- UUIDs are RFC 4122 strings in canonical lowercase form: 36 characters, `8-4-4-4-12` hex groups.
  Device IDs and transfer IDs MUST be UUID version 4.
- Hexadecimal values (`fp`, `sha256`, `token`, `transferToken`) are lowercase hex without a `0x`
  prefix.
- Timestamps are integer Unix epoch milliseconds in UTC (`ts`, `postedAt`).
- "Byte length" always means the number of UTF-8 encoded bytes, not the number of Unicode scalars.
- JSON numbers in v1 are integers only. Fractional values are not defined and MUST be rejected.

Two roles are used throughout:

- **initiator** – the device that opens the TCP connection (the TLS client).
- **responder** – the device that accepts the TCP connection (the TLS server).

Both devices run a listener, so either can be the initiator for a given connection.

## 2. Discovery (mDNS / Bonjour)

Devices advertise a DNS-SD service on the local link.

| Item | Value |
| --- | --- |
| Service type | `_airbridge._tcp.` |
| Domain | `local.` |
| Port | The device's single TLS listener port |
| Host | A stable `.local.` hostname that resolves via A/AAAA records |

The TXT record MUST contain exactly these keys (extra keys are ignored):

| Key | Value | Rules |
| --- | --- | --- |
| `v` | `1` | Decimal protocol version. |
| `id` | Device UUID | Canonical lowercase UUID, stable for the installation. |
| `name` | Device display name | Raw UTF-8, 1–64 **bytes**, no NUL. Not percent-encoded in TXT. |
| `os` | `macos` or `android` | Lowercase. |
| `fp` | Certificate fingerprint prefix | First **16** lowercase hex characters (8 bytes) of the SHA-256 of the DER-encoded TLS certificate. |

Receivers MUST ignore an advertisement if a required key is missing, duplicated, or malformed,
or if `v` is not `1`. The `fp` TXT value is a UI hint only and MUST NOT be trusted for a
connection: the full certificate fingerprint is always verified during TLS (Section 5).

## 3. Transport

### 3.1 Single TLS listener

Each device runs one TCP listener on one port, advertised via mDNS and embedded in pairing QR
codes. Every connection carries exactly one channel. A device MAY accept multiple concurrent
connections.

TLS requirements:

- TLS 1.2 minimum, TLS 1.3 preferred.
- ALPN protocol `airbridge/1`. If ALPN does not negotiate `airbridge/1`, the connection MUST be
  closed.
- Each device owns a self-signed ECDSA P-256 X.509 v3 certificate (Section 12.1). Both peers
  present a certificate (mutual TLS). The responder requests the initiator's certificate.
- Compression and renegotiation MUST be disabled.

### 3.2 Channel discriminator

Immediately after the TLS handshake completes, the **initiator** sends exactly one byte:

| Value | Channel |
| --- | --- |
| `0x01` | Control channel |
| `0x02` | Bulk file stream |

The responder reads exactly one byte and selects the channel. Any other value, or a missing byte,
MUST cause the connection to be closed. The responder never sends a discriminator.

### 3.3 Control channel framing

The control channel carries a sequence of frames, in both directions, until the connection is
closed:

```
+---------------------------+------------------------------+
| length: UInt32 (4 bytes)   | JSON envelope (length bytes) |
+---------------------------+------------------------------+
```

- `length` is the byte length of the UTF-8 JSON envelope. It does not include the 4-byte length
  field.
- `length` MUST be in the range **1 … 1 048 576** (1 MiB) inclusive. A frame with length 0 or
  greater than 1 048 576 MUST be rejected by closing the connection, without sending a response.
- The JSON MUST be a single object and MUST occupy exactly `length` bytes. Trailing bytes are a
  protocol error.
- Frames may be split or coalesced by TCP; receivers MUST read exactly the declared lengths.

### 3.4 Bulk file stream framing

The bulk channel is used for exactly one file per connection, opened by the **sender** of that
file:

```
+---------------------------------+
| 0x02 channel byte (already read)|
+---------------------------------+
| header length: UInt32 (4 bytes) |
| JSON header (header length B)   |
| raw file bytes (exactly size B) |
| ack length: UInt32 (4 bytes)    |
| JSON ack (ack length bytes)     |
+---------------------------------+
```

JSON header (all fields required, no extra fields):

| Field | Type | Meaning |
| --- | --- | --- |
| `transferId` | UUID | Must match an accepted `file_offer`. |
| `fileId` | UUID | Must be one of the accepted files. |
| `transferToken` | 32 hex | Single-use token issued in `file_accept`. |
| `size` | integer | Exact number of raw bytes that follow. |
| `sha256` | 64 hex | SHA-256 of the raw bytes, as announced in `file_offer`. |

- Header length MUST be 1 … 65 536. The header JSON MUST use the exact schema above.
- The sender writes exactly `size` raw bytes. The receiver MUST detect a short stream (EOF) as a
  failure and MUST delete any partial file.
- After consuming the bytes, the receiver responds with a 4-byte big-endian ack length followed by
  a JSON ack of at most 65 536 bytes:

```json
{"ok": true, "sha256": "<64 hex>", "error": null}
```

`sha256` is the hash the receiver actually computed, or `null` if no bytes were hashed. `error` is
`null` on success or one of `bad_token`, `size_mismatch`, `hash_mismatch`, `io_error`, `timeout`.
The connection is closed after the ack.

## 4. Control envelopes

Every control frame contains:

```json
{"v": 1, "id": "<uuid>", "ts": 1797465600000, "type": "ping", "payload": {...}}
```

| Field | Type | Rules |
| --- | --- | --- |
| `v` | integer | MUST be `1`. |
| `id` | UUID | Unique message ID generated by the sender. |
| `ts` | integer | Sender's epoch milliseconds. Informational only; never used for security or ordering. |
| `type` | string | One of the 16 packet types in Section 6. |
| `payload` | object | Type-specific, defined in Section 6 and the JSON Schema. |

Envelope rules:

- Receivers MUST ignore an envelope whose `type` is unknown (forward compatibility) but MUST
  reject (close the connection) an envelope with a known `type` whose payload does not validate.
- Extra top-level or payload members are a protocol error.
- `id` duplicates within 5 minutes SHOULD be ignored rather than reprocessed.
- `ts` MUST NOT be used for authorization, replay protection or ordering.

### 4.1 Canonical JSON

Wherever a deterministic serialization is needed (golden vectors, test comparisons, future
signatures), canonical JSON is **RFC 8785 JSON Canonicalization Scheme (JCS)**: UTF-8, object keys
sorted by UTF-16 code units, no insignificant whitespace, and JCS number/string escaping rules. In
v1 all numbers are integers within the IEEE-754 safe range.

## 5. Pairing and trust

### 5.1 Pairing QR URI

A device opens pairing by displaying:

```
airbridge://pair?v=1&id=<uuid>&name=<pctEncoded>&host=<ip>&port=<uint16>&fp=<64-hex-sha256>&token=<32-hex>
```

| Parameter | Rules |
| --- | --- |
| `v` | MUST be `1`. |
| `id` | Device UUID of the QR host, lowercase canonical. |
| `name` | UTF-8 display name, percent-encoded per RFC 3986, 1–64 bytes after decoding. `%20` is a space; `+` is a literal plus, never a space. |
| `host` | IPv4 literal, bracketed IPv6 literal, or DNS name of the QR host. IPv4 literals are RECOMMENDED. |
| `port` | Decimal TCP port, 1–65535, no leading zeros. |
| `fp` | Full 64 lowercase hex SHA-256 fingerprint of the QR host's DER certificate. |
| `token` | 32 lowercase hex (128-bit) single-use pairing token. |

Parsing rules: the scheme MUST be `airbridge`, the authority MUST be `pair`, and there MUST be no
userinfo, port, path segment or fragment. All seven parameters are required. Duplicate parameters
are invalid. Unknown parameters are ignored. A `v` other than `1` is an unsupported version.

The token is valid for **120 seconds** after the QR code is generated and is invalidated by a
successful pairing, a failed attempt, or expiry. A new QR code (and token) must be generated
afterwards.

### 5.2 Pairing flow

1. The QR host generates `id`, `name`, `fp`, `port`, a random `token`, and displays the URI.
2. The scanner connects to `host:port` over TLS, verifies that the server certificate's full
   SHA-256 fingerprint equals the QR `fp`, opens a control channel (`0x01`), and sends
   `pair_request` with its own `deviceId`, `name`, `os`, `fp` and the scanned `token`.
3. The QR host checks: token matches, token is unexpired, the `fp` claim equals the fingerprint of
   the initiator's presented TLS certificate, and no pairing is already in progress. It then asks
   the user to confirm (or rejects with `declined`).
4. On acceptance the host replies `pair_accept` with its own `deviceId`, `name`, `os`, and `fp`,
   and stores the initiator's device ID and certificate fingerprint. On failure it replies
   `pair_reject` with a reason.
5. The scanner verifies that `pair_accept.deviceId` equals the QR `id` and that `pair_accept.fp`
   equals the QR host's certificate fingerprint, then stores the host's device ID and
   fingerprint.

After pairing, every connection in either direction requires both certificates to match the
TrustStore. A mismatch MUST abort the connection before any application data is exchanged.

`pair_reject.reason` is one of `declined`, `bad_token`, `busy`, `timeout`.

### 5.3 TrustStore

Each device persists a mapping:

```
deviceId -> { certificateSha256, name, os, pairedAt, lastSeenAt }
```

- Entries are only created by a successful QR pairing.
- There is no silent trust-on-first-use.
- A certificate that does not match the stored fingerprint for that device ID is rejected, even
  if the device claims a different ID.
- Users can revoke an entry; revocation closes existing channels and deletes the entry.
- Secrets (private keys, pairing state) are stored in platform-protected storage (macOS Keychain,
  Android Keystore-backed storage).

### 5.4 Control-channel tie-break

If two devices accidentally hold two control channels at once, both MUST keep the channel whose
initiator has the lexicographically smaller device UUID string and close the other.

## 6. Packet types

All 16 packet types are defined below. Payloads are closed objects: all listed fields are
required unless marked optional, and no extra fields are allowed. String limits are byte limits
unless stated otherwise.

| # | `type` | Direction in v1 | Purpose |
| --- | --- | --- | --- |
| 1 | `ping` | either | Liveness check. |
| 2 | `pong` | either | Reply to `ping`. |
| 3 | `pair_request` | scanner → QR host | Begin pairing. |
| 4 | `pair_accept` | QR host → scanner | Pairing accepted. |
| 5 | `pair_reject` | QR host → scanner | Pairing refused. |
| 6 | `device_status` | either | Battery and feature availability. |
| 7 | `clipboard_set` | either | Clipboard text update. |
| 8 | `notification_post` | Android → macOS | Mirror or update a notification. |
| 9 | `notification_dismiss` | either | Dismiss a mirrored notification. |
| 10 | `notification_reply` | macOS → Android | Quick reply to a notification. |
| 11 | `call_state` | Android → macOS | Incoming/active call state. |
| 12 | `call_action` | macOS → Android | Silence or reject a call. |
| 13 | `file_offer` | sender → receiver | Announce files. |
| 14 | `file_accept` | receiver → sender | Accept files and issue tokens. |
| 15 | `file_reject` | receiver → sender | Reject a transfer. |
| 16 | `file_complete` | receiver → sender | Final per-file result. |

### 6.1 `ping`

```json
{"nonce": "7f3a9c"}
```

`nonce`: string, 1–64 bytes. The peer answers with `pong` carrying the same nonce within 5 seconds.
An idle control channel sends `ping` every 30 seconds; 90 seconds without any frame marks the peer
dead.

### 6.2 `pong`

```json
{"nonce": "7f3a9c"}
```

Same schema as `ping`; echoes the nonce.

### 6.3 `pair_request`

```json
{"deviceId": "<uuid>", "name": "Ritesh's Pixel 9", "os": "android", "fp": "<64 hex>", "token": "<32 hex>"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `deviceId` | UUID | The sender's stable device ID. |
| `name` | string | 1–64 bytes. |
| `os` | enum | `macos` or `android`. |
| `fp` | 64 hex | Fingerprint of the sender's TLS certificate. |
| `token` | 32 hex | Token from the scanned QR URI. |

### 6.4 `pair_accept`

```json
{"deviceId": "<uuid>", "name": "Ritesh's MacBook Pro", "os": "macos", "fp": "<64 hex>"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `deviceId` | UUID | The QR host's device ID; MUST equal the `id` in the scanned QR URI. |
| `name` | string | 1–64 bytes. |
| `os` | enum | `macos` or `android`. |
| `fp` | 64 hex | Fingerprint of the QR host's TLS certificate. |

### 6.5 `pair_reject`

```json
{"reason": "bad_token"}
```

`reason`: `declined`, `bad_token`, `busy`, or `timeout`.

### 6.6 `device_status`

```json
{"battery": {"level": 82, "charging": false}, "clipboardSync": true, "notificationSync": true}
```

| Field | Type | Rules |
| --- | --- | --- |
| `battery.level` | integer | 0–100. |
| `battery.charging` | boolean | |
| `clipboardSync` | boolean | Clipboard feature enabled and permitted. |
| `notificationSync` | boolean | Notification access granted and enabled. |

Sent when a value changes and at least every 60 seconds while a control channel is open.

### 6.7 `clipboard_set`

```json
{"text": "hello", "sha256": "<64 hex>"}
```

`text` is UTF-8 clipboard text; `sha256` is the SHA-256 of its UTF-8 bytes. v1 is text only.
Receivers MUST verify the hash. Echo suppression is defined in Section 8.1.

### 6.8 `notification_post`

```json
{
  "key": "com.example.mail|tag-42|42",
  "app": "Mail",
  "title": "Sam Rivera",
  "text": "Are we still on for lunch?",
  "postedAt": 1797465600123,
  "replyable": true
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `key` | string | 1–256 bytes, stable for the notification's lifetime. |
| `app` | string | 1–128 bytes, human-readable app name. |
| `title` | string | 0–512 bytes. |
| `text` | string | 0–4096 bytes. |
| `postedAt` | integer | Epoch ms, ≥ 0. |
| `replyable` | boolean | Whether quick reply is supported. |

A `notification_post` with an existing `key` updates the mirrored notification.

### 6.9 `notification_dismiss`

```json
{"key": "com.example.mail|tag-42|42"}
```

`key`: 1–256 bytes. Both sides may send it; dismissing on one side dismisses on the other.

### 6.10 `notification_reply`

```json
{"key": "com.example.mail|tag-42|42", "text": "Yes, 12:30 works"}
```

`key`: 1–256 bytes; `text`: 1–4096 bytes.

### 6.11 `call_state`

```json
{"state": "ringing", "number": "+15550199", "contact": "Sam Rivera"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `state` | enum | `ringing`, `active`, `ended`. |
| `number` | string, optional | 1–32 bytes. |
| `contact` | string, optional | 1–128 bytes. |

### 6.12 `call_action`

```json
{"action": "silence"}
```

`action`: `silence` or `reject`.

### 6.13 `file_offer`

```json
{
  "transferId": "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60",
  "files": [
    {
      "fileId": "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e",
      "name": "IMG_20261218_142233.jpg",
      "size": 2457600,
      "sha256": "<64 hex>"
    }
  ]
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `transferId` | UUID | New per offer. |
| `files` | array | 1–256 entries. |
| `files[].fileId` | UUID | Unique within the offer. |
| `files[].name` | string | 1–255 bytes; display name only. |
| `files[].size` | integer | 0 … 9007199254740991 (2^53−1). |
| `files[].sha256` | 64 hex | Hash of the file contents. |

The receiver may impose a lower size limit and reject with `too_large`.

### 6.14 `file_accept`

```json
{
  "transferId": "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60",
  "files": [
    {
      "fileId": "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e",
      "transferToken": "0123456789abcdef0123456789abcdef"
    }
  ]
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `transferId` | UUID | Must match the offer. |
| `files` | array | 1–256 accepted entries, each from the offer. |
| `files[].fileId` | UUID | |
| `files[].transferToken` | 32 hex | Random, single use, valid 60 seconds after this packet. |

A receiver may accept a subset. Files not accepted are implicitly skipped.

### 6.15 `file_reject`

```json
{"transferId": "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60", "reason": "declined"}
```

`reason`: `declined`, `busy`, `too_large`, or `error`.

### 6.16 `file_complete`

```json
{
  "transferId": "6f9d2a4e-8b1c-4e7a-9d3f-2c5b8a1e4f60",
  "fileId": "b2e4c6a8-1d3f-4b5a-8c7e-9f0a1b2c3d4e",
  "ok": true,
  "sha256": "<64 hex>"
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `transferId` | UUID | |
| `fileId` | UUID | |
| `ok` | boolean | Final result. |
| `sha256` | 64 hex, optional | Verified hash when `ok` is true. |
| `error` | string, optional | 1–256 bytes; machine-readable code when `ok` is false. |

Sent by the receiver over the control channel after the bulk ack (or after an abort). The sender
MUST NOT consider a file delivered until `file_complete` with `ok: true` arrives.

## 7. File transfer flow

1. Sender computes each file's SHA-256 and sends `file_offer`.
2. Receiver validates limits, prompts the user, and replies with `file_accept` (tokens for the
   accepted files) or `file_reject`.
3. For each accepted file the sender opens a **new** TLS connection, sends channel byte `0x02`,
   the bulk header, and the bytes (Section 3.4).
4. Receiver verifies token, size and hash, writes the file atomically to a sanitized name
   (Section 9), sends the bulk ack, and then sends `file_complete` on the control channel.
5. On any failure the receiver deletes the partial file and sends `file_complete` with
   `ok: false` and an error code.

Transfer tokens are bound to one `(transferId, fileId)` pair, are single use, and expire 60
seconds after `file_accept`. A receiver MUST reject an expired or reused token with
`bad_token`.

## 8. Feature semantics

### 8.1 Clipboard and echo suppression

Each device keeps a bounded set of the SHA-256 hashes of clipboard text it has sent or received
(capacity at least 16, retention at least 120 seconds).

- Before sending, hash the local clipboard text. If the hash is in the set, do not send.
- On receiving `clipboard_set`, verify `sha256`. If it matches the current local clipboard or a
  hash in the set, ignore it (this is the echo loop). Otherwise apply it to the local clipboard
  without re-broadcasting, and record the hash.
- Never log clipboard contents.

### 8.2 OTP detection

OTP detection is local: it never adds a wire packet. A reference extractor:

1. Find digit candidates of 4–8 total digits, either contiguous (`(?<!\d)\d{4,8}(?!\d)`) or split
   once by a space or hyphen (`(?<!\d)\d{2,4}[ -]\d{2,4}(?!\d)`).
2. Reject candidates immediately preceded by `$` or `#`.
3. Accept only if an OTP keyword occurs within 60 characters before or after: `otp`,
   `one-time`, `one time`, `verification`, `verify`, `code`, `passcode`, `password`, `pin`,
   `2fa`, `two-factor`, `auth`, `sign in`, `sign-in`, `login`, `log in`.
4. Choose the candidate nearest a keyword; break ties by earliest position.
5. Normalize by removing spaces and hyphens.

The golden vectors in `protocol/schemas/vectors/otp_cases.json` are normative for this behavior.
Auto-copy happens only when the user has enabled it; no OTP is sent anywhere except as ordinary
clipboard sync.

### 8.3 Notifications

`key` is chosen by the source and is stable while the notification exists. `notification_post`
with a known key updates it; `notification_dismiss` removes it on both sides; `notification_reply`
is delivered to the source app's reply action (Android `RemoteInput`). Mirroring respects the
user's per-app filters.

### 8.4 Calls

`call_state` drives the incoming-call HUD on macOS. `call_action` is sent when the user taps
silence or reject. v1 does not carry call audio (Section 13).

### 8.5 Battery

`device_status.battery` drives the peer battery indicator. Values are advisory and may be stale
by up to 60 seconds.

## 9. Filename sanitization

Received display names are never used as paths. The receiver:

1. Replaces `\` (U+005C) with `/` and keeps only the substring after the last `/` (basename).
2. Removes Unicode control characters (category Cc) and bidirectional override characters
   (U+202A–U+202E, U+2066–U+2069).
3. Trims leading/trailing ASCII whitespace and trailing dots.
4. Maps empty, `.` and `..` to `unnamed`.
5. Prefixes Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`,
   `LPT1`–`LPT9`, case-insensitive, with or without an extension) with `_`.
6. Truncates to at most 255 UTF-8 bytes while preserving the extension when possible.
7. Resolves collisions by appending ` (1)`, ` (2)`, … before the extension.

Files are written inside an application-chosen directory to a temporary name and atomically
renamed only after size and hash verification.

## 10. Error handling and timeouts

- Control-channel framing or validation errors are fatal: close the connection. v1 has no error
  envelope.
- `pair_reject` and the bulk ack `error` field are the only application-level error reports.
- TLS handshake: 10 seconds.
- Waiting for the channel byte: 5 seconds.
- Control keepalive: ping after 30 seconds idle; dead after 90 seconds.
- Pairing token: 120 seconds.
- Bulk header: 10 seconds; data idle timeout: 30 seconds; waiting for ack: 30 seconds.
- Transfer token: 60 seconds.

## 11. Versioning and compatibility

Version 1 is identified by `v: 1` in the envelope, `v=1` in mDNS TXT and the pairing URI, and
ALPN `airbridge/1`. A future version may negotiate a new ALPN identifier and TXT value.

Within v1: unknown packet types are ignored, unknown mDNS TXT keys and QR query parameters are
ignored, and unknown fields inside a known payload are rejected. Any incompatible change requires
a new protocol version and new golden vectors.

## 12. Security model

### 12.1 Device identity

- Each installation generates one ECDSA P-256 key pair and a self-signed X.509 v3 certificate
  (SHA-256 signature, 10-year validity, subject common name = device UUID).
- Private keys are stored in platform-protected storage and are non-exportable where the platform
  allows it.
- The certificate is the device's long-term identity. There is no certificate authority and no
  cloud directory.

### 12.2 Authentication and pinning

- Trust is established only by scanning a QR code displayed on the other device.
- During pairing, the scanner verifies the server certificate against the full `fp` from the QR,
  and the QR host verifies the claimed client `fp` against the presented client certificate and
  the unexpired single-use `token`.
- Afterwards both sides pin the peer's full SHA-256 certificate fingerprint in the TrustStore and
  require mutual authentication on every connection.
- mDNS TXT `fp` (16 hex) is a hint for the UI; it never replaces full verification.
- Pairing tokens and transfer tokens are 128-bit random, single use and time limited.

### 12.3 Threat model

| Threat | Mitigation |
| --- | --- |
| Passive LAN eavesdropping | TLS with forward secrecy (ECDHE). |
| Active MITM during pairing | QR-carried full certificate fingerprint. |
| Spoofed mDNS advertisement | Fingerprint pinning at TLS; TXT data is untrusted. |
| Unauthorized pairing | 128-bit single-use token, 120 s expiry, user confirmation. |
| Replay of pairing or transfer | Single-use tokens, expiry, TrustStore pinning. |
| Malicious filenames / path traversal | Basename sanitization, fixed destination directory, atomic writes. |
| Clipboard echo loops | SHA-256 deduplication set. |
| Notification/clipboard injection | Only authenticated, pinned peers can open a channel. |

AirBridge performs no cloud communication. Nothing leaves the local network except traffic the
user explicitly initiates.

## 13. Out of scope for v1

- Bluetooth HFP call audio.
- Off-LAN relay servers or any cloud rendezvous.
- Rich notification actions beyond quick reply.
- Clipboard formats other than UTF-8 text.
- Multi-device group sessions (one trusted peer per connection).

## 14. Golden vectors

Normative test data lives in:

- `protocol/schemas/envelope.schema.json` – JSON Schema (draft 2020-12) for the envelope and all
  16 payloads.
- `protocol/schemas/vectors/pairing_qr.json` – valid and invalid pairing URIs.
- `protocol/schemas/vectors/control_packets.json` – one canonical envelope per packet type.
- `protocol/schemas/vectors/otp_cases.json` – OTP extraction cases.

Implementations MUST pass these vectors on both platforms. Vectors are never edited to make an
implementation pass; fix the implementation or, with justification, the specification.
