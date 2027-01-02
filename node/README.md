# Keycloak SDK for Node.js

A TypeScript SDK for [Keycloak](https://www.keycloak.org/) covering both **Authentication (OIDC / OAuth2)** and the **Admin REST API** behind one consistent facade.

Part of a **nine-language polyglot SDK** (Java · Python · Node · Go · C# / .NET · PHP · Rust · Ruby · Kotlin) — idiomatic in each language, with the same API shape across all of them. Monorepo: <https://github.com/xzawed/KeyCloakSDK>

> **`1.3.0` is on npm** and holds the `latest` dist-tag, so a bare install resolves it. A minor release. **Added**: 22 admin methods for a user's realm and client role mappings, groups, password, credentials and sessions, for client roles and client secrets, and for a group's members; `admin.withOptions({ realm })`, which gives the same resources for another realm with the token of the configured one (⚠️ pass only realm names your application chose: a service account of `master` can reach every realm); `{ extraParams }` on `createAuthorizationRequest`, for `login_hint`, `prompt`, `kc_idp_hint` and other parameters of the login URL; and cancellation with an `AbortSignal` — `{ signal }` as the last argument of the five network methods of `AuthClient`, and `admin.withOptions({ signal })` for admin calls. **Security**: a token's `crit` header name no longer appears in the validation error — a token without a valid signature could put a line of its choice, line breaks included, into your log. A token whose `exp` is not a finite number (`1e400`) is refused; it had never expired. A token whose header has `crit` is refused (RFC 7515 §4.1.11 — the SDK processes no extension); one that named `b64` had passed. The last two needed the realm's key. **Fixed**: `close()` also closes an `admin()` that is still being created; and the cached admin token's age is measured with a monotonic clock. ⚠️ Behaviour that changed: every request the SDK sends now carries the `User-Agent` `keycloak-sdk-node/1.3.0` — change a proxy, WAF or log rule that matched the old value; with Node's own proxy switch on (`NODE_USE_ENV_PROXY=1` or `--use-env-proxy`), the SDK's requests now follow `HTTP_PROXY`, `HTTPS_PROXY` and `NO_PROXY` — they had gone out directly, so add an internal Keycloak to `NO_PROXY`; `ClientCredentialsTokenProvider` waits at most 60 seconds for a token, also when `readTimeoutMs` is longer; and a realm name that cannot be written as UTF-8 is refused as a configuration error (it was sent as another name). Read the [CHANGELOG](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) before upgrading.
>
> `1.2.0` was a minor release. **Added**: `frontendUrl`, a public URL for deployments where the app reaches Keycloak at an internal address while browsers and the token's `iss` use a public one — the expected issuer and the authorization URL use it, every request the SDK sends still goes to `serverUrl`; `tls: { ca, cert, key }`, a private CA and a client certificate (mTLS) for every request the SDK sends — a CA you give replaces the default trust list, and certificate verification stays on; two ways for a confidential client to authenticate without a secret, `{ method: 'tls_client_auth' }` (RFC 8705) and `{ method: 'private_key_jwt', privateKeyPem }` (RFC 7523); `users.findByUsername(username)`, which returns the one user whose username matches exactly, `null` when there is none, and throws `KeycloakConflictError` instead of picking when two come back (`users.search` matches substrings, so `alice` also finds `malice`); and an optional `invalidate(token)` hook on `TokenProvider` — when an admin facade request gets HTTP 401 the SDK calls it with the bearer it sent, and the default `ClientCredentialsTokenProvider` drops that token if it is still the cached one, so the next call gets a new one (the 401 call itself still fails with `KeycloakAdminError`, and is not retried). **Security**: the grants, `introspect`, the token provider and the admin token no longer fetch the OIDC discovery document — they used to send `client_secret` to whatever token and introspection endpoints that document named, and every grant failed when discovery failed; they now go only to the endpoints built from the issuer, as the other eight SDKs already did, and `OIDC discovery failed` no longer occurs. It also carries 8 more security fixes and 12 fixes. ⚠️ Behaviour that changed: `connectTimeoutMs` now bounds the connect phase (TCP and TLS) through a connection pool per `AuthClient` and `AdminClient` — a new runtime dependency, `undici` — and `close()` now closes that pool, so a request after it fails; the package no longer ships source maps; `createAuthorizationRequest()` always puts `openid` first in `scope`; and a realm name you set already percent-encoded (`my%20realm`) is now encoded again — set the realm name as is. Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.1.0` was a minor release. **Added**: `AuthClient.validateIdToken()`, which validates an id_token by the rules the code exchange applies; `KeycloakAdminError.status` (the HTTP status of the failed admin response) and `KeycloakAuthError.oauthError` (the IdP's OAuth `error` code) — fields the other eight SDKs already had. **Security**: the admin facade put a caller's id or name into the request path as is, and the HTTP client folded a `..` segment — `users.delete("..")` sent `DELETE /admin/realms/<realm>/`, and Keycloak 26.6 answers that request by **deleting the realm**. The facade's get · update · delete methods now refuse `.` and `..` before any request (a transport error, `admin request failed: a path segment cannot be "." or ".."`) and send every other value as one path segment, each byte outside RFC 3986 unreserved written as `%XX`. **If your app passes user input as an id or name, upgrade.** It also carries 7 more security fixes, and 13 of its entries open with ⚠️ — behaviour that changed (refused redirect URIs, token and introspection responses accepted on HTTP 200 only, `logout` successful on 204 only, among others). Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.0.7` was a patch release. **Security**: the admin client now checks the access token it sends as a Bearer against one rule shared by all nine SDKs: leading and trailing SP, HTAB, CR and LF are stripped, and unless what remains is a non-empty RFC 6750 `b64token` (ASCII letters and digits and `-._~+/`, with `=` only at the end) the request is not sent and the call fails with `KeycloakAuthError` (no cause), which does not quote the token. The facade, `raw()` and the public `ClientCredentialsTokenProvider` apply it, and the providers do not cache such a token. An inner space, Latin-1, C1 or NBSP used to be sent, and DEL or VT failed inside `fetch`, so a `TypeError` from outside the SDK escaped through `raw()`. Stripping a trailing newline is the SDK's own step, not undici's. The validator that `AuthClient` builds now reads the JWKS response in full within the configured `readTimeoutMs`, counted from when the request is sent. It used to be held to jose's own 5 seconds whatever the setting, so a trickling or stalled JWKS held one validation for 5 seconds even with a 1-second setting, and an IdP slower than 5 seconds was refused even with a longer setting. With a 1-second setting it now fails at about 1.04 seconds, trickling and stalled alike, and an IdP 5.5 seconds late is accepted with an 8-second setting. A standalone `JwtValidator.forJwksUri` built without that setting keeps jose's 5 seconds. A JWKS key set now expires 300 seconds after the load that fetched it finished (it was 600 seconds), and an expired set is treated as a cold cache: the next validation fetches it again through the cold-load path (the same single flight and the same failure backoff) and rejects the token if that fetch fails, instead of validating with the stale keys. ⚠️ If the JWKS cannot be reached for more than 300 seconds, validation fails — by design, because the SDK cannot tell an unreachable JWKS from a key the IdP has removed. The failure backoff's jitter (×[0.5, 1.0)) was drawn again at every check, so the same failure could refuse a validation at 190 ms and send the next one to the IdP at 191 ms; it is now drawn once, when the failure happens. **Changed**: ⚠️ the message of `KeycloakTokenValidationError`, which was in Korean, now reads `JWT validation failed: …`; the exception type and cause chain are unchanged, and only code that compares message strings is affected. The doc comments in the emitted `.d.ts` (what an IDE shows on hover) and the comments in `examples/quickstart.ts`, which this README links to, are now in English; the code and the public API report are unchanged. The declared public API (`.d.ts`) is unchanged.
>
> `1.0.6` was a patch release. **Security**: the admin client had read error bodies, and 2xx bodies it does not use, to their end. `@keycloak/keycloak-admin-client` 26.8 reads a non-2xx body whole with `text()` into `NetworkError.responseData` (`fetchWithError`) and reads the 2xx body of an `update` or `delete` to its end too (`parseResponse`), so a server had written all of the 64 MiB it attached to an error status (404, 409, 403, 500, 3xx, 400, 401, 429) or to the 2xx of an `update` or `delete`, and one error call had grown process memory (heap + external) by 71–153 MB (measured on `users.get` 404, `users.create` 409 and `users.update` 500; 73–84 MB for a gzip 404 that inflates to 64 MiB). An error body that stalled after its head had given `KeycloakTransportError` instead of the status (4,003–4,016 ms with a 4-second read timeout), and so had an `update` that stalled after a 2xx head (4,005 ms). Since then the facade's five resources send their requests with the global `fetch` instead of calling admin-client methods — the same requests, down to the url-template's encoding of path segments, the trailing `/` of collection paths, the query and its order, the headers and their order, and the JSON body (including a `DELETE`'s `{}`). A non-2xx is classified by its status, and its body is read only up to 1,048,576 bytes, the token-response cap, to take the message (`errorMessage`, `error`) from it: a body announced as longer is not read, a body of unannounced length is dropped the moment it passes the cap, and what is counted is decompressed bytes (for the same 64 MiB the server wrote at most 458,752 bytes, in 14 ms or less, and the same three calls grew memory by 0.46–0.99 MB; 6.4 MB for the gzip 404). The exception class (`KeycloakNotFoundError` and the like), the message and the cause were unchanged; a body over the cap, or one that fails while it is read, gives the message an empty body gives (`Unable to determine error message.`). A body announced as longer than the cap is not waited for when it stalls (1–3 ms); one that stalls within the cap waits out the read timeout but ends with its status rather than `KeycloakTransportError`. An error body within the cap is drained to its end so that its connection is reused. The 2xx body of a write (create, update, delete) is cancelled unread: the connection of a body that has not fully arrived is closed at once (the server wrote at most 393,216 bytes of 64 MiB, in 1–6 ms; a create's connection had not closed within 1 second), and the connection of a 2xx with no body (Keycloak's 201 and 204) is reused. Success bodies (`get`, `search`, lists) are not capped. ⚠️ `raw()` is the admin-client as is and still reads an error body whole into `NetworkError.responseData` (2,097,152 characters for an `update` 500 with 2 MiB; `findOne` returns `null` only after the server has written all of a 404 with 2 MiB). ⚠️ Since then a `baseUrl` or `requestOptions` set through `raw().setConfig()` has not reached the facade — it had applied to facade requests too, and replacing `requestOptions` had also dropped the facade's redirect ban (`redirect: 'manual'`). `validate()` had also used memory in proportion to a token's length before it looked at the signature: jose 6.2.12 decodes the protected header without a length limit, so one forged token had grown `heapUsed` by 13.8–23.6 bytes per input byte, and one 4 MiB token had ended a process with a 96 MB heap (FATAL at `--max-old-space-size=96`, surviving at 128). Since then a token whose `length` exceeds 256,000 is rejected with `KeycloakTokenValidationError` (`token exceeds 256000 bytes`) before it is decoded and before any JWKS request. ⚠️ The id_token that `exchangeCode` verifies is decoded first by openid-client's `authorizationCodeGrant` (inside the token-response cap).
>
> `1.0.5` was a patch release. **Fixed**: once the JWKS cache had expired (10 minutes), a failing IdP (`503`, connection errors) had received a JWKS request on every validation — the failure backoff had counted only a cold cache's failed loads, not an expired cache's failed refreshes, so ten validations made ten IdP requests. Since then an expired cache's failed refresh enters the same backoff (0.2 seconds, doubling to at most 5, reset by a success), and a validation inside that window is refused at once, without reaching the IdP, with the error a cold cache gives (`KeycloakTokenValidationError`, caused by `KeycloakTransportError` `JWKS fetch backing off …`). Two defects the backoff had on a cold cache too were fixed: concurrent validations sharing one failed fetch had each counted as a failure, so a single `503` opened the longest window at once, and a recovering fetch started by a token with an unknown key id had not reset the count. A forged-kid token refused while the cache is fresh does not count as a failure, so a flood of them leaves valid tokens passing. ⚠️ After the IdP recovers, validations against the expired cache are therefore refused until the window ends (at most 5 seconds) — before `1.0.5`, they passed as soon as it came back. The range of `@keycloak/keycloak-admin-client` moved from `~26.7.0` to `~26.8.0`; of the representation types the facade exposes, only `IdentityProviderRepresentation` (reached through `RealmRepresentation.identityProviders`) changed: it gained an optional `organizationLinks` (a new link type whose fields are all optional) and marked `organizationId` `@deprecated`.
>
> `1.0.4` was a patch release. **Security**: token, introspection and OIDC discovery responses have since been read only up to 1,048,576 bytes after decompression — a usable token padded with 32 MiB of JSON whitespace had been read whole, on every grant, on introspection and on the admin client's own token grant. The cap is 16 times the longest bearer a default Keycloak 26.6 accepts, so no token a server accepts is refused; a larger response fails with `KeycloakAuthError` (`… failed: response body exceeds 1048576 bytes`), and the admin client sends no admin request. An access token that an HTTP header cannot carry (CR, LF, NUL or a character above U+00FF) has since failed the admin call with `KeycloakAuthError` before anything is sent — it had escaped as a raw `TypeError` (for CR, LF or NUL, one whose message quoted the whole token). **Fixed**: while the IdP's JWKS endpoint was failing, every token with an unknown key id had triggered another JWKS request, because the 30-second refetch window was stamped only on a successful fetch; since then it is stamped on each attempt, so an outage costs one request per window. ⚠️ A failed forced refetch therefore refuses a rotated key's tokens until its window ends (at most 30 seconds) — before `1.0.4`, they were accepted as soon as the IdP recovered.
>
> `1.0.3` was a patch release: with `expectedAudience` set to something other than the client id (a resource server), `exchangeCode(…, nonce)` had rejected a valid id_token issued by Keycloak as `invalid id_token`, because the access token's expected audience was demanded of the id_token too. Since then the id_token's `aud` is checked for the **client id** (OIDC Core §2, §3.1.3.7), so the exchange passes under the override, while an id_token whose `aud` lacks the client id is still refused even when it equals the override. `validate` still applies the override to access tokens, and the two checks share one JWKS cache and refetch limit.
>
> `1.0.2` was a security patch: `exchangeCode(…, nonce)` had not verified the id_token's **signature** in `1.0.0` and `1.0.1` — openid-client checks the nonce but not the signature of an id_token that comes straight from the token endpoint, so an id_token signed outside the realm JWKS (HS256, or a forged RS256) passed. Since then it goes through the SDK's hardened validator (signature · `signatureAlgorithms` · iss · aud · exp), as in the other eight languages, and a missing id_token is refused.
>
> `1.0.1` was a patch release of security and correctness fixes on top of `1.0.0`, the first release carrying the stability guarantee (the public API is under SemVer, and a breaking change requires a major bump). The PKCE verifier and tokens no longer leak through `console.log` / `JSON.stringify`, and an SDK error no longer carries the IdP's raw token response in its `cause` chain (both present in `1.0.0`); the configured clock skew now actually reaches validation; JWKS responses are size-capped, an empty `200` key set no longer replaces a good cached one, and failed fetches back off. ⚠️ **Config is now validated when it is built** — a `serverUrl` that is not an absolute http(s) URL, or a timeout that is not a finite number in `(0, 2147483647]` ms, throws `KeycloakConfigError`.
>
> ⚠️ **Upgrading from `0.1.0`? Two breaking changes since then, both at the type level only** — the runtime behaviour is unchanged and **the normal paths (`kc.auth.validate(token)`, `(await kc.admin()).users.search(...)`) are untouched**. (1) `JwtValidator` can no longer be built with `new` — use `JwtValidator.forJwksUri(...)`. (2) The five admin resource classes no longer expose their constructors in the emitted declarations; `AdminClient` assembles them, and they were never a consumer construction path. Both changes were made because the constructors were putting `jose` and `@keycloak/keycloak-admin-client` types onto this package's public surface.

## Requirements

- **Node.js 22 or newer** (`engines: { "node": ">=22" }`)
- **ESM-only** (`"type": "module"`) and **async-only** — every network method returns a `Promise` (`createAuthorizationRequest` is the one auth operation that does not return one; non-network calls such as `KeycloakClient.create` are synchronous too)
- Ships `.d.ts` type declarations, so you get full type checking
- A running Keycloak server (26.6 verified) to connect to

## Install

```bash
npm install @xzawed/keycloak-sdk
```

A bare install resolves `1.3.0`, and so does a `^1.0.0` range — at and above `1.0.0` a caret covers every `1.x`, so it picks up later minor and patch releases but never a `2.0.0`. Pin the exact version if you would rather not follow `latest`:

```bash
npm install @xzawed/keycloak-sdk@1.3.0
```

## Quickstart

The same three-step shape as every other language in the monorepo — **get a token → verify it → call the Admin API**.

```ts
import { KeycloakClient } from '@xzawed/keycloak-sdk'

const client = KeycloakClient.create({
  serverUrl: 'https://keycloak.example.com',
  realm: 'my-realm',
  clientId: 'my-client',
  clientSecret: process.env['KEYCLOAK_CLIENT_SECRET'], // load from env / a secret manager
})

try {
  // 1. Get a token via the client-credentials grant.
  //    TokenSet masks accessToken/refreshToken when logged or serialized.
  const token = await client.auth.clientCredentialsToken()

  // 2. Verify it with the hardened validator (algorithm pinning, exact iss, aud containment).
  const validated = await client.auth.validate(token.accessToken)
  console.log(`subject=${validated.subject} aud=${validated.audience.join(',')}`)

  // 3. Call the Admin API. `admin` is created lazily on first access (client-credentials grant).
  const admin = await client.admin()
  const users = await admin.users.search(undefined, 0, 10)
  console.log(`users=${users.map((u) => u.username).join(', ')}`)
} finally {
  await client.close() // closes the connection pools; a request made through this client afterwards fails
}
```

`validate()` expects the token's `aud` to contain `clientId` by default, but a stock realm does not put the client id into a client-credentials token. Either pass `expectedAudience: 'my-api'` to `create()` to check the audience your tokens actually carry, or add an audience mapper to the client in Keycloak (Client scopes → dedicated scope → Add mapper → Audience).

`admin.users.search(username)` matches `username` as a substring (`alice` also finds `malice`). For one user by exact username use `admin.users.findByUsername(username)`: it returns the user, or `null` when there is none, and throws `KeycloakConflictError` rather than pick one if the server returns two.

Role mappings and group membership go through the facade too. Pass the role as `roles.get` returns it (the SDK does not resolve names); `realmRoles` lists the user's direct realm role mappings only, not roles reached through a composite or a group:

```ts
const role = await admin.roles.get('editor')
await admin.users.addRealmRoles(userId, [role]) // removeRealmRoles takes the same array
const roles = await admin.users.realmRoles(userId)
await admin.users.joinGroup(userId, groupId) // leaveGroup(userId, groupId) undoes it
const groups = await admin.users.groups(userId) // first = 0, max = 100
const members = await admin.groups.members(groupId) // first = 0, max = 100
```

Client roles, client secrets, passwords and sessions are there as well. `clientUuid` is the client's internal id (`clients.create` returns it), not its `clientId`:

```ts
await admin.clients.createRole(clientUuid, { name: 'reader' })
const reader = await admin.clients.getRole(clientUuid, 'reader') // also roles, updateRole, deleteRole
await admin.users.addClientRoles(userId, clientUuid, [reader]) // removeClientRoles takes the same array
const direct = await admin.users.clientRoles(userId, clientUuid) // direct mappings only
const { value } = await admin.clients.getSecret(clientUuid) // no value for a public client
const fresh = await admin.clients.regenerateSecret(clientUuid) // the old secret stops working at once
await admin.users.resetPassword(userId, newPassword, true) // true: must be changed at the next login
const stored = await admin.users.credentials(userId) // deleteCredential(userId, credentialId) removes one
const online = await admin.users.sessions(userId) // online sessions; logout(userId) ends them all
```

An empty role array changes nothing; the four mapping writes refuse `null` and `undefined` with a `KeycloakTransportError` before sending anything, because Keycloak answers a removal without a list by removing every mapping of that kind (realm, or that client).

When an admin facade call (not `raw()`) is answered HTTP 401, the SDK passes the Bearer that call sent to the token provider's optional `invalidate(token)`. The built-in `ClientCredentialsTokenProvider` then drops its cached token if it is still that one, so the next call obtains a new token; the 401 call itself still fails with its usual `KeycloakAdminError` and is not retried. A custom `TokenProvider` can implement the same hook.

`KeycloakClient` implements `AsyncDisposable`, so `await using client = KeycloakClient.create(…)` cleans up when the scope exits.

For the browser/authorization-code flow, start with `client.auth.createAuthorizationRequest(redirectUri)` and exchange the callback with `client.auth.exchangeCode(code, redirectUri, codeVerifier, nonce)`. Pass `nonce` back: openid-client compares the claim, then the exchange runs `validateIdToken`. If you omit it, openid-client refuses an id_token that carries a nonce (the other eight SDKs skip the id_token check). `redirectUri` must be an absolute URL without a query or a fragment. Both calls send it normalized (`http://localhost:3000` goes out as `http://localhost:3000/`), because Keycloak requires the two requests to carry the same string. Register that form, or a `/*` wildcard, in the client's Valid Redirect URIs.

To add parameters to the authorization URL, pass `extraParams`:

```ts
const request = client.auth.createAuthorizationRequest('https://app.example.com/callback', {
  extraParams: { login_hint: 'alice@example.com', prompt: 'login' },
})
```

A parameter the SDK sets itself (`state`, `scope`, `redirect_uri`, …), one that would replace the request, move the answer or put a secret in the URL (`request`, `request_uri`, `response_mode`, `client_secret`, …), a name given twice (case is ignored, as Keycloak does), a name with characters outside `A-Z a-z 0-9 . _ ~ -` and a value that is not a well-formed string are refused with `KeycloakConfigError`.

To cancel an auth call, pass `{ signal }` as its last argument: `clientCredentialsToken({ signal })`, `refresh(token, { signal })`, `introspect(token, { signal })`, `logout(token, { signal })` and `exchangeCode(code, redirectUri, codeVerifier, nonce, { signal })`. A signal that is already aborted sends nothing, and one that aborts while the request is in flight closes it. Either way the call rejects with the signal's `reason` (an `AbortError` unless you gave one), not with `KeycloakTransportError`, so your own cancellation is not mistaken for a network failure. `readTimeoutMs` still applies. The id_token check after an exchange and `validate()` are not cancelled: a JWKS fetch runs to completion.

To cancel admin calls, make them through `withOptions({ signal })`, which gives the same five resources:

```ts
const admin = await client.admin()
const user = await admin.withOptions({ signal: AbortSignal.timeout(2_000) }).users.get(id)
```

The call rejects with the signal's `reason`, as above. Aborting a write does not undo it, because the server may already have applied it. A token grant that other calls also wait for is not cancelled, and `raw()` takes no signal from here.

To administer another realm, pass its name as `realm`; `realm` and `signal` can be given together:

```ts
const tenant = admin.withOptions({ realm: 'tenant-a' })
const tenantUserId = await tenant.users.create({ username: 'alice', enabled: true })
```

The token still comes from the configured realm, so the service account needs admin rights in the other realm too — a client in the `master` realm can be given them for any realm. `users`, `clients`, `roles` and `groups` work on that realm; `realms` is the realm collection either way. ⚠️ Pass a realm name your application chose, never one taken from a request: the service account's rights decide what the server allows, and with a `master` account that is every realm.

### Client authentication by TLS certificate

For a confidential client that Keycloak authenticates by its TLS client certificate (Client authenticator: *X509 Certificate*, RFC 8705 `tls_client_auth`), set `clientAuthentication` and leave `clientSecret` unset:

```ts
const client = KeycloakClient.create({
  serverUrl: 'https://keycloak.example.com',
  realm: 'my-realm',
  clientId: 'my-client',
  clientAuthentication: { method: 'tls_client_auth' },
  tls: { ca, cert, key }, // optional: omit when a mesh or proxy presents the certificate
})
```

| Setting | Behaviour |
| --- | --- |
| `clientAuthentication` unset (default) | With `clientSecret`, the secret goes in the form body. Without it, the client is public and `admin()` throws `KeycloakConfigError`. |
| `clientAuthentication: { method: 'tls_client_auth' }` | Grants, introspection, logout and the admin token grant send `client_id` in the form body only, and `admin()` works without a secret. Setting `clientSecret` as well throws `KeycloakConfigError`. |

Without a secret, in either mode, no request carries a `client_secret` field or an `Authorization` header.

### Client authentication by signed JWT (`private_key_jwt`)

For a confidential client that Keycloak authenticates by a JWT signed with the client's private key (Client authenticator: *Signed JWT*, RFC 7523 `private_key_jwt`), pass the key and leave `clientSecret` unset:

```ts
const client = KeycloakClient.create({
  serverUrl: 'https://keycloak.example.com',
  realm: 'my-realm',
  clientId: 'my-client',
  clientAuthentication: {
    method: 'private_key_jwt',
    privateKeyPem, // unencrypted PKCS#8: -----BEGIN PRIVATE KEY-----
    algorithm: 'RS256', // optional, default RS256
    keyId: 'my-key-id', // optional: sent as the JWT `kid` header
  },
})
```

- Every request that identifies the client (the three grants, introspection, logout, the token provider and the admin token grant) carries a fresh `client_assertion` with `client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer`, plus `client_id`. No `client_secret` field and no `Authorization` header. `admin()` works without a secret.
- The assertion is signed per request and never reused: `iss` = `sub` = `clientId`, `aud` = the realm issuer (the `frontendUrl` one when set, the same value the SDK expects in token `iss`), a random `jti`, `iat` = now and `exp` = `iat` + 60 seconds.
- `algorithm` is one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384 and must match the key: an RSA key of at least 2048 bits for RS\*/PS\*, a P-256 / P-384 key for ES256 / ES384 (ES512 is not supported). Use the algorithm the client's *Signature algorithm* setting in Keycloak names, and register the matching certificate or public key there (with a `kid` only if Keycloak knows it).
- The key is parsed once, by `defineConfig`. `privateKeyPem` must be exactly one `PRIVATE KEY` block (surrounding whitespace is ignored, any other text is not). A key that is not an unencrypted PKCS#8 PEM (PKCS#1 `RSA PRIVATE KEY`, SEC1 `EC PRIVATE KEY` or an encrypted key) throws `KeycloakConfigError` — convert it with `openssl pkcs8 -topk8 -nocrypt`. So does a key that does not match `algorithm`, or setting `clientSecret` as well. No message quotes the key.
- The configuration keeps only the parsed key, not the PEM: `JSON.stringify` and `util.inspect` of the configuration show `{ method: 'private_key_jwt', algorithm, keyId }`.

### Outbound proxy

`HTTP_PROXY`, `HTTPS_PROXY` and `NO_PROXY` apply to the SDK's requests when Node's own switch is on: `NODE_USE_ENV_PROXY=1` or `--use-env-proxy`. The SDK reads the switch itself, so it also works on Node 22 releases that do not know it. Without the switch the variables are ignored. The `tls` settings apply to Keycloak inside the tunnel, not to an `https://` proxy. A proxy URL that cannot be used throws `KeycloakConfigError`. The other languages, retries and request logging: [Proxies, retries and request logging](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/proxies-retries-logging.md).

## Security defaults

Hardened JWT validation, not the unsafe library defaults:

- **Algorithm pinning** — signature algorithms are pinned by configuration (`RS256` by default); `alg: none` and header-supplied algorithms are rejected.
- **Strict claim checks** — exact `iss` match, `aud` containment check, mandatory `exp`, and a bounded clock skew (30s by default). `validate()` also refuses a token whose payload `typ` is not `Bearer` or `DPoP` (compared case-insensitively, as Keycloak does), such as an id, refresh, offline or logout token. The id_token that a nonce-checked `exchangeCode` validates must carry an `azp` equal to the client id when it has more than one audience, and any `azp` it carries must equal the client id.
- **id_token** — `auth.validateIdToken(idToken)` checks an id_token you already hold. It runs the same check that a nonce-checked `exchangeCode` runs after openid-client compares `nonce`, and uses `validate()`'s JWKS cache: `aud` must contain the client id (not `expectedAudience`), payload `typ` must be exactly `ID`, and `azp` must be the client id when present and is required when `aud` has several values. It does not compare `nonce`. A failed check throws `KeycloakTokenValidationError`.
- **DoS-safe JWKS refetch** — a fetched key set is used for 300 seconds. After that, the next validation fetches it again as on a cold cache and fails if that fetch fails (expired keys are never used, not even during an IdP outage). Until then, the key set is refetched only on an unresolved key ID and never on a bad signature, and a cooldown rate-limits refetches to a minimum interval (`jwksMinRefetchSeconds`, 30s by default) — so **while the key set is fresh**, no number of forged tokens can make the SDK send more than one JWKS request per interval. A *failed* fetch is bounded separately: consecutive failures back off exponentially (0.2s, doubling, capped at 5s, with jitter), and inside that window the SDK **fails fast without contacting the IdP**. So a cold or expired cache during an IdP outage no longer turns every validation into a request (measured: 20 attempts → 1 request, down from 20). ⚠️ The SDK never sleeps — it returns the error immediately, so you decide how to pace retries.
- **Bounded token input** — a token longer than 256,000 bytes is rejected with `KeycloakTokenValidationError` before it is decoded and before any JWKS request. An `id_token` in a 200 token response is held to the same bound before anything decodes it: an id_token longer than 256,000 bytes fails the call with `KeycloakAuthError`, with or without a nonce. ⚠️ An id_token within the bound is still parsed by openid-client's `authorizationCodeGrant` along with the token response (capped at 1,048,576 bytes) before `exchangeCode` verifies it.
- **Secret handling** — `clientSecret` and tokens are masked as `***` in `toString`, `JSON.stringify`, and `util.inspect` output; TLS verification is on by default.

Masking covers those three serialization paths, which are the ones most loggers use. It does not cover direct property access, so it is defence in depth rather than a guarantee about your logs.

## Versioning and support

This SDK is **`1.0`** and follows SemVer: a breaking change to the public API requires a **major** bump. CI enforces that promise: on every build it compares this SDK's public API with the **previously published artifact** (api-extractor, whose report is diffed against the published tarball), and a removal or an incompatible change fails the build. ⚠️ **This check has a known gap**: it compares the emitted type surface as text, so adding a **required** field to an input interface passes the check even though it breaks callers. That case is caught by review, not by CI. ⚠️ **The check compares the API _surface_.** It does not catch a change that keeps the surface identical but alters behaviour, so read the release notes before upgrading.

Only the newest release of each language SDK receives security fixes. There are no long-term-support lines, and fixes are not backported to older releases.

**Each of the nine languages is versioned independently.** All nine reached `1.0.0` in the same release wave because they earned the same guarantee at the same time — they do **not** move in lockstep afterwards.

## Documentation

- [Project overview](https://github.com/xzawed/KeyCloakSDK) — all nine languages, what is identical and what is not
- [Changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) — **read this before upgrading**; breaking changes are listed per language
- [Getting started](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/getting-started.md) — install and quickstart for this language
- [Compatibility](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/reference/compatibility.md) — which Keycloak server range and base libraries each published version shipped against
- [Deploying a Keycloak server](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/deploying-keycloak-server.md)
- [Security policy](https://github.com/xzawed/KeyCloakSDK/blob/main/SECURITY.md)
- [Node example](https://github.com/xzawed/KeyCloakSDK/blob/main/node/examples/quickstart.ts)

## License

Apache-2.0 — see [LICENSE](https://github.com/xzawed/KeyCloakSDK/blob/main/node/LICENSE).
