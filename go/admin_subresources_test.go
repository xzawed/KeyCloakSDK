package keycloak

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// Client roles, the client secret, a user's client-role mappings, password, credentials and sessions — fifteen facade
// calls. Each sends one request: the verb, the raw request target (ids encoded as one segment each —
// admin_path_segment_test.go covers the hostile values), the query and the body asserted exactly. The server
// (newRelationsAdmin) answers only the route the cell expects; anything else is 404.

const (
	subClientPath      = "/admin/realms/r/clients/c%201"
	subClientRolesPath = subClientPath + "/roles"
	subSecretPath      = subClientPath + "/client-secret"
	subMappingPath     = relUserPath + "/role-mappings/clients/c%201"

	// Fake on purpose: neither is a real credential.
	subFakePassword = "example-fake-password-1"
	subFakeSecret   = "example-fake-secret-1"
)

// subresourceCall is one of the fifteen: the request it must send and what it must make of a success.
type subresourceCall struct {
	name, method, target string
	sent                 string // the exact JSON body sent, "" for none
	status               int    // Keycloak 26.6's success status
	answer               string // and its body
	want                 string // the value returned, as JSON; "" for a call that returns none
	call                 func(context.Context, *AdminClient) (any, error)
}

func subresourceCalls() []subresourceCall {
	const role = `{"id":"rid-1","name":"reader"}`
	const both = `[{"id":"rid-1","name":"reader"},{"id":"rid-2","name":"writer"}]`
	none := func(err error) (any, error) { return nil, err }
	return []subresourceCall{
		{"Clients.Roles", http.MethodGet, subClientRolesPath, "", 200, `[` + role + `]`, `[` + role + `]`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Clients.Roles(ctx, "c 1") }},
		{"Clients.GetRole", http.MethodGet, subClientRolesPath + "/a%2Fb", "", 200, role, role,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Clients.GetRole(ctx, "c 1", "a/b") }},
		{"Clients.CreateRole", http.MethodPost, subClientRolesPath, `{"name":"reader"}`, 201, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Clients.CreateRole(ctx, "c 1", gocloak.Role{Name: gocloak.StringP("reader")}))
			}},
		// A rename: the current name is the path, the new one is the body — neither may leak into the other.
		{"Clients.UpdateRole", http.MethodPut, subClientRolesPath + "/old%20name", `{"name":"new name"}`, 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Clients.UpdateRole(ctx, "c 1", "old name", gocloak.Role{Name: gocloak.StringP("new name")}))
			}},
		{"Clients.DeleteRole", http.MethodDelete, subClientRolesPath + "/a%2Fb", "", 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Clients.DeleteRole(ctx, "c 1", "a/b"))
			}},
		{"Clients.GetSecret", http.MethodGet, subSecretPath, "", 200,
			`{"type":"secret","value":"` + subFakeSecret + `"}`, `{"type":"secret","value":"` + subFakeSecret + `"}`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Clients.GetSecret(ctx, "c 1") }},
		{"Clients.RegenerateSecret", http.MethodPost, subSecretPath, "", 200,
			`{"type":"secret","value":"` + subFakeSecret + `"}`, `{"type":"secret","value":"` + subFakeSecret + `"}`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Clients.RegenerateSecret(ctx, "c 1") }},
		{"Users.ClientRoles", http.MethodGet, subMappingPath, "", 200, `[` + role + `]`, `[` + role + `]`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Users.ClientRoles(ctx, "u 1", "c 1") }},
		{"Users.AddClientRoles", http.MethodPost, subMappingPath, both, 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Users.AddClientRoles(ctx, "u 1", "c 1", relRoles))
			}},
		{"Users.RemoveClientRoles", http.MethodDelete, subMappingPath, both, 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Users.RemoveClientRoles(ctx, "u 1", "c 1", relRoles))
			}},
		{"Users.ResetPassword", http.MethodPut, relUserPath + "/reset-password",
			`{"type":"password","value":"` + subFakePassword + `","temporary":false}`, 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Users.ResetPassword(ctx, "u 1", subFakePassword, false))
			}},
		{"Users.Credentials", http.MethodGet, relUserPath + "/credentials", "", 200,
			`[{"id":"cred-1","type":"password"}]`, `[{"id":"cred-1","type":"password"}]`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Users.Credentials(ctx, "u 1") }},
		{"Users.DeleteCredential", http.MethodDelete, relUserPath + "/credentials/cr%3F1", "", 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) {
				return none(a.Users.DeleteCredential(ctx, "u 1", "cr?1"))
			}},
		{"Users.Sessions", http.MethodGet, relUserPath + "/sessions", "", 200,
			`[{"id":"s-1","username":"alice","clients":{"c1":"app"}}]`, `[{"id":"s-1","username":"alice","clients":{"c1":"app"}}]`,
			func(ctx context.Context, a *AdminClient) (any, error) { return a.Users.Sessions(ctx, "u 1") }},
		{"Users.Logout", http.MethodPost, relUserPath + "/logout", "", 204, "", "",
			func(ctx context.Context, a *AdminClient) (any, error) { return none(a.Users.Logout(ctx, "u 1")) }},
	}
}

// assertSameJSON compares two JSON texts by value.
func assertSameJSON(t *testing.T, what, got, want string) {
	t.Helper()
	var g, w any
	if err := json.Unmarshal([]byte(want), &w); err != nil {
		t.Fatalf("bad want %q: %v", want, err)
	}
	if err := json.Unmarshal([]byte(got), &g); err != nil || !reflect.DeepEqual(g, w) {
		t.Fatalf("%s = %q, want %q (%v)", what, got, want, err)
	}
}

func TestAdminSubresourcesSendTheirOneRequestAndReturnTheAnswer(t *testing.T) {
	calls := subresourceCalls()
	if len(calls) != 15 {
		t.Fatalf("%d calls, want 15", len(calls))
	}
	for _, c := range calls {
		t.Run(c.name, func(t *testing.T) {
			a, s := newRelationsAdmin(t, c.method, c.target, c.status, c.answer)
			v, err := c.call(context.Background(), a)
			if err != nil {
				t.Fatal(err)
			}
			if r := s.only(t); c.sent == "" {
				if r.body != "" {
					t.Fatalf("no body is sent, got %q", r.body)
				}
			} else {
				assertSameJSON(t, "body", r.body, c.sent)
			}
			if c.want == "" {
				if v != nil {
					t.Fatalf("value %v, want none", v)
				}
				return
			}
			got, err := json.Marshal(v)
			if err != nil {
				t.Fatal(err)
			}
			assertSameJSON(t, "value", string(got), c.want)
		})
	}
}

// A 404, 409 or 403 is its sentinel, as on every facade call, and a 3xx without a Location is an *AdminError of that
// status; no value comes with an error.
func TestAdminSubresourcesTranslateErrorStatuses(t *testing.T) {
	for _, c := range subresourceCalls() {
		for status, want := range map[int]error{
			http.StatusNotFound:        ErrNotFound,
			http.StatusConflict:        ErrConflict,
			http.StatusForbidden:       ErrForbidden,
			http.StatusMultipleChoices: nil,
			http.StatusFound:           nil,
		} {
			t.Run(c.name+"/"+http.StatusText(status), func(t *testing.T) {
				a, s := newRelationsAdmin(t, c.method, c.target, status, `{"error":"x"}`)
				v, err := c.call(context.Background(), a)
				var ae *AdminError
				if !errors.As(err, &ae) || ae.StatusCode != status || want != nil && !errors.Is(err, want) {
					t.Fatalf("want *AdminError %d (%v), got %T: %v", status, want, err, err)
				}
				if v != nil && !reflect.ValueOf(v).IsZero() {
					t.Fatalf("a value came with the error: %v", v)
				}
				s.only(t)
			})
		}
	}
}

// temporary reaches the body as given — true here, false in the table.
func TestUsersResetPasswordSendsTemporary(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodPut, relUserPath+"/reset-password", http.StatusNoContent, "")
	if err := a.Users.ResetPassword(context.Background(), "u 1", subFakePassword, true); err != nil {
		t.Fatal(err)
	}
	assertSameJSON(t, "body", s.only(t).body, `{"type":"password","value":"`+subFakePassword+`","temporary":true}`)
}

// The two POSTs without a body say so with Content-Length: 0 — what net/http writes for gocloak's bodiless POST.
func TestAdminSubresourcesBodilessPostsSendContentLengthZero(t *testing.T) {
	for name, call := range map[string]func(context.Context, *AdminClient) error{
		"Clients.RegenerateSecret": func(ctx context.Context, a *AdminClient) error {
			_, err := a.Clients.RegenerateSecret(ctx, "c1")
			return err
		},
		"Users.Logout": func(ctx context.Context, a *AdminClient) error { return a.Users.Logout(ctx, "u1") },
	} {
		t.Run(name, func(t *testing.T) {
			var length []string
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				length = r.Header.Values("Content-Length")
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write([]byte(`{}`))
			}))
			defer srv.Close()
			a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r"}, staticProvider{"tok"})
			if err != nil {
				t.Fatal(err)
			}
			defer func() { _ = a.Close() }()
			if err := call(context.Background(), a); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(length, []string{"0"}) {
				t.Fatalf("Content-Length = %q, want 0", length)
			}
		})
	}
}

// Keycloak answers a public client's secret without a value.
func TestClientsGetSecretOfAPublicClientHasNoValue(t *testing.T) {
	a, _ := newRelationsAdmin(t, http.MethodGet, subSecretPath, http.StatusOK, `{"type":"secret"}`)
	got, err := a.Clients.GetSecret(context.Background(), "c 1")
	if err != nil || got == nil || got.Value != nil {
		t.Fatalf("want a representation without a value, got %+v (%v)", got, err)
	}
}

// The user id is judged before the client id (path order), both before the token is asked for.
func TestAdminSubresourcesJudgeTheFirstIDFirst(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodGet, "/never", http.StatusOK, "")
	asked := &countingToken{}
	a.tp = asked
	bad := string([]byte{0xFF})
	for name, c := range map[string]struct{ first, second, want string }{
		"first":  {"..", bad, dotSegment},
		"second": {"u1", bad, unencodableSegment},
	} {
		t.Run(name, func(t *testing.T) {
			ctx := context.Background()
			_, read := a.Users.ClientRoles(ctx, c.first, c.second)
			for _, err := range []error{read, a.Users.RemoveClientRoles(ctx, c.first, c.second, relRoles)} {
				var te *TransportError
				if !errors.As(err, &te) || te.Msg != c.want {
					t.Fatalf("want *TransportError %q, got %T: %v", c.want, err, err)
				}
			}
		})
	}
	if len(s.seen) != 0 || asked.n != 0 {
		t.Fatalf("no request and no token, got %+v · %d", s.seen, asked.n)
	}
}

type countingToken struct{ n int }

func (c *countingToken) Token(context.Context) (string, error) { c.n++; return "tok", nil }

// A body JSON cannot carry faithfully is refused before any request, as every write — and the refusal quotes nothing.
func TestAdminSubresourceWritesRefuseAnUnencodableBody(t *testing.T) {
	text := subFakePassword + string([]byte{0xFF})
	role := gocloak.Role{Name: &text}
	for name, call := range map[string]func(context.Context, *AdminClient) error{
		"CreateRole": func(ctx context.Context, a *AdminClient) error { return a.Clients.CreateRole(ctx, "c1", role) },
		"UpdateRole": func(ctx context.Context, a *AdminClient) error { return a.Clients.UpdateRole(ctx, "c1", "n", role) },
		"AddClientRoles": func(ctx context.Context, a *AdminClient) error {
			return a.Users.AddClientRoles(ctx, "u1", "c1", []gocloak.Role{role})
		},
		"RemoveClientRoles": func(ctx context.Context, a *AdminClient) error {
			return a.Users.RemoveClientRoles(ctx, "u1", "c1", []gocloak.Role{role})
		},
		"ResetPassword": func(ctx context.Context, a *AdminClient) error { return a.Users.ResetPassword(ctx, "u1", text, false) },
	} {
		t.Run(name, func(t *testing.T) {
			a, s := newRelationsAdmin(t, http.MethodPost, "/never", http.StatusNoContent, "")
			err := call(context.Background(), a)
			var te *TransportError
			if !errors.As(err, &te) || te.Msg != unencodableBody {
				t.Fatalf("want *TransportError %q, got %T: %v", unencodableBody, err, err)
			}
			assertUnreachable(t, err, subFakePassword)
			if len(s.seen) != 0 {
				t.Fatalf("no request may leave, got %+v", s.seen)
			}
		})
	}
}

// assertUnreachable fails when secret is in any text reachable from err (its message, every verb, every cause).
func assertUnreachable(t *testing.T, err error, secret string) {
	t.Helper()
	for i, s := range reachableTexts(err) {
		if strings.Contains(s, secret) {
			t.Fatalf("reachable text %d carries the secret: %q", i, strings.ReplaceAll(s, secret, "***"))
		}
	}
}

// The password sent and the secret returned are in no text reachable from an error the SDK or a decoder words.
//
// ⚠️ Not covered, and no cell claims it: a server that echoes the password inside a JSON error body's error, errorMessage
// or error_description. An *AdminError carries that server text on every facade call — Users.Create with credentials
// included — and toSDKError withholds it only for the bearer or a line break (admin_body_withheld_test.go).
func TestAdminSubresourceErrorsDoNotCarryTheSecret(t *testing.T) {
	reset := func(ctx context.Context, a *AdminClient) error {
		return a.Users.ResetPassword(ctx, "u1", subFakePassword, false)
	}
	truncated := `{"type":"secret","value":"` + subFakeSecret + `"`
	for _, c := range []struct {
		name, secret string
		answer       func(http.ResponseWriter, *http.Request)
		status       int // of the *AdminError, 0 for a *TransportError
		call         func(context.Context, *AdminClient) error
	}{
		{"reset 400 policy", subFakePassword, answerWith(400, "application/json",
			`{"error":"invalidPasswordMinLengthMessage","error_description":"Invalid password: minimum length 8."}`), 400, reset},
		{"reset 500 text echoes the password", subFakePassword, answerWith(500, "text/plain", "failed on "+subFakePassword), 500, reset},
		{"get secret truncated JSON", subFakeSecret, answerWith(200, "application/json", truncated), 0,
			func(ctx context.Context, a *AdminClient) error { _, err := a.Clients.GetSecret(ctx, "c1"); return err }},
		{"regenerate secret truncated JSON", subFakeSecret, answerWith(200, "application/json", truncated), 0,
			func(ctx context.Context, a *AdminClient) error {
				_, err := a.Clients.RegenerateSecret(ctx, "c1")
				return err
			}},
		{"get secret in a member of another type", subFakeSecret, answerWith(200, "application/json",
			`{"type":"secret","createdDate":"`+subFakeSecret+`"}`), 0,
			func(ctx context.Context, a *AdminClient) error { _, err := a.Clients.GetSecret(ctx, "c1"); return err }},
	} {
		t.Run(c.name, func(t *testing.T) {
			p := newBodyWithheldIdP(t)
			a := p.admin(t)
			p.answer.Store(&c.answer)
			err := c.call(context.Background(), a)
			var ae *AdminError
			var te *TransportError
			if c.status != 0 && (!errors.As(err, &ae) || ae.StatusCode != c.status) || c.status == 0 && !errors.As(err, &te) {
				t.Fatalf("status %d: got %T", c.status, err)
			}
			assertUnreachable(t, err, c.secret)
		})
	}
}
