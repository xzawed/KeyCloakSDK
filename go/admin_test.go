package keycloak

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"slices"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

func TestNewAdminClientRequiresSecret(t *testing.T) {
	_, err := newAdminClient(context.Background(),
		Config{ServerURL: "https://kc", Realm: "r", ClientID: "c"}.withDefaults())
	var ce *ConfigError
	if !errors.As(err, &ce) {
		t.Fatalf("missing clientSecret must yield *ConfigError, got %v", err)
	}
}

// TestSuccessStatusOAuthErrorAdminSendsNothing — the admin lane's own token grant (gocloak's login, which binds a 2xx into a
// JWT with no field for `error`): B1 and B2 at 200 (auth_test.go successStatusBodies) fail with the code, at construction
// and at a later refresh, and no admin request goes out. Between the two, a usable answer is fetched anew and is the
// bearer the admin API gets — the refused answer was neither kept nor sent.
func TestSuccessStatusOAuthErrorAdminSendsNothing(t *testing.T) {
	for _, b := range successStatusBodies {
		t.Run(b.name, func(t *testing.T) {
			ctx := context.Background()
			p := newSuccessStatusIdP(t)
			c := p.client(t, "sekret")

			p.token.Store(b.token)
			a, err := c.Admin(ctx)
			if a != nil {
				t.Errorf("construction handed out an admin client")
			}
			successStatusRefused(t, b.name+" at construction", err, "invalid_grant")
			if n := p.adminHits.Load(); n != 0 {
				t.Fatalf("%d admin request(s) went out after the refused token answer", n)
			}

			// expires_in 1 is under the clock skew, so every admin call fetches its token again.
			p.token.Store(`{"access_token":"` + successStatusFresh + `","token_type":"Bearer","expires_in":1}`)
			if a, err = c.Admin(ctx); err != nil {
				t.Fatalf("construction with a usable answer: %v", err)
			}
			if _, err := a.Users.Get(ctx, "u1"); err != nil {
				t.Fatalf("an admin call with a usable answer: %v", err)
			}
			if got := p.bearer.Load(); got != "Bearer "+successStatusFresh {
				t.Fatalf("the admin request carried %q, want the usable answer's token", got)
			}

			p.token.Store(b.token)
			before := p.adminHits.Load()
			u, err := a.Users.Get(ctx, "u1")
			if u != nil {
				t.Errorf("the admin call handed out a user")
			}
			successStatusRefused(t, b.name+" at a refresh", err, "invalid_grant")
			if n := p.adminHits.Load() - before; n != 0 {
				t.Errorf("%d admin request(s) went out after the refused token answer", n)
			}
		})
	}
}

// TestSuccessStatusOAuthErrorAdminComesBeforeGocloaksDecode — the `error` is looked at before anything else in the body:
// a 2xx carrying one beside a member gocloak's JWT cannot decode (expires_in a string) fails as the OAuth error, with its
// code, rather than as an unusable token response.
func TestSuccessStatusOAuthErrorAdminComesBeforeGocloaksDecode(t *testing.T) {
	p := newSuccessStatusIdP(t)
	p.token.Store(`{"error":"invalid_grant","access_token":"` + successStatusToken + `","token_type":"Bearer","expires_in":"soon"}`)
	_, err := p.client(t, "sekret").Admin(context.Background())
	successStatusRefused(t, "expires_in a string", err, "invalid_grant")
	var ae *AuthError
	if errors.As(err, &ae) && !strings.HasSuffix(ae.Msg, "HTTP 200 OK: invalid_grant") {
		t.Errorf("Msg = %q, want the form of a status that carries the error", ae.Msg)
	}
	if n := p.adminHits.Load(); n != 0 {
		t.Errorf("%d admin request(s) went out after the refused token answer", n)
	}
}

func TestToSDKError(t *testing.T) {
	// *gocloak.APIError → *AdminError, matching sentinels.
	for status, sentinel := range map[int]error{404: ErrNotFound, 409: ErrConflict, 403: ErrForbidden} {
		err := toSDKError(&gocloak.APIError{Code: status, Message: "x"}, nil)
		if !errors.Is(err, sentinel) {
			t.Errorf("status %d must match its sentinel", status)
		}
		var ae *AdminError
		if !errors.As(err, &ae) || ae.StatusCode != status {
			t.Errorf("status %d: errors.As → *AdminError{%d}", status, status)
		}
	}
	// non-APIError → *TransportError.
	var te *TransportError
	if !errors.As(toSDKError(errors.New("boom"), nil), &te) {
		t.Fatal("non-API error must become *TransportError")
	}
	// gocloak wraps network failures in *APIError with Code 0 → *TransportError, not AdminError.
	err := toSDKError(&gocloak.APIError{Code: 0, Message: "dial tcp: connection refused"}, nil)
	var te2 *TransportError
	if !errors.As(err, &te2) {
		t.Fatalf("Code-0 APIError (no HTTP response) must become *TransportError, got %T", err)
	}
	var ae *AdminError
	if errors.As(err, &ae) {
		t.Fatal("Code-0 APIError must NOT be an *AdminError (HTTP 0 is nonsensical)")
	}
}

func TestCallRunWrapErrors(t *testing.T) {
	_, err := call(context.Background(), nil, adminNoBody, func(context.Context) (int, error) { return 0, &gocloak.APIError{Code: 404} })
	if !errors.Is(err, ErrNotFound) {
		t.Fatal("call must convert APIError via toSDKError")
	}
	if err := run(context.Background(), nil, func(context.Context) error { return &gocloak.APIError{Code: 409} }); !errors.Is(err, ErrConflict) {
		t.Fatal("run must convert APIError via toSDKError")
	}
	if _, err := call(context.Background(), nil, adminNoBody, func(context.Context) (int, error) { return 5, nil }); err != nil {
		t.Fatal("call must pass through success")
	}
}

// staticToken은 이 파일 전용 TokenProvider 스텁이다. 실제 grant를 태우지 않는 이유는
// UpdateRealmRole이 베어러 **문자열**을 인자로 받기 때문 — 로그인 왕복이 필요 없다.
type staticToken string

func (s staticToken) Token(context.Context) (string, error) { return string(s), nil }

// locationVectors 는 아홉 SDK 가 같이 쓰는 `Location` 벡터다(등록부 admin-create-relative-location) — {base} 는 서버,
// {path} 는 보낸 컬렉션 경로, {coll} 은 그 마지막 조각, {other} 는 다른 컬렉션. id 가 "" 이면 id 없음이다 — Create 는
// `Location` 이 없을 때처럼 ("", nil) 을 돌려준다.
var locationVectors = []struct {
	name, location string
	absent         bool
	id             string
}{
	{"L1 absolute", "{base}{path}/abc-123", false, "abc-123"},
	{"L2 path-absolute", "{path}/abc-123", false, "abc-123"},
	{"L3 relative path", "{coll}/abc-123", false, "abc-123"},
	{"L4 relative", "abc-123", false, ""},
	{"L5 another host", "https://internal.example:8443{path}/abc-123", false, "abc-123"},
	{"L6 gateway prefix", "https://gw.example/kc{path}/abc-123", false, "abc-123"},
	{"L7 query and fragment", "{base}{path}/abc-123?x=1#f", false, "abc-123"},
	{"L8 trailing slash", "{base}{path}/abc-123/", false, "abc-123"},
	{"L9 another collection", "../{other}/abc-123", false, ""},
	{"L10 root", "/", false, ""},
	{"L11 empty value", "", false, ""},
	{"L12 absent", "", true, ""},
	{"L13 percent-encoded", "{base}{path}/abc%20123", false, "abc 123"},
}

// 생성의 id 는 201 의 `Location` 을 요청 URL 에 대해 푼(RFC 9110 §10.2.2) 경로의 마지막 조각이고, 그 앞 조각은 보낸 컬렉션이어야
// 한다 — 상대 `Location` 도 읽고, 쿼리 · 조각은 id 가 아니며, 그 조각은 UTF-8 퍼센트 디코딩한다(L13). 없거나 빈 값, 다른
// 컬렉션 · id 없는 경로는 id 없음이다. Users 는 열셋 전부, Clients · Groups 는 L1 · L2 · L4 · L7 · L9.
func TestCreateReadsTheIDFromTheLocationResolvedAgainstTheRequestURL(t *testing.T) {
	var answer atomic.Pointer[string] // nil 이면 `Location` 없이 답한다
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if loc := answer.Load(); loc != nil {
			w.Header()["Location"] = []string{*loc}
		}
		w.WriteHeader(http.StatusCreated)
	}))
	defer srv.Close()

	ctx := context.Background()
	a, err := NewAdminClient(ctx, Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}.withDefaults(), staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	defer a.Close()
	creates := []struct {
		coll string
		run  func() (string, error)
	}{
		{"users", func() (string, error) { return a.Users.Create(ctx, gocloak.User{Username: gocloak.StringP("alice")}) }},
		{"clients", func() (string, error) { return a.Clients.Create(ctx, gocloak.Client{ClientID: gocloak.StringP("app")}) }},
		{"groups", func() (string, error) { return a.Groups.Create(ctx, gocloak.Group{Name: gocloak.StringP("team")}) }},
	}
	var wrong []string
	cells := 0
	for _, c := range creates {
		path := "/admin/realms/r/" + c.coll
		other := "groups"
		if c.coll == "groups" {
			other = "users"
		}
		for _, v := range locationVectors {
			label, _, _ := strings.Cut(v.name, " ")
			if c.coll != "users" && !slices.Contains([]string{"L1", "L2", "L4", "L7", "L9"}, label) {
				continue
			}
			cells++
			if v.absent {
				answer.Store(nil)
			} else {
				loc := strings.NewReplacer("{base}", srv.URL, "{path}", path, "{coll}", c.coll, "{other}", other).Replace(v.location)
				answer.Store(&loc)
			}
			if id, err := c.run(); id != v.id || err != nil {
				wrong = append(wrong, fmt.Sprintf("%s %s: (%q, %v) — want (%q, <nil>)", c.coll, v.name, id, err, v.id))
			}
		}
	}
	if cells != 23 {
		t.Fatalf("cells = %d, want 23", cells)
	}
	if len(wrong) > 0 {
		t.Fatalf("%d cell(s) wrong:\n%s", len(wrong), strings.Join(wrong, "\n"))
	}
}

// 풀 수 없는 값(대괄호가 닫히지 않은 IPv6 호스트 — url.Parse 가 거부한다)도 id 없음이다. 대조: 대괄호가 닫힌 같은 값은 id 다.
func TestCreatedIDReadsNoIDFromAValueThatDoesNotParse(t *testing.T) {
	sentTo, err := url.Parse("http://kc/admin/realms/r/users")
	if err != nil {
		t.Fatal(err)
	}
	if got := createdID("http://[::1/admin/realms/r/users/abc-123", sentTo); got != "" {
		t.Errorf("unparsable: %q, want \"\"", got)
	}
	if got := createdID("http://[::1]/admin/realms/r/users/abc-123", sentTo); got != "abc-123" {
		t.Errorf("control: %q, want \"abc-123\"", got)
	}
}

// 비ASCII 기대값은 코드 포인트로 만든다(편집기가 이스케이프를 문자로 바꿔도 같은 값이 되게).
var (
	createdEAcute = string(rune(0x00e9))                   // é
	createdHangul = string([]rune{0xd55c, 0xae00})         // 한글
	createdUUID   = "8f14e45f-ceea-467f-a0c6-1e7a2b3c4d5e" // 서버가 매기는 UUID
)

// Location 의 마지막 조각은 UTF-8 퍼센트 디코딩한 값이 id 다(등록부 admin-created-id-encoding-divergent) — `%` 뒤 16진 두
// 자리가 한 바이트가 되고 그 밖은 그대로(`+` 도 그대로), 바이트열이 UTF-8 이어야 한다. 디코딩되지 않는 조각(잘못된 `%`,
// UTF-8 이 아닌 바이트 — 과잉 길이 포함)은 전처럼 그대로 돌려준다.
func TestCreatedIDDecodesTheLocationSegment(t *testing.T) {
	sentTo, err := url.Parse("http://kc/admin/realms/r/clients")
	if err != nil {
		t.Fatal(err)
	}
	for _, v := range []struct{ seg, want string }{
		{"%C3%A9-id", createdEAcute + "-id"},
		{"sp%20ace", "sp ace"},
		{"%ED%95%9C%EA%B8%80", createdHangul},
		{"100%25", "100%"},
		{"a%25zz", "a%zz"},
		{"q%3Fx", "q?x"},
		{"h%23x", "h#x"},
		{"plus+x", "plus+x"},
		{"a%2eb", "a.b"},
		{"%c3%a9", createdEAcute},
		{createdUUID, createdUUID},
		{"%E9", "%E9"},             // UTF-8 이 아니다
		{"%C0%AF", "%C0%AF"},       // 과잉 길이 UTF-8
		{"%ED%A0%80", "%ED%A0%80"}, // 서로게이트(U+D800)
		// 잘못된 · 잘린 이스케이프는 Go 에서 디코딩까지 오지 않는다 — url.Parse 가 그 `Location` 을 거부하므로 기존 검사대로 id
		// 없음이다(Keycloak 은 `a%zz` 를 `a%25zz` 로 보낸다). 디코더 자신의 거부는 아래 decodedSegment 가 본다.
		{"a%zz", ""},
		{"a%2", ""},
	} {
		if got := createdID("http://kc/admin/realms/r/clients/"+v.seg, sentTo); got != v.want {
			t.Errorf("segment %q: %q, want %q", v.seg, got, v.want)
		}
	}
	for _, seg := range []string{"a%zz", "a%2", "%", "%E9", "%C0%AF"} {
		if got := decodedSegment(seg); got != seg {
			t.Errorf("decodedSegment(%q) = %q, want it unchanged", seg, got)
		}
	}
}

// createdIDServer 는 생성 POST 에 status 와 location(nil 이면 `Location` 없음)으로 답하는 스텁과, 그것을 향한 admin
// 클라이언트다.
func createdIDServer(t *testing.T) (a *AdminClient, srvURL string, status *atomic.Int32, location *atomic.Pointer[string]) {
	t.Helper()
	status, location = new(atomic.Int32), new(atomic.Pointer[string])
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if loc := location.Load(); loc != nil {
			w.Header()["Location"] = []string{*loc}
		}
		w.WriteHeader(int(status.Load()))
	}))
	t.Cleanup(srv.Close)
	a, err := NewAdminClient(context.Background(), Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}.withDefaults(), staticToken("t"))
	if err != nil {
		t.Fatalf("NewAdminClient: %v", err)
	}
	t.Cleanup(func() { _ = a.Close() })
	return a, srv.URL, status, location
}

// Clients.Create 는 보낸 표현의 `id` 가 비어 있지 않으면 그것을 돌려준다 — Keycloak 은 보낸 클라이언트 id 를 그대로
// 저장하고, 그 Location 은 올바른 `%XX` 를 남긴 채 나머지를 인코딩하므로 보낸 값만 정확하다. 빈 `id` 는 id 가 아니다(디코딩).
// 기존 실패(다른 컬렉션 · `Location` 없음 · 2xx 아님)는 id 를 보내도 그대로다.
func TestCreatedIDDecodesNotWhenClientsCreateSentAnID(t *testing.T) {
	a, base, status, location := createdIDServer(t)
	ctx := context.Background()
	path := base + "/admin/realms/r/clients/"
	for _, v := range []struct{ sent, seg, want string }{
		{"a%2eb", "a%2eb", "a%2eb"},
		{"a%252eb", "a%252eb", "a%252eb"},
		{"a%2e?", "a%2e%3F", "a%2e?"},
		{createdEAcute + "-id", "%C3%A9-id", createdEAcute + "-id"},
		{"", "%C3%A9-id", createdEAcute + "-id"},
	} {
		status.Store(http.StatusCreated)
		loc := path + v.seg
		location.Store(&loc)
		id, err := a.Clients.Create(ctx, gocloak.Client{ID: gocloak.StringP(v.sent), ClientID: gocloak.StringP("app")})
		if id != v.want || err != nil {
			t.Errorf("sent %q, segment %q: (%q, %v), want (%q, <nil>)", v.sent, v.seg, id, err, v.want)
		}
	}
	sent := gocloak.Client{ID: gocloak.StringP("sent-id"), ClientID: gocloak.StringP("app")}
	other := base + "/admin/realms/r/groups/sent-id"
	for _, f := range []struct {
		name     string
		code     int
		location *string
		wantErr  bool
	}{
		{"another collection", http.StatusCreated, &other, false},
		{"no Location", http.StatusCreated, nil, false},
		{"non-2xx", http.StatusInternalServerError, nil, true},
	} {
		status.Store(int32(f.code))
		location.Store(f.location)
		id, err := a.Clients.Create(ctx, sent)
		if id != "" || (err != nil) != f.wantErr {
			t.Errorf("%s with a sent id: (%q, %v), want (\"\", error=%v)", f.name, id, err, f.wantErr)
		}
	}
}

// Users · Groups 의 Create 는 보낸 표현의 `id` 를 보지 않는다 — Keycloak 은 보낸 사용자 id 를 400 으로 거부하고 보낸 그룹
// id 는 이동으로 읽으므로 저장하지 않는다. 그래서 언제나 Location 조각을 디코딩한 값이다.
func TestCreatedIDDecodesUsersAndGroupsCreateFromTheLocationOnly(t *testing.T) {
	a, base, status, location := createdIDServer(t)
	ctx := context.Background()
	status.Store(http.StatusCreated)
	for _, v := range []struct {
		name, location, want string
		run                  func() (string, error)
	}{
		{"users without id", "/admin/realms/r/users/sp%20ace", "sp ace", func() (string, error) {
			return a.Users.Create(ctx, gocloak.User{Username: gocloak.StringP("alice")})
		}},
		{"users with a stale id", "/admin/realms/r/users/" + createdUUID, createdUUID, func() (string, error) {
			return a.Users.Create(ctx, gocloak.User{ID: gocloak.StringP("stale-id"), Username: gocloak.StringP("alice")})
		}},
		{"users with a stale id, encoded segment", "/admin/realms/r/users/%C3%A9-id", createdEAcute + "-id", func() (string, error) {
			return a.Users.Create(ctx, gocloak.User{ID: gocloak.StringP("stale-id"), Username: gocloak.StringP("alice")})
		}},
		{"groups with a stale id", "/admin/realms/r/groups/%C3%A9-id", createdEAcute + "-id", func() (string, error) {
			return a.Groups.Create(ctx, gocloak.Group{ID: gocloak.StringP("stale-id"), Name: gocloak.StringP("team")})
		}},
	} {
		loc := base + v.location
		location.Store(&loc)
		if id, err := v.run(); id != v.want || err != nil {
			t.Errorf("%s: (%q, %v), want (%q, <nil>)", v.name, id, err, v.want)
		}
	}
}

// ⚠️ **이 테스트가 없으면 `.claude/rules/go.md`가 가장 길게 경고하는 게차를 아무도 못 잡는다.**
// gocloak의 UpdateRealmRole은 경로를 `name` 인자에서 만들고 body를 그대로 보낸다. 그래서
// `role.Name = &name`을 주입하면 **rename이 조용한 no-op**이 된다 — 서버는 200을 주고
// 이름은 그대로다. Users·Clients·Groups는 반대로 body에 식별자를 주입해야 해서, 그 관용을
// Roles에 복사하는 것이 실제로 일어나는 회귀다.
//
// ⚠️ **경로만 단언하면 공허하다.** 경로에 옛 이름이 실리는 것은 gocloak이 `name` 인자로 이미
// 하는 일이고, 주입이 망가뜨리는 것은 **body** 다. 그래서 둘을 함께 본다(Rust의 같은 테스트도
// 경로와 body를 동시에 건다). 핸들러 기본값을 404로 두는 것도 같은 이유 — 아무 2xx나 돌려주면
// 경로가 틀려도 통과한다.
func TestRolesUpdateAddressesByCurrentNameAndCarriesNewNameInBody(t *testing.T) {
	const wantPath = "/admin/realms/it-realm/roles/old-role"
	var gotPath, gotBody string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPut || r.URL.Path != wantPath {
			w.WriteHeader(http.StatusNotFound) // 느슨한 매칭 금지
			return
		}
		b, _ := io.ReadAll(r.Body)
		gotPath, gotBody = r.URL.Path, string(b)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	a := &AdminClient{
		gc:      gocloak.NewClient(srv.URL),
		baseURL: strings.TrimRight(srv.URL, "/"),
		realm:   "it-realm",
		tp:      staticToken("test-token"),
	}
	a.Roles = &RolesResource{a: a}

	err := a.Roles.Update(context.Background(), "old-role",
		gocloak.Role{Name: gocloak.StringP("new-role")})
	if err != nil {
		t.Fatalf("Update must succeed against the current-name path: %v", err)
	}
	if gotPath != wantPath {
		t.Fatalf("주소는 **현재 이름**이어야 한다: want %q got %q", wantPath, gotPath)
	}
	var body map[string]any
	if err := json.Unmarshal([]byte(gotBody), &body); err != nil {
		t.Fatalf("body를 읽지 못했다(%v): %s", err, gotBody)
	}
	if body["name"] != "new-role" {
		t.Fatalf("body는 **새 이름**을 날라야 한다 — `role.Name = &name` 주입은 rename을 "+
			"조용한 no-op으로 만든다. got %v", body["name"])
	}
}

// admin 레인의 SSRF 하드닝. config.go의 CheckRedirect 주석은 「token/JWKS/**admin** 엔드포인트」를
// 덮는다고 적지만 그 정책은 Config.httpClient()에만 있었고 admin은 gocloak의 resty 클라이언트를
// 쓴다 — 즉 admin은 Go 기본값대로 3xx를 최대 10홉 따라갔고, LoginClient는 client_secret을 싣는다.
// 두 가지를 함께 단언한다: (a) 리다이렉트 표적에 도달하지 않는다 (b) 3xx가 성공으로 보고되지 않는다.
// (b)가 없으면 ErrUseLastResponse가 302 본문을 토큰으로 언마셜해 fail-open이 될 수 있다.
// admin 레인이 실제 API 호출에서도 fail-closed 인지 — 토큰 발급은 성공시키고 그 다음 PUT 만
// 3xx 로 답한다. `admin_realms.go` 의 raw PUT 은 이 파사드에서 유일하게 손으로 만든 요청이라
// resty 의 `IsError()`(= status > 399)를 물려받으면 3xx 를 성공으로 읽는다.
func TestAdminRawPutFailsClosedOnRedirect(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/protocol/openid-connect/token") {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"access_token":"tok","expires_in":300}`))
			return
		}
		http.Redirect(w, r, "/elsewhere", http.StatusFound)
	}))
	defer srv.Close()

	cfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s"}.withDefaults()
	a, err := newAdminClient(context.Background(), cfg)
	if err != nil {
		t.Fatalf("newAdminClient(토큰은 정상): %v", err)
	}
	err = a.Realms.Update(context.Background(), "r", gocloak.RealmRepresentation{})
	if err == nil {
		t.Fatal("raw PUT 이 302 를 성공으로 읽었다 — realm 이 안 바뀌었는데 nil 이다")
	}
}

// 302와 307을 함께 돈다. 실측(수정 전 RED)에서 **둘 다 표적에 도달했고 client_secret은 두 경우
// 모두 빈 문자열이었다** — 302는 Go가 POST→GET으로 바꾸며 본문을 버리고, 307도 resty의 본문이
// 재생되지 않았다. 그러므로 이 결함은 「자격증명 유출」이 아니라 **SSRF**다: SDK가 공격자가 고른
// URL(사내망일 수 있다)로 우리 전송 설정을 태워 요청을 보낸다. 관측된 메서드·시크릿을 실패
// 메시지에 함께 찍어, 다음 세션이 이 구분을 다시 재현할 수 있게 한다.
func TestAdminLaneDoesNotFollowRedirects(t *testing.T) {
	for _, tc := range []struct {
		name string
		code int
	}{
		{"302", http.StatusFound},
		{"307", http.StatusTemporaryRedirect},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var reachedInternal int32
			var gotMethod, gotSecret string
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/internal" {
					atomic.AddInt32(&reachedInternal, 1)
					_ = r.ParseForm()
					gotMethod, gotSecret = r.Method, r.PostFormValue("client_secret")
					w.Header().Set("Content-Type", "application/json")
					_, _ = w.Write([]byte(`{"access_token":"attacker-token","expires_in":300}`))
					return
				}
				http.Redirect(w, r, "/internal", tc.code)
			}))
			defer srv.Close()

			cfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: "s3cret"}.withDefaults()
			// newAdminClient는 끝에서 eager 인증을 한다. 3xx면 여기서 이미 실패해야 하고,
			// 혹시 구성이 통과하더라도 토큰 발급이 실패해야 한다 — 둘 중 어디서 막히든 fail-closed다.
			var tok string
			a, err := newAdminClient(context.Background(), cfg)
			if err == nil {
				tok, err = a.tp.Token(context.Background())
			}

			if n := atomic.LoadInt32(&reachedInternal); n != 0 {
				t.Fatalf("SSRF: admin 레인이 %d를 따라갔다(%d회) — 요청이 리다이렉트 표적에 도달했다"+
					"(표적이 받은 메서드=%q, client_secret=%q)", tc.code, n, gotMethod, gotSecret)
			}
			if err == nil {
				t.Fatalf("토큰 엔드포인트의 %d는 성공으로 보고되면 안 된다 — fail-open. got token %q",
					tc.code, tok)
			}
		})
	}
}

// ── 소비자 주입 경로 ────────────────────────────────────────────────────────────
//
// ⚠️ `TokenProvider`·`TokenSource`·`NewClientCredentialsTokenProvider` 는 v1.0.0 에서 **이미
// 공개**인데(godoc: "Consumers may inject a custom implementation.") 그것을 admin 에 넘길
// exported 함수가 **0개**였다 — 소비자는 provider 를 만들 수는 있고 넣을 데가 없었다.
// 게시된 소스가 없는 것을 약속하고 있었다(실측 2026-09-09).
//
// ⚠️ **주입 경로가 기본 경로보다 약하면 안 된다.** 아래 셋은 그 하드닝이 함께 따라오는지를 본다 —
// 그 넷(타임아웃·transport·`errOnRedirect`·eager 인증)을 빠뜨린 생성자도 컴파일되고 godoc 을
// 만족시킨다.

func TestNewAdminClientUsesInjectedProvider(t *testing.T) {
	var gotAuth string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	cfg := Config{ServerURL: srv.URL, Realm: "it-realm", ClientID: "c"}.withDefaults()
	a, err := NewAdminClient(context.Background(), cfg, staticToken("injected-token"))
	if err != nil {
		t.Fatalf("주입 생성자가 실패했다: %v", err)
	}
	defer a.Close()

	// ⚠️ ClientSecret 을 요구하면 안 된다 — 주입의 요점이 client-credentials 를 대체하는 것이다.
	if err := a.Groups.Delete(context.Background(), "gid"); err != nil {
		t.Fatalf("주입된 provider 로 admin 호출이 실패했다: %v", err)
	}
	if want := "Bearer injected-token"; gotAuth != want {
		t.Fatalf("주입된 토큰이 쓰이지 않았다 — Authorization=%q, want %q", gotAuth, want)
	}
}

func TestNewAdminClientRejectsNilProvider(t *testing.T) {
	cfg := Config{ServerURL: "https://kc.example", Realm: "r", ClientID: "c"}.withDefaults()
	_, err := NewAdminClient(context.Background(), cfg, nil)
	if err == nil {
		t.Fatal("nil provider 는 거부돼야 한다")
	}
	var ce *ConfigError
	if !errors.As(err, &ce) {
		t.Fatalf("ConfigError 여야 한다, got %T: %v", err, err)
	}
}

// TestNewAdminClientConfigRealmDotSegment — the injected path runs validate()'s realm rule: "." / ".." fail config
// before any request (they used to construct and send GET /admin/realms/../users/u1).
func TestNewAdminClientConfigRealmDotSegment(t *testing.T) {
	for _, realm := range []string{".", ".."} {
		_, err := NewAdminClient(context.Background(), Config{ServerURL: "https://kc.example", Realm: realm}, staticToken("t"))
		var ce *ConfigError
		if !errors.As(err, &ce) || !strings.Contains(err.Error(), `invalid config: Realm cannot be "." or ".."`) {
			t.Errorf("realm %q: want the realm dot-segment *ConfigError, got %T: %v", realm, err, err)
		}
	}
}

// TestNewAdminClientConfigServerURLVectors — the shared serverUrl table through the injected constructor.
func TestNewAdminClientConfigServerURLVectors(t *testing.T) {
	for _, in := range serverURLRefuse {
		_, err := NewAdminClient(context.Background(), Config{ServerURL: in, Realm: "r"}, staticToken("t"))
		checkServerURLRefusal(t, in, err)
	}
	for _, in := range serverURLAccept {
		a, err := NewAdminClient(context.Background(), Config{ServerURL: in, Realm: "r"}, staticToken("t"))
		if err != nil {
			t.Errorf("ServerURL %q: want accepted, got %v", in, err)
			continue
		}
		_ = a.Close()
	}
}

// TestNewAdminClientConfigServerURLCanonical — the injected path builds its admin base URL from the canonical form and
// refuses userinfo with the same reason as New.
func TestNewAdminClientConfigServerURLCanonical(t *testing.T) {
	for _, v := range serverURLCanonical {
		a, err := NewAdminClient(context.Background(), Config{ServerURL: v.in, Realm: "r"}, staticToken("t"))
		if err != nil {
			t.Errorf("ServerURL %q: want accepted, got %v", v.in, err)
			continue
		}
		if want := strings.TrimSuffix(v.issuer, "/realms/r"); a.baseURL != want {
			t.Errorf("ServerURL %q: admin base %q, want %q", v.in, a.baseURL, want)
		}
		_ = a.Close()
	}
	for _, in := range serverURLUserinfo {
		_, err := NewAdminClient(context.Background(), Config{ServerURL: in, Realm: "r"}, staticToken("t"))
		checkServerURLReason(t, in, "userinfo not allowed", err)
	}
}

// TestNewAdminClientConfigMissingRequired — ServerURL and Realm are required on the injected path too (Realm "" used
// to send /admin/realms//users/u1); ClientID is not — the control constructs without one, and without a secret.
func TestNewAdminClientConfigMissingRequired(t *testing.T) {
	for _, tc := range []struct {
		cfg  Config
		want string
	}{
		{Config{ServerURL: "", Realm: "r"}, "missing required config: ServerURL"},
		{Config{ServerURL: "https://kc.example", Realm: " "}, "missing required config: Realm"},
	} {
		_, err := NewAdminClient(context.Background(), tc.cfg, staticToken("t"))
		var ce *ConfigError
		if !errors.As(err, &ce) || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%+v: want *ConfigError %q, got %T: %v", tc.cfg, tc.want, err, err)
		}
	}
	a, err := NewAdminClient(context.Background(), Config{ServerURL: "https://kc.example", Realm: "r"}, staticToken("t"))
	if err != nil {
		t.Fatalf("an injected config without ClientID must construct: %v", err)
	}
	_ = a.Close()
	// tp == nil stays the first refusal — it names the missing argument even when the config is also unusable.
	if _, err := NewAdminClient(context.Background(), Config{}, nil); err == nil || !strings.Contains(err.Error(), "tokenProvider is required") {
		t.Errorf("nil provider with an empty config: want the tokenProvider refusal first, got %v", err)
	}
}

func TestNewAdminClientFailsFastWhenProviderErrors(t *testing.T) {
	// 기본 경로의 eager 인증(admin.go)이 주입 경로에도 있어야 한다 — 없으면 나쁜 자격증명이
	// 첫 admin 호출까지 미뤄져, 생성 성공을 인증 성공으로 오독한다.
	cfg := Config{ServerURL: "https://kc.example", Realm: "r", ClientID: "c"}.withDefaults()
	_, err := NewAdminClient(context.Background(), cfg, errProvider{})
	if err == nil {
		t.Fatal("provider 가 실패하면 생성자가 실패해야 한다(eager 인증)")
	}
}

type errProvider struct{}

func (errProvider) Token(context.Context) (string, error) {
	return "", &AuthError{Msg: "boom"}
}

func TestNewAdminClientKeepsSSRFHardening(t *testing.T) {
	// ⚠️ 주입 경로가 `errOnRedirect` 를 빠뜨려도 위 세 테스트는 전부 통과한다 — 그래서 여기서
	// 따로 잰다. auth 레인의 `noFollowRedirect`(3xx 를 그대로 올림)를 쓰면 gocloak 의 IsError 가
	// `StatusCode() > 399` 라 3xx 를 **성공으로 읽는다**.
	var reachedInternal int32
	internal := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		atomic.AddInt32(&reachedInternal, 1)
		w.WriteHeader(http.StatusOK)
	}))
	defer internal.Close()

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, internal.URL+"/stolen", http.StatusFound)
	}))
	defer srv.Close()

	cfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c"}.withDefaults()
	a, err := NewAdminClient(context.Background(), cfg, staticToken("t"))
	if err != nil {
		t.Fatalf("생성 자체는 성공해야 한다(주입된 토큰은 네트워크를 안 탄다): %v", err)
	}
	defer a.Close()

	if err := a.Groups.Delete(context.Background(), "gid"); err == nil {
		t.Fatal("302 는 성공으로 보고되면 안 된다 — fail-open")
	}
	if n := atomic.LoadInt32(&reachedInternal); n != 0 {
		t.Fatalf("SSRF: 주입 경로가 리다이렉트를 따라갔다(%d회)", n)
	}
}
