using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;

namespace Xzawed.Keycloak.Admin;

/// <summary>Attaches a fresh bearer token from the token provider on every admin request — under the bearer grammar
/// (<see cref="BearerToken.Sendable"/>) — and settles how much of each response body is read
/// (<see cref="AdminResponseBody"/>).</summary>
internal sealed class BearerHandler : DelegatingHandler
{
    private readonly ITokenProvider _tokenProvider;
    public BearerHandler(ITokenProvider tokenProvider) => _tokenProvider = tokenProvider;

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
    {
        // Before the token provider runs: an admin request it sends meanwhile is its own, not this write's or this read's.
        var unread = AdminResponseBody.TakeUnread();
        var facadeRead = AdminResponseBody.TakeFacadeRead();
        var facadeCall = AdminClient.TakeFacadeCall();
        // Every admin body — typed client, raw REST and Raw — is a JsonContent the transport writes lazily below. One the
        // serializer would rewrite (an unpaired surrogate becomes U+FFFD) ends here, before the token is asked for
        // (UnpairedSurrogateRequestBodyTests).
        if (request.Content is JsonContent body)
            EncodableBody.Require(body.Value, body.ObjectType);
        string token;
        try
        {
            token = await _tokenProvider.GetAccessTokenAsync(ct).ConfigureAwait(false);
        }
        catch
        {
            // The provider's failure is its own: the call ends in it unchanged, as the warm-up in AdminClient.CreateAsync does.
            AdminClient.ObserveTokenProviderFailure();
            throw;
        }
        // The one bearer grammar, on every admin path — typed, raw REST and Raw — before anything is sent. Left to itself .NET
        // refuses only CR and LF (FormatException): NUL and DEL went out (BearerHeaderCaseTests), and so did SP, HTAB, "="
        // mid-token and an empty token, while a character past ASCII reached Raw as a raw HttpRequestException
        // (BearerTokenGrammarTests).
        var bearer = BearerToken.Sendable(token) ?? throw new KeycloakTransportException(BearerToken.SendRefused);
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", bearer);
        HttpResponseMessage response;
        try
        {
            response = await base.SendAsync(request, ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (IsRefusedBody(ex))
        {
            // Every admin write's body — typed client or raw REST — is serialized here, lazily, inside the transport, and
            // what System.Text.Json refuses to write (a cycle, NaN, a System.Type…) escaped every write raw as its own
            // exception (measured: UnencodableRequestBodyTests). No response was seen.
            throw new KeycloakTransportException(AdminClient.UnencodableBody, ex);
        }
        AdminClient.Observe(response.StatusCode, bearer);
        if (facadeCall && response.StatusCode == HttpStatusCode.Unauthorized)
            InvalidateSent(bearer);
        return await AdminResponseBody.SettleAsync(response, unread, facadeRead, ct).ConfigureAwait(false);
    }

    /// <summary>A facade request was answered 401: the bearer it sent goes to the provider's <see cref="ITokenInvalidator"/>,
    /// if it has one, so the next call does not send it again. The call still fails with its 401 error and is not resent —
    /// whatever the hook throws is ignored, so it cannot change that error.</summary>
    private void InvalidateSent(string bearer)
    {
        if (_tokenProvider is not ITokenInvalidator invalidator)
            return;
        try { invalidator.Invalidate(bearer); }
        catch (Exception) { /* ignored: a consumer hook must not replace the 401 call's own error */ }
    }

    /// <summary>An exception System.Text.Json threw — inside the transport that is only ever the request body being written.</summary>
    // internal, not private: ExceptionFilterInputTests calls it with inputs the transport never produces (no TargetSite · no declaring type).
    internal static bool IsRefusedBody(Exception ex) =>
        ex is JsonException or NotSupportedException or ArgumentException
        && ex.TargetSite?.DeclaringType?.Assembly == typeof(JsonSerializer).Assembly;
}
