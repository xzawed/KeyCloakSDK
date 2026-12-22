package keycloak

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// relations — the user ↔ realm role mapping and user ↔ group membership calls (Users.RealmRoles · AddRealmRoles ·
// RemoveRealmRoles · Groups · JoinGroup · LeaveGroup, Groups.Members). Each sends one request: the verb, the raw request
// target (ids encoded as one segment each — admin_path_segment_test.go covers the hostile values), the query and the body
// asserted exactly. The server answers only the one route the cell expects; anything else is 404, so a wrong path cannot
// pass on a lenient 2xx.

type relationsReq struct{ method, target, body string }

type relationsServer struct {
	mu   sync.Mutex
	seen []relationsReq
}

// newRelationsAdmin answers method+target with status and body; every other request is 404.
func newRelationsAdmin(t *testing.T, method, target string, status int, body string) (*AdminClient, *relationsServer) {
	t.Helper()
	s := &relationsServer{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		s.mu.Lock()
		s.seen = append(s.seen, relationsReq{r.Method, r.RequestURI, string(b)})
		s.mu.Unlock()
		if r.Method != method || r.RequestURI != target {
			http.NotFound(w, r)
			return
		}
		if body != "" {
			w.Header().Set("Content-Type", "application/json")
		}
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r"}, staticProvider{"tok"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = a.Close() })
	return a, s
}

func (s *relationsServer) only(t *testing.T) relationsReq {
	t.Helper()
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.seen) != 1 {
		t.Fatalf("%d requests, want exactly 1: %+v", len(s.seen), s.seen)
	}
	return s.seen[0]
}

const (
	relUserPath   = "/admin/realms/r/users/u%201"
	relRolesPath  = relUserPath + "/role-mappings/realm"
	relGroupsPath = relUserPath + "/groups"
)

var relRoles = []gocloak.Role{
	{ID: gocloak.StringP("rid-1"), Name: gocloak.StringP("reader")},
	{ID: gocloak.StringP("rid-2"), Name: gocloak.StringP("writer")},
}

// The body is the roles as a JSON array of representations, as given (id and name both carried).
func assertRolesBody(t *testing.T, body string) {
	t.Helper()
	var got []map[string]any
	if err := json.Unmarshal([]byte(body), &got); err != nil {
		t.Fatalf("body is not a JSON array (%v): %q", err, body)
	}
	if len(got) != 2 || got[0]["id"] != "rid-1" || got[0]["name"] != "reader" || got[1]["id"] != "rid-2" || got[1]["name"] != "writer" {
		t.Fatalf("body = %q, want the two roles with id and name", body)
	}
}

func TestUsersRealmRolesGetsTheDirectRealmMappings(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodGet, relRolesPath, http.StatusOK, `[{"id":"rid-1","name":"reader"}]`)
	roles, err := a.Users.RealmRoles(context.Background(), "u 1")
	if err != nil {
		t.Fatal(err)
	}
	if len(roles) != 1 || roles[0].ID == nil || *roles[0].ID != "rid-1" || roles[0].Name == nil || *roles[0].Name != "reader" {
		t.Fatalf("roles = %+v, want [rid-1 reader]", roles)
	}
	if r := s.only(t); r.body != "" {
		t.Fatalf("a GET carries no body, got %q", r.body)
	}
}

func TestUsersAddRealmRolesPostsTheRepresentations(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodPost, relRolesPath, http.StatusNoContent, "")
	if err := a.Users.AddRealmRoles(context.Background(), "u 1", relRoles); err != nil {
		t.Fatal(err)
	}
	assertRolesBody(t, s.only(t).body)
}

func TestUsersRemoveRealmRolesDeletesWithTheRepresentationsAsBody(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodDelete, relRolesPath, http.StatusNoContent, "")
	if err := a.Users.RemoveRealmRoles(context.Background(), "u 1", relRoles); err != nil {
		t.Fatal(err)
	}
	assertRolesBody(t, s.only(t).body)
}

func TestUsersGroupsSendsFirstAndMax(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodGet, relGroupsPath+"?first=5&max=7", http.StatusOK, `[{"id":"g1","name":"staff"}]`)
	groups, err := a.Users.Groups(context.Background(), "u 1", 5, 7)
	if err != nil {
		t.Fatal(err)
	}
	if len(groups) != 1 || groups[0].ID == nil || *groups[0].ID != "g1" {
		t.Fatalf("groups = %+v, want [g1]", groups)
	}
	s.only(t)
}

// first=0 is sent, not dropped — the caller's bounds reach the server as given.
func TestUsersGroupsSendsAZeroFirst(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodGet, relGroupsPath+"?first=0&max=100", http.StatusOK, `[]`)
	if _, err := a.Users.Groups(context.Background(), "u 1", 0, 100); err != nil {
		t.Fatal(err)
	}
	s.only(t)
}

func TestUsersJoinGroupPutsTheMembership(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodPut, relGroupsPath+"/g%3F1", http.StatusNoContent, "")
	if err := a.Users.JoinGroup(context.Background(), "u 1", "g?1"); err != nil {
		t.Fatal(err)
	}
	if r := s.only(t); r.body != "" {
		t.Fatalf("join carries no body, got %q", r.body)
	}
}

func TestUsersLeaveGroupDeletesTheMembership(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodDelete, relGroupsPath+"/g%3F1", http.StatusNoContent, "")
	if err := a.Users.LeaveGroup(context.Background(), "u 1", "g?1"); err != nil {
		t.Fatal(err)
	}
	if r := s.only(t); r.body != "" {
		t.Fatalf("leave carries no body, got %q", r.body)
	}
}

func TestGroupsMembersSendsFirstAndMax(t *testing.T) {
	a, s := newRelationsAdmin(t, http.MethodGet, "/admin/realms/r/groups/g%2F1/members?first=2&max=3", http.StatusOK,
		`[{"id":"u1","username":"alice"}]`)
	users, err := a.Groups.Members(context.Background(), "g/1", 2, 3)
	if err != nil {
		t.Fatal(err)
	}
	if len(users) != 1 || users[0].Username == nil || *users[0].Username != "alice" {
		t.Fatalf("members = %+v, want [alice]", users)
	}
	s.only(t)
}

// relationCalls are the seven, each against a server that answers its route with status — a 404 from Keycloak (an
// unknown user, group or role) is ErrNotFound, a 409 ErrConflict, a 403 ErrForbidden, the same as every facade call.
var relationCalls = []struct {
	name, method, target string
	call                 func(context.Context, *AdminClient) error
}{
	{"Users.RealmRoles", http.MethodGet, relRolesPath, func(ctx context.Context, a *AdminClient) error {
		_, err := a.Users.RealmRoles(ctx, "u 1")
		return err
	}},
	{"Users.AddRealmRoles", http.MethodPost, relRolesPath, func(ctx context.Context, a *AdminClient) error {
		return a.Users.AddRealmRoles(ctx, "u 1", relRoles)
	}},
	{"Users.RemoveRealmRoles", http.MethodDelete, relRolesPath, func(ctx context.Context, a *AdminClient) error {
		return a.Users.RemoveRealmRoles(ctx, "u 1", relRoles)
	}},
	{"Users.Groups", http.MethodGet, relGroupsPath + "?first=0&max=10", func(ctx context.Context, a *AdminClient) error {
		_, err := a.Users.Groups(ctx, "u 1", 0, 10)
		return err
	}},
	{"Users.JoinGroup", http.MethodPut, relGroupsPath + "/g1", func(ctx context.Context, a *AdminClient) error {
		return a.Users.JoinGroup(ctx, "u 1", "g1")
	}},
	{"Users.LeaveGroup", http.MethodDelete, relGroupsPath + "/g1", func(ctx context.Context, a *AdminClient) error {
		return a.Users.LeaveGroup(ctx, "u 1", "g1")
	}},
	{"Groups.Members", http.MethodGet, "/admin/realms/r/groups/g1/members?first=0&max=10", func(ctx context.Context, a *AdminClient) error {
		_, err := a.Groups.Members(ctx, "g1", 0, 10)
		return err
	}},
}

func TestAdminRelationsTranslateErrorStatuses(t *testing.T) {
	for _, c := range relationCalls {
		for status, want := range map[int]error{
			http.StatusNotFound:  ErrNotFound,
			http.StatusConflict:  ErrConflict,
			http.StatusForbidden: ErrForbidden,
		} {
			t.Run(c.name+"/"+http.StatusText(status), func(t *testing.T) {
				a, s := newRelationsAdmin(t, c.method, c.target, status, `{"error":"x"}`)
				err := c.call(context.Background(), a)
				var ae *AdminError
				if !errors.Is(err, want) || !errors.As(err, &ae) || ae.StatusCode != status {
					t.Fatalf("want *AdminError %d (%v), got %T: %v", status, want, err, err)
				}
				s.only(t)
			})
		}
	}
}

// Every route answers 2xx here, so a call that reaches its route succeeds — the control for the error cells above (an
// error there must come from the status, not from a wrong route answering 404).
func TestAdminRelationsSucceedOnTheirRoute(t *testing.T) {
	for _, c := range relationCalls {
		t.Run(c.name, func(t *testing.T) {
			status, body := http.StatusNoContent, ""
			if c.method == http.MethodGet {
				status, body = http.StatusOK, `[]`
			}
			a, s := newRelationsAdmin(t, c.method, c.target, status, body)
			if err := c.call(context.Background(), a); err != nil {
				t.Fatalf("want success on %s %s, got %v", c.method, c.target, err)
			}
			s.only(t)
		})
	}
}

// A role list JSON cannot carry faithfully is refused before any request (the token request included), as every write.
func TestUsersRealmRoleWritesRefuseAnUnencodableBody(t *testing.T) {
	bad := []gocloak.Role{{Name: gocloak.StringP(string([]byte{'a', 0xFF}))}}
	for name, call := range map[string]func(context.Context, *AdminClient) error{
		"AddRealmRoles":    func(ctx context.Context, a *AdminClient) error { return a.Users.AddRealmRoles(ctx, "u1", bad) },
		"RemoveRealmRoles": func(ctx context.Context, a *AdminClient) error { return a.Users.RemoveRealmRoles(ctx, "u1", bad) },
	} {
		t.Run(name, func(t *testing.T) {
			a, s := newRelationsAdmin(t, http.MethodPost, "/never", http.StatusNoContent, "")
			err := call(context.Background(), a)
			var te *TransportError
			if !errors.As(err, &te) || te.Msg != unencodableBody {
				t.Fatalf("want *TransportError %q, got %T: %v", unencodableBody, err, err)
			}
			s.mu.Lock()
			defer s.mu.Unlock()
			if len(s.seen) != 0 {
				t.Fatalf("no request may leave, got %+v", s.seen)
			}
		})
	}
}
