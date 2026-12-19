using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

public class TokenProviderTests
{
    sealed class CountingSource : ITokenSource
    {
        public int Calls;
        public long ExpiresIn = 300;
        public int DelayMs = 20;   // hold the flight so concurrent callers pile up on the gate
        public string? FixedToken; // when set, every fetch returns this exact access token
        private int _n;
        public async Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
        {
            Interlocked.Increment(ref Calls);
            if (DelayMs > 0) await Task.Delay(DelayMs, ct).ConfigureAwait(false);
            var tok = FixedToken ?? $"tok-{Interlocked.Increment(ref _n)}";
            return TokenSet.Create(tok, "Bearer", ExpiresIn, null, null, null, 0);
        }
    }

    [Fact]
    public async Task Caches_before_expiry_source_called_once()
    {
        var src = new CountingSource();
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 0);
        var a = await p.GetAccessTokenAsync();
        var b = await p.GetAccessTokenAsync();
        Assert.Equal(a, b);
        Assert.Equal(1, src.Calls);
    }

    [Fact]
    public async Task Concurrent_calls_single_flight()
    {
        var src = new CountingSource();
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 0);
        var results = await Task.WhenAll(Enumerable.Range(0, 20).Select(_ => p.GetAccessTokenAsync()));
        Assert.All(results, r => Assert.Equal(results[0], r));
        Assert.Equal(1, src.Calls);
    }

    [Fact]
    public async Task Expired_token_refetched()
    {
        var src = new CountingSource { ExpiresIn = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 0);
        var a = await p.GetAccessTokenAsync();
        var b = await p.GetAccessTokenAsync();
        Assert.NotEqual(a, b);
        Assert.Equal(2, src.Calls);
    }

    // ── Short-lived token: the cache lead is the skew only while expires_in > skew, else floor(expires_in / 2). Before, a token
    // with expires_in <= skew (30) was never cached — every call granted anew. ──

    // The wall clock (GetUtcNow) and the monotonic clock (GetTimestamp) move separately: Advance moves both, as time passing
    // does; a step of the wall clock alone (NTP, VM resume, a manual change) is Now = ... with Ticks left where it is.
    sealed class ManualClock : TimeProvider
    {
        public DateTimeOffset Now = new(2026, 12, 19, 0, 0, 0, TimeSpan.Zero);
        public long Ticks = 1_000_000_000;
        public override DateTimeOffset GetUtcNow() => Now;
        public override long GetTimestamp() => Ticks;
        public override long TimestampFrequency => TimeSpan.TicksPerSecond;
        public void Advance(double seconds)
        {
            Now = Now.AddSeconds(seconds);
            Ticks += (long)(seconds * TimeSpan.TicksPerSecond);
        }
    }

    [Fact]
    public async Task Short_lived_token_cached_across_two_calls()
    {
        var src = new CountingSource { ExpiresIn = 20, DelayMs = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: new ManualClock());
        var a = await p.GetAccessTokenAsync();
        var b = await p.GetAccessTokenAsync();
        Assert.Equal(a, b);
        Assert.Equal(1, src.Calls); // expires_in 20, skew 30 → lead 10
    }

    [Fact]
    public async Task Short_lived_token_cached_until_its_lead_then_regranted()
    {
        var clock = new ManualClock();
        var src = new CountingSource { ExpiresIn = 20, DelayMs = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: clock);
        var first = await p.GetAccessTokenAsync();
        clock.Advance(9);                                    // 1 s before obtained + 20 - 10
        Assert.Equal(first, await p.GetAccessTokenAsync());
        Assert.Equal(1, src.Calls);
        clock.Advance(1);                                    // obtained + 10 — past the lead
        Assert.NotEqual(first, await p.GetAccessTokenAsync());
        Assert.Equal(2, src.Calls);
    }

    // Control: a token longer than the skew keeps the skew as its lead — 60 (the lead stays 30) and 300 (half would be 150).
    [Theory]
    [InlineData(60)]
    [InlineData(300)]
    public async Task Short_lived_token_cached_control_longer_token_keeps_the_skew_lead(long expiresIn)
    {
        var clock = new ManualClock();
        var src = new CountingSource { ExpiresIn = expiresIn, DelayMs = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: clock);
        var first = await p.GetAccessTokenAsync();
        clock.Advance(expiresIn - 31);                       // 1 s before obtained + expires_in - 30
        Assert.Equal(first, await p.GetAccessTokenAsync());
        Assert.Equal(1, src.Calls);
        clock.Advance(1);                                    // obtained + expires_in - 30
        Assert.NotEqual(first, await p.GetAccessTokenAsync());
        Assert.Equal(2, src.Calls);
    }

    // ── The cache decision is on the monotonic clock (registry token-cache-wall-clock). It was the wall clock, so a step back
    // after the grant (NTP, VM resume, a manual change) kept serving a token past its lifetime — the server answers 401 — and a
    // step forward granted again early. TokenSet.ExpiresAt / IsExpired stay on the wall clock. ──

    [Fact]
    public async Task Cache_is_monotonic_wall_clock_stepping_back_does_not_keep_the_token_past_its_deadline()
    {
        var clock = new ManualClock();
        var src = new CountingSource { ExpiresIn = 300, DelayMs = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: clock);
        var first = await p.GetAccessTokenAsync();
        clock.Now = clock.Now.AddHours(-1);
        clock.Ticks += 271 * TimeSpan.TicksPerSecond;        // past expires_in 300 - lead 30
        Assert.NotEqual(first, await p.GetAccessTokenAsync());
        Assert.Equal(2, src.Calls);
    }

    [Fact]
    public async Task Cache_is_monotonic_wall_clock_stepping_forward_does_not_regrant_a_fresh_token()
    {
        var clock = new ManualClock();
        var src = new CountingSource { ExpiresIn = 300, DelayMs = 0 };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: clock);
        var first = await p.GetAccessTokenAsync();
        clock.Now = clock.Now.AddHours(1);
        clock.Ticks += 1 * TimeSpan.TicksPerSecond;
        Assert.Equal(first, await p.GetAccessTokenAsync());
        Assert.Equal(1, src.Calls);
    }

    // An expires_in near long.MaxValue (a custom ITokenSource can return one) saturates the deadline at the far future: the
    // grant succeeds and the token is cached. The deadline arithmetic overflowed — a raw OverflowException (before:
    // AddSeconds' ArgumentOutOfRangeException) reached the admin caller. Both the system clock and a clock whose timestamp is
    // already high.
    [Theory]
    [InlineData(long.MaxValue, false)]
    [InlineData(long.MaxValue / TimeSpan.TicksPerSecond / 10 * 6, true)]
    public async Task Cache_expires_in_overflow_saturates_the_deadline_and_caches(long expiresIn, bool highTimestamp)
    {
        var src = new CountingSource { ExpiresIn = expiresIn, DelayMs = 0 };
        TimeProvider clock = highTimestamp ? new ManualClock { Ticks = long.MaxValue / 2 } : TimeProvider.System;
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 30, clock: clock);
        var first = await p.GetAccessTokenAsync();
        Assert.Equal(first, await p.GetAccessTokenAsync());
        Assert.Equal(1, src.Calls);
    }

    // Covers the non-null side of `clock ?? TimeProvider.System` (ctor injects the caller's clock).
    [Fact]
    public async Task Explicit_clock_injected_and_used()
    {
        var src = new CountingSource();
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 0, clock: TimeProvider.System);
        var a = await p.GetAccessTokenAsync();
        var b = await p.GetAccessTokenAsync();
        Assert.Equal(a, b);
        Assert.Equal(1, src.Calls); // injected clock still drives the fresh-cache path
    }

    [Fact]
    public async Task CachedSnapshotToStringDoesNotLeakToken()
    {
        var src = new CountingSource { FixedToken = "CANARY-DOTNET-CACHED-AT" };
        var p = new ClientCredentialsTokenProvider(src, skewSeconds: 0);
        await p.GetAccessTokenAsync();

        var field = typeof(ClientCredentialsTokenProvider).GetField("_cache", BindingFlags.NonPublic | BindingFlags.Instance);
        Assert.NotNull(field);
        var cached = field.GetValue(p);
        Assert.NotNull(cached);
        var result = cached.ToString();
        Assert.DoesNotContain("CANARY-DOTNET-CACHED-AT", result);
        Assert.Contains("***", result);
    }

    // ── A success status whose body carries an OAuth error (registry auth-2xx-error-code-divergent): the provider fails with
    // the grant's error and caches nothing — the next call asks the token endpoint again. ──

    private const string TokenPath = "/realms/r/protocol/openid-connect/token";
    private const string TokenB1 = """{"error":"invalid_grant","error_description":"d"}""";
    private const string TokenB2 = """{"error":"invalid_grant","access_token":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ4In0.c2lnbmF0dXJlLXZhbHVl","token_type":"Bearer","expires_in":300}""";
    private const string NextAccessToken = "next-access-token";

    [Theory]
    [InlineData(TokenB1)]
    [InlineData(TokenB2)]
    public async Task SuccessStatusOAuthError_fails_the_provider_and_caches_nothing(string body)
    {
        using var idp = WireMockServer.Start();
        AnswerToken(idp, body);
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "zebrasecretjk" });
        var provider = new ClientCredentialsTokenProvider(kc.Auth);

        var refused = await Assert.ThrowsAsync<KeycloakAuthException>(() => provider.GetAccessTokenAsync());
        Assert.Equal("invalid_grant", refused.OAuthError);
        Assert.Equal("Client credentials grant failed: invalid_grant", refused.Message);

        AnswerToken(idp, $$"""{"access_token":"{{NextAccessToken}}","token_type":"Bearer","expires_in":300}""");
        Assert.Equal(NextAccessToken, await provider.GetAccessTokenAsync());
        Assert.Equal(2, idp.LogEntries.Count(e => e.RequestMessage?.Path == TokenPath));
    }

    /// <summary>The token endpoint answers 200 with <paramref name="body"/>; whatever it answered before is gone.</summary>
    private static void AnswerToken(WireMockServer idp, string body)
    {
        idp.ResetMappings();
        idp.Given(Request.Create().WithPath(TokenPath).UsingPost())
           .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json").WithBody(body));
    }
}
