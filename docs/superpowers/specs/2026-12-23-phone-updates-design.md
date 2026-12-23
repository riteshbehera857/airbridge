# Phone updates delivered by the Mac (design)

Date: 2026-12-23. Status: approach approved in chat on 2026-12-23; details below are defaults chosen
while building.

## 1. Goal

Install a new AirBridge build on the phone without USB. `AirBridge.app` carries the APK it was built
with, sends it over AirBridge's encrypted transfer, and the phone installs it with Android's
`PackageInstaller`. There is no server and no third-party network call. Downloading releases from
GitHub could be added later as an opt-in; it is not part of this.

## 2. How it works

The phone always pulls. The Mac never sends the APK unasked.

```
Mac                                             Phone
 |-- update_offer (version, size, sha256) ------>|   on every new LAN or relay link
 |<------------- update_status (installed, state)|
 |<------------- update_request (transferId) ----|   user tapped Update, or started it on the Mac
 |-- file_offer (that transferId) -------------->|
 |<------------------------------- file_accept --|
 |== APK over the bulk channel or relay ========>|
 |<----------------------------- file_complete --|
 |                                               |   checks, then PackageInstaller
 |          (the app restarts and reconnects)    |
 |-- update_offer ------------------------------>|
 |<------------------- update_status (current) --|   this is how the Mac learns it worked
```

The transfer is the ordinary one (`file_offer`, `file_accept`, bulk channel or relay chunks), so
`file_offer` does not change. What makes it an update is the `transferId`: the phone generates it and
accepts it only from the Mac it sent it to, and only if the offered size and SHA-256 are the ones in
`update_offer`. Any other file, an `.apk` included, is an ordinary file and lands in Downloads.

## 3. What is sent

Three new packet types. Numbers 24–34 are reserved or taken by other work.

| # | Type | Direction | Payload |
| --- | --- | --- | --- |
| 35 | `update_offer` | macOS → Android | `versionCode`, `versionName`, `size`, `sha256`, `requested` |
| 36 | `update_request` | Android → macOS | `transferId`, `sha256` |
| 37 | `update_status` | Android → macOS | `versionCode`, `versionName`, `state`, optional `error` |

- A phone without an updater ignores `update_offer` as an unknown type.
- The phone sends 36 and 37 only on a link on which it has received `update_offer`, so an older Mac
  never sees them.
- `requested` is true when the user started the update on the Mac.
- `state` is `current`, `available`, `downloading`, `ready`, `installing` or `failed`.
- `error` is a short code (Section 7). It is a string, not a fixed list, so codes can be added.

## 4. Version rule

`versionCode` is the number of seconds between 2026-01-01 00:00 UTC and the build. It rises from one
local build to the next on any branch, stays within Android's limit until 2092, and every build made
before this change (`versionCode` 1) is older.

`versionName` is `0.1.0-YYYYMMDD.HHMM` (UTC), so the two screens show which build is which.

Two overrides, for reproducible and release builds: `-Pairbridge.versionCode=N`, or the
`SOURCE_DATE_EPOCH` environment variable, which fixes both values.

`build-app.sh` reads both from AGP's `output-metadata.json` next to the APK and writes them into the
bundle as `Contents/Resources/AirBridgePhone.json`, beside `AirBridgePhone.apk`, before signing.
With no built APK the script still works and the Mac offers no update.

## 5. Mac

- The offer goes out when a LAN session starts and when the relay connects. Never over Bluetooth.
- **Popover:** a "Phone update" row while the phone is behind, with an **Update Phone** button, then
  the progress or the failure reported by the phone.
- **Settings → Phone app:** the bundled version, the phone's version, and the same button.
- The APK appears in the transfer list like any file sent to the phone.

## 6. Phone

One card at the top of the home screen:

| State | Card says | Button |
| --- | --- | --- |
| Available | Update available, with version and size | Update |
| Downloading | Progress | Cancel |
| Needs permission | Allow AirBridge to install updates | Allow |
| Ready | Update ready to install | Install |
| Installing | AirBridge restarts when it is done | none |
| Failed | The reason (Section 7) | Try again, Dismiss |

A notification is posted when an update first becomes available, and when it needs a tap while
AirBridge is not on screen.

**Checks before Install**, all of which must pass: the file arrived as an update from the paired Mac
that was asked for it; its SHA-256 matches `update_offer`; its package name is AirBridge's; its
signing certificate equals the installed app's (an unreadable certificate fails); its version is
newer than the installed one. The staged file is checked again each time before installing.

**Installing.** With the permission already given, installing starts as soon as the download has
been checked. The first time, the user allows AirBridge to install apps, then taps Install. On
Android 12 and newer the session asks for no prompt (`USER_ACTION_NOT_REQUIRED`, with the
`UPDATE_PACKAGES_WITHOUT_USER_ACTION` permission). Android grants that to an app updating itself
only if the new build targets a recent enough API level: on Android 17 that is 35, which the app
targets now. The level rises with new Android versions, and Android also asks again for silent
updates made in quick succession. Whenever it asks, the phone shows the system prompt, or a
notification that opens it.

Google Play Protect is separate from that prompt and the app cannot control it. On a phone with Play
Protect it can offer to scan a build it has not seen, even when Android asks nothing; on the test
emulator it did so for every build. The user picks **Scan app**, which sends the APK to Google, or
**More details** then **Install without scanning**. **Don't install app** ends as
`install_cancelled`.

## 7. Failures

| Code | The phone says |
| --- | --- |
| `signature_mismatch` | Signed with a different key than the installed app, so Android will not install it. Build the APK on the computer that built the installed one. |
| `package_mismatch` | The file is not AirBridge. |
| `not_newer` | This phone already has this version or a newer one. |
| `hash_mismatch` | The update arrived damaged. |
| `invalid_apk` | The file is not a readable Android app. |
| `download_failed` | The update did not arrive. |
| `no_space` | Not enough free space. |
| `install_cancelled` | The install was cancelled. |
| `install_blocked` | Android blocked the install. |
| `incompatible` | This version does not run on this phone. |
| `install_failed` | Android could not install the update. |

The Mac shows its own wording for the same codes.

## 8. Leaving the updater out

`-Pairbridge.updater=false` builds the app without the installer code, its receiver and the
`REQUEST_INSTALL_PACKAGES` and `UPDATE_PACKAGES_WITHOUT_USER_ACTION` permissions. That build ignores
`update_offer`. The wire types stay, because they are part of the protocol.

## 9. Security

| Threat | Mitigation |
| --- | --- |
| An `.apk` sent as a normal file installs itself | Only a `transferId` the phone issued counts as an update. |
| A compromised paired Mac pushes another app | The package name and signing certificate must match, so it can only send builds signed with the app's key. |
| A downgrade to a build with a known flaw | The version must be newer, checked by the phone and by Android. |
| A file altered in transit | TLS or end-to-end encryption, and the SHA-256. |

A paired Mac that holds the signing key can replace the app. That is the point of the feature, and
it is the same trust the Mac already has when the app is installed from it over USB.

## 10. Limits

- The version already on a phone has no updater, so the first install goes by hand.
- The APK must be signed with the same key as the installed app, so it must be built on the same
  computer. The updater does not change how the app is signed.
- Android developer verification does not cover direct installs today. Google plans to extend it in
  2027. If it then applies, an unregistered build may need the phone's "advanced flow" setting, or
  registration of the signing key.

## 11. Testing

- Schema, golden vectors and payload validation on both platforms.
- Unit tests for the phone's state rules and every check, and for the Mac's offer and request rules.
- A test of the bundling script with and without an APK.
- By hand on an emulator, with a test program playing the Mac over the LAN path: first and second
  update, before and after granting the install permission, a wrong signing key, an older version, a
  file that does not match its offer, an ordinary `.apk`, a cancelled download answered late, a
  refusal at Play Protect, and the service coming back after the update. Android's own prompt, forced
  with a test build that targeted a much lower API level, was cancelled from the notification and
  accepted from the open app. The test image did not ask for a build targeting API 34.
