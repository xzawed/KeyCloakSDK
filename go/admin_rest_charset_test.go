package keycloak

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"unicode/utf16"

	"github.com/Nerzal/gocloak/v13"
)

// An admin facade read uses a 2xx body only when it is UTF-8 JSON text. A charset parameter has no
// effect. Anything else fails as a 2xx body that is not JSON already fails: *TransportError, and the
// message does not quote the body. Raw() is not a facade read.

const (
	adminCharsetJSON = "application/json"
	adminCharsetNote = "bodysecret"
	adminCharsetE    = "\u00e9"
)

func TestAdminRestCharsetUsed(t *testing.T) {
	for _, surface := range adminCharsetSurfaces {
		for _, cell := range adminCharsetUsed {
			t.Run(surface.name+"/"+cell.name, func(t *testing.T) {
				a := adminCharsetClient(t, cell.contentType, cell.body(surface.text))
				got, err := surface.read(a)
				if err != nil {
					t.Fatalf("UTF-8 body was refused: %v", err)
				}
				if got != adminCharsetE {
					t.Fatalf("value %q, want U+00E9", got)
				}
			})
		}
	}
}

func TestAdminRestCharsetRefused(t *testing.T) {
	for _, surface := range adminCharsetSurfaces {
		for _, cell := range adminCharsetRefused {
			t.Run(surface.name+"/"+cell.name, func(t *testing.T) {
				a := adminCharsetClient(t, cell.contentType, cell.body(surface.text))
				got, err := surface.read(a)
				var te *TransportError
				if !errors.As(err, &te) {
					t.Fatalf("got (%q, %v), want *TransportError", got, err)
				}
				msg := err.Error()
				if strings.Contains(msg, adminCharsetNote) || strings.Contains(msg, string([]byte{0xC3, 0x28})) {
					t.Fatalf("error quotes the body: %q", msg)
				}
				adminMediaFixedText(t, err)
			})
		}
	}
}

func TestAdminRestCharsetRaw(t *testing.T) {
	text := `[{"id":"u1","username":"` + adminCharsetE + `","note":"` + adminCharsetNote + `"}]`
	body := adminCharsetSwap(text, []byte(adminCharsetE), []byte{0xC3, 0x28})
	a := adminCharsetClient(t, adminCharsetJSON, body)
	users, err := a.Raw().GetUsers(context.Background(), "t", "r", gocloak.GetUsersParams{})
	if err != nil || len(users) != 1 {
		t.Fatalf("Raw() must still use a body that is not UTF-8, got len=%d err=%v", len(users), err)
	}
}

// An error body of a facade read is another rule. Bytes that are not UTF-8 stay the status's *AdminError
// (ErrNotFound at 404). They are not the failure a 2xx body gocloak could not read gets.
func TestAdminRestCharsetErrorBodyIsAnotherRule(t *testing.T) {
	body := []byte("{\"errorMessage\":\"n\xc3\x28(pe\"}")
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", adminCharsetJSON)
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write(body)
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}, staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })

	_, err = a.Users.Get(context.Background(), "u1")
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("errors.Is(err, ErrNotFound) = false, err = %v", err)
	}
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusNotFound {
		t.Fatalf("got %T %v, want *AdminError status 404", err, err)
	}
	if strings.Contains(err.Error(), "could not read") {
		t.Fatalf("error body was judged by the UTF-8 rule: %q", err.Error())
	}
}

type adminCharsetSurface struct {
	name string
	text string
	read func(*AdminClient) (string, error)
}

type adminCharsetCell struct {
	name, contentType string
	body              func(text string) []byte
}

var adminCharsetSurfaces = []adminCharsetSurface{
	{
		name: "Users.Search",
		text: `[{"id":"u1","username":"` + adminCharsetE + `","note":"` + adminCharsetNote + `"}]`,
		read: func(a *AdminClient) (string, error) {
			users, err := a.Users.Search(context.Background(), "alice", 0, 10)
			if err != nil || len(users) != 1 || users[0].Username == nil {
				return "", errOr(err, "search did not return the user")
			}
			return *users[0].Username, nil
		},
	},
	{
		name: "Users.Get",
		text: `{"id":"u1","username":"` + adminCharsetE + `","note":"` + adminCharsetNote + `"}`,
		read: func(a *AdminClient) (string, error) {
			user, err := a.Users.Get(context.Background(), "u1")
			if err != nil || user == nil || user.Username == nil {
				return "", errOr(err, "get did not return the user")
			}
			return *user.Username, nil
		},
	},
	{
		name: "Groups.Get",
		text: `{"id":"g1","name":"` + adminCharsetE + `","note":"` + adminCharsetNote + `"}`,
		read: func(a *AdminClient) (string, error) {
			group, err := a.Groups.Get(context.Background(), "g1")
			if err != nil || group == nil || group.Name == nil {
				return "", errOr(err, "get did not return the group")
			}
			return *group.Name, nil
		},
	},
}

var adminCharsetUsed = []adminCharsetCell{
	{name: "charset=utf-16", contentType: adminCharsetJSON + "; charset=utf-16", body: adminCharsetUTF8},
	{name: "charset=utf-32", contentType: adminCharsetJSON + "; charset=utf-32", body: adminCharsetUTF8},
	{name: "charset=utf-16le", contentType: adminCharsetJSON + "; charset=utf-16le", body: adminCharsetUTF8},
	{name: "charset=iso-8859-1", contentType: adminCharsetJSON + "; charset=iso-8859-1", body: adminCharsetUTF8},
	{name: "application/json", contentType: adminCharsetJSON, body: adminCharsetUTF8},
	{name: "charset=utf-8", contentType: adminCharsetJSON + "; charset=utf-8", body: adminCharsetUTF8},
}

var adminCharsetRefused = []adminCharsetCell{
	{name: "UTF-16LE with charset=utf-16le", contentType: adminCharsetJSON + "; charset=utf-16le", body: adminCharsetUTF16LE},
	{name: "UTF-16LE", contentType: adminCharsetJSON, body: adminCharsetUTF16LE},
	{name: "UTF-16BE with charset=utf-16be", contentType: adminCharsetJSON + "; charset=utf-16be", body: adminCharsetUTF16BE},
	{name: "UTF-16BE", contentType: adminCharsetJSON, body: adminCharsetUTF16BE},
	{name: "leading BOM", contentType: adminCharsetJSON, body: adminCharsetBOM},
	{name: "not UTF-8 inside username", contentType: adminCharsetJSON, body: adminCharsetBadField},
	{name: "not UTF-8 inside unbound member", contentType: adminCharsetJSON, body: adminCharsetBadUnbound},
	{name: "NUL inside a string", contentType: adminCharsetJSON, body: adminCharsetNUL},
	{name: "not json", contentType: adminCharsetJSON, body: adminMediaNotJSON},
}

func adminCharsetUTF8(text string) []byte { return []byte(text) }

func adminCharsetUTF16LE(text string) []byte { return adminCharsetUTF16(text, true) }

func adminCharsetUTF16BE(text string) []byte { return adminCharsetUTF16(text, false) }

func adminCharsetUTF16(text string, le bool) []byte {
	units := utf16.Encode([]rune(text))
	out := make([]byte, 2*len(units))
	for i, u := range units {
		if le {
			out[2*i], out[2*i+1] = byte(u), byte(u>>8)
		} else {
			out[2*i], out[2*i+1] = byte(u>>8), byte(u)
		}
	}
	return out
}

func adminCharsetBOM(text string) []byte {
	return append([]byte{0xEF, 0xBB, 0xBF}, []byte(text)...)
}

func adminCharsetBadField(text string) []byte {
	return adminCharsetSwap(text, []byte(adminCharsetE), []byte{0xC3, 0x28})
}

func adminCharsetBadUnbound(text string) []byte {
	i := strings.LastIndex(text, "}")
	with := text[:i] + `,"zz":"ZZ"}` + text[i+1:]
	return adminCharsetSwap(with, []byte("ZZ"), []byte{0xC3, 0x28})
}

func adminCharsetNUL(text string) []byte {
	return adminCharsetSwap(text, []byte(adminCharsetE), []byte{'a', 0x00, 'b'})
}

func adminCharsetSwap(text string, from, to []byte) []byte {
	b := []byte(text)
	i := indexBytes(b, from)
	if i < 0 {
		panic("admin charset fixture: marker missing")
	}
	out := make([]byte, 0, len(b)-len(from)+len(to))
	out = append(out, b[:i]...)
	out = append(out, to...)
	out = append(out, b[i+len(from):]...)
	return out
}

func indexBytes(b, sub []byte) int {
	return strings.Index(string(b), string(sub))
}

func adminCharsetClient(t *testing.T, contentType string, body []byte) *AdminClient {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", contentType)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(body)
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}, staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })
	return a
}

func errOr(err error, fallback string) error {
	if err != nil {
		return err
	}
	return errors.New(fallback)
}

// A facade read also uses a 2xx body only when its Content-Type is application/json, by the token
// responses' judge (jsonMedia on every Content-Type line joined with ", "), and only when the body is
// JSON text, so not empty and not whitespace alone. Every refusal is the fixed errAdminBodyNotUTF8
// text, the not json control included: it quotes no body byte, so not encoding/json's "invalid
// character" either (registry go-admin-not-json-quotes-byte). Raw() is not a facade read.

const adminMediaMarker = "v-marker"

type adminMediaCell struct {
	name   string
	header []string // the Content-Type field lines; nil sends none
	body   func(text string) []byte
}

// adminMediaControl is the not json control: application/json and the 8 bytes "not json".
var adminMediaControl = adminMediaCell{name: "not json", header: []string{adminCharsetJSON}, body: adminMediaNotJSON}

var adminMediaRefused = []adminMediaCell{
	{name: "text/plain", header: []string{"text/plain"}, body: adminCharsetUTF8},
	{name: "text/plain; charset=utf-8", header: []string{"text/plain; charset=utf-8"}, body: adminCharsetUTF8},
	{name: "no Content-Type", header: nil, body: adminCharsetUTF8},
	{name: "application/problem+json", header: []string{"application/problem+json"}, body: adminCharsetUTF8},
	{name: "application/jsonx", header: []string{"application/jsonx"}, body: adminCharsetUTF8},
	{name: "application/json, text/plain", header: []string{"application/json, text/plain"}, body: adminCharsetUTF8},
	{name: "empty body", header: []string{adminCharsetJSON}, body: func(string) []byte { return nil }},
	{name: "whitespace body", header: []string{adminCharsetJSON}, body: func(string) []byte { return []byte(" \t\r\n ") }},
}

var adminMediaUsed = []adminMediaCell{
	{name: "APPLICATION/JSON", header: []string{"APPLICATION/JSON"}, body: adminCharsetUTF8},
	{name: "application/json ;charset=utf-8", header: []string{"application/json ;charset=utf-8"}, body: adminCharsetUTF8},
}

func TestAdminRestCharsetMediaTypeRefused(t *testing.T) {
	for _, surface := range adminCharsetSurfaces {
		text := adminMediaText(surface)
		_, control := surface.read(adminMediaClient(t, adminMediaControl.header, adminMediaControl.body(text)))
		for _, cell := range append([]adminMediaCell{adminMediaControl}, adminMediaRefused...) {
			t.Run(surface.name+"/"+cell.name, func(t *testing.T) {
				got, err := surface.read(adminMediaClient(t, cell.header, cell.body(text)))
				var te *TransportError
				if !errors.As(err, &te) {
					t.Fatalf("got (%q, %v), want *TransportError", got, err)
				}
				adminMediaFixedText(t, err)
				if control == nil || err.Error() != control.Error() {
					t.Fatalf("message %q, want the not json control's %v", err.Error(), control)
				}
			})
		}
	}
}

func TestAdminRestCharsetMediaTypeUsed(t *testing.T) {
	for _, surface := range adminCharsetSurfaces {
		for _, cell := range adminMediaUsed {
			t.Run(surface.name+"/"+cell.name, func(t *testing.T) {
				got, err := surface.read(adminMediaClient(t, cell.header, cell.body(adminMediaText(surface))))
				if err != nil || got != adminMediaMarker {
					t.Fatalf("got (%q, %v), want %q", got, err, adminMediaMarker)
				}
			})
		}
	}
}

// Raw() keeps gocloak's own reading: a text/plain 2xx is nothing for resty to bind, so the list is
// empty and there is no error, as on main.
func TestAdminRestCharsetRawMediaType(t *testing.T) {
	text := `[{"id":"u1","username":"` + adminMediaMarker + `"}]`
	a := adminMediaClient(t, []string{"text/plain"}, []byte(text))
	users, err := a.Raw().GetUsers(context.Background(), "t", "r", gocloak.GetUsersParams{})
	if err != nil || len(users) != 0 {
		t.Fatalf("Raw() text/plain: got len=%d err=%v, want an empty list and no error", len(users), err)
	}
}

// A facade read answered 204 holds no JSON text: a 204 cannot contain content (RFC 9110 §15.3.5), so it
// is the not json case whatever bytes come with it. An HTTP/2 server can send DATA after a 204's HEADERS
// and Go's h2 client keeps them, while resty returns before binding a 204, so the read came back empty
// with no error. HTTP/1.1 drops a 204's body, so the answer comes from a RoundTripper put where the
// pooled transport sits, under the SDK's own chain (adminBodyTransport over wireScrubTransport).
func TestAdminRestCharsetNoContent204(t *testing.T) {
	for _, surface := range adminCharsetSurfaces {
		for _, cell := range []struct {
			name string
			body []byte
		}{
			{name: "JSON body", body: []byte(adminMediaText(surface))},
			{name: "no body"},
		} {
			t.Run(surface.name+"/"+cell.name, func(t *testing.T) {
				a := adminMediaClient(t, []string{adminCharsetJSON}, nil) // its server is never asked
				a.gc.RestyClient().SetTransport(adminBodyTransport{wireScrubTransport{answer204{cell.body}}})
				got, err := surface.read(a)
				var te *TransportError
				if !errors.As(err, &te) {
					t.Fatalf("got (%q, %v), want *TransportError", got, err)
				}
				adminMediaFixedText(t, err)
			})
		}
	}
}

// answer204 answers every request 204, application/json, with body (none when empty), as an HTTP/2
// server that sends DATA after a 204's HEADERS does.
type answer204 struct{ body []byte }

func (f answer204) RoundTrip(req *http.Request) (*http.Response, error) {
	body := io.ReadCloser(http.NoBody)
	if len(f.body) > 0 {
		body = io.NopCloser(bytes.NewReader(f.body))
	}
	return &http.Response{Status: "204 No Content", StatusCode: http.StatusNoContent, Proto: "HTTP/2.0", ProtoMajor: 2,
		Header: http.Header{"Content-Type": {adminCharsetJSON}}, Body: body, ContentLength: int64(len(f.body)), Request: req}, nil
}

// adminMediaFixedText fails t unless every message in err's chain is free of body text and err's
// own message is the fixed errAdminBodyNotUTF8 text.
func adminMediaFixedText(t *testing.T, err error) {
	t.Helper()
	if !strings.Contains(err.Error(), errAdminBodyNotUTF8.Error()) {
		t.Fatalf("message %q, want it to contain %q", err.Error(), errAdminBodyNotUTF8.Error())
	}
	for _, e := range adminMediaChain(err) {
		for _, quoted := range []string{"invalid character", adminMediaMarker, adminCharsetNote, "not json"} {
			if strings.Contains(e.Error(), quoted) {
				t.Fatalf("a message in the chain holds %q: %q", quoted, e.Error())
			}
		}
	}
}

// adminMediaChain is err and every error it wraps, errors.Join's branches included.
func adminMediaChain(err error) []error {
	chain := []error{err}
	switch u := err.(type) {
	case interface{ Unwrap() error }:
		if next := u.Unwrap(); next != nil {
			chain = append(chain, adminMediaChain(next)...)
		}
	case interface{ Unwrap() []error }:
		for _, next := range u.Unwrap() {
			chain = append(chain, adminMediaChain(next)...)
		}
	}
	return chain
}

func adminMediaNotJSON(string) []byte { return []byte("not json") }

// adminMediaText is the surface's valid UTF-8 JSON with the marker where its name was.
func adminMediaText(surface adminCharsetSurface) string {
	return strings.Replace(surface.text, adminCharsetE, adminMediaMarker, 1)
}

// adminMediaClient serves every request a 200 with header as its Content-Type field lines (none when
// nil — net/http then sniffs nothing) and body.
func adminMediaClient(t *testing.T, header []string, body []byte) *AdminClient {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header()["Content-Type"] = header
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(body)
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}, staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })
	return a
}

// A facade read uses a 2xx application/json body only when its top-level JSON value has the read's
// shape: a listing's is an array, a get's an object — Keycloak 26.6 answers every one that way.
// Any other value, null included, is the not json control's error on the same read (same class,
// same message), and no message in the chain holds the body. A listing's elements are judged by
// TestAdminRestCharsetElementRefused below, so no cell here puts a non-object in one.

const adminShapeMarker = "w-marker"

type adminShapeRead struct {
	name string
	list bool
	ids  func(*AdminClient) ([]string, error) // the id of each value the read returned
}

var adminShapeReads = []adminShapeRead{
	{name: "Users.Search", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.Search(context.Background(), "", 0, 10)
		return adminShapeIDs(v, err, func(u *gocloak.User) *string { return u.ID })
	}},
	{name: "Users.Get", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.Get(context.Background(), "u1")
		return adminShapeID(v, err, func(u *gocloak.User) *string { return u.ID })
	}},
	{name: "Clients.FindByClientID", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.FindByClientID(context.Background(), "c1")
		return adminShapeIDs(v, err, func(c *gocloak.Client) *string { return c.ID })
	}},
	{name: "Clients.Get", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.Get(context.Background(), "c1")
		return adminShapeID(v, err, func(c *gocloak.Client) *string { return c.ID })
	}},
	{name: "Realms.List", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Realms.List(context.Background())
		return adminShapeIDs(v, err, func(r *gocloak.RealmRepresentation) *string { return r.ID })
	}},
	{name: "Realms.Get", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Realms.Get(context.Background(), "r")
		return adminShapeID(v, err, func(r *gocloak.RealmRepresentation) *string { return r.ID })
	}},
	{name: "Roles.List", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Roles.List(context.Background())
		return adminShapeIDs(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Roles.Get", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Roles.Get(context.Background(), "n")
		return adminShapeID(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Groups.List", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Groups.List(context.Background(), 0, 10)
		return adminShapeIDs(v, err, func(g *gocloak.Group) *string { return g.ID })
	}},
	{name: "Groups.Get", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Groups.Get(context.Background(), "g1")
		return adminShapeID(v, err, func(g *gocloak.Group) *string { return g.ID })
	}},
	{name: "Users.RealmRoles", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.RealmRoles(context.Background(), "u1")
		return adminShapeIDs(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Users.Groups", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.Groups(context.Background(), "u1", 0, 10)
		return adminShapeIDs(v, err, func(g *gocloak.Group) *string { return g.ID })
	}},
	{name: "Groups.Members", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Groups.Members(context.Background(), "g1", 0, 10)
		return adminShapeIDs(v, err, func(u *gocloak.User) *string { return u.ID })
	}},
	{name: "Clients.Roles", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.Roles(context.Background(), "c1")
		return adminShapeIDs(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Clients.GetRole", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.GetRole(context.Background(), "c1", "n")
		return adminShapeID(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Clients.GetSecret", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.GetSecret(context.Background(), "c1")
		return adminShapeID(v, err, func(c *gocloak.CredentialRepresentation) *string { return c.ID })
	}},
	{name: "Clients.RegenerateSecret", ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Clients.RegenerateSecret(context.Background(), "c1")
		return adminShapeID(v, err, func(c *gocloak.CredentialRepresentation) *string { return c.ID })
	}},
	{name: "Users.ClientRoles", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.ClientRoles(context.Background(), "u1", "c1")
		return adminShapeIDs(v, err, func(r *gocloak.Role) *string { return r.ID })
	}},
	{name: "Users.Credentials", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.Credentials(context.Background(), "u1")
		return adminShapeIDs(v, err, func(c *gocloak.CredentialRepresentation) *string { return c.ID })
	}},
	{name: "Users.Sessions", list: true, ids: func(a *AdminClient) ([]string, error) {
		v, err := a.Users.Sessions(context.Background(), "u1")
		return adminShapeIDs(v, err, func(s *gocloak.UserSessionRepresentation) *string { return s.ID })
	}},
}

// adminShapeRefused is every top-level value a cell sends that is not the read's shape.
func adminShapeRefused(list bool) []string {
	if list {
		return []string{`null`, `{}`, `{"id":"` + adminShapeMarker + `"}`, `"` + adminShapeMarker + `"`, `0`, `true`}
	}
	return []string{`null`, `[]`, `[{"id":"` + adminShapeMarker + `"}]`, `"` + adminShapeMarker + `"`, `0`, `false`}
}

func TestAdminRestCharsetShapeRefused(t *testing.T) {
	for _, read := range adminShapeReads {
		_, control := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, adminMediaNotJSON("")))
		for _, body := range adminShapeRefused(read.list) {
			t.Run(read.name+"/"+body, func(t *testing.T) {
				if control == nil {
					t.Fatal("the not json control was used")
				}
				got, err := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, []byte(body)))
				if err == nil {
					t.Fatalf("got %q and no error, want the not json control's %T %q", got, control, control.Error())
				}
				if reflect.TypeOf(err) != reflect.TypeOf(control) || err.Error() != control.Error() {
					t.Fatalf("got %T %q, want the not json control's %T %q", err, err.Error(), control, control.Error())
				}
				for _, e := range adminMediaChain(err) {
					if strings.Contains(e.Error(), adminShapeMarker) {
						t.Fatalf("a message in the chain holds the body: %q", e.Error())
					}
				}
			})
		}
	}
}

func TestAdminRestCharsetShapeUsed(t *testing.T) {
	for _, read := range adminShapeReads {
		empty, marked, emptyIDs := `{}`, `{"id":"`+adminShapeMarker+`"}`, []string{""}
		if read.list {
			empty, marked, emptyIDs = `[]`, `[`+marked+`]`, []string{}
		}
		for _, cell := range []struct {
			body string
			want []string
		}{{empty, emptyIDs}, {marked, []string{adminShapeMarker}}} {
			t.Run(read.name+"/"+cell.body, func(t *testing.T) {
				got, err := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, []byte(cell.body)))
				if err != nil || !reflect.DeepEqual(got, cell.want) {
					t.Fatalf("got (%q, %v), want %q", got, err, cell.want)
				}
			})
		}
	}
}

// A listing uses a 2xx application/json array only when every element is a JSON object — Keycloak 26.6
// answers every listing with representations. An element that is null, a number, a string, a
// boolean or an array is the not json control's error on the same read (same class, same message),
// and no message in the chain holds the body. Objects nested inside an element are not judged.

// adminElementRefused is every listing body a cell sends with an element that is not an object.
var adminElementRefused = []string{
	`[null]`, `[1]`, `["` + adminShapeMarker + `"]`, `[true]`, `[[]]`,
	`[{"id":"a"},null]`, ` [ {"id":"a"} , "` + adminShapeMarker + `" ] `,
}

func TestAdminRestCharsetElementRefused(t *testing.T) {
	for _, read := range adminShapeReads {
		if !read.list {
			continue
		}
		_, control := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, adminMediaNotJSON("")))
		for _, body := range adminElementRefused {
			t.Run(read.name+"/"+body, func(t *testing.T) {
				if control == nil {
					t.Fatal("the not json control was used")
				}
				got, err := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, []byte(body)))
				if err == nil {
					t.Fatalf("got %q and no error, want the not json control's %T %q", got, control, control.Error())
				}
				if reflect.TypeOf(err) != reflect.TypeOf(control) || err.Error() != control.Error() {
					t.Fatalf("got %T %q, want the not json control's %T %q", err, err.Error(), control, control.Error())
				}
				for _, e := range adminMediaChain(err) {
					if strings.Contains(e.Error(), adminShapeMarker) {
						t.Fatalf("a message in the chain holds the body: %q", e.Error())
					}
				}
			})
		}
	}
}

func TestAdminRestCharsetElementUsed(t *testing.T) {
	for _, read := range adminShapeReads {
		if !read.list {
			continue
		}
		for _, cell := range []struct {
			body string
			want []string
		}{
			{`[{}]`, []string{""}},
			{`[{"id":"` + adminShapeMarker + `"}]`, []string{adminShapeMarker}},
			{` [ {"id":"a"} , {"id":"b"} ] `, []string{"a", "b"}},
			{`[{"id":"a,[1]\"]","x":[1,null,[],"]"]}]`, []string{`a,[1]"]`}}, // nested values are not judged
		} {
			t.Run(read.name+"/"+cell.body, func(t *testing.T) {
				got, err := read.ids(adminMediaClient(t, []string{adminCharsetJSON}, []byte(cell.body)))
				if err != nil || !reflect.DeepEqual(got, cell.want) {
					t.Fatalf("got (%q, %v), want %q", got, err, cell.want)
				}
			})
		}
	}
}

// onlyObjects reads strings, escapes and nesting so that only the top-level array's own elements are
// judged.
func TestAdminRestCharsetElementScanner(t *testing.T) {
	for body, want := range map[string]bool{
		`[]`:                               true,
		" [ \t\r\n] ":                      true,
		`[{},{}]`:                          true,
		`[{"a":[1,null,"]"],"b":{"c":2}}]`: true,
		`[{"id":"a\\"},{"id":"\",1"}]`:     true,
		`[{"id":"a\\"},1]`:                 false,
		`[{"id":"a\""},null]`:              false,
		`[{"a":[]},[]]`:                    false,
		`[{}, "x"]`:                        false,
		`[-1]`:                             false,
	} {
		if got := onlyObjects([]byte(body)); got != want {
			t.Errorf("onlyObjects(%s) = %v, want %v", body, got, want)
		}
	}
}

// adminShapeIDs is the id of each element of a listing ("<nil>" for a nil one), or err.
func adminShapeIDs[T any](values []*T, err error, id func(*T) *string) ([]string, error) {
	if err != nil {
		return nil, err
	}
	ids := []string{}
	for _, v := range values {
		if v == nil {
			ids = append(ids, "<nil>")
			continue
		}
		ids = append(ids, gocloak.PString(id(v)))
	}
	return ids, nil
}

// adminShapeID is a get's value as adminShapeIDs gives a one-element listing's.
func adminShapeID[T any](value *T, err error, id func(*T) *string) ([]string, error) {
	return adminShapeIDs([]*T{value}, err, id)
}
