using Microsoft.IdentityModel.Protocols;
using Microsoft.IdentityModel.Protocols.Configuration;
using Microsoft.IdentityModel.Protocols.OpenIdConnect;
using Microsoft.IdentityModel.Tokens;

namespace Xzawed.Keycloak;

/// <summary>
/// Applies the <see cref="FailureBackoff"/> to every discovery/JWKS fetch: the cold load and the background refresh of a stale
/// configuration (IdentityModel's manager), and the refetch an unresolved key or a bad signature asks for
/// (<see cref="ForcedRefetchConfigurationManager"/>).
/// </summary>
/// <remarks>
/// <para>
/// ⚠️ <b>Why <see cref="BackoffConfigurationManager"/> alone is not enough.</b> Once a configuration is cached the manager
/// never throws: past its 12-hour refresh it hands back the stale configuration and refreshes in the background, and a
/// failed refresh is only logged. IdentityModel moves its next-refresh time only when a refresh succeeds (8.23.0), so
/// after one failure every validation started another refresh — measured 2026-10-09: ten validations against a down IdP,
/// ten more discovery and JWKS fetches. This retriever is the one place every fetch passes through, whichever path
/// started it.
/// </para>
/// <para>
/// Inside the window the fetch is refused without touching the IdP — and refused like any failed fetch: the configuration
/// already served keeps answering only until its lifetime ends (<see cref="KeySetLifetime"/>); after that, nothing does.
/// Every fetch that succeeds is stamped here, where it completes — the lifetime starts then.
/// </para>
/// <para>
/// A configuration the validator rejects — a 200 with <c>{"keys":[]}</c> — is a failed fetch too: the manager runs the
/// same check, refuses to install it and would refresh again on the next call.
/// </para>
/// </remarks>
internal sealed class BackoffConfigurationRetriever : IConfigurationRetriever<OpenIdConnectConfiguration>
{
    private readonly IConfigurationRetriever<OpenIdConnectConfiguration> _inner;
    private readonly IConfigurationValidator<OpenIdConnectConfiguration> _validator;
    private readonly FailureBackoff _backoff;
    private readonly KeySetLifetime? _lifetime;
    private readonly LastFetchFailure? _last;

    /// <param name="inner">The retriever that actually fetches.</param>
    /// <param name="validator">The check the manager applies before installing a configuration.</param>
    /// <param name="now">Clock seam (tests only).</param>
    /// <param name="jitter">Jitter seam (tests only).</param>
    /// <param name="lifetime">Where a fetched key set's lifetime starts; <c>null</c> only in tests that do not need it.</param>
    /// <param name="last">Where a failed fetch, or this backoff's refusal, is recorded and a successful fetch clears it —
    /// shared with the cold-load gate; <c>null</c> only in tests that do not need it.</param>
    internal BackoffConfigurationRetriever(
        IConfigurationRetriever<OpenIdConnectConfiguration> inner,
        IConfigurationValidator<OpenIdConnectConfiguration> validator,
        Func<DateTimeOffset>? now = null,
        Func<double>? jitter = null,
        KeySetLifetime? lifetime = null,
        LastFetchFailure? last = null)
    {
        _inner = inner;
        _validator = validator;
        _backoff = new FailureBackoff(now, jitter, last);
        _lifetime = lifetime;
        _last = last;
    }

    public async Task<OpenIdConnectConfiguration> GetConfigurationAsync(
        string address, IDocumentRetriever retriever, CancellationToken cancel)
    {
        _backoff.ThrowIfBackingOff();

        OpenIdConnectConfiguration config;
        try
        {
            config = await _inner.GetConfigurationAsync(address, retriever, cancel).ConfigureAwait(false);
            DropSymmetricKeys(config);
            var verdict = _validator.Validate(config);
            if (!verdict.Succeeded)
                throw new InvalidConfigurationException(verdict.ErrorMessage);
        }
        catch (Exception failure)
        {
            _backoff.Failed();
            // A fetch its own caller cancelled did not fail, so it is not the store's failure — another validation's later
            // IDX10500 would name it. A timeout (the client's own, with this token not cancelled) is a failure.
            if (failure is not OperationCanceledException || !cancel.IsCancellationRequested)
                _last?.Failed(failure);
            throw;
        }

        _lifetime?.Fetched(config);
        _backoff.Succeeded();
        _last?.Succeeded();
        return config;
    }

    /// <summary>
    /// ⚠️ A symmetric (<c>oct</c>) key is never a verification key: the JWKS is public, so its secret is no secret.
    /// IdentityModel keeps an oct key out of <c>SigningKeys</c> only while <see cref="JsonWebKeySet.DefaultSkipUnresolvedJsonWebKeys"/>
    /// — a process-wide static a host can flip — is true; with it false, a token HMAC-signed with the published key verified
    /// (measured, <c>JwksOctKeyGlobalFlagTests</c>). Dropped here, where every fetch passes, before the minimum-key check — a
    /// set holding only oct keys fails that check like an empty one.
    /// </summary>
    internal static void DropSymmetricKeys(OpenIdConnectConfiguration config)
    {
        if (config.JsonWebKeySet is { } set)
        {
            foreach (var key in set.Keys.Where(k => k.Kty == JsonWebAlgorithmsKeyTypes.Octet).ToList())
                set.Keys.Remove(key);
        }
        foreach (var key in config.SigningKeys
                     .Where(k => k is SymmetricSecurityKey || k is JsonWebKey { Kty: JsonWebAlgorithmsKeyTypes.Octet })
                     .ToList())
            config.SigningKeys.Remove(key);
    }
}
