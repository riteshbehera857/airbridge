import { describe, expect, it } from 'vitest';
import worker, { RelayRoom, type Env, type Role } from '../src/index';

const PEER_READY = 0x01;
const DATA = 0x02;
const PEER_LEFT = 0x03;

const WS_OPEN = 1;
const WS_CLOSED = 3;

type Frame = string | ArrayBuffer | Uint8Array;

/** Minimal in-memory WebSocket with the Hibernation API surface the relay uses. */
class MockWebSocket {
  readyState = WS_OPEN;
  sent: Frame[] = [];
  closed: { code: number; reason: string } | null = null;
  attachment: unknown = null;

  send(frame: Frame): void {
    if (this.readyState !== WS_OPEN) {
      throw new Error('socket is not open');
    }
    this.sent.push(frame);
  }

  close(code = 1000, reason = ''): void {
    if (this.readyState === WS_CLOSED) {
      return;
    }
    this.closed = { code, reason };
    this.readyState = WS_CLOSED;
  }

  serializeAttachment(value: unknown): void {
    this.attachment = value;
  }

  deserializeAttachment(): unknown {
    return this.attachment;
  }

  markClosed(): void {
    this.readyState = WS_CLOSED;
  }

  frames(): number[][] {
    return this.sent.map(toBytes);
  }
}

/** In-memory DurableObjectState with the WebSocket hibernation bookkeeping. */
class MockState {
  private readonly sockets: MockWebSocket[] = [];
  private readonly tags = new Map<MockWebSocket, string[]>();

  acceptWebSocket(ws: MockWebSocket, tags: string[] = []): void {
    this.sockets.push(ws);
    this.tags.set(ws, tags);
  }

  getWebSockets(tag?: string): MockWebSocket[] {
    if (tag === undefined) {
      return [...this.sockets];
    }
    return this.sockets.filter((ws) => this.tags.get(ws)?.includes(tag));
  }
}

function toBytes(frame: Frame): number[] {
  if (typeof frame === 'string') {
    return [...new TextEncoder().encode(frame)];
  }
  if (frame instanceof Uint8Array) {
    return [...frame];
  }
  return [...new Uint8Array(frame)];
}

function frame(...bytes: number[]): ArrayBuffer {
  return new Uint8Array(bytes).buffer;
}

function makeRoom() {
  const state = new MockState();
  const room = new RelayRoom(state as unknown as DurableObjectState, {} as Env);
  const join = (role: Role): MockWebSocket => {
    const ws = new MockWebSocket();
    room.acceptConnection(ws as unknown as WebSocket, role);
    return ws;
  };
  return { state, room, join };
}

function request(path: string, options: { upgrade?: boolean } = {}): Request {
  const headers = new Headers();
  if (options.upgrade) {
    headers.set('Upgrade', 'websocket');
  }
  return {
    url: new URL(path, 'https://relay.test').toString(),
    method: 'GET',
    headers,
  } as unknown as Request;
}

function makeEnv() {
  const rooms: string[] = [];
  const env = {
    RELAY_ROOM: {
      idFromName(name: string) {
        rooms.push(name);
        return { toString: () => name } as unknown as DurableObjectId;
      },
      get(_id: DurableObjectId) {
        return {
          fetch: async (_request: Request) => new Response('upgraded', { status: 200 }),
        };
      },
    },
  } as unknown as Env;
  return { env, rooms };
}

describe('worker routes', () => {
  it('reports health', async () => {
    const response = await worker.fetch(request('/healthz'), makeEnv().env);
    expect(response.status).toBe(200);
    expect(response.headers.get('content-type')).toContain('application/json');
    await expect(response.json()).resolves.toEqual({
      status: 'ok',
      runtime: 'cloudflare-workers',
    });
  });

  it.each([
    ['a missing room', '/v1/relay?role=initiator'],
    ['a short room', '/v1/relay?room=abcd&role=initiator'],
    ['an uppercase room', `/v1/relay?room=${'A'.repeat(64)}&role=initiator`],
  ])('rejects %s with 400', async (_name, path) => {
    const response = await worker.fetch(request(path), makeEnv().env);
    expect(response.status).toBe(400);
  });

  it('rejects an unknown role with 400', async () => {
    const response = await worker.fetch(
      request(`/v1/relay?room=${'a'.repeat(64)}&role=peer`),
      makeEnv().env,
    );
    expect(response.status).toBe(400);
  });

  it('requires a WebSocket upgrade', async () => {
    const response = await worker.fetch(
      request(`/v1/relay?room=${'a'.repeat(64)}&role=initiator`),
      makeEnv().env,
    );
    expect(response.status).toBe(426);
  });

  it('routes a valid upgrade to the room Durable Object', async () => {
    const { env, rooms } = makeEnv();
    const room = 'ab'.repeat(32);
    const response = await worker.fetch(
      request(`/v1/relay?room=${room}&role=responder`, { upgrade: true }),
      env,
    );
    expect(response.status).toBe(200);
    expect(rooms).toEqual([room]);
  });

  it('returns 404 for unknown paths', async () => {
    const response = await worker.fetch(request('/nope'), makeEnv().env);
    expect(response.status).toBe(404);
  });
});

describe('RelayRoom', () => {
  it('announces both peers when the second role joins', () => {
    const { join } = makeRoom();
    const initiator = join('initiator');
    expect(initiator.frames()).toEqual([]);

    const responder = join('responder');
    expect(initiator.frames()).toEqual([[PEER_READY]]);
    expect(responder.frames()).toEqual([[PEER_READY]]);
  });

  it('forwards DATA frames verbatim in both directions', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');
    const responder = join('responder');
    initiator.sent.length = 0;
    responder.sent.length = 0;

    room.webSocketMessage(initiator as unknown as WebSocket, frame(DATA, 0xde, 0xad, 0xbe, 0xef));
    expect(responder.frames()).toEqual([[DATA, 0xde, 0xad, 0xbe, 0xef]]);

    room.webSocketMessage(responder as unknown as WebSocket, frame(DATA, 0x00, 0x01, 0x02));
    expect(initiator.frames()).toEqual([[DATA, 0x00, 0x01, 0x02]]);
  });

  it('never buffers DATA while the peer is absent', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');
    room.webSocketMessage(initiator as unknown as WebSocket, frame(DATA, 0xaa));

    const responder = join('responder');
    expect(responder.frames()).toEqual([[PEER_READY]]);
  });

  it('forwards a DATA frame at the size limit', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');
    const responder = join('responder');
    responder.sent.length = 0;

    const bytes = new Uint8Array(1_100_000);
    bytes[0] = DATA;
    room.webSocketMessage(initiator as unknown as WebSocket, bytes.buffer);

    expect(responder.sent.length).toBe(1);
  });

  it('tells the remaining peer when one side disconnects', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');
    const responder = join('responder');
    initiator.sent.length = 0;

    responder.markClosed();
    room.webSocketClose(responder as unknown as WebSocket, 1000, 'bye', true);

    expect(initiator.frames()).toEqual([[PEER_LEFT]]);
  });

  it('tells the remaining peer when one side errors', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');
    const responder = join('responder');
    initiator.sent.length = 0;

    responder.markClosed();
    room.webSocketError(responder as unknown as WebSocket, new Error('boom'));

    expect(initiator.frames()).toEqual([[PEER_LEFT]]);
  });

  it('replaces an existing role, notifies the peer, and re-announces readiness', () => {
    const { room, join } = makeRoom();
    const firstInitiator = join('initiator');
    const responder = join('responder');
    firstInitiator.sent.length = 0;
    responder.sent.length = 0;

    const secondInitiator = join('initiator');

    expect(firstInitiator.closed).toEqual({ code: 1000, reason: 'replaced' });
    expect(firstInitiator.readyState).toBe(WS_CLOSED);
    expect(responder.frames()).toEqual([[PEER_LEFT], [PEER_READY]]);
    expect(secondInitiator.frames()).toEqual([[PEER_READY]]);

    room.webSocketMessage(responder as unknown as WebSocket, frame(DATA, 0x42));
    expect(secondInitiator.frames()).toEqual([[PEER_READY], [DATA, 0x42]]);
    expect(firstInitiator.frames()).toEqual([]);
  });

  it('closes a peer that sends a text frame with 1003', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');

    room.webSocketMessage(initiator as unknown as WebSocket, 'hello');

    expect(initiator.closed?.code).toBe(1003);
  });

  it.each([
    ['an empty frame', frame()],
    ['an unknown leading byte', frame(0x03)],
    ['an empty DATA payload', frame(DATA)],
  ])('closes on %s with 1002', (_name, message) => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');

    room.webSocketMessage(initiator as unknown as WebSocket, message);

    expect(initiator.closed?.code).toBe(1002);
  });

  it('closes with 1009 when a DATA frame is too large', () => {
    const { room, join } = makeRoom();
    const initiator = join('initiator');

    const bytes = new Uint8Array(1_100_001);
    bytes[0] = DATA;
    room.webSocketMessage(initiator as unknown as WebSocket, bytes.buffer);

    expect(initiator.closed?.code).toBe(1009);
  });
});
