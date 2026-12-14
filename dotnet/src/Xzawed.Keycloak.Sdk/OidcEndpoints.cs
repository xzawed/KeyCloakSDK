using System.Text;

namespace Xzawed.Keycloak;

/// <summary>Keycloak OIDC endpoints assembled from convention — no network round-trip.</summary>
public sealed record OidcEndpoints(
    string Issuer, string Token, string Authorization, string Introspection, string EndSession, string Jwks)
{
    private const string Hex = "0123456789ABCDEF";

    /// <summary>The endpoints of <paramref name="realm"/> — a realm name, which enters the issuer as Keycloak itself writes
    /// it in a token's <c>iss</c> (<see cref="IssuerSegment"/>). Every endpoint, the JWKS the validator loads included,
    /// follows from that issuer; no discovery document is read.</summary>
    public static OidcEndpoints For(string serverUrl, string realm)
        => FromIssuer($"{serverUrl.TrimEnd('/')}/realms/{IssuerSegment(realm)}");

    /// <summary>The endpoints under <paramref name="issuer"/> — what <see cref="For"/> assembles, and where the
    /// <c>JwtValidator</c> built from an issuer string loads its JWKS (<see cref="Jwks"/>).</summary>
    internal static OidcEndpoints FromIssuer(string issuer)
    {
        var b = $"{issuer}/protocol/openid-connect";
        return new OidcEndpoints(issuer, $"{b}/token", $"{b}/auth", $"{b}/token/introspect", $"{b}/logout", $"{b}/certs");
    }

    /// <summary>The realm as Keycloak writes it after <c>/realms/</c> (measured against Keycloak 26.6): its UTF-8 bytes with
    /// <c>A-Z a-z 0-9 - . _ ~ '</c> kept and every other byte as uppercase <c>%XX</c>. Not <see cref="AdminPathSegment"/> —
    /// that one also encodes <c>'</c> and is the admin path contract, which stays byte-identical.</summary>
    internal static string IssuerSegment(string realm)
    {
        var bytes = Encoding.UTF8.GetBytes(realm);
        var segment = new StringBuilder(bytes.Length);
        foreach (var b in bytes)
        {
            if (b is >= (byte)'A' and <= (byte)'Z' or >= (byte)'a' and <= (byte)'z' or >= (byte)'0' and <= (byte)'9'
                or (byte)'-' or (byte)'.' or (byte)'_' or (byte)'~' or (byte)'\'')
                segment.Append((char)b);
            else
                segment.Append('%').Append(Hex[b >> 4]).Append(Hex[b & 15]);
        }
        return segment.ToString();
    }
}
