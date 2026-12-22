# Click-to-call and Missed Calls Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
>
> In this repository the orchestrator delegates each task to a headless worker (OpenCode). Each
> task below is a complete brief on its own. Workers never run git; the orchestrator reviews the
> diff and commits.

**Goal:** The Mac can start calls on the paired Android phone (from `tel:` links, Services, a
menu bar field and missed-call notifications). The phone reports real missed calls to the Mac.

**Architecture:** There are four new control packets (26–29), added on both platforms together
with schema, spec and golden vectors. Pure logic lives in the shared cores (`protocol-core`,
`AirBridgeCore`) with unit tests. The apps wire that logic to Android telecom and the call log,
and to macOS URL handling, Services, the call banner and notifications.

**Tech Stack:** Kotlin, kotlinx.serialization, JUnit 5, Jetpack Compose (Android); Swift 6,
SwiftUI/AppKit, swift-testing (macOS); JSON Schema draft 2020-12.

**Spec:** `docs/superpowers/specs/2026-12-21-click-to-call-design.md`. Read it before starting
any task.

## Global Constraints

- Work only inside the worktree `/Volumes/External/Developer/airbridge/.claude/worktrees/click-to-call`. Do not run any git command.
- macOS build and test: `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift build && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift test`.
- Android verify: `cd android && ./gradlew :protocol-core:test :app:assembleDebug :app:lintDebug`.
- Never write SwiftUI property-wrapper attribute syntax (`@State`, `@Environment`, `@EnvironmentObject`, `@ObservedObject`, `@StateObject`, `@Bindable`) anywhere under `macos/Sources`. The build uses Command Line Tools, which lack the SwiftUI macro plugin, and CI greps for these. Follow the expanded patterns already in the files.
- CI builds the Mac code with Swift 6.3, older than the local 6.4. Give every new struct with `private` or `private(set)` stored properties an explicit `init`.
- No new third-party dependencies (FOSS-only project).
- Never log phone numbers, contact names, notification text or clipboard contents.
- Packet numbers are 26 `call_dial`, 27 `call_dial_status`, 28 `missed_calls_request`, 29 `missed_call`. Numbers 24–25 are reserved for the unmerged Media Remote packets.
- Phone number wire rule (spec §3.1): `^\+?[0-9][0-9,;]*$`, at most 32 bytes, ASCII digits only.
- User-facing strings must match the spec exactly where the spec gives them.

---

## File Structure

| File | Task | Responsibility |
| --- | --- | --- |
| `PROTOCOL.md`, `README.md` | 1 | Spec text for the four packets, §8.4, §12.3, §14; README features line. |
| `protocol/schemas/envelope.schema.json` | 1 | Four closed payload definitions plus envelope `type` enum and `oneOf` entries. |
| `protocol/schemas/vectors/control_packets.json` | 1 | Four new canonical envelopes. |
| `protocol/schemas/vectors/phone_numbers.json` (new) | 1 | `dialable` and `normalize` cases. |
| `android/protocol-core/.../ProtocolModels.kt` | 1 | Kotlin payloads, enum, packet types, serializers. |
| `android/protocol-core/.../PhoneNumberRules.kt` (new) | 1 | `PhoneNumberRules.isDialable`. |
| `android/protocol-core/src/test/.../GoldenVectorTest.kt` | 1 | Vector count 27, phone vectors, payload validation tests. |
| `macos/Sources/AirBridgeCore/ProtocolModels.swift` | 1 | Swift payloads, enum, packet types, union cases. |
| `macos/Sources/AirBridgeCore/PhoneNumberRules.swift` (new) | 1 | `PhoneNumberRules.isDialable`. |
| `macos/Tests/AirBridgeCoreTests/GoldenVectorTests.swift` | 1 | Vector count 27, phone vectors, payload validation tests. |
| `macos/Sources/AirBridgeApp/AppController.swift`, `android/app/.../AirBridgeService.kt` | 1 (stub), 4/5 (real) | Task 1 adds no-op branches so exhaustive switches still compile. |
| `macos/Sources/AirBridgeCore/CallDialing.swift` (new) | 2 | `PhoneNumberNormalizer`, `CallDialCoordinator`, `MissedCallTracker`. |
| `macos/Sources/AirBridgeCore/RelayClientTransport.swift`, `BlePeripheralTransport.swift` | 2 | Use `decodeIfKnown`. |
| `macos/Tests/AirBridgeCoreTests/CallDialingTests.swift` (new) | 2 | Tests for the three types. |
| `android/protocol-core/.../CallDialing.kt` (new) | 3 | `CallDialing.decide`, `CallLogRow`, `MissedCallSelection.select`. |
| `android/protocol-core/src/test/.../CallDialingTest.kt` (new) | 3 | Tests for both. |
| `android/app/...` (manifest, prefs, state, settings, CallMonitor, MissedCallReporter, notification listener, service) | 4 | Android wiring. |
| `macos/Packaging/Info.plist`, `macos/Sources/AirBridgeApp/*` | 5 | Mac wiring. |

**Order:**
1. Task 1.
2. Tasks 2 and 3 in parallel (disjoint files).
3. Tasks 4 and 5 in parallel (disjoint files). Task 4 needs Task 3; Task 5 needs Task 2.

---

### Task 1: Protocol contract and models on both platforms

**Files:**
- Modify: `PROTOCOL.md`, `README.md`, `protocol/schemas/envelope.schema.json`, `protocol/schemas/vectors/control_packets.json`
- Create: `protocol/schemas/vectors/phone_numbers.json`
- Modify: `android/protocol-core/src/main/kotlin/dev/airbridge/core/ProtocolModels.kt`
- Create: `android/protocol-core/src/main/kotlin/dev/airbridge/core/PhoneNumberRules.kt`
- Modify: `android/protocol-core/src/test/kotlin/dev/airbridge/core/GoldenVectorTest.kt`
- Modify: `macos/Sources/AirBridgeCore/ProtocolModels.swift`
- Create: `macos/Sources/AirBridgeCore/PhoneNumberRules.swift`
- Modify: `macos/Tests/AirBridgeCoreTests/GoldenVectorTests.swift`
- Modify (no-op branches only): `macos/Sources/AirBridgeApp/AppController.swift` (`dispatch`, around line 919), `android/app/src/main/kotlin/dev/airbridge/app/service/AirBridgeService.kt` (`dispatch` `when`, around line 1394)

**Interfaces produced:**

Kotlin, package `dev.airbridge.core`:
```kotlin
enum class CallDialStatus(val wire: String) {
    DIALING("dialing"), DISABLED("disabled"), NO_PERMISSION("no_permission"),
    INVALID_NUMBER("invalid_number"), BUSY("busy");
    companion object { fun fromWire(wire: String): CallDialStatus? }
}
data class CallDialPayload(val requestId: String, val number: String) : PacketPayload        // PacketType.CALL_DIAL
data class CallDialStatusPayload(val requestId: String, val status: CallDialStatus) : PacketPayload // PacketType.CALL_DIAL_STATUS
data class MissedCallsRequestPayload(val since: Long) : PacketPayload                         // PacketType.MISSED_CALLS_REQUEST
data class MissedCallPayload(val id: String, val at: Long, val number: String? = null, val contact: String? = null) : PacketPayload // PacketType.MISSED_CALL
object PhoneNumberRules { const val MAX_BYTES: Int = 32; fun isDialable(number: String): Boolean }
```

Swift, module `AirBridgeCore`:
```swift
public enum CallDialStatus: String, Codable, Equatable, Sendable, CaseIterable {
    case dialing, disabled, noPermission = "no_permission", invalidNumber = "invalid_number", busy
}
public struct CallDialPayload: Equatable, Sendable { public var requestId: UUID; public var number: String; public init(requestId: UUID, number: String) }
public struct CallDialStatusPayload: Equatable, Sendable { public var requestId: UUID; public var status: CallDialStatus; public init(requestId: UUID, status: CallDialStatus) }
public struct MissedCallsRequestPayload: Equatable, Sendable { public var since: Int64; public init(since: Int64) }
public struct MissedCallPayload: Equatable, Sendable { public var id: String; public var at: Int64; public var number: String?; public var contact: String?; public init(id: String, at: Int64, number: String? = nil, contact: String? = nil) }
// PacketType: .callDial = "call_dial", .callDialStatus = "call_dial_status", .missedCallsRequest = "missed_calls_request", .missedCall = "missed_call"
// PacketPayload: .callDial(CallDialPayload), .callDialStatus(CallDialStatusPayload), .missedCallsRequest(MissedCallsRequestPayload), .missedCall(MissedCallPayload)
public enum PhoneNumberRules { public static let maxBytes = 32; public static func isDialable(_ number: String) -> Bool }
```

**Validation (both platforms, at decode and in constructors where the Kotlin pattern does it):**
- `CallDialPayload.requestId`: canonical lowercase UUID, as for `FileFetchStatusPayload.resultId`.
- `CallDialPayload.number`: 1–32 UTF-8 bytes, no ASCII control characters (U+0000–U+001F, U+007F). Do **not** apply `isDialable` here; the phone answers `invalid_number` instead (spec §3.1).
- `CallDialStatusPayload.requestId`: canonical UUID. An unknown `status` string is invalid.
- `MissedCallsRequestPayload.since`: integer, 0 ≤ since ≤ 9007199254740991.
- `MissedCallPayload.id`: 1–64 bytes. `at`: same range as `since`. `number`: 1–32 bytes when present. `contact`: 1–128 bytes when present.
- All four are closed objects: an extra or missing required key is an error. Optional keys that are `nil`/`null` are **omitted** when encoding. Use a custom serializer like `OpenUrlPayloadSerializer` (Kotlin) and a manual `encode(to:)` like `OpenUrlPayload` (Swift).

**`isDialable` (both platforms, identical):** true when the UTF-8 byte length is 1…32, the first
character is `+` or an ASCII digit, and every remaining character is an ASCII digit, `,` or `;`.
If the first character is `+`, the second must be an ASCII digit. Do not use `\d` or
`Character.isDigit`, which accept non-ASCII digits. Compare against `'0'...'9'`.

- [ ] **Step 1: Add the vector files (failing tests first).**

Append these four objects to the `vectors` array in `protocol/schemas/vectors/control_packets.json`, keeping the file's existing formatting style:

```json
{"name": "call_dial", "type": "call_dial", "envelope": {"v": 1, "id": "00000000-0000-4000-8000-000000000026", "ts": 1797465600026, "type": "call_dial", "payload": {"requestId": "11111111-2222-4333-8444-555555555555", "number": "+15550199"}}, "canonical": "{\"id\":\"00000000-0000-4000-8000-000000000026\",\"payload\":{\"number\":\"+15550199\",\"requestId\":\"11111111-2222-4333-8444-555555555555\"},\"ts\":1797465600026,\"type\":\"call_dial\",\"v\":1}"},
{"name": "call_dial_status", "type": "call_dial_status", "envelope": {"v": 1, "id": "00000000-0000-4000-8000-000000000027", "ts": 1797465600027, "type": "call_dial_status", "payload": {"requestId": "11111111-2222-4333-8444-555555555555", "status": "dialing"}}, "canonical": "{\"id\":\"00000000-0000-4000-8000-000000000027\",\"payload\":{\"requestId\":\"11111111-2222-4333-8444-555555555555\",\"status\":\"dialing\"},\"ts\":1797465600027,\"type\":\"call_dial_status\",\"v\":1}"},
{"name": "missed_calls_request", "type": "missed_calls_request", "envelope": {"v": 1, "id": "00000000-0000-4000-8000-000000000028", "ts": 1797465600028, "type": "missed_calls_request", "payload": {"since": 1797465600000}}, "canonical": "{\"id\":\"00000000-0000-4000-8000-000000000028\",\"payload\":{\"since\":1797465600000},\"ts\":1797465600028,\"type\":\"missed_calls_request\",\"v\":1}"},
{"name": "missed_call", "type": "missed_call", "envelope": {"v": 1, "id": "00000000-0000-4000-8000-000000000029", "ts": 1797465600029, "type": "missed_call", "payload": {"id": "1234", "at": 1797465600000, "number": "+15550199", "contact": "Sam Rivera"}}, "canonical": "{\"id\":\"00000000-0000-4000-8000-000000000029\",\"payload\":{\"at\":1797465600000,\"contact\":\"Sam Rivera\",\"id\":\"1234\",\"number\":\"+15550199\"},\"ts\":1797465600029,\"type\":\"missed_call\",\"v\":1}"}
```

Create `protocol/schemas/vectors/phone_numbers.json`:

```json
{
  "protocolVersion": 1,
  "description": "Phone number cases for click-to-call (PROTOCOL.md section 6.26). `dialable` cases are checked against PhoneNumberRules.isDialable on both platforms. `normalize` cases are checked against the macOS PhoneNumberNormalizer only; expected null means the input cannot be dialed.",
  "dialable": [
    {"name": "e164", "number": "+15550199", "dialable": true},
    {"name": "local", "number": "5550199", "dialable": true},
    {"name": "pause_extension", "number": "5550199,,123", "dialable": true},
    {"name": "wait_extension", "number": "+15550199;123", "dialable": true},
    {"name": "international_prefix", "number": "00441234567890", "dialable": true},
    {"name": "max_32_bytes", "number": "+1234567890123456789012345678901", "dialable": true},
    {"name": "too_long_33_bytes", "number": "+12345678901234567890123456789012", "dialable": false},
    {"name": "empty", "number": "", "dialable": false},
    {"name": "plus_only", "number": "+", "dialable": false},
    {"name": "plus_not_first", "number": "1+5550199", "dialable": false},
    {"name": "leading_pause", "number": ",5550199", "dialable": false},
    {"name": "plus_then_pause", "number": "+,5550199", "dialable": false},
    {"name": "star_code", "number": "*67555", "dialable": false},
    {"name": "call_forwarding_mmi", "number": "**21*5550199#", "dialable": false},
    {"name": "hash_inside", "number": "555#0199", "dialable": false},
    {"name": "space", "number": "555 0199", "dialable": false},
    {"name": "dash", "number": "555-0199", "dialable": false},
    {"name": "letters", "number": "1800FLOWERS", "dialable": false},
    {"name": "arabic_indic_digits", "number": "\u0665\u0665\u0665", "dialable": false}
  ],
  "normalize": [
    {"name": "tel_e164_dashes", "input": "tel:+1-555-0199", "expected": "+15550199"},
    {"name": "tel_ext_param", "input": "tel:+15550199;ext=12", "expected": "+15550199,12"},
    {"name": "tel_phone_context", "input": "tel:5550199;phone-context=example.com", "expected": "5550199"},
    {"name": "tel_percent_encoded_plus", "input": "tel:%2B15550199", "expected": "+15550199"},
    {"name": "tel_uppercase_scheme", "input": "TEL:+15550199", "expected": "+15550199"},
    {"name": "tel_double_slash", "input": "tel://+15550199", "expected": "+15550199"},
    {"name": "tel_mmi_code", "input": "tel:**21*5550199%23", "expected": null},
    {"name": "formatted_local", "input": "(555) 010-0199", "expected": "5550100199"},
    {"name": "dots", "input": "555.010.0199", "expected": "5550100199"},
    {"name": "no_break_spaces", "input": "+1\u00a0555\u00a00199", "expected": "+15550199"},
    {"name": "unicode_hyphen", "input": "555\u20100199", "expected": "5550199"},
    {"name": "free_text_wait_kept", "input": "5550199;123", "expected": "5550199;123"},
    {"name": "star_code", "input": "*67 555 0199", "expected": null},
    {"name": "words", "input": "call me", "expected": null},
    {"name": "empty", "input": "", "expected": null},
    {"name": "too_long", "input": "+1 234 567 890 123 456 789 012 345 678 901 23", "expected": null}
  ]
}
```

In `GoldenVectorTest.kt`, change `assertEquals(23, file.vectors.size)` to `27`, and add:

```kotlin
@Serializable
private data class PhoneDialableCase(val name: String, val number: String, val dialable: Boolean)

@Serializable
private data class PhoneNormalizeCase(val name: String, val input: String, val expected: String? = null)

@Serializable
private data class PhoneNumberVectorFile(
    val protocolVersion: Int,
    val description: String,
    val dialable: List<PhoneDialableCase>,
    val normalize: List<PhoneNormalizeCase>
)

@Test
fun phoneNumberDialableVectors() {
    val file = load(PhoneNumberVectorFile.serializer(), "phone_numbers.json")
    assertEquals(1, file.protocolVersion)
    assertTrue(file.dialable.isNotEmpty())
    for (case in file.dialable) {
        assertEquals(case.dialable, PhoneNumberRules.isDialable(case.number), case.name)
    }
}

@Test
fun missedCallOmitsAbsentOptionalFields() {
    val payload = MissedCallPayload(id = "7", at = 1797465600000)
    val envelope = ControlEnvelope.create(payload, id = "00000000-0000-4000-8000-000000000029", ts = 1797465600029)
    val json = CanonicalJson.encode(envelope.toJsonElement()["payload"]!!)
    assertEquals("""{"at":1797465600000,"id":"7"}""", json)
    assertEquals(envelope, ControlEnvelope.decode(envelope.canonicalJsonString()))
}

@Test
fun newCallPayloadsRejectInvalidFields() {
    fun env(type: String, payload: String) =
        """{"v":1,"id":"00000000-0000-4000-8000-000000000026","ts":1797465600026,"type":"$type","payload":$payload}"""
    val uuid = "11111111-2222-4333-8444-555555555555"
    val bad = listOf(
        env("call_dial", """{"requestId":"$uuid","number":""}"""),
        env("call_dial", """{"requestId":"$uuid","number":"+123456789012345678901234567890123"}"""),
        env("call_dial", """{"requestId":"$uuid","number":"555\u00010199"}"""),
        env("call_dial", """{"requestId":"not-a-uuid","number":"+15550199"}"""),
        env("call_dial", """{"requestId":"$uuid","number":"+15550199","extra":1}"""),
        env("call_dial_status", """{"requestId":"$uuid","status":"ringing"}"""),
        env("missed_calls_request", """{"since":-1}"""),
        env("missed_calls_request", """{}"""),
        env("missed_call", """{"id":"","at":1}"""),
        env("missed_call", """{"id":"1","at":1,"contact":""}"""),
        env("missed_call", """{"id":"1","at":1,"number":null}""")
    )
    for (text in bad) {
        assertThrows<Exception>(text) { ControlEnvelope.decode(text) }
    }
    // A number that fails isDialable is still a valid payload (the phone replies invalid_number).
    ControlEnvelope.decode(env("call_dial", """{"requestId":"$uuid","number":"*67 555"}"""))
}
```

In `GoldenVectorTests.swift`, change both `23` checks to `27`, and add:

```swift
struct PhoneDialableCase: Decodable { let name: String; let number: String; let dialable: Bool }
struct PhoneNormalizeCase: Decodable { let name: String; let input: String; let expected: String? }
struct PhoneNumberVectorFile: Decodable {
    let protocolVersion: Int
    let description: String
    let dialable: [PhoneDialableCase]
    let normalize: [PhoneNormalizeCase]
}

@Test("Phone number dialable vectors")
func phoneNumberDialableVectors() throws {
    let file = try TestSupport.loadJSON(PhoneNumberVectorFile.self, named: "phone_numbers.json")
    #expect(file.protocolVersion == 1)
    #expect(!file.dialable.isEmpty)
    for testCase in file.dialable {
        #expect(PhoneNumberRules.isDialable(testCase.number) == testCase.dialable, "\(testCase.name)")
    }
}

@Test("MissedCallPayload omits absent optional fields")
func missedCallOmitsAbsentOptionalFields() throws {
    let payload = MissedCallPayload(id: "7", at: 1_797_465_600_000)
    #expect(try CanonicalJSON.string(payload) == "{\"at\":1797465600000,\"id\":\"7\"}")
}

@Test("New call payloads reject invalid fields")
func newCallPayloadsRejectInvalidFields() throws {
    let uuid = "11111111-2222-4333-8444-555555555555"
    func env(_ type: String, _ payload: String) -> Data {
        Data("{\"v\":1,\"id\":\"00000000-0000-4000-8000-000000000026\",\"ts\":1797465600026,\"type\":\"\(type)\",\"payload\":\(payload)}".utf8)
    }
    let bad: [Data] = [
        env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"\"}"),
        env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"+123456789012345678901234567890123\"}"),
        env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"555\\u00010199\"}"),
        env("call_dial", "{\"requestId\":\"not-a-uuid\",\"number\":\"+15550199\"}"),
        env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"+15550199\",\"extra\":1}"),
        env("call_dial_status", "{\"requestId\":\"\(uuid)\",\"status\":\"ringing\"}"),
        env("missed_calls_request", "{\"since\":-1}"),
        env("missed_calls_request", "{}"),
        env("missed_call", "{\"id\":\"\",\"at\":1}"),
        env("missed_call", "{\"id\":\"1\",\"at\":1,\"contact\":\"\"}"),
        env("missed_call", "{\"id\":\"1\",\"at\":1,\"number\":null}"),
    ]
    for data in bad {
        #expect(throws: (any Error).self) { _ = try ControlEnvelope.decode(from: data) }
    }
    _ = try ControlEnvelope.decode(from: env("call_dial", "{\"requestId\":\"\(uuid)\",\"number\":\"*67 555\"}"))
}
```

- [ ] **Step 2: Run the tests and confirm they fail** (compile errors for the missing types count as failing).

Run: `cd android && ./gradlew :protocol-core:test` and `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift test --filter GoldenVectorTests`.

- [ ] **Step 3: Implement the Kotlin models.**
  - Add the four `PacketType` entries after `FILE_FETCH_STATUS`, with `@SerialName`.
  - Add `CallDialStatus` next to `FileFetchStatus`.
  - Add the four payloads in a new `// MARK: - Payload: click-to-call` section, each with a custom `KSerializer` modelled on `FileFetchStatusPayloadSerializer` (strict keys) and `OpenUrlPayloadSerializer` (optional keys omitted when null).
  - Add the four branches to `serializerFor`.
  - Create `PhoneNumberRules.kt` with the object above.

- [ ] **Step 4: Implement the Swift models.**
  - Add the four `PacketType` cases after `fileFetchStatus`, plus `CallDialStatus`.
  - Add the four payload structs with `Codable` extensions modelled on `FileFetchStatusPayload` (`StrictCoding.ensureOnly`, `decodeCanonicalUUID`/`encodeCanonicalUUID`). Use `encodeIfPresent` for optional fields.
  - Add the union cases and the `type` mapping, plus the decode and encode switch branches in `ControlEnvelope`.
  - Create `PhoneNumberRules.swift` with the enum above.

- [ ] **Step 5: Keep the apps compiling.**
  - In `AppController.dispatch`, add `case .callDial, .callDialStatus, .missedCallsRequest, .missedCall: break`.
  - In `AirBridgeService.dispatch`'s `when`, add `is CallDialPayload, is CallDialStatusPayload, is MissedCallsRequestPayload, is MissedCallPayload -> Unit`.
  - Add whatever other branches the compiler reports as missing from exhaustive switches.

- [ ] **Step 6: Update the schema.**
  - Add `call_dial`, `call_dial_status`, `missed_calls_request` and `missed_call` to `$defs` as closed objects (`additionalProperties: false`, `required` lists) matching the validation rules above.
  - `call_dial.number`: `{"type":"string","minLength":1,"maxLength":32,"pattern":"^[^\\u0000-\\u001f\\u007f]+$"}`.
  - Ints: `{"type":"integer","minimum":0,"maximum":9007199254740991}`.
  - UUIDs: `{"$ref":"#/$defs/uuid"}`.
  - Add the four names to `properties.type.enum` and four entries to the `allOf[0].oneOf` list.

- [ ] **Step 7: Update PROTOCOL.md and README.md.**
  - §4: change "One of the 23 packet types" to "One of the 27 packet types".
  - §6 intro: change "All 23 packet types" to "All 27 packet types".
  - Table:
    - After row 23, add a row `| 24–25 | — | — | Reserved for `media_control` and `media_status` (Media Remote, in development). |`.
    - Then add rows 26–29: `call_dial` (macOS → Android, "Ask the phone to place a call."), `call_dial_status` (Android → macOS, "Result of a `call_dial`."), `missed_calls_request` (macOS → Android, "Ask for missed calls and turn on live missed-call updates."), `missed_call` (Android → macOS, "One missed call from the phone's call log.").
  - Add sections `### 6.26 `call_dial`` through `### 6.29 `missed_call`` after §6.23. Take each JSON example and field table from spec §3.1–§3.4, including the explanatory paragraphs and the status list.
  - §8.4 Calls: add a paragraph "Placing calls" and a paragraph "Missed calls". Take their text from spec §3.2 (check order, 10-second timeout) and §3.5 (all bullets), and include the hiding of the phone's own missed-call notification from spec §6.3.
  - §12.3 table: add the row `| A paired Mac places calls | Off until the user turns on Calls from Mac on the phone; numbers limited to digits, `+` and pauses, so `*`/`#` codes such as call forwarding cannot be sent; the phone shows its normal in-call screen. |`.
  - §14: add the bullet `` `protocol/schemas/vectors/phone_numbers.json` – phone number rule and macOS normalization cases (Section 6.26). ``. Change "all 23 payloads" to "all 27 payloads".
  - README.md Features: extend the calls bullet with: "Start calls from the Mac by clicking a phone number, from the Services menu or the menu bar, and get missed-call notifications with Call back."

- [ ] **Step 8: Run the full checks.**

Run: `cd android && ./gradlew :protocol-core:test :app:assembleDebug :app:lintDebug`, then `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift build && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift test`.

Expected: all green. protocol-core runs 82 tests (79 before + 3 new). macOS runs 102 (99 + 3).

**Done when:** both full checks pass, both suites assert 27 vectors, and `grep -c '"name"' protocol/schemas/vectors/control_packets.json` reports 27.

---

### Task 2: Mac core logic (normalizer, dial coordinator, missed-call tracker, unknown types)

**Files:**
- Create: `macos/Sources/AirBridgeCore/CallDialing.swift`
- Create: `macos/Tests/AirBridgeCoreTests/CallDialingTests.swift`
- Modify: `macos/Sources/AirBridgeCore/RelayClientTransport.swift:234`, `macos/Sources/AirBridgeCore/BlePeripheralTransport.swift:337`

**Interfaces:**
- Consumes (Task 1): `PhoneNumberRules.isDialable`, `CallDialPayload`, `CallDialStatusPayload`, `CallDialStatus`, `MissedCallsRequestPayload`, `MissedCallPayload`, `CallState`.
- Produces:

```swift
public enum PhoneNumberNormalizer {
    public static func normalize(_ input: String) -> String?
}

public struct PendingDial: Equatable, Sendable {
    public let requestId: UUID
    public let number: String
    public init(requestId: UUID, number: String)
}

public struct CallDialCoordinator: Equatable, Sendable {
    public enum Outcome: Equatable, Sendable {
        case dialing(number: String)
        case refused(CallDialStatus)   // never .dialing
        case noResponse
    }
    public private(set) var pending: PendingDial?
    public private(set) var dialedNumber: String?
    public init()
    public mutating func begin(number: String, requestId: UUID = UUID()) -> CallDialPayload
    public mutating func handle(_ status: CallDialStatusPayload) -> Outcome?
    public mutating func timeoutElapsed(requestId: UUID) -> Outcome?
    public mutating func callStateChanged(_ state: CallState)
    public mutating func clearDialedNumber()
}

public struct MissedCallTracker: Codable, Equatable, Sendable {
    public static let maxIds = 50
    public private(set) var newestShownAt: Int64
    public private(set) var shownIds: [String]
    public init(newestShownAt: Int64 = 0, shownIds: [String] = [])
    public func request() -> MissedCallsRequestPayload
    public mutating func accept(_ missed: MissedCallPayload) -> Bool
}
```

**Behavior:**
- **`normalize`:**
  1. Trim whitespace.
  2. If the input lowercased starts with `tel:`, drop those 4 characters, then any leading `//`. Percent-decode (`removingPercentEncoding`, returning `nil` if that fails). Split on `;`: keep part 0 as the number. For each later part, if it is `ext=` followed by one or more ASCII digits, append `,` plus the digits. Ignore every other parameter.
  3. Remove every scalar that is whitespace (`CharacterSet.whitespacesAndNewlines`, which covers no-break and thin spaces), `-`, U+2010…U+2015, U+2212, `.`, `(` or `)`.
  4. Return the result if `PhoneNumberRules.isDialable`, else `nil`.

  Non-`tel:` input skips step 2, so `;` stays as a wait character.
- **`begin`** replaces any pending attempt, sets `pending`, clears `dialedNumber`, and returns `CallDialPayload(requestId:number:)`.
- **`handle`:**
  - Returns `nil` when `status.requestId != pending?.requestId`.
  - For `.dialing`, sets `dialedNumber = pending.number`, clears `pending` and returns `.dialing(number:)`.
  - For any other status, clears `pending` and returns `.refused(status.status)`.
- **`timeoutElapsed`** returns `.noResponse` and clears `pending` only if `pending?.requestId == requestId`. Otherwise it returns `nil`.
- **`callStateChanged(.ended)`** clears `dialedNumber`. Other states do nothing.
- **`clearDialedNumber()`** clears it. AppController calls it after 60 s with no active call.
- **`MissedCallTracker.request()`** returns `MissedCallsRequestPayload(since: newestShownAt)`.
- **`accept`** returns `false` if `missed.id` is in `shownIds`. Otherwise it appends the id, drops the oldest ids beyond `maxIds`, sets `newestShownAt = max(newestShownAt, missed.at)` and returns `true`.
- **Transports:** in both files, replace `let envelope = try ControlEnvelope.decode(from: plaintext)` with `guard let envelope = try ControlEnvelope.decodeIfKnown(from: plaintext) else { return false }` in `RelayClientTransport.handleData`, and `... else { return }` in `BlePeripheralTransport.processMessage`. Keep every other line the same.

- [ ] **Step 1: Write the failing tests** in `CallDialingTests.swift`:

```swift
import Foundation
import Testing
@testable import AirBridgeCore

@Suite("Click-to-call")
struct CallDialingTests {
    @Test("Normalizer matches the shared vectors")
    func normalizeVectors() throws {
        let file = try TestSupport.loadJSON(PhoneNumberVectorFile.self, named: "phone_numbers.json")
        #expect(!file.normalize.isEmpty)
        for testCase in file.normalize {
            #expect(PhoneNumberNormalizer.normalize(testCase.input) == testCase.expected, "\(testCase.name)")
        }
    }

    @Test("Dialing status records the dialed number")
    func dialing() {
        var coordinator = CallDialCoordinator()
        let id = UUID()
        let payload = coordinator.begin(number: "+15550199", requestId: id)
        #expect(payload == CallDialPayload(requestId: id, number: "+15550199"))
        #expect(coordinator.handle(CallDialStatusPayload(requestId: id, status: .dialing)) == .dialing(number: "+15550199"))
        #expect(coordinator.pending == nil)
        #expect(coordinator.dialedNumber == "+15550199")
        coordinator.callStateChanged(.active)
        #expect(coordinator.dialedNumber == "+15550199")
        coordinator.callStateChanged(.ended)
        #expect(coordinator.dialedNumber == nil)
    }

    @Test("Refusals, foreign ids and timeouts")
    func refusalsAndTimeouts() {
        for status in CallDialStatus.allCases where status != .dialing {
            var coordinator = CallDialCoordinator()
            let id = UUID()
            _ = coordinator.begin(number: "5550199", requestId: id)
            #expect(coordinator.handle(CallDialStatusPayload(requestId: UUID(), status: status)) == nil)
            #expect(coordinator.handle(CallDialStatusPayload(requestId: id, status: status)) == .refused(status))
            #expect(coordinator.dialedNumber == nil)
            #expect(coordinator.timeoutElapsed(requestId: id) == nil)
        }
        var coordinator = CallDialCoordinator()
        let first = UUID(), second = UUID()
        _ = coordinator.begin(number: "5550199", requestId: first)
        _ = coordinator.begin(number: "5550100", requestId: second)
        #expect(coordinator.timeoutElapsed(requestId: first) == nil)
        #expect(coordinator.timeoutElapsed(requestId: second) == .noResponse)
        #expect(coordinator.pending == nil)
    }

    @Test("Missed-call tracker dedupes and caps ids")
    func tracker() throws {
        var tracker = MissedCallTracker()
        #expect(tracker.request() == MissedCallsRequestPayload(since: 0))
        #expect(tracker.accept(MissedCallPayload(id: "1", at: 200)))
        #expect(!tracker.accept(MissedCallPayload(id: "1", at: 200)))
        #expect(tracker.accept(MissedCallPayload(id: "2", at: 100)))
        #expect(tracker.request() == MissedCallsRequestPayload(since: 200))
        for index in 3...60 { _ = tracker.accept(MissedCallPayload(id: "\(index)", at: Int64(index))) }
        #expect(tracker.shownIds.count == MissedCallTracker.maxIds)
        #expect(!tracker.shownIds.contains("1"))
        let restored = try JSONDecoder().decode(MissedCallTracker.self, from: JSONEncoder().encode(tracker))
        #expect(restored == tracker)
    }
}
```

`PhoneNumberVectorFile` is declared in `GoldenVectorTests.swift` (Task 1) in the same test target. Reuse it; don't redeclare it.

- [ ] **Step 2: Run and confirm the tests fail.** Run: `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift test --filter CallDialingTests`.
- [ ] **Step 3: Implement `CallDialing.swift`** per the interfaces and behavior above, and make the two transport edits.
- [ ] **Step 4: Run the full macOS checks:** `swift build && swift test` (with `DEVELOPER_DIR` as above). Expected: all pass, 106 tests (102 + 4).

**Done when:** the full macOS suite passes and `grep -n 'ControlEnvelope.decode(from: plaintext)' macos/Sources` finds nothing.

---

### Task 3: Android core logic (dial decision, missed-call selection)

**Files:**
- Create: `android/protocol-core/src/main/kotlin/dev/airbridge/core/CallDialing.kt`
- Create: `android/protocol-core/src/test/kotlin/dev/airbridge/core/CallDialingTest.kt`

**Interfaces:**
- Consumes (Task 1): `PhoneNumberRules.isDialable`, `CallDialStatus`, `MissedCallPayload`.
- Produces:

```kotlin
package dev.airbridge.core

object CallDialing {
    /** Check order from PROTOCOL §6.27: number, switch, permission, busy. */
    fun decide(
        number: String,
        callsFromMacEnabled: Boolean,
        hasCallPermission: Boolean,
        callInProgress: Boolean
    ): CallDialStatus
}

data class CallLogRow(
    val id: Long,
    val number: String?,
    val cachedName: String?,
    val date: Long,
    val type: Int,
    val presentation: Int
)

object MissedCallSelection {
    const val MISSED_TYPE = 3            // android.provider.CallLog.Calls.MISSED_TYPE
    const val PRESENTATION_ALLOWED = 1   // android.provider.CallLog.Calls.PRESENTATION_ALLOWED
    const val WINDOW_MS = 24L * 60 * 60 * 1000
    const val MAX_CALLS = 10

    fun select(
        rows: List<CallLogRow>,
        since: Long,
        now: Long,
        alreadySent: Set<String> = emptySet()
    ): List<MissedCallPayload>
}
```

**Behavior:**
- **`decide`** returns, in order:
  1. `INVALID_NUMBER` if `!PhoneNumberRules.isDialable(number)`
  2. `DISABLED` if `!callsFromMacEnabled`
  3. `NO_PERMISSION` if `!hasCallPermission`
  4. `BUSY` if `callInProgress`
  5. otherwise `DIALING`
- **`select`:**
  - Keep rows with `type == MISSED_TYPE` and `date > maxOf(since, now - WINDOW_MS)` whose `id.toString()` is not in `alreadySent`.
  - Take the `MAX_CALLS` newest by `date`, then return them oldest first.
  - Each `MissedCallPayload` has:
    - `id = row.id.toString()`
    - `at = row.date`
    - `number = row.number` only when `presentation == PRESENTATION_ALLOWED` and the number is not blank, truncated to 32 UTF-8 bytes, else `null`
    - `contact = row.cachedName` when not blank, truncated to 128 UTF-8 bytes, else `null`
  - Truncation never splits a code point. Add a private helper in this file: walk code points and stop before the byte budget is exceeded.

- [ ] **Step 1: Write the failing tests** in `CallDialingTest.kt`:

```kotlin
package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CallDialingTest {
    @Test
    fun `decide checks number, switch, permission, busy in order`() {
        assertEquals(CallDialStatus.INVALID_NUMBER, CallDialing.decide("*67", false, false, true))
        assertEquals(CallDialStatus.DISABLED, CallDialing.decide("+15550199", false, false, true))
        assertEquals(CallDialStatus.NO_PERMISSION, CallDialing.decide("+15550199", true, false, true))
        assertEquals(CallDialStatus.BUSY, CallDialing.decide("+15550199", true, true, true))
        assertEquals(CallDialStatus.DIALING, CallDialing.decide("+15550199", true, true, false))
    }

    private val now = 1_797_465_600_000L
    private fun row(id: Long, minutesAgo: Long, type: Int = MissedCallSelection.MISSED_TYPE,
                    number: String? = "+15550$id", name: String? = null,
                    presentation: Int = MissedCallSelection.PRESENTATION_ALLOWED) =
        CallLogRow(id, number, name, now - minutesAgo * 60_000, type, presentation)

    @Test
    fun `select keeps missed calls inside the window, newest ten, oldest first`() {
        val rows = (1L..15L).map { row(it, minutesAgo = 100 - it) } +
            row(99, minutesAgo = 25 * 60) +                 // older than 24 h
            row(50, minutesAgo = 1, type = 2) +             // outgoing
            row(51, minutesAgo = 1, type = 5)               // rejected
        val selected = MissedCallSelection.select(rows, since = 0, now = now)
        assertEquals((6L..15L).map { it.toString() }, selected.map { it.id })
        assertEquals(selected.sortedBy { it.at }, selected)
    }

    @Test
    fun `select honours since and already sent ids`() {
        val rows = listOf(row(1, 30), row(2, 20), row(3, 10))
        val since = now - 25 * 60_000
        assertEquals(listOf("2", "3"), MissedCallSelection.select(rows, since, now).map { it.id })
        assertEquals(listOf("3"), MissedCallSelection.select(rows, since, now, setOf("2")).map { it.id })
    }

    @Test
    fun `select drops hidden numbers and blank names and truncates`() {
        val longName = "é".repeat(100)   // 200 bytes
        val rows = listOf(
            row(1, 5, presentation = 2, name = "  "),
            row(2, 4, number = " ", name = longName),
            row(3, 3, number = "+1".padEnd(40, '5'))
        )
        val selected = MissedCallSelection.select(rows, since = 0, now = now)
        assertNull(selected[0].number)
        assertNull(selected[0].contact)
        assertNull(selected[1].number)
        assertEquals(128, selected[1].contact!!.toByteArray(Charsets.UTF_8).size)
        assertEquals(32, selected[2].number!!.toByteArray(Charsets.UTF_8).size)
    }
}
```

- [ ] **Step 2: Run and confirm the tests fail.** Run: `cd android && ./gradlew :protocol-core:test --tests 'dev.airbridge.core.CallDialingTest'`.
- [ ] **Step 3: Implement `CallDialing.kt`** per the interfaces and behavior above.
- [ ] **Step 4: Run `cd android && ./gradlew :protocol-core:test`.** Expected: all pass, 86 tests (82 + 4).

**Done when:** the protocol-core tests pass.

---

### Task 4: Android app wiring

**Files:**
- Modify: `android/app/src/main/AndroidManifest.xml`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/AppPreferences.kt`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/AirBridgeState.kt`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/ui/SettingsScreen.kt`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/relay/CallMonitor.kt`
- Create: `android/app/src/main/kotlin/dev/airbridge/app/relay/MissedCallReporter.kt`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/relay/AirBridgeNotificationListener.kt`
- Modify: `android/app/src/main/kotlin/dev/airbridge/app/service/AirBridgeService.kt`

**Interfaces:**
- Consumes (Tasks 1 and 3): `CallDialPayload`, `CallDialStatusPayload`, `CallDialStatus`, `MissedCallsRequestPayload`, `MissedCallPayload`, `CallDialing.decide`, `CallLogRow`, `MissedCallSelection`.
- Produces (used only inside this task):
  - `AppPreferences.callsFromMac: StateFlow<Boolean>` and `fun setCallsFromMac(value: Boolean)`, with key `"callsFromMac"`, default `false`. Follow the `autoCopyOtp` pattern.
  - `AirBridgeState.missedCallsRequested: StateFlow<Boolean>` and `fun setMissedCallsRequested(value: Boolean)`. `setDisconnected()` must also set it to `false`.
  - `CallMonitor(context, onCallState: (CallState, String?) -> Unit, onMissedCallCandidate: () -> Unit)`.
  - `CallMonitor.placeCall(number: String, callsFromMacEnabled: Boolean): CallDialStatus`.
  - `MissedCallReporter(context: Context, scope: CoroutineScope, isRequested: () -> Boolean)`, with `suspend fun answerRequest(since: Long, send: suspend (MissedCallPayload) -> Unit)` and `fun onMissedCallCandidate(send: suspend (MissedCallPayload) -> Unit)`.

- [ ] **Step 1: Manifest.** Add `<uses-permission android:name="android.permission.CALL_PHONE" />` next to `ANSWER_PHONE_CALLS`.

- [ ] **Step 2: Preferences and state.** Add the two members above. Clear `missedCallsRequested` in `AirBridgeState.setDisconnected()`.

- [ ] **Step 3: CallMonitor (spec §6.1 and §6.4).**
  - **Listener:** use the deprecated `PhoneStateListener` with `LISTEN_CALL_STATE` on **every** API level. Delete the `TelephonyCallback` branch and the `callback` field. Delete `latestCallNumber()`; nothing may read the call log for the banner number anymore.
  - **Number:** keep the number from the `RINGING` callback in a field, and pass it again for the `ACTIVE` state of the same call when the `OFFHOOK` callback's number is blank. Clear it on `ENDED`.
  - **Missed-call candidate:** track whether the current call reached `ACTIVE`. On a transition `RINGING → ENDED` with no `ACTIVE` in between, call `onMissedCallCandidate()`.
  - **Busy check:** add `val callInProgress: Boolean get() = lastState == CallState.RINGING || lastState == CallState.ACTIVE`.
  - **`placeCall`:**
    ```kotlin
    @SuppressLint("MissingPermission")
    fun placeCall(number: String, callsFromMacEnabled: Boolean): CallDialStatus {
        val hasPermission = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val decision = CallDialing.decide(number, callsFromMacEnabled, hasPermission, callInProgress)
        if (decision != CallDialStatus.DIALING) return decision
        val telecom = appContext.getSystemService(TelecomManager::class.java) ?: return CallDialStatus.NO_PERMISSION
        return try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
            CallDialStatus.DIALING
        } catch (_: SecurityException) {
            CallDialStatus.NO_PERMISSION
        }
    }
    ```
    Never start an `ACTION_CALL` activity.

- [ ] **Step 4: MissedCallReporter (spec §6.2).** Create `relay/MissedCallReporter.kt`:
  - **Fields:** `private val sentIds = mutableSetOf<String>()` and `private var cursor = 0L`, both guarded by a `Mutex`.
  - **`answerRequest(since, send)`:**
    1. Clear `sentIds` and set `cursor = since`.
    2. Query the call log (below) with `cutoff = maxOf(since, now - MissedCallSelection.WINDOW_MS)`.
    3. Run `MissedCallSelection.select(rows, since, now, sentIds)`, `send` each result, add its id to `sentIds`, and raise `cursor` to its `at`.
  - **`onMissedCallCandidate(send)`:** launch in `scope`. After `delay(2_000)`, and again after a further `delay(4_000)`:
    1. Return if `!isRequested()`.
    2. Query with `cutoff = cursor`.
    3. Select with `since = cursor` and `alreadySent = sentIds`.
    4. Send each result and record it as above.
  - **Query:**
    - If `READ_CALL_LOG` is not granted, return an empty list.
    - Otherwise query `CallLog.Calls.CONTENT_URI` with projection `_ID, NUMBER, CACHED_NAME, DATE, TYPE, NUMBER_PRESENTATION`, selection `"${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} > ?"`, args `arrayOf(CallLog.Calls.MISSED_TYPE.toString(), cutoff.toString())`, sort `"${CallLog.Calls.DATE} DESC"`.
    - Map each row to `CallLogRow`. Wrap the query in `try/catch (Exception)`, returning an empty list on failure.
    - Never log row contents.

- [ ] **Step 5: Notification listener (spec §6.3).** At the top of both `onNotificationPosted` and `onNotificationRemoved` (after the own-package check), add:
  ```kotlin
  if (sbn.notification.category == "missed_call" && container.state.missedCallsRequested.value) return
  ```

- [ ] **Step 6: Service wiring.**
  - **Construction:** create `missedCallReporter = MissedCallReporter(this, scope) { container.state.missedCallsRequested.value }` before `callMonitor`. Construct `CallMonitor` with a third lambda `{ missedCallReporter.onMissedCallCandidate { sendPayload(it) } }`.
  - **In `dispatch`,** replace the Task 1 no-op branch with:
    ```kotlin
    is CallDialPayload -> {
        val status = callMonitor?.placeCall(payload.number, container.preferences.callsFromMac.value)
            ?: CallDialStatus.NO_PERMISSION
        respond(CallDialStatusPayload(payload.requestId, status), controlSession, continuity)
    }
    is MissedCallsRequestPayload -> {
        container.state.setMissedCallsRequested(true)
        missedCallReporter.answerRequest(payload.since) { respond(it, controlSession, continuity) }
    }
    is CallDialStatusPayload, is MissedCallPayload -> Unit
    ```
    Use the parameter names that `dispatch` actually has for the session and continuity transport (see the existing `respond(PairRejectPayload(...), controlSession, continuity)` call).

- [ ] **Step 7: Settings (spec §6.1).** In `SettingsScreen.kt`, next to the "Phone & call permissions" row:
  - **Description:** change that row's description to "Show calls on your Mac and answer, silence, reject or hang up from there."
  - **New switch row:** title "Calls from Mac", description "Your Mac can start calls on this phone. Codes with * or # are never dialed.", bound to `preferences.callsFromMac`.
  - **Turning it on:** if `CALL_PHONE` is granted, call `setCallsFromMac(true)`. Otherwise launch an `ActivityResultContracts.RequestPermission()` launcher for `Manifest.permission.CALL_PHONE`, and call `setCallsFromMac(true)` only when it is granted.
  - **Turning it off:** call `setCallsFromMac(false)`.
  - Reuse the existing switch row composable and the launcher pattern at line 117.

- [ ] **Step 8: Verify.** Run `cd android && ./gradlew :protocol-core:test :app:assembleDebug :app:lintDebug`. Expected: build OK, all tests pass, 0 lint errors.

**Done when:** the Android verify command passes and `grep -n 'latestCallNumber\|TelephonyCallback' android/app/src/main` finds nothing.

---

### Task 5: Mac app wiring

**Files:**
- Modify: `macos/Packaging/Info.plist`
- Modify: `macos/Sources/AirBridgeApp/AirBridgeApp.swift`
- Modify: `macos/Sources/AirBridgeApp/AppController.swift`
- Modify: `macos/Sources/AirBridgeApp/IncomingCallHUD.swift`
- Modify: `macos/Sources/AirBridgeApp/MacNotificationBridge.swift`
- Modify: `macos/Sources/AirBridgeApp/MenuBarPopoverView.swift`
- Modify: `macos/Sources/AirBridgeApp/SettingsView.swift`

**Interfaces:**
- Consumes (Tasks 1 and 2): `PhoneNumberNormalizer.normalize`, `CallDialCoordinator` (with `Outcome`), `MissedCallTracker`, `CallDialPayload`, `CallDialStatusPayload`, `MissedCallPayload`, `MissedCallsRequestPayload`, `PacketPayload` cases.
- Produces (inside this task):
  - `AppController.dial(rawInput: String)`
  - `@Published var dialInput: String` (the menu bar field)
  - `@Published private(set) var telHandlerName: String?`
  - `func refreshTelHandler()`
  - `func makeAirBridgeDefaultForPhoneLinks()`
  - `MacNotificationBridge.postMissedCall(_:callBackNumber:)` and `var onCallBack: (@MainActor (String) -> Void)?`
  - `CallHUDMode.calling(number: String)` and `.failed(message: String)`

- [ ] **Step 1: Info.plist.**
  - Add `CFBundleURLTypes` with one dict: `CFBundleURLName` = `dev.airbridge.tel`, `CFBundleURLSchemes` = [`tel`].
  - Add a third `NSServices` dict: `NSMenuItem.default` = `Call on Phone (AirBridge)`, `NSMessage` = `callNumberViaAirBridge`, `NSPortName` = `AirBridge`, `NSSendTypes` = [`NSStringPboardType`, `public.utf8-plain-text`], `NSRequiredContext` = empty dict.

- [ ] **Step 2: AirBridgeApp.swift.**
  - **URL routing:** in `application(_:open:)`, partition `urls` by `url.scheme?.lowercased() == "tel"`. Call `target.dial(rawInput: url.absoluteString)` for each `tel:` URL, and `target.handleIncomingFinderURLs(rest)` only if `rest` is non-empty.
  - **Services:** add to `AirBridgeServicesProvider`:
    ```swift
    @objc func callNumberViaAirBridge(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString>
    ) {
        guard let text = pboard.string(forType: .string), !text.isEmpty else {
            error.pointee = "Select a phone number to call on your phone." as NSString
            return
        }
        guard let controller else {
            error.pointee = "AirBridge is not ready yet." as NSString
            return
        }
        controller.dial(rawInput: Self.firstPhoneNumber(in: text) ?? text)
    }

    static func firstPhoneNumber(in text: String) -> String? {
        guard let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.phoneNumber.rawValue) else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        return detector.firstMatch(in: text, options: [], range: range)?.phoneNumber
    }
    ```

- [ ] **Step 3: IncomingCallHUD.swift.**
  - **New modes:** add `case calling(number: String)` and `case failed(message: String)` to `CallHUDMode`.
  - **Icons:** `phone.arrow.up.right.fill` for calling, `exclamationmark.triangle.fill` for failed. Use the existing green circle for calling and an orange one for failed.
  - **Labels:**
    - Calling: caption "Calling from your phone" over the `callerName` headline (pass the number as `callerName`), and no action buttons.
    - Failed: caption "Couldn't start the call" over the message in `.subheadline`, wrapped to at most 2 lines, and no action buttons.
  - **Close button:** show the existing top-right close overlay (`onDismiss`) for `.active`, `.calling` and `.failed`.

- [ ] **Step 4: MacNotificationBridge.swift.**
  - **Category:** add a `missedCall` category id with one `UNNotificationAction` (identifier `callBack`, title `Call back`, options `[.foreground]` is not needed, use `[]`). Register it with the other categories.
  - **`postMissedCall(_ payload: MissedCallPayload, callBackNumber: String?)`:**
    - Identifier: `"missed-call-\(payload.id)"`.
    - Title: `payload.contact ?? payload.number ?? "Unknown caller"`.
    - Body: `"Missed call · " + DateFormatter.localizedString(from: Date(timeIntervalSince1970: Double(payload.at) / 1000), dateStyle: .none, timeStyle: .short)`.
    - `sound = .default`.
    - Category: `missedCall` only when `callBackNumber != nil`, else no category.
    - `userInfo["callBackNumber"] = callBackNumber`.
  - **Response:** in `didReceive`, when `actionIdentifier == "callBack"` and `userInfo["callBackNumber"]` is a `String`, call `onCallBack?(number)` on the main actor.

- [ ] **Step 5: AppController.swift.**
  - **State:**
    - `private var callDial = CallDialCoordinator()`
    - `private var callDialTimeout: Task<Void, Never>?`
    - `private var dialedNumberExpiry: Task<Void, Never>?`
    - `private var callHUDFailureDismiss: Task<Void, Never>?`
    - `private var callHUDOutgoing: CallHUDMode?` (the calling or failed banner currently shown)
    - `@Published var dialInput = ""`
    - `@Published private(set) var telHandlerName: String?`
  - **Missed-call tracker:** `private var missedCallTracker: MissedCallTracker`, loaded in `init` from `UserDefaults.standard.data(forKey: "missedCallTracker")` via `JSONDecoder`, defaulting to `MissedCallTracker()`. Save it with `JSONEncoder` after every accepted call.
  - **Wiring:** in `init` (where `notificationBridge` callbacks are wired), set `notificationBridge.onCallBack = { [weak self] number in self?.dial(rawInput: number) }`.
  - **`func dial(rawInput: String)`** (spec §5.2):
    ```swift
    func dial(rawInput: String) {
        guard let number = PhoneNumberNormalizer.normalize(rawInput) else {
            showCallFailure("That isn't a number AirBridge can dial."); return
        }
        guard isPhoneConnected else { showCallFailure("Your phone isn't connected."); return }
        guard callState.state != .ringing, callState.state != .active else {
            showCallFailure("Your phone is already on a call."); return
        }
        let payload = callDial.begin(number: number)
        callHUDOutgoing = .calling(number: number)
        renderCallHUD()
        callDialTimeout?.cancel()
        callDialTimeout = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self else { return }
            if self.callDial.timeoutElapsed(requestId: payload.requestId) == .noResponse {
                self.showCallFailure("Your phone didn't respond. Update AirBridge on your phone and try again.")
            }
        }
        Task { try? await self.send(.callDial(payload)) }
    }
    ```
    Use whatever property already tells the UI that a phone is connected (the popover's "No phone connected" text reads it) for `isPhoneConnected`. If no such Bool exists, add a computed one based on the same state.
  - **`showCallFailure(_ message: String)`:** set `callHUDOutgoing = .failed(message:)`, `renderCallHUD()`, and restart `callHUDFailureDismiss` to clear `callHUDOutgoing` and re-render after 6 seconds.
  - **`dispatch` (replace the Task 1 no-op):**
    - `.callDialStatus(let status)`: cancel `callDialTimeout`, then `switch callDial.handle(status)`:
      - `.dialing`: keep the calling banner. Start `dialedNumberExpiry` so that after 60 s with `callState.state != .active` it calls `callDial.clearDialedNumber()`, clears `callHUDOutgoing` and re-renders.
      - `.refused(let reason)`: `showCallFailure` with the spec §5.2 message for that reason (`disabled` → "Turn on Calls from Mac in AirBridge on your phone.", `noPermission` → "Allow AirBridge to make calls on your phone.", `invalidNumber` → "That isn't a number AirBridge can dial.", `busy` → "Your phone is already on a call.").
      - `.noResponse` and `nil`: do nothing.
    - `.missedCall(let missed)`: if `missedCallTracker.accept(missed)`, persist it and call `notificationBridge.postMissedCall(missed, callBackNumber: missed.number.flatMap(PhoneNumberNormalizer.normalize))`.
    - `.callDial, .missedCallsRequest`: `break`.
  - **Asking for missed calls:**
    - In `install(_:)`, in both branches where `activeControlSession = candidate`, add `Task { try? await candidate.connection.send(ControlEnvelope(payload: .missedCallsRequest(self.missedCallTracker.request()))) }`.
    - In `handleOffLanConnected`, after `refreshActiveTransport()`, send the same request over that transport. Use the same send path `sendLanEndpointHint(via:)` uses, or `send(_:)` if it routes to the active transport.
  - **`handleCallState`:**
    - Call `callDial.callStateChanged(payload.state)` first.
    - On `.active`, cancel `dialedNumberExpiry` and clear `callHUDOutgoing`.
    - On `.ringing`, clear `callHUDOutgoing`, so an incoming call replaces the calling banner.
  - **`renderCallHUD`:**
    - If `callState.state` is `.ringing` or `.active`, behave as now. The active view's `callerName` is `callDial.dialedNumber ?? callState.displayName ?? "Unknown caller"`.
    - Otherwise, if `callHUDOutgoing` is set, show it: for `.calling`, pass the number as `callerName`; for `.failed`, pass the message.
    - Otherwise hide the banner.
    - Its `onDismiss` for calling and failed clears `callHUDOutgoing` and hides the banner.
  - **Clean-up:** clear all of these in the same place the existing code resets call HUD state when the peer changes (around line 808).
  - **`tel:` handler:**
    - `refreshTelHandler()` sets `telHandlerName` from `NSWorkspace.shared.urlForApplication(toOpen: URL(string: "tel:1")!)` (the bundle's display name, else `deletingPathExtension().lastPathComponent`).
    - `makeAirBridgeDefaultForPhoneLinks()` calls `NSWorkspace.shared.setDefaultApplication(at: Bundle.main.bundleURL, toOpenURLsWithScheme: "tel") { _ in Task { @MainActor in self.refreshTelHandler() } }`. Guard it with `Bundle.main.bundleURL.pathExtension == "app"`.
    - Call `refreshTelHandler()` once at startup.

- [ ] **Step 6: MenuBarPopoverView.swift.**
  - Below `quickActionsRow`, add a `dialRow` view, shown only when a phone is connected: an `HStack` with a `TextField("Phone number", text: Binding(get: { controller.dialInput }, set: { controller.dialInput = $0 }))`, `.textFieldStyle(.roundedBorder)` and `.onSubmit { controller.dial(rawInput: controller.dialInput) }`, plus a `Button` with label `Label("Call", systemImage: "phone.fill")`.
  - The button is disabled when `dialInput` is blank, and has `.help("Call this number from your phone")`.
  - No property-wrapper attributes (Global Constraints).

- [ ] **Step 7: SettingsView.swift.** Add `Section("Phone Calls")` after "Behavior":
  - Text: "Click a phone number anywhere on your Mac to call it from your phone. Missed calls from your phone show up as notifications."
  - `LabeledContent("Phone links open in", value: controller.telHandlerName ?? "Unknown")`
  - When running from an app bundle and `airBridgeHandlesPhoneLinks` is false (the `tel:` handler's URL is not `Bundle.main.bundleURL`): `Button("Use AirBridge for phone links") { controller.makeAirBridgeDefaultForPhoneLinks() }`.
  - When not running from an app bundle: the caption "Available when running the packaged AirBridge.app bundle." (the same text the General section uses).

- [ ] **Step 8: Verify.**
  - Run `cd macos && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift build && DEVELOPER_DIR=/Library/Developer/CommandLineTools swift test`.
  - Run `grep -rnwE '@(State|Environment|EnvironmentObject|ObservedObject|StateObject|Bindable)' macos/Sources`.
  - Run `plutil -lint macos/Packaging/Info.plist`.
  - Expected: the build passes, all tests pass, the grep prints nothing, and plutil says OK.

**Done when:** all three checks in Step 8 pass.

---

## After the tasks (orchestrator)

- Review each diff against the spec and commit per task on `claude/click-to-call`.
- **Package and install:**
  - Build `./macos/scripts/build-app.sh`.
  - `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`, which needs the phone attached.
- **Live test:** run spec §8 on the Vivo. Get the user's OK first to swap the running Mac app; each rebuild triggers a keychain prompt that only the user can answer.
- **Pull request:** once PR #2 merges, rebase onto `main`, push and open the PR.
