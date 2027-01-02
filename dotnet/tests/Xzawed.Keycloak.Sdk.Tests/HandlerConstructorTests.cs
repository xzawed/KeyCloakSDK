using System.Net;
using System.Text;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>The public constructors that take an <see cref="HttpMessageHandler"/> (registry
/// consumer-http-client-redirect-enforce): the SDK turns redirects off on the handler, whatever it was built with. The
/// obsolete constructors that take a finished <see cref="HttpClient"/> cannot — the control here.</summary>
public sealed class HandlerConstructorTests : IDisposable
{
    private const string Oidc = "/realms/r/protocol/openid-connect";
    private static readonly string[] Lanes = { "client-credentials", "refresh", "code", "introspect", "logout", "jwks" };

    private readonly WireMockServer _keycloak = WireMockServer.Start();
    private readonly WireMockServer _other = WireMockServer.Start();

    public HandlerConstructorTests() => _other.Given(Request.Create()).RespondWith(Response.Create().WithStatusCode(200)
        .WithHeader("Content-Type", "application/json")
        .WithBody("""{"access_token":"AT","token_type":"Bearer","expires_in":300,"active":true,"keys":[]}"""));

    public void Dispose()
    {
        _keycloak.Dispose();
        _other.Dispose();
    }

    public static TheoryData<string, int, string> Cells()
    {
        var cells = new TheoryData<string, int, string>();
        foreach (var lane in Lanes)
            foreach (var status in new[] { 301, 302, 303, 307, 308 })
                foreach (var handler in new[] { "sockets", "client", "wrapped" })
                    cells.Add(lane, status, handler);
        return cells;
    }

    [Theory]
    [MemberData(nameof(Cells))]
    public async Task A_redirect_is_never_followed(string lane, int status, string kind)
    {
        Redirect(status);
        using var handler = Handler(kind);

        await Assert.ThrowsAnyAsync<KeycloakException>(() => Call(lane, handler));

        Assert.NotEmpty(_keycloak.LogEntries);   // the refusal is the answer's, not the constructor's
        Assert.Empty(_other.LogEntries);
    }

    /// <summary>The control: the same handlers, inside a finished client, take every lane to the other origin.</summary>
    [Fact]
    public async Task A_finished_client_is_followed_in_every_lane()
    {
        Redirect(307);
        foreach (var lane in Lanes)
        {
            _other.ResetLogEntries();
            using var client = new HttpClient();
            try { await Call(lane, client); }
            catch (KeycloakException) { /* the answer there may be unusable; that it was asked for is the point */ }
            Assert.True(_other.LogEntries.Count > 0, $"{lane}: the probe cannot see a followed redirect");
        }
    }

    [Fact]
    public async Task A_used_handler_that_follows_redirects_is_refused_and_one_that_does_not_is_taken()
    {
        Redirect(307);
        foreach (var primary in new HttpMessageHandler[] { new SocketsHttpHandler(), new HttpClientHandler() })
        {
            using (primary)
            {
                using (var used = new HttpClient(primary, disposeHandler: false))
                    (await used.GetAsync(_keycloak.Url + "/x")).Dispose();
                foreach (var build in new Action[] { () => Auth(Config(), primary), () => Validator(primary) })
                {
                    var e = Assert.Throws<KeycloakConfigException>(build);
                    Assert.Equal("the http handler follows redirects and can no longer be changed; set AllowAutoRedirect = false before its first use", e.Message);
                }
            }
        }

        _other.ResetLogEntries();
        foreach (var off in new HttpMessageHandler[] { new SocketsHttpHandler { AllowAutoRedirect = false }, new HttpClientHandler { AllowAutoRedirect = false } })
        {
            using (off)
            {
                using (var used = new HttpClient(off, disposeHandler: false))
                    (await used.GetAsync(_keycloak.Url + "/x")).Dispose();
                // Built outside the assertions below: a refused handler is a KeycloakException too.
                var (auth, validator) = (Auth(Config(), off), Validator(off));
                await Assert.ThrowsAnyAsync<KeycloakException>(() => auth.RefreshAsync("fake-refresh"));
                await Assert.ThrowsAnyAsync<KeycloakException>(() => validator.ValidateAsync(Token));
            }
        }
        Assert.Empty(_other.LogEntries);
    }

    [Fact]
    public void A_handler_that_cannot_send_is_refused_at_construction()
    {
        using var open = new Wrapper();
        foreach (var build in new Action[] { () => Auth(Config(), open), () => Validator(open) })
            Assert.Equal("the http handler chain ends in a DelegatingHandler without an InnerHandler", Assert.Throws<KeycloakConfigException>(build).Message);
        Assert.Throws<ArgumentNullException>(() => Auth(Config(), null!));
        Assert.Throws<ArgumentNullException>(() => Validator(null!));
    }

    /// <summary>A refused config or algorithm list leaves the caller's handler as it was.</summary>
    [Fact]
    public void A_refused_config_leaves_the_handler_alone()
    {
        using var handler = new SocketsHttpHandler();
        Assert.Throws<KeycloakConfigException>(() => Auth(Config(readTimeoutMs: 0), handler));
        Assert.Throws<KeycloakConfigException>(() => new JwtValidator("https://kc.invalid/realms/r",
            new JwtValidatorOptions { Issuer = "i", Audiences = new[] { "c" }, AllowedAlgorithms = new[] { "none" } }, handler));
        Assert.True(handler.AllowAutoRedirect);
    }

    /// <summary>What a finished client brought itself, the SDK now sets as <c>KeycloakClient.Create</c> does: the read
    /// timeout, the 1 MiB cap on a token response and the User-Agent.</summary>
    [Fact]
    public async Task The_client_over_the_handler_has_the_settings_of_the_SDKs_own()
    {
        using var silent = new Stub(async ct =>
        {
            await Task.Delay(Timeout.Infinite, ct);
            return new HttpResponseMessage();
        });
        var started = DateTime.UtcNow;
        await Assert.ThrowsAsync<KeycloakTransportException>(() => Auth(Config(readTimeoutMs: 200), silent).ClientCredentialsTokenAsync());
        Assert.InRange(DateTime.UtcNow - started, TimeSpan.Zero, TimeSpan.FromSeconds(20));

        using var large = new Stub(_ => Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK)
        {
            Content = new StringContent("""{"access_token":"AT","token_type":"Bearer","expires_in":300}""" + new string(' ', AuthClient.MaxTokenResponseBytes), Encoding.UTF8, "application/json"),
        }));
        await Assert.ThrowsAsync<KeycloakTransportException>(() => Auth(Config(), large).ClientCredentialsTokenAsync());
        Assert.Equal(HttpTransport.UserAgent.ToString(), large.Seen!.Headers.UserAgent.ToString());

        using var jwks = new Stub(_ => Task.FromResult(new HttpResponseMessage(HttpStatusCode.NotFound)));
        await Assert.ThrowsAnyAsync<KeycloakException>(() => Validator(jwks).ValidateAsync(Token));
        Assert.Equal(HttpTransport.UserAgent.ToString(), jwks.Seen!.Headers.UserAgent.ToString());
        using var client = HttpTransport.ClientOver(jwks);   // as JwtValidator calls it
        Assert.Equal(TimeSpan.FromMilliseconds(new KeycloakConfig { ServerUrl = "https://kc.invalid", Realm = "r", ClientId = "c" }.ReadTimeoutMs), client.Timeout);
    }

    // ── the two ways in ──

    private Task Call(string lane, HttpMessageHandler handler) =>
        lane == "jwks" ? Validator(handler).ValidateAsync(Token) : Call(lane, Auth(Config(), handler));

    private Task Call(string lane, HttpClient client) =>
        lane == "jwks"
            ? new JwtValidator(Endpoints(Config()).Issuer, Options(), client).ValidateAsync(Token)
            : Call(lane, new AuthClient(Config(), Endpoints(Config()), NoKeys(), client));

    private static Task Call(string lane, AuthClient auth) => lane switch
    {
        "client-credentials" => auth.ClientCredentialsTokenAsync(),
        "refresh" => auth.RefreshAsync("fake-refresh"),
        "code" => auth.ExchangeCodeAsync("fake-code", "https://app.invalid/cb", new string('v', 43)),
        "introspect" => auth.IntrospectAsync("fake-token"),
        "logout" => auth.LogoutAsync("fake-refresh"),
        _ => throw new ArgumentOutOfRangeException(nameof(lane), lane, null),
    };

    private static AuthClient Auth(KeycloakConfig cfg, HttpMessageHandler handler) => new(cfg, Endpoints(cfg), NoKeys(), handler);
    private JwtValidator Validator(HttpMessageHandler handler) => new(Endpoints(Config()).Issuer, Options(), handler);
    private static JwtValidator NoKeys() => new(JwtValidator.BuildParameters("i", Options()));
    private static JwtValidatorOptions Options() => new() { Issuer = "i", Audiences = new[] { "c" } };
    private static OidcEndpoints Endpoints(KeycloakConfig cfg) => OidcEndpoints.For(cfg.ServerUrl, cfg.Realm);

    private KeycloakConfig Config(int readTimeoutMs = 30_000) => new()
    {
        ServerUrl = _keycloak.Url!,
        Realm = "r",
        ClientId = "c",
        ClientSecret = "fake-secret",
        ReadTimeoutMs = readTimeoutMs,
    };

    private void Redirect(int status) => _keycloak.Given(Request.Create())
        .RespondWith(Response.Create().WithStatusCode(status).WithHeader("Location", _other.Url + Oidc + "/landing"));

    private static HttpMessageHandler Handler(string kind) => kind switch
    {
        "sockets" => new SocketsHttpHandler(),
        "client" => new HttpClientHandler(),
        "wrapped" => new Wrapper { InnerHandler = new Wrapper { InnerHandler = new SocketsHttpHandler() } },
        _ => throw new ArgumentOutOfRangeException(nameof(kind), kind, null),
    };

    // A token with a kid, so the validator asks for the JWKS; it is never verified here.
    private static readonly string Token = $"{B64("""{"alg":"RS256","kid":"k","typ":"JWT"}""")}.{B64("""{"iss":"i"}""")}.{B64("sig")}";
    private static string B64(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s)).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    private sealed class Wrapper : DelegatingHandler
    {
    }

    private sealed class Stub(Func<CancellationToken, Task<HttpResponseMessage>> answer) : HttpMessageHandler
    {
        internal HttpRequestMessage? Seen { get; private set; }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Seen = request;
            return answer(cancellationToken);
        }
    }
}
