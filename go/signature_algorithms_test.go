package keycloak

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// sigAlgKey returns a fresh signing key for alg and its public half for the JWKS.
func sigAlgKey(t *testing.T, alg jose.SignatureAlgorithm) (crypto.Signer, any) {
	t.Helper()
	switch alg {
	case jose.ES256, jose.ES384, jose.ES512:
		curve := map[jose.SignatureAlgorithm]elliptic.Curve{
			jose.ES256: elliptic.P256(), jose.ES384: elliptic.P384(), jose.ES512: elliptic.P521()}[alg]
		k, err := ecdsa.GenerateKey(curve, rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k, &k.PublicKey
	case jose.EdDSA:
		pub, k, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k, pub
	default:
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			t.Fatal(err)
		}
		return k, &k.PublicKey
	}
}

// The set Config accepts is the set the validator verifies: every member signs a real access token whose JWKS key the
// validator fetches and verifies (a member it could not verify would be accepted and then fail every token — the defect
// this set closes).
func TestUnsupportedSignatureAlgorithmSetEveryMemberVerifies(t *testing.T) {
	for _, alg := range verifiableSignatureAlgorithms {
		priv, pub := sigAlgKey(t, alg)
		set, err := json.Marshal(jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: pub, KeyID: "k1", Algorithm: string(alg), Use: "sig"}}})
		if err != nil {
			t.Fatal(err)
		}
		cfg := Config{ServerURL: "https://kc.example.com", Realm: "test", ClientID: "my-client",
			SignatureAlgorithms: []string{string(alg)}}
		if err := cfg.validate(); err != nil {
			t.Fatalf("%s: config refused a member of the set: %v", alg, err)
		}
		v := newValidator(validatorOptions{jwksURI: serveJWKS(t, string(set)).URL, issuer: testISS, audience: "my-client",
			allowedAlgs: cfg.withDefaults().signatureAlgorithms(), clockSkewSec: 30, minRefetch: time.Minute})
		signer, err := jose.NewSigner(jose.SigningKey{Algorithm: alg, Key: priv},
			(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
		if err != nil {
			t.Fatalf("%s signer: %v", alg, err)
		}
		tok, err := jwt.Signed(signer).Claims(claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))).
			Claims(map[string]any{"typ": "Bearer"}).Serialize()
		if err != nil {
			t.Fatal(err)
		}
		if _, err := v.Validate(context.Background(), tok); err != nil {
			t.Fatalf("%s is in the set but its token does not verify: %v", alg, err)
		}
	}
}
