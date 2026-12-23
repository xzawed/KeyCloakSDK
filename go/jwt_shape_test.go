package keycloak

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
)

// The shape of a token the realm key really signed (registry jwt-signed-token-divergences): a `crit` header is refused
// whatever it names (RFC 7515 §4.1.11), exp is a finite JSON number, iss a string, the payload an object.
func TestJWTShape(t *testing.T) {
	priv, _ := rsa.GenerateKey(rand.Reader, 2048)
	set := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: &priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"}}}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _ = json.NewEncoder(w).Encode(set) }))
	t.Cleanup(srv.Close)
	v := newValidator(validatorOptions{
		jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Millisecond,
	})
	validate := func(header, payload string) error {
		b64 := base64.RawURLEncoding.EncodeToString
		input := b64([]byte(header)) + "." + b64([]byte(payload))
		sum := sha256.Sum256([]byte(input))
		sig, err := rsa.SignPKCS1v15(rand.Reader, priv, crypto.SHA256, sum[:])
		if err != nil {
			t.Fatal(err)
		}
		_, err = v.Validate(context.Background(), input+"."+b64(sig))
		return err
	}
	future := fmt.Sprint(time.Now().Unix() + 300)
	const plain = `{"alg":"RS256","kid":"k1"}`
	iss := `"` + testISS + `"`
	body := func(iss, exp string) string {
		return fmt.Sprintf(`{"iss":%s,"aud":"my-client","sub":"u","typ":"Bearer","exp":%s}`, iss, exp)
	}
	for _, exp := range []string{future, future + ".5"} {
		if err := validate(plain, body(iss, exp)); err != nil {
			t.Fatalf("control exp %s: %v", exp, err)
		}
	}
	type token struct{ header, payload string }
	cases := map[string]token{"iss array": {plain, body("["+iss+"]", future)}}
	for _, crit := range []string{`["exp"]`, `["b64"]`, `["b64"],"b64":true`, `["b64"],"b64":false`, `[]`, `["x\r\nforged"]`} {
		cases["crit "+crit] = token{`{"alg":"RS256","kid":"k1","crit":` + crit + `}`, body(iss, future)}
	}
	for _, exp := range []string{"1e400", "-1e400", `"9999999999"`, "true", "[9999999999]"} {
		cases["exp "+exp] = token{plain, body(iss, exp)}
	}
	for _, payload := range []string{"7", `"text"`, "null", "[]"} {
		cases["payload "+payload] = token{plain, payload}
	}
	for name, c := range cases {
		var tve *TokenValidationError
		if err := validate(c.header, c.payload); !errors.As(err, &tve) {
			t.Errorf("%s: want *TokenValidationError, got %v", name, err)
		}
	}
}
