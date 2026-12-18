package keycloak

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync/atomic"
	"unicode/utf8"

	"github.com/Nerzal/gocloak/v13"
)

// adminErrorBodyMaxBytes caps the error body (status 3xx and up) the admin lane reads. gocloak reads an error body only to
// build an error message, so it borrows the token-response cap. Success bodies (listings) are not capped — they are
// legitimately large.
const adminErrorBodyMaxBytes = tokenResponseMaxBytes

// adminNoBodyKey marks the context of a facade call that reads no success body: Create reads only the Location header,
// Update and Delete read nothing. Only the facade sets it (withoutBody). ⚠️ It is not a rule on the response's shape:
// gocloak methods a Raw() consumer can call do read such bodies — CreateClientRepresentation binds a 201's body (the
// created client) and UpdateGroupManagementPermissions binds a PUT's 200 — so ending every 201 or PUT answer broke them.
type adminNoBodyKey int

// withoutBody marks ctx for a facade call that reads no success body.
func withoutBody(ctx context.Context) context.Context {
	return context.WithValue(ctx, adminNoBodyKey(0), true)
}

// adminFacadeReadKey marks a facade read with its adminShape. call sets it; Raw() does not go through call, so it stays
// unmarked.
type adminFacadeReadKey int

// adminShape is the top-level JSON value a facade read's 2xx body must hold, as the byte that value starts with: a
// listing's is an array, a get's an object — Keycloak 26.6 answers all ten reads that way. A call that reads no success
// body (its requests carry withoutBody) has none, so no body could hold it.
type adminShape byte

const (
	adminNoBody adminShape = 0
	adminArray  adminShape = '['
	adminObject adminShape = '{'
)

// markFacadeRead marks ctx as a facade read, whose 2xx body must be application/json, UTF-8 JSON text and a top-level
// value of shape.
func markFacadeRead(ctx context.Context, shape adminShape) context.Context {
	return context.WithValue(ctx, adminFacadeReadKey(0), shape)
}

// errAdminBodyNotUTF8 is the read error for a facade 2xx body that is not application/json, not UTF-8 JSON text, or
// not the read's shape. It quotes no body byte.
var errAdminBodyNotUTF8 = errors.New("admin response is not UTF-8 JSON")

// loginBodyKey marks the context of the admin lane's own token request — newAdminClient's token source sets it, nothing
// else does. adminBodyTransport reads that request's 2xx body itself (readLoginBody) and records the OAuth `error` member
// in it: gocloak binds a 2xx into its JWT, which has no field for `error`, so a token response carrying one came back as a
// success — with its access token when it held one, which the admin request then carried (registry
// auth-2xx-error-code-divergent, measured on main 350836b9).
type loginBodyKey int

// loginBody is the record of the admin login's last response: what readLoginBody found when it was a 2xx whose body names
// an OAuth `error` (oauthErrorNamed, tokencap.go), and nil otherwise — and, when it was an error status (3xx and up), the
// `error` member its body names (refused, recorded by refuse). It follows the last request, as belowHTTPSlot does —
// RoundTrip clears it before each.
type loginBody struct {
	found    atomic.Pointer[loginErrorBody]
	refused  atomic.Pointer[string]
	unusable atomic.Bool // the body cannot be used, so no code is taken from it or from gocloak's message
}

// loginErrorBody is such a 2xx: its status, the `error` member's value ("" when it is no string), and the message gocloak builds for a status that
// carries an error — the status, then the error, errorMessage and error_description members (gocloak's
// HTTPErrorResponse), joined by ": " — which loginStatusError (cause.go) reads as it reads gocloak's.
type loginErrorBody struct {
	status         int
	value, message string
}

// withLoginBody marks ctx as the admin login's and returns its record.
func withLoginBody(ctx context.Context) (context.Context, *loginBody) {
	kept := new(loginBody)
	return context.WithValue(ctx, loginBodyKey(0), kept), kept
}

// clear forgets the last response's record; a request that is not the admin login's has none (nil).
func (k *loginBody) clear() {
	if k != nil {
		k.found.Store(nil)
		k.refused.Store(nil)
		k.unusable.Store(false)
	}
}

// refuse records the `error` member of the admin login's error-status body b (oauthErrorMember) — the code a refusal of the
// login carries in OAuthError (carried, cause.go — registry oauth-error-code-surface-divergent); a request that is not the
// login's has no record (nil), and a body that names none leaves it empty.
func (k *loginBody) refuse(b []byte) {
	if k == nil {
		return
	}
	if bodyCannotBeUsed(b) {
		k.unusable.Store(true)
		return
	}
	if value, ok := oauthErrorMember(b); ok {
		k.refused.Store(&value)
	}
}

// carried is refusal with the code the login's error-status body named (refuse) in OAuthError, when oauthErrorCode lets it
// through against sent — as the grants carry it at any status. A refusal that is not *AuthError (no response, over the
// cap) carries none, and neither does one whose body named no `error`. Its message is unchanged.
func (k *loginBody) carried(refusal error, sent ...string) error {
	var ae *AuthError
	if value := k.refused.Load(); value != nil && errors.As(refusal, &ae) {
		ae.OAuthError = oauthErrorCode(*value, sent...)
	}
	return refusal
}

// readLoginBody reads the admin login's 2xx body here, as boundError reads an error body — at most one byte past the token
// cap, which the cap below has refused by then (tokencap.go) — so the OAuth `error` member gocloak's JWT drops can be
// seen, and records it in kept; resty is then handed the same bytes. A read error becomes the error of the body resty
// reads, as in boundError, so loginError judges it as before. Reading here rather than recording what resty reads keeps a
// refused 16 MiB body to one copy of the cap (TestTokenResponseCapOnEveryLane bounds what refusing it allocates).
func readLoginBody(resp *http.Response, kept *loginBody) {
	b, err := io.ReadAll(io.LimitReader(resp.Body, tokenResponseMaxBytes+1))
	_ = resp.Body.Close()
	if err != nil {
		resp.Body = io.NopCloser(failedRead{err})
		return
	}
	if !bodyCannotBeUsed(b) {
		if value, named := oauthErrorNamed(b); named {
			// The members gocloak reads from an error body; one of another type is skipped, as gocloak's decoder skips it — an
			// `error` that is no string names an error all the same, with no code (token-response-residual-divergence A).
			var e gocloak.HTTPErrorResponse
			_ = json.Unmarshal(b, &e)
			kept.found.Store(&loginErrorBody{status: resp.StatusCode, value: value,
				message: strconv.Itoa(resp.StatusCode) + ": " + e.String()})
		}
	}
	resp.Body = io.NopCloser(bytes.NewReader(b))
}

// adminBodyTransport bounds what the admin lane reads of a response body. resty reads every body to its end before gocloak
// looks at it — measured (2026-10-25, the registry's admin-response-body-unbounded rescan): a create whose 201 carried
// 64 MiB was read in full, a 404 with 64 MiB was read in full (165 MB allocated by one call), and a 201 whose body stalled
// after the headers turned a create that already had its Location into a *TransportError at the read timeout. So the end
// is set here, below resty:
//   - an error body (status 3xx and up) is read here, at most one byte past adminErrorBodyMaxBytes (boundError);
//   - a 2xx answering a facade call marked by withoutBody ends at once;
//   - a 2xx answering the admin login (marked by withLoginBody) is read here too, so its OAuth `error` can be seen
//     (readLoginBody);
//   - a 2xx answering a facade read (markFacadeRead, set in call) is kept only when its media type is application/json
//     (jsonMedia) and its bytes, read to their end, are UTF-8 JSON text: no leading EF BB BF, utf8.Valid, no 0x00,
//     json.Valid (so not empty), a top-level value of the read's adminShape, and a listing's elements objects
//     (onlyObjects). Otherwise the body resty reads fails with errAdminBodyNotUTF8 (readFacadeUTF8). Raw() is
//     unmarked, so its body is left as it is;
//   - any other success body is left as it is.
//
// A facade request (marked by call — every facade call goes through it) is sent with Accept-Encoding: identity, whatever
// the resty client carries (a consumer can set Accept-Encoding there through Raw()): net/http then neither asks for gzip
// nor decodes one. A facade read's 2xx whose body came content-coded anyway is refused unread (contentCoded) — measured
// on main 44847300, a 2xx gzip of 65,268 B on the wire was inflated to 67,108,876 B and returned (TotalAlloc +331 MB for
// one call). Raw() requests are not touched. An error body is still decoded below and then capped (boundError).
//
// A body closed before its end is read no further: on HTTP/1.1 net/http drops the connection rather than drain it, on
// HTTP/2 it resets only that stream. The admin token request's error body passes this bound and the token cap
// (tokencap.go) both: the two are equal, and the token cap looks one byte past its cap within the read that reaches it, so
// it still refuses an oversized one. ⚠️ Lowering this bound below the token cap would turn that refusal into a cut.
type adminBodyTransport struct{ base http.RoundTripper }

func (t adminBodyTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	kept, _ := req.Context().Value(loginBodyKey(0)).(*loginBody)
	kept.clear() // the record follows the login's last request
	shape, facadeRead := req.Context().Value(adminFacadeReadKey(0)).(adminShape)
	if facadeRead {
		req = req.Clone(req.Context()) // a RoundTripper must not change the request it is handed
		req.Header.Set("Accept-Encoding", "identity")
	}
	resp, err := t.base.RoundTrip(req)
	if err != nil || resp.Body == nil {
		return resp, err
	}
	keepCreated(req, resp) // a facade create reads its id from the 2xx's Location and this URL (admincreate.go)
	switch {
	case resp.StatusCode >= 300:
		kept.refuse(boundError(resp)) // the login's error body names its OAuth code (oauth-error-code-surface-divergent)
	case req.Context().Value(adminNoBodyKey(0)) != nil:
		resp.Body = endedBody{resp.Body}
	case kept != nil:
		readLoginBody(resp, kept)
	case facadeRead:
		readFacadeUTF8(resp, shape)
	}
	return resp, nil
}

// readFacadeUTF8 hands resty a facade read's 2xx body only when its media type is application/json — the token
// responses' judge, jsonMedia, on every Content-Type line joined (contentTypeValue), so no Content-Type is not — and its
// bytes, read to their end (no cap — a listing is legitimately large), are UTF-8 JSON text. A refused label is judged
// before the bytes: the body is closed unread. A leading BOM is valid UTF-8 (U+FEFF) and is still refused. A 0x00 byte
// is valid UTF-8 and is still refused. An empty or whitespace-only body is not JSON text (RFC 8259 §2), and neither is
// "not json" — that refusal is the same fixed text, so no message carries encoding/json's "invalid character 'o'"
// (registry go-admin-not-json-quotes-byte). Every refusal is errAdminBodyNotUTF8. A read error stays the error of the
// body resty reads, as boundError does. Before this, resty read a text/plain or label-less 2xx as nothing to bind — the
// facade returned an empty value and no error — and bound application/problem+json (measured on main f43ec4f5).
//
// A kept body goes to resty labelled bare application/json: resty binds a 2xx only when its own pattern reads the label
// as JSON, and that pattern refuses values jsonMedia takes — "application/json ;charset=utf-8" came back as an empty
// value (measured). The charset has no effect on a UTF-8 JSON body.
//
// A 204 is refused whatever came with it: it cannot contain content (RFC 9110 §15.3.5), so it holds no JSON text. An
// HTTP/2 server can send DATA after a 204's HEADERS and Go's h2 client keeps them, while resty returns before binding a
// 204 — a 204 carrying valid JSON came back as an empty value with no error (TestAdminRestCharsetNoContent204).
//
// JSON text whose top-level value is not shape — the first byte after JSON whitespace — is refused with the same fixed
// text: null for any read, an object or a scalar for a listing, an array or a scalar for a get. Before, a null came back
// as an empty list or a zero value with no error, and the others failed quoting encoding/json ("cannot unmarshal object
// into Go value of type …" — TestAdminRestCharsetShapeRefused). So is a listing with an element that is not an object
// (onlyObjects): a null element came back as a nil in the list with no error, the others quoted encoding/json
// (TestAdminRestCharsetElementRefused). What an element holds is not judged.
//
// A body that came content-coded (contentCoded) is refused the same way, unread: it is never decoded, so a small gzip
// cannot become a large listing. The lazy decoder below (decodedGzip) reads nothing before the first Read, and closing
// the body runs none. This is no byte cap: an uncoded listing is still read to its end.
func readFacadeUTF8(resp *http.Response, shape adminShape) {
	if resp.StatusCode == http.StatusNoContent || contentCoded(resp) || !jsonMedia(contentTypeValue(resp.Header)) {
		_ = resp.Body.Close()
		resp.Body = io.NopCloser(failedRead{errAdminBodyNotUTF8})
		return
	}
	b, err := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if err != nil {
		resp.Body = io.NopCloser(failedRead{err})
		return
	}
	if bytes.HasPrefix(b, []byte{0xEF, 0xBB, 0xBF}) || bytes.Contains(b, []byte{0}) || !utf8.Valid(b) || !json.Valid(b) ||
		bytes.TrimLeft(b, " \t\r\n")[0] != byte(shape) || // json.Valid: some value follows the whitespace
		shape == adminArray && !onlyObjects(b) {
		resp.Body = io.NopCloser(failedRead{errAdminBodyNotUTF8})
		return
	}
	resp.Header.Set("Content-Type", "application/json")
	resp.Body = io.NopCloser(bytes.NewReader(b))
}

// contentCoded reports whether resp's body came with a content coding other than identity: a Content-Encoding field
// naming one (every line, every comma-separated coding, ASCII case ignored), or a gzip coding a layer below already
// undid — net/http's own or decodedGzip's, both of which drop the field and set Uncompressed.
func contentCoded(resp *http.Response) bool {
	if resp.Uncompressed {
		return true
	}
	for _, line := range resp.Header.Values("Content-Encoding") {
		for _, coding := range strings.Split(line, ",") {
			if c := asciiLower(trimSPHTAB(coding)); c != "" && c != "identity" {
				return true
			}
		}
	}
	return false
}

// onlyObjects reports whether every element of b's top-level array is an object. b must be valid JSON text whose
// top-level value is an array (readFacadeUTF8 has checked both), so one pass over its bytes is enough: outside strings,
// the first byte after JSON whitespace that follows the array's own `[` or a `,` at depth 1 starts an element — or is the
// `]` of an empty array.
func onlyObjects(b []byte) bool {
	depth, inString, escaped, element := 0, false, false, false
	for _, c := range b {
		if inString {
			switch {
			case escaped:
				escaped = false
			case c == '\\':
				escaped = true
			case c == '"':
				inString = false
			}
			continue
		}
		if c == ' ' || c == '\t' || c == '\r' || c == '\n' {
			continue
		}
		if element {
			if c != '{' && c != ']' {
				return false
			}
			element = false
		}
		switch c {
		case '"':
			inString = true
		case '[', '{':
			depth++
			element = depth == 1
		case ']', '}':
			depth--
		case ',':
			element = depth == 1
		}
	}
	return true
}

// boundError reads an error body to its end or one byte past the cap, so what resty is handed is settled before it looks.
// A body past the cap is cut to the cap and loses its media type. ⚠️ Cutting alone is not enough: resty parses a JSON
// error body into gocloak's error value, a cut one fails that parse, and gocloak then reports the parse failure instead of
// the status — measured, a 404 whose 2 MiB JSON body was cut came back as a *TransportError, so ErrNotFound stopped
// matching. Without a media type resty parses nothing and the answer keeps its status. A read error (the token cap's
// refusal, a timeout) becomes the error of the body resty reads. The bytes counted are decoded ones — a gzip body net/http
// left encoded was decoded below this transport (decodedGzip). It returns the bytes resty is handed, nil after a read error.
func boundError(resp *http.Response) []byte {
	b, err := io.ReadAll(io.LimitReader(resp.Body, adminErrorBodyMaxBytes+1))
	_ = resp.Body.Close()
	if err != nil {
		resp.Body = io.NopCloser(failedRead{err})
		return nil
	}
	if len(b) > adminErrorBodyMaxBytes {
		b = b[:adminErrorBodyMaxBytes]
		resp.Header.Del("Content-Type")
	}
	resp.Body = io.NopCloser(bytes.NewReader(b))
	return b
}

// failedRead is a body whose every Read fails with err.
type failedRead struct{ err error }

func (r failedRead) Read([]byte) (int, error) { return 0, r.err }

// CloseIdleConnections lets http.Client.CloseIdleConnections reach the pooled transport, as wireScrubTransport does.
func (t adminBodyTransport) CloseIdleConnections() {
	if c, ok := t.base.(interface{ CloseIdleConnections() }); ok {
		c.CloseIdleConnections()
	}
}

// endedBody reports the end at once without asking the body for anything. Close closes the body.
type endedBody struct{ io.ReadCloser }

func (endedBody) Read([]byte) (int, error) { return 0, io.EOF }
