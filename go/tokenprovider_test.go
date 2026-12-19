package keycloak

import (
	"context"
	"errors"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestProviderCachesBeforeExpiry(t *testing.T) {
	var calls int32
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		atomic.AddInt32(&calls, 1)
		return &TokenSet{AccessToken: "AT", ExpiresIn: 300}, nil
	}, 30)

	for i := 0; i < 3; i++ {
		tok, err := p.Token(context.Background())
		if err != nil || tok != "AT" {
			t.Fatalf("Token() = %q, %v", tok, err)
		}
	}
	if got := atomic.LoadInt32(&calls); got != 1 {
		t.Fatalf("source called %d times, want 1 (cached)", got)
	}
}

// A source that breaks its contract with (nil, nil) used to crash the process: the nil *TokenSet was dereferenced
// inside the shared flight, and singleflight's DoChan re-panics a panicking function on a fresh goroutine, where no
// caller can recover it. It is now an *AuthError, nothing is cached, and the next call asks the source again.
func TestProviderNilTokenSetIsAnErrorNotAPanic(t *testing.T) {
	var calls int32
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		atomic.AddInt32(&calls, 1)
		return nil, nil
	}, 30)
	for i := 0; i < 2; i++ {
		tok, err := p.Token(context.Background())
		var ae *AuthError
		if tok != "" || !errors.As(err, &ae) {
			t.Fatalf("Token() = %q, %v; want \"\" and *AuthError", tok, err)
		}
	}
	if got := atomic.LoadInt32(&calls); got != 2 {
		t.Fatalf("source called %d times, want 2 (nothing cached)", got)
	}
}

// Callers that all missed the cache while one refresh was running get that refresh's token, and the source is asked
// once. The source holds the refresh until afterMiss has seen every caller miss, so they overlap it by construction.
// The test used to lean on a 50 ms sleep in the source for that, and failed whenever a caller reached the group only
// after the refresh had left it (TestProviderMissAsRefreshEndsReusesCachedToken pins that order).
func TestProviderSingleFlight(t *testing.T) {
	const callers = 20
	var calls atomic.Int32
	started, gate := make(chan struct{}, callers), make(chan struct{})
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		calls.Add(1)
		started <- struct{}{}
		<-gate // hold the refresh until every caller has missed the cache
		return &TokenSet{AccessToken: "AT", ExpiresIn: 300}, nil
	}, 30).(*clientCredentialsProvider)
	var missed sync.WaitGroup
	missed.Add(callers)
	p.afterMiss = missed.Done

	var done sync.WaitGroup
	toks, errs := make([]string, callers), make([]error, callers)
	for i := range callers {
		done.Add(1)
		go func() { defer done.Done(); toks[i], errs[i] = p.Token(context.Background()) }()
	}
	mustReturn(t, async(func() error { <-started; missed.Wait(); return nil }),
		"the refresh starting and every caller missing the cache")
	close(gate)
	mustReturn(t, async(func() error { done.Wait(); return nil }), "the callers")
	if got := calls.Load(); got != 1 {
		t.Fatalf("source called %d times under concurrency, want 1 (single-flight)", got)
	}
	for i := range callers {
		if errs[i] != nil || toks[i] != "AT" {
			t.Fatalf("caller %d: Token() = %q, %v — want the shared refresh's token", i, toks[i], errs[i])
		}
	}
}

// A caller that missed the cache just before a refresh stored its token, and asked for the shared refresh just after
// that refresh had left the single-flight group, started a refresh of its own: the source was asked again and a second
// token issued although a fresh one was cached (registry token-provider-cache-invariants). Its flight now finds the
// cached token. afterMiss holds that caller between its miss and the group while the refresh runs to its end — no sleep
// sets the order.
func TestProviderMissAsRefreshEndsReusesCachedToken(t *testing.T) {
	var calls atomic.Int32
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		n := calls.Add(1)
		return &TokenSet{AccessToken: "AT" + strconv.Itoa(int(n)), ExpiresIn: 300}, nil
	}, 30).(*clientCredentialsProvider)
	held, release := make(chan struct{}), make(chan struct{})
	var misses atomic.Int32
	p.afterMiss = func() {
		if misses.Add(1) == 1 { // the late caller: it has missed the cache and not yet asked for the refresh
			close(held)
			<-release
		}
	}
	var late string
	lateDone := async(func() error { tok, err := p.Token(context.Background()); late = tok; return err })
	select {
	case <-held:
	case err := <-lateDone:
		t.Fatalf("the late caller returned (%q, %v) without stopping after its cache miss", late, err)
	}
	// The refresh: its Token returns only once singleflight has dropped the key and handed out the result, so the late
	// caller finds no refresh in flight to join.
	tok, err := p.Token(context.Background())
	if err != nil || tok != "AT1" {
		t.Fatalf("the refresh: Token() = %q, %v", tok, err)
	}
	close(release)
	if err := mustReturn(t, lateDone, "the late caller"); err != nil {
		t.Fatalf("the late caller: %v", err)
	}
	if n := calls.Load(); n != 1 {
		t.Errorf("the source was asked %d times, want 1 — the late caller started a second refresh although %q was cached", n, tok)
	}
	if late != tok {
		t.Errorf("the late caller got %q, want the cached %q", late, tok)
	}
}

// TestSuccessStatusOAuthErrorProviderCachesNothing — a provider over the client-credentials grant: B1 and B2 at 200
// (auth_test.go successStatusBodies) fail with the code, and nothing is cached — the next call asks the token endpoint
// again and hands out that answer's token, not B2's.
func TestSuccessStatusOAuthErrorProviderCachesNothing(t *testing.T) {
	for _, b := range successStatusBodies {
		t.Run(b.name, func(t *testing.T) {
			p := newSuccessStatusIdP(t)
			tp := NewClientCredentialsTokenProvider(p.client(t, "sekret").Auth.ClientCredentialsToken, 30)
			p.token.Store(b.token)
			tok, err := tp.Token(context.Background())
			if tok != "" {
				t.Errorf("handed out %q", tok)
			}
			successStatusRefused(t, b.name, err, "invalid_grant")
			p.token.Store(successStatusUsable)
			tok, err = tp.Token(context.Background())
			if err != nil || tok != successStatusFresh {
				t.Fatalf("the next call: Token() = %q, %v — want the usable answer's token", tok, err)
			}
			if n := p.tokenHits.Load(); n != 2 {
				t.Errorf("the token endpoint got %d requests, want 2 — the refused answer was cached", n)
			}
		})
	}
}

// TestProviderShortLivedTokenCachedUntilHalfItsLifetime — a token whose expires_in was at most the clock skew was cached
// until expires_in - skew, i.e. never: every admin call made a grant (registry token-cache-margin-is-clock-skew). Its
// lead is now floor(expires_in / 2): expires_in 20 at skew 30 is cached for 10 s. A token longer than the skew keeps the
// skew as its lead (control: expires_in 60 is cached 30 s, not 60). The provider reads its clock seam (p.now); here a
// stepClock moves the wall and the monotonic reading together (TestProviderCache_monotonic_* moves them apart).
func TestProviderShortLivedTokenCachedUntilHalfItsLifetime(t *testing.T) {
	for _, tc := range []struct {
		name                    string
		expiresIn, lifetime     int64
		inside, pastTheBoundary int64 // seconds after the grant: still cached · a new grant
	}{
		{"expires_in 20 · lead 10", 20, 10, 5, 11},
		{"expires_in 60 · lead stays 30 (control)", 60, 30, 25, 31},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls atomic.Int32
			p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
				n := calls.Add(1)
				return &TokenSet{AccessToken: "AT" + strconv.Itoa(int(n)), ExpiresIn: tc.expiresIn}, nil
			}, 30).(*clientCredentialsProvider)
			token := func(want, when string) {
				t.Helper()
				if tok, err := p.Token(context.Background()); err != nil || tok != want {
					t.Fatalf("%s: Token() = %q, %v — want %q (grants so far: %d)", when, tok, err, want, calls.Load())
				}
			}
			t0 := time.Now()
			clk := &stepClock{t: t0}
			p.now = clk.now
			later := func(sec int64) { clk.set(t0.Add(time.Duration(sec) * time.Second)) }

			token("AT1", "the first call")
			p.mu.Lock()
			deadline := p.deadline
			p.mu.Unlock()
			if got := deadline.Sub(t0); got != time.Duration(tc.lifetime)*time.Second {
				t.Fatalf("cached for %v after the grant, want %d s", got, tc.lifetime)
			}
			token("AT1", "the second call")
			later(tc.inside)
			token("AT1", strconv.FormatInt(tc.inside, 10)+" s after the grant")
			later(tc.lifetime - 1)
			token("AT1", strconv.FormatInt(tc.lifetime-1, 10)+" s after the grant")
			later(tc.lifetime)
			token("AT2", strconv.FormatInt(tc.lifetime, 10)+" s after the grant — the deadline")
			later(tc.pastTheBoundary)
			token("AT2", strconv.FormatInt(tc.pastTheBoundary, 10)+" s after the grant — the new token")
			if n := calls.Load(); n != 2 {
				t.Fatalf("source called %d times, want 2", n)
			}
		})
	}
}

func TestProviderRefreshesOnExpiry(t *testing.T) {
	var calls int32
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		n := atomic.AddInt32(&calls, 1)
		return &TokenSet{AccessToken: string(rune('A' - 1 + n)), ExpiresIn: 0}, nil // ExpiresIn 0 → 즉시 만료
	}, 30)

	a, _ := p.Token(context.Background())
	b, _ := p.Token(context.Background())
	if a == b {
		t.Fatalf("expired token must be refreshed: %q == %q", a, b)
	}
	if got := atomic.LoadInt32(&calls); got != 2 {
		t.Fatalf("source called %d times, want 2 (refreshed)", got)
	}
}
