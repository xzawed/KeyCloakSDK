using System.Text;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>SDK 가 만든 두 HttpClient 의 모든 요청이 <c>keycloak-sdk-dotnet/&lt;판&gt;</c> 하나를 싣는다 — .NET 의 기본은 머리 없음이다.</summary>
[Trait("Category", "Unit")]
public sealed class UserAgentTests
{
    private static string B64(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s)).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    [Fact]
    public async Task Every_lane_sends_the_sdk_user_agent()
    {
        using var idp = WireMockServer.Start();
        const string oidc = "/realms/r/protocol/openid-connect";
        void Answer(string path, int status, string body) => idp.Given(Request.Create().WithPath(path))
            .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body));
        Answer($"{oidc}/token", 200, """{"access_token":"AT","token_type":"Bearer","expires_in":300}""");
        Answer($"{oidc}/token/introspect", 200, """{"active":false}""");
        Answer($"{oidc}/logout", 204, "");
        Answer($"{oidc}/certs", 200, """{"keys":[]}""");
        Answer("/admin/realms/r/users/u1", 200, """{"id":"u1"}""");
        Answer("/admin/realms/r/roles/x", 200, """{"name":"x"}""");
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url!, Realm = "r", ClientId = "c", ClientSecret = "s" });

        await kc.Auth.ClientCredentialsTokenAsync();
        await kc.Auth.IntrospectAsync("t");
        await kc.Auth.LogoutAsync("rt");
        await Assert.ThrowsAnyAsync<KeycloakException>(() =>
            kc.Auth.ValidateAsync($"{B64("""{"alg":"RS256","kid":"k1"}""")}.{B64("""{"sub":"u"}""")}.c2ln"));
        var admin = await kc.AdminAsync();
        await admin.Users.GetAsync("u1");   // typed client
        await admin.Roles.GetAsync("x");    // raw REST

        var sent = idp.LogEntries.Select(e => (Lane: e.RequestMessage!.Path.Split('/')[^1],
            Agent: e.RequestMessage.Headers!.TryGetValue("User-Agent", out var v) ? string.Join("|", v) : "<none>")).ToArray();
        Assert.Equal(new[] { "certs", "introspect", "logout", "token", "u1", "x" }, sent.Select(s => s.Lane).Distinct().Order());
        Assert.Equal(2, sent.Count(s => s.Lane == "token"));   // auth 의 그랜트 · admin 의 그랜트
        Assert.All(sent, s => Assert.Equal(HttpTransport.UserAgent.ToString(), s.Agent));
        Assert.Matches(@"^keycloak-sdk-dotnet/[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$", HttpTransport.UserAgent.ToString());
    }
}
