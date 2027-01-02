# Keycloak SDK for .NET

An async-first Keycloak client library for .NET that covers both **Authentication (OIDC / OAuth2)** and the **Admin REST API** behind one consistent facade.

Part of a **nine-language polyglot SDK** (Java · Python · Node · Go · C# · PHP · Rust · Ruby · Kotlin) whose concepts, layers, and flows have the same shape in every language — [github.com/xzawed/KeyCloakSDK](https://github.com/xzawed/KeyCloakSDK).

> **`1.3.0` is on NuGet** — a minor release on top of `1.2.0`; `1.0.0` was the first release carrying the stability guarantee set out under *Versioning and support* below. A bare `dotnet add package Xzawed.Keycloak.Sdk` resolves it. **Added**: 22 admin methods for a user's realm and client role mappings, groups, password, credentials and sessions, for client roles and client secrets, and for a group's members; `ForRealm(name)`, which gives the same `Users`, `Clients`, `Roles` and `Groups` for another realm with the token of the configured one (⚠️ pass only realm names your application chose: a service account of `master` can reach every realm); a second argument of `CreateAuthorizationRequest`, for `login_hint`, `prompt`, `kc_idp_hint` and other parameters of the login URL; `AddKeycloak(sp => …)`, which builds the config from the container; and `AuthClient` and `JwtValidator` constructors that take an `HttpMessageHandler` and turn its redirects off. **Deprecated**: the two constructors that take a finished `HttpClient` — the SDK cannot see its redirect setting, and the .NET default re-sends the form body (the authorization code, the refresh token and, on logout, the client secret) to another origin on a 307 or 308. `KeycloakClient.Create` never followed redirects. ⚠️ A build that treats warnings as errors stops at `CS0618`, and an untyped `new()`, `null` or `default` in that argument no longer compiles (`CS0121`). **Security**: a token whose header has `crit` is refused (RFC 7515 §4.1.11 — the SDK processes no extension), and so is one whose `exp` is a string; both had passed when the realm's key signed them. ⚠️ Behaviour that changed: every request now carries the `User-Agent` `keycloak-sdk-dotnet/1.3.0`, except through an `HttpClient` you pass to a deprecated constructor — change a proxy, WAF or log rule that matched requests without one; the `Microsoft.IdentityModel` packages are required at 8.26.0 or later (a project that pins 8.25.0 fails to restore with `NU1605`); `ClientCredentialsTokenProvider` waits at most 60 seconds for a token, also when `ReadTimeoutMs` is longer; and a realm name that cannot be written as UTF-8 is refused as a configuration error (it was sent as another name). Read the [CHANGELOG](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) before upgrading.
>
> `1.2.0` was a minor release on top of `1.1.0`. **Added**: `FrontendUrl`, a public URL for deployments where the app reaches Keycloak at an internal address while browsers and the token's `iss` use a public one — the expected issuer and the authorization URL use it, every request the SDK sends still goes to `ServerUrl`; `TrustedRootCertificates` · `ClientCertificates`, a private CA and a client certificate (mTLS) for every request the SDK sends — a CA you give replaces the default trust list, and certificate verification stays on; two ways for a confidential client to authenticate without a secret, `ClientAuthentication.TlsClientAuth` (RFC 8705) and `ClientAuthentication.PrivateKeyJwt(pem, …)` (RFC 7523); `Users.FindByUsernameAsync(username)`, which returns the one user whose username matches exactly, `null` when there is none, and throws `KeycloakConflictException` (409) instead of picking when two come back (`SearchAsync` matches substrings); `ITokenInvalidator` — when an admin facade request gets HTTP 401, the bearer it sent is passed to the provider's `Invalidate`, and the SDK's `ClientCredentialsTokenProvider` drops that token if it is still the cached one, so the next call grants a new one (the 401 call itself still fails, and is not retried); and `KeycloakConfig.JwksMinRefetchSeconds` (default 30), the JWKS minimum refetch interval through the facade. **Security**: token validation accepts a signature only from the key the header's `kid` names — a `kid` missing from the key set (or differing only in case), or no `kid` at all, is refused with `IDX10503: unknown kid` even when another key in the set verifies the signature; Microsoft.IdentityModel's default had tried every key. It also carries 9 more security fixes and 13 fixes. ⚠️ Behaviour that changed: `AdminAsync` after `Dispose`/`DisposeAsync` always throws `ObjectDisposedException`; `JwtValidator` no longer reads the OIDC discovery document and fetches only the JWKS built from the issuer; `CreateAuthorizationRequest()` always puts `openid` first in `scope`; and a realm name you set already percent-encoded (`my%20realm`) is now encoded again — set the realm name as is. Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.1.0` was a minor release on top of `1.0.7`. **Added**: `AuthClient.ValidateIdTokenAsync`, which validates an id_token by the rules the code exchange applies; `KeycloakAuthException.StatusCode`, the HTTP status of the response that failed (⚠️ the reason-phrase fallback of `OAuthError` is Deprecated and goes in the next major); and a `net10.0` build next to `net8.0`. **Security**: the admin facade put a caller's id or name into the request path as is, and the HTTP client folded a `..` segment — `Users.DeleteAsync("..")` sent `DELETE /admin/realms/<realm>/`, and Keycloak 26.6 answers that request by **deleting the realm**. The facade's get · update · delete methods now refuse `.` and `..` before any request (a transport error, `admin request failed: a path segment cannot be "." or ".."`) and send every other value as one path segment, each byte outside RFC 3986 unreserved written as `%XX`. **If your app passes user input as an id or name, upgrade.** It also carries 8 more security fixes, and 13 of its entries open with ⚠️ — behaviour that changed (refused redirect URIs, token and introspection responses accepted on HTTP 200 only, `logout` successful on 204 only, among others). Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.0.7` was a patch release on top of `1.0.6`. **Security**: the admin client now checks the access token it sends as a Bearer against one rule shared by all nine SDKs: leading and trailing SP, HTAB, CR and LF are stripped, and unless what remains is a non-empty RFC 6750 `b64token` (ASCII letters and digits and `-._~+/`, with `=` only at the end) the request is not sent, and the error does not quote the token. `BearerHandler` (typed, raw REST and `Raw`) and the SDK's token provider both apply the rule — a token that breaks it fails with `KeycloakTransportException` when sending and with `KeycloakAuthException` from the SDK's grant — and the provider does not cache such a token. Inner HTAB and SP used to be sent as is (Keycloak 26.6 answers 401), a null or empty token went out as a bare `Bearer`, and a non-ASCII character escaped through `Raw` as an `HttpRequestException` from outside the SDK. ⚠️ A token that ends in a newline used to be rejected and is now stripped and sent. The responses the SDK reads itself (token, introspection, discovery, JWKS and admin) are now read in full within the configured timeout, counted from when the request is sent. The timeout used to apply to each read only, and the discovery and JWKS bodies had not even that, so a server that trickled bytes, each just inside the read timeout, held one call for about the size cap times the read timeout (7 seconds with a 1-second setting); such a call now ends with the existing timeout error, within the deadline plus one read (exactly at the deadline for the JWKS). A JWKS key set now expires 300 seconds after the load that fetched it finished (it was 12 hours), and an expired set is treated as a cold cache: the next validation fetches it again through the cold-load path (the same single flight and the same failure backoff) and rejects the token if that fetch fails, instead of validating with the stale keys — the .NET SDK used to keep accepting them even during an outage. Two paths that accepted tokens on a stale configuration are closed: `ConfigurationManager` handed out the configuration it held even past its refresh interval while it fetched a new one in the background, and only logged a failure; and the handler validated again after a load failure (IDX10500) against the last-known-good configuration, which lived for 1 hour after the last acceptance. When the SDK refetches it now builds a new manager and loads cold, and last-known-good is off, so a token signed with a key the IdP removed in a rotation is no longer accepted. ⚠️ If the JWKS cannot be reached for more than 300 seconds, validation fails — by design, because the SDK cannot tell an unreachable JWKS from a key the IdP has removed. The failure backoff's jitter (×[0.5, 1.0)) was drawn again at every check, so the same failure could refuse a validation at 190 ms and send the next one to the IdP at 191 ms; it is now drawn once, when the failure happens. **Fixed**: when the IdP rotated its signing key, the first token with the new `kid` was rejected with IDX10503 and only the next one was accepted (measured) — the Microsoft.IdentityModel handler that could not find the key called `RequestRefresh()`, the manager started the refetch in the background (`Task.Run`) and returned at once, and the handler, handed the same configuration again, did not retry. The SDK now runs that refetch itself, and the validation that needed it waits for it within the same call and validates again with the new key (one refetch). The 30-second window (stamped when the refetch is decided; a failure uses the window too), the single flight, a refetch that runs to completion even when its caller cancels, and the failure backoff are unchanged; a token whose key resolves does not wait; and no process-wide AppContext switch is touched. When your `ITokenProvider` threw a `JsonException` inside an admin call, the nine typed read and write calls (even a `DeleteAsync` with no body) turned it into a `KeycloakTransportException` saying the request body could not be encoded as JSON (measured). The token provider runs before the request body is written, but every `JsonException` thrown before a response arrived was treated as a request-body failure. The provider's exception now propagates as is, as it already did from the warm-up in `AdminClient.CreateAsync`, typed creation and raw calls; a request body that cannot be written keeps that message. The package now depends on `Microsoft.Extensions.DependencyInjection.Abstractions` 9.0.22 or later (it was 9.0.21). No public API changed.
>
> `1.0.6` was a patch release on top of `1.0.5`. **Security**: the admin client read a response body to its end even after it had the result. The typed client (Keycloak.AuthServices) and the raw path both sent with `ResponseContentRead`, so `HttpClient` buffered the whole body before the result was looked at: a server wrote all of the 64 MiB it attached to the 201 body of a `CreateAsync` or the 2xx body of an `UpdateAsync` or `DeleteAsync` (38–183 ms), and a server that stalled after a 2xx head turned a write call — even a `CreateAsync` that already had its `Location` — into a `KeycloakTransportException` (`admin request timed out`) at the end of the read timeout (4,003–4,020 ms across the fifteen write calls with a 4-second timeout). Error bodies were read to their end too: a 404 or 300 with 64 MiB put 67,108,864 characters in the exception message (one call allocated 201–337 MB), and the `Raw` client handed over those 67,108,864 bytes as well. The facade's fifteen write calls (`CreateAsync`, `UpdateAsync` and `DeleteAsync` on the five resources) now leave a 2xx body unread (the server wrote at most 196,610 bytes; 1–24 ms in front of a stalled server), and an error body (3xx and above) is held only up to 1,048,576 bytes, the token-response cap — one byte more is read to see whether it goes over, and the rest is not read (4.3–7.4 MB for one call with a 64 MiB error body). The exception class (`KeycloakNotFoundException` and the like) is unchanged and the message is cut at that length; where the cut splits the JSON, a call whose error body the typed client parses itself (`GetAsync`, `SearchAsync`, `UpdateAsync` and `DeleteAsync` on `Users`; `GetAsync`, `ListAsync`, `UpdateAsync` and `DeleteAsync` on `Groups`; `Realms.GetAsync`) has the message `admin error response body could not be decoded`. An error body that stalls after passing the cap ends with its status without waiting out the read timeout (it used to end in `admin request timed out` after 4,001–4,014 ms). The `Raw` client still receives a 2xx body (its error body has the same cap, and that response's `Content-Length` is the length kept), success bodies (`GetAsync`, `SearchAsync`, lists) are not capped, the connection of a response not read to its end is discarded, and the connection of a 2xx with no body (an empty 201, a 204) is reused as before. Admin responses are not decompressed, so the cap counts the bytes received. The 256,000-byte cap on a token to validate is now the SDK's own: it used to rely on Microsoft.IdentityModel's default (`DefaultMaximumTokenSizeInBytes` — a token over it was refused as IDX10209 without a discovery or JWKS request, measured); the handler now sets that value explicitly (`MaximumTokenSizeInBytes`) and the SDK checks first. The only change is the message for a token over the cap: `KeycloakTokenValidationException` says `token exceeds 256000 bytes` instead of IDX10209. No public API changed.
>
> `1.0.5` was a patch release on top of `1.0.4`. **Security**: an admin response whose `Content-Type` names a charset .NET does not decode — an unknown name (`charset=bogus-cs`, a quoted name, an empty `charset=""`) or the disabled UTF-7 — no longer escapes an admin call that reads its body as a raw `InvalidOperationException` (whose `ToString()` quoted the charset name) or `NotSupportedException`. It now raises the same SDK exception that the call raises for any body it cannot decode: `KeycloakAdminException` (500, `admin response body could not be decoded`) for a 2xx body, and for an error body an exception that keeps the HTTP status (`KeycloakNotFoundException` for a 404, `admin error response body could not be decoded`); the cause chain keeps only the original exception's type. A response refused for its size by the clients `KeycloakClient.Create` builds is no longer read after the refusal — `SocketsHttpHandler` used to drain the rest (up to `MaxResponseDrainSize`, 1 MiB by default, for up to 2 seconds) to reuse the connection, and the handler the SDK builds (one shared by auth, JWKS and admin) now closes it instead. Responses read to the end are reused as before, and an `HttpClient` passed to the `AuthClient` or `JwtValidator` public constructor keeps its own handler's drain. An admin bearer holding NUL, DEL or another C0 control character other than HTAB — from your `ITokenProvider` or from the token endpoint — now fails before it is sent, as CR and LF already did, with `KeycloakTransportException` (`admin request failed: the access token holds a NUL, DEL or other control character, which an HTTP header cannot carry`); .NET used to send it. **Fixed**: once the cached OIDC configuration (JWKS) was past its 12-hour automatic refresh, a failing IdP (discovery or JWKS `503`, or `200` with `{"keys":[]}`) got a refetch on every validation, because `Microsoft.IdentityModel` moves the next refresh time only on success; and concurrent validations on a cold cache each refetched when the first load failed. Every discovery and JWKS fetch now goes through the cold cache's failure backoff (0.2 seconds, doubling to at most 5, reset by a success), so the IdP gets one request per window; meanwhile tokens that validate against the stale configuration are still accepted, and a successful refresh after the window brings in rotated keys. The 12-hour refresh and the 30-second forced-refetch interval are unchanged, and so is the request count against a healthy IdP. The package now depends on `Microsoft.Extensions.DependencyInjection.Abstractions` 9.0.21 or later (it was 9.0.20). No public API changed.

## Requirements

- **.NET 8+** — the package targets `net8.0` and, from `1.1.0`, also carries a `net10.0` build, which .NET 10+ apps pick up on their own.
- A Keycloak server to connect to (integration-tested against Keycloak 26.6).

Every network method returns `Task` or `Task<T>` and takes a trailing `CancellationToken ct = default`; only `CreateAuthorizationRequest` is synchronous, because it needs no network.

## Install

```bash
dotnet add package Xzawed.Keycloak.Sdk
```

The root namespace is `Xzawed.Keycloak` (Admin resources live in `Xzawed.Keycloak.Admin`).

## Quickstart

```csharp
using Keycloak.AuthServices.Sdk.Admin.Models;
using Xzawed.Keycloak;

var config = new KeycloakConfig
{
    ServerUrl = "https://kc.example.com",
    Realm = "myrealm",
    ClientId = "admin-cli",
    ClientSecret = "changeme", // load from an env var / secret manager
};

// await using: DisposeAsync() releases the auth resources and, if used, the admin client.
await using var kc = KeycloakClient.Create(config);

// 1. Get a token (client-credentials grant). TokenSet.ToString() masks the tokens as "***".
var tokens = await kc.Auth.ClientCredentialsTokenAsync();
Console.WriteLine(tokens);

// 2. Validate it (hardened, see below).
var vt = await kc.Auth.ValidateAsync(tokens.AccessToken);
Console.WriteLine($"subject={vt.Subject} aud=[{string.Join(",", vt.Audience)}]");

// 3. Call the Admin API. The admin facade is built lazily on first AdminAsync().
var admin = await kc.AdminAsync();
var userId = await admin.Users.CreateAsync(new UserRepresentation { Username = "alice", Enabled = true });
Console.WriteLine($"created userId={userId}");
```

> **Audience** — validation requires the token's `aud` to contain `ClientId`. A stock realm does *not* put the client id in a client-credentials token's `aud`, so on a default realm either set `ExpectedAudience = "my-api"` to the audience your realm issues, or add an *Audience* protocol mapper to the client in Keycloak.

> **Client authentication** — with `ClientSecret` set, the grants and introspection send it as HTTP Basic and logout sends it in the form. With no secret (a public client), every request that names the client sends `client_id` in the form and neither an `Authorization` header nor a `client_secret` field. A confidential client that proves itself with its TLS client certificate (RFC 8705 `tls_client_auth`, Keycloak's *X509 Certificate* client authenticator) sets `ClientAuthentication = ClientAuthentication.TlsClientAuth` and leaves `ClientSecret` unset: requests take that same secretless shape, and `AdminAsync` builds without a secret. Setting both is a `KeycloakConfigException` (`ClientSecret must not be set when client authentication is tls_client_auth`). The certificate comes from `ClientCertificates`, or from a mesh or proxy in front of the SDK — the SDK does not require one.

> **Signed JWT (`private_key_jwt`)** — a confidential client that proves itself with a key pair (RFC 7523, Keycloak's *Signed JWT* client authenticator, with the client's certificate or JWKS uploaded in Keycloak) sets `ClientAuthentication = ClientAuthentication.PrivateKeyJwt(pem, algorithm, keyId)` and leaves `ClientSecret` unset. `pem` is exactly one unencrypted PKCS#8 private-key block (`-----BEGIN PRIVATE KEY-----` … `-----END PRIVATE KEY-----`, surrounding whitespace allowed, no other text or blocks; convert a PKCS#1 or SEC1 key with `openssl pkcs8 -topk8 -nocrypt`). `algorithm` defaults to `RS256` and may be `RS256/384/512`, `PS256/384/512` (RSA, at least 2048 bits) or `ES256`/`ES384` (P-256/P-384; ES512 is not offered); match it to the client's *Signature algorithm* in Keycloak if one is set. `keyId` (optional) is sent as the header `kid` and must then match the key Keycloak holds. The key is parsed once, in `PrivateKeyJwt`, which throws `KeycloakConfigException` for an algorithm outside that list, a key that is not unencrypted PKCS#8, a key type or curve that does not match the algorithm, a short RSA key or an empty `keyId`; the message never quotes the key. Every request that names the client — the three grants, introspection, logout, `ClientCredentialsTokenProvider` and the admin facade's own grant — then carries a freshly signed `client_assertion` (iss = sub = `ClientId`, aud = the realm issuer the SDK validates tokens against — the `FrontendUrl` one when set — a random `jti`, `exp` = `iat` + 60 s) with `client_id` in the form, and no `Authorization` header or `client_secret`. `AdminAsync` builds without a secret; setting `ClientSecret` too is a `KeycloakConfigException` (`ClientSecret must not be set when client authentication is private_key_jwt`). `ToString()` and JSON show only `private_key_jwt`. The parsed key lives as long as the `ClientAuthentication` value.

To send a user to the login page, build the authorization URL. An overload of `CreateAuthorizationRequest` adds query parameters to it, such as `login_hint` (pre-fills the username) and `prompt`:

```csharp
var request = kc.Auth.CreateAuthorizationRequest("https://app.example.com/callback", new Dictionary<string, string>
{
    ["login_hint"] = "alice@example.com",
    ["prompt"] = "login",
});
// Keep request.State, request.Nonce and request.CodeVerifier for the callback, then redirect the browser to request.Url.
```

A parameter the SDK sets itself (`client_id`, `redirect_uri`, `scope`, `state`, …) or that must not be on this URL (`request`, `response_mode`, `client_secret`, …), a name with a character outside `A-Z a-z 0-9 . _ ~ -`, a name given twice (names are compared ignoring case) and a value that is null or holds an unpaired surrogate are refused with `KeycloakConfigException`, which never quotes the value.

Dependency injection is **optional** — `KeycloakClient.Create(config)` works standalone. If you do use a container, register the client as a singleton:

```csharp
builder.Services.AddKeycloak(config); // registers KeycloakConfig + KeycloakClient as singletons
```

To take the config from the container instead, for example from `appsettings.json` through `IOptions<KeycloakConfig>`, pass a factory. It runs when `KeycloakConfig` or `KeycloakClient` is first resolved (and again on a later resolution if it threw), so a missing or invalid setting throws `KeycloakConfigException` there rather than at startup:

```csharp
builder.Services.Configure<KeycloakConfig>(builder.Configuration.GetSection("Keycloak"));
builder.Services.AddKeycloak(sp => sp.GetRequiredService<IOptions<KeycloakConfig>>().Value);
```

> **Binding adds to list defaults** — configuration binding appends to a list property's default instead of replacing it: `"SignatureAlgorithms": ["ES256"]` binds as `["RS256", "ES256"]`, so RS256 stays accepted. To pin the algorithms, set them in the factory: `sp => sp.GetRequiredService<IOptions<KeycloakConfig>>().Value with { SignatureAlgorithms = new[] { "ES256" } }`.

Admin failures surface as `KeycloakNotFoundException` / `KeycloakConflictException` / `KeycloakForbiddenException` (all carrying `KeycloakAdminException.StatusCode`), or `KeycloakTransportException` on a network failure.

`Users.SearchAsync(username)` is Keycloak's substring match (`"al"` also finds `sally`). For the one user with exactly that username use `Users.FindByUsernameAsync(username)`: `null` when there is none, and `KeycloakConflictException` if the server ever returns two.

Role mappings and group membership go through the facade too. Pass the role as `Roles.GetAsync` returns it (the SDK does not resolve names); `RealmRolesAsync` lists the user's direct realm role mappings only, not roles reached through a composite or a group. `GroupsAsync` and `Groups.MembersAsync` default to `first = 0`, `max = 100`:

```csharp
var realmRole = await admin.Roles.GetAsync("editor");
await admin.Users.AddRealmRolesAsync(userId, new[] { realmRole }); // RemoveRealmRolesAsync takes the same array
var mapped = await admin.Users.RealmRolesAsync(userId);
await admin.Users.JoinGroupAsync(userId, groupId);                 // LeaveGroupAsync(userId, groupId) undoes it
var groups = await admin.Users.GroupsAsync(userId);
var members = await admin.Groups.MembersAsync(groupId);
```

Client roles, the client secret, and a user's password, credentials and sessions are on the same facade (`clientUuid` is the client's internal id, not its `clientId`):

```csharp
await admin.Clients.CreateRoleAsync(clientUuid, new RoleRepresentation { Name = "reader" });
// Map the representation a lookup returned: Keycloak needs both its Id and its Name.
var role = await admin.Clients.GetRoleAsync(clientUuid, "reader");
await admin.Users.AddClientRolesAsync(userId, clientUuid, new[] { role }); // RemoveClientRolesAsync takes the same array
var direct = await admin.Users.ClientRolesAsync(userId, clientUuid);       // direct mappings only
var listed = await admin.Clients.RolesAsync(clientUuid);                   // also UpdateRoleAsync, DeleteRoleAsync

await admin.Users.ResetPasswordAsync(userId, newPassword, temporary: true); // must be changed at the next login
await admin.Users.LogoutAsync(userId);                                      // ends all of the user's sessions

var current = (await admin.Clients.GetSecretAsync(clientUuid)).Value;       // null for a public client
var secret = (await admin.Clients.RegenerateSecretAsync(clientUuid)).Value; // the old secret stops working at once
var stored = await admin.Users.CredentialsAsync(userId);                    // DeleteCredentialAsync(userId, credentialId)
var online = await admin.Users.SessionsAsync(userId);                       // online sessions only
```

An empty role list changes nothing; the four mapping writes refuse `null` with `ArgumentNullException` before sending anything, because Keycloak answers a removal without a list by removing every mapping of that kind (realm, or that client).

`ForRealm` gives the same `Users`, `Clients`, `Roles` and `Groups` for another realm:

```csharp
var user = await admin.ForRealm("customers").Users.GetAsync(userId);
```

The access token still comes from the configured realm, so the service account needs rights in the other realm (for example an account in `master`). ⚠️ Pass a realm name your application chose, never one taken from a request: the account's rights decide what the server allows, and with a `master` account that can be every realm.

When a facade call (not `Raw`) is answered HTTP 401, the token provider's optional `ITokenInvalidator.Invalidate(token)` hears the bearer that call sent; the built-in provider then drops that token if it is still the cached one, so the next call fetches a new one. The 401 call itself still fails and is not retried.

## Security defaults

- **Algorithm pinning** — the accepted signature algorithms are fixed by config (`RS256` by default); `alg: none` and unsigned tokens are rejected. `Microsoft.IdentityModel` leaves `ValidAlgorithms` unset, which accepts every algorithm it supports, so the SDK pins it explicitly.
- **Strict claim checks** — exact `iss` match, `aud` containment check, mandatory `exp`, a bounded clock skew (30s by default, down from the library's 5 minutes), and `ValidateAsync` refuses a token whose payload `typ` is not `Bearer` or `DPoP` (compared case-insensitively, as Keycloak does), such as an id, refresh, offline or logout token.
- **id_token** — `Auth.ValidateIdTokenAsync(idToken)` checks an id_token you already hold. When `ExchangeCodeAsync` is given a nonce, it runs this same check before it compares `nonce`. The check uses `ValidateAsync`'s JWKS cache, and its rules include: `aud` must contain `ClientId` (not `ExpectedAudience`), payload `typ` must be exactly `ID`, and `azp` must be the client id when present and is required when `aud` has several values. `ValidateIdTokenAsync` itself does not compare `nonce`. It fails with `KeycloakTokenValidationException`.
- **Bounded token input** — a token longer than 256,000 bytes is rejected with `KeycloakTokenValidationException` (the inner exception of the `KeycloakAuthException` that `ExchangeCodeAsync` throws for its id_token) before it is decoded and before any JWKS request.
- **No discovery document** — the keys come only from the JWKS endpoint assembled from the configured issuer (`{issuer}/protocol/openid-connect/certs`), as every other endpoint is. `.well-known/openid-configuration` is never fetched, so a discovery document naming other endpoints changes nothing and a discovery outage fails no validation.
- **Rate-limited JWKS refetch** — key sets are cached for 300 seconds. The first validation after that fetches the key set again within the same call, and if that fetch fails, the validation fails (`KeycloakTokenValidationException`). Keys older than 300 seconds are never used, even during an IdP outage; that is why `Microsoft.IdentityModel`'s last-known-good fallback is turned off. Within those 300 seconds refetches are throttled to a minimum interval (`KeycloakConfig.JwksMinRefetchSeconds`, passed to `JwtValidatorOptions.RefreshIntervalSeconds`; 30s by default — the same value as the other eight SDKs — and at least 1, the shortest interval `Microsoft.IdentityModel` takes). Note one difference: unlike the other SDKs in this project, this one **cannot** promise that a bad signature never causes a refetch. `Microsoft.IdentityModel` treats signature-validation failure as a possible key rotation and refreshes through its `ConfigurationManager`, and that behaviour cannot be disabled without giving up the manager entirely. The refresh interval is what limits this amplification (measured: 6 forged tokens produce 1 extra fetch, not 6). A *failed* fetch is bounded separately: consecutive failures back off exponentially (0.2s, doubling, capped at 5s, with jitter), and inside that window the SDK **fails fast without contacting the IdP**. So a cold cache during an IdP outage no longer turns every validation into a request (measured: 20 concurrent attempts → 1 request; before the backoff, 20 attempts cost 40). ⚠️ The SDK never sleeps: it returns the error immediately, so you decide how to pace retries.
- **Secret handling** — `KeycloakConfig`, `TokenSet` and `AuthorizationRequest` mask secrets, tokens and the PKCE `CodeVerifier` as `***` in `ToString()` and JSON serialization, and TLS verification is on by default.
- **No redirects** — the HTTP client that `KeycloakClient.Create` builds does not follow redirects (`AllowAutoRedirect = false`), and the `AuthClient` and `JwtValidator` constructors that take an `HttpMessageHandler` turn them off on the `SocketsHttpHandler` or `HttpClientHandler` you pass, also behind your own `DelegatingHandler`s — give the SDK a handler of its own. The constructors that take a finished `HttpClient` cannot, and are obsolete: the .NET default follows up to 50, a 307 or 308 to another origin re-sends the form body (the authorization code and PKCE verifier, a refresh token, an introspected token, the logout's `client_secret`), and a redirected JWKS fetch makes validation trust the keys served there. If you still pass an `HttpClient`, build its handler with `AllowAutoRedirect = false`.

Masking covers `ToString()` and the types' JSON converters. It does **not** cover Serilog-style destructuring — `{@Config}` reads the properties directly and will print the raw secret, so log these three types with `{Config}`, not `{@Config}`.

## Versioning and support

This SDK is **`1.0`** and follows SemVer: a breaking change to the public API requires a **major** bump. That promise is enforced by CI: every build compares this SDK's public API with the **previously published artifact** (the .NET SDK’s **Package Validation**, run during `dotnet pack`), and a removal or an incompatible change fails the build. ⚠️ **The check compares the API _surface_.** It does not catch a change that keeps the surface identical but alters behaviour, so read the release notes before upgrading.

Only the newest released version of each language SDK receives security fixes; there are no long-term-support lines, and fixes are not backported to older releases.

**Each of the nine language SDKs is versioned independently.** All nine reached `1.0.0` in the same release wave because they earned the same guarantee at the same time — they do **not** move in lockstep afterwards.

## Documentation

- [Project overview](https://github.com/xzawed/KeyCloakSDK) — all nine languages, what is identical and what is not
- [Changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) — **read this before upgrading**; breaking changes are listed per language
- [Getting started](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/getting-started.md#c--net) — install and quickstart for this language
- [Compatibility](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/reference/compatibility.md) — which Keycloak server range and base libraries each published version shipped against
- [Deploying a Keycloak server](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/deploying-keycloak-server.md)
- [Security policy](https://github.com/xzawed/KeyCloakSDK/blob/main/SECURITY.md)

## License

Apache-2.0 — see [LICENSE](https://github.com/xzawed/KeyCloakSDK/blob/main/dotnet/LICENSE).
