using System.Net.Http;
using Keycloak.AuthServices.Sdk.Admin.Models;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// X-01 — an admin facade request answered HTTP 401 hands the bearer it sent to the provider's
/// <see cref="ITokenInvalidator"/>; <see cref="ClientCredentialsTokenProvider"/> drops that token when it is still the one
/// cached, so the next facade call grants again. The 401 call fails as before and is not resent; <c>Raw</c> and the grant
/// itself never invalidate.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminTokenInvalidationTests : IDisposable
{
    private const string TokenPath = "/realms/r/protocol/openid-connect/token";
    private const string TokenA = "tok-A";
    private const string TokenB = "tok-B";

    private readonly WireMockServer _kc = WireMockServer.Start();

    public void Dispose() => _kc.Dispose();

    private void IssueToken(string token) =>
        _kc.Given(Request.Create().WithPath(TokenPath).UsingPost())
           .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
               .WithBody($$"""{"access_token":"{{token}}","token_type":"Bearer","expires_in":300}"""));

    /// <summary>Answers <paramref name="path"/> 401 for a request carrying <see cref="TokenA"/>, the success
    /// <paramref name="ok"/> for one carrying <see cref="TokenB"/>.</summary>
    private void Answer(string path, Func<IRequestBuilder, IRequestBuilder> method, Func<IResponseBuilder, IResponseBuilder> ok)
    {
        _kc.Given(method(Request.Create().WithPath(path)).WithHeader("Authorization", $"Bearer {TokenA}"))
           .RespondWith(Response.Create().WithStatusCode(401).WithHeader("Content-Type", "application/json")
               .WithBody("""{"error":"HTTP 401 Unauthorized"}"""));
        _kc.Given(method(Request.Create().WithPath(path)).WithHeader("Authorization", $"Bearer {TokenB}"))
           .RespondWith(ok(Response.Create()));
    }

    private int Grants => _kc.LogEntries.Count(e => e.RequestMessage?.Path == TokenPath);

    private IEnumerable<string?> AdminBearers(string path) => _kc.LogEntries
        .Where(e => e.RequestMessage?.Path == path)
        .Select(e => e.RequestMessage?.Headers?.TryGetValue("Authorization", out var v) == true ? v.FirstOrDefault() : null);

    private static Func<IResponseBuilder, IResponseBuilder> Json(int status, string body) =>
        r => r.WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body);

    private static Func<IResponseBuilder, IResponseBuilder> Created(string location) =>
        r => r.WithStatusCode(201).WithHeader("Location", location);

    private const string UserPath = "/admin/realms/r/users/u1";
    private const string UsersPath = "/admin/realms/r/users";
    private const string RolePath = "/admin/realms/r/roles/app-admin";
    private const string ClientsPath = "/admin/realms/r/clients";

    /// <summary>Every facade path a request leaves through: typed read, typed write, typed create, raw read, raw write and
    /// raw create.</summary>
    private static readonly (string Name, string Path, Func<IRequestBuilder, IRequestBuilder> Method, Func<IResponseBuilder, IResponseBuilder> Ok, Func<AdminClient, Task> Run)[] Calls =
    {
        ("typed get", UserPath, r => r.UsingGet(), Json(200, """{"id":"u1","username":"x"}"""), a => a.Users.GetAsync("u1")),
        ("typed write", UserPath, r => r.UsingPut(), Json(204, ""), a => a.Users.UpdateAsync("u1", new UserRepresentation { Username = "x" })),
        ("typed create", UsersPath, r => r.UsingPost(), Created("http://kc/admin/realms/r/users/u9"), a => a.Users.CreateAsync(new UserRepresentation { Username = "x" })),
        ("raw get", RolePath, r => r.UsingGet(), Json(200, """{"name":"app-admin"}"""), a => a.Roles.GetAsync("app-admin")),
        ("raw write", RolePath, r => r.UsingDelete(), Json(204, ""), a => a.Roles.DeleteAsync("app-admin")),
        ("raw create", ClientsPath, r => r.UsingPost(), Created("http://kc/admin/realms/r/clients/c9"), a => a.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc" })),
    };

    public static TheoryData<int> CallIndexes()
    {
        var data = new TheoryData<int>();
        for (var i = 0; i < Calls.Length; i++)
            data.Add(i);
        return data;
    }

    private KeycloakClient Client() =>
        KeycloakClient.Create(new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" });

    /// <summary>The error a call answered 401 fails with when the provider has no hook — the error every 401 must keep.</summary>
    private async Task<Exception> ControlErrorAsync(int call)
    {
        var (_, path, method, ok, run) = Calls[call];
        using var control = WireMockServer.Start();
        control.Given(Request.Create().WithPath(TokenPath).UsingPost())
           .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
               .WithBody($$"""{"access_token":"{{TokenA}}","token_type":"Bearer","expires_in":300}"""));
        control.Given(method(Request.Create().WithPath(path)))
           .RespondWith(Response.Create().WithStatusCode(401).WithHeader("Content-Type", "application/json")
               .WithBody("""{"error":"HTTP 401 Unauthorized"}"""));
        var cfg = new KeycloakConfig { ServerUrl = control.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        await using var admin = await AdminClient.CreateAsync(cfg, new FixedProvider(TokenA));
        return (await Record.ExceptionAsync(() => run(admin)))!;
    }

    // (a) (c) (d) — after a 401 the next facade call grants again and sends the new token; the 401 call's error is the one it
    // always was; nothing is resent.
    [Theory]
    [MemberData(nameof(CallIndexes))]
    public async Task Admin_401_invalidates_the_cached_token_and_the_next_call_grants_again(int call)
    {
        var (name, path, method, ok, run) = Calls[call];
        IssueToken(TokenA);
        Answer(path, method, ok);
        using var kc = Client();
        var admin = await kc.AdminAsync();
        Assert.Equal(1, Grants);

        var error = await Record.ExceptionAsync(() => run(admin));
        var control = await ControlErrorAsync(call);
        Assert.NotNull(error);
        Assert.Equal(control.GetType(), error!.GetType());
        Assert.Equal(control.Message, error.Message);
        Assert.Equal(new[] { $"Bearer {TokenA}" }, AdminBearers(path));     // (d) the 401 call sent once, not retried
        Assert.Equal(1, Grants);                                            // invalidation alone grants nothing

        IssueToken(TokenB);
        await run(admin);
        Assert.True(Grants == 2, $"{name}: grants {Grants}");
        Assert.Equal(new[] { $"Bearer {TokenA}", $"Bearer {TokenB}" }, AdminBearers(path));
    }

    // (b) — a 401 for a token that is no longer the cached one leaves the cache alone.
    [Fact]
    public async Task Admin_401_invalidates_only_the_token_still_cached()
    {
        var n = 0;
        var source = new DelegateSource(() => $"tok-{++n}");
        var p = new ClientCredentialsTokenProvider(source, skewSeconds: 0);
        Assert.Equal("tok-1", await p.GetAccessTokenAsync());

        p.Invalidate("tok-0");                 // a token refreshed away: the cache keeps tok-1
        Assert.Equal("tok-1", await p.GetAccessTokenAsync());
        Assert.Equal(1, n);

        p.Invalidate("tok-1");                 // the cached one: dropped, the next call grants
        Assert.Equal("tok-2", await p.GetAccessTokenAsync());
        Assert.Equal(2, n);

        p.Invalidate("TOK-2");                 // ordinal: another case is another token
        Assert.Equal("tok-2", await p.GetAccessTokenAsync());
        Assert.Equal(2, n);
    }

    [Fact]
    public void Admin_401_invalidates_nothing_on_an_empty_cache()
    {
        var p = new ClientCredentialsTokenProvider(new DelegateSource(() => "x"), skewSeconds: 0);
        p.Invalidate("x");                     // nothing cached: no-op, no throw
    }

    // The facade hands the provider the bearer as it went out — trimmed — not what the provider returned.
    [Fact]
    public async Task Admin_401_invalidates_with_the_trimmed_bearer_sent()
    {
        _kc.Given(Request.Create().WithPath(UserPath).UsingGet())
           .RespondWith(Response.Create().WithStatusCode(401));
        var provider = new RecordingProvider(" \t" + TokenA + "\r\n");
        var cfg = new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        await using var admin = await AdminClient.CreateAsync(cfg, provider);

        await Assert.ThrowsAnyAsync<KeycloakException>(() => admin.Users.GetAsync("u1"));
        Assert.Equal(new[] { TokenA }, provider.Invalidated);
    }

    // Only a 401: a 403 (or any other error) is not the server refusing the token.
    [Fact]
    public async Task Admin_401_invalidates_on_401_only()
    {
        _kc.Given(Request.Create().WithPath(UserPath).UsingGet())
           .RespondWith(Response.Create().WithStatusCode(403).WithHeader("Content-Type", "application/json").WithBody("""{"error":"forbidden"}"""));
        var provider = new RecordingProvider(TokenA);
        var cfg = new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        await using var admin = await AdminClient.CreateAsync(cfg, provider);

        await Assert.ThrowsAsync<KeycloakForbiddenException>(() => admin.Users.GetAsync("u1"));
        Assert.Empty(provider.Invalidated);
    }

    // Raw is the consumer's escape hatch: its 401 is its own and does not touch the provider's cache.
    [Fact]
    public async Task Admin_401_invalidates_nothing_through_raw()
    {
        _kc.Given(Request.Create().WithPath(UserPath).UsingGet())
           .RespondWith(Response.Create().WithStatusCode(401));
        var provider = new RecordingProvider(TokenA);
        var cfg = new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        await using var admin = await AdminClient.CreateAsync(cfg, provider);

        await Assert.ThrowsAnyAsync<Exception>(() => admin.Raw.GetUserAsync("r", "u1"));
        Assert.Empty(provider.Invalidated);
    }

    // A consumer hook that throws does not change the 401 call's error.
    [Fact]
    public async Task Admin_401_invalidates_and_a_throwing_hook_leaves_the_error_unchanged()
    {
        _kc.Given(Request.Create().WithPath(UserPath).UsingGet())
           .RespondWith(Response.Create().WithStatusCode(401).WithHeader("Content-Type", "application/json")
               .WithBody("""{"error":"HTTP 401 Unauthorized"}"""));
        var provider = new RecordingProvider(TokenA) { Throw = true };
        var cfg = new KeycloakConfig { ServerUrl = _kc.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" };
        await using var admin = await AdminClient.CreateAsync(cfg, provider);

        var error = await Record.ExceptionAsync(() => admin.Users.GetAsync("u1"));
        var control = await ControlErrorAsync(0);
        Assert.Equal(control.GetType(), error!.GetType());
        Assert.Equal(control.Message, error.Message);
        Assert.Equal(new[] { TokenA }, provider.Invalidated);
    }

    private sealed class FixedProvider(string token) : ITokenProvider
    {
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default) => Task.FromResult(token);
    }

    private sealed class RecordingProvider(string token) : ITokenProvider, ITokenInvalidator
    {
        public bool Throw { get; init; }
        public List<string> Invalidated { get; } = new();
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default) => Task.FromResult(token);

        public void Invalidate(string sent)
        {
            Invalidated.Add(sent);
            if (Throw)
                throw new InvalidOperationException("hook failed");
        }
    }

    private sealed class DelegateSource(Func<string> next) : ITokenSource
    {
        public Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default) =>
            Task.FromResult(TokenSet.Create(next(), "Bearer", 300, null, null, null, 0));
    }
}
