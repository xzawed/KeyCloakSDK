package keycloak

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
)

// BuildAuthorizationRequestWithParams 의 규칙 — 등록부 audit-1218-extensibility 의 첫 조각. redirectURI 를 먼저(오늘과
// 같은 검사), 그다음 항목마다 이름 · 예약 · 중복 · 값의 순서로 보고, 전부 아무것도 만들기 전이다. 문구는 정확히 아래 넷이다.
const wantExtraName = "invalid extra authorization parameter name"

func wantExtraReserved(name string) string {
	return "extra authorization parameter not allowed: " + name
}
func wantExtraDuplicate(name string) string {
	return "duplicate extra authorization parameter: " + name
}
func wantExtraValue(name string) string {
	return "invalid value for extra authorization parameter: " + name
}

const extraRedirect = "https://app/cb"

// extraParamsClient 는 요청을 세는 서버를 가리키는 클라이언트다 — 어느 시험도 요청을 내면 안 된다(정리 때 단언).
func extraParamsClient(t *testing.T) *AuthClient {
	t.Helper()
	var hits atomic.Int64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		hits.Add(1)
		w.WriteHeader(http.StatusNotFound)
	}))
	c, err := New(Config{ServerURL: srv.URL, Realm: "demo", ClientID: "app"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = c.Close()
		srv.Close()
		if n := hits.Load(); n != 0 {
			t.Errorf("building an authorization request sent %d request(s)", n)
		}
	})
	return c.Auth
}

// rawPairs 는 URL 의 쿼리를 날것으로 나눠 푼다 — url.Values 는 같은 이름을 접어 중복을 순서 없이 보인다.
func rawPairs(t *testing.T, rawURL string) [][2]string {
	t.Helper()
	_, query, found := strings.Cut(rawURL, "?")
	if !found {
		t.Fatalf("no query in %s", rawURL)
	}
	var out [][2]string
	for _, pair := range strings.Split(query, "&") {
		k, v, eq := strings.Cut(pair, "=")
		if !eq {
			t.Fatalf("a pair without '=' in %s: %q", rawURL, pair)
		}
		name, err := url.QueryUnescape(k)
		if err != nil {
			t.Fatal(err)
		}
		value, err := url.QueryUnescape(v)
		if err != nil {
			t.Fatal(err)
		}
		out = append(out, [2]string{name, value})
	}
	return out
}

var sdkAuthorizationParams = []string{
	"response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
}

// requireExtras 는 URL 에 SDK 의 여덟 파라미터가 한 번씩 SDK 의 값으로, extras 가 준 값 그대로 있고, 그 밖에 아무것도
// 없으며, 대소문자를 무시해 같은 이름이 둘 없음을 단언한다.
func requireExtras(t *testing.T, ar AuthorizationRequest, extras map[string]string) {
	t.Helper()
	got := map[string]string{}
	folded := map[string]bool{}
	for _, p := range rawPairs(t, ar.URL) {
		if key := strings.ToLower(p[0]); folded[key] {
			t.Errorf("%q is on the URL twice ignoring case: %s", p[0], ar.URL)
		} else {
			folded[key] = true
		}
		got[p[0]] = p[1]
	}
	want := map[string]string{
		"response_type": "code", "client_id": "app", "redirect_uri": extraRedirect, "scope": "openid",
		"state": ar.State, "nonce": ar.Nonce, "code_challenge_method": "S256", "code_challenge": got["code_challenge"],
	}
	if ar.State == "" || ar.Nonce == "" || ar.CodeVerifier == "" || got["code_challenge"] == "" {
		t.Errorf("state, nonce, verifier and challenge must be set: %s", ar.URL)
	}
	for k, v := range extras {
		want[k] = v
	}
	if len(got) != len(want) {
		t.Errorf("%d parameters on the URL, want %d: %s", len(got), len(want), ar.URL)
	}
	for k, v := range want {
		if g, ok := got[k]; !ok || g != v {
			t.Errorf("%s = %q (present %v), want %q", k, g, ok, v)
		}
	}
}

func TestExtraAuthorizationParamsAreCarriedExactly(t *testing.T) {
	a := extraParamsClient(t)
	cases := []struct{ name, value string }{
		{"login_hint", "김 철수+a@ex.com"},
		{"prompt", "login"},
		{"kc_idp_hint", "google"},
		{"max_age", "0"},
		{"claims", `{"id_token":{"acr":null}}`},
		{"ui_locales", "ko en"},
		{"acr_values", ""},
		{"kc_action", "&state=x#f%41"},
		{"Az09._~-", "every name character"},
		{"astral", string(rune(0x1f600)) + "\r\n\x00"},
	}
	all := map[string]string{}
	for _, c := range cases {
		all[c.name] = c.value
		t.Run(c.name, func(t *testing.T) {
			extras := map[string]string{c.name: c.value}
			ar, err := a.BuildAuthorizationRequestWithParams(extraRedirect, extras)
			if err != nil {
				t.Fatalf("refused: %v", err)
			}
			requireExtras(t, ar, extras)
		})
	}
	ar, err := a.BuildAuthorizationRequestWithParams(extraRedirect, all)
	if err != nil {
		t.Fatalf("all together refused: %v", err)
	}
	requireExtras(t, ar, all)
	if !strings.Contains(ar.URL, "acr_values=&") {
		t.Errorf("an empty value must be sent as name=: %s", ar.URL)
	}
}

// extras 가 없으면(nil · 빈 맵) 파라미터는 BuildAuthorizationRequest 가 싣는 것과 정확히 같다.
func TestExtraAuthorizationParamsNoneIsTodaysURL(t *testing.T) {
	a := extraParamsClient(t)
	plain, err := a.BuildAuthorizationRequest(extraRedirect)
	if err != nil {
		t.Fatal(err)
	}
	requireExtras(t, plain, nil)
	for _, none := range []map[string]string{nil, {}} {
		ar, err := a.BuildAuthorizationRequestWithParams(extraRedirect, none)
		if err != nil {
			t.Fatal(err)
		}
		requireExtras(t, ar, nil)
		if got := len(rawPairs(t, ar.URL)); got != len(sdkAuthorizationParams) {
			t.Errorf("%d parameters, want %d: %s", got, len(sdkAuthorizationParams), ar.URL)
		}
	}
}

// requireExtrasRefused 는 정확히 want 문구의 *ConfigError 이고 아무것도 만들지 않았음(영값)을 단언한다.
func requireExtrasRefused(t *testing.T, a *AuthClient, redirectURI string, extras map[string]string, want string) error {
	t.Helper()
	ar, err := a.BuildAuthorizationRequestWithParams(redirectURI, extras)
	var ce *ConfigError
	if !errors.As(err, &ce) {
		t.Fatalf("%q: want *ConfigError %q, got %T: %v (URL %s)", extras, want, err, err, ar.URL)
	}
	if ce.Msg != want {
		t.Fatalf("%q: Msg = %q, want %q", extras, ce.Msg, want)
	}
	if ar != (AuthorizationRequest{}) {
		t.Fatalf("%q: a refused call must build nothing, got %+v", extras, ar)
	}
	if cause := errors.Unwrap(err); cause != nil {
		t.Fatalf("%q: the refusal must have no cause, got %v", extras, cause)
	}
	return err
}

func TestExtraAuthorizationParamsRefused(t *testing.T) {
	a := extraParamsClient(t)
	reserved := []string{
		"response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge",
		"code_challenge_method", "request", "request_uri", "response_mode", "client_secret", "client_assertion",
		"client_assertion_type", "code_verifier",
		"Client_Id", "CLIENT_ID", "STATE", "Redirect_Uri",
	}
	for _, name := range reserved {
		t.Run("reserved/"+name, func(t *testing.T) {
			requireExtrasRefused(t, a, extraRedirect, map[string]string{name: "x"}, wantExtraReserved(name))
		})
	}
	longS := string(rune(0x17f)) // U+017F — Java 는 이것을 S 로 접는다
	for _, name := range []string{
		"", "a b", "a=b", "a&b", longS + "tate", "state\n", "login_hint\n", "login_hint%00", "login_hint\x00", "a+b", "a/b", "prompt\xff",
	} {
		t.Run(fmt.Sprintf("name/%q", name), func(t *testing.T) {
			requireExtrasRefused(t, a, extraRedirect, map[string]string{name: "x"}, wantExtraName)
		})
	}
	for _, value := range []string{"\xff", "a\xc3", "\xed\xa0\x80"} {
		t.Run(fmt.Sprintf("value/%q", value), func(t *testing.T) {
			requireExtrasRefused(t, a, extraRedirect, map[string]string{"login_hint": value}, wantExtraValue("login_hint"))
		})
	}
	t.Run("duplicate", func(t *testing.T) {
		requireExtrasRefused(t, a, extraRedirect, map[string]string{"prompt": "login", "PROMPT": "none"}, wantExtraDuplicate("prompt"))
	})
}

// 순서 — redirect_uri 가 먼저이고, 항목 안에서는 이름 · 예약 · 중복 · 값의 차례다.
func TestExtraAuthorizationParamsOrderOfChecks(t *testing.T) {
	a := extraParamsClient(t)
	requireExtrasRefused(t, a, "cb", map[string]string{"state": "x"}, wantRedirectR1)
	requireExtrasRefused(t, a, "https://app/cb#f", map[string]string{"a b": "x"}, wantRedirectR2)
	requireExtrasRefused(t, a, extraRedirect, map[string]string{"a b": "\xff"}, wantExtraName)
	requireExtrasRefused(t, a, extraRedirect, map[string]string{"state": "\xff"}, wantExtraReserved("state"))
	requireExtrasRefused(t, a, extraRedirect, map[string]string{"PROMPT": "x", "prompt": "\xff"}, wantExtraDuplicate("prompt"))
}

// 맵의 순회 순서는 무작위다 — 항목은 이름순(바이트)으로 보아 같은 잘못된 입력이 늘 같은 오류를 낸다.
func TestExtraAuthorizationParamsRefusalIsDeterministic(t *testing.T) {
	a := extraParamsClient(t)
	bad := map[string]string{"zz": "\xff", "state": "x", "scope": "x", "ui_locales": "ko", "UI_LOCALES": "en", "nonce": "x"}
	for i := 0; i < 100; i++ {
		requireExtrasRefused(t, a, extraRedirect, bad, wantExtraReserved("nonce"))
	}
}

// 거부는 값을 어디에도 싣지 않는다 — 문구 · fmt 의 모든 꼴 · 원인 사슬(requireExtrasRefused 가 원인 없음을 본다).
func TestExtraAuthorizationParamsRefusalNeverQuotesTheValue(t *testing.T) {
	a := extraParamsClient(t)
	const canary = "s3cr3t-CANARY-7d1f"
	for name, want := range map[string]string{
		"login_hint":    wantExtraValue("login_hint"),
		"client_secret": wantExtraReserved("client_secret"),
		"bad name":      wantExtraName,
		"login_hint=x":  wantExtraName,
	} {
		err := requireExtrasRefused(t, a, extraRedirect, map[string]string{name: canary + "\xff"}, want)
		if shown := fmt.Sprintf("%v %+v %#v %q", err, err, err, err); strings.Contains(shown, "CANARY") {
			t.Errorf("%q: the refusal quotes the value: %s", name, shown)
		}
	}
}
