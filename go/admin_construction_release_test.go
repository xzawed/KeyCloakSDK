package keycloak

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"
)

// A failed admin construction releases the transport it built. newAdminClient builds a fresh pooled transport, and the
// eager client-credentials grant goes through it; a refused grant (401) is read in full, so its keep-alive connection
// returns to that transport's idle pool. The constructor used to return the error and drop the transport, so the
// connection stayed open until IdleConnTimeout (90 s) — and Client.Admin does not cache a failure, so every retry left
// one more. Judged on the server side: every connection the grants opened reaches StateClosed.
func TestAdminConstructionFailure_releasesItsTransport(t *testing.T) {
	var mu sync.Mutex
	states := map[net.Conn]http.ConnState{}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusUnauthorized)
		_, _ = w.Write([]byte(`{"error":"invalid_client"}`))
	}))
	srv.Config.ConnState = func(c net.Conn, s http.ConnState) {
		mu.Lock()
		states[c] = s
		mu.Unlock()
	}
	srv.Start()
	t.Cleanup(srv.Close)

	cfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "app", ClientSecret: "cs-1"}.withDefaults()
	const attempts = 3
	for i := 0; i < attempts; i++ {
		if _, err := newAdminClient(context.Background(), cfg); err == nil {
			t.Fatal("a refused grant built an admin client")
		}
	}

	open := func() (total, notClosed int) {
		mu.Lock()
		defer mu.Unlock()
		for _, s := range states {
			total++
			if s != http.StateClosed && s != http.StateHijacked {
				notClosed++
			}
		}
		return
	}
	deadline := time.Now().Add(5 * time.Second)
	for {
		total, notClosed := open()
		if total >= attempts && notClosed == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("failed constructions left connections open: %d of %d not closed (want 0 of >= %d)", notClosed, total, attempts)
		}
		time.Sleep(20 * time.Millisecond)
	}
}
