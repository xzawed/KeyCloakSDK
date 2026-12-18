package keycloak

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// A header with no kid, or an empty one, is refused before the key lookup and any JWKS request, with the unknown kid's error (registry
// kid-missing-divergent): Keycloak writes a kid on every token, and a refetch cannot add one to a header. Before, a
// JWKS key without a kid of its own matched the token's empty kid and the token was accepted.
func TestKidMissingIsRefusedBeforeAnyJWKSRequest(t *testing.T) {
	priv, _ := rsa.GenerateKey(rand.Reader, 2048)
	for _, keyKid := range []string{"k1", ""} { // a JWKS key with a kid, and one without
		for _, empty := range []bool{false, true} { // no kid in the header, and "kid":""
			t.Run(fmt.Sprintf("jwks key kid %q header kid empty %v", keyKid, empty), func(t *testing.T) {
				var fetches int32
				set := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: &priv.PublicKey, KeyID: keyKid, Algorithm: "RS256", Use: "sig"}}}
				srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
					atomic.AddInt32(&fetches, 1)
					_ = json.NewEncoder(w).Encode(set)
				}))
				t.Cleanup(srv.Close)
				v := newValidator(validatorOptions{
					jwksURI: srv.URL, issuer: testISS, audience: "my-client",
					allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Millisecond,
				})
				opts := (&jose.SignerOptions{}).WithType("JWT")
				if empty {
					opts = opts.WithHeader(jose.HeaderKey("kid"), "")
				}
				sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: priv}, opts)
				if err != nil {
					t.Fatalf("signer: %v", err)
				}
				tok, err := jwt.Signed(sig).Claims(claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))).
					Claims(map[string]any{"typ": "Bearer"}).Serialize()
				if err != nil {
					t.Fatalf("serialize: %v", err)
				}
				if head, _ := base64.RawURLEncoding.DecodeString(strings.Split(tok, ".")[0]); empty != strings.Contains(string(head), `"kid":""`) {
					t.Fatalf("header %s: want an empty kid %v", head, empty)
				}
				_, err = v.Validate(context.Background(), tok)
				var tve *TokenValidationError
				if !errors.As(err, &tve) || tve.Msg != "key: unknown kid" || !errors.Is(err, errUnknownKid) {
					t.Fatalf("a header with no kid must be refused as an unknown kid, got %v", err)
				}
				if strings.Contains(err.Error(), tok) {
					t.Fatal("the refusal quotes the token")
				}
				if n := atomic.LoadInt32(&fetches); n != 0 {
					t.Fatalf("a header with no kid must not reach the JWKS, got /certs=%d", n)
				}
			})
		}
	}
}
