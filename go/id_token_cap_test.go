package keycloak

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// A usable 200 token response whose id_token string is longer than jwtMaxBytes is an auth failure
// before that string is decoded. The check follows the unusable-body family, a usable error, and the
// Content-Type gate. Introspection is not this rule.
const idTokenCapEnding = "token response id_token exceeds 256000 bytes"

type idCapCell struct {
	name    string
	status  int
	idToken string
	ok      bool
	oauth   string // set when a usable error must win, carrying this code
	nonce   bool
}

func idCapSized(n int, jwtShaped bool) string {
	var text string
	if jwtShaped {
		const head = "eyJhbGciOiJub25lIn0"
		const sig = "c2ln"
		text = head + "." + strings.Repeat("a", n-len(head)-len(sig)-2) + "." + sig
	} else {
		text = "@@@." + strings.Repeat("a", n-4)
	}
	if len(text) != n {
		panic(fmt.Sprintf("fixture length %d, want %d", len(text), n))
	}
	return text
}

func idCapBody(cell idCapCell) []byte {
	if cell.oauth != "" {
		return []byte(`{"error":"` + cell.oauth + `","id_token":"` + cell.idToken + `"}`)
	}
	return []byte(`{"access_token":"` + ictAdminToken + `","token_type":"Bearer","expires_in":300,"id_token":"` + cell.idToken + `"}`)
}

func idCapCells() []idCapCell {
	over := idCapSized(jwtMaxBytes+1, true)
	notB64 := idCapSized(jwtMaxBytes+1, false)
	exact := idCapSized(jwtMaxBytes, true)
	return []idCapCell{
		{name: "id_token_cap_x1_jwt", status: 200, idToken: over},
		{name: "id_token_cap_x2_not_b64", status: 200, idToken: notB64},
		{name: "id_token_cap_x4_exact", status: 200, idToken: exact, ok: true},
		{name: "id_token_cap_x5_error", status: 400, idToken: over, oauth: "invalid_grant"},
	}
}

type idCapIDP struct {
	srv   *httptest.Server
	mu    sync.Mutex
	cell  idCapCell
	admin atomic.Int32
}

func newIDCapIDP(t *testing.T) *idCapIDP {
	t.Helper()
	p := &idCapIDP{}
	p.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		_ = r.Body.Close()
		if strings.Contains(r.URL.Path, "/admin/") {
			p.admin.Add(1)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte("[]"))
			return
		}
		p.mu.Lock()
		cell := p.cell
		p.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(cell.status)
		_, _ = w.Write(idCapBody(cell))
	}))
	t.Cleanup(p.srv.Close)
	return p
}

type idCapLane struct {
	name  string
	admin bool
	run   func(context.Context, *Client, bool) (string, error)
}

func idCapLanes() []idCapLane {
	return []idCapLane{
		{name: "ClientCredentials", run: func(ctx context.Context, c *Client, _ bool) (string, error) {
			ts, err := c.Auth.ClientCredentialsToken(ctx)
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "Refresh", run: func(ctx context.Context, c *Client, _ bool) (string, error) {
			ts, err := c.Auth.Refresh(ctx, "rt")
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "ExchangeCode", run: func(ctx context.Context, c *Client, nonce bool) (string, error) {
			n := ""
			if nonce {
				n = "n"
			}
			ts, err := c.Auth.ExchangeCode(ctx, "code", "https://app/cb", "verifier", n)
			if err != nil || ts == nil {
				return "", err
			}
			return ts.AccessToken, nil
		}},
		{name: "provider", run: func(ctx context.Context, c *Client, _ bool) (string, error) {
			return NewClientCredentialsTokenProvider(c.Auth.ClientCredentialsToken, 30).Token(ctx)
		}},
		{name: "admin", admin: true, run: func(ctx context.Context, c *Client, _ bool) (string, error) {
			a, err := c.Admin(ctx)
			if err != nil {
				return "", err
			}
			_, err = a.Users.Search(ctx, "", 0, 1)
			return "", err
		}},
	}
}

func idCapCheck(cell idCapCell, lane idCapLane, used string, err error, admin int) string {
	if cell.ok {
		if err != nil {
			if strings.HasSuffix(err.Error(), idTokenCapEnding) {
				return "exact-cap body refused by the id_token cap: " + err.Error()
			}
			return fmt.Sprintf("want success, got %T: %v", err, err)
		}
		if lane.admin {
			if admin != 1 {
				return fmt.Sprintf("admin requests = %d, want 1", admin)
			}
			return ""
		}
		if used != ictAdminToken {
			return fmt.Sprintf("access token = %q", used)
		}
		return ""
	}
	if lane.admin && admin != 0 {
		return fmt.Sprintf("admin requests = %d, want 0", admin)
	}
	var te *TokenValidationError
	if errors.As(err, &te) {
		return "want *AuthError, got the token-validation class: " + err.Error()
	}
	var ae *AuthError
	if !errors.As(err, &ae) {
		if err == nil {
			return "want *AuthError, got success"
		}
		return fmt.Sprintf("want *AuthError, got %T: %v", err, err)
	}
	if cell.oauth != "" {
		if ae.OAuthError != cell.oauth {
			return fmt.Sprintf("OAuthError = %q, want %q", ae.OAuthError, cell.oauth)
		}
		if strings.HasSuffix(err.Error(), idTokenCapEnding) {
			return "usable error lost to the id_token cap: " + err.Error()
		}
		return ""
	}
	if ae.OAuthError != "" {
		return fmt.Sprintf("OAuthError = %q, want empty", ae.OAuthError)
	}
	if !strings.HasSuffix(err.Error(), idTokenCapEnding) {
		return fmt.Sprintf("message %q does not end with %q", err.Error(), idTokenCapEnding)
	}
	return ""
}

func runIDTokenCap(t *testing.T, cells []idCapCell, onlyExchange bool) {
	t.Helper()
	p := newIDCapIDP(t)
	var wrong []string
	for _, cell := range cells {
		for _, lane := range idCapLanes() {
			if onlyExchange && lane.name != "ExchangeCode" {
				continue
			}
			p.mu.Lock()
			p.cell = cell
			p.mu.Unlock()
			p.admin.Store(0)
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"})
			if err != nil {
				cancel()
				t.Fatal(err)
			}
			used, err := lane.run(ctx, c, cell.nonce)
			_ = c.Close()
			cancel()
			if w := idCapCheck(cell, lane, used, err, int(p.admin.Load())); w != "" {
				wrong = append(wrong, cell.name+"/"+lane.name+": "+w)
			}
		}
	}
	if len(wrong) > 0 {
		t.Errorf("%d failed:\n%s", len(wrong), strings.Join(wrong, "\n"))
	}
}

func TestIdTokenCap(t *testing.T) {
	runIDTokenCap(t, idCapCells(), false)
}

func TestIdTokenCapWithNonce(t *testing.T) {
	over := idCapSized(jwtMaxBytes+1, true)
	runIDTokenCap(t, []idCapCell{{
		name: "id_token_cap_x3_nonce", status: 200, idToken: over, nonce: true,
	}}, true)
}
