using System.Net;
using System.Net.Http.Json;
using System.Runtime.CompilerServices;
using System.Text;
using System.Text.Json;
using Keycloak.AuthServices.Sdk;              // KeycloakHttpClientException
using Keycloak.AuthServices.Sdk.Admin;         // IKeycloakClient
// ⚠️ Alias REQUIRED: inside namespace Xzawed.Keycloak.Admin, the bare name `KeycloakClient` binds to the
// enclosing-namespace facade Xzawed.Keycloak.KeycloakClient (private ctor) — an enclosing-namespace type
// wins over an inner `using`. `new KeycloakClient(http)` would be CS1729. Alias to the library type.
using KcAdminClient = Keycloak.AuthServices.Sdk.Admin.KeycloakClient;

namespace Xzawed.Keycloak.Admin;

/// <summary>Admin REST facade. users/groups/realm-get go through the typed Keycloak.AuthServices client;
/// clients/roles/realm-CRUD use raw REST on the same bearer-authed HttpClient. Lower-library errors are
/// converted to the KeycloakException hierarchy at the boundary.</summary>
public sealed class AdminClient : IAsyncDisposable, IDisposable
{
    private readonly HttpClient _http;          // bearer-authed via BearerHandler; owned
    private readonly IKeycloakClient _typed;     // typed as interface => default interface methods callable
    public string Realm { get; }

    /// <summary>The base address the admin requests resolve against — the canonical ServerUrl plus <c>/</c>.</summary>
    internal Uri BaseAddress => _http.BaseAddress!;

    public UsersResource Users { get; }
    public ClientsResource Clients { get; }
    public RealmsResource Realms { get; }
    public RolesResource Roles { get; }
    public GroupsResource Groups { get; }

    private AdminClient(HttpClient http, string realm)
    {
        _http = http;
        _typed = new KcAdminClient(http);        // Keycloak.AuthServices concrete, held as IKeycloakClient
        Realm = realm;
        var configured = new RealmAdmin(this, realm);
        Users = configured.Users;
        Clients = configured.Clients;
        Realms = new RealmsResource(this);
        Roles = configured.Roles;
        Groups = configured.Groups;
    }

    /// <summary>The users, clients, roles and groups of another realm, administered with this client. The access token still
    /// comes from the configured realm (same token provider, connection pool, timeouts and errors); only the realm in the
    /// request path differs. The account needs rights in that realm; without them its calls fail as any forbidden call does
    /// (<see cref="KeycloakForbiddenException"/>). This client and other views are not affected.
    /// <para>Nothing is sent here. A name <see cref="KeycloakConfig.Realm"/> refuses — null, empty, <c>"."</c> or
    /// <c>".."</c> — is refused with the same <see cref="KeycloakConfigException"/>. The view holds nothing of its own to
    /// dispose: it ends with this client.</para>
    /// <para>⚠️ Pass a realm name your application chose, never one taken from a request. The server allows whatever the
    /// service account's rights allow, and for an account in the <c>master</c> realm that can be every realm.</para></summary>
    public RealmAdmin ForRealm(string realm)
    {
        KeycloakConfig.RequireRealm(realm);
        return new RealmAdmin(this, realm);
    }

    /// <summary>Builds a bearer-authed admin client and authenticates eagerly through <paramref name="tokenProvider"/> (one
    /// token fetch). Faults before any network if the config fails the checks <see cref="KeycloakConfig.Normalized"/>
    /// applies (ServerUrl, a realm of exactly "." or "..", timeouts) — ClientId and ClientSecret excepted, which this path
    /// never reads: the injected provider authenticates. The client is built from the normalized copy.</summary>
    public static async Task<AdminClient> CreateAsync(KeycloakConfig cfg, ITokenProvider tokenProvider, CancellationToken ct = default)
    {
        // 주입 경로도 파사드와 같은 설정 규칙을 탄다 — 전에는 Realm ".." 이 GET /admin/users/u1 로, ftp:// 가 날것의
        // NotSupportedException 으로 나갔다(net8 · net10 실측).
        cfg = cfg.NormalizedForAdmin();
        var http = new HttpClient(new BearerHandler(tokenProvider)
        {
            // Shared with the facade HttpClient so pool lifetime / connect timeout / SSRF
            // redirect hardening cannot drift between auth and admin transports.
            InnerHandler = HttpTransport.CreateHandler(cfg),
        })
        {
            BaseAddress = new Uri(cfg.ServerUrl.TrimEnd('/') + "/"),   // must end with '/'
            Timeout = TimeSpan.FromMilliseconds(cfg.ReadTimeoutMs),
            DefaultRequestHeaders = { UserAgent = { HttpTransport.UserAgent } },
        };
        try { await tokenProvider.GetAccessTokenAsync(ct).ConfigureAwait(false); } // authenticate on first admin build (§5.1)
        catch { http.Dispose(); throw; }                                            // don't leak the client on failed warm-up
        return new AdminClient(http, cfg.Realm);
    }

    /// <summary>Test seam: a facade over an already-built <paramref name="http"/> (no warm-up) — lets a test observe the
    /// facade's disposal through the <see cref="HttpClient"/> it owns.</summary>
    internal static AdminClient Over(HttpClient http, string realm) => new(http, realm);

    /// <summary>Escape hatch: the underlying typed admin client (documented hiding-exception).</summary>
    public IKeycloakClient Raw => _typed;

    // ---- boundary helpers ----

    /// <summary>What <see cref="BearerHandler"/> saw on the current typed call: the status of the admin response, and whether
    /// the token provider threw before any request went out.</summary>
    /// <remarks>The typed client decodes the body itself, an error body too (for its message). When it cannot — invalid
    /// UTF-8, an unpaired surrogate escape — it throws <see cref="JsonException"/>, which carries no status; that escaped
    /// the SDK raw (measured: <c>UndecodableResponseTests</c>). The status lets a 404 whose body is undecodable stay a
    /// <see cref="KeycloakNotFoundException"/>. One box per call, flowing down the call's own async context.
    /// ⚠️ A token provider that parses its own token response throws System.Text.Json's <see cref="JsonException"/> before
    /// any response too. That failure is the provider's, and the call ends in it unchanged — as the warm-up in
    /// <see cref="CreateAsync"/>, every raw call and the typed creates always did; the typed arms called it a request body
    /// that could not be encoded (measured: <c>TokenProviderFailureTests</c>).
    /// <para>It also keeps the bearer that response's request carried, for <see cref="Withholds"/> — the one sent, not a fresh
    /// read of the provider, which may have refreshed since.</para></remarks>
    private static readonly AsyncLocal<StrongBox<(int Status, bool TokenProviderFailed, string? Sent)>?> TypedCallState = new();

    internal static void Observe(HttpStatusCode status, string sent)
    {
        if (TypedCallState.Value is { } call)
        {
            call.Value.Status = (int)status;
            call.Value.Sent = sent;
        }
    }

    /// <summary>Set inside every facade call — typed read, typed write, typed create and every raw REST call
    /// (<see cref="SendRawAsync"/>) — and never by <see cref="Raw"/>: only a facade request answered 401 reaches the
    /// provider's <see cref="ITokenInvalidator"/> (<see cref="BearerHandler"/>).</summary>
    private static readonly AsyncLocal<bool> FacadeCall = new();

    /// <summary>Marks the admin requests the current facade call sends. Call it inside an async method: the mark ends with
    /// that method.</summary>
    private static void MarkFacadeCall() => FacadeCall.Value = true;

    /// <summary>Whether the request being sent is a facade call's — clearing the mark for the rest of the sending, so a
    /// request the token provider makes meanwhile is not taken for the facade's (as <see cref="AdminResponseBody.TakeUnread"/>).</summary>
    internal static bool TakeFacadeCall()
    {
        if (!FacadeCall.Value)
            return false;
        FacadeCall.Value = false;
        return true;
    }

    /// <summary>The token provider threw; what reaches the typed call's boundary is its failure.</summary>
    internal static void ObserveTokenProviderFailure()
    {
        if (TypedCallState.Value is { } call)
            call.Value.TokenProviderFailed = true;
    }

    /// <summary>A typed read. <paramref name="shape"/> is the first token its 2xx body's top-level value must be —
    /// <see cref="JsonTokenType.StartArray"/> for a listing, whose every element must then be an object,
    /// <see cref="JsonTokenType.StartObject"/> for a get (<see cref="AdminResponseBody.SettleAsync"/>).</summary>
    internal async Task<T> CallTypedAsync<T>(JsonTokenType shape, Func<IKeycloakClient, Task<T>> fn)
    {
        AdminResponseBody.MarkFacadeRead(shape);
        MarkFacadeCall();
        var call = TypedCallState.Value = new();
        try { return await fn(_typed).ConfigureAwait(false); }
        catch (KeycloakHttpClientException ex) { throw HttpError(ex, call.Value.Sent); }
        catch (JsonException ex) when (!call.Value.TokenProviderFailed) { throw Undecodable(call.Value.Status, ex); }
        catch (Exception ex) when (call.Value.Status != 0 && IsUnsupportedCharset(ex)) { throw Undecodable(call.Value.Status, ErrorCause.WithholdAll(ex)); }
        catch (HttpRequestException ex) { throw new KeycloakTransportException("admin request failed", ex); }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException) { throw new KeycloakTransportException("admin request timed out", ex); }
    }

    /// <summary>A typed write — its 2xx body is never read (<see cref="AdminResponseBody"/>).</summary>
    internal async Task WriteTypedAsync(Func<IKeycloakClient, Task> fn)
    {
        AdminResponseBody.LeaveUnread();
        MarkFacadeCall();
        var call = TypedCallState.Value = new();
        try { await fn(_typed).ConfigureAwait(false); }
        catch (KeycloakHttpClientException ex) { throw HttpError(ex, call.Value.Sent); }
        catch (JsonException ex) when (!call.Value.TokenProviderFailed) { throw Undecodable(call.Value.Status, ex); }
        catch (Exception ex) when (call.Value.Status != 0 && IsUnsupportedCharset(ex)) { throw Undecodable(call.Value.Status, ErrorCause.WithholdAll(ex)); }
        catch (HttpRequestException ex) { throw new KeycloakTransportException("admin request failed", ex); }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException) { throw new KeycloakTransportException("admin request timed out", ex); }
    }

    /// <summary>The SDK error for a body the typed client could not decode — malformed JSON, or a charset .NET does not
    /// support — under its own status when that was an error response, as <see cref="GetJsonAsync{T}"/> reports a success
    /// body otherwise; or, for a JSON failure with no response seen that the token provider did not throw, the request body.
    /// <see cref="BearerHandler"/> already turns a body the serializer refuses into that same error where it is written,
    /// inside the transport (<c>UnencodableRequestBodyTests</c>); the arm keeps the answer the same for one that surfaces
    /// here instead.</summary>
    private static KeycloakException Undecodable(int status, Exception? ex) => status switch
    {
        0 => new KeycloakTransportException(UnencodableBody, ex),
        >= 300 => KeycloakErrorMapping.MapHttpError(status, "admin error response body could not be decoded", ex),
        _ => new KeycloakAdminException(500, UndecodableBody, ex),
    };

    /// <summary>The SDK error for the typed client's error response, its body as the message — unless that text is not one to
    /// quote (<see cref="ResponseCharset.IsQuotable"/>: a body in another encoding read as UTF-8), which is withheld as an
    /// undecodable error body is, its chain with it; or the text is withheld (<see cref="Withholds"/>), its chain with it.</summary>
    /// <remarks>The typed client's exception keeps the whole body (<c>HttpResponse</c>, and <c>error</c> in its message; its
    /// inner exception's message names the status line) — all of it reachable through the cause, so the bearer is looked for
    /// there too, not only in the text the message quotes. Not through <c>ToString()</c>: that copies the body again
    /// (<c>AdminResponseBodyAllocationTests</c>).</remarks>
    private static KeycloakException HttpError(KeycloakHttpClientException ex, string? sent)
    {
        if (!ResponseCharset.IsQuotable(ex.HttpResponse))
            return Undecodable(ex.StatusCode, ErrorCause.WithholdAll(ex));
        var text = ex.Response?.ErrorDescription ?? ex.HttpResponse ?? ex.Message;
        return Withholds(text, sent) || CauseEchoes(ex, sent)
            ? KeycloakErrorMapping.MapHttpError(ex.StatusCode, BodyWithheld, ErrorCause.WithholdAll(ex))
            : KeycloakErrorMapping.MapHttpError(ex.StatusCode, text, ex);
    }

    /// <summary>What an admin error carries in place of the server's text when that text is withheld.</summary>
    internal const string BodyWithheld = "response body withheld";

    /// <summary>Whether an admin error response's text is withheld from the SDK error (registry
    /// <c>error-message-surface-unspecified</c>, the same rule in .NET, Go and Node): it echoes the bearer the request sent
    /// (<paramref name="sent"/>, ordinal), or it holds a CR or LF — a server-chosen line break that would forge log lines.</summary>
    private static bool Withholds(string text, string? sent) => text.AsSpan().IndexOfAny('\r', '\n') >= 0 || Echoes(text, sent);

    private static bool Echoes(string? text, string? sent) =>
        !string.IsNullOrEmpty(sent) && text is not null && text.Contains(sent, StringComparison.Ordinal);

    /// <summary>Whether the typed client's exception carries <paramref name="sent"/> — in its body, or a message down its chain.</summary>
    private static bool CauseEchoes(KeycloakHttpClientException ex, string? sent)
    {
        if (Echoes(ex.HttpResponse, sent))
            return true;
        for (Exception? e = ex; e is not null; e = e.InnerException)
        {
            if (Echoes(e.Message, sent))
                return true;
        }
        return false;
    }

    /// <summary>The bearer <paramref name="resp"/>'s request carried — what followed <c>Bearer </c> in its header, which only
    /// <see cref="BearerHandler"/> sets.</summary>
    private static string? SentBearer(HttpResponseMessage resp) => resp.RequestMessage?.Headers.Authorization?.Parameter;

    internal const string UndecodableBody = "admin response body could not be decoded";

    /// <summary>The message for a request body System.Text.Json would not write, or would rewrite (an unpaired surrogate,
    /// <see cref="EncodableBody"/>) — every admin write, typed or raw.</summary>
    internal const string UnencodableBody = "admin request failed: the request body could not be encoded as JSON";

    /// <summary>Whether <paramref name="ex"/> is .NET refusing the charset a response's <c>Content-Type</c> names — the body
    /// was never read. It escaped the admin calls that read a body raw, an unknown name quoted in its chain (measured:
    /// <c>UnsupportedCharsetResponseTests</c>). Only an error body gets here: a facade read's 2xx is read only as
    /// <c>application/json</c>, and a JSON body's charset has no effect (<see cref="AdminResponseBody.SettleAsync"/>).</summary>
    /// <remarks>An unknown name makes <c>Encoding.GetEncoding</c> throw <see cref="ArgumentException"/>, quoting it, which
    /// <see cref="HttpContent"/>'s string read and System.Net.Http.Json wrap in <see cref="InvalidOperationException"/>;
    /// UTF-7, disabled under every alias, makes it throw <see cref="NotSupportedException"/>, which neither wraps (8.0 and
    /// 10.0 alike). ⚠️ Keyed on that lookup, never on the type or the assembly that throws it: System.Net.Http also throws
    /// <see cref="InvalidOperationException"/> for a state error — a request URI it will not send, a disposed client — and
    /// that is no bad response. ⚠️ On the typed path it also takes a response seen (<see cref="Observe"/>): the token
    /// provider runs inside the same call before one arrives, and a consumer's provider that reads its own HTTP response
    /// throws exactly this.</remarks>
    private static bool IsUnsupportedCharset(Exception ex) => ex switch
    {
        InvalidOperationException { InnerException: ArgumentException lookup } => IsEncodingLookup(lookup),
        NotSupportedException => IsEncodingLookup(ex),
        _ => false,
    };

    /// <summary>Thrown inside CoreLib's <c>System.Text</c> — <c>Encoding.GetEncoding</c> and the name table behind it.</summary>
    // internal, not private: ExceptionFilterInputTests calls it with inputs the transport never produces (no TargetSite · no declaring type).
    internal static bool IsEncodingLookup(Exception ex) =>
        ex.TargetSite?.DeclaringType is { Namespace: "System.Text" } type && type.Assembly == typeof(Encoding).Assembly;

    internal async Task<string> CreateReturningIdAsync(Func<IKeycloakClient, Task<HttpResponseMessage>> fn, CancellationToken ct)
    {
        AdminResponseBody.LeaveUnread();
        MarkFacadeCall();
        HttpResponseMessage resp;
        try { resp = await fn(_typed).ConfigureAwait(false); }
        catch (HttpRequestException ex) { throw new KeycloakTransportException("admin request failed", ex); }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException) { throw new KeycloakTransportException("admin request timed out", ex); }
        using (resp)
            return await IdFromLocationAsync(resp, null, ct).ConfigureAwait(false);
    }

    internal async Task<HttpResponseMessage> SendRawAsync(HttpRequestMessage req, CancellationToken ct)
    {
        MarkFacadeCall();
        HttpResponseMessage resp;
        try { resp = await _http.SendAsync(req, ct).ConfigureAwait(false); }
        catch (HttpRequestException ex) { throw new KeycloakTransportException("admin request failed", ex); }
        catch (OperationCanceledException ex) when (ex.InnerException is TimeoutException) { throw new KeycloakTransportException("admin request timed out", ex); }
        if (!resp.IsSuccessStatusCode)
        {
            var error = await ErrorResponseAsync(resp, ct).ConfigureAwait(false);
            resp.Dispose(); // 에러 경로에서 호출자가 소유권을 못 받으므로 여기서 폐기(커넥션 반환)
            throw error;
        }
        return resp;
    }

    /// <summary>A raw write — its 2xx body is never read (<see cref="AdminResponseBody"/>).</summary>
    internal async Task WriteRawAsync(HttpRequestMessage req, CancellationToken ct)
    {
        AdminResponseBody.LeaveUnread();
        (await SendRawAsync(req, ct).ConfigureAwait(false)).Dispose();
    }

    /// <summary>The SDK error for an admin error response, its body as the message. A body in a charset .NET does not
    /// support, or text not to quote (<see cref="ResponseCharset.IsQuotable"/>), gets the error the typed path gives an error
    /// body it cannot decode, under the same status; a body withheld (<see cref="Withholds"/>), <see cref="BodyWithheld"/>.</summary>
    private static async Task<KeycloakException> ErrorResponseAsync(HttpResponseMessage resp, CancellationToken ct)
    {
        var status = (int)resp.StatusCode;
        string text;
        try { text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false); }
        catch (Exception ex) when (IsUnsupportedCharset(ex)) { return Undecodable(status, ErrorCause.WithholdAll(ex)); }
        if (!ResponseCharset.IsQuotable(text))
            return Undecodable(status, null);
        return KeycloakErrorMapping.MapHttpError(status, Withholds(text, SentBearer(resp)) ? BodyWithheld : text);
    }

    /// <summary>A raw read, <paramref name="shape"/> as for <see cref="CallTypedAsync{T}"/>.</summary>
    internal Task<T> GetJsonAsync<T>(JsonTokenType shape, string relativeUrl, CancellationToken ct)
        => ReadJsonAsync<T>(HttpMethod.Get, shape, relativeUrl, ct);

    /// <summary><see cref="GetJsonAsync{T}"/> under another verb — a POST without a body whose answer is read
    /// (<see cref="ClientsResource.RegenerateSecretAsync"/>).</summary>
    internal async Task<T> ReadJsonAsync<T>(HttpMethod verb, JsonTokenType shape, string relativeUrl, CancellationToken ct)
    {
        AdminResponseBody.MarkFacadeRead(shape);
        using var req = new HttpRequestMessage(verb, relativeUrl);
        using var resp = await SendRawAsync(req, ct).ConfigureAwait(false);
        T? value;
        // No charset lookup can fail here: the body reached this read only as application/json (AdminResponseBody.SettleAsync),
        // whose charset ReadJsonAsUtf8 has already named utf-8 — or left none, when the parser refused the header.
        try { value = await resp.Content.ReadFromJsonAsync<T>(cancellationToken: ct).ConfigureAwait(false); }
        catch (Exception ex) when (ex is JsonException or NotSupportedException)
        {
            // "could not be decoded", not "was not valid JSON": an unpaired surrogate escape is valid JSON (RFC 8259 §8.2)
            // that System.Text.Json will not decode.
            throw new KeycloakAdminException(500, UndecodableBody, ex);
        }
        // Not null: AdminResponseBody.SettleAsync let through only a body whose top-level value is an array or an object
        // (JsonTopLevel) — a top-level null, which System.Text.Json reads as null, was the not json error there.
        return value!;
    }

    /// <summary>A raw create returning the id its <c>Location</c> names — <paramref name="sentId"/>, the id the posted
    /// representation carries, in its place when non-empty (<see cref="CreatedId"/>).</summary>
    internal async Task<string> CreateRawReturningIdAsync(string relativeUrl, object body, string? sentId, CancellationToken ct)
    {
        AdminResponseBody.LeaveUnread();
        using var req = new HttpRequestMessage(HttpMethod.Post, relativeUrl) { Content = JsonContent.Create(body) };
        using var resp = await SendRawAsync(req, ct).ConfigureAwait(false);
        return await IdFromLocationAsync(resp, sentId, ct).ConfigureAwait(false);
    }

    private async Task<string> IdFromLocationAsync(HttpResponseMessage resp, string? sentId, CancellationToken ct)
    {
        if (!resp.IsSuccessStatusCode)
            throw await ErrorResponseAsync(resp, ct).ConfigureAwait(false);
        return CreatedId(resp, sentId) ?? throw new KeycloakAdminException(500, "resource created but no id returned in Location header");
    }

    /// <summary>The id a create's <c>Location</c> names (registry <c>admin-create-relative-location</c>, the same rule in the
    /// eight SDKs whose creates return an id — PHP's return nothing): the value resolved against the URL the create was sent
    /// to (RFC 9110 §10.2.2 — a relative one too), then the last segment of the resolved path (one trailing <c>/</c>
    /// ignored), whose segment before it must be the collection the create posted to. Never the query or the fragment. Null
    /// — no id — when the value is absent, empty or does not parse, or the resolved path names no id in that collection
    /// (another collection's id included).
    /// <para>The id returned (registry <c>admin-created-id-encoding-divergent</c>): <paramref name="sentId"/> when non-empty —
    /// only a clients create passes one, since Keycloak stores a sent client id verbatim while its <c>Location</c> keeps valid
    /// <c>%XX</c> triples and encodes the rest, so only the sent value is exact (users refuses a sent id, groups reads it as
    /// a move). Otherwise the segment percent-decoded as UTF-8 (<see cref="DecodeSegment"/>), or the segment itself when it
    /// does not decode.</para>
    /// <para>⚠️ .NET's <see cref="Uri"/> has already canonicalised the escapes in the path this reads: <c>%2e</c> is
    /// <c>.</c>, hex digits are upper case, and a <c>%</c> not followed by two hex digits is <c>%25</c> — so a malformed
    /// <c>Location</c> (<c>a%zz</c>) decodes here where the other SDKs return it unchanged (the same string, unless invalid
    /// UTF-8 is in it too: <c>%E9%zz</c> comes back as <c>%E9%25zz</c>). Raw non-ASCII in the header reaches the path
    /// UTF-8-escaped (a lone Latin-1 byte read as its character).</para></summary>
    internal static string? CreatedId(HttpResponseMessage resp, string? sentId = null)
    {
        var location = resp.Headers.Location;
        var target = resp.RequestMessage?.RequestUri;
        if (location is null || target is null || location.OriginalString.Trim(' ', '\t').Length == 0
            || !Uri.TryCreate(target, location, out var resolved))
            return null;
        var (collection, id) = LastSegments(resolved.AbsolutePath);
        if (id.Length == 0 || collection != LastSegments(target.AbsolutePath).Last)
            return null;
        return string.IsNullOrEmpty(sentId) ? DecodeSegment(id) : sentId;
    }

    /// <summary><paramref name="segment"/> percent-decoded, strictly: each <c>%</c> and the two hex digits after it (either
    /// case) become one byte, nothing else changes (<c>+</c> stays <c>+</c>), and the bytes must be valid UTF-8 (no overlong
    /// form, no surrogate). Otherwise — a <c>%</c> without two hex digits, or bytes that are not UTF-8 — the segment as it
    /// came. Not <see cref="Uri.UnescapeDataString(string)"/>: that leaves a bad escape in place instead of failing.</summary>
    internal static string DecodeSegment(string segment)
    {
        var input = Encoding.UTF8.GetBytes(segment);
        var output = new byte[input.Length];
        var n = 0;
        for (var i = 0; i < input.Length; i++)
        {
            if (input[i] != (byte)'%')
            {
                output[n++] = input[i];
                continue;
            }
            if (i + 2 >= input.Length || !Uri.IsHexDigit((char)input[i + 1]) || !Uri.IsHexDigit((char)input[i + 2]))
                return segment;
            output[n++] = (byte)((Uri.FromHex((char)input[i + 1]) << 4) | Uri.FromHex((char)input[i + 2]));
            i += 2;
        }
        return System.Text.Unicode.Utf8.IsValid(output.AsSpan(0, n)) ? Encoding.UTF8.GetString(output, 0, n) : segment;
    }

    /// <summary>The last two segments of a URI path, one trailing <c>/</c> ignored — the first null when it has one only.</summary>
    private static (string? BeforeLast, string Last) LastSegments(string path)
    {
        var segments = (path.EndsWith('/') ? path[..^1] : path).Split('/');
        return (segments.Length < 2 ? null : segments[^2], segments[^1]);
    }

    public void Dispose() => _http.Dispose();

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
