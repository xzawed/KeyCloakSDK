<!-- doc-budget: max-bytes=5031 -->
<!-- 4831 → 5031 (2026-12-23, +200B). Rule (1): the new names are the Go and Rust login-with-parameters methods, which
     `scripts/check-auth-surface.mjs` compares with the sources — without them the table is false and the guard is red. -->

# Auth surface reference

> ⚠️ Both tables below are machine-checked against the nine sources by `scripts/check-auth-surface.mjs`: each
> language column must equal, as a set, the public names the guard extracts from that language's auth client and
> OIDC endpoints type (the visibility rule per language is in the guard's header comment). The guard finds each
> table by its `##` heading — **those two headings are load-bearing; do not reword them**. A name only some
> languages have is a **declared divergence**: it is listed here rather than removed, because removing a public
> name from a published package is a semver-major change.

## Auth operations

The public methods of each SDK's auth client (`AuthClient`; Python's `aio.AsyncAuthClient` mirrors the Python
column with `close` → `aclose`, and the guard checks that too). A cell lists every public name for that operation.

| Operation | Java | Kotlin | Node | Go | .NET | PHP | Rust | Ruby | Python |
|---|---|---|---|---|---|---|---|---|---|
| Authorization URL (PKCE) | `createAuthorizationRequest` | `createAuthorizationRequest` | `createAuthorizationRequest` | `CreateAuthorizationRequest` · `BuildAuthorizationRequest` · `BuildAuthorizationRequestWithParams` | `CreateAuthorizationRequest` | `createAuthorizationRequest` | `create_authorization_request` · `create_authorization_request_with_redirect` · `create_authorization_request_with_params` | `create_authorization_request` | `authorization_url` |
| Code exchange | `exchangeCode` | `exchangeCode` | `exchangeCode` | `ExchangeCode` | `ExchangeCodeAsync` | `exchangeCode` | `exchange_code` · `exchange_code_with_redirect` | `exchange_code` | `exchange_code` |
| Client credentials | `clientCredentialsToken` | `clientCredentialsToken` | `clientCredentialsToken` | `ClientCredentialsToken` | `ClientCredentialsTokenAsync` | `clientCredentialsToken` | `client_credentials_token` | `client_credentials_token` | `client_credentials_token` |
| Refresh | `refresh` | `refresh` | `refresh` | `Refresh` | `RefreshAsync` | `refresh` | `refresh` | `refresh` | `refresh` |
| Logout (back-channel) | `logout` | `logout` | `logout` | `Logout` | `LogoutAsync` | `logout` | `logout` | `logout` | `logout` |
| Introspect | `introspect` | `introspect` | `introspect` | `Introspect` | `IntrospectAsync` | `introspect` | `introspect` | `introspect` | `introspect` |
| Validate access token | `validate` | `validate` | `validate` | `Validate` | `ValidateAsync` | `validate` | `validate` | `validate` | `validate` |
| Validate ID token | `validateIdToken` | `validateIdToken` | `validateIdToken` | `ValidateIDToken` | `ValidateIdTokenAsync` | `validateIdToken` | `validate_id_token` | `validate_id_token` | `validate_id_token` |
| Front-channel logout URL | — | — | — | — | — | `logoutUrl` | — | — | — |
| Access token string | — | — | — | — | — | — | `access_token` | `access_token` | — |
| Close | — | `close` | `close` | `Close` | — | — | — | — | `close` |

Declared divergences:

- Go `BuildAuthorizationRequest` is the error-returning variant of `CreateAuthorizationRequest` (it refuses an invalid redirect URI).
- Rust `create_authorization_request` takes the redirect URI from the config; the `_with_redirect` pair takes it per call.
- Go `…WithParams` and Rust `…_with_params` add extra login parameters; elsewhere the listed method takes them.
- Front-channel logout URL: PHP only.
- Access token string: Rust (the `TokenProvider` trait method) and Ruby (the `TokenProvider` contract) only.
- Close: Kotlin, Node, Go and Python only.

## OIDC endpoint fields

The public fields or accessors of each SDK's OIDC endpoints type (Java `OidcMetadata`, elsewhere `OidcEndpoints`).
Static factories (`forRealm`, `For`, `from_config`, `for_realm`, `new`) are not listed.

| Field | Java | Kotlin | Node | Go | .NET | PHP | Rust | Ruby | Python |
|---|---|---|---|---|---|---|---|---|---|
| Issuer | `getIssuer` | `issuer` | `issuer` | — | `Issuer` | `issuer` | `issuer` | `issuer` | `issuer` |
| Authorization endpoint | `getAuthorizationEndpoint` | `authorization` | `authorization` | — | `Authorization` | `authorization` | `authorization` | `authorization` | `authorization` |
| Token endpoint | `getTokenEndpoint` | `token` | `token` | — | `Token` | `token` | `token` | `token` | `token` |
| Introspection endpoint | `getIntrospectionEndpoint` | `introspection` | `introspection` | — | `Introspection` | `introspection` | `introspection` | `introspection` | `introspection` |
| End-session endpoint | `getEndSessionEndpoint` | `logout` | `endSession` | — | `EndSession` | `endSession` | `end_session` | `end_session` | `end_session` |
| JWKS URI | `getJwksUri` | `jwks` | `jwks` | — | `Jwks` | `jwks` | `jwks` | `jwks` | `jwks` |
| Userinfo endpoint | — | `userinfo` | — | — | — | — | — | — | — |

Declared divergences:

- Go: the endpoints type is unexported, so a consumer reaches none of these fields.
- Userinfo endpoint: Kotlin only.
