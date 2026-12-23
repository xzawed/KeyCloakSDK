package keycloak

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/Nerzal/gocloak/v13"
)

// AdminClient is the Admin REST API facade. It wraps github.com/Nerzal/gocloak/v13
// and converts *gocloak.APIError to the SDK error taxonomy at the boundary.
// Resource representation types (gocloak.User, Client, ...) are exposed as the
// data model — a documented hiding-exception, matching the Java/Node admin facade.
//
// Network boundary: excluded from the coverage gate and verified by the
// integration suite (Task 10).
type AdminClient struct {
	gc *gocloak.GoCloak
	tr *http.Transport // 보관: Close에서 유휴 keep-alive 커넥션 드레인
	// baseURL: gocloak의 basePath와 **같은 규칙으로** 정규화해 보관한다
	// (`strings.TrimRight(url, "/")`). put(Realms.Update · Clients.UpdateRole)만 raw PUT을 쓰는데, 경로를 만드는
	// gocloak의 getAdminRealmURL이 비공개라 여기서 같은 모양으로 조립해야 하기 때문이다.
	baseURL string
	realm   string // the configured realm name, as configured (ForRealm's in its copy) — a path carries realmPath() (adminpath.go)
	tp      TokenProvider

	Users   *UsersResource
	Clients *ClientsResource
	Realms  *RealmsResource
	Roles   *RolesResource
	Groups  *GroupsResource
}

// String keeps the cached bearer token out of fmt. ⚠️ `%s`/`%q` re-expand the unexported tp field
// at depth 0 and printed the provider's cached access token (measured 2026-09-26); `%v` happened to
// stop at an address. Value receiver so a value and a pointer are both Stringers.
func (a AdminClient) String() string { return fmt.Sprintf("AdminClient{Realm:%q}", a.realm) }

// GoString is the `%#v` hook — `%#v` does not use Stringer.
func (a AdminClient) GoString() string { return a.String() }

// Format keeps the non-string verbs (%d %b %e …) off the cached token — see formatMasked.
func (a AdminClient) Format(f fmt.State, verb rune) { formatMasked(f, verb, a, a.String()) }

// newAdminClient builds the gocloak client, injects the read timeout, and
// authenticates via client-credentials (single-flight cached). clientSecret is
// required unless ClientAuthentication is TLSClientAuth or PrivateKeyJWT; without it the call fails before any network
// access.
// newAdminTransport builds the hardened gocloak client both construction paths share.
//
// ⚠️ **This must stay the single place that applies the hardening.** The default path and the
// consumer-injected path (NewAdminClient) both go through it — duplicate it and the two paths
// drift, which is exactly how one of them ends up weaker than the other.
func newAdminTransport(cfg Config) (*gocloak.GoCloak, *http.Transport) {
	gc := gocloak.NewClient(cfg.ServerURL)
	// ReadTimeout = overall deadline; ConnectTimeout = dial/TLS-handshake deadline
	// (injected via the transport — previously a silent no-op for admin calls).
	tr := cfg.transport()
	// The pooled transport stays in AdminClient.tr for Close; requests go through the wire scrub (cause.go), and responses
	// through the body bounds (adminbody.go — resty reads every body to its end).
	// The User-Agent is set on the resty client, not below it, so a consumer can replace it there through Raw().
	gc.RestyClient().SetHeader("User-Agent", userAgent()).SetTimeout(time.Duration(cfg.ReadTimeout) * time.Millisecond).SetTransport(adminBodyTransport{wireScrubTransport{tr}})
	// SSRF hardening for the admin lane. resty owns its own *http.Client, so Config.httpClient()'s
	// CheckRedirect never reached admin requests — including LoginClient, which carries the client
	// secret. ⚠️ This lane uses the **erroring** mode (see config.go): gocloak's error test is
	// resty's IsError() == `StatusCode() > 399`, so a merely *surfaced* 3xx would read as success.
	// ⚠️ Do not call resty's SetRedirectPolicy — it overwrites this assignment.
	gc.RestyClient().GetClient().CheckRedirect = errOnRedirect
	return gc, tr
}

// assembleAdmin wires the resource facades onto a hardened client. Shared by both paths.
func assembleAdmin(gc *gocloak.GoCloak, tr *http.Transport, cfg Config, tp TokenProvider) *AdminClient {
	a := &AdminClient{gc: gc, tr: tr, baseURL: strings.TrimRight(cfg.ServerURL, "/"), realm: cfg.Realm, tp: tp}
	a.Users = &UsersResource{a}
	a.Clients = &ClientsResource{a}
	a.Realms = &RealmsResource{a}
	a.Roles = &RolesResource{a}
	a.Groups = &GroupsResource{a}
	return a
}

// NewAdminClient assembles the admin facade around a caller-supplied TokenProvider.
//
// This is the inlet the TokenProvider godoc promises. Until now `TokenProvider`, `TokenSource` and
// `NewClientCredentialsTokenProvider` were all exported while **no exported function accepted a
// TokenProvider**, so a consumer could build a provider and had nowhere to hand it. The sibling
// SDKs all expose this seam (node `AdminClient.create(config, tokenProvider)`, ruby
// `Admin::AdminClient.new(config:, token_provider:)`, dotnet `AdminClient.CreateAsync(cfg, ITokenProvider)`).
//
// The SDK still owns the HTTP stack: timeouts, transport and the erroring redirect policy come from
// the same helper the default path uses. **Only the token source is replaced.**
//
// ⚠️ clientSecret is NOT required here — replacing client-credentials is the point of injecting.
// ⚠️ Caching and single-flight live on the *provider*, not on AdminClient: a provider that does not
// cache will issue a grant on every admin call. Wrap yours in NewClientCredentialsTokenProvider (or
// cache it yourself) unless you mean that.
func NewAdminClient(ctx context.Context, cfg Config, tp TokenProvider) (*AdminClient, error) {
	if tp == nil {
		return nil, &ConfigError{Msg: "tokenProvider is required"}
	}
	// The same config checks as New (wording and order), minus the ClientID requirement — without them Realm ".." sent
	// GET /admin/realms/../users/u1 and an ftp ServerURL failed only at the first call.
	if err := cfg.check(false); err != nil {
		return nil, err
	}
	return injectedAdmin(ctx, cfg, tp)
}

// injectedAdmin assembles and eagerly authenticates NewAdminClient's facade around a checked cfg.
func injectedAdmin(ctx context.Context, cfg Config, tp TokenProvider) (*AdminClient, error) {
	cfg = cfg.withDefaults()
	gc, tr := newAdminTransport(cfg)
	a := assembleAdmin(gc, tr, cfg, tp)
	// Eager authentication — same contract as the default path: a provider that cannot mint a token
	// (or mints one that is not a bearer token — AdminClient.token) fails at construction, not at the first admin call.
	if _, err := a.token(ctx); err != nil {
		tr.CloseIdleConnections() // the failed client is dropped — release its pool (see newAdminClient)
		return nil, err
	}
	return a, nil
}

func newAdminClient(ctx context.Context, cfg Config) (*AdminClient, error) {
	// tls_client_auth authenticates the grant by the TLS client certificate, so it needs no secret. With an empty secret
	// gocloak's GetToken sends no Authorization header and form client_id only (ClientSecret is `json:"-"` in its
	// TokenOptions) — the shape Keycloak's X509 client authenticator accepts; Basic "id:" it refuses with 400.
	// private_key_jwt needs none either: its grant carries a fresh client assertion instead (adminGrant).
	if cfg.ClientSecret == "" && !cfg.secretlessConfidential() {
		return nil, &ConfigError{Msg: "clientSecret is required for admin client-credentials"}
	}
	gc, tr := newAdminTransport(cfg)

	tp := NewClientCredentialsTokenProvider(func(ctx context.Context) (*TokenSet, error) {
		// The token response is capped (tokencap.go). gocloak flattens the cap's Read error into its message, which
		// loginError keeps; the flag decides the class (over the cap = not read in full). gocloak flattens a deadline's
		// error too, which the transport keeps in below — and below records whether the response arrived (cause.go). The
		// transport reads a 2xx body itself and keeps the OAuth `error` it carries, which gocloak's JWT drops, and the one an
		// error body names, which gocloak's message folds in with the rest (adminbody.go).
		ctx, capped := withTokenCap(ctx)
		ctx, refused := withStrictBody(ctx)
		ctx, below := withBelowHTTP(ctx)
		ctx, kept := withLoginBody(ctx)
		// The realm goes in as its issuer segment, so this grant targets the auth lane's token URL exactly
		// (`/realms/%252e%252e/...`); the raw name sent `/realms/%2e%2e/...`, which Keycloak 26.6 answers 400.
		// adminGrant (client_assertion.go) is LoginClient, or with PrivateKeyJWT the same grant carrying a fresh client
		// assertion; a signing failure comes back before any request and loginRefused hands it on unchanged.
		jwt, err := adminGrant(ctx, gc, cfg)
		// Not toSDKError: gocloak flattened the token response's error body into the message, and it reports a 2xx that
		// carries an OAuth `error`, or a body without an access token, as a success (loginRefused, cause.go).
		if refusal := loginRefused(jwt, err, capped, refused, below, kept, cfg.ClientSecret); refusal != nil {
			return nil, refusal
		}
		// After the unusable body, the usable error, and the Content-Type refusal. The string is not decoded.
		if err := refuseOverCapIDTokenString(jwt.IDToken, "client-credentials login failed"); err != nil {
			return nil, err
		}
		// The provider trims the token and refuses one that is not a bearer token before caching it (sendableBearer).
		return &TokenSet{AccessToken: jwt.AccessToken, ExpiresIn: int64(jwt.ExpiresIn)}, nil
	}, cfg.ClockSkew)

	a := assembleAdmin(gc, tr, cfg, tp)

	// Eager authentication: fail fast on bad credentials (matches Java/Python/Node).
	if _, err := a.token(ctx); err != nil {
		// The refused grant went through tr and its keep-alive connection is back in tr's idle pool. Nobody gets this
		// client, so nobody can Close it — release the pool here, or the socket stays open until IdleConnTimeout, one
		// more per retry (Client.Admin does not cache a failure). Client.Admin's ctx is detached, so the grant's flight
		// has ended by now and its connection is already idle.
		tr.CloseIdleConnections()
		return nil, err
	}
	return a, nil
}

// Raw exposes the underlying gocloak client for endpoints the facade does not wrap.
func (a *AdminClient) Raw() *gocloak.GoCloak { return a.gc }

// Close releases admin resources by draining the idle keep-alive connections held
// by the underlying gocloak/resty transport.
func (a *AdminClient) Close() error {
	a.tr.CloseIdleConnections()
	return nil
}

// token is the bearer of every facade call, of put's hand-rolled requests and of the eager authentication: the
// provider's token trimmed, or a refusal before any request is built when it is not a bearer token (sendableBearer). The
// SDK's own provider never returns one it refuses (it refuses it before caching it), a consumer's can.
func (a *AdminClient) token(ctx context.Context) (string, error) {
	tok, err := a.tp.Token(ctx)
	if err != nil {
		return "", err
	}
	bearer, ok := sendableBearer(tok)
	if !ok {
		return "", &AuthError{Msg: "admin request not sent: the access token is not an RFC 6750 bearer token (b64token)"}
	}
	return bearer, nil
}

// call runs a gocloak call and converts its error to the SDK taxonomy. fn gets ctx with the slot in which the transport
// keeps the error gocloak flattens (cause.go) — so it must pass on the ctx it is given, not the caller's. Every facade
// call goes through here, so this is also where the 2xx contract holds: a call gocloak reports as a success although a
// request of it was answered with a 3xx fails with *AdminError carrying that status, as a 4xx does (answered3xx, cause.go).
// shape is the top-level JSON value a read's 2xx body must hold — adminArray for a listing, adminObject for a get,
// adminNoBody for a call that reads none (adminbody.go). On an error the value is T's zero value.
// a is the facade the call belongs to (nil in tests that exercise only the conversion): a call whose error is HTTP 401
// hands the bearer its request sent to a's provider when that provider is a TokenInvalidator (invalidateOn401). The
// error is returned unchanged, and nothing is retried.
func call[T any](ctx context.Context, a *AdminClient, shape adminShape, fn func(context.Context) (T, error)) (T, error) {
	ctx, below := withBelowHTTP(ctx)
	ctx = markFacadeRead(ctx, shape)
	v, err := fn(ctx)
	var zero T
	if err != nil {
		err = toSDKError(err, below)
		a.invalidateOn401(err, below)
		return zero, err
	}
	if answered := below.answered3xx(); answered != nil {
		return zero, &AdminError{StatusCode: answered.Code, Msg: answered.Message, Cause: answered}
	}
	return v, nil
}

// run is call for gocloak calls that return only an error.
func run(ctx context.Context, a *AdminClient, fn func(context.Context) error) error {
	_, err := call(ctx, a, adminNoBody, func(ctx context.Context) (struct{}, error) { return struct{}{}, fn(ctx) })
	return err
}

// put is the facade's own PUT of body to /admin/realms/<path>, path already encoded (pathSegment, realmPath) — for the
// updates whose gocloak method builds the path from the representation, so that a rename cannot be expressed through it:
// Realms.Update and Clients.UpdateRole. It runs inside run, and its error is a *gocloak.APIError so that toSDKError
// classifies it **identically** to the other methods — it creates no new error class.
func (a *AdminClient) put(ctx context.Context, tok, path string, body any) error {
	resp, err := a.gc.GetRequestWithBearerAuth(withoutBody(ctx), tok).SetBody(body).Put(a.baseURL + "/admin/realms/" + path)
	if err != nil {
		return &gocloak.APIError{Code: 0, Message: err.Error()}
	}
	// ⚠️ Not resp.IsError() — that is resty's `StatusCode() > 399`, so a 3xx would read as success here. errOnRedirect
	// already refuses redirects at the transport, but this request is hand-rolled: state the 2xx contract explicitly rather
	// than inherit resty's.
	if resp.StatusCode() < 200 || resp.StatusCode() >= 300 {
		return &gocloak.APIError{Code: resp.StatusCode(), Message: string(resp.Body())}
	}
	return nil
}

// invalidateOn401 is X-01: an admin facade request answered with HTTP 401 means the bearer it sent is no longer accepted
// (revoked, the client's sessions logged out, the realm keys rotated), yet the SDK's provider would serve it from its cache
// until its expiry, failing every call meanwhile. So the bearer that request sent — the transport's record of the
// Authorization header, never a fresh read of the provider — goes to the provider's TokenInvalidator hook, which drops it
// only if it is still the cached one. Only *AdminError with StatusCode 401 counts; the grant, which fails before a facade
// request, and Raw(), which does not come through call, never reach here.
func (a *AdminClient) invalidateOn401(err error, below *belowHTTPSlot) {
	if a == nil {
		return
	}
	var ae *AdminError
	if !errors.As(err, &ae) || ae.StatusCode != http.StatusUnauthorized {
		return
	}
	if inv, ok := a.tp.(TokenInvalidator); ok {
		if sent := below.sentBearer(); sent != "" {
			inv.InvalidateToken(sent)
		}
	}
}

// toSDKError converts a gocloak error to the SDK taxonomy. gocloak wraps every
// failure — including network/transport failures — into *gocloak.APIError, using
// Code 0 when there was no HTTP response. So an APIError with a real HTTP status
// (>0) becomes *AdminError (matching the sentinels via Is), while a Code-0 error
// or any non-APIError becomes *TransportError (matching Java/Python/Node, where
// network failures map to a transport-level error) — unless the call's last request
// got a response that is not a 2xx in full (answeredWithoutStatus). gocloak's Message
// is text, so a deadline's error is lost in it; the transport kept it in below
// (cause.go), and the cause joins it to err — errors.Is(err, context.DeadlineExceeded)
// holds, and the APIError stays reachable with errors.As as before.
//
// The APIError's Message is server text — the status line, then the body's error · errorMessage · error_description
// (gocloak's HTTPErrorResponse), or the whole body of put's answer. When it contains the bearer the call's last request sent,
// or spans lines (withholdsServerText), the AdminError carries adminBodyWithheld in its place and a cause the SDK wrote in
// place of the APIError, so neither the message nor anything errors.Unwrap/errors.As reaches carries that text. The
// sentinels follow StatusCode, not the cause, so they still match.
func toSDKError(err error, below *belowHTTPSlot) error {
	var apiErr *gocloak.APIError
	if errors.As(err, &apiErr) && apiErr.Code != 0 {
		if withholdsServerText(apiErr.Message, below.sentBearer()) {
			return &AdminError{StatusCode: apiErr.Code, Msg: adminBodyWithheld, Cause: &responseFreeError{
				typ: fmt.Sprintf("%T", apiErr), msg: "HTTP " + strconv.Itoa(apiErr.Code) + ": " + adminBodyWithheld}}
		}
		return &AdminError{StatusCode: apiErr.Code, Msg: apiErr.Message, Cause: err}
	}
	// A refused redirect's err quotes the Location the server chose (net/http's *url.Error, flattened into gocloak's
	// message), which can echo the bearer: then the cause, and a TransportError's message, are the SDK's words. Only a
	// call whose last response was a 3xx is looked at — elsewhere err's text is the SDK's or a decoder's, not the server's.
	echoed := below != nil && below.status.Load()/100 == 3 && below.sentBearer() != "" &&
		strings.Contains(err.Error(), below.sentBearer())
	if code := answeredWithoutStatus(below); code != 0 {
		if echoed {
			return &AdminError{StatusCode: code, Msg: unreadAnswer(code),
				Cause: &responseFreeError{typ: fmt.Sprintf("%T", err), msg: unreadAnswer(code)}}
		}
		return &AdminError{StatusCode: code, Msg: unreadAnswer(code), Cause: err}
	}
	if echoed { // errors.Join drops a nil lost, so the deadline stays reachable only when the transport kept one
		free := &responseFreeError{typ: fmt.Sprintf("%T", err), msg: adminBodyWithheld}
		return &TransportError{Msg: adminBodyWithheld, Cause: errors.Join(free, below.lost(err))}
	}
	if lost := below.lost(err); lost != nil {
		return &TransportError{Msg: err.Error(), Cause: errors.Join(err, lost)}
	}
	return &TransportError{Msg: err.Error(), Cause: err}
}

// adminBodyWithheld is what an *AdminError carries in place of server text toSDKError withholds (registry
// error-message-surface-unspecified, server-body branch).
const adminBodyWithheld = "response body withheld"

// withholdsServerText reports whether an admin error's server text is withheld: it contains sent — the bearer the request
// sent, compared ordinal and case-sensitive, and only when there was one — or a CR or LF.
func withholdsServerText(text, sent string) bool {
	return (sent != "" && strings.Contains(text, sent)) || strings.ContainsAny(text, "\r\n")
}

// answeredWithoutStatus is the status of the response a failure gocloak reports without one (Code 0) did get: the call's
// last request got it in full and it is not a 2xx — 0 otherwise. Two failures land here, and the response decides them
// as it does an error body gocloak can read (the login lane draws the same line — loginError):
//   - an error body resty cannot bind into gocloak's error struct — JSON that is not an object (an array, a string, a
//     number, a boolean) or nested past encoding/json's depth limit. resty returns the failed bind as the request's error
//     and gocloak folds it into Code 0, dropping the status;
//   - a redirect errOnRedirect refused (a 301 · 302 · 303 · 307 · 308 with a Location — not following it is right).
//
// Measured 2026-11-14 on the 25 facade calls: both were *TransportError without a status; the other eight languages
// give that status's admin error for both. A response cut short (cut) or a 2xx whose body does not bind stays
// *TransportError — the latter is the lane's rule for an undecodable resource body.
func answeredWithoutStatus(below *belowHTTPSlot) int {
	if !below.fullyArrived() {
		return 0
	}
	if code := int(below.status.Load()); code >= 300 {
		return code
	}
	return 0
}

// unreadAnswer is the message of answeredWithoutStatus's *AdminError — the SDK's words, never gocloak's (its text is the
// decoder's or net/http's, which names the redirect target the server chose).
func unreadAnswer(code int) string {
	if code < 400 {
		return strings.TrimSpace(http.StatusText(code) + " (the admin lane follows no redirect)")
	}
	return strings.TrimSpace(http.StatusText(code) + " (an error body gocloak could not read)")
}
