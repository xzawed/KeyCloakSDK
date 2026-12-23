using System.Text;

namespace Xzawed.Keycloak;

/// <summary>Turns a caller value the admin facade puts into the path — an id, a role name, a realm name — into the one path
/// segment it sends (the same rule in all nine SDKs): <c>"."</c> and <c>".."</c> are refused with
/// <see cref="KeycloakTransportException"/> and no cause, before any admin request, and so is a value with no valid UTF-8
/// encoding (an unpaired surrogate; <see cref="UnencodableSegment"/>); any other value is its UTF-8 bytes with
/// every byte outside RFC 3986 unreserved (<c>A-Z a-z 0-9 - . _ ~</c>) written as uppercase <c>%XX</c>.</summary>
/// <remarks>
/// <para>Interpolated as it came, a value was whatever <see cref="Uri"/> made of it: a dot segment resolved onto the realm path
/// — <c>Users.DeleteAsync("..")</c> sent <c>DELETE /admin/realms/&lt;realm&gt;/</c>, which Keycloak 26.6 answers with 204
/// by deleting the realm — and so did <c>x\..\..</c> (a <c>\</c> is a <c>/</c> to it), <c>.%2E</c> and <c>%2E%2E</c> (it
/// decodes <c>%2E</c>); <c>/ ? #</c> split the value (measured: <c>AdminPathSegmentTests</c> on the raw request target).</para>
/// <para>The encoded segment goes out unchanged on both paths — the raw requests' relative URI and the typed client's
/// (<c>Keycloak.AuthServices.Sdk</c> interpolates it into its own) — the same tests, net8.0 and net10.0. It lives here, not
/// in <c>Xzawed.Keycloak.Admin</c>: that namespace is left out of the unit coverage gate.</para>
/// </remarks>
internal static class AdminPathSegment
{
    /// <summary>The message of a call refused for its path value. It quotes no part of the value.</summary>
    internal const string DotSegment = "admin request failed: a path segment cannot be \".\" or \"..\"";

    /// <summary>The message of a call refused because the value has no valid UTF-8 encoding — a string holding an unpaired
    /// surrogate (<c>Encoding.UTF8</c> would have sent it as <c>%EF%BF%BD</c>, one request for U+D800 and U+DC00 alike).
    /// It quotes no part of the value.</summary>
    internal const string UnencodableSegment = "admin request failed: a path segment has no valid UTF-8 encoding";

    private static readonly UTF8Encoding Strict = new(false, throwOnInvalidBytes: true);

    private const string Hex = "0123456789ABCDEF";

    /// <summary>The segment for <paramref name="value"/>; throws <see cref="KeycloakTransportException"/> for a dot segment
    /// or a value with no valid UTF-8 encoding. Null is <c>""</c>, as it was where the facade interpolated the value (users · clients · groups, realm get) — the rule
    /// leaves null and empty as they were (<c>AdminPathSegmentTests</c>, null cells measured on main).</summary>
    internal static string Encode(string? value)
    {
        if (value is "." or "..")
            throw new KeycloakTransportException(DotSegment);
        byte[] bytes;
        try
        {
            bytes = Strict.GetBytes(value ?? "");
        }
        catch (EncoderFallbackException)
        {
            throw new KeycloakTransportException(UnencodableSegment);
        }
        return PercentEncode(bytes, keepApostrophe: false);
    }

    /// <summary>Whether <paramref name="value"/> has a UTF-8 encoding — false when it holds an unpaired surrogate.</summary>
    internal static bool IsEncodable(string value)
    {
        try
        {
            _ = Strict.GetByteCount(value);
            return true;
        }
        catch (EncoderFallbackException)
        {
            return false;
        }
    }

    /// <summary><paramref name="bytes"/> with RFC 3986 unreserved (<c>A-Z a-z 0-9 - . _ ~</c>) kept — and <c>'</c> too when
    /// <paramref name="keepApostrophe"/> — and every other byte as uppercase <c>%XX</c>. The one encoder behind
    /// <see cref="Encode"/> (admin paths) and <see cref="OidcEndpoints.IssuerSegment"/> (the realm in <c>iss</c>), which
    /// differ only in <c>'</c>.</summary>
    internal static string PercentEncode(byte[] bytes, bool keepApostrophe)
    {
        var segment = new StringBuilder(bytes.Length);
        foreach (var b in bytes)
        {
            if (b is >= (byte)'A' and <= (byte)'Z' or >= (byte)'a' and <= (byte)'z' or >= (byte)'0' and <= (byte)'9'
                or (byte)'-' or (byte)'.' or (byte)'_' or (byte)'~' || keepApostrophe && b == (byte)'\'')
                segment.Append((char)b);
            else
                segment.Append('%').Append(Hex[b >> 4]).Append(Hex[b & 15]);
        }
        return segment.ToString();
    }

    /// <summary><see cref="Encode"/> for the methods that escaped the value with <c>Uri.EscapeDataString</c> before
    /// (roles, realm update · delete): null throws <see cref="ArgumentNullException"/> before any request, as it did.</summary>
    internal static string EncodeNonNull(string value)
    {
        ArgumentNullException.ThrowIfNull(value);
        return Encode(value);
    }
}
