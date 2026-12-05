package keycloak

// [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
// (IACT_URL). One line per (call, cell): IACT|go|<call>|<cell>|<outcome>. No assertions.

import (
	"context"
	"errors"
	"fmt"
	"os"
	"testing"
	"time"
)

func iactLine(err error, ok string) string {
	var ae *AuthError
	var ad *AdminError
	switch {
	case err == nil:
		return "ok|" + ok
	case errors.As(err, &ae):
		return fmt.Sprintf("%T|code=%s|msg=%s", err, ae.OAuthError, err.Error())
	case errors.As(err, &ad):
		return fmt.Sprintf("%T|code=|status=%d|msg=%s", err, ad.StatusCode, err.Error())
	default:
		return fmt.Sprintf("%T|code=|msg=%s", err, err.Error())
	}
}

func TestIACTMeasure(t *testing.T) {
	url := os.Getenv("IACT_URL")
	if url == "" {
		t.Skip("IACT_URL unset")
	}
	rcells := []string{"r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1",
		"y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6",
		"d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0"}
	for _, cell := range []string{"i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8",
		"s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2",
		"z1", "z2", "z3", "z4", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4",
		"m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0"} {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		c, err := New(Config{ServerURL: url, Realm: "ia" + cell, ClientID: "app", ClientSecret: "s3cr3t-value"})
		if err != nil {
			t.Fatalf("New: %v", err)
		}
		res, err := c.Auth.Introspect(ctx, "tok-ia")
		ok := ""
		if err == nil {
			ok = fmt.Sprintf("active=%v/sub=%v/username=%q", res.Active, res.Claims["sub"], res.Username)
		}
		fmt.Printf("IACT|go|Auth.Introspect|%s|%s\n", cell, iactLine(err, ok))
		_ = c.Close()
		cancel()
	}
	for _, cell := range append([]string{"a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3"}, rcells...) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		c, err := New(Config{ServerURL: url, Realm: "ia" + cell, ClientID: "app", ClientSecret: "s3cr3t-value"})
		if err != nil {
			t.Fatalf("New: %v", err)
		}
		stage := "Admin"
		a, err := c.Admin(ctx)
		ok := ""
		if err == nil {
			stage = "Users.Search"
			users, serr := a.Users.Search(ctx, "", 0, 1)
			err = serr
			ok = fmt.Sprintf("users=%d", len(users))
		}
		fmt.Printf("IACT|go|Admin+Users.Search[failed-at=%s]|%s|%s\n", stage, cell, iactLine(err, ok))
		_ = c.Close()
		cancel()
	}
	for _, cell := range rcells {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		c, err := New(Config{ServerURL: url, Realm: "ia" + cell, ClientID: "app", ClientSecret: "s3cr3t-value"})
		if err != nil {
			t.Fatalf("New: %v", err)
		}
		ts, err := c.Auth.ClientCredentialsToken(ctx)
		ok := ""
		if err == nil {
			ok = "access_token=" + ts.AccessToken
		}
		fmt.Printf("IACT|go|auth.clientCredentials|%s|%s\n", cell, iactLine(err, ok))
		_ = c.Close()
		cancel()
	}
}
