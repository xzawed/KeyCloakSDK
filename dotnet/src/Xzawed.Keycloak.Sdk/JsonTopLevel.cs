using System.Text.Json;

namespace Xzawed.Keycloak;

/// <summary>The JSON value a facade admin read's 2xx body must hold: a listing's is an array of objects, a get's an object —
/// Keycloak 26.6 answers all ten reads that way. <c>AdminResponseBody.SettleAsync</c> refuses any other value, <c>null</c>
/// included, with the not json error. Before, a top-level <c>null</c> came back as an empty list, an all-null representation,
/// a null reference or a 404, and a <c>null</c> element as a null in the list (<c>AdminRestCharsetTests</c>). It sits outside
/// the admin namespace so the unit coverage measures it.</summary>
internal static class JsonTopLevel
{
    /// <summary>Whether <paramref name="body"/>'s first JSON token is <paramref name="shape"/> —
    /// <see cref="JsonTokenType.StartArray"/> for a listing, <see cref="JsonTokenType.StartObject"/> for a get — and, for a
    /// listing, every element of that array starts an object. What an element holds is skipped, not judged.</summary>
    /// <remarks>A body in which no JSON value starts (<c>not json</c>, empty, whitespace), or that stops being JSON before a
    /// non-object element is seen, is left to the deserializer, which refuses it with the same error — and the cause it
    /// always had.</remarks>
    internal static bool Holds(ReadOnlySpan<byte> body, JsonTokenType shape)
    {
        var reader = new Utf8JsonReader(body);
        try
        {
            _ = reader.Read();
            if (reader.TokenType != shape)
                return false;
            if (shape != JsonTokenType.StartArray)
                return true;
            // Read never returns false inside the array: the body is the final block, so input that ends there throws.
            for (_ = reader.Read(); reader.TokenType != JsonTokenType.EndArray; _ = reader.Read())
            {
                if (reader.TokenType != JsonTokenType.StartObject)
                    return false;
                reader.Skip();
            }
            return true;
        }
        catch (JsonException)
        {
            return true;
        }
    }
}
