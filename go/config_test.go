package keycloak

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
)

func TestConfigValidateMissing(t *testing.T) {
	for _, c := range []Config{
		{ServerURL: "", Realm: "r", ClientID: "c"},
		{ServerURL: "https://kc", Realm: "  ", ClientID: "c"},
		{ServerURL: "https://kc", Realm: "r", ClientID: ""},
	} {
		var ce *ConfigError
		if err := c.validate(); !errors.As(err, &ce) {
			t.Fatalf("expected *ConfigError for %+v, got %v", c, err)
		}
	}
	if err := (Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}).validate(); err != nil {
		t.Fatalf("valid config must pass: %v", err)
	}
}

func TestConfigSignatureAlgorithms(t *testing.T) {
	def := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}.withDefaults()
	if len(def.SignatureAlgorithms) != 1 || def.SignatureAlgorithms[0] != "RS256" {
		t.Fatalf("default signature algorithms: %v", def.SignatureAlgorithms)
	}
	custom := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c",
		SignatureAlgorithms: []string{"ES256", "RS256"}}.withDefaults()
	algs := custom.signatureAlgorithms()
	if len(algs) != 2 || algs[0] != jose.ES256 || algs[1] != jose.RS256 {
		t.Fatalf("conversion to jose types: %v", algs)
	}
}

// A name the validator cannot verify with a JWKS key used to construct and then fail every token ("parse: algorithm not
// allowed"): a lowercase or mistyped name, none, an HS algorithm (a JWKS holds public keys only). Config refuses it now,
// the first such name in order, exact case — New and NewAdminClient alike (one check).
func TestUnsupportedSignatureAlgorithmRefusedAtConfig(t *testing.T) {
	base := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}
	for _, tc := range []struct {
		algs []string
		bad  string
	}{
		{[]string{"rs256"}, "rs256"},
		{[]string{"none"}, "none"},
		{[]string{"HS256"}, "HS256"},
		{[]string{"HS384"}, "HS384"},
		{[]string{"HS512"}, "HS512"},
		{[]string{"RS265"}, "RS265"},
		{[]string{"ES256K"}, "ES256K"},
		{[]string{"eddsa"}, "eddsa"},
		{[]string{""}, ""},
		{[]string{"RS256", "Rs256", "none"}, "Rs256"},
	} {
		cfg := base
		cfg.SignatureAlgorithms = tc.algs
		want := "keycloak: unsupported signature algorithm: " + tc.bad
		_, err := New(cfg)
		var ce *ConfigError
		if !errors.As(err, &ce) || err.Error() != want {
			t.Fatalf("New %q: want *ConfigError %q, got %v", tc.algs, want, err)
		}
		_, err = NewAdminClient(context.Background(), cfg, staticProvider{"tok"})
		if !errors.As(err, &ce) || err.Error() != want {
			t.Fatalf("NewAdminClient %q: want *ConfigError %q, got %v", tc.algs, want, err)
		}
	}
}

// Every algorithm the validator verifies with a public JWK still constructs (each one signs a token that validates —
// TestUnsupportedSignatureAlgorithmSetEveryMemberVerifies), one by one and all together, and so does an unset list
// (default RS256). ML-DSA (go-jose: Go 1.27+) is outside the Go 1.26 floor.
func TestUnsupportedSignatureAlgorithmSetMembersAccepted(t *testing.T) {
	base := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}
	all := []string{"RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512", "EdDSA"}
	for _, alg := range all {
		cfg := base
		cfg.SignatureAlgorithms = []string{alg}
		if _, err := New(cfg); err != nil {
			t.Fatalf("%s must be accepted: %v", alg, err)
		}
	}
	for _, algs := range [][]string{all, nil, {}} {
		cfg := base
		cfg.SignatureAlgorithms = algs
		if _, err := New(cfg); err != nil {
			t.Fatalf("%q must be accepted: %v", algs, err)
		}
	}
}

func TestConfigHttpClientWiresConnectAndReadTimeouts(t *testing.T) {
	cfg := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c",
		ConnectTimeout: 3000, ReadTimeout: 7000}.withDefaults()
	c := cfg.httpClient()
	if c.Timeout != 7000*time.Millisecond {
		t.Fatalf("total (read) timeout: %v", c.Timeout)
	}
	ws, ok := c.Transport.(wireScrubTransport)
	if !ok {
		t.Fatalf("transport type: %T — the wire scrub (cause.go) must wrap it", c.Transport)
	}
	tr, ok := ws.base.(*http.Transport)
	if !ok {
		t.Fatalf("pooled transport type: %T", ws.base)
	}
	// ConnectTimeout is wired to the TLS handshake deadline (the dial deadline is
	// captured in the DialContext closure and not directly inspectable).
	if tr.TLSHandshakeTimeout != 3000*time.Millisecond {
		t.Fatalf("connect timeout not wired to TLSHandshakeTimeout: %v", tr.TLSHandshakeTimeout)
	}
}

func TestConfigRejectsNegativeTimeouts(t *testing.T) {
	for _, c := range []Config{
		{ServerURL: "https://kc", Realm: "r", ClientID: "c", ConnectTimeout: -1},
		{ServerURL: "https://kc", Realm: "r", ClientID: "c", ReadTimeout: -1},
		{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClockSkew: -1},
		{ServerURL: "https://kc", Realm: "r", ClientID: "c", JwksMinRefetch: -1},
	} {
		var ce *ConfigError
		if err := c.validate(); !errors.As(err, &ce) {
			t.Fatalf("expected *ConfigError for negative timeout %+v, got %v", c, err)
		}
	}
}

func TestConfigDefaultsAndTrim(t *testing.T) {
	c := Config{ServerURL: "https://kc.example.com/", Realm: "r", ClientID: "c"}.withDefaults()
	if c.ServerURL != "https://kc.example.com" {
		t.Fatalf("trailing slash not stripped: %q", c.ServerURL)
	}
	if c.ConnectTimeout != 10000 || c.ReadTimeout != 30000 || c.ClockSkew != 30 {
		t.Fatalf("defaults: %+v", c)
	}
	if c.JwksMinRefetch != 30 {
		t.Fatalf("JwksMinRefetch default: %d", c.JwksMinRefetch)
	}
}

func TestConfigExpectedAudienceDefaultsToClientID(t *testing.T) {
	def := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}.withDefaults()
	if def.ExpectedAudience != "c" {
		t.Fatalf("unset ExpectedAudience must default to ClientID, got %q", def.ExpectedAudience)
	}
	custom := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c",
		ExpectedAudience: "api://orders"}.withDefaults()
	if custom.ExpectedAudience != "api://orders" {
		t.Fatalf("explicit ExpectedAudience must be kept, got %q", custom.ExpectedAudience)
	}
}

func TestConfigStringMasksSecret(t *testing.T) {
	s := Config{ServerURL: "https://kc", Realm: "r", ClientID: "c", ClientSecret: "supersecret"}.String()
	if strings.Contains(s, "supersecret") || !strings.Contains(s, "***") {
		t.Fatalf("String must mask clientSecret: %q", s)
	}
}

// SSRF hardening: the SDK's back-channel HTTP client must not follow redirects. Go's http.Client
// follows up to 10 by default, so an unexpected 3xx from a token/JWKS/admin endpoint would make the
// SDK fetch an attacker-chosen URL — including one on the internal network — carrying our headers.
// Rust (redirect::Policy::none()) and Ruby (no follow_redirects middleware) already harden this;
// this test brings Go to the same contract and locks it against a future refactor.
//
// Note this is about *back-channel* requests the SDK itself makes. The OIDC authorization-code
// `redirect_uri` is a browser front-channel concern and is unaffected.
func TestHTTPClientDoesNotFollowRedirects(t *testing.T) {
	var reachedInternal int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/internal" {
			atomic.AddInt32(&reachedInternal, 1)
			w.WriteHeader(http.StatusOK)
			return
		}
		http.Redirect(w, r, "/internal", http.StatusFound)
	}))
	defer srv.Close()

	c := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}.withDefaults()
	resp, err := c.httpClient().Get(srv.URL + "/start")
	if err != nil {
		t.Fatalf("request: %v", err)
	}
	defer func() { _ = resp.Body.Close() }()

	if atomic.LoadInt32(&reachedInternal) != 0 {
		t.Fatal("SSRF hardening: the SDK must not follow a 3xx to another path/host")
	}
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("the 302 must be surfaced to the caller, got %d", resp.StatusCode)
	}
}

// TestConfigServerURLVectors pins the shared serverUrl contract: New refuses a ServerURL that is not an absolute
// http(s) URL with a host, a 1..65535 port if written, no query, no fragment and no character <= U+0020 or U+007F —
// with a *ConfigError whose message never quotes the input — and accepts the rest, trailing '/' stripped.
// The shared serverUrl vectors (brief config-validation-gaps) — New and NewAdminClient both iterate them.
var (
	serverURLRefuse = []string{
		"kc.example.com", "kc.example:8080", "http://kc example.com", "ftp://kc.example.com", "http:foo",
		"/relative", "http://", "http://[::1", "http://127.0.0.1:65536", "http://:8080",
		" http://kc.example.com", "http://kc.example.com ", "http://kc.exa\tmple.com",
		"http://kc.example.com/?x=1", "http://kc.example.com#f", "http://kc.example.com:0",
		"http://kc.example.com:", "http://[::1]:",
		"http://user@kc.example.com", "http://user:pw@kc.example.com:8080", "http://@kc.example.com",
	}
	serverURLAccept = []string{
		"http://keycloak_server:8080", "https://kc.example.com/auth", "http://127.0.0.1:8080", "HTTP://kc.example.com",
		"https://kc.example.com////", "http://127.0.0.1:65535", "http://[::1]:8080",
	}
	// serverURLCanonical — serverUrl → the issuer for realm "r" (Keycloak 26.6 never writes an uppercase scheme, a
	// default or zero-padded port in `iss`, and keeps host case).
	serverURLCanonical = []struct{ in, issuer string }{
		{"HTTP://kc.example.com", "http://kc.example.com/realms/r"},
		{"Https://KC.example.com:443/auth/", "https://KC.example.com/auth/realms/r"},
		{"http://kc.example.com:80", "http://kc.example.com/realms/r"},
		{"https://kc.example.com:443", "https://kc.example.com/realms/r"},
		{"http://kc.example.com:443", "http://kc.example.com:443/realms/r"},
		{"https://kc.example.com:80", "https://kc.example.com:80/realms/r"},
		{"http://kc.example.com:080", "http://kc.example.com/realms/r"},
		{"http://kc.example.com:08080", "http://kc.example.com:8080/realms/r"},
		{"http://KC.Example.COM:8080", "http://KC.Example.COM:8080/realms/r"},
		{"http://[::1]:80", "http://[::1]/realms/r"},
		{"http://[::1]:8080/", "http://[::1]:8080/realms/r"},
		{"HTTP://kc.example.com:80/auth", "http://kc.example.com/auth/realms/r"},
		{"http://kc.example.com:8080/Auth", "http://kc.example.com:8080/Auth/realms/r"},
	}
	// The exact reasons a serverUrl carrying userinfo / an empty port is refused with (the latter is port 0's).
	serverURLUserinfo  = []string{"http://user@kc.example.com", "http://user:pw@kc.example.com:8080", "http://@kc.example.com"}
	serverURLEmptyPort = []string{"http://kc.example.com:", "http://[::1]:"}
)

const serverURLPrefix = "keycloak: invalid config: ServerURL must be an absolute http(s) URL: "

// checkServerURLReason reports unless err's message is exactly the serverUrl prefix + reason. A userinfo refusal
// must carry no part of the input — its reason names "userinfo", so "user" is looked for outside that word.
func checkServerURLReason(t *testing.T, in, reason string, err error) {
	t.Helper()
	checkServerURLRefusal(t, in, err)
	if err == nil || err.Error() != serverURLPrefix+reason {
		t.Errorf("ServerURL %q: want %q, got %v", in, serverURLPrefix+reason, err)
		return
	}
	if rest := strings.ReplaceAll(err.Error(), "userinfo", ""); strings.Contains(rest, "user") || strings.Contains(rest, "pw") {
		t.Errorf("ServerURL %q: message carries the userinfo: %q", in, err.Error())
	}
}

// TestConfigServerURLCanonicalVectors — the issuer, the token endpoint and the stored ServerURL all come from the
// canonical form; userinfo and an empty port are refused with their exact reasons.
func TestConfigServerURLCanonicalVectors(t *testing.T) {
	for _, v := range serverURLCanonical {
		c, err := New(Config{ServerURL: v.in, Realm: "r", ClientID: "c"})
		if err != nil {
			t.Errorf("ServerURL %q: want accepted, got %v", v.in, err)
			continue
		}
		if got := c.Auth.ep.issuer; got != v.issuer {
			t.Errorf("ServerURL %q: issuer %q, want %q", v.in, got, v.issuer)
		}
		if want := strings.TrimSuffix(v.issuer, "/realms/r"); c.cfg.ServerURL != want {
			t.Errorf("ServerURL %q: stored %q, want %q", v.in, c.cfg.ServerURL, want)
		}
		if got, want := c.Auth.ep.jwks, v.issuer+"/protocol/openid-connect/certs"; got != want {
			t.Errorf("ServerURL %q: jwks %q, want %q", v.in, got, want)
		}
	}
	c, err := New(Config{ServerURL: "Https://KC.example.com:443/auth/", Realm: "r", ClientID: "c"})
	if err != nil {
		t.Fatal(err)
	}
	if got, want := c.Auth.ep.token, "https://KC.example.com/auth/realms/r/protocol/openid-connect/token"; got != want {
		t.Errorf("token endpoint %q, want %q", got, want)
	}
	for _, in := range serverURLUserinfo {
		_, err := New(Config{ServerURL: in, Realm: "r", ClientID: "c"})
		checkServerURLReason(t, in, "userinfo not allowed", err)
	}
	_, zero := New(Config{ServerURL: "http://kc.example.com:0", Realm: "r", ClientID: "c"})
	portZero := strings.TrimPrefix(zero.Error(), serverURLPrefix)
	for _, in := range serverURLEmptyPort {
		_, err := New(Config{ServerURL: in, Realm: "r", ClientID: "c"})
		checkServerURLReason(t, in, portZero, err)
	}
}

// TestConfigServerURLCanonicalLenient — canonicalServerURL on a value the check never saw (withDefaults on an
// unchecked Config) changes nothing it cannot parse.
func TestConfigServerURLCanonicalLenient(t *testing.T) {
	for in, want := range map[string]string{
		"kc.example.com/": "kc.example.com", "HTTP://kc:x8/a": "http://kc:x8/a", "http://kc:0": "http://kc:0",
		"https://kc:0443": "https://kc",
	} {
		if got := canonicalServerURL(in); got != want {
			t.Errorf("canonicalServerURL(%q) = %q, want %q", in, got, want)
		}
	}
}

// checkServerURLRefusal reports unless err is a *ConfigError with the serverUrl prefix that does not quote in.
func checkServerURLRefusal(t *testing.T, in string, err error) {
	t.Helper()
	var ce *ConfigError
	if !errors.As(err, &ce) {
		t.Errorf("ServerURL %q: want *ConfigError, got %T: %v", in, err, err)
		return
	}
	if !strings.HasPrefix(err.Error(), serverURLPrefix) {
		t.Errorf("ServerURL %q: message %q lacks the prefix %q", in, err.Error(), serverURLPrefix)
	}
	if strings.Contains(err.Error(), in) {
		t.Errorf("ServerURL %q: message quotes the input: %q", in, err.Error())
	}
}

func TestConfigServerURLVectors(t *testing.T) {
	for _, in := range serverURLRefuse {
		_, err := New(Config{ServerURL: in, Realm: "r", ClientID: "c"})
		checkServerURLRefusal(t, in, err)
	}
	for _, in := range serverURLAccept {
		c, err := New(Config{ServerURL: in, Realm: "r", ClientID: "c"})
		if err != nil {
			t.Errorf("ServerURL %q: want accepted, got %v", in, err)
			continue
		}
		want := strings.TrimRight(in, "/")
		if strings.HasPrefix(want, "HTTP://") { // the scheme is lowercased (TestConfigServerURLCanonicalVectors)
			want = "http://" + want[len("HTTP://"):]
		}
		if c.cfg.ServerURL != want {
			t.Errorf("ServerURL %q: stored %q, want %q", in, c.cfg.ServerURL, want)
		}
	}
}

// A realm name that is not valid UTF-8 cannot exist in Keycloak; its bytes went out percent-encoded (%FF).
func TestConfigRealmInvalidUTF8(t *testing.T) {
	for _, realm := range []string{"\xff", "a\xc3", "\xed\xa0\x80"} {
		c := Config{ServerURL: "https://kc", Realm: realm, ClientID: "c"}
		var ce *ConfigError
		if err := c.validate(); !errors.As(err, &ce) || ce.Msg != "invalid config: Realm has no valid UTF-8 encoding" {
			t.Errorf("realm %q: got %v", realm, err)
		}
	}
	c := Config{ServerURL: "https://kc", Realm: "\u00e9\U0001f600\ufffd", ClientID: "c"}
	if err := c.validate(); err != nil {
		t.Errorf("a realm of valid UTF-8 must stay accepted: %v", err)
	}
}

func TestConfigRealmDotSegment(t *testing.T) {
	for _, realm := range []string{".", ".."} {
		c := Config{ServerURL: "https://kc", Realm: realm, ClientID: "c"}
		var ce *ConfigError
		err := c.validate()
		if !errors.As(err, &ce) {
			t.Fatalf("realm %q: expected *ConfigError, got %v", realm, err)
		}
		if !strings.Contains(err.Error(), `cannot be "." or ".."`) {
			t.Fatalf("realm %q: message lacks fragment: %v", realm, err)
		}
	}
	for _, realm := range []string{"%2e%2e", "a/b", "...", "myrealm"} {
		c := Config{ServerURL: "https://kc", Realm: realm, ClientID: "c"}
		if err := c.validate(); err != nil {
			t.Fatalf("realm %q must stay accepted: %v", realm, err)
		}
	}
}
