using System.Net.Http.Json;
using System.Text.Json;
using System.Threading.Tasks;
using Keycloak.AuthServices.Sdk.Admin.Models;
using Microsoft.Extensions.DependencyInjection;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests.Integration;

[Collection("keycloak")]
[Trait("Category", "Integration")]
public class E2ETests
{
    private readonly KeycloakFixture _kc;
    public E2ETests(KeycloakFixture kc) => _kc = kc;

    private KeycloakClient NewClient() => KeycloakClient.Create(new KeycloakConfig
    {
        ServerUrl = _kc.BaseUrl,
        Realm = KeycloakFixture.Realm,
        ClientId = KeycloakFixture.ClientId,
        ClientSecret = KeycloakFixture.ClientSecret,
    });

    // The sync Dispose exists for a DI container: ServiceProvider.Dispose cannot sync-dispose an async-only disposable
    // singleton. Registered with AddKeycloak and used against the real server, the container's sync dispose must not
    // throw and must release the admin the client built (its calls then fail with ObjectDisposedException — measured).
    [Fact]
    public async Task A_container_sync_disposes_the_client_and_releases_its_admin()
    {
        var services = new ServiceCollection();
        services.AddKeycloak(new KeycloakConfig
        {
            ServerUrl = _kc.BaseUrl,
            Realm = KeycloakFixture.Realm,
            ClientId = KeycloakFixture.ClientId,
            ClientSecret = KeycloakFixture.ClientSecret,
        });
        var provider = services.BuildServiceProvider();
        var admin = await provider.GetRequiredService<KeycloakClient>().AdminAsync();
        Assert.Equal(KeycloakFixture.Realm, (await admin.Realms.GetAsync(KeycloakFixture.Realm)).Realm);

        provider.Dispose();

        await Assert.ThrowsAsync<ObjectDisposedException>(() => admin.Realms.GetAsync(KeycloakFixture.Realm));
    }

    /// <summary>The constructors that take a handler, wired by hand over one shared handler: a grant, a validation (its JWKS
    /// fetch) and an introspection against the real server.</summary>
    [Fact]
    public async Task The_handler_constructors_work_without_KeycloakClient()
    {
        var cfg = new KeycloakConfig
        {
            ServerUrl = _kc.BaseUrl,
            Realm = KeycloakFixture.Realm,
            ClientId = KeycloakFixture.ClientId,
            ClientSecret = KeycloakFixture.ClientSecret,
        };
        using var handler = new SocketsHttpHandler();
        var endpoints = OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);
        var validator = new JwtValidator(endpoints.Issuer,
            new JwtValidatorOptions { Issuer = endpoints.Issuer, Audiences = new[] { cfg.ClientId } }, handler);
        var auth = new AuthClient(cfg, endpoints, validator, handler);

        var token = await auth.ClientCredentialsTokenAsync();
        Assert.Equal(endpoints.Issuer, (await auth.ValidateAsync(token.AccessToken)).Issuer);
        Assert.True((await auth.IntrospectAsync(token.AccessToken)).Active);
        Assert.False(handler.AllowAutoRedirect);
    }

    /// <summary>A service account in master creates, reads and deletes a user in it-realm through
    /// <see cref="AdminClient.ForRealm"/>. The user is not in master, and it-realm's own client sees it.</summary>
    [Fact]
    public async Task For_realm_manages_a_second_realm()
    {
        KeycloakClient Client(string realm, string id, string secret) => KeycloakClient.Create(
            new KeycloakConfig { ServerUrl = _kc.BaseUrl, Realm = realm, ClientId = id, ClientSecret = secret });
        await using var masterClient = Client("master", KeycloakFixture.MasterClientId, KeycloakFixture.MasterClientSecret);
        await using var ownClient = Client(KeycloakFixture.Realm, KeycloakFixture.ClientId, KeycloakFixture.ClientSecret);
        var master = await masterClient.AdminAsync();
        var own = await ownClient.AdminAsync();
        var view = master.ForRealm(KeycloakFixture.Realm);

        var name = $"for-realm-{Guid.NewGuid():N}";
        var id = await view.Users.CreateAsync(new UserRepresentation { Username = name, Enabled = true });
        try
        {
            Assert.Equal(name, (await view.Users.GetAsync(id)).Username);
            Assert.Equal(name, (await own.Users.GetAsync(id)).Username);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => master.Users.GetAsync(id));
            await view.Users.DeleteAsync(id);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => view.Users.GetAsync(id));
        }
        finally
        {
            await BestEffortAsync(() => own.Users.DeleteAsync(id));
        }
    }

    // Client roles · client secret · client role mappings · password · credentials · sessions — the fifteen facade methods in one
    // flow. The password login goes through the client this test creates, with its regenerated secret.
    [Fact]
    public async Task Client_roles_credentials_and_sessions()
    {
        await using var client = NewClient();
        var admin = await client.AdminAsync();
        var clientId = Unique("e2e-crc");
        var username = Unique("e2e-crc-user");
        const string FirstSecret = "fake-first-secret";
        const string Password = "fake-it-password";
        string? cid = null, uid = null;
        try
        {
            cid = await admin.Clients.CreateAsync(new ClientRepresentation
            {
                ClientId = clientId,
                Enabled = true,
                PublicClient = false,
                DirectAccessGrantsEnabled = true,
                Secret = FirstSecret,
            });
            // Without an email and names Keycloak refuses the password login ("Account is not fully set up").
            uid = await admin.Users.CreateAsync(new UserRepresentation
            {
                Username = username,
                Enabled = true,
                Email = $"{username}@example.com",
                FirstName = "Ada",
                LastName = "Example",
            });

            await admin.Clients.CreateRoleAsync(cid, new RoleRepresentation { Name = "a/b role" });
            await Assert.ThrowsAsync<KeycloakConflictException>(() => admin.Clients.CreateRoleAsync(cid, new RoleRepresentation { Name = "a/b role" }));
            var created = await admin.Clients.GetRoleAsync(cid, "a/b role");
            Assert.Contains(await admin.Clients.RolesAsync(cid), r => r.Id == created.Id);
            await admin.Clients.UpdateRoleAsync(cid, "a/b role", new RoleRepresentation { Name = "renamed" });
            var role = await admin.Clients.GetRoleAsync(cid, "renamed");
            Assert.Equal(created.Id, role.Id);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Clients.GetRoleAsync(cid, "a/b role"));

            await admin.Users.AddClientRolesAsync(uid, cid, new[] { role });
            // An empty list removes nothing — a missing or null body would remove every mapping.
            await admin.Users.RemoveClientRolesAsync(uid, cid, Array.Empty<RoleRepresentation>());
            await admin.Users.RemoveRealmRolesAsync(uid, Array.Empty<RoleRepresentation>());
            Assert.Equal(role.Id, Assert.Single(await admin.Users.ClientRolesAsync(uid, cid)).Id);
            Assert.NotEmpty(await admin.Users.RealmRolesAsync(uid));
            await admin.Users.RemoveClientRolesAsync(uid, cid, new[] { role });
            Assert.Empty(await admin.Users.ClientRolesAsync(uid, cid));
            await admin.Clients.DeleteRoleAsync(cid, "renamed");
            Assert.Empty(await admin.Clients.RolesAsync(cid));

            Assert.Equal(FirstSecret, (await admin.Clients.GetSecretAsync(cid)).Value);
            var second = (await admin.Clients.RegenerateSecretAsync(cid)).Value;
            Assert.False(string.IsNullOrEmpty(second));
            Assert.NotEqual(FirstSecret, second);
            Assert.Equal(second, (await admin.Clients.GetSecretAsync(cid)).Value);

            await admin.Users.ResetPasswordAsync(uid, Password, temporary: false);
            var credential = Assert.Single(await admin.Users.CredentialsAsync(uid));
            Assert.Equal("password", credential.Type);

            using var http = new HttpClient();
            async Task<int> LoginAsync(string secret)
            {
                using var form = new FormUrlEncodedContent(new Dictionary<string, string>
                {
                    ["grant_type"] = "password",
                    ["client_id"] = clientId,
                    ["client_secret"] = secret,
                    ["username"] = username,
                    ["password"] = Password,
                });
                using var resp = await http.PostAsync($"{_kc.BaseUrl}/realms/{KeycloakFixture.Realm}/protocol/openid-connect/token", form);
                return (int)resp.StatusCode;
            }
            Assert.Equal(401, await LoginAsync(FirstSecret));
            Assert.Equal(200, await LoginAsync(second!));

            Assert.Equal(uid, Assert.Single(await admin.Users.SessionsAsync(uid)).UserId);
            await admin.Users.LogoutAsync(uid);
            Assert.Empty(await admin.Users.SessionsAsync(uid));

            await admin.Users.DeleteCredentialAsync(uid, credential.Id!);
            Assert.Empty(await admin.Users.CredentialsAsync(uid));
        }
        finally
        {
            if (uid is not null)
                await BestEffortAsync(() => admin.Users.DeleteAsync(uid));
            if (cid is not null)
                await BestEffortAsync(() => admin.Clients.DeleteAsync(cid));
        }
    }

    [Fact]
    public async Task Full_flow()
    {
        await using var client = NewClient();

        // 1) client-credentials + masking
        var token = await client.Auth.ClientCredentialsTokenAsync();
        Assert.False(string.IsNullOrEmpty(token.AccessToken));
        Assert.True(token.ExpiresIn > 0);
        var rendered = token.ToString();
        Assert.Contains("***", rendered);
        Assert.DoesNotContain(token.AccessToken, rendered);

        // 2) validate (multi-aud membership)
        var validated = await client.Auth.ValidateAsync(token.AccessToken);
        Assert.EndsWith($"/realms/{KeycloakFixture.Realm}", validated.Issuer);
        Assert.Contains(KeycloakFixture.ClientId, validated.Audience);
        Assert.False(string.IsNullOrEmpty(validated.Subject));

        // 3) introspect
        var introspection = await client.Auth.IntrospectAsync(token.AccessToken);
        Assert.True(introspection.Active);

        // 4) users — every lifecycle below has the same shape: create under a unique name · get · list contains it ·
        // update · get · delete, then NotFound. Its finally removes the record only when an assertion stopped the
        // lifecycle before the record was confirmed gone.
        var admin = await client.AdminAsync();
        var userName = Unique("e2e-user");
        var userId = await admin.Users.CreateAsync(new UserRepresentation { Username = userName, Email = $"{userName}@example.com", Enabled = true });
        var userGone = false;
        try
        {
            Assert.False(string.IsNullOrEmpty(userId));
            Assert.Equal(userName, (await admin.Users.GetAsync(userId)).Username);
            // The search is filtered by the username: every result matches the query (an unfiltered list also holds
            // the new user — the realm has only a few), and the new user is among them.
            var foundUsers = await admin.Users.SearchAsync(userName);
            Assert.NotEmpty(foundUsers);
            Assert.All(foundUsers, u => Assert.Contains(userName, u.Username));
            Assert.Contains(foundUsers, u => u.Id == userId);
            // The exact lookup: the name finds that user; a prefix of it — which the substring search above would match —
            // finds no one.
            Assert.Equal(userId, (await admin.Users.FindByUsernameAsync(userName))?.Id);
            Assert.Null(await admin.Users.FindByUsernameAsync(userName[..^1]));
            await admin.Users.UpdateAsync(userId, new UserRepresentation { FirstName = "Bob", Enabled = true });
            Assert.Equal("Bob", (await admin.Users.GetAsync(userId)).FirstName);
            await admin.Users.DeleteAsync(userId);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Users.GetAsync(userId));
            userGone = true;
        }
        finally
        {
            if (!userGone)
                await BestEffortAsync(() => admin.Users.DeleteAsync(userId));
        }

        // 5) clients (raw)
        var clientName = Unique("e2e-client");
        var clientUuid = await admin.Clients.CreateAsync(new ClientRepresentation { ClientId = clientName, Enabled = true });
        var clientGone = false;
        try
        {
            Assert.Equal(clientName, (await admin.Clients.GetAsync(clientUuid)).ClientId);
            var foundClients = await admin.Clients.FindByClientIdAsync(clientName);
            Assert.NotEmpty(foundClients);
            Assert.Contains(foundClients, c => c.Id == clientUuid);
            // update addresses the client by its internal id; the body carries the field being changed.
            await admin.Clients.UpdateAsync(clientUuid, new ClientRepresentation { ClientId = clientName, Description = "updated-e2e" });
            Assert.Equal("updated-e2e", (await admin.Clients.GetAsync(clientUuid)).Description);
            await admin.Clients.DeleteAsync(clientUuid);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Clients.GetAsync(clientUuid));
            clientGone = true;
        }
        finally
        {
            if (!clientGone)
                await BestEffortAsync(() => admin.Clients.DeleteAsync(clientUuid));
        }

        // 6) roles (raw, by name)
        var roleName = Unique("e2e-role");
        await admin.Roles.CreateAsync(new RoleRepresentation { Name = roleName });
        var roleGone = false;
        try
        {
            Assert.Equal(roleName, (await admin.Roles.GetAsync(roleName)).Name);
            Assert.Contains(await admin.Roles.ListAsync(), r => r.Name == roleName);
            // ⚠️ update: 이 셋(roles.update · realms.update · realms.list)은 예전에 파사드에도 Raw에도 없어
            // 소비자가 도달할 수 없던 연산이다. 단위테스트는 WireMock에 대고 우리가 **무엇을 보내는지**만
            // 잠근다 — 실 Keycloak이 그 PUT/GET을 실제로 받아들이는지는 여기서만 증명된다.
            await admin.Roles.UpdateAsync(roleName, new RoleRepresentation { Name = roleName, Description = "renamed-desc" });
            Assert.Equal("renamed-desc", (await admin.Roles.GetAsync(roleName)).Description);
            await admin.Roles.DeleteAsync(roleName);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Roles.GetAsync(roleName));
            roleGone = true;
        }
        finally
        {
            if (!roleGone)
                await BestEffortAsync(() => admin.Roles.DeleteAsync(roleName));
        }

        // 7) groups (typed)
        var groupName = Unique("e2e-group");
        var groupId = await admin.Groups.CreateAsync(new GroupRepresentation { Name = groupName });
        var groupGone = false;
        try
        {
            Assert.Equal(groupName, (await admin.Groups.GetAsync(groupId)).Name);
            Assert.Contains(await admin.Groups.ListAsync(), g => g.Id == groupId);
            await admin.Groups.UpdateAsync(groupId, new GroupRepresentation { Name = $"{groupName}-renamed" });
            Assert.Equal($"{groupName}-renamed", (await admin.Groups.GetAsync(groupId)).Name);
            await admin.Groups.DeleteAsync(groupId);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Groups.GetAsync(groupId));
            groupGone = true;
        }
        finally
        {
            if (!groupGone)
                await BestEffortAsync(() => admin.Groups.DeleteAsync(groupId));
        }

        // 7b) relations — realm role mapping (raw) and group membership (typed join · leave · user groups, raw members).
        // The role goes in as the representation Roles.GetAsync returned (id and name both set): the SDK resolves no names.
        var relUserId = await admin.Users.CreateAsync(new UserRepresentation { Username = Unique("e2e-rel-user"), Enabled = true });
        var relRoleName = Unique("e2e-rel-role");
        string? relGroupId = null;
        try
        {
            await admin.Roles.CreateAsync(new RoleRepresentation { Name = relRoleName });
            var role = await admin.Roles.GetAsync(relRoleName);
            await admin.Users.AddRealmRolesAsync(relUserId, new[] { role });
            Assert.Contains(await admin.Users.RealmRolesAsync(relUserId), r => r.Name == relRoleName);
            await admin.Users.RemoveRealmRolesAsync(relUserId, new[] { role });
            Assert.DoesNotContain(await admin.Users.RealmRolesAsync(relUserId), r => r.Name == relRoleName);

            relGroupId = await admin.Groups.CreateAsync(new GroupRepresentation { Name = Unique("e2e-rel-group") });
            await admin.Users.JoinGroupAsync(relUserId, relGroupId);
            Assert.Contains(await admin.Users.GroupsAsync(relUserId), g => g.Id == relGroupId);
            Assert.Contains(await admin.Groups.MembersAsync(relGroupId), u => u.Id == relUserId);
            await admin.Users.LeaveGroupAsync(relUserId, relGroupId);
            Assert.DoesNotContain(await admin.Users.GroupsAsync(relUserId), g => g.Id == relGroupId);
            Assert.DoesNotContain(await admin.Groups.MembersAsync(relGroupId), u => u.Id == relUserId);
        }
        finally
        {
            if (relGroupId is not null)
                await BestEffortAsync(() => admin.Groups.DeleteAsync(relGroupId));
            await BestEffortAsync(() => admin.Roles.DeleteAsync(relRoleName));
            await BestEffortAsync(() => admin.Users.DeleteAsync(relUserId));
        }

        // 8) realms: get current (typed, it-client's own realm-management scope) + create/delete throwaway.
        //
        // Real-server finding (confirmed independently with curl against the live container): creating a
        // brand-new realm is a master-realm-only privilege in Keycloak. No per-realm realm-management role
        // grants it — not even the broadest one — because it is not an operation on an existing realm, it
        // is a global bootstrap capability. The it-client token gets a clean HTTP 403 on the create call,
        // while GET on its own realm succeeds. So the throwaway-realm create/delete below runs through a
        // second AdminClient authenticated as the master-realm bootstrap superuser that Testcontainers.
        // Keycloak provisions by default, exercising RealmsResource fully with a properly privileged caller.
        Assert.Equal(KeycloakFixture.Realm, (await admin.Realms.GetAsync(KeycloakFixture.Realm)).Realm);

        using var masterHttp = new HttpClient();
        var masterTokenProvider = new ClientCredentialsTokenProvider(new MasterPasswordTokenSource(masterHttp, _kc.BaseUrl));
        await using var masterAdmin = await AdminClient.CreateAsync(
            new KeycloakConfig { ServerUrl = _kc.BaseUrl, Realm = "master", ClientId = "admin-cli", ClientSecret = "unused" },
            masterTokenProvider);

        var realmName = Unique("e2e-realm");
        await masterAdmin.Realms.CreateAsync(new RealmRepresentation { Realm = realmName, Enabled = true });
        var realmGone = false;
        try
        {
            Assert.Equal(realmName, (await masterAdmin.Realms.GetAsync(realmName)).Realm);
            Assert.Contains(await masterAdmin.Realms.ListAsync(), r => r.Realm == realmName);
            await masterAdmin.Realms.UpdateAsync(realmName,
                new RealmRepresentation { Realm = realmName, Enabled = true, DisplayName = "renamed-e2e" });
            Assert.Equal("renamed-e2e", (await masterAdmin.Realms.GetAsync(realmName)).DisplayName);
            await masterAdmin.Realms.DeleteAsync(realmName);
            await Assert.ThrowsAsync<KeycloakNotFoundException>(() => masterAdmin.Realms.GetAsync(realmName));
            realmGone = true;
        }
        finally
        {
            if (!realmGone)
                await BestEffortAsync(() => masterAdmin.Realms.DeleteAsync(realmName));
        }

        // 9) Raw escape hatch
        var raw = admin.Raw;
        Assert.Equal(KeycloakFixture.Realm, (await raw.GetRealmAsync(KeycloakFixture.Realm)).Realm);
    }

    /// <summary>A name nothing else on the shared container holds — lowercase, because Keycloak lowercases usernames.</summary>
    private static string Unique(string prefix) => $"{prefix}-{Guid.NewGuid().ToString("N")[..8]}";

    /// <summary>Cleanup that never hides the failure that stopped a lifecycle — the record may already be gone.</summary>
    private static async Task BestEffortAsync(Func<Task> delete)
    {
        try { await delete(); }
        catch (KeycloakException) { /* the assertion that stopped the lifecycle is the failure to report */ }
    }
}

/// <summary>Resource-owner-password-credentials token source for the master-realm bootstrap admin
/// (username/password against the built-in public `admin-cli` client — the same grant `kcadm.sh` uses).
/// Test-only: needed solely because realm creation/deletion requires master-realm privileges that no
/// realm's own service account can hold (see the note at step 8 in <see cref="E2ETests"/>).</summary>
internal sealed class MasterPasswordTokenSource : ITokenSource
{
    private const string Username = "admin";
    private const string Password = "admin"; // Testcontainers.Keycloak default bootstrap admin credentials

    private readonly HttpClient _http;
    private readonly string _tokenEndpoint;

    public MasterPasswordTokenSource(HttpClient http, string serverUrl)
    {
        _http = http;
        _tokenEndpoint = $"{serverUrl}/realms/master/protocol/openid-connect/token";
    }

    public async Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
    {
        var issuedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var form = new Dictionary<string, string>
        {
            ["grant_type"] = "password",
            ["client_id"] = "admin-cli",
            ["username"] = Username,
            ["password"] = Password,
        };
        using var resp = await _http.PostAsync(_tokenEndpoint, new FormUrlEncodedContent(form), ct).ConfigureAwait(false);
        resp.EnsureSuccessStatusCode();
        var json = await resp.Content.ReadFromJsonAsync<JsonElement>(cancellationToken: ct).ConfigureAwait(false);
        var accessToken = json.GetProperty("access_token").GetString()!;
        var expiresIn = json.TryGetProperty("expires_in", out var e) ? e.GetInt64() : 60L;
        return TokenSet.Create(accessToken, "Bearer", expiresIn, refreshToken: null, idToken: null, scope: null, issuedAt);
    }
}
