//! One admin path segment from a caller value — every admin facade method that puts an id, a role name or a realm
//! name into the URL builds that segment here (and the configured realm's segment too).
//!
//! It lives outside `admin.rs` so the unit coverage gate measures it (`admin.rs` is a network boundary the gate omits).
use crate::error::{KeycloakError, Result};

/// The refusal of a dot segment (batch w's cross-lane text).
pub(crate) const DOT_SEGMENT: &str =
    "admin request failed: a path segment cannot be \".\" or \"..\"";

/// Percent-encodes `value` as exactly one path segment: every UTF-8 byte outside RFC 3986 unreserved
/// (`A-Z a-z 0-9 - . _ ~`) becomes `%XX` with uppercase hex. The empty string stays the empty segment.
///
/// ⚠️ Exactly `.` or `..` is refused with [`DOT_SEGMENT`] (`Transport`) before any request — both are unreserved, so
/// encoding leaves them as they are, and the URL parser resolves them as dot segments: `delete_user("..")` went out as
/// `DELETE /admin/realms/<realm>/`, which deletes the realm on Keycloak 26.6. The set used to be the `keycloak` crate's
/// `encode_url_param`, which leaves `\` raw — the parser reads it as `/`, so `x\..\..` collapsed the same way.
pub(crate) fn segment(value: &str) -> Result<String> {
    if value == "." || value == ".." {
        return Err(KeycloakError::Transport(DOT_SEGMENT.into()));
    }
    Ok(percent_encode(value, false))
}

/// `value`'s UTF-8 bytes with RFC 3986 unreserved (`A-Z a-z 0-9 - . _ ~`) kept — and `'` too when `keep_apostrophe` —
/// and every other byte as `%XX`, uppercase hex. The one encoder behind [`segment`] (admin paths) and the realm's
/// issuer segment (`oidc`), which differ only in `'`.
pub(crate) fn percent_encode(value: &str, keep_apostrophe: bool) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(value.len());
    for &b in value.as_bytes() {
        if b.is_ascii_alphanumeric()
            || matches!(b, b'-' | b'.' | b'_' | b'~')
            || (keep_apostrophe && b == b'\'')
        {
            out.push(char::from(b));
        } else {
            out.push('%');
            out.push(char::from(HEX[usize::from(b >> 4)]));
            out.push(char::from(HEX[usize::from(b & 0x0F)]));
        }
    }
    out
}

/// The value one percent-encoded path segment names — how a create reads the id from its `Location` (registry
/// admin-created-id-encoding-divergent). Strict: each `%` followed by two hex digits (either case) becomes one byte,
/// every other byte stays (`+` stays `+`), and the bytes must be UTF-8 ([`String::from_utf8`] — no overlong or
/// surrogate). `None` when a `%` is not followed by two hex digits or the bytes are not UTF-8.
///
/// It lives here, not in `admin.rs`, so the unit gate measures it: the integration run only ever sees UUIDs, which
/// carry no `%`, and its boundary-coverage floor for `admin.rs` would count the escape branch as never executed.
pub(crate) fn decoded(segment: &str) -> Option<String> {
    let hex = |b: Option<&u8>| b.and_then(|&b| char::from(b).to_digit(16));
    let bytes = segment.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while let Some(&b) = bytes.get(i) {
        if b == b'%' {
            let byte = (hex(bytes.get(i + 1))? << 4) | hex(bytes.get(i + 2))?;
            out.push(u8::try_from(byte).ok()?);
            i += 3;
        } else {
            out.push(b);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}
