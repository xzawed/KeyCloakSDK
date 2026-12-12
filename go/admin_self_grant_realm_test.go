package keycloak

import (
	"context"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// 묶음 z2 — admin 레인이 스스로 받는 토큰의 URL 과, 설정한 realm 을 이름 짓는 admin REST 경로가 auth 레인과 같은 realm 조각
// (issuerSegment — UTF-8 바이트, A-Z a-z 0-9 - . _ ~ ' 만 그대로, 나머지는 대문자 %XX)을 한 번만 쓴다. Keycloak 26.6 실측
// (realm `%2e%2e`): 기본 admin 의 그랜트가 `POST /realms/%2e%2e/protocol/openid-connect/token` → 400, 주입 생성자의 admin 요청이
// `GET /admin/realms/%2e%2e/users?…` → 400 missingNormalization 이었다. `my realm` 은 `my%20realm` 이어야 한다(`my%2520realm` 이면
// 이중 인코딩 — 실패). 서버가 받은 **날 요청 대상**(r.RequestURI)을 비교한다.
var adminSelfGrantRealmCells = []struct{ realm, segment string }{
	{"%2e%2e", "%252e%252e"},
	{"my realm", "my%20realm"},
	{"s'", "s'"},
}

// adminSelfGrantRealmStub 은 경로마다 다르게 답한다(하위 메서드 하나가 요청을 여러 번 낼 수 있다 — #1405): 그 realm 조각의 토큰
// 경로에는 토큰, `/admin/realms/<조각>/` 아래 GET 은 컬렉션이면 `[]` · 항목이면 `{}`, POST 는 201 + 만든 항목의 Location,
// PUT · DELETE 는 204, 그 밖의 대상은 전부 404 — 다른 realm 경로로 간 요청은 성공으로 숨지 못한다.
type adminSelfGrantRealmStub struct {
	srv  *httptest.Server
	mu   sync.Mutex
	seen []string
}

func newAdminSelfGrantRealmStub(t *testing.T, segment string) *adminSelfGrantRealmStub {
	t.Helper()
	s := &adminSelfGrantRealmStub{}
	token := "/realms/" + segment + "/protocol/openid-connect/token"
	admin := "/admin/realms/" + segment + "/"
	s.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		s.seen = append(s.seen, r.Method+" "+r.RequestURI)
		s.mu.Unlock()
		path, _, _ := strings.Cut(r.RequestURI, "?")
		switch {
		case r.Method == http.MethodPost && path == token:
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"access_token":"AT","token_type":"Bearer","expires_in":300}`))
		case !strings.HasPrefix(path, admin):
			w.WriteHeader(http.StatusNotFound)
		case r.Method == http.MethodGet:
			w.Header().Set("Content-Type", "application/json")
			if strings.Contains(strings.TrimPrefix(path, admin), "/") {
				_, _ = w.Write([]byte(`{}`))
			} else {
				_, _ = w.Write([]byte(`[]`))
			}
		case r.Method == http.MethodPost:
			w.Header().Set("Location", s.srv.URL+path+"/new-id")
			w.WriteHeader(http.StatusCreated)
		default:
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	t.Cleanup(s.srv.Close)
	return s
}

func (s *adminSelfGrantRealmStub) requests() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return slices.Clone(s.seen)
}

// adminSelfGrantRealmLists 는 네 자원에서 설정한 realm 을 쓰는 읽기 하나씩이다 — 실 Keycloak 실측과 같은 호출.
func adminSelfGrantRealmLists(ctx context.Context, a *AdminClient) error {
	if _, err := a.Users.Search(ctx, "", 0, 5); err != nil {
		return err
	}
	if _, err := a.Clients.FindByClientID(ctx, "c"); err != nil {
		return err
	}
	if _, err := a.Roles.List(ctx); err != nil {
		return err
	}
	_, err := a.Groups.List(ctx, 0, 5)
	return err
}

func adminSelfGrantRealmWantLists(segment string) []string {
	p := "GET /admin/realms/" + segment
	return []string{p + "/users?first=0&max=5", p + "/clients?clientId=c", p + "/roles", p + "/groups?first=0&max=5"}
}

// 기본 admin(Client.Admin) — 그랜트는 gocloak.LoginClient 다. 그 토큰 요청이 auth 레인의 토큰 URL 로, 이어서 네 자원의 읽기가
// 같은 realm 조각의 admin 경로로 간다.
func TestAdminSelfGrantRealmDefaultAdminSendsTheIssuerSegment(t *testing.T) {
	for _, c := range adminSelfGrantRealmCells {
		t.Run(c.segment, func(t *testing.T) {
			s := newAdminSelfGrantRealmStub(t, c.segment)
			kc, err := New(Config{ServerURL: s.srv.URL, Realm: c.realm, ClientID: "c", ClientSecret: "s"})
			if err != nil {
				t.Fatalf("New: %v", err)
			}
			t.Cleanup(func() { _ = kc.Close() })
			ctx := context.Background()
			a, err := kc.Admin(ctx)
			if err != nil {
				t.Fatalf("Admin: %v — the server saw %q", err, s.requests())
			}
			if err := adminSelfGrantRealmLists(ctx, a); err != nil {
				t.Fatalf("admin read: %v — the server saw %q", err, s.requests())
			}
			want := append([]string{"POST /realms/" + c.segment + "/protocol/openid-connect/token"}, adminSelfGrantRealmWantLists(c.segment)...)
			if seen := s.requests(); !slices.Equal(seen, want) {
				t.Fatalf("want exactly\n  %q\nthe server saw\n  %q", want, seen)
			}
		})
	}
}

// adminSelfGrantRealmWrites 는 네 자원에서 설정한 realm 을 경로에 넣는 그 밖의 호출 전부다 — 만들기 · 가져오기 · 고치기 · 지우기.
var adminSelfGrantRealmWrites = []struct {
	name, want string // want 는 「verb 경로」에서 `/admin/realms/<조각>` 뒤의 부분
	call       func(context.Context, *AdminClient) error
}{
	{"Users.Create", "POST /users", func(ctx context.Context, a *AdminClient) error {
		return createdNewID(a.Users.Create(ctx, gocloak.User{}))
	}},
	{"Users.Get", "GET /users/u1", func(ctx context.Context, a *AdminClient) error { _, err := a.Users.Get(ctx, "u1"); return err }},
	{"Users.Update", "PUT /users/u1", func(ctx context.Context, a *AdminClient) error { return a.Users.Update(ctx, "u1", gocloak.User{}) }},
	{"Users.Delete", "DELETE /users/u1", func(ctx context.Context, a *AdminClient) error { return a.Users.Delete(ctx, "u1") }},
	{"Clients.Create", "POST /clients", func(ctx context.Context, a *AdminClient) error {
		return createdNewID(a.Clients.Create(ctx, gocloak.Client{}))
	}},
	{"Clients.Get", "GET /clients/c1", func(ctx context.Context, a *AdminClient) error { _, err := a.Clients.Get(ctx, "c1"); return err }},
	{"Clients.Update", "PUT /clients/c1", func(ctx context.Context, a *AdminClient) error { return a.Clients.Update(ctx, "c1", gocloak.Client{}) }},
	{"Clients.Delete", "DELETE /clients/c1", func(ctx context.Context, a *AdminClient) error { return a.Clients.Delete(ctx, "c1") }},
	{"Roles.Create", "POST /roles", func(ctx context.Context, a *AdminClient) error {
		return a.Roles.Create(ctx, gocloak.Role{Name: gocloak.StringP("r1")})
	}},
	{"Roles.Get", "GET /roles/r1", func(ctx context.Context, a *AdminClient) error { _, err := a.Roles.Get(ctx, "r1"); return err }},
	{"Roles.Update", "PUT /roles/r1", func(ctx context.Context, a *AdminClient) error { return a.Roles.Update(ctx, "r1", gocloak.Role{}) }},
	{"Roles.Delete", "DELETE /roles/r1", func(ctx context.Context, a *AdminClient) error { return a.Roles.Delete(ctx, "r1") }},
	{"Groups.Create", "POST /groups", func(ctx context.Context, a *AdminClient) error {
		return createdNewID(a.Groups.Create(ctx, gocloak.Group{}))
	}},
	{"Groups.Get", "GET /groups/g1", func(ctx context.Context, a *AdminClient) error { _, err := a.Groups.Get(ctx, "g1"); return err }},
	{"Groups.Update", "PUT /groups/g1", func(ctx context.Context, a *AdminClient) error { return a.Groups.Update(ctx, "g1", gocloak.Group{}) }},
	{"Groups.Delete", "DELETE /groups/g1", func(ctx context.Context, a *AdminClient) error { return a.Groups.Delete(ctx, "g1") }},
}

// createdNewID 는 만들기의 id 가 stub 의 Location 이 이름 지은 "new-id" 인지 본다 — Location 은 보낸 컬렉션 경로(인코딩된 realm
// 조각 포함) 아래이므로, 그 비교가 조각을 풀어 버리면 id 를 잃는다.
func createdNewID(id string, err error) error {
	if err == nil && id != "new-id" {
		return &AdminError{Msg: "created id " + id + ", want new-id"}
	}
	return err
}

// NewAdminClient + 주입한 TokenProvider — 그랜트는 공급자의 몫이라 토큰 요청이 없다. 네 자원의 읽기와 나머지 호출 전부가 설정한
// realm 을 같은 조각으로 경로에 넣는다.
func TestAdminSelfGrantRealmInjectedProviderSendsTheIssuerSegment(t *testing.T) {
	for _, c := range adminSelfGrantRealmCells {
		t.Run(c.segment, func(t *testing.T) {
			s := newAdminSelfGrantRealmStub(t, c.segment)
			ctx := context.Background()
			a, err := NewAdminClient(ctx, Config{ServerURL: s.srv.URL, Realm: c.realm, ClientID: "c"}, staticToken("t"))
			if err != nil {
				t.Fatalf("NewAdminClient: %v", err)
			}
			t.Cleanup(func() { _ = a.Close() })
			if err := adminSelfGrantRealmLists(ctx, a); err != nil {
				t.Fatalf("admin read: %v — the server saw %q", err, s.requests())
			}
			if want, seen := adminSelfGrantRealmWantLists(c.segment), s.requests(); !slices.Equal(seen, want) {
				t.Fatalf("want exactly\n  %q\nthe server saw\n  %q", want, seen)
			}
			for _, w := range adminSelfGrantRealmWrites {
				before := len(s.requests())
				if err := w.call(ctx, a); err != nil {
					t.Errorf("%s: %v — the server saw %q", w.name, err, s.requests()[before:])
					continue
				}
				verb, rest, _ := strings.Cut(w.want, " ")
				want := verb + " /admin/realms/" + c.segment + rest
				if seen := s.requests()[before:]; len(seen) != 1 || seen[0] != want {
					t.Errorf("%s: want exactly %q, the server saw %q", w.name, want, seen)
				}
			}
		})
	}
}

// 설정한 realm 의 조각은 경로에만 쓴다 — AdminClient 의 표시(String)는 설정한 이름 그대로다.
func TestAdminSelfGrantRealmStringShowsTheConfiguredRealm(t *testing.T) {
	s := newAdminSelfGrantRealmStub(t, "my%20realm")
	a, err := NewAdminClient(context.Background(), Config{ServerURL: s.srv.URL, Realm: "my realm", ClientID: "c"}, staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })
	if got, want := a.String(), `AdminClient{Realm:"my realm"}`; got != want {
		t.Fatalf("String() = %q, want %q", got, want)
	}
}
