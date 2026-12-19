#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// A validation that fails because the JWKS fetch failed says so: <see cref="KeycloakTokenValidationException"/>
/// (type unchanged) with the message <see cref="FetchFailed"/> and the fetch failure as its inner exception — a read timeout
/// (J1), an HTTP status (J2), a body that is not JSON (J3), a refused connection (J4). Inside the failure backoff, where no
/// request is made, the inner exception is the backoff's own refusal.
/// </summary>
/// <remarks>
/// <para>Measured before the fix (2026-12-04, cold cache, fresh validator, kid <c>k1</c>): all four ended with the same chain,
/// <c>KeycloakTokenValidationException</c> ← <c>SecurityTokenSignatureKeyNotFoundException</c> "IDX10500: Signature
/// validation failed. No security keys were provided to validate the signature." — IdentityModel's handler swallows the
/// configuration failure and validates with no keys, so the four could not be told apart.</para>
/// <para>Only IDX10500 — no keys at all — is the fetch's failure. A wrong signature against fetched keys (J0, IDX10511) keeps
/// its chain even when a refetch it asked for failed, and IDX10500 with no failed fetch keeps today's chain.</para>
/// <para>The IdP is an in-process handler except in J4, which needs a real refused socket. The SDK's clock seam drives the
/// failure backoff and stands still unless a test moves it.</para>
/// </remarks>
[Trait("Category", "Unit")]
public sealed class JwksFetchFailureSurfaceTests : IDisposable
{
    /// <summary>What the JWKS endpoint answers. A discovery document is served too, and never asked for.</summary>
    public enum Jwks
    {
        Ok,
        /// <summary>Never answers: the client's timeout ends the fetch.</summary>
        Silent,
        Status503,
        /// <summary>A 200 whose body is not JSON — and is a canary the error must not print.</summary>
        NotJson,
    }

    private const string Issuer = "http://idp.test/realms/r";
    private const string FetchFailed = "JWKS fetch failed; no signing keys to validate the token";
    private const string Canary = "nXq7canaryZk";
    private readonly RsaSecurityKey _k1 = new(RSA.Create(2048)) { KeyId = "k1" };
    private readonly RSA _other = RSA.Create(2048);
    private readonly Idp _idp;
    private readonly HttpClient _http;
    private readonly FakeClock _clock = new();

    public JwksFetchFailureSurfaceTests()
    {
        _idp = new Idp(KeySet(_k1));
        _http = new HttpClient(_idp) { Timeout = TimeSpan.FromMilliseconds(500) };
    }

    public void Dispose()
    {
        _http.Dispose();
        _k1.Rsa?.Dispose();
        _other.Dispose();
    }

    /// <summary>J1–J3: the fetch's own failure is the inner exception, under the fixed message, type unchanged.</summary>
    [Theory]
    [InlineData(Jwks.Silent)]
    [InlineData(Jwks.Status503)]
    [InlineData(Jwks.NotJson)]
    public async Task J1_J3_the_failed_JWKS_fetch_is_the_cause(Jwks mode)
    {
        _idp.Mode = mode;
        var v = Validator(Issuer, _http);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, Issuer)));

        Assert.Equal(FetchFailed, refused.Message);
        var chain = Chain(refused.InnerException).ToList();
        switch (mode)
        {
            case Jwks.Silent: // J1
                Assert.Contains(chain, e => e is TimeoutException);
                break;
            case Jwks.Status503: // J2
                Assert.Contains(chain, e => e.Message.Contains("503", StringComparison.Ordinal));
                break;
            default: // J3
                Assert.Contains(chain, e => e is JsonException);
                Assert.DoesNotContain(Canary, refused.ToString(), StringComparison.Ordinal);
                break;
        }
        Assert.Equal((0, 1), (_idp.Discovery, _idp.Certs)); // the fetch did reach the JWKS
    }

    /// <summary>J4: nothing listens — the refused (on Windows a loopback refusal can surface as a connect timeout) connection
    /// is the cause. Built on the facade's own transport handler, as <c>KeycloakClient.Create</c> builds it.</summary>
    [Fact]
    public async Task J4_a_refused_connection_is_the_cause()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        listener.Stop();
        var cfg = new KeycloakConfig { ServerUrl = $"http://127.0.0.1:{port}", Realm = "r", ClientId = "c", ConnectTimeoutMs = 1000 };
        using var http = new HttpClient(HttpTransport.CreateHandler(cfg)) { Timeout = TimeSpan.FromSeconds(5) };
        var issuer = $"http://127.0.0.1:{port}/realms/r";
        var v = Validator(issuer, http);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, issuer)));

        Assert.Equal(FetchFailed, refused.Message);
        Assert.Contains(Chain(refused.InnerException), e => e is HttpRequestException or SocketException or TimeoutException);
    }

    /// <summary>The id_token path shares the key store, and so the cause.</summary>
    [Fact]
    public async Task The_id_token_path_names_the_failed_fetch_too()
    {
        _idp.Mode = Jwks.Status503;
        var v = Validator(Issuer, _http);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(
            () => v.ValidateForAudienceAsync(Token(_k1, Issuer, typ: "ID"), "c"));

        Assert.Equal(FetchFailed, refused.Message);
        Assert.Contains(Chain(refused.InnerException), e => e.Message.Contains("503", StringComparison.Ordinal));
    }

    /// <summary>Inside the failure backoff nothing reaches the IdP, and the cause is the backoff's refusal — the SDK's
    /// <see cref="KeycloakTransportException"/>, attached as it is.</summary>
    [Fact]
    public async Task Inside_the_backoff_window_the_cause_is_the_refusal_and_the_IdP_is_not_asked()
    {
        _idp.Mode = Jwks.Status503;
        var v = Validator(Issuer, _http);
        var first = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, Issuer)));
        Assert.IsType<IOException>(first.InnerException);
        Assert.Equal((0, 1), (_idp.Discovery, _idp.Certs));

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, Issuer)));

        Assert.Equal(FetchFailed, refused.Message);
        var backoff = Assert.IsType<KeycloakTransportException>(refused.InnerException);
        Assert.Contains("backing off after 1 consecutive failures", backoff.Message, StringComparison.Ordinal);
        Assert.Equal((0, 1), (_idp.Discovery, _idp.Certs));
    }

    /// <summary>A fetch fails, then one succeeds: the valid token validates, and the next failure — a wrong signature, J0's —
    /// keeps its own chain, not the failure that was.</summary>
    [Fact]
    public async Task After_a_failed_fetch_a_successful_one_clears_it()
    {
        _idp.Mode = Jwks.Status503;
        var v = Validator(Issuer, _http);
        var failed = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, Issuer)));
        Assert.Equal(FetchFailed, failed.Message);
        Assert.Same(failed.InnerException, v.FetchFailure.Value);

        _idp.Mode = Jwks.Ok;
        _clock.Advance(TimeSpan.FromSeconds(1)); // past the first window (0.2 s × jitter 1.0)
        Assert.Equal("u1", (await v.ValidateAsync(Token(_k1, Issuer))).Subject);
        Assert.Equal((0, 2), (_idp.Discovery, _idp.Certs));
        Assert.Null(v.FetchFailure.Value); // the store is cleared by the successful fetch

        var forged = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Forged(Issuer)));
        Assert.StartsWith("IDX10511:", forged.Message, StringComparison.Ordinal);
        Assert.IsType<SecurityTokenInvalidSignatureException>(forged.InnerException);
    }

    /// <summary>A fetch its own caller cancelled did not fail: its <see cref="OperationCanceledException"/> is not remembered,
    /// so no later validation names it as the cause. Measured at the retriever every fetch passes through — the only place a
    /// caller's token reaches (the SDK's own fetches all run on <see cref="CancellationToken.None"/>; next test).</summary>
    [Fact]
    public async Task A_fetch_its_own_caller_cancelled_is_not_remembered()
    {
        _idp.Mode = Jwks.Silent;
        using var http = new HttpClient(_idp) { Timeout = TimeSpan.FromSeconds(10) }; // only the caller ends this fetch
        var store = new LastFetchFailure();
        var retriever = new BackoffConfigurationRetriever(
            new AssembledJwksConfigurationRetriever(Issuer),
            new Microsoft.IdentityModel.Protocols.OpenIdConnect.Configuration.OpenIdConnectConfigurationValidator { MinimumNumberOfKeys = 1 },
            _clock.Read,
            () => 1.0,
            last: store);
        using var cts = new CancellationTokenSource();

        var fetch = retriever.GetConfigurationAsync(
            OidcEndpoints.FromIssuer(Issuer).Jwks, new BoundedDocumentRetriever(http, requireHttps: false), cts.Token);
        await WaitUntilAsync(() => _idp.Certs == 1);
        cts.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => fetch);
        Assert.Null(store.Value);
    }

    /// <summary>A caller cancelling <see cref="JwtValidator.ValidateAsync"/> stops waiting; the fetch it started is not
    /// cancelled with it — it runs on to the client's own timeout, and that timeout (J1's failure) is what is remembered,
    /// never the caller's cancellation.</summary>
    [Fact]
    public async Task A_validation_its_caller_cancelled_leaves_the_fetch_to_end_on_its_own()
    {
        _idp.Mode = Jwks.Silent;
        var v = Validator(Issuer, _http);
        using var cts = new CancellationTokenSource();

        var call = v.ValidateAsync(Token(_k1, Issuer), cts.Token);
        await WaitUntilAsync(() => _idp.Certs == 1);
        cts.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => call);
        await WaitUntilAsync(() => v.FetchFailure.Value is not null);
        var remembered = v.FetchFailure.Value!;
        Assert.Contains(Chain(remembered), e => e is TimeoutException);
    }

    /// <summary>J0 control: the keys were fetched and the signature is wrong — IDX10511, chain unchanged.</summary>
    [Fact]
    public async Task J0_control_a_wrong_signature_against_fetched_keys_keeps_its_chain()
    {
        var v = Validator(Issuer, _http);

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Forged(Issuer)));

        Assert.StartsWith("IDX10511:", refused.Message, StringComparison.Ordinal);
        Assert.IsType<SecurityTokenInvalidSignatureException>(refused.InnerException);
    }

    /// <summary>Control: a failed fetch alone is not enough. The cached keys answer, the refetch a wrong signature asks for
    /// fails — and the validation still fails on the signature, IDX10511, chain unchanged.</summary>
    [Fact]
    public async Task Control_a_failed_refetch_behind_a_wrong_signature_keeps_its_chain()
    {
        var v = Validator(Issuer, _http);
        Assert.Equal("u1", (await v.ValidateAsync(Token(_k1, Issuer))).Subject);
        _idp.Mode = Jwks.Status503;

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Forged(Issuer)));

        Assert.Equal((0, 2), (_idp.Discovery, _idp.Certs)); // the refetch ran, in the call, and failed
        Assert.IsType<IOException>(v.FetchFailure.Value); // a failed fetch is remembered — and still not the cause
        Assert.StartsWith("IDX10511:", refused.Message, StringComparison.Ordinal);
        Assert.IsType<SecurityTokenInvalidSignatureException>(refused.InnerException);
    }

    /// <summary>Control: IDX10500 with no failed fetch — a validator with no key source — keeps today's chain.</summary>
    [Fact]
    public async Task Control_IDX10500_without_a_failed_fetch_keeps_its_chain()
    {
        var v = new JwtValidator(JwtValidator.BuildParameters(Issuer, new JwtValidatorOptions { Issuer = Issuer, Audiences = new[] { "c" } }));

        var refused = await Assert.ThrowsAsync<KeycloakTokenValidationException>(() => v.ValidateAsync(Token(_k1, Issuer)));

        Assert.StartsWith("IDX10500:", refused.Message, StringComparison.Ordinal);
        Assert.IsType<SecurityTokenSignatureKeyNotFoundException>(refused.InnerException);
    }

    private JwtValidator Validator(string issuer, HttpClient http) =>
        new(issuer, new JwtValidatorOptions { Issuer = issuer, Audiences = new[] { "c" } }, http, _clock.Read, () => 1.0);

    private static string Token(RsaSecurityKey key, string issuer, string typ = "Bearer") =>
        new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false }.CreateToken(
            $$"""{"iss":"{{issuer}}","sub":"u1","aud":"c","azp":"c","typ":"{{typ}}","exp":{{DateTimeOffset.UtcNow.ToUnixTimeSeconds() + 300}}}""",
            new SigningCredentials(key, SecurityAlgorithms.RsaSha256));

    /// <summary>J0's token: the published kid, signed by another key.</summary>
    private string Forged(string issuer) => Token(new RsaSecurityKey(_other) { KeyId = "k1" }, issuer);

    private static async Task WaitUntilAsync(Func<bool> done)
    {
        var deadline = DateTime.UtcNow + TimeSpan.FromSeconds(10);
        while (!done())
        {
            Assert.True(DateTime.UtcNow < deadline, "the awaited state never came");
            await Task.Delay(10);
        }
    }

    private static IEnumerable<Exception> Chain(Exception? e)
    {
        for (var x = e; x is not null; x = x.InnerException)
            yield return x;
    }

    private static string KeySet(RsaSecurityKey key)
    {
        var p = key.Rsa!.ExportParameters(false);
        return $$"""{"keys":[{"kty":"RSA","kid":"{{key.KeyId}}","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}""";
    }

    /// <summary>The SDK's clock seam. Read from more than one thread, so it is kept in one atomic word.</summary>
    private sealed class FakeClock
    {
        private long _ticks = new DateTimeOffset(2026, 12, 4, 12, 0, 0, TimeSpan.Zero).UtcTicks;

        public DateTimeOffset Read() => new(Interlocked.Read(ref _ticks), TimeSpan.Zero);

        public void Advance(TimeSpan by) => Interlocked.Add(ref _ticks, by.Ticks);
    }

    /// <summary>The IdP, in process: discovery always answers (and is counted, to show it is never asked); the JWKS answers
    /// as <see cref="Mode"/> says.</summary>
    private sealed class Idp(string jwks) : HttpMessageHandler
    {
        private int _discovery;
        private int _certs;
        private volatile Jwks _mode = Jwks.Ok;

        public int Discovery => Volatile.Read(ref _discovery);

        public int Certs => Volatile.Read(ref _certs);

        public Jwks Mode
        {
            set => _mode = value;
        }

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            if (request.RequestUri!.AbsolutePath.EndsWith("/.well-known/openid-configuration", StringComparison.Ordinal))
            {
                Interlocked.Increment(ref _discovery);
                return Json(HttpStatusCode.OK, $$"""{"issuer":"{{Issuer}}","jwks_uri":"{{Issuer}}/protocol/openid-connect/certs"}""");
            }

            Interlocked.Increment(ref _certs);
            switch (_mode)
            {
                case Jwks.Silent:
                    await Task.Delay(Timeout.Infinite, cancellationToken);
                    throw new InvalidOperationException("unreachable");
                case Jwks.Status503:
                    return Json(HttpStatusCode.ServiceUnavailable, """{"error":"temporarily_unavailable"}""");
                case Jwks.NotJson:
                    return Json(HttpStatusCode.OK, Canary);
                default:
                    return Json(HttpStatusCode.OK, jwks);
            }
        }

        private static HttpResponseMessage Json(HttpStatusCode status, string body) =>
            new(status) { Content = new StringContent(body, Encoding.UTF8, "application/json") };
    }
}
