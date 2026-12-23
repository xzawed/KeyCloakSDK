package keycloak

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// AdminClient.ForRealm — the four realm-bound resources for another realm. Every request carries that realm in its path,
// encoded once, and the bearer granted in the configured realm; the stub compares the raw request target.

const (
	forRealmName    = "my realm/é"
	forRealmSegment = "my%20realm%2F%C3%A9"
)

// forRealmMethods is every public method of the four resources that puts no caller value into the path; the others are
// pathMethods (admin_path_segment_test.go). prefix is the whole target for the configured realm "r".
var forRealmMethods = []pathMethod{
	{"Users.Create", http.MethodPost, "/admin/realms/r/users", func(ctx context.Context, a *AdminClient, _ string) error {
		return createdNewID(a.Users.Create(ctx, gocloak.User{}))
	}},
	{"Users.Search", http.MethodGet, "/admin/realms/r/users?first=0&max=5", func(ctx context.Context, a *AdminClient, _ string) error {
		_, err := a.Users.Search(ctx, "", 0, 5)
		return err
	}},
	{"Users.FindByUsername", http.MethodGet, "/admin/realms/r/users?exact=true&first=0&max=2&username=alice", func(ctx context.Context, a *AdminClient, _ string) error {
		_, err := a.Users.FindByUsername(ctx, "alice")
		return err
	}},
	{"Clients.Create", http.MethodPost, "/admin/realms/r/clients", func(ctx context.Context, a *AdminClient, _ string) error {
		return createdNewID(a.Clients.Create(ctx, gocloak.Client{}))
	}},
	{"Clients.FindByClientID", http.MethodGet, "/admin/realms/r/clients?clientId=c", func(ctx context.Context, a *AdminClient, _ string) error {
		_, err := a.Clients.FindByClientID(ctx, "c")
		return err
	}},
	{"Roles.Create", http.MethodPost, "/admin/realms/r/roles", func(ctx context.Context, a *AdminClient, _ string) error {
		return a.Roles.Create(ctx, gocloak.Role{Name: gocloak.StringP("r1")})
	}},
	{"Roles.List", http.MethodGet, "/admin/realms/r/roles", func(ctx context.Context, a *AdminClient, _ string) error {
		_, err := a.Roles.List(ctx)
		return err
	}},
	{"Groups.Create", http.MethodPost, "/admin/realms/r/groups", func(ctx context.Context, a *AdminClient, _ string) error {
		return createdNewID(a.Groups.Create(ctx, gocloak.Group{}))
	}},
	{"Groups.List", http.MethodGet, "/admin/realms/r/groups?first=0&max=5", func(ctx context.Context, a *AdminClient, _ string) error {
		_, err := a.Groups.List(ctx, 0, 5)
		return err
	}},
}

func forRealmTable() []pathMethod {
	table := slices.Clone(forRealmMethods)
	for _, m := range pathMethods {
		if !strings.HasPrefix(m.name, "Realms.") {
			table = append(table, m)
		}
	}
	return table
}

// viewFacade puts the view's resources where pathMethod.call looks for them. It has nothing else — no token provider, no
// gocloak client — so a call can only work through the view.
func viewFacade(v *RealmAdmin) *AdminClient {
	return &AdminClient{Users: v.Users, Clients: v.Clients, Roles: v.Roles, Groups: v.Groups}
}

// forRealmIdP grants GRANTED in realm r and answers any realm's admin paths; it keeps each admin request with its bearer.
type forRealmIdP struct {
	srv    *httptest.Server
	mu     sync.Mutex
	grants []string // the raw target of every token request
	seen   []string // "verb raw-target bearer" of every other request
}

var (
	forRealmList = regexp.MustCompile(`/(users|clients|groups)\?|/roles$`)
	forRealmPath = regexp.MustCompile(`^/admin/realms/([^/]+)/`)
)

func newForRealmIdP(t *testing.T) *forRealmIdP {
	t.Helper()
	p := &forRealmIdP{}
	p.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		p.mu.Lock()
		defer p.mu.Unlock()
		if strings.HasSuffix(r.RequestURI, "/openid-connect/token") {
			p.grants = append(p.grants, r.RequestURI)
			_, _ = w.Write([]byte(`{"access_token":"GRANTED","token_type":"Bearer","expires_in":300}`))
			return
		}
		p.seen = append(p.seen, r.Method+" "+r.RequestURI+" "+r.Header.Get("Authorization"))
		realm := forRealmPath.FindStringSubmatch(r.RequestURI)
		switch {
		case realm == nil:
			w.WriteHeader(http.StatusNotFound)
		case r.Method == http.MethodGet && (forRealmList.MatchString(r.RequestURI) || pathProbeList.MatchString(r.RequestURI)):
			_, _ = w.Write([]byte(`[]`))
		case r.Method == http.MethodGet, strings.HasSuffix(r.RequestURI, "/client-secret"):
			_, _ = fmt.Fprintf(w, `{"id":%q}`, realm[1])
		case r.Method == http.MethodPost:
			w.Header().Set("Location", p.srv.URL+r.RequestURI+"/new-id")
			w.WriteHeader(http.StatusCreated)
		default:
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	t.Cleanup(p.srv.Close)
	return p
}

func (p *forRealmIdP) requests() (grants, seen []string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return slices.Clone(p.grants), slices.Clone(p.seen)
}

// admin is the default facade in realm r: its one grant is the eager authentication.
func (p *forRealmIdP) admin(t *testing.T) *AdminClient {
	t.Helper()
	c, err := New(Config{ServerURL: p.srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	a, err := c.Admin(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	return a
}

func mustForRealm(t *testing.T, a *AdminClient, realm string) *RealmAdmin {
	t.Helper()
	v, err := a.ForRealm(realm)
	if err != nil {
		t.Fatalf("ForRealm(%q): %v", realm, err)
	}
	return v
}

// The table names every public method of the four resources — a new one must get a row.
func TestAdminForRealmTableCoversEveryResourceMethod(t *testing.T) {
	rows := map[string]bool{}
	for _, m := range forRealmTable() {
		name, _, _ := strings.Cut(m.name, "/")
		rows[name] = true
	}
	view := reflect.TypeFor[RealmAdmin]()
	declared := 0
	for i := range view.NumField() {
		f := view.Field(i)
		if !f.IsExported() {
			continue
		}
		for j := range f.Type.NumMethod() {
			declared++
			if name := f.Name + "." + f.Type.Method(j).Name; !rows[name] {
				t.Errorf("%s has no row", name)
			}
		}
	}
	if declared == 0 || declared != len(rows) {
		t.Errorf("%d methods declared, %d in the table", declared, len(rows))
	}
}

// Every method, through one view of one client: exactly one request, to the other realm's path, with the configured
// realm's bearer — and one grant for the lot, in the configured realm.
func TestAdminForRealmSendsTheOtherRealmWithTheConfiguredRealmsToken(t *testing.T) {
	ctx := context.Background()
	p := newForRealmIdP(t)
	a := p.admin(t)
	v := viewFacade(mustForRealm(t, a, forRealmName))
	for _, m := range forRealmTable() {
		_, before := p.requests()
		err := m.call(ctx, v, "x y")
		_, after := p.requests()
		target := m.prefix // forRealmMethods: the whole target
		if !slices.ContainsFunc(forRealmMethods, func(f pathMethod) bool { return f.name == m.name }) {
			target = m.target("x%20y")
		}
		want := m.verb + " " + strings.Replace(target, "/admin/realms/r/", "/admin/realms/"+forRealmSegment+"/", 1) + " Bearer GRANTED"
		if sent := after[len(before):]; err != nil || !slices.Equal(sent, []string{want}) {
			t.Errorf("%s: want exactly %q and no error, the server saw %q (err %v)", m.name, want, sent, err)
		}
	}
	// The client itself still addresses the configured realm.
	if _, err := a.Users.Get(ctx, "u1"); err != nil {
		t.Fatal(err)
	}
	grants, seen := p.requests()
	if got, want := seen[len(seen)-1], "GET /admin/realms/r/users/u1 Bearer GRANTED"; got != want {
		t.Errorf("the client after the view sent %q, want %q", got, want)
	}
	if want := []string{"/realms/r/protocol/openid-connect/token"}; !slices.Equal(grants, want) {
		t.Errorf("grants = %q, want %q", grants, want)
	}
}

// A name Config.Realm refuses is refused the same way — class and text — and nothing is sent.
func TestAdminForRealmRefusesTheNamesTheConfigRefuses(t *testing.T) {
	p := newForRealmIdP(t)
	a := p.admin(t)
	for _, name := range []string{"", " ", "\t\n", ".", "..", "\xff"} {
		_, want := New(Config{ServerURL: p.srv.URL, Realm: name, ClientID: "c"})
		v, err := a.ForRealm(name)
		var ce *ConfigError
		if v != nil || want == nil || !errors.As(err, &ce) || err.Error() != want.Error() {
			t.Errorf("ForRealm(%q) = %v, %v — want the config's %v", name, v, err, want)
		}
	}
	for _, name := range []string{"...", "%2e%2e", "r"} {
		mustForRealm(t, a, name)
	}
	if grants, seen := p.requests(); len(grants) != 1 || len(seen) != 0 {
		t.Errorf("ForRealm sent requests: grants %q, admin %q", grants, seen)
	}
}

// Two views and the client at once: every answer comes from the realm it was asked of, on one grant.
func TestAdminForRealmConcurrentRealmsDoNotMix(t *testing.T) {
	p := newForRealmIdP(t)
	a := p.admin(t)
	users := map[string]*UsersResource{
		"r": a.Users, "one": mustForRealm(t, a, "one").Users, "two": mustForRealm(t, a, "two").Users,
	}
	var wg sync.WaitGroup
	for realm, u := range users {
		for range 20 {
			wg.Go(func() {
				got, err := u.Get(context.Background(), "u1")
				if err != nil || got.ID == nil || *got.ID != realm {
					t.Errorf("realm %s: got %+v, %v", realm, got, err)
				}
			})
		}
	}
	wg.Wait()
	if grants, seen := p.requests(); len(grants) != 1 || len(seen) != 60 {
		t.Errorf("%d grants and %d admin requests, want 1 and 60", len(grants), len(seen))
	}
}

// A 401 through a view drops the shared token: the client's own next call grants anew.
func TestAdminForRealm401InvalidatesTheSharedToken(t *testing.T) {
	ctx := context.Background()
	p := newAdmin401IdP(t)
	a := p.admin(t)
	v := mustForRealm(t, a, "other")
	p.refuse("tok1")
	_, err := v.Users.Get(ctx, "u1")
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusUnauthorized {
		t.Fatalf("want *AdminError HTTP 401, got %T: %v", err, err)
	}
	if _, err := a.Users.Get(ctx, "u1"); err != nil {
		t.Fatalf("the client's call after the view's 401: %v", err)
	}
	if n, got := p.grants.Load(), p.lastBearer(); n != 2 || got != "tok2" {
		t.Errorf("grants %d, bearer %q — want 2, tok2", n, got)
	}
}

// Every verb prints the realm and nothing else (facade_dump_test.go checks the reachable secrets).
func TestAdminForRealmPrintsTheRealmOnly(t *testing.T) {
	v := mustForRealm(t, newForRealmIdP(t).admin(t), forRealmName)
	const want = `RealmAdmin{Realm:"my realm/é"}`
	for _, verb := range []string{"%v", "%+v", "%#v", "%s"} {
		if got := fmt.Sprintf(verb, v); got != want {
			t.Errorf("%s = %q, want %q", verb, got, want)
		}
	}
	if got := fmt.Sprintf("%d", *v); got != "%!d(keycloak.RealmAdmin="+want+")" {
		t.Errorf("%%d = %q", got)
	}
}
