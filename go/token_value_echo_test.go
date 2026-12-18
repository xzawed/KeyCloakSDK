package keycloak

import (
	"context"
	"encoding/base64"
	"strings"
	"testing"
	"time"

	"github.com/go-jose/go-jose/v4/jwt"
)

// Token value echo: a JWT rejection from the SDK's own validator quotes no value the token chose — header kid and
// alg, claims iss, aud, azp, payload typ — neither in the message nor anywhere in its Unwrap chain (joined errors
// included). Each kind keeps its own fixed text, and no message carries a CR or LF.

// echoChain returns the top error's Error() and the Error() of every error reachable through Unwrap() error and
// Unwrap() []error.
func echoChain(err error) []string {
	var out []string
	var walk func(error)
	walk = func(e error) {
		if e == nil {
			return
		}
		out = append(out, e.Error())
		switch u := e.(type) {
		case interface{ Unwrap() []error }:
			for _, c := range u.Unwrap() {
				walk(c)
			}
		case interface{ Unwrap() error }:
			walk(u.Unwrap())
		}
	}
	walk(err)
	return out
}

func echoRawToken(header, payload string) string {
	enc := base64.RawURLEncoding.EncodeToString
	return enc([]byte(header)) + "." + enc([]byte(payload)) + "." + enc([]byte("sig"))
}

func TestTokenValueEcho(t *testing.T) {
	ctx := context.Background()
	exp := time.Now().Add(5 * time.Minute)
	good := claims(jwt.Audience{"my-client"}, testISS, exp)

	// One validator for the two kid cases: the first unknown kid spends the forced refetch, the second is refused
	// inside the window.
	fk := newJWTFixture(t)
	vk := fk.validator(t, time.Hour)
	if _, err := vk.Validate(ctx, fk.sign(t, fk.priv, "k1", good)); err != nil {
		t.Fatalf("warm-up: %v", err)
	}

	f := newJWTFixture(t)
	v := f.validator(t, time.Hour)
	cases := []struct {
		name string
		run  func() error
	}{
		{"unknown kid after refetch", func() error {
			_, err := vk.Validate(ctx, fk.sign(t, fk.priv, "KIDCANARY\r\nINJECTED-LINE", good))
			return err
		}},
		{"unknown kid rate-limited", func() error {
			_, err := vk.Validate(ctx, fk.sign(t, fk.priv, "KIDCANARY2\r\nINJECTED-LINE", good))
			return err
		}},
		{"alg refused", func() error {
			_, err := v.Validate(ctx, echoRawToken(`{"alg":"XXALGCANARY\r\nINJ","kid":"k1","typ":"JWT"}`, `{"sub":"u"}`))
			return err
		}},
		{"iss mismatch", func() error {
			_, err := v.Validate(ctx, f.sign(t, f.priv, "k1", claims(jwt.Audience{"my-client"}, "ISSCANARY\r\nX", exp)))
			return err
		}},
		{"aud mismatch", func() error {
			_, err := v.Validate(ctx, f.signWith(t, claims(nil, testISS, exp),
				map[string]any{"aud": "AUDCANARY\r\nX", "typ": "Bearer"}))
			return err
		}},
		{"payload typ wrong", func() error {
			_, err := v.Validate(ctx, f.signWith(t, good, map[string]any{"typ": "TYPCANARY\r\nX"}))
			return err
		}},
		{"azp mismatch on the id_token path", func() error {
			_, err := v.forIDToken("my-client").Validate(ctx,
				f.signWith(t, good, map[string]any{"typ": "ID", "azp": "AZPCANARY\r\nX"}))
			return err
		}},
	}
	tops := map[string]string{}
	for _, c := range cases {
		err := c.run()
		if err == nil {
			t.Errorf("%s: accepted, want a rejection", c.name)
			continue
		}
		top := err.Error()
		if strings.ContainsAny(top, "\r\n") {
			t.Errorf("%s: top message carries CR/LF: %q", c.name, top)
		}
		for i, s := range echoChain(err) {
			if strings.Contains(s, "CANARY") {
				t.Errorf("%s: chain[%d] quotes the token's value: %q", c.name, i, s)
			}
		}
		if prev, dup := tops[top]; dup {
			t.Errorf("%s: same message as %s: %q", c.name, prev, top)
		}
		tops[top] = c.name
	}
	if len(tops) != len(cases) {
		t.Errorf("distinct top messages = %d, want %d", len(tops), len(cases))
	}
}
