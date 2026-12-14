using System.Threading;
using System.Threading.Tasks;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>The public injected path <see cref="AdminClient.CreateAsync"/> takes a <see cref="KeycloakConfig"/> straight from
/// the consumer, so it must hold the config to the rules <see cref="KeycloakConfig.Normalized"/> holds the facade to.
/// Measured before (net8 · net10): Realm ".." built an admin client whose users get went out as <c>GET /admin/users/u1</c>
/// (the dot segment folded the realm away), and ServerUrl "ftp://kc.example" built one whose first call leaked a raw
/// <c>System.NotSupportedException</c>. ClientId is not required on this path: nothing on it reads ClientId — the injected
/// <see cref="ITokenProvider"/> authenticates (the Go injected path does not require it either).</summary>
public class AdminCreateConfigTests
{
    private sealed class CountingToken : ITokenProvider
    {
        public int Calls;
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default)
        {
            Interlocked.Increment(ref Calls);
            return Task.FromResult("test-token");
        }
    }

    private static KeycloakConfig Config(string serverUrl = "http://kc.example.com", string realm = "r", string clientId = "c") =>
        new() { ServerUrl = serverUrl, Realm = realm, ClientId = clientId, ClientSecret = "s" };

    [Theory]
    [InlineData(".")]
    [InlineData("..")]
    public async Task ConfigRealmDotSegmentIsRefusedByAdminCreate(string realm)
    {
        var token = new CountingToken();
        var ex = await Assert.ThrowsAsync<KeycloakConfigException>(() => AdminClient.CreateAsync(Config(realm: realm), token));
        Assert.Equal("Realm cannot be \".\" or \"..\"", ex.Message);
        Assert.Equal(0, token.Calls);   // refused before the warm-up token fetch
    }

    [Theory]
    [MemberData(nameof(ConfigTests.ServerUrlVectors), MemberType = typeof(ConfigTests))]
    public async Task ConfigServerUrlVectorsThroughAdminCreate(bool accept, string serverUrl)
    {
        var token = new CountingToken();
        if (accept)
        {
            await using var admin = await AdminClient.CreateAsync(Config(serverUrl), token);
            Assert.Equal(1, token.Calls);
            return;
        }
        var ex = await Assert.ThrowsAsync<KeycloakConfigException>(() => AdminClient.CreateAsync(Config(serverUrl), token));
        Assert.StartsWith("ServerUrl must be an absolute http(s) URL: ", ex.Message, StringComparison.Ordinal);
        Assert.DoesNotContain(serverUrl, ex.Message, StringComparison.Ordinal);
        Assert.Null(ex.InnerException);
        Assert.Equal(0, token.Calls);
    }

    [Theory]
    [MemberData(nameof(ConfigTests.ServerUrlRefusalReasons), MemberType = typeof(ConfigTests))]
    public async Task ConfigServerUrlRefusalReasonThroughAdminCreate(string serverUrl, string reason)
    {
        var token = new CountingToken();
        var ex = await Assert.ThrowsAsync<KeycloakConfigException>(() => AdminClient.CreateAsync(Config(serverUrl), token));
        Assert.Equal($"ServerUrl must be an absolute http(s) URL: {reason}", ex.Message);
        Assert.Equal(0, token.Calls);
    }

    // The injected path derives its base address from the canonical ServerUrl — the string it hands to Uri (OriginalString)
    // is the canonical one, host case kept.
    [Theory]
    [MemberData(nameof(ConfigTests.ServerUrlCanonicalVectors), MemberType = typeof(ConfigTests))]
    public async Task ConfigServerUrlCanonicalThroughAdminCreate(string serverUrl, string issuer)
    {
        await using var admin = await AdminClient.CreateAsync(Config(serverUrl), new CountingToken());
        Assert.Equal(issuer[..^"realms/r".Length], admin.BaseAddress.OriginalString);
    }

    // The client the path builds uses the normalized copy: trailing slashes go, the realm segment stays in the path.
    [Fact]
    public async Task ConfigServerUrlNormalizedCopyIsWhatAdminCreateUses()
    {
        using var mock = WireMockServer.Start();
        mock.Given(Request.Create().WithPath("/admin/realms/r/roles/x").UsingGet())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBodyAsJson(new { name = "x" }));
        await using var admin = await AdminClient.CreateAsync(Config(mock.Urls[0] + "///"), new CountingToken());
        Assert.Equal("x", (await admin.Roles.GetAsync("x")).Name);
    }

    // Pins the choice above: a blank ClientId does not fail the injected path (the facade path still requires it).
    [Theory]
    [InlineData("")]
    [InlineData("  ")]
    public async Task AdminCreate_does_not_require_client_id(string clientId)
    {
        await using var admin = await AdminClient.CreateAsync(Config(clientId: clientId), new CountingToken());
        Assert.Equal("r", admin.Realm);
        Assert.Throws<KeycloakConfigException>(() => Config(clientId: clientId).Normalized());
    }
}
