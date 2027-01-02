# Keycloak SDK for Rust

An async Keycloak SDK for Rust — OIDC/OAuth2 authentication with hardened JWT validation plus the Admin REST API, behind a single facade.

Part of a **nine-language polyglot SDK** (Java · Python · Node · Go · C# · PHP · Rust · Ruby · Kotlin) whose concepts, layering and flows are the same in every language. Monorepo: <https://github.com/xzawed/KeyCloakSDK>

> **`1.4.0` is on crates.io** — a minor release on top of `1.3.0`; `1.0.0` was the first release that carries the stability guarantee (a breaking change to the public API requires a major bump). The bare `cargo add keycloak-sdk` below resolves `1.4.0`, and a hand-written `keycloak-sdk = "1"` or `keycloak-sdk = "1.0"` matches it too. **Added**: 22 admin methods for a user's realm and client role mappings, groups, password, credentials and sessions, for client roles and client secrets, and for a group's members; `AdminClient::for_realm(name)`, an admin client for another realm with the token of the configured one (⚠️ pass only realm names your application chose: a service account of `master` can reach every realm); `create_authorization_request_with_params`, for `login_hint`, `prompt`, `kc_idp_hint` and other parameters of the login URL; and `with_http_builder` on `AdminClient`, `AuthClient`, `ClientCredentialsTokenProvider` and `jwks::JwksStore`, which takes a `reqwest::ClientBuilder` and builds the client with redirects off. **Deprecated**: the `new` of those four, which use your finished `reqwest::Client` as it is — reqwest follows redirects by default, and a 307 or 308 to another origin re-sends the request body (the authorization code, the refresh token and, on logout, the client secret). `KeycloakClient` never followed redirects. ⚠️ A build with `-D warnings` stops at the deprecation. **Security**: a token whose header has `crit` is refused (RFC 7515 §4.1.11 — the SDK processes no extension), and so is one whose `iss` is an array; both had passed when the realm's key signed them. **Fixed**: the cached admin token's age is measured with a monotonic clock. ⚠️ Behaviour that changed: every request `KeycloakClient` sends now carries the `User-Agent` `keycloak-sdk-rust/1.4.0` (the low-level constructors send only what your builder or client sets) — change a proxy, WAF or log rule that matched requests without one. Read the [CHANGELOG](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) before upgrading.
>
> `1.3.0` was a minor release on top of `1.2.0`. **Added**: `KeycloakClient::with_frontend_url`, a public URL for deployments where the app reaches Keycloak at an internal address while browsers and the token's `iss` use a public one — the expected issuer and the authorization URL use it, every request the SDK sends still goes to `server_url`; `tls_root_certificates_pem` · `tls_identity_pem` on `KeycloakClient::builder(..)`, a private CA and a client certificate (mTLS) for every request the SDK sends — a CA you give replaces the default trust list, and certificate verification stays on; two ways for a confidential client to authenticate without a secret, `ClientAuthentication::TlsClientAuth` (RFC 8705) and `ClientAuthentication::PrivateKeyJwt(PrivateKeyJwt::new(pem, …)?)` (RFC 7523), set with the builder's `client_authentication`; and `TokenProvider::invalidate`, a new default method (the default does nothing) — when an admin facade request gets HTTP 401 the SDK calls it with the bearer it sent, and the SDK's `ClientCredentialsTokenProvider` drops the cached token if it equals that value, so the next call gets a new one (the 401 call itself still fails with `Admin(AdminError::Other { status: 401 })`, and is not retried). **Security**: admin requests send `Accept-Encoding: identity`, and the admin client `KeycloakClient::new` builds no longer decompresses a 2xx body even when another dependency turns on reqwest's `gzip`, `brotli`, `deflate` or `zstd` feature — in such a build a gzip response of about 65 KB inflated to 64 MiB; a compressed 2xx body is now a `Transport` error. Build the `reqwest::Client` you pass to the low-level `AdminClient::new` with `.no_gzip().no_brotli().no_deflate().no_zstd()` — the SDK cannot reconfigure it. It also carries 3 more security fixes and 14 fixes. ⚠️ Behaviour that changed: `KeycloakConfig::new`, `KeycloakClient::new` and `AuthClient::new` now refuse a `server_url` that is not an absolute http(s) URL with a host and a port in 1–65535 (`ftp://…` and `kc.example:8080` used to fail only at the first call), and `KeycloakClient::new` refuses a `read_timeout` of 0; `HS256`, `HS384` and `HS512` in `signature_algorithms` are refused when the validator is built; `TokenSet::token_type` from `AuthClient`'s grants is the string the server sent (a `DPoP` token read `Extension("dpop")`); and a realm name you set already percent-encoded (`my%20realm`) is now encoded again — set the realm name as is. Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.2.0` was a minor release on top of `1.1.5`. **Added**: `AuthClient::validate_id_token`, which validates an id_token by the rules the code exchange applies. **Security**: the admin facade put a caller's id or name into the request path as is, and the HTTP client folded a `..` segment — `delete_user("..")` sent `DELETE /admin/realms/<realm>/`, and Keycloak 26.6 answers that request by **deleting the realm**. The facade's get · update · delete methods now refuse `.` and `..` before any request (a transport error, `admin request failed: a path segment cannot be "." or ".."`) and send every other value as one path segment, each byte outside RFC 3986 unreserved written as `%XX`. **If your app passes user input as an id or name, upgrade.** (`\` was not encoded either, so `x\..\..` did the same.) It also carries 9 more security fixes, and 10 of its entries open with ⚠️ — behaviour that changed (refused redirect URIs, token and introspection responses accepted on HTTP 200 only, `logout` successful on 204 only, among others). Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.1.5` was a patch release on top of `1.1.4`. **Security**: the admin client now applies one rule, shared by all nine SDKs, to the access token it sends as a Bearer: leading and trailing SP, HTAB, CR and LF are stripped, and unless what remains is a non-empty RFC 6750 `b64token` (ASCII letters and digits and `-._~+/`, with `=` only at the end) the request is not sent and the call ends with the existing error, which does not quote the token — `Transport` from the facade, the token supplier's `HttpFailure` 401 from `raw()`, and `Auth` from the provider, which does not cache such a token. Characters above U+00FF used to go out as raw UTF-8 header bytes, and inner spaces and Latin-1 as is. ⚠️ A token that ends in a newline used to be rejected and is now stripped and sent. A JWKS key set now expires 300 seconds after the load that fetched it finished, and an expired set is treated as a cold cache: the next validation fetches it again through the cold-load path (the same single flight and the same failure backoff) and rejects the token if that fetch fails, instead of validating with the stale keys. Until now the Rust SDK gave a key set no lifetime, so it kept accepting a key the IdP had removed until a token with a new `kid` arrived. ⚠️ If the JWKS cannot be reached for more than 300 seconds, validation fails — by design, because the SDK cannot tell an unreachable JWKS from a key the IdP has removed. The failure backoff's jitter (×[0.5, 1.0)) was drawn again at every check, so the same failure could refuse a validation at 190 ms and send the next one to the IdP at 191 ms; it is now drawn once, when the failure happens. **Fixed**: the auth client accepted bytes after the JSON value of a token or introspection response — oauth2 reads only one value, so `client_credentials_token`, `refresh`, `exchange_code` (and `exchange_code_with_redirect`), `introspect` and the `TokenProvider` of `AuthClient` returned `{…}garbage`, `{…}{…}` or `{…}` followed by NUL as a success, and a 400 error body with the same tail gave `Auth`, while the admin client's `ClientCredentialsTokenProvider` rejected the same body as `Transport` (measured). Those calls now reject it, whatever the status, with the `KeycloakError::Transport` that other malformed responses give (`token request failed: Failed to parse server response`); a body followed only by JSON whitespace (SP, HTAB, LF, CR) is accepted as before. **Changed**: the documentation docs.rs renders (public items and module docs) and the comments of `examples/quickstart.rs`, which this README links, are now in English; the code is unchanged. No public API changed.
>
> `1.1.4` was a patch release on top of `1.1.3`. **Security**: the admin client read error bodies to their end. The `keycloak` crate's generated methods read a non-2xx body whole with `text()` before they return the error, so a server wrote all of the 64 MiB it attached to a 404, 409, 403, 500 or 302, one call allocated 177–219 MB, and an error body that stalled or broke off after its head gave `Transport` (`error decoding response body`) instead of the status (4,001–4,015 ms with a 4-second `read_timeout`). The facade picks its errors by status alone, so that body was never used. The facade now sends the same requests (the encoding of path segments, the query and its order, the Bearer, the JSON body) itself, on the same `reqwest::Client`, instead of calling the crate's methods — it borrows only the representation types from the crate — classifies a non-2xx by its status, and drains the body only up to 1,048,576 bytes, the token-response cap, so that the connection can be reused: a body announced as longer is not read, and a body of unannounced length is dropped the moment it passes the cap (for the same 64 MiB the server wrote at most 458,752 bytes, in 0–2 ms, and one call allocated at most 55,159 bytes). The status (`NotFound` and the like) is unchanged, and a body announced as longer than the cap is not waited for when it stalls (`NotFound` in 0–1 ms). An error body within the cap is still drained to its end so that its connection is reused, and one that stalls within the cap still waits for the `read_timeout` but ends with its status instead of `Transport`. The 2xx body of a write is still left unread, and success bodies (`get`, `search`, lists) are not capped. When a consumer's build turns on reqwest's gzip through feature unification, the cap counts decompressed bytes (0.1 MB for one call with a gzip 404 that inflates to 64 MiB, against 135 MB before) — ⚠️ but a decompressed body's length is then unknown in advance (`content_length()` is `None`), so an announced length cannot be used to skip it, and a compressed error body that stalls while it inflates within the cap waits for the `read_timeout` (it still ends with its status). ⚠️ `raw()` is the crate as is and still reads an error body whole into the `text` of `RawKeycloakError::HttpFailure` (2,097,152 bytes for a 404 with 2 MiB): the `ClientBuilder` of reqwest 0.12.28, the version the SDK builds with, has no place to intercept a response body (`connector_layer` wraps only connection setup), so stopping it would mean changing the return type of `raw()`. `validate` also used memory in proportion to a token's length before it checked the signature: jsonwebtoken decodes the header three times (the SDK's `decode_header` included), so one forged token took 140.8–203.3 bytes of peak resident memory per input byte (213.2 MB for a 1 MiB token, measured with a global-allocator counter). A token longer than 256,000 bytes is now rejected with `KeycloakError::TokenValidation` (`token exceeds 256000 bytes`) before it is decoded and before any JWKS request, and the id_token of a nonce-checked `exchange_code` meets the same cap before any JWKS request (as `KeycloakError::Auth`) — ⚠️ but `openidconnect` decodes that id_token first, along with the token response (inside the token-response cap). No public API changed.
>
> `1.1.3` was a patch release on top of `1.1.2`. **Security**: token and introspection responses — on `client_credentials_token`, `refresh`, `exchange_code`, `exchange_code_with_redirect`, `introspect` and the admin client's `ClientCredentialsTokenProvider` — are now read only up to 1,048,576 bytes; a usable token padded with 32 MiB of JSON whitespace used to be read whole (about 95 MiB of heap). The cap is 16 times the longest bearer a default Keycloak 26.6 accepts, so no token a server accepts is refused; a larger response fails with `KeycloakError::Transport` (`token response exceeds 1048576 bytes`), and the admin facade fails as on any other token failure, with no admin request sent. **Fixed**: cancelling a validation right after a key rotation — `validate()`, or the id_token check of a code exchange with a nonce, dropped through `tokio::time::timeout`, `select!` or `JoinHandle::abort` — no longer uses up the forced JWKS refetch window while the fetch dies with it. The fetch now keeps running in a detached task and fills the cache, so the rotated key's tokens are accepted without another IdP request — as long as the tokio runtime that spawned it is still running. A sync wrapper that builds a runtime per call and drops it on a timeout ends the fetch along with the runtime, and the rotated key's tokens are then rejected as `unknown kid (refetch rate-limited)` until the window passes, so reuse one runtime. ⚠️ A validation waiting on that fetch now waits for it to finish even when the caller that started it was cancelled, so a low-level `JwksStore::new` given a `reqwest::Client` without a timeout lets an unresponsive IdP hold it (the shared client `KeycloakClient` builds gives up after 5 seconds to connect, 30 in total). No public API changed.

## Requirements

- Rust **1.88+** (MSRV — required by edition 2024 and let-chains)
- A [tokio](https://tokio.rs) runtime — the SDK is async-only
- A Keycloak server (verified against 26.6)

## Install

```bash
cargo add keycloak-sdk
cargo add tokio --features rt-multi-thread,macros   # the quickstart's #[tokio::main]
```

The SDK does not re-export a runtime: `tokio` is your dependency, not a transitive one, so the quickstart below does not compile without that second line.

## Quickstart

The same three steps as in every other language's SDK: get a token, verify it, call the Admin API.

```rust
use keycloak_sdk::types::UserRepresentation;
use keycloak_sdk::{KeycloakClient, KeycloakConfig};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let cfg = KeycloakConfig::new("https://keycloak.example.com", "my-realm", "my-client")?
        .with_client_secret(std::env::var("KC_CLIENT_SECRET")?); // load from env / a secret manager

    let client = KeycloakClient::new(cfg)?;

    // 1. Get a token (client-credentials grant). TokenSet's Debug masks the tokens as "***".
    let token = client.auth().client_credentials_token().await?;
    println!("token type: {}, expires in: {}s", token.token_type, token.expires_in);

    // 2. Verify it — hardened validation, not the library defaults.
    let validated = client.auth().validate(&token.access_token).await?;
    println!("subject: {}, issuer: {}", validated.subject, validated.issuer);

    // 3. Call the Admin API. The new id comes from the response Location header (None if absent).
    let user_id = client
        .admin()
        .create_user(UserRepresentation {
            username: Some("demo-user".into()),
            email: Some("demo@example.com".into()),
            enabled: Some(true),
            ..Default::default()
        })
        .await?;
    println!("created demo-user (id={user_id:?})");

    Ok(())
}
```

A stock realm does **not** put the client id in a client-credentials token's `aud`, so step 2 fails until the
audience matches. Either add an *Audience* protocol mapper to the client in Keycloak, or chain
`.with_expected_audience("…")` onto the config with the value your tokens actually carry (the API/resource
name, when the token is meant for a resource server).

### Extra login parameters

To send a user to the login page, build the authorization URL. `create_authorization_request_with_params` adds query
parameters to it, such as `login_hint` (pre-fills the username) and `prompt`:

```rust
let request = client.auth().create_authorization_request_with_params(
    Some("https://app.example.com/callback"), // None: the config's redirect_uri
    &[("login_hint", "alice@example.com"), ("prompt", "login")],
)?;
// Keep request.state, request.nonce and request.code_verifier for the callback, then redirect the browser to request.url.
```

A parameter the SDK sets itself (`client_id`, `redirect_uri`, `scope`, `state`, …) or that must not be on this URL
(`request`, `response_mode`, `client_secret`, …), a name with a character outside `A-Z a-z 0-9 . _ ~ -` and a name given
twice (names are compared ignoring case) are refused with `KeycloakError::Config`, which never quotes the value.

### Client authentication

With a client secret configured, the SDK authenticates with HTTP Basic (logout sends the secret in the form). With none,
every request that identifies the client — the client-credentials, authorization-code and refresh grants,
introspection, logout and the admin client's own grant — sends `client_id` as a form field and no `Authorization`
header and no `client_secret`. For a confidential client that authenticates by its TLS certificate (RFC 8705 §2
`tls_client_auth`, Keycloak's *X509 Certificate* client authenticator), say so on the builder:

```rust
use keycloak_sdk::{ClientAuthentication, KeycloakClient, KeycloakConfig};

let client = KeycloakClient::builder(KeycloakConfig::new("https://keycloak.example.com", "my-realm", "my-client")?)
    .tls_identity_pem(std::fs::read("client-cert-and-key.pem")?) // or leave it to a mesh / proxy that presents it
    .client_authentication(ClientAuthentication::TlsClientAuth)
    .build()?;
```

Requests then have the secretless shape above. `build` refuses `TlsClientAuth` together with a `client_secret` (an
empty one too) with `Config("client_secret must not be set when client authentication is tls_client_auth")`.
`ClientAuthentication` is `#[non_exhaustive]`; more methods may be added in a minor release.

#### private_key_jwt

For a client that authenticates with a JWT signed by its own key (RFC 7523 §2.2 `private_key_jwt`, Keycloak's
*Signed JWT* client authenticator — upload the matching certificate or public key on the client's *Keys* tab):

```rust
use keycloak_sdk::{ClientAuthentication, KeycloakClient, KeycloakConfig, PrivateKeyJwt};

let key = PrivateKeyJwt::new(&std::fs::read_to_string("client-key.pem")?, Some("RS256"), None)?;
let client = KeycloakClient::builder(KeycloakConfig::new("https://keycloak.example.com", "my-realm", "my-client")?)
    .client_authentication(ClientAuthentication::PrivateKeyJwt(key))
    .build()?;
```

Every request that identifies the client then sends `client_id`, `client_assertion_type`
(`urn:ietf:params:oauth:client-assertion-type:jwt-bearer`) and a freshly signed `client_assertion` in the form, and no
`Authorization` header and no `client_secret`. Each assertion is signed for that one request: header `alg` (and `kid`
when you pass a key id), claims `iss` = `sub` = `client_id`, `aud` = the realm issuer (the public one when
`frontend_url` is set), a random `jti`, `iat` = now and `exp` = `iat` + 60 s.

`PrivateKeyJwt::new(pem, algorithm, key_id)` parses the key once; `algorithm` `None` is `RS256`, `key_id` `None` sends
no `kid`. It refuses, in this order, with `Config`, never quoting the key:

| Input | Message |
|---|---|
| algorithm outside RS256 · RS384 · RS512 · PS256 · PS384 · PS512 · ES256 · ES384 (exact; ES512 too) | `private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384` |
| anything but exactly one unencrypted PKCS#8 `-----BEGIN PRIVATE KEY-----` block, surrounding whitespace aside (PKCS#1, SEC1, encrypted, public key, certificate, text before or after it, a second block) | `private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)` |
| key family does not fit (RS*/PS* need RSA, ES256 P-256, ES384 P-384; a P-521 key fits none) | `private_key_jwt key does not match algorithm <ALG>` |
| RSA modulus under 2048 bits | `private_key_jwt RSA key must be at least 2048 bits` |
| `key_id` `Some("")` | `private_key_jwt key_id must not be empty` |

The assertion is signed with `ring`, the library the TLS stack already uses.
`build` refuses `PrivateKeyJwt` together with a `client_secret` (an empty one too) with
`Config("client_secret must not be set when client authentication is private_key_jwt")`. `Debug` shows the method,
algorithm and key id, never the key.

Errors are values, not panics: every fallible call returns `Result<T, KeycloakError>`, whose variants are
`Config` · `Auth` · `Transport` · `Admin` · `TokenValidation`.

The Admin representation types (`UserRepresentation`, `ClientRepresentation`, `RealmRepresentation`,
`RoleRepresentation`, `GroupRepresentation`, `CredentialRepresentation`, `UserSessionRepresentation`) are re-exported from `keycloak_sdk::types`, so the `keycloak`
crate does not need to be a direct dependency of your project.

`search_users` matches `username` as a substring. For one user by exact username use `find_user_by_username(username)`: `Ok(None)` when there is none, and `Admin(AdminError::Conflict)` if Keycloak ever returns two.

Role mappings and group membership go through the facade too. Pass the role as `get_role` returns it (the SDK does not resolve names); `user_realm_roles` lists the user's direct realm role mappings only, not roles reached through a composite or a group. `user_groups` and `group_members` take `first` and `max`, and both are required:

```rust
let admin = client.admin();
let role = admin.get_role("editor").await?;
admin.add_user_realm_roles(&user_id, vec![role]).await?; // remove_user_realm_roles takes the same Vec
let roles = admin.user_realm_roles(&user_id).await?;
admin.join_group(&user_id, &group_id).await?; // leave_group(user_id, group_id) undoes it
let groups = admin.user_groups(&user_id, 0, 100).await?;
let members = admin.group_members(&group_id, 0, 100).await?;
```

Client roles, the client secret, and a user's password, credentials and sessions are on the same facade. `client_uuid` is the client's internal id, not its `clientId`. `client_roles` takes `first` and `max`, the same contract as `user_groups`:

```rust
use keycloak_sdk::types::RoleRepresentation;

let admin = client.admin();
admin.create_client_role(&client_uuid, RoleRepresentation { name: Some("reader".into()), ..Default::default() }).await?;
// Map the representation a lookup returned: Keycloak needs both its id and its name.
let role = admin.get_client_role(&client_uuid, "reader").await?;
admin.add_user_client_roles(&user_id, &client_uuid, vec![role]).await?; // remove_user_client_roles takes the same Vec
let direct = admin.user_client_roles(&user_id, &client_uuid).await?;    // direct mappings only
let listed = admin.client_roles(&client_uuid, 0, 100).await?;           // also update_client_role, delete_client_role

admin.reset_user_password(&user_id, &new_password, true).await?; // true: must be changed at the next login
admin.logout_user(&user_id).await?;                              // ends all of the user's sessions

let current = admin.get_client_secret(&client_uuid).await?.value;       // None for a public client
let secret = admin.regenerate_client_secret(&client_uuid).await?.value; // the old secret stops working at once
let stored = admin.user_credentials(&user_id).await?;                   // delete_user_credential(user_id, credential_id)
let online = admin.user_sessions(&user_id).await?;                      // online sessions only
```

An empty role `Vec` changes nothing. Keycloak answers a removal whose body is missing or `null` by removing every mapping of that kind (realm, or that client); the facade always sends a JSON array, so `vec![]` removes nothing.

`CredentialRepresentation` is the `keycloak` crate's type and its `Debug` prints the secret, so do not log it.

`for_realm` returns an `AdminClient` for another realm:

```rust
let user = client.admin().for_realm("customers")?.get_user(&user_id).await?;
```

It shares the HTTP client and the access token, which still comes from the configured realm, so the service account needs rights in the other realm (for example an account in `master`). `get_realm` then reads that realm; the other realm methods and `raw()` are unchanged. ⚠️ Pass a realm name your application chose, never one taken from a request: the account's rights decide what the server allows, and with a `master` account that can be every realm.

When an admin facade call gets HTTP 401, the facade passes the Bearer it sent to `TokenProvider::invalidate` and the call fails with `Admin(AdminError::Other { status: 401 })`, without a retry. The SDK's own provider then drops that token if it is still the cached one, so the next call fetches a new token. If you inject your own `TokenProvider` into `AdminClient::with_http_builder`, implement `invalidate` to get the same behaviour; the default does nothing.

## Security defaults

- **Algorithm pinning** — only the configured signature algorithms are accepted (default `RS256`); the header's `alg` is never trusted, and `alg: none` is structurally impossible: `jsonwebtoken`'s `Algorithm` enum has no `none` variant, so such a header fails to deserialize before any key is looked up.
- **Strict claim checks** — exact `iss` match, `aud` containment (against `expected_audience`, the client id by default; the id_token of a nonce-checked code exchange is always checked against the client id), mandatory `exp`, `nbf` verified, and a bounded clock skew (30s by default). `validate()` also refuses a token whose payload `typ` is not `Bearer` or `DPoP` (compared case-insensitively, as Keycloak does), such as an id, refresh, offline or logout token. A nonce-checked code exchange requires the id_token's `azp` to be the client id when `azp` is present, and requires `azp` when `aud` has several values.
- **id_token** — `auth().validate_id_token(&id_token)` checks an id_token you already hold. When `exchange_code` is given a nonce, it runs this same check before it compares `nonce`. The check uses `validate()`'s JWKS cache, and its rules include: `aud` must contain `client_id` (not `expected_audience`), payload `typ` must be exactly `ID`, and `azp` must be the client id when present and is required when `aud` has several values. `validate_id_token` itself does not compare `nonce`. Failure is `KeycloakError::TokenValidation`.
- **Bounded token input** — a token longer than 256,000 bytes is rejected with `KeycloakError::TokenValidation` before it is decoded and before any JWKS request. An `id_token` in a 200 token response is held to the same bound before anything decodes it: one longer than 256,000 bytes fails the call with `KeycloakError::Auth`, with or without a nonce. ⚠️ An `id_token` within the bound is still parsed by `openidconnect` along with the token response (capped at 1,048,576 bytes) before a nonce-checked `exchange_code` verifies it.
- **DoS-safe JWKS** — keys are cached for 300 seconds; after that the next validation fetches them again as on a cold cache and fails if that fetch fails (expired keys are never used, not even during an IdP outage). Until then a refetch is triggered only by an unresolved `kid` and never by a bad signature, and it is rate-limited to a minimum interval (`with_jwks_min_refetch_secs`, 30s by default). The rate limit is timed from when the refetch is *decided*, not from when it succeeds, so an IdP outage cannot lift it. So **while the key set is fresh**, no number of forged `kid`s can make the SDK send more than one JWKS request per interval. A *failed* fetch is bounded separately: consecutive failures back off exponentially (0.2s, doubling, capped at 5s, with jitter), and inside that window the SDK **fails fast without contacting the IdP**. So a cold or expired cache during an IdP outage no longer turns every validation into a request (measured: 20 attempts → 1 request, down from 20). Concurrent first validations collapse to a single fetch as well (measured: 20 concurrent → 1). ⚠️ The SDK never sleeps — it returns the error immediately, so you decide how to pace retries.
- **Safe transport** — TLS verification on by default (rustls), redirects disabled on every client the SDK builds (SSRF hardening): `KeycloakClient`'s own, and the one each low-level `with_http_builder` constructor builds from your `reqwest::ClientBuilder`, whatever policy it carries. The deprecated low-level `new` constructors use the finished `reqwest::Client` you pass, so build that one with `reqwest::redirect::Policy::none()`. Secrets and tokens are masked as `***` in the SDK's `Debug` output.

Masking covers the SDK's own `Debug` impls; it cannot cover what your logging framework or a panic message does with a value you hand it.

## Versioning and support

This SDK is **`1.0`** and follows SemVer: a breaking change to the public API requires a **major** bump. CI enforces that promise: on every build it diffs this SDK's public API against the **previously published artifact** (`cargo-semver-checks`), and a removal or an incompatible change fails the build. ⚠️ **The check compares the API _surface_.** It does not catch a change that leaves the surface identical but alters behaviour, so read the release notes before upgrading.

Only the newest released version of each language SDK receives security fixes; there are no long-term-support lines, and fixes are not backported to older releases.

**Each of the nine languages versions independently.** All nine reached `1.0.0` in the same release wave because they earned the same guarantee at the same time — they do **not** move in lockstep afterwards.

## Documentation

- [Project overview](https://github.com/xzawed/KeyCloakSDK) — all nine languages, what is identical and what is not
- [Changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) — **read this before upgrading**; breaking changes are listed per language
- [Getting started](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/getting-started.md#rust) — install and quickstart for this language
- [Compatibility](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/reference/compatibility.md) — which Keycloak server range and base libraries each published version shipped against
- [Deploying a Keycloak server](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/deploying-keycloak-server.md)
- [Full runnable example](https://github.com/xzawed/KeyCloakSDK/blob/main/rust/examples/quickstart.rs)
- [Security policy](https://github.com/xzawed/KeyCloakSDK/blob/main/SECURITY.md)

## License

[Apache-2.0](https://github.com/xzawed/KeyCloakSDK/blob/main/rust/LICENSE)
