using Keycloak.AuthServices.Sdk.Admin.Models;
using Xunit;
using Xzawed.Keycloak.Admin;

namespace Xzawed.Keycloak.Sdk.Tests;

/// <summary>
/// The fifteen facade methods that put a caller value into the admin path — get · update · delete × users · clients ·
/// groups · roles (by name) · realms (by realm name) — and the seven relation methods (role mappings · group membership,
/// nine value positions: join · leave take a user and a group), whose value sits mid-path, and the fifteen for client roles,
/// the client secret, client role mappings, credentials and sessions (twenty-two positions), under the sealed rule of batch w:
/// <list type="bullet">
/// <item>(a) <c>"."</c> and <c>".."</c> are refused before any admin request, as <see cref="KeycloakTransportException"/>
/// with the message all nine SDKs share and no cause. Sent, the client resolved the dot segment onto the realm path, and
/// Keycloak 26.6 answers <c>DELETE /admin/realms/&lt;realm&gt;/</c> with 204 and deletes the realm.</item>
/// <item>(b) any other value is exactly one segment — its UTF-8 bytes, every byte outside RFC 3986 unreserved
/// (<c>A-Z a-z 0-9 - . _ ~</c>) written as uppercase <c>%XX</c>.</item>
/// </list>
/// The comparison is the RAW request target the server read off the request line (<see cref="KeepAliveIdp.Req.Target"/>) —
/// a decoded or normalised path hides exactly this defect.
/// </summary>
[Trait("Category", "Unit")]
public sealed class AdminPathSegmentTests
{
    private const string DotSegment = "admin request failed: a path segment cannot be \".\" or \"..\"";

    /// <summary>A facade method: its verb, the path before the caller value, the call, and the target after the value.</summary>
    private sealed record Method(string Verb, string Prefix, Func<AdminClient, string, Task> Run, string Suffix = "");

    private static readonly Dictionary<string, Method> Methods = new()
    {
        ["Users.GetAsync"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.GetAsync(v)),
        ["Users.UpdateAsync"] = new("PUT", "/admin/realms/r/users/", (a, v) => a.Users.UpdateAsync(v, new UserRepresentation())),
        ["Users.DeleteAsync"] = new("DELETE", "/admin/realms/r/users/", (a, v) => a.Users.DeleteAsync(v)),
        ["Clients.GetAsync"] = new("GET", "/admin/realms/r/clients/", (a, v) => a.Clients.GetAsync(v)),
        ["Clients.UpdateAsync"] = new("PUT", "/admin/realms/r/clients/", (a, v) => a.Clients.UpdateAsync(v, new ClientRepresentation())),
        ["Clients.DeleteAsync"] = new("DELETE", "/admin/realms/r/clients/", (a, v) => a.Clients.DeleteAsync(v)),
        ["Groups.GetAsync"] = new("GET", "/admin/realms/r/groups/", (a, v) => a.Groups.GetAsync(v)),
        ["Groups.UpdateAsync"] = new("PUT", "/admin/realms/r/groups/", (a, v) => a.Groups.UpdateAsync(v, new GroupRepresentation())),
        ["Groups.DeleteAsync"] = new("DELETE", "/admin/realms/r/groups/", (a, v) => a.Groups.DeleteAsync(v)),
        ["Roles.GetAsync"] = new("GET", "/admin/realms/r/roles/", (a, v) => a.Roles.GetAsync(v)),
        ["Roles.UpdateAsync"] = new("PUT", "/admin/realms/r/roles/", (a, v) => a.Roles.UpdateAsync(v, new RoleRepresentation())),
        ["Roles.DeleteAsync"] = new("DELETE", "/admin/realms/r/roles/", (a, v) => a.Roles.DeleteAsync(v)),
        ["Realms.GetAsync"] = new("GET", "/admin/realms/", (a, v) => a.Realms.GetAsync(v)),
        ["Realms.UpdateAsync"] = new("PUT", "/admin/realms/", (a, v) => a.Realms.UpdateAsync(v, new RealmRepresentation())),
        ["Realms.DeleteAsync"] = new("DELETE", "/admin/realms/", (a, v) => a.Realms.DeleteAsync(v)),
        // Relations — the value is one segment mid-path; the other position of join · leave holds a plain value.
        ["Users.RealmRolesAsync"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.RealmRolesAsync(v), "/role-mappings/realm"),
        ["Users.AddRealmRolesAsync"] = new("POST", "/admin/realms/r/users/",
            (a, v) => a.Users.AddRealmRolesAsync(v, Array.Empty<RoleRepresentation>()), "/role-mappings/realm"),
        ["Users.RemoveRealmRolesAsync"] = new("DELETE", "/admin/realms/r/users/",
            (a, v) => a.Users.RemoveRealmRolesAsync(v, Array.Empty<RoleRepresentation>()), "/role-mappings/realm"),
        ["Users.GroupsAsync"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.GroupsAsync(v), "/groups?first=0&max=100"),
        ["Users.JoinGroupAsync(user)"] = new("PUT", "/admin/realms/r/users/", (a, v) => a.Users.JoinGroupAsync(v, "g"), "/groups/g"),
        ["Users.JoinGroupAsync(group)"] = new("PUT", "/admin/realms/r/users/u/groups/", (a, v) => a.Users.JoinGroupAsync("u", v)),
        ["Users.LeaveGroupAsync(user)"] = new("DELETE", "/admin/realms/r/users/", (a, v) => a.Users.LeaveGroupAsync(v, "g"), "/groups/g"),
        ["Users.LeaveGroupAsync(group)"] = new("DELETE", "/admin/realms/r/users/u/groups/", (a, v) => a.Users.LeaveGroupAsync("u", v)),
        ["Groups.MembersAsync"] = new("GET", "/admin/realms/r/groups/", (a, v) => a.Groups.MembersAsync(v), "/members?first=0&max=100"),
        // Client roles · client secret · client role mappings · credentials · sessions — a row per value position.
        ["Clients.RolesAsync"] = new("GET", "/admin/realms/r/clients/", (a, v) => a.Clients.RolesAsync(v), "/roles"),
        ["Clients.GetRoleAsync(client)"] = new("GET", "/admin/realms/r/clients/", (a, v) => a.Clients.GetRoleAsync(v, "n"), "/roles/n"),
        ["Clients.GetRoleAsync(role)"] = new("GET", "/admin/realms/r/clients/c/roles/", (a, v) => a.Clients.GetRoleAsync("c", v)),
        ["Clients.CreateRoleAsync"] = new("POST", "/admin/realms/r/clients/", (a, v) => a.Clients.CreateRoleAsync(v, new RoleRepresentation()), "/roles"),
        ["Clients.UpdateRoleAsync(client)"] = new("PUT", "/admin/realms/r/clients/", (a, v) => a.Clients.UpdateRoleAsync(v, "n", new RoleRepresentation()), "/roles/n"),
        ["Clients.UpdateRoleAsync(role)"] = new("PUT", "/admin/realms/r/clients/c/roles/", (a, v) => a.Clients.UpdateRoleAsync("c", v, new RoleRepresentation())),
        ["Clients.DeleteRoleAsync(client)"] = new("DELETE", "/admin/realms/r/clients/", (a, v) => a.Clients.DeleteRoleAsync(v, "n"), "/roles/n"),
        ["Clients.DeleteRoleAsync(role)"] = new("DELETE", "/admin/realms/r/clients/c/roles/", (a, v) => a.Clients.DeleteRoleAsync("c", v)),
        ["Clients.GetSecretAsync"] = new("GET", "/admin/realms/r/clients/", (a, v) => a.Clients.GetSecretAsync(v), "/client-secret"),
        ["Clients.RegenerateSecretAsync"] = new("POST", "/admin/realms/r/clients/", (a, v) => a.Clients.RegenerateSecretAsync(v), "/client-secret"),
        ["Users.ClientRolesAsync(user)"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.ClientRolesAsync(v, "c"), "/role-mappings/clients/c"),
        ["Users.ClientRolesAsync(client)"] = new("GET", "/admin/realms/r/users/u/role-mappings/clients/", (a, v) => a.Users.ClientRolesAsync("u", v)),
        ["Users.AddClientRolesAsync(user)"] = new("POST", "/admin/realms/r/users/", (a, v) => a.Users.AddClientRolesAsync(v, "c", Array.Empty<RoleRepresentation>()), "/role-mappings/clients/c"),
        ["Users.AddClientRolesAsync(client)"] = new("POST", "/admin/realms/r/users/u/role-mappings/clients/", (a, v) => a.Users.AddClientRolesAsync("u", v, Array.Empty<RoleRepresentation>())),
        ["Users.RemoveClientRolesAsync(user)"] = new("DELETE", "/admin/realms/r/users/", (a, v) => a.Users.RemoveClientRolesAsync(v, "c", Array.Empty<RoleRepresentation>()), "/role-mappings/clients/c"),
        ["Users.RemoveClientRolesAsync(client)"] = new("DELETE", "/admin/realms/r/users/u/role-mappings/clients/", (a, v) => a.Users.RemoveClientRolesAsync("u", v, Array.Empty<RoleRepresentation>())),
        ["Users.ResetPasswordAsync"] = new("PUT", "/admin/realms/r/users/", (a, v) => a.Users.ResetPasswordAsync(v, "p", false), "/reset-password"),
        ["Users.CredentialsAsync"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.CredentialsAsync(v), "/credentials"),
        ["Users.DeleteCredentialAsync(user)"] = new("DELETE", "/admin/realms/r/users/", (a, v) => a.Users.DeleteCredentialAsync(v, "k"), "/credentials/k"),
        ["Users.DeleteCredentialAsync(credential)"] = new("DELETE", "/admin/realms/r/users/u/credentials/", (a, v) => a.Users.DeleteCredentialAsync("u", v)),
        ["Users.SessionsAsync"] = new("GET", "/admin/realms/r/users/", (a, v) => a.Users.SessionsAsync(v), "/sessions"),
        ["Users.LogoutAsync"] = new("POST", "/admin/realms/r/users/", (a, v) => a.Users.LogoutAsync(v), "/logout"),
    };

    /// <summary>Value → the segment it must be sent as. <c>"..."</c> is a legal segment, sent as is.</summary>
    private static readonly (string Value, string Segment)[] Encoded =
    {
        ("a/b?c#d e%f", "a%2Fb%3Fc%23d%20e%25f"),
        ("é", "%C3%A9"),
        ("x\\..\\..", "x%5C..%5C.."),
        (".%2E", ".%252E"),
        ("%2E%2E", "%252E%252E"),
        (";", "%3B"),
        ("...", "..."),
        // Controls of the unencodable rule: a valid pair, U+FFFD itself and U+FFFE are encodable and go out as before.
        (char.ConvertFromUtf32(0x1F600), "%F0%9F%98%80"),
        (char.ConvertFromUtf32(0xFFFD), "%EF%BF%BD"),
        (char.ConvertFromUtf32(0xFFFE), "%EF%BF%BE"),
    };

    private const string UnencodableSegment = "admin request failed: a path segment has no valid UTF-8 encoding";

    /// <summary>Values with no valid UTF-8 encoding: a string holding an unpaired surrogate. Built from code units, by label
    /// (a lone surrogate does not survive xunit's theory-data serialization).</summary>
    private static readonly Dictionary<string, string> Unencodable = new()
    {
        ["lone-high"] = ((char)0xD800).ToString(),
        ["lone-low"] = ((char)0xDC00).ToString(),
        ["high-in-text"] = "a" + (char)0xD83D + "b",
        ["low-then-high"] = new string(new[] { (char)0xDE00, (char)0xD83D }),
        ["high-at-end"] = "ab" + (char)0xDBFF,
    };

    public static IEnumerable<object[]> UnencodableCells =>
        Methods.Keys.SelectMany(m => Unencodable.Keys.Select(k => new object[] { m, k }));

    public static IEnumerable<object[]> MethodNames => Methods.Keys.Select(m => new object[] { m });

    public static IEnumerable<object[]> RefusedCells =>
        Methods.Keys.SelectMany(m => new[] { ".", ".." }.Select(v => new object[] { m, v }));

    public static IEnumerable<object[]> EncodedCells =>
        Methods.Keys.SelectMany(m => Encoded.Select(c => new object[] { m, c.Value, c.Segment }));

    /// <summary>The methods that escaped their value with <c>Uri.EscapeDataString</c> on main (3b1aa2dd), which throws
    /// <see cref="ArgumentNullException"/> for a null one before any request; the other ten interpolated it, so null went
    /// out as <c>""</c> — the collection path (measured on main, net8.0 and net10.0).</summary>
    private static readonly HashSet<string> NullThrewOnMain =
        new() { "Roles.GetAsync", "Roles.UpdateAsync", "Roles.DeleteAsync", "Realms.UpdateAsync", "Realms.DeleteAsync" };

    /// <summary>The relation methods, which main did not have: a null id is refused with <see cref="ArgumentNullException"/>
    /// before any request — sent as <c>""</c>, it would address the collection (<c>…/users//groups</c>).</summary>
    private static readonly HashSet<string> NullRefused = Methods.Keys.Where(k => Methods[k].Suffix.Length > 0
        || k.EndsWith(')')).ToHashSet();

    /// <summary>GET answers an empty JSON object — an empty array for the relation listings, whose value cannot hold a raw
    /// <c>/</c> — every other verb 204: the call succeeds whatever the path. Regenerating a client secret is the one POST whose
    /// answer is read.</summary>
    private static KeepAliveIdp Idp() => new(req => req.Method != "GET" && !req.Path.EndsWith("/client-secret", StringComparison.Ordinal)
        ? KeepAliveIdp.Resp.Empty(204)
        : req.Path.EndsWith("/role-mappings/realm", StringComparison.Ordinal) || req.Path.EndsWith("/members", StringComparison.Ordinal)
          || req.Path.StartsWith("/admin/realms/r/users/", StringComparison.Ordinal) && (req.Path.EndsWith("/groups", StringComparison.Ordinal)
              || req.Path.Contains("/role-mappings/clients/", StringComparison.Ordinal)
              || req.Path.EndsWith("/credentials", StringComparison.Ordinal) || req.Path.EndsWith("/sessions", StringComparison.Ordinal))
          || req.Path.StartsWith("/admin/realms/r/clients/", StringComparison.Ordinal) && req.Path.EndsWith("/roles", StringComparison.Ordinal)
            ? KeepAliveIdp.Resp.Json("[]")
            : KeepAliveIdp.Resp.Json("{}"));

    private static string[] AdminRequests(KeepAliveIdp idp) =>
        idp.Seen.Where(r => r.Path.StartsWith("/admin/", StringComparison.Ordinal)).Select(r => $"{r.Method} {r.Target}").ToArray();

    [Theory]
    [MemberData(nameof(RefusedCells))]
    public async Task A_dot_segment_is_refused_before_any_admin_request(string method, string value)
    {
        using var idp = Idp();
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);

        var ex = await Record.ExceptionAsync(() => Methods[method].Run(admin, value));

        var sent = AdminRequests(idp);
        Assert.True(ex is KeycloakTransportException { Message: DotSegment, InnerException: null } && sent.Length == 0,
            $"[{method}(\"{value}\")] want KeycloakTransportException \"{DotSegment}\" without a cause and no admin request — got "
            + $"{ex?.GetType().FullName ?? "no exception"} \"{ex?.Message}\" (cause {ex?.InnerException?.GetType().Name ?? "none"}), sent [{string.Join(", ", sent)}]");
    }

    [Theory]
    [MemberData(nameof(UnencodableCells))]
    public async Task An_unencodable_value_is_refused_before_any_admin_request(string method, string label)
    {
        using var idp = Idp();
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);

        var ex = await Record.ExceptionAsync(() => Methods[method].Run(admin, Unencodable[label]));

        var sent = AdminRequests(idp);
        Assert.True(ex is KeycloakTransportException { Message: UnencodableSegment, InnerException: null } && sent.Length == 0,
            $"[{method}({label})] want KeycloakTransportException \"{UnencodableSegment}\" without a cause and no admin request — got "
            + $"{ex?.GetType().FullName ?? "no exception"} \"{ex?.Message}\" (cause {ex?.InnerException?.GetType().Name ?? "none"}), sent [{string.Join(", ", sent)}]");
    }

    [Theory]
    [MemberData(nameof(EncodedCells))]
    public async Task Any_other_value_is_sent_as_exactly_one_encoded_segment(string method, string value, string segment)
    {
        using var idp = Idp();
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        var m = Methods[method];

        var ex = await Record.ExceptionAsync(() => m.Run(admin, value));

        var want = $"{m.Verb} {m.Prefix}{segment}{m.Suffix}";
        var sent = AdminRequests(idp);
        Assert.True(ex is null && sent.Length == 1 && sent[0] == want,
            $"[{method}(\"{value}\")] want exactly \"{want}\" and no exception — got sent [{string.Join(", ", sent)}], "
            + $"{ex?.GetType().FullName ?? "no exception"} \"{ex?.Message}\"");
    }

    /// <summary>The rule leaves null as main had it: the collection path where main interpolated the value, the
    /// <see cref="ArgumentNullException"/> with no request where main escaped it (<see cref="NullThrewOnMain"/>).</summary>
    [Theory]
    [MemberData(nameof(MethodNames))]
    public async Task A_null_value_is_handled_as_on_main(string method)
    {
        using var idp = Idp();
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        var m = Methods[method];

        var ex = await Record.ExceptionAsync(() => m.Run(admin, null!));

        var sent = AdminRequests(idp);
        var shown = $"sent [{string.Join(", ", sent)}], {ex?.GetType().FullName ?? "no exception"} \"{ex?.Message}\"";
        if (NullThrewOnMain.Contains(method) || NullRefused.Contains(method))
            Assert.True(ex is ArgumentNullException && sent.Length == 0, $"[{method}(null)] want ArgumentNullException and no admin request — got {shown}");
        else
            Assert.True(ex is null && sent.Length == 1 && sent[0] == $"{m.Verb} {m.Prefix}",
                $"[{method}(null)] want exactly \"{m.Verb} {m.Prefix}\" and no exception — got {shown}");
    }

    /// <summary>Every ASCII byte after <c>v</c>, on every method: unreserved as is, anything else uppercase <c>%XX</c> — the
    /// reserved bytes the seven pinned cells do not pick (<c>: @ &amp; = + $ , ! ' ( ) * [ ]</c> …) and the controls.</summary>
    [Theory]
    [MemberData(nameof(MethodNames))]
    public async Task Every_ascii_byte_outside_unreserved_is_percent_encoded(string method)
    {
        using var idp = Idp();
        await using var admin = await AdminResponseBodyTests.AdminAsync(idp);
        var m = Methods[method];
        var wrong = new List<string>();
        for (var b = 0; b < 0x80; b++)
        {
            var c = (char)b;
            var want = $"{m.Verb} {m.Prefix}v{(char.IsAsciiLetterOrDigit(c) || "-._~".Contains(c) ? c.ToString() : $"%{b:X2}")}{m.Suffix}";
            var before = AdminRequests(idp).Length;
            var ex = await Record.ExceptionAsync(() => m.Run(admin, "v" + c));
            var sent = AdminRequests(idp)[before..];
            if (ex is not null || sent.Length != 1 || sent[0] != want)
                wrong.Add($"0x{b:X2} → [{string.Join(", ", sent)}] {ex?.GetType().Name} {ex?.Message}");
        }
        Assert.True(wrong.Count == 0, $"[{method}] {wrong.Count} byte(s) not sent as v%XX:\n" + string.Join("\n", wrong));
    }
}
