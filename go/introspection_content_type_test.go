package keycloak

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

// Introspection Content-Type, and the admin self-grant's token Content-Type. The IdP's OAuth `error` is the auth
// error's code at any status, whatever the Content-Type (including none). A 200 introspection body that does not
// name an error is a result only when the media type is application/json. A 200 token the admin client fetches for
// itself follows the token-endpoint rule: a refusal ends with the token suffix and sends no admin request.
const (
	ictErrBody    = `{"error":"invalid_client","error_description":"x"}`
	ictActiveBody = `{"active":true,"sub":"u1"}`
	ictSuffix     = "introspection response Content-Type is not application/json"
	ictToken      = "tok"
	// The admin grant's access token: a JWT whose exp is far ahead, expires_in 300. sendableBearer accepts it.
	ictAdminToken = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln"
	ictAdminBody  = `{"access_token":"` + ictAdminToken + `","token_type":"Bearer","expires_in":300}`
	ictAdminErr   = `{"error":"invalid_client"}`
)

// ictCell is one pinned introspection or admin-grant response. ctype empty and omit means no Content-Type header.
type ictCell struct {
	name   string
	status int
	ctype  string
	omit   bool
	body   string
	ok     bool
	code   string // OAuthError when !ok; empty means none
	suffix bool
	secret bool // the error value is the client secret; no rendering may show it
}

func introspectionContentTypeCells() []ictCell {
	return []ictCell{
		{name: "a1", status: 400, ctype: "application/json", body: ictErrBody, code: "invalid_client"},
		{name: "a2", status: 400, ctype: "text/plain", body: ictErrBody, code: "invalid_client"},
		{name: "a3", status: 400, omit: true, body: ictErrBody, code: "invalid_client"},
		{name: "a4", status: 401, ctype: "text/plain", body: ictErrBody, code: "invalid_client"},
		{name: "b2", status: 201, ctype: "text/plain", body: ictErrBody, code: "invalid_client"},
		{name: "c1", status: 503, ctype: "text/plain", body: ictErrBody, code: "invalid_client"},
		{name: "d1", status: 200, ctype: "text/plain", body: ictErrBody, code: "invalid_client"},
		{name: "d0", status: 200, ctype: "application/json", body: ictActiveBody, ok: true},
		{name: "d3", status: 200, ctype: "application/json; charset=utf-8", body: ictActiveBody, ok: true},
		{name: "d8", status: 200, ctype: "APPLICATION/JSON", body: ictActiveBody, ok: true},
		{name: "d2", status: 200, ctype: "text/plain", body: ictActiveBody, suffix: true},
		{name: "d7", status: 200, ctype: "text/html", body: ictActiveBody, suffix: true},
		{name: "d4", status: 200, omit: true, body: ictActiveBody, suffix: true},
		{name: "d9", status: 200, ctype: "application/jsonx", body: ictActiveBody, suffix: true},
		{name: "d10", status: 200, ctype: "text/plain;charset=application/json", body: ictActiveBody, suffix: true},
		{name: "d5", status: 200, ctype: "text/plain", body: "error=invalid_client", suffix: true},
		{name: "d6", status: 200, ctype: "application/x-www-form-urlencoded", body: "active=true&sub=u1", suffix: true},
		{name: "e4", status: 400, ctype: "text/plain", body: `{"error":"` + ctSecret + `"}`, secret: true},
		{name: "e2", status: 200, ctype: "text/plain", body: `{"error":"` + ctSecret + `"}`, secret: true},
	}
}

func adminGrantContentTypeCells() []ictCell {
	return []ictCell{
		{name: "g0", status: 200, ctype: "application/json", body: ictAdminBody, ok: true},
		{name: "g3", status: 200, ctype: "application/json; charset=utf-8", body: ictAdminBody, ok: true},
		{name: "g1", status: 200, ctype: "text/plain", body: ictAdminBody, suffix: true},
		{name: "g2", status: 200, omit: true, body: ictAdminBody, suffix: true},
		{name: "g4", status: 200, ctype: "text/html", body: ictAdminBody, suffix: true},
		{name: "g8", status: 200, ctype: "text/plain;charset=application/json", body: ictAdminBody, suffix: true},
		{name: "g5", status: 200, ctype: "text/plain", body: ictAdminErr, code: "invalid_client"},
		{name: "g6", status: 400, ctype: "text/plain", body: ictAdminErr, code: "invalid_client"},
		{name: "g7", status: 200, ctype: "text/plain", body: `{"error":"` + ctSecret + `"}`, secret: true},
	}
}

func ictWrite(w http.ResponseWriter, cell ictCell) {
	if cell.omit {
		// Key present, no value: net/http does not sniff a type and does not emit the header.
		w.Header()["Content-Type"] = nil
	} else {
		w.Header().Set("Content-Type", cell.ctype)
	}
	w.WriteHeader(cell.status)
	_, _ = w.Write([]byte(cell.body))
}

func ictClient(t *testing.T, srv *httptest.Server) *Client {
	t.Helper()
	c, err := New(Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: ctSecret})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	return c
}

func ictWantAuth(t *testing.T, err error, cell ictCell, suffix string) {
	t.Helper()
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
	if cell.suffix && !strings.HasSuffix(err.Error(), suffix) {
		t.Errorf("message %q does not end with %q", err.Error(), suffix)
	}
	if cell.suffix && (strings.Contains(err.Error(), "text/plain") || (cell.ctype != "" && strings.Contains(err.Error(), cell.ctype))) {
		t.Errorf("message echoes the received Content-Type: %q", err.Error())
	}
	if cell.secret {
		for i, text := range ctRenderings(err) {
			if strings.Contains(text, ctSecret) {
				t.Errorf("rendering #%d contains the client secret: %s", i, text)
			}
		}
	}
}

func TestIntrospectionContentType(t *testing.T) {
	for _, cell := range introspectionContentTypeCells() {
		t.Run(cell.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				_ = r.Body.Close()
				ictWrite(w, cell)
			}))
			t.Cleanup(srv.Close)
			res, err := ictClient(t, srv).Auth.Introspect(context.Background(), ictToken)
			if cell.ok {
				if err != nil || res == nil || !res.Active {
					t.Fatalf("want active introspection, got %#v, %T: %v", res, err, err)
				}
				return
			}
			ictWantAuth(t, err, cell, ictSuffix)
		})
	}
}

func TestAdminGrantContentType(t *testing.T) {
	for _, cell := range adminGrantContentTypeCells() {
		t.Run(cell.name, func(t *testing.T) {
			var adminHits atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				_ = r.Body.Close()
				if strings.Contains(r.URL.Path, "/admin/") {
					adminHits.Add(1)
					w.Header().Set("Content-Type", "application/json")
					w.WriteHeader(http.StatusOK)
					_, _ = w.Write([]byte("[]"))
					return
				}
				ictWrite(w, cell)
			}))
			t.Cleanup(srv.Close)
			c := ictClient(t, srv)
			admin, err := c.Admin(context.Background())
			if cell.ok {
				if err != nil {
					t.Fatalf("grant: %v", err)
				}
				if _, err := admin.Users.Search(context.Background(), "", 0, 1); err != nil {
					t.Fatalf("users: %v", err)
				}
				if got := adminHits.Load(); got != 1 {
					t.Fatalf("admin requests = %d, want 1", got)
				}
				return
			}
			ictWantAuth(t, err, cell, ctSuffix)
			if got := adminHits.Load(); got != 0 {
				t.Errorf("admin requests = %d, want 0", got)
			}
		})
	}
}
