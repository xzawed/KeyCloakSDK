using System.Diagnostics;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// X-02 — callers that arrive while a grant is in flight join it and receive its outcome: the same token, or an error of the
/// same class and message. They do not queue to run grants of their own one after another (5 callers against a grant that
/// failed after 1 s took about 5 s). A caller arriving after the grant completed starts a new one when the cache is empty;
/// nothing negative is cached.
/// </summary>
[Trait("Category", "Unit")]
public sealed class TokenProviderSharedGrantTests : IDisposable
{
    private const string TokenPath = "/realms/r/protocol/openid-connect/token";
    private const int DelayMs = 1000;
    private const int Callers = 5;

    private readonly WireMockServer _idp = WireMockServer.Start();

    public void Dispose() => _idp.Dispose();

    private int Grants => _idp.LogEntries.Count(e => e.RequestMessage?.Path == TokenPath);

    private KeycloakClient Client() =>
        KeycloakClient.Create(new KeycloakConfig { ServerUrl = _idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" });

    private void AnswerGrant(int status, string body, int delayMs = DelayMs)
    {
        _idp.ResetMappings();
        var response = Response.Create().WithStatusCode(status).WithHeader("Content-Type", "application/json").WithBody(body);
        _idp.Given(Request.Create().WithPath(TokenPath).UsingPost())
            .RespondWith(delayMs > 0 ? response.WithDelay(delayMs) : response);   // WithDelay refuses 0
    }

    [Fact]
    public async Task Shared_grant_failure_reaches_every_concurrent_caller_from_one_request()
    {
        AnswerGrant(401, """{"error":"invalid_client","error_description":"bad"}""");
        using var kc = Client();
        var provider = new ClientCredentialsTokenProvider(kc.Auth);

        var clock = Stopwatch.StartNew();
        var calls = Enumerable.Range(0, Callers).Select(_ => Task.Run(() => provider.GetAccessTokenAsync())).ToArray();
        var errors = new List<Exception>();
        foreach (var call in calls)
            errors.Add((await Record.ExceptionAsync(() => call))!);
        clock.Stop();

        Assert.All(errors, e => Assert.NotNull(e));
        Assert.All(errors, e => Assert.Equal(errors[0].GetType(), e.GetType()));
        Assert.All(errors, e => Assert.Equal(errors[0].Message, e.Message));
        Assert.IsType<KeycloakAuthException>(errors[0]);
        Assert.True(clock.ElapsedMilliseconds < 2 * DelayMs, $"took {clock.ElapsedMilliseconds} ms");
        Assert.Equal(1, Grants);

        // After that grant completed, the cache is still empty: the next caller grants again (no negative caching).
        AnswerGrant(200, """{"access_token":"tok-after","token_type":"Bearer","expires_in":300}""", 0);
        Assert.Equal("tok-after", await provider.GetAccessTokenAsync());
        Assert.Equal(2, _idp.LogEntries.Count(e => e.RequestMessage?.Path == TokenPath));
    }

    [Fact]
    public async Task Shared_grant_success_gives_every_concurrent_caller_the_same_token_from_one_request()
    {
        AnswerGrant(200, """{"access_token":"tok-shared","token_type":"Bearer","expires_in":300}""");
        using var kc = Client();
        var provider = new ClientCredentialsTokenProvider(kc.Auth);

        var clock = Stopwatch.StartNew();
        var tokens = await Task.WhenAll(Enumerable.Range(0, Callers).Select(_ => Task.Run(() => provider.GetAccessTokenAsync())));
        clock.Stop();

        Assert.All(tokens, t => Assert.Equal("tok-shared", t));
        Assert.True(clock.ElapsedMilliseconds < 2 * DelayMs, $"took {clock.ElapsedMilliseconds} ms");
        Assert.Equal(1, Grants);
    }

    // A caller that gives up waiting ends with its own cancellation; the grant it joined runs on and serves the others.
    [Fact]
    public async Task Shared_grant_is_not_cancelled_by_one_callers_token()
    {
        var source = new GatedSource();
        var provider = new ClientCredentialsTokenProvider(source);
        using var cts = new CancellationTokenSource();

        var leaver = provider.GetAccessTokenAsync(cts.Token);
        var stayer = provider.GetAccessTokenAsync();
        await source.Started.Task;          // the grant is under way
        cts.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => leaver);
        source.Release.SetResult();

        Assert.Equal("tok-shared", await stayer);
        Assert.Equal(1, source.Calls);
    }

    private sealed class GatedSource : ITokenSource
    {
        public int Calls;
        public TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public async Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
        {
            Interlocked.Increment(ref Calls);
            Started.TrySetResult();
            await Release.Task.WaitAsync(ct).ConfigureAwait(false);
            return TokenSet.Create("tok-shared", "Bearer", 300, null, null, null, 0);
        }
    }

    // An already-cancelled caller with nothing cached starts no grant.
    [Fact]
    public async Task Shared_grant_is_not_started_for_a_cancelled_caller()
    {
        AnswerGrant(200, """{"access_token":"tok","token_type":"Bearer","expires_in":300}""", 0);
        using var kc = Client();
        var provider = new ClientCredentialsTokenProvider(kc.Auth);

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => provider.GetAccessTokenAsync(new CancellationToken(true)));
        Assert.Equal(0, Grants);
    }

    // A source that throws before returning a task is that grant's failure too — shared, and not cached.
    [Fact]
    public async Task Shared_grant_failure_thrown_synchronously_is_not_cached()
    {
        var calls = 0;
        var provider = new ClientCredentialsTokenProvider(new ThrowingSource(() => ++calls));
        var first = await Assert.ThrowsAsync<InvalidOperationException>(() => provider.GetAccessTokenAsync());
        var second = await Assert.ThrowsAsync<InvalidOperationException>(() => provider.GetAccessTokenAsync());
        Assert.Equal("source down 1", first.Message);
        Assert.Equal("source down 2", second.Message);
    }

    private sealed class ThrowingSource(Func<int> count) : ITokenSource
    {
        public Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default) =>
            throw new InvalidOperationException($"source down {count()}");
    }
}

/// <summary>
/// X-02 — a shared grant that fails after every caller joined on it has cancelled its wait leaves a faulted task nobody
/// awaits. The provider observes it, so <see cref="TaskScheduler.UnobservedTaskException"/> never carries that grant's error.
/// The event is process-wide, so this collection runs alone, and only this grant's error (a unique message) counts.
/// </summary>
[Collection(UnobservedTaskCollection.Name)]
[Trait("Category", "Unit")]
public sealed class TokenProviderSharedGrantUnobservedTests
{
    [Fact]
    public async Task Shared_grant_failure_after_every_caller_cancelled_is_not_an_unobserved_task_exception()
    {
        var marker = $"shared grant failed {Guid.NewGuid():N}";
        var unobserved = new List<string>();
        void OnUnobserved(object? sender, UnobservedTaskExceptionEventArgs e)
        {
            lock (unobserved)
                unobserved.AddRange(e.Exception.Flatten().InnerExceptions.Select(x => x.Message));
        }

        TaskScheduler.UnobservedTaskException += OnUnobserved;
        try
        {
            await CancelEveryCallerThenFailTheGrantAsync(marker);
            for (var i = 0; i < 3; i++)
            {
                GC.Collect();
                GC.WaitForPendingFinalizers();
                GC.Collect();
            }
        }
        finally
        {
            TaskScheduler.UnobservedTaskException -= OnUnobserved;
        }

        lock (unobserved)
            Assert.DoesNotContain(marker, unobserved);
    }

    /// <summary>Not inlined, so nothing it creates — provider, flight, caller task — is still referenced when the test
    /// collects.</summary>
    [System.Runtime.CompilerServices.MethodImpl(System.Runtime.CompilerServices.MethodImplOptions.NoInlining)]
    private static async Task CancelEveryCallerThenFailTheGrantAsync(string marker)
    {
        var source = new FailingGatedSource(marker);
        var provider = new ClientCredentialsTokenProvider(source);
        using var cts = new CancellationTokenSource();

        var leaver = provider.GetAccessTokenAsync(cts.Token);
        await source.Started.Task;
        cts.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => leaver);
        source.Release.SetResult();
        // The grant fails on another thread; its outcome is published right after the throw.
        Assert.True(SpinWait.SpinUntil(() => source.Failed, TimeSpan.FromSeconds(5)), "the grant never ran to its failure");
        await Task.Delay(200);
    }

    private sealed class FailingGatedSource(string message) : ITokenSource
    {
        public TaskCompletionSource Started { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new();
        public bool Failed { get; private set; }

        public async Task<TokenSet> ClientCredentialsTokenAsync(CancellationToken ct = default)
        {
            Started.TrySetResult();
            await Release.Task.ConfigureAwait(false);
            Failed = true;
            throw new InvalidOperationException(message);
        }
    }
}

/// <summary><see cref="TaskScheduler.UnobservedTaskException"/> is process-wide — this collection runs alone, after every
/// parallel one.</summary>
[CollectionDefinition(Name, DisableParallelization = true)]
public sealed class UnobservedTaskCollection
{
    public const string Name = "unobserved task exception (runs alone)";
}
