# Security policy

AirBridge moves files, clipboard contents, notifications and one-time codes between devices, so
security reports are taken seriously.

AirBridge is early-stage software and has not had an independent security audit. There are no
tagged releases yet: security fixes land on the `main` branch, and only the latest `main` is
supported.

## Reporting a vulnerability

**Do not open a public issue, pull request or discussion for a security problem.**

Report it privately through GitHub's vulnerability reporting form:

1. Open the repository's **Security** tab.
2. Choose **Report a vulnerability**.

Or go straight to <https://github.com/riteshbehera857/airbridge/security/advisories/new>.

Please include:

- The component: Android app, macOS app, Go relay, Cloudflare Workers relay, or the protocol itself.
- The commit you tested and the OS versions involved.
- What an attacker needs (same Wi-Fi network, Bluetooth range, a paired device, access to the
  relay, and so on) and what they gain.
- Steps or a proof of concept to reproduce it.

Leave real device names, IP addresses, pairing QR codes, tokens and clipboard contents out of the
report.

AirBridge is maintained by volunteers, so responses are best effort. Please give the maintainers
reasonable time to release a fix before you disclose the issue publicly. Reporters who want credit
will be named in the advisory.

## What is in scope

The design is described in [PROTOCOL.md](PROTOCOL.md): §5 and §12 cover pairing and the LAN
security model, §15 the end-to-end encryption used over the relay and Bluetooth LE, and §16 the
relay and Bluetooth LE framing. Reports are especially welcome for:

- **Pairing and trust:** accepting a peer without the QR fingerprint and token check, reusing
  pairing tokens, or bypassing certificate pinning.
- **Transport:** downgrading or skipping mutual TLS on the LAN, or breaking the end-to-end
  encryption used over the relay and Bluetooth LE.
- **Relays:** anything that lets the Go or Cloudflare relay read traffic, link users to rooms, or
  be abused by people who are not paired.
- **Ask Mac:** reaching files outside the folders the user allowed, following symlinks out of
  them, or fetching hidden or credential-like files.
- **File transfer:** path traversal, overwriting files outside the destination folder, or
  transfers that skip the user's approval settings.
- **Injection:** an unpaired device sending notifications, clipboard data, URLs or commands.

## What is out of scope

- Attacks that need a device that is already unlocked and in the attacker's hands.
- Behavior a paired, trusted device is allowed to perform by design, such as fetching a file from
  an allowed folder when **Ask before sending files** is off.
- Denial of service on a self-hosted relay through traffic volume alone.
- Findings from automated scanners without a demonstrated impact.
