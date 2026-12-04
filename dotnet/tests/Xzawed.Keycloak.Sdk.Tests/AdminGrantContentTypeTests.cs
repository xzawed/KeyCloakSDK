using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The admin facade's own client-credentials grant. A 200 token is used only when it is labelled
/// <c>application/json</c>; a refusal carries no code, ends with the token suffix, and sends no admin request.
/// An OAuth <c>error</c> is still the code, at any Content-Type.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminGrantContentTypeTests
{
    private const string Suffix = "token response Content-Type is not application/json";
    private const string Secret = "zebrasecretjk";
    private const string Access = "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9.c2ln";
    private const string Tok = "{\"access_token\":\"" + Access + "\",\"token_type\":\"Bearer\",\"expires_in\":300}";
    private const string Err = """{"error":"invalid_client"}""";

    /// <summary>cell → (status, Content-Type or null, body, "ok", an OAuth code, "suffix", or "secret").</summary>
    private static readonly Dictionary<string, (int Status, string? ContentType, string Body, string Want)> Cells = new(StringComparer.Ordinal)
    {
        ["g0"] = (200, "application/json", Tok, "ok"),
        ["g3"] = (200, "application/json; charset=utf-8", Tok, "ok"),
        ["g1"] = (200, "text/plain", Tok, "suffix"),
        ["g2"] = (200, null, Tok, "suffix"),
        ["g4"] = (200, "text/html", Tok, "suffix"),
        ["g8"] = (200, "text/plain;charset=application/json", Tok, "suffix"),
        ["g5"] = (200, "text/plain", Err, "invalid_client"),
        ["g6"] = (400, "text/plain", Err, "invalid_client"),
        ["g7"] = (200, "text/plain", "{\"error\":\"" + Secret + "\"}", "secret"),
    };

    public static IEnumerable<object[]> Rows => Cells.Keys.Select(name => new object[] { name });

    [Theory]
    [MemberData(nameof(Rows))]
    public async Task Admin_grant_content_type(string cell)
    {
        var (status, contentType, body, want) = Cells[cell];
        using var idp = new GrantIdp(status, contentType, Encoding.UTF8.GetBytes(body));
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = "r", ClientId = "c", ClientSecret = Secret });

        Exception? error = null;
        try
        {
            var admin = await kc.AdminAsync();
            _ = await admin.Users.SearchAsync("", 0, 1);
        }
        catch (Exception e) { error = e; }

        if (want == "ok")
        {
            Assert.Null(error);
            Assert.Equal(1, idp.AdminRequests);
            return;
        }

        var auth = Assert.IsType<KeycloakAuthException>(error);
        Assert.Equal(0, idp.AdminRequests);
        if (want == "suffix")
        {
            Assert.Null(auth.OAuthError);
            Assert.EndsWith(Suffix, auth.Message, StringComparison.Ordinal);
            Assert.DoesNotContain("text/plain", auth.Message, StringComparison.Ordinal);
            if (contentType is not null)
                Assert.DoesNotContain(contentType, auth.Message, StringComparison.Ordinal);
            return;
        }

        if (want == "secret")
        {
            Assert.Null(auth.OAuthError);
            foreach (var text in Renderings(auth))
                Assert.DoesNotContain(Secret, text, StringComparison.Ordinal);
            return;
        }

        Assert.Equal(want, auth.OAuthError);
    }

    private static IEnumerable<string> Renderings(Exception e)
    {
        yield return e.ToString();
        for (var x = e; x is not null; x = x.InnerException)
        {
            yield return x.Message;
            foreach (var p in x.GetType().GetProperties().Where(p => p.DeclaringType?.Namespace?.StartsWith("System", StringComparison.Ordinal) != true))
                yield return p.GetValue(x)?.ToString() ?? "";
        }
    }

    /// <summary>Answers the token endpoint with the cell and a users list with <c>[]</c>. Counts requests whose path contains
    /// <c>/admin/</c>. A missing Content-Type is absent, as in <see cref="TokenContentTypeTests"/>.</summary>
    private sealed class GrantIdp : IDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _cts = new();
        private readonly byte[] _token;
        private readonly byte[] _users;
        private readonly ConcurrentQueue<Task> _served = new();
        private readonly Task _loop;
        private int _admin;

        public GrantIdp(int status, string? contentType, byte[] body)
        {
            _token = Answer(status, contentType, body);
            _users = Answer(200, "application/json", "[]"u8.ToArray());
            _listener.Start();
            Url = $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}";
            _loop = Task.Run(AcceptLoopAsync);
        }

        public string Url { get; }

        public int AdminRequests => Volatile.Read(ref _admin);

        private static byte[] Answer(int status, string? contentType, byte[] body)
        {
            var head = $"HTTP/1.1 {status} X\r\n" + (contentType is null ? "" : $"Content-Type: {contentType}\r\n")
                       + $"Content-Length: {body.Length.ToString(CultureInfo.InvariantCulture)}\r\nConnection: close\r\n\r\n";
            return Encoding.ASCII.GetBytes(head).Concat(body).ToArray();
        }

        private async Task AcceptLoopAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await _listener.AcceptTcpClientAsync(_cts.Token); }
                catch (Exception e) when (e is OperationCanceledException or SocketException or ObjectDisposedException) { return; }
                _served.Enqueue(Task.Run(() => ServeAsync(client)));
            }
        }

        private async Task ServeAsync(TcpClient client)
        {
            using (client)
            {
                try
                {
                    var stream = client.GetStream();
                    var target = await ReadRequestAsync(stream);
                    var answer = _token;
                    if (target.Contains("/admin/", StringComparison.Ordinal))
                    {
                        Interlocked.Increment(ref _admin);
                        answer = _users;
                    }
                    await stream.WriteAsync(answer, _cts.Token);
                    await stream.FlushAsync(_cts.Token);
                }
                catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
                {
                    // The client went away.
                }
            }
        }

        private async Task<string> ReadRequestAsync(NetworkStream stream)
        {
            var buf = new MemoryStream();
            var chunk = new byte[16384];
            int headEnd;
            while ((headEnd = IndexOfHeaderEnd(buf)) < 0)
            {
                var n = await stream.ReadAsync(chunk, _cts.Token);
                if (n == 0)
                    throw new IOException("request ended before its headers");
                buf.Write(chunk, 0, n);
            }
            var head = Encoding.ASCII.GetString(buf.GetBuffer(), 0, headEnd);
            var requestLine = head.Split("\r\n", 2)[0];
            var parts = requestLine.Split(' ');
            var target = parts.Length >= 2 ? parts[1] : "";
            var length = head.Split("\r\n").Skip(1).Select(l => l.Split(':', 2))
                .Where(kv => kv.Length == 2 && kv[0].Trim().Equals("Content-Length", StringComparison.OrdinalIgnoreCase))
                .Select(kv => int.Parse(kv[1].Trim(), CultureInfo.InvariantCulture)).FirstOrDefault();
            while (buf.Length - (headEnd + 4) < length)
            {
                var n = await stream.ReadAsync(chunk, _cts.Token);
                if (n == 0)
                    throw new IOException("request ended before its body");
                buf.Write(chunk, 0, n);
            }
            return target;
        }

        private static int IndexOfHeaderEnd(MemoryStream buf)
        {
            var b = buf.GetBuffer();
            for (var i = 0; i + 3 < buf.Length; i++)
            {
                if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n')
                    return i;
            }
            return -1;
        }

        public void Dispose()
        {
            _cts.Cancel();
            _listener.Stop();
            try { _loop.Wait(TimeSpan.FromSeconds(5)); }
            catch (AggregateException) { /* the accept loop ended on the cancellation */ }
            try { Task.WaitAll(_served.ToArray(), TimeSpan.FromSeconds(5)); }
            catch (AggregateException) { /* a connection ended on the cancellation */ }
            _cts.Dispose();
        }
    }
}
