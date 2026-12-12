using System.Text.Json;

namespace Xzawed.Keycloak.Admin;

/// <summary>How much of an admin response the SDK reads — registry <c>admin-response-body-unbounded</c>. A facade write's 2xx
/// body, which no call uses, is not read at all; an error body (status 300 and up) at most <see cref="ErrorBodyMaxBytes"/>, on
/// every admin request, the <c>Raw</c> client's included. Any other success body is read whole — a user list is legitimately
/// large (measured: <c>AdminResponseBodyTests</c>).</summary>
/// <remarks>
/// <para>It runs in <see cref="BearerHandler"/>, where a response arrives with its headers alone: <c>HttpClient</c> buffers the
/// body only after the handler returns (the typed client and the raw path both send with <c>ResponseContentRead</c>), so the
/// body the handler leaves is all there is to buffer.</para>
/// <para>A write is marked, not inferred from its request: <c>Raw</c>'s <c>*WithResponseAsync</c> hands a write's response,
/// body and all, to the consumer. The typed client builds its requests itself, so the mark is an <see cref="AsyncLocal{T}"/>
/// set inside the facade call, and <see cref="BearerHandler"/> takes it before the token provider runs — so it reaches that
/// call's own requests alone, not one the provider sends meanwhile. ⚠️ A new facade write goes through
/// <c>AdminClient.WriteTypedAsync</c>, <c>WriteRawAsync</c> or a create helper — any other path reads its 2xx body whole.</para>
/// <para>The body a response replaces is disposed: one read to its end gives its connection back to the pool, one cut short
/// closes it (<c>HttpTransport</c> sets <c>MaxResponseDrainSize</c> to 0). Nothing inflates the bytes counted —
/// <c>AutomaticDecompression</c> is off, and no admin request asks for a content-coding.</para>
/// </remarks>
internal static class AdminResponseBody
{
    /// <summary>The most bytes of an admin error body the SDK keeps — the token-response cap.</summary>
    internal const int ErrorBodyMaxBytes = AuthClient.MaxTokenResponseBytes;

    /// <summary>The first buffer for an error body that announces no length; it doubles up to the cap.</summary>
    private const int FirstBuffer = 16 * 1024;

    private static readonly AsyncLocal<bool> WriteUnread = new();

    /// <summary>Set only around a facade read (<see cref="AdminClient.CallTypedAsync{T}"/> and
    /// <see cref="AdminClient.GetJsonAsync{T}"/>), to the first token of the read's shape (<see cref="JsonTopLevel"/>);
    /// <see cref="JsonTokenType.None"/> otherwise. <see cref="AdminClient.Raw"/> never sets it.</summary>
    private static readonly AsyncLocal<JsonTokenType> FacadeRead = new();

    /// <summary>Marks the admin request the current facade read sends, with the first token its 2xx body's top-level value
    /// must be: <see cref="JsonTokenType.StartArray"/> for a listing, <see cref="JsonTokenType.StartObject"/> for a get. Call
    /// it inside an async method: the mark ends with that method.</summary>
    internal static void MarkFacadeRead(JsonTokenType shape) => FacadeRead.Value = shape;

    /// <summary>The shape of the facade read whose request is being sent, <see cref="JsonTokenType.None"/> when it is no facade
    /// read's — clearing the mark for the rest of the sending, as <see cref="TakeUnread"/> does, so a request made meanwhile
    /// is not taken for the read's.</summary>
    internal static JsonTokenType TakeFacadeRead()
    {
        var shape = FacadeRead.Value;
        if (shape != JsonTokenType.None)
            FacadeRead.Value = JsonTokenType.None;
        return shape;
    }

    /// <summary>Marks the admin requests the current facade call sends as ones whose 2xx body it never reads. Call it inside an
    /// async method: the mark ends with that method.</summary>
    internal static void LeaveUnread() => WriteUnread.Value = true;

    /// <summary>Whether the request being sent is a marked write's — clearing the mark for the rest of the sending, so a request
    /// the token provider makes meanwhile is not taken for the write's. Call it inside an async method: the clearing ends with
    /// that method, and the facade call keeps its mark.</summary>
    internal static bool TakeUnread()
    {
        if (!WriteUnread.Value)
            return false;
        WriteUnread.Value = false;
        return true;
    }

    /// <summary>The response with as much of its body as the SDK reads: an error body cut at the cap, a marked write's 2xx body
    /// none, a facade read's 2xx body only when its media type is <c>application/json</c>, it is UTF-8 JSON text and its
    /// top-level value is the read's <paramref name="facadeRead"/> shape (a listing's elements objects), any other body
    /// untouched — and a JSON body read as UTF-8 whatever <c>charset</c> it names
    /// (<see cref="ResponseCharset.ReadJsonAsUtf8"/>).</summary>
    /// <remarks>The media type is <see cref="TokenResponseVerdict.JsonMedia"/>'s — every <c>Content-Type</c> line joined,
    /// a comma anywhere not JSON, no header not JSON — judged before the body is read; a refused label is the not-JSON
    /// error, as an undecodable body is. The body check sees the whole body because <c>HttpClient</c> buffers a 2xx anyway
    /// (<c>ResponseContentRead</c>): one transient copy, no cap. A leading EF BB BF, a 0x00, or bytes that are not UTF-8 —
    /// including inside a member the target type does not bind — fails the read. System.Text.Json would otherwise skip that
    /// member. So does a top-level value of another shape, <c>null</c> included, and a listing element that is not an object
    /// (<see cref="JsonTopLevel"/>). An empty or whitespace-only body is left to the deserializer, which refuses it with that
    /// same error.</remarks>
    internal static async Task<HttpResponseMessage> SettleAsync(HttpResponseMessage response, bool unread, JsonTokenType facadeRead, CancellationToken ct)
    {
        if ((int)response.StatusCode >= 300)
            Replace(response, await ReadErrorAsync(response, ct).ConfigureAwait(false));
        else if (unread)
            Replace(response, ArraySegment<byte>.Empty);
        else if (facadeRead != JsonTokenType.None)
        {
            // The label before the bytes, by the token responses' judge — before ReadJsonAsUtf8 below parses the header.
            // A label other than application/json, none included, was used whenever the bytes were JSON (measured on
            // main f43ec4f5: text/plain, application/problem+json and no Content-Type all returned the value).
            if (!TokenResponseVerdict.JsonMedia(response))
            {
                response.Dispose();
                throw new KeycloakAdminException(500, AdminClient.UndecodableBody);
            }
            // Buffers the content; later reads use that buffer.
            var body = await response.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
            if (!IsUtf8JsonText(body) || !JsonTopLevel.Holds(body, facadeRead))
            {
                response.Dispose();
                throw new KeycloakAdminException(500, AdminClient.UndecodableBody);
            }
        }
        ResponseCharset.ReadJsonAsUtf8(response.Content.Headers);
        return response;
    }

    /// <summary>Whether <paramref name="body"/> is UTF-8 JSON text: no leading BOM, no 0x00, well-formed UTF-8.</summary>
    internal static bool IsUtf8JsonText(ReadOnlySpan<byte> body)
    {
        if (body.StartsWith(Bom))
            return false;
        if (body.IndexOf((byte)0) >= 0)
            return false;
        return System.Text.Unicode.Utf8.IsValid(body);
    }

    private static readonly byte[] Bom = [0xEF, 0xBB, 0xBF];

    /// <summary>At most <see cref="ErrorBodyMaxBytes"/> of the body. One byte more is asked for, so a body of exactly the cap
    /// is read to its end and keeps its connection.</summary>
    private static async Task<ArraySegment<byte>> ReadErrorAsync(HttpResponseMessage response, CancellationToken ct)
    {
        var read = false;
        try
        {
            var body = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            var length = response.Content.Headers.ContentLength;
            var buffer = new byte[length is >= 0 ? (int)Math.Min(length.Value, ErrorBodyMaxBytes) + 1 : FirstBuffer];
            var count = 0;
            while (count <= ErrorBodyMaxBytes)
            {
                if (count == buffer.Length)
                    Array.Resize(ref buffer, (int)Math.Min(2L * buffer.Length, ErrorBodyMaxBytes + 1L));
                var got = await body.ReadAsync(buffer.AsMemory(count), ct).ConfigureAwait(false);
                if (got == 0)
                    break;
                count += got;
            }
            read = true;
            return new ArraySegment<byte>(buffer, 0, Math.Min(count, ErrorBodyMaxBytes));
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException)
        {
            // What HttpContent makes of the same failure when HttpClient buffers a body itself, word for word: the facade turns
            // it into "admin request failed", and the Raw client hands it over as it did before.
            throw new HttpRequestException("Error while copying content to a stream.", e);
        }
        finally
        {
            if (!read)
                response.Dispose();
        }
    }

    /// <summary>Puts <paramref name="kept"/> in place of the response's body, with that body's headers but its length, and
    /// disposes the body it replaces.</summary>
    private static void Replace(HttpResponseMessage response, ArraySegment<byte> kept)
    {
        var original = response.Content;
        var content = new ByteArrayContent(kept.Array!, kept.Offset, kept.Count);
        foreach (var header in original.Headers.NonValidated)
        {
            if (!header.Key.Equals("Content-Length", StringComparison.OrdinalIgnoreCase))
                content.Headers.TryAddWithoutValidation(header.Key, header.Value);
        }
        response.Content = content;
        original.Dispose();
    }
}
