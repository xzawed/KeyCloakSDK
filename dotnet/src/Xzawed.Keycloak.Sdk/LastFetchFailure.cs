namespace Xzawed.Keycloak;

/// <summary>
/// The last discovery/JWKS fetch failure of one validator's key store — what <see cref="JwtValidator"/> attaches as the cause
/// when a validation found no signing keys at all (IDX10500). One instance is shared by the two backoffs that see the
/// fetches — <see cref="BackoffConfigurationRetriever"/>, which every fetch passes through, and the cold-load gate
/// <see cref="BackoffConfigurationManager"/> — and a successful fetch clears it.
/// </summary>
/// <remarks>
/// <para>⚠️ IdentityModel's handler swallows the configuration failure and validates with no keys, so a read timeout, an HTTP
/// status, a body that is not JSON and a refused connection all ended as the same IDX10500 (measured 2026-12-04,
/// <c>JwksFetchFailureSurfaceTests</c>).</para>
/// <para>Inside a backoff window nothing is fetched, and the backoff's refusal is the failure. It is the store's last failure,
/// not the call's: validations that fail together on a cold cache may each read the other's.</para>
/// <para>A fetch its own caller cancelled is not recorded — its cancellation is no failure of the fetch.</para>
/// </remarks>
internal sealed class LastFetchFailure
{
    private Exception? _value;

    /// <summary>The last fetch's failure or a backoff's refusal; <c>null</c> once a fetch has succeeded, or before any failed.</summary>
    internal Exception? Value => Volatile.Read(ref _value);

    internal void Failed(Exception failure) => Volatile.Write(ref _value, failure);

    internal void Succeeded() => Volatile.Write(ref _value, null);
}
