package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"
)

// WebSocket opcodes (RFC 6455, section 5.2).
const (
	opContinuation byte = 0x0
	opText         byte = 0x1
	opBinary       byte = 0x2
	opClose        byte = 0x8
	opPing         byte = 0x9
	opPong         byte = 0xA
)

// Close codes used by the relay (RFC 6455, section 7.4.1).
const (
	closeNormal          uint16 = 1000
	closeGoingAway       uint16 = 1001
	closeProtocolError   uint16 = 1002
	closeUnsupportedData uint16 = 1003
	closeTooBig          uint16 = 1009
	closeTryAgainLater   uint16 = 1013
)

const (
	// MaxMessageSize is the largest WebSocket message the relay accepts or
	// sends: 1.1 MiB.
	MaxMessageSize = 1_100_000

	// writeTimeout bounds a single frame write so one peer that stops reading
	// cannot stall the relay forever.
	writeTimeout = 60 * time.Second

	// wsAcceptGUID is the fixed GUID from RFC 6455, section 1.3.
	wsAcceptGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
)

// ErrClosed is returned when the connection is already closed.
var ErrClosed = errors.New("websocket: connection closed")

// CloseError reports a WebSocket close code received from, or sent to, a peer.
type CloseError struct {
	Code   uint16
	Reason string
}

func (e *CloseError) Error() string {
	if e.Reason == "" {
		return fmt.Sprintf("websocket: close %d", e.Code)
	}
	return fmt.Sprintf("websocket: close %d: %s", e.Code, e.Reason)
}

// Upgrade validates an RFC 6455 handshake request and hijacks the HTTP
// connection, replying with 101 Switching Protocols. On success the returned
// Conn owns the underlying connection; the caller must Close it.
func Upgrade(w http.ResponseWriter, r *http.Request) (*Conn, error) {
	if r.Method != http.MethodGet {
		return nil, fmt.Errorf("websocket: method %s is not GET", r.Method)
	}
	if r.ProtoMajor != 1 {
		return nil, fmt.Errorf("websocket: unsupported HTTP version %q", r.Proto)
	}
	if !headerHasToken(r.Header, "Connection", "upgrade") {
		return nil, errors.New(`websocket: missing "Connection: Upgrade"`)
	}
	if !headerHasToken(r.Header, "Upgrade", "websocket") {
		return nil, errors.New(`websocket: missing "Upgrade: websocket"`)
	}
	if r.Header.Get("Sec-WebSocket-Version") != "13" {
		return nil, errors.New("websocket: unsupported Sec-WebSocket-Version")
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	raw, err := base64.StdEncoding.DecodeString(key)
	if err != nil || len(raw) != 16 {
		return nil, errors.New("websocket: invalid Sec-WebSocket-Key")
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		return nil, errors.New("websocket: response writer does not support hijacking")
	}
	netConn, brw, err := hj.Hijack()
	if err != nil {
		return nil, fmt.Errorf("websocket: hijack: %w", err)
	}
	// The HTTP server may have installed read/write deadlines for the
	// request; the WebSocket takes the connection over from here.
	_ = netConn.SetDeadline(time.Time{})

	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + acceptKey(key) + "\r\n\r\n"
	if _, err := brw.WriteString(resp); err != nil {
		netConn.Close()
		return nil, fmt.Errorf("websocket: write handshake: %w", err)
	}
	if err := brw.Flush(); err != nil {
		netConn.Close()
		return nil, fmt.Errorf("websocket: flush handshake: %w", err)
	}
	return &Conn{conn: netConn, br: brw.Reader}, nil
}

func headerHasToken(h http.Header, name, token string) bool {
	for _, value := range h.Values(name) {
		for _, part := range strings.Split(value, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

func acceptKey(key string) string {
	h := sha1.New()
	_, _ = io.WriteString(h, key)
	_, _ = io.WriteString(h, wsAcceptGUID)
	return base64.StdEncoding.EncodeToString(h.Sum(nil))
}

// validCloseCode reports whether code may appear in a close frame
// (RFC 6455, section 7.4).
func validCloseCode(code uint16) bool {
	switch {
	case code >= 1000 && code <= 1003:
		return true
	case code >= 1007 && code <= 1014:
		return true
	case code >= 3000 && code <= 4999:
		return true
	}
	return false
}

// Conn is a server-side WebSocket connection. Reads must come from a single
// goroutine; writes are safe from multiple goroutines.
type Conn struct {
	conn net.Conn
	br   *bufio.Reader

	wmu         sync.Mutex
	writeClosed bool

	closeOnce sync.Once
	closed    atomic.Bool

	// readTimeout, when non-zero, is re-armed before every frame read. It is
	// set before reading starts and never mutated afterwards.
	readTimeout time.Duration
}

// SetReadTimeout makes every subsequent frame read fail if no frame arrives
// within d. It must be called before any read starts.
func (c *Conn) SetReadTimeout(d time.Duration) { c.readTimeout = d }

// Close closes the underlying connection. It is safe to call more than once
// and from multiple goroutines.
func (c *Conn) Close() error {
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		_ = c.conn.Close()
	})
	return nil
}

// ReadMessage returns the next complete binary or text message, assembling
// fragmented frames. Ping frames are answered automatically, pong frames are
// ignored, and a close frame is echoed before a *CloseError is returned.
func (c *Conn) ReadMessage() (opcode byte, payload []byte, err error) {
	var (
		msgOpcode byte
		msg       []byte
		frag      bool
	)
	for {
		fin, op, p, err := c.readFrame()
		if err != nil {
			return 0, nil, err
		}
		switch op {
		case opPing:
			if err := c.WritePong(p); err != nil {
				return 0, nil, err
			}
		case opPong:
			// Keepalive only.
		case opClose:
			code := closeNormal
			switch {
			case len(p) == 1:
				code = closeProtocolError
			case len(p) >= 2:
				code = binary.BigEndian.Uint16(p[:2])
				if !validCloseCode(code) || !utf8.Valid(p[2:]) {
					code = closeProtocolError
				}
			}
			_ = c.writeClose(code, "")
			_ = c.Close()
			return 0, nil, &CloseError{Code: code, Reason: "peer closed connection"}
		case opText, opBinary:
			if frag {
				return 0, nil, c.fail(closeProtocolError, "expected continuation frame", 0)
			}
			if fin {
				return op, p, nil
			}
			frag = true
			msgOpcode = op
			msg = p
		case opContinuation:
			if !frag {
				return 0, nil, c.fail(closeProtocolError, "unexpected continuation frame", 0)
			}
			if len(msg)+len(p) > MaxMessageSize {
				return 0, nil, c.fail(closeTooBig, "message too big", 0)
			}
			msg = append(msg, p...)
			if fin {
				return msgOpcode, msg, nil
			}
		}
	}
}

// readFrame reads and validates one frame. Client-to-server frames must be
// masked (RFC 6455, section 5.1).
func (c *Conn) readFrame() (fin bool, opcode byte, payload []byte, err error) {
	if c.readTimeout > 0 {
		_ = c.conn.SetReadDeadline(time.Now().Add(c.readTimeout))
	}

	var hdr [2]byte
	if _, err = io.ReadFull(c.br, hdr[:]); err != nil {
		return false, 0, nil, err
	}
	fin = hdr[0]&0x80 != 0
	if hdr[0]&0x70 != 0 {
		return false, 0, nil, c.fail(closeProtocolError, "reserved bits set", 0)
	}
	opcode = hdr[0] & 0x0F
	masked := hdr[1]&0x80 != 0
	length := uint64(hdr[1] & 0x7F)

	switch length {
	case 126:
		var ext [2]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err = io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = binary.BigEndian.Uint64(ext[:])
		if length&(1<<63) != 0 {
			return false, 0, nil, c.fail(closeProtocolError, "invalid payload length", 0)
		}
	}

	switch opcode {
	case opClose, opPing, opPong:
		if !fin {
			return false, 0, nil, c.fail(closeProtocolError, "fragmented control frame", 0)
		}
		if length > 125 {
			return false, 0, nil, c.fail(closeProtocolError, "control frame too large", 0)
		}
	case opContinuation, opText, opBinary:
		// Data frames.
	default:
		return false, 0, nil, c.fail(closeProtocolError, "unknown opcode", 0)
	}

	if !masked {
		return false, 0, nil, c.fail(closeProtocolError, "client frames must be masked", 0)
	}
	var mask [4]byte
	if _, err = io.ReadFull(c.br, mask[:]); err != nil {
		return false, 0, nil, err
	}
	if length > MaxMessageSize {
		// Drain the declared payload (bounded by a short deadline) so the
		// close frame is not lost to a TCP reset, then close.
		return false, 0, nil, c.fail(closeTooBig, "message too big", int64(length))
	}

	payload = make([]byte, int(length))
	if _, err = io.ReadFull(c.br, payload); err != nil {
		return false, 0, nil, err
	}
	for i := range payload {
		payload[i] ^= mask[i&3]
	}
	return fin, opcode, payload, nil
}

// fail sends a close frame, optionally drains outstanding payload bytes, and
// closes the connection. The returned error describes the close.
func (c *Conn) fail(code uint16, reason string, drain int64) error {
	_ = c.writeClose(code, reason)
	if drain > 0 {
		_ = c.conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, _ = io.CopyN(io.Discard, c.br, drain)
	}
	_ = c.Close()
	return &CloseError{Code: code, Reason: reason}
}

// WriteBinary sends one unmasked binary frame.
func (c *Conn) WriteBinary(payload []byte) error {
	if len(payload) > MaxMessageSize {
		return fmt.Errorf("websocket: binary payload of %d bytes exceeds the %d byte limit", len(payload), MaxMessageSize)
	}
	return c.writeFrame(opBinary, payload)
}

// WritePing sends a ping frame.
func (c *Conn) WritePing(payload []byte) error {
	if len(payload) > 125 {
		return errors.New("websocket: ping payload exceeds 125 bytes")
	}
	return c.writeFrame(opPing, payload)
}

// WritePong sends a pong frame.
func (c *Conn) WritePong(payload []byte) error {
	if len(payload) > 125 {
		payload = payload[:125]
	}
	return c.writeFrame(opPong, payload)
}

// WriteClose sends a close frame. No further frames can be written afterwards.
func (c *Conn) WriteClose(code uint16, reason string) error {
	return c.writeClose(code, reason)
}

func (c *Conn) writeClose(code uint16, reason string) error {
	if len(reason) > 123 {
		reason = reason[:123]
	}
	p := make([]byte, 2+len(reason))
	binary.BigEndian.PutUint16(p, code)
	copy(p[2:], reason)
	return c.writeFrame(opClose, p)
}

// writeFrame writes one final, unmasked frame. The write mutex keeps frames
// from different goroutines (forwarding, pings, closes) from interleaving.
func (c *Conn) writeFrame(opcode byte, payload []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.writeClosed || c.closed.Load() {
		return ErrClosed
	}
	if opcode == opClose {
		c.writeClosed = true
	}
	_ = c.conn.SetWriteDeadline(time.Now().Add(writeTimeout))

	var hdr [10]byte
	hdr[0] = 0x80 | opcode
	n := len(payload)
	var hlen int
	switch {
	case n < 126:
		hdr[1] = byte(n)
		hlen = 2
	case n <= 0xFFFF:
		hdr[1] = 126
		binary.BigEndian.PutUint16(hdr[2:], uint16(n))
		hlen = 4
	default:
		hdr[1] = 127
		binary.BigEndian.PutUint64(hdr[2:], uint64(n))
		hlen = 10
	}
	if _, err := c.conn.Write(hdr[:hlen]); err != nil {
		return err
	}
	if n > 0 {
		if _, err := c.conn.Write(payload); err != nil {
			return err
		}
	}
	return nil
}
