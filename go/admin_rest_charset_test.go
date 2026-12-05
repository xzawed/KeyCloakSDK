package keycloak

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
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
				if cell.fixedMessage && !strings.Contains(msg, "admin response is not UTF-8 JSON") {
					t.Fatalf("message %q, want it to contain %q", msg, "admin response is not UTF-8 JSON")
				}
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
	fixedMessage      bool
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
	{name: "not UTF-8 inside username", contentType: adminCharsetJSON, body: adminCharsetBadField, fixedMessage: true},
	{name: "not UTF-8 inside unbound member", contentType: adminCharsetJSON, body: adminCharsetBadUnbound, fixedMessage: true},
	{name: "NUL inside a string", contentType: adminCharsetJSON, body: adminCharsetNUL, fixedMessage: true},
	{name: "not json", contentType: adminCharsetJSON, body: func(string) []byte { return []byte("not json") }},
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
