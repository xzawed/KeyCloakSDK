using System.Buffers;
using System.Net;
using System.Text;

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
    /// <see cref="AdminClient.GetJsonAsync{T}"/>). <see cref="AdminClient.Raw"/> never sets it.</summary>
    private static readonly AsyncLocal<bool> FacadeRead = new();

    /// <summary>Marks the admin request the current facade read sends. Call it inside an async method: the mark ends with
    /// that method.</summary>
    internal static void MarkFacadeRead() => FacadeRead.Value = true;

    /// <summary>Whether the request being sent is a facade read's — clearing the mark for the rest of the sending, as
    /// <see cref="TakeUnread"/> does, so a request made meanwhile is not taken for the read's.</summary>
    internal static bool TakeFacadeRead()
    {
        if (!FacadeRead.Value)
            return false;
        FacadeRead.Value = false;
        return true;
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
    /// none, a facade read's 2xx body checked as it is read, any other body untouched — and a JSON body read as UTF-8
    /// whatever <c>charset</c> it names (<see cref="ResponseCharset.ReadJsonAsUtf8"/>).</summary>
    /// <remarks>The check refuses a leading EF BB BF, a 0x00, and bytes that are not UTF-8, including inside a member the
    /// target type does not bind. System.Text.Json accepts that last shape (it skips the member without validating the
    /// bytes). The bytes are not copied aside and are not capped — a listing is legitimately large.</remarks>
    internal static async Task<HttpResponseMessage> SettleAsync(HttpResponseMessage response, bool unread, bool facadeRead, CancellationToken ct)
    {
        if ((int)response.StatusCode >= 300)
            Replace(response, await ReadErrorAsync(response, ct).ConfigureAwait(false));
        else if (unread)
            Replace(response, ArraySegment<byte>.Empty);
        else if (facadeRead)
            response.Content = new Utf8GateContent(response.Content);
        ResponseCharset.ReadJsonAsUtf8(response.Content.Headers);
        return response;
    }

    /// <summary>Whether <paramref name="error"/> was raised because a facade read's 2xx body is not UTF-8 JSON text.
    /// <c>HttpClient</c> wraps it when it buffers the body.</summary>
    internal static bool IsRejectedBody(Exception? error)
    {
        for (var e = error; e is not null; e = e.InnerException)
        {
            if (e is RejectedBodyException)
                return true;
        }
        return false;
    }

    /// <summary>A facade 2xx body was not UTF-8 JSON text. The message quotes no body byte.</summary>
    private sealed class RejectedBodyException : Exception
    {
        public RejectedBodyException() : base("admin response body could not be decoded") { }
    }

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

    /// <summary>A facade read's 2xx body, passed through only while the bytes stay UTF-8 JSON text. The original content is
    /// disposed with this one.</summary>
    private sealed class Utf8GateContent : HttpContent
    {
        private readonly HttpContent _original;
        private Stream? _gate;

        public Utf8GateContent(HttpContent original)
        {
            _original = original;
            foreach (var header in original.Headers.NonValidated)
                Headers.TryAddWithoutValidation(header.Key, header.Value);
        }

        protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context) =>
            CopyAsync(stream, CancellationToken.None);

        protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context, CancellationToken cancellationToken) =>
            CopyAsync(stream, cancellationToken);

        protected override async Task<Stream> CreateContentReadStreamAsync() => await OpenAsync(CancellationToken.None).ConfigureAwait(false);

        protected override bool TryComputeLength(out long length)
        {
            length = 0;
            return false;
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
                _original.Dispose();
            base.Dispose(disposing);
        }

        private async Task CopyAsync(Stream stream, CancellationToken ct)
        {
            var src = await OpenAsync(ct).ConfigureAwait(false);
            await src.CopyToAsync(stream, ct).ConfigureAwait(false);
        }

        private async Task<Stream> OpenAsync(CancellationToken ct) =>
            _gate ??= new Utf8GateStream(await _original.ReadAsStreamAsync(ct).ConfigureAwait(false));
    }

    /// <summary>Yields the inner bytes only while they are UTF-8 text with no leading BOM and no 0x00. Holds at most one
    /// incomplete sequence, not the body.</summary>
    private sealed class Utf8GateStream : Stream
    {
        private readonly Stream _inner;
        private readonly byte[] _partial = new byte[4];
        private byte[]? _ready;
        private int _partialLen, _readyOffset, _readyCount;
        private bool _atStart = true, _eof;

        public Utf8GateStream(Stream inner) => _inner = inner;

        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException();
        public override long Position
        {
            get => throw new NotSupportedException();
            set => throw new NotSupportedException();
        }

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));

        public override int Read(Span<byte> buffer)
        {
            if (buffer.Length == 0)
                return 0;
            while (true)
            {
                var have = Take(buffer);
                if (have > 0)
                    return have;
                if (_eof)
                {
                    if (_partialLen == 0)
                        return 0;
                    Stage(ReadOnlySpan<byte>.Empty, eof: true);
                    continue;
                }
                var tmp = new byte[Math.Max(buffer.Length, 8)];
                var n = _inner.Read(tmp);
                if (n == 0)
                    _eof = true;
                else
                    Stage(tmp.AsSpan(0, n), eof: false);
            }
        }

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (buffer.Length == 0)
                return 0;
            while (true)
            {
                var have = Take(buffer.Span);
                if (have > 0)
                    return have;
                if (_eof)
                {
                    if (_partialLen == 0)
                        return 0;
                    Stage(ReadOnlySpan<byte>.Empty, eof: true);
                    continue;
                }
                var tmp = new byte[Math.Max(buffer.Length, 8)];
                var n = await _inner.ReadAsync(tmp, cancellationToken).ConfigureAwait(false);
                if (n == 0)
                    _eof = true;
                else
                    Stage(tmp.AsSpan(0, n), eof: false);
            }
        }

        public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken) =>
            ReadAsync(buffer.AsMemory(offset, count), cancellationToken).AsTask();

        private int Take(Span<byte> buffer)
        {
            if (_ready is null || _readyOffset >= _readyCount)
                return 0;
            var n = Math.Min(buffer.Length, _readyCount - _readyOffset);
            _ready.AsSpan(_readyOffset, n).CopyTo(buffer);
            _readyOffset += n;
            return n;
        }

        private void Stage(ReadOnlySpan<byte> incoming, bool eof)
        {
            var data = new byte[_partialLen + incoming.Length];
            _partial.AsSpan(0, _partialLen).CopyTo(data);
            incoming.CopyTo(data.AsSpan(_partialLen));
            var length = data.Length;
            _partialLen = 0;
            if (_atStart)
            {
                if (length >= 3 && data[0] == 0xEF && data[1] == 0xBB && data[2] == 0xBF)
                    throw new RejectedBodyException();
                if (length < 3 && !eof)
                {
                    data.AsSpan(0, length).CopyTo(_partial);
                    _partialLen = length;
                    return;
                }
                _atStart = false;
            }
            var i = 0;
            while (i < length)
            {
                if (data[i] == 0)
                    throw new RejectedBodyException();
                var status = Rune.DecodeFromUtf8(data.AsSpan(i), out var rune, out var consumed);
                if (status == OperationStatus.NeedMoreData)
                {
                    if (eof || length - i > _partial.Length)
                        throw new RejectedBodyException();
                    data.AsSpan(i, length - i).CopyTo(_partial);
                    _partialLen = length - i;
                    break;
                }
                if (status != OperationStatus.Done || rune.Value == 0)
                    throw new RejectedBodyException();
                i += consumed;
            }
            _ready = data;
            _readyOffset = 0;
            _readyCount = i;
        }
    }
}
