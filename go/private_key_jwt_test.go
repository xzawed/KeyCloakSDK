package keycloak

import (
	"context"
	"crypto"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"log/slog"
	"maps"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// private_key_jwt (RFC 7523 §2.2 / OIDC Core §9): the client authenticates with a JWT it signs with its own private key,
// sent as the form fields client_assertion_type and client_assertion. Measured on Keycloak 26.6 ("Signed JWT" client
// authenticator): aud must be one string (the realm issuer), iat may not be in the future by 20 s, a jti may not repeat,
// and a kid that names no uploaded key is refused — so every assertion is fresh, kid goes out only when set.
// Fixtures: testdata/pkjwt (scripts/test/gen-test-pkjwt.sh; "TESTING KEY" marker as testdata/tls).

const pkjwtAssertionType = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"

// pkjwtPEM reads one fixture with the marker swapped back to "PRIVATE KEY".
func pkjwtPEM(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile("testdata/pkjwt/" + name)
	if err != nil {
		t.Fatal(err)
	}
	return strings.ReplaceAll(string(b), "TESTING KEY", "PRIVATE KEY")
}

// pkjwtPub parses a SubjectPublicKeyInfo fixture.
func pkjwtPub(t *testing.T, name string) any {
	t.Helper()
	block, _ := pem.Decode([]byte(pkjwtPEM(t, name)))
	if block == nil {
		t.Fatalf("%s: no PEM block", name)
	}
	pub, err := x509.ParsePKIXPublicKey(block.Bytes)
	if err != nil {
		t.Fatal(err)
	}
	return pub
}

// pkjwtCanary is a line from the middle of the PEM body — distinctive to that key, unlike its first line.
func pkjwtCanary(t *testing.T, pemText string) string {
	t.Helper()
	lines := strings.Split(strings.ReplaceAll(pemText, "\r", ""), "\n")
	if len(lines) < 4 {
		t.Fatalf("PEM too short for a canary: %d lines", len(lines))
	}
	return lines[len(lines)/2]
}

func pkjwtClient(t *testing.T, p *clientAuthIdP, mode ClientAuthentication, frontend string) *Client {
	t.Helper()
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "test", ClientID: "app", FrontendURL: frontend,
		ClientAuthentication: mode})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

// pkjwtSites is every request that identifies the client: the auth lane's five and the admin lane's own grant.
func pkjwtSites() []string {
	sites := make([]string, 0, len(clientAuthCalls)+1)
	for _, tc := range clientAuthCalls {
		sites = append(sites, tc.site)
	}
	return append(sites, "admin:client_credentials")
}

// pkjwtRun sends the request recorded as site.
func pkjwtRun(ctx context.Context, t *testing.T, c *Client, site string) {
	t.Helper()
	if site == "admin:client_credentials" {
		// A fresh admin lane each time — Client.Admin caches its facade, whose provider caches the token.
		a, err := newAdminClient(ctx, c.cfg)
		if err != nil {
			t.Fatalf("admin self-grant: %v", err)
		}
		_ = a.Close()
		return
	}
	for _, tc := range clientAuthCalls {
		if tc.site == site {
			if err := tc.call(ctx, c.Auth); err != nil {
				t.Fatalf("%s: %v", site, err)
			}
			return
		}
	}
	t.Fatalf("unknown site %s", site)
}

// sentFor returns every request recorded for site, in order.
func (p *clientAuthIdP) sentFor(site string) []clientAuthSent {
	p.mu.Lock()
	defer p.mu.Unlock()
	var got []clientAuthSent
	for _, s := range p.sent {
		if s.site == site {
			got = append(got, s)
		}
	}
	return got
}

// assertPrivateKeyJWTShape: the two assertion fields once each, client_id absent or "app", no client_secret, no
// Authorization header. It returns the assertion.
func assertPrivateKeyJWTShape(t *testing.T, s clientAuthSent) string {
	t.Helper()
	if got := s.form["client_assertion_type"]; len(got) != 1 || got[0] != pkjwtAssertionType {
		t.Errorf("%s: client_assertion_type = %q, want [%s]", s.site, got, pkjwtAssertionType)
	}
	got := s.form["client_assertion"]
	if len(got) != 1 || got[0] == "" {
		t.Fatalf("%s: client_assertion = %q, want one assertion", s.site, got)
	}
	if id, ok := s.form["client_id"]; ok && (len(id) != 1 || id[0] != "app") {
		t.Errorf("%s: client_id = %q, want absent or [app]", s.site, id)
	}
	if v, ok := s.form["client_secret"]; ok {
		t.Errorf("%s: form carries client_secret %q, want no such key", s.site, v)
	}
	if s.authorization != "" {
		t.Errorf("%s: Authorization header %q, want none", s.site, s.authorization)
	}
	return got[0]
}

// verifyPrivateKeyJWTAssertion checks one assertion against the matching public key and returns its claims.
func verifyPrivateKeyJWTAssertion(t *testing.T, assertion string, pub any, alg, kid, issuer string) map[string]any {
	t.Helper()
	tok, err := jwt.ParseSigned(assertion, []jose.SignatureAlgorithm{jose.SignatureAlgorithm(alg)})
	if err != nil {
		t.Fatalf("parse assertion: %v", err)
	}
	h := tok.Headers[0]
	if h.Algorithm != alg {
		t.Errorf("alg %q, want %q", h.Algorithm, alg)
	}
	if h.KeyID != kid {
		t.Errorf("kid %q, want %q", h.KeyID, kid)
	}
	// The header members exactly: alg, and kid only when one is configured (no typ from the SDK).
	rawHeader, err := base64.RawURLEncoding.DecodeString(strings.Split(assertion, ".")[0])
	if err != nil {
		t.Fatal(err)
	}
	var header map[string]any
	if err := json.Unmarshal(rawHeader, &header); err != nil {
		t.Fatal(err)
	}
	wantHeader := []string{"alg"}
	if kid != "" {
		wantHeader = []string{"alg", "kid"}
	}
	if got := slices.Sorted(maps.Keys(header)); !slices.Equal(got, wantHeader) {
		t.Errorf("header members %v, want %v", got, wantHeader)
	}
	var claims map[string]any
	if err := tok.Claims(pub, &claims); err != nil {
		t.Fatalf("assertion does not verify with the matching public key: %v", err)
	}
	keys := slices.Sorted(maps.Keys(claims))
	if want := []string{"aud", "exp", "iat", "iss", "jti", "sub"}; !slices.Equal(keys, want) {
		t.Errorf("claims %v, want exactly %v", keys, want)
	}
	if claims["iss"] != "app" || claims["sub"] != "app" {
		t.Errorf("iss %v sub %v, want app", claims["iss"], claims["sub"])
	}
	if aud, ok := claims["aud"].(string); !ok || aud != issuer {
		t.Errorf("aud %#v, want the single string %q", claims["aud"], issuer)
	}
	iat, _ := claims["iat"].(float64)
	exp, _ := claims["exp"].(float64)
	if exp-iat != 60 || iat != float64(int64(iat)) {
		t.Errorf("iat %v exp %v, want integer seconds and exp - iat == 60", iat, exp)
	}
	if d := time.Now().Unix() - int64(iat); d < -5 || d > 5 {
		t.Errorf("iat %v is %d s from now", iat, d)
	}
	if jti, _ := claims["jti"].(string); jti == "" {
		t.Errorf("jti %#v, want a non-empty string", claims["jti"])
	}
	return claims
}

// T1 + T2 — every request that identifies the client carries a fresh, verifiable assertion and nothing else.
func TestPrivateKeyJWTEverySiteSendsAVerifiableAssertion(t *testing.T) {
	ctx := context.Background()
	key := pkjwtPEM(t, "rsa2048.pem")
	pub := pkjwtPub(t, "rsa2048-pub.pem")
	for _, mode := range []struct {
		name string
		m    ClientAuthentication
		kid  string
	}{
		{"value/no kid", PrivateKeyJWT{PrivateKeyPEM: key}, ""},
		{"pointer/kid", &PrivateKeyJWT{PrivateKeyPEM: key, Algorithm: "RS256", KeyID: "kid-1"}, "kid-1"},
	} {
		for _, site := range pkjwtSites() {
			t.Run(mode.name+"/"+site, func(t *testing.T) {
				p := newClientAuthIdP(t)
				c := pkjwtClient(t, p, mode.m, "")
				pkjwtRun(ctx, t, c, site)
				sent := p.sentFor(site)
				if len(sent) != 1 {
					t.Fatalf("%d request(s), want 1", len(sent))
				}
				a := assertPrivateKeyJWTShape(t, sent[0])
				verifyPrivateKeyJWTAssertion(t, a, pub, "RS256", mode.kid, p.srv.URL+"/realms/test")
			})
		}
	}
}

// T1 — the admin lane through Client.Admin (the path consumers take) carries the assertion, with no secret (T7).
func TestPrivateKeyJWTAdminWorksWithoutASecret(t *testing.T) {
	p := newClientAuthIdP(t)
	c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048.pem")}, "")
	a, err := c.Admin(context.Background())
	if err != nil || a == nil {
		t.Fatalf("Admin in private_key_jwt mode without a secret: %v", err)
	}
	assertPrivateKeyJWTShape(t, p.only(t, "admin:client_credentials"))
}

// T2 — with FrontendURL set, aud is the public issuer (what the validator expects for iss), while the request still goes
// to ServerURL.
func TestPrivateKeyJWTAudienceIsTheFrontendIssuer(t *testing.T) {
	ctx := context.Background()
	pub := pkjwtPub(t, "rsa2048-pub.pem")
	for _, site := range pkjwtSites() {
		t.Run(site, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048.pem")}, "https://login.example.com/auth/")
			pkjwtRun(ctx, t, c, site)
			a := assertPrivateKeyJWTShape(t, p.only(t, site))
			verifyPrivateKeyJWTAssertion(t, a, pub, "RS256", "", "https://login.example.com/auth/realms/test")
			if iss := oidcEndpoints(c.cfg).issuer; iss != "https://login.example.com/auth/realms/test" {
				t.Fatalf("validator issuer %q", iss)
			}
		})
	}
}

// T3 — two consecutive requests at each site carry different jti (an assertion is never cached or reused).
func TestPrivateKeyJWTFreshAssertionPerRequest(t *testing.T) {
	ctx := context.Background()
	pub := pkjwtPub(t, "rsa2048-pub.pem")
	for _, site := range pkjwtSites() {
		t.Run(site, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048.pem")}, "")
			pkjwtRun(ctx, t, c, site)
			pkjwtRun(ctx, t, c, site)
			sent := p.sentFor(site)
			if len(sent) != 2 {
				t.Fatalf("%d request(s), want 2", len(sent))
			}
			var jtis []any
			for _, s := range sent {
				claims := verifyPrivateKeyJWTAssertion(t, assertPrivateKeyJWTShape(t, s), pub, "RS256", "", p.srv.URL+"/realms/test")
				jtis = append(jtis, claims["jti"])
			}
			if jtis[0] == jtis[1] {
				t.Fatalf("both requests carried jti %v", jtis[0])
			}
		})
	}
}

// T6 — every allowed algorithm signs a verifiable assertion with a key of its type (ES256/P-256 and PS256 named by the
// brief; the rest of the allowlist alongside).
func TestPrivateKeyJWTAlgorithmsProduceVerifiableAssertions(t *testing.T) {
	ctx := context.Background()
	rsaPub := pkjwtPub(t, "rsa2048-pub.pem")
	ecPub := pkjwtPub(t, "ec-p256-pub.pem")
	ecKey := func(name string) any {
		k, err := parsePrivateKeyJWTKey(pkjwtPEM(t, name))
		if err != nil {
			t.Fatal(err)
		}
		return k.(crypto.Signer).Public()
	}
	for _, tc := range []struct {
		alg, file string
		pub       any
	}{
		{"RS256", "rsa2048.pem", rsaPub}, {"RS384", "rsa2048.pem", rsaPub}, {"RS512", "rsa2048.pem", rsaPub},
		{"PS256", "rsa2048.pem", rsaPub}, {"PS384", "rsa2048.pem", rsaPub}, {"PS512", "rsa2048.pem", rsaPub},
		{"ES256", "ec-p256.pem", ecPub}, {"ES384", "ec-p384.pem", ecKey("ec-p384.pem")},
	} {
		t.Run(tc.alg, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, tc.file), Algorithm: tc.alg, KeyID: "k"}, "")
			pkjwtRun(ctx, t, c, "token:client_credentials")
			a := assertPrivateKeyJWTShape(t, p.only(t, "token:client_credentials"))
			verifyPrivateKeyJWTAssertion(t, a, tc.pub, tc.alg, "k", p.srv.URL+"/realms/test")
		})
	}
}

// T4 — each validation rule, in order, by New and by NewAdminClient, with the exact message and no key material in it.
func TestPrivateKeyJWTValidationRules(t *testing.T) {
	const (
		algMsg  = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384"
		pemMsg  = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)"
		bitsMsg = "private_key_jwt RSA key must be at least 2048 bits"
	)
	rsa := pkjwtPEM(t, "rsa2048.pem")
	pub := pkjwtPEM(t, "rsa2048-pub.pem")
	cert := string(mtlsPEM(t, "client.pem"))
	withHeader := strings.Replace(rsa, "-----BEGIN PRIVATE KEY-----\n", "-----BEGIN PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\n\n", 1)
	if withHeader == rsa {
		withHeader = strings.Replace(rsa, "-----BEGIN PRIVATE KEY-----\r\n", "-----BEGIN PRIVATE KEY-----\r\nProc-Type: 4,ENCRYPTED\r\n\r\n", 1)
	}
	corrupt := strings.Replace(rsa, pkjwtCanary(t, rsa), strings.Repeat("A", len(pkjwtCanary(t, rsa))), 1)
	ec := pkjwtPEM(t, "ec-p256.pem")
	for _, tc := range []struct {
		name string
		m    PrivateKeyJWT
		want string
	}{
		{"lowercase alg", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: "rs256"}, algMsg},
		{"HS256", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: "HS256"}, algMsg},
		{"none", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: "none"}, algMsg},
		{"EdDSA", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: "EdDSA"}, algMsg},
		{"padded alg", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: " RS256"}, algMsg},
		{"ES512 (not on the allowlist)", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p521.pem"), Algorithm: "ES512"}, algMsg},
		{"order: bad alg and garbage PEM", PrivateKeyJWT{PrivateKeyPEM: "garbage", Algorithm: "HS256"}, algMsg},
		{"empty PEM", PrivateKeyJWT{}, pemMsg},
		{"garbage", PrivateKeyJWT{PrivateKeyPEM: "not a key"}, pemMsg},
		{"PKCS#1", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048-pkcs1.pem")}, pemMsg},
		{"encrypted PKCS#8", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048-encrypted.pem")}, pemMsg},
		{"PEM headers", PrivateKeyJWT{PrivateKeyPEM: withHeader}, pemMsg},
		{"corrupt body", PrivateKeyJWT{PrivateKeyPEM: corrupt}, pemMsg},
		{"public key", PrivateKeyJWT{PrivateKeyPEM: pub}, pemMsg},
		{"certificate", PrivateKeyJWT{PrivateKeyPEM: cert}, pemMsg},
		{"text before the block", PrivateKeyJWT{PrivateKeyPEM: "my key:\n" + rsa}, pemMsg},
		{"text after the block", PrivateKeyJWT{PrivateKeyPEM: rsa + "\ntrailing text\n"}, pemMsg},
		{"two blocks", PrivateKeyJWT{PrivateKeyPEM: rsa + "\n" + rsa}, pemMsg},
		{"key then a certificate", PrivateKeyJWT{PrivateKeyPEM: rsa + cert}, pemMsg},
		{"certificate then a key", PrivateKeyJWT{PrivateKeyPEM: cert + rsa}, pemMsg},
		{"two blocks ES256", PrivateKeyJWT{PrivateKeyPEM: ec + ec, Algorithm: "ES256"}, pemMsg},
		{"SEC1 EC", PrivateKeyJWT{PrivateKeyPEM: strings.Replace(string(mtlsPEM(t, "client-key.pem")),
			"PRIVATE KEY", "EC PRIVATE KEY", 2)}, pemMsg},
		{"RSA key for ES256", PrivateKeyJWT{PrivateKeyPEM: rsa, Algorithm: "ES256"}, "private_key_jwt key does not match algorithm ES256"},
		{"EC key for RS256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p256.pem")}, "private_key_jwt key does not match algorithm RS256"},
		{"EC key for PS384", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p256.pem"), Algorithm: "PS384"}, "private_key_jwt key does not match algorithm PS384"},
		{"P-384 for ES256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p384.pem"), Algorithm: "ES256"}, "private_key_jwt key does not match algorithm ES256"},
		{"P-256 for ES384", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p256.pem"), Algorithm: "ES384"}, "private_key_jwt key does not match algorithm ES384"},
		{"P-521 for ES256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p521.pem"), Algorithm: "ES256"}, "private_key_jwt key does not match algorithm ES256"},
		{"P-521 for ES384", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p521.pem"), Algorithm: "ES384"}, "private_key_jwt key does not match algorithm ES384"},
		{"P-521 for RS256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "ec-p521.pem")}, "private_key_jwt key does not match algorithm RS256"},
		{"order: 1024-bit RSA for ES256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa1024.pem"), Algorithm: "ES256"}, "private_key_jwt key does not match algorithm ES256"},
		{"1024-bit RSA", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa1024.pem")}, bitsMsg},
		{"1024-bit RSA PS256", PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa1024.pem"), Algorithm: "PS256"}, bitsMsg},
	} {
		t.Run(tc.name, func(t *testing.T) {
			check := func(how string, err error) {
				t.Helper()
				var ce *ConfigError
				if !errors.As(err, &ce) || ce.Msg != tc.want {
					t.Fatalf("%s: got %v, want *ConfigError %q", how, err, tc.want)
				}
				for _, line := range strings.Split(tc.m.PrivateKeyPEM, "\n") {
					if line = strings.TrimSpace(line); len(line) > 8 && strings.Contains(err.Error(), line) {
						t.Fatalf("%s: the message quotes the key input %q", how, line)
					}
				}
			}
			for _, m := range []ClientAuthentication{tc.m, &tc.m} {
				_, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: m})
				check(fmt.Sprintf("New(%T)", m), err)
				_, err = NewAdminClient(context.Background(), Config{ServerURL: "https://kc", Realm: "r", ClientAuthentication: m},
					staticToken("t"))
				check(fmt.Sprintf("NewAdminClient(%T)", m), err)
			}
		})
	}
}

// T4 — valid PKCS#8 keys of a family no allowlist algorithm signs with (Ed25519, X25519) fail the key-type rule, not the
// PEM rule.
func TestPrivateKeyJWTRefusesEd25519AndX25519Keys(t *testing.T) {
	pkcs8 := func(key any) string {
		der, err := x509.MarshalPKCS8PrivateKey(key)
		if err != nil {
			t.Fatal(err)
		}
		return string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))
	}
	_, ed, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	x, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ name, pem, alg, want string }{
		{"Ed25519", pkcs8(ed), "RS256", "private_key_jwt key does not match algorithm RS256"},
		{"Ed25519 ES256", pkcs8(ed), "ES256", "private_key_jwt key does not match algorithm ES256"},
		{"X25519", pkcs8(x), "", "private_key_jwt key does not match algorithm RS256"},
		{"X25519 ES384", pkcs8(x), "ES384", "private_key_jwt key does not match algorithm ES384"},
	} {
		_, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c",
			ClientAuthentication: PrivateKeyJWT{PrivateKeyPEM: tc.pem, Algorithm: tc.alg}})
		var ce *ConfigError
		if !errors.As(err, &ce) || ce.Msg != tc.want {
			t.Errorf("%s: got %v, want %q", tc.name, err, tc.want)
		}
	}
}

// An empty refresh token stays x/oauth2's refusal before any request (*AuthError, nothing sent) in private_key_jwt mode.
func TestPrivateKeyJWTEmptyRefreshTokenSendsNothing(t *testing.T) {
	p := newClientAuthIdP(t)
	c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048.pem")}, "")
	_, err := c.Auth.Refresh(context.Background(), "")
	var ae *AuthError
	if !errors.As(err, &ae) || len(p.sentFor("token:refresh_token")) != 0 {
		t.Fatalf("Refresh(\"\"): %v, %d request(s) — want *AuthError and none", err, len(p.sentFor("token:refresh_token")))
	}
}

// T4 — the accepted forms: every allowlist algorithm with a key of its type, "" meaning RS256, CRLF line endings, and
// whitespace (only) around the one block.
func TestPrivateKeyJWTValidKeysAreAccepted(t *testing.T) {
	rsa := pkjwtPEM(t, "rsa2048.pem")
	for _, m := range []PrivateKeyJWT{
		{PrivateKeyPEM: rsa}, {PrivateKeyPEM: rsa, Algorithm: "RS384"}, {PrivateKeyPEM: rsa, Algorithm: "PS512"},
		{PrivateKeyPEM: strings.ReplaceAll(strings.ReplaceAll(rsa, "\r\n", "\n"), "\n", "\r\n")},
		{PrivateKeyPEM: " \t\r\n\n" + rsa + "\n\n \t"}, {PrivateKeyPEM: strings.TrimSpace(rsa)},
		{PrivateKeyPEM: pkjwtPEM(t, "ec-p256.pem"), Algorithm: "ES256"},
		{PrivateKeyPEM: pkjwtPEM(t, "ec-p384.pem"), Algorithm: "ES384", KeyID: "k"},
	} {
		if _, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: m}); err != nil {
			t.Errorf("%v: %v", m, err)
		}
	}
}

// T4 — a secret with private_key_jwt is refused like slice 1's tls_client_auth, after the key rules; a typed nil
// *PrivateKeyJWT is refused rather than read as a mode.
func TestPrivateKeyJWTWithSecretIsConfigError(t *testing.T) {
	const secret = "S3cr3t-canary-value"
	const want = "ClientSecret must not be set when client authentication is private_key_jwt"
	key := pkjwtPEM(t, "rsa2048.pem")
	for _, m := range []ClientAuthentication{PrivateKeyJWT{PrivateKeyPEM: key}, &PrivateKeyJWT{PrivateKeyPEM: key}} {
		cfg := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientSecret: secret, ClientAuthentication: m}
		for how, err := range map[string]error{
			"New": func() error { _, err := New(cfg); return err }(),
			"NewAdminClient": func() error {
				_, err := NewAdminClient(context.Background(), cfg, staticToken("t"))
				return err
			}(),
		} {
			var ce *ConfigError
			if !errors.As(err, &ce) || ce.Msg != want || strings.Contains(err.Error(), secret) {
				t.Fatalf("%s(%T): got %v, want *ConfigError %q", how, m, err, want)
			}
		}
	}
	// The key rules come first: a bad key with a secret names the key.
	_, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientSecret: secret,
		ClientAuthentication: PrivateKeyJWT{PrivateKeyPEM: "x"}})
	var ce *ConfigError
	if !errors.As(err, &ce) || !strings.HasPrefix(ce.Msg, "private_key_jwt key must be") {
		t.Fatalf("bad key with a secret: got %v", err)
	}
	var nilMode *PrivateKeyJWT
	_, err = New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: nilMode})
	if !errors.As(err, &ce) || ce.Msg != "invalid config: ClientAuthentication must not be a nil pointer" {
		t.Fatalf("nil *PrivateKeyJWT: got %v", err)
	}
	if s := (Config{ClientID: "c", ClientAuthentication: nilMode}).String(); strings.Contains(s, "ClientAuthentication") {
		t.Fatalf("a nil *PrivateKeyJWT printed as a mode: %q", s)
	}
}

// The built client holds the parsed key, not the PEM: New swaps the configured value for one without the PEM.
func TestPrivateKeyJWTClientKeepsTheParsedKeyNotThePEM(t *testing.T) {
	key := pkjwtPEM(t, "rsa2048.pem")
	for _, m := range []ClientAuthentication{PrivateKeyJWT{PrivateKeyPEM: key, KeyID: "k"}, &PrivateKeyJWT{PrivateKeyPEM: key}} {
		c, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: m})
		if err != nil {
			t.Fatal(err)
		}
		for name, cfg := range map[string]Config{"Client": c.cfg, "Auth": c.Auth.cfg} {
			kept, ok := cfg.ClientAuthentication.(PrivateKeyJWT)
			if !ok || kept.PrivateKeyPEM != "" || kept.Algorithm != "RS256" || cfg.assertionKey == nil {
				t.Fatalf("%s: ClientAuthentication %#v (key %v), want PrivateKeyJWT without its PEM and a parsed key",
					name, cfg.ClientAuthentication, cfg.assertionKey != nil)
			}
			if cfg.clientAuthMethod() != "private_key_jwt" {
				t.Fatalf("%s: method %q", name, cfg.clientAuthMethod())
			}
		}
	}
	// The caller's value is not written to.
	m := &PrivateKeyJWT{PrivateKeyPEM: key}
	if _, err := New(Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: m}); err != nil || m.PrivateKeyPEM != key {
		t.Fatalf("New changed the caller's *PrivateKeyJWT (err %v)", err)
	}
}

// T5 — no string form of the config, the mode value or the client carries the PEM; the config names the method.
func TestPrivateKeyJWTMaskedInEveryDump(t *testing.T) {
	key := pkjwtPEM(t, "rsa2048.pem")
	canary := pkjwtCanary(t, key)
	mode := PrivateKeyJWT{PrivateKeyPEM: key, Algorithm: "PS256", KeyID: "kid-9"}
	cfg := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientAuthentication: mode}
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	outs := map[string]string{}
	for name, v := range map[string]any{"Config": cfg, "*Config": &cfg, "PrivateKeyJWT": mode, "*PrivateKeyJWT": &mode,
		"Client": c, "AuthClient": c.Auth, "assertionKey": c.cfg.assertionKey, "assertionKey(value)": *c.cfg.assertionKey} {
		for _, verb := range dumpVerbs {
			outs[name+" "+verb] = fmt.Sprintf(verb, v)
		}
		var text, js strings.Builder
		slog.New(slog.NewTextHandler(&text, nil)).Info("m", "v", v)
		slog.New(slog.NewJSONHandler(&js, nil)).Info("m", "v", v)
		outs[name+" slog.Text"], outs[name+" slog.JSON"] = text.String(), js.String()
	}
	for name, v := range map[string]any{"PrivateKeyJWT": mode, "*PrivateKeyJWT": &mode} {
		b, err := json.Marshal(v)
		if err != nil {
			t.Fatal(err)
		}
		outs[name+" json"] = string(b)
		if string(b) != `{"method":"private_key_jwt","algorithm":"PS256","keyId":"kid-9"}` {
			t.Errorf("%s json: %s", name, b)
		}
	}
	for how, out := range outs {
		if strings.Contains(out, canary) || strings.Contains(out, "PRIVATE KEY") {
			t.Errorf("%s: the PEM is printed: %.120q", how, out)
		}
	}
	for _, how := range []string{"Config %v", "Config %+v", "Config %#v", "Config %s", "Config slog.JSON", "Client %v"} {
		if !strings.Contains(outs[how], "ClientAuthentication:private_key_jwt") {
			t.Errorf("%s: %q does not name the method", how, outs[how])
		}
	}
	if got := mode.String(); got != `PrivateKeyJWT{Algorithm:"PS256", KeyID:"kid-9", PrivateKeyPEM:***}` {
		t.Errorf("String %q", got)
	}
	if b, _ := json.Marshal(PrivateKeyJWT{}); string(b) != `{"method":"private_key_jwt","algorithm":""}` {
		t.Errorf("json without a key id: %s", b)
	}
	if got := (PrivateKeyJWT{}).clientAuthenticationMethod(); got != "private_key_jwt" {
		t.Errorf("method %q", got)
	}
}

// A signing failure at request time (validation makes it unreachable; forced here) is an *AuthError that sends nothing
// and carries no key material — on the auth lane and on the admin self-grant.
func TestPrivateKeyJWTSigningFailureIsAuthError(t *testing.T) {
	ctx := context.Background()
	const want = "private_key_jwt client assertion could not be signed"
	for _, site := range pkjwtSites() {
		t.Run(site, func(t *testing.T) {
			p := newClientAuthIdP(t)
			c := pkjwtClient(t, p, PrivateKeyJWT{PrivateKeyPEM: pkjwtPEM(t, "rsa2048.pem")}, "")
			c.cfg.assertionKey.alg = "HS256" // the key is shared by Client.cfg and Auth.cfg
			var err error
			if site == "admin:client_credentials" {
				_, err = c.Admin(ctx)
			} else {
				for _, tc := range clientAuthCalls {
					if tc.site == site {
						err = tc.call(ctx, c.Auth)
					}
				}
			}
			var ae *AuthError
			if !errors.As(err, &ae) || ae.Msg != want {
				t.Fatalf("got %v, want *AuthError %q", err, want)
			}
			if n := len(p.sentFor(site)); n != 0 {
				t.Fatalf("%d request(s) sent after the signing failure", n)
			}
		})
	}
}

// The jti is a random UUIDv4 (122 random bits): version and variant bits set, distinct across calls.
func TestPrivateKeyJWTJTIIsUUIDv4(t *testing.T) {
	seen := map[string]bool{}
	for range 64 {
		id := newJTI()
		if len(id) != 36 || id[14] != '4' || !strings.ContainsRune("89ab", rune(id[19])) || strings.Count(id, "-") != 4 {
			t.Fatalf("jti %q is not UUIDv4 text", id)
		}
		if seen[id] {
			t.Fatalf("jti %q repeated", id)
		}
		seen[id] = true
	}
}
