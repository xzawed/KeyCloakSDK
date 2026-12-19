package keycloak

import (
	"context"
	"math"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
	"unsafe"
)

// The client-credentials provider decides "cached token still usable" on the monotonic clock (registry
// token-cache-wall-clock). It compared epoch seconds (time.Now().Unix()), the wall clock, so a wall clock stepping back
// after the grant (NTP, VM resume, a manual change) kept serving a token past its lifetime — the server answers 401 — and
// one stepping forward granted again early. TokenSet.ExpiresAt / Expired stay on the wall clock.

// timeLayout mirrors time.Time's fields (wall, ext, loc). steppedReading checks every value it builds, so a change to
// that layout fails the helper loudly instead of passing the tests below on a wrong reading.
type timeLayout struct {
	wall uint64
	ext  int64
	loc  *time.Location
}

// steppedReading is what time.Now returns after the wall clock stepped: the monotonic reading of mono and the wall clock
// of wall — two values no public time API can combine. Both must come from the same time.Now() reading by Add, so both
// carry a monotonic reading (with one, a Time's wall word holds its wall clock and ext its monotonic reading).
func steppedReading(t *testing.T, mono, wall time.Time) time.Time {
	t.Helper()
	if unsafe.Sizeof(time.Time{}) != unsafe.Sizeof(timeLayout{}) || !strings.Contains(mono.String(), " m=") ||
		!strings.Contains(wall.String(), " m=") {
		t.Fatal("steppedReading: time.Time is not laid out as timeLayout, or a reading has no monotonic part")
	}
	out := mono
	(*timeLayout)(unsafe.Pointer(&out)).wall = (*timeLayout)(unsafe.Pointer(&wall)).wall
	if out.Sub(mono) != 0 || !out.Round(0).Equal(wall.Round(0)) || out.Unix() != wall.Unix() {
		t.Fatalf("steppedReading: built %v — want the monotonic reading of %v and the wall clock of %v", out, mono, wall)
	}
	return out
}

func monotonicProvider(t *testing.T) (*clientCredentialsProvider, *stepClock, time.Time, *atomic.Int32) {
	t.Helper()
	var calls atomic.Int32
	p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		n := calls.Add(1)
		return &TokenSet{AccessToken: "AT" + strconv.Itoa(int(n)), ExpiresIn: 300}, nil
	}, 30).(*clientCredentialsProvider)
	t0 := time.Now()
	clk := &stepClock{t: t0}
	p.now = clk.now
	if tok, err := p.Token(context.Background()); err != nil || tok != "AT1" {
		t.Fatalf("the grant: Token() = %q, %v", tok, err)
	}
	return p, clk, t0, &calls
}

// The wall clock steps back 1 h after the grant while the monotonic clock passes the deadline (expires_in 300 - lead 30):
// the token is past its lifetime and a new one is granted. On the wall clock it was served for another hour.
func TestProviderCache_monotonic_WhenTheWallClockStepsBack(t *testing.T) {
	p, clk, t0, calls := monotonicProvider(t)
	clk.set(steppedReading(t, t0.Add(271*time.Second), t0.Add(-time.Hour)))
	if tok, err := p.Token(context.Background()); err != nil || tok != "AT2" {
		t.Fatalf("Token() = %q, %v — want AT2, a new grant past the monotonic deadline", tok, err)
	}
	if n := calls.Load(); n != 2 {
		t.Fatalf("source called %d times, want 2", n)
	}
}

// An expires_in near the int64 maximum (a custom TokenSource can return one) saturates the deadline at the far future: the
// grant succeeds, the token is cached, and the next call is served from the cache. Lifetime seconds times time.Second
// overflowed int64 nanoseconds to a negative Duration — a deadline in the past, so every call granted again.
func TestProviderCache_expires_in_overflow_SaturatesTheDeadline(t *testing.T) {
	for _, expiresIn := range []int64{math.MaxInt64, math.MaxInt64 / int64(time.Second) * 4, 200 * 365 * 86400} {
		t.Run(strconv.FormatInt(expiresIn, 10), func(t *testing.T) {
			var calls atomic.Int32
			p := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
				n := calls.Add(1)
				return &TokenSet{AccessToken: "AT" + strconv.Itoa(int(n)), ExpiresIn: expiresIn}, nil
			}, 30)
			for i := 0; i < 2; i++ {
				if tok, err := p.Token(context.Background()); err != nil || tok != "AT1" {
					t.Fatalf("call %d: Token() = %q, %v — want AT1", i+1, tok, err)
				}
			}
			if n := calls.Load(); n != 1 {
				t.Fatalf("source called %d times, want 1", n)
			}
		})
	}
}

// The wall clock steps forward 1 h while the monotonic clock moves 1 s: the token is fresh and is served from the cache.
// On the wall clock it was granted again.
func TestProviderCache_monotonic_WhenTheWallClockStepsForward(t *testing.T) {
	p, clk, t0, calls := monotonicProvider(t)
	clk.set(steppedReading(t, t0.Add(time.Second), t0.Add(time.Hour)))
	if tok, err := p.Token(context.Background()); err != nil || tok != "AT1" {
		t.Fatalf("Token() = %q, %v — want AT1 from the cache", tok, err)
	}
	if n := calls.Load(); n != 1 {
		t.Fatalf("source called %d times, want 1", n)
	}
}
