# AirBridge relay on Cloudflare Workers

A zero-knowledge blind relay for AirBridge, built on Cloudflare Workers and one
SQLite-backed Durable Object per room. It pairs an `initiator` and a `responder`
that share a blinded room ID and forwards opaque binary frames between them
(PROTOCOL.md §16.1). It never sees keys or plaintext, never stores payloads, and
never logs room IDs.

The SQLite Durable Object class (`new_sqlite_classes` in `wrangler.toml`) keeps
this on the **Workers Free plan**.

## Deploy on the free tier

Requires Node.js 22+ and a Cloudflare account.

```sh
cd relay-cloudflare
npm install
npx wrangler login
npx wrangler deploy
```

Wrangler prints the deployed origin, for example:

```
https://airbridge-relay.<subdomain>.workers.dev
```

Check it:

```sh
curl https://airbridge-relay.<subdomain>.workers.dev/healthz
# {"status":"ok","runtime":"cloudflare-workers"}
```

## Connect the apps

On both the Mac and the Android device, open AirBridge Settings and paste the
base relay URL into **Relay Server URL**:

```
wss://airbridge-relay.<subdomain>.workers.dev
```

Use `wss://` (not `https://`), with no path or query string: the apps append
`/v1/relay?room=<64-hex>&role=<initiator|responder>` themselves. Both devices
must use the same URL.

## Local development

```sh
npm run dev
# relay at ws://localhost:8787, health at http://localhost:8787/healthz
```

## Checks

```sh
npm run typecheck
npm test
npx wrangler deploy --dry-run
```

Frame constants: `0x01` peer ready, `0x02` data, `0x03` peer left. Close codes:
`1000` replaced, `1002` malformed frame, `1003` text frame, `1009` frame too
large.
