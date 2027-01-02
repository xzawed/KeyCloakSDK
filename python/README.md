# Keycloak SDK for Python

Authentication (OIDC / OAuth2) and the Admin REST API for [Keycloak](https://www.keycloak.org/) behind one consistent facade, with hardened JWT validation and a full async mirror.

Part of a **nine-language polyglot SDK** (Java · Python · Node · Go · C# · PHP · Rust · Ruby · Kotlin) — the same API shape in every language: [github.com/xzawed/KeyCloakSDK](https://github.com/xzawed/KeyCloakSDK).

> **`1.3.0` is on PyPI** — a bare `pip install keycloak-sdk` resolves it. A minor release on top of `1.2.0`. **Added** (sync and `aio`): 22 admin methods for a user's realm and client role mappings, groups, password, credentials and sessions, for client roles and client secrets, and for a group's members; `admin.for_realm(name)`, which gives the same `users`, `clients`, `roles` and `groups` for another realm with the token of the configured one (⚠️ pass only realm names your application chose: a service account of `master` can reach every realm); and `extra_params` on `authorization_url`, for `login_hint`, `prompt`, `kc_idp_hint` and other parameters of the login URL. **Security**: a token whose header has `crit` is refused (RFC 7515 §4.1.11 — the SDK processes no extension); one that named `b64` or a registered header had passed when the realm's key signed it. A token whose payload is not a JSON object is refused with `TokenValidationError`; with joserfc older than 1.8 it had raised a raw `TypeError` or `ValueError`, and a list of name–value pairs had been read as claims. **Fixed**: `PrivateKeyJwt` reads an RSA PEM that has RFC 1421 header lines (most of them raised `IndexError`). ⚠️ Behaviour that changed: both refusals under Security are `TokenValidationError` itself, not its subclass `TokenSignatureError`, which some of them had been; every request the SDK sends now carries the `User-Agent` `keycloak-sdk-python/1.3.0` — change a proxy, WAF or log rule that matched the old value (`python-requests/…` and the like). Read the [CHANGELOG](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) before upgrading.
>
> `1.2.0` was a minor release on top of `1.1.0`. **Added** (sync and `aio`): `frontend_url`, a public URL for deployments where the app reaches Keycloak at an internal address while browsers and the token's `iss` use a public one — the expected issuer and the authorization URL use it, every request the SDK sends still goes to `server_url`; `tls_ca_file` · `tls_client_cert` · `tls_client_key`, a private CA and a client certificate (mTLS) for every request the SDK sends — a CA you give replaces the default trust list, and certificate verification stays on; two ways for a confidential client to authenticate without a secret, `TlsClientAuth()` (RFC 8705) and `PrivateKeyJwt(pem)` (RFC 7523); and `admin.users.find_by_username(username)`, which returns the one user whose username matches exactly, `None` when there is none, and raises `KeycloakConflictError` instead of picking when two come back (`users.search` matches substrings). **Security**: admin requests no longer ask for compression (`Accept-Encoding: identity`) and no longer decompress a 2xx body — a 65 KB gzip response inflated to 64 MiB and one call allocated up to about 148 MB. It also carries 7 more security fixes and 15 fixes. ⚠️ Behaviour that changed: `KeycloakClient.admin` after `close()` (and `AsyncKeycloakClient.admin` after `aclose()`) raises `KeycloakSdkError("KeycloakClient is closed")` instead of building a new admin client; a connection failure's message names its kind (`Can't connect to server: timed out`, and so on) and no longer quotes the host, port or URL; and a realm name you set already percent-encoded (`my%20realm`) is now encoded again — set the realm name as is. Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.1.0` was a minor release on top of `1.0.7`: **Added** `AuthClient.validate_id_token()` (and `aio`'s), which validates an id_token by the rules the code exchange applies (signature, `iss`, `aud` containing the client id, `exp`, `typ` `"ID"`, `azp`). **Security**: the admin facade put a caller's id or name into the request path as is, and the HTTP client folded a `..` segment — `users.delete("..")` sent `DELETE /admin/realms/<realm>/`, and Keycloak 26.6 answers that request by **deleting the realm**. The facade's get · update · delete methods now refuse `.` and `..` before any request (a transport error, `admin request failed: a path segment cannot be "." or ".."`) and send every other value as one path segment, each byte outside RFC 3986 unreserved written as `%XX`. **If your app passes user input as an id or name, upgrade.** It also carries 12 more security fixes, and 16 of its entries open with ⚠️ — behaviour that changed (refused redirect URIs, token and introspection responses accepted on HTTP 200 only, `logout` successful on 204 only, among others). Its notes are in the [December 2026 changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/changelog/2026-12.md).
>
> `1.0.7` was a patch release on top of `1.0.6`; no public API changed. **Security**: the admin client now checks the access token it sends as a Bearer against one rule shared by all nine SDKs: leading and trailing SP, HTAB, CR and LF are stripped, and unless what remains is a non-empty RFC 6750 `b64token` (ASCII letters and digits and `-._~+/`, with `=` only at the end) the request is not sent and the call fails with `KeycloakAuthError`, which does not quote the token. The SDK's token providers do not cache such a token. Sync and `aio` now apply the rule the same way. Before, sync sent a leading tab, an inner space, Latin-1, C1 or NBSP as is, `aio` sent an inner space, and both rejected a trailing newline instead of stripping it. ⚠️ A token that ends in a newline used to be rejected and is now stripped and sent. The responses the SDK reads itself (token, introspection, JWKS and admin) are now read in full within the configured timeout, counted from when the request is sent. The timeout used to apply to each read only, so a server that trickled bytes, each just inside the read timeout, held one call for about the size cap times the read timeout (7 seconds with a 1-second setting). Such a call now ends with the existing timeout error, within the deadline plus one read (exactly at the deadline on `aio`). The sync client also checks that deadline on every raw read from the socket — the status line, headers, chunk-size lines, trailers and TLS records included — because with the body deadline alone, a server that trickled those held one http.client call for 7 seconds (1-second setting). That call now ends at about 1.0 second with the same `KeycloakTransportError`. This release did not cover an HTTPS proxy (TLS inside TLS); `1.1.0` does. A JWKS key set now expires 300 seconds after the load that fetched it finished, and an expired set is treated as a cold cache: the next validation fetches it again through the cold-load path (the same single flight and the same failure backoff) and rejects the token if that fetch fails, instead of validating with the stale keys. Previously, the Python SDK gave a key set no lifetime, so it kept accepting a key the IdP had removed until a token with a new `kid` arrived. ⚠️ If the JWKS cannot be reached for more than 300 seconds, validation fails — by design, because the SDK cannot tell an unreachable JWKS from a key the IdP has removed. The failure backoff's jitter (×[0.5, 1.0)) was drawn again at every check, so the same failure could refuse a validation at 190 ms and send the next one to the IdP at 191 ms; it is now drawn once, when the failure happens. The backoff's exponent had no cap, so after about 1,025 consecutive failures an `OverflowError` kept the JWKS from ever being fetched again, even once the IdP was back (reproduced at 1,100); the exponent is now capped at 16. **Fixed**: this README said `keycloak_sdk.aio` does not block the event loop — every request is awaited, but `AsyncKeycloakClient.create(config)` and the first `kc.admin` access build the HTTP client and read the TLS trust store on the calling thread, which can take close to 1 second on Windows. The README now says so: create the client once when the application starts and reuse it. The behaviour is unchanged. **Changed**: ⚠️ a sync response now fails with `KeycloakTransportError` when it exceeds its byte budget, the body cap plus 65,536 bytes — 1,114,112 for token, introspection, logout and admin error responses, 116,736 for the JWKS, and none for an admin success body. Sync used to receive 16 MiB of trailers (on CPython versions that do not bound the number of trailers) and the tail after a gzip token body, and an admin error response with large framing was reported as `KeycloakNotFoundError` and the like. A JWKS error message may now carry `HTTP response exceeds 116736 bytes on the wire`. ⚠️ An admin response — lists and `raw` success bodies included — must now arrive in full within the configured timeout (the response deadline above). A large list over a slow link used to be received to its end; it is now a timeout error, so raise the timeout if you fetch large lists over a slow link. The Go, Rust, Node, PHP and .NET admin clients already behaved this way. ⚠️ The four `KeycloakConfigError` messages that were in Korean are now in English — `admin API access requires client_secret (client-credentials grant)` and `admin access requires config (use KeycloakClient.create(config))`, in the same form on `aio`. The exception types and cause chains are unchanged; only code that compares message strings is affected. The docstrings that `help()` and IDEs show for the public API (everything reachable from `__all__` of `keycloak_sdk` and `keycloak_sdk.aio`), and the comments in the two examples this README links to, are now in English; the code is unchanged. `1.0.0` was the first release carrying the stability guarantee: a breaking change to the public API requires a **major** bump.
>
> `1.0.6` was a patch release on top of `1.0.5`; no public API changed. **Security**: the admin client read a response body to its end even after it had the result. python-keycloak sends its requests without `stream`, so requests (sync) and httpx (`aio`) read the whole body before the result is looked at: a server wrote all of the 64 MiB it attached to the 201 body of a `create` or the 2xx body of an `update` or `delete`, and a server that stalled after a 201's head turned a `create` that already had its `Location` into a `KeycloakTransportError` at the end of the read timeout (4,008–4,019 ms with a 4-second timeout). Error bodies were read whole too — a 404 with 64 MiB put 67,108,864 characters in `keycloak_error` (a peak of 201 MB for one call), a 65,278-byte gzip error body inflated to 64 MiB, and the tail after a gzip member was read to its end as well — sync and `aio` alike. The facade's write calls (`create`, `update` and `delete` on the five resources, sync and `aio`) now leave a 2xx body unread (the server wrote at most 458,754 bytes; 2–10 ms in front of a stalled server, plaintext and TLS 1.3), and an error body (3xx and above) is held only up to 1,048,576 bytes, the token-response cap: one byte more is read to see whether it goes over, the SDK itself decompresses within that cap, and nothing after the end of a compressed stream is read (a peak of 3.5 MB for one call with a 64 MiB error body). The exception class (`KeycloakNotFoundError` and the like) is unchanged and `keycloak_error` is cut at that length. A python-keycloak method called through `raw` still receives a 2xx body (its error body has the same cap), success bodies (`get`, `search`, lists) are not capped, the connection of a response not read to its end is discarded, and the connection of a 2xx with no body (an empty 201, a 204) is reused as before. Admin requests now ask for `Accept-Encoding: gzip, deflate` only — the encodings the SDK can decompress within the cap. ⚠️ When `update` or `delete` gets a 2xx with a body instead of a 204 (python-keycloak expects only 204), the error is unchanged but its `keycloak_error` is empty, and against a server that sends a JSON body with a 201, `realms.create` no longer raises the `KeycloakTransportError` (python-keycloak's `TypeError`) it used to. `validate()` (sync and `aio`) also loaded the JWKS before it looked at the token, so on a cold cache one garbage token cost one IdP request. A token whose `len()` exceeds 256,000 is now rejected with `TokenValidationError` (`token exceeds 256000 bytes` — not a signature-failure subtype, so it triggers no refetch) before the JWKS is loaded or the token decoded, and the id_token check of a code exchange does the same. joserfc's limit on the payload segment (128,000 bytes by default) is raised to this cap — left at its default, it would reject a genuinely signed token within the cap (255,993 characters) as `TokenSignatureError`, and Python would accept different tokens from the other eight languages. The 512-byte limit on the header segment, which is decoded as JSON before the signature, is unchanged.
>
> `1.0.5` was a patch release on top of `1.0.4`; no public API changed. **Security**: when the admin client's own token grant fails, `KeycloakAdminError.keycloak_error` is now `None`. It used to carry the token endpoint's error body, so an IdP that echoed what it received (`Bad credentials: <secret>` in `error_description`) left the admin client secret — raw, form- or percent-encoded, or base64 as `client_id:secret` — or the admin refresh token in that attribute (`vars(e)`), sync and `aio` alike. The type, the message (`Keycloak admin error (HTTP <status>)`) and `status_code` are unchanged, and an error from an admin REST call itself still carries its body. An access token an HTTP header cannot carry — a C0 control character other than HTAB (CR, LF and NUL included), DEL, or a character that the sync or async transport cannot put in a header — is now refused with `KeycloakAuthError` before any admin request; the facade used to report some of these as a connection failure (`KeycloakTransportError`) and send others to the server in `Authorization`. A token the SDK's admin grant receives is not cached (`admin token grant returned an access token an HTTP header cannot carry (…)`; the next call requests a new one), and one that arrived another way — an injected `KeycloakAdmin(token=…)` or the `raw.connection.token` setter — fails as `admin request not sent: …`; neither message quotes the token. ⚠️ A python-keycloak method called through `raw` now stops on such a token with `KeycloakAuthError` instead of `keycloak.exceptions.KeycloakConnectionError`, and that error's chain no longer quotes the bearer as the one from requests or h11 did. **Fixed**: the sync client (`KeycloakClient`) no longer sends a request a second time on its own after the connection breaks. python-keycloak's session retry (`max_retries=1`, POST included — after a `503` with `Retry-After` it first slept that long) made the IdP receive token grants, introspection, logout, JWKS fetches, the admin client's creates, updates, deletes and reads, and `raw` actions twice, so a create could run twice and an authorization code or refresh token could be presented twice. The failure now raises the same SDK error at once (`KeycloakTransportError` for a transport failure). ⚠️ A call that a retry used to rescue when its connection broke once now fails (connection establishment included), and an adapter mounted through `raw` has its retry setting overwritten. If a call is safe to repeat, retry it yourself. `aio` never sent a request twice and is unchanged.
>
> ⚠️ **One breaking change since `0.1.0`, and it is narrow** (it landed in `0.2.0`; `1.0.0` adds none): the `keycloak_sdk.jwt` module moved to `keycloak_sdk._internal.jwt`. Only code that imported `JwtValidator` **from that path directly** is affected — it was never in `__all__` and appears in no quickstart. The normal validation path, `kc.auth.validate(token)`, is unchanged. The module moved for a structural reason: `py.typed` makes every module's signatures part of the public type surface, so a module under the top level was publishing joserfc's `KeySet` as part of this SDK's API.

## Requirements

- Python **3.10+**
- Ships the PEP 561 `py.typed` marker, so `mypy` can type-check your code against this package's type hints

## Install

```bash
pip install keycloak-sdk
```

The distribution name is `keycloak-sdk`; the import package is `keycloak_sdk`.

## Quickstart

```python
from keycloak_sdk import KeycloakClient, KeycloakConfig

config = KeycloakConfig(
    server_url="https://kc.example.com",
    realm="myrealm",
    client_id="admin-cli",
    client_secret="changeme",  # load the real value from an env var / secrets manager
)

# The `with` block closes both sessions on exit — the auth session and, since the admin facade owns its own `requests.Session` pair, those too (`AdminClient.close()` is not a no-op).
with KeycloakClient.create(config) as kc:
    # 1) Issue a client-credentials token. repr(TokenSet) masks every token value.
    token = kc.auth.client_credentials_token()

    # 2) Validate it — algorithm pinning, exact iss, aud containment, mandatory exp, clock skew.
    validated = kc.auth.validate(token.access_token)
    print(f"subject={validated.subject} aud={validated.audience}")

    # 3) Admin API — admin is created lazily on first access. create() returns the new user id.
    user_id = kc.admin.users.create({"username": "alice", "enabled": True})
    users = kc.admin.users.search(first=0, max=20)
    # search(username=...) matches substrings; find_by_username is an exact match (None when absent).
    alice = kc.admin.users.find_by_username("alice")
    # Role mapping takes role representations (as roles.get returns them); realm_roles lists
    # direct mappings only. groups/members always send first and max (one page per call).
    kc.admin.users.add_realm_roles(user_id, [kc.admin.roles.get("viewer")])
    group_id = kc.admin.groups.create({"name": "eng"})
    kc.admin.users.join_group(user_id, group_id)
    members = kc.admin.groups.members(group_id, first=0, max=20)
    # Client roles are addressed by the client's internal UUID (not its clientId) and the role name.
    client_uuid = kc.admin.clients.find_by_client_id("my-api")  # None when absent
    if client_uuid is None:
        raise SystemExit("no client named my-api")
    kc.admin.clients.create_role(client_uuid, {"name": "reader"})
    reader = kc.admin.clients.get_role(client_uuid, "reader")
    kc.admin.users.add_client_roles(user_id, client_uuid, [reader])
    # regenerate_secret invalidates the current secret at once; the new one is in ["value"].
    new_secret = kc.admin.clients.regenerate_secret(client_uuid)["value"]
    # temporary=True makes the user change the password at the next login.
    kc.admin.users.reset_password(user_id, "changeme", temporary=True)
    sessions = kc.admin.users.sessions(user_id)  # online sessions only
    kc.admin.users.logout(user_id)  # ends all of them
```

`validate()` expects the token's `aud` to contain `client_id` by default, but a stock realm does not put the client id into a client-credentials token. Either set `expected_audience="my-api"` on the config to check the audience your tokens actually carry, or add an audience mapper to the client in Keycloak (Client scopes → dedicated scope → Add mapper → Audience). `expected_audience` applies to access tokens only: the id_token that `exchange_code(..., nonce=...)` verifies must always carry `client_id` in `aud` (OIDC Core §3.1.3.7).

### Another realm

The admin resources work on the configured realm. `admin.for_realm(...)` (sync and `aio`; it is not a coroutine) returns the same `users`, `clients`, `roles` and `groups` for another realm:

```python
tenant = kc.admin.for_realm("tenant-a")
user_id = tenant.users.create({"username": "alice", "enabled": True})
```

The token still comes from the configured realm, so the service account needs admin rights in the other realm too — a client in the `master` realm can be given them for any realm. The view shares the client's token, connections and settings, sends nothing when it is created, and ends when the client is closed. ⚠️ Pass a realm name your application chose, never one taken from a request: the service account's rights decide what the server allows, and with a `master` account that is every realm.

### Client authentication without a secret (`tls_client_auth`)

A confidential client can authenticate by its TLS client certificate instead of a secret (RFC 8705 §2 — the Keycloak client authenticator "X509 Certificate"):

```python
from keycloak_sdk import KeycloakConfig, TlsClientAuth

config = KeycloakConfig(
    server_url="https://kc.example.com",
    realm="myrealm",
    client_id="my-service",
    client_authentication=TlsClientAuth(),
    tls_client_cert="client.pem",  # optional — a proxy or service mesh may present the certificate
    tls_client_key="client-key.pem",
)
```

| `client_authentication` | `client_secret` | What the SDK sends to identify the client |
|---|---|---|
| `None` (default) | set | `client_id` and `client_secret` as form fields (unchanged) |
| `None` (default) | not set | `client_id` only; admin access raises `KeycloakConfigError` |
| `TlsClientAuth()` | must not be set | `client_id` only; admin access works |
| `PrivateKeyJwt(...)` | must not be set | `client_id`, `client_assertion_type` and a signed `client_assertion`; admin access works |

Without a secret, every request that identifies the client — the client-credentials, authorization-code and refresh grants, introspection, logout, and the admin client's own token grant — carries `client_id` as a form field, and never an `Authorization` header or a `client_secret` field. Setting `client_secret` (even `""`) together with `TlsClientAuth()` raises `KeycloakConfigError` when the config is built. `repr()` of the config shows the mode.

### Client authentication with a signed JWT (`private_key_jwt`)

A confidential client can authenticate with a JWT it signs with its own private key (RFC 7523 §2.2, OIDC Core §9 — the Keycloak client authenticator "Signed JWT"). Register the matching public key or certificate on the client in Keycloak (Credentials → Signed JWT, or a JWKS URL), then:

```python
from pathlib import Path

from keycloak_sdk import KeycloakConfig, PrivateKeyJwt

config = KeycloakConfig(
    server_url="https://kc.example.com",
    realm="myrealm",
    client_id="my-service",
    client_authentication=PrivateKeyJwt(
        Path("client-key.pem").read_text(),  # unencrypted PKCS#8: -----BEGIN PRIVATE KEY-----
        algorithm="RS256",  # the default
        key_id=None,        # set it when the key Keycloak holds has a kid
    ),
)
```

- **Key.** Exactly one unencrypted PKCS#8 PEM block (surrounding whitespace is ignored; any other text or a second block is refused). A PKCS#1 (`RSA PRIVATE KEY`), SEC1 (`EC PRIVATE KEY`) or encrypted key is refused — convert it with `openssl pkcs8 -topk8 -nocrypt -in key.pem -out client-key.pem`.
- **Algorithm.** One of `RS256` `RS384` `RS512` `PS256` `PS384` `PS512` (an RSA key of at least 2048 bits — a plain `rsaEncryption` key, not an RSASSA-PSS-only one), `ES256` (P-256) or `ES384` (P-384). If the Keycloak client pins a signature algorithm, use the same one.
- **Checked once.** `PrivateKeyJwt(...)` parses and checks the key when it is created and raises `KeycloakConfigError` (never quoting the key) on a bad value; only the parsed key is kept. `repr()` shows the algorithm and key id, never the key. The value cannot be pickled.
- **On the wire.** Every request that identifies the client — the three grants, introspection, logout, and the admin client's own token grants (including its refresh) — carries `client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer` and a newly signed `client_assertion`, with no `client_secret` and no `Authorization` header. The assertion's `iss` and `sub` are `client_id`, `aud` is the realm issuer (from `frontend_url` when set, as for token validation), `jti` is random, and it expires 60 seconds after `iat`. It is never cached or reused.
- Setting `client_secret` (even `""`) together with `PrivateKeyJwt(...)` raises `KeycloakConfigError("client_secret must not be set when client authentication is private_key_jwt")`.

### Async

`keycloak_sdk.aio` is a complete async mirror, with the same method names, value types, and exceptions (the sync `close()` is `aclose()` here). Every network call is awaited, so requests do not block the event loop (FastAPI and friends). Building the clients does block it: `AsyncKeycloakClient.create(config)` and the first access to `kc.admin` build their HTTP clients and load the TLS trust store on the calling thread, which takes a noticeable fraction of a second on Windows. Create one client when the application starts and reuse it:

```python
from keycloak_sdk import KeycloakConfig
from keycloak_sdk.aio import AsyncKeycloakClient


async def run(config: KeycloakConfig) -> None:
    async with AsyncKeycloakClient.create(config) as kc:
        token = await kc.auth.client_credentials_token()
        validated = await kc.auth.validate(token.access_token)
        users = await kc.admin.users.search(first=0, max=20)
```

Of the auth client's methods, only `authorization_url` stays synchronous — it builds a URL and needs no network.

### Extra login parameters

`authorization_url` (sync and `aio`) takes `extra_params`, added to the authorization URL:

```python
request = kc.auth.authorization_url(
    "https://app.example.com/callback",
    extra_params={"login_hint": "alice@example.com", "prompt": "login"},
)
```

A parameter the SDK sets itself (`state`, `scope`, `redirect_uri`, …), one that would replace the request, move the answer or put a secret in the URL (`request`, `request_uri`, `response_mode`, `client_secret`, …), a name given twice (case is ignored, as Keycloak does), a name with characters outside `A-Z a-z 0-9 . _ ~ -` and a value that is not a `str` encodable as UTF-8 are refused with `KeycloakConfigError`.

## Security defaults

The SDK replaces the unsafe library defaults rather than inheriting them:

- **Algorithm pinning** — the header-supplied `alg` is never trusted, so `alg: none` and HS/RS confusion are rejected structurally: joserfc decodes against the configured allowlist, and an empty allowlist is refused at construction rather than falling back to joserfc's permissive default set.
- **Strict claim checks** — exact `iss` match, `aud` containment, mandatory `exp`, `nbf` enforced when present, and a bounded clock skew. `validate()` also refuses a token whose payload `typ` is not `Bearer` or `DPoP` (compared case-insensitively, as Keycloak does), such as an id, refresh, offline or logout token. A nonce-checked `exchange_code` requires the id_token's `azp` to be the client id when present, and requires it to be present when `aud` has several values.
- **id_token** — `auth.validate_id_token(id_token)` (the same name on `aio`) checks an id_token you already hold. It runs the same check that a nonce-checked `exchange_code` runs before it compares `nonce`, and uses `validate()`'s JWKS cache: `aud` must contain `client_id` (not `expected_audience`), payload `typ` must be exactly `ID`, and `azp` must be the client id when present and is required when `aud` has several values. It does not compare `nonce`. A failed check raises `TokenValidationError`.
- **DoS-safe JWKS** — a key set is used for at most 300 s after its fetch completed. After that, the next validation fetches it again as on a cold cache, and if that fetch fails the validation fails (no fallback to the old keys, even during an IdP outage). Until the key set expires, a refetch is triggered only by an unresolved key ID and never by a bad signature, and is rate-limited to a minimum interval (`jwks_min_refetch_seconds`, 30s by default) — so **once the key set has been fetched**, no number of forged tokens can make the SDK send more than one forced JWKS request per interval. A *failed* fetch is bounded separately: consecutive failures back off exponentially (0.2s, doubling, capped at 5s, with jitter), and inside that window the SDK **fails fast without contacting the IdP**. So a cold cache during an IdP outage no longer turns every validation into a request (measured: 20 attempts → 1 request, down from 20; the sync and async clients share the same state machine). ⚠️ The SDK never sleeps — it returns the error immediately, so you decide how to pace retries.
- **Bounded token input** — a token longer than 256,000 bytes is rejected with `TokenValidationError` before it is decoded and before any JWKS request.
- **Secret handling** — `repr()` of the config and token types masks secrets and tokens as `***` (without revealing a prefix), and TLS verification is on by default.

Masking covers this SDK's own `repr()`; it cannot cover what your logging framework or a traceback does with a value you hand it. Python has no erasable string type, so the client secret lives in an ordinary `str` for its lifetime — masking is defence in depth, not an erasure guarantee.

## Versioning and support

This SDK is **`1.0`** and follows SemVer: a breaking change to the public API requires a **major** bump. CI enforces that promise: on every build it compares this SDK's public API with the **previously published artifact** (`griffe check`), and a removal or an incompatible change fails the build. ⚠️ **The check compares the API _surface_.** It does not catch a change that keeps the surface identical but alters behaviour, so read the release notes before upgrading.

Only the newest release of each language SDK receives security fixes. There are no long-term-support lines, and fixes are not backported to older releases.

**Each of the nine languages is versioned independently.** All nine reached `1.0.0` in the same release wave because they earned the same guarantee at the same time — they do **not** move in lockstep afterwards.

## Documentation

- [Project overview](https://github.com/xzawed/KeyCloakSDK) — all nine languages, what is identical and what is not
- [Changelog](https://github.com/xzawed/KeyCloakSDK/blob/main/CHANGELOG.md) — **read this before upgrading**; breaking changes are listed per language
- [Getting started](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/getting-started.md#python) — install and quickstart for this language
- [Compatibility](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/reference/compatibility.md) — which Keycloak server range and base libraries each published version shipped against
- [Deploying a Keycloak server](https://github.com/xzawed/KeyCloakSDK/blob/main/docs/guides/deploying-keycloak-server.md) — the server this SDK talks to
- [Security policy](https://github.com/xzawed/KeyCloakSDK/blob/main/SECURITY.md)
- Full examples: [`quickstart.py`](https://github.com/xzawed/KeyCloakSDK/blob/main/python/examples/quickstart.py) · [`async_quickstart.py`](https://github.com/xzawed/KeyCloakSDK/blob/main/python/examples/async_quickstart.py)

## License

[Apache-2.0](https://github.com/xzawed/KeyCloakSDK/blob/main/python/LICENSE)
