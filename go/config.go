package keycloak

import (
	"crypto/tls"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	jose "github.com/go-jose/go-jose/v4"
)

// defaultJwksMinRefetchSecs is the single definition of the JWKS
// minimum-refetch default. It is a DoS-amplification cap, and all nine language
// SDKs are aligned on the same value — `scripts/test/test-security-defaults.sh`
// asserts that alignment across the nine and against the consumer docs.
//
// ⚠️ Do not restate this number anywhere else in the package. It used to be
// written twice with two different values (30 here, 60 in jwt.go's fallback);
// the fallback was unreachable from outside the package so nothing broke, but
// "one value, two literals" is exactly how the other languages' consumer-facing
// copies drifted (Ruby shipped 10.0 while its docs said 30).
const defaultJwksMinRefetchSecs int64 = 30

// Config is immutable SDK configuration. Build it as a struct literal and pass
// it to New, which validates it and fills defaults.
type Config struct {
	ServerURL    string
	Realm        string
	ClientID     string
	ClientSecret string
	Scopes       []string
	// SignatureAlgorithms pins the JWT signature algorithms accepted during
	// validation (default ["RS256"]). Set it for ES256/PS256-signed realms — a
	// hardcoded RS256 would reject every otherwise-valid token there. New refuses
	// a name it cannot verify with a JWKS key, exact case: RS256/384/512,
	// PS256/384/512, ES256/384/512 and EdDSA are accepted; none and HS* are not.
	SignatureAlgorithms []string
	ConnectTimeout      int64 // ms; default 10000
	ReadTimeout         int64 // ms; default 30000
	// ClockSkew is the exp/nbf tolerance (seconds; default 30). 0 means the
	// default (30 s); an explicit zero cannot be expressed before the next major.
	ClockSkew int64
	// JwksMinRefetch is the minimum interval (seconds; default 30) between JWKS
	// refetches triggered by an unresolved kid (key rotation) — a DoS-amplification
	// cap. A forged random kid cannot flood the IdP faster than this. 0 means the
	// default (30 s); an explicit zero cannot be expressed before the next major.
	JwksMinRefetch int64
	// ExpectedAudience is the value Validate looks for in the token's aud claim.
	// Unset, it defaults to ClientID (the previous behaviour). A stock realm does
	// not put the client id in a client-credentials token's aud unless an audience
	// mapper is configured, so set this to the API/resource name when the token is
	// audienced at a resource server instead. It does not apply to an id_token
	// (ValidateIDToken, and the one ExchangeCode checks), whose aud must contain
	// ClientID (OIDC Core §3.1.3.7).
	ExpectedAudience string
	// FrontendURL is the public URL browsers use and that Keycloak writes in a
	// token's iss claim (its hostname, or the realm's Frontend URL) when it
	// differs from ServerURL, the URL the SDK itself calls — for example a
	// Keycloak behind a proxy. When set, the expected issuer (for access tokens
	// and id_tokens) and the authorization URL come from it, while token,
	// introspection, logout, JWKS and admin requests still go to ServerURL; a
	// token whose iss is the ServerURL-derived issuer is then refused. Unset or
	// exactly "" means ServerURL. It is validated and canonicalised like
	// ServerURL, and a value that fails is refused by New with a *ConfigError.
	FrontendURL string
	// TLSConfig sets the trust anchors and the client identity (mTLS) for every
	// request the SDK sends: token grants, introspection, logout and userinfo, the
	// JWKS fetch, and the admin lane including its own client-credentials grant.
	// Set RootCAs to trust a private CA — it replaces the system roots — and
	// Certificates to present a client certificate. Nil keeps the default (system
	// roots, no client certificate). The SDK clones it (at New and again for each
	// transport it builds), so later changes to the value have no effect and the
	// SDK never writes to it. Certificate and hostname verification stay on:
	// InsecureSkipVerify true is refused by New and NewAdminClient with a
	// *ConfigError. The SDK still owns the rest of the transport (timeouts,
	// redirects refused, response caps). It is not printed by String.
	TLSConfig *tls.Config
	// ClientAuthentication selects how a confidential client authenticates to the token, introspection and logout
	// endpoints. Nil keeps the default: ClientSecret when one is set, and no client authentication (client_id only)
	// when none is. TLSClientAuth{} authenticates by the client's TLS certificate (RFC 8705 §2): ClientSecret must
	// then be empty (New refuses both with a *ConfigError), and the requests that need a confidential client — the
	// client-credentials grant and the admin lane's own grant included — go out without one. The certificate is
	// usually TLSConfig's, but it may be left unset there when a mesh or proxy presents it. PrivateKeyJWT{...}
	// authenticates with a JWT signed by the client's private key (private_key_jwt): ClientSecret must then be empty
	// as well, and New refuses a key or algorithm PrivateKeyJWT does not accept.
	ClientAuthentication ClientAuthentication

	// assertionKey is the parsed PrivateKeyJWT key New keeps (nil in the other modes); the built client signs every
	// client assertion from it and holds no PEM (withAssertionKey).
	assertionKey *assertionKey
}

// ClientAuthentication is the client authentication method Config.ClientAuthentication selects. It is sealed: the
// implementations are TLSClientAuth and PrivateKeyJWT (a value or a non-nil pointer of either).
type ClientAuthentication interface {
	clientAuthenticationMethod() string
}

// TLSClientAuth is RFC 8705 §2 tls_client_auth: the client authenticates by its TLS client certificate (Keycloak's
// "X509 Certificate" client authenticator), never by a secret. Every request that identifies the client sends
// client_id as a form field and no Authorization header or client_secret.
type TLSClientAuth struct{}

func (TLSClientAuth) clientAuthenticationMethod() string { return methodTLSClientAuth }

// methodTLSClientAuth is TLSClientAuth's method name (RFC 8705 §2, the OAuth registry's token_endpoint_auth_method).
const methodTLSClientAuth = "tls_client_auth"

// clientAuthMode is the configured mode with a pointer dereferenced: nil for the default, and nilPointer true for a typed
// nil pointer (which check refuses), so that no caller panics on it.
func (c Config) clientAuthMode() (mode ClientAuthentication, nilPointer bool) {
	switch m := c.ClientAuthentication.(type) {
	case *TLSClientAuth:
		if m == nil {
			return nil, true
		}
		return *m, false
	case *PrivateKeyJWT:
		if m == nil {
			return nil, true
		}
		return *m, false
	}
	return c.ClientAuthentication, false
}

// clientAuthMethod is the configured method's name, "" for the default (nil) and for a typed nil pointer.
func (c Config) clientAuthMethod() string {
	if m, _ := c.clientAuthMode(); m != nil {
		return m.clientAuthenticationMethod()
	}
	return ""
}

// secretlessConfidential reports whether the client authenticates without a secret (TLSClientAuth, PrivateKeyJWT): then
// no secret is required where the default mode requires one, and none is ever sent.
func (c Config) secretlessConfidential() bool { return c.clientAuthMethod() != "" }

func (c Config) validate() error { return c.check(true) }

// check is validate's body. NewAdminClient runs it with requireClientID false: the injected path needs no client id
// (the provider replaces client credentials), but it builds the same admin URLs from ServerURL and Realm.
func (c Config) check(requireClientID bool) error {
	_, err := c.checked(requireClientID)
	return err
}

// checked is check returning the parsed PrivateKeyJWT key (nil in the other modes) — New keeps it, so the key is
// parsed once, here, and never at request time.
func (c Config) checked(requireClientID bool) (*assertionKey, error) {
	if err := c.checkFields(requireClientID); err != nil {
		return nil, err
	}
	mode, nilPointer := c.clientAuthMode()
	if nilPointer {
		return nil, &ConfigError{Msg: "invalid config: ClientAuthentication must not be a nil pointer"}
	}
	var key *assertionKey
	if p, ok := mode.(PrivateKeyJWT); ok {
		k, err := p.check()
		if err != nil {
			return nil, err
		}
		key = k
	}
	// A secret and a secretless method contradict each other: which one the server checks is its client
	// authenticator's choice, not the SDK's. The message names the field, never its value.
	if m := c.clientAuthMethod(); m != "" && c.ClientSecret != "" {
		return nil, &ConfigError{Msg: "ClientSecret must not be set when client authentication is " + m}
	}
	return key, nil
}

// withAssertionKey stores a checked PrivateKeyJWT key and replaces the configured value by one without the PEM (the
// resolved algorithm and the key id stay for String). Without a key it returns c unchanged.
func (c Config) withAssertionKey(k *assertionKey) Config {
	if k != nil {
		c.assertionKey = k
		c.ClientAuthentication = PrivateKeyJWT{Algorithm: string(k.alg), KeyID: k.keyID}
	}
	return c
}

// checkRequired refuses a required value that is empty or only whitespace.
func checkRequired(name, val string) error {
	if strings.TrimSpace(val) == "" {
		return &ConfigError{Msg: "missing required config: " + name}
	}
	return nil
}

// checkRealm is the rule for a realm name an application configures: Config.Realm and AdminClient.ForRealm. A realm of
// exactly "." or ".." is a dot path segment: it would fold the admin/token URL path onto another resource. One that is not
// valid UTF-8 cannot exist in Keycloak.
func checkRealm(realm string) error {
	if err := checkRequired("Realm", realm); err != nil {
		return err
	}
	if realm == "." || realm == ".." {
		return &ConfigError{Msg: `invalid config: Realm cannot be "." or ".."`}
	}
	if !utf8.ValidString(realm) {
		return &ConfigError{Msg: "invalid config: Realm has no valid UTF-8 encoding"}
	}
	return nil
}

// checkFields is checked's part that does not concern ClientAuthentication.
func (c Config) checkFields(requireClientID bool) error {
	for _, f := range []struct{ name, val string }{
		{"ServerURL", c.ServerURL}, {"Realm", c.Realm}, {"ClientID", c.ClientID},
	} {
		if f.name == "ClientID" && !requireClientID {
			continue
		}
		if err := checkRequired(f.name, f.val); err != nil {
			return err
		}
	}
	if err := checkRealm(c.Realm); err != nil {
		return err
	}
	if reason := serverURLProblem(c.ServerURL); reason != "" {
		return &ConfigError{Msg: "invalid config: ServerURL must be an absolute http(s) URL: " + reason}
	}
	// FrontendURL 은 정확히 "" 만 미설정이다 — 공백 하나도 설정된 값이라 같은 규칙이 거부한다.
	if c.FrontendURL != "" {
		if reason := serverURLProblem(c.FrontendURL); reason != "" {
			return &ConfigError{Msg: "invalid config: FrontendURL must be an absolute http(s) URL: " + reason}
		}
	}
	// A name the validator cannot verify with a JWKS key (a lowercase or mistyped name, none, HS*) would construct and
	// then fail every token. Empty stays allowed: withDefaults fills RS256.
	for _, name := range c.SignatureAlgorithms {
		if !slices.Contains(verifiableSignatureAlgorithms, jose.SignatureAlgorithm(name)) {
			return &ConfigError{Msg: "unsupported signature algorithm: " + name}
		}
	}
	// Negative timeouts/skew are silently accepted by withDefaults (it only replaces
	// zero), yielding a client that never dials — reject them up front.
	for _, f := range []struct {
		name string
		val  int64
	}{
		{"ConnectTimeout", c.ConnectTimeout}, {"ReadTimeout", c.ReadTimeout}, {"ClockSkew", c.ClockSkew},
		{"JwksMinRefetch", c.JwksMinRefetch},
	} {
		if f.val < 0 {
			return &ConfigError{Msg: "negative config value: " + f.name}
		}
	}
	// There is no insecure knob: a TLSConfig that turns verification off is refused, not honoured.
	if c.TLSConfig != nil && c.TLSConfig.InsecureSkipVerify {
		return &ConfigError{Msg: "TLSConfig.InsecureSkipVerify is not allowed"}
	}
	return nil
}

// serverURLProblem returns why ServerURL is not an absolute http(s) URL, or "" when it is. Without it a scheme-less,
// spaced or ftp ServerURL constructed and failed only at the first call, as a TransportError quoting the URL. The
// control/space rule reads the input as given; the rest read it trailing-'/'-stripped, as withDefaults stores it.
// ⚠️ The reason never carries url.Parse's error text — that quotes the input.
func serverURLProblem(raw string) string {
	if strings.IndexFunc(raw, func(r rune) bool { return r <= 0x20 || r == 0x7f }) >= 0 {
		return "contains a control or space character"
	}
	s := strings.TrimRight(raw, "/")
	lower := asciiLower(s)
	if !strings.HasPrefix(lower, "http://") && !strings.HasPrefix(lower, "https://") {
		return "scheme must be http or https"
	}
	u, err := url.Parse(s)
	if err != nil || !u.IsAbs() {
		return "not an absolute URI"
	}
	if u.Hostname() == "" {
		return "missing host"
	}
	if p := u.Port(); p != "" {
		if n, err := strconv.Atoi(p); err != nil || n < 1 || n > 65535 {
			return "port out of range"
		}
	} else if strings.HasSuffix(u.Host, ":") { // "host:" — an empty port is outside 1–65535 like port 0
		return "port out of range"
	}
	if strings.ContainsAny(s, "?#") {
		return "query or fragment not allowed"
	}
	if _, authority, _, _ := serverURLParts(s); strings.Contains(authority, "@") {
		return "userinfo not allowed"
	}
	return ""
}

// serverURLParts splits s at its "://" and the first '/' after it: scheme, authority, path ("" or from that '/').
// ok is false when s has no "://".
func serverURLParts(s string) (scheme, authority, path string, ok bool) {
	scheme, rest, ok := strings.Cut(s, "://")
	if i := strings.IndexByte(rest, '/'); i >= 0 {
		return scheme, rest[:i], rest[i:], ok
	}
	return scheme, rest, "", ok
}

// canonicalServerURL is the form every URL derived from ServerURL uses — Keycloak writes `iss` this way (measured on
// 26.6): the scheme lowercased, the host verbatim (never lowercased), the port as its decimal value without leading
// zeros and dropped when it is the scheme default (http 80, https 443), the path verbatim, trailing '/' stripped.
// Plain string operations, no URL re-serialisation (that would lowercase the host or re-encode the path). A value the
// check never saw keeps whatever part it cannot read.
func canonicalServerURL(raw string) string {
	s := strings.TrimRight(raw, "/")
	scheme, authority, path, ok := serverURLParts(s)
	if !ok {
		return s
	}
	scheme = asciiLower(scheme)
	host, port := authority, ""
	// The port colon is the last ':' after an IPv6 literal's ']' (or of the whole authority).
	if i := strings.LastIndexByte(authority, ':'); i > strings.LastIndexByte(authority, ']') {
		host, port = authority[:i], authority[i+1:]
		if port != "" && strings.Trim(port, "0123456789") == "" {
			port = strings.TrimLeft(port, "0")
			if port == "" {
				port = "0"
			}
			if scheme == "http" && port == "80" || scheme == "https" && port == "443" {
				return scheme + "://" + host + path
			}
		}
		host += ":" + port
	}
	return scheme + "://" + host + path
}

func (c Config) withDefaults() Config {
	c.ServerURL = canonicalServerURL(c.ServerURL)
	if c.FrontendURL != "" {
		c.FrontendURL = canonicalServerURL(c.FrontendURL)
	}
	if c.ConnectTimeout == 0 {
		c.ConnectTimeout = 10000
	}
	if c.ReadTimeout == 0 {
		c.ReadTimeout = 30000
	}
	if c.ClockSkew == 0 {
		c.ClockSkew = 30
	}
	if c.JwksMinRefetch == 0 {
		c.JwksMinRefetch = defaultJwksMinRefetchSecs
	}
	if len(c.SignatureAlgorithms) == 0 {
		c.SignatureAlgorithms = []string{"RS256"}
	}
	if c.ExpectedAudience == "" {
		c.ExpectedAudience = c.ClientID
	}
	// The SDK's own copy: a caller changing its value after New changes nothing, including the lazily built admin lane.
	c.TLSConfig = c.TLSConfig.Clone()
	return c
}

// signatureAlgorithms converts the configured algorithm names to go-jose types
// for the validator's algorithm pin. (jose.SignatureAlgorithm is a string type.)
func (c Config) signatureAlgorithms() []jose.SignatureAlgorithm {
	algs := make([]jose.SignatureAlgorithm, len(c.SignatureAlgorithms))
	for i, name := range c.SignatureAlgorithms {
		algs[i] = jose.SignatureAlgorithm(name)
	}
	return algs
}

// httpClient builds an *http.Client honoring BOTH ConnectTimeout (dial + TLS
// handshake) and ReadTimeout (the overall request deadline). Previously only
// ReadTimeout was wired (as http.Client.Timeout) and ConnectTimeout was a silent
// no-op. Used by auth, the JWKS validator, and (via transport) the admin client.
func (c Config) httpClient() *http.Client {
	return &http.Client{
		Timeout: time.Duration(c.ReadTimeout) * time.Millisecond,
		// wireScrubTransport keeps what net/http quotes from the wire out of transport errors (cause.go).
		Transport: wireScrubTransport{c.transport()},
		// SSRF hardening: never follow redirects on back-channel requests. Go's default follows up
		// to 10 hops, so an unexpected 3xx from a token/JWKS/admin endpoint would make the SDK fetch
		// an attacker-chosen URL — possibly on the internal network — while carrying our headers.
		// ErrUseLastResponse surfaces the 3xx to the caller instead of erroring, so a legitimate
		// redirect stays observable rather than being silently swallowed.
		// Isomorphic with Rust (`redirect::Policy::none()`) and Ruby (no follow_redirects middleware).
		// ⚠️ This governs requests the SDK itself makes. The OIDC authorization-code `redirect_uri`
		// is a browser front-channel concern and is unaffected.
		CheckRedirect: noFollowRedirect,
	}
}

// One invariant — never follow a back-channel redirect — in two reporting modes, because the two
// lanes have different downstream consumers.
//
// noFollowRedirect surfaces the 3xx to the caller. That is safe for the auth/JWKS lane because
// postForm and Validator.fetch check the status themselves (both reject anything outside 2xx).
func noFollowRedirect(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }

// errBackChannelRedirect / errOnRedirect is the admin lane's mode. It must **error** rather than
// surface, because that lane's consumer is gocloak, and resty's error test is `IsError()` —
// `StatusCode() > 399`. A surfaced 3xx therefore reads as SUCCESS all the way up.
// Measured with the surfacing mode installed: `LoginClient` returned ("", nil) on a 302, and the
// raw PUT in admin_realms.go returned nil. Erroring closes both at the source.
var errBackChannelRedirect = errors.New("back-channel redirect refused")

func errOnRedirect(*http.Request, []*http.Request) error { return errBackChannelRedirect }

// responseHeaderMaxBytes caps the response header block — status line, header lines and the blank line — that
// the transport below reads (http.Transport.MaxResponseHeaderBytes; HTTP/2 derives its MAX_HEADER_LIST_SIZE from
// the same field). net/http's own default is 10 MiB: one 16 MiB header line made a single token request read that
// much and allocate 73 MB before it failed (measured).
//
// 64 KiB is .NET HttpClient's default. Keycloak 26.6 answered every endpoint this SDK calls, error replies
// included, with a header block of at most 339 bytes and no Set-Cookie, and its largest anywhere in a browser login
// is 3,018 bytes (five Set-Cookie on the SSO redirect) — measured, so the cap refuses nothing a default Keycloak sends.
const responseHeaderMaxBytes = 65536

// maxIdleConns is the transport's idle pool, in all and per host. Every lane talks to one host (the Keycloak server),
// so the per-host limit is the one that binds: left at net/http's default (2) a burst kept 2 connections and closed the
// rest, and the next burst dialled them all again — 198 new connections for two waves of 100 concurrent requests, 100
// with this (TestTransportKeepsIdleConnectionsPerHost).
const maxIdleConns = 100

// transport mirrors http.DefaultTransport's defaults but injects ConnectTimeout
// into the dial and TLS-handshake deadlines, caps the response header block, and keeps
// as many idle connections to one host as in all (maxIdleConns).
// It is the only transport the SDK builds: auth, the JWKS validator and admin all use it, so
// TLSConfig (trust anchors, client identity) reaches every lane from here. Each transport gets its
// own clone — net/http writes to TLSClientConfig (it adds "h2" to NextProtos); a nil TLSConfig
// clones to nil, net/http's default.
func (c Config) transport() *http.Transport {
	connect := time.Duration(c.ConnectTimeout) * time.Millisecond
	return &http.Transport{
		TLSClientConfig:        c.TLSConfig.Clone(),
		Proxy:                  http.ProxyFromEnvironment,
		DialContext:            (&net.Dialer{Timeout: connect}).DialContext,
		ForceAttemptHTTP2:      true,
		MaxIdleConns:           maxIdleConns,
		MaxIdleConnsPerHost:    maxIdleConns,
		IdleConnTimeout:        90 * time.Second,
		TLSHandshakeTimeout:    connect,
		ExpectContinueTimeout:  time.Second,
		MaxResponseHeaderBytes: responseHeaderMaxBytes,
	}
}

// String masks the client secret so a config is never logged in plaintext. It names the client authentication method
// when one is set (the default prints as before).
func (c Config) String() string {
	mode := ""
	if m := c.clientAuthMethod(); m != "" {
		mode = ", ClientAuthentication:" + m
	}
	return fmt.Sprintf("Config{ServerURL:%q, Realm:%q, ClientID:%q, ClientSecret:%s, Scopes:%v%s}",
		c.ServerURL, c.Realm, c.ClientID, mask(c.ClientSecret), c.Scopes, mode)
}

// GoString is the `%#v` hook (`GoStringer`). ⚠️ `%#v` does **not use** `Stringer`; it builds a
// Go-syntax representation and prints the fields directly, so the masking in `String()` above does not
// reach it (measured 2026-09-12). ⚠️ This hook changes **only** `%#v` — `%v`/`%+v`/`%s` still go
// through `String()` (a control test pins this). ⚠️ `json.Marshal` is a separate path and is not
// blocked here (it round-trips, so storing `***` is worse).
func (c Config) GoString() string { return c.String() }

// Format keeps the non-string verbs (%d %b %e …) off the fields — see formatMasked.
func (c Config) Format(f fmt.State, verb rune) { formatMasked(f, verb, c, c.String()) }

// LogValue is the `log/slog` masking hook — JSONHandler serialises fields by reflection and
// never reaches String(), so without this a structured log writes the client secret verbatim.
func (c Config) LogValue() slog.Value { return slog.StringValue(c.String()) }
