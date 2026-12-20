package keycloak

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

const testISS = "https://kc.example.com/realms/test"

type jwtFixture struct {
	priv     *rsa.PrivateKey
	other    *rsa.PrivateKey // signs "forged" tokens (not in the JWKS)
	jwksSrv  *httptest.Server
	fetches  *int32
	rotateTo func() // swaps the served JWKS to a new key for rotation tests
}

func newJWTFixture(t *testing.T) *jwtFixture {
	t.Helper()
	priv, _ := rsa.GenerateKey(rand.Reader, 2048)
	other, _ := rsa.GenerateKey(rand.Reader, 2048)
	var fetches int32
	current := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
		{Key: &priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
	}}
	f := &jwtFixture{priv: priv, other: other, fetches: &fetches}
	f.jwksSrv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		atomic.AddInt32(&fetches, 1)
		_ = json.NewEncoder(w).Encode(current)
	}))
	f.rotateTo = func() {
		current = jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
			{Key: &other.PublicKey, KeyID: "k2", Algorithm: "RS256", Use: "sig"},
		}}
	}
	t.Cleanup(f.jwksSrv.Close)
	return f
}

func (f *jwtFixture) validator(t *testing.T, minRefetch time.Duration) *Validator {
	t.Helper()
	return newValidator(validatorOptions{
		jwksURI: f.jwksSrv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: minRefetch,
	})
}

// sign signs an access token: cl plus the payload typ "Bearer" Keycloak writes on one (Validate accepts only Bearer or
// DPoP). A token of another kind is signWith's, with its own typ.
func (f *jwtFixture) sign(t *testing.T, key *rsa.PrivateKey, kid string, cl jwt.Claims) string {
	t.Helper()
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: key},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", kid))
	if err != nil {
		t.Fatalf("signer: %v", err)
	}
	s, err := jwt.Signed(sig).Claims(cl).Claims(map[string]any{"typ": "Bearer"}).Serialize()
	if err != nil {
		t.Fatalf("serialize: %v", err)
	}
	return s
}

func claims(aud jwt.Audience, iss string, exp time.Time) jwt.Claims {
	return jwt.Claims{Subject: "user1", Issuer: iss, Audience: aud,
		Expiry: jwt.NewNumericDate(exp), IssuedAt: jwt.NewNumericDate(time.Now())}
}

func TestValidateValidToken(t *testing.T) {
	f := newJWTFixture(t)
	tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	vt, err := f.validator(t, time.Minute).Validate(context.Background(), tok)
	if err != nil {
		t.Fatalf("valid token rejected: %v", err)
	}
	if vt.Subject != "user1" || vt.Issuer != testISS || vt.ExpiresAt == 0 || vt.IssuedAt == 0 {
		t.Fatalf("validated token: %+v", vt)
	}
}

func TestValidateMultiAudienceMembership(t *testing.T) {
	f := newJWTFixture(t)
	tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client", "realm-management"}, testISS, time.Now().Add(5*time.Minute)))
	vt, err := f.validator(t, time.Minute).Validate(context.Background(), tok)
	if err != nil {
		t.Fatalf("multi-aud membership must pass: %v", err)
	}
	if len(vt.Audience) != 2 {
		t.Fatalf("audience: %v", vt.Audience)
	}
}

// TestExpectedAudienceWiring proves Config.ExpectedAudience reaches the Validator
// built by New: unset it still expects ClientID (unchanged behaviour), set it
// replaces that expectation — the resource-server case, where aud carries an API
// name rather than the client that asked for the token.
func TestExpectedAudienceWiring(t *testing.T) {
	f := newJWTFixture(t) // its handler serves the JWKS on every path, incl. /realms/test/…/certs
	iss := f.jwksSrv.URL + "/realms/test"
	token := func(aud string) string {
		return f.sign(t, f.priv, "k1", claims(jwt.Audience{aud}, iss, time.Now().Add(5*time.Minute)))
	}
	ctx := context.Background()
	cfg := Config{ServerURL: f.jwksSrv.URL, Realm: "test", ClientID: "my-client"}

	// (1) unset → ClientID is expected, exactly as before.
	c, err := New(cfg)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, token("my-client")); err != nil {
		t.Fatalf("unset ExpectedAudience must still accept aud=ClientID: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, token("api://orders")); err == nil {
		t.Fatal("unset ExpectedAudience must still reject an aud without ClientID")
	}

	// (2) set → the configured value is expected instead of ClientID.
	cfg.ExpectedAudience = "api://orders"
	c, err = New(cfg)
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, token("api://orders")); err != nil {
		t.Fatalf("ExpectedAudience must be accepted: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, token("my-client")); err == nil {
		t.Fatal("ExpectedAudience must replace ClientID, not be added to it")
	}
}

// TestConfigExpectedAudienceEmpty pins that ExpectedAudience set to exactly "" is unset: Validate expects ClientID.
// (Go cannot tell "" from unset — this test keeps it that way across the nine.)
func TestConfigExpectedAudienceEmpty(t *testing.T) {
	f := newJWTFixture(t)
	iss := f.jwksSrv.URL + "/realms/test"
	token := func(aud string) string {
		return f.sign(t, f.priv, "k1", claims(jwt.Audience{aud}, iss, time.Now().Add(5*time.Minute)))
	}
	ctx := context.Background()
	c, err := New(Config{ServerURL: f.jwksSrv.URL, Realm: "test", ClientID: "my-client", ExpectedAudience: ""})
	if err != nil {
		t.Fatalf("New: %v", err)
	}
	if _, err := c.Auth.Validate(ctx, token("my-client")); err != nil {
		t.Fatalf(`ExpectedAudience "" must accept aud=ClientID: %v`, err)
	}
	if _, err := c.Auth.Validate(ctx, token("api://orders")); err == nil {
		t.Fatal(`ExpectedAudience "" must reject an aud without ClientID`)
	}
}

func TestValidateRejects(t *testing.T) {
	f := newJWTFixture(t)
	now := time.Now()
	cases := map[string]string{
		"wrong issuer": f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, "https://evil/realms/test", now.Add(5*time.Minute))),
		"missing aud":  f.sign(t, f.priv, "k1", claims(jwt.Audience{"other-client"}, testISS, now.Add(5*time.Minute))),
		"expired":      f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, now.Add(-5*time.Minute))),
	}
	for name, tok := range cases {
		if _, err := f.validator(t, time.Minute).Validate(context.Background(), tok); err == nil {
			t.Errorf("%s: expected rejection", name)
		}
	}
}

// TestValidateConfiguredClockSkewBoundary proves clockSkewSec=30 is wired into
// ValidateWithLeeway — not ignored and not relying on go-jose's zero-leeway default
// alone. Far-past expiry (e.g. now-5min) rejects under any reasonable skew and does
// not prove the configured value is applied. The pair below does: exp=now-10s must
// PASS (20s margin inside the 30s window) and exp=now-60s must fail with
// *TokenValidationError (30s margin past it). If skew were 0 (unwired) the first half
// fails; if a larger default were used instead of 30 the second half fails.
func TestValidateConfiguredClockSkewBoundary(t *testing.T) {
	f := newJWTFixture(t)
	now := time.Now()
	const skewSec int64 = 30
	v := newValidator(validatorOptions{
		jwksURI: f.jwksSrv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: skewSec,
		minRefetch: time.Minute,
	})
	ctx := context.Background()

	within := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, now.Add(-10*time.Second)))
	if _, err := v.Validate(ctx, within); err != nil {
		t.Fatalf("exp 10s in the past MUST pass under configured clockSkewSec=30: %v", err)
	}

	beyond := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, now.Add(-60*time.Second)))
	_, err := v.Validate(ctx, beyond)
	if err == nil {
		t.Fatal("exp 60s in the past MUST be rejected under configured clockSkewSec=30")
	}
	var tve *TokenValidationError
	if !errors.As(err, &tve) {
		t.Fatalf("beyond-skew rejection must be *TokenValidationError, got %T: %v", err, err)
	}
}

func TestValidateRejectsAlgPinViolation(t *testing.T) {
	f := newJWTFixture(t)
	tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	v := newValidator(validatorOptions{jwksURI: f.jwksSrv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.ES256}, clockSkewSec: 30}) // RS256 not allowed
	if _, err := v.Validate(context.Background(), tok); err == nil {
		t.Fatal("RS256 token must be rejected when only ES256 is pinned")
	}
}

func TestValidateRejectsNoneAlg(t *testing.T) {
	f := newJWTFixture(t)
	// Hand-craft an unsigned ("alg":"none") token.
	hdr := base64.RawURLEncoding.EncodeToString([]byte(`{"alg":"none","typ":"JWT","kid":"k1"}`))
	pay := base64.RawURLEncoding.EncodeToString([]byte(`{"sub":"u","iss":"` + testISS + `","aud":"my-client"}`))
	none := hdr + "." + pay + "."
	if _, err := f.validator(t, time.Minute).Validate(context.Background(), none); err == nil {
		t.Fatal("alg=none must be rejected")
	}
}

// Classic HS/RS confusion: the attacker signs HS256 using the *public* key bytes as the HMAC
// secret. If a validator trusted the header's alg to choose a key, "knows the public key" would
// become "can mint tokens".
//
// ⚠️ Widening the pin to allow HS256 does not let this token through: the explicit HS refusal
// stops it before the key lookup (TestValidateRefusesHSBeforeAnyKeyLookup), and behind that
// go-jose will not verify an HMAC signature with the JWKS's RSA key.
// TestValidateRejectsAlgPinViolation is what guards the pin. Keep both: each covers a layer the
// other does not, and a future refactor could break either alone.
func TestValidateRejectsHS256ForgedWithRSAPublicKey(t *testing.T) {
	f := newJWTFixture(t)
	pubDER, err := x509.MarshalPKIXPublicKey(&f.priv.PublicKey)
	if err != nil {
		t.Fatalf("marshal public key: %v", err)
	}
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.HS256, Key: pubDER},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatalf("hmac signer: %v", err)
	}
	forged, err := jwt.Signed(sig).
		Claims(claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))).
		Serialize()
	if err != nil {
		t.Fatalf("sign: %v", err)
	}
	if _, err := f.validator(t, time.Minute).Validate(context.Background(), forged); err == nil {
		t.Fatal("HS256 token forged with the RSA public key as the HMAC secret must be rejected")
	}
}

func TestValidateForgedSignatureNoRefetch(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("valid token: %v", err)
	}
	before := atomic.LoadInt32(f.fetches) // 1 (initial JWKS load)
	// Forged: signed by a key NOT in the JWKS but claiming kid=k1.
	forged := f.sign(t, f.other, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), forged); err == nil {
		t.Fatal("forged signature must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != before {
		t.Fatalf("forged signature triggered a JWKS refetch (%d → %d) — DoS amplification", before, got)
	}
}

func TestValidateUnknownKidRefetchOnceThenRateLimited(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Hour) // large window
	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("initial: %v", err)
	}
	base := atomic.LoadInt32(f.fetches) // 1 — initial (non-forced) load; forcedAt not set

	// First unknown kid → forced refetch ALLOWED (key-rotation recovery, like Python/Java).
	unknown1 := f.sign(t, f.priv, "kX", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), unknown1); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != base+1 {
		t.Fatalf("first unknown kid (rotation) must refetch once: %d → %d", base, got)
	}

	// Second unknown kid within the window → rate-limited (no refetch — DoS bound).
	unknown2 := f.sign(t, f.priv, "kY", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), unknown2); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != base+1 {
		t.Fatalf("second unknown kid within window must be rate-limited: got %d, want %d", got, base+1)
	}
}

// ⚠️ **rate-limit 은 걸리는 쪽만 테스트돼 있었다.** 위 테스트는 (1) 첫 미상 kid → 재조회 허용,
// (2) 창 안의 두 번째 → 차단 을 본다. 그런데 **창이 지나 다시 허용되는 쪽**은 아무도 안 봤다.
// 조건 커버리지로 실측해서 나온 것이다(gobco):
//
//	jwt.go:133:29: condition "time.Since(v.forcedAt) < v.opts.minRefetch"
//	               was once true but never false
//
// 이쪽이 깨지면 rate-limit 이 **영구 잠금**이 된다 — 키 로테이션이 일어나도 SDK 가 새 JWKS 를
// 영원히 못 가져오고, 증상은 "특정 시점 이후 모든 토큰이 no key for kid" 다. DoS 상한을 지키는
// 것과 복구를 막는 것은 한 줄 차이이고, 그 한 줄이 여기다.
//
// ⚠️ 시계는 주입한다(opts.now). 실시간 40ms 창이었을 때는 kX 와 kY 사이(RSA 서명 하나)의 정지가 창보다
// 길면 「창 안」 단언이 깨졌다(실측: 한 코어에 CPU 점유 셋 → 200 회 중 1–13 회 `1 → 3`). 얼린 시계는 창이
// 0 보다 크기만 하면 통과하므로 창 끝 양쪽을 1ns 로 찌른다 — 1ns 앞은 아직 차단, 정각은 허용.
func TestValidateRefetchAllowedAgainAfterRateLimitWindowElapses(t *testing.T) {
	f := newJWTFixture(t)
	const window = 30 * time.Second // 기본값 — 시계를 주입하므로 짧은 창이 필요 없다
	v := f.validator(t, window)
	start := time.Now()
	now := start
	v.opts.now = func() time.Time { return now }

	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("initial: %v", err)
	}
	base := atomic.LoadInt32(f.fetches)

	unknownKid := func(kid string) string {
		return f.sign(t, f.priv, kid, claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	}

	// 창 안 — 첫 번째는 허용(forcedAt 이 찍힌다), 두 번째는 차단.
	if _, err := v.Validate(context.Background(), unknownKid("kX")); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if _, err := v.Validate(context.Background(), unknownKid("kY")); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != base+1 {
		t.Fatalf("창 안에서는 재조회가 한 번뿐이어야 한다: %d → %d", base, got)
	}

	// 창 끝 1ns 앞 — 아직 차단. 창을 줄이는 변이(minRefetch/1000 등)는 여기서 잡힌다.
	now = start.Add(window - time.Nanosecond)
	if _, err := v.Validate(context.Background(), unknownKid("kW")); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != base+1 {
		t.Fatalf("창 끝 1ns 앞에서도 차단돼야 한다(창이 minRefetch 보다 짧다): %d → %d", base, got)
	}

	// 창 정각 — 창이 지났으므로 재조회가 **다시 허용**돼야 한다 — 이것이 위 조건의 false 갈래다.
	now = start.Add(window)
	if _, err := v.Validate(context.Background(), unknownKid("kZ")); err == nil {
		t.Fatal("unknown kid must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got != base+2 {
		t.Fatalf("창이 지나면 재조회가 다시 허용돼야 한다(영구 잠금이면 키 로테이션에서 복구 불가): "+
			"got %d, want %d", got, base+2)
	}
}

// sub 없는 토큰도 통과하고 Subject 는 "" 이다 — 부재 표현은 언어마다 갈린다(java · kotlin · python · ruby 는
// null/None/nil, 나머지 다섯은 ""). 통일은 공개 표면 변경이라 cross-language-surface-divergence 가 소유한다.
func TestValidateSubAbsentGivesEmptySubject(t *testing.T) {
	f := newJWTFixture(t)
	cl := claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))
	cl.Subject = "" // omitempty — the token carries no sub
	vt, err := f.validator(t, time.Minute).Validate(context.Background(), f.sign(t, f.priv, "k1", cl))
	if err != nil {
		t.Fatalf("sub-absent token rejected: %v", err)
	}
	if _, ok := vt.Claims["sub"]; ok || vt.Subject != "" {
		t.Fatalf("subject = %q, claims[sub] present = %v", vt.Subject, ok)
	}
}

func TestValidateRejectsMissingExp(t *testing.T) {
	f := newJWTFixture(t)
	// A validly-signed token with no exp claim must be rejected (not treated as non-expiring).
	tok := f.sign(t, f.priv, "k1", jwt.Claims{Subject: "u", Issuer: testISS,
		Audience: jwt.Audience{"my-client"}, IssuedAt: jwt.NewNumericDate(time.Now())})
	if _, err := f.validator(t, time.Minute).Validate(context.Background(), tok); err == nil {
		t.Fatal("token without exp must be rejected")
	}
}

func TestValidateFetchError(t *testing.T) {
	f := newJWTFixture(t)
	closed := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	closed.Close() // connection refused → fetch error
	v := newValidator(validatorOptions{jwksURI: closed.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30})
	tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), tok); err == nil {
		t.Fatal("JWKS fetch failure must surface as a validation error")
	}
}

func TestValidateInvalidJWKSJSON(t *testing.T) {
	f := newJWTFixture(t)
	bad := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("not-json"))
	}))
	t.Cleanup(bad.Close)
	v := newValidator(validatorOptions{jwksURI: bad.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30})
	tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), tok); err == nil {
		t.Fatal("malformed JWKS body must surface as a validation error")
	}
}

// Validator.fetch 는 resp.StatusCode 를 보지 않았고, jose.JSONWebKeySet 은 `keys` 가 없는 JSON
// 오브젝트도 오류 없이 언마셜한다(빈 키셋). 그래서 게이트웨이/IdP 오류 본문(`{"error":...}`)이
// **신뢰 키 캐시를 빈 것으로 덮어썼다** — 그 뒤로는 정상 토큰까지 전부 거부된다.
// 두 축을 단언한다: (1) 비-2xx 는 오류다 (2) 실패한 재조회가 살아 있는 캐시를 오염시키지 않는다.
func TestValidateJWKSNon2xxDoesNotPoisonCache(t *testing.T) {
	f := newJWTFixture(t)
	var failing int32
	var hits int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		atomic.AddInt32(&hits, 1)
		if atomic.LoadInt32(&failing) == 1 {
			// 상태는 503 이지만 본문은 **유효한 JSON** 이다 — 이것이 정확히 위험한 모양이다.
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusServiceUnavailable)
			_, _ = w.Write([]byte(`{"error":"upstream down"}`))
			return
		}
		_ = json.NewEncoder(w).Encode(jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
			{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
		}})
	}))
	t.Cleanup(srv.Close)

	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Millisecond})

	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("최초 로드는 성공해야 한다: %v", err)
	}

	// IdP 가 죽는다. 알 수 없는 kid 로 강제 재조회를 유발한다.
	atomic.StoreInt32(&failing, 1)
	time.Sleep(3 * time.Millisecond)
	unknown := f.sign(t, f.priv, "kZ", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), unknown); err == nil {
		t.Fatal("알 수 없는 kid + 503 은 거부돼야 한다")
	}
	if atomic.LoadInt32(&hits) < 2 {
		t.Fatalf("재조회가 일어나야 이 테스트가 의미를 갖는다 — hits=%d", atomic.LoadInt32(&hits))
	}

	// 핵심: 살아 있던 키가 오류 본문으로 덮이면 안 된다.
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("실패한 재조회가 신뢰 키 캐시를 오염시켰다 — 이전에 유효하던 토큰이 거부된다: %v", err)
	}
}

// ⚠️ **빈 키셋 200 은 좋은 캐시를 덮어서는 안 된다 — 위 테스트의 나머지 절반이다.**
// #380 은 상태코드 축과 `len(ks.Keys) == 0` 축을 **둘 다** 고쳤는데 테스트는 앞의 것만 덮었다.
// 200 + `{"keys":[]}` 를 주는 것은 키를 전부 회수한 IdP 가 아니라 프록시·WAF·반쯤 뜬 realm 이고,
// 그 절반을 지워도 이 파일의 어떤 테스트도 울지 않았다(감사 실측 2026-09-22). 자매 SDK
// (rust·ruby·php)는 그 절반이 아예 없어 실제로 캐시가 오염됐다 — 같은 커밋이 넷을 함께 고친다.
func TestValidateJWKSEmpty200DoesNotPoisonCache(t *testing.T) {
	f := newJWTFixture(t)
	var empty int32
	var hits int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		atomic.AddInt32(&hits, 1)
		if atomic.LoadInt32(&empty) == 1 {
			// 상태는 200 이고 본문도 유효한 JWKS JSON 이다 — 키만 없다.
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"keys":[]}`))
			return
		}
		_ = json.NewEncoder(w).Encode(jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
			{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
		}})
	}))
	t.Cleanup(srv.Close)

	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Millisecond})

	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("최초 로드는 성공해야 한다: %v", err)
	}

	atomic.StoreInt32(&empty, 1)
	time.Sleep(3 * time.Millisecond)
	unknown := f.sign(t, f.priv, "kZ", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), unknown); err == nil {
		t.Fatal("알 수 없는 kid + 빈 키셋은 거부돼야 한다")
	}
	if atomic.LoadInt32(&hits) < 2 {
		t.Fatalf("재조회가 일어나야 이 테스트가 의미를 갖는다 — hits=%d", atomic.LoadInt32(&hits))
	}

	// 핵심: 빈 200 이 신뢰 키 캐시를 덮으면 안 된다.
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("빈 키셋 200 이 신뢰 키 캐시를 오염시켰다 — 이전에 유효하던 토큰이 거부된다: %v", err)
	}
}

// unreadableJWKs — 이 SDK(go-jose)가 못 읽는 키 다섯 모양. 값은 무작위다(서명에 쓰지 않는다 — 파싱이 거부하는 것은
// kty · 곡선 · 모듈러스 크기다).
func unreadableJWKs(t *testing.T) map[string]string {
	t.Helper()
	rnd := func(n int) []byte {
		b := make([]byte, n)
		if _, err := rand.Read(b); err != nil {
			t.Fatal(err)
		}
		return b
	}
	b64 := base64.RawURLEncoding.EncodeToString
	n4097 := rnd(513)
	n4097[0], n4097[512] = 0x01, n4097[512]|1 // 정확히 4097 비트 · 홀수
	return map[string]string{
		"OKP Ed448":    `{"kty":"OKP","crv":"Ed448","x":"` + b64(rnd(57)) + `","kid":"ed448","use":"sig","alg":"EdDSA"}`,
		"OKP X25519":   `{"kty":"OKP","crv":"X25519","x":"` + b64(rnd(32)) + `","kid":"x25519","use":"enc"}`,
		"EC P-192":     `{"kty":"EC","crv":"P-192","x":"` + b64(rnd(24)) + `","y":"` + b64(rnd(24)) + `","kid":"p192","use":"sig"}`,
		"RSA 4097 bit": `{"kty":"RSA","n":"` + b64(n4097) + `","e":"AQAB","kid":"rsa4097","use":"sig","alg":"RS256"}`,
		"unknown kty":  `{"kty":"XYZ","kid":"xyz","use":"sig"}`,
	}
}

// ⚠️ **못 읽는 키 하나가 키셋 전체를 버리면 안 된다**(RFC 7517 §5 — 이해 못 하는 kty · 범위 밖 값의 키는 무시한다).
// 한 번에 풀던 동안 그 키 하나가 전체를 거부해, 지원되는 RS256 키로 서명한 토큰까지 거부됐다 — Keycloak 26.6 은
// eddsa-generated 의 Ed448 키를 JWKS 에 낸다(등록부 jwks-unsupported-key-rejects-set · 실측은 PR #998 본문).
// 못 읽는 키를 **앞**에 둔다 — 순서대로 풀다 멈추는 구현이 정상 키에 닿기 전에 서는지 본다.
func TestValidateJWKSSkipsKeysItCannotRead(t *testing.T) {
	f := newJWTFixture(t)
	good, err := json.Marshal(jose.JSONWebKey{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"})
	if err != nil {
		t.Fatal(err)
	}
	for name, bad := range unreadableJWKs(t) {
		t.Run(name, func(t *testing.T) {
			// 전제 — go-jose 가 그 키를 정말 못 읽는다(아니면 이 칸은 아무것도 재지 않는다).
			var k jose.JSONWebKey
			if json.Unmarshal([]byte(bad), &k) == nil {
				t.Fatalf("go-jose 가 %s 를 읽는다 — 못 읽는 키가 아니다", name)
			}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				_, _ = w.Write([]byte(`{"keys":[` + bad + `,` + string(good) + `]}`))
			}))
			t.Cleanup(srv.Close)
			v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
				allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Minute})
			tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
			if _, err := v.Validate(context.Background(), tok); err != nil {
				t.Fatalf("못 읽는 키(%s)는 건너뛰어야 한다 — 키셋 전체를 버렸다: %v", name, err)
			}
		})
	}
}

// 대조 — 쓸 수 있는 키가 하나도 없는 200 은 여전히 거부하고, 빈 키셋처럼 좋은 캐시를 덮지 않는다(설치하면 검증기가
// 눈이 먼다). 건너뛰기가 「다 건너뛰고 빈 키셋을 설치」로 새면 이 테스트가 운다.
func TestValidateJWKSWithOnlyUnreadableKeysIsRejectedAndDoesNotPoisonCache(t *testing.T) {
	f := newJWTFixture(t)
	u := unreadableJWKs(t)
	unusableBody := `{"keys":[` + u["OKP Ed448"] + `,` + u["unknown kty"] + `]}`
	var unusable int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if atomic.LoadInt32(&unusable) == 1 {
			_, _ = w.Write([]byte(unusableBody))
			return
		}
		_ = json.NewEncoder(w).Encode(jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
			{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
		}})
	}))
	t.Cleanup(srv.Close)
	// 첫 강제 재조회는 창에 걸리지 않는다(forcedAt 이 비어 있다) — 그래서 1분 창으로도 아래 재조회가 난다.
	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Minute})

	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("최초 로드는 성공해야 한다: %v", err)
	}
	atomic.StoreInt32(&unusable, 1)
	unknown := f.sign(t, f.priv, "kZ", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	_, err := v.Validate(context.Background(), unknown)
	var te *TransportError
	if !errors.As(err, &te) || !strings.Contains(te.Msg, "no usable keys") {
		t.Fatalf("쓸 수 있는 키가 없는 키셋은 TransportError(no usable keys)여야 한다: %v", err)
	}
	// 원인을 잃지 않는다 — 첫 키(Ed448)를 go-jose 가 거부한 오류가 사슬에 남는다.
	if !errors.Is(err, jose.ErrUnsupportedKeyType) {
		t.Fatalf("첫 키의 거부 원인이 사슬에 없다: %v", err)
	}
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("못 읽는 키만 있는 200 이 신뢰 키 캐시를 덮었다: %v", err)
	}
}

// ⚠️ **go-jose 가 거부한 키는 절대 쓰지 않는다** — go-jose 는 x5u · x5t 검사에서 실패하기 **전에** 키를 채운다
// (v4.1.9 jwk.go). 「채워진 키는 쓴다」로 새면, 같은 kid 를 단 위조 키가 진짜 키보다 앞에 와 위조 토큰이 통과하고
// 진짜 토큰이 거부된다(PR #998 독립 레그가 찾은 변이: `err == nil || k.Key != nil`).
func TestValidateJWKSKeyGoJoseRefusedIsNeverUsedEvenIfFilledIn(t *testing.T) {
	f := newJWTFixture(t)
	forged, err := json.Marshal(jose.JSONWebKey{Key: &f.other.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"})
	if err != nil {
		t.Fatal(err)
	}
	// 크기가 틀린 x5t(1 바이트) — go-jose 는 키를 채운 뒤 「x5t header is of incorrect size」로 거부한다.
	refused := `{"x5t":"AA",` + strings.TrimPrefix(string(forged), "{")
	var k jose.JSONWebKey
	if err := json.Unmarshal([]byte(refused), &k); err == nil || k.Key == nil {
		t.Fatalf("전제가 무너졌다 — go-jose 가 거부하되 키를 채워야 한다 (err=%v, key=%v)", err, k.Key != nil)
	}
	good, err := json.Marshal(jose.JSONWebKey{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"})
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"keys":[` + refused + `,` + string(good) + `]}`))
	}))
	t.Cleanup(srv.Close)
	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30, minRefetch: time.Minute})

	cl := claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))
	if _, err := v.Validate(context.Background(), f.sign(t, f.other, "k1", cl)); err == nil {
		t.Fatal("go-jose 가 거부한 키로 서명한 위조 토큰이 통과했다")
	}
	if _, err := v.Validate(context.Background(), f.sign(t, f.priv, "k1", cl)); err != nil {
		t.Fatalf("진짜 k1 토큰이 거부됐다 — 거부된 키가 키셋에 들어갔다: %v", err)
	}
}

// 크기 상한. 상한이 없으면 공격자가 영향을 줄 수 있는 엔드포인트에 대한 무제한 ReadAll 이
// 메모리 DoS 다. 경계 양쪽을 함께 재서 상한이 실재함을 보인다(공허한 통과 방지).
func TestValidateJWKSBodySizeCap(t *testing.T) {
	for _, tc := range []struct {
		name    string
		padding int
		wantErr bool
	}{
		{"상한_이내", 0, false},
		{"상한_초과", jwksMaxBytes, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := newJWTFixture(t)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				ks := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
					{Key: &f.priv.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
				}}
				b, _ := json.Marshal(ks)
				if tc.padding > 0 {
					// `keys` 는 유효하게 두고 무시되는 멤버로만 부풀린다 — 파싱 실패가 아니라
					// **크기**로 거부되는지를 재기 위해서다.
					pad := strings.Repeat("A", tc.padding)
					b = append([]byte(`{"pad":"`+pad+`",`), b[1:]...)
				}
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write(b)
			}))
			t.Cleanup(srv.Close)

			v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
				allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30})
			tok := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
			_, err := v.Validate(context.Background(), tok)

			if tc.wantErr && err == nil {
				t.Fatalf("%d 바이트 초과 응답은 거부돼야 한다", jwksMaxBytes)
			}
			if !tc.wantErr && err != nil {
				t.Fatalf("상한 이내 응답은 통과해야 한다 — 상한이 너무 낮으면 정상 JWKS 가 죽는다: %v", err)
			}
		})
	}
}

func TestValidateRefetchStillUnknownKid(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Millisecond) // tiny window → refetch allowed
	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("initial: %v", err)
	}
	before := atomic.LoadInt32(f.fetches)
	time.Sleep(3 * time.Millisecond)
	unknown := f.sign(t, f.priv, "kZ", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), unknown); err == nil {
		t.Fatal("unknown kid absent after refetch must be rejected")
	}
	if got := atomic.LoadInt32(f.fetches); got <= before {
		t.Fatalf("expected a refetch (window elapsed): %d → %d", before, got)
	}
}

func TestValidateKeyRotationRecovery(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Millisecond) // tiny window → rotation refetch allowed
	good := f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), good); err != nil {
		t.Fatalf("initial: %v", err)
	}
	f.rotateTo() // JWKS now serves k2 (signed by f.other)
	time.Sleep(3 * time.Millisecond)
	rotated := f.sign(t, f.other, "k2", claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)))
	if _, err := v.Validate(context.Background(), rotated); err != nil {
		t.Fatalf("key rotation must be recovered via refetch: %v", err)
	}
}

// ⚠️ 여기부터가 콜드 캐시 + IdP 장애 축이다. minRefetch(30초) 게이트는 *캐시가 찬 뒤*
// 미해결 kid 홍수만 막는다 — 캐시가 비어 있고 fetch 가 계속 실패하면 그 게이트에 닿지도
// 못한다. 실측(2026-09-04): 20회 조회 → IdP 요청 **20건**, 7개 언어 동일.

// failingJWKS returns a server that always answers 503, plus its hit counter.
func failingJWKS(t *testing.T) (*httptest.Server, *int32) {
	t.Helper()
	var hits int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		atomic.AddInt32(&hits, 1)
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	t.Cleanup(srv.Close)
	return srv, &hits
}

// ⚠️ 시계는 주입하고 조회마다 명시적으로 민다. 실시간이면 첫 실패 뒤 창(0.2초 × jitter [0.5, 1.0) =
// 0.1–0.2초)보다 긴 정지 한 번이 다음 조회를 내보내 `got 2` 가 된다(실측: 첫 조회 뒤 250ms → 3/3 실패).
// 얼리기만 하면 창이 0 보다 크기만 해도 통과하므로, 스무 조회를 첫 창의 하한(0.1초) 안에 5ms 간격으로 편다.
func TestJWKSFailedFetchBackoffBoundsColdRetries(t *testing.T) {
	srv, hits := failingJWKS(t)
	now := time.Now()
	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30,
		minRefetch: 30 * time.Second, now: func() time.Time { return now }})

	for i := 0; i < 20; i++ {
		if _, err := v.resolveKey(context.Background(), "k1"); err == nil {
			t.Fatalf("lookup %d must fail while the IdP is down", i)
		}
		now = now.Add(5 * time.Millisecond) // 마지막 조회가 첫 실패 +95ms — 어느 jitter 에서도 창 안
	}
	if got := atomic.LoadInt32(hits); got != 1 {
		t.Fatalf("cold cache + failing IdP: 20 lookups must collapse to one outbound request, got %d", got)
	}
}

// ⚠️ **이 테스트를 지우지 말 것 — 위 단언은 「한 번 실패하면 영원히 차단」으로도 통과한다.**
// 그 동작은 원래 결함보다 나쁘다(IdP 가 복구돼도 SDK 가 영영 못 쓴다).
func TestJWKSBackoffExpiresAndAllowsRetry(t *testing.T) {
	srv, hits := failingJWKS(t)
	now := time.Now()
	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30,
		minRefetch: 30 * time.Second, now: func() time.Time { return now }})

	if _, err := v.resolveKey(context.Background(), "k1"); err == nil {
		t.Fatal("first lookup must fail")
	}
	if got := atomic.LoadInt32(hits); got != 1 {
		t.Fatalf("first lookup must go out once, got %d", got)
	}

	// 창 안 — 네트워크로 나가지 않고 즉시 실패한다(sleep 하지 않는다).
	_, err := v.resolveKey(context.Background(), "k1")
	if err == nil || !strings.Contains(err.Error(), "backing off") {
		t.Fatalf("inside the window the error must say backing off, got %v", err)
	}
	if got := atomic.LoadInt32(hits); got != 1 {
		t.Fatalf("inside the window nothing may reach the IdP, got %d", got)
	}

	// 창을 넘기면(상한 5초보다 크게 민다) 다시 나간다.
	now = now.Add(10 * time.Second)
	if _, err := v.resolveKey(context.Background(), "k1"); err == nil {
		t.Fatal("after the window the lookup still fails, but for transport reasons")
	}
	if got := atomic.LoadInt32(hits); got != 2 {
		t.Fatalf("after the window one more request must go out, got %d", got)
	}
}

// ⚠️ 대조군 둘째 — 성공이 실패 카운터를 되돌리지 않으면 오래 산 프로세스에서 백오프가
// 상한까지 올라간 채 영영 내려오지 않는다.
func TestJWKSSuccessResetsFailureCounter(t *testing.T) {
	f := newJWTFixture(t)
	now := time.Now()
	var down int32 = 1
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if atomic.LoadInt32(&down) == 1 {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		f.jwksSrv.Config.Handler.ServeHTTP(w, r)
	}))
	t.Cleanup(srv.Close)

	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30,
		minRefetch: 30 * time.Second, now: func() time.Time { return now }})

	if _, err := v.resolveKey(context.Background(), "k1"); err == nil {
		t.Fatal("first lookup must fail")
	}
	v.mu.Lock()
	failures := v.failures
	v.mu.Unlock()
	if failures != 1 {
		t.Fatalf("a failed fetch must count, got %d", failures)
	}

	atomic.StoreInt32(&down, 0)
	now = now.Add(10 * time.Second)
	if _, err := v.resolveKey(context.Background(), "k1"); err != nil {
		t.Fatalf("the IdP recovered, the lookup must succeed: %v", err)
	}
	v.mu.Lock()
	failures, zero := v.failures, v.lastFailure.IsZero()
	v.mu.Unlock()
	if failures != 0 || !zero {
		t.Fatalf("a successful fetch must reset the counter and the timestamp, got %d / zero=%v",
			failures, zero)
	}
}

// ⚠️ 창 크기 — 실패 백오프의 **크기**는 이 시험 전에는 아무 시험도 재지 않았다(실측, main 2e0742f: 기준값
// 200ms→200µs · 두 배 제거 · 기준값 2초 셋 다 `go test ./...` 통과). jitter 는 실패마다 벽시계 나노초에서
// 뽑으므로([0.5, 0.9999995]) 탐침은 **모든 jitter 에서** 갈라야 한다:
//
//	실패 1 뒤 창 0.2초 × j ∈ [100ms, 199.9999ms] → +100ms−1ns 는 안 · +200ms−1ns 는 밖
//	실패 2 뒤 창 0.4초 × j ∈ [200ms, 399.9998ms] → +200ms−1ns 는 안(두 배를 잃은 창이면 밖) · +400ms−1ns 는 밖
func TestJWKSFailedFetchBackoffWindowHoldsItsMinimumAndDoubles(t *testing.T) {
	srv, hits := failingJWKS(t)
	start := time.Now()
	now := start
	v := newValidator(validatorOptions{jwksURI: srv.URL, issuer: testISS, audience: "my-client",
		allowedAlgs: []jose.SignatureAlgorithm{jose.RS256}, clockSkewSec: 30,
		minRefetch: 30 * time.Second, now: func() time.Time { return now }})
	probe := func(at time.Time, want int32, why string) {
		t.Helper()
		now = at
		_, err := v.resolveKey(context.Background(), "k1")
		if err == nil {
			t.Fatalf("%s: the lookup must fail while the IdP is down", why)
		}
		if got := atomic.LoadInt32(hits); got != want {
			t.Fatalf("%s: IdP 요청 %d 건, 기대 %d (%v)", why, got, want, err)
		}
	}
	const ns = time.Nanosecond

	probe(start, 1, "실패 1")
	probe(start.Add(100*time.Millisecond-ns), 1, "첫 창이 0.1초보다 짧다")
	second := start.Add(200*time.Millisecond - ns)
	probe(second, 2, "첫 창이 0.2초보다 길다")
	probe(second.Add(200*time.Millisecond-ns), 2, "둘째 창이 첫 창의 두 배(0.2초 이상)가 아니다")
	probe(second.Add(400*time.Millisecond-ns), 3, "둘째 창이 0.4초보다 길다")
}

// The inbound length cap (jwtMaxBytes): T1 pins its message and its place — first, before go-jose decodes anything
// and before the JWKS is loaded — T2 its bound (">", not ">="), T3 that genuine tokens up to it still validate.

// TestValidateRejectsTokenOverTheCapBeforeDecoding (T1): the input is garbage a decoder refuses as malformed, so the
// cap's own message proves the length was looked at first; the validator is cold, so the refusal sent no request.
func TestValidateRejectsTokenOverTheCapBeforeDecoding(t *testing.T) {
	f := newJWTFixture(t)
	over := strings.Repeat("a", jwtMaxBytes-1) + ".."
	if len(over) != jwtMaxBytes+1 {
		t.Fatalf("fixture: %d bytes, want %d", len(over), jwtMaxBytes+1)
	}
	_, err := f.validator(t, time.Minute).Validate(context.Background(), over)
	var tve *TokenValidationError
	if !errors.As(err, &tve) {
		t.Fatalf("want *TokenValidationError, got %T: %v", err, err)
	}
	if !strings.Contains(err.Error(), "exceeds 256000 bytes") {
		t.Fatalf("a token over the cap must be refused by the cap, before it is decoded: %v", err)
	}
	if n := atomic.LoadInt32(f.fetches); n != 0 {
		t.Fatalf("a token refused by the cap must not reach the IdP, JWKS fetches = %d", n)
	}
}

// TestValidateLeavesTokenAtTheCapToTheDecoder (T2): the same garbage at exactly the cap passes the length check and
// is refused by the decoder instead.
func TestValidateLeavesTokenAtTheCapToTheDecoder(t *testing.T) {
	f := newJWTFixture(t)
	at := strings.Repeat("a", jwtMaxBytes-2) + ".."
	if len(at) != jwtMaxBytes {
		t.Fatalf("fixture: %d bytes, want %d", len(at), jwtMaxBytes)
	}
	_, err := f.validator(t, time.Minute).Validate(context.Background(), at)
	var tve *TokenValidationError
	if !errors.As(err, &tve) {
		t.Fatalf("want *TokenValidationError, got %T: %v", err, err)
	}
	if strings.Contains(err.Error(), "exceeds") {
		t.Fatalf("a token of exactly %d bytes must reach the decoder, not the cap: %v", jwtMaxBytes, err)
	}
}

// TestValidateAcceptsGenuineTokensUpToTheCap (T3): a genuine token just under the cap validates, and so does one as
// long as the longest bearer Keycloak 26.6 accepts with default settings (65,459 bytes).
func TestValidateAcceptsGenuineTokensUpToTheCap(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	for _, target := range []int{jwtMaxBytes, 65459} {
		tok := f.signPadded(t, target)
		if len(tok) > target || len(tok) < target-8 {
			t.Fatalf("fixture: %d bytes, want [%d, %d]", len(tok), target-8, target)
		}
		if _, err := v.Validate(context.Background(), tok); err != nil {
			t.Fatalf("a genuine %d-byte token must validate: %v", len(tok), err)
		}
	}
}

// signPadded signs a genuine token (the fixture's key, kid k1, valid claims) whose extra "pad" claim makes it between
// target-8 and target bytes long.
func (f *jwtFixture) signPadded(t *testing.T, target int) string {
	t.Helper()
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: f.priv},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatalf("signer: %v", err)
	}
	cl := claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))
	for pad := 0; ; {
		tok, err := jwt.Signed(sig).Claims(cl).Claims(map[string]any{"typ": "Bearer", "pad": strings.Repeat("x", pad)}).Serialize()
		if err != nil {
			t.Fatalf("serialize: %v", err)
		}
		switch {
		case len(tok) > target:
			pad-- // one payload byte is one or two base64url characters, so this cannot step past the window
		case len(tok) < target-8:
			pad += (target - len(tok)) * 3 / 4 // base64url: four characters per three payload bytes
		default:
			return tok
		}
	}
}

// ── Token kinds: the access path accepts only typ Bearer or DPoP (ignoring ASCII case, the five other Keycloak kinds
// refused by name), the id_token path accepts only typ "ID" and judges azp (validator cells) ──
//
// The typ claim Keycloak 26 puts on each token (org.keycloak.util.TokenUtil, keycloak-client-common-synced 26.0.12):
// Bearer and DPoP are access tokens; ID, Refresh, Offline, Logout and Serialized-ID are not. Before the fix the
// validator read neither typ nor azp, so an id_token ("ID") and a back-channel logout token ("Logout") passed Validate,
// and so did an id_token with several audiences whose azp was another client (measured). The id_token path then judged
// no typ at all, so an access token whose aud and azp both name the client passed it. The access path then refused
// only the five, so a realm-signed token with no typ — the JARM authorization response JWT (aud = the client id) —
// still passed it. Which path applies which check is pinned on the facade in auth_test.go.

// nonAccessTypes are the five Keycloak token types that are not access tokens.
var nonAccessTypes = []string{"ID", "Refresh", "Offline", "Logout", "Serialized-ID"}

// msgNotAnIDToken is the id_token path's refusal of a payload typ that is not exactly "ID". It is constant: typ is
// whatever the token's minter chose, so it is never quoted (azp is not either).
const msgNotAnIDToken = `claims: not an id_token (typ is not "ID")`

// signWith signs cl with the fixture's key under kid k1, extra merged into the payload (typ, azp, a replaced aud …).
func (f *jwtFixture) signWith(t *testing.T, cl jwt.Claims, extra map[string]any) string {
	t.Helper()
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: f.priv},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatalf("signer: %v", err)
	}
	s, err := jwt.Signed(sig).Claims(cl).Claims(extra).Serialize()
	if err != nil {
		t.Fatalf("serialize: %v", err)
	}
	return s
}

// TestValidateRefusesAKeycloakTokenThatIsNotAnAccessToken pins (A): with the signature, iss, aud and exp right, a
// Keycloak token of another kind still does not pass Validate. The refusal is a claims failure: no cause, and no
// JWKS refetch.
func TestValidateRefusesAKeycloakTokenThatIsNotAnAccessToken(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	for _, typ := range nonAccessTypes {
		cl := claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))
		_, err := v.Validate(context.Background(), f.signWith(t, cl, map[string]any{"typ": typ}))
		var tve *TokenValidationError
		if !errors.As(err, &tve) {
			t.Fatalf("typ %q: want *TokenValidationError, got %v", typ, err)
		}
		if want := "claims: not an access token (typ " + typ + ")"; tve.Msg != want || tve.Cause != nil {
			t.Fatalf("typ %q: got Msg=%q Cause=%v, want Msg=%q and no cause", typ, tve.Msg, tve.Cause, want)
		}
	}
	if n := atomic.LoadInt32(f.fetches); n != 1 {
		t.Fatalf("a claims failure must not refetch the JWKS: /certs=%d, want 1", n)
	}
}

// msgNotBearerOrDPoP is the access path's refusal of every typ that is neither one of the five Keycloak kinds above
// nor Bearer/DPoP. Constant: a typ outside the five is whatever the token's minter chose, so it is never quoted.
const msgNotBearerOrDPoP = "claims: not an access token (typ is not Bearer or DPoP)"

// TestValidateAcceptsOnlyBearerOrDPoP pins (A) as Keycloak's own allow-list (TokenVerifier.TokenTypeCheck compares
// with equalsIgnoreCase, DPoPUtil allows Bearer and DPoP): a payload typ that is a string equal to Bearer or DPoP
// ignoring ASCII case passes — Keycloak lower-cases it to "bearer" under the client option "use lower-case bearer
// type in token responses". Anything else is refused with one constant message: absent (the JARM authorization
// response JWT carries no typ), not a string, RFC 9068's at+jwt, another case of a known kind, an exact-match miss,
// a non-ASCII look-alike. A claims failure: no cause, no JWKS refetch.
func TestValidateAcceptsOnlyBearerOrDPoP(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	cl := func() jwt.Claims { return claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute)) }
	for _, typ := range []string{"Bearer", "bearer", "BEARER", "DPoP", "dpop", "DPOP"} {
		if _, err := v.Validate(context.Background(), f.signWith(t, cl(), map[string]any{"typ": typ})); err != nil {
			t.Errorf("typ %q: an access token must pass, got %v", typ, err)
		}
	}
	const canary = "x-canary-typ-5Q2W"
	for name, extra := range map[string]map[string]any{
		"absent":                {},
		"at+jwt":                {"typ": "at+jwt"},
		"arbitrary string":      {"typ": canary},
		"empty":                 {"typ": ""},
		"trailing space":        {"typ": "Bearer "},
		"another case of ID":    {"typ": "id"},
		"exact-match miss":      {"typ": "Logout "},
		"fullwidth look-alike":  {"typ": "Ｂｅａｒｅｒ"},
		"null":                  {"typ": nil},
		"array":                 {"typ": []string{"Bearer"}},
		"number":                {"typ": 1},
		"boolean":               {"typ": true},
		"object":                {"typ": map[string]any{"typ": "Bearer"}},
		"JARM response, no typ": {"code": "c0de", "state": "st4te"},
	} {
		_, err := v.Validate(context.Background(), f.signWith(t, cl(), extra))
		var tve *TokenValidationError
		if !errors.As(err, &tve) || tve.Msg != msgNotBearerOrDPoP || tve.Cause != nil {
			t.Errorf("%s: want Msg=%q and no cause, got %v", name, msgNotBearerOrDPoP, err)
			continue
		}
		if strings.Contains(err.Error(), canary) {
			t.Errorf("%s: the refusal quotes the token's typ: %v", name, err)
		}
	}
	if n := atomic.LoadInt32(f.fetches); n != 1 {
		t.Fatalf("a claims failure must not refetch the JWKS: /certs=%d, want 1", n)
	}
}

// TestValidateJudgesTypAfterTheSharedChecks: (A) runs once every shared check has passed — a token that fails one of
// them keeps that check's refusal.
func TestValidateJudgesTypAfterTheSharedChecks(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	typID := map[string]any{"typ": "ID"}
	for want, tok := range map[error]string{
		jwt.ErrInvalidAudience: f.signWith(t, claims(jwt.Audience{"other-client"}, testISS, time.Now().Add(5*time.Minute)), typID),
		jwt.ErrExpired:         f.signWith(t, claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(-5*time.Minute)), typID),
	} {
		if _, err := v.Validate(context.Background(), tok); !errors.Is(err, want) {
			t.Errorf("want the shared check's refusal (%v), got %v", want, err)
		}
	}
}

// TestValidateLeavesAzpAlone: (B) never applies to Validate — an access token's azp is the client that requested it,
// which legitimately differs from the expected audience, and several audiences do not require one.
func TestValidateLeavesAzpAlone(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute)
	exp := time.Now().Add(5 * time.Minute)
	bearer := func(extra map[string]any) map[string]any { extra["typ"] = "Bearer"; return extra } // an access token's typ
	for name, tok := range map[string]string{
		"several auds, no azp":      f.signWith(t, claims(jwt.Audience{"my-client", "other"}, testISS, exp), bearer(map[string]any{})),
		"several auds, foreign azp": f.signWith(t, claims(jwt.Audience{"my-client", "other"}, testISS, exp), bearer(map[string]any{"azp": "frontend"})),
		"single aud, foreign azp":   f.signWith(t, claims(jwt.Audience{"my-client"}, testISS, exp), bearer(map[string]any{"azp": "x"})),
	} {
		if _, err := v.Validate(context.Background(), tok); err != nil {
			t.Errorf("%s: an access token's azp is not judged, got %v", name, err)
		}
	}
}

// TestIDTokenValidatorAcceptsOnlyTypID pins the id_token path's kind rule: the payload typ must be exactly the string
// "ID" — what Keycloak 26.6 puts on every id_token it issues (TokenManager.AccessTokenResponseBuilder.generateIDToken).
// An allow-list of one, matched exactly: an access token may be typed "bearer" in lowercase (the client option "use
// lower-case bearer type"), which a deny-list of "Bearer" would miss. Any other typ — another string,
// another case, absent, not a string — is refused with one constant message, as a claims failure: no cause, and no
// JWKS refetch.
func TestIDTokenValidatorAcceptsOnlyTypID(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute).forIDToken("my-client")
	cl := claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(5*time.Minute))
	vt, err := v.Validate(context.Background(), f.signWith(t, cl, map[string]any{"typ": "ID"}))
	if err != nil {
		t.Fatalf("an id_token typed ID must pass the id_token check: %v", err)
	}
	if vt.Claims["typ"] != "ID" {
		t.Fatalf("typ claim: %v", vt.Claims["typ"])
	}
	for name, extra := range map[string]map[string]any{
		"absent":         {},
		"Bearer":         {"typ": "Bearer"},
		"bearer":         {"typ": "bearer"},
		"DPoP":           {"typ": "DPoP"},
		"at+jwt":         {"typ": "at+jwt"},
		"Refresh":        {"typ": "Refresh"},
		"Offline":        {"typ": "Offline"},
		"Logout":         {"typ": "Logout"},
		"Serialized-ID":  {"typ": "Serialized-ID"},
		"case-sensitive": {"typ": "id"},
		"exact match":    {"typ": "ID "},
		"empty":          {"typ": ""},
		"null":           {"typ": nil},
		"array":          {"typ": []string{"ID"}},
		"number":         {"typ": 1},
		"boolean":        {"typ": true},
		"object":         {"typ": map[string]any{"typ": "ID"}},
	} {
		_, err := v.Validate(context.Background(), f.signWith(t, cl, extra))
		var tve *TokenValidationError
		if !errors.As(err, &tve) || tve.Msg != msgNotAnIDToken || tve.Cause != nil {
			t.Errorf("typ %s: want Msg=%q and no cause, got %v", name, msgNotAnIDToken, err)
		}
	}
	if n := atomic.LoadInt32(f.fetches); n != 1 {
		t.Fatalf("a claims failure must not refetch the JWKS: /certs=%d, want 1", n)
	}
}

// TestIDTokenValidatorJudgesTypAfterTheSharedChecks: the kind rule runs once every shared check has passed — a token
// that fails one of them keeps that check's refusal, whatever its typ.
func TestIDTokenValidatorJudgesTypAfterTheSharedChecks(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute).forIDToken("my-client")
	typBearer := map[string]any{"typ": "Bearer"}
	for want, tok := range map[error]string{
		jwt.ErrInvalidAudience: f.signWith(t, claims(jwt.Audience{"other-client"}, testISS, time.Now().Add(5*time.Minute)), typBearer),
		jwt.ErrExpired:         f.signWith(t, claims(jwt.Audience{"my-client"}, testISS, time.Now().Add(-5*time.Minute)), typBearer),
	} {
		if _, err := v.Validate(context.Background(), tok); !errors.Is(err, want) {
			t.Errorf("want the shared check's refusal (%v), got %v", want, err)
		}
	}
}

// TestIDTokenValidatorAppliesOIDCAzpRules pins (B), OIDC Core §3.1.3.7 steps 4–5: with several audiences azp must be
// present, and a present azp must be a string equal to the client id — the id_token validator's audience.
func TestIDTokenValidatorAppliesOIDCAzpRules(t *testing.T) {
	f := newJWTFixture(t)
	v := f.validator(t, time.Minute).forIDToken("my-client")
	exp := time.Now().Add(5 * time.Minute)
	const mismatch, missing = "claims: authorized party (azp) mismatch", "claims: missing azp claim for multiple audiences"
	for _, tc := range []struct {
		name  string
		aud   jwt.Audience
		extra map[string]any
		want  string // "" = accepted
	}{
		{"single aud, no azp", jwt.Audience{"my-client"}, map[string]any{}, ""},
		{"one-element aud array, no azp", jwt.Audience{"my-client"}, map[string]any{"aud": []string{"my-client"}}, ""},
		{"single aud, azp is the client", jwt.Audience{"my-client"}, map[string]any{"azp": "my-client"}, ""},
		{"several auds, azp is the client", jwt.Audience{"my-client", "other"}, map[string]any{"azp": "my-client"}, ""},
		{"single aud, foreign azp", jwt.Audience{"my-client"}, map[string]any{"azp": "evil"}, mismatch},
		{"several auds, no azp", jwt.Audience{"my-client", "evil"}, map[string]any{}, missing},
		{"several auds, foreign azp", jwt.Audience{"my-client", "evil"}, map[string]any{"azp": "evil"}, mismatch},
		{"null azp", jwt.Audience{"my-client"}, map[string]any{"azp": nil}, mismatch},
		{"azp not a string", jwt.Audience{"my-client"}, map[string]any{"azp": []string{"my-client"}}, mismatch},
	} {
		tc.extra["typ"] = "ID" // a Keycloak id_token — the typ rule is TestIDTokenValidatorAcceptsOnlyTypID
		_, err := v.Validate(context.Background(), f.signWith(t, claims(tc.aud, testISS, exp), tc.extra))
		if tc.want == "" {
			if err != nil {
				t.Errorf("%s: must pass, got %v", tc.name, err)
			}
			continue
		}
		var tve *TokenValidationError
		if !errors.As(err, &tve) || tve.Msg != tc.want || tve.Cause != nil {
			t.Errorf("%s: want Msg=%q and no cause, got %v", tc.name, tc.want, err)
		}
	}
	// (B) runs once the shared checks have passed: an id_token that does not name the client keeps the audience
	// refusal, azp or not.
	tok := f.signWith(t, claims(jwt.Audience{"evil", "other"}, testISS, exp), map[string]any{"typ": "ID"})
	if _, err := v.Validate(context.Background(), tok); !errors.Is(err, jwt.ErrInvalidAudience) {
		t.Errorf("foreign audiences: want the audience refusal, got %v", err)
	}
}
