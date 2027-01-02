# Keycloak SDK for Kotlin

A coroutine-first Keycloak client library for Kotlin/JVM that covers both **Authentication (OIDC / OAuth2)** and the **Admin REST API** behind one consistent facade.

Part of a **nine-language polyglot SDK** (Java · Python · Node · Go · C# · PHP · Rust · Ruby · Kotlin) whose concepts, layers, and flows have the same shape in every language — [github.com/xzawed/KeyCloakSDK](https://github.com/xzawed/KeyCloakSDK).

> **`1.3.0` is on Maven Central** — a minor release on top of `1.2.0`. **Added**: 22 admin methods for a user's realm and client role mappings, groups, password, credentials and sessions, for client roles and client secrets, and for a group's members; `admin.forRealm(name)`, which gives the same `users()`, `clients()`, `roles()` and `groups()` for another realm with the token of the configured one (⚠️ pass only realm names your application chose: a service account of `master` can reach every realm); and a second argument of `createAuthorizationRequest`, for `login_hint`, `prompt`, `kc_idp_hint` and other parameters of the login URL. **Security**: a token whose header has `crit` is refused (RFC 7515 §4.1.11 — the SDK processes no extension); one that named `b64` had passed when the realm's key signed it. **Fixed**: an absurdly large `expires_in` no longer escapes as a `DateTimeException`. ⚠️ Behaviour that changed: every request the SDK sends now carries the `User-Agent` `keycloak-sdk-kotlin/1.3.0` — change a proxy, WAF or log rule that matched the old value (`Java/…`, and `Apache-HttpClient/…` on admin requests); a JVM `http.agent` still goes in front of it, now on admin requests too; and a realm name that cannot be written as UTF-8 is refused as a configuration error (it was sent as another name). Read the [CHANGELOG](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) before upgrading.
>
> `1.2.0` was a minor release on top of `1.1.0`. **Added**: `frontendUrl`, a public URL for deployments where the app reaches Keycloak at an internal address while browsers and the token's `iss` use a public one — the expected issuer and the authorization URL use it, every request the SDK sends still goes to `serverUrl` (⚠️ the previous `KeycloakConfig` constructor stays only for binary compatibility: Java source that called it with eleven arguments must add three trailing `null`s (`frontendUrl`, `sslContext`, `clientAuthentication`) to compile; Kotlin callers are unaffected); `sslContext`, for a private CA and a client certificate (mTLS) on every request the SDK sends — certificate verification stays on; two ways for a confidential client to authenticate without a secret, `ClientAuthentication.TlsClientAuth` (RFC 8705) and `ClientAuthentication.PrivateKeyJwt(pem, …)` (RFC 7523); `admin.users().findByUsername(username)`, which returns the one user whose username matches exactly, `null` when there is none, and throws `KeycloakAdminException.Conflict` (409) instead of picking when two come back (`users().search(...)` matches substrings of the username, email and names); and a three-argument `JwtValidator.forRealm` without Nimbus types — the four-argument form that takes a `Set<JWSAlgorithm>` is Deprecated and goes in 2.0 (a Kotlin call with three arguments binds to the new form, and compiled binaries keep working). **Security**: a `KeycloakAuthException` from the token or introspection endpoint no longer carries the IdP's `error_description` — its message ends `… failed: HTTP <status>`, and the OAuth code is still in `oauthError`. The description used to be masked, and values the request never sent (a token the IdP planted, values shorter than 20 characters or all lowercase, another client's token) stayed in the message; ⚠️ code that matched the IdP's wording (`Invalid client credentials` and the like) should look at the OAuth code instead. It also carries 6 more security fixes and 18 fixes. ⚠️ Behaviour that changed: `admin` after `KeycloakClient.close()` throws `IllegalStateException("KeycloakClient is closed")`, and `close()` is idempotent; `signatureAlgorithms` outside RS256/384/512, PS256/384/512 and ES256/384/512 (exact case) is refused when the config is built; `refresh()` now returns the id_token the server sent in `TokenSet.idToken`; the admin client follows the JVM's default `ProxySelector`; and a realm name you set already percent-encoded (`my%20realm`) is now encoded again — set the realm name as is. Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.1.0` was a minor release on top of `1.0.9`. **Added**: `AuthClient.validateIdToken` (`suspend`), which validates an id_token by the rules the code exchange applies. **Security**: the admin facade's get · update · delete methods now send an id or name as one path segment, each byte outside RFC 3986 unreserved written as `%XX`, and refuse `.` and `..` before any request (a transport error, `admin request failed: a path segment cannot be "." or ".."`). Before, `..` went out raw (Keycloak 26.6 refuses it with 400 — unlike six of the other SDKs, the path was not folded onto the realm), `;` went out raw, and the users · clients · roles `delete` sent `/` raw too. It also carries 11 more security fixes, and 11 of its entries open with ⚠️ — behaviour that changed (refused redirect URIs, token and introspection responses accepted on HTTP 200 only, `logout` successful on 204 only, among others). Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.0.9` was a patch release on top of `1.0.8`. **Fixed**: the POM `<description>` on Maven Central stated the floor as "Kotlin 2.2+ / JDK 21+", but the JDK floor has been **17** since `1.0.1` (`jvmTarget = JVM_17` plus `-Xjdk-release=17`, as [Requirements](#requirements) says). The published POMs of `1.0.1` through `1.0.8` carry that wording; from this release the description says "JDK 17+". The code and the bytecode are unchanged. No public API changed; the stability guarantee below is unchanged. ⚠️ **A coordinate written without a version resolves nothing in Gradle or Maven**, and nothing falls back to the newest release — name `1.0.9` explicitly as shown below (Maven Central is immutable, so every earlier `0.x` stays published forever too: no delete, no yank, no unlist). ⚠️ **Consumer floor: Kotlin 2.2+** — the published jar carries `@Metadata(mv=[2,2,0])` and declares `kotlin-stdlib 2.2.21`, deliberately lower than the 2.4.21 toolchain used to build it.
>
> `1.0.8` was a patch release on top of `1.0.7`. **Security**: the admin client now checks the access token it sends as a Bearer against one rule shared by all nine SDKs — after leading and trailing SP, HTAB, CR and LF are stripped, it must be a non-empty RFC 6750 `b64token` (ASCII letters and digits and `-._~+/`, with `=` only at the end). Because the admin library attaches the stored token itself, the admin client accepts the access token of a grant response only when it is already such a `b64token`, with nothing to strip; anything else fails with `KeycloakTransportException` and is not cached. HTAB, SP and Latin-1 used to be sent as is, and HttpCore replaced C1 characters and characters above U+0100 with `?` (measured). The responses the SDK reads itself (token, introspection, JWKS and admin) are now read in full within the configured timeout, counted from when the request is sent. The timeout used to apply to each read only, so a server that trickled bytes, each just inside the read timeout, held one call for about the size cap times the read timeout (on the JVM, 33.6 seconds with one trickled TLS record); such a call now ends with the existing timeout error, within the deadline plus one read. Still open: the admin client's header and chunk framing is timed per read. JWKS key sets now follow one rule in all nine SDKs — a set expires 300 seconds after the load that fetched it finished, and an expired set is treated as a cold cache: the next validation fetches it again through the cold-load path (the same single flight and the same failure backoff) and rejects the token if that fetch fails, instead of validating with the stale keys. The Kotlin SDK's key-set lifetime was already 300 seconds; it now states Nimbus's default 300-second TTL and the disabled outage tolerance explicitly (the behaviour is unchanged) and keeps refresh-ahead: a validation in the last 30 seconds before expiry refreshes the set once in the background, and a failed refresh does not extend its lifetime. ⚠️ If the JWKS cannot be reached for more than 300 seconds, validation fails — by design, because the SDK cannot tell an unreachable JWKS from a key the IdP has removed. **Changed**: ⚠️ an admin response — lists and `raw()` success bodies included — must now arrive in full within the configured timeout (the response deadline above). The timeout used to apply per read, so a large list over a slow link was received to its end; that is now a timeout error, so raise the timeout if you fetch large lists over a slow link. The Go, Rust, Node, PHP and .NET admin clients already behaved this way. The documentation Dokka renders (including the published `-javadoc.jar`) and the comments of `examples/quickstart.kt`, which this README links, are now in English; the code is unchanged. No public API changed.
>
> `1.0.7` was a patch release on top of `1.0.6`. **Security**: the admin client had the Java SDK's defect, on the same RESTEasy engine: a server wrote all of the 64 MiB it attached to the 201 body of a `create` or the 2xx body of an `update` or `delete`, a server that stalled after the result turned a usable response into a `KeycloakTransportException` (4,019–4,042 ms with a 4-second read timeout in plaintext; 8,027–8,096 ms over TLS 1.3), and for a 64 MiB error body with a media type one call allocated about 477 MB across the JVM and put all of it in `KeycloakAdminException.keycloakError`. The rule is now the Java SDK's: only a response read to EOF returns its connection to the pool, any other response is peeked at for 1 ms and then its connection is closed (the server wrote 0.07–0.2 MB; 11–72 ms in front of a stalled server), and an error body is cut at 1,048,576 bytes, the token-response cap (about 11 MB for one call; an error response's stream read through `raw()` also reaches its end at that length). An error body from the token or logout endpoint is still refused when it exceeds that cap, as before, and a JSON success body with a media type is read as before. `validate()` had the Java SDK's other defect too, from the same Nimbus, which decodes a token's header and claims without a limit before it checks the signature: a token longer than 256,000 bytes is now rejected with `TokenValidationException` (`token exceeds 256000 bytes`) before `validate()` hands it to the IO dispatcher, and the id_token of `exchangeCode` goes through the same check — ⚠️ but `OIDCTokenResponseParser` parses that id_token first (inside the token-response cap). The Jackson versions the published POM manages move from 2.22.3 to 2.22.4 (six artifacts; `jackson-annotations` stays at 2.22). No public API changed (the new constant is `internal`).
>
> `1.0.6` was a patch release on top of `1.0.5`. **Security**: the response caps now bound a response's framing, not only its body. The auth calls and the JWKS fetch went through the JDK's `HttpURLConnection`, which buffered chunked trailers without limit (a token response carrying 32 MiB of trailer lines was accepted, about 170 MB allocated for one call), drained the rest of an over-cap chunked body when closing it, and let endless `1xx` interim responses escape as a `StackOverflowError`. They now go through Apache HttpClient 4.5.14 / HttpCore 4.4.16, which the admin client already used. Both transports read response lines up to 8,192 bytes and header (trailer) sections up to 100 fields; the auth transport also holds the framing read with a body to 8 times the body cap, accepts at most 8 `1xx` responses and refuses a first line that is not a status line. A response over a limit fails with that transport's `KeycloakTransportException`, and on the auth transport its connection is closed rather than drained; an admin framing error no longer quotes the offending line in its cause chain. The admin client also stops reading a token response it rejects, and refuses an access token an HTTP header cannot carry (CR, LF, NUL, another C0 control other than HTAB, or DEL) before any admin request — HttpCore used to rewrite it silently. A `KeycloakAuthException` message no longer prints a value the request sent that the IdP echoed in `error_description` re-encoded: `1.0.5` masked only the verbatim, Nimbus-stripped and form-encoded forms, so RFC 3986 percent-encoding, the other common encoders' forms, double encoding, `%uXXXX` and HTML numeric references were printed whole. Such spans are now masked as `***`, and an `error_description` over 4,096 characters is replaced by `(error_description omitted: N chars > 4096)`. ⚠️ The admin client's token-request error keeps its type and message, but its cause chain is now a copy holding only type names and stack frames — code that pulled a `WebApplicationException` (and its buffered response body) out of it no longer finds one. `keycloak-sdk-kotlin` now declares `org.apache.httpcomponents:httpclient` 4.5.14 and `commons-codec` 1.15 directly (both at `runtime` scope) — the versions admin's RESTEasy already brought in, so of the 69 artifacts a Maven consumer resolves, only the SDK's own version differs from `1.0.5`. ⚠️ **Connections are now pooled** in one process-wide pool, up to 50 per route (host, port, proxy): idle connections do not close on their own (the next call closes those idle for 5 seconds, or for the server's shorter `Keep-Alive` timeout), a call beyond 50 concurrent connections to one route waits for one — cancelling its coroutine ends that wait at once with `CancellationException` — the JVM-wide `CookieHandler`, `ResponseCache` and `java.net.Authenticator` are no longer consulted, and a new connection dropped before its status line is not retried. No public API changed.

## Requirements

- **Kotlin 2.2+** on **JDK 17+** — this is the floor of the **published** `1.3.0`; `1.0.1` is the release that lowered it (`jvmTarget = JVM_17` plus `-Xjdk-release=17`). ⚠️ **`1.0.0` needed JDK 21** — `kotlin-v1.0.0` carried only `jvmToolchain(21)` and no `jvmTarget` ([detail](../docs/guides/getting-started.md#kotlin)). The SDK is built with Kotlin 2.4.21 but pins `languageVersion`/`apiVersion` to 2.2, so its published metadata is consumable by any Kotlin 2.2+ compiler.
- A Keycloak server to connect to (integration-tested against Keycloak 26.6).

Every network call is a `suspend` function — blocking calls into the underlying JVM libraries run on `Dispatchers.IO` via `runInterruptible`. `createAuthorizationRequest` is the one `AuthClient` call that is not, because it needs no network. The facade accessors such as `admin.users()` are synchronous too, because they do no I/O. Public API visibility is enforced with `explicitApi()`.

The published `1.3.0` reuses the verified JVM stack of its sibling Java SDK — `org.keycloak:keycloak-admin-client`, `com.nimbusds:oauth2-oidc-sdk`, `com.nimbusds:nimbus-jose-jwt` and, for the auth and JWKS transport, `org.apache.httpcomponents:httpclient` — plus `kotlinx-coroutines-core` for the coroutine boundary. The exact versions are pinned in the published POM; the `main` branch may already be ahead of it.

## Install

Gradle Kotlin DSL:

```kotlin
dependencies {
    implementation("io.github.xzawed:keycloak-sdk-kotlin:1.3.0")
}
```

## Quickstart

```kotlin
import io.github.xzawed.keycloak.KeycloakClient
import io.github.xzawed.keycloak.KeycloakConfig
import kotlinx.coroutines.runBlocking
import org.keycloak.representations.idm.UserRepresentation

fun main() = runBlocking {
    val config = KeycloakConfig(
        serverUrl = "https://kc.example.com",
        realm = "myrealm",
        clientId = "admin-cli",
        clientSecret = "changeme".toCharArray(), // load from an env var / secret manager
    )

    // use { }: close() releases the admin client if it was created and closes the JWKS key source.
    KeycloakClient.create(config).use { client ->
        // 1. Get a token (client-credentials grant). TokenSet.toString() masks the tokens as "***".
        val token = client.auth.clientCredentialsToken()
        println("token type=${token.tokenType} expiresAt=${token.expiresAt}")

        // 2. Validate it (hardened, see below).
        val validated = client.auth.validate(token.accessToken)
        println("subject=${validated.subject} issuer=${validated.issuer}")

        // 3. Call the Admin API. admin is created lazily on first access.
        val userId = client.admin.users().create(
            UserRepresentation().apply {
                username = "alice"
                isEnabled = true
            },
        )
        println("created userId=$userId")
    }
}
```

> **Audience on a default realm** — `validate` requires the token's `aud` to contain `expectedAudience`, which defaults to your `clientId`. A stock Keycloak realm does *not* put the client id into a client-credentials token's `aud`, so on a default realm step 2 fails. To fix it, either set `expectedAudience = "my-api"` to the audience your realm actually issues (also the right setting when the token targets a resource server rather than the requesting client), or add an *Audience* protocol mapper to the client in Keycloak.

**Client authentication by TLS certificate (`tls_client_auth`, RFC 8705 §2)** — for a client whose Keycloak authenticator is *X509 Certificate*, set `clientAuthentication = ClientAuthentication.TlsClientAuth` and leave `clientSecret` unset (setting both throws `KeycloakConfigException`). The client stays confidential: `clientCredentialsToken()`, `introspect()` and `admin` work without a secret. Every request that identifies the client then sends `client_id` as a form field, with no `Authorization` header and no `client_secret`. The certificate comes from `sslContext` (its key managers) or from a mesh or proxy in front of Keycloak; the SDK does not require one to be configured. Without `clientAuthentication`, a config with no secret is a public client, as before.

```kotlin
val config = KeycloakConfig(
    serverUrl = "https://kc.example.com",
    realm = "myrealm",
    clientId = "x509-service",
    sslContext = mtlsContext, // key managers present the client certificate
    clientAuthentication = ClientAuthentication.TlsClientAuth,
)
```

**Client authentication by signed JWT (`private_key_jwt`, RFC 7523 §2.2)** — for a client whose Keycloak authenticator is *Signed JWT*, set `clientAuthentication = ClientAuthentication.PrivateKeyJwt(privateKeyPem, algorithm = "RS256", keyId = null)` and leave `clientSecret` unset (setting both throws `KeycloakConfigException`). The client stays confidential: `clientCredentialsToken()`, `introspect()` and `admin` work without a secret. Every request that identifies the client — the token grants, introspection, logout and the admin client's own grants — then sends `client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer` and a fresh `client_assertion` as form fields, with no `Authorization` header and no `client_secret`. Each assertion is signed with your key and carries `iss` = `sub` = the client id, `aud` = the realm issuer (`{frontendUrl or serverUrl}/realms/{realm}`), a random `jti`, `iat` = now and `exp` = `iat` + 60 seconds; the header has `alg` and, when you pass `keyId`, `kid` (it must then match the key Keycloak has for the client). The key must be an unencrypted PKCS#8 PEM — exactly one `-----BEGIN PRIVATE KEY-----` block, with nothing but whitespace around it (convert other forms with `openssl pkcs8 -topk8 -nocrypt`) — `algorithm` one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384 (ES512 is not supported), an RSA key at least 2048 bits, and an EC key on the curve of its algorithm (P-256 for ES256, P-384 for ES384). A bad value throws `KeycloakConfigException` when `PrivateKeyJwt` is constructed — never at request time; the messages never quote the key, and `toString()` shows only the method, algorithm and key id.

```kotlin
val config = KeycloakConfig(
    serverUrl = "https://kc.example.com",
    realm = "myrealm",
    clientId = "jwt-service",
    clientAuthentication = ClientAuthentication.PrivateKeyJwt(
        privateKeyPem = File("client-key.pem").readText(),
        algorithm = "ES256",
    ),
)
```

**Extra parameters on the login URL** — `createAuthorizationRequest(redirectUri, extraParams)` adds your own parameters next to the ones the SDK sets:

```kotlin
val request = client.auth.createAuthorizationRequest(
    "https://app.example.com/callback",
    mapOf("login_hint" to "alice@example.com", "prompt" to "login"), // also kc_idp_hint, ui_locales, acr_values, max_age, ...
)
```

A name the SDK sets or that does not belong on this URL (`state`, `redirect_uri`, `client_secret`, `response_mode`, …), a name with a character outside `A-Z a-z 0-9 . _ ~ -`, a name repeated ignoring case, and a value that cannot be encoded as UTF-8 throw `KeycloakConfigException`.

To look a user up by exact username, call `admin.users().findByUsername("alice")` — it returns the user or `null`, and throws `KeycloakAdminException.Conflict` if Keycloak ever returns two; `users().search(...)` is a substring match.

To map realm roles to a user, pass the representations `admin.roles().get(name)` returns (they carry both `id` and `name`) to `admin.users().addRealmRoles(userId, roles)` / `removeRealmRoles(userId, roles)`; `realmRoles(userId)` lists the roles mapped directly to the user (not the effective set). Group membership is `admin.users().joinGroup(userId, groupId)` / `leaveGroup(userId, groupId)`, listed by `admin.users().groups(userId, first, max)` and `admin.groups().members(groupId, first, max)`.

Client roles live on the client's `id` (its UUID, not its `clientId`), and a user's password, credentials and sessions on `users()`:

```kotlin
val clients = admin.clients()
val users = admin.users()
val role = clients.getRole(clientUuid, "reader")               // also roles, createRole, updateRole, deleteRole
users.addClientRoles(userId, clientUuid, listOf(role))         // also clientRoles, removeClientRoles
val secret = clients.regenerateSecret(clientUuid).value        // the old secret stops working at once
users.resetPassword(userId, newPassword, temporary = true)     // must be changed at the next login
users.logout(userId)                                           // ends all sessions; also sessions, credentials, deleteCredential
```

To work on another realm with the same client, take its resources from `admin.forRealm(name)`:

```kotlin
val customers = admin.forRealm("customers")                    // users(), clients(), roles(), groups()
val id = customers.users().create(user)
```

The token still comes from the configured realm, so the client's service account needs admin rights in the other realm (for example, a client in `master`). The realm collection and `raw()` stay on the admin client, and a name the config refuses throws `KeycloakConfigException`. ⚠️ Pass a realm name your application chose, never one taken from a request — the service account's rights decide what the server allows, and with a `master` account that is every realm.

Admin failures surface as the sealed `KeycloakAdminException` (`NotFound` / `Conflict` / `Forbidden` / `Other`, each carrying `status`), or `KeycloakTransportException` on a network failure — so a `when` over them is exhaustive.

## Security defaults

- **Algorithm pinning** — the accepted signature algorithms are fixed by config (`RS256` by default); `alg: none` and header-supplied algorithms are rejected.
- **Strict claim checks** — exact `iss` match, `aud` containment check, mandatory `exp`, and a bounded clock skew (30s by default). `validate` also refuses a token whose payload `typ` is not `Bearer` or `DPoP` (compared case-insensitively, as Keycloak does), such as an id, refresh, offline or logout token. The id_token that a nonce-checked `exchangeCode` validates must carry an `azp` equal to the client id when it has more than one audience, and any `azp` it carries must equal the client id.
- **id_token** — `auth.validateIdToken(idToken)` (suspend) checks an id_token you already hold. When `exchangeCode` is given a nonce, it runs this same check before it compares `nonce`. The check uses `validate`'s JWKS cache, and its rules include: `aud` must contain the client id (not `expectedAudience`), payload `typ` must be exactly `ID`, and `azp` must be the client id when present and is required when `aud` has several values. `validateIdToken` itself does not compare `nonce`. It fails with `TokenValidationException`.
- **DoS-safe JWKS refetch** — key sets are cached for at most 300 s. After that, the next validation fetches the set again, and if that fetch fails, the validation fails — there is no fallback to the old keys, even during an IdP outage (a validation in the last 30 s before the set expires refreshes it in the background). Until the set expires, a refetch is triggered only by an unresolved key ID and never by a bad signature, and refetches are rate-limited to a minimum interval (`jwksMinRefetch`, 30s by default). So no volume of forged tokens makes this SDK issue more than **two** JWKS requests per interval. (Two, not one: the underlying Nimbus rate limiter opens each window with one request already credited. Measured against a flood of unresolved key ids.)
- **Bounded token input** — a token longer than 256,000 bytes is rejected with `TokenValidationException` before it is decoded and before any JWKS request. An `id_token` in a 200 token response is checked against the same limit before anything decodes it: an id_token longer than 256,000 bytes fails the call with `KeycloakAuthException`, with or without a nonce. ⚠️ An id_token within the limit is still parsed by Nimbus's `OIDCTokenResponseParser` along with the token response (capped at 1,048,576 bytes) before `exchangeCode` verifies it.
- **Secret handling** — `KeycloakConfig.toString()`, `TokenSet.toString()` and `AuthorizationRequest.toString()` mask the client secret, tokens and the PKCE `codeVerifier` as `***` (no prefix), and the secret is held as a `CharArray`. TLS verification is on by default.

Masking covers this SDK's own `toString()`. ⚠️ It does **not** cover serialization: these types carry no serialization hook (no `@Serializable`, no custom `KSerializer`), so kotlinx.serialization, Jackson or Gson reading their properties emits the raw value — [SECURITY.md](../SECURITY.md) lists exactly that as a measured gap, and an earlier version of this README claimed the opposite. Nor can masking cover what your logging framework, a debugger, or a heap dump does with a value you hand it. The `CharArray` secret is defence in depth rather than an erasure guarantee — `keycloak-admin-client` and Nimbus both take `String`, so the secret is copied into an unerasable heap string at the point of use.

## Versioning and support

This SDK is **`1.0`** and follows SemVer: a breaking change to the public API requires a **major** bump. That promise is enforced by CI: every build compares this SDK's public API with the **previously published artifact** (japicmp against the published jar), and a removal or an incompatible change fails the build. ⚠️ **The check compares the API _surface_.** It does not catch a change that keeps the surface identical but alters behaviour, so read the release notes before upgrading.

Only the newest released version of each language SDK receives security fixes; there are no long-term-support lines, and fixes are not backported to older releases.

**Each of the nine language SDKs is versioned independently.** All nine reached `1.0.0` in the same release wave because they earned the same guarantee at the same time — they do **not** move in lockstep afterwards.

## Documentation

- [Project overview](https://github.com/xzawed/KeyCloakSDK) — all nine languages, what is identical and what is not
- [Changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) — **read this before upgrading**; breaking changes are listed per language
- [Getting started](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/getting-started.md) — install and quickstart for this language
- [Compatibility](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/reference/compatibility.md) — which Keycloak server range and base libraries each published version shipped against
- [Full Kotlin example](https://github.com/xzawed/KeyCloakSDK/blob/main/kotlin/examples/quickstart.kt)
- [Deploying a Keycloak server](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/deploying-keycloak-server.md)
- [Security policy](https://github.com/xzawed/KeyCloakSDK/blob/main/SECURITY.md)

## License

Apache-2.0 — see [LICENSE](https://github.com/xzawed/KeyCloakSDK/blob/main/kotlin/LICENSE).
