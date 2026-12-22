package keycloak

import (
	"slices"
	"strings"
	"unicode/utf8"

	"golang.org/x/oauth2"
)

// reservedAuthorizationParams 는 추가 파라미터가 쓸 수 없는 이름이다(소문자) — SDK 가 직접 싣는 여덟, 요청을 통째로
// 바꾸는 것(request · request_uri · response_mode), URL 에 실으면 새기만 하는 비밀(client_secret · client_assertion ·
// code_verifier)이다.
var reservedAuthorizationParams = []string{
	"response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
	"request", "request_uri", "response_mode",
	"client_secret", "client_assertion", "client_assertion_type", "code_verifier",
}

// checkedExtraParams 는 BuildAuthorizationRequestWithParams 의 extraParams 를 보고 x/oauth2 의 옵션으로 바꾼다. 쓸 수 없는
// 첫 항목에서 *ConfigError 다 — 항목마다 이름 · 예약 · 중복 · 값의 순서이고, 문구는 값을 싣지 않는다(잘못된 이름은
// 이름도). 맵의 순회는 무작위라 이름순으로 본다 — 같은 입력이 늘 같은 오류를 낸다.
//
// Keycloak 은 이름의 대소문자를 가리지 않고 비교하고(같은 이름이 두 번이면 invalid_request) Java 는 U+017F 를 S 로 접는다 —
// 그래서 이름은 ASCII 이고, 예약 · 중복은 소문자로 접어 비교한다. ASCII 만 남은 뒤의 strings.ToLower 는 로캘과 무관하다.
func checkedExtraParams(extraParams map[string]string) ([]oauth2.AuthCodeOption, error) {
	names := make([]string, 0, len(extraParams))
	for name := range extraParams {
		names = append(names, name)
	}
	slices.Sort(names)
	seen := make(map[string]bool, len(names))
	options := make([]oauth2.AuthCodeOption, 0, len(names))
	for _, name := range names {
		folded, value := strings.ToLower(name), extraParams[name]
		switch {
		case !isAuthorizationParamName(name):
			return nil, &ConfigError{Msg: "invalid extra authorization parameter name"}
		case slices.Contains(reservedAuthorizationParams, folded):
			return nil, &ConfigError{Msg: "extra authorization parameter not allowed: " + name}
		case seen[folded]:
			return nil, &ConfigError{Msg: "duplicate extra authorization parameter: " + name}
		case !utf8.ValidString(value):
			return nil, &ConfigError{Msg: "invalid value for extra authorization parameter: " + name}
		}
		seen[folded] = true
		options = append(options, oauth2.SetAuthURLParam(name, value))
	}
	return options, nil
}

// isAuthorizationParamName 은 name 이 RFC 3986 unreserved(A-Z a-z 0-9 . _ ~ -) 한 글자 이상인가다.
func isAuthorizationParamName(name string) bool {
	for i := 0; i < len(name); i++ {
		switch c := name[i]; {
		case 'a' <= c && c <= 'z', 'A' <= c && c <= 'Z', '0' <= c && c <= '9', c == '.', c == '_', c == '~', c == '-':
		default:
			return false
		}
	}
	return name != ""
}
