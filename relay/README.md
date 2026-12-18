# AirBridge blind relay

A zero-knowledge WebSocket relay that connects two AirBridge devices when they
cannot reach each other directly. It is a dumb forwarder: it matches two
connections that share a random room identifier and forwards opaque binary
frames between them. It never sees either device's keys, never parses payloads,
and never logs room identifiers or payloads.

Written in Go using only the standard library (Go 1.21+).

## Protocol

Clients connect to:

```
/v1/relay?room=<64 lowercase hex>&role=<initiator|responder>
```

`room` must be exactly 64 lowercase hex characters. One device joins as
`initiator`, the other as `responder`. Binary messages carry exactly one frame
(see PROTOCOL.md §16.1):

| Leading byte | Name | Payload | Meaning |
| --- | --- | --- | --- |
| `0x01` | `PEER_READY` | none | The peer is connected; start the handshake. |
| `0x02` | `DATA` | 1..1 100 000 bytes | Opaque handshake JSON or an encrypted record. |
| `0x03` | `PEER_LEFT` | none | The peer disconnected; close the session. |

If the two sides cannot reach each other directly, they exchange their E2EE
handshake and encrypted records through this relay. The relay only ever holds
ciphertext.

## Run locally

```sh
cd relay
go run .
```

The relay listens on `ws://localhost:8787`. Check it:

```sh
curl http://localhost:8787/healthz
# {"status":"ok","rooms":0}
```

### Configuration

| Flag | Environment variable | Default | Meaning |
| --- | --- | --- | --- |
| `-host` | `HOST` | `0.0.0.0` | Address to bind. |
| `-port` | `PORT` | `8787` | Port to listen on. |
| `-max-rooms` | `AIRBRIDGE_MAX_ROOMS` | `10000` | Maximum concurrent rooms. |

Flags override environment variables.

## Docker

```sh
cd relay
docker build -t airbridge-relay .
docker run --rm -p 8787:8787 airbridge-relay
```

The image is a static binary on `scratch` and runs as a non-root user.

## Deployment with TLS (`wss://`)

The relay itself speaks plain `ws://`. Clients should use `wss://`, so terminate
TLS at a reverse proxy or platform load balancer in front of it.

### Fly.io

```toml
# fly.toml
app = "airbridge-relay"
primary_region = "fra"

[build]
  dockerfile = "Dockerfile"

[http_service]
  internal_port = 8787
  force_https = true
  auto_stop_machines = "stop"
  auto_start_machines = true
  min_machines_running = 0
```

```sh
fly launch --no-deploy
fly deploy
```

Clients then use `wss://airbridge-relay.fly.dev/v1/relay?...`.

### Reverse proxy

Caddy handles WebSocket upgrades automatically:

```
relay.example.com {
    reverse_proxy 127.0.0.1:8787
}
```

nginx:

```nginx
location /v1/relay {
    proxy_pass http://127.0.0.1:8787;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 3600s;
    access_log off;  # room IDs are secrets; do not log query strings
}

location = /healthz {
    proxy_pass http://127.0.0.1:8787;
}
```

Room identifiers travel in the query string, so configure your proxy to avoid
logging full URLs for the relay path.

## Limits and behavior

- WebSocket messages are capped at 1 100 000 bytes; larger frames are rejected
  with close code `1009`.
- Connections idle for 90 seconds are closed; the relay pings every 30 seconds
  to keep NAT and proxy bindings alive.
- A role is single-occupancy: a newer connection with the same role replaces the
  older one, which is closed with `1000`.
- New rooms are refused with HTTP `503` once `-max-rooms` is reached; joining an
  existing room still works.
- `/healthz` returns `{"status":"ok","rooms":<count>}`.

## Tests

```sh
cd relay
go test -v -race ./...
```
