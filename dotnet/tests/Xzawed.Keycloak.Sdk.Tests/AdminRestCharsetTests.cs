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

    // A facade read also uses a 2xx body only when its Content-Type is application/json, by the token
    // responses' judge (TokenResponseVerdict.JsonMedia — every Content-Type line joined with ", "), and
    // only when the body is JSON text, so not empty and not whitespace alone. Each refusal is the error
    // the not json control gets on the same surface: same class, same status, same message.

    private const string Marker = "v-marker";

    private static readonly (string Name, string? ContentType, Func<string, byte[]> Body) NotJsonControl =
        ("not json", Json, _ => "not json"u8.ToArray());

    private static readonly (string Name, string? ContentType, Func<string, byte[]> Body)[] MediaRefused =
    {
        ("text/plain", "text/plain", Utf8),
        ("text/plain; charset=utf-8", "text/plain; charset=utf-8", Utf8),
        ("no Content-Type", null, Utf8),
        ("application/problem+json", "application/problem+json", Utf8),
        ("application/jsonx", "application/jsonx", Utf8),
        ("application/json, text/plain", "application/json, text/plain", Utf8),
        ("empty body", Json, _ => Array.Empty<byte>()),
        ("whitespace body", Json, _ => " \t\r\n "u8.ToArray()),
    };

    private static readonly (string Name, string? ContentType, Func<string, byte[]> Body)[] MediaUsed =
    {
        ("APPLICATION/JSON", "APPLICATION/JSON", Utf8),
        ("application/json ;charset=utf-8", "application/json ;charset=utf-8", Utf8),
    };

    public static IEnumerable<object[]> MediaRefusedRows() =>
        from surface in Surfaces from cell in MediaRefused select new object[] { surface.Name, cell.Name };

    public static IEnumerable<object[]> MediaUsedRows() =>
        from surface in Surfaces from cell in MediaUsed select new object[] { surface.Name, cell.Name };

    [Theory]
    [MemberData(nameof(MediaRefusedRows))]
    public async Task Media_type_not_application_json_or_an_empty_body_is_the_not_json_error(string surface, string cell)
    {
        var control = await Record.ExceptionAsync(() => MediaReadAsync(surface, NotJsonControl));
        string? got = null;
        var ex = await Record.ExceptionAsync(async () => got = await MediaReadAsync(surface, MediaRefused.Single(c => c.Name == cell)));

        AssertTheNotJsonError(control, ex, got);
    }

    [Theory]
    [MemberData(nameof(MediaUsedRows))]
    public async Task Application_json_in_any_case_and_spacing_is_used(string surface, string cell)
    {
        var got = await MediaReadAsync(surface, MediaUsed.Single(c => c.Name == cell));
        Assert.Equal(Marker, got);
    }

    // A 204 cannot contain content (RFC 9110 §15.3.5), so a facade read answered 204 holds no JSON
    // text, whatever its Content-Type: the not json control's error on the same surface. KeepAliveIdp
    // frames it with Content-Length: 0 — no body bytes go out.

    private static readonly (string Name, string? ContentType)[] NoContent =
    {
        ("204 with Content-Type application/json", Json),
        ("204 with no Content-Type", null),
    };

    public static IEnumerable<object[]> NoContentRows() =>
        from surface in Surfaces from cell in NoContent select new object[] { surface.Name, cell.Name };

    [Theory]
    [MemberData(nameof(NoContentRows))]
    public async Task Admin_rest_charset_204_is_the_not_json_error(string surface, string cell)
    {
        var control = await Record.ExceptionAsync(() => MediaReadAsync(surface, NotJsonControl));
        var chosen = NoContent.Single(c => c.Name == cell);
        string? got = null;
        var ex = await Record.ExceptionAsync(async () =>
            got = await MediaReadAsync(surface, (chosen.Name, chosen.ContentType, _ => Array.Empty<byte>()), status: 204));

        AssertTheNotJsonError(control, ex, got);
    }

    /// <summary>The pinned comparison: the cell's error is the not json control's — same class, same status, same
    /// message — and nothing on its chain quotes the body.</summary>
    private static void AssertTheNotJsonError(Exception? control, Exception? ex, string? got)
    {
        Assert.NotNull(control);
        Assert.True(ex is not null, $"the read returned \"{got}\"");
        Assert.Equal(control.GetType(), ex.GetType());
        Assert.Equal((control as KeycloakAdminException)?.StatusCode, (ex as KeycloakAdminException)?.StatusCode);
        Assert.Equal(control.Message, ex.Message);
        for (var e = ex; e is not null; e = e.InnerException)
        {
            Assert.DoesNotContain(Marker, e.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(Note, e.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(Marker, e.ToString(), StringComparison.Ordinal);
            Assert.DoesNotContain(Note, e.ToString(), StringComparison.Ordinal);
        }
    }

    // A facade read uses a 2xx application/json body only when its top-level JSON value has the read's shape: a listing's
    // is an array, a get's an object — Keycloak 26.6 answers all ten reads that way. Any other value, null included, is the
    // not json control's error on the same read: same class, same status, same message, and nothing on the chain holds the
    // body. A listing's elements are judged by the element cells below, so no cell here puts a non-object in one.

    private const string ShapeMarker = "w-marker";

    private static readonly (string Name, bool List, Func<AdminClient, Task<string[]>> Ids)[] ShapeReads =
    {
        ("Users.SearchAsync", true, async a => All(await a.Users.SearchAsync("alice", 0, 10), u => u.Id)),
        ("Users.GetAsync", false, async a => One(await a.Users.GetAsync("u1"), u => u.Id)),
        ("Clients.FindByClientIdAsync", true, async a => All(await a.Clients.FindByClientIdAsync("c1"), c => c.Id)),
        ("Clients.GetAsync", false, async a => One(await a.Clients.GetAsync("c1"), c => c.Id)),
        ("Realms.ListAsync", true, async a => All(await a.Realms.ListAsync(), r => r.Id)),
        ("Realms.GetAsync", false, async a => One(await a.Realms.GetAsync("r"), r => r.Id)),
        ("Roles.ListAsync", true, async a => All(await a.Roles.ListAsync(), r => r.Id)),
        ("Roles.GetAsync", false, async a => One(await a.Roles.GetAsync("n"), r => r.Id)),
        ("Groups.ListAsync", true, async a => All(await a.Groups.ListAsync(0, 10), g => g.Id)),
        ("Groups.GetAsync", false, async a => One(await a.Groups.GetAsync("g1"), g => g.Id)),
    };

    /// <summary>Every top-level value a cell sends that is not the read's shape.</summary>
    private static string[] ShapeRefused(bool list) => list
        ? new[] { "null", "{}", "{\"id\":\"" + ShapeMarker + "\"}", "\"" + ShapeMarker + "\"", "0", "true" }
        : new[] { "null", "[]", "[{\"id\":\"" + ShapeMarker + "\"}]", "\"" + ShapeMarker + "\"", "0", "false" };

    public static IEnumerable<object[]> ShapeRefusedRows() =>
        from read in ShapeReads from body in ShapeRefused(read.List) select new object[] { read.Name, body };

    public static IEnumerable<object[]> ShapeUsedRows() =>
        from read in ShapeReads
        from cell in read.List
            ? new[] { ("[]", Array.Empty<string>()), ("[{\"id\":\"" + ShapeMarker + "\"}]", new[] { ShapeMarker }) }
            : new[] { ("{}", new[] { "" }), ("{\"id\":\"" + ShapeMarker + "\"}", new[] { ShapeMarker }) }
        select new object[] { read.Name, cell.Item1, cell.Item2 };

    [Theory]
    [MemberData(nameof(ShapeRefusedRows))]
    public async Task Admin_rest_charset_a_top_level_value_not_the_reads_shape_is_the_not_json_error(string read, string body)
    {
        var control = await Record.ExceptionAsync(() => ShapeReadAsync(read, "not json"));
        string[]? got = null;
        var ex = await Record.ExceptionAsync(async () => got = await ShapeReadAsync(read, body));

        Assert.True(ex?.GetType() == control?.GetType() && ex?.Message == control?.Message
                && (ex as KeycloakAdminException)?.StatusCode == (control as KeycloakAdminException)?.StatusCode,
            $"got {Describe(ex, got)}, want the not json control's {Describe(control, null)}");
        AssertTheNotJsonError(control, ex, got is null ? null : string.Join(",", got));
        for (var e = ex; e is not null; e = e.InnerException)
        {
            Assert.DoesNotContain(ShapeMarker, e.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(ShapeMarker, e.ToString(), StringComparison.Ordinal);
        }
    }

    [Theory]
    [MemberData(nameof(ShapeUsedRows))]
    public async Task Admin_rest_charset_a_top_level_value_of_the_reads_shape_is_used(string read, string body, string[] want)
    {
        Assert.Equal(want, await ShapeReadAsync(read, body));
    }

    // A listing uses a 2xx application/json array only when every element is a JSON object — Keycloak 26.6 answers all five
    // listings with representations. An element that is null, a number, a string, a boolean or an array is the not json
    // control's error on the same read: same class, same status, same message, and nothing on the chain holds the body.
    // Objects nested inside an element are not judged.

    private static readonly string[] ElementRefused =
    {
        "[null]", "[1]", "[\"" + ShapeMarker + "\"]", "[true]", "[[]]",
        "[{\"id\":\"a\"},null]", " [ {\"id\":\"a\"} , \"" + ShapeMarker + "\" ] ",
    };

    public static IEnumerable<object[]> ElementRefusedRows() =>
        from read in ShapeReads where read.List from body in ElementRefused select new object[] { read.Name, body };

    public static IEnumerable<object[]> ElementUsedRows() =>
        from read in ShapeReads
        where read.List
        from cell in new[]
        {
            ("[{}]", new[] { "" }),
            ("[{\"id\":\"" + ShapeMarker + "\"}]", new[] { ShapeMarker }),
            (" [ {\"id\":\"a\"} , {\"id\":\"b\"} ] ", new[] { "a", "b" }),
            ("[{\"id\":\"a,[1]\\\"]\",\"x\":[1,null,[],\"]\"]}]", new[] { "a,[1]\"]" }), // nested values are not judged
        }
        select new object[] { read.Name, cell.Item1, cell.Item2 };

    [Theory]
    [MemberData(nameof(ElementRefusedRows))]
    public async Task Admin_rest_charset_a_list_element_not_an_object_is_the_not_json_error(string read, string body)
    {
        var control = await Record.ExceptionAsync(() => ShapeReadAsync(read, "not json"));
        string[]? got = null;
        var ex = await Record.ExceptionAsync(async () => got = await ShapeReadAsync(read, body));

        Assert.True(ex?.GetType() == control?.GetType() && ex?.Message == control?.Message
                && (ex as KeycloakAdminException)?.StatusCode == (control as KeycloakAdminException)?.StatusCode,
            $"got {Describe(ex, got)}, want the not json control's {Describe(control, null)}");
        AssertTheNotJsonError(control, ex, got is null ? null : string.Join(",", got));
        for (var e = ex; e is not null; e = e.InnerException)
        {
            Assert.DoesNotContain(ShapeMarker, e.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(ShapeMarker, e.ToString(), StringComparison.Ordinal);
        }
    }

    [Theory]
    [MemberData(nameof(ElementUsedRows))]
    public async Task Admin_rest_charset_a_list_of_objects_is_used(string read, string body, string[] want)
    {
        Assert.Equal(want, await ShapeReadAsync(read, body));
    }

    /// <summary>One read of <paramref name="read"/> answered 200 <c>application/json</c> with <paramref name="body"/> — the id
    /// of each value it returned.</summary>
    private static async Task<string[]> ShapeReadAsync(string read, string body)
    {
        var spec = ShapeReads.Single(r => r.Name == read);
        using var idp = new KeepAliveIdp(_ => KeepAliveIdp.Resp.Json(body));
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        return await spec.Ids(admin);
    }

    private static string[] All<T>(IEnumerable<T?>? values, Func<T, string?> id) where T : class =>
        values is null ? new[] { "<null list>" } : values.Select(v => v is null ? "<null>" : id(v) ?? "").ToArray();

    private static string[] One<T>(T? value, Func<T, string?> id) where T : class => All(new[] { value }, id);

    private static string Describe(Exception? ex, string[]? got) => ex switch
    {
        null => $"no exception, ids [{string.Join(",", (got ?? Array.Empty<string>()).Select(id => $"\"{id}\""))}]",
        KeycloakAdminException a => $"{a.GetType().Name}({a.StatusCode}) \"{a.Message}\"",
        _ => $"{ex.GetType().Name} \"{ex.Message}\"",
    };

    /// <summary><see cref="AdminClient.Raw"/> keeps the typed client's own reading of a text/plain 2xx: it is used.</summary>
    [Fact]
    public async Task Raw_still_uses_a_text_plain_body()
    {
        var body = Utf8(User("[{", "}]").Replace(EAcute, Marker, StringComparison.Ordinal));
        using var idp = new KeepAliveIdp(_ => new KeepAliveIdp.Resp(body, 0, false, ContentType: "text/plain"));
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        var users = await admin.Raw.GetUsersAsync(admin.Realm, new GetUsersRequestParameters { Max = 10 });
        var one = Assert.Single(users);
        Assert.Equal(Marker, one.Username);
    }

    /// <summary>One read of <paramref name="surface"/> answered <paramref name="status"/> with <paramref name="cell"/>'s
    /// Content-Type (none when null) and body — the surface's JSON with <see cref="Marker"/> in place of its name.</summary>
    private static async Task<string> MediaReadAsync(
        string surface,
        (string Name, string? ContentType, Func<string, byte[]> Body) cell,
        int status = 200)
    {
        var spec = Surfaces.Single(s => s.Name == surface);
        var body = cell.Body(spec.Text.Replace(EAcute, Marker, StringComparison.Ordinal));
        using var idp = new KeepAliveIdp(_ => new KeepAliveIdp.Resp(body, 0, false, status, ContentType: cell.ContentType));
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        return await spec.Read(admin);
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
