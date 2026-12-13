using System.Threading.Tasks;
using WireMock.RequestBuilders;
using WireMock.ResponseBuilders;
using WireMock.Server;
using Xunit;
using Xzawed.Keycloak;
using Xzawed.Keycloak.Admin;
using Keycloak.AuthServices.Sdk.Admin.Models;

namespace Xzawed.Keycloak.Sdk.Tests;

public class AdminClientTests : IDisposable
{
    private readonly WireMockServer _mock = WireMockServer.Start();

    private sealed class FixedToken : ITokenProvider
    {
        public Task<string> GetAccessTokenAsync(System.Threading.CancellationToken ct = default) => Task.FromResult("test-token");
    }

    private Task<AdminClient> BuildAsync()
    {
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s" }.Normalized();
        return AdminClient.CreateAsync(cfg, new FixedToken());
    }

    // ⚠️ Stop()이 아니라 Dispose()다. xUnit은 테스트 메서드마다 클래스를 새로 만들므로 이 파일
    // 하나가 self-host를 여러 개 띄운다. Stop()은 요청 처리만 멈추고 호스트/리스너 스레드는
    // 남겨서, 프로세스 종료가 느려지고 편차가 커진다 — 커버리지 히트 flush가 종료 타이밍에
    // 걸리는 구성에서 이게 플레이크의 가중 요인이 된다. JwtValidatorTests는 처음부터
    // `using var server`로 올바르게 해제하고 있었다.
    public void Dispose() => _mock.Dispose();

    [Fact]
    public async Task Create_without_secret_throws_before_network()
    {
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c" }.Normalized();
        await Assert.ThrowsAsync<KeycloakConfigException>(() => AdminClient.CreateAsync(cfg, new FixedToken()));
    }

    [Fact]
    public async Task Clients_create_parses_location_id()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/clients").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(201)
                 .WithHeader("Location", $"{_mock.Urls[0]}/admin/realms/r/clients/abc-123"));
        var id = await admin.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc" });
        Assert.Equal("abc-123", id);
    }

    [Fact]
    public async Task Clients_get_404_maps_to_NotFound()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/clients/missing").UsingGet())
             .RespondWith(Response.Create().WithStatusCode(404));
        await Assert.ThrowsAsync<KeycloakNotFoundException>(() => admin.Clients.GetAsync("missing"));
    }

    [Fact]
    public async Task Bearer_token_attached_on_raw_calls()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/roles/app-admin").UsingGet()
                 .WithHeader("Authorization", "Bearer test-token"))
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { name = "app-admin" }));
        var role = await admin.Roles.GetAsync("app-admin");
        Assert.Equal("app-admin", role.Name);
    }

    [Fact]
    public async Task Timeout_maps_to_TransportException()
    {
        var cfg = new KeycloakConfig { ServerUrl = _mock.Urls[0], Realm = "r", ClientId = "c", ClientSecret = "s", ReadTimeoutMs = 200 }.Normalized();
        await using var admin = await AdminClient.CreateAsync(cfg, new FixedToken());
        _mock.Given(Request.Create().WithPath("/admin/realms/r/roles/slow").UsingGet())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new { name = "slow" }).WithDelay(TimeSpan.FromMilliseconds(1500)));
        await Assert.ThrowsAsync<KeycloakTransportException>(() => admin.Roles.GetAsync("slow"));
    }
    // ── 감사 후속: 이 셋은 이전에 파사드에도 `Raw`에도 없어 **소비자가 도달할 방법이 아예 없었다**.
    // `Raw`는 users/groups/realm-read만 커버하는 타입드 클라이언트고, 내부 raw-REST 헬퍼는 internal이라
    // 별도 HttpClient를 손수 만드는 것 말고는 길이 없었다 — 그러면 오류 변환·타임아웃·리다이렉트
    // 하드닝을 전부 잃는다. 아홉 SDK 중 유일하게 도달 불가능했던 갭이다.
    // 각 테스트는 **HTTP 메서드와 경로를 함께** 단언한다 — 경로만 맞추면 PUT을 GET으로 잘못 써도 통과한다.

    [Fact]
    public async Task Roles_update_puts_to_the_named_role()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/roles/app-admin").UsingPut())
             .RespondWith(Response.Create().WithStatusCode(204));

        await admin.Roles.UpdateAsync("app-admin", new RoleRepresentation { Name = "app-admin-renamed" });

        var hit = Assert.Single(_mock.LogEntries, e => e.RequestMessage?.Path == "/admin/realms/r/roles/app-admin");
        Assert.Equal("PUT", hit.RequestMessage!.Method, ignoreCase: true);
    }

    [Fact]
    public async Task Realms_update_puts_to_the_named_realm()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/other").UsingPut())
             .RespondWith(Response.Create().WithStatusCode(204));

        await admin.Realms.UpdateAsync("other", new RealmRepresentation { Realm = "other" });

        var hit = Assert.Single(_mock.LogEntries, e => e.RequestMessage?.Path == "/admin/realms/other");
        Assert.Equal("PUT", hit.RequestMessage!.Method, ignoreCase: true);
    }

    [Fact]
    public async Task Realms_list_gets_the_collection()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms").UsingGet())
             .RespondWith(Response.Create().WithStatusCode(200).WithHeader("Content-Type", "application/json")
                 .WithBodyAsJson(new[] { new { realm = "master" }, new { realm = "r" } }));

        var realms = await admin.Realms.ListAsync();

        Assert.Equal(2, realms.Count);
        Assert.Contains(realms, r => r.Realm == "master");
    }

    /// <summary>The <c>Location</c> vectors every SDK shares (registry <c>admin-create-relative-location</c>) — <c>{base}</c> is
    /// this IdP, <c>{path}</c> the collection the create posted to, <c>{resource}</c> its last segment, <c>{other}</c> another
    /// collection — and the id the create returns, or null where it fails. The value is resolved against the request URL (RFC
    /// 9110 §10.2.2), and the id is the last segment of the resolved path whose segment before it is the posted collection.</summary>
    private static readonly (string Name, string? Location, string? Id)[] LocationVectors =
    [
        ("L1 absolute", "{base}{path}/abc-123", "abc-123"),
        ("L2 path-absolute", "{path}/abc-123", "abc-123"),
        ("L3 relative path", "{resource}/abc-123", "abc-123"),
        ("L4 relative, outside the collection", "abc-123", null),
        ("L5 another host", "https://internal.example:8443{path}/abc-123", "abc-123"),
        ("L6 gateway prefix", "https://gw.example/kc{path}/abc-123", "abc-123"),
        ("L7 query and fragment", "{base}{path}/abc-123?x=1#f", "abc-123"),
        ("L8 trailing slash", "{base}{path}/abc-123/", "abc-123"),
        ("L9 another collection", "../{other}/abc-123", null),
        ("L10 root", "/", null),
        ("L11 empty value", "", null),
        ("L12 absent", null, null),
        ("L13 percent-encoded", "{base}{path}/abc%20123", "abc 123"),
    ];

    /// <summary>Every vector on users; L1 · L2 · L4 · L7 · L9 on clients (raw) and groups (typed).</summary>
    public static TheoryData<string, string, string?, string?> CreatedAnswers()
    {
        var data = new TheoryData<string, string, string?, string?>();
        foreach (var resource in new[] { "users", "clients", "groups" })
        {
            foreach (var (name, location, id) in LocationVectors)
            {
                if (resource == "users" || name.Split(' ')[0] is "L1" or "L2" or "L4" or "L7" or "L9")
                    data.Add(resource, name, location, id);
            }
        }
        return data;
    }

    /// <summary>A create returns the id the <c>Location</c> of its 201 names once resolved against the request URL — an
    /// absolute, a path-absolute and a relative one alike, from another host or behind a gateway's path prefix too, never
    /// with the query or the fragment, percent-decoded as UTF-8 (L13). A <c>Location</c> that is absent or empty, or that resolves
    /// outside the posted collection or to no id, fails as a 500 on every create that returns an id (raw: clients · typed:
    /// users, groups) — never an empty id, another resource's id, nor a raw exception from the URI.</summary>
    [Theory]
    [MemberData(nameof(CreatedAnswers))]
    public async Task A_create_reads_the_id_from_the_Location_resolved_against_the_request_URL(string resource, string vector, string? location, string? id)
    {
        await using var admin = await BuildAsync();
        var path = $"/admin/realms/r/{resource}";
        var created = Response.Create().WithStatusCode(201);
        if (location is not null)
        {
            created = created.WithHeader("Location", location
                .Replace("{base}", _mock.Urls[0], StringComparison.Ordinal)
                .Replace("{path}", path, StringComparison.Ordinal)
                .Replace("{resource}", resource, StringComparison.Ordinal)
                .Replace("{other}", resource == "groups" ? "users" : "groups", StringComparison.Ordinal));
        }
        _mock.Given(Request.Create().WithPath(path).UsingPost()).RespondWith(created);
        Func<Task<string>> create = resource switch
        {
            "clients" => () => admin.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc" }),
            "users" => () => admin.Users.CreateAsync(new UserRepresentation { Username = "alice" }),
            "groups" => () => admin.Groups.CreateAsync(new GroupRepresentation { Name = "team" }),
            _ => throw new ArgumentOutOfRangeException(nameof(resource)),
        };

        string? returned = null;
        var error = await Record.ExceptionAsync(async () => returned = await create());
        var got = error is null ? $"\"{returned}\"" : $"{error.GetType().Name}({(error as KeycloakAdminException)?.StatusCode}): {error.Message}";
        if (id is not null)
        {
            Assert.True(error is null && returned == id, $"{resource} {vector}: want \"{id}\", got {got}");
            return;
        }
        Assert.True(error is KeycloakAdminException { StatusCode: 500, Message: "resource created but no id returned in Location header" }
                    && error.GetType() == typeof(KeycloakAdminException),
            $"{resource} {vector}: want the no-id 500, got {got}");
    }

    /// <summary>The rule's other refusals, which no vector above reaches through a response: a value of blanks only, one that
    /// does not resolve against the request URL (a port out of range — <see cref="Uri.TryCreate(Uri, Uri, out Uri)"/> refuses
    /// it), and a response without the request it answered. Control: the same value with a request URL gives its id.</summary>
    [Theory]
    [InlineData(" \t ", true, null)]
    [InlineData("//h:99999/admin/realms/r/users/abc-123", true, null)]
    [InlineData("/admin/realms/r/users/abc-123", false, null)]
    [InlineData("/admin/realms/r/users/abc-123", true, "abc-123")]
    public void CreatedId_reads_no_id_from_a_value_it_cannot_resolve(string location, bool answered, string? id)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, "http://kc/admin/realms/r/users");
        using var resp = new HttpResponseMessage(System.Net.HttpStatusCode.Created) { RequestMessage = answered ? request : null };
        resp.Headers.Location = new Uri(location, UriKind.RelativeOrAbsolute);
        Assert.Equal(id, AdminClient.CreatedId(resp));
    }

    // ── registry admin-created-id-encoding-divergent: Keycloak 26.6 stores a sent client id verbatim and its Location
    // percent-encodes it (é-id → %C3%A9-id), so the id a create returned used to 404 on the same SDK's get. Non-ASCII
    // literals are built from code points: an escape typed through the editor lands as the character itself.
    private static readonly string EAcute = ((char)0xE9).ToString();
    private static readonly string Hangul = new([(char)0xD55C, (char)0xAE00]);
    private const string Uuid = "8a1f4c3e-2b7d-4e9a-9c1f-0d2e3f4a5b6c";

    /// <summary>A Location segment and the id a create with no sent id returns: the segment percent-decoded as UTF-8, or the
    /// segment as .NET's <see cref="Uri"/> gives it when that does not decode.</summary>
    public static TheoryData<string, string> CreatedIdDecodeVectors() => new()
    {
        { "%C3%A9-id", EAcute + "-id" },
        { "sp%20ace", "sp ace" },
        { "%ED%95%9C%EA%B8%80", Hangul },
        { "100%25", "100%" },
        { "a%25zz", "a%zz" },
        { "q%3Fx", "q?x" },
        { "h%23x", "h#x" },
        { "plus+x", "plus+x" },
        { "semi;x", "semi;x" },
        { "a%2eb", "a.b" },
        { "%c3%a9", EAcute },
        { Uuid, Uuid },
        { "%E9", "%E9" },             // invalid UTF-8: the segment as it came
        { "%C0%AF", "%C0%AF" },       // overlong
        { "%ED%A0%80", "%ED%A0%80" }, // a UTF-16 surrogate encoded in UTF-8
        // ⚠️ .NET divergence: Uri re-escapes a % not followed by two hex digits as %25 before the SDK sees the path
        // (measured: a%zz → a%25zz, a%2 → a%252), so these decode back to what was sent — the other SDKs return the same
        // string because their decode fails. Where a bad % meets invalid UTF-8 the strings part: .NET returns its own
        // re-escaped segment (%E9%25zz), the other SDKs the Location text (%E9%zz).
        { "a%zz", "a%zz" },
        { "a%2", "a%2" },
        { "%E9%zz", "%E9%25zz" },
    };

    [Theory]
    [MemberData(nameof(CreatedIdDecodeVectors))]
    public void CreatedId_decodes_the_Location_segment_as_UTF8(string segment, string id)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, "http://kc/admin/realms/r/users");
        using var resp = new HttpResponseMessage(System.Net.HttpStatusCode.Created) { RequestMessage = request };
        resp.Headers.Location = new Uri("http://kc/admin/realms/r/users/" + segment);
        Assert.Equal(id, AdminClient.CreatedId(resp));
    }

    /// <summary>A client id sent in the representation and the Location segment Keycloak answers with: the sent id, as
    /// sent — the Location keeps valid %XX triples, so only the sent value is exact. An empty id is no id.</summary>
    public static TheoryData<string?, string, string> CreatedIdDecodeSentIds() => new()
    {
        { "a%2eb", "a%2eb", "a%2eb" },
        { "a%252eb", "a%252eb", "a%252eb" },
        { "a%2e?", "a%2e%3F", "a%2e?" },
        { EAcute + "-id", "%C3%A9-id", EAcute + "-id" },
        { "", "%C3%A9-id", EAcute + "-id" },
        { null, "%C3%A9-id", EAcute + "-id" },
    };

    [Theory]
    [MemberData(nameof(CreatedIdDecodeSentIds))]
    public async Task CreatedId_decodes_nothing_when_clients_create_sent_its_id(string? sent, string segment, string id)
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/clients").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(201)
                 .WithHeader("Location", $"{_mock.Urls[0]}/admin/realms/r/clients/{segment}"));
        Assert.Equal(id, await admin.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc", Id = sent }));
    }

    /// <summary>A sent client id changes no failure: a 201 without a Location, naming another collection or no id is still
    /// the no-id 500, and an error status still throws its error.</summary>
    [Theory]
    [InlineData(201, null)]
    [InlineData(201, "/admin/realms/r/groups/svc-id")]
    [InlineData(201, "/admin/realms/r/clients/")]
    [InlineData(409, "/admin/realms/r/clients/svc-id")]
    public async Task CreatedId_decodes_no_failure_away_on_clients_create_with_a_sent_id(int status, string? location)
    {
        await using var admin = await BuildAsync();
        var answer = Response.Create().WithStatusCode(status);
        if (location is not null)
            answer = answer.WithHeader("Location", _mock.Urls[0] + location);
        _mock.Given(Request.Create().WithPath("/admin/realms/r/clients").UsingPost()).RespondWith(answer);
        var error = await Record.ExceptionAsync(() => admin.Clients.CreateAsync(new ClientRepresentation { ClientId = "svc", Id = "svc-id" }));
        var admin500 = error is KeycloakAdminException { StatusCode: 500, Message: "resource created but no id returned in Location header" };
        Assert.True(status == 201 ? admin500 : error is KeycloakConflictException, $"{status} {location}: got {error?.GetType().Name}: {error?.Message}");
    }

    [Fact]
    public async Task CreatedId_decodes_the_Location_on_users_create()
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath("/admin/realms/r/users").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(201)
                 .WithHeader("Location", $"{_mock.Urls[0]}/admin/realms/r/users/%C3%A9-id"));
        var id = await admin.Users.CreateAsync(new UserRepresentation { Username = "alice" });
        Assert.Equal(EAcute + "-id", id);
    }

    /// <summary>Users and groups never keep a sent id (users answers 400, groups reads it as a move), so their create
    /// ignores the representation's id and returns the one the Location names.</summary>
    [Theory]
    [InlineData("users")]
    [InlineData("groups")]
    public async Task CreatedId_decodes_the_Location_not_a_stale_id_on_users_and_groups_create(string resource)
    {
        await using var admin = await BuildAsync();
        _mock.Given(Request.Create().WithPath($"/admin/realms/r/{resource}").UsingPost())
             .RespondWith(Response.Create().WithStatusCode(201)
                 .WithHeader("Location", $"{_mock.Urls[0]}/admin/realms/r/{resource}/{Uuid}"));
        var id = resource == "users"
            ? await admin.Users.CreateAsync(new UserRepresentation { Username = "alice", Id = "stale-id" })
            : await admin.Groups.CreateAsync(new GroupRepresentation { Name = "team", Id = "stale-id" });
        Assert.Equal(Uuid, id);
    }
}
