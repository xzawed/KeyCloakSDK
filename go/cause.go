package keycloak

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/Nerzal/gocloak/v13"
	"golang.org/x/oauth2"
)

// The IdP's words never become an SDK error's words — not in the message, and not in the cause chain
// a caller walks with errors.Unwrap/errors.As. Lower libraries quote what the server sent: x/oauth2's
// *RetrieveError prints a failed response's whole body or its error_description, its parse failures
// flatten encoding/json errors that quote the offending value, net/http quotes a line it could not
// parse, and gocloak flattens a token error body into its message. A hostile or broken IdP (or a proxy
// in front of it) can put live tokens in any of those. Measured before this file existed: 45 of 83
// hostile token/introspect cases printed a token (malformed_response_cause_test.go).
//
// Three places, one rule — the SDK builds the text from what it knows (the lower type, the HTTP status,
// a code-shaped OAuth error) and withholds the rest:
//   - scrubCause: the cause the auth lane attaches in place of an x/oauth2 error.
//   - wireScrubTransport: the transport both lanes use, so wire bytes never enter a transport error.
//   - loginError: the admin lane's token request, whose error gocloak has already flattened to a string.

// responseFreeError stands in for a lower-library error whose text can carry the IdP's response. It
// keeps the lower type's name (for debugging) and a summary the SDK wrote.
type responseFreeError struct {
	typ string // the lower error's dynamic type, e.g. "*oauth2.RetrieveError"
	msg string
}

func (e *responseFreeError) Error() string { return e.typ + ": " + e.msg }

const withheldNote = " (detail withheld: it can quote the IdP's response)"

// scrubCause is what the auth lane attaches as an SDK error's Cause instead of an x/oauth2 error.
// Transport failures (*url.Error) and errors from beneath HTTP stay as they are — wireScrubTransport
// already withheld what net/http quotes, and keeping them keeps errors.Is(err, context.DeadlineExceeded)
// and errors.As(err, &net.Error) working. The OAuth error code is read from the original before this
// (AuthError.OAuthError, vetted against what the request sent), so nothing the caller relies on is lost.
func scrubCause(err error, sent ...string) error {
	var ue *url.Error
	var re *oauth2.RetrieveError
	switch {
	case err == nil, errors.As(err, &ue), belowHTTP(err):
		return err
	case errors.As(err, &re):
		msg := "token endpoint answered"
		if re.Response != nil {
			msg += " HTTP " + strconv.Itoa(re.Response.StatusCode)
		}
		// The same rule as the field (oauthErrorCode against what the request sent) — the shape alone let a code-shaped
		// echo of the secret ride here (measured 2026-11-11).
		if code := oauthErrorCode(re.ErrorCode, sent...); code != "" && !bodyCannotBeUsed(re.Body) {
			msg += ", error " + strconv.Quote(code)
		}
		return &responseFreeError{typ: fmt.Sprintf("%T", re), msg: msg + " (response body and error_description withheld)"}
	}
	return withheld(err)
}

// withheld keeps a lower error's type and its own opening words, and drops what it wrapped after them.
func withheld(err error) *responseFreeError {
	msg, cut := ownWords(err.Error())
	if cut {
		msg += withheldNote
	}
	return &responseFreeError{typ: fmt.Sprintf("%T", err), msg: msg}
}

// ownWords cuts a Go error string down to the words its package wrote. Go errors read
// "pkg: what happened: <wrapped detail>", and the detail is where response bytes get quoted — so the
// text stops before the second clause (before the first, when it does not open with a package name).
// A kept part that still quotes something or spans lines is dropped whole.
func ownWords(msg string) (string, bool) {
	kept := msg
	if head, rest, ok := strings.Cut(msg, ": "); ok {
		kept = head
		if isPkgName(head) {
			what, _, _ := strings.Cut(rest, ": ")
			kept = head + ": " + what
		}
	}
	if strings.ContainsAny(kept, "\"\n") {
		return "message withheld", true
	}
	return kept, kept != msg
}

func isPkgName(s string) bool {
	for _, r := range s {
		if (r < 'a' || r > 'z') && (r < '0' || r > '9') && !strings.ContainsRune("/._-", r) {
			return false
		}
	}
	return s != ""
}

// oauthCodeShaped reports whether s looks like an RFC 6749 error code. Every registered code, and every
// code Keycloak sends, is lowercase letters and underscores; a token is not — it carries digits,
// capitals or dots. Anything else is withheld rather than guessed at.
// ⚠️ The boundary is the shape, not the meaning: a server string of only [a-z_] passes wherever it
// sits (the `error` field, a code-shaped description segment, a hostile reason phrase — Grok leg,
// measured). That is the price of keeping the code; a JWT never has the shape, and a random token of
// 10+ base64url characters has it with probability at most (27/64)^10 ≈ 2e-4.
func oauthCodeShaped(s string) bool {
	if s == "" || len(s) > 64 {
		return false
	}
	for _, r := range s {
		if (r < 'a' || r > 'z') && r != '_' {
			return false
		}
	}
	return true
}

// oauthErrorCode is what AuthError.OAuthError carries for the server's `error` value s: s itself when it is shaped like
// an OAuth error code (oauthCodeShaped) and overlaps the non-empty codeSkeleton of no secret the request sent — neither
// contains the other, so a truncated, extended, lowercased or projected echo is withheld too — and "" (no code)
// otherwise. It never trims a value into a code ("invalid_client\r\n" is no code). ⚠️ `error` is response body too: an
// endpoint that echoes what it got puts the client secret, the refresh token or the code there. The field used to take
// the RFC 6749 §5.2 grammar (1*NQSCHAR, as .NET #710), which a Keycloak-style secret, a JWT and a form-encoded secret
// all are, and a lowercase-only secret has the code shape itself (measured 2026-11-11: oauth_error_code_echo_test.go).
// The price of the overlap: a secret that is a piece of a registered code ("client") withholds that code. An empty
// skeleton (an absent secret, or one with no code character) is not compared — it is a piece of every code.
func oauthErrorCode(s string, sent ...string) string {
	if !oauthCodeShaped(s) {
		return ""
	}
	for _, secret := range sent {
		skeleton := codeSkeleton(secret)
		if skeleton == "" {
			continue
		}
		if strings.Contains(s, skeleton) || strings.Contains(skeleton, s) {
			return ""
		}
	}
	return s
}

// codeSkeleton is what an echo that lowercases and keeps only code characters leaves of s: A–Z → a–z byte by byte
// (ASCII only, so the nine languages agree — a Unicode lowercase maps U+212A KELVIN SIGN to "k"), then every byte
// outside [a-z_] dropped (non-ASCII bytes too). An echo that also drops code characters is a subsequence and
// stays unseen.
func codeSkeleton(s string) string {
	b := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		c := s[i]
		if 'A' <= c && c <= 'Z' {
			c += 'a' - 'A'
		}
		if ('a' <= c && c <= 'z') || c == '_' {
			b = append(b, c)
		}
	}
	return string(b)
}

// asciiLower maps A–Z to a–z byte by byte and keeps every other byte, so the nine languages agree — a Unicode lowercase
// maps U+212A KELVIN SIGN to "k", and a rune-wise mapping turns bytes that are not UTF-8 into U+FFFD.
func asciiLower(s string) string {
	b := []byte(s)
	for i, c := range b {
		if 'A' <= c && c <= 'Z' {
			b[i] = c + ('a' - 'A')
		}
	}
	return string(b)
}

// belowHTTP reports whether err failed beneath HTTP — socket, DNS, TLS, timeout, cancellation, EOF.
// Those carry no bytes of a response, and callers match them with errors.Is/As, so they pass unchanged.
func belowHTTP(err error) bool {
	var ne net.Error
	var cv *tls.CertificateVerificationError
	var rh tls.RecordHeaderError
	return errors.As(err, &ne) || errors.Is(err, context.Canceled) ||
		errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) ||
		errors.As(err, &cv) || errors.As(err, &rh)
}

func scrubWire(err error) error {
	if err == nil || belowHTTP(err) {
		return err
	}
	return withheld(err)
}

// belowHTTPKey marks the context of an SDK call whose lower library turns the transport's error into text: the grants
// (x/oauth2 formats a token body's Read error with %v), the admin lane's login and its facade calls (gocloak folds every
// request error into APIError.Message). Without it a deadline that ends the exchange after the headers — the caller's, or
// the SDK's read timeout — loses errors.Is(err, context.DeadlineExceeded), which scrubCause above promises. Measured
// 2026-10-27: false for the three grants mid-body and for every admin call, true for Introspect and Validate, which keep
// the error themselves.
type belowHTTPKey int

// belowHTTPSlot keeps the first such error a request of the marked call meets, for the SDK error to carry as its cause.
// It also records whether the call's last request got its response in full (arrived · cut), which is what decides the
// error class: a response that arrived but is unusable is *AuthError, one that did not arrive is *TransportError (#935).
type belowHTTPSlot struct {
	err atomic.Pointer[error]
	// sent: the call reached the transport at all — a failure without it (x/oauth2 refusing an empty refresh token) sent
	// nothing, and stays *AuthError. arrived: the last request got a response (status line and headers). cut: a Read of
	// that response's body ended in an error that is not io.EOF — the transport, a deadline, broken framing, the size cap,
	// or a gzip stream cut short. ⚠️ A gzip body that does not decode is NOT counted here as the decider: a token request
	// records it as a refusal (tokencap.go errTokenResponseUndecodable — *AuthError, decision Q1, 2026-11-11), which
	// grantFailed · loginError read first. deflate and br are not decoded and arrive as raw bytes that fail as JSON
	// (*AuthError) — rust draws the same line (#951/#952 independent legs). status: the last response's code.
	sent, arrived, cut atomic.Bool
	status             atomic.Int64
	// watch: this call is a grant (oauthCtx). keepBody and captured are its last token-endpoint response's body
	// bytes, so the grant can read an OAuth `error` x/oauth2 left empty (it parses text/plain as a form) and refuse
	// a 200 whose media type is not application/json. began clears them for the next request of the same call. The
	// bytes reach an internal RetrieveError.Body that grantFailed drops; only the vetted code is exposed.
	watch, keepBody bool
	captured        []byte
	// media is the last response's Content-Type field value (contentTypeValue: every line joined with ", "; "" when the
	// header is absent). began clears it. The admin login reads it (loginRefused): a 200 token is one only when jsonMedia
	// says so. Grants decide that from keepBody instead, and at200's order — the OAuth `error` before this media type —
	// stays there.
	media string
	// bearer is what followed "Bearer " in the Authorization header of the last request ("" without one) — the token that
	// request sent, never a fresh read of the provider. began sets it. toSDKError withholds the server text of an admin error
	// that contains it (withholdsServerText, admin.go). It is never printed.
	bearer string
	// first3xx: the first 3xx any request of the marked call was answered with. began does not reset it (it resets arrived,
	// cut, status and media), so a later 2xx of the same call — a retry a consumer turned on through Raw() — cannot hide it. Only
	// the admin facade's call reads it (answered3xx), and a token request never lands in a facade call's slot: the facade
	// fetches its token before call marks the ctx, and the SDK's own login marks a slot of its own.
	first3xx atomic.Int64
}

// began starts the arrival record of req, a new request — the class follows the call's last request.
func (s *belowHTTPSlot) began(req *http.Request) {
	if s != nil {
		s.sent.Store(true)
		s.arrived.Store(false)
		s.cut.Store(false)
		s.status.Store(0)
		s.keepBody = false
		s.captured = nil
		s.media = ""
		s.bearer = ""
		if bearer, ok := strings.CutPrefix(req.Header.Get("Authorization"), "Bearer "); ok {
			s.bearer = bearer
		}
	}
}

// sentBearer is the bearer the marked call's last request sent ("" when none, or no slot).
func (s *belowHTTPSlot) sentBearer() string {
	if s == nil {
		return ""
	}
	return s.bearer
}

// wasSent reports whether any request of the marked call reached the transport.
func (s *belowHTTPSlot) wasSent() bool { return s != nil && s.sent.Load() }

// answered3xx is the error of an admin facade call that gocloak reports as a success although a request of the call was
// answered with a 3xx (first3xx), and nil otherwise; s is the slot call marked, never nil. gocloak's only error test is
// resty's IsError() (status > 399) and resty binds a result only for a 2xx, so a 3xx that net/http returned instead of
// following came back as a zero value and nil: Users.Get an empty *User, Search no users, Create the id "", Update and
// Delete nil (measured 2026-11-13 on 24 of the 25 facade calls; Realms.Update checked 2xx itself). net/http follows only a
// 301, 302, 303, 307 or 308 that carries a Location — and those the admin lane's errOnRedirect refuses, an error before
// this — and returns every other 3xx as it is, a 300 with a Location included. The error is a *gocloak.APIError with that
// status, so toSDKError classifies it as it does a 404 — an *AdminError carrying the code. The message is the SDK's (the
// code and Go's status text), never the server's reason phrase or body — so call converts it without toSDKError's
// withholding test, which would read a short bearer inside these words as an echo.
func (s *belowHTTPSlot) answered3xx() *gocloak.APIError {
	code := int(s.first3xx.Load())
	if code == 0 {
		return nil
	}
	return &gocloak.APIError{Code: code, Message: "answered " + strings.TrimSpace(strconv.Itoa(code)+" "+http.StatusText(code)) +
		", and a 3xx is not a success (the admin lane follows no redirect)"}
}

// fullyArrived reports whether the marked call's last request got a response whose body was not cut short. ⚠️ Not "the
// slot is empty": the slot keeps only errors from beneath HTTP and the context's, so broken chunked framing leaves it empty,
// and a connection closed before any response leaves it empty too — arrival is recorded positively instead.
func (s *belowHTTPSlot) fullyArrived() bool {
	return s != nil && s.arrived.Load() && !s.cut.Load()
}

// at200 is what a grant takes from x/oauth2's tok and err for the call s marks, once the status has decided: a token
// response is a success only at 200 (RFC 6749 §5.1 — registry token-success-status-range-divergent). x/oauth2 takes any
// 2xx as one (internal/token.go failureStatus), so a 201 carrying a usable token was handed out, cached by a provider and
// sent on admin requests (measured on main c4b5096a at 201 · 202 · 203 · 206 · 299). A token response that arrived in full
// at another 2xx fails as x/oauth2 fails a 400 with the same body — a *oauth2.RetrieveError with that status, which
// grantFailed turns into the 400's *AuthError — unless x/oauth2 returned one itself: the body carried an OAuth `error`, and
// that error already names the status and the code. A response that did not arrive in full, and every other status, keep
// what x/oauth2 returned (grantFailed classifies them as before; x/oauth2 already fails a 3xx).
//
// On a grant's token response whose media type is not application/json (keepBody) and that arrived in full, two more
// rules run, and only there. A 200 whose body is a JSON object with `error` present and neither null nor "" fails as
// that 400 does — x/oauth2 reads text/plain as a form, so the code is empty and a token beside it can be returned
// (measured). Any other such 200 is errTokenResponseContentType, with no code. A form-encoded `error` x/oauth2
// already parsed is not a JSON object, so it adds none: a 200 is a token only when the media type is
// application/json (jsonMedia). A non-200 whose RetrieveError has an empty code takes the code from the body (the same
// JSON object), including when the header is text/plain or absent. A body that is not a JSON object adds no code.
func (s *belowHTTPSlot) at200(tok *oauth2.Token, err error) (*oauth2.Token, error) {
	status := int(s.status.Load())
	if s.keepBody && s.fullyArrived() && status == http.StatusOK {
		// keepBody is only a token response whose media type is not application/json. A usable JSON object that names
		// an OAuth error fails as a 400 would. Anything else — not UTF-8, a repeated name, a form x/oauth2 already
		// turned into a RetrieveError — is not a token, and that code is not carried. The label is judged before the
		// bytes (errTokenResponseContentType).
		if !bodyCannotBeUsed(s.captured) {
			if _, named := oauthErrorNamed(s.captured); named {
				return nil, tokenOAuthError(status, s.captured, err)
			}
		}
		return nil, errTokenResponseContentType
	}
	var re *oauth2.RetrieveError
	if s.keepBody && s.fullyArrived() && errors.As(err, &re) && re.ErrorCode == "" {
		body := re.Body
		if len(body) == 0 {
			body = s.captured
		}
		if !bodyCannotBeUsed(body) {
			code, _ := oauthErrorMember(body)
			re.ErrorCode = code
		}
	}
	if !non200Success(status) || errors.As(err, &re) || (err != nil && !s.fullyArrived()) {
		return tok, err
	}
	code := ""
	if !bodyCannotBeUsed(s.captured) {
		code, _ = oauthErrorMember(s.captured)
	}
	return nil, &oauth2.RetrieveError{
		Response: &http.Response{StatusCode: status}, Body: s.captured, ErrorCode: code,
	}
}

// tokenOAuthError is the 400-shaped error for a 200 token body that names an OAuth error (oauthErrorNamed). x/oauth2's
// RetrieveError is kept when it already is one (application/json: it set the code). Otherwise — text/plain, or no
// Content-Type, which x/oauth2 did not read as that object — the error is a RetrieveError with that status, so
// grantFailed classifies it as the 400's *AuthError. A member that is not a string names an error and carries no code.
func tokenOAuthError(status int, body []byte, err error) error {
	var re *oauth2.RetrieveError
	if errors.As(err, &re) {
		return err
	}
	code, _ := oauthErrorMember(body)
	return &oauth2.RetrieveError{Response: &http.Response{StatusCode: status}, Body: body, ErrorCode: code}
}

// withBelowHTTP marks ctx and returns its slot.
func withBelowHTTP(ctx context.Context) (context.Context, *belowHTTPSlot) {
	s := new(belowHTTPSlot)
	return context.WithValue(ctx, belowHTTPKey(0), s), s
}

// belowHTTPSlotOf is the slot ctx carries, or nil.
func belowHTTPSlotOf(ctx context.Context) *belowHTTPSlot {
	s, _ := ctx.Value(belowHTTPKey(0)).(*belowHTTPSlot)
	return s
}

// keep records err (already scrubbed) when it ended a request of the marked call. ⚠️ A request whose context is done, or
// whose deadline has passed, records the context's error, not err: net/http enforces Client.Timeout on a transport it does
// not know (this one) with a context deadline **and** a Request.Cancel timer for the same instant, so the error the read
// sees is "context deadline exceeded" or the plain string "net/http: request canceled", by whichever timer fires first —
// and when Request.Cancel wins, ctx.Err() can still be nil for a moment (measured: with a ctx.Err() check alone, 3 of the
// 190 read-timeout cases in ten runs of cancel_identity_test.go lost the identity). Otherwise only an error from beneath
// HTTP is kept — anything else is withheld text that names no condition. io.EOF is the normal end.
func (s *belowHTTPSlot) keep(ctx context.Context, err error) {
	if s == nil || err == nil || errors.Is(err, io.EOF) {
		return
	}
	if cerr := ctx.Err(); cerr != nil {
		err = cerr
	} else if dl, ok := ctx.Deadline(); ok && !time.Now().Before(dl) {
		err = context.DeadlineExceeded
	} else if !belowHTTP(err) {
		return
	}
	s.err.CompareAndSwap(nil, &err)
}

// lost is the kept error when err — what the lower library returned — no longer carries it, and nil otherwise (nothing
// was kept, or err still answers errors.Is for it: a request refused before any response reaches x/oauth2 as *url.Error).
func (s *belowHTTPSlot) lost(err error) error {
	if s == nil {
		return nil
	}
	p := s.err.Load()
	if p == nil || errors.Is(err, *p) {
		return nil
	}
	return *p
}

// wireScrubTransport keeps bytes the server sent out of transport errors. net/http quotes what it could
// not parse — a reply that is not HTTP (`malformed HTTP response "<line>"`), a bad header or chunked
// trailer line (`malformed MIME header: missing colon: "<line>"`) — and that text reached callers
// through *url.Error, through x/oauth2, and flattened into gocloak's message. Both the RoundTrip error
// and the body's Read error pass through here; errors from beneath HTTP are returned as they are.
// It is also where a token response gets its size cap (tokencap.go) — both lanes' token requests pass here — and where a
// gzip body net/http left encoded is decoded first, so every bound above counts decoded bytes (decodedGzip).
type wireScrubTransport struct{ base http.RoundTripper }

func (t wireScrubTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	ctx := req.Context()
	if _, set := req.Header["User-Agent"]; !set { // x/oauth2 and the SDK's own requests set none; the admin lane has one
		req = req.Clone(ctx) // a RoundTripper must not change the request it is handed
		req.Header.Set("User-Agent", userAgent())
	}
	slot := belowHTTPSlotOf(ctx)
	slot.began(req)
	resp, err := t.base.RoundTrip(req)
	if err != nil {
		err = scrubWire(err)
		slot.keep(ctx, err)
		return resp, err
	}
	resp.Body = strictBody(ctx, resp.StatusCode, contentTypeValue(resp.Header), capTokenResponse(ctx, decodedGzip(resp, wireScrubBody{ReadCloser: resp.Body, ctx: ctx, slot: slot})))
	if slot != nil {
		slot.arrived.Store(true)
		slot.status.Store(int64(resp.StatusCode))
		if resp.StatusCode >= 300 && resp.StatusCode < 400 {
			slot.first3xx.CompareAndSwap(0, int64(resp.StatusCode))
		}
		// Grants only (watch). The token endpoint, not introspection: that path does not end in /token.
		// application/json is not buffered: x/oauth2 already parses it, and keeping the bytes pushed a 16 MiB
		// refusal from under 6 MiB allocated to over 9 (TestTokenResponseCapOnEveryLane). A text/plain body,
		// a form, or no Content-Type is what x/oauth2 does not parse as JSON. The capture is sized once from
		// Content-Length when the server sent one (never past the token cap); an unknown length doubles.
		// append's ~1.25 growth would sum every discarded buffer into TotalAlloc and miss that bound.
		slot.media = contentTypeValue(resp.Header)
		if slot.watch && strings.HasSuffix(req.URL.Path, "/protocol/openid-connect/token") {
			if !jsonMedia(slot.media) {
				slot.keepBody = true
				if cl := resp.ContentLength; cl > 0 {
					n := int(cl)
					if n > tokenResponseMaxBytes {
						n = tokenResponseMaxBytes
					}
					slot.captured = make([]byte, 0, n)
				}
			}
		}
		resp.Body = arrivalBody{ReadCloser: resp.Body, slot: slot}
	}
	return resp, nil
}

// arrivalBody is the outermost body of a marked call's response: a Read error that is not io.EOF means the response did
// not arrive in full, whichever layer ended it (the transport, the size cap, the gzip decoder) — see belowHTTPSlot.cut.
type arrivalBody struct {
	io.ReadCloser
	slot *belowHTTPSlot
}

func (b arrivalBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if n > 0 && b.slot != nil && b.slot.keepBody {
		b.slot.take(p[:n])
	}
	if err != nil && !errors.Is(err, io.EOF) && b.slot != nil {
		b.slot.cut.Store(true)
	}
	return n, err
}

// take appends p to the grant's captured token body. A buffer already sized from Content-Length (RoundTrip) is
// filled in place. Otherwise it doubles, and never past the token cap: append's ~1.25 growth copies every chunk
// into a new buffer, and TotalAlloc then counts each discarded one (a 16 MiB text/plain refusal, of which only
// the first 1 MiB is read, allocated ~9 MiB against capAllocBound).
func (s *belowHTTPSlot) take(p []byte) {
	need := len(s.captured) + len(p)
	if need > cap(s.captured) {
		n := cap(s.captured)
		if n < 512 {
			n = 512
		}
		for n < need {
			if n > tokenResponseMaxBytes/2 {
				n = tokenResponseMaxBytes
				break
			}
			n *= 2
		}
		if n < need {
			n = need
		}
		buf := make([]byte, len(s.captured), n)
		copy(buf, s.captured)
		s.captured = buf
	}
	s.captured = append(s.captured, p...)
}

// CloseIdleConnections lets http.Client.CloseIdleConnections reach the pooled transport (Close relies on it).
func (t wireScrubTransport) CloseIdleConnections() {
	if c, ok := t.base.(interface{ CloseIdleConnections() }); ok {
		c.CloseIdleConnections()
	}
}

// wireScrubBody scrubs the body's Read errors and keeps the one that ended a marked call's request in its slot (keep).
type wireScrubBody struct {
	io.ReadCloser
	ctx  context.Context
	slot *belowHTTPSlot
}

// Read returns io.EOF itself (belowHTTP), so callers comparing err == io.EOF still see the end. A gzip decoder's verdict on
// the bytes (net/http's reader sits below this body) passes as it is too — its text is the decoder's own and quotes nothing
// the server sent, and the token cap above turns it into errTokenResponseUndecodable (tokencap.go, decision Q1).
func (b wireScrubBody) Read(p []byte) (int, error) {
	n, err := b.ReadCloser.Read(p)
	if undecodable(err) {
		return n, err
	}
	err = scrubWire(err)
	b.slot.keep(b.ctx, err)
	return n, err
}

// loginError is the error of the admin lane's token request, without the IdP's words. A response that arrived in full is
// *AuthError whatever its status, and one that did not (none came, its body was cut short or ended by a deadline, or it
// went over the cap) is *TransportError — the grant lane's classes (grantFailed, #935). ⚠️ **Never *AdminError**: its Is
// matches a token endpoint's 404 · 403 · 409 against ErrNotFound · ErrForbidden · ErrConflict, so a failed token refresh
// read as "the user is gone" with no admin request sent (measured 2026-11-05 — TestAdminTokenFailureNeverMatchesAdminSentinels;
// it was *AdminError for a status and *TransportError without one, a refused redirect included). gocloak flattens a failed
// token response into APIError.Message as "<status line>: <error>: <errorMessage>: <error_description>", so the parts cannot
// be told apart; the message is rebuilt from the status code and the first part oauthErrorCode lets through against what
// the login sent (sent — an echoed lowercase secret is code-shaped: it reached Msg, measured 2026-11-11). OAuthError is not
// read from those parts — which part it is cannot be told — but from the body itself, which the transport kept
// (loginBody.refuse · carried in loginRefused). On a refused redirect net/http names the redirect
// target, which the IdP chose — it is dropped the same way. Without a status, the cause is the error the transport kept
// in below when gocloak dropped it (a deadline that ended the exchange), so errors.Is still finds it.
func loginError(err error, capped *atomic.Bool, strict *bodyRefusal, below *belowHTTPSlot, kept *loginBody, sent ...string) error {
	typ := fmt.Sprintf("%T", err)
	// A body that is not UTF-8, holds an unpaired surrogate escape or does not decode arrived and is unusable (tokencap.go)
	// — checked first, because the check withheld the EOF that below's arrival mark waits for.
	if why := strict.reason(); why != nil && !capped.Load() {
		msg := "client-credentials login failed: " + why.Error()
		return &AuthError{Msg: msg, Cause: &responseFreeError{typ: typ, msg: msg}}
	}
	var apiErr *gocloak.APIError
	if errors.As(err, &apiErr) && apiErr.Code != 0 && !capped.Load() {
		message := apiErr.Message
		// A body that cannot be used carries no code, including the one gocloak copied into its message.
		if kept != nil && kept.unusable.Load() {
			message = ""
		}
		return loginStatusError(apiErr.Code, message, typ, sent...)
	}
	msg := err.Error()
	refused := ": " + errBackChannelRedirect.Error()
	redirect := strings.HasSuffix(msg, refused)
	if redirect {
		head, _, _ := strings.Cut(msg, ": ")
		msg = head + refused + " (redirect target withheld)"
	}
	if lost := below.lost(err); lost != nil {
		return &TransportError{Msg: msg, Cause: lost}
	}
	// No status from gocloak, but the response came in full — a body that is not the token JSON (gocloak drops the status
	// when resty cannot decode a JSON-labelled error body, so a 503 page labelled JSON lands here), or a redirect this lane
	// refuses. The status is the slot's; gocloak's words are not kept — the decoder quotes a number it could not fit
	// (measured: "cannot unmarshal number 98765432109876543210987654321 into Go struct field JWT.expires_in").
	if !capped.Load() && below.fullyArrived() {
		status := int(below.status.Load())
		amsg := "client-credentials login failed: HTTP " + strconv.Itoa(status) + " " + http.StatusText(status)
		if redirect {
			amsg += refused + " (redirect target withheld)"
		} else {
			amsg += ": unusable token response (body withheld)"
		}
		return &AuthError{Msg: amsg, Cause: &responseFreeError{typ: typ, msg: amsg}}
	}
	return &TransportError{Msg: msg, Cause: &responseFreeError{typ: typ, msg: msg}}
}

// loginStatusError is the admin login's *AuthError for a token response that carries an error: the status, then the first
// part of gocloak's message for it — "<status line>: <error>: <errorMessage>: <error_description>" — that oauthErrorCode
// lets through against sent. typ names the lower value the cause stands in for.
func loginStatusError(status int, message, typ string, sent ...string) *AuthError {
	msg := "client-credentials login failed: HTTP " + strconv.Itoa(status) + " " + http.StatusText(status)
	if parts := strings.Split(message, ": "); len(parts) > 1 {
		for _, p := range parts[1:] {
			if oauthErrorCode(p, sent...) != "" {
				msg += ": " + p
				break
			}
		}
	}
	return &AuthError{Msg: msg, Cause: &responseFreeError{typ: typ, msg: msg + " (response body withheld)"}}
}

// loginRefused is the admin login's verdict on what gocloak returned — jwt and err — and nil when jwt holds a token to use.
//   - A 2xx whose body carries an OAuth `error` is that error, before anything else is looked at (kept, which the transport
//     filled — readLoginBody in adminbody.go): gocloak binds a 2xx into its JWT, which has no field for `error`, so such a
//     response came back as a success, and the admin request went out with its access token (registry
//     auth-2xx-error-code-divergent). It takes the form of a status that carries an error (loginStatusError) and carries
//     the code in OAuthError too — unlike loginError, it read the body whole, so which member is the code can be told.
//   - Then a 200 whose media type is not application/json (jsonMedia — the grant's predicate, not a second one) and that
//     arrived in full: the same refusal as a grant, no code, the message ending with errTokenResponseContentType. Judged
//     before gocloak's failure, so a text/plain body that is not UTF-8 still ends there, and after a named OAuth error, so
//     a 200 text/plain body that names one still carries the code. A refused grant returns here, before a token is cached,
//     so no admin request is sent.
//   - Then gocloak's own failure (loginError). A body that cannot be used (kept.unusable) contributes no code from
//     gocloak's message.
//   - Then a 2xx other than 200: a token response is a success only at 200 (RFC 6749 §5.1 — registry
//     token-success-status-range-divergent), and gocloak takes any status below 400, so a 201 carrying a usable token was
//     cached and sent on admin requests (measured on main c4b5096a). It fails as a 400 with the same body does — the
//     status, and no code: a body that named one was the first case. A 200 that is application/json but has no access
//     token stays the next case.
//   - Then a JWT without an access token: gocloak reports a non-2xx it can still unmarshal as success — a 3xx surfaced by
//     noFollowRedirect, or any body without an access_token, yields a zero-value JWT and a nil error. Handing that upward
//     would install an **empty bearer token** on every admin request. Measured: a 302 on the token endpoint returned
//     ("", nil) before this check.
//
// gocloak's failure and the empty JWT carry the code an error-status body named, as the grants do at any status
// (kept.carried — registry oauth-error-code-surface-divergent: OAuthError was empty on a 400 · 401 while the 2xx form above
// carried it).
func loginRefused(jwt *gocloak.JWT, err error, capped *atomic.Bool, strict *bodyRefusal, below *belowHTTPSlot,
	kept *loginBody, sent ...string) error {
	// A private_key_jwt signing failure sent nothing: it is handed on as it is (client_assertion.go signingRefused).
	if refusal := signingRefused(err); refusal != nil {
		return refusal
	}
	if found := kept.found.Load(); found != nil {
		var lower any = jwt
		if err != nil {
			lower = err
		}
		refused := loginStatusError(found.status, found.message, fmt.Sprintf("%T", lower), sent...)
		refused.OAuthError = oauthErrorCode(found.value, sent...)
		return refused
	}
	// The label is judged before a body gocloak could not use, so a 200 text/plain that is not UTF-8 ends with the
	// Content-Type refusal rather than the byte check. A usable object that names an error was the case above.
	if status := int(below.status.Load()); below.fullyArrived() && status == http.StatusOK && !jsonMedia(below.media) {
		return &AuthError{Msg: "client-credentials login failed: " + errTokenResponseContentType.Error(), Cause: errTokenResponseContentType}
	}
	if err != nil {
		return kept.carried(loginError(err, capped, strict, below, kept, sent...), sent...)
	}
	if status := int(below.status.Load()); non200Success(status) {
		return loginStatusError(status, "", fmt.Sprintf("%T", jwt), sent...)
	}
	if jwt == nil || jwt.AccessToken == "" {
		return kept.carried(&AuthError{Msg: "client-credentials login returned no access token"}, sent...)
	}
	return nil
}
