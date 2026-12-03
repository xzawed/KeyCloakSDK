package keycloak

// The configured read timeout reaches the JWKS fetch (registry configured-timeout-not-propagated). New builds the
// validator's HTTP client from Config.ReadTimeout (client.go → config.go httpClient); without that pass-through the
// fetch runs on a client with no timeout at all. Before this test the unit suite stayed green with that line dropped
// (scripts/probe.sh SILENT, 2026-12-04). Measured through New → Auth.Validate (2026-12-04): 1,000 ms as wired; with
// the pass-through dropped (ReadTimeout 0 for the validator only) it returned only when the server let go of the
// connection — 10,001 ms against the 10 s hold below, i.e. the hold time.

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"errors"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

func TestJwksReadTimeout_ConfiguredValueReachesFetch(t *testing.T) {
	// The JWKS request is accepted and answered with nothing for 10 s. ciSilent holds 20 s and cannot be let go
	// early, so this reply waits on release, which t.Cleanup closes — the held connection does not outlive the test.
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	silent := func(net.Conn, *atomic.Int64) bool {
		select {
		case <-time.After(10 * time.Second):
		case <-release:
		}
		return false
	}
	s := newRBServer(t, nil, func(_, path string) rbReply {
		if strings.HasSuffix(path, "/protocol/openid-connect/certs") {
			return silent
		}
		return rbExact("404 Not Found", rbTyped, `{"error":"not_found"}`) // Validate needs no other endpoint
	})
	c, err := New(Config{ServerURL: s.url("http"), Realm: "r", ClientID: "c", ConnectTimeout: 5000, ReadTimeout: 1000})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })

	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: key},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatal(err)
	}
	token, err := jwt.Signed(sig).Claims(jwt.Claims{Subject: "u", Issuer: s.url("http") + "/realms/r",
		Audience: jwt.Audience{"c"}, Expiry: jwt.NewNumericDate(time.Now().Add(5 * time.Minute))}).
		Claims(map[string]any{"typ": "Bearer"}).Serialize()
	if err != nil {
		t.Fatal(err)
	}

	start := time.Now()
	_, err = c.Auth.Validate(context.Background(), token)
	took := time.Since(start)

	// Every library default lies outside [800, 4000] ms (net/http: no timeout — only the 10 s hold ends the call),
	// so a dropped pass-through fails here.
	if err == nil {
		t.Fatalf("Validate must fail against a JWKS endpoint that never answers (took %d ms)", took.Milliseconds())
	}
	var tve *TokenValidationError
	if !errors.As(err, &tve) {
		t.Errorf("want *TokenValidationError, got %T: %v", err, err)
	}
	if took < 800*time.Millisecond || took > 4*time.Second {
		t.Errorf("Validate must fail at the configured 1,000 ms read timeout, within [800, 4000] ms — took %d ms (%v)",
			took.Milliseconds(), err)
	}
}
