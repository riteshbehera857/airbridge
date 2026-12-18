package main

import (
	"encoding/json"
	"net/http"
	"regexp"
	"sync"
	"time"
)

// Binary frame leading bytes carried over the relay WebSocket (PROTOCOL.md,
// section 16.1).
const (
	framePeerReady byte = 0x01
	frameData      byte = 0x02
	framePeerLeft  byte = 0x03
)

const (
	roleInitiator = "initiator"
	roleResponder = "responder"
)

const (
	defaultMaxRooms     = 10_000
	defaultIdleTimeout  = 90 * time.Second
	defaultPingInterval = 30 * time.Second
)

// roomIDPattern matches a room identifier: exactly 64 lowercase hex characters.
var roomIDPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

// Config tunes a Server. Zero values select the defaults.
type Config struct {
	// MaxRooms caps how many rooms may exist at once.
	MaxRooms int
	// IdleTimeout closes a connection that receives nothing for this long.
	IdleTimeout time.Duration
	// PingInterval is how often the relay pings each peer to keep NAT and
	// proxy bindings alive.
	PingInterval time.Duration
}

type peer struct {
	id   uint64
	role string
	ws   *Conn
}

type room struct {
	peers map[string]*peer
}

// Server is the relay HTTP handler. It implements http.Handler.
type Server struct {
	maxRooms     int
	idleTimeout  time.Duration
	pingInterval time.Duration

	mu         sync.Mutex
	rooms      map[string]*room
	conns      map[*Conn]struct{}
	nextPeerID uint64
	closed     bool

	done      chan struct{}
	closeOnce sync.Once

	mux *http.ServeMux
}

// NewServer creates a relay with the given configuration.
func NewServer(cfg Config) *Server {
	if cfg.MaxRooms <= 0 {
		cfg.MaxRooms = defaultMaxRooms
	}
	if cfg.IdleTimeout <= 0 {
		cfg.IdleTimeout = defaultIdleTimeout
	}
	if cfg.PingInterval <= 0 {
		cfg.PingInterval = defaultPingInterval
	}
	s := &Server{
		maxRooms:     cfg.MaxRooms,
		idleTimeout:  cfg.IdleTimeout,
		pingInterval: cfg.PingInterval,
		rooms:        make(map[string]*room),
		conns:        make(map[*Conn]struct{}),
		done:         make(chan struct{}),
		mux:          http.NewServeMux(),
	}
	s.mux.HandleFunc("/healthz", s.handleHealthz)
	s.mux.HandleFunc("/v1/relay", s.handleRelay)
	return s
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mux.ServeHTTP(w, r)
}

// RoomCount returns the number of rooms that currently have a connection.
func (s *Server) RoomCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.rooms)
}

// Close shuts the relay down: it closes every active WebSocket connection.
func (s *Server) Close() error {
	s.closeOnce.Do(func() { close(s.done) })

	s.mu.Lock()
	s.closed = true
	conns := make([]*Conn, 0, len(s.conns))
	for c := range s.conns {
		conns = append(conns, c)
	}
	s.mu.Unlock()

	for _, c := range conns {
		// Best effort: a peer that stopped reading must not delay shutdown.
		_ = c.conn.SetWriteDeadline(time.Now().Add(time.Second))
		_ = c.WriteClose(closeGoingAway, "server shutting down")
		_ = c.Close()
	}
	return nil
}

type healthResponse struct {
	Status string `json:"status"`
	Rooms  int    `json:"rooms"`
}

func (s *Server) handleHealthz(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(healthResponse{Status: "ok", Rooms: s.RoomCount()})
}

func (s *Server) handleRelay(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	query := r.URL.Query()
	roomID := query.Get("room")
	role := query.Get("role")
	if !roomIDPattern.MatchString(roomID) {
		http.Error(w, "invalid room", http.StatusBadRequest)
		return
	}
	if role != roleInitiator && role != roleResponder {
		http.Error(w, "invalid role", http.StatusBadRequest)
		return
	}
	if s.atCapacity(roomID) {
		http.Error(w, "relay at capacity", http.StatusServiceUnavailable)
		return
	}

	ws, err := Upgrade(w, r)
	if err != nil {
		http.Error(w, "websocket upgrade failed", http.StatusBadRequest)
		return
	}
	s.serve(ws, roomID, role)
}

func (s *Server) atCapacity(roomID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.rooms[roomID]; ok {
		return false
	}
	return len(s.rooms) >= s.maxRooms
}

// serve registers the connection in its room, announces it to the peer, then
// reads frames until the connection ends.
func (s *Server) serve(ws *Conn, roomID, role string) {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		_ = ws.WriteClose(closeGoingAway, "server shutting down")
		_ = ws.Close()
		return
	}
	rm := s.rooms[roomID]
	if rm == nil {
		if len(s.rooms) >= s.maxRooms {
			s.mu.Unlock()
			_ = ws.WriteClose(closeTryAgainLater, "try again later")
			_ = ws.Close()
			return
		}
		rm = &room{peers: make(map[string]*peer, 2)}
		s.rooms[roomID] = rm
	}
	s.nextPeerID++
	p := &peer{id: s.nextPeerID, role: role, ws: ws}
	old := rm.peers[role]
	other := rm.peers[otherRole(role)]
	rm.peers[role] = p
	s.conns[ws] = struct{}{}
	ready := len(rm.peers) == 2
	s.mu.Unlock()

	ws.SetReadTimeout(s.idleTimeout)
	pingDone := make(chan struct{})
	go s.pingLoop(ws, pingDone)

	if old != nil {
		_ = old.ws.WriteClose(closeNormal, "replaced by newer connection")
		_ = old.ws.Close()
	}
	if old != nil && other != nil {
		// The remaining peer loses its partner before the new one arrives.
		if err := other.ws.WriteBinary([]byte{framePeerLeft}); err != nil {
			_ = other.ws.Close()
		}
	}
	if ready {
		if other != nil {
			if err := other.ws.WriteBinary([]byte{framePeerReady}); err != nil {
				_ = other.ws.Close()
			}
		}
		if err := ws.WriteBinary([]byte{framePeerReady}); err != nil {
			_ = ws.Close()
		}
	}

	s.readLoop(p, roomID)
	close(pingDone)
}

func (s *Server) readLoop(p *peer, roomID string) {
	defer s.unregister(p, roomID)
	for {
		opcode, msg, err := p.ws.ReadMessage()
		if err != nil {
			return
		}
		if opcode != opBinary {
			// PROTOCOL.md section 16.1: text messages are not used.
			_ = p.ws.WriteClose(closeUnsupportedData, "binary messages only")
			return
		}
		if len(msg) == 0 {
			_ = p.ws.WriteClose(closeProtocolError, "empty frame")
			return
		}
		switch msg[0] {
		case framePeerReady, framePeerLeft:
			if len(msg) != 1 {
				_ = p.ws.WriteClose(closeProtocolError, "malformed control frame")
				return
			}
			// Clients have no reason to send these; a well-formed one is
			// harmless and ignored.
		case frameData:
			if len(msg) < 2 {
				_ = p.ws.WriteClose(closeProtocolError, "empty DATA payload")
				return
			}
			if len(msg) > MaxMessageSize {
				_ = p.ws.WriteClose(closeTooBig, "message too big")
				return
			}
			other := s.peerConn(roomID, p)
			if other == nil {
				// No peer to forward to (yet); the relay never buffers.
				continue
			}
			if err := other.WriteBinary(msg); err != nil {
				_ = other.Close()
			}
		default:
			_ = p.ws.WriteClose(closeProtocolError, "unknown frame type")
			return
		}
	}
}

// peerConn returns the other role's connection, or nil if this peer is no
// longer the registered one for its role or the room has no other peer.
func (s *Server) peerConn(roomID string, p *peer) *Conn {
	s.mu.Lock()
	defer s.mu.Unlock()
	rm := s.rooms[roomID]
	if rm == nil {
		return nil
	}
	if cur := rm.peers[p.role]; cur == nil || cur.id != p.id {
		return nil
	}
	other := rm.peers[otherRole(p.role)]
	if other == nil {
		return nil
	}
	return other.ws
}

// unregister removes the peer if it is still the registered one for its role,
// notifies the remaining peer, and drops the room when it becomes empty.
func (s *Server) unregister(p *peer, roomID string) {
	s.mu.Lock()
	delete(s.conns, p.ws)
	var other *peer
	rm := s.rooms[roomID]
	if rm != nil {
		if cur := rm.peers[p.role]; cur != nil && cur.id == p.id {
			delete(rm.peers, p.role)
			other = rm.peers[otherRole(p.role)]
			if len(rm.peers) == 0 {
				delete(s.rooms, roomID)
			}
		}
	}
	s.mu.Unlock()

	_ = p.ws.Close()
	if other != nil {
		if err := other.ws.WriteBinary([]byte{framePeerLeft}); err != nil {
			_ = other.ws.Close()
		}
	}
}

// pingLoop sends periodic pings so NAT and proxy bindings stay alive.
func (s *Server) pingLoop(ws *Conn, done <-chan struct{}) {
	ticker := time.NewTicker(s.pingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-done:
			return
		case <-s.done:
			return
		case <-ticker.C:
			if err := ws.WritePing(nil); err != nil {
				return
			}
		}
	}
}

func otherRole(role string) string {
	if role == roleInitiator {
		return roleResponder
	}
	return roleInitiator
}
