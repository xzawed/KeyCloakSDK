package keycloak

// endpoints holds the OIDC endpoint URLs for a Keycloak realm.
type endpoints struct {
	issuer        string
	token         string
	authorization string
	introspection string
	endSession    string
	jwks          string
}

// oidcEndpoints assembles the endpoints from the {ServerURL}/realms/{Realm}
// convention (no network discovery). The realm is a realm name: it enters the
// issuer as issuerSegment(Realm), the form Keycloak itself writes in `iss` and in
// the discovery `issuer`. The issuer and the browser-facing authorization
// endpoint come from FrontendURL when it is set; every endpoint the SDK sends a
// request to (token, introspection, end-session, JWKS) always comes from ServerURL.
func oidcEndpoints(cfg Config) endpoints {
	segment := issuerSegment(cfg.Realm)
	// ⚠️ 백채널 base 는 프런트 issuer 에서 만들지 않는다 — FrontendURL 이 있으면 issuer 와 갈린다.
	base := cfg.ServerURL + "/realms/" + segment + "/protocol/openid-connect"
	front := cfg.ServerURL
	if cfg.FrontendURL != "" {
		front = cfg.FrontendURL
	}
	issuer := front + "/realms/" + segment
	return endpoints{
		issuer:        issuer,
		token:         base + "/token",
		authorization: issuer + "/protocol/openid-connect/auth",
		introspection: base + "/token/introspect",
		endSession:    base + "/logout",
		jwks:          base + "/certs",
	}
}

// issuerSegment is the realm as Keycloak writes it after `/realms/` in a token's
// `iss` (measured against Keycloak 26.6): its UTF-8 bytes with A-Z a-z 0-9 - . _ ~
// and ' kept and every other byte as uppercase %XX. Not pathSegment — that one
// also encodes ' and is the admin path contract, which stays byte-identical.
func issuerSegment(realm string) string {
	const hex = "0123456789ABCDEF"
	out := make([]byte, 0, len(realm))
	for i := 0; i < len(realm); i++ {
		c := realm[i]
		if 'A' <= c && c <= 'Z' || 'a' <= c && c <= 'z' || '0' <= c && c <= '9' ||
			c == '-' || c == '.' || c == '_' || c == '~' || c == '\'' {
			out = append(out, c)
			continue
		}
		out = append(out, '%', hex[c>>4], hex[c&15])
	}
	return string(out)
}
