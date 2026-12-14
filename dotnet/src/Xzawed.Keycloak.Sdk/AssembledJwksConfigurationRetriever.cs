using Microsoft.IdentityModel.Protocols;
using Microsoft.IdentityModel.Protocols.OpenIdConnect;
using Microsoft.IdentityModel.Tokens;

namespace Xzawed.Keycloak;

/// <summary>
/// The key store's one fetch: a GET of the JWKS at the address it is given — the endpoint assembled from the configured
/// issuer (<see cref="OidcEndpoints.Jwks"/>) — and nothing else. No discovery document is read, so one naming other
/// endpoints changes nothing and a discovery outage fails no validation (the contract the nine SDKs share).
/// </summary>
/// <remarks>
/// Stands where IdentityModel's <c>OpenIdConnectConfigurationRetriever</c> stood, which fetched
/// <c>{issuer}/.well-known/openid-configuration</c> and then the <c>jwks_uri</c> that document named — and took the
/// document's <c>issuer</c> unchecked. The configuration returned here is what that retriever built after its second fetch:
/// <see cref="OpenIdConnectConfiguration.JsonWebKeySet"/> parsed from the body (a body that is not a JWKS throws, as it did
/// there), its signing keys in <see cref="OpenIdConnectConfiguration.SigningKeys"/>, <see cref="OpenIdConnectConfiguration.JwksUri"/>
/// the address — and <see cref="OpenIdConnectConfiguration.Issuer"/> the configured issuer, since IdentityModel also accepts a
/// token whose <c>iss</c> equals the configuration's issuer. The document is read through the retriever passed in
/// (<see cref="BoundedDocumentRetriever"/>: the 51,200-byte cap and the read deadline).
/// </remarks>
internal sealed class AssembledJwksConfigurationRetriever : IConfigurationRetriever<OpenIdConnectConfiguration>
{
    private readonly string _issuer;

    /// <param name="issuer">The configured issuer — the only one the configuration names.</param>
    internal AssembledJwksConfigurationRetriever(string issuer) => _issuer = issuer;

    public async Task<OpenIdConnectConfiguration> GetConfigurationAsync(
        string address, IDocumentRetriever retriever, CancellationToken cancel)
    {
        var document = await retriever.GetDocumentAsync(address, cancel).ConfigureAwait(false);
        var config = new OpenIdConnectConfiguration
        {
            Issuer = _issuer,
            JwksUri = address,
            JsonWebKeySet = new JsonWebKeySet(document),
        };
        foreach (var key in config.JsonWebKeySet.GetSigningKeys())
            config.SigningKeys.Add(key);
        return config;
    }
}
