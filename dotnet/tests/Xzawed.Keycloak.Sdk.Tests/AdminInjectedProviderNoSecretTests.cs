using System.Threading;
using System.Threading.Tasks;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>The injected path <see cref="AdminClient.CreateAsync"/> authenticates with the <see cref="ITokenProvider"/> it is
/// given and never reads <see cref="KeycloakConfig.ClientSecret"/>, so a config without one builds an admin client there (Go's
/// <c>NewAdminClient</c> is the reference). Measured before (net8 · net10): it threw <see cref="KeycloakConfigException"/>
/// "clientSecret is required for the admin client (client-credentials)." before the warm-up. The facade
/// (<see cref="KeycloakClient.AdminAsync"/>) builds its own client-credentials provider from the secret, so it still requires
/// one.</summary>
public class AdminInjectedProviderNoSecretTests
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

    [Fact]
    public async Task AdminInjectedProviderNoSecret_builds_and_calls_with_the_injected_token()
    {
        using var mock = WireMockServer.Start();
        mock.Given(Request.Create().WithPath("/admin/realms/r/roles/x").UsingGet().WithHeader("Authorization", "Bearer test-token"))
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBodyAsJson(new { name = "x" }));
        var cfg = new KeycloakConfig { ServerUrl = mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = null };
        var token = new CountingToken();

        await using var admin = await AdminClient.CreateAsync(cfg, token);

        Assert.Equal(1, token.Calls);   // the warm-up ran on the injected provider
        Assert.Equal("x", (await admin.Roles.GetAsync("x")).Name);
    }

    // Control: the facade still refuses a config without a secret — it is the one path that turns the secret into a token.
    [Fact]
    public async Task AdminInjectedProviderNoSecret_facade_still_requires_the_secret()
    {
        var cfg = new KeycloakConfig { ServerUrl = "http://kc.example.com", Realm = "r", ClientId = "c", ClientSecret = null };
        await using var kc = KeycloakClient.Create(cfg);
        var ex = await Assert.ThrowsAsync<KeycloakConfigException>(() => kc.AdminAsync());
        Assert.Equal("clientSecret is required to use the admin client.", ex.Message);
    }
}
