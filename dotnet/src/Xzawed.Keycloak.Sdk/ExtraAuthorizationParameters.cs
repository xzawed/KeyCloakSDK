using Duende.IdentityModel.Client;

namespace Xzawed.Keycloak;

/// <summary>What <see cref="AuthClient.CreateAuthorizationRequest(string, IEnumerable{KeyValuePair{string, string}})"/> checks
/// on the caller's extra query parameters, after the redirect URI and before it builds anything. Entry by entry in the given
/// order, each refusal a <see cref="KeycloakConfigException"/> with no cause: the name is one or more of
/// <c>A-Z a-z 0-9 . _ ~ -</c>; it is not reserved; it was not given before; the value has a UTF-8 encoding. A message quotes a
/// well-formed name, never a value.</summary>
/// <remarks>
/// <para>Keycloak compares parameter names ignoring case and answers a repeated one with <c>invalid_request</c>, and Java
/// folds U+017F to <c>S</c> — so names are ASCII, and reserved names and duplicates are compared ignoring case, by
/// <see cref="StringComparer.OrdinalIgnoreCase"/>, which no culture changes (Turkish folds <c>I</c> to a dotless i).</para>
/// <para>An unpaired surrogate is refused because Duende's encoder writes it as U+FFFD, a value the caller never gave.</para>
/// </remarks>
internal static class ExtraAuthorizationParameters
{
    internal const string NullMap = "extra authorization parameters must not be null";
    internal const string InvalidName = "invalid extra authorization parameter name";

    // The eight the SDK sets itself, those that replace the request or move its answer, and the secrets a URL would only leak.
    private static readonly HashSet<string> Reserved = new(StringComparer.OrdinalIgnoreCase)
    {
        "response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method",
        "request", "request_uri", "response_mode",
        "client_secret", "client_assertion", "client_assertion_type", "code_verifier",
    };

    /// <summary>The checked parameters, read from <paramref name="extraParams"/> in one enumeration.</summary>
    internal static Parameters Require(IEnumerable<KeyValuePair<string, string>>? extraParams)
    {
        if (extraParams is null)
            throw new KeycloakConfigException(NullMap);
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var parameters = new Parameters();
        foreach (var (name, value) in extraParams)
        {
            if (!IsName(name))
                throw new KeycloakConfigException(InvalidName);
            if (Reserved.Contains(name))
                throw new KeycloakConfigException($"extra authorization parameter not allowed: {name}");
            if (!seen.Add(name))
                throw new KeycloakConfigException($"duplicate extra authorization parameter: {name}");
            if (value is null || EncodableBody.HasUnpairedSurrogate(value))
                throw new KeycloakConfigException($"invalid value for extra authorization parameter: {name}");
            parameters.Add(name, value);
        }
        return parameters;
    }

    private static bool IsName(string? name) =>
        !string.IsNullOrEmpty(name) && name.All(c => char.IsAsciiLetterOrDigit(c) || c is '.' or '_' or '~' or '-');
}
