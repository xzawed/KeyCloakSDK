using System.Net;
using System.Text.Json;
using System.Text.Unicode;
using Duende.IdentityModel.Client;

namespace Xzawed.Keycloak;

/// <summary>What Duende sends every token and introspection request through: the SDK's <see cref="HttpClient"/>, handing back
/// only a response that arrived in full, to be read as UTF-8 — registry <c>token-response-class-divergent</c> (decisions D1
/// and D2).</summary>
/// <remarks>
/// <para><b>Arrived in full.</b> The client buffers a response before <c>SendAsync</c> returns
/// (<see cref="HttpCompletionOption.ResponseContentRead"/>), so a response it hands back arrived whole: a body with a declared
/// length (<c>Content-Length</c> or chunked) cut short, one over the 1,048,576-byte cap and broken framing all make
/// <c>SendAsync</c> throw first, which Duende reports with no <see cref="ProtocolResponse.HttpResponse"/> — a
/// <see cref="KeycloakTransportException"/>. What is refused after that is a <see cref="KeycloakAuthException"/>
/// (<see cref="TokenResponseVerdict"/>). ⚠️ A body with no declared length ends where the server closes the connection
/// (RFC 9112 §6.3), so one cut short cannot be told from a whole one: it is judged as arrived (<c>TokenResponseClassTests</c>,
/// the close-delimited cell). Keycloak always declares the length.</para>
/// <para>That a response arrived is also recorded on the request (<see cref="ResponseArrival"/>), for the failures Duende
/// raises only after this send returned.</para>
/// <para><b>D1 — a 200 body is UTF-8</b> (RFC 8259 §8.1), checked on its raw bytes. Duende reads the body with
/// <see cref="HttpContent.ReadAsStringAsync()"/>, which turns a sequence that is not UTF-8 into U+FFFD without an error: the
/// grants returned an access token, and introspection claims, the IdP never sent (measured 2026-11-10). Any other status —
/// a 2xx other than 200 included: only 200 is a token or introspection response's success (registry
/// <c>token-success-status-range-divergent</c>) — is judged by its status, so its body is not checked.</para>
/// <para><b>D2 — the body is read as UTF-8 whatever <c>charset</c> the <c>Content-Type</c> names</b>: these responses are JSON
/// (RFC 6749 §5.1, RFC 7662 §2.2), and a charset parameter has no effect on JSON (RFC 8259 §11). .NET honoured it — an unknown
/// name failed the read, and a usable token labelled <c>charset=x-no-such-charset</c> was a
/// <see cref="KeycloakTransportException"/> (measured 2026-11-10).</para>
/// <para>It replaces <see cref="HttpMessageInvoker.SendAsync"/> rather than wrapping a handler: the base's send logs a request
/// no <see cref="HttpClient"/> has sent yet to System.Net.Http's telemetry, and the client then logs it again — every token
/// request counted twice (measured on the first cut: <c>TokenResponseClassTests</c>).</para>
/// </remarks>
internal sealed class TokenEndpointInvoker : HttpMessageInvoker
{
    private readonly HttpClient _http;

    /// <param name="http">The client the request goes out on — it applies the timeout and the response cap.</param>
    internal TokenEndpointInvoker(HttpClient http) : base(Unused.Handler, disposeHandler: false) => _http = http;

    public override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        // Grants do not put a record on the request; introspection does. Either way the raw bytes have to be readable
        // again after Duende parses them, so a code can be withheld from a body that cannot be used.
        ResponseArrival.Ensure(request);
        var response = await _http.SendAsync(request, cancellationToken).ConfigureAwait(false);
        ResponseArrival.Record(request, response);
        try
        {
            if (response.Content is { } content)
            {
                var raw = await content.ReadAsByteArrayAsync(cancellationToken).ConfigureAwait(false);
                ResponseArrival.Store(request, raw);
                var copy = new ByteArrayContent(raw);
                // NonValidated, not the parsed view: a Content-Type the parser rejects (application/json;) is still
                // the raw value, and the parsed view drops it. JsonMedia reads the copy Record captured, not this.
                foreach (var header in content.Headers.NonValidated)
                {
                    if (header.Key.Equals("Content-Length", StringComparison.OrdinalIgnoreCase))
                        continue;
                    copy.Headers.TryAddWithoutValidation(header.Key, header.Value);
                }
                response.Content = copy;
                // Record already kept the raw Content-Type. Reading ContentType parses it and NonValidated then
                // returns the normalised type (application / json becomes application/json), so JsonMedia must not.
                ResponseCharset.ReadAsUtf8(response.Content.Headers);
                // Only a 200 labelled application/json is refused here. Any other label is refused for the label,
                // before these bytes are judged (TokenResponseVerdict.RefuseUnusable200).
                if (response.StatusCode == HttpStatusCode.OK
                    && TokenResponseVerdict.JsonMedia(response)
                    && !Utf8.IsValid(raw))
                {
                    throw new TokenResponseNotUtf8Exception((int)response.StatusCode);
                }
            }
            return response;
        }
        catch
        {
            response.Dispose();
            throw;
        }
    }

    /// <summary>The handler the base requires. Nothing calls it: <see cref="SendAsync"/> replaces the base's one path to it, and
    /// Duende sends through that path alone.</summary>
    private sealed class Unused : HttpMessageHandler
    {
        internal static readonly Unused Handler = new();

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            throw new NotSupportedException("token requests go out through the SDK's HttpClient");
    }
}

/// <summary>Whether a token or introspection request got a response, and its status — recorded by
/// <see cref="TokenEndpointInvoker"/> once the response arrived in full, read by <c>AuthClient</c> when Duende then fails while
/// reading it.</summary>
/// <remarks>Duende sends a clone of the request it is given, and the clone carries the original's
/// <see cref="HttpRequestMessage.Options"/> entries by reference (<c>ProtocolRequest.Clone</c>) — so this object, put there
/// before the call, is what the invoker writes to. A flag set on the clone would never reach the caller.</remarks>
internal sealed class ResponseArrival
{
    private static readonly HttpRequestOptionsKey<ResponseArrival> Key = new("Xzawed.Keycloak.ResponseArrival");

    private ResponseArrival() { }

    /// <summary>The status of the response that arrived; null while none has — as <see cref="KeycloakAuthException.StatusCode"/>
    /// is when no response decided the failure.</summary>
    internal int? Status { get; private set; }

    /// <summary>Whether the media type is exactly <c>application/json</c> (<see cref="TokenResponseVerdict.JsonMedia"/>).
    /// The value is every Content-Type field line joined with <c>, </c>; a comma anywhere in it is not JSON. Null until
    /// <see cref="Record"/>. The raw <see cref="Body"/> is not changed to match it.</summary>
    internal bool? JsonMedia { get; private set; }

    /// <summary>The raw <c>Content-Type</c> value: every field line joined with <c>, </c> (RFC 9110 §5.3), captured
    /// before anything reads <see cref="System.Net.Http.Headers.HttpContentHeaders.ContentType"/>. Null when the
    /// header is absent. Set only by <see cref="CaptureMediaType"/>.</summary>
    private string? _mediaType;

    private bool _mediaTypeCaptured;

    /// <summary>The response body as it arrived, before a charset decoder replaced a byte. Null until
    /// <see cref="TokenEndpointInvoker"/> has read it. A <c>byte[]</c>, so a dump does not read it as text.</summary>
    internal byte[]? Body { get; private set; }

    /// <summary>A new record, carried by <paramref name="request"/> to whatever sends it.</summary>
    internal static ResponseArrival On(HttpRequestMessage request)
    {
        var arrival = new ResponseArrival();
        request.Options.Set(Key, arrival);
        return arrival;
    }

    /// <summary>Puts a record on <paramref name="request"/> when the caller did not (the grants).</summary>
    internal static void Ensure(HttpRequestMessage request)
    {
        if (!request.Options.TryGetValue(Key, out _))
            On(request);
    }

    /// <summary>Records that <paramref name="request"/> got <paramref name="response"/>.</summary>
    internal static void Record(HttpRequestMessage request, HttpResponseMessage response)
    {
        if (request.Options.TryGetValue(Key, out var arrival))
        {
            arrival.Status = (int)response.StatusCode;
            // Before ReadAsUtf8. ContentType's getter parses the header and stores the normalised value, and
            // NonValidated returns that from then on — so this copy is the only raw value JsonMedia may use.
            arrival.CaptureMediaType(response);
            arrival.JsonMedia = TokenResponseVerdict.JsonMedia(response);
        }
    }

    /// <summary>Reads the raw <c>Content-Type</c> off <paramref name="response"/> once. A later read of the parsed
    /// view must not replace it.</summary>
    internal void CaptureMediaType(HttpResponseMessage response)
    {
        _mediaType = ReadMediaType(response.Content);
        _mediaTypeCaptured = true;
    }

    /// <summary>The raw <c>Content-Type</c> for <paramref name="response"/>: every field line joined with <c>, </c>
    /// (RFC 9110 §5.3). The value <see cref="Record"/> captured, or the header still on the content when this
    /// response was not recorded.</summary>
    internal static string? MediaTypeOf(HttpResponseMessage? response)
    {
        if (response?.RequestMessage is { } request && request.Options.TryGetValue(Key, out var arrival) && arrival._mediaTypeCaptured)
            return arrival._mediaType;
        return ReadMediaType(response?.Content);
    }

    /// <summary>Every <c>Content-Type</c> field line on <paramref name="content"/>, in received order, joined with
    /// <c>, </c> (RFC 9110 §5.3). Null when the header is absent. The separator is written here, not taken from the
    /// header descriptor.</summary>
    private static string? ReadMediaType(HttpContent? content)
    {
        if (content is null || !content.Headers.NonValidated.TryGetValues("Content-Type", out var values))
            return null;
        return string.Join(", ", values);
    }

    /// <summary>Keeps the raw body of <paramref name="request"/>'s response.</summary>
    internal static void Store(HttpRequestMessage request, byte[] body)
    {
        if (request.Options.TryGetValue(Key, out var arrival))
            arrival.Body = body;
    }

    /// <summary>The raw body recorded for <paramref name="response"/>'s request, or null when this send did not record one.</summary>
    internal static byte[]? BodyOf(HttpResponseMessage? response) =>
        response?.RequestMessage is { } request && request.Options.TryGetValue(Key, out var arrival) ? arrival.Body : null;
}

/// <summary>Thrown inside Duende's send for a 200 token or introspection body that is not UTF-8. Duende keeps it as the
/// response's <see cref="ProtocolResponse.Exception"/>, and <see cref="TokenResponseVerdict.Unread"/> turns it into a
/// <see cref="KeycloakAuthException"/>. It carries nothing from the body — only the response's status.</summary>
internal sealed class TokenResponseNotUtf8Exception : Exception
{
    public TokenResponseNotUtf8Exception(int status) : base("token response is not valid UTF-8") => Status = status;

    /// <summary>The status of the response whose body is not UTF-8.</summary>
    internal int Status { get; }
}

/// <summary>The verdicts on a token or introspection response that need more than its status.</summary>
internal static class TokenResponseVerdict
{
    /// <summary>The SDK error for a response Duende reports as an exception. One that arrived in full (it has an
    /// <see cref="ProtocolResponse.HttpResponse"/> — see <see cref="TokenEndpointInvoker"/>) but could not be used is a
    /// <see cref="KeycloakAuthException"/>: a body that is not UTF-8, or one Duende could not parse as JSON. One that did not
    /// arrive is a <see cref="KeycloakTransportException"/>.</summary>
    /// <remarks>The parse failure's chain is attached with every message withheld — <c>System.Text.Json</c> quotes the body it
    /// failed on (<see cref="ErrorCause"/>). The status is named in the message and carried as
    /// <see cref="KeycloakAuthException.StatusCode"/>; the body never is.</remarks>
    internal static KeycloakException Unread(ProtocolResponse response, string failureMessage, string transportMessage) => response switch
    {
        { Exception: TokenResponseNotUtf8Exception notUtf8 } => new KeycloakAuthException($"{failureMessage}: response is not valid UTF-8")
        {
            StatusCode = notUtf8.Status,
        },
        { HttpResponse: { } arrived, Exception: { } unread } => new KeycloakAuthException(
            $"{failureMessage}: {NotParsed} (HTTP {(int)arrived.StatusCode})", ErrorCause.WithholdAll(unread))
        {
            StatusCode = (int)arrived.StatusCode,
        },
        _ => new KeycloakTransportException(transportMessage, response.Exception),
    };

    /// <summary>Whether <paramref name="ex"/> is a value Duende could not convert on a response that arrived. The
    /// filter only: it does not build the auth error, so a leading BOM can still win before <see cref="Unconverted"/>.</summary>
    internal static bool IsUnconverted(Exception ex, ResponseArrival arrival) =>
        arrival.Status is not null && ex is FormatException or OverflowException or ArgumentOutOfRangeException or JsonException;

    /// <summary>The SDK error for <paramref name="ex"/>, thrown by Duende while it read a response that arrived — a value in the
    /// body it could not convert — or null when no response arrived or <paramref name="ex"/> is no such failure.</summary>
    /// <remarks>Duende's <c>TokenIntrospectionResponse</c> reads <c>exp</c>, <c>iat</c> and <c>nbf</c> with <c>long.Parse</c> and
    /// <c>DateTimeOffset.FromUnixTimeSeconds</c>, and a JWT response's payload with Base64Url and <c>JsonDocument</c>: a word, a
    /// fraction, a number past <see cref="long"/> or past year 9999, or a payload that is not base64url or not JSON threw
    /// <see cref="FormatException"/>, <see cref="OverflowException"/>, <see cref="ArgumentOutOfRangeException"/> or
    /// <see cref="JsonException"/> out of the SDK raw — the last quoting the payload (review leg, measured 2026-11-10). A
    /// request Duende could not build throws a <see cref="FormatException"/> too (an address it will not parse), so only an
    /// arrived response is converted (<see cref="ResponseArrival"/>). Every message in the chain is withheld; the status is
    /// named, and carried as <see cref="KeycloakAuthException.StatusCode"/>.</remarks>
    internal static KeycloakAuthException? Unconverted(Exception ex, ResponseArrival arrival, string failureMessage) =>
        arrival.Status is { } status && ex is FormatException or OverflowException or ArgumentOutOfRangeException or JsonException
            ? new KeycloakAuthException(
                $"{failureMessage}: response body holds a value that could not be converted (HTTP {status})", ErrorCause.WithholdAll(ex))
            {
                StatusCode = status,
            }
            : null;

    /// <summary>An introspection response's <c>active</c> — REQUIRED and a JSON boolean (RFC 7662 §2.2). A response without
    /// one is broken, not inactive: it fails with <see cref="KeycloakAuthException"/> (decision D3 — Duende read it as
    /// <c>false</c>) carrying the response's status.</summary>
    internal static bool Active(TokenIntrospectionResponse response) =>
        response.Json is { ValueKind: JsonValueKind.Object } body && body.TryGetProperty("active", out var active)
            && active.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? active.GetBoolean()
            : throw new KeycloakAuthException("Token introspection failed: response has no boolean active")
            {
                StatusCode = (int)response.HttpStatusCode,
            };

    /// <summary>Why <paramref name="json"/> cannot be used when it holds a string System.Text.Json will not decode — a member
    /// name or a string value, at any depth — or null when every string decodes or the body is not a JSON object (its caller
    /// refuses that first, and reads no code from it). A member the SDK reads (<c>error</c>, or one in <paramref name="read"/>)
    /// is named; nothing the server chose is.</summary>
    /// <remarks>The grammar carries an unpaired UTF-16 surrogate escape (<c>\ud800</c> — RFC 8259 §8.2) and System.Text.Json
    /// parses it, but decoding it throws <see cref="InvalidOperationException"/>: <c>GetString</c> on a value, and
    /// <c>TryGetProperty</c> on every member name it passes — so one such name made Duende's getters throw out of the SDK raw
    /// (measured 2026-11-11, residue premise). The body is unusable as a whole: a value outside the members the SDK reads
    /// reached the caller in four other languages only to be sent back mutated (<c>U+FFFD</c>, <c>?</c>) or to fail as a
    /// transport error.</remarks>
    internal static string? Undecodable(JsonElement? json, ICollection<string> read)
    {
        if (json is not { ValueKind: JsonValueKind.Object } body)
            return null;
        foreach (var member in body.EnumerateObject())
        {
            if (!TryName(member, out var name))
                return NotDecodable;
            if (!Decodes(member.Value))
            {
                return name switch
                {
                    "error" => "error value withheld",
                    _ when read.Contains(name) => $"{name} holds an unpaired surrogate escape",
                    _ => NotDecodable,
                };
            }
        }
        return null;
    }

    private const string NotDecodable = "response body is not a decodable JSON object";

    private static bool Decodes(JsonElement value) => value.ValueKind switch
    {
        JsonValueKind.String => TryString(value),
        JsonValueKind.Array => value.EnumerateArray().All(Decodes),
        JsonValueKind.Object => value.EnumerateObject().All(m => TryName(m, out _) && Decodes(m.Value)),
        _ => true,
    };

    private static bool TryName(JsonProperty member, out string name)
    {
        try
        {
            name = member.Name;
            return true;
        }
        catch (InvalidOperationException)
        {
            name = "";
            return false;
        }
    }

    private static bool TryString(JsonElement value)
    {
        try
        {
            _ = value.GetString();
            return true;
        }
        catch (InvalidOperationException)
        {
            return false;
        }
    }

    /// <summary>Whether the media type is exactly <c>application/json</c>. The value is every <c>Content-Type</c>
    /// field line joined with <c>, </c> (RFC 9110 §5.3). A comma anywhere in that value, a quoted string included,
    /// is not <c>application/json</c>, and that check is before the <c>;</c> cut. What remains is trimmed of only SP
    /// and HTAB at the ends and compared ASCII-case-insensitively. A space around <c>/</c> stays, so
    /// <c>application / json</c> and <c>application/ json</c> are not JSON. Parameters — empty, malformed or valid —
    /// never decide, and <see cref="System.Net.Http.Headers.MediaTypeHeaderValue"/> is not used: it rejects
    /// <c>application/json;</c> and it rewrites a spaced type to <c>application/json</c>. No header is not. One
    /// predicate: do not write a second. Every call for one response sees the value <see cref="ResponseArrival"/>
    /// captured before that parse.</summary>
    internal static bool JsonMedia(HttpResponseMessage? response)
    {
        var raw = ResponseArrival.MediaTypeOf(response);
        if (raw is null)
            return false;
        if (raw.Contains(','))
            return false;
        var cut = raw.IndexOf(';');
        if (cut >= 0)
            raw = raw[..cut];
        return System.Text.Ascii.EqualsIgnoreCase(TrimSpHtab(raw), "application/json");
    }

    /// <summary>Drops leading and trailing SP (0x20) and HTAB (0x09) only. VT, FF and NBSP stay part of the type.</summary>
    private static string TrimSpHtab(string value)
    {
        var start = 0;
        var end = value.Length;
        while (start < end && (value[start] == ' ' || value[start] == '\t'))
            start++;
        while (end > start && (value[end - 1] == ' ' || value[end - 1] == '\t'))
            end--;
        return value[start..end];
    }

    /// <summary>A 200 whose media type is not <c>application/json</c>, refused for that label, or null when the label
    /// is JSON or no response was recorded — the caller's body sentence stands. The parser throws only when the body
    /// was not a usable error, so this does not take a usable <c>error</c> member's failure.</summary>
    internal static KeycloakAuthException? NotJsonLabel(ResponseArrival arrival, string failureMessage, string contentTypeSuffix) =>
        arrival.Status == 200 && arrival.JsonMedia == false
            ? new KeycloakAuthException($"{failureMessage}: {contentTypeSuffix}") { StatusCode = arrival.Status }
            : null;

    /// <summary>The words <see cref="Unread"/> uses for a 200 labelled <c>application/json</c> whose body is not JSON.
    /// A leading UTF-8 BOM is the same refusal: <c>ReadAsStringAsync</c> drops one BOM and would otherwise parse the
    /// rest, so the sentence is written here, with no new wording.</summary>
    private const string NotParsed = "response body could not be parsed as JSON";

    /// <summary>A 200 whose body cannot be used has no <c>error</c> that counts, and a label other than
    /// <c>application/json</c> is refused before the bytes are judged. A body that holds an unpaired surrogate is
    /// not a usable error, at any label. Inside <c>application/json</c> the order is not-UTF-8, then a leading
    /// UTF-8 BOM (EF BB BF at byte 0), then an unpaired surrogate escape, then a repeated member — a body that
    /// fails two gets the first. The surrogate refusal is the caller's <see cref="Undecodable"/>, so a repeated
    /// name is not thrown while that check would refuse. A not-UTF-8 body labelled JSON is left to
    /// <see cref="Unread"/>, whose words stay "response is not valid UTF-8". A leading BOM uses <see cref="NotParsed"/>.</summary>
    internal static void RefuseUnusable200(ProtocolResponse resp, byte[]? raw, string failureMessage,
        string contentTypeSuffix, string repeatedSuffix)
    {
        if (resp.HttpStatusCode != HttpStatusCode.OK)
            return;
        var invalidUtf8 = raw is { Length: > 0 } && !Utf8.IsValid(raw);
        var leadingBom = !invalidUtf8 && HasLeadingBom(raw);
        var repeated = !invalidUtf8 && !leadingBom && raw is { Length: > 0 } && RepeatedMemberName(raw);
        // A usable object that names an error fails as that error, at any label. An unpaired surrogate anywhere
        // (a name or a value) is not usable, so the label wins — inside application/json the caller's surrogate
        // check then owns the message. A leading BOM is not usable either, so an error behind it does not count.
        // Reading the member throws when a name will not decode; that body is not usable.
        if (!invalidUtf8 && !leadingBom && !repeated && resp.Exception is null && Undecodable(resp.Json, Array.Empty<string>()) is null)
        {
            try
            {
                if (AuthClient.NamesOAuthError(resp.Json))
                    return;
            }
            catch (InvalidOperationException)
            {
                // A name that will not decode: not a usable error.
            }
        }
        if (!JsonMedia(resp.HttpResponse))
            throw new KeycloakAuthException($"{failureMessage}: {contentTypeSuffix}") { StatusCode = (int)resp.HttpStatusCode };
        if (resp.Exception is TokenResponseNotUtf8Exception)
            return;
        if (leadingBom)
            throw new KeycloakAuthException($"{failureMessage}: {NotParsed} (HTTP {(int)resp.HttpStatusCode})")
            {
                StatusCode = (int)resp.HttpStatusCode,
            };
        // A string value is not decoded by the repeated-name scan, so both can be true. The surrogate wins, and the
        // caller words it (Undecodable — the same refusal as a surrogate with no repeated name).
        if (repeated && Undecodable(resp.Json, Array.Empty<string>()) is null)
            throw new KeycloakAuthException($"{failureMessage}: {repeatedSuffix}") { StatusCode = (int)resp.HttpStatusCode };
    }

    /// <summary>The code a token or introspection error carries. A body that is not UTF-8 or that names a member more
    /// than once contributes none — <paramref name="fallback"/> (the reason phrase, or null) stands in its place.
    /// An undecodable body contributes none either; its message was already chosen.</summary>
    internal static string? Carried(byte[]? raw, string? undecodable, JsonElement? json, string?[] sent, string? fallback)
    {
        if (undecodable is not null || CannotCarry(raw))
            return fallback;
        return AuthClient.OAuthErrorOf(json, sent) ?? fallback;
    }

    private static bool CannotCarry(byte[]? raw) =>
        raw is { Length: > 0 } && (!Utf8.IsValid(raw) || HasLeadingBom(raw) || RepeatedMemberName(raw));

    /// <summary>A 200 labelled <c>application/json</c> whose body opens with a UTF-8 BOM. The not-JSON sentence, no
    /// OAuth code. Introspection calls this before it maps a Duende exception, so a surrogate, a value that will not
    /// convert, or a string root behind the BOM does not replace it. A label that is not JSON is not this refusal.</summary>
    internal static KeycloakAuthException? LeadingBomAt200(ResponseArrival arrival, string failureMessage)
    {
        if (arrival.Status == 200 && arrival.JsonMedia == true && HasLeadingBom(arrival.Body))
            return new KeycloakAuthException($"{failureMessage}: {NotParsed} (HTTP 200)") { StatusCode = 200 };
        return null;
    }

    /// <summary>Whether <paramref name="raw"/> opens with a UTF-8 BOM (EF BB BF). Only byte 0 counts.</summary>
    private static bool HasLeadingBom(byte[]? raw) =>
        raw is { Length: >= 3 } && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF;

    /// <summary>Whether some JSON object in <paramref name="json"/>, at any depth, names a member more than once.
    /// Names compare after unescaping (<see cref="Utf8JsonReader.GetString"/> on a property name). A body that is not
    /// one JSON value — or whose strings will not decode — is not this refusal. A leading BOM is not skipped: that
    /// body is already unusable (<see cref="HasLeadingBom"/>), and the scanner is not asked.</summary>
    internal static bool RepeatedMemberName(ReadOnlySpan<byte> json)
    {
        try
        {
            var reader = new Utf8JsonReader(json);
            var stack = new Stack<HashSet<string>?>();
            var dup = false;
            var started = false;
            while (reader.Read())
            {
                switch (reader.TokenType)
                {
                    case JsonTokenType.StartObject:
                        if (started && stack.Count == 0)
                            return false;
                        stack.Push(new HashSet<string>(StringComparer.Ordinal));
                        started = true;
                        break;
                    case JsonTokenType.StartArray:
                        if (started && stack.Count == 0)
                            return false;
                        stack.Push(null);
                        started = true;
                        break;
                    case JsonTokenType.EndObject:
                    case JsonTokenType.EndArray:
                        if (stack.Count == 0)
                            return false;
                        stack.Pop();
                        break;
                    case JsonTokenType.PropertyName:
                        if (stack.Count == 0 || stack.Peek() is not { } keys)
                            return false;
                        if (!keys.Add(reader.GetString() ?? ""))
                            dup = true;
                        break;
                    default:
                        if (stack.Count == 0)
                        {
                            if (started)
                                return false;
                            started = true;
                        }
                        break;
                }
            }
            return dup && started && stack.Count == 0;
        }
        catch (JsonException)
        {
            return false;
        }
        catch (InvalidOperationException)
        {
            return false;
        }
    }
}
