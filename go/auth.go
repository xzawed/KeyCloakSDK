package keycloak

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"

	"golang.org/x/oauth2"
	"golang.org/x/oauth2/clientcredentials"
)

// AuthClient is the authentication (OIDC/OAuth2) facade. It wraps
// golang.org/x/oauth2 and converts sub-library errors to *AuthError at the
// boundary. Network boundary: excluded from the coverage gate and exercised by
// httptest unit tests plus the integration suite (Task 10).
//
// TLS is verified by default: Go's http.Client verifies certificates for https
// and transparently allows http for local/test — no insecure opt-out is exposed.
type AuthClient struct {
	cfg    Config
	ep     endpoints
	val    *Validator
	client *http.Client
}

// String keeps the client secret out of fmt — the unexported cfg field is otherwise dumped by
// reflection, bypassing Config.String() (measured 2026-09-26: every verb printed the secret).
// Value receiver so a value and a pointer are both Stringers (AuthClient holds no lock).
func (a AuthClient) String() string { return "AuthClient{" + a.cfg.String() + "}" }

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (a AuthClient) GoString() string { return a.String() }

// Format keeps the non-string verbs (%d %b %e …) off the client secret — see formatMasked.
func (a AuthClient) Format(f fmt.State, verb rune) { formatMasked(f, verb, a, a.String()) }

func newAuthClient(cfg Config, v *Validator) *AuthClient {
	return &AuthClient{
		cfg: cfg, ep: oidcEndpoints(cfg), val: v,
		client: cfg.httpClient(),
	}
}

// oauthCtx is the context every grant hands to x/oauth2: the SDK's HTTP client, the token-response cap and the strict
// body checks (tokencap.go), and the slot that keeps an error x/oauth2 would flatten (cause.go). The flag and the record
// report whether the cap or a check refused the response.
func (a *AuthClient) oauthCtx(ctx context.Context) (context.Context, *atomic.Bool, *bodyRefusal, *belowHTTPSlot) {
	ctx, capped := withTokenCap(ctx)
	ctx, refused := withStrictBody(ctx)
	ctx, below := withBelowHTTP(ctx)
	below.watch = true // this call posts to the token endpoint; at200 reads that response's type and body
	return context.WithValue(ctx, oauth2.HTTPClient, a.client), capped, refused, below
}

// scope is the authorization request's scope: exact "openid" first, once,
// then the configured scopes split on spaces in their order (empty tokens and
// "openid" dropped) — the string all nine SDKs send. Without "openid" Keycloak
// issues no id_token, so an exchange with the nonce always failed
// (TestAuthURLOpenidScope). client_credentials sends cfg.Scopes unchanged.
func (a *AuthClient) scope() string {
	out := []string{"openid"}
	for _, s := range a.cfg.Scopes {
		for _, t := range strings.Split(s, " ") {
			if t != "" && t != "openid" {
				out = append(out, t)
			}
		}
	}
	return strings.Join(out, " ")
}

func (a *AuthClient) codeConfig(redirectURI string) *oauth2.Config {
	return &oauth2.Config{
		ClientID:     a.cfg.ClientID,
		ClientSecret: a.cfg.ClientSecret,
		Endpoint: oauth2.Endpoint{
			AuthURL: a.ep.authorization, TokenURL: a.ep.token, AuthStyle: oauth2.AuthStyleInParams,
		},
		RedirectURL: redirectURI,
		Scopes:      a.cfg.Scopes,
	}
}

// CreateAuthorizationRequest builds a PKCE(S256) authorization URL (synchronous,
// no network). The caller stores CodeVerifier/State/Nonce until the callback.
//
// Deprecated: Use BuildAuthorizationRequest. CreateAuthorizationRequest places
// any string in the URL — a relative value, a fragment, a value Keycloak cannot
// parse — and cannot report an error; BuildAuthorizationRequest refuses those
// with a *ConfigError and otherwise builds the same request. The behaviour of
// CreateAuthorizationRequest is unchanged.
func (a *AuthClient) CreateAuthorizationRequest(redirectURI string) AuthorizationRequest {
	return a.authorizationRequest(redirectURI, nil)
}

// authorizationRequest 는 세 공개 메서드의 몸통이다 — extras 는 이미 검사한 것이다(authorization_params.go). SDK 의
// 파라미터와 이름이 겹치지 않으므로(예약 이름은 거부됐다) 옵션의 순서는 결과를 바꾸지 않는다.
func (a *AuthClient) authorizationRequest(redirectURI string, extras []oauth2.AuthCodeOption) AuthorizationRequest {
	verifier := oauth2.GenerateVerifier()
	state := oauth2.GenerateVerifier()
	nonce := oauth2.GenerateVerifier()
	u := a.codeConfig(redirectURI).AuthCodeURL(state, append([]oauth2.AuthCodeOption{
		oauth2.S256ChallengeOption(verifier),
		oauth2.SetAuthURLParam("scope", a.scope()),
		oauth2.SetAuthURLParam("nonce", nonce),
	}, extras...)...)
	return AuthorizationRequest{URL: u, CodeVerifier: verifier, State: state, Nonce: nonce}
}

// BuildAuthorizationRequest builds a PKCE(S256) authorization URL (synchronous,
// no network). The caller stores CodeVerifier/State/Nonce until the callback.
//
// redirectURI is checked first, before anything is generated, and a value
// that fails is refused with a *ConfigError whose message does not quote it:
// it must be an absolute URI and must not include a fragment component, an
// empty one included (RFC 6749 §3.1.2), and it must be a valid URI (RFC 3986
// §2) — no control character, space, U+007F–U+00A0 or other Unicode space
// separator (U+1680, U+2000–U+200A, U+2028, U+2029, U+202F, U+205F, U+3000),
// none of " < > \ ^ ` { | }, every '%' followed by two hex digits, valid UTF-8,
// something after the scheme's ':' and after a "//" that follows it, and no
// '[' or ']' before the query of a value whose part after the scheme starts
// with '/' except around one bracketed IPv6 address (with an optional zone
// id, its '%' written "%25") as the host of its authority, whose port, if
// any, is at most 2147483647 — since Keycloak refuses such a value for every
// client. The checks run in that order. The value is never rewritten:
// the URL carries redirectURI exactly as given, and ExchangeCode must be
// passed the same string.
func (a *AuthClient) BuildAuthorizationRequest(redirectURI string) (AuthorizationRequest, error) {
	return a.BuildAuthorizationRequestWithParams(redirectURI, nil)
}

// BuildAuthorizationRequestWithParams is BuildAuthorizationRequest with extra
// query parameters on the authorization URL — login_hint, prompt, kc_idp_hint,
// ui_locales, acr_values, max_age, claims, kc_action and any other name the
// server knows. A nil or empty map adds none. Each value is percent-encoded and
// arrives exactly as given; an empty one is sent as "name=".
//
// redirectURI is checked first, as in BuildAuthorizationRequest, then the
// entries in sorted name order, all before anything is generated. Each refusal
// is a *ConfigError: a name that is not one or more of A-Z a-z 0-9 . _ ~ -; a
// name the SDK sets itself or that must not be on this URL, ignoring case
// (response_type, client_id, redirect_uri, scope, state, nonce, code_challenge,
// code_challenge_method, request, request_uri, response_mode, client_secret,
// client_assertion, client_assertion_type, code_verifier); a name that differs
// from another only in case; and a value that is not valid UTF-8. The message
// never quotes a value.
func (a *AuthClient) BuildAuthorizationRequestWithParams(redirectURI string, extraParams map[string]string) (AuthorizationRequest, error) {
	return checkedAuthorizationRequest(redirectURI, extraParams, a.authorizationRequest)
}

// ClientCredentialsToken obtains a service-account token via the
// client_credentials grant.
func (a *AuthClient) ClientCredentialsToken(ctx context.Context) (*TokenSet, error) {
	cc := &clientcredentials.Config{
		ClientID: a.cfg.ClientID, ClientSecret: a.cfg.ClientSecret,
		TokenURL: a.ep.token, Scopes: a.cfg.Scopes, AuthStyle: oauth2.AuthStyleInParams,
	}
	octx, capped, refused, below := a.oauthCtx(ctx)
	// x/oauth2 takes any 2xx as success; only 200 is one (cause.go at200). The client assertion, when there is one, is
	// added by clientCredentialsGrant (client_assertion.go).
	tok, err := below.at200(a.clientCredentialsGrant(octx, cc))
	if err != nil {
		return nil, grantFailed("client credentials grant failed", err, capped, refused, below, a.cfg.ClientSecret)
	}
	if err := refuseOverCapIDToken(tok, "client credentials grant failed"); err != nil {
		return nil, err
	}
	return tokenSetFromToken(tok), nil
}

// ExchangeCode exchanges an authorization code + PKCE verifier for tokens.
//
// When expectedNonce is non-empty (the nonce returned by
// BuildAuthorizationRequest), the returned id_token is checked by
// ValidateIDToken — signature, iss, an aud containing Config.ClientID whatever
// Config.ExpectedAudience is set to, exp, typ "ID" and azp — and its nonce
// claim is then compared against expectedNonce (OIDC nonce replay protection).
// A mismatch, a missing id_token, or a validation failure all fail closed; a
// validation failure is the "invalid id_token" *AuthError, caused by the
// *TokenValidationError. An empty expectedNonce skips id_token validation
// (custom no-nonce flows).
func (a *AuthClient) ExchangeCode(ctx context.Context, code, redirectURI, codeVerifier, expectedNonce string) (*TokenSet, error) {
	octx, capped, refused, below := a.oauthCtx(ctx)
	tok, err := below.at200(a.exchangeGrant(octx, a.codeConfig(redirectURI), code, codeVerifier))
	if err != nil {
		return nil, grantFailed("authorization code exchange failed", err, capped, refused, below,
			a.cfg.ClientSecret, code, codeVerifier)
	}
	if err := refuseOverCapIDToken(tok, "authorization code exchange failed"); err != nil {
		return nil, err
	}
	ts := tokenSetFromToken(tok)
	if expectedNonce != "" {
		if err := a.verifyNonce(ctx, ts.IDToken, expectedNonce); err != nil {
			return nil, err
		}
	}
	return ts, nil
}

// verifyNonce validates the id_token with ValidateIDToken — the one id_token
// check, so the exchange and a consumer's own call cannot drift apart — and then
// compares its nonce claim with expectedNonce.
func (a *AuthClient) verifyNonce(ctx context.Context, idToken, expectedNonce string) error {
	if idToken == "" {
		return &AuthError{Msg: "authorization code exchange failed: missing id_token for nonce validation"}
	}
	vt, err := a.ValidateIDToken(ctx, idToken)
	if err != nil {
		return &AuthError{Msg: "authorization code exchange failed: invalid id_token", Cause: err}
	}
	if n, _ := vt.Claims["nonce"].(string); n != expectedNonce {
		return &AuthError{Msg: "authorization code exchange failed: unexpected nonce"}
	}
	return nil
}

// Refresh obtains a new access token from a refresh token.
func (a *AuthClient) Refresh(ctx context.Context, refreshToken string) (*TokenSet, error) {
	octx, capped, refused, below := a.oauthCtx(ctx)
	src := a.codeConfig("").TokenSource(octx, &oauth2.Token{RefreshToken: refreshToken})
	tok, err := below.at200(a.refreshGrant(octx, src, refreshToken))
	if err != nil {
		return nil, grantFailed("token refresh failed", err, capped, refused, below, a.cfg.ClientSecret, refreshToken)
	}
	if err := refuseOverCapIDToken(tok, "token refresh failed"); err != nil {
		return nil, err
	}
	return tokenSetFromToken(tok), nil
}

// refuseOverCapIDToken refuses a usable grant whose id_token string is longer than jwtMaxBytes. len is the
// UTF-8 byte length; the comparison is the validator's (strictly greater). The string is not decoded. A missing
// id_token or one that is not a string is not this refusal. The message is an AuthError with no OAuth code.
func refuseOverCapIDToken(tok *oauth2.Token, prefix string) error {
	v, ok := tok.Extra("id_token").(string)
	if !ok {
		return nil
	}
	return refuseOverCapIDTokenString(v, prefix)
}

// refuseOverCapIDTokenString is the length check shared with the admin self-grant, whose token is a gocloak JWT
// rather than an oauth2.Token. An empty string is the absent id_token and is not this refusal.
func refuseOverCapIDTokenString(idToken, prefix string) error {
	if len(idToken) <= jwtMaxBytes {
		return nil
	}
	return &AuthError{Msg: fmt.Sprintf("%s: token response id_token exceeds %d bytes", prefix, jwtMaxBytes)}
}

// Introspect performs RFC 7662 token introspection.
func (a *AuthClient) Introspect(ctx context.Context, token string) (*IntrospectionResult, error) {
	form := url.Values{"token": {token}, "client_id": {a.cfg.ClientID}}
	if a.cfg.ClientSecret != "" {
		form.Set("client_secret", a.cfg.ClientSecret)
	}
	body, status, ctype, err := a.postClientForm(ctx, a.ep.introspection, form, statusIs200)
	if err != nil {
		// A refused status carries the code its body names, as the grants' does (tokencap.go withOAuthError — registry
		// oauth-error-code-surface-divergent).
		return nil, withOAuthError(err, body, a.cfg.ClientSecret, token)
	}
	// encoding/json turns a sequence that is not UTF-8, or an unpaired surrogate escape, into U+FFFD without an error — the
	// claims would be ones the IdP never sent — and a body that carries an OAuth `error` is that error, an `active` beside
	// it included. A 200 that names none is a result only when its media type is application/json (tokencap.go
	// introspectionRefusal).
	if err := introspectionRefusal(body, a.ep.introspection, status, ctype, a.cfg.ClientSecret, token); err != nil {
		return nil, err
	}
	var raw map[string]any
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, &AuthError{Msg: "introspection response parse failed", Cause: err}
	}
	// active is REQUIRED and a boolean (RFC 7662 §2.2). It used to be read as false when missing or of another type —
	// a broken response hid behind an ordinary "inactive" (D3).
	active, ok := raw["active"].(bool)
	if !ok {
		return nil, &AuthError{Msg: "introspection response has no boolean active"}
	}
	res := &IntrospectionResult{Claims: raw, Active: active}
	if v, ok := raw["username"].(string); ok {
		res.Username = v
	}
	if v, ok := raw["client_id"].(string); ok {
		res.ClientID = v
	}
	return res, nil
}

// Logout invalidates a session via the backchannel logout (refresh-token revoke).
func (a *AuthClient) Logout(ctx context.Context, refreshToken string) error {
	form := url.Values{"refresh_token": {refreshToken}, "client_id": {a.cfg.ClientID}}
	if a.cfg.ClientSecret != "" {
		form.Set("client_secret", a.cfg.ClientSecret)
	}
	_, _, _, err := a.postClientForm(ctx, a.ep.endSession, form, statusIs204)
	return err
}

// Validate verifies an access token's signature and hardened claims, and accepts
// it only when its payload typ is Bearer or DPoP, ignoring ASCII case — the
// access-token types Keycloak writes. Another Keycloak kind (typ ID, Refresh,
// Offline, Logout or Serialized-ID) is refused by name; anything else, a missing
// typ included, is refused without quoting it. An id_token is ValidateIDToken's.
func (a *AuthClient) Validate(ctx context.Context, accessToken string) (*ValidatedToken, error) {
	return a.val.Validate(ctx, accessToken)
}

// ValidateIDToken verifies an id_token exactly as ExchangeCode does before it
// compares the nonce: the signature against the key store Validate uses (one
// JWKS cache, one set of refetch gates), the algorithm pin, the length cap, an
// exact iss, an aud that contains Config.ClientID — whatever
// Config.ExpectedAudience says, which names the access-token audience — exp
// with the clock skew, a payload typ that is exactly "ID" (what Keycloak puts
// on every id_token), and azp per OIDC Core §3.1.3.7 steps 4–5: required when
// aud has several values, and equal to Config.ClientID when present. It takes
// no nonce — comparing one is ExchangeCode's. A failure is a
// *TokenValidationError, as with Validate.
func (a *AuthClient) ValidateIDToken(ctx context.Context, idToken string) (*ValidatedToken, error) {
	return a.val.forIDToken(a.cfg.ClientID).Validate(ctx, idToken)
}

// Close releases auth resources by draining the idle keep-alive connections held
// by the auth HTTP client and the JWKS validator's client.
func (a *AuthClient) Close() error {
	// auth 클라이언트와 JWKS 검증기 클라이언트(둘 다 MaxIdleConns=100 커스텀 transport)의 유휴
	// keep-alive 커넥션을 드레인한다. 이전엔 no-op이라 Close 후에도 유휴 소켓/FD가 IdleConnTimeout(90s)
	// 까지 잔류했다(Java/Python 파사드가 close에서 풀을 정리하는 것과 동형).
	a.client.CloseIdleConnections()
	if a.val != nil && a.val.opts.httpClient != nil {
		a.val.opts.httpClient.CloseIdleConnections()
	}
	return nil
}

// postForm returns the body of a response whose status ok takes as success, that status, and the Content-Type field
// value (contentTypeValue — every field line joined with ", "; "" when the header is absent) — and for a status ok
// refuses, its refusal with the body it came with (Introspect reads the OAuth code there, and refuses a 200 whose
// media type is not application/json; Logout reads nothing).
func (a *AuthClient) postForm(ctx context.Context, endpoint string, form url.Values, ok func(int) bool) ([]byte, int, string, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, 0, "", &TransportError{Msg: err.Error(), Cause: err}
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := a.client.Do(req)
	if err != nil {
		return nil, 0, "", &TransportError{Msg: err.Error(), Cause: err}
	}
	defer func() { _ = resp.Body.Close() }()
	// Bounded like the JWKS read (jwt.go): never more than cap+1 bytes, the extra one telling a longer body apart.
	body, err := io.ReadAll(io.LimitReader(resp.Body, tokenResponseMaxBytes+1))
	if err != nil {
		return nil, 0, "", readFailed(endpoint, err)
	}
	// Over the cap the response was not read in full — the same class as a body cut short (#935; it used to be *AuthError).
	if len(body) > tokenResponseMaxBytes {
		return nil, 0, "", &TransportError{Msg: fmt.Sprintf("response from %s exceeds %d bytes", endpoint, tokenResponseMaxBytes),
			Cause: errTokenResponseTooLarge}
	}
	// Success is the caller's (`ok` — statusIs200 · statusIs204 in tokencap.go). `>= 400` alone read a 3xx as success,
	// and the SDK deliberately does not follow redirects (noFollowRedirect surfaces the 3xx here), so that path was
	// reachable: Logout returned nil while the session was still alive, and Introspect parsed an empty body.
	ctype := contentTypeValue(resp.Header)
	if !ok(resp.StatusCode) {
		return body, resp.StatusCode, ctype, statusRefused(endpoint, resp.StatusCode)
	}
	return body, resp.StatusCode, ctype, nil
}

// oauthError is the code AuthError.OAuthError carries: x/oauth2's, when oauthErrorCode (cause.go) lets it through against
// what the request sent, and none otherwise.
func oauthError(err error, sent ...string) string {
	var re *oauth2.RetrieveError
	if errors.As(err, &re) {
		return oauthErrorCode(re.ErrorCode, sent...)
	}
	return ""
}
