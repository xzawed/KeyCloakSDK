package keycloak

import (
	"context"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"
	"unicode/utf8"
)

// createdKey marks the context of a facade create. The admin transport keeps, for the 2xx that answers it, the Location
// and the URL the request went to (adminBodyTransport); created reads the id from those, not from gocloak's return value —
// gocloak's getID is the last "/" piece of the raw header, so a relative Location was not resolved, a query or a fragment
// stayed in the id, and another collection's id came back as this one's (registry admin-create-relative-location).
type createdKey int

// createdAnswer is what the transport kept for a facade create's 2xx.
type createdAnswer struct {
	location string // "" when the answer had none
	sentTo   *url.URL
}

// createdSlot holds the last 2xx answer of the marked create.
type createdSlot struct{ answer atomic.Pointer[createdAnswer] }

// keepCreated records resp — a 2xx answering req — in the slot req's context carries, if any.
func keepCreated(req *http.Request, resp *http.Response) {
	if s, _ := req.Context().Value(createdKey(0)).(*createdSlot); s != nil && resp.StatusCode/100 == 2 {
		s.answer.Store(&createdAnswer{location: resp.Header.Get("Location"), sentTo: req.URL})
	}
}

// created runs a facade create through run and returns the id the Location of its 2xx names (createdID). fn gets ctx with
// the create marked and withoutBody — a create reads no success body. "" — no id — is not an error: a create whose answer
// names none returns ("", nil), as one without a Location always did. sent is the id the posted representation carries —
// only Clients.Create passes one, since Keycloak stores a sent client id verbatim (it refuses a sent user id with 400 and
// reads a sent group id as a move, so Users and Groups pass ""). When the Location names an id and sent is not empty,
// sent is that id: the Location keeps valid %XX triples of it while encoding the rest, so only the sent value is exact.
func created(ctx context.Context, facade *AdminClient, sent string, fn func(context.Context) error) (string, error) {
	s := new(createdSlot)
	ctx = context.WithValue(ctx, createdKey(0), s)
	if err := run(ctx, facade, func(ctx context.Context) error { return fn(withoutBody(ctx)) }); err != nil {
		return "", err
	}
	a := s.answer.Load()
	if a == nil {
		return "", nil
	}
	id := createdID(a.location, a.sentTo)
	if id != "" && sent != "" {
		return sent, nil
	}
	return id, nil
}

// createdID is the id a create's Location names — the same rule in the eight SDKs whose creates return one (PHP's return
// nothing): the value, trimmed of SP and HTAB, resolved against the URL the create was sent to (RFC 9110 §10.2.2 — a
// relative one too), then the last segment of the resolved path (EscapedPath; one trailing "/" ignored), whose segment
// before it must be the collection the create posted to, percent-decoded (decodedSegment). Never the query or the
// fragment. "" — no id — when the value is empty or does not parse (url.Parse refuses a bad escape), or the resolved path
// names no id in that collection (another collection's id included).
func createdID(location string, sentTo *url.URL) string {
	location = strings.Trim(location, " \t")
	if location == "" {
		return ""
	}
	ref, err := url.Parse(location)
	if err != nil {
		return ""
	}
	collection, id, ok := lastSegments(sentTo.ResolveReference(ref).EscapedPath())
	_, posted, _ := lastSegments(sentTo.EscapedPath())
	if !ok || id == "" || collection != posted {
		return ""
	}
	return decodedSegment(id)
}

// decodedSegment is seg percent-decoded — each "%" followed by two hex digits (either case) becomes one byte, nothing else
// changes ("+" stays "+") — when that succeeds and the bytes are valid UTF-8 (overlong forms and surrogates are not);
// otherwise seg as it came. url.PathUnescape refuses a bad escape but does not check UTF-8, hence utf8.ValidString.
func decodedSegment(seg string) string {
	if s, err := url.PathUnescape(seg); err == nil && utf8.ValidString(s) {
		return s
	}
	return seg
}

// lastSegments is the last two segments of a URL path, one trailing "/" ignored; ok is false when it has one only.
func lastSegments(path string) (before, last string, ok bool) {
	head, last, ok := cutLast(strings.TrimSuffix(path, "/"))
	if !ok {
		return "", last, false
	}
	_, before, _ = cutLast(head)
	return before, last, true
}

// cutLast cuts s around its last "/" — ok is false, and after is all of s, when it has none.
func cutLast(s string) (before, after string, ok bool) {
	i := strings.LastIndexByte(s, '/')
	if i < 0 {
		return "", s, false
	}
	return s[:i], s[i+1:], true
}
