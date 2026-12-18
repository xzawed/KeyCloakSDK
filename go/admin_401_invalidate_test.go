package keycloak

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// admin401IdP grants tok1, tok2, … (one per grant, each good for 300 s) and answers an admin request whose bearer it was
// told to refuse with 401 and Keycloak's body; every other admin request gets a user (GET) or 204 (PUT).
type admin401IdP struct {
	srv       *httptest.Server
	grants    atomic.Int64
	adminHits atomic.Int64
	mu        sync.Mutex
	refused   map[string]bool
	bearers   []string
}

func newAdmin401IdP(t *testing.T) *admin401IdP {
	t.Helper()
	p := &admin401IdP{refused: map[string]bool{}}
	p.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if strings.HasSuffix(r.URL.Path, "/protocol/openid-connect/token") {
			n := p.grants.Add(1)
			_, _ = w.Write([]byte(`{"access_token":"tok` + strconv.FormatInt(n, 10) + `","token_type":"Bearer","expires_in":300}`))
			return
		}
		if !strings.HasPrefix(r.URL.Path, "/admin/realms/") {
			http.NotFound(w, r)
			return
		}
		p.adminHits.Add(1)
		bearer := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		p.mu.Lock()
		p.bearers = append(p.bearers, bearer)
		refused := p.refused[bearer]
		p.mu.Unlock()
		switch {
		case refused:
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":"HTTP 401 Unauthorized"}`))
		case r.Method == http.MethodPut:
			w.WriteHeader(http.StatusNoContent)
		default:
			_, _ = w.Write([]byte(`{"id":"u1","username":"alice"}`))
		}
	}))
	t.Cleanup(p.srv.Close)
	return p
}

func (p *admin401IdP) refuse(token string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.refused[token] = true
}

func (p *admin401IdP) lastBearer() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(p.bearers) == 0 {
		return ""
	}
	return p.bearers[len(p.bearers)-1]
}

func (p *admin401IdP) admin(t *testing.T) *AdminClient {
	t.Helper()
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "sekret"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	a, err := c.Admin(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	return a
}

// admin401Calls are facade calls that reach the stub: a gocloak call, and Realms.Update's hand-rolled PUT.
var admin401Calls = []struct {
	name string
	call func(context.Context, *AdminClient) error
	// err is the 401 call's error text as it was before the hook (measured on main): gocloak's message for its calls,
	// the whole body for Realms.Update's hand-rolled PUT.
	err string
}{
	{"Users.Get", func(ctx context.Context, a *AdminClient) error { _, err := a.Users.Get(ctx, "u1"); return err },
		"keycloak: admin: HTTP 401: 401 Unauthorized: HTTP 401 Unauthorized"},
	{"Realms.Update", func(ctx context.Context, a *AdminClient) error {
		return a.Realms.Update(ctx, "r", gocloak.RealmRepresentation{})
	}, `keycloak: admin: HTTP 401: {"error":"HTTP 401 Unauthorized"}`},
}

// TestAdmin401InvalidatesTheCachedToken — a facade request answered 401 drops the SDK provider's cached token: the next
// facade call grants anew (grants 1 → 2) and sends the new token. The 401 call itself fails as before — *AdminError with
// HTTP 401 and the server's text — after exactly one admin request and no grant (no retry).
func TestAdmin401InvalidatesTheCachedToken(t *testing.T) {
	for _, c := range admin401Calls {
		t.Run(c.name, func(t *testing.T) {
			ctx := context.Background()
			p := newAdmin401IdP(t)
			a := p.admin(t)
			if n := p.grants.Load(); n != 1 {
				t.Fatalf("grants after construction = %d, want 1", n)
			}
			p.refuse("tok1")

			hits := p.adminHits.Load()
			err := c.call(ctx, a)
			var ae *AdminError
			if !errors.As(err, &ae) || ae.StatusCode != http.StatusUnauthorized {
				t.Fatalf("the 401 call: want *AdminError HTTP 401, got %T: %v", err, err)
			}
			if got, want := err.Error(), c.err; got != want {
				t.Errorf("the 401 call's error = %q, want %q (unchanged)", got, want)
			}
			if n := p.adminHits.Load() - hits; n != 1 {
				t.Errorf("the 401 call sent %d admin requests, want 1 (no retry)", n)
			}
			if n := p.grants.Load(); n != 1 {
				t.Errorf("grants during the 401 call = %d, want 1 (no retry, no grant)", n)
			}

			if err := c.call(ctx, a); err != nil {
				t.Fatalf("the call after the 401: %v", err)
			}
			if n := p.grants.Load(); n != 2 {
				t.Errorf("grants after the next call = %d, want 2 — the 401 did not drop the cached token", n)
			}
			if got := p.lastBearer(); got != "tok2" {
				t.Errorf("the next call sent %q, want the new token tok2", got)
			}
		})
	}
}

// TestAdmin401InvalidatesOnlyTheTokenItWasSent — compare-and-invalidate: a 401 for a token the provider no longer caches
// (one refreshed in the meantime) keeps the cached one; a 401 for the cached one drops it.
func TestAdmin401InvalidatesOnlyTheTokenItWasSent(t *testing.T) {
	var grants atomic.Int64
	tp := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		return &TokenSet{AccessToken: "tok" + strconv.FormatInt(grants.Add(1), 10), ExpiresIn: 300}, nil
	}, 30)
	inv, ok := tp.(TokenInvalidator)
	if !ok {
		t.Fatalf("NewClientCredentialsTokenProvider's provider does not implement TokenInvalidator")
	}
	ctx := context.Background()
	if tok, _ := tp.Token(ctx); tok != "tok1" {
		t.Fatalf("first token = %q", tok)
	}
	inv.InvalidateToken("tok0") // a token that is no longer the cached one
	if tok, _ := tp.Token(ctx); tok != "tok1" || grants.Load() != 1 {
		t.Fatalf("after a stale invalidation: token %q, grants %d — want tok1, 1", tok, grants.Load())
	}
	inv.InvalidateToken("")
	if tok, _ := tp.Token(ctx); tok != "tok1" || grants.Load() != 1 {
		t.Fatalf("after an empty invalidation: token %q, grants %d — want tok1, 1", tok, grants.Load())
	}
	inv.InvalidateToken("tok1")
	if tok, _ := tp.Token(ctx); tok != "tok2" || grants.Load() != 2 {
		t.Fatalf("after invalidating the cached token: token %q, grants %d — want tok2, 2", tok, grants.Load())
	}
}

// TestAdmin401InvalidatesConcurrentlySafely — invalidations racing Token calls leave the provider usable (run with -race
// where cgo is available).
func TestAdmin401InvalidatesConcurrentlySafely(t *testing.T) {
	var grants atomic.Int64
	tp := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		return &TokenSet{AccessToken: "tok" + strconv.FormatInt(grants.Add(1), 10), ExpiresIn: 300}, nil
	}, 30)
	inv, ok := tp.(TokenInvalidator)
	if !ok {
		t.Fatalf("NewClientCredentialsTokenProvider's provider does not implement TokenInvalidator")
	}
	var wg sync.WaitGroup
	for i := 0; i < 50; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			tok, err := tp.Token(context.Background())
			if err != nil {
				t.Error(err)
				return
			}
			inv.InvalidateToken(tok)
		}()
	}
	wg.Wait()
	if tok, err := tp.Token(context.Background()); err != nil || !strings.HasPrefix(tok, "tok") {
		t.Fatalf("after concurrent invalidations: %q, %v", tok, err)
	}
}

// staticProvider is a consumer provider without the hook.
type staticProvider struct{ tok string }

func (s staticProvider) Token(context.Context) (string, error) { return s.tok, nil }

// TestAdmin401InvalidatesNothingOnAProviderWithoutTheHook — a consumer provider that does not implement TokenInvalidator
// is unaffected: the 401 fails with the same error, and the next call sends its token again.
func TestAdmin401InvalidatesNothingOnAProviderWithoutTheHook(t *testing.T) {
	ctx := context.Background()
	p := newAdmin401IdP(t)
	a, err := NewAdminClient(ctx, Config{ServerURL: p.srv.URL, Realm: "r"}, staticProvider{"mine"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = a.Close() })
	p.refuse("mine")
	_, err = a.Users.Get(ctx, "u1")
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusUnauthorized {
		t.Fatalf("want *AdminError HTTP 401, got %T: %v", err, err)
	}
	_, _ = a.Users.Get(ctx, "u1")
	if got := p.lastBearer(); got != "mine" || p.grants.Load() != 0 {
		t.Fatalf("bearer %q, grants %d — want mine, 0", got, p.grants.Load())
	}
}
