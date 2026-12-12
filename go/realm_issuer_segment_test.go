package keycloak

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"slices"
	"sync"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// realmIssuerSegmentCells is realm name → what follows `{server}/realms/` in the issuer, as Keycloak 26.6 writes it in
// `iss` and in the discovery `issuer` (measured): UTF-8 bytes, A-Z a-z 0-9 - . _ ~ ' kept, every other byte uppercase %XX.
var realmIssuerSegmentCells = []struct{ realm, segment string }{
	{"x.y", "x.y"},
	{"my realm", "my%20realm"},
	{"r~é", "r~%C3%A9"},
	{"s'", "s'"},
	{"%2e%2e", "%252e%252e"},
	{"a/b", "a%2Fb"},
	{"e\U0001F600", "e%F0%9F%98%80"},
	{"t\tx", "t%09x"},
}

func TestRealmIssuerSegmentEveryEndpointDerivesFromTheEncodedIssuer(t *testing.T) {
	const server = "https://kc.example.com"
	for _, c := range realmIssuerSegmentCells {
		t.Run(c.segment, func(t *testing.T) {
			ep := oidcEndpoints(Config{ServerURL: server, Realm: c.realm})
			issuer := server + "/realms/" + c.segment
			base := issuer + "/protocol/openid-connect"
			want := map[string]string{
				"issuer": issuer, "token": base + "/token", "authorization": base + "/auth",
				"introspection": base + "/token/introspect", "endSession": base + "/logout", "jwks": base + "/certs",
			}
			got := map[string]string{
				"issuer": ep.issuer, "token": ep.token, "authorization": ep.authorization,
				"introspection": ep.introspection, "endSession": ep.endSession, "jwks": ep.jwks,
			}
			for k, w := range want {
				if got[k] != w {
					t.Errorf("%s = %q, want %q", k, got[k], w)
				}
			}
		})
	}
}

// realmIssuerSegmentStub records the raw request target of every request and answers by that target: the token path
// with a token, the certs path with the key set, anything else 404.
type realmIssuerSegmentStub struct {
	srv  *httptest.Server
	priv *rsa.PrivateKey
	mu   sync.Mutex
	seen []string
}

func newRealmIssuerSegmentStub(t *testing.T, segment string) *realmIssuerSegmentStub {
	t.Helper()
	s := &realmIssuerSegmentStub{}
	var err error
	if s.priv, err = rsa.GenerateKey(rand.Reader, 2048); err != nil {
		t.Fatal(err)
	}
	jwks := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: &s.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"}}}
	base := "/realms/" + segment + "/protocol/openid-connect"
	s.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		s.seen = append(s.seen, r.RequestURI)
		s.mu.Unlock()
		switch r.RequestURI {
		case base + "/token":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"access_token":"AT","token_type":"Bearer","expires_in":300}`))
		case base + "/certs":
			_ = json.NewEncoder(w).Encode(jwks)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(s.srv.Close)
	return s
}

func (s *realmIssuerSegmentStub) requests() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.seen)
}

func (s *realmIssuerSegmentStub) client(t *testing.T, realm string) *Client {
	t.Helper()
	c, err := New(Config{ServerURL: s.srv.URL, Realm: realm, ClientID: "app", ClientSecret: "s"})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func (s *realmIssuerSegmentStub) sign(t *testing.T, iss string) string {
	t.Helper()
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: s.priv},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatal(err)
	}
	cl := jwt.Claims{Subject: "u1", Issuer: iss, Audience: jwt.Audience{"app"},
		Expiry: jwt.NewNumericDate(time.Now().Add(5 * time.Minute)), IssuedAt: jwt.NewNumericDate(time.Now())}
	tok, err := jwt.Signed(sig).Claims(cl).Claims(map[string]any{"typ": "Bearer"}).Serialize()
	if err != nil {
		t.Fatal(err)
	}
	return tok
}

func TestRealmIssuerSegmentClientCredentialsRequestTarget(t *testing.T) {
	for _, c := range []struct{ realm, segment string }{{"my realm", "my%20realm"}, {"%2e%2e", "%252e%252e"}} {
		t.Run(c.segment, func(t *testing.T) {
			s := newRealmIssuerSegmentStub(t, c.segment)
			want := "/realms/" + c.segment + "/protocol/openid-connect/token"
			if _, err := s.client(t, c.realm).Auth.ClientCredentialsToken(context.Background()); err != nil {
				t.Fatalf("client credentials: %v — the server saw %q", err, s.requests())
			}
			if seen := s.requests(); len(seen) != 1 || seen[0] != want {
				t.Fatalf("want exactly %q, the server saw %q", want, seen)
			}
		})
	}
}

// The JWKS fetch goes to the encoded certs path, and the validator compares `iss` against the encoded issuer: a token
// Keycloak issued for realm "my realm" is accepted, one whose `iss` carries the raw name is refused as an issuer mismatch.
func TestRealmIssuerSegmentValidateFetchesEncodedCertsAndComparesEncodedIssuer(t *testing.T) {
	s := newRealmIssuerSegmentStub(t, "my%20realm")
	c := s.client(t, "my realm")
	if _, err := c.Auth.Validate(context.Background(), s.sign(t, s.srv.URL+"/realms/my%20realm")); err != nil {
		t.Fatalf("a token whose iss is the encoded issuer was refused: %v — the server saw %q", err, s.requests())
	}
	wantCerts := "/realms/my%20realm/protocol/openid-connect/certs"
	if seen := s.requests(); len(seen) != 1 || seen[0] != wantCerts {
		t.Fatalf("want exactly %q, the server saw %q", wantCerts, seen)
	}
	_, err := c.Auth.Validate(context.Background(), s.sign(t, s.srv.URL+"/realms/my realm"))
	if !errors.Is(err, jwt.ErrInvalidIssuer) {
		t.Fatalf("a token whose iss carries the raw realm name must be refused as an issuer mismatch, got %v", err)
	}
}
