using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>A consumer <see cref="ITokenSource"/> that never completes used to wedge the provider for good: every later caller
/// joined that grant and none started a new one. One grant now ends 60 seconds after it starts, as in the Go SDK.</summary>
[Trait("Category", "Unit")]
public sealed class TokenProviderSourceDeadlineTests
{
    private const string Late = "token source did not answer within 60 seconds";

    // Timers fire only when the test says so; the timestamp never moves.
    private sealed class ManualTimers : TimeProvider
    {
        public readonly List<(TimeSpan Due, TimerCallback Fire, object? State)> Started = new();
        public int Disposed;
        public override long GetTimestamp() => 1;
        public override ITimer CreateTimer(TimerCallback callback, object? state, TimeSpan dueTime, TimeSpan period)
        {
            Started.Add((dueTime, callback, state));
            return new Handle(this);
        }
        private sealed class Handle(ManualTimers owner) : ITimer
        {
            public bool Change(TimeSpan dueTime, TimeSpan period) => true;
            public void Dispose() => Interlocked.Increment(ref owner.Disposed);
            public ValueTask DisposeAsync() { Dispose(); return default; }
        }
    }

    private sealed class HangingOnce(bool heedsToken) : ITokenSource
    {
        public readonly TaskCompletionSource<TokenSet> First = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public int Calls;
        public Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
        {
            if (Interlocked.Increment(ref Calls) > 1)
                return Task.FromResult(TokenSet.Create("t2", "Bearer", 300, null, null, null, 0));
            return heedsToken ? First.Task.WaitAsync(ct) : First.Task;
        }
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task Source_that_never_completes_fails_its_callers_at_the_deadline_and_the_next_call_asks_again(bool heedsToken)
    {
        var clock = new ManualTimers();
        var src = new HangingOnce(heedsToken);
        var p = new ClientCredentialsTokenProvider(src, clock: clock);

        var calls = new[] { p.GetAccessTokenAsync(), p.GetAccessTokenAsync() };
        var timer = Assert.Single(clock.Started);
        Assert.Equal(TimeSpan.FromSeconds(60), timer.Due);
        Assert.All(calls, c => Assert.False(c.IsCompleted));

        timer.Fire(timer.State);
        foreach (var call in calls)
        {
            var e = await Assert.ThrowsAsync<KeycloakTransportException>(() => call.WaitAsync(TimeSpan.FromSeconds(10)));
            Assert.Equal(Late, e.Message);
        }

        src.First.TrySetResult(TokenSet.Create("late", "Bearer", 300, null, null, null, 0));   // dropped, not cached
        Assert.Equal("t2", await p.GetAccessTokenAsync());
        Assert.Equal("t2", await p.GetAccessTokenAsync());
        Assert.Equal(2, src.Calls);
        Assert.Equal(clock.Started.Count, clock.Disposed);   // no timer outlives its grant
    }

    [Fact]
    public async Task Source_that_cancels_itself_before_the_deadline_keeps_its_own_exception()
    {
        var src = new HangingOnce(heedsToken: false);
        var p = new ClientCredentialsTokenProvider(src, clock: new ManualTimers());
        var call = p.GetAccessTokenAsync();
        src.First.SetCanceled();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => call);
        Assert.Equal("t2", await p.GetAccessTokenAsync());
    }
}
