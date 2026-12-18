package keycloak

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
)

// findByUsernameServer answers GET /admin/realms/r/users with body (status 200) or with status alone, and keeps the
// raw query each request carried.
type findByUsernameServer struct {
	mu      sync.Mutex
	queries []string
	status  int
	body    string
}

func newFindByUsernameAdmin(t *testing.T, status int, body string) (*AdminClient, *findByUsernameServer) {
	t.Helper()
	s := &findByUsernameServer{status: status, body: body}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet || r.URL.Path != "/admin/realms/r/users" {
			http.NotFound(w, r)
			return
		}
		s.mu.Lock()
		s.queries = append(s.queries, r.URL.RawQuery)
		s.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(s.status)
		_, _ = w.Write([]byte(s.body))
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r"}, staticProvider{"tok"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = a.Close() })
	return a, s
}

// TestUsersFindByUsernameWireQuery — the exact lookup asks for exact=true, first=0, max=2 and the username, in Rust's
// find_user_by_username order (max 2, so a second match is seen rather than cut off), the username percent-encoded.
func TestUsersFindByUsernameWireQuery(t *testing.T) {
	a, s := newFindByUsernameAdmin(t, http.StatusOK, `[]`)
	if _, err := a.Users.FindByUsername(context.Background(), "al ice%+"); err != nil {
		t.Fatal(err)
	}
	if len(s.queries) != 1 {
		t.Fatalf("%d requests, want 1", len(s.queries))
	}
	if got, want := s.queries[0], "exact=true&first=0&max=2&username=al+ice%25%2B"; got != want {
		t.Fatalf("query = %q, want %q", got, want)
	}
}

// TestUsersFindByUsernameAbsent — no match is (nil, nil), not ErrNotFound.
func TestUsersFindByUsernameAbsent(t *testing.T) {
	a, _ := newFindByUsernameAdmin(t, http.StatusOK, `[]`)
	u, err := a.Users.FindByUsername(context.Background(), "alice")
	if u != nil || err != nil {
		t.Fatalf("got (%v, %v), want (nil, nil)", u, err)
	}
}

// TestUsersFindByUsernameOne — one match is that user.
func TestUsersFindByUsernameOne(t *testing.T) {
	a, _ := newFindByUsernameAdmin(t, http.StatusOK, `[{"id":"u1","username":"alice"}]`)
	u, err := a.Users.FindByUsername(context.Background(), "alice")
	if err != nil {
		t.Fatal(err)
	}
	if u == nil || u.ID == nil || *u.ID != "u1" || u.Username == nil || *u.Username != "alice" {
		t.Fatalf("got %+v, want user u1 alice", u)
	}
}

// TestUsersFindByUsernameTwoIsConflict — two matches break the realm's username uniqueness: *AdminError HTTP 409
// (ErrConflict), never the first of them.
func TestUsersFindByUsernameTwoIsConflict(t *testing.T) {
	a, _ := newFindByUsernameAdmin(t, http.StatusOK, `[{"id":"u1","username":"alice"},{"id":"u2","username":"alice"}]`)
	u, err := a.Users.FindByUsername(context.Background(), "alice")
	if u != nil {
		t.Errorf("handed out %+v, want nil", u)
	}
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusConflict || !errors.Is(err, ErrConflict) {
		t.Fatalf("want *AdminError HTTP 409 matching ErrConflict, got %T: %v", err, err)
	}
}

// TestUsersFindByUsernameErrorsAsSearch — an error answer is translated as Search's is (403 → ErrForbidden), and a 2xx
// body that is not a JSON array is Search's not-json *TransportError.
func TestUsersFindByUsernameErrorsAsSearch(t *testing.T) {
	a, _ := newFindByUsernameAdmin(t, http.StatusForbidden, `{"error":"HTTP 403 Forbidden"}`)
	_, findErr := a.Users.FindByUsername(context.Background(), "alice")
	_, searchErr := a.Users.Search(context.Background(), "alice", 0, 2)
	if !errors.Is(findErr, ErrForbidden) || findErr.Error() != searchErr.Error() {
		t.Fatalf("FindByUsername %v, Search %v — want the same ErrForbidden", findErr, searchErr)
	}

	a, _ = newFindByUsernameAdmin(t, http.StatusOK, `{"id":"u1"}`)
	_, findErr = a.Users.FindByUsername(context.Background(), "alice")
	_, searchErr = a.Users.Search(context.Background(), "alice", 0, 2)
	var te *TransportError
	if !errors.As(findErr, &te) || searchErr == nil || findErr.Error() != searchErr.Error() {
		t.Fatalf("FindByUsername %v, Search %v — want the same *TransportError", findErr, searchErr)
	}
}
