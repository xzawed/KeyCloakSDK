package keycloak

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Token-endpoint Content-Type. The IdP's OAuth `error` is the auth error's code at any status, whatever the
// Content-Type (including none). A 200 is a token only when the media type is application/json — the text before
// the first ';', trimmed, ASCII case ignored. Cells are the pinned contract (a1 is the JSON control, a3 the
// no-header control that x/oauth2 already parsed as JSON). Introspection and the admin self-grant are not on
// this path.
const (
	ctErrBody = `{"error":"invalid_grant","error_description":"x"}`
	ctTokBody = `{"access_token":"t","token_type":"Bearer","expires_in":60}`
	ctSuffix  = "token response Content-Type is not application/json"
	// ctSecret is code-shaped, so only the overlap with what the request sent keeps it out of the code.
	ctSecret = "zebrasecretjk"
)

type ctCell struct {
	name   string
	status int
	ctype  string // empty and omit means no Content-Type header
	omit   bool
	body   string
	ok     bool
	code   string // OAuthError when !ok; empty means none
	suffix bool
	secret string // when set, the client sends it and no rendering of the error may show it
}

func ctCells() []ctCell {
	return []ctCell{
		{name: "a1", status: 400, ctype: "application/json", body: ctErrBody, code: "invalid_grant"},
		{name: "a2", status: 400, ctype: "text/plain", body: ctErrBody, code: "invalid_grant"},
		{name: "a3", status: 400, omit: true, body: ctErrBody, code: "invalid_grant"},
		{name: "b2", status: 201, ctype: "text/plain", body: ctErrBody, code: "invalid_grant"},
		{name: "c1", status: 503, ctype: "text/plain", body: ctErrBody, code: "invalid_grant"},
		{name: "d1", status: 200, ctype: "text/plain", body: ctErrBody, code: "invalid_grant"},
		{name: "d2", status: 200, ctype: "text/plain", body: ctTokBody, suffix: true},
		{name: "d3", status: 200, ctype: "application/json; charset=utf-8", body: ctTokBody, ok: true},
		{name: "d4", status: 200, omit: true, body: ctTokBody, suffix: true},
		{name: "d0", status: 200, ctype: "application/json", body: ctTokBody, ok: true},
		// A form is not a JSON object. At 200 that is not a token, and x/oauth2's parsed code is not carried.
		{name: "d5", status: 200, ctype: "text/plain", body: "error=invalid_grant", suffix: true},
		{name: "d6", status: 200, ctype: "application/x-www-form-urlencoded", body: "error=invalid_grant", suffix: true},
		// The IdP's `error` is the client secret the request sent. The code stays empty and the secret is not rendered.
		{name: "e400", status: 400, ctype: "text/plain", body: `{"error":"` + ctSecret + `"}`, secret: ctSecret},
		{name: "e200", status: 200, ctype: "text/plain", body: `{"error":"` + ctSecret + `"}`, secret: ctSecret},
	}
}

func ctServer(t *testing.T, cell ctCell) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasSuffix(r.URL.Path, "/protocol/openid-connect/token") {
			http.NotFound(w, r)
			return
		}
		if cell.omit {
			// Key present, no value: net/http does not sniff a type and does not emit the header.
			w.Header()["Content-Type"] = nil
		} else {
			w.Header().Set("Content-Type", cell.ctype)
		}
		w.WriteHeader(cell.status)
		_, _ = w.Write([]byte(cell.body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func ctClient(t *testing.T, srv *httptest.Server, secret string) *Client {
	t.Helper()
	if secret == "" {
		secret = "s"
	}
	c, err := New(Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: secret})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func TestTokenContentType(t *testing.T) {
	grants := []struct {
		name string
		run  func(context.Context, *AuthClient) (string, error)
	}{
		{"ClientCredentialsToken", func(ctx context.Context, a *AuthClient) (string, error) {
			ts, err := a.ClientCredentialsToken(ctx)
			if ts == nil {
				return "", err
			}
			return ts.AccessToken, err
		}},
		{"Refresh", func(ctx context.Context, a *AuthClient) (string, error) {
			ts, err := a.Refresh(ctx, "rt")
			if ts == nil {
				return "", err
			}
			return ts.AccessToken, err
		}},
		{"ExchangeCode", func(ctx context.Context, a *AuthClient) (string, error) {
			ts, err := a.ExchangeCode(ctx, "code", "https://app/cb", "verifier", "")
			if ts == nil {
				return "", err
			}
			return ts.AccessToken, err
		}},
		{"provider", func(ctx context.Context, a *AuthClient) (string, error) {
			return NewClientCredentialsTokenProvider(a.ClientCredentialsToken, 30).Token(ctx)
		}},
	}
	for _, cell := range ctCells() {
		for _, g := range grants {
			t.Run(cell.name+"/"+g.name, func(t *testing.T) {
				c := ctClient(t, ctServer(t, cell), cell.secret)
				got, err := g.run(context.Background(), c.Auth)
				if cell.ok {
					if err != nil || got != "t" {
						t.Fatalf("want access token t, got %q, %T: %v", got, err, err)
					}
					return
				}
				var te *TransportError
				if errors.As(err, &te) {
					t.Fatalf("want *AuthError, got *TransportError: %v", err)
				}
				var ae *AuthError
				if !errors.As(err, &ae) {
					t.Fatalf("want *AuthError, got %T: %v", err, err)
				}
				if ae.OAuthError != cell.code {
					t.Errorf("OAuthError = %q, want %q", ae.OAuthError, cell.code)
				}
				if cell.suffix && !strings.HasSuffix(err.Error(), ctSuffix) {
					t.Errorf("message %q does not end with %q", err.Error(), ctSuffix)
				}
				if cell.suffix && (strings.Contains(err.Error(), "text/plain") || (cell.ctype != "" && strings.Contains(err.Error(), cell.ctype))) {
					t.Errorf("message echoes the received Content-Type: %q", err.Error())
				}
				if cell.secret != "" {
					for i, text := range ctRenderings(err) {
						if strings.Contains(text, cell.secret) {
							t.Errorf("rendering #%d contains the client secret: %s", i, text)
						}
					}
				}
			})
		}
	}
}

// ctRenderings is %v, %+v, and the same two verbs down the Unwrap chain.
func ctRenderings(err error) []string {
	out := []string{fmt.Sprintf("%v", err), fmt.Sprintf("%+v", err)}
	for e, i := errors.Unwrap(err), 0; e != nil && i < 8; e, i = errors.Unwrap(e), i+1 {
		out = append(out, fmt.Sprintf("%v", e), fmt.Sprintf("%+v", e))
	}
	return out
}
