package keycloak

import (
	"context"
	"unicode/utf8"
)

// dotSegment is the message of a facade call refused for its path value — the same words in the nine SDKs.
const dotSegment = `admin request failed: a path segment cannot be "." or ".."`

// unencodableSegment is the message of a facade call refused because the value is not well-formed UTF-8 (0xFF, a truncated
// or overlong sequence, WTF-8 surrogate bytes ED A0..BF xx) — it has no encoding to write as %XX, and sent as is it would
// put bytes on the wire no UTF-8 reader accepts.
const unencodableSegment = `admin request failed: a path segment has no valid UTF-8 encoding`

// pathSegment turns a caller value (an id, a role name, a realm name) into the one path segment the facade sends: "." and
// ".." are refused with *TransportError and no cause (sent, they are dot segments — an HTTP client that resolves them
// folds the request onto the realm path, and Keycloak 26.6 answers `DELETE /admin/realms/<realm>/` by deleting the realm);
// a value that is not valid UTF-8 is refused the same way (*TransportError, no cause, the value never quoted);
// any other value is its bytes with every byte outside RFC 3986 unreserved (A-Z a-z 0-9 - . _ ~) written as uppercase %XX.
//
// gocloak builds the URL by concatenation and resty and net/http send the encoded segment unchanged (url.Parse keeps it in
// RawPath, which RequestURI writes back as is) — measured by admin_path_segment_test.go on the raw request target. Not
// url.PathEscape: it leaves `:` `@` `&` `=` `+` `$` and dot segments as they are. It lives here, not in the facade files:
// those are left out of the unit coverage gate.
func pathSegment(value string) (string, error) {
	if value == "." || value == ".." {
		return "", &TransportError{Msg: dotSegment}
	}
	if !utf8.ValidString(value) {
		return "", &TransportError{Msg: unencodableSegment}
	}
	return percentEncode(value, false), nil
}

// percentEncode writes s's bytes with RFC 3986 unreserved (A-Z a-z 0-9 - . _ ~) kept — and ' too when keepApostrophe —
// and every other byte as uppercase %XX. The one encoder behind pathSegment (admin paths) and issuerSegment (the realm
// in `iss`), which differ only in '.
func percentEncode(s string, keepApostrophe bool) string {
	const hex = "0123456789ABCDEF"
	out := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		c := s[i]
		if 'A' <= c && c <= 'Z' || 'a' <= c && c <= 'z' || '0' <= c && c <= '9' ||
			c == '-' || c == '.' || c == '_' || c == '~' || c == '\'' && keepApostrophe {
			out = append(out, c)
			continue
		}
		out = append(out, '%', hex[c>>4], hex[c&15])
	}
	return string(out)
}

// realmPath is a.realm — the configured realm, or in a view the one ForRealm was given — as the path segment every
// realm-scoped facade call (users · clients · roles · groups) sends: issuerSegment, the encoding the auth lane's URLs and the admin self-grant use (`%2e%2e` → `%252e%252e`,
// `my realm` → `my%20realm`). gocloak concatenates it unescaped and url.Parse keeps it in RawPath, so it is sent once, as
// is — measured by admin_self_grant_realm_test.go on the raw request target. The raw name sent `/admin/realms/%2e%2e/…`,
// which Keycloak 26.6 answers 400 missingNormalization. Not pathSegment: a realm name the caller passes to the realms
// facade keeps that rule; this one is the issuer's.
func (a *AdminClient) realmPath() string { return issuerSegment(a.realm) }

// segmentToken is token for a facade call that puts value into the path: the segment, refused before the token is asked
// for, then the bearer.
func (a *AdminClient) segmentToken(ctx context.Context, value string) (seg, tok string, err error) {
	if seg, err = pathSegment(value); err != nil {
		return "", "", err
	}
	tok, err = a.token(ctx)
	return seg, tok, err
}

// writeSegmentToken is writeToken for a facade write that puts value into the path: the segment and the body are judged
// before the token is asked for — the segment first.
func (a *AdminClient) writeSegmentToken(ctx context.Context, value string, body any) (seg, tok string, err error) {
	if seg, err = pathSegment(value); err != nil {
		return "", "", err
	}
	tok, err = a.writeToken(ctx, body)
	return seg, tok, err
}

// segmentsToken is segmentToken for a facade call that puts two values into the path — first is judged before second, both
// before the token is asked for.
func (a *AdminClient) segmentsToken(ctx context.Context, first, second string) (seg1, seg2, tok string, err error) {
	if seg1, err = pathSegment(first); err != nil {
		return "", "", "", err
	}
	seg2, tok, err = a.segmentToken(ctx, second)
	return seg1, seg2, tok, err
}

// writeSegmentsToken is writeSegmentToken for a facade write that puts two values into the path — first, second, then the
// body.
func (a *AdminClient) writeSegmentsToken(ctx context.Context, first, second string, body any) (seg1, seg2, tok string, err error) {
	if seg1, err = pathSegment(first); err != nil {
		return "", "", "", err
	}
	seg2, tok, err = a.writeSegmentToken(ctx, second, body)
	return seg1, seg2, tok, err
}
