/**
 * AirBridge blind relay for Cloudflare Workers.
 *
 * One Durable Object instance per room pairs an initiator and a responder and
 * forwards opaque binary frames between them (PROTOCOL.md section 16.1). It
 * never parses payloads, never stores them, and never logs room IDs.
 */

import { DurableObject } from 'cloudflare:workers';

export type Role = 'initiator' | 'responder';

export interface Env {
  RELAY_ROOM: DurableObjectNamespace;
}

/** Leading bytes of the relay frames defined by PROTOCOL.md section 16.1. */
const PEER_READY = 0x01;
const DATA = 0x02;
const PEER_LEFT = 0x03;

/** Largest accepted frame: 1.1 MiB including the leading byte. */
const MAX_MESSAGE_BYTES = 1_100_000;

/** Room identifiers are exactly 64 lowercase hex characters. */
const ROOM_ID_PATTERN = /^[0-9a-f]{64}$/;

/** WebSocket.OPEN, spelled out so it works in every runtime. */
const WS_OPEN = 1;

interface RelayAttachment {
  role: Role;
  connId: string;
}

function isRole(value: string | null): value is Role {
  return value === 'initiator' || value === 'responder';
}

function otherRole(role: Role): Role {
  return role === 'initiator' ? 'responder' : 'initiator';
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);

    if (request.method === 'GET' && url.pathname === '/healthz') {
      return Response.json({ status: 'ok', runtime: 'cloudflare-workers' });
    }

    if (request.method === 'GET' && url.pathname === '/v1/relay') {
      const room = url.searchParams.get('room');
      const role = url.searchParams.get('role');
      if (room === null || !ROOM_ID_PATTERN.test(room)) {
        return new Response('invalid room', { status: 400 });
      }
      if (!isRole(role)) {
        return new Response('invalid role', { status: 400 });
      }
      if ((request.headers.get('Upgrade') ?? '').toLowerCase() !== 'websocket') {
        return new Response('upgrade required', {
          status: 426,
          headers: { Upgrade: 'websocket' },
        });
      }
      const stub = env.RELAY_ROOM.get(env.RELAY_ROOM.idFromName(room));
      return stub.fetch(request);
    }

    return new Response('not found', { status: 404 });
  },
} satisfies ExportedHandler<Env>;

/**
 * One relay room. WebSockets use the Hibernation API so an idle room does not
 * keep the Durable Object in memory; per-connection state lives in the socket's
 * serialized attachment.
 */
export class RelayRoom extends DurableObject<Env> {
  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    if (url.pathname !== '/v1/relay') {
      return new Response('not found', { status: 404 });
    }
    if ((request.headers.get('Upgrade') ?? '').toLowerCase() !== 'websocket') {
      return new Response('upgrade required', {
        status: 426,
        headers: { Upgrade: 'websocket' },
      });
    }
    const role = url.searchParams.get('role');
    if (!isRole(role)) {
      return new Response('invalid role', { status: 400 });
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    this.acceptConnection(server, role);
    return new Response(null, { status: 101, webSocket: client });
  }

  /**
   * Registers a newly upgraded socket for its role. A role is single
   * occupancy: a newer connection replaces the older one, which is closed with
   * 1000. The surviving peer is told the old connection left and then that the
   * room is ready again.
   */
  acceptConnection(server: WebSocket, role: Role): void {
    const replaced = this.liveSockets(role);
    const opposite = this.liveSockets(otherRole(role));

    for (const old of replaced) {
      try {
        old.close(1000, 'replaced');
      } catch {
        // The socket may already be gone.
      }
    }
    if (replaced.length > 0) {
      for (const peer of opposite) {
        this.send(peer, new Uint8Array([PEER_LEFT]));
      }
    }

    this.ctx.acceptWebSocket(server, [role]);
    const attachment: RelayAttachment = { role, connId: crypto.randomUUID() };
    server.serializeAttachment(attachment);

    if (opposite.length > 0) {
      for (const peer of opposite) {
        this.send(peer, new Uint8Array([PEER_READY]));
      }
      this.send(server, new Uint8Array([PEER_READY]));
    }
  }

  webSocketMessage(ws: WebSocket, message: ArrayBuffer | string): void {
    if (typeof message === 'string') {
      // PROTOCOL.md section 16.1: text messages are not used.
      this.closeWith(ws, 1003, 'binary messages only');
      return;
    }

    const frame = new Uint8Array(message);
    if (frame.byteLength === 0) {
      this.closeWith(ws, 1002, 'empty frame');
      return;
    }
    if (frame[0] !== DATA) {
      this.closeWith(ws, 1002, 'unknown frame type');
      return;
    }
    if (frame.byteLength < 2) {
      this.closeWith(ws, 1002, 'empty DATA payload');
      return;
    }
    if (frame.byteLength > MAX_MESSAGE_BYTES) {
      this.closeWith(ws, 1009, 'message too big');
      return;
    }

    const attachment = this.attachmentOf(ws);
    if (attachment === null) {
      this.closeWith(ws, 1002, 'missing role');
      return;
    }

    // Forward verbatim. With no peer connected the frame is dropped, never
    // buffered.
    for (const peer of this.liveSockets(otherRole(attachment.role))) {
      this.send(peer, frame);
    }
  }

  webSocketClose(ws: WebSocket, code: number, reason: string, wasClean: boolean): void {
    void wasClean;
    this.closeWith(ws, code, reason);
    this.notifyGone(ws);
  }

  webSocketError(ws: WebSocket, error: unknown): void {
    void error;
    this.closeWith(ws, 1011, 'socket error');
    this.notifyGone(ws);
  }

  /** Open sockets currently registered for a role. */
  private liveSockets(role: Role): WebSocket[] {
    return this.ctx.getWebSockets(role).filter((ws) => ws.readyState === WS_OPEN);
  }

  private attachmentOf(ws: WebSocket): RelayAttachment | null {
    const value = ws.deserializeAttachment() as RelayAttachment | null;
    if (value === null || (value.role !== 'initiator' && value.role !== 'responder')) {
      return null;
    }
    return value;
  }

  /** Tells the opposite peer that this socket left, unless it was replaced. */
  private notifyGone(ws: WebSocket): void {
    const attachment = this.attachmentOf(ws);
    if (attachment === null) {
      return;
    }
    const remaining = this.liveSockets(attachment.role).filter((other) => other !== ws);
    if (remaining.length > 0) {
      return;
    }
    for (const peer of this.liveSockets(otherRole(attachment.role))) {
      this.send(peer, new Uint8Array([PEER_LEFT]));
    }
  }

  private send(ws: WebSocket, frame: Uint8Array): void {
    if (ws.readyState !== WS_OPEN) {
      return;
    }
    try {
      ws.send(frame);
    } catch {
      try {
        ws.close(1011, 'send failed');
      } catch {
        // Already closed.
      }
    }
  }

  private closeWith(ws: WebSocket, code: number, reason: string): void {
    try {
      ws.close(code, reason);
    } catch {
      // The peer may already be gone, or the code may not be sendable.
    }
  }
}
