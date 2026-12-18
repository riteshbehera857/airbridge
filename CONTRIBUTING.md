# Contributing to AirBridge

Thanks for helping build AirBridge. This guide covers the ground rules, the development loop and
what a good pull request looks like.

## Ground rules

- Be respectful. Disagree about code, not about people.
- AirBridge is Apache-2.0. By submitting a contribution you agree to license it under the same
  terms.
- **FOSS-only dependencies.** Every dependency must be free and open-source software.
  - Android: no Google Play Services, Firebase, Crashlytics, proprietary analytics or closed
    SDKs. Use Android platform APIs or FLOSS libraries so the app stays F-Droid compatible and
    works on de-Googled devices.
  - macOS: Apple system frameworks plus FLOSS Swift packages only. No binary-only blobs.
  - If you think a new dependency is justified, explain in the pull request why it is FLOSS,
    what it replaces, and its license.
- No telemetry, tracking, ads or network calls to third-party services. AirBridge is zero-cloud
  by design.

## The wire protocol is a contract

`PROTOCOL.md`, the JSON Schema in `protocol/schemas/`, and the golden vectors in
`protocol/schemas/vectors/` are normative. Both the Swift and Kotlin implementations are tested
against the same vectors.

If you change anything on the wire, update all of the following **in the same pull request**:

1. `PROTOCOL.md`
2. `protocol/schemas/envelope.schema.json` (and any relevant vectors)
3. The Swift and Kotlin implementations
4. Tests on both platforms

Golden vector files are append-only in spirit: do not rewrite an existing vector to make new code
pass. If a vector is wrong, open an issue explaining why before changing it.

## Development setup

### macOS

Requires macOS 14+ and Xcode 15+ (Swift 5.9+).

```sh
cd macos
swift build
swift test
```

### Android

Requires JDK 17 and Android SDK 34.

```sh
cd android
./gradlew :protocol-core:test :app:assembleDebug
```

Run the full Android test suite before opening a pull request:

```sh
cd android
./gradlew test
```

### Protocol JSON

Every JSON file under `protocol/` must be valid JSON. A quick check:

```sh
find protocol -name '*.json' -print0 | xargs -0 -n1 python3 -m json.tool > /dev/null
```

## Pull request guidelines

- Keep pull requests focused. One feature, fix or refactor per PR.
- Write a clear description: what changed, why, and how you tested it.
- Add or update tests for behavior changes.
- Match the style of the surrounding code and keep public API changes documented.
- CI must be green (`macos-swift` and `android-gradle` jobs).
- Small commits with imperative messages are preferred, e.g.
  `protocol: reject zero-length control frames`.
- Do not commit generated build output, APKs, keystores, `local.properties` or secrets.

## Reporting bugs

Include the platform and OS version, steps to reproduce, expected versus actual behavior, and any
relevant logs. Please redact device names, IP addresses, tokens and clipboard contents.

## Security issues

Do not open a public issue for a security problem. Report it privately to the maintainers, and
allow time for a fix before disclosure.
