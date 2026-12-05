using System.Text;
using Keycloak.AuthServices.Sdk.Admin.Models;
using Keycloak.AuthServices.Sdk.Admin.Requests.Users;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// An admin facade read uses a 2xx body only when it is UTF-8 JSON text. A charset parameter has no
/// effect. Anything else is the error a 2xx body that is not JSON already gets, and no message in the
/// chain quotes the body. <see cref="AdminClient.Raw"/> is not a facade read.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminRestCharsetTests
{
    private const string Json = "application/json";
    private const string Note = "bodysecret";
    private const string EAcute = "\u00e9";
    private static readonly byte[] Bom = { 0xEF, 0xBB, 0xBF };
    private static readonly byte[] Bad = { 0xC3, 0x28 };

    private static readonly (string Name, string Path, string Text, Func<AdminClient, Task<string>> Read)[] Surfaces =
    {
        ("Users.Search", "/admin/realms/r/users", User("[{", "}]"),
            async a => (await a.Users.SearchAsync("alice", 0, 10))[0].Username!),
        ("Users.Get", "/admin/realms/r/users/u1", User("{", "}"),
            async a => (await a.Users.GetAsync("u1")).Username!),
        ("Clients.Get", "/admin/realms/r/clients/c1",
            "{\"id\":\"c1\",\"clientId\":\"" + EAcute + "\",\"note\":\"" + Note + "\"}",
            async a => (await a.Clients.GetAsync("c1")).ClientId!),
    };

    private static string User(string open, string close) =>
        open + "\"id\":\"u1\",\"username\":\"" + EAcute + "\",\"note\":\"" + Note + "\"" + close;

    private static readonly (string Name, string ContentType, Func<string, byte[]> Body)[] Used =
    {
        ("charset=utf-16", Json + "; charset=utf-16", Utf8),
        ("charset=utf-32", Json + "; charset=utf-32", Utf8),
        ("charset=utf-16le", Json + "; charset=utf-16le", Utf8),
        ("charset=iso-8859-1", Json + "; charset=iso-8859-1", Utf8),
        ("application/json", Json, Utf8),
        ("charset=utf-8", Json + "; charset=utf-8", Utf8),
    };

    private static readonly (string Name, string ContentType, Func<string, byte[]> Body)[] Refused =
    {
        ("UTF-16LE with charset=utf-16le", Json + "; charset=utf-16le", Utf16Le),
        ("UTF-16LE", Json, Utf16Le),
        ("UTF-16BE with charset=utf-16be", Json + "; charset=utf-16be", Utf16Be),
        ("UTF-16BE", Json, Utf16Be),
        ("leading BOM", Json, text => Bom.Concat(Utf8(text)).ToArray()),
        ("not UTF-8 inside username", Json, text => Swap(Utf8(text), Encoding.UTF8.GetBytes(EAcute), Bad)),
        ("not UTF-8 inside unbound member", Json, BadUnbound),
        ("NUL inside a string", Json, text => Swap(Utf8(text), Encoding.UTF8.GetBytes(EAcute), new byte[] { (byte)'a', 0x00, (byte)'b' })),
        ("not json", Json, _ => "not json"u8.ToArray()),
    };

    public static IEnumerable<object[]> UsedRows() => Rows(Used);

    public static IEnumerable<object[]> RefusedRows() => Rows(Refused);

    private static IEnumerable<object[]> Rows((string Name, string ContentType, Func<string, byte[]> Body)[] cells) =>
        from surface in Surfaces
        from cell in cells
        select new object[] { surface.Name, cell.Name };

    [Theory]
    [MemberData(nameof(UsedRows))]
    public async Task Utf8_body_is_used_whatever_the_charset(string surface, string cell)
    {
        var got = await ReadAsync(surface, cell, Used);
        Assert.Equal(EAcute, got);
    }

    [Theory]
    [MemberData(nameof(RefusedRows))]
    public async Task Body_that_is_not_utf8_json_is_the_not_json_error(string surface, string cell)
    {
        var ex = await Record.ExceptionAsync(() => ReadAsync(surface, cell, Refused));
        Assert.Equal(typeof(KeycloakAdminException), ex?.GetType());
        var admin = Assert.IsType<KeycloakAdminException>(ex);
        Assert.Equal(500, admin.StatusCode);
        Assert.Equal("admin response body could not be decoded", admin.Message);
        for (var e = ex; e is not null; e = e.InnerException)
        {
            Assert.DoesNotContain(Note, e.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(Note, e.ToString(), StringComparison.Ordinal);
        }
    }

    [Fact]
    public async Task Raw_still_uses_a_leading_bom()
    {
        var body = Bom.Concat(Utf8(User("[{", "}]"))).ToArray();
        await using var held = await ClientAsync("/admin/realms/r/users", Json, body);
        var users = await held.Admin.Raw.GetUsersAsync(held.Admin.Realm, new GetUsersRequestParameters { Max = 10 });
        var one = Assert.Single(users);
        Assert.Equal(EAcute, one.Username);
    }

    /// <summary>A 2xx facade read whose declared length outlives the bytes sent is the transport failure.</summary>
    [Fact]
    public async Task A_2xx_cut_short_is_admin_request_failed()
    {
        using var idp = new KeepAliveIdp(_ => AdminResponseBodyTests.Error(200, 1000, chunked: false, stopAfter: 10, closeAtStop: true));
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);

        var ex = await Assert.ThrowsAsync<KeycloakTransportException>(() => admin.Users.SearchAsync("alice", 0, 10));

        Assert.Equal("admin request failed", ex.Message);
    }

    /// <summary>A 2xx facade read that stalls past the admin client's timeout is the timeout.</summary>
    [Fact]
    public async Task A_2xx_that_stalls_past_the_timeout_is_admin_request_timed_out()
    {
        using var idp = new KeepAliveIdp(_ => AdminResponseBodyTests.Error(200, 2L * AdminResponseBodyTests.Cap, chunked: false, stopAfter: 100));
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp, readTimeoutMs: 1000);

        var ex = await Assert.ThrowsAsync<KeycloakTransportException>(() => admin.Users.SearchAsync("alice", 0, 10));

        Assert.Equal("admin request timed out", ex.Message);
    }

    private static async Task<string> ReadAsync(
        string surface,
        string cell,
        (string Name, string ContentType, Func<string, byte[]> Body)[] cells)
    {
        var spec = Surfaces.Single(s => s.Name == surface);
        var chosen = cells.Single(c => c.Name == cell);
        await using var held = await ClientAsync(spec.Path, chosen.ContentType, chosen.Body(spec.Text));
        return await spec.Read(held.Admin);
    }

    private static async Task<Held> ClientAsync(string path, string contentType, byte[] body)
    {
        var idp = WireMockServer.Start();
        idp.Given(Request.Create().WithPath(path).UsingGet()).RespondWith(
            Response.Create().WithStatusCode(200).WithHeader("Content-Type", contentType).WithBody(body));
        var admin = await AdminClient.CreateAsync(
            new KeycloakConfig { ServerUrl = idp.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized(),
            new FixedToken());
        return new Held(admin, idp);
    }

    private static byte[] Utf8(string text) => Encoding.UTF8.GetBytes(text);

    private static byte[] Utf16Le(string text) => Encoding.Unicode.GetBytes(text);

    private static byte[] Utf16Be(string text) => Encoding.BigEndianUnicode.GetBytes(text);

    private static byte[] BadUnbound(string text)
    {
        var i = text.LastIndexOf('}');
        var with = text[..i] + ",\"zz\":\"ZZ\"}" + text[(i + 1)..];
        return Swap(Encoding.UTF8.GetBytes(with), "ZZ"u8.ToArray(), Bad);
    }

    private static byte[] Swap(byte[] source, byte[] from, byte[] to)
    {
        var i = IndexOf(source, from);
        if (i < 0)
            throw new InvalidOperationException("admin charset fixture: marker missing");
        var result = new byte[source.Length - from.Length + to.Length];
        source.AsSpan(0, i).CopyTo(result);
        to.CopyTo(result.AsSpan(i));
        source.AsSpan(i + from.Length).CopyTo(result.AsSpan(i + to.Length));
        return result;
    }

    private static int IndexOf(byte[] source, byte[] from)
    {
        for (var i = 0; i <= source.Length - from.Length; i++)
        {
            if (source.AsSpan(i, from.Length).SequenceEqual(from))
                return i;
        }
        return -1;
    }

    private sealed class FixedToken : ITokenProvider
    {
        public Task<string> GetAccessTokenAsync(CancellationToken ct = default) => Task.FromResult("test-token");
    }

    private sealed class Held : IAsyncDisposable
    {
        public Held(AdminClient admin, WireMockServer idp)
        {
            Admin = admin;
            _idp = idp;
        }

        public AdminClient Admin { get; }

        private readonly WireMockServer _idp;

        public async ValueTask DisposeAsync()
        {
            await Admin.DisposeAsync().ConfigureAwait(false);
            _idp.Dispose();
        }
    }
}
