//go:build integration

package integration

// Authorization-code exchange E2E — codes and id_tokens a real Keycloak issued and signed.
//
// ExchangeCode's nonce check and id_token signature verification had only ever run against tokens a
// test minted (auth_test.go). Here browserLogin performs a real login, the code is exchanged, and the
// rejection paths run against tokens the SERVER signed. A forged RS256 id_token (a key outside the JWKS,
// matching nonce) is the one case a real server cannot mint — the unit suite pins it
// (hostile_path_matrix_test.go, W3b rows "key≠·kid=k1" and "key≠·kid=k2").

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"log/slog"
	"net/url"
	"os"
	"slices"
	"strings"
	"testing"

	"github.com/go-jose/go-jose/v4/jwt"
	keycloak "github.com/xzawed/KeyCloakSDK/go"
)

const (
	itRedirectURI   = "http://localhost/it-callback"
	itAlice         = "alice"
	itAlicePassword = "alice-password"
	msgBadNonce     = "authorization code exchange failed: unexpected nonce"
	msgBadIDToken   = "authorization code exchange failed: invalid id_token"
	msgNoIDToken    = "authorization code exchange failed: missing id_token for nonce validation"
	// The same refusal the unit suite pins as msgNotAnIDToken (jwt_test.go) — this module cannot see that test constant.
	msgNotAnIDToken = `claims: not an id_token (typ is not "ID")`
)

// itWebSecrets pairs with testdata/it-realm-realm.json: it-web (standard flow · PKCE S256 enforced ·
// audience mapper) and it-web-hs256 (its id_token is HS256-signed with the realm's HMAC key, which no
// JWKS publishes). ⚠️ it-web's audience mapper is for introspection — Keycloak 26.6 answers
// {"active": false} for an access token without aud even to the client that obtained it (python pilot).
var itWebSecrets = map[string]string{"it-web": "it-web-secret", "it-web-hs256": "it-web-hs256-secret"}

// webClient builds a client for clientID; tune (optional) adjusts the config before New.
func webClient(t *testing.T, serverURL, clientID string, tune func(*keycloak.Config)) *keycloak.Client {
	t.Helper()
	cfg := keycloak.Config{ServerURL: serverURL, Realm: "it-realm", ClientID: clientID, ClientSecret: itWebSecrets[clientID]}
	if tune != nil {
		tune(&cfg)
	}
	kc, err := keycloak.New(cfg)
	if err != nil {
		t.Fatalf("new client: %v", err)
	}
	t.Cleanup(func() { _ = kc.Close() })
	return kc
}

// authzRequest builds the authorization request through the SDK's checked entry point.
func authzRequest(t *testing.T, kc *keycloak.Client) keycloak.AuthorizationRequest {
	t.Helper()
	req, err := kc.Auth.BuildAuthorizationRequest(itRedirectURI)
	if err != nil {
		t.Fatalf("authorization request: %v", err)
	}
	return req
}

func aliceLogin(t *testing.T, kc *keycloak.Client) (keycloak.AuthorizationRequest, string) {
	t.Helper()
	req := authzRequest(t, kc)
	return req, browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
}

// stripNonce drops only the nonce parameter from the authorization URL, so the server signs an id_token
// that carries NO nonce claim.
func stripNonce(t *testing.T, req keycloak.AuthorizationRequest) keycloak.AuthorizationRequest {
	t.Helper()
	u, err := url.Parse(req.URL)
	if err != nil {
		t.Fatalf("authorization URL: %v", err)
	}
	q := u.Query()
	if !q.Has("nonce") {
		t.Fatalf("the SDK's authorization URL carries no nonce to strip: %s", req.URL)
	}
	q.Del("nonce")
	u.RawQuery = q.Encode()
	req.URL = u.String()
	return req
}

// stripOpenidScope sets the authorization URL's scope to "profile", so the request is plain OAuth2 and the
// server issues no id_token — the SDK itself always sends "openid" first.
func stripOpenidScope(t *testing.T, req keycloak.AuthorizationRequest) keycloak.AuthorizationRequest {
	t.Helper()
	u, err := url.Parse(req.URL)
	if err != nil {
		t.Fatalf("authorization URL: %v", err)
	}
	q := u.Query()
	if q.Get("scope") != "openid profile" {
		t.Fatalf("want the SDK's scope %q, got %q", "openid profile", q.Get("scope"))
	}
	q.Set("scope", "profile")
	u.RawQuery = q.Encode()
	req.URL = u.String()
	return req
}

// aliceID reads alice's user id from a source independent of the token (the admin API, as it-client),
// to compare with the id_token's sub.
func aliceID(ctx context.Context, t *testing.T, serverURL string) string {
	t.Helper()
	kc, err := keycloak.New(keycloak.Config{ServerURL: serverURL, Realm: "it-realm", ClientID: "it-client", ClientSecret: "it-secret"})
	if err != nil {
		t.Fatalf("new admin client: %v", err)
	}
	defer func() { _ = kc.Close() }()
	admin, err := kc.Admin(ctx)
	if err != nil {
		t.Fatalf("admin: %v", err)
	}
	users, err := admin.Users.Search(ctx, itAlice, 0, 10)
	if err != nil {
		t.Fatalf("search alice: %v", err)
	}
	var ids []string
	for _, u := range users {
		if u != nil && u.Username != nil && *u.Username == itAlice && u.ID != nil {
			ids = append(ids, *u.ID)
		}
	}
	if len(ids) != 1 || ids[0] == "" {
		t.Fatalf("want exactly one user %q, got ids %v", itAlice, ids)
	}
	return ids[0]
}

func requireAuthError(t *testing.T, err error, what string) *keycloak.AuthError {
	t.Helper()
	var ae *keycloak.AuthError
	if !errors.As(err, &ae) {
		t.Fatalf("%s: want *AuthError, got %T: %v", what, err, err)
	}
	return ae
}

// unverifiedPayload reads a JWT's claims WITHOUT verifying anything — only for test preconditions about
// what the server put in a token the SDK is about to refuse.
func unverifiedPayload(t *testing.T, token string) map[string]any {
	t.Helper()
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("not a JWS: %d parts", len(parts))
	}
	raw, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatalf("JWS payload: %v", err)
	}
	claims := map[string]any{}
	if err := json.Unmarshal(raw, &claims); err != nil {
		t.Fatalf("JWS payload: %v", err)
	}
	return claims
}

// audienceClaim reads a JWT aud claim, which is a string for one audience and an array for several.
func audienceClaim(v any) []string {
	switch aud := v.(type) {
	case string:
		return []string{aud}
	case []any:
		out := make([]string, 0, len(aud))
		for _, a := range aud {
			if s, ok := a.(string); ok {
				out = append(out, s)
			}
		}
		return out
	}
	return nil
}

type secret struct{ name, value string }

// requireHidden fails when any secret appears in rendered. An empty secret fails too — the check would
// be vacuous.
func requireHidden(t *testing.T, rendered, where string, secrets ...secret) {
	t.Helper()
	for _, s := range secrets {
		if s.value == "" {
			t.Fatalf("%s is empty — the leak check would be vacuous", s.name)
		}
		if strings.Contains(rendered, s.value) {
			t.Errorf("the %s leaks through %s", s.name, where)
		}
	}
}

// renderedError is every way a caller can print err: each link of the cause chain (Unwrap, including
// the multi-error form) under %v · %+v · %s · %q · %#v, plus a structured slog record of the top error.
func renderedError(err error) string {
	var b strings.Builder
	chain := []error{err}
	for len(chain) > 0 {
		e := chain[0]
		chain = chain[1:]
		if e == nil {
			continue
		}
		fmt.Fprintf(&b, "%v\n%+v\n%s\n%q\n%#v\n", e, e, e, e, e)
		switch u := e.(type) {
		case interface{ Unwrap() error }:
			chain = append(chain, u.Unwrap())
		case interface{ Unwrap() []error }:
			chain = append(chain, u.Unwrap()...)
		}
	}
	slog.New(slog.NewJSONHandler(&b, nil)).Error("code exchange failed", "err", err)
	return b.String()
}

// captureProcessOutput runs fn with the process-wide log sinks and stdout/stderr redirected, and returns
// what reached them — the SDK must not print or log what it exchanged, at any level.
func captureProcessOutput(t *testing.T, fn func()) string {
	t.Helper()
	var logs bytes.Buffer
	savedSlog, savedLogOut, savedLogFlags := slog.Default(), log.Writer(), log.Flags()
	// A non-default slog handler also takes over the log package's default logger.
	slog.SetDefault(slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug})))
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatalf("pipe: %v", err)
	}
	savedOut, savedErr := os.Stdout, os.Stderr
	os.Stdout, os.Stderr = w, w
	printed := make(chan string)
	go func() {
		all, _ := io.ReadAll(r)
		printed <- string(all)
	}()
	restore := func() {
		os.Stdout, os.Stderr = savedOut, savedErr
		slog.SetDefault(savedSlog)
		log.SetOutput(savedLogOut)
		log.SetFlags(savedLogFlags)
		_ = w.Close() // ends the reader; a second call (the deferred one) is a no-op error
	}
	defer restore() // fn may t.Fatal — the sinks must come back either way
	fn()
	restore()
	out := <-printed
	_ = r.Close()
	return logs.String() + out
}

func TestE2ECodeExchange(t *testing.T) {
	ctx := context.Background()
	serverURL := keycloakURL(t)
	kc := webClient(t, serverURL, "it-web", nil)

	t.Run("BindsTokensToTheNonceAndUser", func(t *testing.T) {
		const hint = "김 철수+a@ex.com"
		req, err := kc.Auth.BuildAuthorizationRequestWithParams(itRedirectURI, map[string]string{"login_hint": hint})
		if err != nil {
			t.Fatalf("authorization request: %v", err)
		}
		if got := prefilledUsername(t, req); got != hint {
			t.Fatalf("login_hint must pre-fill the username field: got %q, want %q", got, hint)
		}
		code := browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		alice := aliceID(ctx, t, serverURL)
		var tokens, refreshed *keycloak.TokenSet
		var afterLogout error
		// Every SDK call of the flow runs with the process output captured — none may print or log a secret.
		printed := captureProcessOutput(t, func() {
			var err error
			tokens, err = kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
			if err != nil {
				t.Fatalf("exchange: %v", err)
			}
			if tokens.AccessToken == "" || tokens.RefreshToken == "" || tokens.IDToken == "" {
				t.Fatalf("exchange must return access, refresh and id tokens: %v", tokens)
			}
			// The access-token Validate refuses the id_token: Keycloak types it "ID" (TokenUtil.TOKEN_TYPE_ID).
			var tve *keycloak.TokenValidationError
			if _, err := kc.Auth.Validate(ctx, tokens.IDToken); !errors.As(err, &tve) ||
				tve.Msg != "claims: not an access token (typ ID)" {
				t.Fatalf("Validate must refuse the server-signed id_token as not an access token, got %v", err)
			}
			// Its claims, verified the way ExchangeCode verified them: the public id_token check.
			idToken, err := kc.Auth.ValidateIDToken(ctx, tokens.IDToken)
			if err != nil {
				t.Fatalf("validate the id_token: %v", err)
			}
			if got := idToken.Claims["nonce"]; got != req.Nonce {
				t.Fatalf("id_token nonce: got %v, want the one the SDK issued", got)
			}
			if idToken.Subject != alice {
				t.Fatalf("id_token sub: got %q, want alice %q", idToken.Subject, alice)
			}
			// The public id_token check refuses the server's access token: by its typ when its aud names this client
			// (everything else about it would pass — azp is this client too), else by the audience check.
			_, err = kc.Auth.ValidateIDToken(ctx, tokens.AccessToken)
			if !errors.As(err, &tve) {
				t.Fatalf("ValidateIDToken must refuse the server's access token with a TokenValidationError, got %v", err)
			}
			if slices.Contains(audienceClaim(unverifiedPayload(t, tokens.AccessToken)["aud"]), "it-web") {
				if tve.Msg != msgNotAnIDToken {
					t.Fatalf("access token (aud names it-web): want %q, got %q", msgNotAnIDToken, tve.Msg)
				}
			} else if !strings.HasPrefix(tve.Msg, "claims: ") || !errors.Is(err, jwt.ErrInvalidAudience) {
				t.Fatalf("access token (aud without it-web): want the audience refusal, got %v", err)
			}

			// refresh: a new access token, active for the same user.
			refreshed, err = kc.Auth.Refresh(ctx, tokens.RefreshToken)
			if err != nil {
				t.Fatalf("refresh: %v", err)
			}
			if refreshed.AccessToken == "" || refreshed.AccessToken == tokens.AccessToken || refreshed.RefreshToken == "" {
				t.Fatalf("refresh must return a new access token and a refresh token: %v", refreshed)
			}
			active, err := kc.Auth.Introspect(ctx, refreshed.AccessToken)
			if err != nil {
				t.Fatalf("introspect: %v", err)
			}
			if !active.Active || active.Username != itAlice {
				t.Fatalf("introspect after refresh: want active alice, got active=%v username=%q", active.Active, active.Username)
			}

			// logout ends the session: that refresh token no longer refreshes and the access token goes inactive.
			if err := kc.Auth.Logout(ctx, refreshed.RefreshToken); err != nil {
				t.Fatalf("logout: %v", err)
			}
			_, afterLogout = kc.Auth.Refresh(ctx, refreshed.RefreshToken)
			if ae := requireAuthError(t, afterLogout, "refresh after logout"); ae.OAuthError != "invalid_grant" {
				t.Fatalf("refresh after logout: want invalid_grant, got %q (%v)", ae.OAuthError, afterLogout)
			}
			ended, err := kc.Auth.Introspect(ctx, refreshed.AccessToken)
			if err != nil {
				t.Fatalf("introspect after logout: %v", err)
			}
			if ended.Active {
				t.Fatal("introspect after logout: the access token is still active")
			}
		})
		requireHidden(t, renderedError(afterLogout)+printed, "the refused refresh's error, its cause chain or process output",
			secret{"code", code}, secret{"code_verifier", req.CodeVerifier}, secret{"client secret", itWebSecrets["it-web"]},
			secret{"access token", tokens.AccessToken}, secret{"refresh token", tokens.RefreshToken},
			secret{"id_token", tokens.IDToken}, secret{"refreshed access token", refreshed.AccessToken},
			secret{"refreshed refresh token", refreshed.RefreshToken})
	})

	t.Run("RefusesANonceTheServerDidNotSign", func(t *testing.T) {
		// 폐기된 진입점도 실서버 로그인을 한 번 거친다 — 나머지 시험은 BuildAuthorizationRequest 쪽을 탄다.
		req := kc.Auth.CreateAuthorizationRequest(itRedirectURI)
		code := browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		tokens, err := kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, "x"+req.Nonce)
		ae := requireAuthError(t, err, "wrong nonce")
		if ae.Msg != msgBadNonce || ae.OAuthError != "" { // the SDK refused, not the server
			t.Fatalf("wrong nonce: got Msg=%q OAuthError=%q", ae.Msg, ae.OAuthError)
		}
		if tokens != nil {
			t.Fatalf("a refused exchange must not hand out tokens: %v", tokens)
		}
	})

	t.Run("RefusesAnIDTokenThatCarriesNoNonce", func(t *testing.T) {
		req := stripNonce(t, authzRequest(t, kc))
		// Precondition: the server really signs without a nonce (else the refusal below measures a
		// mismatch, not an absence). An empty expectedNonce skips the id_token check by contract.
		code := browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		unchecked, err := kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, "")
		if err != nil || unchecked.IDToken == "" {
			t.Fatalf("precondition exchange: %v %v", unchecked, err)
		}
		// Verified as an id_token (ValidateIDToken) — the access-token Validate refuses an id_token (typ "ID").
		claims, err := kc.Auth.ValidateIDToken(ctx, unchecked.IDToken)
		if err != nil {
			t.Fatalf("precondition validate: %v", err)
		}
		if n, has := claims.Claims["nonce"]; has {
			t.Fatalf("precondition: the server signed a nonce (%v) although none was sent", n)
		}

		code = browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		_, err = kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		if ae := requireAuthError(t, err, "absent nonce"); ae.Msg != msgBadNonce {
			t.Fatalf("absent nonce: got Msg=%q", ae.Msg)
		}
	})

	t.Run("ReusedCodeIsRefusedWithoutLeakingIt", func(t *testing.T) {
		req, code := aliceLogin(t, kc)
		// The login itself (the callback URL carries the code) is not the SDK's leak — measure from here.
		var tokens *keycloak.TokenSet
		var reused error
		printed := captureProcessOutput(t, func() {
			var err error
			tokens, err = kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
			if err != nil {
				t.Fatalf("first exchange: %v", err)
			}
			_, reused = kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		})
		if ae := requireAuthError(t, reused, "reused code"); ae.OAuthError != "invalid_grant" {
			t.Fatalf("reused code: want invalid_grant, got %q (%v)", ae.OAuthError, reused)
		}
		requireHidden(t, renderedError(reused)+printed, "the reused-code error, its cause chain or process output",
			secret{"code", code}, secret{"code_verifier", req.CodeVerifier}, secret{"client secret", itWebSecrets["it-web"]},
			secret{"access token", tokens.AccessToken}, secret{"refresh token", tokens.RefreshToken},
			secret{"id_token", tokens.IDToken})
	})

	// The id_token's audience is the client id whatever Config.ExpectedAudience says (OIDC Core §2 and
	// §3.1.3.7: aud MUST contain the client_id). ExpectedAudience is the access-token audience of a resource
	// server, so a consumer who sets it still exchanges a code with a nonce — and Validate still uses it.
	t.Run("AcceptsItsIDTokenUnderAnExpectedAudienceOverride", func(t *testing.T) {
		other := webClient(t, serverURL, "it-web", func(c *keycloak.Config) { c.ExpectedAudience = "not-it-web" })
		req, code := aliceLogin(t, other)
		tokens, err := other.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		if err != nil {
			t.Fatalf("exchange with the nonce under ExpectedAudience=not-it-web: %v", err)
		}
		// Precondition: the server signed the id_token for it-web and not for the override — else the pass
		// above would not show that the id_token was checked against the client id.
		if aud := audienceClaim(unverifiedPayload(t, tokens.IDToken)["aud"]); !slices.Contains(aud, "it-web") ||
			slices.Contains(aud, "not-it-web") {
			t.Fatalf("precondition: id_token aud = %v, want it-web and not the override", aud)
		}
		// The public id_token check of the same client agrees: the override does not apply to an id_token.
		if _, err := other.Auth.ValidateIDToken(ctx, tokens.IDToken); err != nil {
			t.Fatalf("ValidateIDToken under ExpectedAudience=not-it-web: %v", err)
		}
		// The override still governs Validate: the access token (aud it-web, from the realm's audience mapper)
		// is refused by the audience check.
		if aud := audienceClaim(unverifiedPayload(t, tokens.AccessToken)["aud"]); !slices.Contains(aud, "it-web") {
			t.Fatalf("precondition: access token aud = %v, want it-web", aud)
		}
		_, err = other.Auth.Validate(ctx, tokens.AccessToken)
		var tve *keycloak.TokenValidationError
		if !errors.As(err, &tve) || !strings.HasPrefix(tve.Msg, "claims: ") {
			t.Fatalf("access token under the override: want a TokenValidationError from the claims check, got %v", err)
		}
	})

	// The issuer check, against a real id_token. Keycloak 26.6 binds iss to the host the AUTHORIZATION
	// request used (measured: authorized through 127.0.0.1, exchanged through localhost → iss names
	// 127.0.0.1), so logging in through the other spelling of the loopback host yields a genuinely signed
	// id_token whose iss the SDK, configured with serverURL, must refuse.
	t.Run("RefusesAnIDTokenFromAnotherIssuer", func(t *testing.T) {
		u, err := url.Parse(serverURL)
		if err != nil {
			t.Fatalf("server URL: %v", err)
		}
		alias := map[string]string{"localhost": "127.0.0.1", "127.0.0.1": "localhost"}[u.Hostname()]
		if alias == "" {
			t.Skipf("the daemon host %q has no second loopback spelling to authorize through", u.Hostname())
		}
		viaAlias := func() (keycloak.AuthorizationRequest, string) {
			req := authzRequest(t, kc)
			req.URL = strings.Replace(req.URL, "://"+u.Host+"/", "://"+alias+":"+u.Port()+"/", 1)
			return req, browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		}
		// Precondition: the server really puts the alias in iss (an empty nonce skips the SDK's check).
		req, code := viaAlias()
		unchecked, err := kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, "")
		if err != nil || unchecked.IDToken == "" {
			t.Fatalf("precondition exchange: %v %v", unchecked, err)
		}
		if iss, _ := unverifiedPayload(t, unchecked.IDToken)["iss"].(string); !strings.Contains(iss, "://"+alias+":") {
			t.Fatalf("precondition: want an iss on %s, got %q", alias, iss)
		}

		req, code = viaAlias()
		_, err = kc.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		if ae := requireAuthError(t, err, "foreign issuer"); ae.Msg != msgBadIDToken {
			t.Fatalf("foreign issuer: got Msg=%q", ae.Msg)
		}
		var tve *keycloak.TokenValidationError
		if !errors.As(err, &tve) || !strings.HasPrefix(tve.Msg, "claims: ") {
			t.Fatalf("foreign issuer: want a TokenValidationError from the claims check, got %v", err)
		}
	})

	// Scopes without openid still get it first, so the server issues an id_token and the nonce exchange
	// passes (registry nonce-exchange-needs-openid-scope: it used to fail with "no id_token" every time).
	t.Run("ExchangeWithNonceSucceedsWhenScopesLackOpenid", func(t *testing.T) {
		plain := webClient(t, serverURL, "it-web", func(c *keycloak.Config) { c.Scopes = []string{"profile"} })
		req, code := aliceLogin(t, plain)
		tokens, err := plain.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		if err != nil || tokens.IDToken == "" {
			t.Fatalf("want an id_token from a nonce exchange, got %v %v", tokens, err)
		}
	})

	// Without the openid scope Keycloak issues no id_token at all — with a nonce expected, that fails closed.
	// The SDK always sends openid, so the URL's scope is rewritten by hand (as Rust's strip_openid_scope does).
	t.Run("RefusesAnExchangeThatReturnsNoIDToken", func(t *testing.T) {
		plain := webClient(t, serverURL, "it-web", func(c *keycloak.Config) { c.Scopes = []string{"profile"} })
		withoutOpenid := func() (keycloak.AuthorizationRequest, string) {
			req := stripOpenidScope(t, authzRequest(t, plain))
			return req, browserLogin(t, req, itRedirectURI, itAlice, itAlicePassword)
		}
		req, code := withoutOpenid()
		// Precondition: the server really omits the id_token (else the refusal below measures something else).
		unchecked, err := plain.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, "")
		if err != nil || unchecked.AccessToken == "" || unchecked.IDToken != "" {
			t.Fatalf("precondition: want an access token and no id_token, got %v %v", unchecked, err)
		}
		req, code = withoutOpenid()
		_, err = plain.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
		if ae := requireAuthError(t, err, "no id_token"); ae.Msg != msgNoIDToken {
			t.Fatalf("no id_token: got Msg=%q", ae.Msg)
		}
	})

	// it-web-hs256's id_token is signed with the realm's HMAC key — a symmetric key is never in the JWKS.
	for _, tc := range []struct {
		name       string
		algorithms []string
		layer      string // the TokenValidationError.Msg prefix — which check refused
	}{
		{"PinnedRS256", []string{"RS256"}, "parse: "}, // the algorithm pin refuses first
		// Opening the pin is refused at New (unsupported signature algorithm: HS256 — the subtest below); behind it the
		// validator still refuses HS before the key lookup (jwks_oct_key_test.go, through the internal validator).
	} {
		t.Run("IDTokenSignedOutsideTheJWKSIsRefused/"+tc.name, func(t *testing.T) {
			hs := webClient(t, serverURL, "it-web-hs256", func(c *keycloak.Config) { c.SignatureAlgorithms = tc.algorithms })
			req, code := aliceLogin(t, hs)
			_, err := hs.Auth.ExchangeCode(ctx, code, itRedirectURI, req.CodeVerifier, req.Nonce)
			if ae := requireAuthError(t, err, "HS256 id_token"); ae.Msg != msgBadIDToken {
				t.Fatalf("HS256 id_token: got Msg=%q", ae.Msg)
			}
			var tve *keycloak.TokenValidationError
			if !errors.As(err, &tve) || !strings.HasPrefix(tve.Msg, tc.layer) {
				t.Fatalf("HS256 id_token: want a TokenValidationError from %q, got %v", tc.layer, err)
			}
		})
	}
	t.Run("IDTokenSignedOutsideTheJWKSIsRefused/HS256AllowedUnsupportedSignatureAlgorithm", func(t *testing.T) {
		cfg := keycloak.Config{ServerURL: serverURL, Realm: "it-realm", ClientID: "it-web-hs256",
			ClientSecret: itWebSecrets["it-web-hs256"], SignatureAlgorithms: []string{"RS256", "HS256"}}
		var ce *keycloak.ConfigError
		if _, err := keycloak.New(cfg); !errors.As(err, &ce) || ce.Msg != "unsupported signature algorithm: HS256" {
			t.Fatalf("HS256 allowed: want ConfigError unsupported signature algorithm: HS256, got %v", err)
		}
	})
}
