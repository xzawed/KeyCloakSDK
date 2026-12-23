namespace Xzawed.Keycloak;

/// <summary>Supplies access tokens to the admin facade — the only glue between auth and admin.
/// Consumers may inject a custom implementation.</summary>
/// <remarks>The admin facade sends the token as <c>Authorization: Bearer &lt;token&gt;</c> with SP, HTAB, CR and LF trimmed
/// from both ends; a token that is then not an RFC 6750 <c>b64token</c> fails the call before anything is sent
/// (<see cref="KeycloakTransportException"/>).</remarks>
public interface ITokenProvider
{
    Task<string> GetAccessTokenAsync(CancellationToken ct = default);
}

/// <summary>An optional hook a token provider implements to hear that the server refused a token it handed out. When an admin
/// facade request — not the token grant, not a request through <c>AdminClient.Raw</c> — is answered HTTP 401, the facade
/// calls <see cref="Invalidate"/> with the exact bearer that request sent (trimmed, as it went out). The call itself still
/// fails with its 401 error and is not retried. A provider that does not implement this interface is unaffected.</summary>
public interface ITokenInvalidator
{
    /// <summary>The server answered 401 to a request sent with <paramref name="token"/>. Drop it from any cache — only if it
    /// is still the token cached: one refreshed concurrently should be kept. Called synchronously on the failing call's
    /// path; anything it throws is ignored.</summary>
    void Invalidate(string token);
}

/// <summary>The bearer grammar every admin request goes out under — the same in all nine SDKs. <c>BearerHandler</c> applies
/// it to every admin request, <see cref="ClientCredentialsTokenProvider"/> to every token before it caches one.</summary>
internal static class BearerToken
{
    /// <summary>The message of an admin request refused for its token. It quotes no part of the token.</summary>
    internal const string SendRefused = "admin request failed: the access token is not a valid RFC 6750 bearer token (b64token)";

    /// <summary>The message of a grant refused for its token. It quotes no part of the token.</summary>
    internal const string GrantRefused = "Client credentials grant failed: access_token is not a valid RFC 6750 bearer token (b64token)";

    private static readonly char[] Trimmed = { ' ', '\t', '\r', '\n' };

    /// <summary>What follows <c>Bearer </c> for <paramref name="token"/>, or null when nothing may be sent: SP, HTAB, CR and LF
    /// are trimmed from both ends — that set and no other, not NBSP, U+3000, VT or FF — and the rest must be an RFC 6750
    /// <c>b64token</c>, <c>1*( ALPHA / DIGIT / "-" / "." / "_" / "~" / "+" / "/" ) *"="</c>, ASCII only.</summary>
    /// <remarks>A loop, not a <c>Regex</c>: .NET's <c>$</c> also matches before a final LF.</remarks>
    internal static string? Sendable(string? token)
    {
        var t = token?.Trim(Trimmed);
        if (string.IsNullOrEmpty(t))
            return null;
        var i = 0;
        while (i < t.Length && IsToken68Char(t[i]))
            i++;
        if (i == 0)
            return null;
        while (i < t.Length && t[i] == '=')
            i++;
        return i == t.Length ? t : null;
    }

    private static bool IsToken68Char(char c) =>
        c is (>= 'A' and <= 'Z') or (>= 'a' and <= 'z') or (>= '0' and <= '9') or '-' or '.' or '_' or '~' or '+' or '/';
}

/// <summary>Obtains a fresh token set (e.g. via client-credentials). AuthClient implements this.</summary>
/// <remarks>Under <see cref="ClientCredentialsTokenProvider"/> the token a source receives is cancelled 60 seconds after the
/// grant starts. The callers waiting then get <see cref="KeycloakTransportException"/> even if the source ignores it, a late
/// answer is dropped, and the next call asks the source again.</remarks>
public interface ITokenSource
{
    Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default);
}

/// <summary>Caches a token and refreshes it before expiry, collapsing concurrent callers into one fetch. A token the admin
/// facade could not send (see <see cref="ITokenProvider"/>) fails the call with <see cref="KeycloakAuthException"/> and is
/// not cached; one it can send is cached and returned trimmed. An admin facade request answered 401 drops the cached token
/// when it is the one that request sent (<see cref="Invalidate"/>), so the next call grants again.</summary>
public sealed class ClientCredentialsTokenProvider : ITokenProvider, ITokenInvalidator
{
    // The deadline of one shared grant (Go: tokenRefreshTimeout). Without it a consumer source with no timeout of its own that
    // stalled once wedged the provider: every later call joined that grant and none started a new one.
    private static readonly TimeSpan SourceDeadline = TimeSpan.FromSeconds(60);

    private readonly ITokenSource _source;
    private readonly int _skewSeconds;
    private readonly TimeProvider _clock;
    private readonly object _flightLock = new();
    // The grant in flight, or null. Callers that arrive while it runs join it and get its outcome — the same token or the
    // same exception — instead of queuing to run grants of their own one after another (each waited for every grant ahead
    // of it: 5 callers against a grant failing after 1 s took 5.3 s, TokenProviderSharedGrantTests). Cleared before the
    // outcome is published, so a caller arriving after it starts a new grant when the cache is empty — nothing negative is
    // cached.
    private Task<string>? _inflight;
    // token+deadline published as one immutable snapshot so the fast-path read is a single atomic
    // reference read — no tearing of the pair on weak memory models (ARM64).
    private volatile Cached? _cache;

    // Deadline is a reading of the clock's monotonic timestamp (TimeProvider.GetTimestamp), not the wall clock: on the wall
    // clock a step back after the grant (NTP, VM resume, a manual change) kept serving a token past its lifetime, and one
    // forward granted again early (registry token-cache-wall-clock). TokenSet.ExpiresAt / IsExpired stay on the wall clock.
    private sealed record Cached(string Token, long Deadline)
    {
        // A record's generated ToString() prints every member, so Token would appear in plain text.
        public override string ToString() => $"Cached {{ Token = ***, Deadline = {Deadline} }}";
    }

    public ClientCredentialsTokenProvider(ITokenSource source, int skewSeconds = 30, TimeProvider? clock = null)
    {
        _source = source;
        _skewSeconds = skewSeconds;
        _clock = clock ?? TimeProvider.System;
    }

    /// <summary>The cached token while it is fresh; otherwise the outcome of the grant in flight, which a caller arriving
    /// meanwhile joins, or of a new grant this call starts.</summary>
    /// <param name="ct">Ends this caller's wait with <see cref="OperationCanceledException"/>: at once when it is already
    /// cancelled and nothing fresh is cached (no grant is started). A grant under way is not cancelled with it — other callers
    /// may be waiting on it — and it completes and fills the cache under the source's own timeouts, 60 seconds at most.</param>
    public async Task<string> GetAccessTokenAsync(CancellationToken ct = default)
    {
        if (Fresh(_cache) is { } fast) return fast;                   // fast path, no lock
        ct.ThrowIfCancellationRequested();

        Task<string> flight;
        TaskCompletionSource<string>? owned = null;
        lock (_flightLock)
        {
            if (Fresh(_cache) is { } fresh) return fresh;            // double-check under the lock
            if (_inflight is null)
            {
                owned = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
                // Observed here: when every caller joined on it has stopped waiting (WaitAsync(ct)) and the grant then
                // fails, nobody else reads its exception, and the finalizer would raise TaskScheduler.UnobservedTaskException
                // (TokenProviderSharedGrantUnobservedTests).
                Observe(owned.Task);
                _inflight = owned.Task;
            }
            flight = _inflight;
        }
        if (owned is not null)
            _ = GrantAsync(owned);                                    // the grant I/O runs outside the lock
        return await flight.WaitAsync(ct).ConfigureAwait(false);
    }

    /// <summary>Runs one grant and publishes its outcome to every caller joined on <paramref name="outcome"/>. The cache is
    /// filled (on success) and the flight cleared before the outcome is published.</summary>
    private async Task GrantAsync(TaskCompletionSource<string> outcome)
    {
        string token;
        try
        {
            var ts = await AskSourceAsync().ConfigureAwait(false);    // failure => not cached
            // A token the admin facade could not send fails the grant and is not cached — the next call asks the source
            // again. One it can send is cached as it goes out, trimmed.
            token = BearerToken.Sendable(ts.AccessToken) ?? throw new KeycloakAuthException(BearerToken.GrantRefused);
            _cache = new Cached(token, Deadline(Math.Max(0, ts.ExpiresIn - Lead(ts.ExpiresIn))));
        }
        catch (Exception ex)
        {
            EndFlight();
            outcome.SetException(ex);
            return;
        }
        EndFlight();
        outcome.SetResult(token);
    }

    /// <summary>One answer of the source, waited for until <see cref="SourceDeadline"/>. The source gets the deadline's token
    /// and no caller's: the grant is shared, so one caller giving up must not fail the others.</summary>
    private async Task<TokenSet> AskSourceAsync()
    {
        using var deadline = new CancellationTokenSource(SourceDeadline, _clock);
        var answer = _source.ClientCredentialsTokenAsync(deadline.Token);
        Observe(answer);                                              // a source that ignores the token may still fail later
        try
        {
            return await answer.WaitAsync(deadline.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (deadline.IsCancellationRequested)
        {
            throw new KeycloakTransportException(
                $"token source did not answer within {SourceDeadline.TotalSeconds:0} seconds");
        }
    }

    private static void Observe(Task task) =>
        _ = task.ContinueWith(static t => _ = t.Exception, CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);

    /// <summary>How long before its expiry a cached token is replaced: the skew while <paramref name="expiresIn"/> is longer,
    /// else half of it (whole seconds) — with the skew alone a token living no longer than it was never cached, and every call
    /// granted anew. No usable expiry (<c>expires_in</c> &lt;= 0) keeps the skew: such a token is never cached.</summary>
    private long Lead(long expiresIn) =>
        expiresIn <= 0 || expiresIn > _skewSeconds ? _skewSeconds : expiresIn / 2;

    /// <summary>The monotonic timestamp <paramref name="lifetimeSeconds"/> (&gt;= 0) from now, saturating at
    /// <see cref="long.MaxValue"/> — an absurd <c>expires_in</c> is cached until the far future instead of overflowing into
    /// an exception the admin caller would get.</summary>
    private long Deadline(long lifetimeSeconds)
    {
        var now = _clock.GetTimestamp();
        var frequency = _clock.TimestampFrequency;
        return lifetimeSeconds > (long.MaxValue - now) / frequency ? long.MaxValue : now + lifetimeSeconds * frequency;
    }

    private void EndFlight()
    {
        lock (_flightLock)
            _inflight = null;
    }

    /// <summary>Compare-and-invalidate: drops the cached token only when it equals <paramref name="token"/> (ordinal) — a
    /// token cached since, by a concurrent refresh, is kept. Thread-safe.</summary>
    public void Invalidate(string token)
    {
        var c = _cache;
        if (c is not null && string.Equals(c.Token, token, StringComparison.Ordinal))
            Interlocked.CompareExchange(ref _cache, null, c);
    }

    private string? Fresh(Cached? c) => c is not null && _clock.GetTimestamp() < c.Deadline ? c.Token : null;
}
