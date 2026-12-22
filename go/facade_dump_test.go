package keycloak

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"log/slog"
	"maps"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"slices"
	"sort"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode"
	"unsafe"

	jose "github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
	"golang.org/x/sync/singleflight"
)

// 바닥 계약(기본 문자열/디버그 표현이 비밀을 찍지 않는다)을 **값 타입 목록이 아니라 도달 가능한
// 객체 전부**에 건다. `masking_test.go` 는 손으로 고른 값 타입 셋(TokenSet·Config·AuthorizationRequest)을
// 재는데, 실측(2026-09-26)으로 그 밖의 **파사드**가 새고 있었다:
//
//	*Client · *AuthClient        %v %+v %#v %s %q → 클라이언트 시크릿 원문
//	NewClientCredentialsTokenProvider 의 반환값 → 캐시된 액세스 토큰 원문(모든 동사)
//	*AdminClient                 %s %q           → 캐시된 액세스 토큰 원문
//
// 원인: 비공개 필드는 fmt 가 메서드를 못 불러 `Config.String()` 을 건너뛰고 필드를 직접 찍는다.
//
// ⚠️ **새 자리를 스스로 찾는 것이 이 테스트의 요점이다**(등록부 `guard-detection-surface-hand-narrowed`).
// 검사 대상은 손 목록이 아니라 (1) 공개 API 로 만든 뿌리에서 리플렉션으로 **닿는 이 패키지의 타입 전부**이고,
// (2) 이 패키지 소스를 파싱해 얻은 **구조체 타입 전수**가 그 걷기에 걸렸는지를 대조한다 — 새 타입은
// 걷기에 닿거나 아래 면제 표에 이유와 함께 적혀야 통과한다.
//
// (3) 비밀 이름 필드가 **빈 값으로만** 닿으면 실패한다(등록부 `facade-dump-reached-empty-secret-field`). 렌더는 뿌리가
// 카나리아로 채운 인스턴스만 증명하므로, 아무 뿌리도 안 채우는 새 비밀 필드는 빈 값으로 닿아 공허하게 통과했다. 걷기가
// 이 패키지 구조체의 필드 중 이름이 비밀 낱말(dumpSecretWordSet)인 것마다 「닿은 인스턴스 하나라도 비어 있지 않았나」를
// 남기고, 끝까지 비어 있던 필드는 카나리아로 채우는 뿌리를 더하거나 dumpEmptySecretExempt 에 이유와 함께 적어야 한다.
//
// ⚠️ 한계: 카나리아는 뿌리를 만드는 호출이 흘려 넣은 비밀뿐이다. 새 타입이 이 뿌리들이 안 밟는 경로로
// 비밀을 받으면 그 비밀은 여기 없다 — 그때는 그 경로를 뿌리에 더한다. (3) 은 이름과 빈 값만 본다 — 비밀 이름 필드가
// 비어 있지 않은 자리표시자(`"x"` · `"***"`)를 쥐면 통과하고, 평범한 이름(`data` · `blob`)의 필드나 인코딩된(base64 등)
// 비밀은 이름으로도 카나리아로도 못 잡는다.

const (
	dumpCanarySecret  = "CANARY-DUMP-CLIENT-SECRET"
	dumpCanaryAccess  = "CANARY-DUMP-ACCESS-TOKEN"
	dumpCanaryRefresh = "CANARY-DUMP-REFRESH-TOKEN"
	dumpCanaryID      = "CANARY-DUMP-ID-TOKEN"
	dumpCanaryGarbage = "CANARY-DUMP-GARBAGE-TOKEN"
)

// fmt 가 받는 동사 전부 — 바닥(%v %+v %#v %s %q)만 재면 `%d` 류가 String() 을 건너뛰고 필드를 찍는 것을 못 본다
// (실측 2026-11-17: 값·포인터 Config · TokenSet · AuthorizationRequest 가 b c d e g o t U 에서 85건 — 등록부
// `go-nonstring-verb-bypasses-stringer`). 너비·플래그 둘은 fmt 가 그 꼴을 메서드에 그대로 넘기는지 본다.
// ⚠️ 뺀 둘: `%T` 는 타입 이름만 찍는다. `%p` 는 fmt 가 메서드(Format·String)보다 **먼저** 처리하고, 값 타입이면
// 메서드를 끈 오류 꼴(`%!p(…)`)로 필드를 그대로 찍는다 — 어떤 메서드로도 못 막는다(go vet printf 가 그 호출을 경고한다).
var dumpVerbs = []string{
	"%v", "%+v", "%#v", "%s", "%q", "%x", "%X",
	"%d", "%b", "%o", "%O", "%c", "%U", "%e", "%E", "%f", "%F", "%g", "%G", "%t",
	"%-40d", "%+#v",
}

// 걷기에 안 닿아도 되는 구조체 타입과 그 이유. **이유 없는 면제는 넣지 않는다.**
var dumpWalkExempt = map[string]string{
	"wireScrubTransport": "*http.Client.Transport·resty 안에만 산다 — 걷기는 외부 타입(http.Client) 안으로 내려가지 않는다. " +
		"필드는 하위 RoundTripper 하나뿐이고 비밀을 쥐지 않는다(cause.go)",
	"wireScrubBody": "응답 본문(http.Response.Body)을 감싸 읽는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 원래 본문 · 그 요청의 ctx · belowHTTPSlot 뿐이고 본문 바이트를 쥐지 않는다(cause.go)",
	"belowHTTPSlot": "SDK 호출 하나의 ctx 값으로만 산다(withBelowHTTP) — 파사드가 쥐지 않는다. 필드는 그 호출의 요청이 만난 " +
		"첫 오류 하나(정화된 전송 오류 또는 ctx 의 오류 — 그 오류는 응답 바이트를 인용하지 않는다)와 도착 기록(sent · arrived · cut " +
		"불리언 셋 · 마지막 응답의 상태 코드 정수), 그리고 그랜트의 마지막 토큰 응답에 한해 본문 바이트다. 그 바이트는 " +
		"내부 RetrieveError.Body 에 닿고 grantFailed 가 그것을 버린다 — 밖에 나가는 것은 oauthErrorCode 가 통과시킨 코드뿐이다(cause.go)",
	"arrivalBody": "표시된 SDK 호출의 응답 본문(http.Response.Body)을 가장 바깥에서 감싸 읽는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 감싼 본문 · belowHTTPSlot 뿐이고 본문 바이트를 쥐지 않는다(cause.go)",
	"cappedBody": "토큰 응답 본문을 감싸 상한까지 읽는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 원래 본문·상한 판정 플래그·센 바이트 수·끝 오류뿐이고 본문 바이트를 쥐지 않는다(tokencap.go)",
	"utf8Body": "2xx 토큰 응답 본문을 감싸 UTF-8 · 서로게이트 · 반복 이름을 보는 동안만 산다 — 파사드가 쥐지 않는다. 쥐는 본문 " +
		"바이트는 읽기 하나가 자른 문자의 앞 조각(최대 3 바이트)뿐이고, 반복 이름 스캔(memberScan)은 그 바이트를 쌓지 않는다(tokencap.go)",
	"memberScan": "utf8Body 안에서만 산다 — 같은 멤버 이름을 두 번 적은 JSON 인지 읽기마다 따라간다. 필드는 파이프 쓰기 끝 · " +
		"끝 신호 채널 · 판정 불리언 · 한 번만 닫는 장치뿐이고 본문 바이트를 쌓지 않는다(tokencap.go)",
	"surrogateScan": "utf8Body 안에서만 산다 — 짝 없는 서로게이트 이스케이프를 읽기마다 따라가는 상태 기계다. 필드는 상태 · " +
		"읽은 16진 자릿수 · 그 값(최대 0xFFFF) · 판정 불리언뿐이고 본문 바이트를 쥐지 않는다(tokencap.go)",
	"bodyRefusal": "토큰 요청 하나의 ctx 값으로만 산다(withStrictBody) — 파사드가 쥐지 않는다. 필드는 그 요청의 본문을 거부한 " +
		"SDK 센티넬 오류 하나뿐이고 응답 바이트를 인용하지 않는다(tokencap.go)",
	"adminBodyTransport": "*http.Client.Transport·resty 안에만 산다(wireScrubTransport 를 감싼다) — 걷기는 외부 타입(http.Client) 안으로 " +
		"내려가지 않는다. 필드는 하위 RoundTripper 하나뿐이고 비밀을 쥐지 않는다(adminbody.go)",
	"endedBody": "admin 응답 본문을 감싸 읽는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 원래 본문 하나뿐이고 본문 바이트를 쥐지 않는다(adminbody.go)",
	"failedRead": "admin 오류 본문의 읽기 오류를 resty 에 건네는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 그 오류 하나뿐이다(전송층이 정화한 오류 · 토큰 상한의 SDK 오류 — adminbody.go)",
	"loginBody": "admin 로그인 하나의 ctx 값으로만 산다(withLoginBody) — 파사드가 쥐지 않는다. 필드는 그 로그인의 마지막 응답이 " +
		"OAuth `error` 를 실은 2xx 였을 때의 기록(loginErrorBody) 포인터 하나뿐이다(adminbody.go)",
	"loginErrorBody": "loginBody 안에서만 산다 — 상태 코드 · 2xx 본문의 `error` 값 · gocloak 이 오류 상태의 본문으로 짓는 메시지" +
		"(error · errorMessage · error_description)를 쥔다. IdP 가 쓴 글자라 비밀의 되울림일 수 있다 — loginRefused 가 " +
		"oauthErrorCode 를 거쳐서만 읽고, 그것이 내준 조각 말고는 오류에 옮기지 않는다(cause.go · adminbody.go)",
	"gunzipBody": "net/http 가 풀지 않은 gzip 응답 본문을 감싸 푸는 동안만 산다 — 파사드가 쥐지 않는다. " +
		"필드는 원래 본문과 gzip 리더뿐이고 본문을 쌓지 않는다(tokencap.go)",
	"jwksFlight": "JWKS 조회가 비행 중인 동안만 jwksState.flight 에 산다 — 뿌리를 만든 뒤에는 nil 이라 걷기가 못 닿는다. " +
		"필드는 끝 신호 채널과 조회 오류(JWKS 응답 바이트를 인용하지 않는 SDK·정화된 전송 오류)뿐이다(jwt.go)",
	"createdSlot": "파사드 create 하나의 ctx 값으로만 산다(created) — 파사드가 쥐지 않는다. " +
		"필드는 그 create 의 2xx 를 적은 createdAnswer 하나뿐이다(admincreate.go)",
	"createdAnswer": "createdSlot 안에서만 산다 — 파사드가 쥐지 않는다. 필드는 2xx 의 Location 값과 그 요청의 URL 뿐이고 " +
		"토큰 · 비밀을 싣지 않는다(bearer 는 머리에 있다 — admincreate.go)",
}

// 가짜 IdP — 토큰·introspect·JWKS·실패 realm·admin 404 를 한 서버가 낸다.
func newDumpIdP(t *testing.T, key *rsa.PrivateKey) *httptest.Server {
	t.Helper()
	mux := http.NewServeMux()
	base := "/realms/r/protocol/openid-connect"
	mux.HandleFunc(base+"/token", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprintf(w, `{"access_token":%q,"token_type":"Bearer","expires_in":300,"refresh_token":%q,"id_token":%q}`,
			dumpCanaryAccess, dumpCanaryRefresh, dumpCanaryID)
	})
	mux.HandleFunc(base+"/token/introspect", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"active":true,"username":"svc","client_id":"c","sub":"u1"}`))
	})
	mux.HandleFunc(base+"/certs", func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(jose.JSONWebKeySet{Keys: []jose.JSONWebKey{
			{Key: &key.PublicKey, KeyID: "k1", Algorithm: "RS256", Use: "sig"},
		}})
	})
	mux.HandleFunc("/realms/bad/protocol/openid-connect/token", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusUnauthorized)
		_, _ = w.Write([]byte(`{"error":"invalid_client"}`))
	})
	mux.HandleFunc("/admin/realms/r/users/missing", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	})
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	return srv
}

type dumpRoot struct {
	name string
	v    any
}

// 공개 API 로 뿌리를 만들고, 그 과정이 흘려 넣은 비밀 전부를 카나리아로 돌려준다.
func dumpRoots(t *testing.T) ([]dumpRoot, []string) {
	t.Helper()
	ctx := context.Background()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	srv := newDumpIdP(t, key)
	cfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientSecret: dumpCanarySecret}

	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = c.Close() })
	// 기본 경로의 admin — 내부에서 만든 provider 가 토큰을 캐시한 뒤라야 그 캐시가 걷기에 걸린다.
	def, err := c.Admin(ctx)
	if err != nil {
		t.Fatalf("admin: %v", err)
	}
	ts, err := c.Auth.ClientCredentialsToken(ctx)
	if err != nil {
		t.Fatalf("client credentials: %v", err)
	}
	ar, err := c.Auth.BuildAuthorizationRequest("https://app/cb")
	if err != nil {
		t.Fatalf("authorization request: %v", err)
	}
	// ⚠️ 카나리아가 실제로 흘러 들어갔는가 — 안 흘렀으면 아래 누출 검사는 없는 것을 찾으며 통과한다.
	if tok, _ := def.tp.Token(ctx); tok != dumpCanaryAccess ||
		ts.AccessToken != dumpCanaryAccess || ts.RefreshToken != dumpCanaryRefresh || ts.IDToken != dumpCanaryID ||
		ar.CodeVerifier == "" {
		t.Fatalf("카나리아가 뿌리에 안 흘렀다 — 가짜 IdP 응답이나 매핑이 바뀌었다(provider %q, TokenSet %+v)", tok, *ts)
	}
	ir, err := c.Auth.Introspect(ctx, dumpCanaryAccess)
	if err != nil {
		t.Fatalf("introspect: %v", err)
	}
	sig, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.RS256, Key: key},
		(&jose.SignerOptions{}).WithType("JWT").WithHeader("kid", "k1"))
	if err != nil {
		t.Fatal(err)
	}
	// An access token: typ "Bearer" (Validate accepts only Bearer or DPoP).
	raw, err := jwt.Signed(sig).Claims(jwt.Claims{
		Issuer: srv.URL + "/realms/r", Subject: "u1", Audience: jwt.Audience{"c"},
		Expiry: jwt.NewNumericDate(time.Now().Add(time.Minute)), IssuedAt: jwt.NewNumericDate(time.Now()),
	}).Claims(map[string]any{"typ": "Bearer"}).Serialize()
	if err != nil {
		t.Fatal(err)
	}
	vt, err := c.Auth.Validate(ctx, raw)
	if err != nil {
		t.Fatalf("validate: %v", err)
	}

	// 주입 경로 — 소비자가 직접 만드는 provider 와 admin.
	prov := NewClientCredentialsTokenProvider(func(context.Context) (*TokenSet, error) {
		return &TokenSet{AccessToken: dumpCanaryAccess, RefreshToken: dumpCanaryRefresh, ExpiresIn: 300}, nil
	}, 0)
	injected, err := NewAdminClient(ctx, cfg, prov)
	if err != nil {
		t.Fatalf("injected admin: %v", err)
	}

	// 다른 realm 의 뷰 — 같은 provider(캐시된 토큰)를 쥔 자원 넷에 닿는다.
	view, err := def.ForRealm("other")
	if err != nil {
		t.Fatalf("for realm: %v", err)
	}

	// 오류 타입 — 실제 실패 호출에서 얻는다(원인 사슬이 요청 본문의 비밀을 쥔다).
	bad, err := New(Config{ServerURL: srv.URL, Realm: "bad", ClientID: "c", ClientSecret: dumpCanarySecret})
	if err != nil {
		t.Fatal(err)
	}
	_, authErr := bad.Auth.ClientCredentialsToken(ctx)
	_, valErr := c.Auth.Validate(ctx, dumpCanaryGarbage)
	_, adminErr := injected.Users.Get(ctx, "missing")
	down, err := New(Config{ServerURL: "http://127.0.0.1:1", Realm: "r", ClientID: "c", ClientSecret: dumpCanarySecret})
	if err != nil {
		t.Fatal(err)
	}
	// 닿지 않는 IdP 는 모든 인증 레인에서 TransportError 다(#935 — 그랜트도, 예전에는 AuthError 였다). 뿌리는 introspect 의 것을 쓴다.
	_, transportErr := down.Auth.Introspect(ctx, dumpCanaryAccess)
	_, cfgErr := New(Config{})
	// tls_client_auth 모드의 클라이언트 — Config.ClientAuthentication 이 쥐는 TLSClientAuth 를 걷기에 닿게 한다(비밀은 없다).
	tlsc, err := New(Config{ServerURL: srv.URL, Realm: "r", ClientID: "c", ClientAuthentication: TLSClientAuth{}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = tlsc.Close() })
	// private_key_jwt 모드 — 설정 값(PEM 을 쥔 PrivateKeyJWT)과 그것으로 만든 클라이언트(파싱한 키 assertionKey 만 쥔다)를
	// 걷기에 닿게 한다. PEM 본문 한 줄이 카나리아다(어느 렌더에도 나오면 안 된다).
	pkPEM := pkjwtPEM(t, "rsa2048.pem")
	pkCfg := Config{ServerURL: srv.URL, Realm: "r", ClientID: "c",
		ClientAuthentication: PrivateKeyJWT{PrivateKeyPEM: pkPEM, Algorithm: "RS256", KeyID: "dump-kid"}}
	pkc, err := New(pkCfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = pkc.Close() })
	for name, e := range map[string]error{"auth": authErr, "validation": valErr, "admin": adminErr, "transport": transportErr, "config": cfgErr} {
		if e == nil {
			t.Fatalf("%s 오류 뿌리를 못 만들었다 — 가짜 IdP 가 실패를 안 냈다", name)
		}
	}

	roots := []dumpRoot{
		{"New", c}, {"ClientCredentialsToken", ts}, {"BuildAuthorizationRequest", ar},
		{"Introspect", ir}, {"Validate", vt}, {"NewClientCredentialsTokenProvider", prov},
		{"NewAdminClient", injected}, {"ForRealm", view}, {"AuthError", authErr}, {"TokenValidationError", valErr},
		{"AdminError", adminErr}, {"TransportError", transportErr}, {"ConfigError", cfgErr},
		{"New(TLSClientAuth)", tlsc}, {"Config(PrivateKeyJWT)", pkCfg}, {"New(PrivateKeyJWT)", pkc},
	}
	canaries := []string{dumpCanarySecret, dumpCanaryAccess, dumpCanaryRefresh, dumpCanaryID,
		dumpCanaryGarbage, ar.CodeVerifier, raw, pkjwtCanary(t, pkPEM)}
	return roots, canaries
}

var dumpOwnPkg = reflect.TypeOf(Config{}).PkgPath()

func dumpIsOwn(t reflect.Type) bool { return t.PkgPath() == dumpOwnPkg && t.Name() != "" }

var dumpLockTypes = map[reflect.Type]bool{
	reflect.TypeOf(sync.Mutex{}): true, reflect.TypeOf(sync.RWMutex{}): true,
	reflect.TypeOf(singleflight.Group{}): true,
}

// 잠금을 품은 타입의 **값**은 `go vet`(copylocks)이 복사를 막으므로 소비자가 쥘 수 없다 — 포인터만 잰다.
func dumpHoldsLock(t reflect.Type) bool {
	if dumpLockTypes[t] {
		return true
	}
	if t.Kind() != reflect.Struct {
		return false
	}
	for i := 0; i < t.NumField(); i++ {
		if dumpHoldsLock(t.Field(i).Type) {
			return true
		}
	}
	return false
}

type dumpWalker struct {
	t        *testing.T
	canaries []string
	seen     map[uintptr]bool
	types    map[string]bool
	// found 가 있으면 타입마다 처음 닿은 값을 남긴다 — hostile_path_matrix_test.go 가 그 타입의 메서드
	// 집합과 수신자를 이 걷기에서 얻는다(두 번째 걷기를 두면 둘이 갈라진다).
	found map[string]reflect.Value
	// secrets 가 있으면 이 패키지 구조체의 비밀 이름 필드(dumpSecretNamed)마다 「닿은 인스턴스 하나라도 비어 있지 않은
	// 값을 쥐었나」를 남긴다 — 키는 `타입.필드`. 행렬(hpWalk)은 이것을 켜지 않는다 — 그 걷기와 출력은 그대로다.
	secrets map[string]bool
}

// dumpSecretWordSet 은 비밀 이름의 낱말이다(등록부 facade-dump-reached-empty-secret-field 의 규칙 1).
var dumpSecretWordSet = map[string]bool{
	"secret": true, "password": true, "passwd": true, "passphrase": true, "token": true,
	"credential": true, "verifier": true, "private": true, "key": true, "bearer": true,
}

// 빈 값으로만 닿아도 되는 비밀 이름 필드(`타입.필드`)와 그 이유. **이유 없는 면제는 넣지 않는다.** 더는 「닿았고 빈
// 값뿐」이 아닌 항목(이제 비어 있지 않게 닿거나, 닿지 않거나, 선언이 없다)은 낡은 면제로 실패한다.
var dumpEmptySecretExempt = map[string]string{}

// dumpSecretWords 는 필드 이름을 낱말로 가른다 — 낙타 표기 경계(약어 묶음은 다음 대문자 낱말 앞에서 끝난다: `IDToken` →
// id · token)와 `_` `-` `$` `.`. 낱말마다 소문자로 바꾸고 끝의 s 하나를 뗀다.
func dumpSecretWords(name string) []string {
	var words []string
	var cur []rune
	flush := func() {
		if len(cur) > 0 {
			words = append(words, strings.TrimSuffix(strings.ToLower(string(cur)), "s"))
			cur = nil
		}
	}
	rs := []rune(name)
	for i, r := range rs {
		if r == '_' || r == '-' || r == '$' || r == '.' {
			flush()
			continue
		}
		if i > 0 && unicode.IsUpper(r) {
			prev := rs[i-1]
			nextLower := i+1 < len(rs) && unicode.IsLower(rs[i+1])
			if unicode.IsLower(prev) || unicode.IsDigit(prev) || (unicode.IsUpper(prev) && nextLower) {
				flush()
			}
		}
		cur = append(cur, r)
	}
	flush()
	return words
}

// dumpSecretNamed — 낱말 하나라도 비밀 낱말이면 비밀 이름이다(낱말 전체만 — `keycloak` 은 `key` 가 아니다).
func dumpSecretNamed(name string) bool {
	for _, w := range dumpSecretWords(name) {
		if dumpSecretWordSet[w] {
			return true
		}
	}
	return false
}

// dumpEmpty — nil · 길이 0 인 문자열·배열·슬라이스·맵. 불리언·수·nil 아닌 그 밖의 값(구조체 포함)은 비어 있지 않다.
func dumpEmpty(v reflect.Value) bool {
	switch v.Kind() {
	case reflect.Invalid:
		return true
	case reflect.Pointer, reflect.Interface, reflect.Func, reflect.Chan, reflect.UnsafePointer:
		return v.IsNil()
	case reflect.Map, reflect.Slice:
		return v.IsNil() || v.Len() == 0
	case reflect.String, reflect.Array:
		return v.Len() == 0
	}
	return false
}

// 비공개 필드도 읽는다 — fmt 가 바로 그 필드를 찍기 때문이다.
func dumpExpose(v reflect.Value) reflect.Value {
	if v.CanInterface() || !v.CanAddr() {
		return v
	}
	return reflect.NewAt(v.Type(), unsafe.Pointer(v.UnsafeAddr())).Elem()
}

func (w *dumpWalker) visit(v reflect.Value, path string) {
	switch v.Kind() {
	case reflect.Pointer:
		if v.IsNil() || w.seen[v.Pointer()] {
			return
		}
		w.seen[v.Pointer()] = true
		if dumpIsOwn(v.Type().Elem()) {
			w.render(v, path)
		}
		w.visit(v.Elem(), path)
	case reflect.Interface:
		if !v.IsNil() {
			w.visit(v.Elem(), path)
		}
	case reflect.Struct:
		if !dumpIsOwn(v.Type()) {
			return
		}
		if !v.CanAddr() {
			cp := reflect.New(v.Type()).Elem()
			cp.Set(v)
			v = cp
		}
		if !dumpHoldsLock(v.Type()) {
			w.render(v, path+"(값)")
		}
		for i := 0; i < v.NumField(); i++ {
			name, fv := v.Type().Field(i).Name, dumpExpose(v.Field(i))
			if w.secrets != nil && dumpSecretNamed(name) {
				key := v.Type().Name() + "." + name
				w.secrets[key] = w.secrets[key] || !dumpEmpty(fv)
			}
			w.visit(fv, path+"."+name)
		}
	case reflect.Slice, reflect.Array:
		for i := 0; i < v.Len(); i++ {
			w.visit(dumpExpose(v.Index(i)), path)
		}
	case reflect.Map:
		it := v.MapRange()
		for it.Next() {
			w.visit(it.Value(), path)
		}
	}
}

func (w *dumpWalker) render(v reflect.Value, path string) {
	w.t.Helper()
	if !v.CanInterface() {
		w.t.Fatalf("%s: 값을 꺼낼 수 없다 — 걷기가 이 자리를 못 잰다(%s)", path, v.Type())
	}
	base := v.Type()
	if base.Kind() == reflect.Pointer {
		base = base.Elem()
	}
	w.types[base.Name()] = true
	if _, ok := w.found[base.Name()]; w.found != nil && !ok {
		w.found[base.Name()] = v
	}
	x := v.Interface()
	outs := map[string]string{}
	for _, verb := range dumpVerbs {
		outs[verb] = fmt.Sprintf(verb, x)
	}
	var text, js bytes.Buffer
	slog.New(slog.NewTextHandler(&text, nil)).Info("m", "v", x)
	slog.New(slog.NewJSONHandler(&js, nil)).Info("m", "v", x)
	outs["slog.Text"], outs["slog.JSON"] = text.String(), js.String()
	for how, out := range outs {
		for _, c := range w.canaries {
			if strings.Contains(out, c) {
				w.t.Errorf("%s [%s] %s: 비밀이 원문으로 찍혔다(%.24s…)", path, v.Type(), how, c)
			}
		}
	}
}

// 이 패키지 비테스트 소스의 구조체 타입 전수 — 손 목록이 아니라 트리에서 파생한다.
func dumpDeclaredStructs(t *testing.T) []string {
	t.Helper()
	files, err := filepath.Glob("*.go")
	if err != nil {
		t.Fatal(err)
	}
	fset := token.NewFileSet()
	var out []string
	for _, f := range files {
		if strings.HasSuffix(f, "_test.go") {
			continue
		}
		af, err := parser.ParseFile(fset, f, nil, 0)
		if err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		for _, d := range af.Decls {
			gd, ok := d.(*ast.GenDecl)
			if !ok || gd.Tok != token.TYPE {
				continue
			}
			for _, s := range gd.Specs {
				ts := s.(*ast.TypeSpec)
				if _, ok := ts.Type.(*ast.StructType); ok {
					out = append(out, ts.Name.Name)
				}
			}
		}
	}
	sort.Strings(out)
	return out
}

func TestReachableObjectsDoNotRenderSecrets(t *testing.T) {
	roots, canaries := dumpRoots(t)
	w := &dumpWalker{t: t, canaries: canaries, seen: map[uintptr]bool{}, types: map[string]bool{},
		secrets: map[string]bool{}}
	for _, r := range roots {
		w.visit(reflect.ValueOf(r.v), r.name)
	}

	// (3) 비밀 이름 필드가 빈 값으로만 닿았는가 — 그 필드의 렌더는 아무것도 증명하지 않는다.
	if len(w.secrets) == 0 {
		t.Fatal("비밀 이름 필드를 하나도 못 만났다 — 기록이 공허하다")
	}
	keys := slices.Sorted(maps.Keys(w.secrets))
	t.Logf("비밀 이름 필드 %d: %v", len(keys), keys)
	var onlyEmpty []string
	for _, key := range keys {
		if _, exempt := dumpEmptySecretExempt[key]; !w.secrets[key] && !exempt {
			onlyEmpty = append(onlyEmpty, key+": secret-named but every reached instance holds an empty value — "+
				"fill it from a root with a canary, or exempt it with a reason")
		}
	}
	if len(onlyEmpty) > 0 {
		t.Errorf("비밀 이름 필드가 빈 값으로만 닿았다(%d):\n%s", len(onlyEmpty), strings.Join(onlyEmpty, "\n"))
	}
	for key, reason := range dumpEmptySecretExempt {
		if filled, reached := w.secrets[key]; !reached || filled {
			t.Errorf("dumpEmptySecretExempt[%s]: 낡은 면제다 — 더는 「닿았고 빈 값뿐」이 아니다(%s)", key, reason)
		}
	}

	declared := dumpDeclaredStructs(t)
	if len(declared) == 0 {
		t.Fatal("구조체 선언을 하나도 못 찾았다 — 파생이 공허하다")
	}
	for _, name := range declared {
		reason, exempt := dumpWalkExempt[name]
		switch {
		case w.types[name] && exempt:
			t.Errorf("%s: 걷기에 닿는데 면제 표에도 있다 — 면제를 지워라(%s)", name, reason)
		case !w.types[name] && !exempt:
			t.Errorf("%s: 공개 API 뿌리에서 닿지 않는 구조체다 — 그 타입을 만드는 경로를 뿌리에 더하거나, 이유와 함께 면제하라", name)
		}
	}
	for name := range dumpWalkExempt {
		if !slices.Contains(declared, name) {
			t.Errorf("%s: 면제 표에 있지만 선언이 없다 — 낡은 면제다", name)
		}
	}
}

// 비밀 이름 판정(규칙 1)을 고정한다 — 낱말 경계 · 약어 묶음 · 끝 s · 낱말 전체만.
func TestDumpSecretNamedSplitsWholeWords(t *testing.T) {
	for name, want := range map[string]bool{
		"ClientSecret": true, "AccessToken": true, "IDToken": true, "TokenType": true, "CodeVerifier": true,
		"token": true, "tokens": true, "apiKey": true, "API_KEY": true, "privateKeys": true, "passwd": true,
		"x$credentials": true, "bearer-value": true, "a.passphrase": true,
		"keycloakURL": false, "Keycloak": false, "OAuthError": false, "jwksURI": false, "secretary": false,
		"tp": false, "Tokenizer": false, "monkey": false,
	} {
		if got := dumpSecretNamed(name); got != want {
			t.Errorf("dumpSecretNamed(%q) = %v, want %v (words %v)", name, got, want, dumpSecretWords(name))
		}
	}
	if got := dumpSecretWords("IDToken"); !slices.Equal(got, []string{"id", "token"}) {
		t.Errorf("IDToken → %v, want [id token]", got)
	}
}
