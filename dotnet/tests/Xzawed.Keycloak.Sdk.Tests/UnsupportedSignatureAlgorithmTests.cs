#pragma warning disable CS0618 // JwtValidatorOptions.Issuer: obsolete (never read) yet required — every initializer sets it
using System.Net.Http;
using System.Security.Cryptography;
using Microsoft.IdentityModel.Tokens;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// A configured signature algorithm the validator cannot verify with a public JWK is refused when the configuration is built
/// (registry signature-algorithms-unchecked-at-config) — <c>KeycloakConfig.Normalized</c> (so <c>KeycloakClient.Create</c>) and
/// the public <see cref="JwtValidator"/> constructor, message <c>unsupported signature algorithm: &lt;name&gt;</c>.
/// </summary>
/// <remarks>
/// Before, <c>rs256</c>, <c>none</c>, <c>HS256</c>, a typo like <c>RS265</c> or <c>EdDSA</c> built a client whose every token was
/// refused (IDX10511 — IdentityModel's pin compares ordinally; measured on 8.25.0). The set is the JWS names the SDK validator
/// verified with a real signed token and a stubbed JWKS: RS/PS/ES 256–512 and ML-DSA-44/65/87. EdDSA is out: IdentityModel
/// has no OKP key support (<c>IsSupportedAlgorithm("EdDSA", OKP)</c> is false). HS is out: a JWKS holds public keys only.
/// </remarks>
public class UnsupportedSignatureAlgorithmTests
{
    /// <summary>The measured set — every member is round-tripped below. ML-DSA only where the platform has it.</summary>
    public static readonly string[] Verifiable =
        new[] { "RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512" }
            .Concat(MLDsa.IsSupported ? new[] { "ML-DSA-44", "ML-DSA-65", "ML-DSA-87" } : Array.Empty<string>())
            .ToArray();

    /// <summary>Without the platform's ML-DSA an ML-DSA name is refused like any unverifiable one; with it, accepted.</summary>
    [Theory]
    [InlineData("ML-DSA-44")]
    [InlineData("ML-DSA-65")]
    [InlineData("ML-DSA-87")]
    public void Unsupported_signature_algorithm_ml_dsa_follows_the_platform(string alg)
    {
        if (MLDsa.IsSupported)
            Assert.Equal(new[] { "RS256", alg }, Config("RS256", alg).Normalized().SignatureAlgorithms);
        else
            Assert.Equal($"unsupported signature algorithm: {alg}",
                Assert.Throws<KeycloakConfigException>(() => Config("RS256", alg).Normalized()).Message);
    }

    public static TheoryData<string> Refused => new()
    {
        "rs256", "none", "None", "HS256", "HS384", "HS512", "RS265", "EdDSA", "Ed25519", "ES256K", "",
        " RS256", "http://www.w3.org/2001/04/xmldsig-more#rsa-sha256",
    };

    public static TheoryData<string> Accepted
    {
        get
        {
            var data = new TheoryData<string>();
            foreach (var alg in Verifiable)
                data.Add(alg);
            return data;
        }
    }

    private static KeycloakConfig Config(params string[] algs) =>
        new() { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c", SignatureAlgorithms = algs };

    private static JwtValidatorOptions Options(params string[] algs) =>
        new() { Issuer = "https://kc.example.com/realms/r", Audiences = new[] { "c" }, AllowedAlgorithms = algs };

    [Theory]
    [MemberData(nameof(Refused))]
    public void Unsupported_signature_algorithm_is_refused_by_the_config(string alg)
    {
        var ex = Assert.Throws<KeycloakConfigException>(() => Config("RS256", alg).Normalized());
        Assert.Equal($"unsupported signature algorithm: {alg}", ex.Message);
    }

    [Theory]
    [MemberData(nameof(Refused))]
    public void Unsupported_signature_algorithm_is_refused_by_the_public_validator_constructor(string alg)
    {
        using var http = new HttpClient();
        var ex = Assert.Throws<KeycloakConfigException>(
            () => new JwtValidator("https://kc.example.com/realms/r", Options("RS256", alg), http));
        Assert.Equal($"unsupported signature algorithm: {alg}", ex.Message);
    }

    [Fact]
    public async Task Unsupported_signature_algorithm_is_refused_by_KeycloakClient_Create()
    {
        var ex = await Record.ExceptionAsync(async () =>
        {
            await using var kc = KeycloakClient.Create(Config("rs256"));
        });
        Assert.IsType<KeycloakConfigException>(ex);
        Assert.Equal("unsupported signature algorithm: rs256", ex.Message);
    }

    /// <summary>The first offender in configured order is named; the empty check still comes first, with its own message.</summary>
    [Fact]
    public void Unsupported_signature_algorithm_names_the_first_offender_and_empty_keeps_its_message()
    {
        using var http = new HttpClient();
        Assert.Equal("unsupported signature algorithm: none",
            Assert.Throws<KeycloakConfigException>(() => Config("ES256", "none", "HS256").Normalized()).Message);
        Assert.Equal("unsupported signature algorithm: none",
            Assert.Throws<KeycloakConfigException>(
                () => new JwtValidator("https://kc.example.com/realms/r", Options("ES256", "none", "HS256"), http)).Message);
        Assert.Equal("SignatureAlgorithms must be non-empty",
            Assert.Throws<KeycloakConfigException>(() => Config().Normalized()).Message);
        Assert.Equal("AllowedAlgorithms must be non-empty",
            Assert.Throws<KeycloakConfigException>(
                () => new JwtValidator("https://kc.example.com/realms/r", Options(), http)).Message);
    }

    [Theory]
    [MemberData(nameof(Accepted))]
    public void Unsupported_signature_algorithm_check_accepts_every_verifiable_one(string alg)
    {
        using var http = new HttpClient();
        Assert.Equal(new[] { "RS256", alg }, Config("RS256", alg).Normalized().SignatureAlgorithms);
        _ = new JwtValidator("https://kc.example.com/realms/r", Options("RS256", alg), http);
    }

    [Fact]
    public void Unsupported_signature_algorithm_set_is_the_validator_constant()
        => Assert.Equal(Verifiable, JwtValidator.SupportedSignatureAlgorithms);

    /// <summary>
    /// Every accepted name verifies a real token through the public constructor and a stubbed JWKS — the set is what the
    /// validator verifies, not a list of names (ML-DSA is a member only where <see cref="MLDsa.IsSupported"/>).
    /// </summary>
    [Theory]
    [MemberData(nameof(Accepted))]
    public async Task Unsupported_signature_algorithm_set_members_each_verify_a_real_token(string alg)
    {
        SecurityKey key;
        string jwk;
        if (alg.StartsWith("ML-DSA", StringComparison.Ordinal))
        {
            var mldsa = MLDsa.GenerateKey(alg switch
            {
                "ML-DSA-44" => MLDsaAlgorithm.MLDsa44,
                "ML-DSA-65" => MLDsaAlgorithm.MLDsa65,
                _ => MLDsaAlgorithm.MLDsa87,
            });
            key = new MlDsaSecurityKey(mldsa) { KeyId = "k1" };
            jwk = $$"""{"kty":"AKP","alg":"{{alg}}","kid":"k1","use":"sig","pub":"{{Base64UrlEncoder.Encode(mldsa.ExportMLDsaPublicKey())}}"}""";
        }
        else if (alg.StartsWith("ES", StringComparison.Ordinal))
        {
            var (curve, crv) = alg switch
            {
                "ES256" => (ECCurve.NamedCurves.nistP256, "P-256"),
                "ES384" => (ECCurve.NamedCurves.nistP384, "P-384"),
                _ => (ECCurve.NamedCurves.nistP521, "P-521"),
            };
            var ec = ECDsa.Create(curve);
            var q = ec.ExportParameters(false).Q;
            key = new ECDsaSecurityKey(ec) { KeyId = "k1" };
            jwk = $$"""{"kty":"EC","kid":"k1","use":"sig","crv":"{{crv}}","x":"{{Base64UrlEncoder.Encode(q.X)}}","y":"{{Base64UrlEncoder.Encode(q.Y)}}"}""";
        }
        else
        {
            var rsa = RSA.Create(2048);
            var p = rsa.ExportParameters(false);
            key = new RsaSecurityKey(rsa) { KeyId = "k1" };
            jwk = $$"""{"kty":"RSA","kid":"k1","use":"sig","n":"{{Base64UrlEncoder.Encode(p.Modulus)}}","e":"{{Base64UrlEncoder.Encode(p.Exponent)}}"}""";
        }
        using var server = JwksOctKeyTests.Idp(out var issuer, $$"""{"keys":[{{jwk}}]}""");
        using var http = new HttpClient();
        var validator = new JwtValidator(issuer, new JwtValidatorOptions
        {
            Issuer = issuer,
            Audiences = new[] { "it-client" },
            AllowedAlgorithms = new[] { alg },
        }, http);

        var token = JwksOctKeyTests.Sign(JwksOctKeyTests.Payload(issuer, "user-1"), key, alg);
        Assert.Equal("user-1", (await validator.ValidateAsync(token)).Subject);
    }
}
