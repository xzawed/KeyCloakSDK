using System.Linq;
using System.Security.Cryptography;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>The JWKS minimum refetch interval is a facade setting, <see cref="KeycloakConfig.JwksMinRefetchSeconds"/>, as in
/// the other eight SDKs. Measured before: <see cref="KeycloakConfig"/> had no such field and
/// <see cref="KeycloakClient.ValidatorOptionsFor"/> never set <see cref="JwtValidatorOptions.RefreshIntervalSeconds"/>, so a
/// consumer going through <see cref="KeycloakClient.Create"/> always got 30 seconds.</summary>
[Trait("Category", "Unit")]
public sealed class JwksMinRefetchFacadeTests : IDisposable
{
    private const string CertsPath = "/realms/r/protocol/openid-connect/certs";
    private readonly WireMockServer _mock = WireMockServer.Start();
    private readonly RsaSecurityKey _key = new(RSA.Create(2048)) { KeyId = "k1" };

    public void Dispose()
    {
        _mock.Stop();
        _key.Rsa?.Dispose();
    }

    private static KeycloakConfig Base() => new() { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c" };

    [Fact]
    public void JwksMinRefetchFacade_defaults_to_30_seconds()
    {
        var cfg = Base().Normalized();
        Assert.Equal(30, cfg.JwksMinRefetchSeconds);
        Assert.Equal(30, KeycloakClient.ValidatorOptionsFor(cfg, "https://kc.example.com/realms/r").RefreshIntervalSeconds);
    }

    [Theory]
    [InlineData(1)]
    [InlineData(7)]
    [InlineData(300)]
    public void JwksMinRefetchFacade_value_reaches_the_validator_options(int seconds)
    {
        var cfg = (Base() with { JwksMinRefetchSeconds = seconds }).Normalized();
        Assert.Equal(seconds, cfg.JwksMinRefetchSeconds);
        Assert.Equal(seconds, KeycloakClient.ValidatorOptionsFor(cfg, "https://kc.example.com/realms/r").RefreshIntervalSeconds);
    }

    /// <summary>0 is refused too, unlike <see cref="KeycloakConfig.ClockSkewSeconds"/>: <c>Microsoft.IdentityModel</c> takes
    /// no refresh interval under one second. Measured with 0 let through: <see cref="KeycloakClient.Create"/> threw a raw
    /// <see cref="ArgumentOutOfRangeException"/> (IDX10107).</summary>
    [Theory]
    [InlineData(0)]
    [InlineData(-1)]
    public void JwksMinRefetchFacade_zero_or_negative_is_refused(int seconds)
    {
        var cfg = Base() with { JwksMinRefetchSeconds = seconds };
        var ex = Assert.Throws<KeycloakConfigException>(() => cfg.Normalized());
        Assert.Equal($"JwksMinRefetchSeconds must be > 0 (was {seconds})", ex.Message);
        Assert.Equal(ex.Message, Assert.Throws<KeycloakConfigException>(() => KeycloakClient.Create(cfg)).Message);
    }

    /// <summary>End to end through <see cref="KeycloakClient.Create"/>: tokens with a kid the key set lacks each ask for a
    /// refetch, 1.1 s apart. Under the default window the second one is turned down; with a 1-second interval both reach the
    /// IdP.</summary>
    [Theory]
    [InlineData(null, 2)]   // cold load + one refetch; the 30 s window holds the second
    [InlineData(1, 3)]      // cold load + a refetch per unresolved kid
    public async Task JwksMinRefetchFacade_paces_forced_refetches_through_Create(int? seconds, int expectedFetches)
    {
        var p = _key.Rsa!.ExportParameters(false);
        _mock.Given(Request.Create().WithPath(CertsPath).UsingGet())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBody($$"""{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}]}"""));
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c" };
        if (seconds is { } s) cfg = cfg with { JwksMinRefetchSeconds = s };
        var issuer = OidcEndpoints.For(cfg.Normalized().ServerUrl, "r").Issuer;

        using var kc = KeycloakClient.Create(cfg);
        Assert.Equal("u", (await kc.Auth.ValidateAsync(Sign(issuer, _key))).Subject);
        using var stranger = RSA.Create(2048);
        for (var i = 0; i < 2; i++)
        {
            if (i > 0) await Task.Delay(TimeSpan.FromMilliseconds(1100));
            await Assert.ThrowsAsync<KeycloakTokenValidationException>(
                () => kc.Auth.ValidateAsync(Sign(issuer, new RsaSecurityKey(stranger) { KeyId = $"unknown-{i}" })));
        }

        Assert.Equal(expectedFetches, _mock.LogEntries.Count(e => e.RequestMessage?.Path == CertsPath));
    }

    private static string Sign(string issuer, SecurityKey key)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var payload = $$"""{"iss":"{{issuer}}","sub":"u","aud":"c","typ":"Bearer","iat":{{now}},"exp":{{now + 300}}}""";
        return new JsonWebTokenHandler { SetDefaultTimesOnTokenCreation = false }
            .CreateToken(payload, new SigningCredentials(key, SecurityAlgorithms.RsaSha256));
    }
}
