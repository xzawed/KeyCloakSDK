using System.Formats.Asn1;
using System.Security.Cryptography;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;

namespace Xzawed.Keycloak;

/// <summary>RFC 7523 §2.2 <c>private_key_jwt</c> — <see cref="ClientAuthentication.PrivateKeyJwt"/>. Holds the parsed key, never
/// the PEM; signs a fresh assertion per request (<see cref="CreateAssertion"/>).</summary>
/// <remarks>⚠️ The parsed <see cref="RSA"/> / <see cref="ECDsa"/> is owned by this value for the process lifetime and is not
/// disposed: <see cref="KeycloakConfig"/> is an immutable record that a consumer may share across clients, so no client's
/// dispose can know it is the last user. It holds no handle beyond the key itself.</remarks>
internal sealed class PrivateKeyJwtAuthentication : ClientAuthentication
{
    internal const string AssertionType = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    internal const string SigningFailed = "private_key_jwt client assertion could not be signed";

    private const string RsaEncryption = "1.2.840.113549.1.1.1";
    private const string EcPublicKey = "1.2.840.10045.2.1";
    private static readonly string[] Allowed = { "RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384" };

    /// <summary>The PKCS#8 curve OID each ES algorithm needs (RFC 7518 §3.4), and the key size .NET reports for it. ES512
    /// (P-521) is not offered in any of the nine SDKs — one of them cannot sign it; adding it later is not breaking.</summary>
    private static readonly Dictionary<string, (string Oid, int Bits)> Curves = new(StringComparer.Ordinal)
    {
        ["ES256"] = ("1.2.840.10045.3.1.7", 256),
        ["ES384"] = ("1.3.132.0.34", 384),
    };

    /// <summary>Signature providers are not cached: the shared cache keys them by the key's thumbprint, so two values parsed
    /// from one PEM would share a provider bound to whichever key object came first.</summary>
    private static readonly CryptoProviderFactory Uncached = new() { CacheSignatureProviders = false };

    /// <summary><c>SetDefaultTimesOnTokenCreation</c> off: the handler otherwise adds <c>nbf</c> (and its own iat/exp) — the
    /// claim set is pinned to exactly iss/sub/aud/jti/iat/exp.</summary>
    private static readonly JsonWebTokenHandler Handler = new() { SetDefaultTimesOnTokenCreation = false };

    private readonly AsymmetricSecurityKey _signingKey;
    private readonly SigningCredentials _signing;

    private PrivateKeyJwtAuthentication(AsymmetricSecurityKey signingKey, string algorithm) : base("private_key_jwt")
    {
        _signingKey = signingKey;
        _signing = new SigningCredentials(signingKey, algorithm) { CryptoProviderFactory = Uncached };
    }

    /// <summary>Validates in the pinned order (algorithm · PKCS#8 form · key type/curve · RSA size · key id) and parses once.
    /// Messages are fixed text: no part of the input is quoted, and no cause is attached.</summary>
    internal static PrivateKeyJwtAuthentication Create(string privateKeyPem, string? algorithm, string? keyId)
    {
        var alg = algorithm ?? "RS256";
        if (Array.IndexOf(Allowed, alg) < 0)
            throw new KeycloakConfigException(
                "private_key_jwt algorithm must be one of RS256, RS384, RS512, PS256, PS384, PS512, ES256, ES384");

        var der = Pkcs8Der(privateKeyPem);
        var (keyOid, curveOid) = AlgorithmOf(der);

        AsymmetricSecurityKey key;
        if (Curves.TryGetValue(alg, out var curve))
        {
            if (keyOid != EcPublicKey || curveOid != curve.Oid)
                throw Mismatch(alg);
            var ec = ECDsa.Create();
            Import(ec, der, (k, d) => { k.ImportPkcs8PrivateKey(d, out var read); return read == d.Length; });
            if (ec.KeySize != curve.Bits)
            {
                ec.Dispose();
                throw Mismatch(alg);
            }
            key = new ECDsaSecurityKey(ec);
        }
        else
        {
            if (keyOid != RsaEncryption)
                throw Mismatch(alg);
            var rsa = RSA.Create();
            Import(rsa, der, (k, d) => { k.ImportPkcs8PrivateKey(d, out var read); return read == d.Length; });
            if (rsa.KeySize < 2048)
            {
                rsa.Dispose();
                throw new KeycloakConfigException("private_key_jwt RSA key must be at least 2048 bits");
            }
            key = new RsaSecurityKey(rsa);
        }

        if (keyId is { Length: 0 })
        {
            Release(key);
            throw new KeycloakConfigException("private_key_jwt keyId must not be empty");
        }
        key.KeyId = keyId;
        return new PrivateKeyJwtAuthentication(key, alg);
    }

    private static KeycloakConfigException NotPkcs8() =>
        new("private_key_jwt key must be an unencrypted PKCS#8 PEM private key (convert with: openssl pkcs8 -topk8 -nocrypt)");

    private static KeycloakConfigException Mismatch(string alg) => new($"private_key_jwt key does not match algorithm {alg}");

    /// <summary>The DER of the input, which after trimming surrounding whitespace must be exactly one PEM block labelled
    /// <c>PRIVATE KEY</c> (PKCS#8 PrivateKeyInfo) and nothing else — <c>ImportFromPem</c> would also take PKCS#1
    /// <c>RSA PRIVATE KEY</c> and SEC1 <c>EC PRIVATE KEY</c>, and <c>PemEncoding.TryFind</c> skips text before the block and
    /// ignores what follows it (a second block included), so the found range must cover the whole trimmed input.</summary>
    private static byte[] Pkcs8Der(string? pem)
    {
        var trimmed = pem?.Trim() ?? "";
        if (!PemEncoding.TryFind(trimmed, out var fields)
            || fields.Location.GetOffsetAndLength(trimmed.Length) != (0, trimmed.Length)
            || !trimmed.AsSpan()[fields.Label].SequenceEqual("PRIVATE KEY"))
            throw NotPkcs8();
        // TryFind already checked that the base64 decodes; this cannot fail.
        return Convert.FromBase64String(trimmed[fields.Base64Data]);
    }

    /// <summary>The PrivateKeyInfo's algorithm OID and, for EC, its namedCurve parameter (RFC 5208 §5, RFC 5480 §2.1.1) — read
    /// from the structure rather than the imported key, whose curve name is platform-shaped.</summary>
    private static (string KeyOid, string? CurveOid) AlgorithmOf(byte[] der)
    {
        try
        {
            var outer = new AsnReader(der, AsnEncodingRules.BER);
            var info = outer.ReadSequence();
            outer.ThrowIfNotEmpty();
            info.ReadInteger();
            var algId = info.ReadSequence();
            var keyOid = algId.ReadObjectIdentifier();
            var curveOid = algId.HasData && algId.PeekTag().HasSameClassAndValue(Asn1Tag.ObjectIdentifier)
                ? algId.ReadObjectIdentifier()
                : null;
            info.ReadOctetString();
            return (keyOid, curveOid);
        }
        catch (AsnContentException)
        {
            throw NotPkcs8();
        }
    }

    /// <summary>Imports the whole DER into <paramref name="key"/>; a malformed key is the PKCS#8 rule (the exception, which
    /// may describe the bytes, is dropped).</summary>
    private static void Import<T>(T key, byte[] der, Func<T, byte[], bool> import) where T : AsymmetricAlgorithm
    {
        bool whole;
        try { whole = import(key, der); }
        catch (CryptographicException) { whole = false; }
        if (!whole)
        {
            key.Dispose();
            throw NotPkcs8();
        }
    }

    /// <summary>A fresh assertion: header <c>alg</c> (+ <c>kid</c> when set); claims exactly iss = sub = client id, aud =
    /// <paramref name="audience"/> as one string, a random jti, iat = now (wall clock), exp = iat + 60.</summary>
    /// <exception cref="KeycloakAuthException">Signing failed — the pinned message, no cause (a cause could describe the key).</exception>
    internal string CreateAssertion(string clientId, string audience)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var descriptor = new SecurityTokenDescriptor
        {
            SigningCredentials = _signing,
            Claims = new Dictionary<string, object>(StringComparer.Ordinal)
            {
                ["iss"] = clientId,
                ["sub"] = clientId,
                ["aud"] = audience,
                ["jti"] = Guid.NewGuid().ToString(),
                ["iat"] = now,
                ["exp"] = now + 60,
            },
        };
        try
        {
            return Handler.CreateToken(descriptor);
        }
        catch (Exception)
        {
            throw new KeycloakAuthException(SigningFailed);
        }
    }

    /// <summary>Test seam: releases the key so the next signature fails (the runtime-failure path).</summary>
    internal void DisposeKeyForTest() => Release(_signingKey);

    private static void Release(AsymmetricSecurityKey key)
    {
        if (key is RsaSecurityKey { Rsa: { } rsa }) rsa.Dispose();
        else if (key is ECDsaSecurityKey { ECDsa: { } ec }) ec.Dispose();
    }
}
