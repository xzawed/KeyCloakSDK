using System.Text.Json;

namespace Xzawed.Keycloak;

/// <summary>The top-level JSON value a facade admin read's 2xx body must hold: a listing's is an array, a get's an object —
/// Keycloak 26.6 answers all ten reads that way. <c>AdminResponseBody.SettleAsync</c> refuses any other value, <c>null</c>
/// included, with the not json error. Before, a <c>null</c> came back as an empty list, an all-null representation, a null
/// reference or a 404 (<c>AdminRestCharsetTests</c>). It sits outside the admin namespace so the unit coverage measures it.</summary>
internal static class JsonTopLevel
{
    /// <summary>Whether <paramref name="body"/>'s first JSON token is <paramref name="shape"/> —
    /// <see cref="JsonTokenType.StartArray"/> for a listing, <see cref="JsonTokenType.StartObject"/> for a get. Only that token
    /// is read: a listing's elements are not judged here.</summary>
    /// <remarks>A body in which no JSON value starts (<c>not json</c>, empty, whitespace) is left to the deserializer, which
    /// refuses it with the same error — and the cause it always had.</remarks>
    internal static bool Holds(ReadOnlySpan<byte> body, JsonTokenType shape)
    {
        var reader = new Utf8JsonReader(body);
        try
        {
            _ = reader.Read();
        }
        catch (JsonException)
        {
            return true;
        }
        return reader.TokenType == shape;
    }
}
