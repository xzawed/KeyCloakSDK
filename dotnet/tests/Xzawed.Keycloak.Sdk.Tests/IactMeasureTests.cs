// [측정 전용 · 병합 금지] iact — introspection and admin self-grant Content-Type cells against scripts/test/iact-idp.mjs
// (IACT_URL). Lines go to the file named by IACT_OUT (appended): IACT|dotnet[<fw>]|<call>|<cell>|<outcome>.
using System.Runtime.InteropServices;
using Xunit;

namespace Xzawed.Keycloak.Sdk.Tests;

[Trait("Category", "Unit")]
public sealed class IactMeasureTests
{
    private static readonly string[] Intro =
    {
        "i0", "i1", "i2", "i3", "i4", "i5", "i6", "i7", "i8",
        "s0", "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "u1", "u2", "v1", "v2", "v3", "x2",
        "z1", "z2", "z3", "z4", "f1", "f2", "f3", "f4", "f5", "f6", "f7", "f8", "f9", "k1", "k2", "k3", "k4", "m1", "m2", "m3", "m4", "m5", "m6", "m7", "m8", "m9", "k5", "k6", "m0",
    };
    private static readonly string[] RCells =
    {
        "r0", "r1", "r2", "r3", "r4", "r5", "r6", "r7", "r8", "r9", "t1", "t2", "w1", "w2", "w3", "x1",
        "y1", "y2", "y3", "y4", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9", "g1", "g2", "g3", "h1", "h2", "h3", "h4", "h5", "h6", "d1", "d2", "d3", "d4", "d5", "d6", "n1", "n2", "n3", "n4", "d7", "d8", "d9", "h7", "h8", "d0",
    };
    private static readonly string[] Admin =
        new[] { "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "b0", "b1", "b2", "b3" }.Concat(RCells).ToArray();

    private static string Err(Exception e) => e switch
    {
        KeycloakAuthException a => $"{a.GetType().FullName}|code={a.OAuthError ?? ""}|status={(a.StatusCode?.ToString() ?? "null")}|msg={a.Message}",
        KeycloakAdminException a => $"{a.GetType().FullName}|code=|status={a.StatusCode}|msg={a.Message}",
        _ => $"{e.GetType().FullName}|code=|msg={e.Message}",
    };

    private static KeycloakClient Client(string url, string cell) => KeycloakClient.Create(new KeycloakConfig
    {
        ServerUrl = url, Realm = "ia" + cell, ClientId = "app", ClientSecret = "s3cr3t-value",
    });

    [Fact]
    public async Task Measure()
    {
        var url = Environment.GetEnvironmentVariable("IACT_URL");
        var outFile = Environment.GetEnvironmentVariable("IACT_OUT");
        if (url is null || outFile is null) return;
        var fw = RuntimeInformation.FrameworkDescription;
        var lines = new List<string>();
        foreach (var cell in Intro)
        {
            string line;
            using (var kc = Client(url, cell))
            {
                try
                {
                    var r = await kc.Auth.IntrospectAsync("tok-ia");
                    line = $"ok|active={r.Active}/sub={(r.Claims.TryGetValue("sub", out var s) ? s : "absent")}/username={r.Username ?? "null"}";
                }
                catch (Exception e)
                {
                    line = Err(e);
                }
            }
            lines.Add($"IACT|dotnet[{fw}]|Auth.IntrospectAsync|{cell}|{line}");
        }
        foreach (var cell in Admin)
        {
            string line;
            var stage = "AdminAsync";
            using (var kc = Client(url, cell))
            {
                try
                {
                    var admin = await kc.AdminAsync();
                    stage = "Users.SearchAsync";
                    var users = await admin.Users.SearchAsync(null, 0, 1);
                    line = $"ok|users={users.Count}";
                }
                catch (Exception e)
                {
                    line = Err(e);
                }
            }
            lines.Add($"IACT|dotnet[{fw}]|AdminAsync+Users.SearchAsync[failed-at={stage}]|{cell}|{line}");
        }
        foreach (var cell in RCells)
        {
            string line;
            using (var kc = Client(url, cell))
            {
                try
                {
                    var ts = await kc.Auth.ClientCredentialsTokenAsync();
                    line = $"ok|access_token={ts.AccessToken}";
                }
                catch (Exception e)
                {
                    line = Err(e);
                }
            }
            lines.Add($"IACT|dotnet[{fw}]|auth.clientCredentials|{cell}|{line}");
        }
        await File.AppendAllLinesAsync(outFile, lines);
    }
}
