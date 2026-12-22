package keycloak

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// admin 파사드가 호출자 값(id · 역할 이름 · realm 이름)을 경로에 넣는 메서드 — get · update · delete × users ·
// clients · groups · roles · realms 열다섯, 관계 일곱(역할 매핑 셋 · 그룹 멤버십 넷), 하위 자원 열다섯(클라이언트 역할 · 시크릿 ·
// 사용자의 클라이언트 역할 · 비밀번호 · 자격증명 · 세션). 값 둘을 받는 메서드는 자리마다 한 행이다. 봉인 규칙(묶음 w):
//
//	(a) "." · ".." 는 어떤 admin 요청도 내기 전에 *TransportError 로 거부한다 — 문구는 아홉 언어 공통이고 값을 인용하는
//	    원인이 없다. 그 값을 보내면 HTTP 클라이언트가 점 조각을 풀어 realm 경로로 접고, Keycloak 26.6 은
//	    `DELETE /admin/realms/<realm>/` 에 204 로 답하고 realm 을 지운다(go 는 `..` 를 그대로 보냈다 — Keycloak 400).
//	(b) 그 밖의 값은 정확히 한 조각이다 — UTF-8 바이트 중 RFC 3986 unreserved(A-Z a-z 0-9 - . _ ~) 밖은 전부 대문자 %XX.
//
// 서버가 받은 **날 요청 대상**(r.RequestURI)을 비교한다 — 풀거나 정규화한 경로를 비교하면 바로 이 결함이 숨는다.
const wantDotSegment = `admin request failed: a path segment cannot be "." or ".."`

// pathSegmentCells 는 값 → 보내야 할 조각이다. "..." 는 합법 조각이라 그대로 나간다.
var pathSegmentCells = []struct{ value, segment string }{
	{"a/b?c#d e%f", "a%2Fb%3Fc%23d%20e%25f"},
	{"é", "%C3%A9"},
	{`x\..\..`, "x%5C..%5C.."},
	{".%2E", ".%252E"},
	{"%2E%2E", "%252E%252E"},
	{";", "%3B"},
	{"...", "..."},
}

// pathMethod 는 경로에 호출자 값을 넣는 메서드 하나다 — verb 와 그 값이 들어갈 자리 앞까지의 경로. prefix 에 `{}` 가
// 있으면 값은 그 자리에 들어가고 뒤(나머지 경로 · 쿼리)는 그대로다 — 관계 메서드(역할 매핑 · 그룹 멤버십)는 값 뒤에도 경로가 있고,
// id 둘을 받는 것(JoinGroup · LeaveGroup)은 자리마다 한 행이다.
type pathMethod struct {
	name   string
	verb   string
	prefix string
	call   func(context.Context, *AdminClient, string) error
}

// target 은 값 조각 seg 를 실은 날 요청 대상이다.
func (m pathMethod) target(seg string) string {
	if before, after, ok := strings.Cut(m.prefix, "{}"); ok {
		return before + seg + after
	}
	return m.prefix + seg
}

var pathMethods = []pathMethod{
	{"Users.Get", http.MethodGet, "/admin/realms/r/users/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.Get(ctx, v)
		return err
	}},
	{"Users.Update", http.MethodPut, "/admin/realms/r/users/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.Update(ctx, v, gocloak.User{})
	}},
	{"Users.Delete", http.MethodDelete, "/admin/realms/r/users/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.Delete(ctx, v)
	}},
	{"Clients.Get", http.MethodGet, "/admin/realms/r/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.Get(ctx, v)
		return err
	}},
	{"Clients.Update", http.MethodPut, "/admin/realms/r/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.Update(ctx, v, gocloak.Client{})
	}},
	{"Clients.Delete", http.MethodDelete, "/admin/realms/r/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.Delete(ctx, v)
	}},
	{"Groups.Get", http.MethodGet, "/admin/realms/r/groups/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Groups.Get(ctx, v)
		return err
	}},
	{"Groups.Update", http.MethodPut, "/admin/realms/r/groups/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Groups.Update(ctx, v, gocloak.Group{})
	}},
	{"Groups.Delete", http.MethodDelete, "/admin/realms/r/groups/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Groups.Delete(ctx, v)
	}},
	{"Roles.Get", http.MethodGet, "/admin/realms/r/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Roles.Get(ctx, v)
		return err
	}},
	{"Roles.Update", http.MethodPut, "/admin/realms/r/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Roles.Update(ctx, v, gocloak.Role{})
	}},
	{"Roles.Delete", http.MethodDelete, "/admin/realms/r/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Roles.Delete(ctx, v)
	}},
	{"Realms.Get", http.MethodGet, "/admin/realms/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Realms.Get(ctx, v)
		return err
	}},
	{"Realms.Update", http.MethodPut, "/admin/realms/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Realms.Update(ctx, v, gocloak.RealmRepresentation{})
	}},
	{"Realms.Delete", http.MethodDelete, "/admin/realms/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Realms.Delete(ctx, v)
	}},
	{"Users.RealmRoles", http.MethodGet, "/admin/realms/r/users/{}/role-mappings/realm", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.RealmRoles(ctx, v)
		return err
	}},
	{"Users.AddRealmRoles", http.MethodPost, "/admin/realms/r/users/{}/role-mappings/realm", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.AddRealmRoles(ctx, v, []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.RemoveRealmRoles", http.MethodDelete, "/admin/realms/r/users/{}/role-mappings/realm", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.RemoveRealmRoles(ctx, v, []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.Groups", http.MethodGet, "/admin/realms/r/users/{}/groups?first=0&max=1", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.Groups(ctx, v, 0, 1)
		return err
	}},
	{"Users.JoinGroup/user", http.MethodPut, "/admin/realms/r/users/{}/groups/g1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.JoinGroup(ctx, v, "g1")
	}},
	{"Users.JoinGroup/group", http.MethodPut, "/admin/realms/r/users/u1/groups/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.JoinGroup(ctx, "u1", v)
	}},
	{"Users.LeaveGroup/user", http.MethodDelete, "/admin/realms/r/users/{}/groups/g1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.LeaveGroup(ctx, v, "g1")
	}},
	{"Users.LeaveGroup/group", http.MethodDelete, "/admin/realms/r/users/u1/groups/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.LeaveGroup(ctx, "u1", v)
	}},
	{"Groups.Members", http.MethodGet, "/admin/realms/r/groups/{}/members?first=0&max=1", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Groups.Members(ctx, v, 0, 1)
		return err
	}},
	{"Clients.Roles", http.MethodGet, "/admin/realms/r/clients/{}/roles", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.Roles(ctx, v)
		return err
	}},
	{"Clients.GetRole/client", http.MethodGet, "/admin/realms/r/clients/{}/roles/n1", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.GetRole(ctx, v, "n1")
		return err
	}},
	{"Clients.GetRole/name", http.MethodGet, "/admin/realms/r/clients/c1/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.GetRole(ctx, "c1", v)
		return err
	}},
	{"Clients.CreateRole", http.MethodPost, "/admin/realms/r/clients/{}/roles", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.CreateRole(ctx, v, gocloak.Role{Name: gocloak.StringP("x")})
	}},
	{"Clients.UpdateRole/client", http.MethodPut, "/admin/realms/r/clients/{}/roles/n1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.UpdateRole(ctx, v, "n1", gocloak.Role{Name: gocloak.StringP("x")})
	}},
	{"Clients.UpdateRole/name", http.MethodPut, "/admin/realms/r/clients/c1/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.UpdateRole(ctx, "c1", v, gocloak.Role{Name: gocloak.StringP("x")})
	}},
	{"Clients.DeleteRole/client", http.MethodDelete, "/admin/realms/r/clients/{}/roles/n1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.DeleteRole(ctx, v, "n1")
	}},
	{"Clients.DeleteRole/name", http.MethodDelete, "/admin/realms/r/clients/c1/roles/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Clients.DeleteRole(ctx, "c1", v)
	}},
	{"Clients.GetSecret", http.MethodGet, "/admin/realms/r/clients/{}/client-secret", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.GetSecret(ctx, v)
		return err
	}},
	{"Clients.RegenerateSecret", http.MethodPost, "/admin/realms/r/clients/{}/client-secret", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Clients.RegenerateSecret(ctx, v)
		return err
	}},
	{"Users.ClientRoles/user", http.MethodGet, "/admin/realms/r/users/{}/role-mappings/clients/c1", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.ClientRoles(ctx, v, "c1")
		return err
	}},
	{"Users.ClientRoles/client", http.MethodGet, "/admin/realms/r/users/u1/role-mappings/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.ClientRoles(ctx, "u1", v)
		return err
	}},
	{"Users.AddClientRoles/user", http.MethodPost, "/admin/realms/r/users/{}/role-mappings/clients/c1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.AddClientRoles(ctx, v, "c1", []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.AddClientRoles/client", http.MethodPost, "/admin/realms/r/users/u1/role-mappings/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.AddClientRoles(ctx, "u1", v, []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.RemoveClientRoles/user", http.MethodDelete, "/admin/realms/r/users/{}/role-mappings/clients/c1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.RemoveClientRoles(ctx, v, "c1", []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.RemoveClientRoles/client", http.MethodDelete, "/admin/realms/r/users/u1/role-mappings/clients/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.RemoveClientRoles(ctx, "u1", v, []gocloak.Role{{Name: gocloak.StringP("x")}})
	}},
	{"Users.ResetPassword", http.MethodPut, "/admin/realms/r/users/{}/reset-password", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.ResetPassword(ctx, v, "example-fake-password-1", false)
	}},
	{"Users.Credentials", http.MethodGet, "/admin/realms/r/users/{}/credentials", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.Credentials(ctx, v)
		return err
	}},
	{"Users.DeleteCredential/user", http.MethodDelete, "/admin/realms/r/users/{}/credentials/k1", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.DeleteCredential(ctx, v, "k1")
	}},
	{"Users.DeleteCredential/credential", http.MethodDelete, "/admin/realms/r/users/u1/credentials/", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.DeleteCredential(ctx, "u1", v)
	}},
	{"Users.Sessions", http.MethodGet, "/admin/realms/r/users/{}/sessions", func(ctx context.Context, a *AdminClient, v string) error {
		_, err := a.Users.Sessions(ctx, v)
		return err
	}},
	{"Users.Logout", http.MethodPost, "/admin/realms/r/users/{}/logout", func(ctx context.Context, a *AdminClient, v string) error {
		return a.Users.Logout(ctx, v)
	}},
}

// pathProbeList 는 목록을 읽는 GET 의 날 대상이다.
var pathProbeList = regexp.MustCompile(`/(role-mappings/(realm|clients/[^/]*)|groups\?.*|members\?.*|clients/[^/]+/roles|credentials|sessions)$`)

// pathProbe 는 서버가 받은 요청마다 「verb 날-대상」을 남기는 가짜 서버 위의 admin 클라이언트다(주입 생성자 — 토큰
// 요청이 없으니 남은 요청은 전부 admin 요청이다). GET 에는 빈 JSON 객체, 그 밖에는 204 로 답한다.
type pathProbe struct {
	a    *AdminClient
	mu   sync.Mutex
	seen []string
}

func newPathProbe(t *testing.T) *pathProbe {
	t.Helper()
	p := &pathProbe{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		p.mu.Lock()
		p.seen = append(p.seen, r.Method+" "+r.RequestURI)
		p.mu.Unlock()
		// RegenerateSecret 은 성공 본문을 읽는 POST 다.
		if r.Method == http.MethodGet || r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/client-secret") {
			w.Header().Set("Content-Type", "application/json")
			body := `{}`
			// 목록(역할 매핑 · 사용자의 그룹 · 그룹 멤버 · 클라이언트 역할 · 자격증명 · 세션)은 배열을 읽는다 — 객체로 답하면 그 칸이
			// 본문 모양에서 실패한다. 날 대상으로 본다: 풀린 경로에서는 값의 "/" 가 조각을 가른다.
			if pathProbeList.MatchString(r.RequestURI) {
				body = `[]`
			}
			_, _ = w.Write([]byte(body))
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}, staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })
	p.a = a
	return p
}

func (p *pathProbe) requests() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]string(nil), p.seen...)
}

// (a) — "." · ".." 는 표의 메서드 모두에서 요청 없이 공통 문구의 *TransportError 다. 원인이 없다(값을 인용하지 않는다).
func TestAdminPathSegmentRefusesDotSegmentsBeforeAnyRequest(t *testing.T) {
	for _, m := range pathMethods {
		for _, v := range []string{".", ".."} {
			t.Run(m.name+"/"+v, func(t *testing.T) {
				p := newPathProbe(t)
				err := m.call(context.Background(), p.a, v)
				var te *TransportError
				if !errors.As(err, &te) || te.Msg != wantDotSegment || te.Cause != nil {
					t.Fatalf("want *TransportError %q without a cause, got %T: %v — the server saw %q", wantDotSegment, err, err, p.requests())
				}
				if got, want := err.Error(), "keycloak: transport: "+wantDotSegment; got != want {
					t.Fatalf("Error() = %q, want %q", got, want)
				}
				if seen := p.requests(); len(seen) != 0 {
					t.Fatalf("no admin request may leave — the server saw %q", seen)
				}
			})
		}
	}
}

// (b) — 그 밖의 값은 정확히 한 조각, unreserved 밖의 바이트는 전부 대문자 %XX. 그 메서드의 verb 로 요청 하나.
func TestAdminPathSegmentSendsTheValueAsExactlyOneEncodedSegment(t *testing.T) {
	for _, m := range pathMethods {
		for _, c := range pathSegmentCells {
			t.Run(m.name+"/"+c.value, func(t *testing.T) {
				p := newPathProbe(t)
				err := m.call(context.Background(), p.a, c.value)
				want := m.verb + " " + m.target(c.segment)
				if seen := p.requests(); err != nil || len(seen) != 1 || seen[0] != want {
					t.Fatalf("want exactly %q and no error, got %q (err %v)", want, seen, err)
				}
			})
		}
	}
}

// (c) — UTF-8 로 인코딩할 수 없는 값(올바른 UTF-8 이 아닌 바이트열: 0xFF · 잘린 열 · WTF-8 대리쌍 ED A0..BF xx)은 어떤 admin 요청도
// 내기 전에 공통 문구의 *TransportError(원인 없음, 값 인용 없음)다. 값은 바이트로 만든다 — rune 대리쌍의 문자열 변환은 파사드에
// 닿기 전에 U+FFFD 가 된다.
const wantUnencodableSegment = `admin request failed: a path segment has no valid UTF-8 encoding`

var unencodableSegmentValues = map[string]string{
	"0xFF":           string([]byte{'a', 0xFF, 'b'}),
	"WTF-8 high":     string([]byte{'a', 0xED, 0xA0, 0x80, 'b'}),
	"WTF-8 low":      string([]byte{'a', 0xED, 0xBF, 0xBF, 'b'}),
	"truncated":      string([]byte{'a', 0xE2, 0x82}),
	"overlong slash": string([]byte{0xC0, 0xAF}),
}

func TestAdminPathSegmentUnencodableValueIsRefusedBeforeAnyRequest(t *testing.T) {
	for _, m := range pathMethods {
		for name, v := range unencodableSegmentValues {
			t.Run(m.name+"/"+name, func(t *testing.T) {
				p := newPathProbe(t)
				err := m.call(context.Background(), p.a, v)
				var te *TransportError
				if !errors.As(err, &te) || te.Msg != wantUnencodableSegment || te.Cause != nil {
					t.Fatalf("want *TransportError %q without a cause, got %T: %v — the server saw %q", wantUnencodableSegment, err, err, p.requests())
				}
				if got, want := err.Error(), "keycloak: transport: "+wantUnencodableSegment; got != want {
					t.Fatalf("Error() = %q, want %q", got, want)
				}
				if seen := p.requests(); len(seen) != 0 {
					t.Fatalf("no admin request may leave — the server saw %q", seen)
				}
			})
		}
	}
}

// 통제 — 인코딩할 수 있는 값은 옛 코드와 새 코드 모두에서 같은 요청이다.
func TestAdminPathSegmentUnencodableControlsStillSendTheirBytes(t *testing.T) {
	cells := map[string]string{
		string(rune(0x1F600)): "%F0%9F%98%80",
		"é":                   "%C3%A9",
		string(rune(0xFFFD)):  "%EF%BF%BD",
		string(rune(0xFFFE)):  "%EF%BF%BE",
		"a\x00b":              "a%00b",
		"...":                 "...",
	}
	for _, m := range pathMethods {
		for v, seg := range cells {
			t.Run(m.name+"/"+seg, func(t *testing.T) {
				p := newPathProbe(t)
				err := m.call(context.Background(), p.a, v)
				want := m.verb + " " + m.target(seg)
				if seen := p.requests(); err != nil || len(seen) != 1 || seen[0] != want {
					t.Fatalf("want exactly %q and no error, got %q (err %v)", want, seen, err)
				}
			})
		}
	}
}

// ASCII 바이트 0x00–0x7F 하나하나를 표의 메서드 모두로 — unreserved 면 그대로, 아니면 대문자 %XX. 핀 칸 일곱이 안 고르는
// 예약 바이트(`:` `@` `&` `=` `+` `$` `,` …)까지 덮는다 — url.PathEscape 는 그 일부를 그대로 둔다.
func TestAdminPathSegmentEncodesEveryASCIIByteOutsideUnreserved(t *testing.T) {
	const hex = "0123456789ABCDEF"
	for _, m := range pathMethods {
		t.Run(m.name, func(t *testing.T) {
			p := newPathProbe(t)
			var wrong []string
			for b := 0; b < 0x80; b++ {
				c := byte(b)
				want := "%" + string(hex[c>>4]) + string(hex[c&15])
				if 'A' <= c && c <= 'Z' || 'a' <= c && c <= 'z' || '0' <= c && c <= '9' || strings.IndexByte("-._~", c) >= 0 {
					want = string(c)
				}
				p.mu.Lock()
				p.seen = nil
				p.mu.Unlock()
				err := m.call(context.Background(), p.a, "v"+string([]byte{c}))
				if seen := p.requests(); err != nil || len(seen) != 1 || seen[0] != m.verb+" "+m.target("v"+want) {
					wrong = append(wrong, fmt.Sprintf("0x%02X → %q (err %v)", c, seen, err))
				}
			}
			if len(wrong) > 0 {
				t.Fatalf("%d byte(s) not sent as v%%XX:\n%s", len(wrong), strings.Join(wrong, "\n"))
			}
		})
	}
}
