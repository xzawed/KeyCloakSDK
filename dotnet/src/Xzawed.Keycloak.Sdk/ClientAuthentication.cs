namespace Xzawed.Keycloak;

/// <summary>How the client authenticates to the token, introspection and logout endpoints when that is not the client
/// secret — set on <see cref="KeycloakConfig.ClientAuthentication"/>. Unset (<c>null</c>) is the default: the client secret
/// when one is configured (HTTP Basic on the grants and introspection, the form on logout), otherwise <c>client_id</c> alone
/// in the form (a public client).</summary>
/// <remarks>A closed set: the constructor is internal, so every method is one of the static members here. A later method that
/// needs parameters (a key, an algorithm, a key id) is added as a new static member without changing this one.</remarks>
public abstract class ClientAuthentication
{
    internal ClientAuthentication(string method) => Method = method;

    /// <summary>The OAuth client authentication method name (RFC 8414 / RFC 8705), e.g. <c>tls_client_auth</c>.</summary>
    public string Method { get; }

    /// <summary>Mutual-TLS client authentication (RFC 8705 §2, Keycloak's <c>client-x509</c> authenticator): the client is
    /// confidential but proves itself with its TLS client certificate, not a secret. Requests send <c>client_id</c> in the
    /// form and no <c>Authorization</c> header or <c>client_secret</c>; the admin facade builds without a secret.
    /// <see cref="KeycloakConfig.ClientSecret"/> must not be set (<c>ClientSecret must not be set when client authentication
    /// is tls_client_auth</c>). The certificate may come from <see cref="KeycloakConfig.ClientCertificates"/> or from
    /// something in front of the SDK (a mesh or proxy), so none is required here.</summary>
    public static ClientAuthentication TlsClientAuth { get; } = new TlsClientAuthentication();

    /// <summary>Signed-JWT client authentication (RFC 7523 §2.2 <c>private_key_jwt</c>, Keycloak's <i>Signed JWT</i> client
    /// authenticator): every request that names the client — the three grants, introspection, logout, the token provider and
    /// the admin facade's own grant — carries <c>client_assertion_type</c> and a <c>client_assertion</c> signed fresh for that
    /// request (iss = sub = <see cref="KeycloakConfig.ClientId"/>, aud = the realm issuer the SDK validates <c>iss</c>
    /// against, a random jti, exp = iat + 60 s), and no <c>Authorization</c> header or <c>client_secret</c>. The admin facade
    /// builds without a secret; <see cref="KeycloakConfig.ClientSecret"/> must not be set (<c>ClientSecret must not be set when
    /// client authentication is private_key_jwt</c>).</summary>
    /// <param name="privateKeyPem">An unencrypted PKCS#8 PEM private key (<c>-----BEGIN PRIVATE KEY-----</c>): one block and,
    /// apart from surrounding whitespace, nothing else — RSA of at least 2048 bits, or EC on the curve the algorithm names. It is parsed here, once; the PEM text is not kept.</param>
    /// <param name="algorithm">RS256 (when <c>null</c>), RS384, RS512, PS256, PS384, PS512, ES256 (P-256) or ES384 (P-384)
    /// — exact and case-sensitive (ES512 is not offered); it must match the client's signature algorithm in Keycloak if one is set
    /// there.</param>
    /// <param name="keyId">The header <c>kid</c>; <c>null</c> sends none. Keycloak refuses a kid that does not match the
    /// client's key.</param>
    /// <exception cref="KeycloakConfigException">The first rule broken, in this order: the algorithm is not one of those
    /// listed; the key is not an unencrypted PKCS#8 PEM private key; its type or curve does not match the algorithm; an RSA
    /// key is under 2048 bits; <paramref name="keyId"/> is <c>""</c>. The message quotes no part of the input.</exception>
    public static ClientAuthentication PrivateKeyJwt(string privateKeyPem, string? algorithm = null, string? keyId = null)
        => PrivateKeyJwtAuthentication.Create(privateKeyPem, algorithm, keyId);

    /// <summary>The <see cref="Method"/> name.</summary>
    public override string ToString() => Method;
}

/// <summary>RFC 8705 §2 <c>tls_client_auth</c> — <see cref="ClientAuthentication.TlsClientAuth"/>.</summary>
internal sealed class TlsClientAuthentication : ClientAuthentication
{
    internal TlsClientAuthentication() : base("tls_client_auth") { }
}
