package keycloak

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

// Config.TLSConfig is the trust anchors and client identity every request the SDK sends uses: the auth lane (token
// grants, introspection), the JWKS fetch behind Validate and the admin lane, gocloak's own client-credentials grant
// included. The stub below requires a client certificate issued by the test CA (testdata/tls, scripts/test/gen-test-tls.sh).

// mtlsPEM reads one fixture; the committed keys carry the marker "TESTING KEY" so secret scanners skip them.
func mtlsPEM(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile("testdata/tls/" + name)
	if err != nil {
		t.Fatal(err)
	}
	return bytes.ReplaceAll(b, []byte("TESTING KEY"), []byte("PRIVATE KEY"))
}

func mtlsPool(t *testing.T) *x509.CertPool {
	t.Helper()
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(mtlsPEM(t, "ca.pem")) {
		t.Fatal("ca.pem holds no certificate")
	}
	return pool
}

func mtlsPair(t *testing.T, name string) tls.Certificate {
	t.Helper()
	pair, err := tls.X509KeyPair(mtlsPEM(t, name+".pem"), mtlsPEM(t, name+"-key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	return pair
}

// mtlsLog collects the server's error log — a refused handshake is logged there, never reaching the handler.
type mtlsLog struct {
	mu  sync.Mutex
	buf strings.Builder
}

func (l *mtlsLog) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.Write(p)
}

func (l *mtlsLog) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buf.String()
}

type mtlsStub struct {
	*realmIssuerSegmentStub
	log *mtlsLog
}

// newMTLSStub is the realm-issuer stub (token, certs) plus GET /admin/realms/test/users/u1, served over TLS with the
// test server certificate and RequireAndVerifyClientCert against the test CA.
func newMTLSStub(t *testing.T) *mtlsStub {
	t.Helper()
	s := newRealmIssuerSegmentStub(t, "test")
	s.srv.Close()
	inner := s.srv.Config.Handler
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/admin/realms/test/users/u1" {
			s.mu.Lock()
			s.seen = append(s.seen, r.RequestURI)
			s.mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"id":"u1","username":"alice"}`))
			return
		}
		inner.ServeHTTP(w, r)
	}))
	l := &mtlsLog{}
	srv.Config.ErrorLog = log.New(l, "", 0)
	srv.TLS = &tls.Config{
		ClientAuth:   tls.RequireAndVerifyClientCert,
		ClientCAs:    mtlsPool(t),
		Certificates: []tls.Certificate{mtlsPair(t, "server")},
	}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	s.srv = srv
	return &mtlsStub{realmIssuerSegmentStub: s, log: l}
}

// awaitLog waits for the server to log a refused handshake (it logs from its own goroutine, after the client returned).
func (m *mtlsStub) awaitLog(t *testing.T, want string) string {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for {
		got := m.log.String()
		if strings.Contains(got, want) || time.Now().After(deadline) {
			return got
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func (m *mtlsStub) client(t *testing.T, tc *tls.Config) *Client {
	t.Helper()
	c, err := New(Config{ServerURL: m.srv.URL, Realm: "test", ClientID: "app", ClientSecret: "s", TLSConfig: tc})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

// mtlsLanes runs one request per lane: a client-credentials grant, Validate (its JWKS fetch), and the admin facade —
// Admin's eager gocloak LoginClient grant, then GET users/u1.
func mtlsLanes(t *testing.T, c *Client, iss string, sign func(*testing.T, string) string) map[string]error {
	t.Helper()
	ctx := context.Background()
	errs := map[string]error{}
	_, errs["token"] = c.Auth.ClientCredentialsToken(ctx)
	_, errs["jwks"] = c.Auth.Validate(ctx, sign(t, iss))
	a, err := c.Admin(ctx)
	errs["admin grant"] = err
	if err == nil {
		_, errs["admin request"] = a.Users.Get(ctx, "u1")
	}
	return errs
}

// (1) CA + identity — every lane succeeds, and the server saw each request.
func TestMTLSTrustAndIdentityReachEveryLane(t *testing.T) {
	m := newMTLSStub(t)
	c := m.client(t, &tls.Config{RootCAs: mtlsPool(t), Certificates: []tls.Certificate{mtlsPair(t, "client")}})
	for lane, err := range mtlsLanes(t, c, m.srv.URL+"/realms/test", m.sign) {
		if err != nil {
			t.Errorf("%s over mTLS: %v — the server logged %q", lane, err, m.log.String())
		}
	}
	const base = "/realms/test/protocol/openid-connect"
	want := []string{base + "/token", base + "/certs", base + "/token", "/admin/realms/test/users/u1"}
	if seen := m.requests(); !slices.Equal(seen, want) {
		t.Fatalf("the server must see %q, saw %q", want, seen)
	}
}

// (2) Unset — today's behaviour (system trust): the test CA is not trusted, so every lane fails before any request.
// A control, not new behaviour.
func TestMTLSUnsetKeepsDefaultTrust(t *testing.T) {
	m := newMTLSStub(t)
	c := m.client(t, nil)
	for lane, err := range mtlsLanes(t, c, m.srv.URL+"/realms/test", m.sign) {
		if lane == "admin request" {
			t.Fatalf("admin was built over an untrusted server certificate")
		}
		if err == nil {
			t.Errorf("%s succeeded against a server whose CA is not trusted", lane)
		}
	}
	if seen := m.requests(); len(seen) != 0 {
		t.Fatalf("no request may reach the handler, saw %q", seen)
	}
	// The client refused the server (it sent an alert); the server never got as far as asking for a certificate.
	if got := m.awaitLog(t, "remote error"); !strings.Contains(got, "remote error") || strings.Contains(got, "didn't provide a certificate") {
		t.Fatalf("the client must refuse the server certificate, the server logged %q", got)
	}
}

// (3) CA without identity — the server is trusted, but it refuses the handshake for want of a client certificate.
func TestMTLSTrustWithoutIdentityFailsAtHandshake(t *testing.T) {
	m := newMTLSStub(t)
	c := m.client(t, &tls.Config{RootCAs: mtlsPool(t)})
	for lane, err := range mtlsLanes(t, c, m.srv.URL+"/realms/test", m.sign) {
		if lane == "admin request" {
			t.Fatalf("admin was built without a client certificate")
		}
		if err == nil {
			t.Errorf("%s succeeded without a client certificate", lane)
		}
	}
	if seen := m.requests(); len(seen) != 0 {
		t.Fatalf("no request may reach the handler, saw %q", seen)
	}
	if got := m.awaitLog(t, "didn't provide a certificate"); !strings.Contains(got, "didn't provide a certificate") {
		t.Fatalf("the server must refuse the handshake for the missing client certificate, it logged %q", got)
	}
}

// The SDK keeps its own copy: changing the caller's tls.Config after New changes nothing (the lazily built admin lane
// included), and the SDK never writes to it (net/http adds "h2" to a transport's TLSClientConfig.NextProtos).
func TestMTLSConfigIsClonedNotShared(t *testing.T) {
	m := newMTLSStub(t)
	tc := &tls.Config{RootCAs: mtlsPool(t), Certificates: []tls.Certificate{mtlsPair(t, "client")}}
	c := m.client(t, tc)
	tc.RootCAs, tc.Certificates = nil, nil
	for lane, err := range mtlsLanes(t, c, m.srv.URL+"/realms/test", m.sign) {
		if err != nil {
			t.Errorf("%s used the caller's tls.Config as changed after New: %v", lane, err)
		}
	}
	if tc.NextProtos != nil || tc.RootCAs != nil || tc.Certificates != nil {
		t.Fatalf("the SDK wrote to the caller's tls.Config: %+v", tc.NextProtos)
	}
}

// InsecureSkipVerify is refused — at New and at NewAdminClient — with a *ConfigError naming the field. Every other
// setting is accepted; certificate and hostname verification stay on.
func TestMTLSInsecureSkipVerifyRefused(t *testing.T) {
	const want = "keycloak: TLSConfig.InsecureSkipVerify is not allowed"
	cfg := Config{ServerURL: "https://kc.example", Realm: "test", ClientID: "app", ClientSecret: "s",
		TLSConfig: &tls.Config{InsecureSkipVerify: true}} //nolint:gosec // the refusal is what is tested
	var ce *ConfigError
	if _, err := New(cfg); !errors.As(err, &ce) || err.Error() != want {
		t.Fatalf("New: want *ConfigError %q, got %v", want, err)
	}
	if _, err := NewAdminClient(context.Background(), cfg, frontendURLNoToken{}); !errors.As(err, &ce) || err.Error() != want {
		t.Fatalf("NewAdminClient: want *ConfigError %q, got %v", want, err)
	}
	cfg.TLSConfig = &tls.Config{MinVersion: tls.VersionTLS13}
	if _, err := New(cfg); err != nil {
		t.Fatalf("a TLSConfig without InsecureSkipVerify must be accepted: %v", err)
	}
}

// The client certificate's private key never reaches fmt or slog through the Config.
func TestMTLSConfigStringOmitsTLSMaterial(t *testing.T) {
	pair := mtlsPair(t, "client")
	cfg := Config{ServerURL: "https://kc.example", Realm: "test", ClientID: "app", ClientSecret: "s",
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{pair}}}
	der, err := x509.MarshalPKCS8PrivateKey(pair.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range []string{cfg.String(), cfg.GoString(), cfg.LogValue().String()} {
		if strings.Contains(s, "PRIVATE") || strings.Contains(s, string(der)) || strings.Contains(s, "Certificates") {
			t.Fatalf("Config rendering carries TLS material: %q", s)
		}
	}
}
