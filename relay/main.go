// Command relay runs the AirBridge zero-knowledge blind relay server.
//
// Two devices that share a room identifier connect to /v1/relay over
// WebSocket, one as the initiator and one as the responder. The relay matches
// them and forwards opaque binary frames between them. It never sees the
// devices' keys, never parses forwarded payloads, and never logs room
// identifiers or payloads.
package main

import (
	"context"
	"errors"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"
)

func main() {
	host := envOrDefault("HOST", "0.0.0.0")
	port := envOrDefault("PORT", "8787")
	maxRooms := envInt("AIRBRIDGE_MAX_ROOMS", 10_000)

	flag.StringVar(&host, "host", host, "address to listen on (env HOST)")
	flag.StringVar(&port, "port", port, "port to listen on (env PORT)")
	flag.IntVar(&maxRooms, "max-rooms", maxRooms, "maximum number of concurrent rooms (env AIRBRIDGE_MAX_ROOMS)")
	flag.Parse()

	if maxRooms <= 0 {
		log.Fatalf("relay: max rooms must be positive, got %d", maxRooms)
	}

	addr := net.JoinHostPort(host, port)
	relayServer := NewServer(Config{MaxRooms: maxRooms})
	httpServer := &http.Server{
		Addr:              addr,
		Handler:           relayServer,
		ReadHeaderTimeout: 10 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	serveErr := make(chan error, 1)
	go func() {
		log.Printf("airbridge relay listening on %s", addr)
		serveErr <- httpServer.ListenAndServe()
	}()

	select {
	case <-ctx.Done():
		log.Printf("airbridge relay shutting down")
	case err := <-serveErr:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("relay: %v", err)
		}
		return
	}

	// Close hijacked WebSocket connections first; http.Server.Shutdown does
	// not track them.
	_ = relayServer.Close()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := httpServer.Shutdown(shutdownCtx); err != nil {
		log.Printf("relay: shutdown: %v", err)
	}
}

func envOrDefault(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func envInt(key string, fallback int) int {
	v := os.Getenv(key)
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n <= 0 {
		return fallback
	}
	return n
}
