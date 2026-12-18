package keycloak

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// The server text an Admin REST error carries (gocloak's APIError.Message: the status line, then the body's error ·
// errorMessage · error_description; Realms.Update's raw PUT: the whole body) is withheld when it contains the bearer the
// request sent, or spans lines (registry error-message-surface-unspecified, server-body branch). Withheld means the
// constant takes the text's place and nothing reachable from the SDK error — message, string forms, every cause —
// carries the bearer or the text. Not withheld, the error is byte-for-byte what it was.
//
// ⚠️ No failure message here prints the bearer: texts are printed with it replaced by ***.

// bodyWithheldBearer passes sendableBearer (b64token) and has both cases, so an upper-cased echo differs from it.
const bodyWithheldBearer = "AbC-test.Bearer_9z~"

// bodyWithheldIdP is the stub: its token endpoint issues bodyWithheldBearer, and every admin request is answered by
// answer, after recording the Authorization it carried.
type bodyWithheldIdP struct {
	srv    *httptest.Server
	answer atomic.Pointer[func(http.ResponseWriter, *http.Request)]
	auth   atomic.Pointer[string]
}

func newBodyWithheldIdP(t *testing.T) *bodyWithheldIdP {
	t.Helper()
	return newBodyWithheldIdPIssuing(t, bodyWithheldBearer)
}

// newBodyWithheldIdPIssuing is newBodyWithheldIdP with the token endpoint issuing bearer instead.
func newBodyWithheldIdPIssuing(t *testing.T, bearer string) *bodyWithheldIdP {
	t.Helper()
	p := &bodyWithheldIdP{}
	p.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/protocol/openid-connect/token") {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"access_token":"` + bearer + `","token_type":"Bearer","expires_in":300}`))
			return
		}
		h := r.Header.Get("Authorization")
		p.auth.Store(&h)
		(*p.answer.Load())(w, r)
	}))
	t.Cleanup(p.srv.Close)
	return p
}

func (p *bodyWithheldIdP) admin(t *testing.T) *AdminClient {
	t.Helper()
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	a, err := c.Admin(context.Background())
	if err != nil {
		t.Fatalf("admin construction: %v", err)
	}
	return a
}

// answerWith makes every admin request get status, Content-Type ct (none when "") and body.
func answerWith(status int, ct, body string) func(http.ResponseWriter, *http.Request) {
	return func(w http.ResponseWriter, _ *http.Request) {
		if ct != "" {
			w.Header().Set("Content-Type", ct)
		}
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}
}

// answerWithReason answers with a status line whose reason phrase the server chose — net/http's ResponseWriter always
// writes the standard one, so the connection is hijacked.
func answerWithReason(code int, reason string) func(http.ResponseWriter, *http.Request) {
	return func(w http.ResponseWriter, _ *http.Request) {
		conn, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		_, _ = fmt.Fprintf(buf, "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", code, reason)
		_ = buf.Flush()
	}
}

// bodyWithheldCalls are the facade calls the cases run: two typed gocloak calls and the raw PUT.
var bodyWithheldCalls = map[string]func(context.Context, *AdminClient) error{
	"Users.Get": func(ctx context.Context, a *AdminClient) error {
		_, err := a.Users.Get(ctx, "u1")
		return err
	},
	"Users.Create": func(ctx context.Context, a *AdminClient) error {
		_, err := a.Users.Create(ctx, gocloak.User{Username: gocloak.StringP("alice")})
		return err
	},
	"Realms.Update": func(ctx context.Context, a *AdminClient) error {
		return a.Realms.Update(ctx, "r2", gocloak.RealmRepresentation{Realm: gocloak.StringP("r2")})
	},
}

// reachableTexts is every text reachable from err: each error in the chain (Unwrap, both forms) in every string verb.
func reachableTexts(err error) []string {
	var out []string
	var walk func(error)
	walk = func(e error) {
		if e == nil {
			return
		}
		out = append(out, e.Error(), fmt.Sprintf("%v", e), fmt.Sprintf("%+v", e), fmt.Sprintf("%#v", e),
			fmt.Sprintf("%s", e), fmt.Sprintf("%q", e))
		if ae, ok := e.(*AdminError); ok {
			out = append(out, ae.Msg, fmt.Sprintf("%#v", *ae))
		}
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

// masked is s with the bearer replaced by ***, for failure messages.
func masked(s string) string { return strings.ReplaceAll(s, bodyWithheldBearer, "***") }

func TestAdminBodyWithheld(t *testing.T) {
	cases := []struct {
		name, call string
		answer     func(http.ResponseWriter, *http.Request)
		status     int
		leaked     string // the server text that must not be reachable
	}{
		// (a) a typed call whose Keycloak-shaped body echoes the bearer.
		{"a1 get 403 errorMessage echoes the bearer", "Users.Get",
			answerWith(403, "application/json", `{"errorMessage":"bad token `+bodyWithheldBearer+`"}`), 403, "bad token"},
		{"a2 create 400 error_description echoes the bearer", "Users.Create",
			answerWith(400, "application/json", `{"error":"invalid_request","error_description":"bearer `+bodyWithheldBearer+` refused"}`),
			400, "invalid_request"},
		// (b) a 5xx whose body is not JSON and carries the bearer — the raw PUT carries the whole body.
		{"b1 raw PUT 500 text body echoes the bearer", "Realms.Update",
			answerWith(500, "text/plain", "upstream failed; Authorization: Bearer "+bodyWithheldBearer), 500, "upstream failed"},
		// (b) the reason phrase is server text too: gocloak's message opens with the status line.
		{"b2 get 502 reason phrase echoes the bearer", "Users.Get",
			answerWithReason(502, "bad gateway for "+bodyWithheldBearer), 502, "bad gateway for"},
		// (c) text spanning lines, no bearer.
		{"c1 get 409 errorMessage spans lines", "Users.Get",
			answerWith(409, "application/json", `{"errorMessage":"line one\nline two"}`), 409, "line one"},
		{"c2 raw PUT 500 text body spans lines", "Realms.Update",
			answerWith(500, "text/plain", "first line\r\nsecond line"), 500, "first line"},
		{"c3 create 400 errorMessage has a lone CR", "Users.Create",
			answerWith(400, "application/json", `{"errorMessage":"part one\rpart two"}`), 400, "part one"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := newBodyWithheldIdP(t)
			a := p.admin(t)
			p.answer.Store(&tc.answer)
			err := bodyWithheldCalls[tc.call](context.Background(), a)
			if got := p.auth.Load(); got == nil || *got != "Bearer "+bodyWithheldBearer {
				t.Fatalf("the admin request did not carry the stub's bearer")
			}
			var ae *AdminError
			if !errors.As(err, &ae) {
				t.Fatalf("want *AdminError, got %T: %s", err, masked(fmt.Sprint(err)))
			}
			if ae.StatusCode != tc.status || ae.Msg != "response body withheld" {
				t.Errorf("got HTTP %d Msg %q, want HTTP %d and the withheld constant", ae.StatusCode, masked(ae.Msg), tc.status)
			}
			if want := fmt.Sprintf("keycloak: admin: HTTP %d: response body withheld", tc.status); err.Error() != want {
				t.Errorf("Error() = %q, want %q", masked(err.Error()), want)
			}
			for _, s := range reachableTexts(err) {
				if strings.Contains(s, bodyWithheldBearer) {
					t.Errorf("a reachable text carries the bearer: %q", masked(s))
				}
				if strings.Contains(s, tc.leaked) {
					t.Errorf("a reachable text carries the withheld server text: %q", masked(s))
				}
				if strings.ContainsAny(s, "\r\n") {
					t.Errorf("a reachable text spans lines: %q", masked(s))
				}
			}
			var apiErr *gocloak.APIError
			if errors.As(err, &apiErr) {
				t.Errorf("gocloak's *APIError (whose Message holds the server text) is still reachable with errors.As")
			}
		})
	}
	// The sentinels still follow the status when the text is withheld.
	t.Run("sentinels hold when withheld", func(t *testing.T) {
		p := newBodyWithheldIdP(t)
		a := p.admin(t)
		for status, sentinel := range map[int]error{403: ErrForbidden, 404: ErrNotFound, 409: ErrConflict} {
			h := answerWith(status, "application/json", `{"errorMessage":"`+bodyWithheldBearer+`"}`)
			p.answer.Store(&h)
			err := bodyWithheldCalls["Users.Get"](context.Background(), a)
			if !errors.Is(err, sentinel) {
				t.Errorf("HTTP %d withheld: errors.Is(err, %v) = false", status, sentinel)
			}
		}
	})
}

// TestAdminBodyWithheldControl — (e) the text is carried exactly as before when it neither contains the bearer nor spans
// lines, gocloak's *APIError included. An echo of the bearer that differs in case is not the bearer (ordinal,
// case-sensitive), and a typed call's text/plain 5xx carries only the status line, as it did.
func TestAdminBodyWithheldControl(t *testing.T) {
	upper := strings.ToUpper(bodyWithheldBearer)
	cases := []struct {
		name, call string
		answer     func(http.ResponseWriter, *http.Request)
		want       string // Error()
		apiMessage string // the reachable *gocloak.APIError's Message
	}{
		{"e1 create 409 User exists", "Users.Create",
			answerWith(409, "application/json", `{"errorMessage":"User exists with same username"}`),
			"keycloak: admin: HTTP 409: 409 Conflict: User exists with same username",
			"409 Conflict: User exists with same username"},
		{"e2 get 404 error and errorMessage", "Users.Get",
			answerWith(404, "application/json", `{"error":"not_found","errorMessage":"User not found"}`),
			"keycloak: admin: HTTP 404: 404 Not Found: not_found: User not found",
			"404 Not Found: not_found: User not found"},
		{"e3 raw PUT 409 whole body", "Realms.Update",
			answerWith(409, "application/json", `{"errorMessage":"Realm with same name exists"}`),
			`keycloak: admin: HTTP 409: {"errorMessage":"Realm with same name exists"}`,
			`{"errorMessage":"Realm with same name exists"}`},
		{"e4 upper-cased echo is not the bearer", "Users.Get",
			answerWith(403, "application/json", `{"errorMessage":"bad token `+upper+`"}`),
			"keycloak: admin: HTTP 403: 403 Forbidden: bad token " + upper,
			"403 Forbidden: bad token " + upper},
		{"e5 typed 500 text body is not carried", "Users.Get",
			answerWith(500, "text/plain", "upstream failed; Authorization: Bearer "+bodyWithheldBearer),
			"keycloak: admin: HTTP 500: 500 Internal Server Error",
			"500 Internal Server Error"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p := newBodyWithheldIdP(t)
			a := p.admin(t)
			p.answer.Store(&tc.answer)
			err := bodyWithheldCalls[tc.call](context.Background(), a)
			if err == nil || err.Error() != tc.want {
				t.Fatalf("Error() = %q, want %q", masked(fmt.Sprint(err)), tc.want)
			}
			var apiErr *gocloak.APIError
			if !errors.As(err, &apiErr) || apiErr.Message != tc.apiMessage {
				t.Errorf("the cause must stay gocloak's *APIError with Message %q", tc.apiMessage)
			}
			for _, s := range reachableTexts(err) {
				if strings.Contains(s, bodyWithheldBearer) {
					t.Errorf("a reachable text carries the bearer: %q", masked(s))
				}
			}
		})
	}
}

// TestAdminBodyWithheldWithoutASentBearer — toSDKError with no slot (nothing was sent) compares no bearer: the text is
// carried unless it spans lines.
func TestAdminBodyWithheldWithoutASentBearer(t *testing.T) {
	err := toSDKError(&gocloak.APIError{Code: 409, Message: "409 Conflict: x"}, nil)
	if err.Error() != "keycloak: admin: HTTP 409: 409 Conflict: x" {
		t.Errorf("Error() = %q", err.Error())
	}
	err = toSDKError(&gocloak.APIError{Code: 409, Message: "409 Conflict: a\nb"}, nil)
	if err.Error() != "keycloak: admin: HTTP 409: response body withheld" {
		t.Errorf("Error() = %q", err.Error())
	}
}

// TestAdminBodyWithheldRedirectLocation — a refused redirect's error quotes the Location the server chose (net/http's
// *url.Error, flattened into gocloak's Code-0 message). When that Location echoes the bearer, no reachable text carries
// it; the status's AdminError (SDK words) stays. A Location without the bearer keeps the original cause (control).
func TestAdminBodyWithheldRedirectLocation(t *testing.T) {
	redirect := func(loc string) func(http.ResponseWriter, *http.Request) {
		return func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Location", loc)
			w.WriteHeader(http.StatusFound)
		}
	}
	for _, call := range []string{"Users.Get", "Realms.Update"} {
		t.Run(call+" Location echoes the bearer", func(t *testing.T) {
			p := newBodyWithheldIdP(t)
			a := p.admin(t)
			h := redirect("https://elsewhere.invalid/err?echo=" + bodyWithheldBearer)
			p.answer.Store(&h)
			err := bodyWithheldCalls[call](context.Background(), a)
			var ae *AdminError
			if !errors.As(err, &ae) || ae.StatusCode != http.StatusFound {
				t.Fatalf("want the 302's *AdminError, got %T: %s", err, masked(fmt.Sprint(err)))
			}
			for _, s := range reachableTexts(err) {
				if strings.Contains(s, bodyWithheldBearer) {
					t.Errorf("a reachable text carries the bearer: %q", masked(s))
				}
			}
		})
	}
	t.Run("control: a Location without the bearer keeps gocloak's cause", func(t *testing.T) {
		p := newBodyWithheldIdP(t)
		a := p.admin(t)
		h := redirect("https://elsewhere.invalid/err")
		p.answer.Store(&h)
		err := bodyWithheldCalls["Users.Get"](context.Background(), a)
		var apiErr *gocloak.APIError
		if !errors.As(err, &apiErr) {
			t.Errorf("gocloak's *APIError is no longer reachable for a Location without the bearer: %T", err)
		}
	})
}

// TestAdminBodyWithheldRedirectCutShort — a refused redirect whose body is cut short (Content-Length says more than the
// server sends) did not arrive in full, so it is a *TransportError; its message quoted the Location. When that Location
// echoes the bearer, the message and every cause are the SDK's words.
func TestAdminBodyWithheldRedirectCutShort(t *testing.T) {
	p := newBodyWithheldIdP(t)
	a := p.admin(t)
	h := func(w http.ResponseWriter, _ *http.Request) {
		conn, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		_, _ = fmt.Fprintf(buf, "HTTP/1.1 302 Found\r\nLocation: https://elsewhere.invalid/err?echo=%s\r\n"+
			"Content-Length: 100\r\nConnection: close\r\n\r\nshort", bodyWithheldBearer)
		_ = buf.Flush()
	}
	p.answer.Store(&h)
	err := bodyWithheldCalls["Users.Get"](context.Background(), a)
	var te *TransportError
	if !errors.As(err, &te) || te.Msg != "response body withheld" {
		t.Fatalf("want *TransportError with the withheld constant, got %T: %s", err, masked(fmt.Sprint(err)))
	}
	for _, s := range reachableTexts(err) {
		if strings.Contains(s, bodyWithheldBearer) {
			t.Errorf("a reachable text carries the bearer: %q", masked(s))
		}
	}
}

// TestAdminBodyWithheldSDKWordsAreNotServerText — the error of a 3xx gocloak reported as a success (answered3xx) is the
// SDK's words; a bearer that happens to be a word of them ("lane") is not an echo, so nothing is withheld.
func TestAdminBodyWithheldSDKWordsAreNotServerText(t *testing.T) {
	p := newBodyWithheldIdPIssuing(t, "lane")
	a := p.admin(t)
	h := answerWith(http.StatusMultipleChoices, "", "")
	p.answer.Store(&h)
	err := bodyWithheldCalls["Users.Get"](context.Background(), a)
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusMultipleChoices {
		t.Fatalf("want the 300's *AdminError, got %T: %v", err, err)
	}
	if !strings.Contains(ae.Msg, "a 3xx is not a success") {
		t.Errorf("the SDK's 3xx words were withheld: Msg = %q", ae.Msg)
	}
}

// TestAdminBodyWithheldRedirectTimedOut — the same refused redirect, its body trickled past the read timeout: the
// transport kept the deadline (errors.Is(err, context.DeadlineExceeded) holds) while the message and causes carry no
// bearer.
func TestAdminBodyWithheldRedirectTimedOut(t *testing.T) {
	p := newBodyWithheldIdP(t)
	release := make(chan struct{})
	t.Cleanup(func() { close(release) })
	h := func(w http.ResponseWriter, _ *http.Request) {
		conn, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		_, _ = fmt.Fprintf(buf, "HTTP/1.1 302 Found\r\nLocation: https://elsewhere.invalid/err?echo=%s\r\n"+
			"Content-Length: 100\r\nConnection: close\r\n\r\nshort", bodyWithheldBearer)
		_ = buf.Flush()
		<-release
	}
	p.answer.Store(&h)
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s", ReadTimeout: 300})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	a, err := c.Admin(context.Background())
	if err != nil {
		t.Fatalf("admin construction: %v", err)
	}
	err = bodyWithheldCalls["Users.Get"](context.Background(), a)
	var te *TransportError
	if !errors.As(err, &te) || te.Msg != "response body withheld" {
		t.Fatalf("want *TransportError with the withheld constant, got %T: %s", err, masked(fmt.Sprint(err)))
	}
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("errors.Is(err, context.DeadlineExceeded) = false: %s", masked(fmt.Sprint(err)))
	}
	for _, s := range reachableTexts(err) {
		if strings.Contains(s, bodyWithheldBearer) {
			t.Errorf("a reachable text carries the bearer: %q", masked(s))
		}
	}
}
