# Phone files and photos on the Mac (design)

Date: 2026-12-22. Status: design approved in chat on 2026-12-22; this document awaits review.

This is the umbrella design for three pieces of work, each with its own plan and pull request:

- **A. Transfer engine:** resume, folders, several files at once, no wait before sending.
- **B. AirBridge window:** browse the phone's files and photos on the Mac and copy both ways.
- **C. Photo backup:** copy new photos and videos to a folder on the Mac.

B needs A, and C needs both. Building starts after pull requests #3, #6, #7 and #8 are merged,
because they change the same files.

## 1. Scope

In scope:

- A window on the Mac with a Files tab and a Photos tab: thumbnails, search and previews.
- Dragging files from the window to Finder, and files or folders from Finder to the phone.
- Making a new folder on the phone.
- Automatic photo and video backup to a normal folder on the Mac.
- Faster and resumable sending for the transfers AirBridge already has, over the LAN.

Out of scope for the first version:

- Deleting, renaming, moving or overwriting anything on the phone.
- Browsing or backup over the relay or Bluetooth. Relay browsing is the likely next step.
- Resuming relay transfers. The relay keeps its current format and limits.
- Browsing on Android 8–10, which have no all-files access. Those phones still get part A.
- SD cards and USB drives attached to the phone. Only the main shared storage is shown.
- Importing into Apple Photos, a Finder sidebar volume, and streaming video without copying it.
- Browsing the Mac's files from the phone. "Ask Mac" stays as it is.

## 2. Decisions taken with the user

| Question | Decision |
| --- | --- |
| How much can the Mac see? | All files in shared storage, through Android's all-files access. Off by default. |
| What can the Mac do? | Look and copy: browse, preview, copy both ways, make folders. Nothing on the phone is deleted, renamed or overwritten. |
| Where does backup go? | A normal folder on the Mac, in original quality. Not Apple Photos. |
| When does backup run? | Off until turned on. By itself, only when both devices are on the same Wi-Fi. |
| What if a photo is deleted on the phone? | The Mac copy stays. |
| Which photos? | Camera photos and videos by default, with switches for other albums. |

## 3. What limits transfers today

- `file_offer` carries every file's SHA-256, so the sender reads each file in full before it can
  offer it.
- The phone copies a shared file into its cache before offering it, which needs the same space
  again.
- Files go one at a time, each on a new TLS connection.
- A dropped connection deletes the partial file, and the file starts again from zero.
- Received names are cut to their last path component, so folders are lost.
- The final move into place can replace a file created after the free name was chosen.

## 4. Protocol

### 4.1 Compatibility

A v1 peer closes the connection when a known payload has an extra field. So `file_offer` and the
`0x02` header do not change. Everything here uses new packet types and a new channel byte,
`0x03`.

A device uses the new channel only with a peer that has said it supports it:

1. When a LAN control session starts, the Mac sends `files_hello`.
2. A phone that knows the packet answers with `files_status`. An older phone ignores it.
3. The phone sends no new packet type before it has received `files_hello` in this session.

Without this exchange, and always over the relay and Bluetooth, both sides use today's transfer
flow unchanged.

### 4.2 New control packets

Numbers 24 and 25 are reserved for Media Remote, and 26–29 are used by calls.

| # | Type | Direction | Payload |
| --- | --- | --- | --- |
| 30 | `files_hello` | macOS → Android | `version` |
| 31 | `files_status` | Android → macOS | `version`, `access`: `off`, `needs_permission`, `ready` or `unsupported` |
| 32 | `transfer_offer` | both | `transferId`, `itemCount`, `totalBytes`, `names` (up to 20, for display) |
| 33 | `transfer_reply` | both | `transferId`, `accepted`, `token` or null, `reason` or null |
| 34 | `transfer_done` | both | `transferId`, `ok`, `itemsReceived`, `error` or null |

- The phone sends `files_status` again whenever `access` changes.
- `transfer_offer` has no hashes and no full file list, so it is quick to build and fits in a
  control frame however many files a folder holds.
- The existing `file_cancel` also cancels these transfers.
- The rules for auto-accepting files from a trusted peer do not change.

### 4.3 Channel `0x03`

The device that opens the connection is the client and sends requests. The other is the server.
Requests on one connection run one after another. A client may open up to four connections to work
in parallel.

After the channel byte, both directions carry frames:

```
[length: UInt32 BE][kind: UInt8][body]
```

- `kind` `0x01` is a JSON object of at most 1 MiB. `kind` `0x02` is file data of at most 1 MiB.
- `length` counts `kind` and `body`.
- An unknown `kind`, a bad length or invalid JSON closes the connection.

| Request | Served by | What it does |
| --- | --- | --- |
| `list` | phone | One page of a folder: name, kind, size, modified time. At most 500 entries. |
| `albums`, `media` | phone | Photo albums, and one page of photos and videos, newest first. |
| `search` | phone | One page of files whose name contains the text. |
| `thumb` | phone | A JPEG thumbnail of at most 256 KiB. |
| `hash` | phone | The SHA-256 of one file. Used only by backup (Section 6.3). |
| `read` | phone | The bytes of one file from an offset. |
| `mkdir` | phone | One new folder. Fails with `exists` if the name is taken. |
| `put` | both | One incoming file, from an offset. |

The Mac answers every request except `put` with `not_allowed`.

There is deliberately no request that deletes, renames, moves or replaces a file. That makes
look and copy a property of the protocol, not of the Mac's user interface.

`put` needs one of two permissions: the `token` from an accepted `transfer_offer`, or, on the
phone only, a destination folder while `access` is `ready`.

### 4.4 Integrity and resume

- The sender hashes the file while sending it. The last frame of a file carries the SHA-256 of the
  whole file, and the receiver compares it before moving the file into place.
- The sender records the file's size and modified time before it starts and checks them again at
  the end. If either changed, it ends with `source_changed`. The receiver discards the partial file
  and tries once more from the start.
- A receiver keeps the partial file when a connection drops, with the source's size and modified
  time. To continue, it hashes what it has and gives the sender that `offset` and `prefixSha256`:
  in the request for `read`, and in the first reply for `put`. A new file has offset 0.
- The sender hashes the same part of its own file. If the two match, it sends from `offset` and both
  keep their running hash. If not, it says so and sends from zero.
- Partial files are kept for 24 hours, then deleted.

### 4.5 Paths and names

- Request paths are relative to the root of shared storage, use `/`, and are at most 4096 bytes.
- The phone rejects empty, `.` and `..` components, resolves the canonical path, and rejects
  anything outside shared storage with `bad_path`. `Android/data` and `Android/obb` are not listed.
- When a folder is received, each path component goes through the filename rules in PROTOCOL.md §9
  separately. At most 32 levels are accepted.
- If the name of a received file or of a dropped top-level folder is taken, a number is added
  before the extension. A dropped folder never merges into an existing one.
- Name comparison ignores case, because both file systems usually do.
- The receiver writes to a separate partial file. When that is complete and checked, it reserves the
  final name by creating an empty file exclusively, checks that it is still empty, and moves the
  partial file over it. If the reservation is no longer empty, it picks another name.
- A reservation left by a crash is removed only if AirBridge recorded it and it is still empty.
- Folder sends skip symbolic links and `.DS_Store`.

### 4.6 Errors

`not_allowed`, `needs_permission`, `bad_path`, `bad_token`, `not_found`, `exists`, `no_space`,
`source_changed`, `hash_mismatch`, `io_error`. An error ends the request, not the connection.
The receiver checks free space against `totalBytes` before accepting.

## 5. The AirBridge window (part B)

### 5.1 Mac

- The menu bar popover gets an "Open AirBridge" item. While the window is open the app has a Dock
  icon and appears in ⌘Tab. When it closes, AirBridge goes back to the menu bar only.
- **Files:** a folder list with name, size and date, a path bar, search and a New Folder button.
- **Photos:** a thumbnail grid grouped by month, with an album picker.
- Space bar opens Quick Look. The file is copied to a cache first, with progress shown. The cache
  is limited to 2 GB and emptied when the app quits.
- Dragging out uses file promises, so the copy starts when the item is dropped. Dragging in copies
  to the folder being shown.
- The list and grid use AppKit views, which handle thousands of items and file promises.
- When there is nothing to show, the window says why and what to do: phone not connected, not on
  the same Wi-Fi, access turned off, permission missing, or an app version that is too old.

### 5.2 Phone

- A new setting, "Let my Mac see files", is off by default. It explains that the Mac can then see
  files even while the phone is locked. Turning it on opens Android's all-files access page.
  Turning it off closes open `0x03` browsing connections straight away.
- While the Mac is browsing or copying, the ongoing notification says so.
- New permissions: `MANAGE_EXTERNAL_STORAGE`, and `ACCESS_MEDIA_LOCATION` so that copies keep a
  photo's location.
- Photos come from Android's media index, and folders from the file system.
- Google Play allows all-files access only for certain kinds of apps. That does not affect F-Droid
  or direct downloads.

## 6. Photo backup (part C)

### 6.1 Settings

- One switch on the Mac, off by default, and a destination folder. The default is
  `Pictures/AirBridge`, with files saved under `year/month`, for example `2026/12`.
- The month comes from the date the photo was taken, or the modified time if there is none.
- Album switches: Camera is on. Screenshots, messaging apps and others are off.

### 6.2 When it runs

- The Mac drives the backup. It checks when a LAN session starts and every 15 minutes after that.
- It runs only while the connection's own network interface is Wi-Fi on the phone and Wi-Fi or
  Ethernet on the Mac. A LAN session alone is not enough proof, since a VPN can look like one.
- It never uses the relay or Bluetooth, and never falls back to them.
- It pauses when the phone is below 20 % battery and not charging.

### 6.3 Knowing what is already backed up

The Mac keeps a record for each phone in Application Support, separate from the destination folder.
Moving old photos to another drive therefore does not copy them again.

1. A file whose path, size and modified time are in the record is skipped.
2. Otherwise, if a recorded file has the same size, the Mac asks for the new file's hash. A match
   means the file was moved or renamed on the phone, so only the record is updated.
3. Otherwise the file is copied, and recorded only after its hash was checked and it is in place.

An edited photo has new content, so it is saved as an extra file and the first copy stays. Backup
never deletes or replaces a file in the destination.

### 6.4 When the folder is missing

Turning backup on creates the folder and puts a small marker file in it. If the folder or marker is
missing later, for example because an external drive is unplugged, backup pauses and says so. It
does not create the folder again by itself.

## 7. Security

| Threat | Mitigation |
| --- | --- |
| Someone at the unlocked Mac browses the phone | Off by default, a switch on the phone, and a notification while in use. Once it is on, anyone using the unlocked Mac can see and copy the phone's files, even while the phone is locked. The switch says this. |
| A compromised Mac tries to destroy phone files | The protocol has no request to delete, rename, move or replace. It could still copy files or fill the storage. |
| Path tricks such as `..` | Canonical paths confined to shared storage, checked on the phone. |
| A malicious folder name | Every component is sanitized, with limits on depth and length. |
| Data altered or cut short | TLS, a hash of the whole file, and a matching prefix before resuming. |

Only a paired, pinned device can open `0x03`. PROTOCOL.md §12.3 gets these rows too.

## 8. Code structure

- New code goes in new files. `AppController.swift` and `AirBridgeService.kt` are already very
  large and only get the calls that connect them to it.
- Framing, requests, resume, path rules and the backup decisions go in `AirBridgeCore` and
  `:protocol-core`, so both can be tested without a phone.
- The backup record is a SQLite database.
- Android keeps the `connectedDevice` foreground service type. `dataSync` has a daily time limit on
  recent Android versions.
- macOS app code keeps to the rule against SwiftUI property-wrapper attribute syntax.

## 9. Check before relying on it

Each check comes before the plan for the part that needs it. Phone checks use a separate app ID, so
the installed AirBridge is not replaced.

| Check | For | If it fails |
| --- | --- | --- |
| Today's Wi-Fi speed, with one large file and with 500 photos | A | No fallback needed: this is the number to beat. |
| A partial file can be moved into shared storage without copying it again | A | Keep partial files in a hidden folder on the same storage. |
| The phone accepts the Mac's connections with its screen off | A, C | The phone opens the connection when the Mac asks. |
| All-files access can be turned on and survives a restart on the test phone | B | Fall back to photos plus chosen folders, after asking the user. |
| A copied photo is identical to the original, location included | B, C | Tell the user, and do not call it original quality until fixed. |
| Dragging a promised file to Finder works in a Command Line Tools build | B | Add a Copy to Mac button and leave dragging out for later. |

## 10. Testing

- Schema and golden vectors for packets 30–34 and for `0x03` frames, checked by both platforms.
- Loopback tests on both platforms: a connection cut at several points and resumed, a source that
  changes mid-send, a wrong prefix, a full disk, four connections at once, and an old peer.
- Path tests: `..`, absolute paths, very long names, names that differ only by case, and a name
  taken between choosing it and saving.
- A test that every known request leaves existing phone files unchanged.
- Backup tests with a fake phone: first run, second run copies nothing, moved file, edited file,
  missing folder, Wi-Fi lost midway.
- By hand, on a real phone: each check in Section 9, a multi-gigabyte video interrupted by turning
  Wi-Fi off, and a first backup of a real camera folder.

Part A is done when sending starts within one second whatever the file size, an interrupted file
resumes, and the speed from Section 9 has been measured again and is no worse.
