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
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(value.len());
    for &b in value.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(char::from(b));
        } else {
            out.push('%');
            out.push(char::from(HEX[usize::from(b >> 4)]));
            out.push(char::from(HEX[usize::from(b & 0x0F)]));
        }
    }
    Ok(out)
}
