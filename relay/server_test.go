package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

const testIOTimeout = 10 * time.Second

func testRoomID(seed byte) string {
	return hex.EncodeToString(bytes.Repeat([]byte{seed}, 32))
}

func roomPath(room, role string) string {
	return "/v1/relay?room=" + room + "&role=" + role
}

func newTestRelay(t *testing.T, cfg Config) (*Server, *httptest.Server) {
	t.Helper()
	s := NewServer(cfg)
	ts := httptest.NewServer(s)
	t.Cleanup(func() {
		s.Close()
		ts.Close()
	})
	return s, ts
}

func waitForRooms(t *testing.T, s *Server, want int) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if s.RoomCount() == want {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("rooms = %d, want %d", s.RoomCount(), want)
}

// testClient is a minimal RFC 6455 client used to exercise the relay.
type testClient struct {
	conn net.Conn
	br   *bufio.Reader
}

func dialWS(ts *httptest.Server, path string) (*testClient, error) {
	u, err := url.Parse(ts.URL)
	if err != nil {
		return nil, err
	}
	conn, err := net.Dial("tcp", u.Host)
	if err != nil {
		return nil, err
	}
	_ = conn.SetReadDeadline(time.Now().Add(testIOTimeout))

	key := base64.StdEncoding.EncodeToString([]byte("0123456789abcdef"))
	req := "GET " + path + " HTTP/1.1\r\n" +
		"Host: " + u.Host + "\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Version: 13\r\n" +
		"Sec-WebSocket-Key: " + key + "\r\n\r\n"
	if _, err := conn.Write([]byte(req)); err != nil {
		conn.Close()
		return nil, err
	}
	br := bufio.NewReader(conn)
	resp, err := http.ReadResponse(br, nil)
	if err != nil {
		conn.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		conn.Close()
		return nil, fmt.Errorf("handshake status = %d, want 101", resp.StatusCode)
	}
	return &testClient{conn: conn, br: br}, nil
}

func dialTestClient(t *testing.T, ts *httptest.Server, room, role string) *testClient {
	t.Helper()
	c, err := dialWS(ts, roomPath(room, role))
	if err != nil {
		t.Fatalf("dial %s: %v", role, err)
	}
	t.Cleanup(func() { c.conn.Close() })
	return c
}

func (c *testClient) writeFrameRaw(fin bool, opcode byte, payload []byte, mask bool) error {
	hdr := make([]byte, 0, 14)
	b0 := opcode
	if fin {
		b0 |= 0x80
	}
	hdr = append(hdr, b0)
	var maskBit byte
	if mask {
		maskBit = 0x80
	}
	n := len(payload)
	switch {
	case n < 126:
		hdr = append(hdr, maskBit|byte(n))
	case n <= 0xFFFF:
		hdr = append(hdr, maskBit|126, byte(n>>8), byte(n))
	default:
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(n))
		hdr = append(hdr, maskBit|127)
		hdr = append(hdr, ext[:]...)
	}
	if mask {
		key := [4]byte{0x12, 0x34, 0x56, 0x78}
		hdr = append(hdr, key[:]...)
		masked := make([]byte, n)
		for i := range payload {
			masked[i] = payload[i] ^ key[i&3]
		}
		payload = masked
	}
	_, err := c.conn.Write(append(hdr, payload...))
	return err
}

func (c *testClient) writeFrame(fin bool, opcode byte, payload []byte) error {
	return c.writeFrameRaw(fin, opcode, payload, true)
}

func (c *testClient) writeBinary(payload []byte) error {
	return c.writeFrame(true, opBinary, payload)
}

func (c *testClient) writeClose(code uint16, reason string) error {
	p := make([]byte, 2+len(reason))
	binary.BigEndian.PutUint16(p, code)
	copy(p[2:], reason)
	return c.writeFrame(true, opClose, p)
}

func (c *testClient) readFrame() (byte, []byte, error) {
	var hdr [2]byte
	if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
		return 0, nil, err
	}
	if hdr[0]&0x80 == 0 {
		return 0, nil, errors.New("server sent a fragmented frame")
	}
	opcode := hdr[0] & 0x0F
	if hdr[1]&0x80 != 0 {
		return 0, nil, errors.New("server frame is masked")
	}
	length := uint64(hdr[1] & 0x7F)
	switch length {
	case 126:
		var ext [2]byte
		if _, err := io.ReadFull(c.br, ext[:]); err != nil {
			return 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err := io.ReadFull(c.br, ext[:]); err != nil {
			return 0, nil, err
		}
		length = binary.BigEndian.Uint64(ext[:])
	}
	if length > MaxMessageSize+16 {
		return 0, nil, fmt.Errorf("server frame too large: %d", length)
	}
	p := make([]byte, length)
	if _, err := io.ReadFull(c.br, p); err != nil {
		return 0, nil, err
	}
	return opcode, p, nil
}

// nextDataFrame reads frames, answering pings, until a binary or close frame.
func (c *testClient) nextDataFrame() (byte, []byte, error) {
	for {
		op, p, err := c.readFrame()
		if err != nil {
			return 0, nil, err
		}
		switch op {
		case opPing:
			if err := c.writeFrame(true, opPong, p); err != nil {
				return 0, nil, err
			}
		case opPong:
			// Ignore.
		default:
			return op, p, nil
		}
	}
}

func expectBinaryErr(c *testClient, want []byte) error {
	op, p, err := c.nextDataFrame()
	if err != nil {
		return err
	}
	if op != opBinary {
		return fmt.Errorf("opcode = %#x (payload %x), want binary", op, p)
	}
	if !bytes.Equal(p, want) {
		return fmt.Errorf("payload = %x, want %x", p, want)
	}
	return nil
}

func expectBinary(t *testing.T, c *testClient, want []byte) {
	t.Helper()
	if err := expectBinaryErr(c, want); err != nil {
		t.Fatal(err)
	}
}

func expectNoFrame(t *testing.T, c *testClient, d time.Duration) {
	t.Helper()
	_ = c.conn.SetReadDeadline(time.Now().Add(d))
	defer func() { _ = c.conn.SetReadDeadline(time.Now().Add(testIOTimeout)) }()
	var hdr [2]byte
	if _, err := io.ReadFull(c.br, hdr[:]); err == nil {
		t.Fatal("unexpected frame from relay")
	} else {
		var netErr net.Error
		if !errors.As(err, &netErr) || !netErr.Timeout() {
			t.Fatalf("expected read timeout, got %v", err)
		}
	}
}

func closeCode(t *testing.T, payload []byte) uint16 {
	t.Helper()
	if len(payload) < 2 {
		t.Fatalf("close payload too short: %x", payload)
	}
	return binary.BigEndian.Uint16(payload)
}

func joinPair(t *testing.T, ts *httptest.Server, room string) (*testClient, *testClient) {
	t.Helper()
	a := dialTestClient(t, ts, room, roleInitiator)
	b := dialTestClient(t, ts, room, roleResponder)
	expectBinary(t, a, []byte{framePeerReady})
	expectBinary(t, b, []byte{framePeerReady})
	return a, b
}

func TestHealthz(t *testing.T) {
	s, ts := newTestRelay(t, Config{})

	resp, err := http.Get(ts.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", resp.StatusCode)
	}
	var body healthResponse
	if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body.Status != "ok" || body.Rooms != 0 {
		t.Fatalf("body = %+v, want ok/0", body)
	}

	_ = dialTestClient(t, ts, testRoomID(1), roleInitiator)
	waitForRooms(t, s, 1)

	resp2, err := http.Get(ts.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	defer resp2.Body.Close()
	if err := json.NewDecoder(resp2.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body.Status != "ok" || body.Rooms != 1 {
		t.Fatalf("body = %+v, want ok/1", body)
	}
}

func TestRelayInvalidParams(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	valid := testRoomID(7)

	cases := []struct{ name, query string }{
		{"short room", "/v1/relay?room=abcd&role=initiator"},
		{"uppercase room", "/v1/relay?room=" + strings.ToUpper(valid) + "&role=initiator"},
		{"non-hex room", "/v1/relay?room=" + strings.Repeat("g", 64) + "&role=initiator"},
		{"room too long", "/v1/relay?room=" + valid + "0&role=initiator"},
		{"missing room", "/v1/relay?role=initiator"},
		{"bad role", "/v1/relay?room=" + valid + "&role=peer"},
		{"missing role", "/v1/relay?room=" + valid},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			resp, err := http.Get(ts.URL + tc.query)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusBadRequest {
				t.Fatalf("status = %d, want 400", resp.StatusCode)
			}
		})
	}
}

func TestPeerReady(t *testing.T) {
	s, ts := newTestRelay(t, Config{})
	room := testRoomID(2)

	a := dialTestClient(t, ts, room, roleInitiator)
	waitForRooms(t, s, 1)
	expectNoFrame(t, a, 150*time.Millisecond)

	b := dialTestClient(t, ts, room, roleResponder)
	expectBinary(t, a, []byte{framePeerReady})
	expectBinary(t, b, []byte{framePeerReady})
}

func TestDataForwarding(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	a, b := joinPair(t, ts, testRoomID(3))

	aMsg := append([]byte{frameData}, []byte("handshake-json")...)
	if err := a.writeBinary(aMsg); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, b, aMsg)

	junk := make([]byte, 2048)
	for i := range junk {
		junk[i] = byte(i * 7)
	}
	junk[0] = frameData
	if err := b.writeBinary(junk); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, a, junk)

	// A fragmented client message is reassembled and forwarded as one frame.
	if err := a.writeFrame(false, opBinary, []byte{frameData, 'a', 'b'}); err != nil {
		t.Fatal(err)
	}
	if err := a.writeFrame(true, opContinuation, []byte{'c', 'd'}); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, b, []byte{frameData, 'a', 'b', 'c', 'd'})
}

func TestPeerLeftOnDisconnect(t *testing.T) {
	s, ts := newTestRelay(t, Config{})
	a, b := joinPair(t, ts, testRoomID(4))

	if err := b.writeClose(closeNormal, "done"); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, a, []byte{framePeerLeft})

	// The room is only dropped once the remaining peer is gone too.
	if err := a.writeClose(closeNormal, "done"); err != nil {
		t.Fatal(err)
	}
	waitForRooms(t, s, 0)
}

func TestStaleRoleReplacement(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	room := testRoomID(5)

	oldInitiator := dialTestClient(t, ts, room, roleInitiator)
	responder := dialTestClient(t, ts, room, roleResponder)
	expectBinary(t, oldInitiator, []byte{framePeerReady})
	expectBinary(t, responder, []byte{framePeerReady})

	newInitiator := dialTestClient(t, ts, room, roleInitiator)
	// The remaining peer sees the old peer leave, then the new one arrive.
	expectBinary(t, responder, []byte{framePeerLeft})
	expectBinary(t, responder, []byte{framePeerReady})
	expectBinary(t, newInitiator, []byte{framePeerReady})

	// The replaced connection is closed by the relay.
	op, p, err := oldInitiator.readFrame()
	if err != nil {
		t.Fatal(err)
	}
	if op != opClose {
		t.Fatalf("opcode = %#x, want close", op)
	}
	if code := closeCode(t, p); code != closeNormal {
		t.Fatalf("close code = %d, want %d", code, closeNormal)
	}

	msg := append([]byte{frameData}, []byte("after-replace")...)
	if err := newInitiator.writeBinary(msg); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, responder, msg)
}

func TestOversizedFrameRejected(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	a, b := joinPair(t, ts, testRoomID(6))

	big := make([]byte, MaxMessageSize+1)
	big[0] = frameData
	if err := a.writeBinary(big); err != nil {
		t.Fatal(err)
	}

	op, p, err := a.readFrame()
	if err != nil {
		t.Fatal(err)
	}
	if op != opClose {
		t.Fatalf("opcode = %#x, want close", op)
	}
	if code := closeCode(t, p); code != closeTooBig {
		t.Fatalf("close code = %d, want %d", code, closeTooBig)
	}
	expectBinary(t, b, []byte{framePeerLeft})
}

func TestUnknownFrameTypeRejected(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	a, b := joinPair(t, ts, testRoomID(8))

	if err := a.writeBinary([]byte{0x7f}); err != nil {
		t.Fatal(err)
	}
	op, p, err := a.readFrame()
	if err != nil {
		t.Fatal(err)
	}
	if op != opClose {
		t.Fatalf("opcode = %#x, want close", op)
	}
	if code := closeCode(t, p); code != closeProtocolError {
		t.Fatalf("close code = %d, want %d", code, closeProtocolError)
	}
	expectBinary(t, b, []byte{framePeerLeft})
}

func TestUnmaskedClientFrameRejected(t *testing.T) {
	_, ts := newTestRelay(t, Config{})
	a, b := joinPair(t, ts, testRoomID(9))

	if err := a.writeFrameRaw(true, opBinary, []byte{frameData, 'x'}, false); err != nil {
		t.Fatal(err)
	}
	op, p, err := a.readFrame()
	if err != nil {
		t.Fatal(err)
	}
	if op != opClose {
		t.Fatalf("opcode = %#x, want close", op)
	}
	if code := closeCode(t, p); code != closeProtocolError {
		t.Fatalf("close code = %d, want %d", code, closeProtocolError)
	}
	expectBinary(t, b, []byte{framePeerLeft})
}

func TestMaxRooms(t *testing.T) {
	s, ts := newTestRelay(t, Config{MaxRooms: 1})
	room1 := testRoomID(10)

	_ = dialTestClient(t, ts, room1, roleInitiator)
	waitForRooms(t, s, 1)

	resp, err := http.Get(ts.URL + roomPath(testRoomID(11), roleInitiator))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("status = %d, want 503", resp.StatusCode)
	}

	// Joining an existing room is still allowed at capacity.
	b := dialTestClient(t, ts, room1, roleResponder)
	expectBinary(t, b, []byte{framePeerReady})
}

func TestMalformedBinaryFramesRejected(t *testing.T) {
	cases := []struct {
		name string
		msg  []byte
	}{
		{"empty frame", nil},
		{"empty DATA", []byte{frameData}},
		{"PEER_READY with payload", []byte{framePeerReady, 0x00}},
		{"PEER_LEFT with payload", []byte{framePeerLeft, 0x00}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, ts := newTestRelay(t, Config{})
			a, _ := joinPair(t, ts, testRoomID(20))
			if err := a.writeBinary(tc.msg); err != nil {
				t.Fatal(err)
			}
			op, p, err := a.readFrame()
			if err != nil {
				t.Fatal(err)
			}
			if op != opClose {
				t.Fatalf("opcode = %#x, want close", op)
			}
			if code := closeCode(t, p); code != closeProtocolError {
				t.Fatalf("close code = %d, want %d", code, closeProtocolError)
			}
		})
	}
}

func TestServerPings(t *testing.T) {
	_, ts := newTestRelay(t, Config{PingInterval: 20 * time.Millisecond, IdleTimeout: 5 * time.Second})
	a := dialTestClient(t, ts, testRoomID(12), roleInitiator)

	for {
		op, p, err := a.readFrame()
		if err != nil {
			t.Fatal(err)
		}
		if op == opPing {
			if err := a.writeFrame(true, opPong, p); err != nil {
				t.Fatal(err)
			}
			return
		}
	}
}

func TestIdleTimeoutClosesConnection(t *testing.T) {
	_, ts := newTestRelay(t, Config{IdleTimeout: 300 * time.Millisecond, PingInterval: 50 * time.Millisecond})
	a := dialTestClient(t, ts, testRoomID(13), roleInitiator)

	// Never answer the relay's pings: with no incoming frames the read
	// deadline must expire and the relay must drop the connection.
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if _, _, err := a.readFrame(); err != nil {
			return // EOF or a close frame: the relay dropped us.
		}
	}
	t.Fatal("connection was not closed after the idle timeout")
}

func TestConcurrentRooms(t *testing.T) {
	s, ts := newTestRelay(t, Config{})
	const rooms = 8

	var wg sync.WaitGroup
	errs := make(chan error, rooms)
	for i := 0; i < rooms; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			if err := echoRoom(ts, testRoomID(byte(100+i))); err != nil {
				errs <- fmt.Errorf("room %d: %w", i, err)
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Error(err)
	}
	waitForRooms(t, s, 0)
}

// echoRoom opens a pair of connections and bounces messages between them.
func echoRoom(ts *httptest.Server, room string) error {
	a, err := dialWS(ts, roomPath(room, roleInitiator))
	if err != nil {
		return err
	}
	defer a.conn.Close()
	b, err := dialWS(ts, roomPath(room, roleResponder))
	if err != nil {
		return err
	}
	defer b.conn.Close()

	if err := expectBinaryErr(b, []byte{framePeerReady}); err != nil {
		return err
	}
	if err := expectBinaryErr(a, []byte{framePeerReady}); err != nil {
		return err
	}
	for i := 0; i < 10; i++ {
		msg := append([]byte{frameData}, bytes.Repeat([]byte{byte(i)}, 64+i)...)
		if err := a.writeBinary(msg); err != nil {
			return err
		}
		if err := expectBinaryErr(b, msg); err != nil {
			return err
		}
		if err := b.writeBinary(msg); err != nil {
			return err
		}
		if err := expectBinaryErr(a, msg); err != nil {
			return err
		}
	}
	return nil
}
