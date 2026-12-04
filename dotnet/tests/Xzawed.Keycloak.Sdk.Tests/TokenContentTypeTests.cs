using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// A 200 token response is used only when it is labelled <c>application/json</c> (RFC 6749 §5.1).
/// </summary>
/// <remarks>
/// <para>Measured on main 9b1b097d: a 200 token response labelled <c>text/plain</c> was taken as a token by the three grants
/// and the provider — Duende reads the body as JSON whatever its label. The rule, the same cells in every lane that posts to
/// the token endpoint:</para>
/// <para>C-T1 — an error status (201, 4xx, 5xx) whose body is a JSON object carries its <c>error</c> under the OAuth-code rule
/// whatever the <c>Content-Type</c>, no header included. C-T2 — a 200 whose body is a JSON object with an <c>error</c> that is
/// not null or <c>""</c> fails like the 400 carrying it, whatever the <c>Content-Type</c>; it is judged before C-T3, so the code
/// is carried. C-T3 — any other 200 succeeds only when its media type (the text before the first <c>;</c>, trimmed, ASCII case
/// ignored) is exactly <c>application/json</c>; otherwise <see cref="KeycloakAuthException"/> with no code, its message ending
/// in <c>token response Content-Type is not application/json</c> — the received value is never echoed.</para>
/// <para>The fake IdP is a raw socket so the <c>Content-Type</c> header can be absent (cells a3 and d4). Introspection and the
/// admin facade's own fetch are not this rule's (the admin fetch is the provider's, P2).</para>
/// </remarks>
[Trait("Category", "Unit")]
public sealed class TokenContentTypeTests
{
    private const string Suffix = "token response Content-Type is not application/json";
    private const string Err = """{"error":"invalid_grant","error_description":"x"}""";
    private const string Tok = """{"access_token":"t","token_type":"Bearer","expires_in":60}""";

    /// <summary>cell → (status, Content-Type or null for no header, body, the code the error carries — "ok" for a success,
    /// null for a refusal with no code).</summary>
    private static readonly Dictionary<string, (int Status, string? ContentType, string Body, string? Want)> Cells = new(StringComparer.Ordinal)
    {
        ["a1 400 application/json ERR"] = (400, "application/json", Err, "invalid_grant"),
        ["a2 400 text/plain ERR"] = (400, "text/plain", Err, "invalid_grant"),
        ["a3 400 no header ERR"] = (400, null, Err, "invalid_grant"),
        ["b2 201 text/plain ERR"] = (201, "text/plain", Err, "invalid_grant"),
        ["c1 503 text/plain ERR"] = (503, "text/plain", Err, "invalid_grant"),
        ["d1 200 text/plain ERR"] = (200, "text/plain", Err, "invalid_grant"),
        ["d2 200 text/plain TOK"] = (200, "text/plain", Tok, null),
        ["d3 200 application/json; charset=utf-8 TOK"] = (200, "application/json; charset=utf-8", Tok, "ok"),
        ["d4 200 no header TOK"] = (200, null, Tok, null),
        ["d0 200 application/json TOK"] = (200, "application/json", Tok, "ok"),
    };

    /// <summary>Every public method that posts to the token endpoint — P1 client credentials, P2 the provider, P3 refresh, P4
    /// the code exchange (no nonce: no id_token is checked here).</summary>
    private static readonly Dictionary<string, Func<KeycloakClient, Task<string>>> Paths = new(StringComparer.Ordinal)
    {
        ["P1 ClientCredentialsTokenAsync"] = async kc => (await kc.Auth.ClientCredentialsTokenAsync()).AccessToken,
        ["P2 ClientCredentialsTokenProvider"] = async kc => await new ClientCredentialsTokenProvider(kc.Auth).GetAccessTokenAsync(),
        ["P3 RefreshAsync"] = async kc => (await kc.Auth.RefreshAsync("rt-sent")).AccessToken,
        ["P4 ExchangeCodeAsync"] = async kc => (await kc.Auth.ExchangeCodeAsync("code-sent", "https://app/cb", new string('v', 43))).AccessToken,
    };

    public static IEnumerable<object[]> Rows =>
        from path in Paths.Keys from cell in Cells.Keys select new object[] { path, cell };

    [Theory]
    [MemberData(nameof(Rows))]
    public async Task Token_content_type_cell(string path, string cell)
    {
        var (status, contentType, body, want) = Cells[cell];
        using var idp = new RawIdp(status, contentType, Encoding.UTF8.GetBytes(body));
        using var kc = KeycloakClient.Create(new KeycloakConfig { ServerUrl = idp.Url, Realm = "r", ClientId = "c", ClientSecret = "s3cr3t-value" });

        string? result = null;
        Exception? error = null;
        try { result = await Paths[path](kc); }
        catch (Exception e) { error = e; }

        if (want == "ok")
        {
            Assert.Null(error);
            Assert.Equal("t", result);
            return;
        }
        var auth = Assert.IsType<KeycloakAuthException>(error);
        Assert.Equal(want, auth.OAuthError);
        if (want is null)
        {
            Assert.EndsWith(Suffix, auth.Message, StringComparison.Ordinal);
            Assert.DoesNotContain("text/plain", auth.Message, StringComparison.Ordinal);
            Assert.Equal(200, auth.StatusCode);
        }
    }

    /// <summary>An HTTP/1.1 IdP on a raw socket that answers every request with exactly one status, <c>Content-Type</c> (none
    /// when null) and body — one request per connection.</summary>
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
