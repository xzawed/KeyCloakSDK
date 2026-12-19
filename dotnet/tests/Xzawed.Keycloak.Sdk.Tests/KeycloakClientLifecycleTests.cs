using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>Registry <c>audit-1218-lifecycle-races</c>: <see cref="KeycloakClient.AdminAsync"/> against Dispose /
/// DisposeAsync. After dispose, AdminAsync throws <c>ObjectDisposedException(nameof(KeycloakClient))</c> — never a disposed
/// cached facade, never the gate's own ObjectDisposedException. A facade built while the client is disposed is disposed
/// exactly once, and its builder gets the ObjectDisposedException. The build is held open through the
/// <see cref="KeycloakClient.AdminFactory"/> seam with TaskCompletionSources — no sleeps.</summary>
public class KeycloakClientLifecycleTests
{
    /// <summary>A guard so a wait that would hang on the defect fails instead. Not used as synchronisation.</summary>
    private static readonly TimeSpan Hang = TimeSpan.FromSeconds(10);

    private static KeycloakClient NewClient() => KeycloakClient.Create(new KeycloakConfig
    { ServerUrl = "https://kc.example.com", Realm = "r", ClientId = "c", ClientSecret = "s" });

    /// <summary>An HttpClient that counts how many times it is disposed — the facade owns one, so this counts the
    /// facade's disposals.</summary>
    private sealed class CountingHttpClient : HttpClient
    {
        private int _disposals;
        public int Disposals => Volatile.Read(ref _disposals);

        public CountingHttpClient() => BaseAddress = new Uri("https://kc.example.com/");

        protected override void Dispose(bool disposing)
        {
            if (disposing) Interlocked.Increment(ref _disposals);
            base.Dispose(disposing);
        }
    }

    private static (AdminClient Admin, CountingHttpClient Http) NewAdmin()
    {
        var http = new CountingHttpClient();
        return (AdminClient.Over(http, "r"), http);
    }

    private static void AssertClientDisposed(ObjectDisposedException ex) =>
        Assert.Equal(nameof(KeycloakClient), ex.ObjectName);

    [Fact]
    public async Task AdminAfterDispose_does_not_hand_back_the_cached_facade()
    {
        var (admin, http) = NewAdmin();
        var kc = NewClient();
        kc.AdminFactory = (_, _) => Task.FromResult(admin);
        Assert.Same(admin, await kc.AdminAsync());

        kc.Dispose();

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => kc.AdminAsync()));
        Assert.Equal(1, http.Disposals);
    }

    [Fact]
    public async Task AdminAfterDispose_async_does_not_hand_back_the_cached_facade()
    {
        var (admin, http) = NewAdmin();
        var kc = NewClient();
        kc.AdminFactory = (_, _) => Task.FromResult(admin);
        Assert.Same(admin, await kc.AdminAsync());

        await kc.DisposeAsync();

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => kc.AdminAsync()));
        Assert.Equal(1, http.Disposals);
    }

    /// <summary>Never built: the client's own ObjectDisposedException, not the gate's (whose ObjectName is null), and no
    /// build is attempted.</summary>
    [Fact]
    public async Task AdminAfterDispose_before_any_build_throws_the_clients_ObjectDisposedException()
    {
        var builds = 0;
        var kc = NewClient();
        kc.AdminFactory = (_, _) => { builds++; return Task.FromResult(NewAdmin().Admin); };

        await kc.DisposeAsync();

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => kc.AdminAsync()));
        Assert.Equal(0, builds);
    }

    [Fact]
    public async Task AdminAfterDispose_dispose_is_idempotent_and_disposes_the_facade_once()
    {
        var (admin, http) = NewAdmin();
        var kc = NewClient();
        kc.AdminFactory = (_, _) => Task.FromResult(admin);
        await kc.AdminAsync();

        kc.Dispose();
        kc.Dispose();
        await kc.DisposeAsync();

        Assert.Equal(1, http.Disposals);
        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => kc.AdminAsync()));
    }

    /// <summary>Dispose runs while the build is in flight (the facade is not stored yet, so Dispose cannot see it). The
    /// build then completes: the facade is disposed once, by the builder, and the builder gets the client's
    /// ObjectDisposedException — not the gate's from its Release.</summary>
    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task DisposeDuringAdminCreation_disposes_the_new_facade_once_and_throws(bool disposeAsync)
    {
        var (admin, http) = NewAdmin();
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finish = new TaskCompletionSource<AdminClient>(TaskCreationOptions.RunContinuationsAsynchronously);
        var kc = NewClient();
        kc.AdminFactory = (_, _) => { entered.SetResult(); return finish.Task; };

        var building = kc.AdminAsync();
        await entered.Task.WaitAsync(Hang);
        if (disposeAsync) await kc.DisposeAsync(); else kc.Dispose();
        Assert.Equal(0, http.Disposals);       // not stored yet — Dispose had nothing to dispose
        finish.SetResult(admin);

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => building.WaitAsync(Hang)));
        Assert.Equal(1, http.Disposals);
        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => kc.AdminAsync()));
        Assert.Equal(1, http.Disposals);
    }

    /// <summary>A second caller queued at the gate behind the build gets the client's ObjectDisposedException once the
    /// build lets go — it neither hangs on a disposed gate nor starts a second build.</summary>
    [Fact]
    public async Task DisposeDuringAdminCreation_queued_caller_gets_ObjectDisposedException()
    {
        var builds = 0;
        var (admin, http) = NewAdmin();
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finish = new TaskCompletionSource<AdminClient>(TaskCreationOptions.RunContinuationsAsynchronously);
        var kc = NewClient();
        kc.AdminFactory = (_, _) => { builds++; entered.TrySetResult(); return finish.Task; };

        var first = kc.AdminAsync();
        await entered.Task.WaitAsync(Hang);
        var queued = kc.AdminAsync();          // the gate is held: this one waits at it
        Assert.False(queued.IsCompleted);
        kc.Dispose();
        finish.SetResult(admin);

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => first.WaitAsync(Hang)));
        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => queued.WaitAsync(Hang)));
        Assert.Equal(1, builds);
        Assert.Equal(1, http.Disposals);
    }

    /// <summary>A build that fails because the client was disposed under it (its HttpClient is gone) reports the
    /// disposal, not the transport failure the disposal caused.</summary>
    [Fact]
    public async Task DisposeDuringAdminCreation_failed_build_throws_ObjectDisposedException()
    {
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finish = new TaskCompletionSource<AdminClient>(TaskCreationOptions.RunContinuationsAsynchronously);
        var kc = NewClient();
        kc.AdminFactory = (_, _) => { entered.SetResult(); return finish.Task; };

        var building = kc.AdminAsync();
        await entered.Task.WaitAsync(Hang);
        kc.Dispose();
        finish.SetException(new HttpRequestException("connection torn down"));

        AssertClientDisposed(await Assert.ThrowsAsync<ObjectDisposedException>(() => building.WaitAsync(Hang)));
    }

    /// <summary>Control for the failed-build test: on a live client a failed build still surfaces its own failure.</summary>
    [Fact]
    public async Task DisposeDuringAdminCreation_control_live_client_failed_build_keeps_its_failure()
    {
        await using var kc = NewClient();
        kc.AdminFactory = (_, _) => Task.FromException<AdminClient>(new HttpRequestException("down"));

        await Assert.ThrowsAsync<HttpRequestException>(() => kc.AdminAsync());
    }

    /// <summary>Real concurrency, no ordering imposed: whichever side wins, the facade built is disposed exactly once, and
    /// the caller gets either that facade (built before the disposal) or the client's ObjectDisposedException.</summary>
    [Fact]
    public async Task DisposeDuringAdminCreation_race_disposes_each_built_facade_exactly_once()
    {
        for (var i = 0; i < 300; i++)
        {
            CountingHttpClient? built = null;
            var kc = NewClient();
            kc.AdminFactory = async (_, _) =>
            {
                await Task.Yield();
                var (admin, http) = NewAdmin();
                built = http;
                return admin;
            };
            var start = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

            var caller = Task.Run(async () => { await start.Task; return await kc.AdminAsync(); });
            var disposer = Task.Run(async () => { await start.Task; kc.Dispose(); });
            start.SetResult();
            await disposer.WaitAsync(Hang);

            try
            {
                await caller.WaitAsync(Hang);
            }
            catch (ObjectDisposedException ex)
            {
                AssertClientDisposed(ex);
            }

            if (built is { } http) Assert.Equal(1, http.Disposals);
        }
    }
}
