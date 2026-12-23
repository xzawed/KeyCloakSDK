package keycloak

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// jwksMaxBytes bounds a JWKS response body. 51200 is Nimbus's RemoteJWKSet.DEFAULT_HTTP_SIZE_LIMIT
// — the only value in this stack with an external justification, and the same bound the JVM SDKs
// lose when they call the two-arg DefaultResourceRetriever constructor.
const jwksMaxBytes = 51200

// jwtMaxBytes bounds the length of a token handed to Validate — an access token, or the id_token ExchangeCode checks —
// and is checked before anything else touches it: before go-jose splits or decodes it and before the JWKS is loaded.
// jwt.ParseSigned decodes the protected header (unknown members into interface{}) up to three times before any key
// is looked up, so a forged token made the validator allocate about 54 bytes per input byte (measured), and
// net/http accepts a 1 MiB request header by default. 256,000 is Microsoft.IdentityModel's
// DefaultMaximumTokenSizeInBytes and about 3.9 times the longest bearer Keycloak 26.6 accepts with default
// settings (65,459 bytes), so no token that server accepts is refused. ⚠️ Do not borrow tokenResponseMaxBytes:
// that cap bounds a body read, and this one bounds a decode that costs tens of bytes per input byte.
//
// ⚠️ A plain decimal literal on purpose — the nine SDKs share this value and a cross-language guard reads it.
const jwtMaxBytes = 256000

// jwksMaxAgeSeconds is how long a key set obtained by a successful JWKS fetch is used, counted from the moment that
// fetch completed on the gate clock (opts.now — time.Now, monotonic). Once that age is reached the cache is treated
// exactly like a cold one: the next lookup misses, and fetchFor starts the cold load — the same flight, the same
// failure backoff, no forced-refetch window. If that fetch fails the validation fails: the expired keys are never used
// again, not even during an IdP outage. A successful forced refetch replaces the set and restarts the age too.
//
// ⚠️ A plain decimal literal on purpose — the nine SDKs share this value and a cross-language guard reads it.
const jwksMaxAgeSeconds = 300

// verifiableSignatureAlgorithms is every JWS alg the Validator verifies with a public JWKS key — go-jose's signature
// algorithms (it exports no list) minus HS* (a JWKS is public, so fetch drops oct keys and Validate refuses HS) and minus
// ML-DSA (go-jose needs Go 1.27; the module floor is 1.26). go-jose has no "none". Config.check refuses a configured
// name outside it, exact case — otherwise the client constructed and then rejected every token
// (TestUnsupportedSignatureAlgorithmSetEveryMemberVerifies signs a token with each one).
var verifiableSignatureAlgorithms = []jose.SignatureAlgorithm{
	jose.RS256, jose.RS384, jose.RS512, jose.PS256, jose.PS384, jose.PS512, jose.ES256, jose.ES384, jose.ES512, jose.EdDSA,
}

// errSymmetricJWK is why a JWKS oct element is skipped — see fetch.
var errSymmetricJWK = errors.New("symmetric (oct) key: a JWKS is public, so it is never a verification key")

// tokenKind selects the checks that follow the shared ones (signature, iss, aud, exp/nbf) — they differ per kind.
type tokenKind int

const (
	// kindAccess is the zero value, so a Validator built without a kind judges typ: one that forgets its kind
	// refuses an id_token rather than letting another kind of token through Validate. typ must be Bearer or DPoP.
	kindAccess tokenKind = iota
	// kindIDToken is the id_token ValidateIDToken checks (and ExchangeCode, through it): typ exactly "ID", then azp
	// (OIDC Core §3.1.3.7 steps 4–5).
	kindIDToken
)

// nonAccessTokenTypes are the typ claim values Keycloak puts on the tokens that are not access tokens:
// org.keycloak.util.TokenUtil (keycloak-client-common-synced 26.0.12) less its two access types, Bearer and DPoP.
// Matched exactly, case included — only to name the kind in the refusal; the access check itself is the allow-list
// below.
var nonAccessTokenTypes = map[string]bool{"ID": true, "Refresh": true, "Offline": true, "Logout": true, "Serialized-ID": true}

// isAccessTokenType reports whether typ is an access token's — Bearer or DPoP, ignoring ASCII case, as Keycloak's own
// resource-side check reads it (TokenVerifier.TokenTypeCheck · DPoPUtil). Keycloak writes Bearer, lower-cased to
// "bearer" under the client option "use lower-case bearer type in token responses". ASCII only: a non-ASCII byte never
// equals one of the lower-case targets.
func isAccessTokenType(typ string) bool {
	for _, want := range [...]string{"bearer", "dpop"} {
		if len(typ) != len(want) {
			continue
		}
		equal := true
		for i := 0; i < len(typ); i++ {
			c := typ[i]
			if 'A' <= c && c <= 'Z' {
				c += 'a' - 'A'
			}
			if c != want[i] {
				equal = false
				break
			}
		}
		if equal {
			return true
		}
	}
	return false
}

// Backoff for *failed* JWKS fetches — a different axis from minRefetch.
//
// minRefetch (30s) caps a flood of unresolved kids *after the cache is populated*. The two below
// cap the case where the cache is **empty (or expired) and the fetch keeps failing**: nothing gated that path,
// and 20 lookups produced 20 outbound requests (measured 2026-09-04, identical in 7 languages).
//
// Do NOT reuse minRefetch here — one transient 503 would then mean "no token validates for 30
// seconds", which is worse than the defect. Start short, grow exponentially, cap.
//
// This never sleeps: inside the window the lookup fails immediately without touching the IdP
// (negative cache). Pacing retries is the caller's job, not a library's.
const (
	jwksFailureBackoffBase = 200 * time.Millisecond
	jwksFailureBackoffCap  = 5 * time.Second
)

type validatorOptions struct {
	jwksURI      string
	issuer       string
	audience     string
	allowedAlgs  []jose.SignatureAlgorithm
	clockSkewSec int64
	httpClient   *http.Client
	minRefetch   time.Duration // DoS 증폭 상한(강제 재조회 최소 간격)
	// now is a clock seam for tests. Nil means time.Now. It exists so the failure-backoff and
	// forced-refetch (minRefetch) tests can cross their windows deterministically instead of
	// sleeping — this repo already tracks wall-clock-dependent tests as a defect class.
	now func() time.Time
	// jitter is the failure backoff's jitter source, a factor in [0.5, 1.0) — a seam for tests. Nil means clockJitter.
	jitter func() float64
	// kind selects the checks after the shared ones: typ not one of five for an access token (the zero value); typ
	// "ID" and azp for the id_token.
	kind tokenKind
}

// Validator performs hardened JWT verification: it does not trust library
// defaults. Algorithm pinning (header alg not trusted, "none" rejected), exact
// issuer match, audience membership (multi-valued aud accepted), exp/nbf with
// clock skew, only an access token accepted (typ claim Bearer or DPoP, ignoring
// ASCII case), and DoS-safe JWKS refetch (a fetched key set is used for 300
// seconds; within them a forged signature never triggers a refetch, only an
// unresolved kid does, rate-limited).
//
// There is no exported constructor and no accessor returns one: New builds it
// for the AuthClient (Client.Auth), so validate through AuthClient.Validate and
// AuthClient.ValidateIDToken. The zero value is unusable. The type stays
// exported until the next major.
type Validator struct {
	opts validatorOptions
	*jwksState
}

// jwksState is the key store: the cached JWKS and every gate on refetching it. It sits behind a
// pointer so that forIDToken's siblings share it — one cache, one forced-refetch window, one
// failure backoff and one fetch in flight per Client, whichever audience a caller checks.
type jwksState struct {
	mu          sync.Mutex
	jwks        *jose.JSONWebKeySet
	loadedAt    time.Time     // when the fetch that obtained jwks completed; jwks is used until jwksMaxAgeSeconds after it
	forcedAt    time.Time     // when the last *forced* refetch (rotation) started; zero until the first one
	failures    int           // consecutive fetch failures; reset to 0 on success
	lastFailure time.Time     // when the last fetch failed; zero when healthy
	backoff     time.Duration // the window that failure opened — its jitter drawn once, when it was recorded
	flight      *jwksFlight   // the fetch in progress, which concurrent misses wait on; nil when none is
}

// jwksFlight is one JWKS fetch in progress. No caller owns it: it runs detached from every caller's
// cancellation, bounded only by the JWKS HTTP client's timeout (Config.ReadTimeout), and its result fills the
// cache whoever is still waiting. A caller that gives up therefore returns at once without stopping the fetch,
// without failing the others waiting on it, and without counting as an IdP failure — and a forced refetch
// whose window is already stamped is never wasted. Measured before: a validation cancelled mid-flight spent the
// 30s window without updating the cache, so the rotated key was refused for the rest of it.
type jwksFlight struct {
	done chan struct{} // closed once the fetch has finished and its outcome is recorded
	err  error         // the fetch's outcome; written before done is closed
}

// wait blocks until the fetch has finished or ctx is done. A caller that stops waiting gets its own
// context's error — unless the fetch has finished by then, whose outcome wins (awaitShared); the fetch carries on
// for the others and for the cache.
func (f *jwksFlight) wait(ctx context.Context) error {
	if _, err := awaitShared(ctx, f.done); err != nil {
		return err
	}
	return f.err
}

// backoffRemaining reports how long the caller must wait before another fetch is allowed.
// Zero means "go ahead". Callers hold v.mu.
func (v *Validator) backoffRemaining(now time.Time) time.Duration {
	if v.lastFailure.IsZero() {
		return 0
	}
	if r := v.backoff - now.Sub(v.lastFailure); r > 0 {
		return r
	}
	return 0
}

// backoffDelay grows exponentially and is capped, with jitter in [0.5, 1.0). The jitter spreads
// instances that failed at the same instant so their recovery attempts do not knock the IdP over
// again (thundering herd). Callers hold v.mu.
//
// runFetch calls it once, when it records a failure, and keeps the window in v.backoff. Drawn on every check instead,
// the window's end moved between checks, so one failure refused a lookup and let the next one at the same instant
// through to the IdP (measured — TestJWKSBackoffJitterIsDrawnOnceWhenTheFailureIsRecorded).
//
// The jitter source is wall-clock nanoseconds rather than math/rand: this value spreads a herd, it
// is not a secret, and gosec rightly rejects math/rand (G404) in a security-sensitive package. The
// sister Rust implementation derives it the same way, for the same reason.
func (v *Validator) backoffDelay() time.Duration {
	shift := v.failures - 1
	if shift < 0 {
		shift = 0
	}
	if shift > 62 {
		shift = 62
	}
	d := jwksFailureBackoffBase << uint(shift)
	if d > jwksFailureBackoffCap || d <= 0 {
		d = jwksFailureBackoffCap
	}
	return time.Duration(float64(d) * v.opts.jitter())
}

// clockJitter is the default jitter source: a factor in [0.5, 1.0) taken from wall-clock nanoseconds (see backoffDelay).
func clockJitter() float64 {
	return 0.5 + float64(time.Now().UnixNano()%1_000_000)/2_000_000.0
}

func newValidator(opts validatorOptions) *Validator {
	if opts.httpClient == nil {
		opts.httpClient = http.DefaultClient
	}
	if opts.now == nil {
		opts.now = time.Now
	}
	if opts.jitter == nil {
		opts.jitter = clockJitter
	}
	if opts.minRefetch == 0 {
		opts.minRefetch = time.Duration(defaultJwksMinRefetchSecs) * time.Second
	}
	return &Validator{opts: opts, jwksState: &jwksState{}}
}

// forIDToken returns the Validator ValidateIDToken checks an id_token with (ExchangeCode's included): it requires
// clientID in aud, requires typ "ID" and judges azp (kindIDToken), and shares this one's key store. Only the audience
// and the kind differ: issuer, algorithm pin, skew and the refetch gates are this Validator's. The id_token's aud is
// the client id (OIDC Core §2, §3.1.3.7) while Config.ExpectedAudience names the access-token audience.
func (v *Validator) forIDToken(clientID string) *Validator {
	o := v.opts
	o.audience = clientID
	o.kind = kindIDToken
	return &Validator{opts: o, jwksState: v.jwksState}
}

func (v *Validator) Validate(ctx context.Context, token string) (*ValidatedToken, error) {
	// Length first (jwtMaxBytes). len counts bytes; a genuine JWT is ASCII, so bytes, code points and UTF-16 units
	// agree on it.
	if len(token) > jwtMaxBytes {
		return nil, &TokenValidationError{Msg: fmt.Sprintf("token exceeds %d bytes", jwtMaxBytes)}
	}
	// Algorithm pinning: only allowedAlgs accepted; unsigned/"none" rejected.
	parsed, err := jwt.ParseSigned(token, v.opts.allowedAlgs)
	if err != nil {
		// The refused alg is the token's — go-jose quotes it, so neither its message nor the error itself is kept.
		// The expected list is this Validator's configuration.
		var unexpected *jose.ErrUnexpectedSignatureAlgorithm
		if errors.As(err, &unexpected) {
			return nil, &TokenValidationError{Msg: fmt.Sprintf("parse: algorithm not allowed; expected %q", v.opts.allowedAlgs)}
		}
		msg, cause := joseFailure(err, "malformed token")
		return nil, &TokenValidationError{Msg: "parse: " + msg, Cause: cause}
	}
	if len(parsed.Headers) == 0 {
		return nil, &TokenValidationError{Msg: "missing JWS header"}
	}
	// ⚠️ HS* is refused even when allowed, before the kid, the key lookup and any JWKS request (registry
	// hs-refusal-rests-on-libraries): every verification key comes from the realm JWKS, a public document, so an HMAC
	// secret could only be a published value. ParseSigned has already pinned alg to allowedAlgs; until this check the
	// refusal rested on fetch dropping oct keys and on go-jose binding key type to alg — after the lookup.
	if alg := parsed.Headers[0].Algorithm; strings.HasPrefix(alg, "HS") {
		return nil, &TokenValidationError{Msg: fmt.Sprintf("algorithm not allowed: %s (a JWKS holds public keys only)", alg)}
	}
	kid := parsed.Headers[0].KeyID
	// A header with no kid, or an empty one (go-jose reads both as ""), is refused before the key lookup and any JWKS request, as an unknown kid (registry
	// kid-missing-divergent): Keycloak writes one on every token, and a refetch cannot add one. Looked up, "" matched a
	// JWKS key that has no kid of its own.
	if kid == "" {
		return nil, &TokenValidationError{Msg: "key: " + errUnknownKid.Error(), Cause: errUnknownKid}
	}
	// crit names header parameters the verifier must understand (RFC 7515 §4.1.11). This SDK understands none, so a header
	// that has one is refused; go-jose accepts the name it knows (b64). The names are the token's, so they are not quoted.
	if _, ok := parsed.Headers[0].ExtraHeaders["crit"]; ok {
		return nil, &TokenValidationError{Msg: "critical header parameters are not supported"}
	}

	key, err := v.resolveKey(ctx, kid)
	if err != nil {
		return nil, &TokenValidationError{Msg: "key: " + err.Error(), Cause: err}
	}

	var claims jwt.Claims
	all := map[string]any{}
	// Verifies the signature (a forgery fails here, without any refetch).
	if err := parsed.Claims(key, &claims, &all); err != nil {
		msg, cause := joseFailure(err, "undecodable claims")
		return nil, &TokenValidationError{Msg: "signature: " + msg, Cause: cause}
	}
	// go-jose only enforces expiry when exp is present; Keycloak always issues it,
	// so require it (defense-in-depth, matching Java/Python — a token without exp
	// must not be treated as non-expiring).
	if claims.Expiry == nil {
		return nil, &TokenValidationError{Msg: "claims: missing required exp claim"}
	}
	// Exact issuer + audience membership + exp/nbf/iat with clock skew.
	if err := claims.ValidateWithLeeway(jwt.Expected{
		Issuer:      v.opts.issuer,
		AnyAudience: jwt.Audience{v.opts.audience},
		Time:        time.Now(),
	}, time.Duration(v.opts.clockSkewSec)*time.Second); err != nil {
		return nil, &TokenValidationError{Msg: "claims: " + err.Error(), Cause: err}
	}
	// The checks that differ per kind, once every shared check has passed.
	if err := v.checkKind(claims.Audience, all); err != nil {
		return nil, err
	}

	vt := &ValidatedToken{
		Subject:  claims.Subject,
		Audience: []string(claims.Audience),
		Issuer:   claims.Issuer,
		Claims:   all,
	}
	if claims.Expiry != nil {
		vt.ExpiresAt = int64(*claims.Expiry)
	}
	if claims.IssuedAt != nil {
		vt.IssuedAt = int64(*claims.IssuedAt)
	}
	return vt, nil
}

// checkKind runs the checks that differ per token kind. A claims failure like the shared ones: no cause, no refetch.
//
// An access token (kindAccess) must carry a payload typ of Bearer or DPoP, ignoring ASCII case — Keycloak's own
// allow-list (TokenVerifier.TokenTypeCheck). With the signature, iss, aud and exp right, an id_token or a back-channel
// logout token passed Validate, since its aud is the client id — ExpectedAudience's default; and so, while only the
// five other Keycloak kinds were refused, did a realm-signed token with no typ at all: the JARM authorization response
// JWT. One of the five keeps its own message, which quotes typ — one of five constants, so no token content. Any other
// typ (absent, not a string, another value) is refused with one constant message that never quotes it.
//
// The id_token (kindIDToken) must be typed exactly "ID" — the string Keycloak puts on every id_token it issues. An
// allow-list of one, matched exactly: an access token whose aud and azp both name the client passes every other
// id_token check, and its typ may be "bearer" in lowercase (a client option), which a deny-list would miss. The
// refusal is constant and never quotes typ, a value the token's minter chose. Then OIDC Core §3.1.3.7
// steps 4–5: with several audiences azp must be present, and a present azp must be a string equal to the client id
// — this Validator's audience (forIDToken). The azp value itself is not quoted.
func (v *Validator) checkKind(aud jwt.Audience, all map[string]any) error {
	if v.opts.kind == kindIDToken {
		if typ, ok := all["typ"].(string); !ok || typ != "ID" {
			return &TokenValidationError{Msg: `claims: not an id_token (typ is not "ID")`}
		}
		azp, present := all["azp"]
		if !present {
			if len(aud) > 1 {
				return &TokenValidationError{Msg: "claims: missing azp claim for multiple audiences"}
			}
			return nil
		}
		if s, ok := azp.(string); !ok || s != v.opts.audience {
			return &TokenValidationError{Msg: "claims: authorized party (azp) mismatch"}
		}
		return nil
	}
	typ, isString := all["typ"].(string)
	if isString && nonAccessTokenTypes[typ] {
		return &TokenValidationError{Msg: "claims: not an access token (typ " + typ + ")"}
	}
	if !isString || !isAccessTokenType(typ) {
		return &TokenValidationError{Msg: "claims: not an access token (typ is not Bearer or DPoP)"}
	}
	return nil
}

// resolveKey returns the verification key for kid from the cached JWKS.
//
// A cached set is used for jwksMaxAgeSeconds after the fetch that obtained it; from then on the lookup misses as on
// a cold cache, whatever the kid, and the cold-load fetch replaces the set (or the validation fails).
//
// DoS-safety: a forged signature carries a cached (valid) kid, so it resolves
// from cache and fails at signature verification — never a refetch. Only an
// unresolved kid (key rotation) triggers a refetch, and forced refetches are
// rate-limited by minRefetch so a token with a random kid cannot flood the IdP.
// The initial load is not "forced" and does not consume the rate limit — the
// first rotation refetch is always allowed (matching the Python/Java SDKs).
// Concurrent misses wait on the one fetch in flight (jwksFlight).
func (v *Validator) resolveKey(ctx context.Context, kid string) (any, error) {
	if k := v.lookup(kid); k != nil {
		return k, nil
	}
	// A caller that has already given up starts nothing: no stamp on the window, no request to the IdP.
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	f, err := v.fetchFor(ctx, kid)
	if err != nil {
		return nil, err
	}
	if f != nil { // nil: the kid was cached by the time fetchFor looked again — nothing to wait for
		if err := f.wait(ctx); err != nil {
			return nil, err
		}
	}
	if k := v.lookup(kid); k != nil {
		return k, nil
	}
	return nil, errUnknownKid
}

// The kid is a value the token under validation chose, so neither refusal quotes it (rust/src/jwks.rs words them).
var (
	errUnknownKid            = errors.New("unknown kid")
	errUnknownKidRateLimited = errors.New("unknown kid (refetch rate-limited)")
)

// joseSentinels are go-jose's fixed-text errors a parse or a signature check can end in. None quotes the token.
var joseSentinels = []error{
	jose.ErrCryptoFailure, jose.ErrUnsupportedAlgorithm, jose.ErrUnsupportedKeyType, jose.ErrInvalidKeySize,
	jose.ErrNotSupported, jose.ErrUnprotectedNonce, jose.ErrUnsupportedCriticalHeader, jose.ErrNotPublic,
	jose.ErrJWKSKidNotFound, jwt.ErrUnmarshalAudience, jwt.ErrUnmarshalNumericDate, jwt.ErrInvalidClaims,
}

// joseFailure turns a go-jose parse or signature failure into a message and a cause that hold no token value: the
// go-jose sentinel it matches (errors.Is keeps working against it), else fallback with no cause. The rest — JSON
// syntax and type errors, the alg go-jose refused — can quote what the token carried, so they are not kept.
func joseFailure(err error, fallback string) (string, error) {
	for _, s := range joseSentinels {
		if errors.Is(err, s) {
			return s.Error(), s
		}
	}
	return fallback, nil
}

// fetchFor decides, under one lock, which fetch serves a cache miss for kid. A fetch in flight is joined — its
// result may carry the kid, and joining costs the IdP nothing, whichever window started it. Otherwise a cold
// cache — or one past jwksMaxAgeSeconds, which is treated exactly as cold — starts the initial load, which does not
// stamp the window, and a warm one starts a forced refetch unless the window is still open, in which case the miss
// is refused without touching the IdP.
//
// The window is stamped only by the forced refetch that starts in it. A miss that joins a fetch, or that the
// failure backoff refuses, leaves the window as it was: stamping first spent a window on no request of its own,
// and the rotated key was then refused for the rest of it (measured — a backoff refusal right after a refetch
// that failed at the window's end, and a join of the previous window's fetch still in flight when that window
// ended; the default Config.ReadTimeout equals the default window, so a timed-out refetch fails right there).
//
// It first looks the kid up again, under the lock that decides: the caller's own lookup ran outside it, and a
// fetch that finished in between may have brought the kid. Deciding on that stale miss refused a key the window's
// own fetch had just cached, and on a cold cache started a second, forced fetch that stamped the window — so the
// first rotation after the load was refused (measured; the initial load must not use the window). A nil flight
// with a nil error means the kid is cached now.
func (v *Validator) fetchFor(ctx context.Context, kid string) (*jwksFlight, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	// One reading of the clock seam serves the age, the window, the backoff and the stamp. With the default (time.Now)
	// it carries a monotonic reading, so Sub is monotonic exactly as time.Since was.
	now := v.opts.now()
	fresh := v.freshLocked(now)
	if fresh && len(v.jwks.Key(kid)) > 0 {
		return nil, nil
	}
	if v.flight != nil {
		return v.flight, nil
	}
	if !fresh {
		return v.startFetchLocked(ctx, now)
	}
	// Cached JWKS lacks the kid → possible rotation → forced refetch, rate-limited.
	if !v.forcedAt.IsZero() && now.Sub(v.forcedAt) < v.opts.minRefetch {
		return nil, errUnknownKidRateLimited
	}
	f, err := v.startFetchLocked(ctx, now)
	if err == nil {
		v.forcedAt = now
	}
	return f, err
}

// startFetchLocked starts a fetch unless the failure backoff forbids it. Callers hold v.mu and have found no
// fetch in flight.
//
// The backoff sits *before* the request and *after* the 30s forced-refetch gate. On a cold (or expired) cache that
// gate is skipped entirely, so without this every lookup goes out to the IdP — that is the original defect.
func (v *Validator) startFetchLocked(ctx context.Context, now time.Time) (*jwksFlight, error) {
	if r := v.backoffRemaining(now); r > 0 {
		return nil, &TransportError{Msg: fmt.Sprintf(
			"JWKS fetch backing off after %d consecutive failures (retry in %.2fs)", v.failures, r.Seconds())}
	}
	f := &jwksFlight{done: make(chan struct{})}
	v.flight = f
	go v.runFetch(context.WithoutCancel(ctx), f)
	return f, nil
}

// runFetch performs the fetch and records its outcome. Only a fetch that failed counts toward the backoff —
// the context is detached, so no caller's cancellation can make it fail — and a success resets it.
func (v *Validator) runFetch(ctx context.Context, f *jwksFlight) {
	err := v.fetch(ctx)
	v.mu.Lock()
	if err != nil {
		v.failures++
		v.lastFailure = v.opts.now()
		v.backoff = v.backoffDelay()
	} else {
		v.failures = 0
		v.lastFailure = time.Time{}
		v.backoff = 0
	}
	v.flight = nil
	v.mu.Unlock()
	f.err = err
	close(f.done)
}

func (v *Validator) lookup(kid string) any {
	v.mu.Lock()
	defer v.mu.Unlock()
	if !v.freshLocked(v.opts.now()) {
		return nil
	}
	if keys := v.jwks.Key(kid); len(keys) > 0 {
		return keys[0].Key
	}
	return nil
}

// freshLocked reports whether the cached key set may be used at now: there is one, younger than jwksMaxAgeSeconds.
// Callers hold v.mu.
func (v *Validator) freshLocked(now time.Time) bool {
	return v.jwks != nil && now.Sub(v.loadedAt) < jwksMaxAgeSeconds*time.Second
}

func (v *Validator) fetch(ctx context.Context) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, v.opts.jwksURI, nil)
	if err != nil {
		return err
	}
	resp, err := v.opts.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer func() { _ = resp.Body.Close() }()
	// A non-2xx body is not a key set. jose.JSONWebKeySet unmarshals **any** JSON object lacking a
	// `keys` member into an empty set with no error, so an IdP/gateway error body ({"error":...})
	// used to replace the live trust store — after which every previously valid token was rejected
	// (measured: `no key for kid "k1"` right after a 503 refetch).
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return &TransportError{Msg: fmt.Sprintf("JWKS fetch failed (HTTP %d)", resp.StatusCode)}
	}
	// Bound the body: an unbounded ReadAll on an attacker-influenced endpoint is a memory DoS.
	body, err := io.ReadAll(io.LimitReader(resp.Body, jwksMaxBytes+1))
	if err != nil {
		return err
	}
	if len(body) > jwksMaxBytes {
		return &TransportError{Msg: fmt.Sprintf("JWKS response exceeds %d bytes", jwksMaxBytes)}
	}
	// Key by key: any element go-jose refuses is ignored rather than failing the whole set (RFC 7517 §5) — an
	// unsupported kty or curve (Ed448, X25519, P-192), a modulus over 4096 bits, a missing member, an x5c/x5t
	// that does not match, an element that is not a JWK. Unmarshalling the set in one go rejected every key with
	// it, so a token signed by a supported key in the same set was refused. ⚠️ A refused key is never used, even
	// though go-jose fills it in before its x5u/x5t checks fail: only a nil error appends.
	var raw struct {
		Keys []json.RawMessage `json:"keys"`
	}
	if err := json.Unmarshal(body, &raw); err != nil {
		return err
	}
	var ks jose.JSONWebKeySet
	var firstErr error
	for _, r := range raw.Keys {
		var k jose.JSONWebKey
		if err := json.Unmarshal(r, &k); err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		// ⚠️ A symmetric (oct) key is never a verification key: the JWKS is public, so its secret is no secret — with
		// HS256 allowed, a token HMAC-signed with it verified for anyone who had read the set (measured; a kid-less
		// token pairs with a kid-less key). Keycloak never publishes one. go-jose reads oct, and only oct, as []byte.
		if _, symmetric := k.Key.([]byte); symmetric {
			if firstErr == nil {
				firstErr = errSymmetricJWK
			}
			continue
		}
		ks.Keys = append(ks.Keys, k)
	}
	// An empty set is never a legitimate answer, and installing it would blind the validator — that holds for a
	// set whose every key was skipped too.
	if len(raw.Keys) == 0 {
		return &TransportError{Msg: "JWKS response contains no keys"}
	}
	if len(ks.Keys) == 0 {
		return &TransportError{Msg: fmt.Sprintf("JWKS response contains no usable keys (%d skipped, first: %v)",
			len(raw.Keys), firstErr), Cause: firstErr}
	}
	v.mu.Lock()
	v.jwks, v.loadedAt = &ks, v.opts.now()
	v.mu.Unlock()
	return nil
}
