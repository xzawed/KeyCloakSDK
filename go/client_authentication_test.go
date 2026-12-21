package keycloak

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
)

// Client authentication shape (RFC 8705 §2 tls_client_auth, and the secretless default). Measured on Keycloak 26.6 with
// the X509 client authenticator: form client_id only → 200, HTTP Basic "id:" (empty password) → 400 at the token
// endpoint and 401 at introspection. So whenever no secret is configured, every request that identifies the client
// sends client_id as a form field and neither an Authorization header nor a client_secret field (not even empty).

// clientAuthSent is one request the stub IdP received.
type clientAuthSent struct {
	site          string
	authorization string
	form          url.Values
}

type clientAuthIdP struct {
	srv  *httptest.Server
	mu   sync.Mutex
	sent []clientAuthSent
}

func newClientAuthIdP(t *testing.T) *clientAuthIdP {
	t.Helper()
	p := &clientAuthIdP{}
	base := "/realms/test/protocol/openid-connect"
	record := func(site string, r *http.Request) {
		_ = r.ParseForm()
		p.mu.Lock()
		p.sent = append(p.sent, clientAuthSent{site: site, authorization: r.Header.Get("Authorization"), form: r.PostForm})
		p.mu.Unlock()
	}
	mux := http.NewServeMux()
	mux.HandleFunc(base+"/token", func(w http.ResponseWriter, r *http.Request) {
		site := "token:" + r.PostFormValue("grant_type")
		if strings.Contains(r.Header.Get("User-Agent"), "resty") { // gocloak's client — the admin lane's own grant
			site = "admin:" + r.PostFormValue("grant_type")
		}
		record(site, r)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"access_token":"AT","token_type":"Bearer","expires_in":300,"refresh_token":"RT"}`))
	})
	mux.HandleFunc(base+"/token/introspect", func(w http.ResponseWriter, r *http.Request) {
		record("introspection", r)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"active":false}`))
	})
	mux.HandleFunc(base+"/logout", func(w http.ResponseWriter, r *http.Request) {
		record("logout", r)
		w.WriteHeader(http.StatusNoContent)
	})
	p.srv = httptest.NewServer(mux)
	t.Cleanup(p.srv.Close)
	return p
}

// only returns the one request recorded for site.
func (p *clientAuthIdP) only(t *testing.T, site string) clientAuthSent {
	t.Helper()
	p.mu.Lock()
	defer p.mu.Unlock()
	var got []clientAuthSent
	for _, s := range p.sent {
		if s.site == site {
			got = append(got, s)
		}
	}
	if len(got) != 1 {
		t.Fatalf("%s: %d request(s), want 1 (all: %v)", site, len(got), p.sent)
	}
	return got[0]
}

// clientAuthCall runs every auth-lane site the stub records.
var clientAuthCalls = []struct {
	site string
	call func(context.Context, *AuthClient) error
}{
	{"token:client_credentials", func(ctx context.Context, a *AuthClient) error {
		_, err := a.ClientCredentialsToken(ctx)
		return err
	}},
	{"token:authorization_code", func(ctx context.Context, a *AuthClient) error {
		_, err := a.ExchangeCode(ctx, "CODE", "https://app/cb", "VERIFIER", "")
		return err
	}},
	{"token:refresh_token", func(ctx context.Context, a *AuthClient) error {
		_, err := a.Refresh(ctx, "RT")
		return err
	}},
	{"introspection", func(ctx context.Context, a *AuthClient) error {
		_, err := a.Introspect(ctx, "AT")
		return err
	}},
	{"logout", func(ctx context.Context, a *AuthClient) error { return a.Logout(ctx, "RT") }},
}

// assertSecretlessShape: client_id=app in the form, no client_secret key, no Authorization header.
func assertSecretlessShape(t *testing.T, s clientAuthSent) {
	t.Helper()
	if got := s.form["client_id"]; len(got) != 1 || got[0] != "app" {
		t.Errorf("%s: form client_id = %q, want [app]", s.site, got)
	}
	if v, ok := s.form["client_secret"]; ok {
		t.Errorf("%s: form carries client_secret %q, want no such key", s.site, v)
	}
	if s.authorization != "" {
		t.Errorf("%s: Authorization header %q, want none", s.site, s.authorization)
	}
}

func clientAuthClient(t *testing.T, p *clientAuthIdP, secret string, mode ClientAuthentication) *Client {
	t.Helper()
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "test", ClientID: "app", ClientSecret: secret,
		ClientAuthentication: mode})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

// TestSecretlessRequestsSendClientIDOnly — default mode with no secret (a public client): every auth-lane request sends
// form client_id only. The admin lane refuses to construct without a secret in this mode
// (TestAdminRequiresSecret · TestNewAdminClientRequiresSecret), so its grant never goes out.
func TestSecretlessRequestsSendClientIDOnly(t *testing.T) {
	ctx := context.Background()
	for _, tc := range clientAuthCalls {
		t.Run(tc.site, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := clientAuthClient(t, p, "", nil)
			if err := tc.call(ctx, c.Auth); err != nil {
				t.Fatalf("%s: %v", tc.site, err)
			}
			assertSecretlessShape(t, p.only(t, tc.site))
		})
	}
}

// TestTLSClientAuthRequestsSendClientIDOnly — tls_client_auth: every auth-lane request and the admin lane's own
// client-credentials grant (gocloak's login) send form client_id only. No TLSConfig is set — a mesh or proxy may present
// the certificate (B4), so New accepts the mode without one.
func TestTLSClientAuthRequestsSendClientIDOnly(t *testing.T) {
	ctx := context.Background()
	for _, mode := range []ClientAuthentication{TLSClientAuth{}, &TLSClientAuth{}} {
		for _, tc := range clientAuthCalls {
			t.Run(fmt.Sprintf("%T/%s", mode, tc.site), func(t *testing.T) {
				p := newClientAuthIdP(t)
				c := clientAuthClient(t, p, "", mode)
				if err := tc.call(ctx, c.Auth); err != nil {
					t.Fatalf("%s: %v", tc.site, err)
				}
				assertSecretlessShape(t, p.only(t, tc.site))
			})
		}
		t.Run(fmt.Sprintf("%T/admin self-grant", mode), func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := clientAuthClient(t, p, "", mode)
			a, err := c.Admin(ctx)
			if err != nil {
				t.Fatalf("Admin in tls_client_auth mode without a secret: %v", err)
			}
			if a == nil {
				t.Fatal("Admin returned no client")
			}
			s := p.only(t, "admin:client_credentials")
			assertSecretlessShape(t, s)
		})
	}
}

// TestSecretlessShapeLeavesSecretPlacementUnchanged — with a secret configured nothing moves: the auth lane sends it as
// the form's client_secret beside client_id with no Authorization header (AuthStyleInParams; also
// TestLogoutPostsCredentials · TestRefreshPostsGrant), and the admin lane's grant sends HTTP Basic id:secret with client_id
// in the form and no client_secret field (gocloak GetRequestWithBasicAuth).
func TestSecretlessShapeLeavesSecretPlacementUnchanged(t *testing.T) {
	ctx := context.Background()
	for _, tc := range clientAuthCalls {
		t.Run(tc.site, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := clientAuthClient(t, p, "sekret", nil)
			if err := tc.call(ctx, c.Auth); err != nil {
				t.Fatalf("%s: %v", tc.site, err)
			}
			s := p.only(t, tc.site)
			if s.form.Get("client_id") != "app" || s.form.Get("client_secret") != "sekret" || s.authorization != "" {
				t.Fatalf("%s: form %v, Authorization %q — want client_id and client_secret in the form, no header",
					tc.site, s.form, s.authorization)
			}
		})
	}
	t.Run("admin self-grant", func(t *testing.T) {
		p := newClientAuthIdP(t)
		c := clientAuthClient(t, p, "sekret", nil)
		if _, err := c.Admin(ctx); err != nil {
			t.Fatalf("Admin: %v", err)
		}
		s := p.only(t, "admin:client_credentials")
		want := "Basic " + base64.StdEncoding.EncodeToString([]byte("app:sekret"))
		if s.authorization != want || s.form.Get("client_id") != "app" {
			t.Fatalf("admin grant: Authorization %q, form %v — want Basic app:sekret and form client_id", s.authorization, s.form)
		}
		if _, ok := s.form["client_secret"]; ok {
			t.Fatalf("admin grant: form carries client_secret beside Basic: %v", s.form)
		}
	})
}

// TestTLSClientAuthLiftsTheSecretRequirement — the refusals that fire because no secret is configured do not fire in
// tls_client_auth mode: the admin factory (Client.Admin), and NewAdminClient's injected path, which never required one.
// The default mode still refuses (asserted here as the control, and by TestAdminRequiresSecret).
func TestTLSClientAuthLiftsTheSecretRequirement(t *testing.T) {
	ctx := context.Background()
	p := newClientAuthIdP(t)

	def := clientAuthClient(t, p, "", nil)
	_, err := def.Admin(ctx)
	var ce *ConfigError
	if !errors.As(err, &ce) || ce.Msg != "clientSecret is required for admin client-credentials" {
		t.Fatalf("default mode without a secret: Admin = %v, want the secret-required *ConfigError", err)
	}

	tlsc := clientAuthClient(t, p, "", TLSClientAuth{})
	if _, err := tlsc.Admin(ctx); err != nil {
		t.Fatalf("tls_client_auth without a secret: Admin = %v, want a client", err)
	}
	if _, err := tlsc.Auth.ClientCredentialsToken(ctx); err != nil {
		t.Fatalf("tls_client_auth: ClientCredentialsToken = %v", err)
	}
	if _, err := tlsc.Auth.Introspect(ctx, "AT"); err != nil {
		t.Fatalf("tls_client_auth: Introspect = %v", err)
	}

	prov := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		return &TokenSet{AccessToken: "AT", ExpiresIn: 300}, nil
	}, 0)
	if _, err := NewAdminClient(ctx, Config{ServerURL: p.srv.URL, Realm: "test", ClientAuthentication: TLSClientAuth{}}, prov); err != nil {
		t.Fatalf("tls_client_auth: NewAdminClient = %v", err)
	}
}

// TestTLSClientAuthWithSecretIsConfigError — B3: a secret and tls_client_auth together are refused by New and by
// NewAdminClient, with the exact message, and the message never carries the secret.
func TestTLSClientAuthWithSecretIsConfigError(t *testing.T) {
	const secret = "S3cr3t-canary-value"
	const want = "ClientSecret must not be set when client authentication is tls_client_auth"
	cfg := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientSecret: secret,
		ClientAuthentication: TLSClientAuth{}}
	check := func(name string, err error) {
		t.Helper()
		var ce *ConfigError
		if !errors.As(err, &ce) {
			t.Fatalf("%s: got %v, want *ConfigError", name, err)
		}
		if ce.Msg != want || err.Error() != "keycloak: "+want {
			t.Fatalf("%s: message %q, want %q", name, ce.Msg, want)
		}
		if strings.Contains(err.Error(), secret) {
			t.Fatalf("%s: the message carries the secret", name)
		}
	}
	_, err := New(cfg)
	check("New", err)
	cfg.ClientAuthentication = &TLSClientAuth{}
	_, err = New(cfg)
	check("New with *TLSClientAuth", err)
	prov := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		return &TokenSet{AccessToken: "AT", ExpiresIn: 300}, nil
	}, 0)
	_, err = NewAdminClient(context.Background(), cfg, prov)
	check("NewAdminClient", err)
}

// TestTLSClientAuthNilPointerIsConfigError — a typed nil *TLSClientAuth is refused rather than read as either mode.
func TestTLSClientAuthNilPointerIsConfigError(t *testing.T) {
	var nilMode *TLSClientAuth
	_, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: nilMode})
	var ce *ConfigError
	if !errors.As(err, &ce) || ce.Msg != "invalid config: ClientAuthentication must not be a nil pointer" {
		t.Fatalf("got %v, want the nil-pointer *ConfigError", err)
	}
	// Printing such a config (before New refuses it) neither panics nor names a mode.
	if s := (Config{ClientID: "c", ClientAuthentication: nilMode}).String(); strings.Contains(s, "ClientAuthentication") {
		t.Fatalf("a nil *TLSClientAuth printed as a mode: %q", s)
	}
}

// TestTLSClientAuthShownInConfigDump — B5: Config's dumps (String, %#v, slog) name the mode when it is set and say
// nothing new in the default mode; the method name is "tls_client_auth".
func TestTLSClientAuthShownInConfigDump(t *testing.T) {
	if got := (TLSClientAuth{}).clientAuthenticationMethod(); got != "tls_client_auth" {
		t.Fatalf("method %q", got)
	}
	cfg := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: TLSClientAuth{}}
	var js strings.Builder
	slog.New(slog.NewJSONHandler(&js, nil)).Info("cfg", "config", cfg)
	for name, out := range map[string]string{
		"String": cfg.String(), "%#v": fmt.Sprintf("%#v", cfg), "%+v": fmt.Sprintf("%+v", cfg), "slog": js.String(),
	} {
		if !strings.Contains(out, "ClientAuthentication:tls_client_auth") {
			t.Errorf("%s: %q does not name the mode", name, out)
		}
	}
	if s := (Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}).String(); strings.Contains(s, "ClientAuthentication") {
		t.Errorf("default mode dump changed: %q", s)
	}
}
