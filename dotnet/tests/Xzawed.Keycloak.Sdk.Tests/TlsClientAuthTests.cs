using System.Text;
using System.Text.Json;
using WireMock;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// Secretless client authentication and <see cref="ClientAuthentication.TlsClientAuth"/> (RFC 8705 §2). Measured on Keycloak
/// 26.6 (client authenticator <c>client-x509</c>): form <c>client_id</c> alone → 200; HTTP Basic <c>id:</c> (empty password) →
/// 400 on the grant and 401 on introspection. Duende's default <c>ClientCredentialStyle.AuthorizationHeader</c> sent exactly
/// that Basic <c>c:</c> whenever no secret was configured. So with no secret every request that names the client sends
/// <c>client_id</c> in the form and neither an <c>Authorization</c> header nor a <c>client_secret</c> field; with a secret the
/// placement is today's (Basic on grants and introspection, body on logout).
/// </summary>
[Trait("Category", "Unit")]
public sealed class TlsClientAuthTests : IDisposable
{
    private const string Oidc = "/realms/r/protocol/openid-connect";
    private const string Secret = "tls-canary-secret";
    private readonly WireMockServer _idp = WireMockServer.Start();

    public TlsClientAuthTests()
    {
        _idp.Given(Request.Create().WithPath($"{Oidc}/token").UsingPost())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBody("""{"access_token":"AT","token_type":"Bearer","expires_in":300,"refresh_token":"RT"}"""));
        _idp.Given(Request.Create().WithPath($"{Oidc}/token/introspect").UsingPost())
            .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                .WithBody("""{"active":true}"""));
        _idp.Given(Request.Create().WithPath($"{Oidc}/logout").UsingPost())
            .RespondWith(Response.Create().WithStatusCode(204));
    }

    public void Dispose() => _idp.Dispose();

    private KeycloakConfig Cfg(string? secret, ClientAuthentication? mode) => new()
    {
        ServerUrl = _idp.Urls[0],
        Realm = "r",
        ClientId = "c",
        ClientSecret = secret,
        ClientAuthentication = mode,
    };

    private static readonly string[] SiteNames =
    {
        "client_credentials", "authorization_code", "refresh_token", "introspection", "logout", "token_provider",
    };

    /// <summary>Every site that identifies the client.</summary>
    public static TheoryData<string> Sites => new(SiteNames);

    /// <summary>The sites plus the admin facade's own client-credentials grant — reachable without a secret only in
    /// tls_client_auth mode (default mode refuses it before any request).</summary>
    public static TheoryData<string> SitesWithAdmin => new(SiteNames.Append("admin_self_grant"));

    private static async Task RunAsync(KeycloakClient kc, string site)
    {
        switch (site)
        {
            case "client_credentials":
                Assert.Equal("AT", (await kc.Auth.ClientCredentialsTokenAsync()).AccessToken);
                break;
            case "authorization_code":
                Assert.Equal("AT", (await kc.Auth.ExchangeCodeAsync("the-code", "https://app.example/cb", "the-verifier")).AccessToken);
                break;
            case "refresh_token":
                Assert.Equal("AT", (await kc.Auth.RefreshAsync("RT")).AccessToken);
                break;
            case "introspection":
                Assert.True((await kc.Auth.IntrospectAsync("AT")).Active);
                break;
            case "logout":
                await kc.Auth.LogoutAsync("RT");
                break;
            case "token_provider":
                Assert.Equal("AT", await new ClientCredentialsTokenProvider(kc.Auth).GetAccessTokenAsync());
                break;
            case "admin_self_grant":
                await using (var admin = await kc.AdminAsync())
                    Assert.NotNull(admin);
                break;
            default:
                throw new ArgumentOutOfRangeException(nameof(site), site, null);
        }
    }

    private static string PathOf(string site) => site switch
    {
        "introspection" => $"{Oidc}/token/introspect",
        "logout" => $"{Oidc}/logout",
        _ => $"{Oidc}/token",
    };

    private IRequestMessage SentTo(string path) =>
        Assert.Single(_idp.LogEntries, e => e.RequestMessage?.Path == path).RequestMessage!;

    /// <summary>The form as sent: every key once per occurrence, values URL-decoded.</summary>
    private static List<KeyValuePair<string, string>> Form(IRequestMessage m) =>
        (m.Body ?? "").Split('&', StringSplitOptions.RemoveEmptyEntries)
            .Select(p => p.Split('=', 2))
            .Select(kv => new KeyValuePair<string, string>(
                Uri.UnescapeDataString(kv[0].Replace('+', ' ')),
                kv.Length > 1 ? Uri.UnescapeDataString(kv[1].Replace('+', ' ')) : ""))
            .ToList();

    private static bool HasAuthorization(IRequestMessage m) =>
        m.Headers is { } h && h.Keys.Any(k => k.Equals("Authorization", StringComparison.OrdinalIgnoreCase));

    private static void AssertSecretlessShape(IRequestMessage m)
    {
        var form = Form(m);
        Assert.Equal(new[] { "c" }, form.Where(kv => kv.Key == "client_id").Select(kv => kv.Value));
        Assert.DoesNotContain(form, kv => kv.Key == "client_secret");
        Assert.False(HasAuthorization(m), "an Authorization header was sent: " + string.Join(", ", m.Headers?.Keys ?? Array.Empty<string>()));
    }

    // (a) default mode, no secret — client_id in the form, no client_secret key at all, no Authorization header.
    [Theory]
    [MemberData(nameof(Sites))]
    public async Task Secretless_default_mode_sends_client_id_in_the_form_only(string site)
    {
        await using var kc = KeycloakClient.Create(Cfg(null, null));
        await RunAsync(kc, site);
        AssertSecretlessShape(SentTo(PathOf(site)));
    }

    // (b) tls_client_auth mode — the same shape, on the admin facade's own grant too.
    [Theory]
    [MemberData(nameof(SitesWithAdmin))]
    public async Task TlsClientAuth_mode_sends_client_id_in_the_form_only(string site)
    {
        await using var kc = KeycloakClient.Create(Cfg(null, ClientAuthentication.TlsClientAuth));
        await RunAsync(kc, site);
        AssertSecretlessShape(SentTo(PathOf(site)));
    }

    // Control — with a secret the placement is today's: HTTP Basic on the grants and introspection (no client_secret field),
    // the body on logout (no Authorization header).
    [Theory]
    [MemberData(nameof(SitesWithAdmin))]
    public async Task Secretless_control_with_a_secret_keeps_todays_placement(string site)
    {
        await using var kc = KeycloakClient.Create(Cfg(Secret, null));
        await RunAsync(kc, site);
        var m = SentTo(PathOf(site));
        var form = Form(m);
        if (site == "logout")
        {
            Assert.Equal(new[] { Secret }, form.Where(kv => kv.Key == "client_secret").Select(kv => kv.Value));
            Assert.Equal(new[] { "c" }, form.Where(kv => kv.Key == "client_id").Select(kv => kv.Value));
            Assert.False(HasAuthorization(m));
            return;
        }
        var basic = "Basic " + Convert.ToBase64String(Encoding.UTF8.GetBytes($"c:{Secret}"));
        Assert.True(m.Headers!.TryGetValue("Authorization", out var auth));
        Assert.Equal(new[] { basic }, auth!.ToArray());
        Assert.DoesNotContain(form, kv => kv.Key == "client_secret");
    }

    // B2 — the admin facade's "secret required" refusal does not fire in tls_client_auth mode, and still does in default mode.
    [Fact]
    public async Task TlsClientAuth_admin_facade_builds_without_a_secret_default_mode_still_refuses()
    {
        await using (var tls = KeycloakClient.Create(Cfg(null, ClientAuthentication.TlsClientAuth)))
        await using (var admin = await tls.AdminAsync())
            Assert.NotNull(admin);

        await using var plain = KeycloakClient.Create(Cfg(null, null));
        var ex = await Assert.ThrowsAsync<KeycloakConfigException>(() => plain.AdminAsync());
        Assert.Equal("clientSecret is required to use the admin client.", ex.Message);
    }

    // B3 — a secret with tls_client_auth is a configuration error, wherever the config is checked; the value is never quoted.
    [Fact]
    public async Task TlsClientAuth_with_a_secret_is_a_config_error_without_the_value()
    {
        const string want = "ClientSecret must not be set when client authentication is tls_client_auth";
        var cfg = Cfg(Secret, ClientAuthentication.TlsClientAuth);
        var errors = new Exception[]
        {
            Assert.Throws<KeycloakConfigException>(() => cfg.Normalized()),
            Assert.Throws<KeycloakConfigException>(() => KeycloakClient.Create(cfg)),
            await Assert.ThrowsAsync<KeycloakConfigException>(() => Xzawed.Keycloak.Admin.AdminClient.CreateAsync(cfg, new FixedToken())),
        };
        foreach (var ex in errors)
        {
            Assert.Equal(want, ex.Message);
            Assert.DoesNotContain(Secret, ex.ToString(), StringComparison.Ordinal);
            Assert.Null(ex.InnerException);
        }
        // An empty secret is still a configured one — the shape it would send (Basic "c:" / client_secret=) is the one refused.
        Assert.Equal(want, Assert.Throws<KeycloakConfigException>(() => (cfg with { ClientSecret = "" }).Normalized()).Message);
        Assert.Empty(_idp.LogEntries);
    }

    // B4 — no TLS client certificate configured in the SDK is allowed (a mesh or proxy may present it).
    [Fact]
    public void TlsClientAuth_without_a_client_certificate_is_allowed()
    {
        var cfg = Cfg(null, ClientAuthentication.TlsClientAuth).Normalized();
        Assert.Null(cfg.ClientCertificates);
        Assert.Same(ClientAuthentication.TlsClientAuth, cfg.ClientAuthentication);
        using var kc = KeycloakClient.Create(cfg);
        Assert.NotNull(kc.Auth);
    }

    [Fact]
    public void TlsClientAuth_method_is_the_rfc8705_name()
    {
        Assert.Equal("tls_client_auth", ClientAuthentication.TlsClientAuth.Method);
        Assert.Same(ClientAuthentication.TlsClientAuth, ClientAuthentication.TlsClientAuth);
        Assert.Equal("tls_client_auth", ClientAuthentication.TlsClientAuth.ToString());
        Assert.Null(Cfg(null, null).ClientAuthentication);
    }

    // B5 — ToString and the JSON converter show the mode next to the other non-secret fields.
    [Fact]
    public void TlsClientAuth_config_dump_shows_the_mode()
    {
        var tls = Cfg(null, ClientAuthentication.TlsClientAuth);
        Assert.Contains("ClientAuthentication = tls_client_auth", tls.ToString(), StringComparison.Ordinal);
        Assert.Contains("ClientAuthentication = (default)", Cfg(null, null).ToString(), StringComparison.Ordinal);

        using var doc = JsonDocument.Parse(JsonSerializer.Serialize(tls));
        Assert.Equal("tls_client_auth", doc.RootElement.GetProperty("clientAuthentication").GetString());
        using var plain = JsonDocument.Parse(JsonSerializer.Serialize(Cfg(Secret, null)));
        Assert.Equal(JsonValueKind.Null, plain.RootElement.GetProperty("clientAuthentication").ValueKind);
    }

    private sealed class FixedToken : ITokenProvider
    {
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default) => Task.FromResult("t");
    }
}
