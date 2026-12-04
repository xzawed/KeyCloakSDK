using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;
using Xunit;
using Xzawed.Keycloak;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// Introspection Content-Type. An OAuth <c>error</c> is the auth error's code at any status, whatever the label.
/// A 200 that does not name one is a result only when the media type is <c>application/json</c>.
/// </summary>
[Trait("Category", "Unit")]
public sealed class IntrospectionContentTypeTests
{
    private const string Suffix = "introspection response Content-Type is not application/json";
    private const string Secret = "zebrasecretjk";
    private const string Err = """{"error":"invalid_client","error_description":"x"}""";
    private const string Active = """{"active":true,"sub":"u1"}""";

    /// <summary>cell → (status, Content-Type or null for no header, body, "ok", an OAuth code, "suffix", or "secret").</summary>
    private static readonly Dictionary<string, (int Status, string? ContentType, string Body, string Want)> Cells = new(StringComparer.Ordinal)
    {
        ["a1"] = (400, "application/json", Err, "invalid_client"),
        ["a2"] = (400, "text/plain", Err, "invalid_client"),
        ["a3"] = (400, null, Err, "invalid_client"),
        ["a4"] = (401, "text/plain", Err, "invalid_client"),
        ["b2"] = (201, "text/plain", Err, "invalid_client"),
        ["c1"] = (503, "text/plain", Err, "invalid_client"),
        ["d1"] = (200, "text/plain", Err, "invalid_client"),
        ["d0"] = (200, "application/json", Active, "ok"),
        ["d3"] = (200, "application/json; charset=utf-8", Active, "ok"),
        ["d8"] = (200, "APPLICATION/JSON", Active, "ok"),
        ["d2"] = (200, "text/plain", Active, "suffix"),
        ["d7"] = (200, "text/html", Active, "suffix"),
        ["d4"] = (200, null, Active, "suffix"),
        ["d9"] = (200, "application/jsonx", Active, "suffix"),
        ["d10"] = (200, "text/plain;charset=application/json", Active, "suffix"),
        ["d5"] = (200, "text/plain", "error=invalid_client", "suffix"),
        ["d6"] = (200, "application/x-www-form-urlencoded", "active=true&sub=u1", "suffix"),
        ["e4"] = (400, "text/plain", "{\"error\":\"" + Secret + "\"}", "secret"),
        ["e2"] = (200, "text/plain", "{\"error\":\"" + Secret + "\"}", "secret"),
        // An `error` that is null or "" does not name one, so a non-JSON 200 is the content-type refusal. A non-string
        // names one and fails like a 400, with no code, ahead of that refusal.
        ["n0"] = (200, "text/plain", """{"error":""}""", "suffix"),
        ["n1"] = (200, "text/plain", """{"error":null}""", "suffix"),
        ["n2"] = (200, "text/plain", """{"error":1}""", "named"),
    };

    public static IEnumerable<object[]> Rows => Cells.Keys.Select(name => new object[] { name });

    [Theory]
    [MemberData(nameof(Rows))]
    public async Task Introspection_content_type(string cell)
    {
        var (status, contentType, body, want) = Cells[cell];
        using var idp = new RawIdp(status, contentType, Encoding.UTF8.GetBytes(body));
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = "r", ClientId = "c", ClientSecret = Secret });

        IntrospectionResult? result = null;
        Exception? error = null;
        try { result = await kc.Auth.IntrospectAsync("tok"); }
        catch (Exception e) { error = e; }

        if (want == "ok")
        {
            Assert.Null(error);
            Assert.NotNull(result);
            Assert.True(result.Active);
            return;
        }

        var auth = Assert.IsType<KeycloakAuthException>(error);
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

        if (want == "named")
        {
            Assert.Null(auth.OAuthError);
            Assert.EndsWith("error is not a JSON string", auth.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(Suffix, auth.Message, StringComparison.Ordinal);
            return;
        }

        Assert.Equal(want, auth.OAuthError);
    }

    /// <summary>D3. A 200 whose media type is not application/json ends with the Content-Type sentence, whatever the
    /// body made the introspection parser throw. The same body labelled application/json keeps the body sentence.</summary>
    public static IEnumerable<object[]> NonJson200Rows()
    {
        // SUR is a backslash literal plus ud800 — an editor must not decode it into a character.
        var sur = "\\" + "ud800";
        byte[] U(string s) => Encoding.UTF8.GetBytes(s);
        var surValue = U("{\"active\":true,\"sub\":\"u1\",\"x\":\"" + sur + "\"}");
        var surName = U("{\"error\":\"invalid_grant\",\"" + sur + "\":1}");
        var exp = U("{\"active\":true,\"sub\":\"u1\",\"exp\":\"word\"}");
        var empty = Array.Empty<byte>();
        var str = U("\"x\"");
        const string typeMsg = "Token introspection failed: introspection response Content-Type is not application/json";
        const string undec = "Token introspection failed: response body is not a decodable JSON object";
        const string conv = "Token introspection failed: response body holds a value that could not be converted (HTTP 200)";
        (string Name, string Type, byte[] Body, string Want)[] rows =
        {
            ("empty/plain", "text/plain", empty, typeMsg),
            ("empty/json", "application/json", empty, undec),
            ("string/plain", "text/plain", str, typeMsg),
            ("string/json", "application/json", str, undec),
            ("sur-value/plain", "text/plain", surValue, typeMsg),
            ("sur-value/json", "application/json", surValue, undec),
            ("sur-value/none", "-", surValue, typeMsg),
            ("sur-value/none-as-json", "application/json", surValue, undec),
            ("sur-name/plain", "text/plain", surName, typeMsg),
            ("sur-name/json", "application/json", surName, undec),
            ("exp/plain", "text/plain", exp, typeMsg),
            ("exp/json", "application/json", exp, conv),
        };
        return rows.Select(r => new object[] { r.Name, r.Type, r.Body, r.Want });
    }

    [Theory]
    [MemberData(nameof(NonJson200Rows))]
    public async Task NonJson200_content_type_wins(string name, string contentType, byte[] body, string want)
    {
        _ = name;
        using var idp = new RawIdp(200, contentType == "-" ? null : contentType, body);
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = "r", ClientId = "c", ClientSecret = Secret });

        Exception? error = null;
        try { _ = await kc.Auth.IntrospectAsync("tok"); }
        catch (Exception e) { error = e; }

        var auth = Assert.IsType<KeycloakAuthException>(error);
        Assert.Null(auth.OAuthError);
        Assert.Equal(want, auth.Message);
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

    /// <summary>An HTTP/1.1 IdP on a raw socket that answers every request with exactly one status, <c>Content-Type</c> (none
    /// when null) and body — one request per connection. Copied from <see cref="TokenContentTypeTests"/> so a missing header
    /// stays missing.</summary>
    private sealed class RawIdp : IDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _cts = new();
        private readonly byte[] _answer;
        private readonly ConcurrentQueue<Task> _served = new();
        private readonly Task _loop;

        public RawIdp(int status, string? contentType, byte[] body)
        {
            var head = $"HTTP/1.1 {status} X\r\n" + (contentType is null ? "" : $"Content-Type: {contentType}\r\n")
                       + $"Content-Length: {body.Length.ToString(CultureInfo.InvariantCulture)}\r\nConnection: close\r\n\r\n";
            _answer = Encoding.ASCII.GetBytes(head).Concat(body).ToArray();
            _listener.Start();
            Url = $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}";
            _loop = Task.Run(AcceptLoopAsync);
        }

        public string Url { get; }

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
                    await ReadRequestAsync(stream);
                    await stream.WriteAsync(_answer, _cts.Token);
                    await stream.FlushAsync(_cts.Token);
                }
                catch (Exception e) when (e is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
                {
                    // The client went away.
                }
            }
        }

        private async Task ReadRequestAsync(NetworkStream stream)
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
            var length = Encoding.ASCII.GetString(buf.GetBuffer(), 0, headEnd).Split("\r\n").Skip(1).Select(l => l.Split(':', 2))
                .Where(kv => kv.Length == 2 && kv[0].Trim().Equals("Content-Length", StringComparison.OrdinalIgnoreCase))
                .Select(kv => int.Parse(kv[1].Trim(), CultureInfo.InvariantCulture)).FirstOrDefault();
            while (buf.Length - (headEnd + 4) < length)
            {
                var n = await stream.ReadAsync(chunk, _cts.Token);
                if (n == 0)
                    throw new IOException("request ended before its body");
                buf.Write(chunk, 0, n);
            }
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
