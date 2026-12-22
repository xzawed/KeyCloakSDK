<!-- doc-budget: max-bytes=11107 -->
<!-- 10842 → 11107 (2026-12-15, admin-family-scope-undeclared): 래칫 조건 (1) — 증가분이 Scope 절의 범위 밖 패밀리 목록을
     사 오고, 그 목록은 `node scripts/check-admin-capability.mjs` 가 아홉 언어 파사드 소스와 대조한다(감싸면 빨갛다).
     교환으로 .NET 불릿 · Rust search_users 불릿의 경위 산문을 git 으로 보냈다. -->

# Admin capability reference

> Extracted from [Getting Started](../guides/getting-started.md) — that guide is the install and
> quickstart path; this file is the per-language admin surface, kept separate so it can be read as
> an API reference rather than scrolled past.
>
> ⚠️ The **U (update)** column of the table below is machine-checked against the nine sources by
> `scripts/check-admin-capability.mjs`. It locates the table by the two headings below and by the
> legend line that closes it — **those three lines are load-bearing; do not reword them**, and do
> not quote them anywhere above the table (the guard takes the *first* match in the file). It
> also fails if a facade wraps a family listed between the `admin-scope` markers under [Scope](#scope).

## Admin capability matrix

The nine SDKs are isomorphic in **layering and flow**, not in method-for-method coverage. The admin facade wraps a different underlying library in each language, and those libraries do not expose the same surface. This table tells you what you can call directly and what you get back.

Every SDK also exposes a `raw` escape hatch that returns the underlying client. Reaching for it is normal and expected for anything the table does not list. **One caveat that applies everywhere:** the `raw` path bypasses the SDK's error translation, so lower-library exception types surface there. The "no lower-library types leak" guarantee covers the facade path only.

### Direct coverage

✅ present · — absent (use the escape hatch)

| | users | clients | realms | roles | groups |
|---|---|---|---|---|---|
| | C G L U D | C G L U D | C G L U D | C G L U D | C G L U D |
| **Ruby** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Java** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Kotlin** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Python** (sync + `aio`) | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Node** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Go** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **.NET** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **PHP** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |
| **Rust** | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ | ✅✅✅✅✅ |

C=create G=get L=list/find U=update D=delete

**All nine are at 25/25.** What still differs is naming and argument shape, not coverage — see the notes below and [What you get back](#what-you-get-back).

About these operations:

- **Path and body stay separate on `update`.** Keycloak renames a resource with `PUT /{current address}` carrying the *new* name in the body. If an implementation derives the path from the representation, the rename cannot be expressed at all. ⚠️ **Two languages needed a departure for this, in two different places.** Go: gocloak builds the path from the representation, so `realms.update` is the one method there that does not delegate to gocloak. PHP: fschmtt's `Roles::update` reads the name from the representation, so `roles.update` goes through `Keycloak::resource()` with the path and body kept apart.
- **A partial `update` is safe everywhere; what differs is whether you can *clear* a field.** Sending a sparse representation never clobbers the fields you left out — that is measured end-to-end for Kotlin (`FullFlowIT.kt`, "sparse update must not clobber username/email") and Rust (`rust/tests/integration_test.rs`), both against a real 26.6 server. The portability hazard is the other direction. Two shapes:
  - **Typed representation** (Java · Kotlin · Go · Rust · .NET · PHP · Node): the object carries no "explicitly null" state, so an unset field is simply omitted and **you cannot null a field out through `update`**. On Java and Kotlin that is the admin-client's Jackson `NON_NULL` inclusion (`AdminClient.java`, pinned by `AdminJacksonProviderTest`); the others reach the same result through their own omit-empty serialisation. ⚠️ **The mechanism is per-library and only the JVM pair is pinned by a test here** — if you depend on it, assert it on your own server rather than porting this sentence.
  - **Plain map** (Python · Ruby): the SDK passes your `dict`/`Hash` straight through, so exactly the keys you supply are sent — an explicit `None`/`nil` reaches the wire as `null`. That is more expressive and easier to get wrong: a key you did not mean to include is a write.
- **Rust's facade is flat and its `list_*` take an explicit page.** Methods are `admin.update_role(name, rep)`, `admin.list_roles(first, max)` — not `admin.roles().update(…)`. `max` is deliberately not optional: Keycloak silently applies a default cap when the parameter is absent, so an optional argument would read as "no limit" while truncating. `list_realms()` is the exception — that endpoint takes no pagination.

### Scope

The facade wraps these five families, role mappings (realm and client), group membership, client roles and secrets, and user credentials and sessions (each README). The rest goes through `raw`: other sub-resources and these Admin API families:

<!-- admin-scope:out-of-facade -->
identity providers · client scopes · authentication flows · components · organizations · attack detection · client policies · user storage providers · server info · workflows · shared signals (SSF)
<!-- /admin-scope -->

### What you get back

| Returns representation types from the wrapped library | Returns plain maps |
|---|---|
| Java · Kotlin (`org.keycloak.representations.idm.*`) · Node (`@keycloak/keycloak-admin-client` defs) · Go (`gocloak.*`, **as pointers** — nil-check) · .NET (`Keycloak.AuthServices.Sdk.Admin.Models.*`) · PHP (`Fschmtt\Keycloak\Representation\*`, **lists come back as `*Collection` wrappers**) · Rust (`keycloak::types::*`, re-exported as `keycloak_sdk::types` so you need no extra dependency) | Python — `dict[str, Any]` · Ruby — `Hash` |

Deliberate: re-wrapping Keycloak's representation types in SDK DTOs was judged not worth the cost.

### The escape hatch

| Language | Escape hatch | `realms.update` — facade vs. hatch |
|---|---|---|
| Java | `raw()` → `org.keycloak.admin.client.Keycloak` | no gaps; the facade's `realms().update(currentName, rep)` wraps exactly this call |
| Kotlin | `raw()` → `org.keycloak.admin.client.Keycloak` | no gaps; the facade's `realms().update(currentName, rep)` wraps exactly this call |
| Python | `raw` → `keycloak.KeycloakAdmin` | no gaps; the facade's `realms.update(current_name, rep)` wraps exactly this call (the `aio` mirror wraps `a_update_realm`) |
| Node | `raw()` → `KcAdminClient` | no gaps; the facade's `realms.update(currentName, rep)` wraps exactly this call |
| Go | `Raw()` → `*gocloak.GoCloak` | no gaps; ⚠️ do **not** reach for `Raw().UpdateRealm` — it builds the path from the representation and so cannot rename. The facade's `Realms.Update(ctx, currentName, rep)` issues the request directly for that reason |
| PHP | `raw()` → `Fschmtt\Keycloak\Keycloak` | no gaps; the hatch is the typed fschmtt client |
| Rust | `raw()` → `&KeycloakAdmin<SdkTokenSupplier>` | no gaps; the facade's `update_realm(current_name, rep)` wraps exactly this call (`realm_put`) |
| Ruby | `raw` → `Faraday::Connection` | no gaps; the hatch is a general bearer-authed connection |
| .NET | `Raw` → `IKeycloakClient` (users, groups, realm-read only) | no gaps; for anything outside that typed surface the facade already uses raw Admin REST internally |

⚠️ **Go's hatch needs a token.** Every `gocloak` method takes a bearer token, and the admin facade's cached provider is not exported. Get one with `client.Auth.ClientCredentialsToken(ctx)`. Note this performs a fresh grant rather than reusing the facade's cached, single-flighted token.

⚠️ **Kotlin's hatch is blocking.** `raw()` returns the JAX-RS client directly; calls are not wrapped in `runInterruptible(Dispatchers.IO)` and will block the coroutine dispatcher. Wrap them yourself.

### Known rough edges

- **.NET's `Raw` is a *typed* client covering only users, groups, and realm-read.** The facade implements the rest of the table — clients, roles, `realms.list`, `realms.update` — over raw Admin REST, keeping its error translation, timeout injection, and redirect hardening. Do not assume `Raw` covers everything in .NET; prefer the facade.
- **Rust `search_users` requires you to state the page explicitly** — `search_users(username, first, max)`. There is deliberately no default: Keycloak silently applies 100 when `max` is omitted, so an optional parameter would read as "no limit" and truncate anyway. Pass a negative `max` if you really want no server-side cap.
- **Exact username lookup is `findByUsername`** — Go `FindByUsername`, .NET `FindByUsernameAsync`, Python/Ruby `find_by_username`, Rust `find_user_by_username`. It sends `exact=true`; two matches raise the conflict error.
- **`findByClientId` returns different things.** Java, Kotlin, Node, Go, and .NET return a list of client representations. **Python returns the client's UUID string** (or `None`). Ruby has no such method — use `clients.list(clientId: "…")`.
- **`create` return values differ.** Most languages give you the new id. **PHP returns nothing** — for users, follow up with `findIdByUsername`; for groups there is no equivalent lookup. **Rust returns `Option<String>`**, so a successful create may still yield no id. Go returns `(string, error)`.
- **PHP uses `import`, not `create`, for clients and realms** (users, roles, and groups still use `create`). Both require the id/realm pre-set on the object you pass in.
- **Rust's admin facade is flat** — `create_user`, `get_client`, `delete_group` directly on the client, with no `users`/`clients`/… sub-objects. And **`get_realm()` takes no argument**: it returns the client's realm (`for_realm` changes it), while `delete_realm(name)` is name-addressed.
- **Pagination is spelled differently.** Java, Kotlin, and Go take positional `(first, max)` with no defaults; Python, Node, and .NET default them; Ruby takes free-form keyword params; PHP takes a `Criteria` object. Kotlin also requires a non-null `username` for `search`, so "list all users" is not expressible there the way it is in Node, Python, or .NET.
- **Another realm**: `forRealm(name)` (Node: `withOptions({ realm })`) gives its users, clients, roles, groups on the configured realm's token.
- **Creating a realm (`realms.create`; PHP's `realms.import`) works everywhere but is master-realm-only at runtime.** A realm-scoped service account gets 403 regardless of its roles.
- **Java's `Optional` and Python's `| None` on `get` are never actually empty.** Both raise a not-found error instead. Kotlin deliberately returns the value directly rather than copying the Java idiom.
