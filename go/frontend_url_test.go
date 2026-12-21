package keycloak

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// FrontendURL is the public URL browsers use and Keycloak writes in `iss` behind a proxy
// (measured on 26.6 with --hostname / the realm frontendUrl): the expected issuer and the
// authorization URL come from it; every request the SDK itself sends stays on ServerURL.

const frontendURLPrefix = "keycloak: invalid config: FrontendURL must be an absolute http(s) URL: "

// frontendURLEndpoints is every endpoint field by name.
func frontendURLEndpoints(ep endpoints) map[string]string {
	return map[string]string{
		"issuer": ep.issuer, "token": ep.token, "authorization": ep.authorization,
		"introspection": ep.introspection, "endSession": ep.endSession, "jwks": ep.jwks,
	}
}

// a. Unset or exactly "" — every endpoint is today's, all from ServerURL.
func TestFrontendURLUnsetOrEmptyKeepsEveryEndpoint(t *testing.T) {
	const issuer = "https://kc.example.com/realms/my%20realm"
	const base = issuer + "/protocol/openid-connect"
	want := map[string]string{
		"issuer": issuer, "token": base + "/token", "authorization": base + "/auth",
		"introspection": base + "/token/introspect", "endSession": base + "/logout", "jwks": base + "/certs",
	}
	for _, cfg := range []Config{
		{ServerURL: "HTTPS://kc.example.com:443/", Realm: "my realm", ClientID: "app"},
		{ServerURL: "HTTPS://kc.example.com:443/", Realm: "my realm", ClientID: "app", FrontendURL: ""},
	} {
		c, err := New(cfg)
		if err != nil {
			t.Fatalf("New: %v", err)
		}
		if c.cfg.FrontendURL != "" {
			t.Errorf("an unset FrontendURL must stay empty, got %q", c.cfg.FrontendURL)
		}
		got := frontendURLEndpoints(c.Auth.ep)
		for k, w := range want {
			if got[k] != w {
				t.Errorf("%s = %q, want %q", k, got[k], w)
			}
		}
		if c.Auth.val.opts.issuer != issuer || c.Auth.val.opts.jwksURI != base+"/certs" {
			t.Errorf("validator issuer %q jwks %q, want %q %q", c.Auth.val.opts.issuer, c.Auth.val.opts.jwksURI, issuer, base+"/certs")
		}
	}
}

// b. Set — issuer and authorization from the canonical FrontendURL; token, introspection, end-session and JWKS from
// ServerURL. Different hosts, and a realm that needs encoding.
func TestFrontendURLSplitsIssuerAndAuthorizationFromBackChannel(t *testing.T) {
	c, err := New(Config{
		ServerURL: "http://localhost:18480", FrontendURL: "HTTP://kc-public.example:018481/",
		Realm: "my realm", ClientID: "app",
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	const front = "http://kc-public.example:18481/realms/my%20realm"
	const back = "http://localhost:18480/realms/my%20realm/protocol/openid-connect"
	want := map[string]string{
		"issuer": front, "authorization": front + "/protocol/openid-connect/auth",
		"token": back + "/token", "introspection": back + "/token/introspect", "endSession": back + "/logout",
		"jwks": back + "/certs",
	}
	got := frontendURLEndpoints(c.Auth.ep)
	for k, w := range want {
		if got[k] != w {
			t.Errorf("%s = %q, want %q", k, got[k], w)
		}
	}
	if c.Auth.val.opts.issuer != front {
		t.Errorf("validator issuer %q, want %q", c.Auth.val.opts.issuer, front)
	}
	if c.Auth.val.opts.jwksURI != back+"/certs" {
		t.Errorf("validator jwks %q, want %q", c.Auth.val.opts.jwksURI, back+"/certs")
	}
}

// c. Set — the authorization request URL the SDK returns for the browser starts at the frontend authorization endpoint.
func TestFrontendURLAuthorizationRequestStartsAtFrontend(t *testing.T) {
	c, err := New(Config{
		ServerURL: "http://localhost:18480", FrontendURL: "https://Public.Example", Realm: "my realm", ClientID: "app",
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	const want = "https://Public.Example/realms/my%20realm/protocol/openid-connect/auth?"
	req, err := c.Auth.BuildAuthorizationRequest("https://app.example/cb")
	if err != nil {
		t.Fatalf("BuildAuthorizationRequest: %v", err)
	}
	if !strings.HasPrefix(req.URL, want) {
		t.Errorf("authorization URL %q does not start with %q", req.URL, want)
	}
	// The deprecated builder follows FrontendURL too.
	if u := c.Auth.CreateAuthorizationRequest("https://app.example/cb").URL; !strings.HasPrefix(u, want) {
		t.Errorf("CreateAuthorizationRequest URL %q does not start with %q", u, want)
	}
}

// frontendURLIDToken signs an id_token for client "app" with the stub's key.
func frontendURLIDToken(t *testing.T, s *realmIssuerSegmentStub, iss string) string {
	t.Helper()
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: s.priv},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatal(err)
	}
	cl := jwt.Claims{Subject: "u1", Issuer: iss, Audience: jwt.Audience{"app"},
		Expiry: jwt.NewNumericDate(time.Now().Add(5 * time.Minute)), IssuedAt: jwt.NewNumericDate(time.Now())}
	tok, err := jwt.Signed(sig).Claims(cl).Claims(map[string]any{"typ": "ID", "azp": "app"}).Serialize()
	if err != nil {
		t.Fatal(err)
	}
	return tok
}

// frontendURLClient is the stub's client with FrontendURL set to a host nothing listens on.
func frontendURLClient(t *testing.T, s *realmIssuerSegmentStub) *Client {
	t.Helper()
	c, err := New(Config{
		ServerURL: s.srv.URL, FrontendURL: "http://kc-public.invalid:18481", Realm: "my realm",
		ClientID: "app", ClientSecret: "s",
	})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

// d. Set — exactly one issuer: a correctly signed access token or id_token whose `iss` is the frontend issuer is
// accepted; the same token with the ServerURL-derived issuer is refused as an issuer mismatch (no fallback).
func TestFrontendURLValidatorAcceptsOnlyTheFrontendIssuer(t *testing.T) {
	s := newRealmIssuerSegmentStub(t, "my%20realm")
	c := frontendURLClient(t, s)
	const front = "http://kc-public.invalid:18481/realms/my%20realm"
	back := s.srv.URL + "/realms/my%20realm"
	ctx := context.Background()
	if _, err := c.Auth.Validate(ctx, s.sign(t, front)); err != nil {
		t.Fatalf("an access token whose iss is the frontend issuer was refused: %v", err)
	}
	if _, err := c.Auth.ValidateIDToken(ctx, frontendURLIDToken(t, s, front)); err != nil {
		t.Fatalf("an id_token whose iss is the frontend issuer was refused: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, s.sign(t, back)); !errors.Is(err, jwt.ErrInvalidIssuer) {
		t.Fatalf("an access token whose iss is the ServerURL issuer must be refused as an issuer mismatch, got %v", err)
	}
	if _, err := c.Auth.ValidateIDToken(ctx, frontendURLIDToken(t, s, back)); !errors.Is(err, jwt.ErrInvalidIssuer) {
		t.Fatalf("an id_token whose iss is the ServerURL issuer must be refused as an issuer mismatch, got %v", err)
	}
}

// e. Set — the JWKS fetch, a token grant, introspection and the back-channel logout all reach the ServerURL host (the
// frontend host does not resolve, so a request sent there could not have been recorded by the stub).
func TestFrontendURLBackChannelRequestsGoToServerURL(t *testing.T) {
	s := newRealmIssuerSegmentStub(t, "my%20realm")
	c := frontendURLClient(t, s)
	ctx := context.Background()
	if _, err := c.Auth.ClientCredentialsToken(ctx); err != nil {
		t.Fatalf("client credentials: %v — the server saw %q", err, s.requests())
	}
	if _, err := c.Auth.Validate(ctx, s.sign(t, "http://kc-public.invalid:18481/realms/my%20realm")); err != nil {
		t.Fatalf("validate: %v — the server saw %q", err, s.requests())
	}
	// The stub answers these two with 404 — only the request target matters here.
	_, _ = c.Auth.Introspect(ctx, "tok")
	_ = c.Auth.Logout(ctx, "rt")
	const base = "/realms/my%20realm/protocol/openid-connect"
	want := []string{base + "/token", base + "/certs", base + "/token/introspect", base + "/logout"}
	if seen := s.requests(); !slices.Equal(seen, want) {
		t.Fatalf("the ServerURL host must see exactly %q, saw %q", want, seen)
	}
}

// frontendURLNoToken is a TokenProvider the config check must stop NewAdminClient from ever calling.
type frontendURLNoToken struct{}

func (frontendURLNoToken) Token(context.Context) (string, error) {
	return "", errors.New("the config check must refuse before the provider is asked")
}

// f. An invalid FrontendURL is refused by the ServerURL rule — same reason, the FrontendURL field name, a *ConfigError
// that never quotes the input — at New and at NewAdminClient; a valid one is stored in the ServerURL canonical form.
func TestFrontendURLConfigRefusalsAndCanonicalForm(t *testing.T) {
	refuse := append(slices.Clone(serverURLRefuse), "ftp://x", "https://user@x", "https://x?q")
	for _, in := range append(refuse, " ") {
		// The ServerURL refusal of the same input names the reason; a blank ServerURL is "missing" before the rule
		// runs, while a blank FrontendURL is set (only exactly "" is unset) and the rule refuses its space.
		reason := "contains a control or space character"
		if in != " " {
			_, serr := New(Config{ServerURL: in, Realm: "r", ClientID: "c"})
			reason = strings.TrimPrefix(serr.Error(), serverURLPrefix)
		}
		_, err := New(Config{ServerURL: "https://kc.example.com", FrontendURL: in, Realm: "r", ClientID: "c"})
		var ce *ConfigError
		if !errors.As(err, &ce) {
			t.Errorf("FrontendURL %q: want *ConfigError, got %T: %v", in, err, err)
			continue
		}
		if err.Error() != frontendURLPrefix+reason {
			t.Errorf("FrontendURL %q: want %q, got %q", in, frontendURLPrefix+reason, err.Error())
		}
		if strings.TrimSpace(in) != "" && strings.Contains(err.Error(), in) {
			t.Errorf("FrontendURL %q: message quotes the input: %q", in, err.Error())
		}
		_, aerr := NewAdminClient(context.Background(), Config{ServerURL: "https://kc.example.com", FrontendURL: in, Realm: "r"},
			frontendURLNoToken{})
		if aerr == nil || aerr.Error() != err.Error() {
			t.Errorf("FrontendURL %q: NewAdminClient want %q, got %v", in, err.Error(), aerr)
		}
	}
	for _, v := range serverURLCanonical {
		c, err := New(Config{ServerURL: "http://localhost:18480", FrontendURL: v.in, Realm: "r", ClientID: "c"})
		if err != nil {
			t.Errorf("FrontendURL %q: want accepted, got %v", v.in, err)
			continue
		}
		if got := c.Auth.ep.issuer; got != v.issuer {
			t.Errorf("FrontendURL %q: issuer %q, want %q", v.in, got, v.issuer)
		}
		if want := strings.TrimSuffix(v.issuer, "/realms/r"); c.cfg.FrontendURL != want {
			t.Errorf("FrontendURL %q: stored %q, want %q", v.in, c.cfg.FrontendURL, want)
		}
	}
	c, err := New(Config{ServerURL: "http://localhost:18480", FrontendURL: "HTTPS://Public.Example:443/", Realm: "r", ClientID: "c"})
	if err != nil {
		t.Fatal(err)
	}
	if c.cfg.FrontendURL != "https://Public.Example" {
		t.Errorf("stored FrontendURL %q, want %q", c.cfg.FrontendURL, "https://Public.Example")
	}
}
