package keycloak

import (
	"bytes"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"log/slog"
	"net/url"
	"slices"
	"strings"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// PrivateKeyJWT is private_key_jwt client authentication (OIDC Core §9, RFC 7523 §2.2; Keycloak's "Signed JWT" client
// authenticator): every request that identifies the client carries a JWT the SDK signs with this private key, as the form
// fields client_assertion_type and client_assertion, and no Authorization header or client_secret. A new assertion is
// signed for each request (iss = sub = ClientID, aud = the realm issuer the validator expects, a random jti, iat = now,
// exp = iat + 60 s); none is cached or reused.
//
// New (and NewAdminClient) check it and refuse a value that fails with a *ConfigError that never quotes the key: the
// Algorithm must be on the allowlist, the PEM exactly one unencrypted PKCS#8 private key block
// ("-----BEGIN PRIVATE KEY-----", nothing else but surrounding whitespace) of the algorithm's type (RSA for RS*/PS*, at
// least 2048 bits; EC P-256/P-384 for ES256/ES384), and ClientSecret must be empty. The client then holds the parsed
// key, not the PEM. String, GoString, Format, LogValue and MarshalJSON show the method, Algorithm and KeyID, never the
// key.
type PrivateKeyJWT struct {
	// PrivateKeyPEM is the client's private key as unencrypted PKCS#8 PEM (convert with: openssl pkcs8 -topk8 -nocrypt).
	PrivateKeyPEM string
	// Algorithm is the JWS algorithm: RS256 (the default when ""), RS384, RS512, PS256, PS384, PS512, ES256 or ES384 —
	// exact case. It must match the client's "token.endpoint.auth.signing.alg" when Keycloak pins one.
	Algorithm string
	// KeyID is the JWS header kid; "" sends none. Keycloak refuses a kid that names none of the client's keys.
	KeyID string
}

func (PrivateKeyJWT) clientAuthenticationMethod() string { return methodPrivateKeyJWT }

// String names the algorithm and key id and masks the key.
func (p PrivateKeyJWT) String() string {
	return fmt.Sprintf("PrivateKeyJWT{Algorithm:%q, KeyID:%q, PrivateKeyPEM:%s}", p.Algorithm, p.KeyID, mask(p.PrivateKeyPEM))
}

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (p PrivateKeyJWT) GoString() string { return p.String() }

// Format keeps the non-string verbs (%d %b %e …) off the key — see formatMasked.
func (p PrivateKeyJWT) Format(f fmt.State, verb rune) { formatMasked(f, verb, p, p.String()) }

// LogValue is the `log/slog` masking hook — JSONHandler would otherwise serialise the fields, the key included.
func (p PrivateKeyJWT) LogValue() slog.Value { return slog.StringValue(p.String()) }

// MarshalJSON writes the method, the algorithm and the key id (when set), never the key.
func (p PrivateKeyJWT) MarshalJSON() ([]byte, error) {
	return json.Marshal(struct {
		Method    string `json:"method"`
		Algorithm string `json:"algorithm"`
		KeyID     string `json:"keyId,omitempty"`
	}{methodPrivateKeyJWT, p.Algorithm, p.KeyID})
}

// methodPrivateKeyJWT is PrivateKeyJWT's method name (the OAuth registry's token_endpoint_auth_method).
const methodPrivateKeyJWT = "private_key_jwt"

// clientAssertionType is RFC 7523 §2.2's client_assertion_type.
const clientAssertionType = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"

// clientAssertionLifetime is exp − iat of every assertion.
const clientAssertionLifetime int64 = 60

// privateKeyJWTAlgorithms is the allowlist, in the order the refusal names it.
// ES512 is not on it in any of the nine SDKs (one of them cannot sign P-521 without a new dependency); adding it later
// does not break anyone.
var privateKeyJWTAlgorithms = []string{"RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384"}

// privateKeyJWTCurves is the curve each ES algorithm signs with.
var privateKeyJWTCurves = map[string]elliptic.Curve{"ES256": elliptic.P256(), "ES384": elliptic.P384()}

const (
	msgPrivateKeyJWTAlgorithm = "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384"
	msgPrivateKeyJWTKey       = "private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)"
	msgPrivateKeyJWTRSABits   = "private_key_jwt RSA key must be at least 2048 bits"
	msgPrivateKeyJWTSigning   = "private_key_jwt client assertion could not be signed"
)

// assertionKey is a checked PrivateKeyJWT: the parsed key, the resolved algorithm and the key id. New keeps it in
// Config.assertionKey; every assertion is signed from it.
type assertionKey struct {
	key   crypto.Signer // *rsa.PrivateKey or *ecdsa.PrivateKey
	alg   jose.SignatureAlgorithm
	keyID string
}

// String names the algorithm and key id and masks the key.
func (k assertionKey) String() string {
	return fmt.Sprintf("assertionKey{alg:%q, keyID:%q, key:***}", k.alg, k.keyID)
}

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (k assertionKey) GoString() string { return k.String() }

// Format keeps the non-string verbs (%d %b %e …) off the key — see formatMasked.
func (k assertionKey) Format(f fmt.State, verb rune) { formatMasked(f, verb, k, k.String()) }

// LogValue is the `log/slog` masking hook.
func (k assertionKey) LogValue() slog.Value { return slog.StringValue(k.String()) }

// check applies the rules in order — algorithm, PEM form, key type, RSA size — and returns the parsed key. A refusal is a
// *ConfigError with a fixed message: nothing of the input is quoted (the algorithm named in a mismatch is an allowlist
// value).
func (p PrivateKeyJWT) check() (*assertionKey, error) {
	alg := p.Algorithm
	if alg == "" {
		alg = "RS256"
	}
	if !slices.Contains(privateKeyJWTAlgorithms, alg) {
		return nil, &ConfigError{Msg: msgPrivateKeyJWTAlgorithm}
	}
	key, err := parsePrivateKeyJWTKey(p.PrivateKeyPEM)
	if err != nil {
		return nil, err
	}
	mismatch := &ConfigError{Msg: "private_key_jwt key does not match algorithm " + alg}
	var signer crypto.Signer
	switch k := key.(type) {
	case *rsa.PrivateKey:
		if alg[0] == 'E' {
			return nil, mismatch
		}
		if k.N.BitLen() < 2048 {
			return nil, &ConfigError{Msg: msgPrivateKeyJWTRSABits}
		}
		signer = k
	case *ecdsa.PrivateKey:
		if want := privateKeyJWTCurves[alg]; want == nil || k.Curve != want {
			return nil, mismatch // P-521 included: ES512 is not on the allowlist
		}
		signer = k
	default: // a PKCS#8 key of another family (Ed25519, X25519 …): no allowlist algorithm signs with it
		return nil, mismatch
	}
	return &assertionKey{key: signer, alg: jose.SignatureAlgorithm(alg), keyID: p.KeyID}, nil
}

// pemPrivateKeyBegin is the one PEM header PrivateKeyJWT accepts.
const pemPrivateKeyBegin = "-----BEGIN PRIVATE KEY-----"

// parsePrivateKeyJWTKey reads exactly one form: after trimming leading and trailing whitespace, the input is one PEM block
// of type "PRIVATE KEY" with no headers (an encrypted legacy PEM carries Proc-Type/DEK-Info) holding PKCS#8 DER, and
// nothing else. pem.Decode skips text before a block and leaves what follows it in rest, so both are checked here: text
// before or after the block and a second block are refused, like PKCS#1 "RSA PRIVATE KEY", SEC1 "EC PRIVATE KEY",
// "ENCRYPTED PRIVATE KEY", public keys and certificates — with one message; the parser's own error (which may describe the
// input) is dropped. It returns the parsed key whatever its family — check matches it against the algorithm.
func parsePrivateKeyJWTKey(pemText string) (any, error) {
	refused := &ConfigError{Msg: msgPrivateKeyJWTKey}
	trimmed := strings.TrimSpace(pemText)
	if !strings.HasPrefix(trimmed, pemPrivateKeyBegin) {
		return nil, refused
	}
	block, rest := pem.Decode([]byte(trimmed))
	if block == nil || block.Type != "PRIVATE KEY" || len(block.Headers) != 0 || len(bytes.TrimSpace(rest)) != 0 {
		return nil, refused
	}
	key, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, refused
	}
	return key, nil
}

// assertion signs a fresh client assertion for clientID, audienced at the realm issuer. A failure (unreachable after
// check) is an *AuthError that quotes nothing.
func (k *assertionKey) assertion(clientID, issuer string) (string, error) {
	opts := &jose.SignerOptions{}
	if k.keyID != "" {
		opts = opts.WithHeader(jose.HeaderKey("kid"), k.keyID)
	}
	signer, err := jose.NewSigner(jose.SigningKey{Algorithm: k.alg, Key: k.key}, opts)
	var signed string
	if err == nil {
		iat := time.Now().Unix()
		// aud is one string: Keycloak 26.6 refuses an array of two ("Multiple audiences not allowed").
		signed, err = jwt.Signed(signer).Claims(map[string]any{
			"iss": clientID, "sub": clientID, "aud": issuer, "jti": newJTI(),
			"iat": iat, "exp": iat + clientAssertionLifetime,
		}).Serialize()
	}
	if err != nil {
		return "", &AuthError{Msg: msgPrivateKeyJWTSigning}
	}
	return signed, nil
}

// params is the two form fields a request carries — nil, nil without a key (the other modes).
func (k *assertionKey) params(clientID, issuer string) (url.Values, error) {
	if k == nil {
		return nil, nil
	}
	a, err := k.assertion(clientID, issuer)
	if err != nil {
		return nil, err
	}
	return url.Values{"client_assertion_type": {clientAssertionType}, "client_assertion": {a}}, nil
}

// newJTI is a random UUIDv4 (122 random bits) as text — Keycloak refuses a jti it has seen.
func newJTI() string {
	var b [16]byte
	_, _ = rand.Read(b[:]) // crypto/rand.Read never fails (Go 1.24+: it crashes the program instead)
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}
