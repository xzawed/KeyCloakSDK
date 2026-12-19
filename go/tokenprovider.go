package keycloak

import (
	"context"
	"fmt"
	"math"
	"regexp"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
)

// TokenProvider supplies access tokens to the admin facade — the only glue
// between auth and admin. Consumers may inject a custom implementation.
//
// The admin facade trims SP, HTAB, CR and LF from both ends of the token it gets and sends the rest only when it is an
// RFC 6750 bearer token (b64token); any other token fails the admin call with *AuthError before a request is made.
type TokenProvider interface {
	Token(ctx context.Context) (string, error)
}

// TokenInvalidator is an optional hook a TokenProvider may implement. When an admin facade request (not the token grant,
// not a request made through Raw) is answered with HTTP 401, the facade calls InvalidateToken with the exact bearer value
// that request sent (the trimmed token) — so a provider that caches can drop that token and mint a new one on the next
// Token call. The facade call itself still fails with its *AdminError (HTTP 401); nothing is retried. A provider without
// the hook is unaffected.
//
// The SDK's own provider (NewClientCredentialsTokenProvider) implements it as compare-and-invalidate: the cache is
// dropped only when it still holds token, so a token refreshed in the meantime is kept. Implementations must be safe for
// concurrent use and must not block.
type TokenInvalidator interface {
	InvalidateToken(token string)
}

// TokenSource obtains a fresh token set (e.g. via client-credentials).
//
// Under NewClientCredentialsTokenProvider one refresh serves every caller waiting for it, so no single caller may
// stop it: the ctx it receives carries the values of the caller that started the refresh but none of any caller's
// cancellation or deadline. Its one deadline is 60 seconds after the refresh starts, when it is done with
// context.DeadlineExceeded; the callers still waiting get what the source then returns, and once it has returned
// the next Token call starts a new refresh. A source that ignores its ctx holds the refresh until it returns. The
// ctx is cancelled once the source returns. Bound the source's own I/O well inside 60 seconds; the SDK's admin
// source is bounded by Config.ReadTimeout.
type TokenSource func(ctx context.Context) (*TokenSet, error)

// tokenRefreshTimeout is the deadline of one shared refresh. The refresh runs detached from every caller's
// cancellation (see Token), so a TokenSource with no timeout of its own — one that ends only through its ctx, such
// as clientcredentials.Config.Token(ctx) on the default http.Client — never ended once its IdP stalled: every later
// Token call joined that refresh, none started a new one, and the admin lane stayed stuck until the process
// restarted (measured). A refresh through the SDK's own source is already bounded by its HTTP client —
// Config.ReadTimeout (default 30 s) for the whole request, Config.ConnectTimeout (default 10 s) for the dial
// inside it — so at the defaults 60 s only stops a consumer source that has no timeout of its own (a
// Config.ReadTimeout above 60 s is cut to 60 s here).
const tokenRefreshTimeout = 60 * time.Second

type clientCredentialsProvider struct {
	src     TokenSource
	skewSec int64
	timeout time.Duration // the deadline of one shared refresh: tokenRefreshTimeout (tests shorten it)
	// afterMiss runs in Token after the cache missed, just before the caller asks for the shared refresh. It is nil
	// outside tests, which hold a caller there to order it against a refresh without sleeping.
	afterMiss func()
	// now is the clock seam: time.Now outside tests. The cache decision compares two of its readings with Before, so with
	// time.Now it is monotonic — a wall clock step (NTP, VM resume, a manual change) neither keeps a token past its
	// lifetime nor grants again early, as comparing epoch seconds did (registry token-cache-wall-clock).
	now   func() time.Time
	group singleflight.Group

	mu       sync.Mutex
	token    string
	deadline time.Time // the grant's reading of now plus cacheLifetime; zero when nothing is cached
}

// String keeps the cached access token out of fmt — NewClientCredentialsTokenProvider hands this type
// out as a TokenProvider, and printing that interface dumped the token field under every verb
// (measured 2026-09-26). It does not read the token, so it needs no lock. Pointer receiver: the type
// holds a mutex.
func (p *clientCredentialsProvider) String() string {
	return "ClientCredentialsTokenProvider{token:***}"
}

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (p *clientCredentialsProvider) GoString() string { return p.String() }

// Format keeps the non-string verbs (%d %b %e …) off the cached token — see formatMasked.
func (p *clientCredentialsProvider) Format(f fmt.State, verb rune) {
	formatMasked(f, verb, p, p.String())
}

// NewClientCredentialsTokenProvider caches a token and refreshes it before
// expiry, collapsing concurrent refreshes via single-flight. A caller whose ctx
// ends while it waits returns at once — with the refresh's result if that is already there, else with the
// context's error — and the refresh goes on for the others (see TokenSource).
//
// It caches what the admin facade would send (see TokenProvider): the source's token with SP, HTAB, CR and LF trimmed
// from its ends. A token that is not then an RFC 6750 bearer token is not cached — the refresh fails with *AuthError and
// the next call asks the source again.
func NewClientCredentialsTokenProvider(src TokenSource, skewSec int64) TokenProvider {
	return &clientCredentialsProvider{src: src, skewSec: skewSec, timeout: tokenRefreshTimeout, now: time.Now}
}

func (p *clientCredentialsProvider) Token(ctx context.Context) (string, error) {
	if tok, ok := p.cached(); ok {
		return tok, nil
	}
	if err := ctx.Err(); err != nil { // a caller that has already given up starts nothing
		return "", abandoned(err)
	}
	if p.afterMiss != nil {
		p.afterMiss()
	}

	// The refresh runs detached from every caller's cancellation. It used to run on the first caller's ctx, so
	// that caller giving up failed everyone coalesced into the same refresh (measured: a live waiter got
	// "context canceled" 200ms in). Each caller now waits on its own ctx instead, and the refresh carries a
	// deadline of its own (tokenRefreshTimeout). Both are made inside the flight, from the values of the caller
	// that starts it, so a caller that joins a refresh in flight allocates no timer.
	ch := p.group.DoChan("token", func() (any, error) {
		// The flight asks the cache again before the source. A caller that missed the cache just before the last refresh
		// stored its token asks for a refresh only after that one has left the group, so it starts a flight of its own —
		// which used to ask the source for a second token although a fresh one was cached
		// (TestProviderMissAsRefreshEndsReusesCachedToken). It gets the cached one.
		if tok, ok := p.cached(); ok {
			return tok, nil
		}
		rctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), p.timeout)
		defer cancel()
		ts, err := p.src(rctx)
		if err != nil {
			return nil, err
		}
		// A source that breaks its contract with (nil, nil) must not crash the process: DoChan re-panics a panicking
		// function on a fresh goroutine, where no caller can recover it.
		if ts == nil {
			return nil, &AuthError{Msg: "token source returned no token"}
		}
		// Asked before caching, so an unusable token is not served until it expires: every admin call would refuse it.
		tok, ok := sendableBearer(ts.AccessToken)
		if !ok {
			return nil, &AuthError{Msg: "token source returned an access token that is not an RFC 6750 bearer token (b64token)"}
		}
		p.mu.Lock()
		p.token = tok
		p.deadline = p.now().Add(lifetimeDuration(cacheLifetime(ts.ExpiresIn, p.skewSec)))
		p.mu.Unlock()
		return tok, nil
	})
	r, err := awaitShared(ctx, ch)
	if err != nil {
		return "", abandoned(err)
	}
	if r.Err != nil {
		return "", r.Err
	}
	return r.Val.(string), nil
}

// InvalidateToken is the TokenInvalidator hook: it drops the cached token only when it is token, so a token a refresh
// stored after the refused request went out is kept. An empty token drops nothing.
func (p *clientCredentialsProvider) InvalidateToken(token string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if token != "" && p.token == token {
		p.token = ""
		p.deadline = time.Time{}
	}
}

// cached returns the cached token while it is fresh. Token asks it before it waits on a refresh, and the refresh asks it
// again before it calls the source — one freshness rule for both.
func (p *clientCredentialsProvider) cached() (string, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.token != "" && p.now().Before(p.deadline) {
		return p.token, true
	}
	return "", false
}

// b64token is RFC 6750's bearer token: ALPHA, DIGIT, "-", ".", "_", "~", "+" and "/", then "=" padding only at the end.
// ASCII only. In Go's syntax "$" is the end of the text, not of a line.
var b64token = regexp.MustCompile(`^[A-Za-z0-9._~+/-]+=*$`)

// sendableBearer is the bearer token grammar of all nine SDKs (registry bearer-token-grammar-divergent): SP, HTAB, CR
// and LF are trimmed from both ends — nothing else is, not NBSP, U+3000, VT or FF — and what is left must be a non-empty
// b64token. It returns the value "Bearer " is followed by, and whether there is one. AdminClient.token asks it before any
// admin request is built, and clientCredentialsProvider.Token before it caches a token.
//
// It is narrower than the transport's rule (httpguts.ValidHeaderFieldValue), never wider. Before it, the admin lane sent
// HTAB, SP and bytes past ASCII as they were, net/http trimmed a trailing SP or HTAB, and an empty token went out with no
// Authorization header at all — resty drops a blank one (IsStringEmpty) — measured by bearer_grammar_test.go's rows.
// bearer_sendable_test.go keeps every accepted byte inside the transport's rule — a token net/http refuses used to come
// back from every admin call as an opaque *TransportError (admin_bearer_header_test.go).
func sendableBearer(token string) (string, bool) {
	if t := strings.Trim(token, " \t\r\n"); b64token.MatchString(t) {
		return t, true
	}
	return "", false
}

// awaitShared waits for a shared flight's result on ch, or for ctx to end. When both are ready Go's select picks
// either at random, so the ctx branch looks at ch once more without blocking: a result that is already there wins —
// the caller gets it as it would from the cache, which never looks at ctx — and ctx's error comes back only while
// there is none. The flight goes on for the others either way. Every wait on a shared flight goes through here
// (Client.Admin, clientCredentialsProvider.Token, jwksFlight.wait); the *WinsTheTie tests force the tie at each.
func awaitShared[T any](ctx context.Context, ch <-chan T) (T, error) {
	select {
	case r := <-ch:
		return r, nil
	case <-ctx.Done():
		select {
		case r := <-ch:
			return r, nil
		default:
			var zero T
			return zero, ctx.Err()
		}
	}
}

// abandoned is what a caller gets when its ctx ends while it waits on a shared token fetch or admin client
// creation that has not finished (awaitShared): the admin lane's transport error for a request that did not complete,
// wrapping the context's error so that errors.Is(err, context.Canceled) and errors.Is(err, context.DeadlineExceeded) hold.
func abandoned(ctxErr error) error {
	return &TransportError{Msg: "could not get token: " + ctxErr.Error(), Cause: ctxErr}
}

// cacheLifetime is how many seconds a token with expiresIn stays cached: expiresIn less a lead, the clock skew when
// expiresIn is longer than it, else floor(expiresIn / 2). With the skew as every token's lead, one that lived no longer
// than the skew was never cached and every admin call made a grant (registry token-cache-margin-is-clock-skew). An
// expiresIn of 0 or less (unknown) is not cached, as before.
func cacheLifetime(expiresIn, skewSec int64) int64 {
	if expiresIn <= 0 {
		return 0
	}
	lead := skewSec
	if expiresIn <= skewSec {
		lead = expiresIn / 2
	}
	return max64(0, expiresIn-lead)
}

// lifetimeDuration is sec seconds (>= 0) as a Duration, saturating at the largest one (about 292 years): sec *
// time.Second overflowed int64 nanoseconds into a negative Duration — a deadline in the past, so a token with an absurd
// expires_in was granted again on every call. Adding the saturated Duration takes the deadline past the range a
// monotonic reading covers, so time.Time.Add drops that reading and Before compares the far-future wall clock (measured:
// TestProviderCache_expires_in_overflow_SaturatesTheDeadline).
func lifetimeDuration(sec int64) time.Duration {
	if sec > int64(math.MaxInt64/time.Second) {
		return math.MaxInt64
	}
	return time.Duration(sec) * time.Second
}

func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
