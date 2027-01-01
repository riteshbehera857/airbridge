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
| `size` | integer | Exact total file size in bytes. |
| `sha256` | 64 hex | SHA-256 of the full file bytes, as announced in `file_offer`. |
| `resumeOffset` | integer, optional | Byte offset (`0` … `9007199254740991`) to resume from. Omitted when `nil` or `0`. |

- Header length MUST be 1 … 65 536. The header JSON MUST use the exact schema above (with
  `resumeOffset` optional and omitted when `nil` or `0`).
- When `resumeOffset > 0`, it MUST be strictly less than `size` and MUST match the exact byte
  length of the deterministic partial file (`.airbridge-part-<transferId>-<fileId>.part`). The
  receiver hashes bytes `0..<resumeOffset` of that partial file, seeks to EOF, and appends the
  remaining `size - resumeOffset` bytes sent on the wire.
- On a transient network/EOF interruption, receivers MAY preserve the deterministic `.part` file
  so a subsequent retry can resume from it. Receivers MUST delete `.part` files on `file_cancel`,
  explicit cancellation, or SHA-256 mismatch.
- The sender writes exactly `size - resumeOffset` raw bytes.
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
| `type` | string | One of the 38 packet types in Section 6. |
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

All 38 packet types are defined below. Payloads are closed objects: all listed fields are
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
| 12 | `call_action` | macOS → Android | Silence, reject, answer or hang up a call. |
| 13 | `file_offer` | sender → receiver | Announce files. |
| 14 | `file_accept` | receiver → sender | Accept files and issue tokens. |
| 15 | `file_reject` | receiver → sender | Reject a transfer. |
| 16 | `file_complete` | receiver → sender | Final per-file result. |
| 17 | `open_url` | either | Open an `http`/`https` URL on the peer. |
| 18 | `ring_device` | either | Start or stop ringing the peer to locate it. |
| 19 | `file_cancel` | either | Cancel an active file transfer. |
| 20 | `file_search_request` | Android → macOS | Search allowed local folders for files. |
| 21 | `file_search_results` | macOS → Android | Matching file metadata or error for a search request. |
| 22 | `file_fetch_request` | Android → macOS | Request delivery of a previously returned search result. |
| 23 | `file_fetch_status` | macOS → Android | Approval progress or refusal for a `file_fetch_request`. |
| 24 | `fs_list_request` | Android → macOS | List roots or directory entries on Mac storage. |
| 25 | `fs_list_response` | macOS → Android | Directory entries or error for an `fs_list_request`. |
| 26 | `fs_read_request` | Android → macOS | Read a file directly from Mac storage by virtual path. |
| 27 | `fs_mkdir_request` | Android → macOS | Create a directory inside a writable Mac storage folder. |
| 28 | `fs_op_response` | macOS → Android | Result or error for a storage operation (`fs_read_request` / `fs_mkdir_request`). |
| 29 | `remote_capabilities_request` | Android → macOS | Request current Mac Remote capabilities and policy state. |
| 30 | `remote_capabilities` | macOS → Android | Report Mac Remote flags, Accessibility state, and opaque action list. |
| 31 | `remote_system_control` | Android → macOS | Trigger a media, volume, brightness, lock, or sleep control. |
| 32 | `remote_input` | Android → macOS | Send relative pointer, click, drag, scroll, text, or shortcut input. |
| 33 | `remote_action_run` | Android → macOS | Run a configured action, voice query, or opt-in raw shell command. |
| 34 | `remote_result` | macOS → Android | Approval progress, result status, optional output, and exit code. |
| 35–37 | — | — | Reserved for `update_offer`, `update_request` and `update_status` (phone updates, in development). |
| 38 | `call_dial` | macOS → Android | Ask the phone to place a call. |
| 39 | `call_dial_status` | Android → macOS | Result of a `call_dial`. |
| 40 | `missed_calls_request` | macOS → Android | Ask for missed calls and turn on live missed-call updates. |
| 41 | `missed_call` | Android → macOS | One missed call from the phone's call log. |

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

`text` is UTF-8 clipboard text; `sha256` is the SHA-256 of its UTF-8 bytes. `clipboard_set` carries
text only; clipboard images travel as a `file_offer` with `"purpose": "clipboard_image"`
(Section 8.1).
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

| `action` | Effect on the phone | Valid while |
| --- | --- | --- |
| `silence` | Stops the ringtone. The call keeps ringing. | `ringing` |
| `reject` | Declines a ringing call, or ends an active one. | `ringing`, `active` |
| `answer` | Answers the ringing call. Audio stays on the phone (Section 8.4). | `ringing` |
| `hang_up` | Ends the call. | `ringing`, `active` |

The receiver ignores an action that does not fit the current call state; the next `call_state`
tells the sender what happened. `answer` and `hang_up` were added on 2026-12-20. A receiver built
before then treats them as an invalid payload and closes the connection (Section 4), so update
both apps together.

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
| `purpose` | enum, optional | `"file"` (default, omitted when canonical), `"clipboard_image"`, `"camera_capture"`, or `"storage_fetch"`. |
| `destinationPath` | string, optional | 1–1024 bytes; target writable Mac virtual folder path for uploads. Omitted when absent; explicit `null` MUST be rejected. |

When `purpose` is `"file"`, senders MUST omit `"purpose"` from the JSON object so canonical v1
`file_offer` envelopes stay byte-for-byte identical. Explicit `"purpose": null`, explicit
`"destinationPath": null`, and unknown `purpose` values MUST be rejected.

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
| `files[].resumeOffset` | integer, optional | Byte offset (`0` … `9007199254740991`) of a valid existing `.part` file to resume from. Omitted when `nil` or `0`. |

A receiver may accept a subset. Files not accepted are implicitly skipped. When resuming a
previously interrupted transfer, the receiver includes a non-zero `resumeOffset` matching its
stored deterministic `.part` file length (`0 < resumeOffset < size`); senders MUST omit
`resumeOffset` when `nil` or `0`.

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

### 6.17 `open_url`

```json
{"url": "https://airbridge.dev/docs", "title": "AirBridge Docs"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `url` | string | 1–2048 bytes, no ASCII control characters or whitespace. MUST parse as a URI whose lowercase scheme is `http` or `https` with a non-empty host. |
| `title` | string, optional | 1–256 bytes; omitted when absent. |

Receivers MUST validate the URL before handing it to the operating system and MUST reject
non-`http`/`https` schemes such as `file://`, `javascript:`, `tel:`, `intent:`, and `airbridge://`.

### 6.18 `ring_device`

```json
{"action": "start"}
```

`action`: `start` or `stop`.

Receivers SHOULD enforce a 60-second safety bound and automatically stop ringing if no `stop`
packet arrives or if the control session disconnects.

### 6.19 `file_cancel`

```json
{"transferId": "11111111-2222-4333-8444-555555555555", "reason": "user_cancelled"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `transferId` | UUID | Transfer to cancel. |
| `reason` | string, optional | 1–256 bytes; omitted when absent. |

Either side MAY send `file_cancel` to abort an in-flight or pending transfer. Receivers MUST cancel
any active task or stream for `transferId`, revoke outstanding transfer tokens, unregister the
offer, and delete any partial temporary file (`.part`). Cancelled transfers do not emit a
`file_complete` failure ack.

### 6.20 `file_search_request`

```json
{"requestId": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee", "query": "resume pdf from last week", "limit": 10}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `file_search_results`. |
| `query` | string | 1–256 bytes. Natural-language or keyword file query. |
| `limit` | integer, optional | 1–25. Omitted when absent; explicit `null` MUST be rejected. |

### 6.21 `file_search_results`

```json
{
  "requestId": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
  "results": [
    {
      "resultId": "11111111-aaaa-4bbb-8ccc-222222222222",
      "name": "Resume_2026.pdf",
      "folder": "Documents/Jobs",
      "size": 245120,
      "modifiedAt": 1797400000000,
      "mime": "application/pdf"
    }
  ]
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Matches the originating `file_search_request`. |
| `results` | array | 0–25 `FileSearchResult` objects. |
| `error` | string, optional | 1–256 bytes; omitted when absent; explicit `null` MUST be rejected. |

Each `FileSearchResult` object has:

| Field | Type | Rules |
| --- | --- | --- |
| `resultId` | UUID | Opaque, temporary server-assigned identifier (never a filesystem path). |
| `name` | string | 1–255 bytes; display filename. |
| `folder` | string | 1–256 bytes; relative display folder name. |
| `size` | integer | 0 … 9007199254740991 (2^53−1). |
| `modifiedAt` | integer | Epoch ms, 0 … 9007199254740991. |
| `mime` | string, optional | 1–128 bytes; omitted when absent; explicit `null` MUST be rejected. |

### 6.22 `file_fetch_request`

```json
{"resultId": "11111111-aaaa-4bbb-8ccc-222222222222"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `resultId` | UUID | Opaque identifier returned in a prior `file_search_results` packet. |

The responder resolves `resultId` from its expiring local cache and re-verifies that the target
remains a safe regular file inside an allowed root. If it sends without asking, it initiates a
standard `file_offer` transfer. If its user has chosen to approve each fetch, it sends
`file_fetch_status` with `awaiting_approval`, prompts the user, and then either initiates the
`file_offer` (allowed) or sends `file_fetch_status` with `denied`. If it cannot or will not serve
the request (remote search turned off, unknown or expired `resultId`, or the file is no longer a
safe candidate) it sends `file_fetch_status` with `unavailable`.

### 6.23 `file_fetch_status`

```json
{"resultId": "11111111-aaaa-4bbb-8ccc-222222222222", "status": "awaiting_approval"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `resultId` | UUID | Echoes the `resultId` of the `file_fetch_request` it answers. |
| `status` | string | One of `awaiting_approval`, `denied`, `unavailable`. |

- `awaiting_approval`: the responder is asking its user. Within **60 seconds** of sending it, the
  responder MUST either initiate a `file_offer` for the file or send `denied`. When 60 seconds pass
  without a decision, the responder dismisses its prompt and sends `denied`.
- `denied`: the user declined, or the approval window expired. Terminal for this request.
- `unavailable`: the responder will not send this result. Terminal; the requester should search again.
- There is no "approved" status: the `file_offer` that follows is the approval.
- A responder already waiting on approval for a `resultId` answers a repeated `file_fetch_request`
  for it with `awaiting_approval` again and does not prompt twice.
- Requester timing: with no `file_fetch_status` and no `file_offer`, a requester MAY give up 20
  seconds after `file_fetch_request`. After `awaiting_approval` it SHOULD keep waiting at least
  **90 seconds** for the `file_offer` or `denied`.
- A requester ignores a `file_fetch_status` for a `resultId` it is not waiting on.
- A responder that predates this packet sends none; the requester then falls back to its timeout.
  A requester that predates it ignores it (Section 4).

### 6.24 `fs_list_request`

```json
{"path": "home/Documents", "requestId": "22222222-aaaa-4bbb-8ccc-333333333333"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `fs_list_response`. |
| `path` | string, optional | 1–1024 bytes; virtual storage path. Omit to list storage roots. Explicit `null` MUST be rejected. |
| `includeHidden` | boolean, optional | Include dotfiles when `true`. Omitted when absent; explicit `null` MUST be rejected. |

### 6.25 `fs_list_response`

```json
{
  "requestId": "22222222-aaaa-4bbb-8ccc-333333333333",
  "path": "home/Documents",
  "entries": [
    {
      "path": "home/Documents/Report.pdf",
      "name": "Report.pdf",
      "isDirectory": false,
      "size": 102400,
      "modifiedAt": 1797400000000,
      "mime": "application/pdf"
    }
  ],
  "writable": true
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Matches the originating `fs_list_request`. |
| `path` | string | 0–1024 bytes; empty string when listing roots. |
| `entries` | array | 0–500 `FsEntry` objects. |
| `writable` | boolean | Whether files and directories may be created under `path`. |
| `error` | string, optional | 1–256 bytes; omitted when absent; explicit `null` MUST be rejected. |

Each `FsEntry` object has:

| Field | Type | Rules |
| --- | --- | --- |
| `path` | string | 1–1024 bytes; virtual storage path. |
| `name` | string | 1–255 bytes; display filename or folder name. |
| `isDirectory` | boolean | `true` for directories and roots. |
| `size` | integer | 0 … 9007199254740991 (2^53−1). |
| `modifiedAt` | integer | Epoch ms, 0 … 9007199254740991. |
| `mime` | string, optional | 1–128 bytes; omitted when absent; explicit `null` MUST be rejected. |
| `childCount` | integer, optional | 0 … 9007199254740991; omitted when absent; explicit `null` MUST be rejected. |

### 6.26 `fs_read_request`

```json
{
  "requestId": "22222222-aaaa-4bbb-8ccc-444444444444",
  "path": "home/Documents/Report.pdf",
  "transferId": "33333333-aaaa-4bbb-8ccc-555555555555"
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `fs_op_response` on error. |
| `path` | string | 1–1024 bytes; virtual path of the file to read. |
| `transferId` | UUID | Transfer ID the responder uses for the resulting `file_offer` (`purpose: "storage_fetch"`). |

### 6.27 `fs_mkdir_request`

```json
{
  "requestId": "22222222-aaaa-4bbb-8ccc-666666666666",
  "parentPath": "home/Documents",
  "name": "Receipts"
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `fs_op_response`. |
| `parentPath` | string | 1–1024 bytes; virtual path of an existing writable directory. |
| `name` | string | 1–255 bytes; name of the new directory. |

### 6.28 `fs_op_response`

```json
{
  "requestId": "22222222-aaaa-4bbb-8ccc-666666666666",
  "ok": true,
  "entry": {
    "path": "home/Documents/Receipts",
    "name": "Receipts",
    "isDirectory": true,
    "size": 0,
    "modifiedAt": 1797400000000
  }
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Matches the originating request. |
| `ok` | boolean | Whether the operation succeeded. |
| `entry` | `FsEntry`, optional | Created or affected entry; omitted when absent; explicit `null` MUST be rejected. |
| `error` | string, optional | 1–256 bytes; omitted when absent; explicit `null` MUST be rejected. |

### 6.29 `remote_capabilities_request`

```json
{}
```

Empty closed object (`additionalProperties: false`). Sent from phone to Mac to query current Mac
Remote enablement, Accessibility permission state, policy flags, and opaque action summaries.

### 6.30 `remote_capabilities`

```json
{
  "enabled": true,
  "accessibilityGranted": true,
  "quickControlsEnabled": true,
  "inputEnabled": true,
  "inputLanOnly": false,
  "actionsEnabled": true,
  "rawShellEnabled": false,
  "actions": [
    {
      "actionId": "22222222-3333-4444-8555-666666666666",
      "name": "Focus Mode",
      "kind": "shortcut",
      "requiresApproval": false,
      "lanOnly": false
    }
  ]
}
```

| Field | Type | Rules |
| --- | --- | --- |
| `enabled` | boolean | Master Mac Remote switch. |
| `accessibilityGranted` | boolean | Whether macOS Accessibility permission is granted. |
| `quickControlsEnabled` | boolean | Whether Quick Controls are enabled. |
| `inputEnabled` | boolean | Whether Trackpad & Keyboard input is enabled. |
| `inputLanOnly` | boolean | Whether input is restricted to direct LAN connections. |
| `actionsEnabled` | boolean | Whether Run Actions are enabled. |
| `rawShellEnabled` | boolean | Whether opt-in raw shell execution is enabled. |
| `actions` | array | 0–50 `RemoteActionSummary` objects. |

Each `RemoteActionSummary` object contains only opaque metadata (never script bodies or paths):

| Field | Type | Rules |
| --- | --- | --- |
| `actionId` | UUID | Canonical lowercase UUID identifying the configured action. |
| `name` | string | 1–64 bytes; display name. |
| `kind` | enum | `shortcut`, `app`, or `script`. |
| `requiresApproval` | boolean | Whether running the action triggers the 60-second Approval HUD. |
| `lanOnly` | boolean | Whether the action is restricted to direct LAN connections. |

### 6.31 `remote_system_control`

```json
{"requestId": "33333333-4444-4555-8666-777777777777", "command": "play_pause"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `remote_result`. |
| `command` | enum | `play_pause`, `next_track`, `prev_track`, `volume_up`, `volume_down`, `mute_toggle`, `brightness_up`, `brightness_down`, `lock_screen`, or `sleep_mac`. |

### 6.32 `remote_input`

```json
{"kind": "key", "key": "c", "modifiers": ["cmd"]}
```

| Field | Type | Rules |
| --- | --- | --- |
| `kind` | enum | `move`, `click`, `mouse_down`, `mouse_up`, `scroll`, `text`, or `key`. |
| `dx` | integer | `-4096` … `4096`. Required iff `kind` is `move` or `scroll`; forbidden otherwise. |
| `dy` | integer | `-4096` … `4096`. Required iff `kind` is `move` or `scroll`; forbidden otherwise. |
| `button` | enum, optional | `left` or `right`. Allowed only on `click`, `mouse_down`, `mouse_up`; omitted when absent. |
| `count` | integer, optional | `1` … `3`. Allowed only on `click`; omitted when absent. |
| `text` | string | 1–512 bytes. Required iff `kind` is `text`; forbidden otherwise. |
| `key` | enum | `return`, `escape`, `tab`, `delete`, `space`, `up`, `down`, `left`, `right`, `a`, `c`, `f`, `l`, `q`, `r`, `s`, `t`, `v`, `w`, `x`, or `z`. Required iff `kind` is `key`; forbidden otherwise. |
| `modifiers` | array, optional | 1–4 unique values from `cmd`, `shift`, `opt`, `ctrl`. Allowed only on `key`; omitted when absent or empty. |

Explicit `null` values on optional fields MUST be rejected.

### 6.33 `remote_action_run`

```json
{"requestId": "44444444-5555-4666-8777-888888888888", "actionId": "22222222-3333-4444-8555-666666666666"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Caller-generated ID echoed in `remote_result`. |
| `actionId` | UUID | Opaque action identifier from `remote_capabilities`. |
| `voiceQuery` | string | 1–256 bytes; matched locally on Mac against configured actions. |
| `rawCommand` | string | 1–512 bytes; accepted only when `rawShellEnabled` is true (always requires approval). |

Exactly one of `actionId`, `voiceQuery`, or `rawCommand` MUST be present. Zero, more than one,
or explicit `null` MUST be rejected.

### 6.34 `remote_result`

```json
{"requestId": "44444444-5555-4666-8777-888888888888", "status": "ok", "output": "done", "exitCode": 0}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Echoes the originating `remote_system_control` or `remote_action_run` ID. |
| `status` | enum | `awaiting_approval`, `ok`, `failed`, `denied`, `disabled`, `lan_required`, `permission_required`, or `not_found`. |
| `output` | string, optional | 1–4096 bytes; omitted when absent; explicit `null` MUST be rejected. |
| `exitCode` | integer, optional | `-255` … `255`; omitted when absent; explicit `null` MUST be rejected. |

- `awaiting_approval`: the Mac is showing the 60-second Approval HUD. Within 60 seconds it sends a
  terminal status (`ok`, `failed`, or `denied`).
- `lan_required`: the Mac rejected a relay/BLE request under its local LAN-only policy.
- `permission_required`: macOS Accessibility permission is missing for the requested command.

### 6.38 `call_dial`

```json
{"requestId": "11111111-2222-4333-8444-555555555555", "number": "+15550199"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Generated by the Mac for each attempt. |
| `number` | string | 1–32 bytes, no ASCII control characters. |

The phone dials `number` only if it matches `^\+?[0-9][0-9,;]*$`, and otherwise replies
`invalid_number`. The schema enforces only the length, so a bad number gets a reply instead of a
closed connection (Section 4). The Mac never sends a number that fails the rule.

The rule is an optional leading `+`, then a digit, then digits, `,` (pause) and `;` (wait).
`*` and `#` are refused because they form MMI and USSD codes, which can change phone settings.
`**21*<number>#`, for example, forwards every incoming call to another number. Letters,
whitespace and separators are not allowed on the wire; the Mac strips them first.

### 6.39 `call_dial_status`

```json
{"requestId": "11111111-2222-4333-8444-555555555555", "status": "dialing"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `requestId` | UUID | Echoes the `call_dial` it answers. |
| `status` | enum | `dialing`, `disabled`, `no_permission`, `invalid_number`, `busy`. |

The phone sends exactly one status per `call_dial`.

- `dialing`: the phone handed the call to Android's telecom service.
- `disabled`: the "Calls from Mac" switch is off.
- `no_permission`: `CALL_PHONE` is not granted, or Android refused the call with a
  `SecurityException`.
- `invalid_number`: `number` fails the rule in Section 6.38.
- `busy`: a call is ringing or active. Dialing would put that call on hold.

The phone checks in that order: number, switch, permission, busy. The Mac ignores a status
whose `requestId` it is not waiting on. If no status arrives within 10 seconds, the phone app
is too old or out of reach.

### 6.40 `missed_calls_request`

```json
{"since": 1797465600000}
```

| Field | Type | Rules |
| --- | --- | --- |
| `since` | integer | Epoch ms, ≥ 0. Time of the newest missed call the Mac has already shown, or `0`. |

The Mac sends this once every time a control session comes up, on any transport.

### 6.41 `missed_call`

```json
{"id": "1234", "at": 1797465600000, "number": "+15550199", "contact": "Sam Rivera"}
```

| Field | Type | Rules |
| --- | --- | --- |
| `id` | string | 1–64 bytes. The call log row ID, stable for that call. |
| `at` | integer | Epoch ms, ≥ 0. When the call came in. |
| `number` | string, optional | 1–32 bytes. Omitted for private or unknown numbers. Not limited to the `call_dial` character set. |
| `contact` | string, optional | 1–128 bytes. The call log's cached name. Omitted when absent. |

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

Each device keeps a bounded set of the SHA-256 hashes of clipboard payloads (UTF-8 text and image
bytes) it has sent or received (capacity at least 16, retention at least 120 seconds).

- Before sending, hash the local clipboard text or PNG bytes. If the hash is in the set, do not
  send.
- On receiving `clipboard_set`, verify `sha256`. If it matches the current local clipboard or a
  hash in the set, ignore it (this is the echo loop). Otherwise apply it to the local clipboard
  without re-broadcasting, and record the hash.
- **Universal image clipboard**: Clipboard images are sent as PNG using `file_offer` with
  `"purpose": "clipboard_image"` and exactly **one** file entry.
  - Maximum size is **10 MiB** (`10 * 1024 * 1024` bytes). Larger images are skipped locally and
    rejected with `file_reject` reason `too_large` by the receiver.
  - Transport is **LAN or Relay only**; image clipboard sync is skipped silently on BLE-only links.
  - Receivers auto-accept when clipboard sync is enabled, `files.count == 1`, and `size <= 10 MiB`;
    otherwise they reply `file_reject` (`declined` or `too_large`).
  - Received and cached clipboard images are stored in an app-private `clipboard-cache/` directory
    (never in Downloads, with no Downloads notification, and excluded from regular file transfer
    history).
  - Echo suppression uses the SHA-256 of the raw PNG bytes so applying a remote image never
    re-broadcasts it back to the peer.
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

`call_state` drives the call HUD on macOS: Answer, Silence and Reject while the phone rings, and
Hang up while a call is active, including calls answered or dialled on the phone. `call_action` is
sent when the user taps one of those buttons. Android applies `answer` with
`TelecomManager.acceptRingingCall()` and `hang_up`/`reject` with `TelecomManager.endCall()`, both
of which need the `ANSWER_PHONE_CALLS` permission.

**Placing calls.** The Mac sends `call_dial` with a fresh `requestId` for each attempt and the
phone sends exactly one `call_dial_status` in reply. The phone checks, in order, whether the
number passes the rule in Section 6.38, whether the Calls from Mac switch is on, whether the
`CALL_PHONE` permission is granted, and whether a call is already ringing or active; the statuses
are `dialing`, `disabled`, `no_permission`, `invalid_number` and `busy` as defined in
Section 6.39. The Mac ignores a status whose `requestId` it is not waiting on. If no status arrives
within 10 seconds, the phone app is too old or out of reach.

**Missed calls.** The phone sends `missed_call` only after it has received
`missed_calls_request` on the current control session, so a Mac built before these packet types
never receives an unknown type over the relay or BLE. On `missed_calls_request` the phone sends
every call log row with `TYPE = MISSED_TYPE` and `DATE > max(since, now − 24 h)`, at most the
10 newest, oldest first; for the rest of that session it sends each new missed call as it is
logged. Only `MISSED_TYPE` counts — rejected, blocked, voicemail and answered-elsewhere calls do
not. The Mac remembers the IDs it has shown, so a repeat is never shown twice, and the phone
keeps no missed-call state between sessions. While missed-call updates are requested, the phone
hides the dialer's own missed-call notification (category `missed_call`, posted by the default
dialer, the system dialer or Telecom) so the call is not shown twice. Other apps' `missed_call`
notifications, such as those of VoIP apps whose calls are not in the call log, are still
mirrored. Dialers that do not set that category, such as those on Android 8–10, may still show
both.

v1 does not carry call audio. Answering from the Mac connects the call on the phone, and the user
talks through the phone or whatever headset is connected to it. Mac audio is not possible for a
regular app on either side: Android only lets privileged system apps capture or inject call audio,
and macOS 27.4 rejects Bluetooth hands-free (SCO) audio links from third-party apps in both
directions, even though the hands-free control link itself connects (Section 13).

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
- Fetch approval: 60 seconds (Section 6.23).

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
| A paired Mac places calls | Off until the user turns on Calls from Mac on the phone; numbers limited to digits, `+` and pauses, so `*`/`#` codes such as call forwarding cannot be sent; the phone shows its normal in-call screen. |

AirBridge performs no cloud communication. Nothing leaves the local network except traffic the
user explicitly initiates.

## 13. Out of scope for v1

- Call audio on the Mac, over the network or Bluetooth HFP. Neither platform allows it for
  regular apps (Section 8.4).
- Rich notification actions beyond quick reply.
- Clipboard formats other than UTF-8 text and PNG images (Section 8.1).
- Multi-device group sessions (one trusted peer per connection).

## 14. Golden vectors

Normative test data lives in:

- `protocol/schemas/envelope.schema.json` – JSON Schema (draft 2020-12) for the envelope and all
  38 payloads.
- `protocol/schemas/vectors/pairing_qr.json` – valid and invalid pairing URIs.
- `protocol/schemas/vectors/control_packets.json` – one canonical envelope per packet type.
- `protocol/schemas/vectors/phone_numbers.json` – phone number rule and macOS normalization cases (Section 6.38).
- `protocol/schemas/vectors/otp_cases.json` – OTP extraction cases.
- `protocol/schemas/vectors/e2ee_hkdf.json` – room ID, HKDF key schedule and AEAD record vectors
  (Section 15). Generated by `protocol/tools/generate_e2ee_vectors.py`.

Implementations MUST pass these vectors on both platforms. Vectors are never edited to make an
implementation pass; fix the implementation or, with justification, the specification.

## 15. E2EE session for relay and BLE

The E2EE session layer runs above the blind relay (Section 16.1) and above BLE GATT
(Section 16.2). It gives two already-paired devices an end-to-end encrypted channel that the
relay or the BLE link cannot read or modify. It reuses the long-term identity certificate and
the TrustStore from Section 5; it does not replace pairing.

### 15.1 Room derivation and roles

Both devices know the full SHA-256 certificate fingerprint of the peer from the TrustStore
(`certificateSha256`, Section 5.3). The **blinded room ID** is:

```
roomId = SHA256_hex("airbridge-room-v1:" + min(fpA, fpB) + ":" + max(fpA, fpB))
```

- `fpA` and `fpB` are the full **64**-character lowercase hex SHA-256 fingerprints of the
  DER-encoded identity certificates (the same value stored as `certificateSha256`).
- `min` and `max` compare the lowercase hex strings bytewise (ASCII order).
- `SHA256_hex` is the lowercase hex encoding of the SHA-256 digest of the UTF-8 concatenation.
- The result is exactly 64 lowercase hex characters. The relay learns only this opaque value.

Roles are deterministic and independent of who connects first. Compare the **canonical
lowercase** device ID UUID strings (36 characters, Section 1):

| Condition | Role |
| --- | --- |
| `localDeviceId < peerDeviceId` | `initiator` |
| `localDeviceId > peerDeviceId` | `responder` |

The comparison is lexicographic over the lowercase UUID strings, not over the raw 16-byte UUIDs.
Two different devices never compare equal, so the roles never conflict.

### 15.2 Handshake

Handshake messages are UTF-8 JSON objects carried as plaintext inside relay `DATA` frames
(0x02, Section 16.1) or BLE chunks (Section 16.3). Each object has exactly these six keys:

| Field | Type | Rules |
| --- | --- | --- |
| `t` | string | `hello` (initiator) or `hello_ack` (responder). |
| `deviceId` | string | Canonical lowercase UUID of the sender. |
| `ephemeralPub` | string | Base64 (RFC 4648 standard alphabet, with padding) of the 65-byte uncompressed P-256 public key `0x04 \|\| X \|\| Y`. |
| `nonce` | string | Base64 of exactly 32 random bytes, fresh for every handshake. |
| `certDer` | string | Base64 of the sender's DER-encoded X.509 identity certificate. |
| `sig` | string | Base64 of the DER-encoded ECDSA P-256 SHA-256 signature. |

The ephemeral key MUST be a fresh ECDH P-256 key pair, distinct from the long-term identity
key, and MUST NOT be reused across handshakes.

**Initiator `hello`.** Signed bytes:

```
UTF8("airbridge-e2ee-v1|init|") || UTF8(deviceId) || raw(ephemeralPub) || raw(nonce)
```

**Responder `hello_ack`.** Signed bytes:

```
UTF8("airbridge-e2ee-v1|resp|") || UTF8(respDeviceId) || raw(respEphemeralPub)
    || raw(initEphemeralPub) || raw(nonceI) || raw(nonceR)
```

`nonceI` and `initEphemeralPub` are taken verbatim from the initiator's `hello`; `nonceR` and
`respEphemeralPub` are the responder's own values.

**Verification.** For every received handshake message the receiver MUST:

1. Require all six fields, correct types, a canonical lowercase `deviceId`, a 65-byte
   `ephemeralPub` starting with `0x04`, a 32-byte `nonce` and a non-empty `certDer`/`sig`.
2. Compute `SHA256(certDer)` as lowercase hex and require it to equal the pinned
   `certificateSha256` for that `deviceId` in the TrustStore. An unknown device, or a
   certificate that does not match the pinned fingerprint, MUST be rejected.
3. Verify `sig` against the public key in `certDer` over the signed bytes above. A signature
   failure MUST be rejected.
4. Construct the peer ephemeral public key from `ephemeralPub` and reject invalid points.

The initiator MUST NOT send any encrypted record before it has verified `hello_ack`. Any
failure aborts the session and the connection (relay or BLE) SHOULD be closed.

### 15.3 Key schedule

Keys are derived with HKDF-SHA256 (RFC 5869):

| Input | Value |
| --- | --- |
| `ikm` | The 32-byte ECDH P-256 shared secret (x-coordinate of the shared point). |
| `salt` | `raw(nonceI) \|\| raw(nonceR)` (64 bytes). |
| `info` | `UTF8("airbridge-e2ee-v1\|") \|\| UTF8(min(initId, respId)) \|\| UTF8("\|") \|\| UTF8(max(initId, respId))` |
| `L` | 64 bytes |

`min`/`max` compare the canonical lowercase UUID strings, exactly as in Section 15.1.
The 64-byte output `okm` is split:

| Slice | Key | Used by |
| --- | --- | --- |
| `okm[0..<32]` | `keyInitToResp` | Sent by the initiator, received by the responder. |
| `okm[32..<64]` | `keyRespToInit` | Sent by the responder, received by the initiator. |

The two directions use different keys. A new handshake derives new keys; old keys MUST be
discarded.

### 15.4 Encrypted records

Every encrypted payload is one record:

```
[0x01][counter: 8-byte BE UInt64][ciphertext][16-byte GCM tag]
```

- Cipher: AES-256-GCM with the direction key from Section 15.3.
- Nonce (12 bytes): `[0x00, 0x00, 0x00, 0x00] || counter_be_8bytes`.
- AAD: `counter_be_8bytes`.
- The leading byte is the record version and MUST be `0x01`.
- Counters start at **1**, increase by exactly 1 for every record sent, and MUST never repeat
  under the same key. A sender MUST terminate the session rather than wrap past
  `UInt64.max`.
- A receiver MUST reject `counter == 0` and any `counter <= lastReceivedCounter` **before**
  attempting decryption. Replays and reordered records are therefore rejected.
- `lastReceivedCounter` is updated only after the GCM tag verifies. A forged record with a
  large counter must not desynchronize the receiver.
- A record shorter than `1 + 8 + 16` bytes, or with any other leading byte, is malformed and
  MUST be rejected.

## 16. Blind relay WebSocket and BLE GATT framing

### 16.1 Blind relay WebSocket

The relay is a dumb, blind forwarder; it never possesses either device's keys. Clients connect
to the WebSocket path:

```
/v1/relay?room=<64-hex-roomId>&role=<initiator|responder>
```

The relay joins the two connections with the same `room` and opposite roles. Binary messages
carry exactly one frame:

| Leading byte | Name | Payload | Meaning |
| --- | --- | --- | --- |
| `0x01` | `PEER_READY` | none (frame is exactly 1 byte) | The peer is connected; handshake may start. |
| `0x02` | `DATA` | 1 to 1 100 000 bytes | Opaque payload (handshake JSON or an encrypted record). |
| `0x03` | `PEER_LEFT` | none (frame is exactly 1 byte) | The peer disconnected; close the session. |

Rules:

- The relay MUST forward `DATA` payloads unchanged and in order to the peer in the same room.
  It MUST NOT parse, buffer beyond forwarding, or store them.
- Frames with an unknown leading byte, an empty `DATA` payload, or a `DATA` payload larger
  than 1 100 000 bytes MUST be rejected and the connection closed.
- `PEER_READY` and `PEER_LEFT` with extra bytes are malformed and MUST be rejected.
- The E2EE handshake (Section 15.2) and encrypted records (Section 15.4) are both `DATA`
  payloads. Text WebSocket messages are not used.

Encrypted records carry one of two plaintext forms, distinguished by their first byte:

| First byte | Plaintext |
| --- | --- |
| `0x7B` (`{`) | UTF-8 JSON `ControlEnvelope` (Section 4). |
| `0x46` (`F`) | Binary relay file chunk (below). |
| `0x4C` (`L`) | LAN endpoint hint (below). |

A relay file chunk is:

```
[0x46][transferId: 16][fileId: 16][offset: 8-byte BE UInt64][flags: 1][chunk bytes: 0..983040]
```

- `transferId` and `fileId` are the 16-byte UUIDs from the `file_offer` (Section 6.13).
- `offset` is the byte offset of this chunk within the file.
- Flags bit 0 (`0x01`) marks the last chunk; every other bit is zero.
- `chunk bytes` is at most 983 040 bytes (960 KiB; `983 040 + 68 = 983 108 B`, safely under
  `MAX_MESSAGE_BYTES = 1 100 000`). Receivers accept up to 960 KiB (983 040 bytes), while
  senders default to 768 KiB (786 432 bytes) for backward compatibility with older peers. A
  zero-byte file is one chunk with `offset = 0`, the last-chunk flag and no chunk bytes.
- Chunks are sent in order. A receiver streams them into a deterministic temporary file
  (`.airbridge-part-<transferId>-<fileId>.part`), rejects a non-contiguous offset or a total
  larger than the offered `size`, and verifies the exact size and `sha256` once the last chunk
  arrives before moving the file into place. On a transient disconnect the receiver preserves the
  `.part` file so a subsequent retry can resume from `resumeOffset`; `file_cancel` and hash
  mismatch MUST always delete the `.part` file.

A LAN endpoint hint is:

```
[0x4C][UTF-8 JSON {"hosts":["192.168.1.7"],"port":47821}]
```

- `hosts` is a JSON array of at most 8 dotted-quad IPv4 strings. Every entry MUST be a
  private RFC 1918 address (10.0.0.0/8, 172.16.0.0/12 or 192.168.0.0/16). Loopback,
  link-local, public addresses and IPv6 MUST be rejected. The array MAY be empty when
  the sender currently has no private LAN address.
- `port` is a JSON integer in 1...65535: the sender's LAN listener port. The default port
  is 47821.
- The hint is advisory and is only sent inside an E2EE record (Section 15.4), so it is
  authenticated by the session. A receiver MUST validate every address and port again and
  MUST NOT treat the hint as proof that the endpoint is reachable; it probes the candidate
  with its own authenticated TLS connection.
- The same `0x4C` plaintext is carried over BLE GATT (Sections 16.2 and 16.3) so a
  BLE-connected peer can upgrade to LAN as well.

### 16.2 BLE GATT

When no network path exists, the same E2EE payloads are carried over BLE GATT. The Mac acts as
the GATT server (peripheral) and the Android device as the GATT client (central).

| Item | UUID | Properties |
| --- | --- | --- |
| Service | `7A4B0001-3E2D-4C8A-9F1B-A0B1C2D3E4F5` | Primary service |
| TX (Mac → Android) | `7A4B0002-3E2D-4C8A-9F1B-A0B1C2D3E4F5` | `notify` |
| RX (Android → Mac) | `7A4B0003-3E2D-4C8A-9F1B-A0B1C2D3E4F5` | `write`, `writeWithoutResponse` |

UUIDs are shown uppercase for readability; comparisons are case-insensitive per the Bluetooth
specification. The Android client subscribes to TX notifications (CCCD) before sending on RX.
The negotiated ATT MTU bounds each chunk: `chunkBytes <= MTU - 3 - 6` (ATT overhead plus the
chunk header below). Both directions use the same framing.

### 16.3 BLE chunk framing

Each GATT write/notification carries one chunk:

```
[msgId: UInt16 BE][chunkIndex: UInt16 BE][totalChunks: UInt16 BE][chunkBytes...]
```

The header is exactly **6 bytes**.

- `msgId` identifies one logical message within one direction of one connection. A sender
  MUST NOT reuse an ID while that message is incomplete.
- `chunkIndex` is 0-based and MUST be `< totalChunks`. `totalChunks` MUST be `>= 1`.
- Every chunk of one message MUST carry the same `msgId` and `totalChunks`.
- The reassembled message is the concatenation of `chunkBytes` in ascending `chunkIndex`
  order. A zero-length message is one chunk with `totalChunks = 1` and no `chunkBytes`.
- The reassembled size MUST NOT exceed **65 536** bytes. Exceeding it is an error and the
  whole assembly is discarded.
- Duplicate `chunkIndex` values are an error. Missing indices keep the message incomplete.
- An incomplete message expires **10 seconds** after its last received chunk. All of its
  chunks are discarded; late chunks can only start a new assembly.
- After a message completes or expires, its `msgId` may be reused.

A receiver assembles at most one message per `msgId`. Implementations SHOULD bound the number
of concurrent assemblies to avoid memory exhaustion from a malicious peer.
