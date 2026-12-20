# Contributing to AirBridge

Thanks for helping build AirBridge. This guide covers the ground rules, the development loop and
what a good pull request looks like.

## Ground rules

- Be respectful. Disagree about code, not about people. Everyone taking part follows the
  [code of conduct](CODE_OF_CONDUCT.md).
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
pass. If a vector is wrong, open an issue explaining why before changing it. Both test suites
assert how many vectors there are, so adding one means updating that count on both platforms.

## Development setup

### macOS

Requires macOS 14+ and Swift 6.0+, from Xcode 16+ or the Command Line Tools alone.

```sh
cd macos
swift build
swift test
```

**The Mac app must build with the Command Line Tools alone.** They don't include SwiftUI's macro
plugin, so the attribute syntax for property wrappers (`@State`, `@StateObject`, `@ObservedObject`,
`@EnvironmentObject`, `@Environment`, `@Bindable`) fails to compile there, even though it builds
in Xcode. Write the wrapper out instead, as the existing views do:

```swift
private var _controller = EnvironmentObject<AppController>()
private var controller: AppController { _controller.wrappedValue }

private var _qrImage = State<CGImage?>(initialValue: nil)
private var qrImage: CGImage? { _qrImage.wrappedValue }
```

CI fails if the attribute syntax appears anywhere under `macos/Sources`. To check a Command Line
Tools build on a Mac that also has Xcode:

```sh
cd macos
DEVELOPER_DIR=/Library/Developer/CommandLineTools swift build
```

### Android

Requires JDK 17 and Android SDK 35.

```sh
cd android
./gradlew :protocol-core:test :app:assembleDebug :app:lintDebug
```

Run the full Android test suite before opening a pull request:

```sh
cd android
./gradlew test
```

### Relays

The Go relay needs Go 1.21+, and the Cloudflare Workers relay needs Node.js 22.

```sh
cd relay
go vet ./... && go test -race ./... && go build ./...
```

```sh
cd relay-cloudflare
npm ci && npm run typecheck && npm test && npx wrangler deploy --dry-run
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
- CI must be green. It builds and tests the macOS app, the Android app, both relays, and checks
  the protocol JSON.
- Small commits with imperative messages are preferred, e.g.
  `protocol: reject zero-length control frames`.
- Do not commit generated build output, APKs, keystores, `local.properties` or secrets.

## Reporting bugs

Include the platform and OS version, steps to reproduce, expected versus actual behavior, and any
relevant logs. Please redact device names, IP addresses, tokens and clipboard contents.

## Security issues

Do not open a public issue for a security problem. Follow [SECURITY.md](SECURITY.md) to report it
privately, and allow time for a fix before disclosure.
