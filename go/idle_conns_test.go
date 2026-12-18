package keycloak

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
)

// TestTransportKeepsIdleConnectionsPerHost — every lane talks to one host (the Keycloak server), so the transport's
// per-host idle limit is the one that binds. Left at net/http's default (DefaultMaxIdleConnsPerHost, 2) a burst kept 2
// of its connections and closed the rest, and the next burst dialled them all again: MaxIdleConns 100 was never reached
// (registry G-01). Two waves of 100 concurrent requests (200 in all) — every request of a wave held until the whole wave
// has arrived, so each wave needs 100 connections at once: the second wave reuses the first's (new connections 100 in
// all), where the per-host default of 2 dialled 198.
func TestTransportKeepsIdleConnectionsPerHost(t *testing.T) {
	const wave = 100
	var fresh atomic.Int64
	var arrived atomic.Int64
	var mu sync.Mutex
	release := make(chan struct{})
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		mu.Lock()
		gate := release
		mu.Unlock()
		if arrived.Add(1)%wave == 0 {
			close(gate)
		}
		<-gate
		w.WriteHeader(http.StatusNoContent)
	}))
	srv.Config.ConnState = func(_ net.Conn, s http.ConnState) {
		if s == http.StateNew {
			fresh.Add(1)
		}
	}
	srv.Start()
	t.Cleanup(srv.Close)

	hc := Config{}.withDefaults().httpClient()
	t.Cleanup(hc.CloseIdleConnections)
	for w := 0; w < 2; w++ {
		var wg sync.WaitGroup
		for i := 0; i < wave; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				req, _ := http.NewRequestWithContext(context.Background(), http.MethodGet, srv.URL, nil)
				resp, err := hc.Do(req)
				if err != nil {
					t.Error(err)
					return
				}
				_ = resp.Body.Close()
			}()
		}
		wg.Wait()
		mu.Lock()
		release = make(chan struct{})
		mu.Unlock()
	}
	n := fresh.Load()
	t.Logf("new connections for %d requests in two waves of %d: %d", 2*wave, wave, n)
	if n > wave+wave/10 {
		t.Fatalf("new connections = %d, want at most %d — the second wave should reuse the first wave's", n, wave+wave/10)
	}
}

// TestTransportPerHostIdleLimitMatchesTotal — the transport every lane builds keeps as many idle connections to one
// host as in all (MaxIdleConns), never net/http's per-host default.
func TestTransportPerHostIdleLimitMatchesTotal(t *testing.T) {
	tr := Config{}.withDefaults().transport()
	if tr.MaxIdleConnsPerHost != tr.MaxIdleConns || tr.MaxIdleConns == 0 {
		t.Fatalf("MaxIdleConnsPerHost = %d, MaxIdleConns = %d — want them equal and non-zero", tr.MaxIdleConnsPerHost, tr.MaxIdleConns)
	}
}
